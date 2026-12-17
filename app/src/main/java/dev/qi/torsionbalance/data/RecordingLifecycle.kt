package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.AppMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Enforces the lifecycle invariant that any transition out of [AppMode.RECORDING]
 * (or ViewModel teardown) closes the active recording with its summary rows before
 * leaving recording mode, while running blocking CSV finalization off the UI thread.
 */
internal class RecordingLifecycleController(
    private val isRecorderActive: () -> Boolean,
    private val stopRecorder: () -> Unit,
    private val onPrepareStop: () -> Unit = {},
    private val onAfterStop: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    var isStopping: Boolean = false
        private set

    private val stopStateLock = Any()

    /**
     * Synchronous mode-leave guard (for synchronous callers and tests).
     */
    fun ensureClosedForMode(currentMode: AppMode, targetMode: AppMode): Boolean {
        if (targetMode == AppMode.RECORDING) return false
        if (currentMode != AppMode.RECORDING && !isRecorderActive()) return false
        onPrepareStop()
        stopRecorder()
        onAfterStop()
        return true
    }

    /**
     * Asynchronous mode-leave guard: immediately runs [onPrepareStop] on the caller thread
     * so recording stops accepting frames at once, executes [stopRecorder] on [ioDispatcher]
     * under [NonCancellable], and invokes [onAfterStop] once finalization finishes.
     *
     * Concurrent duplicate calls while a stop is already in flight return `false`.
     */
    suspend fun ensureClosedForModeAsync(currentMode: AppMode, targetMode: AppMode): Boolean {
        if (targetMode == AppMode.RECORDING) return false
        synchronized(stopStateLock) {
            if (isStopping) return false
            if (currentMode != AppMode.RECORDING && !isRecorderActive()) return false
            isStopping = true
        }
        onPrepareStop()
        try {
            withContext(ioDispatcher + NonCancellable) {
                stopRecorder()
            }
        } finally {
            synchronized(stopStateLock) {
                isStopping = false
            }
        }
        onAfterStop()
        return true
    }

    /** Stops and closes any active recording synchronously on teardown (`ViewModel.onCleared`). */
    fun onCleared(): Boolean {
        if (!isRecorderActive() && !isStopping) return false
        onPrepareStop()
        stopRecorder()
        onAfterStop()
        return true
    }
}
