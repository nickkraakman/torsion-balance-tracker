package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.SampleRate

/**
 * Thins incoming camera frames to the selected [SampleRate] using absolute deadlines
 * anchored to the first frame of the recording.
 *
 * - Always keeps frame 0 (the first frame after [reset]).
 * - Computes exact integer-millisecond deadlines `originMs + (slot * 1000L) / rateHz`
 *   so frame rates whose period does not evenly divide the sample interval (e.g. 24 fps
 *   or 25 fps at 10 Hz, or 33 ms fallback steps) track the requested average rate instead
 *   of systematically undershooting, while matching exact 30 fps schedules (`0, 100, 200…`
 *   at 10 Hz; `0, 1000, 2000…` at 1 Hz; every frame at 30 Hz).
 * - Advances past capture gaps without emitting catch-up bursts.
 */
class SampleRateThinner {

    private val lock = Any()
    private var started = false
    private var originMs = 0L
    private var nextSlot = 0L

    fun reset() = synchronized(lock) {
        started = false
        originMs = 0L
        nextSlot = 0L
    }

    fun shouldEmit(timestampMs: Long, rate: SampleRate): Boolean = synchronized(lock) {
        val rateHz = rateHzFor(rate) ?: return true
        if (!started) {
            started = true
            originMs = timestampMs
            nextSlot = 1L
            return true
        }
        val deadline = deadlineMs(nextSlot, rateHz)
        if (timestampMs < deadline) return false

        // Always advance by at least one slot, and if a capture gap skipped multiple slots,
        // fast-forward past timestampMs so we never emit a burst of catch-up frames.
        nextSlot++
        while (deadlineMs(nextSlot, rateHz) <= timestampMs) {
            val elapsed = (timestampMs - originMs).coerceAtLeast(0L)
            val jump = (elapsed * rateHz) / 1000L
            if (jump > nextSlot) {
                nextSlot = jump
            } else {
                nextSlot++
            }
        }
        true
    }

    private fun deadlineMs(slot: Long, rateHz: Long): Long = originMs + (slot * 1000L) / rateHz

    companion object {
        private fun rateHzFor(rate: SampleRate): Long? = when (rate) {
            SampleRate.EVERY_FRAME -> null
            SampleRate.HZ_30 -> 30L
            SampleRate.HZ_10 -> 10L
            SampleRate.HZ_1 -> 1L
        }
    }
}
