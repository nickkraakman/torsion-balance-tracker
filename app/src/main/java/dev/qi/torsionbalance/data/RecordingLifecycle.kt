package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.AppMode

/**
 * Enforces the lifecycle invariant that any transition out of [AppMode.RECORDING]
 * (or ViewModel teardown) closes the active recording with its summary rows before
 * leaving recording mode.
 */
internal class RecordingLifecycleController(
    private val isRecorderActive: () -> Boolean,
    private val stopRecorder: () -> Unit,
    private val onAfterStop: () -> Unit = {},
) {
    /**
     * Transitions from [currentMode] to [targetMode]. If leaving [AppMode.RECORDING] or if
     * the recorder is still active while transitioning to a non-recording mode, stops the
     * recorder first. Returns `true` if an active recording was stopped.
     */
    fun ensureClosedForMode(currentMode: AppMode, targetMode: AppMode): Boolean {
        if (targetMode == AppMode.RECORDING) return false
        if (currentMode != AppMode.RECORDING && !isRecorderActive()) return false
        stopRecorder()
        onAfterStop()
        return true
    }

    /** Stops and closes any active recording on teardown (`ViewModel.onCleared`). */
    fun onCleared(): Boolean {
        if (!isRecorderActive()) return false
        stopRecorder()
        onAfterStop()
        return true
    }
}
