package dev.qi.torsionbalance.camera

import dev.qi.torsionbalance.CaptureFrameMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class CameraLockCoordinatorTest {

    private class FakeCameraLockSession(
        override var hasCamera: Boolean = true,
        override var supportsManualSensor: Boolean = true,
        var applyReturnsSuccess: Boolean = true,
        var focusSamplesToProduce: List<Float> = listOf(4.2f, 4.25f, 4.3f),
        var exposureWhileMetering: Triple<Long, Int, Long> = Triple(12_000_000L, 400, 33_333_333L),
        var postApplyCaptureMeta: List<CaptureFrameMetadata> = listOf(
            CaptureFrameMetadata(sensorTimestampNs = 100L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
            CaptureFrameMetadata(sensorTimestampNs = 200L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
            CaptureFrameMetadata(sensorTimestampNs = 300L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
        ),
    ) : CameraLockSession {
        var locked = false
        var lockedSettings: LockedCameraSettings? = null
        var lockedFocus: Float = 0f
        var meteringActive = false
        var unlockForRemeterCalls = 0
        var rollbackCalls = 0
        var meteringActiveDuringFocusSampling = false
        var meteringActiveDuringExposureRead = false
        var appliedSettings: LockedCameraSettings? = null
        var lastMeteringTarget: MeteringTarget? = null

        private val seq = AtomicLong(0L)
        private var latestMeta: CaptureFrameMetadata? = null
        private var sampledExposure: Triple<Long, Int, Long>? = null
        private val collectedFocus = mutableListOf<Float>()
        private var emitJob: Job? = null

        override val isCurrentlyLocked: Boolean
            get() = locked

        override val hasManualExposureState: Boolean
            get() = lockedSettings != null

        override fun captureSequence(): Long = seq.get()

        override fun latestCaptureMetadata(): CaptureFrameMetadata? = latestMeta

        override fun latestConvergedExposure(): Triple<Long, Int, Long>? {
            meteringActiveDuringExposureRead = meteringActive
            return sampledExposure
        }

        override fun clearSampledExposure() {
            sampledExposure = null
        }

        override fun startFocusSampling() {
            meteringActiveDuringFocusSampling = meteringActive
            collectedFocus.clear()
            collectedFocus.addAll(focusSamplesToProduce)
        }

        override fun focusSampleCount(): Int = collectedFocus.size

        override fun stopFocusSampling(): Float? = collectedFocus.lastOrNull()

        override suspend fun unlockForRemetering() {
            unlockForRemeterCalls++
            locked = false
            lockedSettings = null
            lockedFocus = 0f
            meteringActive = false
            sampledExposure = null
        }

        override suspend fun startMeteringWithoutAutoCancel(target: MeteringTarget): Boolean {
            lastMeteringTarget = target
            meteringActive = true
            sampledExposure = exposureWhileMetering
            return true
        }

        override suspend fun applyLockOptions(
            settings: LockedCameraSettings?,
            focusDistance: Float,
            includeAwbLock: Boolean,
            includeAeLockFallback: Boolean,
        ): Boolean {
            appliedSettings = settings
            if (!applyReturnsSuccess) return false
            if (includeAwbLock) {
                emitJob?.cancel()
                emitJob = CoroutineScope(Dispatchers.Default).launch {
                    for (meta in postApplyCaptureMeta) {
                        delay(15)
                        latestMeta = meta
                        seq.incrementAndGet()
                    }
                }
            }
            return true
        }

        override suspend fun rebindWithPendingLock(
            settings: LockedCameraSettings,
            includeAwbLock: Boolean,
        ): Boolean = hasCamera

        override suspend fun rollbackUnlocked() {
            rollbackCalls++
            emitJob?.cancel()
            locked = false
            lockedSettings = null
            lockedFocus = 0f
            meteringActive = false
            sampledExposure = null
        }

        override fun markLockVerified(
            settings: LockedCameraSettings?,
            focusDistance: Float,
            awbLockAllowed: Boolean,
        ) {
            locked = true
            lockedSettings = settings
            lockedFocus = focusDistance
        }
    }

    private fun fastCoordinator() = CameraLockCoordinator(
        aeWarmupMs = 10L,
        remeterSettleMs = 5L,
        focusSampleTimeoutMs = 50L,
        focusSampleCount = 3,
        verifyTimeoutMs = 400L,
        verifyConsecutiveFrames = 2,
        pollIntervalMs = 5L,
    )

    @Test
    fun sampleAndLock_keepsMeteringActiveThroughFocusAndExposureSampling_andVerifiesCaptureResults() =
        runBlocking {
            val session = FakeCameraLockSession(
                exposureWhileMetering = Triple(15_000_000L, 250, 33_333_333L),
                postApplyCaptureMeta = listOf(
                    // First frame still transitioning (auto AE), followed by confirmed manual AE/AF frames.
                    CaptureFrameMetadata(sensorTimestampNs = 1L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
                    CaptureFrameMetadata(sensorTimestampNs = 2L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
                    CaptureFrameMetadata(sensorTimestampNs = 3L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
                    CaptureFrameMetadata(sensorTimestampNs = 4L, aeMode = 0, aeLock = false, awbLock = true, afMode = 0),
                ),
            )
            val coordinator = fastCoordinator()
            val target = MeteringTarget(imageX = 200f, imageY = 300f, imageWidth = 720, imageHeight = 1280)

            val result = coordinator.sampleAndLock(session, target)

            assertTrue(result.verified)
            assertTrue(result.aeLocked)
            assertTrue(result.focusLocked)
            assertTrue(result.awbLocked)
            assertTrue(result.manualExposure)
            assertTrue("Metering must remain active during focus sampling", session.meteringActiveDuringFocusSampling)
            assertTrue("Metering must remain active when reading converged exposure", session.meteringActiveDuringExposureRead)
            assertTrue(session.isCurrentlyLocked)
            assertEquals(15_000_000L, result.settings?.exposureTimeNs)
            assertEquals(250, result.settings?.sensitivity)
            assertEquals(4.3f, result.settings?.focusDistance ?: 0f, 1e-4f)
            assertEquals(0, session.unlockForRemeterCalls)
            assertEquals(0, session.rollbackCalls)
        }

    @Test
    fun recalibrationRelock_unlocksAndRemetersFreshExposureInsteadOfKeepingOldManualValues() =
        runBlocking {
            val session = FakeCameraLockSession(
                exposureWhileMetering = Triple(8_000_000L, 100, 33_333_333L),
            )
            val coordinator = fastCoordinator()

            // First lock under bright lighting.
            val first = coordinator.sampleAndLock(session, MeteringTarget.CENTER)
            assertTrue(first.verified)
            assertEquals(8_000_000L, first.settings?.exposureTimeNs)
            assertEquals(100, first.settings?.sensitivity)

            // Lighting changes (darker scene) and user recalibrates / re-locks.
            session.exposureWhileMetering = Triple(25_000_000L, 800, 33_333_333L)
            val second = coordinator.sampleAndLock(session, MeteringTarget.CENTER)

            assertTrue(second.verified)
            assertEquals("Re-lock must unlock prior lock before re-metering", 1, session.unlockForRemeterCalls)
            assertEquals(25_000_000L, second.settings?.exposureTimeNs)
            assertEquals(800, second.settings?.sensitivity)
            assertEquals(25_000_000L, session.appliedSettings?.exposureTimeNs)
            assertEquals(800, session.appliedSettings?.sensitivity)
        }

    @Test
    fun sampleAndLock_failsAndRollsBackWhenCaptureResultsNeverConfirmAeLock() = runBlocking {
        val session = FakeCameraLockSession(
            postApplyCaptureMeta = listOf(
                CaptureFrameMetadata(sensorTimestampNs = 1L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
                CaptureFrameMetadata(sensorTimestampNs = 2L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
                CaptureFrameMetadata(sensorTimestampNs = 3L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
            ),
        )
        val coordinator = fastCoordinator()

        val result = coordinator.sampleAndLock(session, MeteringTarget.CENTER)

        assertFalse("Must not report verified when camera stays in auto AE", result.verified)
        assertFalse(result.aeLocked)
        assertNull(result.settings)
        assertNotNull(result.reason)
        assertFalse("Session must not be left marked locked on failure", session.isCurrentlyLocked)
        assertEquals(1, session.rollbackCalls)
    }

    @Test
    fun sampleAndLock_failsAndRollsBackWhenApplyRequestRejected() = runBlocking {
        val session = FakeCameraLockSession(applyReturnsSuccess = false)
        val coordinator = fastCoordinator()

        val result = coordinator.sampleAndLock(session, MeteringTarget.CENTER)

        assertFalse(result.verified)
        assertFalse(session.isCurrentlyLocked)
        assertEquals(1, session.rollbackCalls)
    }

    @Test
    fun sampleAndLock_aeLockFallbackDevice_verifiesWhenAeLockIsTrueAndReportsNoManualSettings() =
        runBlocking {
            val session = FakeCameraLockSession(
                supportsManualSensor = false,
                focusSamplesToProduce = emptyList(),
                postApplyCaptureMeta = listOf(
                    CaptureFrameMetadata(sensorTimestampNs = 1L, aeMode = 1, aeLock = true, awbLock = true, afMode = 4),
                    CaptureFrameMetadata(sensorTimestampNs = 2L, aeMode = 1, aeLock = true, awbLock = true, afMode = 4),
                    CaptureFrameMetadata(sensorTimestampNs = 3L, aeMode = 1, aeLock = true, awbLock = true, afMode = 4),
                ),
            )
            val coordinator = fastCoordinator()

            val result = coordinator.sampleAndLock(session, MeteringTarget.CENTER)

            assertTrue(result.verified)
            assertTrue(result.aeLocked)
            assertFalse(result.manualExposure)
            assertFalse(result.focusLocked)
            assertNull(result.settings)
            assertTrue(session.isCurrentlyLocked)
        }

    @Test
    fun restorePersistedLock_verifiesCaptureResults_andRollsBackIfCameraDoesNotLock() = runBlocking {
        val saved = LockedCameraSettings(
            exposureTimeNs = 10_000_000L,
            sensitivity = 200,
            frameDurationNs = 33_333_333L,
            focusDistance = 3.5f,
        )
        val failingSession = FakeCameraLockSession(
            postApplyCaptureMeta = listOf(
                CaptureFrameMetadata(sensorTimestampNs = 1L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
                CaptureFrameMetadata(sensorTimestampNs = 2L, aeMode = 1, aeLock = false, awbLock = false, afMode = 4),
            ),
        )
        val coordinator = fastCoordinator()

        val failed = coordinator.restorePersistedLock(failingSession, saved)
        assertFalse(failed.verified)
        assertFalse(failingSession.isCurrentlyLocked)
        assertEquals(1, failingSession.rollbackCalls)

        val goodSession = FakeCameraLockSession()
        val ok = coordinator.restorePersistedLock(goodSession, saved)
        assertTrue(ok.verified)
        assertTrue(ok.focusLocked)
        assertTrue(goodSession.isCurrentlyLocked)
    }

    @Test
    fun mapMeteringToView_mapsPortraitAnalysisCoordinatesWithFillCenterAndClamping() {
        // Portrait 720x1280 analysis frame displayed in a 1080x2160 FILL_CENTER PreviewView:
        // scale = max(1080/720=1.5, 2160/1280=1.6875) = 1.6875; offsetX = (1080 - 1215)/2 = -67.5
        val target = MeteringTarget(imageX = 360f, imageY = 320f, imageWidth = 720, imageHeight = 1280)
        val mapped = CameraLockCoordinator.mapMeteringToView(target, viewWidth = 1080f, viewHeight = 2160f)
        assertNotNull(mapped)
        assertEquals(540f, mapped!!.first, 1e-2f)
        assertEquals(540f, mapped.second, 1e-2f)

        // Point cropped outside left edge clamps safely to 5% margin inside view.
        val edgeTarget = MeteringTarget(imageX = 5f, imageY = 1275f, imageWidth = 720, imageHeight = 1280)
        val clamped = CameraLockCoordinator.mapMeteringToView(edgeTarget, viewWidth = 1080f, viewHeight = 2160f)
        assertNotNull(clamped)
        assertEquals(54f, clamped!!.first, 1e-2f) // 0.05 * 1080
        assertEquals(2052f, clamped.second, 1e-2f) // 0.95 * 2160

        // Invalid dimensions return null so caller falls back cleanly.
        assertNull(CameraLockCoordinator.mapMeteringToView(target, viewWidth = 0f, viewHeight = 2160f))
        assertNull(CameraLockCoordinator.mapMeteringToView(MeteringTarget(10f, 10f, 0, 1280), 1080f, 2160f))
    }
}
