package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import dev.qi.torsionbalance.vision.LedEdge
import dev.qi.torsionbalance.vision.LedObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for Item 18 (A-H09):
 * - Detect capture gaps against the observed nominal frame period.
 * - Emit parser-safe CAPTURE_GAP event rows in the CSV.
 * - Mark LED holds that span a capture gap as uncertain on both LED_ON and LED_OFF rows
 *   and distinguish confirmed (gap-free) LED-on time from total raw hold time in LED_SUMMARY.
 */
class CaptureGapDetectorTest {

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
    fun normal30FpsAndSingleDroppedFrame_doNotTriggerCaptureGap() {
        val detector = CaptureGapDetector()
        // 20 smooth 30 fps frames, plus one single dropped frame (66 ms) and one 2-frame drop (100 ms).
        var ts = 0L
        for (i in 0 until 20) {
            assertNull("Unexpected gap at frame $i", detector.onFrame(ts))
            ts += 33L
        }
        assertEquals(33L, detector.estimatedPeriodMs())
        ts += 33L // 66 ms delta (1 dropped frame)
        assertNull(detector.onFrame(ts))
        ts += 100L // 100 ms delta (~2 dropped frames)
        assertNull(detector.onFrame(ts))
    }

    @Test
    fun gapThresholdAdaptsToObservedSlowFrameRate() {
        val detector = CaptureGapDetector()
        // 10 fps camera (100 ms period): threshold should adapt to 4 * 100 = 400 ms.
        var ts = 0L
        repeat(10) {
            assertNull(detector.onFrame(ts))
            ts += 100L
        }
        assertEquals(100L, detector.estimatedPeriodMs())
        assertEquals(400L, detector.gapThresholdMs())

        // 300 ms (3x period) is below 4x threshold at 10 fps.
        ts += 200L // total delta 300 ms from previous
        assertNull(detector.onFrame(ts))

        // 500 ms (5x period) IS a capture gap; it must not corrupt estimatedPeriodMs.
        val beforeGap = ts
        ts += 500L
        val gap = detector.onFrame(ts)
        assertNotNull(gap)
        assertEquals(beforeGap, gap!!.startTimestampMs)
        assertEquals(ts, gap.endTimestampMs)
        assertEquals(500L, gap.gapMs)
        assertEquals(100L, gap.expectedPeriodMs)
        assertEquals(100L, detector.estimatedPeriodMs())
    }

    @Test
    fun backgroundingDuringOpenLedHold_writesCaptureGapAndMarksBothEdgesUncertain() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        val started = recorder.startSession("h09_gap_during_hold")
        val baseNs = 10_000_000_000L

        fun send(timeMs: Long, ledOn: Boolean, edge: LedEdge) {
            val obs = LedObservation(
                mean = if (ledOn) 180.0 else 40.0,
                baseline = 40.0,
                delta = if (ledOn) 140.0 else 0.0,
                ledOn = ledOn,
                edge = edge,
            )
            val r = recorder.recordFrame(
                expectedSessionId = started.sessionId,
                captureNs = baseNs + timeMs * 1_000_000L,
                result = res,
                ledLogging = true,
                ledObs = obs,
                camera = null,
                shouldEmitSample = { true },
            )
            assertTrue(r.recorded)
        }

        // Establish steady 30 fps cadence and one clean 200 ms hold (frames 1..7).
        send(0L, false, LedEdge.NONE)
        send(33L, true, LedEdge.ON)
        send(66L, true, LedEdge.NONE)
        send(100L, true, LedEdge.NONE)
        send(133L, true, LedEdge.NONE)
        send(166L, true, LedEdge.NONE)
        send(200L, true, LedEdge.NONE)
        send(233L, false, LedEdge.OFF) // clean 200 ms hold
        send(266L, false, LedEdge.NONE)

        // Second hold starts at 300 ms, stays on at 333 ms, then app is backgrounded for 5 seconds.
        send(300L, true, LedEdge.ON)
        send(333L, true, LedEdge.NONE)
        // App resumes at 5333 ms with LED now OFF (unobserved OFF during backgrounding).
        send(5333L, false, LedEdge.OFF)
        send(5366L, false, LedEdge.NONE)

        recorder.stop()

        val lines = started.file.readLines()
            .filter { !it.startsWith("#") && it != ExperimentCsvFormat.HEADER }
        lines.forEach { line ->
            val cols = line.split(",")
            assertEquals("Every row must keep 27 columns: $line", ExperimentCsvFormat.COLUMN_COUNT, cols.size)
            assertFalse("Event note must not contain commas: ${cols[10]}", cols[10].contains(","))
        }

        val rows = lines.map { it.split(",") }
        val gapRows = rows.filter { it[1] == "event" && it[9] == "CAPTURE_GAP" }
        assertEquals(1, gapRows.size)
        assertEquals("5333", gapRows[0][0])
        assertTrue(gapRows[0][10].contains("gap_ms=5000"))
        assertTrue(gapRows[0][10].contains("expected_period_ms=33"))
        assertTrue(gapRows[0][10].contains("open_led_hold=true"))

        val ledOnRows = rows.filter { it[1] == "event" && it[9] == "LED_ON" }
        val ledOffRows = rows.filter { it[1] == "event" && it[9] == "LED_OFF" }
        assertEquals(2, ledOnRows.size)
        assertEquals(2, ledOffRows.size)

        // Hold 1 (clean 200 ms) must NOT be marked uncertain.
        assertFalse(ledOnRows[0][10].contains("uncertain_capture_gap=true"))
        assertFalse(ledOffRows[0][10].contains("uncertain_capture_gap=true"))

        // Hold 2 (spanned 5 s gap) MUST be marked uncertain on both LED_ON (via rewrite) and LED_OFF.
        assertTrue("LED_ON for gap-spanning hold must be annotated", ledOnRows[1][10].contains("uncertain_capture_gap=true"))
        assertTrue("LED_OFF for gap-spanning hold must be annotated", ledOffRows[1][10].contains("uncertain_capture_gap=true"))

        // Summary must report capture gap count, total gap ms, uncertain hold count, and confirmed LED-on ms.
        val summary = rows.filter { it[1] == "event" && it[9] == "LED_SUMMARY" }
            .associate {
                val parts = it[10].split("=", limit = 2)
                parts[0] to parts[1]
            }
        assertEquals("2", summary["press_count"])
        assertEquals("5233", summary["total_led_on_ms"]) // 200 + 5033
        assertEquals("200", summary["confirmed_led_on_ms"]) // only the uninterrupted hold
        assertEquals("1", summary["capture_gaps"])
        assertEquals("5000", summary["total_capture_gap_ms"])
        assertEquals("1", summary["uncertain_gap_holds"])
    }

    @Test
    fun captureGapWhileLedOff_recordsGapEventWithoutMarkingHoldsUncertain() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        val started = recorder.startSession("h09_gap_while_off")
        val baseNs = 20_000_000_000L

        fun send(timeMs: Long, ledOn: Boolean, edge: LedEdge) {
            val obs = LedObservation(
                mean = if (ledOn) 180.0 else 40.0,
                baseline = 40.0,
                delta = if (ledOn) 140.0 else 0.0,
                ledOn = ledOn,
                edge = edge,
            )
            recorder.recordFrame(
                expectedSessionId = started.sessionId,
                captureNs = baseNs + timeMs * 1_000_000L,
                result = res,
                ledLogging = true,
                ledObs = obs,
                camera = null,
                shouldEmitSample = { true },
            )
        }

        send(0L, false, LedEdge.NONE)
        send(33L, false, LedEdge.NONE)
        send(66L, false, LedEdge.NONE)
        // 2-second gap while LED is OFF.
        send(2066L, false, LedEdge.NONE)
        // Clean 100 ms hold after returning.
        send(2100L, true, LedEdge.ON)
        send(2133L, true, LedEdge.NONE)
        send(2166L, true, LedEdge.NONE)
        send(2200L, false, LedEdge.OFF)

        recorder.stop()

        val rows = started.file.readLines()
            .filter { !it.startsWith("#") && it != ExperimentCsvFormat.HEADER }
            .map { it.split(",") }

        val gapRows = rows.filter { it[1] == "event" && it[9] == "CAPTURE_GAP" }
        assertEquals(1, gapRows.size)
        assertTrue(gapRows[0][10].contains("gap_ms=2000"))
        assertTrue(gapRows[0][10].contains("open_led_hold=false"))

        val ledRows = rows.filter { it[1] == "event" && (it[9] == "LED_ON" || it[9] == "LED_OFF") }
        assertTrue(ledRows.none { it[10].contains("uncertain_capture_gap=true") })

        val summary = rows.filter { it[1] == "event" && it[9] == "LED_SUMMARY" }
            .associate {
                val parts = it[10].split("=", limit = 2)
                parts[0] to parts[1]
            }
        assertEquals("1", summary["capture_gaps"])
        assertEquals("2000", summary["total_capture_gap_ms"])
        assertEquals("0", summary["uncertain_gap_holds"])
        assertEquals("100", summary["total_led_on_ms"])
        assertEquals("100", summary["confirmed_led_on_ms"])
    }

    @Test
    fun openHoldSpanningGapAndClosedAtRecordStop_marksBothEdgesUncertain() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        val res = sampleResult()
        val started = recorder.startSession("h09_gap_open_at_stop")
        val baseNs = 30_000_000_000L

        fun send(timeMs: Long, ledOn: Boolean, edge: LedEdge) {
            val obs = LedObservation(
                mean = if (ledOn) 180.0 else 40.0,
                baseline = 40.0,
                delta = if (ledOn) 140.0 else 0.0,
                ledOn = ledOn,
                edge = edge,
            )
            recorder.recordFrame(
                expectedSessionId = started.sessionId,
                captureNs = baseNs + timeMs * 1_000_000L,
                result = res,
                ledLogging = true,
                ledObs = obs,
                camera = null,
                shouldEmitSample = { true },
            )
        }

        send(0L, false, LedEdge.NONE)
        send(33L, true, LedEdge.ON)
        send(66L, true, LedEdge.NONE)
        // 3-second gap; LED still ON on resume, then user taps Stop.
        send(3066L, true, LedEdge.NONE)
        recorder.stop()

        val rows = started.file.readLines()
            .filter { !it.startsWith("#") && it != ExperimentCsvFormat.HEADER }
            .map { it.split(",") }

        val ledOn = rows.single { it[1] == "event" && it[9] == "LED_ON" }
        val ledOff = rows.single { it[1] == "event" && it[9] == "LED_OFF" }
        assertTrue(ledOn[10].contains("uncertain_capture_gap=true"))
        assertTrue(ledOff[10].contains("record_stop"))
        assertTrue(ledOff[10].contains("uncertain_capture_gap=true"))
    }
}
