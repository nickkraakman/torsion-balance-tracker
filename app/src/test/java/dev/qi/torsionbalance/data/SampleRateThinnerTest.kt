package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

class SampleRateThinnerTest {

    private fun collectEmitted(timestampsMs: List<Long>, rate: SampleRate): List<Long> {
        val thinner = SampleRateThinner()
        return timestampsMs.filter { thinner.shouldEmit(it, rate) }
    }

    @Test
    fun frameZero_isAlwaysKeptForAllThinnedRates() {
        for (rate in SampleRate.entries) {
            val thinner = SampleRateThinner()
            assertTrue("Frame 0 must be emitted for $rate", thinner.shouldEmit(0L, rate))
        }
    }

    @Test
    fun thirtyFps_behaviorUnchangedApartFromKeepingFrameZero() {
        // Real 30 fps timestamps over 10 seconds: 0, 33, 66, 100, 133, 166, 200, ...
        val timestamps30 = (0 until 300).map { floor(it * 1000.0 / 30.0).toLong() }

        // HZ_30 keeps every frame including frame 0.
        val hz30 = collectEmitted(timestamps30, SampleRate.HZ_30)
        assertEquals(300, hz30.size)
        assertEquals(0L, hz30.first())

        // HZ_10 keeps 0, 100, 200, ..., 9900 (exact 10.00 Hz, 100 samples in 10 s).
        val hz10 = collectEmitted(timestamps30, SampleRate.HZ_10)
        assertEquals((0 until 100).map { it * 100L }, hz10)

        // HZ_1 keeps 0, 1000, 2000, ..., 9000 (exact 1.00 Hz, 10 samples in 10 s).
        val hz1 = collectEmitted(timestamps30, SampleRate.HZ_1)
        assertEquals((0 until 10).map { it * 1000L }, hz1)
    }

    @Test
    fun twentyFourFpsAt10Hz_doesNotUndershootTo8Hz() {
        // 10 seconds at 24 fps (240 frames, period 41.667 ms).
        // Old relative rule emitted every 125 ms -> 8.00 Hz (79-80 samples).
        val timestamps24 = (0 until 240).map { floor(it * 1000.0 / 24.0).toLong() }
        val emitted = collectEmitted(timestamps24, SampleRate.HZ_10)

        assertEquals(0L, emitted.first())
        assertEquals("24 fps thinned to 10 Hz over 10 s must emit 100 samples (10.0 Hz)", 100, emitted.size)
        // Verify first few expected deadlines: 0, 125 (>=100), 208 (>=200), 333 (>=300), 416 (>=400), 500 (>=500)
        assertEquals(listOf(0L, 125L, 208L, 333L, 416L, 500L), emitted.take(6))
    }

    @Test
    fun twentyFiveFpsAt10Hz_doesNotUndershootTo8Point33Hz() {
        // 10 seconds at 25 fps (250 frames, period 40 ms).
        // Old relative rule emitted every 120 ms -> 8.33 Hz (83 samples).
        val timestamps25 = (0 until 250).map { it * 40L }
        val emitted = collectEmitted(timestamps25, SampleRate.HZ_10)

        assertEquals(0L, emitted.first())
        assertEquals("25 fps thinned to 10 Hz over 10 s must emit 100 samples (10.0 Hz)", 100, emitted.size)
        assertEquals(listOf(0L, 120L, 200L, 320L, 400L, 520L), emitted.take(6))
    }

    @Test
    fun constant33MsStepsAt10Hz_doesNotUndershootTo7Point58Hz() {
        // 300 frames with constant 33 ms steps (total span 9867 ms).
        // Old relative rule skipped 99 ms and emitted every 132 ms -> 7.58 Hz (74 samples).
        val timestamps33 = (0 until 300).map { it * 33L }
        val emitted = collectEmitted(timestamps33, SampleRate.HZ_10)

        assertEquals(0L, emitted.first())
        // Over 0..9867 ms at 10 Hz, deadlines 0, 100, ..., 9800 -> 99 samples (~10.0 Hz).
        assertEquals(99, emitted.size)
    }

    @Test
    fun sixtyFpsAt30Hz_emitsExact30HzWithoutDrift() {
        // 10 seconds at 60 fps (600 frames).
        val timestamps60 = (0 until 600).map { floor(it * 1000.0 / 60.0).toLong() }
        val emitted = collectEmitted(timestamps60, SampleRate.HZ_30)

        assertEquals(0L, emitted.first())
        assertEquals(300, emitted.size)
    }

    @Test
    fun captureGap_emitsOnceOnResumeWithoutCatchUpBurst() {
        val thinner = SampleRateThinner()
        // Normal 30 fps for 0..1000 ms, then 5-second gap, then 6000..6300 ms at 30 fps.
        val beforeGap = (0..30).map { floor(it * 1000.0 / 30.0).toLong() }
        val afterGap = (0..9).map { 6000L + floor(it * 1000.0 / 30.0).toLong() }

        val emittedBefore = beforeGap.filter { thinner.shouldEmit(it, SampleRate.HZ_10) }
        val emittedAfter = afterGap.filter { thinner.shouldEmit(it, SampleRate.HZ_10) }

        assertEquals((0..10).map { it * 100L }, emittedBefore)
        assertEquals(listOf(6000L, 6100L, 6200L, 6300L), emittedAfter)
    }

    @Test
    fun reset_reanchorsDeadlinesForNextRecording() {
        val thinner = SampleRateThinner()
        assertTrue(thinner.shouldEmit(0L, SampleRate.HZ_10))
        assertTrue(thinner.shouldEmit(100L, SampleRate.HZ_10))

        thinner.reset()
        // New recording starts fresh at timestamp 0.
        assertTrue(thinner.shouldEmit(0L, SampleRate.HZ_10))
        assertTrue(!thinner.shouldEmit(33L, SampleRate.HZ_10))
        assertTrue(thinner.shouldEmit(100L, SampleRate.HZ_10))
    }
}
