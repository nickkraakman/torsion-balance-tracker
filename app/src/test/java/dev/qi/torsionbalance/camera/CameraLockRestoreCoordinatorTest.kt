package dev.qi.torsionbalance.camera

import dev.qi.torsionbalance.CalibrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraLockRestoreCoordinatorTest {

    private fun verifiedResult(settings: LockedCameraSettings? = null) = CameraLockResult(
        verified = true,
        aeLocked = true,
        focusLocked = (settings?.focusDistance ?: 0f) > 0f,
        awbLocked = true,
        manualExposure = settings != null,
        settings = settings,
    )

    @Test
    fun restoreIfNeeded_waitsForDelayedDataStoreHydration_beforeRestoringPersistedLock() = runBlocking {
        val dataStoreReady = CompletableDeferred<CalibrationState>()
        val coordinator = CameraLockRestoreCoordinator(frameSizeWaitTimeoutMs = 100L, frameSizePollIntervalMs = 5L)

        var restoredSettings: LockedCameraSettings? = null
        var cameraLocked = false

        val restoreJob = async {
            coordinator.restoreIfNeeded(
                awaitPersistedCalibration = { dataStoreReady.await() },
                isCalibrationInProgress = { false },
                isCameraLocked = { cameraLocked },
                currentFrameSize = { 0 to 0 },
                restorePersisted = { settings ->
                    restoredSettings = settings
                    cameraLocked = true
                    verifiedResult(settings)
                },
                sampleAndLockLegacy = { error("Should not fall back to legacy metering") },
            )
        }

        // Camera finished binding before DataStore emitted; restore must still be waiting.
        delay(20)
        assertFalse(restoreJob.isCompleted)

        val persisted = CalibrationState(
            cameraLocked = true,
            exposureTimeNs = 16_000_000L,
            isoSensitivity = 320,
            frameDurationNs = 33_333_333L,
            focusDistance = 4.5f,
            calibrationComplete = true,
        )
        dataStoreReady.complete(persisted)

        val outcome = restoreJob.await()
        assertTrue(outcome is CameraLockRestoreCoordinator.Outcome.Restored)
        val restored = outcome as CameraLockRestoreCoordinator.Outcome.Restored
        assertFalse(restored.persistSettings)
        assertEquals(16_000_000L, restoredSettings?.exposureTimeNs)
        assertEquals(320, restoredSettings?.sensitivity)
        assertEquals(4.5f, restoredSettings?.focusDistance ?: 0f, 1e-4f)
    }

    @Test
    fun restoreIfNeeded_skipsWhenCalibrationStartsBeforeDataStoreFinishes() = runBlocking {
        val dataStoreReady = CompletableDeferred<CalibrationState>()
        val coordinator = CameraLockRestoreCoordinator(frameSizeWaitTimeoutMs = 100L, frameSizePollIntervalMs = 5L)
        var calibrating = false
        var restoreCalled = false

        val restoreJob = async {
            coordinator.restoreIfNeeded(
                awaitPersistedCalibration = { dataStoreReady.await() },
                isCalibrationInProgress = { calibrating },
                isCameraLocked = { false },
                currentFrameSize = { 720 to 1280 },
                restorePersisted = {
                    restoreCalled = true
                    verifiedResult(it)
                },
                sampleAndLockLegacy = {
                    restoreCalled = true
                    verifiedResult()
                },
            )
        }

        calibrating = true
        dataStoreReady.complete(
            CalibrationState(
                cameraLocked = true,
                exposureTimeNs = 12_000_000L,
                isoSensitivity = 200,
            ),
        )

        val outcome = restoreJob.await()
        assertEquals(CameraLockRestoreCoordinator.Outcome.Skipped, outcome)
        assertFalse(restoreCalled)
    }

    @Test
    fun restoreIfNeeded_legacyCalibration_waitsForFrameDimensionsAndMetersOnSavedArmSeed() = runBlocking {
        val coordinator = CameraLockRestoreCoordinator(frameSizeWaitTimeoutMs = 200L, frameSizePollIntervalMs = 5L)
        var frameSize = 0 to 0
        var meteredTarget: MeteringTarget? = null
        val sampled = LockedCameraSettings(11_000_000L, 180, 33_333_333L, 3.2f)

        val frameProducer = launch {
            delay(25)
            frameSize = 720 to 1280
        }

        val outcome = coordinator.restoreIfNeeded(
            awaitPersistedCalibration = {
                CalibrationState(
                    cameraLocked = true,
                    exposureTimeNs = 0L,
                    isoSensitivity = 0,
                    armSeedX = 180f,
                    armSeedY = 640f,
                )
            },
            isCalibrationInProgress = { false },
            isCameraLocked = { false },
            currentFrameSize = { frameSize },
            restorePersisted = { error("Legacy calibration has no saved AE/ISO") },
            sampleAndLockLegacy = { target ->
                meteredTarget = target
                verifiedResult(sampled)
            },
        )
        frameProducer.join()

        assertTrue(outcome is CameraLockRestoreCoordinator.Outcome.Restored)
        assertTrue((outcome as CameraLockRestoreCoordinator.Outcome.Restored).persistSettings)
        assertEquals(MeteringTarget(180f, 640f, 720, 1280), meteredTarget)
    }

    @Test
    fun restoreIfNeeded_serializesConcurrentCalls_soSecondCallSkipsOnceLocked() = runBlocking {
        val coordinator = CameraLockRestoreCoordinator(frameSizeWaitTimeoutMs = 100L, frameSizePollIntervalMs = 5L)
        var cameraLocked = false
        var restoreCount = 0
        val saved = CalibrationState(
            cameraLocked = true,
            exposureTimeNs = 10_000_000L,
            isoSensitivity = 100,
        )

        val first = async {
            coordinator.restoreIfNeeded(
                awaitPersistedCalibration = { saved },
                isCalibrationInProgress = { false },
                isCameraLocked = { cameraLocked },
                currentFrameSize = { 720 to 1280 },
                restorePersisted = { settings ->
                    delay(20)
                    restoreCount++
                    cameraLocked = true
                    verifiedResult(settings)
                },
                sampleAndLockLegacy = { verifiedResult() },
            )
        }
        val second = async {
            coordinator.restoreIfNeeded(
                awaitPersistedCalibration = { saved },
                isCalibrationInProgress = { false },
                isCameraLocked = { cameraLocked },
                currentFrameSize = { 720 to 1280 },
                restorePersisted = { settings ->
                    restoreCount++
                    cameraLocked = true
                    verifiedResult(settings)
                },
                sampleAndLockLegacy = { verifiedResult() },
            )
        }

        val outcomes = listOf(first.await(), second.await())
        assertEquals(1, restoreCount)
        assertEquals(1, outcomes.count { it is CameraLockRestoreCoordinator.Outcome.Restored })
        assertEquals(1, outcomes.count { it is CameraLockRestoreCoordinator.Outcome.Skipped })
    }
}
