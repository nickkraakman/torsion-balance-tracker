package dev.qi.torsionbalance.data

import android.content.Context
import dev.qi.torsionbalance.CaptureFrameMetadata
import dev.qi.torsionbalance.SignSource
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import dev.qi.torsionbalance.vision.LedObservation
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExperimentRecorder(
    private val context: Context,
    private val experimentsDirOverride: File? = null,
) {

    companion object {
        private const val FLUSH_INTERVAL_MS = 1000L
        /** Default nominal period used when no valid frame period has been observed yet. */
        const val FALLBACK_FRAME_MS = CaptureTimestampClock.DEFAULT_FALLBACK_FRAME_MS
    }

    private val writerLock = Any()
    private val activeFileLock = Any()
    private val finalizeLock = Any()

    @Volatile
    private var recordingOpen: Boolean = false
    @Volatile
    private var activeSessionId: Long = 0L
    private var nextSessionId: Long = 0L
    private var writer: BufferedWriter? = null
    private var currentFile: File? = null
    private var finalizingFile: File? = null
    private var sampleCount: Int = 0
    private var lastFlushMs: Long = 0L
    private var markCounter: Int = 0
    private var processedFrameIndex: Long = 0L
    private val timestampClock = CaptureTimestampClock(FALLBACK_FRAME_MS)
    private var lastCaptureTimestampMs: Long = 0L
    private var lastLedOn: Boolean? = null
    private var triggerAccumulator = TriggerRunAccumulator()
    private var lockWatch = CameraLockWatch()

    val isRecording: Boolean
        get() = recordingOpen

    val currentSessionId: Long
        get() = activeSessionId

    val currentExperimentFile: File?
        get() = synchronized(activeFileLock) { currentFile ?: finalizingFile }

    fun isActiveFile(file: File): Boolean = synchronized(activeFileLock) {
        val active = currentFile
        val finalizing = finalizingFile
        (active != null && sameFile(active, file)) ||
            (finalizing != null && sameFile(finalizing, file))
    }

    fun experimentsDir(): File {
        experimentsDirOverride?.let { return it.apply { mkdirs() } }
        val dir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS)
            ?: context.filesDir
        return File(dir, "TorsionBalance").apply { mkdirs() }
    }

    fun start(
        experimentName: String,
        signMultiplier: Double = 1.0,
        signSource: SignSource = SignSource.SAVED,
        camera: CaptureFrameMetadata? = null,
    ): File = startSession(
        experimentName = experimentName,
        signMultiplier = signMultiplier,
        signSource = signSource,
        camera = camera,
    ).file

    fun startSession(
        experimentName: String,
        signMultiplier: Double = 1.0,
        signSource: SignSource = SignSource.SAVED,
        camera: CaptureFrameMetadata? = null,
    ): StartedRecording {
        synchronized(finalizeLock) {
            stopInternal(writeSummary = true)
            synchronized(writerLock) {
                val safeName = experimentName.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "experiment" }
                val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).format(Date())
                val file = File(experimentsDir(), "${safeName}_$stamp.csv")
                sampleCount = 0
                markCounter = 0
                processedFrameIndex = 0L
                timestampClock.reset()
                lastCaptureTimestampMs = 0L
                lastLedOn = null
                triggerAccumulator = TriggerRunAccumulator()
                lockWatch = CameraLockWatch(camera)
                lastFlushMs = System.currentTimeMillis()
                synchronized(activeFileLock) {
                    currentFile = file
                }
                writer = BufferedWriter(FileWriter(file), 32 * 1024).also { w ->
                    ExperimentCsvFormat.metadataLines(signMultiplier, signSource, camera).forEach { line ->
                        w.write(line)
                        w.newLine()
                    }
                    w.write(ExperimentCsvFormat.HEADER)
                    w.newLine()
                }
                val sessionId = ++nextSessionId
                activeSessionId = sessionId
                recordingOpen = true
                return StartedRecording(file = file, sessionId = sessionId)
            }
        }
    }

    fun stop() {
        synchronized(finalizeLock) {
            stopInternal(writeSummary = true)
        }
    }

    /**
     * Closes the recording. Summary failures must not leave [writer] open
     * or [isRecording] stuck true. Any post-close suspicious-hold annotation
     * streams through a sibling temp file and atomic rename outside [writerLock]
     * so analysis frames are not blocked and the original CSV is never truncated.
     */
    private fun stopInternal(writeSummary: Boolean) {
        var summaryForNotes: TriggerRunSummary? = null
        var csvForNotes: File? = null
        synchronized(writerLock) {
            val fileBeingClosed = synchronized(activeFileLock) { currentFile }
            runRecordingTeardown(
                block = {
                    if (writeSummary && writer != null) {
                        val stopFrameIndex = if (processedFrameIndex > 0L) {
                            processedFrameIndex - 1L
                        } else {
                            0L
                        }
                        if (triggerAccumulator.hasOpenHold()) {
                            val note = TriggerSummaryFormat.edgeNote(
                                suspiciousLongHold = triggerAccumulator.isOpenHoldSuspicious(
                                    lastCaptureTimestampMs,
                                ),
                                existing = "record_stop",
                                uncertainCaptureGap = triggerAccumulator.isOpenHoldUncertain(),
                            )
                            writer?.write(
                                ExperimentCsvFormat.eventRow(
                                    lastCaptureTimestampMs,
                                    "LED_OFF",
                                    note,
                                    stopFrameIndex,
                                    false,
                                ),
                            )
                            writer?.newLine()
                        }
                        val summary = triggerAccumulator.finish(
                            stopTimestampMs = lastCaptureTimestampMs,
                            stopFrameIndex = stopFrameIndex,
                        )
                        TriggerSummaryFormat.summaryEventRows(
                            summary = summary,
                            timestampMs = lastCaptureTimestampMs,
                            frameIndex = stopFrameIndex,
                        ).forEach { row ->
                            writer?.write(row)
                            writer?.newLine()
                        }
                        summaryForNotes = summary
                        csvForNotes = fileBeingClosed
                    }
                },
                teardown = {
                    try {
                        writer?.flush()
                    } catch (_: Exception) {
                        // ignore flush errors during teardown
                    }
                    try {
                        writer?.close()
                    } catch (_: Exception) {
                        // ignore close errors during teardown
                    }
                    writer = null
                    recordingOpen = false
                    activeSessionId = 0L
                    timestampClock.reset()
                    synchronized(activeFileLock) {
                        finalizingFile = csvForNotes
                        currentFile = null
                    }
                },
            )
        }
        // ON edges are written before hold duration is known; stream-annotate via temp file + atomic rename.
        try {
            val summary = summaryForNotes
            val csv = csvForNotes
            if (summary != null && csv != null && summary.edges.any { it.needsAnnotation }) {
                try {
                    rewriteCsvWithSuspiciousNotesAtomically(csv, summary.edges)
                } catch (_: Exception) {
                    // Annotation is best-effort; original CSV remains intact and summary rows
                    // already record suspicious_long_holds.
                }
            }
        } finally {
            synchronized(activeFileLock) {
                finalizingFile = null
            }
        }
    }

    /**
     * Atomically records one analyzed frame under [writerLock], serialized with [startSession],
     * [stop], and [writeMark].
     *
     * Timestamp assignment, processed-frame accounting, LED edge rows, camera lock-drop rows,
     * sample-rate thinning decision, and sample-row writing all happen inside a single critical
     * section, and only when [expectedSessionId] matches the currently open recording session.
     * A frame that arrives before recording is active, after Stop, or from a previous session is
     * skipped without advancing the capture clock or mutating recorder state.
     */
    fun recordFrame(
        expectedSessionId: Long,
        captureNs: Long,
        result: TrackingResult,
        ledLogging: Boolean,
        ledObs: LedObservation?,
        camera: CaptureFrameMetadata?,
        shouldEmitSample: (timestampMs: Long) -> Boolean,
    ): RecordedFrameResult = synchronized(writerLock) {
        val w = writer
        if (!recordingOpen || w == null || expectedSessionId <= 0L || activeSessionId != expectedSessionId) {
            return RecordedFrameResult.SKIPPED
        }
        val captureTs = timestampClock.nextTimestamp(captureNs)
        val timestampMs = captureTs.timestampMs
        val ledOn = if (ledLogging) ledObs?.ledOn else null
        val ledEdge = if (ledLogging) (ledObs?.edge ?: LedEdge.NONE) else LedEdge.NONE
        val hadOpenHold = triggerAccumulator.hasOpenHold()
        val frameIndex = processedFrameIndex
        processedFrameIndex++
        lastCaptureTimestampMs = timestampMs
        lastLedOn = ledOn
        val gap = triggerAccumulator.onFrame(
            timestampMs = timestampMs,
            frameIndex = frameIndex,
            captureNs = captureNs,
            ledLogging = ledLogging,
            ledOn = ledOn == true,
            edge = ledEdge,
            usedCaptureFallback = captureTs.usedFallback,
        )

        var forceFlush = false
        if (gap != null) {
            w.write(
                ExperimentCsvFormat.captureGapRow(
                    timestampMs = timestampMs,
                    gapMs = gap.gapMs,
                    expectedPeriodMs = gap.expectedPeriodMs,
                    openLedHold = hadOpenHold,
                    frameIndex = frameIndex,
                    ledOn = ledOn,
                ),
            )
            w.newLine()
            forceFlush = true
        }
        if (ledLogging && ledObs != null) {
            val isFirstRecordedFrame = frameIndex == 0L
            val emitOn = ledObs.edge == LedEdge.ON || (isFirstRecordedFrame && ledObs.ledOn)
            if (emitOn) {
                val note = TriggerSummaryFormat.edgeNote(
                    suspiciousLongHold = triggerAccumulator.isEdgeSuspicious(frameIndex, on = true),
                    uncertainCaptureGap = triggerAccumulator.isEdgeUncertain(frameIndex, on = true),
                )
                w.write(ExperimentCsvFormat.eventRow(timestampMs, "LED_ON", note, frameIndex, true))
                w.newLine()
            }
            // Skip unmatched OFF (e.g. OFF transition on frame 0 with no open hold).
            if (ledObs.edge == LedEdge.OFF && hadOpenHold) {
                val note = TriggerSummaryFormat.edgeNote(
                    suspiciousLongHold = triggerAccumulator.isEdgeSuspicious(frameIndex, on = false),
                    uncertainCaptureGap = triggerAccumulator.isEdgeUncertain(frameIndex, on = false),
                )
                w.write(ExperimentCsvFormat.eventRow(timestampMs, "LED_OFF", note, frameIndex, false))
                w.newLine()
            }
        }

        if (camera != null) {
            val drops = lockWatch.onFrame(camera)
            if (drops.isNotEmpty()) {
                drops.forEach { drop ->
                    w.write(ExperimentCsvFormat.lockDropRow(timestampMs, drop, camera, frameIndex, lastLedOn))
                    w.newLine()
                }
                forceFlush = true
            }
        }

        val writeSampleRow = ledLogging || shouldEmitSample(timestampMs)
        if (writeSampleRow) {
            w.write(ExperimentCsvFormat.sampleRow(timestampMs, result, frameIndex, ledOn, camera))
            w.newLine()
            sampleCount++
        }

        if (forceFlush || writeSampleRow || (ledLogging && ledObs != null)) {
            flushIfNeeded(force = forceFlush)
        }

        RecordedFrameResult(
            recorded = true,
            sampleWritten = writeSampleRow,
            timestampMs = timestampMs,
            frameIndex = frameIndex,
            sampleCount = sampleCount,
        )
    }

    /**
     * Recording timeline from camera capture timestamps (ns).
     * When [captureNs] is missing, advances by the observed nominal frame period without
     * anchoring the sensor-clock origin to 0, and keeps timestamps non-decreasing.
     */
    fun timestampMsForCapture(captureNs: Long): CaptureTimestampResult {
        synchronized(writerLock) {
            if (writer == null) return CaptureTimestampResult(0L, usedFallback = false)
            return timestampClock.nextTimestamp(captureNs)
        }
    }

    fun lastTimestampMs(): Long = synchronized(writerLock) { lastCaptureTimestampMs }

    fun hasOpenHold(): Boolean = synchronized(writerLock) { triggerAccumulator.hasOpenHold() }

    /**
     * Count a processed analysis frame (including those not written as samples).
     * Returns the frame index used for this frame.
     */
    fun noteProcessedFrame(
        timestampMs: Long,
        captureNs: Long,
        ledLogging: Boolean,
        ledOn: Boolean?,
        ledEdge: LedEdge,
        usedCaptureFallback: Boolean = false,
    ): Long {
        synchronized(writerLock) {
            val index = processedFrameIndex
            processedFrameIndex++
            lastCaptureTimestampMs = timestampMs
            lastLedOn = ledOn
            triggerAccumulator.onFrame(
                timestampMs = timestampMs,
                frameIndex = index,
                captureNs = captureNs,
                ledLogging = ledLogging,
                ledOn = ledOn == true,
                edge = ledEdge,
                usedCaptureFallback = usedCaptureFallback,
            )
            return index
        }
    }

    /**
     * Check this frame's capture result for an AE / AWB lock that dropped since the run
     * started; writes one event row per lock the first time it does.
     */
    fun noteCameraState(
        timestampMs: Long,
        frameIndex: Long,
        camera: CaptureFrameMetadata?,
    ) {
        synchronized(writerLock) {
            val w = writer ?: return
            if (camera == null) return
            val drops = lockWatch.onFrame(camera)
            if (drops.isEmpty()) return
            drops.forEach { drop ->
                w.write(ExperimentCsvFormat.lockDropRow(timestampMs, drop, camera, frameIndex, lastLedOn))
                w.newLine()
            }
            flushIfNeeded(force = true)
        }
    }

    fun writeSample(
        result: TrackingResult,
        timestampMs: Long,
        frameIndex: Long,
        ledOn: Boolean?,
        camera: CaptureFrameMetadata? = null,
    ): Boolean {
        synchronized(writerLock) {
            val w = writer ?: return false
            w.write(ExperimentCsvFormat.sampleRow(timestampMs, result, frameIndex, ledOn, camera))
            w.newLine()
            sampleCount++
            flushIfNeeded()
            return true
        }
    }

    fun writeLedEdgeIfNeeded(
        timestampMs: Long,
        frameIndex: Long,
        ledOn: Boolean,
        edge: LedEdge,
        isFirstRecordedFrame: Boolean,
        hadOpenHoldBeforeFrame: Boolean,
    ) {
        synchronized(writerLock) {
            val w = writer ?: return
            val emitOn = edge == LedEdge.ON || (isFirstRecordedFrame && ledOn)
            if (emitOn) {
                val note = TriggerSummaryFormat.edgeNote(
                    triggerAccumulator.isEdgeSuspicious(frameIndex, on = true),
                )
                w.write(ExperimentCsvFormat.eventRow(timestampMs, "LED_ON", note, frameIndex, true))
                w.newLine()
            }
            // Skip unmatched OFF (e.g. OFF transition on frame 0 with no open hold).
            if (edge == LedEdge.OFF && hadOpenHoldBeforeFrame) {
                val note = TriggerSummaryFormat.edgeNote(
                    triggerAccumulator.isEdgeSuspicious(frameIndex, on = false),
                )
                w.write(ExperimentCsvFormat.eventRow(timestampMs, "LED_OFF", note, frameIndex, false))
                w.newLine()
            }
            // Buffered only — forced flush is reserved for Stop / MARK so the
            // analysis thread stays light under STRATEGY_KEEP_ONLY_LATEST.
            flushIfNeeded(force = false)
        }
    }

    fun writeMark(note: String = "", timestampMs: Long? = null, frameIndex: Long? = null): Boolean {
        synchronized(writerLock) {
            val w = writer ?: return false
            if (!recordingOpen) return false
            markCounter++
            // Manual MARK uses the last processed frame's capture timestamp, frame index,
            // and LED state atomically under writerLock (up to one frame early relative to the press).
            val ts = timestampMs ?: lastCaptureTimestampMs
            val idx = frameIndex ?: (processedFrameIndex - 1).coerceAtLeast(0L)
            val label = note.ifBlank { "mark_$markCounter" }
            w.write(ExperimentCsvFormat.eventRow(ts, "SYNC", label, idx, lastLedOn))
            w.newLine()
            flushIfNeeded(force = true)
            return true
        }
    }

    fun listExperiments(): List<ExperimentFileInfo> {
        return experimentsDir()
            .listFiles { f ->
                f.isFile && f.extension == "csv" && !isActiveFile(f)
            }
            ?.sortedByDescending { it.lastModified() }
            ?.map { file -> summarizeCsv(file) }
            ?: emptyList()
    }

    /**
     * Deletes a completed experiment CSV and its legacy sidecar if present.
     * Refuses to delete the file currently being recorded or finalized and returns `false`.
     */
    fun deleteExperiment(file: File): Boolean = synchronized(activeFileLock) {
        val active = currentFile
        val finalizing = finalizingFile
        if ((active != null && sameFile(active, file)) ||
            (finalizing != null && sameFile(finalizing, file))
        ) {
            return false
        }
        val deleted = file.delete()
        File(file.parentFile, file.nameWithoutExtension + ".trigger.json").delete()
        deleted
    }

    private fun summarizeCsv(file: File): ExperimentFileInfo {
        var samples = 0
        var lastTs = 0L
        file.bufferedReader().useLines { lines ->
            lines.dropWhile { it.startsWith("#") || it == ExperimentCsvFormat.HEADER }
                .forEach { line ->
                    if (line.contains(",sample,")) samples++
                    line.split(",").firstOrNull()?.toLongOrNull()?.let { ts ->
                        if (ts > lastTs) lastTs = ts
                    }
                }
        }
        return ExperimentFileInfo(
            name = file.nameWithoutExtension,
            fileName = file.name,
            absolutePath = file.absolutePath,
            sampleCount = samples,
            durationMs = lastTs,
            createdAtMs = file.lastModified(),
        )
    }

    fun exportAllZip(): File {
        val zipFile = File(experimentsDir(), "torsion_balance_export_${System.currentTimeMillis()}.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            experimentsDir().listFiles { f ->
                f.isFile && f.extension == "csv" && !isActiveFile(f)
            }?.forEach { file ->
                zos.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return zipFile
    }

    private fun sameFile(a: File, b: File): Boolean {
        return try {
            a.canonicalFile == b.canonicalFile
        } catch (_: Exception) {
            a.absoluteFile == b.absoluteFile
        }
    }

    private fun flushIfNeeded(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || now - lastFlushMs >= FLUSH_INTERVAL_MS) {
            writer?.flush()
            lastFlushMs = now
        }
    }
}

data class StartedRecording(
    val file: File,
    val sessionId: Long,
)

data class RecordedFrameResult(
    val recorded: Boolean,
    val sampleWritten: Boolean,
    val timestampMs: Long,
    val frameIndex: Long,
    val sampleCount: Int,
) {
    companion object {
        val SKIPPED = RecordedFrameResult(
            recorded = false,
            sampleWritten = false,
            timestampMs = 0L,
            frameIndex = -1L,
            sampleCount = 0,
        )
    }
}

data class CaptureTimestampResult(
    val timestampMs: Long,
    val usedFallback: Boolean,
)

data class ExperimentFileInfo(
    val name: String,
    val fileName: String,
    val absolutePath: String,
    val sampleCount: Int,
    val durationMs: Long,
    val createdAtMs: Long,
)

/**
 * Shared close-in-finally helper so summary failures cannot leak the writer.
 * Package-visible for unit tests.
 */
internal inline fun <T> runRecordingTeardown(
    block: () -> T,
    teardown: () -> Unit,
): Result<T> {
    return try {
        Result.success(block())
    } catch (t: Throwable) {
        Result.failure(t)
    } finally {
        teardown()
    }
}

/**
 * Streams [csv] line-by-line into a sibling temporary file, annotating any suspicious LED edge
 * rows in O(1) memory, flushes/syncs the temporary file, and atomically replaces [csv].
 *
 * On any error the original [csv] is left untouched and the temporary file is removed.
 * Package-visible for unit tests (including fault-injection tests).
 */
internal fun rewriteCsvWithSuspiciousNotesAtomically(
    csv: File,
    edges: List<LedEdgeRecord>,
    lineWriterHook: ((lineIndex: Long, line: String) -> Unit)? = null,
): Boolean {
    val annotations = TriggerSummaryFormat.edgeAnnotations(edges)
    if (annotations.isEmpty()) return false
    val parent = csv.parentFile ?: File(".")
    val temp = File.createTempFile(".${csv.nameWithoutExtension}_annotate_", ".tmp", parent)
    var moved = false
    try {
        BufferedReader(InputStreamReader(FileInputStream(csv), Charsets.UTF_8), 64 * 1024).use { reader ->
            FileOutputStream(temp).use { fos ->
                BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8), 64 * 1024).use { writer ->
                    var lineIndex = 0L
                    var line = reader.readLine()
                    while (line != null) {
                        val outLine = TriggerSummaryFormat.annotateEdgeLine(line, annotations)
                        lineWriterHook?.invoke(lineIndex, outLine)
                        writer.write(outLine)
                        writer.write('\n'.code)
                        lineIndex++
                        line = reader.readLine()
                    }
                    writer.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Exception) {
                        // Best-effort sync; some filesystems do not support fsync.
                    }
                }
            }
        }
        moveFileAtomically(temp, csv)
        moved = true
        return true
    } finally {
        if (!moved && temp.exists()) {
            temp.delete()
        }
    }
}

private fun moveFileAtomically(source: File, target: File) {
    try {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }
}
