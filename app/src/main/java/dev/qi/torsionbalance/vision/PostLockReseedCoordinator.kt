package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.Point2D
import dev.qi.torsionbalance.TrackingResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates waiting for post-lock frames to settle and resolving live tracked
 * marker coordinates for re-seeding and blob-area retuning after Lock Camera.
 */
class PostLockReseedCoordinator(
    private val settleFrames: Int = DEFAULT_SETTLE_FRAMES,
    private val settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    data class ReseedTargets(
        val arm: Point2D,
        val reference: Point2D,
        val usedLiveArm: Boolean,
        val usedLiveReference: Boolean,
    )

    data class SettleOutcome(
        val settled: Boolean,
        val framesObserved: Long,
        val targets: ReseedTargets,
    )

    /**
     * Waits for at least [settleFrames] new analyzed frames to arrive after [frameSeqAtLock]
     * (and for any post-lock lighting event to clear, up to [settleTimeoutMs]), then selects
     * re-seed targets from the latest settled tracking result rather than pre-lock tap seeds.
     */
    suspend fun awaitSettledTargets(
        frameSeqAtLock: Long,
        currentFrameSeq: () -> Long,
        latestTracking: () -> TrackingResult?,
        fallbackCalibration: () -> CalibrationState,
    ): SettleOutcome {
        val targetSeq = frameSeqAtLock + settleFrames.coerceAtLeast(1)
        val settled = withTimeoutOrNull(settleTimeoutMs) {
            while (true) {
                val seq = currentFrameSeq()
                val tr = latestTracking()
                val lightingSettling = tr?.diagnostics?.lightingEvent == true
                if (seq >= targetSeq && !lightingSettling) {
                    return@withTimeoutOrNull true
                }
                delay(pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false

        val finalSeq = currentFrameSeq()
        val targets = resolveTargets(
            latestTracking = latestTracking(),
            calibration = fallbackCalibration(),
        )
        return SettleOutcome(
            settled = settled,
            framesObserved = (finalSeq - frameSeqAtLock).coerceAtLeast(0L),
            targets = targets,
        )
    }

    companion object {
        const val DEFAULT_SETTLE_FRAMES = 4
        const val DEFAULT_SETTLE_TIMEOUT_MS = 800L
        const val DEFAULT_POLL_INTERVAL_MS = 25L

        /**
         * Prefers the live tracked marker centroid (when found or recently held with valid
         * positive coordinates) over the original calibration tap seed.
         */
        fun resolveTargets(
            latestTracking: TrackingResult?,
            calibration: CalibrationState,
        ): ReseedTargets {
            val liveArm = latestTracking?.arm?.takeIf(::hasUsableLivePosition)
            val liveRef = latestTracking?.reference?.takeIf(::hasUsableLivePosition)
            return ReseedTargets(
                arm = if (liveArm != null) {
                    Point2D(liveArm.x, liveArm.y)
                } else {
                    Point2D(calibration.armSeedX, calibration.armSeedY)
                },
                reference = if (liveRef != null) {
                    Point2D(liveRef.x, liveRef.y)
                } else {
                    Point2D(calibration.refSeedX, calibration.refSeedY)
                },
                usedLiveArm = liveArm != null,
                usedLiveReference = liveRef != null,
            )
        }

        private fun hasUsableLivePosition(det: MarkerDetection): Boolean =
            (det.found || det.held) &&
                det.x.isFinite() && det.y.isFinite() &&
                det.x > 0f && det.y > 0f
    }
}
