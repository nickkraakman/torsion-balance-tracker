package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSessionConfigTest {

    @Test
    fun snapshotFreezesAllMeasurementSettingsAgainstSubsequentCalibrationChanges() {
        val initial = CalibrationState(
            mmPerPixel = 0.12,
            zeroXRelPx = 150.0,
            signMultiplier = 1.0,
            signConfigured = true,
            armLengthMm = 100.0,
            blobAreaMin = 80.0,
            blobAreaMax = 320.0,
            refBlobAreaMin = 150.0,
            refBlobAreaMax = 600.0,
            calibrationComplete = true,
            sampleRate = SampleRate.HZ_10,
            kalmanProcessNoise = 0.05,
            kalmanMeasurementNoise = 0.2,
            lostFrameThreshold = 12,
            armJumpMaxPx = 24f,
            refJumpMaxPx = 4f,
            flashAutoMark = true,
            flashRoiX = 320,
            flashRoiY = 180,
            flashThreshold = 55,
        )

        val frozen = RecordingSessionConfig.fromCalibration(initial)

        // Simulate subsequent edits to live calibration state during a run.
        val edited = initial.copy(
            mmPerPixel = 0.5,
            zeroXRelPx = 0.0,
            signMultiplier = -1.0,
            armLengthMm = 250.0,
            blobAreaMin = 10.0,
            blobAreaMax = 1000.0,
            refBlobAreaMin = 10.0,
            refBlobAreaMax = 1000.0,
            sampleRate = SampleRate.HZ_1,
            kalmanProcessNoise = 1.0,
            kalmanMeasurementNoise = 0.001,
            lostFrameThreshold = 2,
            armJumpMaxPx = 60f,
            refJumpMaxPx = 15f,
            flashAutoMark = false,
            flashRoiX = -1,
            flashRoiY = -1,
            flashThreshold = 15,
        )

        // Snapshot remains identical to the state captured at Record start.
        assertEquals(0.12, frozen.mmPerPixel, 0.0)
        assertEquals(150.0, frozen.zeroXRelPx, 0.0)
        assertEquals(1.0, frozen.signMultiplier, 0.0)
        assertEquals(100.0, frozen.armLengthMm, 0.0)
        assertEquals(80.0, frozen.blobAreaMin, 0.0)
        assertEquals(320.0, frozen.blobAreaMax, 0.0)
        assertEquals(150.0, frozen.refBlobAreaMin, 0.0)
        assertEquals(600.0, frozen.refBlobAreaMax, 0.0)
        assertEquals(SampleRate.HZ_10, frozen.sampleRate)
        assertEquals(0.05, frozen.kalmanProcessNoise, 0.0)
        assertEquals(0.2, frozen.kalmanMeasurementNoise, 0.0)
        assertEquals(12, frozen.lostFrameThreshold)
        assertEquals(24f, frozen.armJumpMaxPx, 0f)
        assertEquals(4f, frozen.refJumpMaxPx, 0f)
        assertTrue(frozen.ledLoggingEnabled)
        assertEquals(320, frozen.flashRoiX)
        assertEquals(180, frozen.flashRoiY)
        assertEquals(55, frozen.flashThreshold)

        val trackerConfig = frozen.toTrackerConfig()
        assertEquals(12, trackerConfig.lostFrameThreshold)
        assertEquals(24f, trackerConfig.armJumpMaxPx, 0f)
        assertEquals(4f, trackerConfig.refJumpMaxPx, 0f)

        // Confirm edited state differs from frozen snapshot.
        assertEquals(-1.0, edited.signMultiplier, 0.0)
        assertFalse(RecordingSessionConfig.fromCalibration(edited).ledLoggingEnabled)
    }

    @Test
    fun ledLoggingEnabled_requiresBothAutoMarkAndValidRoi() {
        assertFalse(RecordingSessionConfig.fromCalibration(CalibrationState(flashAutoMark = false, flashRoiX = -1)).ledLoggingEnabled)
        assertFalse(RecordingSessionConfig.fromCalibration(CalibrationState(flashAutoMark = true, flashRoiX = -1)).ledLoggingEnabled)
        assertFalse(RecordingSessionConfig.fromCalibration(CalibrationState(flashAutoMark = false, flashRoiX = 100)).ledLoggingEnabled)
        assertTrue(RecordingSessionConfig.fromCalibration(CalibrationState(flashAutoMark = true, flashRoiX = 100)).ledLoggingEnabled)
    }
}
