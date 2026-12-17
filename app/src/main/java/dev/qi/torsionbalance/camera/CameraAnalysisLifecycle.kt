package dev.qi.torsionbalance.camera

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Coordinates Activity bind/unbind lifecycle vs ViewModel-owned analysis executor lifetime.
 *
 * Activity destruction (e.g., configuration changes) must only unbind the camera session for that
 * Activity while keeping [executor] alive for the recreated Activity. Only permanent ViewModel
 * teardown ([onViewModelCleared]) shuts down [executor] and waits for in-flight frame analysis
 * to finish.
 */
internal class CameraAnalysisLifecycle(
    val executor: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    private val lock = Any()
    private var activeOwner: Any? = null

    val isShutdown: Boolean
        get() = executor.isShutdown

    val currentOwner: Any?
        get() = synchronized(lock) { activeOwner }

    /** Records [owner] as the active camera session owner. Returns false if already shut down. */
    fun onBind(owner: Any): Boolean = synchronized(lock) {
        if (executor.isShutdown) return false
        activeOwner = owner
        true
    }

    /**
     * Unbinds the camera session for [owner] without shutting down [executor].
     *
     * If a newer owner has already rebound before a stale Activity's `onDestroy` runs,
     * [unbindCamera] is skipped so the active Activity's camera session is not disturbed.
     * Returns `true` if [unbindCamera] was invoked.
     */
    fun onActivityDestroy(owner: Any?, unbindCamera: () -> Unit): Boolean {
        val shouldUnbind = synchronized(lock) {
            if (owner != null && activeOwner != null && activeOwner !== owner) {
                false
            } else {
                activeOwner = null
                true
            }
        }
        if (shouldUnbind) {
            unbindCamera()
        }
        return shouldUnbind
    }

    /**
     * Permanently unbinds the camera, shuts down [executor], and waits up to [awaitTimeoutMs]
     * for any in-flight analysis task to finish. Call only from `ViewModel.onCleared()`.
     *
     * Returns `true` if [executor] terminated cleanly within the timeout.
     */
    fun onViewModelCleared(
        unbindCamera: () -> Unit,
        awaitTimeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS,
    ): Boolean {
        synchronized(lock) {
            activeOwner = null
        }
        unbindCamera()
        executor.shutdown()
        return try {
            executor.awaitTermination(awaitTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    companion object {
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 2_000L
    }
}
