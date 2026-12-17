package dev.qi.torsionbalance.camera

import android.os.SystemClock

/**
 * Gates recording startup on a live, working camera stream rather than saved calibration alone.
 *
 * Allows recording even when markers are temporarily occluded/lost (which is an expected
 * experimental condition), while blocking recording when camera permission is missing,
 * OpenCV is unavailable, the camera session is not bound, or no recent analyzed frame has
 * arrived within [maxFrameAgeMs].
 */
class CameraStreamReadiness(
    private val maxFrameAgeMs: Long = DEFAULT_MAX_FRAME_AGE_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    sealed class Check {
        object Ready : Check()
        data class NotReady(val reason: String) : Check()
    }

    @Volatile
    private var cameraPermissionGranted: Boolean = false

    @Volatile
    private var openCvReady: Boolean = false

    @Volatile
    private var lastFrameElapsedMs: Long = NO_FRAME

    fun setCameraPermissionGranted(granted: Boolean) {
        cameraPermissionGranted = granted
        if (!granted) {
            lastFrameElapsedMs = NO_FRAME
        }
    }

    fun setOpenCvReady(ready: Boolean) {
        openCvReady = ready
    }

    fun onFrameReceived() {
        lastFrameElapsedMs = nowMs()
    }

    fun resetFrames() {
        lastFrameElapsedMs = NO_FRAME
    }

    fun checkForRecording(isCameraBound: Boolean): Check {
        if (!cameraPermissionGranted) {
            return Check.NotReady("Camera permission required before recording")
        }
        if (!openCvReady) {
            return Check.NotReady("OpenCV failed to load — tracking unavailable")
        }
        if (!isCameraBound) {
            return Check.NotReady("Camera stream is not active yet — wait for preview before recording")
        }
        val last = lastFrameElapsedMs
        if (last == NO_FRAME) {
            return Check.NotReady("Waiting for live camera frames before recording")
        }
        val ageMs = nowMs() - last
        if (ageMs < 0L || ageMs > maxFrameAgeMs) {
            return Check.NotReady(
                "Camera stream stalled (no frame for ${ageMs.coerceAtLeast(0L)} ms) — wait for live preview before recording",
            )
        }
        return Check.Ready
    }

    companion object {
        /** Maximum age of the latest analyzed frame for the camera stream to count as live. */
        const val DEFAULT_MAX_FRAME_AGE_MS = 1_500L
        private const val NO_FRAME = Long.MIN_VALUE
    }
}
