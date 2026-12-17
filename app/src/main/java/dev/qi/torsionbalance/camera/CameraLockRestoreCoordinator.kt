package dev.qi.torsionbalance.camera

import dev.qi.torsionbalance.CalibrationState
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates startup camera-lock restoration so it waits for DataStore hydration
 * before deciding whether to restore, skips restore when calibration is in progress
 * or the camera is already locked, waits briefly for frame dimensions on legacy
 * calibrations (without persisted AE/ISO), and serializes concurrent restore calls.
 */
class CameraLockRestoreCoordinator(
    private val frameSizeWaitTimeoutMs: Long = DEFAULT_FRAME_SIZE_WAIT_TIMEOUT_MS,
    private val frameSizePollIntervalMs: Long = DEFAULT_FRAME_SIZE_POLL_INTERVAL_MS,
) {
    sealed class Outcome {
        data object Skipped : Outcome()
        data class Restored(val result: CameraLockResult, val persistSettings: Boolean) : Outcome()
        data class Failed(val reason: String?) : Outcome()
    }

    private val mutex = Mutex()

    suspend fun restoreIfNeeded(
        awaitPersistedCalibration: suspend () -> CalibrationState,
        isCalibrationInProgress: () -> Boolean,
        isCameraLocked: () -> Boolean,
        currentFrameSize: () -> Pair<Int, Int>,
        restorePersisted: suspend (LockedCameraSettings) -> CameraLockResult,
        sampleAndLockLegacy: suspend (MeteringTarget) -> CameraLockResult,
    ): Outcome = mutex.withLock {
        val cal = awaitPersistedCalibration()
        if (!cal.cameraLocked || isCameraLocked() || isCalibrationInProgress()) {
            return@withLock Outcome.Skipped
        }

        if (cal.exposureTimeNs > 0L && cal.isoSensitivity > 0) {
            val result = restorePersisted(
                LockedCameraSettings(
                    exposureTimeNs = cal.exposureTimeNs,
                    sensitivity = cal.isoSensitivity,
                    frameDurationNs = cal.frameDurationNs,
                    focusDistance = cal.focusDistance,
                ),
            )
            return@withLock if (result.verified) {
                Outcome.Restored(result = result, persistSettings = false)
            } else {
                Outcome.Failed(result.reason)
            }
        }

        // Legacy calibration without persisted manual AE/ISO: wait briefly for a frame so we
        // can meter on the saved arm seed rather than falling back to frame centre.
        var (w, h) = currentFrameSize()
        if ((w <= 0 || h <= 0) && cal.armSeedX > 0f && cal.armSeedY > 0f) {
            withTimeoutOrNull(frameSizeWaitTimeoutMs) {
                while (true) {
                    val size = currentFrameSize()
                    if (size.first > 0 && size.second > 0) {
                        w = size.first
                        h = size.second
                        break
                    }
                    delay(frameSizePollIntervalMs)
                }
            }
        }
        if (isCameraLocked() || isCalibrationInProgress()) {
            return@withLock Outcome.Skipped
        }
        val target = if (w > 0 && h > 0 && cal.armSeedX > 0f && cal.armSeedY > 0f) {
            MeteringTarget(
                imageX = cal.armSeedX,
                imageY = cal.armSeedY,
                imageWidth = w,
                imageHeight = h,
            )
        } else {
            MeteringTarget.CENTER
        }
        val result = sampleAndLockLegacy(target)
        return@withLock if (result.verified) {
            Outcome.Restored(result = result, persistSettings = result.settings != null)
        } else {
            Outcome.Failed(result.reason)
        }
    }

    companion object {
        const val DEFAULT_FRAME_SIZE_WAIT_TIMEOUT_MS = 1500L
        const val DEFAULT_FRAME_SIZE_POLL_INTERVAL_MS = 25L
    }
}
