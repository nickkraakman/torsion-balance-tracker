package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.AppMode
import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.CalibrationStep
import dev.qi.torsionbalance.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationTransactionTest {

    private fun completedCalibration(): CalibrationState = CalibrationState(
        mmPerPixel = 0.05,
        zeroXRelPx = 120.0,
        signMultiplier = 1.0,
        signConfigured = true,
        armLengthMm = 100.0,
        armSeedX = 400f,
        armSeedY = 200f,
        refSeedX = 150f,
        refSeedY = 200f,
        blobAreaMin = 80.0,
        blobAreaMax = 320.0,
        refBlobAreaMin = 90.0,
        refBlobAreaMax = 360.0,
        cameraLocked = true,
        exposureTimeNs = 10_000_000L,
        isoSensitivity = 200,
        frameDurationNs = 33_333_333L,
        focusDistance = 2.5f,
        calibrationComplete = true,
        sampleRate = SampleRate.HZ_10,
        flashRoiX = 50,
        flashRoiY = 60,
    )

    @Test
    fun interruptedRecalibration_leavesPersistedStoreUntouchedAndConsistent() {
        val original = completedCalibration()
        val tx = CalibrationTransaction(original)

        val draftStart = tx.begin()
        assertTrue(tx.isActive)
        assertFalse(draftStart.calibrationComplete)
        assertEquals(0f, draftStart.armSeedX, 0f)
        assertEquals(0f, draftStart.refSeedX, 0f)
        assertEquals(0.0, draftStart.mmPerPixel, 0.0)
        assertFalse(draftStart.cameraLocked)
        // Non-calibration preferences & optional saved sign/arm length stay available in draft.
        assertEquals(SampleRate.HZ_10, draftStart.sampleRate)
        assertEquals(100.0, draftStart.armLengthMm, 0.0)
        assertTrue(draftStart.signConfigured)

        // Simulate tapping new arm, new ref, and setting a new scale — then app is killed before Zero.
        tx.updateDraft { it.copy(armSeedX = 510f, armSeedY = 210f, blobAreaMin = 60.0, blobAreaMax = 240.0) }
        tx.updateDraft { it.copy(refSeedX = 180f, refSeedY = 215f, refBlobAreaMin = 70.0, refBlobAreaMax = 280.0) }
        val midDraft = tx.updateDraft { it.copy(mmPerPixel = 0.08, calibrationComplete = true) }!!

        // Draft must never claim calibrationComplete before commit.
        assertFalse(midDraft.calibrationComplete)
        assertEquals(0.08, tx.effectiveState.mmPerPixel, 0.0)

        // Persisted state was NEVER partially overwritten: no mix of new scale + old zero.
        assertEquals(original, tx.persistedState)
        assertTrue(tx.persistedState.calibrationComplete)
        assertEquals(0.05, tx.persistedState.mmPerPixel, 0.0)
        assertEquals(120.0, tx.persistedState.zeroXRelPx, 0.0)
        assertEquals(400f, tx.persistedState.armSeedX, 0f)

        // Cancelling discards the draft and restores the exact original persisted state.
        val restored = tx.cancel()
        assertFalse(tx.isActive)
        assertEquals(original, restored)
        assertEquals(original, tx.effectiveState)
    }

    @Test
    fun completedRecalibration_commitsAllNewFieldsAtomically_preservingConcurrentPreferences() {
        val original = completedCalibration()
        val tx = CalibrationTransaction(original)

        tx.begin()
        tx.updateDraft { it.copy(armSeedX = 510f, armSeedY = 210f, blobAreaMin = 60.0, blobAreaMax = 240.0) }
        tx.updateDraft { it.copy(refSeedX = 180f, refSeedY = 215f, refBlobAreaMin = 70.0, refBlobAreaMax = 280.0) }
        tx.updateDraft { it.copy(mmPerPixel = 0.08) }
        tx.updateDraft { it.copy(zeroXRelPx = 330.0) }
        tx.updateDraft {
            it.copy(
                cameraLocked = true,
                exposureTimeNs = 8_000_000L,
                isoSensitivity = 160,
                frameDurationNs = 33_333_333L,
                focusDistance = 3.1f,
            )
        }

        // Concurrent non-calibration preference update persisted while wizard was open.
        val concurrentPersisted = original.copy(
            sampleRate = SampleRate.HZ_30,
            flashRoiX = 95,
            flashRoiY = 105,
        )
        val effectiveAfterPref = tx.onPersistedChanged(concurrentPersisted)
        assertFalse(effectiveAfterPref.calibrationComplete)
        assertEquals(SampleRate.HZ_30, effectiveAfterPref.sampleRate)
        assertEquals(0.08, effectiveAfterPref.mmPerPixel, 0.0)
        assertEquals(330.0, effectiveAfterPref.zeroXRelPx, 0.0)

        val prepared = tx.prepareCommit { it.copy(signMultiplier = -1.0, signConfigured = true) }
        assertTrue(prepared is CalibrationTransaction.CommitResult.Ready)
        val ready = (prepared as CalibrationTransaction.CommitResult.Ready).state

        val atomicallySaved = CalibrationTransaction.applyCalibrationTo(concurrentPersisted, ready)
        val committed = tx.markCommitted(atomicallySaved)

        assertFalse(tx.isActive)
        assertTrue(committed.calibrationComplete)
        assertEquals(0.08, committed.mmPerPixel, 0.0)
        assertEquals(330.0, committed.zeroXRelPx, 0.0)
        assertEquals(510f, committed.armSeedX, 0f)
        assertEquals(180f, committed.refSeedX, 0f)
        assertEquals(-1.0, committed.signMultiplier, 0.0)
        assertEquals(8_000_000L, committed.exposureTimeNs)
        assertEquals(SampleRate.HZ_30, committed.sampleRate)
        assertEquals(95, committed.flashRoiX)
        assertEquals(committed, tx.persistedState)
        assertEquals(committed, tx.effectiveState)
    }

    @Test
    fun prepareCommit_rejectsIncompleteOrInvalidDraft() {
        val tx = CalibrationTransaction(completedCalibration())
        tx.begin()
        // Missing seeds and scale
        assertTrue(tx.prepareCommit() is CalibrationTransaction.CommitResult.Invalid)

        // Seeds set, but scale still unset (0.0)
        tx.updateDraft { it.copy(armSeedX = 500f, armSeedY = 200f, refSeedX = 100f, refSeedY = 200f) }
        assertTrue(tx.prepareCommit() is CalibrationTransaction.CommitResult.Invalid)
        assertTrue(tx.isActive)
    }

    @Test
    fun shouldRestoreTrackerFromStore_blocksRestoreDuringCalibration_andAllowsInLiveOrSignNudge() {
        val saved = completedCalibration()

        // Must NOT restore old seeds while calibration transaction is active (even if cal passed
        // happened to be the stale persisted state).
        assertFalse(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.CALIBRATE,
                step = CalibrationStep.TAP_ARM,
                trackerAlreadyRestored = false,
                trackerFullySeeded = false,
                calibrationInProgress = true,
            ),
        )
        assertFalse(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.CALIBRATE,
                step = CalibrationStep.TAP_REFERENCE,
                trackerAlreadyRestored = false,
                trackerFullySeeded = false,
                calibrationInProgress = false,
            ),
        )
        assertFalse(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.CALIBRATE,
                step = CalibrationStep.SET_SIGN_NUDGE,
                trackerAlreadyRestored = false,
                trackerFullySeeded = false,
                calibrationInProgress = true,
            ),
        )

        // Allowed on fresh app launch in LIVE mode with complete saved calibration.
        assertTrue(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.LIVE,
                step = CalibrationStep.TAP_ARM,
                trackerAlreadyRestored = false,
                trackerFullySeeded = false,
                calibrationInProgress = false,
            ),
        )

        // Allowed for standalone recalibrateDirection (no calibration transaction active).
        assertTrue(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.CALIBRATE,
                step = CalibrationStep.SET_SIGN_NUDGE,
                trackerAlreadyRestored = false,
                trackerFullySeeded = false,
                calibrationInProgress = false,
            ),
        )

        // Blocked once already restored or already fully seeded.
        assertFalse(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.LIVE,
                step = CalibrationStep.DONE,
                trackerAlreadyRestored = true,
                trackerFullySeeded = false,
                calibrationInProgress = false,
            ),
        )
        assertFalse(
            CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = saved,
                mode = AppMode.LIVE,
                step = CalibrationStep.DONE,
                trackerAlreadyRestored = false,
                trackerFullySeeded = true,
                calibrationInProgress = false,
            ),
        )
    }
}
