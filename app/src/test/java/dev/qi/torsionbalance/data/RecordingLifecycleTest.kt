package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.AppMode
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class RecordingLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleResult(): TrackingResult = TrackingResult(
        frameIndex = 1,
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

    private fun recordTwoFramesWithOpenLed(recorder: ExperimentRecorder) {
        val ts0 = recorder.timestampMsForCapture(1_000_000_000L)
        val idx0 = recorder.noteProcessedFrame(ts0.timestampMs, 1_000_000_000L, true, true, LedEdge.ON, ts0.usedFallback)
        recorder.writeLedEdgeIfNeeded(ts0.timestampMs, idx0, true, LedEdge.ON, true, false)
        recorder.writeSample(sampleResult(), ts0.timestampMs, idx0, true)

        val ts1 = recorder.timestampMsForCapture(1_033_000_000L)
        val idx1 = recorder.noteProcessedFrame(ts1.timestampMs, 1_033_000_000L, true, true, LedEdge.NONE, ts1.usedFallback)
        recorder.writeSample(sampleResult(), ts1.timestampMs, idx1, true)
    }

    @Test
    fun activeCsv_protectedFromListDeleteAndExport_untilStopped() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)

        // First create a completed experiment.
        val doneFile = recorder.start("done")
        recordTwoFramesWithOpenLed(recorder)
        recorder.stop()
        assertFalse(recorder.isRecording)
        assertNull(recorder.currentExperimentFile)

        // Start a second active recording (use distinct name so filename never collides within 1s).
        val activeFile = recorder.start("active")
        recordTwoFramesWithOpenLed(recorder)

        assertTrue(recorder.isRecording)
        assertTrue(recorder.isActiveFile(activeFile))
        assertEquals(activeFile.canonicalFile, recorder.currentExperimentFile?.canonicalFile)

        // Active CSV must be excluded from listExperiments().
        val listedDuringRun = recorder.listExperiments().map { it.fileName }
        assertEquals(listOf(doneFile.name), listedDuringRun)

        // Active CSV must refuse deletion.
        assertFalse(recorder.deleteExperiment(activeFile))
        assertTrue(activeFile.exists())

        // Active CSV must be excluded from exportAllZip().
        val zipDuringRun = recorder.exportAllZip()
        ZipFile(zipDuringRun).use { zf ->
            val names = zf.entries().toList().map { it.name }
            assertEquals(listOf(doneFile.name), names)
        }

        // After stopping, the file is finalized with LED_SUMMARY and becomes listable/exportable/deletable.
        recorder.stop()
        assertFalse(recorder.isRecording)
        assertFalse(recorder.isActiveFile(activeFile))
        assertNull(recorder.currentExperimentFile)

        val activeText = activeFile.readText()
        assertTrue(activeText.contains(",LED_SUMMARY,"))

        val listedAfterStop = recorder.listExperiments().map { it.fileName }.toSet()
        assertEquals(setOf(doneFile.name, activeFile.name), listedAfterStop)

        val zipAfterStop = recorder.exportAllZip()
        ZipFile(zipAfterStop).use { zf ->
            val names = zf.entries().toList().map { it.name }.toSet()
            assertEquals(setOf(doneFile.name, activeFile.name), names)
        }

        assertTrue(recorder.deleteExperiment(activeFile))
        assertFalse(activeFile.exists())
    }

    @Test
    fun leavingRecordingModeAndOnCleared_closeRecorderWithLedSummaryRows() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        var afterStopCalls = 0
        val lifecycle = RecordingLifecycleController(
            isRecorderActive = { recorder.isRecording },
            stopRecorder = { recorder.stop() },
            onAfterStop = { afterStopCalls++ },
        )

        // Path 1: leaving RECORDING -> CALIBRATE (e.g., recalibrateDirection or startCalibration).
        val fileCal = recorder.start("leave_to_calibrate")
        recordTwoFramesWithOpenLed(recorder)
        assertTrue(lifecycle.ensureClosedForMode(AppMode.RECORDING, AppMode.CALIBRATE))
        assertFalse(recorder.isRecording)
        assertEquals(1, afterStopCalls)
        assertClosedWithSummary(fileCal)

        // Path 2: leaving RECORDING -> LIVE (e.g., resetCalibration).
        val fileReset = recorder.start("leave_to_live")
        recordTwoFramesWithOpenLed(recorder)
        assertTrue(lifecycle.ensureClosedForMode(AppMode.RECORDING, AppMode.LIVE))
        assertFalse(recorder.isRecording)
        assertEquals(2, afterStopCalls)
        assertClosedWithSummary(fileReset)

        // Path 3: ViewModel.onCleared while recording.
        val fileCleared = recorder.start("on_cleared")
        recordTwoFramesWithOpenLed(recorder)
        assertTrue(lifecycle.onCleared())
        assertFalse(recorder.isRecording)
        assertEquals(3, afterStopCalls)
        assertClosedWithSummary(fileCleared)

        // No-op when not recording.
        assertFalse(lifecycle.ensureClosedForMode(AppMode.LIVE, AppMode.CALIBRATE))
        assertFalse(lifecycle.onCleared())
        assertEquals(3, afterStopCalls)
    }

    @Test
    fun startingNewRecordingWhileOpen_closesPreviousWithLedSummaryRows() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val first = recorder.start("first")
        recordTwoFramesWithOpenLed(recorder)

        // Starting a new recording without an explicit stop() must still summarize the prior run.
        val second = recorder.start("second")
        assertTrue(recorder.isRecording)
        assertFalse(recorder.isActiveFile(first))
        assertTrue(recorder.isActiveFile(second))
        assertClosedWithSummary(first)

        recorder.stop()
    }

    private fun assertClosedWithSummary(csv: File) {
        val lines = csv.readLines()
        assertTrue("Expected record_stop LED_OFF row in ${csv.name}", lines.any { it.contains(",LED_OFF,record_stop,") })
        val summaryCount = lines.count { it.contains(",LED_SUMMARY,") }
        assertEquals("Expected 8 LED_SUMMARY rows in ${csv.name}", 8, summaryCount)
    }
}
