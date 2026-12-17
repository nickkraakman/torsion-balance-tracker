package dev.qi.torsionbalance.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CameraAnalysisLifecycleTest {

    @Test
    fun activityDestroyAndRebind_keepsExecutorAliveWithoutRejection() {
        val lifecycle = CameraAnalysisLifecycle()
        val oldActivity = Any()
        val newActivity = Any()
        val unbindCalls = AtomicInteger(0)

        try {
            assertTrue(lifecycle.onBind(oldActivity))
            assertEquals(oldActivity, lifecycle.currentOwner)

            // Activity destroyed on configuration change: unbind camera, keep executor alive.
            assertTrue(lifecycle.onActivityDestroy(oldActivity) { unbindCalls.incrementAndGet() })
            assertEquals(1, unbindCalls.get())
            assertNull(lifecycle.currentOwner)
            assertFalse("Executor must survive Activity.onDestroy", lifecycle.isShutdown)

            // Recreated Activity rebinds and submits frame work to the same executor.
            assertTrue(lifecycle.onBind(newActivity))
            val frameRan = CountDownLatch(1)
            lifecycle.executor.execute { frameRan.countDown() }
            assertTrue(
                "Recreated Activity must be able to execute frames without RejectedExecutionException",
                frameRan.await(2, TimeUnit.SECONDS),
            )
        } finally {
            lifecycle.onViewModelCleared({})
        }
    }

    @Test
    fun staleActivityDestroyAfterRebind_doesNotUnbindNewActivity() {
        val lifecycle = CameraAnalysisLifecycle()
        val oldActivity = Any()
        val newActivity = Any()
        val unbindCalls = AtomicInteger(0)

        try {
            assertTrue(lifecycle.onBind(oldActivity))
            // New Activity binds before old Activity's onDestroy fires.
            assertTrue(lifecycle.onBind(newActivity))

            assertFalse(lifecycle.onActivityDestroy(oldActivity) { unbindCalls.incrementAndGet() })
            assertEquals(0, unbindCalls.get())
            assertEquals(newActivity, lifecycle.currentOwner)
        } finally {
            lifecycle.onViewModelCleared({})
        }
    }

    @Test
    fun viewModelCleared_unbindsShutsDownAndWaitsForInFlightFrame() {
        val lifecycle = CameraAnalysisLifecycle()
        val activity = Any()
        val unbindCalls = AtomicInteger(0)
        val frameStarted = CountDownLatch(1)
        val frameFinished = AtomicInteger(0)

        assertTrue(lifecycle.onBind(activity))
        lifecycle.executor.execute {
            frameStarted.countDown()
            Thread.sleep(80)
            frameFinished.incrementAndGet()
        }
        assertTrue(frameStarted.await(2, TimeUnit.SECONDS))

        val terminated = lifecycle.onViewModelCleared(
            unbindCamera = { unbindCalls.incrementAndGet() },
            awaitTimeoutMs = 2_000L,
        )

        assertTrue("Executor should terminate cleanly after in-flight frame", terminated)
        assertTrue(lifecycle.isShutdown)
        assertTrue(lifecycle.executor.isTerminated)
        assertEquals(1, unbindCalls.get())
        assertEquals(1, frameFinished.get())
        assertNull(lifecycle.currentOwner)
        assertFalse("Bind must refuse once ViewModel is cleared", lifecycle.onBind(Any()))
    }
}
