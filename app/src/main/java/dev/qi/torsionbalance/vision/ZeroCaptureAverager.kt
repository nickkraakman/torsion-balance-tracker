package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import java.util.Locale

/**
 * Validates tracking frames for Zero capture and averages `xRelPx` over a short
 * consecutive window of stable `OK` frames without lighting events.
 *
 * Thread-safe: [record] is called from the camera analysis thread while [captureZero]
 * and [reset] are called from the UI/ViewModel thread.
 */
class ZeroCaptureAverager(
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val minSamples: Int = DEFAULT_MIN_SAMPLES,
    private val maxSpreadPx: Double = DEFAULT_MAX_SPREAD_PX,
) {
    sealed class Result {
        data class Accepted(
            val zeroXRelPx: Double,
            val sampleCount: Int,
            val spreadPx: Double,
        ) : Result()

        data class Rejected(val reason: String) : Result()
    }

    private val lock = Any()
    private val samples = ArrayDeque<Double>(windowSize)
    private var lastResult: TrackingResult? = null

    init {
        require(windowSize >= 1) { "windowSize must be >= 1" }
        require(minSamples in 1..windowSize) { "minSamples must be in 1..windowSize" }
        require(maxSpreadPx.isFinite() && maxSpreadPx >= 0.0) { "maxSpreadPx must be finite and >= 0" }
    }

    /**
     * Records the latest tracker output. Valid `OK` frames without lighting events
     * accumulate into the rolling window; any invalid frame clears the window so
     * Zero can only be averaged over a contiguous stable run ending at the latest frame.
     */
    fun record(result: TrackingResult) = synchronized(lock) {
        lastResult = result
        val validXRel = validXRelOrNull(result)
        if (validXRel == null) {
            samples.clear()
            return@synchronized
        }
        if (samples.size == windowSize) {
            samples.removeFirst()
        }
        samples.addLast(validXRel)
    }

    fun reset() = synchronized(lock) {
        lastResult = null
        samples.clear()
    }

    /**
     * Evaluates whether Zero can be accepted from the latest tracking frame and
     * preceding consecutive stable window.
     */
    fun captureZero(): Result = synchronized(lock) {
        val latest = lastResult
            ?: return Result.Rejected("Cannot zero — waiting for camera tracking frames")

        val rejection = rejectionReasonForFrame(latest)
        if (rejection != null) {
            return Result.Rejected(rejection)
        }

        if (samples.size < minSamples) {
            return Result.Rejected(
                "Cannot zero — waiting for stable tracking (${samples.size}/$minSamples OK frames)",
            )
        }

        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (v in samples) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
            sum += v
        }
        val spread = maxVal - minVal
        if (!spread.isFinite() || spread > maxSpreadPx) {
            return Result.Rejected(
                "Cannot zero — markers are moving (spread ${String.format(Locale.US, "%.1f", spread)} px); wait until balance is at rest",
            )
        }

        val mean = sum / samples.size
        if (!mean.isFinite()) {
            return Result.Rejected("Cannot zero — invalid averaged marker position")
        }
        Result.Accepted(
            zeroXRelPx = mean,
            sampleCount = samples.size,
            spreadPx = spread,
        )
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 8
        const val DEFAULT_MIN_SAMPLES = 5
        const val DEFAULT_MAX_SPREAD_PX = 3.0

        /**
         * Returns `xRelPx` only when [result] is strictly `OK`, has no lighting event,
         * both markers are freshly found (not held), and `xRelPx` is finite.
         * Never falls back to `arm.x - reference.x` on held/lighting-event frames.
         */
        fun validXRelOrNull(result: TrackingResult): Double? {
            if (rejectionReasonForFrame(result) != null) return null
            return result.xRelPx
        }

        fun rejectionReasonForFrame(result: TrackingResult): String? {
            if (result.diagnostics.lightingEvent) {
                return "Cannot zero — lighting is settling; wait until markers stabilize"
            }
            if (result.flags != TrackingFlags.OK) {
                return "Cannot zero — tracking is ${result.flags.name} (both markers must be OK)"
            }
            if (!result.arm.found || !result.reference.found || result.arm.held || result.reference.held) {
                return "Cannot zero — both markers must be steadily tracked"
            }
            val xRel = result.xRelPx
            if (xRel == null || !xRel.isFinite()) {
                return "Cannot zero — relative marker position unavailable"
            }
            return null
        }
    }
}
