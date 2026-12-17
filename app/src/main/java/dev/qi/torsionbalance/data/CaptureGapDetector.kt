package dev.qi.torsionbalance.data

import kotlin.math.roundToLong

data class CaptureGap(
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val gapMs: Long,
    val expectedPeriodMs: Long,
)

/**
 * Detects capture stalls or backgrounding gaps relative to the observed nominal frame period.
 *
 * Maintains a rolling median of normal inter-frame intervals (4..250 ms, i.e. 4..250 fps) and
 * flags any non-fallback jump `dt >= max(minGapMs, gapPeriodMultiplier * observedPeriodMs)` as
 * a [CaptureGap]. Gap intervals themselves are excluded from the nominal-period estimate.
 */
class CaptureGapDetector(
    private val gapPeriodMultiplier: Double = DEFAULT_GAP_PERIOD_MULTIPLIER,
    private val minGapMs: Long = DEFAULT_MIN_GAP_MS,
    private val defaultPeriodMs: Long = CaptureTimestampClock.DEFAULT_FALLBACK_FRAME_MS,
) {
    private var lastTimestampMs: Long? = null
    private val recentPeriodsMs = ArrayDeque<Long>(PERIOD_WINDOW_SIZE)

    fun reset() {
        lastTimestampMs = null
        recentPeriodsMs.clear()
    }

    fun estimatedPeriodMs(): Long {
        if (recentPeriodsMs.isEmpty()) return defaultPeriodMs
        val sorted = recentPeriodsMs.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            ((sorted[mid - 1] + sorted[mid]) / 2.0).roundToLong().coerceAtLeast(1L)
        }
    }

    fun gapThresholdMs(): Long {
        val period = estimatedPeriodMs()
        return maxOf(minGapMs, (period * gapPeriodMultiplier).roundToLong())
    }

    fun onFrame(timestampMs: Long, usedCaptureFallback: Boolean = false): CaptureGap? {
        val prev = lastTimestampMs
        lastTimestampMs = timestampMs
        if (prev == null) return null
        val dtMs = timestampMs - prev
        if (dtMs <= 0L) return null

        val expectedPeriod = estimatedPeriodMs()
        val threshold = maxOf(minGapMs, (expectedPeriod * gapPeriodMultiplier).roundToLong())
        if (!usedCaptureFallback && dtMs >= threshold) {
            return CaptureGap(
                startTimestampMs = prev,
                endTimestampMs = timestampMs,
                gapMs = dtMs,
                expectedPeriodMs = expectedPeriod,
            )
        }
        if (!usedCaptureFallback && dtMs in MIN_NORMAL_PERIOD_MS..MAX_NORMAL_PERIOD_MS) {
            if (recentPeriodsMs.size >= PERIOD_WINDOW_SIZE) {
                recentPeriodsMs.removeFirst()
            }
            recentPeriodsMs.addLast(dtMs)
        }
        return null
    }

    companion object {
        const val DEFAULT_GAP_PERIOD_MULTIPLIER = 4.0
        const val DEFAULT_MIN_GAP_MS = 250L
        private const val PERIOD_WINDOW_SIZE = 15
        private const val MIN_NORMAL_PERIOD_MS = 4L
        private const val MAX_NORMAL_PERIOD_MS = 250L
    }
}
