package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.Point2D
import kotlin.math.hypot

/**
 * Pure validation rules for physical calibration dimensions (scale and arm length).
 */
object CalibrationValidation {
    /** Minimum pixel separation between scale endpoints to prevent tiny/coincident drags. */
    const val MIN_SCALE_SEPARATION_PX = 20.0

    sealed class ScaleResult {
        data class Valid(val mmPerPixel: Double, val pixelDistance: Double) : ScaleResult()
        data class Invalid(val reason: String) : ScaleResult()
    }

    sealed class RecordingCheck {
        object Valid : RecordingCheck()
        data class Invalid(val reason: String) : RecordingCheck()
    }

    fun isValidKnownDistanceMm(mm: Double): Boolean = mm.isFinite() && mm > 0.0

    fun isValidScaleMmPerPixel(mmPerPixel: Double): Boolean = mmPerPixel.isFinite() && mmPerPixel > 0.0

    /** Validation for an explicitly entered arm length (must be finite and strictly positive). */
    fun isValidExplicitArmLengthMm(mm: Double): Boolean = mm.isFinite() && mm > 0.0

    /** Validation for stored arm length where 0.0 means unset/optional. */
    fun isValidStoredArmLengthMm(mm: Double): Boolean = mm == 0.0 || (mm.isFinite() && mm > 0.0)

    /**
     * Parses a user-entered positive finite millimetre value, rejecting blank text, non-numeric
     * input, zero, negatives, NaN, and Infinity.
     */
    fun parsePositiveFiniteMm(input: String): Double? {
        val value = input.trim().toDoubleOrNull() ?: return null
        return value.takeIf { it.isFinite() && it > 0.0 }
    }

    fun computeScaleMmPerPixel(
        point1: Point2D,
        point2: Point2D,
        knownDistanceMm: Double?,
    ): ScaleResult {
        if (knownDistanceMm == null || !isValidKnownDistanceMm(knownDistanceMm)) {
            return ScaleResult.Invalid("Known distance must be a positive number (mm)")
        }
        if (!point1.x.isFinite() || !point1.y.isFinite() ||
            !point2.x.isFinite() || !point2.y.isFinite()
        ) {
            return ScaleResult.Invalid("Scale points are invalid — drag again")
        }
        val pxDist = hypot(
            (point2.x - point1.x).toDouble(),
            (point2.y - point1.y).toDouble(),
        )
        if (!pxDist.isFinite() || pxDist < MIN_SCALE_SEPARATION_PX) {
            val pxShown = if (pxDist.isFinite()) pxDist.toInt() else 0
            return ScaleResult.Invalid(
                "Scale drag too short ($pxShown px; need at least ${MIN_SCALE_SEPARATION_PX.toInt()} px) — " +
                    "drag second point farther apart",
            )
        }
        val mmPerPixel = knownDistanceMm / pxDist
        if (!isValidScaleMmPerPixel(mmPerPixel)) {
            return ScaleResult.Invalid("Computed scale is invalid — check known distance")
        }
        return ScaleResult.Valid(mmPerPixel = mmPerPixel, pixelDistance = pxDist)
    }

    fun sanitizeLoadedScale(mmPerPixel: Double): Double =
        if (isValidScaleMmPerPixel(mmPerPixel)) mmPerPixel else 0.0

    fun sanitizeLoadedArmLength(armLengthMm: Double): Double =
        if (isValidStoredArmLengthMm(armLengthMm)) armLengthMm else 0.0

    fun validateForRecording(cal: CalibrationState): RecordingCheck {
        if (!cal.calibrationComplete || !isValidScaleMmPerPixel(cal.mmPerPixel)) {
            return RecordingCheck.Invalid("Complete scale calibration before recording")
        }
        if (!isValidStoredArmLengthMm(cal.armLengthMm)) {
            return RecordingCheck.Invalid("Arm length is invalid — update it in Settings")
        }
        if (!cal.zeroXRelPx.isFinite()) {
            return RecordingCheck.Invalid("Zero offset is invalid — tap Zero before recording")
        }
        if (!cal.signMultiplier.isFinite() || cal.signMultiplier == 0.0) {
            return RecordingCheck.Invalid("Direction sign is invalid — recalibrate direction")
        }
        return RecordingCheck.Valid
    }
}
