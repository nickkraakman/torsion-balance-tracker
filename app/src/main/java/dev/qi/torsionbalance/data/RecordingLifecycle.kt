package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.AppMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Result of a recording-stop attempt through [RecordingLifecycleController].
 */
internal data class StopOutcome(
    val stopped: Boolean,
    val result: StopRecordingResult? = null,
) {
    fun statusMessage(): String = when {
        result?.error != null -> {
            val detail = result.error.message?.takeIf { it.isNotBlank() }
                ?: result.error::class.java.simpleName
            "Recording incomplete — storage error while saving: $detail"
        }
        result?.annotationWarning != null -> {
            val detail = result.annotationWarning.message?.takeIf { it.isNotBlank() }
                ?: result.annotationWarning::class.java.simpleName
            "Recording stopped (note annotation skipped: $detail)"
        }
        else -> "Recording stopped"
    }
}

/**
 * Enforces the lifecycle invariant that any transition out of [AppMode.RECORDING]
 * (or ViewModel teardown) closes the active recording with its summary rows before
 * leaving recording mode, while running blocking CSV finalization off the UI thread.
 */
internal class RecordingLifecycleController(
    private val isRecorderActive: () -> Boolean,
    private val stopRecorder: () -> Any?,
    private val onPrepareStop: () -> Unit = {},
    private val onAfterStop: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    var isStopping: Boolean = false
        private set

    @Volatile
    var lastStopResult: StopRecordingResult? = null
        private set

    private val stopStateLock = Any()

    /**
     * Synchronous mode-leave guard (for synchronous callers and tests).
     */
    fun ensureClosedForMode(currentMode: AppMode, targetMode: AppMode): Boolean =
        stopForMode(currentMode, targetMode).stopped

    fun stopForMode(currentMode: AppMode, targetMode: AppMode): StopOutcome {
        if (targetMode == AppMode.RECORDING) return StopOutcome(stopped = false)
        if (currentMode != AppMode.RECORDING && !isRecorderActive()) return StopOutcome(stopped = false)
        onPrepareStop()
        val stopResult = invokeStopRecorder()
        onAfterStop()
        return StopOutcome(stopped = true, result = stopResult)
    }

    /**
     * Asynchronous mode-leave guard: immediately runs [onPrepareStop] on the caller thread
     * so recording stops accepting frames at once, executes [stopRecorder] on [ioDispatcher]
     * under [NonCancellable], and invokes [onAfterStop] once finalization finishes.
     *
     * Concurrent duplicate calls while a stop is already in flight return `false`.
     */
    suspend fun ensureClosedForModeAsync(currentMode: AppMode, targetMode: AppMode): Boolean =
        stopForModeAsync(currentMode, targetMode).stopped

    suspend fun stopForModeAsync(currentMode: AppMode, targetMode: AppMode): StopOutcome {
        if (targetMode == AppMode.RECORDING) return StopOutcome(stopped = false)
        synchronized(stopStateLock) {
            if (isStopping) return StopOutcome(stopped = false)
            if (currentMode != AppMode.RECORDING && !isRecorderActive()) return StopOutcome(stopped = false)
            isStopping = true
        }
        onPrepareStop()
        val stopResult = try {
            withContext(ioDispatcher + NonCancellable) {
                invokeStopRecorder()
            }
        } finally {
            synchronized(stopStateLock) {
                isStopping = false
            }
        }
        onAfterStop()
        return StopOutcome(stopped = true, result = stopResult)
    }

    /** Stops and closes any active recording synchronously on teardown (`ViewModel.onCleared`). */
    fun onCleared(): Boolean {
        if (!isRecorderActive() && !isStopping) return false
        onPrepareStop()
        invokeStopRecorder()
        onAfterStop()
        return true
    }

    private fun invokeStopRecorder(): StopRecordingResult? {
        val raw = stopRecorder()
        val typed = raw as? StopRecordingResult
        lastStopResult = typed
        return typed
    }
}
