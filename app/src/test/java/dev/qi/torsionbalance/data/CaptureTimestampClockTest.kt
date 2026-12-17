package dev.qi.torsionbalance.data

import android.app.Application
import dev.qi.torsionbalance.vision.LedEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureTimestampClockTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun missingFirstTimestamp_doesNotJumpByDeviceUptime() {
        val clock = CaptureTimestampClock()
        val boot = 5L * 3600 * 1_000_000_000L // 5 hours uptime

        val t0 = clock.nextTimestamp(0L)
        val t1 = clock.nextTimestamp(boot + 33_000_000L)
        val t2 = clock.nextTimestamp(boot + 66_000_000L)

        assertTrue(t0.usedFallback)
        assertFalse(t1.usedFallback)
        assertFalse(t2.usedFallback)
        assertEquals(listOf(0L, 33L, 66L), listOf(t0.timestampMs, t1.timestampMs, t2.timestampMs))
    }

    @Test
    fun multipleLeadingMissingTimestamps_anchorSmoothlyToFirstValid() {
        val clock = CaptureTimestampClock()
        val boot = 3L * 3600 * 1_000_000_000L

        val seq = listOf(0L, -1L, 0L, boot + 99_000_000L, boot + 132_000_000L)
        val out = seq.map { clock.nextTimestamp(it).timestampMs }

        assertEquals(listOf(0L, 33L, 66L, 99L, 132L), out)
    }

    @Test
    fun sixtyFpsMidRunFallback_followsObservedFramePeriod() {
        val clock = CaptureTimestampClock()
        val boot = 5L * 3600 * 1_000_000_000L
        val seq = listOf(
            boot,
            boot + 16_000_000L,
            boot + 33_000_000L,
            0L,
            boot + 66_000_000L,
            boot + 83_000_000L,
        )
        val out = seq.map { clock.nextTimestamp(it).timestampMs }

        // Frame 3 uses the observed ~16-17 ms period instead of hardcoded 33 ms (which gave 66, 66).
        assertEquals(listOf(0L, 16L, 33L, 50L, 66L, 83L), out)
        for (i in 1 until out.size) {
            assertTrue("timestamps must stay increasing: $out", out[i] > out[i - 1])
        }
    }

    @Test
    fun highFrameRateFallback_neverJumpsBackwardOnNextValidTimestamp() {
        val clock = CaptureTimestampClock()
        val boot = 1_000_000_000_000L
        // 120 fps (8.33 ms period) with a missing timestamp at frame 3.
        val seq = listOf(
            boot,
            boot + 8_333_333L,
            boot + 16_666_667L,
            0L,
            boot + 33_333_333L,
            boot + 41_666_667L,
        )
        val out = seq.map { clock.nextTimestamp(it).timestampMs }

        assertEquals(listOf(0L, 8L, 16L, 24L, 33L, 41L), out)
    }

    @Test
    fun timestampsRemainNonDecreasing_whenFallbackOvershootsOrSensorGoesBackward() {
        val clock = CaptureTimestampClock()
        val boot = 2_000_000_000_000L
        // Missing frame 1 before period is learned falls back by 33 ms, then a 60 fps frame at +25 ms arrives.
        val out1 = listOf(
            boot,
            0L,
            boot + 25_000_000L,
            boot + 50_000_000L,
            boot + 40_000_000L, // out-of-order backward sensor timestamp
            boot + 67_000_000L,
        ).map { clock.nextTimestamp(it).timestampMs }

        assertEquals(listOf(0L, 33L, 33L, 50L, 50L, 67L), out1)
        for (i in 1 until out1.size) {
            assertTrue("non-decreasing violated at $i: $out1", out1[i] >= out1[i - 1])
        }
    }

    @Test
    fun recorderIntegration_missingFirstAndMidRun60FpsTimestamps() {
        val recorder = ExperimentRecorder(Application(), experimentsDirOverride = tempFolder.root)
        recorder.start("c1_h06")
        val boot = 5L * 3600 * 1_000_000_000L
        val r0 = recorder.timestampMsForCapture(0L)
        val r1 = recorder.timestampMsForCapture(boot + 16_000_000L)
        val r2 = recorder.timestampMsForCapture(boot + 33_000_000L)
        val r3 = recorder.timestampMsForCapture(0L)
        val r4 = recorder.timestampMsForCapture(boot + 66_000_000L)
        recorder.stop()

        assertTrue(r0.usedFallback)
        assertFalse(r1.usedFallback)
        assertTrue(r3.usedFallback)
        assertEquals(0L, r0.timestampMs)
        assertEquals(33L, r1.timestampMs)
        assertEquals(50L, r2.timestampMs)
        // Observed delta between r1 and r2 was 17 ms, so fallback r3 advances by 17 ms.
        assertEquals(67L, r3.timestampMs)
        assertEquals(83L, r4.timestampMs)

        // Also verify with noteProcessedFrame interleaved, matching AstraCompareTest.h06_midRunFallbackThenValid.
        recorder.start("h06_midrun")
        val seq = listOf(boot, boot + 16_000_000L, boot + 33_000_000L, 0L, boot + 66_000_000L, boot + 83_000_000L)
        val out = seq.map { ns ->
            val t = recorder.timestampMsForCapture(ns)
            recorder.noteProcessedFrame(t.timestampMs, ns, false, null, LedEdge.NONE, t.usedFallback)
            t.timestampMs
        }
        recorder.stop()
        assertEquals(listOf(0L, 16L, 33L, 50L, 66L, 83L), out)
    }
}
