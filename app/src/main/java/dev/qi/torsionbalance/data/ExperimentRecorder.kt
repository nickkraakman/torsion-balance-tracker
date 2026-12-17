package dev.qi.torsionbalance.data

import android.content.Context
import dev.qi.torsionbalance.CaptureFrameMetadata
import dev.qi.torsionbalance.SignSource
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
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

    private var writer: BufferedWriter? = null
    private var currentFile: File? = null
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
        get() = synchronized(writerLock) { writer != null }

    val currentExperimentFile: File?
        get() = synchronized(writerLock) { currentFile }

    fun isActiveFile(file: File): Boolean = synchronized(writerLock) {
        val active = currentFile ?: return false
        sameFile(active, file)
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
    ): File {
        synchronized(writerLock) {
            stopInternal(writeSummary = true)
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
            currentFile = file
            writer = BufferedWriter(FileWriter(file), 32 * 1024).also { w ->
                ExperimentCsvFormat.metadataLines(signMultiplier, signSource, camera).forEach { line ->
                    w.write(line)
                    w.newLine()
                }
                w.write(ExperimentCsvFormat.HEADER)
                w.newLine()
            }
            return file
        }
    }

    fun stop() {
        synchronized(writerLock) {
            stopInternal(writeSummary = true)
        }
    }

    /**
     * Closes the recording. Summary failures must not leave [writer] open
     * or [isRecording] stuck true.
     */
    private fun stopInternal(writeSummary: Boolean) {
        var summaryForNotes: TriggerRunSummary? = null
        var csvForNotes: File? = null
        try {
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
                        csvForNotes = currentFile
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
                    timestampClock.reset()
                },
            )
            // ON edges are written before hold duration is known; stamp notes from the final summary.
            val summary = summaryForNotes
            val csv = csvForNotes
            if (summary != null && csv != null && summary.edges.any { it.suspiciousLongHold }) {
                try {
                    val lines = csv.readLines()
                    val annotated = TriggerSummaryFormat.annotateEdgeNotes(lines, summary.edges)
                    csv.writeText(annotated.joinToString("\n") + "\n")
                } catch (_: Exception) {
                    // Annotation is best-effort; summary rows already record suspicious_long_holds.
                }
            }
        } finally {
            currentFile = null
        }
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
    ) {
        synchronized(writerLock) {
            val w = writer ?: return
            w.write(ExperimentCsvFormat.sampleRow(timestampMs, result, frameIndex, ledOn, camera))
            w.newLine()
            sampleCount++
            flushIfNeeded()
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

    fun writeMark(note: String = "", timestampMs: Long? = null, frameIndex: Long? = null) {
        synchronized(writerLock) {
            val w = writer ?: return
            markCounter++
            // Manual MARK uses the last processed frame's capture timestamp (up to
            // one frame early relative to the button press).
            val ts = timestampMs ?: lastCaptureTimestampMs
            val idx = frameIndex ?: (processedFrameIndex - 1).coerceAtLeast(0L)
            val label = note.ifBlank { "mark_$markCounter" }
            w.write(ExperimentCsvFormat.eventRow(ts, "SYNC", label, idx, lastLedOn))
            w.newLine()
            flushIfNeeded(force = true)
        }
    }

    fun listExperiments(): List<ExperimentFileInfo> {
        val active = currentExperimentFile
        return experimentsDir()
            .listFiles { f ->
                f.isFile && f.extension == "csv" && (active == null || !sameFile(active, f))
            }
            ?.sortedByDescending { it.lastModified() }
            ?.map { file -> summarizeCsv(file) }
            ?: emptyList()
    }

    /**
     * Deletes a completed experiment CSV and its legacy sidecar if present.
     * Refuses to delete the file currently being recorded and returns `false`.
     */
    fun deleteExperiment(file: File): Boolean = synchronized(writerLock) {
        val active = currentFile
        if (active != null && sameFile(active, file)) {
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
        val active = currentExperimentFile
        val zipFile = File(experimentsDir(), "torsion_balance_export_${System.currentTimeMillis()}.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            experimentsDir().listFiles { f ->
                f.isFile && f.extension == "csv" && (active == null || !sameFile(active, f))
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
