package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.SampleRate
import dev.qi.torsionbalance.vision.MarkerTrackLogic

/**
 * Immutable snapshot of measurement, tracking, sampling, and LED settings frozen when a
 * recording starts. Reading from this snapshot for the duration of the run prevents mid-run
 * settings changes or DataStore emissions from changing the meaning of CSV rows.
 */
data class RecordingSessionConfig(
    val mmPerPixel: Double,
    val zeroXRelPx: Double,
    val signMultiplier: Double,
    val armLengthMm: Double,
    val blobAreaMin: Double,
    val blobAreaMax: Double,
    val refBlobAreaMin: Double,
    val refBlobAreaMax: Double,
    val sampleRate: SampleRate,
    val kalmanProcessNoise: Double,
    val kalmanMeasurementNoise: Double,
    val lostFrameThreshold: Int,
    val armJumpMaxPx: Float,
    val refJumpMaxPx: Float,
    val flashAutoMark: Boolean,
    val flashRoiX: Int,
    val flashRoiY: Int,
    val flashThreshold: Int,
) {
    val ledLoggingEnabled: Boolean
        get() = flashAutoMark && flashRoiX >= 0

    fun toTrackerConfig(): MarkerTrackLogic.Config = MarkerTrackLogic.Config(
        lostFrameThreshold = lostFrameThreshold,
        armJumpMaxPx = armJumpMaxPx,
        refJumpMaxPx = refJumpMaxPx,
    )

    companion object {
        fun fromCalibration(cal: CalibrationState): RecordingSessionConfig =
            RecordingSessionConfig(
                mmPerPixel = cal.mmPerPixel,
                zeroXRelPx = cal.zeroXRelPx,
                signMultiplier = cal.signMultiplier,
                armLengthMm = cal.armLengthMm,
                blobAreaMin = cal.blobAreaMin,
                blobAreaMax = cal.blobAreaMax,
                refBlobAreaMin = cal.refBlobAreaMin,
                refBlobAreaMax = cal.refBlobAreaMax,
                sampleRate = cal.sampleRate,
                kalmanProcessNoise = cal.kalmanProcessNoise,
                kalmanMeasurementNoise = cal.kalmanMeasurementNoise,
                lostFrameThreshold = cal.lostFrameThreshold,
                armJumpMaxPx = cal.armJumpMaxPx,
                refJumpMaxPx = cal.refJumpMaxPx,
                flashAutoMark = cal.flashAutoMark,
                flashRoiX = cal.flashRoiX,
                flashRoiY = cal.flashRoiY,
                flashThreshold = cal.flashThreshold,
            )
    }
}
