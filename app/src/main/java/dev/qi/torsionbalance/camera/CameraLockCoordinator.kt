package dev.qi.torsionbalance.camera

import dev.qi.torsionbalance.CaptureFrameMetadata
import dev.qi.torsionbalance.data.CameraLockWatch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Target point for AE/AF metering in display-rotated analysis-image coordinates. */
data class MeteringTarget(
    val imageX: Float,
    val imageY: Float,
    val imageWidth: Int,
    val imageHeight: Int,
) {
    companion object {
        val CENTER = MeteringTarget(0.5f, 0.5f, 1, 1)

        fun fromNormalized(normX: Float, normY: Float): MeteringTarget = MeteringTarget(
            imageX = normX.coerceIn(0.05f, 0.95f),
            imageY = normY.coerceIn(0.05f, 0.95f),
            imageWidth = 1,
            imageHeight = 1,
        )
    }
}

/** Result of a [CameraLockCoordinator] lock or restore attempt. */
data class CameraLockResult(
    val verified: Boolean,
    val aeLocked: Boolean,
    val focusLocked: Boolean,
    val awbLocked: Boolean,
    val manualExposure: Boolean,
    val settings: LockedCameraSettings?,
    val reason: String? = null,
)

/** Per-frame Camera2 capture-result evaluation for lock verification. */
data class LockFrameVerification(
    val aeLocked: Boolean,
    val manualAe: Boolean,
    val focusLocked: Boolean,
    val awbLocked: Boolean,
)

/**
 * Hardware operations abstracted from CameraX/Camera2 so the lock state machine
 * (re-unlock before re-metering, metering active throughout sampling, request
 * confirmation, and capture-result verification) can be unit-tested on the JVM.
 */
interface CameraLockSession {
    val hasCamera: Boolean
    val isCurrentlyLocked: Boolean
    val hasManualExposureState: Boolean
    val supportsManualSensor: Boolean

    fun captureSequence(): Long
    fun latestCaptureMetadata(): CaptureFrameMetadata?

    /** Returns freshly observed `(exposureTimeNs, sensitivity, frameDurationNs)` since [clearSampledExposure]. */
    fun latestConvergedExposure(): Triple<Long, Int, Long>?
    fun clearSampledExposure()

    fun startFocusSampling()
    fun focusSampleCount(): Int
    fun stopFocusSampling(): Float?

    /** Clears manual AE/AF/AWB options and metering, returning the camera to auto mode before re-metering. */
    suspend fun unlockForRemetering()

    /** Starts AE/AF metering with auto-cancel disabled so metering remains active until lock is applied. */
    suspend fun startMeteringWithoutAutoCancel(target: MeteringTarget): Boolean

    /** Submits Camera2 lock capture-request options and awaits completion. */
    suspend fun applyLockOptions(
        settings: LockedCameraSettings?,
        focusDistance: Float,
        includeAwbLock: Boolean,
        includeAeLockFallback: Boolean,
    ): Boolean

    /** Rebinds the session with pending manual AE/AF options for restoring a persisted lock. */
    suspend fun rebindWithPendingLock(
        settings: LockedCameraSettings,
        includeAwbLock: Boolean,
    ): Boolean

    /** Rolls back to unlocked auto mode when a lock attempt or verification fails. */
    suspend fun rollbackUnlocked()

    /** Marks the session locked only after capture-result verification succeeds. */
    fun markLockVerified(
        settings: LockedCameraSettings?,
        focusDistance: Float,
        awbLockAllowed: Boolean,
    )
}

/**
 * Coordinates Lock Camera metering, sampling, request submission, and capture-result verification.
 */
class CameraLockCoordinator(
    private val aeWarmupMs: Long = DEFAULT_AE_WARMUP_MS,
    private val remeterSettleMs: Long = DEFAULT_REMETER_SETTLE_MS,
    private val focusSampleTimeoutMs: Long = DEFAULT_FOCUS_SAMPLE_TIMEOUT_MS,
    private val focusSampleCount: Int = DEFAULT_FOCUS_SAMPLE_COUNT,
    private val verifyTimeoutMs: Long = DEFAULT_VERIFY_TIMEOUT_MS,
    private val verifyConsecutiveFrames: Int = DEFAULT_VERIFY_CONSECUTIVE_FRAMES,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    suspend fun sampleAndLock(
        session: CameraLockSession,
        target: MeteringTarget,
    ): CameraLockResult {
        if (!session.hasCamera) {
            return failed("Camera not ready")
        }

        // Always unlock and clear previous manual exposure/focus before re-metering so
        // recalibration under new lighting samples fresh AE/AF instead of keeping old values.
        if (session.isCurrentlyLocked || session.hasManualExposureState) {
            session.unlockForRemetering()
            if (!session.hasCamera) {
                return failed("Camera unavailable after unlock")
            }
            if (remeterSettleMs > 0L) {
                delay(remeterSettleMs)
            }
        }

        session.clearSampledExposure()

        val meterStartMs = clockMs()
        // Metering runs with auto-cancel disabled so it remains active through warmup,
        // focus sampling, and converged-exposure reading.
        session.startMeteringWithoutAutoCancel(target)
        val elapsedMs = (clockMs() - meterStartMs).coerceAtLeast(0L)
        val remainingWarmupMs = (aeWarmupMs - elapsedMs).coerceAtLeast(0L)
        if (remainingWarmupMs > 0L) {
            delay(remainingWarmupMs)
        }

        session.startFocusSampling()
        withTimeoutOrNull(focusSampleTimeoutMs) {
            while (session.focusSampleCount() < focusSampleCount) {
                delay(pollIntervalMs)
            }
        }
        val sampledFocus = session.stopFocusSampling()?.takeIf { it.isFinite() && it > 0f }

        val converged = if (session.supportsManualSensor) {
            session.latestConvergedExposure()
        } else {
            null
        }
        val candidateSettings = converged?.let { (expNs, iso, frameNs) ->
            if (expNs > 0L && iso > 0) {
                LockedCameraSettings(
                    exposureTimeNs = expNs,
                    sensitivity = iso,
                    frameDurationNs = frameNs.coerceAtLeast(expNs),
                    focusDistance = sampledFocus ?: 0f,
                )
            } else {
                null
            }
        }

        val expectManualAe = candidateSettings != null
        val expectManualAf = sampledFocus != null
        val seqBeforeApply = session.captureSequence()
        val applied = session.applyLockOptions(
            settings = candidateSettings,
            focusDistance = sampledFocus ?: 0f,
            includeAwbLock = true,
            includeAeLockFallback = true,
        )
        if (!applied) {
            session.rollbackUnlocked()
            return failed("Camera rejected lock request")
        }

        val verification = awaitLockVerification(
            session = session,
            seqBeforeApply = seqBeforeApply,
            expectManualAe = expectManualAe,
            expectManualAf = expectManualAf,
        )
        if (verification == null) {
            session.rollbackUnlocked()
            return failed("Exposure lock not confirmed by camera")
        }

        val verifiedSettings = if (verification.manualAe) {
            candidateSettings?.copy(
                focusDistance = if (verification.focusLocked) (sampledFocus ?: 0f) else 0f,
            )
        } else {
            null
        }
        val verifiedFocus = if (verification.focusLocked) (sampledFocus ?: 0f) else 0f
        session.markLockVerified(
            settings = verifiedSettings,
            focusDistance = verifiedFocus,
            awbLockAllowed = true,
        )
        return CameraLockResult(
            verified = true,
            aeLocked = true,
            focusLocked = verification.focusLocked,
            awbLocked = verification.awbLocked,
            manualExposure = verification.manualAe,
            settings = verifiedSettings,
        )
    }

    suspend fun restorePersistedLock(
        session: CameraLockSession,
        settings: LockedCameraSettings,
    ): CameraLockResult {
        if (settings.exposureTimeNs <= 0L || settings.sensitivity <= 0) {
            return failed("Invalid saved exposure settings")
        }
        if (!session.hasCamera) {
            return failed("Camera not ready")
        }
        val normalizedFocus = if (settings.focusDistance.isFinite() && settings.focusDistance > 0f) {
            settings.focusDistance
        } else {
            0f
        }
        val normalized = settings.copy(
            frameDurationNs = settings.frameDurationNs.coerceAtLeast(settings.exposureTimeNs),
            focusDistance = normalizedFocus,
        )
        val expectManualAf = normalizedFocus > 0f

        if (!session.rebindWithPendingLock(normalized, includeAwbLock = false)) {
            session.rollbackUnlocked()
            return failed("Camera unavailable while restoring lock")
        }
        val appliedInitial = session.applyLockOptions(
            settings = normalized,
            focusDistance = normalizedFocus,
            includeAwbLock = false,
            includeAeLockFallback = true,
        )
        if (!appliedInitial) {
            session.rollbackUnlocked()
            return failed("Camera rejected restored exposure settings")
        }

        if (aeWarmupMs > 0L) {
            delay(aeWarmupMs)
        }

        val seqBeforeAwb = session.captureSequence()
        val appliedAwb = session.applyLockOptions(
            settings = normalized,
            focusDistance = normalizedFocus,
            includeAwbLock = true,
            includeAeLockFallback = true,
        )
        if (!appliedAwb) {
            session.rollbackUnlocked()
            return failed("Camera rejected AWB lock")
        }

        val verification = awaitLockVerification(
            session = session,
            seqBeforeApply = seqBeforeAwb,
            expectManualAe = true,
            expectManualAf = expectManualAf,
        )
        if (verification == null) {
            session.rollbackUnlocked()
            return failed("Restored exposure lock not confirmed by camera")
        }

        val verifiedSettings = if (verification.manualAe) {
            normalized.copy(
                focusDistance = if (verification.focusLocked) normalizedFocus else 0f,
            )
        } else {
            null
        }
        val verifiedFocus = if (verification.focusLocked) normalizedFocus else 0f
        session.markLockVerified(
            settings = verifiedSettings,
            focusDistance = verifiedFocus,
            awbLockAllowed = true,
        )
        return CameraLockResult(
            verified = true,
            aeLocked = true,
            focusLocked = verification.focusLocked,
            awbLocked = verification.awbLocked,
            manualExposure = verification.manualAe,
            settings = verifiedSettings,
        )
    }

    private suspend fun awaitLockVerification(
        session: CameraLockSession,
        seqBeforeApply: Long,
        expectManualAe: Boolean,
        expectManualAf: Boolean,
    ): LockFrameVerification? {
        var lastSeq = seqBeforeApply
        var consecutiveLocked = 0

        return withTimeoutOrNull(verifyTimeoutMs) {
            while (true) {
                val seq = session.captureSequence()
                if (seq > lastSeq) {
                    lastSeq = seq
                    val meta = session.latestCaptureMetadata()
                    val eval = meta?.let {
                        verifyCaptureLocked(
                            meta = it,
                            expectManualAe = expectManualAe,
                            expectManualAf = expectManualAf,
                        )
                    }
                    if (eval != null && eval.aeLocked) {
                        consecutiveLocked++
                        if (consecutiveLocked >= verifyConsecutiveFrames) {
                            return@withTimeoutOrNull eval
                        }
                    } else {
                        consecutiveLocked = 0
                    }
                }
                delay(pollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    }

    private fun failed(reason: String): CameraLockResult = CameraLockResult(
        verified = false,
        aeLocked = false,
        focusLocked = false,
        awbLocked = false,
        manualExposure = false,
        settings = null,
        reason = reason,
    )

    companion object {
        const val DEFAULT_AE_WARMUP_MS = 800L
        const val DEFAULT_REMETER_SETTLE_MS = 150L
        const val DEFAULT_FOCUS_SAMPLE_TIMEOUT_MS = 1500L
        const val DEFAULT_FOCUS_SAMPLE_COUNT = 3
        const val DEFAULT_VERIFY_TIMEOUT_MS = 1200L
        const val DEFAULT_VERIFY_CONSECUTIVE_FRAMES = 2
        const val DEFAULT_POLL_INTERVAL_MS = 50L

        private const val AE_MODE_OFF = 0
        private const val AF_MODE_OFF = 0

        /**
         * Evaluates whether a Camera2 capture result confirms the requested lock state.
         *
         * Exposure lock is confirmed when `aeMode == OFF` (manual exposure) or `aeLock == true`.
         * Focus lock is confirmed when requested and `afMode` is either `OFF` or omitted by the device.
         */
        fun verifyCaptureLocked(
            meta: CaptureFrameMetadata,
            expectManualAe: Boolean,
            expectManualAf: Boolean,
        ): LockFrameVerification {
            val aeLocked = CameraLockWatch.aeLocked(meta) == true
            val manualAe = expectManualAe && meta.aeMode == AE_MODE_OFF
            val focusLocked = expectManualAf && (meta.afMode == null || meta.afMode == AF_MODE_OFF)
            val awbLocked = meta.awbLock == true
            return LockFrameVerification(
                aeLocked = aeLocked,
                manualAe = manualAe,
                focusLocked = focusLocked,
                awbLocked = awbLocked,
            )
        }

        /**
         * Maps a display-rotated analysis-image [target] to `PreviewView` pixel coordinates
         * suitable for `PreviewView.meteringPointFactory.createPoint(x, y)`.
         *
         * Returns `null` when image or view dimensions are invalid so the caller can fall back.
         */
        fun mapMeteringToView(
            target: MeteringTarget,
            viewWidth: Float,
            viewHeight: Float,
        ): Pair<Float, Float>? {
            if (target.imageWidth <= 0 || target.imageHeight <= 0) return null
            if (!target.imageX.isFinite() || !target.imageY.isFinite()) return null
            if (!viewWidth.isFinite() || !viewHeight.isFinite() || viewWidth <= 0f || viewHeight <= 0f) {
                return null
            }
            val mapper = PreviewCoordinateMapper(
                imageWidth = target.imageWidth,
                imageHeight = target.imageHeight,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
            )
            val (rawX, rawY) = mapper.imageToView(target.imageX, target.imageY)
            val clampedX = rawX.coerceIn(viewWidth * 0.05f, viewWidth * 0.95f)
            val clampedY = rawY.coerceIn(viewHeight * 0.05f, viewHeight * 0.95f)
            return clampedX to clampedY
        }
    }
}
