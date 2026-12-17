package dev.qi.torsionbalance.data

import kotlin.math.roundToLong

/**
 * Converts CameraX sensor capture timestamps (ns) into a monotonic recording timeline (ms)
 * starting at 0 ms.
 *
 * When a capture timestamp is missing (`captureNs <= 0`), the clock advances by the observed
 * nominal frame period (falling back to [defaultFrameMs] until two consecutive valid timestamps
 * establish the real frame rate) without anchoring the sensor-clock origin to 0. Once the first
 * valid sensor timestamp arrives after leading fallback frames, the origin is anchored to align
 * with the elapsed fallback timeline rather than jumping by device uptime.
 */
class CaptureTimestampClock(
    private val defaultFrameMs: Long = DEFAULT_FALLBACK_FRAME_MS,
) {
    private var captureOriginNs: Long? = null
    private var captureOriginOffsetMs: Long = 0L
    private var hasAnyTimestamp: Boolean = false
    private var lastTimestampMs: Long = 0L
    private var lastValidCaptureNs: Long? = null
    private var previousFrameWasValid: Boolean = false
    private val recentValidDeltasNs = ArrayDeque<Long>(PERIOD_WINDOW_SIZE)

    fun reset() {
        captureOriginNs = null
        captureOriginOffsetMs = 0L
        hasAnyTimestamp = false
        lastTimestampMs = 0L
        lastValidCaptureNs = null
        previousFrameWasValid = false
        recentValidDeltasNs.clear()
    }

    /** Current estimate of one frame period in ms, from recent consecutive valid captures. */
    fun estimatedFramePeriodMs(): Long {
        if (recentValidDeltasNs.isEmpty()) return defaultFrameMs
        val sorted = recentValidDeltasNs.sorted()
        val mid = sorted.size / 2
        val medianNs = if (sorted.size % 2 == 1) {
            sorted[mid].toDouble()
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2.0
        }
        return (medianNs / 1_000_000.0).roundToLong().coerceAtLeast(1L)
    }

    fun nextTimestamp(captureNs: Long): CaptureTimestampResult {
        if (captureNs > 0L) {
            val prevValid = lastValidCaptureNs
            val isForward = prevValid == null || captureNs > prevValid
            if (previousFrameWasValid && prevValid != null && isForward) {
                val deltaNs = captureNs - prevValid
                if (deltaNs in MIN_VALID_PERIOD_NS..MAX_VALID_PERIOD_NS) {
                    if (recentValidDeltasNs.size >= PERIOD_WINDOW_SIZE) {
                        recentValidDeltasNs.removeFirst()
                    }
                    recentValidDeltasNs.addLast(deltaNs)
                }
            }
            val origin = captureOriginNs
            val rawMs = if (origin == null) {
                captureOriginNs = captureNs
                // If earlier frames used fallback timestamps, anchor this first valid sensor
                // timestamp one nominal frame period after the last fallback timestamp so the
                // timeline stays continuous instead of jumping by device uptime.
                captureOriginOffsetMs = if (hasAnyTimestamp) {
                    lastTimestampMs + estimatedFramePeriodMs()
                } else {
                    0L
                }
                captureOriginOffsetMs
            } else {
                captureOriginOffsetMs + (captureNs - origin) / 1_000_000L
            }
            val monotonicMs = rawMs.coerceAtLeast(if (hasAnyTimestamp) lastTimestampMs else 0L)
            hasAnyTimestamp = true
            lastTimestampMs = monotonicMs
            if (isForward) {
                lastValidCaptureNs = captureNs
                previousFrameWasValid = true
            } else {
                previousFrameWasValid = false
            }
            return CaptureTimestampResult(monotonicMs, usedFallback = false)
        }

        // Missing capture timestamp: do not mix in elapsedRealtimeNanos (may be a different
        // timebase than CameraX SENSOR timestamps), and do not set captureOriginNs.
        val ms = if (!hasAnyTimestamp) {
            0L
        } else {
            lastTimestampMs + estimatedFramePeriodMs()
        }
        hasAnyTimestamp = true
        lastTimestampMs = ms
        previousFrameWasValid = false
        return CaptureTimestampResult(ms, usedFallback = true)
    }

    companion object {
        const val DEFAULT_FALLBACK_FRAME_MS = 33L
        private const val PERIOD_WINDOW_SIZE = 15
        /** Accept single-frame periods between 4 ms (250 fps) and 250 ms (4 fps). */
        private const val MIN_VALID_PERIOD_NS = 4_000_000L
        private const val MAX_VALID_PERIOD_NS = 250_000_000L
    }
}
