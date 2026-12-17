package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.Point2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationValidationTest {

    @Test
    fun parsePositiveFiniteMm_rejectsNonPositiveNonFiniteAndGarbage() {
        assertNull(CalibrationValidation.parsePositiveFiniteMm(""))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("   "))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("abc"))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("0"))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("-10"))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("NaN"))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("Infinity"))
        assertNull(CalibrationValidation.parsePositiveFiniteMm("-Infinity"))
        assertEquals(10.5, CalibrationValidation.parsePositiveFiniteMm(" 10.5 ")!!, 1e-9)
    }

    @Test
    fun computeScaleMmPerPixel_rejectsTinyOrCoincidentDrag() {
        val p1 = Point2D(100f, 100f)
        // Coincident point (0 px) — old code clamped to 1 px and produced 10 mm/px.
        assertTrue(
            CalibrationValidation.computeScaleMmPerPixel(p1, p1, 10.0)
                is CalibrationValidation.ScaleResult.Invalid,
        )
        // 10 px drag (< 20 px minimum).
        assertTrue(
            CalibrationValidation.computeScaleMmPerPixel(p1, Point2D(110f, 100f), 10.0)
                is CalibrationValidation.ScaleResult.Invalid,
        )
        // 19.5 px drag (< 20 px minimum).
        assertTrue(
            CalibrationValidation.computeScaleMmPerPixel(p1, Point2D(119.5f, 100f), 10.0)
                is CalibrationValidation.ScaleResult.Invalid,
        )
    }

    @Test
    fun computeScaleMmPerPixel_rejectsNonFiniteOrNonPositiveKnownDistance() {
        val p1 = Point2D(100f, 100f)
        val p2 = Point2D(200f, 100f)
        for (bad in listOf(null, 0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertTrue(
                "expected invalid for $bad",
                CalibrationValidation.computeScaleMmPerPixel(p1, p2, bad)
                    is CalibrationValidation.ScaleResult.Invalid,
            )
        }
    }

    @Test
    fun computeScaleMmPerPixel_acceptsValidDragAndDistance() {
        val res = CalibrationValidation.computeScaleMmPerPixel(
            Point2D(100f, 100f),
            Point2D(200f, 100f),
            10.0,
        )
        assertTrue(res is CalibrationValidation.ScaleResult.Valid)
        res as CalibrationValidation.ScaleResult.Valid
        assertEquals(0.1, res.mmPerPixel, 1e-9)
        assertEquals(100.0, res.pixelDistance, 1e-9)
    }

    @Test
    fun validateForRecording_rejectsNaNInfinityAndNegativeScaleOrArmLength() {
        val good = CalibrationState(
            calibrationComplete = true,
            mmPerPixel = 0.1,
            armLengthMm = 100.0,
            zeroXRelPx = 0.0,
            signMultiplier = 1.0,
            signConfigured = true,
        )
        assertTrue(CalibrationValidation.validateForRecording(good) is CalibrationValidation.RecordingCheck.Valid)
        // Arm length 0.0 is optional/unset and allowed.
        assertTrue(
            CalibrationValidation.validateForRecording(good.copy(armLengthMm = 0.0))
                is CalibrationValidation.RecordingCheck.Valid,
        )

        val badStates = listOf(
            good.copy(mmPerPixel = 0.0),
            good.copy(mmPerPixel = -0.1),
            good.copy(mmPerPixel = Double.NaN),
            good.copy(mmPerPixel = Double.POSITIVE_INFINITY),
            good.copy(armLengthMm = -10.0),
            good.copy(armLengthMm = Double.NaN),
            good.copy(armLengthMm = Double.POSITIVE_INFINITY),
            good.copy(zeroXRelPx = Double.NaN),
            good.copy(signMultiplier = Double.NaN),
            good.copy(signMultiplier = 0.0),
        )
        for (bad in badStates) {
            assertTrue(
                "expected invalid for $bad",
                CalibrationValidation.validateForRecording(bad) is CalibrationValidation.RecordingCheck.Invalid,
            )
        }
    }

    @Test
    fun explicitArmLengthValidation_rejectsZeroNegativeAndNonFinite() {
        assertFalse(CalibrationValidation.isValidExplicitArmLengthMm(0.0))
        assertFalse(CalibrationValidation.isValidExplicitArmLengthMm(-50.0))
        assertFalse(CalibrationValidation.isValidExplicitArmLengthMm(Double.NaN))
        assertFalse(CalibrationValidation.isValidExplicitArmLengthMm(Double.POSITIVE_INFINITY))
        assertTrue(CalibrationValidation.isValidExplicitArmLengthMm(120.0))
    }
}
