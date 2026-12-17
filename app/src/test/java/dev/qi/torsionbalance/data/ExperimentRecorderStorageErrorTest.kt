package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.AppMode
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fault-injection regression tests for Item 19 (M17):
 * - Report summary-write, flush, and close errors during stop() instead of swallowing them.
 * - Report mid-run sample and MARK write errors without crashing frame processing, while
 *   preserving the partial recording on disk.
 * - Reject start when storage is unavailable or header writing fails without leaking state.
 * - RecordingLifecycleController propagates StopRecordingResult so the UI does not show
 *   "Recording stopped" for an incomplete file.
 */
class ExperimentRecorderStorageErrorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleResult(): TrackingResult = TrackingResult(
        frameIndex = 0,
        timestampMs = 0,
        arm = MarkerDetection(true, 400f, 200f),
        reference = MarkerDetection(true, 150f, 200f),
        xRelPx = 250.0,
        yRelPx = 0.0,
        displacementMmRaw = 0.1,
        displacementMmFilt = 0.1,
        angleRad = 0.001,
        flags = TrackingFlags.OK,
        imageWidth = 640,
        imageHeight = 360,
    )

    @Test
    fun stop_summaryWriteFailure_propagatesErrorClosesWriterAndReportsIncompleteStatus() = runBlocking {
        val closed = AtomicBoolean(false)
        val failNextWrite = AtomicBoolean(false)
        val recorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = tempFolder.root,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun write(str: String) {
                        if (failNextWrite.get()) throw IOException("ENOSPC during LED_SUMMARY")
                        super.write(str)
                    }

                    override fun close() {
                        closed.set(true)
                        super.close()
                    }
                }
            },
        )
        val started = recorder.startSession("m17_summary_fail")
        val rec = recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_000_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertTrue(rec.recorded)

        failNextWrite.set(true)
        val lifecycle = RecordingLifecycleController(
            isRecorderActive = { recorder.isRecording },
            stopRecorder = { recorder.stop() },
        )
        val outcome = lifecycle.stopForModeAsync(AppMode.RECORDING, AppMode.LIVE)

        assertTrue(outcome.stopped)
        assertTrue("Writer must still be closed on summary failure", closed.get())
        assertFalse(recorder.isRecording)
        assertNull(recorder.currentExperimentFile)
        val stopRes = outcome.result
        assertNotNull(stopRes)
        assertFalse(stopRes!!.isSuccess)
        assertTrue(stopRes.error!!.message!!.contains("ENOSPC during LED_SUMMARY"))
        assertFalse(
            "UI status must not claim clean 'Recording stopped'",
            outcome.statusMessage() == "Recording stopped",
        )
        assertTrue(outcome.statusMessage().contains("Recording incomplete"))
    }

    @Test
    fun stop_flushFailure_propagatesErrorAndStillClosesWriter() {
        val closed = AtomicBoolean(false)
        val failFlush = AtomicBoolean(false)
        val recorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = tempFolder.root,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun flush() {
                        if (failFlush.get()) throw IOException("Simulated flush I/O failure")
                        super.flush()
                    }

                    override fun close() {
                        closed.set(true)
                        super.close()
                    }
                }
            },
        )
        val started = recorder.startSession("m17_flush_fail")
        recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_000_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )

        failFlush.set(true)
        val stopResult = recorder.stop()

        assertTrue("Writer must still be closed even if flush fails", closed.get())
        assertFalse(recorder.isRecording)
        assertFalse(stopResult.isSuccess)
        assertNotNull(stopResult.error)
        assertTrue(stopResult.error!!.message!!.contains("Simulated flush I/O failure"))
        assertTrue(StopOutcome(true, stopResult).statusMessage().contains("Simulated flush I/O failure"))
    }

    @Test
    fun stop_closeFailure_propagatesErrorAndClearsRecordingState() {
        val recorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = tempFolder.root,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun close() {
                        super.close()
                        throw IOException("Simulated close failure")
                    }
                }
            },
        )
        val started = recorder.startSession("m17_close_fail")
        recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_000_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )

        val stopResult = recorder.stop()

        assertFalse(recorder.isRecording)
        assertNull(recorder.currentExperimentFile)
        assertFalse(stopResult.isSuccess)
        assertTrue(stopResult.error!!.message!!.contains("Simulated close failure"))
    }

    @Test
    fun midRunSampleWriteFailure_preservesPartialFileAndReportsErrorWithoutCrashingAnalyzer() {
        val failWrites = AtomicBoolean(false)
        val recorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = tempFolder.root,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun write(str: String) {
                        if (failWrites.get()) throw IOException("Disk full mid-recording")
                        super.write(str)
                    }
                }
            },
        )
        val started = recorder.startSession("m17_midrun_fail")
        val first = recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_000_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertTrue(first.recorded)
        assertNull(first.writeError)

        // Inject write error on the second frame.
        failWrites.set(true)
        val second = recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_033_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )

        assertFalse(second.recorded)
        assertNotNull("recordFrame must report storage error instead of throwing", second.writeError)
        assertTrue(second.writeError!!.message!!.contains("Disk full mid-recording"))
        assertFalse("Recording must stop cleanly after storage error", recorder.isRecording)
        assertNull(recorder.currentExperimentFile)

        // Partial file on disk must be preserved with header and the earlier sample row.
        assertTrue("Partial CSV must remain on disk", started.file.exists())
        val content = started.file.readText()
        assertTrue(content.contains(ExperimentCsvFormat.HEADER))
        assertTrue(content.contains("0,sample,"))

        // Even if stop() is called later, it must report the mid-run write error rather than success.
        val stopResult = recorder.stop()
        assertFalse(stopResult.isSuccess)
        assertTrue(stopResult.error!!.message!!.contains("Disk full mid-recording"))
    }

    @Test
    fun midRunMarkWriteFailure_reportsErrorAndStopsCleanly() {
        val failWrites = AtomicBoolean(false)
        val recorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = tempFolder.root,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun write(str: String) {
                        if (failWrites.get()) throw IOException("Storage disconnected on MARK")
                        super.write(str)
                    }
                }
            },
        )
        val started = recorder.startSession("m17_mark_fail")
        recorder.recordFrame(
            expectedSessionId = started.sessionId,
            captureNs = 1_000_000_000L,
            result = sampleResult(),
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )

        failWrites.set(true)
        assertFalse(recorder.writeMark("boom"))
        assertFalse(recorder.isRecording)
        assertNotNull(recorder.lastError)
        assertTrue(recorder.lastError!!.message!!.contains("Storage disconnected on MARK"))
        assertTrue(started.file.exists())
    }

    @Test
    fun startSession_unavailableStorageOrHeaderFailure_throwsAndLeavesNoActiveStateOrEmptyFile() {
        // Case 1: path is a regular file rather than a writable directory.
        val blockerFile = tempFolder.newFile("not_a_dir")
        val badDirRecorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = blockerFile,
        )
        try {
            badDirRecorder.startSession("m17_bad_dir")
            fail("Expected IOException for non-directory experimentsDir")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not writable"))
        }
        assertFalse(badDirRecorder.isRecording)
        assertNull(badDirRecorder.currentExperimentFile)
        assertNotNull(badDirRecorder.lastError)

        // Case 2: writer fails while writing preamble/header.
        val headerDir = tempFolder.newFolder("header_fail")
        val badHeaderRecorder = ExperimentRecorder(
            context = Application(),
            experimentsDirOverride = headerDir,
            writerFactory = { file ->
                object : BufferedWriter(FileWriter(file)) {
                    override fun write(str: String) {
                        throw IOException("Header write failed")
                    }
                }
            },
        )
        try {
            badHeaderRecorder.startSession("m17_header_fail")
            fail("Expected IOException when header write fails")
        } catch (e: IOException) {
            assertEquals("Header write failed", e.message)
        }
        assertFalse(badHeaderRecorder.isRecording)
        assertNull(badHeaderRecorder.currentExperimentFile)
        assertEquals(0, headerDir.listFiles()?.size ?: 0)
    }
}
