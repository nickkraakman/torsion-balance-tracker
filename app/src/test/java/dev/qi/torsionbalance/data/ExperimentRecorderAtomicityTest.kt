package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.CaptureFrameMetadata
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import dev.qi.torsionbalance.vision.LedObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for Item 17 (M4 / M10):
 * - A frame arriving before the active recording session is published (or carrying a stale session ID)
 *   must not set the capture-clock origin or leak into the recording.
 * - Per-frame recording (timestamp, accumulator, LED edges, camera lock-drop, sample row) is one
 *   atomic operation serialized with Start, Stop, and MARK.
 * - MARK must atomically pair timestamp_ms, frame_index, and led_on from the same frame.
 */
class ExperimentRecorderAtomicityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleResult(): TrackingResult = TrackingResult(
        frameIndex = 0,
        timestampMs = 0,
        arm = MarkerDetection(true, 400f, 200f),
        reference = MarkerDetection(true, 150f, 200f),
        xRelPx = 250.0,
        yRelPx = 0.0,
        displacementMmRaw = 0.12,
        displacementMmFilt = 0.12,
        angleRad = 0.0012,
        flags = TrackingFlags.OK,
        imageWidth = 640,
        imageHeight = 360,
    )

    @Test
    fun skippedPreSessionOrStaleSessionFrames_doNotAdvanceClockOriginOrLeakSamples() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        val bootNs = 10_000_000_000L

        val session1 = recorder.startSession("m4_session1")

        // Simulate a frame that read no active session (sessionId = 0) between recorder.start() and mode switch.
        val skippedPre = recorder.recordFrame(
            expectedSessionId = 0L,
            captureNs = bootNs,
            result = res,
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertFalse(skippedPre.recorded)

        // First real frame of session 1 must still anchor timestamp_ms = 0 at frame_index = 0.
        val first = recorder.recordFrame(
            expectedSessionId = session1.sessionId,
            captureNs = bootNs + 33_000_000L,
            result = res,
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertTrue(first.recorded)
        assertTrue(first.sampleWritten)
        assertEquals(0L, first.timestampMs)
        assertEquals(0L, first.frameIndex)
        assertEquals(1, first.sampleCount)

        // Stop session 1 and start session 2.
        recorder.stop()
        val session2 = recorder.startSession("m4_session2")
        assertTrue(session2.sessionId > session1.sessionId)

        // A stale in-flight frame from session 1 must be rejected without touching session 2's clock.
        val stale = recorder.recordFrame(
            expectedSessionId = session1.sessionId,
            captureNs = bootNs + 66_000_000L,
            result = res,
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertFalse(stale.recorded)

        // First real frame of session 2 must start cleanly at timestamp_ms = 0, frame_index = 0.
        val secondFirst = recorder.recordFrame(
            expectedSessionId = session2.sessionId,
            captureNs = bootNs + 133_000_000L,
            result = res,
            ledLogging = false,
            ledObs = null,
            camera = null,
            shouldEmitSample = { true },
        )
        assertTrue(secondFirst.recorded)
        assertEquals(0L, secondFirst.timestampMs)
        assertEquals(0L, secondFirst.frameIndex)
        assertEquals(1, secondFirst.sampleCount)

        recorder.stop()

        val s1Samples = session1.file.readLines().filter { it.contains(",sample,") }
        assertEquals(1, s1Samples.size)
        assertTrue(s1Samples[0].startsWith("0,sample,"))

        val s2Samples = session2.file.readLines().filter { it.contains(",sample,") }
        assertEquals(1, s2Samples.size)
        assertTrue(s2Samples[0].startsWith("0,sample,"))
    }

    @Test
    fun concurrentStopDuringPerFrameRecording_neverSplitsFrameRowsFromSummary() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        val lockedMeta = CaptureFrameMetadata(
            sensorTimestampNs = 1L,
            exposureTimeNs = 10_000_000L,
            iso = 100,
            aeMode = 0,
            aeLock = true,
            awbLock = true,
        )
        val unlockedMeta = lockedMeta.copy(aeMode = 1, aeLock = false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            for (trial in 0 until 25) {
                val started = recorder.startSession("m10_stop_$trial", camera = lockedMeta)
                val keepSending = AtomicBoolean(true)
                val startedFrames = CountDownLatch(1)
                val workerError = AtomicReference<Throwable?>(null)

                val future = executor.submit {
                    try {
                        var i = 0L
                        val baseNs = 5_000_000_000L + trial * 100_000_000_000L
                        while (keepSending.get() && i < 2000L) {
                            val ledOn = (i % 4L) in 1L..2L
                            val edge = when (i % 4L) {
                                1L -> LedEdge.ON
                                3L -> LedEdge.OFF
                                else -> LedEdge.NONE
                            }
                            val obs = LedObservation(
                                mean = if (ledOn) 150.0 else 50.0,
                                baseline = 50.0,
                                delta = if (ledOn) 100.0 else 0.0,
                                ledOn = ledOn,
                                edge = edge,
                            )
                            val cam = if (i == 5L) unlockedMeta else lockedMeta
                            val r = recorder.recordFrame(
                                expectedSessionId = started.sessionId,
                                captureNs = baseNs + i * 33_000_000L,
                                result = res,
                                ledLogging = true,
                                ledObs = obs,
                                camera = cam,
                                shouldEmitSample = { true },
                            )
                            if (i == 0L) startedFrames.countDown()
                            if (!r.recorded) break
                            i++
                        }
                    } catch (t: Throwable) {
                        workerError.set(t)
                    }
                }

                startedFrames.await(2, TimeUnit.SECONDS)
                // Let a few frames run, then stop concurrently while analyzer is mid-loop.
                Thread.yield()
                recorder.stop()
                keepSending.set(false)
                future.get(5, TimeUnit.SECONDS)
                workerError.get()?.let { throw AssertionError("Worker threw on trial $trial", it) }

                assertAtomicCsvInvariants(started.file, trial)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentMarkDuringFrameRecording_alwaysPairsTimestampFrameIndexAndLedStateAtomically() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        assertFalse("writeMark before start must return false", recorder.writeMark("before_start"))

        val started = recorder.startSession("m10_mark")
        val done = AtomicBoolean(false)
        val markThreadError = AtomicReference<Throwable?>(null)
        val frameCount = 500L
        val stepMs = 100L
        val baseNs = 20_000_000_000L

        val markThread = Thread {
            try {
                var n = 0
                while (!done.get() && n < 400) {
                    recorder.writeMark("m_$n")
                    n++
                    if (n % 5 == 0) Thread.yield()
                }
            } catch (t: Throwable) {
                markThreadError.set(t)
            }
        }
        markThread.start()

        for (i in 0 until frameCount) {
            val ledOn = (i % 2L) == 1L
            val edge = if (ledOn) LedEdge.ON else if (i > 0L) LedEdge.OFF else LedEdge.NONE
            val obs = LedObservation(
                mean = if (ledOn) 160.0 else 40.0,
                baseline = 40.0,
                delta = if (ledOn) 120.0 else 0.0,
                ledOn = ledOn,
                edge = edge,
            )
            val rec = recorder.recordFrame(
                expectedSessionId = started.sessionId,
                captureNs = baseNs + i * stepMs * 1_000_000L,
                result = res,
                ledLogging = true,
                ledObs = obs,
                camera = null,
                shouldEmitSample = { true },
            )
            assertTrue(rec.recorded)
            assertEquals(i * stepMs, rec.timestampMs)
            assertEquals(i, rec.frameIndex)
            if (i % 3L == 0L) Thread.yield()
        }

        done.set(true)
        markThread.join(5_000)
        markThreadError.get()?.let { throw AssertionError("Mark thread failed", it) }

        recorder.stop()
        assertFalse("writeMark after stop must return false", recorder.writeMark("after_stop"))

        val syncRows = started.file.readLines()
            .filter { !it.startsWith("#") && it != ExperimentCsvFormat.HEADER }
            .map { it.split(",") }
            .filter { it[1] == "event" && it[9] == "SYNC" }

        assertTrue("Expected concurrent SYNC marks to be written", syncRows.isNotEmpty())
        for (cols in syncRows) {
            val ts = cols[0].toLong()
            val idx = cols[11].toLong()
            val ledCell = cols[12]
            // Every frame i has timestamp_ms = i * 100 ms; if MARK happened before frame 0, ts=0, idx=0, led="".
            assertEquals(
                "MARK paired wrong timestamp $ts with frame_index $idx (row=${cols.joinToString(",")})",
                idx * stepMs,
                ts,
            )
            if (ledCell.isNotEmpty()) {
                val expectedLed = if ((idx % 2L) == 1L) "1" else "0"
                assertEquals(
                    "MARK paired wrong led_on=$ledCell with frame_index=$idx",
                    expectedLed,
                    ledCell,
                )
            }
        }
    }

    private fun assertAtomicCsvInvariants(csv: File, trial: Int) {
        val dataRows = csv.readLines()
            .filter { !it.startsWith("#") && it != ExperimentCsvFormat.HEADER }
            .map { it.split(",") }

        val sampleRows = dataRows.filter { it[1] == "sample" }
        val eventRows = dataRows.filter { it[1] == "event" }
        val ledOnRows = eventRows.filter { it[9] == "LED_ON" }
        val ledOffRows = eventRows.filter { it[9] == "LED_OFF" }
        val summaryMap = eventRows
            .filter { it[9] == "LED_SUMMARY" }
            .associate {
                val parts = it[10].split("=", limit = 2)
                parts[0] to parts[1]
            }

        assertEquals("Trial $trial missing LED_SUMMARY rows", 8, summaryMap.size)
        val processedFrames = summaryMap.getValue("processed_frames").toInt()
        val pressCount = summaryMap.getValue("press_count").toInt()

        // Every processed frame with LED logging enabled must have a sample row (never split by Stop).
        assertEquals("Trial $trial processed_frames != sample row count", processedFrames, sampleRows.size)
        // Frame indices must be contiguous 0 until processedFrames, with frame 0 at timestamp 0.
        if (sampleRows.isNotEmpty()) {
            assertEquals("Trial $trial frame 0 must start at 0 ms", 0L, sampleRows[0][0].toLong())
        }
        sampleRows.forEachIndexed { expectedIdx, cols ->
            assertEquals("Trial $trial non-contiguous sample frame_index", expectedIdx.toLong(), cols[11].toLong())
        }

        // Every ON edge counted in LED_SUMMARY must have been written as LED_ON and closed with LED_OFF.
        assertEquals("Trial $trial press_count != LED_ON row count", pressCount, ledOnRows.size)
        assertEquals("Trial $trial LED_ON count != LED_OFF count", ledOnRows.size, ledOffRows.size)

        // Every LED_ON / AE_UNLOCKED event row must match a written sample row's (timestamp_ms, frame_index).
        val sampleByFrame = sampleRows.associate { it[11].toLong() to it[0].toLong() }
        for (row in ledOnRows + eventRows.filter { it[9] == "AE_UNLOCKED" }) {
            val frameIdx = row[11].toLong()
            val ts = row[0].toLong()
            assertEquals(
                "Trial $trial event ${row[9]} at frame $frameIdx has no matching sample row",
                sampleByFrame[frameIdx],
                ts,
            )
        }
    }
}
