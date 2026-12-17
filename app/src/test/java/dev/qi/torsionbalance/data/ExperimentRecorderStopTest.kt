package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.AppMode
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ExperimentRecorderStopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleResult(): TrackingResult = TrackingResult(
        frameIndex = 0,
        timestampMs = 0,
        arm = MarkerDetection(true, 842.31f, 412.07f),
        reference = MarkerDetection(true, 120.05f, 408.91f),
        xRelPx = 722.26,
        yRelPx = 3.16,
        displacementMmRaw = 0.0123,
        displacementMmFilt = 0.0123,
        angleRad = 0.0001,
        flags = TrackingFlags.OK,
        imageWidth = 720,
        imageHeight = 1280,
    )

    @Test
    fun stop_suspiciousHoldRewrite_producesIdenticalAnnotationsAndNoTempFiles() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val csv = recorder.start("mixed_holds")
        val res = sampleResult()

        // Frame 0: normal short hold starts at 0 ms, ends at 500 ms (NOT suspicious).
        recordFrame(recorder, res, tsMs = 0L, ledOn = true, edge = LedEdge.ON, isFirst = true)
        recordFrame(recorder, res, tsMs = 500L, ledOn = false, edge = LedEdge.OFF, isFirst = false)

        // Frame 2: suspicious hold starts at 1000 ms, ends at 35_000 ms (34 s >= 30 s).
        recordFrame(recorder, res, tsMs = 1_000L, ledOn = true, edge = LedEdge.ON, isFirst = false)
        recordFrame(recorder, res, tsMs = 35_000L, ledOn = false, edge = LedEdge.OFF, isFirst = false)

        // Frame 4: second suspicious hold starts at 40_000 ms and stays open until stop at 80_000 ms.
        recordFrame(recorder, res, tsMs = 40_000L, ledOn = true, edge = LedEdge.ON, isFirst = false)
        recordFrame(recorder, res, tsMs = 80_000L, ledOn = true, edge = LedEdge.NONE, isFirst = false)

        recorder.stop()

        val lines = csv.readLines()
        val ledOnLines = lines.filter { it.contains(",event,") && it.contains(",LED_ON,") }
        val ledOffLines = lines.filter { it.contains(",event,") && it.contains(",LED_OFF,") }

        assertEquals(3, ledOnLines.size)
        assertEquals(3, ledOffLines.size)

        // Hold 1 (500 ms) must NOT be annotated suspicious.
        assertFalse(ledOnLines[0].contains("suspicious_long_hold=true"))
        assertFalse(ledOffLines[0].contains("suspicious_long_hold=true"))

        // Hold 2 (34 s) must have both ON and OFF annotated.
        assertTrue(ledOnLines[1].contains("suspicious_long_hold=true"))
        assertTrue(ledOffLines[1].contains("suspicious_long_hold=true"))

        // Hold 3 (40 s, closed at stop) must have ON annotated and OFF with record_stop + suspicious.
        assertTrue(ledOnLines[2].contains("suspicious_long_hold=true"))
        assertTrue(ledOffLines[2].contains("record_stop suspicious_long_hold=true"))

        // Summary must report 2 suspicious holds.
        assertTrue(lines.any { it.contains(",LED_SUMMARY,suspicious_long_holds=2,") })

        // Verify idempotency against in-memory TriggerSummaryFormat.annotateEdgeNotes.
        val edges = listOf(
            LedEdgeRecord(1_000L, 2L, on = true, suspiciousLongHold = true),
            LedEdgeRecord(35_000L, 3L, on = false, suspiciousLongHold = true),
            LedEdgeRecord(40_000L, 4L, on = true, suspiciousLongHold = true),
            LedEdgeRecord(80_000L, 5L, on = false, suspiciousLongHold = true),
        )
        assertEquals(lines, TriggerSummaryFormat.annotateEdgeNotes(lines, edges))

        // No temp files left behind.
        val leftovers = tempFolder.root.listFiles()?.filter { it.extension == "tmp" } ?: emptyList()
        assertTrue("Unexpected leftover temp files: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun atomicRewrite_failureMidStream_preservesOriginalCsvAndDeletesTempFile() {
        val csv = tempFolder.newFile("experiment.csv")
        val originalLines = listOf(
            "# sign_multiplier=+1",
            ExperimentCsvFormat.HEADER,
            ExperimentCsvFormat.eventRow(1000L, "LED_ON", "", 10L, true),
            ExperimentCsvFormat.sampleRow(1000L, sampleResult(), 10L, true),
            ExperimentCsvFormat.sampleRow(1033L, sampleResult(), 11L, true),
            ExperimentCsvFormat.eventRow(40_000L, "LED_OFF", "record_stop suspicious_long_hold=true", 12L, false),
        )
        val originalContent = originalLines.joinToString("\n") + "\n"
        csv.writeText(originalContent)

        val suspiciousEdges = listOf(
            LedEdgeRecord(1000L, 10L, on = true, suspiciousLongHold = true),
            LedEdgeRecord(40_000L, 12L, on = false, suspiciousLongHold = true),
        )

        try {
            rewriteCsvWithSuspiciousNotesAtomically(csv, suspiciousEdges) { lineIndex, _ ->
                if (lineIndex == 3L) {
                    throw IOException("Simulated disk full mid-rewrite")
                }
            }
            fail("Expected simulated IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("Simulated disk full"))
        }

        // Original CSV must be completely untouched (never truncated).
        assertEquals(originalContent, csv.readText())

        // Temp file must have been deleted in finally.
        val leftovers = tempFolder.root.listFiles()?.filter { it.name != csv.name } ?: emptyList()
        assertTrue("Expected no leftover temp files, found: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun stop_largeSuspiciousHoldFile_streamsCleanlyAndLeavesNoTempFiles() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val csv = recorder.start("c2_large")
        val res = sampleResult()
        val rowCount = 100_000 // ~11 MB, >55 minutes at 30 fps (>30 s suspicious hold)

        for (i in 0 until rowCount) {
            val ts = i * 1000L / 30
            val on = i >= 100
            val edge = if (i == 100) LedEdge.ON else LedEdge.NONE
            val idx = recorder.noteProcessedFrame(ts, ts * 1_000_000L + 1L, true, on, edge, false)
            if (edge == LedEdge.ON) {
                recorder.writeLedEdgeIfNeeded(ts, idx, true, edge, false, false)
            }
            recorder.writeSample(res, ts, idx, on, null)
        }

        recorder.stop()

        var samples = 0
        var summaryRows = 0
        var annotatedOnFound = false
        var annotatedOffFound = false
        csv.bufferedReader().useLines { seq ->
            seq.forEach { line ->
                if (line.contains(",sample,")) samples++
                if (line.contains(",LED_SUMMARY,")) summaryRows++
                if (line.contains(",LED_ON,suspicious_long_hold=true,")) annotatedOnFound = true
                if (line.contains(",LED_OFF,record_stop suspicious_long_hold=true,")) annotatedOffFound = true
            }
        }

        assertEquals(rowCount, samples)
        assertEquals(8, summaryRows)
        assertTrue("Expected LED_ON row to be annotated", annotatedOnFound)
        assertTrue("Expected LED_OFF record_stop row to be annotated", annotatedOffFound)

        val leftovers = tempFolder.root.listFiles()?.filter { it.extension == "tmp" } ?: emptyList()
        assertTrue("Unexpected leftover temp files: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun asyncStop_runsOnIoDispatcherOffCallerThread_andCoalescesConcurrentCalls() = runBlocking {
        val callerThreadId = Thread.currentThread().id
        val stopThreadId = AtomicLong(-1L)
        val stopCalls = AtomicInteger(0)
        val prepareCalls = AtomicInteger(0)
        val enteredStop = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)

        val lifecycle = RecordingLifecycleController(
            isRecorderActive = { true },
            stopRecorder = {
                stopCalls.incrementAndGet()
                stopThreadId.set(Thread.currentThread().id)
                enteredStop.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
            },
            onPrepareStop = { prepareCalls.incrementAndGet() },
            ioDispatcher = Dispatchers.IO,
        )

        val firstStop = async(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.ensureClosedForModeAsync(AppMode.RECORDING, AppMode.LIVE)
        }
        // onPrepareStop runs immediately before dispatching IO work.
        assertTrue(lifecycle.isStopping)
        assertEquals(1, prepareCalls.get())
        assertTrue("Expected stop to begin on IO thread", enteredStop.await(5, TimeUnit.SECONDS))

        // Duplicate concurrent stop must coalesce and return false immediately.
        val secondStopResult = lifecycle.ensureClosedForModeAsync(AppMode.RECORDING, AppMode.LIVE)
        assertFalse(secondStopResult)

        allowFinish.countDown()
        assertTrue(firstStop.await())
        assertFalse(lifecycle.isStopping)
        assertEquals(1, stopCalls.get())
        assertNotEquals("stopRecorder must run off the caller thread", callerThreadId, stopThreadId.get())
    }

    private fun recordFrame(
        recorder: ExperimentRecorder,
        res: TrackingResult,
        tsMs: Long,
        ledOn: Boolean,
        edge: LedEdge,
        isFirst: Boolean,
    ) {
        val hadOpen = recorder.hasOpenHold()
        val idx = recorder.noteProcessedFrame(tsMs, tsMs * 1_000_000L + 1L, true, ledOn, edge, false)
        recorder.writeLedEdgeIfNeeded(tsMs, idx, ledOn, edge, isFirst, hadOpen)
        recorder.writeSample(res, tsMs, idx, ledOn, null)
    }
}
