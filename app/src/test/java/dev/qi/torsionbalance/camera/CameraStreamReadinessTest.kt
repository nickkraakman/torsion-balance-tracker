package dev.qi.torsionbalance.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for Item 20 (M19):
 * Recording must require camera permission, OpenCV readiness, an active bound camera session,
 * and a recent analyzed frame (rejecting missing/stalled streams while allowing recording once
 * live frames arrive).
 */
class CameraStreamReadinessTest {

    @Test
    fun rejectsRecordingWithoutCameraPermission() {
        var now = 1_000L
        val readiness = CameraStreamReadiness(maxFrameAgeMs = 1_500L, nowMs = { now })
        readiness.setOpenCvReady(true)
        readiness.onFrameReceived()

        val result = readiness.checkForRecording(isCameraBound = true)
        assertTrue(result is CameraStreamReadiness.Check.NotReady)
        assertTrue((result as CameraStreamReadiness.Check.NotReady).reason.contains("permission", ignoreCase = true))
    }

    @Test
    fun rejectsRecordingWhenOpenCvUnavailableOrCameraNotBound() {
        var now = 1_000L
        val readiness = CameraStreamReadiness(maxFrameAgeMs = 1_500L, nowMs = { now })
        readiness.setCameraPermissionGranted(true)

        val noCv = readiness.checkForRecording(isCameraBound = true)
        assertTrue(noCv is CameraStreamReadiness.Check.NotReady)
        assertTrue((noCv as CameraStreamReadiness.Check.NotReady).reason.contains("OpenCV"))

        readiness.setOpenCvReady(true)
        readiness.onFrameReceived()
        val unbound = readiness.checkForRecording(isCameraBound = false)
        assertTrue(unbound is CameraStreamReadiness.Check.NotReady)
        assertTrue((unbound as CameraStreamReadiness.Check.NotReady).reason.contains("not active"))
    }

    @Test
    fun rejectsRecordingBeforeAnyFrameArrives_andWhenStreamStalls() {
        var now = 10_000L
        val readiness = CameraStreamReadiness(maxFrameAgeMs = 1_500L, nowMs = { now })
        readiness.setCameraPermissionGranted(true)
        readiness.setOpenCvReady(true)

        // Bound with permission, but no frame has ever arrived yet.
        val noFrames = readiness.checkForRecording(isCameraBound = true)
        assertTrue(noFrames is CameraStreamReadiness.Check.NotReady)
        assertTrue((noFrames as CameraStreamReadiness.Check.NotReady).reason.contains("Waiting"))

        // First frame arrives -> ready.
        readiness.onFrameReceived()
        assertEquals(CameraStreamReadiness.Check.Ready, readiness.checkForRecording(isCameraBound = true))

        // Still ready right up to maxFrameAgeMs.
        now += 1_500L
        assertEquals(CameraStreamReadiness.Check.Ready, readiness.checkForRecording(isCameraBound = true))

        // One millisecond past maxFrameAgeMs -> stream considered stalled.
        now += 1L
        val stalled = readiness.checkForRecording(isCameraBound = true)
        assertTrue(stalled is CameraStreamReadiness.Check.NotReady)
        assertTrue((stalled as CameraStreamReadiness.Check.NotReady).reason.contains("stalled"))

        // Fresh frame recovers readiness immediately.
        readiness.onFrameReceived()
        assertEquals(CameraStreamReadiness.Check.Ready, readiness.checkForRecording(isCameraBound = true))
    }

    @Test
    fun revokingPermissionOrRebindingClearsPriorFrameReadiness() {
        var now = 5_000L
        val readiness = CameraStreamReadiness(maxFrameAgeMs = 1_500L, nowMs = { now })
        readiness.setCameraPermissionGranted(true)
        readiness.setOpenCvReady(true)
        readiness.onFrameReceived()
        assertEquals(CameraStreamReadiness.Check.Ready, readiness.checkForRecording(isCameraBound = true))

        // Revoking and re-granting permission must require a new frame.
        readiness.setCameraPermissionGranted(false)
        readiness.setCameraPermissionGranted(true)
        assertTrue(readiness.checkForRecording(isCameraBound = true) is CameraStreamReadiness.Check.NotReady)

        // New frame restores readiness; rebind reset clears it until the new session delivers a frame.
        readiness.onFrameReceived()
        assertEquals(CameraStreamReadiness.Check.Ready, readiness.checkForRecording(isCameraBound = true))
        readiness.resetFrames()
        assertTrue(readiness.checkForRecording(isCameraBound = true) is CameraStreamReadiness.Check.NotReady)
    }
}
