package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationPreferencesTest {

    @Test
    fun emptyPrefs_defaultsMatchCalibrationState() {
        val state = CalibrationPreferences.stateFromMap(emptyMap())
        assertEquals(CalibrationState(), state)
        assertFalse(state.flashAutoMark)
        assertFalse(state.signConfigured)
        assertEquals(1.0, state.signMultiplier, 0.0)
        assertEquals(-1, state.flashRoiX)
        assertEquals(-1, state.flashRoiY)
        assertEquals(40, state.flashThreshold)
        assertEquals(SampleRate.EVERY_FRAME, state.sampleRate)
    }

    @Test
    fun legacyCalibrationComplete_impliesSignConfigured() {
        val state = CalibrationPreferences.stateFromMap(
            mapOf(
                CalibrationPreferences.Keys.CALIBRATION_COMPLETE to true,
                CalibrationPreferences.Keys.SIGN_MULTIPLIER to -1.0,
            ),
        )
        assertTrue(state.signConfigured)
        assertEquals(-1.0, state.signMultiplier, 0.0)
    }

    @Test
    fun explicitSignConfiguredFalse_winsOverLegacyComplete() {
        val state = CalibrationPreferences.stateFromMap(
            mapOf(
                CalibrationPreferences.Keys.CALIBRATION_COMPLETE to true,
                CalibrationPreferences.Keys.SIGN_CONFIGURED to false,
                CalibrationPreferences.Keys.SIGN_MULTIPLIER to 1.0,
            ),
        )
        assertFalse(state.signConfigured)
    }

    @Test
    fun roundTrip_preservesAllFieldsIncludingLedSettings() {
        val original = CalibrationState(
            mmPerPixel = 0.12,
            zeroXRelPx = -3.5,
            signMultiplier = -1.0,
            signConfigured = true,
            armLengthMm = 85.0,
            armSeedX = 10f,
            armSeedY = 20f,
            refSeedX = 30f,
            refSeedY = 40f,
            blobAreaMin = 25.0,
            blobAreaMax = 9000.0,
            cameraLocked = true,
            exposureTimeNs = 12_500_000L,
            isoSensitivity = 100,
            frameDurationNs = 33_333_333L,
            focusDistance = 2.5f,
            calibrationComplete = true,
            sampleRate = SampleRate.HZ_10,
            kalmanProcessNoise = 0.01,
            kalmanMeasurementNoise = 0.5,
            flashAutoMark = true,
            flashRoiX = 640,
            flashRoiY = 360,
            flashThreshold = 55,
            lostFrameThreshold = 12,
            armJumpMaxPx = 25f,
            refJumpMaxPx = 4f,
        )
        val roundTripped = CalibrationPreferences.stateFromMap(CalibrationPreferences.toMap(original))
        assertEquals(original, roundTripped)
    }

    @Test
    fun legacyPrefs_defaultTrackingAndCameraLockFields() {
        val state = CalibrationPreferences.stateFromMap(
            mapOf(CalibrationPreferences.Keys.CAMERA_LOCKED to true),
        )
        assertTrue(state.cameraLocked)
        assertEquals(0L, state.exposureTimeNs)
        assertEquals(0, state.isoSensitivity)
        assertEquals(10, state.lostFrameThreshold)
        assertEquals(20f, state.armJumpMaxPx, 0f)
        assertEquals(3f, state.refJumpMaxPx, 0f)
    }

    @Test
    fun applyUpdate_roiOnly_preservesFlashAutoMarkAndThreshold() {
        val stored = CalibrationPreferences.toMap(
            CalibrationState(
                flashAutoMark = true,
                flashThreshold = 72,
                sampleRate = SampleRate.HZ_10,
                armLengthMm = 100.0,
            ),
        )

        val next = CalibrationPreferences.applyUpdate(stored) {
            it.copy(flashRoiX = 120, flashRoiY = 240)
        }

        val state = CalibrationPreferences.stateFromMap(next)
        assertTrue(state.flashAutoMark)
        assertEquals(72, state.flashThreshold)
        assertEquals(120, state.flashRoiX)
        assertEquals(240, state.flashRoiY)
        assertEquals(SampleRate.HZ_10, state.sampleRate)
        assertEquals(100.0, state.armLengthMm, 0.0)
    }

    @Test
    fun applyUpdate_enableLedLogging_preservesExistingRoiAndOtherSettings() {
        val stored = CalibrationPreferences.toMap(
            CalibrationState(
                flashAutoMark = false,
                flashRoiX = 50,
                flashRoiY = 60,
                flashThreshold = 40,
                cameraLocked = true,
                calibrationComplete = true,
                mmPerPixel = 0.2,
            ),
        )

        val next = CalibrationPreferences.applyUpdate(stored) {
            it.copy(flashAutoMark = true, flashThreshold = 65)
        }

        val state = CalibrationPreferences.stateFromMap(next)
        assertTrue(state.flashAutoMark)
        assertEquals(65, state.flashThreshold)
        assertEquals(50, state.flashRoiX)
        assertEquals(60, state.flashRoiY)
        assertTrue(state.cameraLocked)
        assertTrue(state.calibrationComplete)
        assertEquals(0.2, state.mmPerPixel, 0.0)
    }

    @Test
    fun applyUpdate_sampleRate_doesNotClearLedSettings() {
        val stored = CalibrationPreferences.toMap(
            CalibrationState(
                flashAutoMark = true,
                flashRoiX = 11,
                flashRoiY = 22,
                flashThreshold = 48,
            ),
        )

        val next = CalibrationPreferences.applyUpdate(stored) {
            it.copy(sampleRate = SampleRate.HZ_1)
        }

        val state = CalibrationPreferences.stateFromMap(next)
        assertEquals(SampleRate.HZ_1, state.sampleRate)
        assertTrue(state.flashAutoMark)
        assertEquals(11, state.flashRoiX)
        assertEquals(22, state.flashRoiY)
        assertEquals(48, state.flashThreshold)
    }

    @Test
    fun unknownSampleRateName_fallsBackToEveryFrame() {
        val state = CalibrationPreferences.stateFromMap(
            mapOf(CalibrationPreferences.Keys.SAMPLE_RATE to "NOT_A_RATE"),
        )
        assertEquals(SampleRate.EVERY_FRAME, state.sampleRate)
    }

    @Test
    fun applyUpdate_manualSign_persistsImmediatelyWithoutClearingOtherSettings() {
        val stored = CalibrationPreferences.toMap(
            CalibrationState(
                mmPerPixel = 0.15,
                calibrationComplete = true,
                flashAutoMark = true,
                flashRoiX = 10,
                flashRoiY = 20,
            ),
        )

        val next = CalibrationPreferences.applyUpdate(stored) {
            it.copy(signMultiplier = -1.0, signConfigured = true)
        }

        val state = CalibrationPreferences.stateFromMap(next)
        assertTrue(state.signConfigured)
        assertEquals(-1.0, state.signMultiplier, 0.0)
        assertEquals(0.15, state.mmPerPixel, 0.0)
        assertTrue(state.calibrationComplete)
        assertTrue(state.flashAutoMark)
        assertEquals(10, state.flashRoiX)
    }

    @Test
    fun applyUpdate_clearSignForRecalibrate_keepsMultiplierUntilNudge() {
        val stored = CalibrationPreferences.toMap(
            CalibrationState(
                signMultiplier = -1.0,
                signConfigured = true,
                calibrationComplete = true,
            ),
        )

        val next = CalibrationPreferences.applyUpdate(stored) {
            it.copy(signConfigured = false)
        }

        val state = CalibrationPreferences.stateFromMap(next)
        assertFalse(state.signConfigured)
        assertEquals(-1.0, state.signMultiplier, 0.0)
        assertTrue(state.calibrationComplete)
    }

    @Test
    fun loadPrefs_sanitizesNonFiniteAndNegativeScaleAndArmLength() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.5)) {
            val state = CalibrationPreferences.stateFromMap(
                mapOf(
                    CalibrationPreferences.Keys.MM_PER_PIXEL to bad,
                    CalibrationPreferences.Keys.ARM_LENGTH_MM to bad,
                    CalibrationPreferences.Keys.ZERO_X_REL_PX to bad,
                    CalibrationPreferences.Keys.SIGN_MULTIPLIER to Double.NaN,
                ),
            )
            assertEquals("mmPerPixel for $bad", 0.0, state.mmPerPixel, 0.0)
            assertEquals("armLengthMm for $bad", 0.0, state.armLengthMm, 0.0)
            assertEquals("signMultiplier", 1.0, state.signMultiplier, 0.0)
            if (!bad.isFinite()) {
                assertEquals("zeroXRelPx for $bad", 0.0, state.zeroXRelPx, 0.0)
            }
        }
    }

    @Test
    fun perMarkerBlobAreaLimits_roundTripIndependently_andLegacyPrefsDefaultBroadly() {
        val original = CalibrationState(
            blobAreaMin = 50.0,
            blobAreaMax = 200.0,
            refBlobAreaMin = 160.0,
            refBlobAreaMax = 640.0,
        )
        val roundTripped = CalibrationPreferences.stateFromMap(CalibrationPreferences.toMap(original))
        assertEquals(50.0, roundTripped.blobAreaMin, 0.0)
        assertEquals(200.0, roundTripped.blobAreaMax, 0.0)
        assertEquals(160.0, roundTripped.refBlobAreaMin, 0.0)
        assertEquals(640.0, roundTripped.refBlobAreaMax, 0.0)

        // Legacy prefs with only arm blob_area_min/max must not restrict the reference dot.
        val legacy = CalibrationPreferences.stateFromMap(
            mapOf(
                CalibrationPreferences.Keys.BLOB_AREA_MIN to 50.0,
                CalibrationPreferences.Keys.BLOB_AREA_MAX to 200.0,
            ),
        )
        assertEquals(50.0, legacy.blobAreaMin, 0.0)
        assertEquals(200.0, legacy.blobAreaMax, 0.0)
        assertEquals(20.0, legacy.refBlobAreaMin, 0.0)
        assertEquals(8000.0, legacy.refBlobAreaMax, 0.0)
    }
}
