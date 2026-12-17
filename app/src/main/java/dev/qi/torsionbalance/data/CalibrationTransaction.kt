package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.AppMode
import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.CalibrationStep

/**
 * Transactional coordinator for calibration and recalibration.
 *
 * While a calibration draft is active, every wizard step mutates only the in-memory draft
 * (with [CalibrationState.calibrationComplete] forced to `false`), leaving the persisted store
 * completely untouched until [prepareCommit] validates the complete state for a single atomic
 * store write. An interrupted recalibration therefore never leaves the persisted store with
 * `calibrationComplete = true` and a mix of old and new calibration fields.
 */
class CalibrationTransaction(
    initialPersisted: CalibrationState = CalibrationState(),
) {
    sealed class CommitResult {
        data class Ready(val state: CalibrationState) : CommitResult()
        data class Invalid(val reason: String) : CommitResult()
    }

    private val lock = Any()
    private var persisted: CalibrationState = initialPersisted
    private var draft: CalibrationState? = null

    val isActive: Boolean
        get() = synchronized(lock) { draft != null }

    /** Effective state for live tracking & UI: the active draft when calibrating, else persisted. */
    val effectiveState: CalibrationState
        get() = synchronized(lock) { draft ?: persisted }

    val persistedState: CalibrationState
        get() = synchronized(lock) { persisted }

    /**
     * Records a new snapshot from DataStore. If a calibration draft is active, non-calibration
     * preferences (sample rate, Kalman, LED, tracking robustness) are merged onto the draft while
     * preserving all in-progress calibration fields and keeping `calibrationComplete = false`.
     */
    fun onPersistedChanged(nextPersisted: CalibrationState): CalibrationState = synchronized(lock) {
        persisted = nextPersisted
        val currentDraft = draft
        if (currentDraft != null) {
            val merged = mergePreferencesIntoDraft(currentDraft, nextPersisted)
            draft = merged
            merged
        } else {
            nextPersisted
        }
    }

    /**
     * Starts a fresh calibration draft based on the persisted non-calibration preferences (and
     * optional persisted arm length / sign direction), clearing all geometry & camera-lock fields
     * and setting `calibrationComplete = false`.
     */
    fun begin(): CalibrationState = synchronized(lock) {
        val defaults = CalibrationState()
        val fresh = persisted.copy(
            mmPerPixel = defaults.mmPerPixel,
            zeroXRelPx = defaults.zeroXRelPx,
            armSeedX = defaults.armSeedX,
            armSeedY = defaults.armSeedY,
            refSeedX = defaults.refSeedX,
            refSeedY = defaults.refSeedY,
            blobAreaMin = defaults.blobAreaMin,
            blobAreaMax = defaults.blobAreaMax,
            refBlobAreaMin = defaults.refBlobAreaMin,
            refBlobAreaMax = defaults.refBlobAreaMax,
            cameraLocked = defaults.cameraLocked,
            exposureTimeNs = defaults.exposureTimeNs,
            isoSensitivity = defaults.isoSensitivity,
            frameDurationNs = defaults.frameDurationNs,
            focusDistance = defaults.focusDistance,
            calibrationComplete = false,
        )
        draft = fresh
        fresh
    }

    /**
     * Mutates the active draft in memory without touching the persisted state.
     * Always enforces `calibrationComplete = false` on the draft.
     */
    fun updateDraft(transform: (CalibrationState) -> CalibrationState): CalibrationState? =
        synchronized(lock) {
            val current = draft ?: return null
            val updated = transform(current).copy(calibrationComplete = false)
            draft = updated
            updated
        }

    /**
     * Validates the active draft (after applying [finalTransform]) and builds the candidate state
     * with `calibrationComplete = true` for a single atomic DataStore write.
     *
     * Does not clear the draft until [markCommitted] is called after the store write completes.
     */
    fun prepareCommit(
        finalTransform: (CalibrationState) -> CalibrationState = { it },
    ): CommitResult = synchronized(lock) {
        val current = draft ?: return CommitResult.Invalid("No calibration in progress")
        val candidate = finalTransform(current).copy(calibrationComplete = true)
        if (!hasValidSeeds(candidate)) {
            return CommitResult.Invalid("Marker positions must be calibrated before completing")
        }
        when (val check = CalibrationValidation.validateForRecording(candidate)) {
            is CalibrationValidation.RecordingCheck.Invalid -> CommitResult.Invalid(check.reason)
            CalibrationValidation.RecordingCheck.Valid -> CommitResult.Ready(candidate)
        }
    }

    /** Marks the active draft committed once the single atomic store write has succeeded. */
    fun markCommitted(committed: CalibrationState): CalibrationState = synchronized(lock) {
        persisted = committed
        draft = null
        committed
    }

    /** Discards any in-progress draft and returns the untouched persisted state. */
    fun cancel(): CalibrationState = synchronized(lock) {
        draft = null
        persisted
    }

    companion object {
        fun hasValidSeeds(state: CalibrationState): Boolean =
            state.armSeedX.isFinite() && state.armSeedY.isFinite() &&
                state.refSeedX.isFinite() && state.refSeedY.isFinite() &&
                state.armSeedX > 0f && state.armSeedY > 0f &&
                state.refSeedX > 0f && state.refSeedY > 0f

        /**
         * Copies all transactional calibration fields from [committed] onto [latestPersisted]
         * inside a single DataStore transaction, preserving any concurrent non-calibration
         * preferences (sample rate, Kalman, LED, tracking robustness).
         */
        fun applyCalibrationTo(
            latestPersisted: CalibrationState,
            committed: CalibrationState,
        ): CalibrationState = latestPersisted.copy(
            mmPerPixel = committed.mmPerPixel,
            zeroXRelPx = committed.zeroXRelPx,
            signMultiplier = committed.signMultiplier,
            signConfigured = committed.signConfigured,
            armLengthMm = committed.armLengthMm,
            armSeedX = committed.armSeedX,
            armSeedY = committed.armSeedY,
            refSeedX = committed.refSeedX,
            refSeedY = committed.refSeedY,
            blobAreaMin = committed.blobAreaMin,
            blobAreaMax = committed.blobAreaMax,
            refBlobAreaMin = committed.refBlobAreaMin,
            refBlobAreaMax = committed.refBlobAreaMax,
            cameraLocked = committed.cameraLocked,
            exposureTimeNs = committed.exposureTimeNs,
            isoSensitivity = committed.isoSensitivity,
            frameDurationNs = committed.frameDurationNs,
            focusDistance = committed.focusDistance,
            calibrationComplete = committed.calibrationComplete,
        )

        /**
         * Refreshes non-calibration preferences onto an in-progress draft without overwriting
         * any calibration fields being edited.
         */
        fun mergePreferencesIntoDraft(
            draft: CalibrationState,
            latestPersisted: CalibrationState,
        ): CalibrationState = draft.copy(
            sampleRate = latestPersisted.sampleRate,
            kalmanProcessNoise = latestPersisted.kalmanProcessNoise,
            kalmanMeasurementNoise = latestPersisted.kalmanMeasurementNoise,
            flashAutoMark = latestPersisted.flashAutoMark,
            flashRoiX = latestPersisted.flashRoiX,
            flashRoiY = latestPersisted.flashRoiY,
            flashThreshold = latestPersisted.flashThreshold,
            lostFrameThreshold = latestPersisted.lostFrameThreshold,
            armJumpMaxPx = latestPersisted.armJumpMaxPx,
            refJumpMaxPx = latestPersisted.refJumpMaxPx,
            calibrationComplete = false,
        )

        /**
         * Pure guard deciding whether the tracker may be seeded from stored calibration on a frame.
         * Never restores old seeds while a calibration wizard is in progress.
         */
        fun shouldRestoreTrackerFromStore(
            cal: CalibrationState,
            mode: AppMode,
            step: CalibrationStep,
            trackerAlreadyRestored: Boolean,
            trackerFullySeeded: Boolean,
            calibrationInProgress: Boolean,
        ): Boolean {
            if (trackerAlreadyRestored || trackerFullySeeded) return false
            if (calibrationInProgress) return false
            if (mode == AppMode.CALIBRATE && step != CalibrationStep.SET_SIGN_NUDGE) return false
            if (!cal.calibrationComplete) return false
            if (!hasValidSeeds(cal)) return false
            return true
        }
    }
}
