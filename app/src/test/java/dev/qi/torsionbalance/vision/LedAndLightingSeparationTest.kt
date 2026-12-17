package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.TrackingFlags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc

/**
 * Synthetic-image regression tests for Item 22 (M12 and M3):
 * - M12: FlashDetector compares the LED ROI against a nearby background ring so a whole-scene
 *   brightness step (baseline 70 -> 125) is not misclassified as LED_ON, while a genuine LED
 *   inside the ROI still triggers ON/OFF cleanly (including near image borders).
 * - M3: MarkerTracker excludes the LED ROI from the lighting-step frame mean so LED on/off
 *   does not start a lighting event and blank displacement, while a genuine scene brightness
 *   step still triggers a lighting event.
 */
class LedAndLightingSeparationTest {

    private val mats = mutableListOf<Mat>()

    @Before
    fun loadOpenCv() {
        assumeTrue("OpenCV native library unavailable", OpenCvTestSupport.isReady)
    }

    @After
    fun tearDown() {
        mats.forEach { it.release() }
        mats.clear()
    }

    private fun trackMat(m: Mat): Mat {
        mats.add(m)
        return m
    }

    private fun uniformFrame(width: Int, height: Int, luma: Double): Mat =
        trackMat(Mat(height, width, CvType.CV_8UC1, Scalar(luma)))

    @Test
    fun m12_wholeSceneStep70To125_notReadAsLed_whileGenuineLedInsideRoiIsDetected() {
        val detector = FlashDetector(threshold = LedStateDetector.DEFAULT_ON_THRESHOLD)
        val roi = Rect(136, 96, FlashDetector.ROI_HALF * 2, FlashDetector.ROI_HALF * 2)

        val darkScene = uniformFrame(320, 240, 70.0)
        val brightScene = uniformFrame(320, 240, 125.0)
        val ledOnFrame = trackMat(darkScene.clone()).also { m ->
            Imgproc.circle(m, Point(160.0, 120.0), 16, Scalar(240.0), -1)
        }

        // Baseline at luma 70.
        repeat(60) {
            val obs = detector.processFrame(darkScene, roi)
            assertFalse(obs.ledOn)
            assertEquals(LedEdge.NONE, obs.edge)
        }

        // Whole-scene brightness step 70 -> 125 for 300 frames must NEVER trigger LED_ON.
        for (i in 0 until 300) {
            val obs = detector.processFrame(brightScene, roi)
            assertFalse("Whole-scene step falsely flagged LED ON at frame $i", obs.ledOn)
            assertEquals(LedEdge.NONE, obs.edge)
        }

        // Return to dark scene (70) -> still OFF, no edges.
        repeat(5) {
            val obs = detector.processFrame(darkScene, roi)
            assertFalse(obs.ledOn)
            assertEquals(LedEdge.NONE, obs.edge)
        }

        // Genuine LED turning ON inside its ROI MUST be detected immediately.
        val rising = detector.processFrame(ledOnFrame, roi)
        assertTrue("Genuine LED inside ROI must be detected ON", rising.ledOn)
        assertEquals(LedEdge.ON, rising.edge)
        assertTrue("Expected positive differential delta > 40, got ${rising.delta}", rising.delta > 40.0)

        // Held ON for 30 frames.
        repeat(30) {
            val held = detector.processFrame(ledOnFrame, roi)
            assertTrue(held.ledOn)
            assertEquals(LedEdge.NONE, held.edge)
        }

        // LED turns OFF -> cleanly detected OFF.
        val falling = detector.processFrame(darkScene, roi)
        assertFalse(falling.ledOn)
        assertEquals(LedEdge.OFF, falling.edge)
    }

    @Test
    fun m12_cornerLedRoi_rejectsSceneStepAndDetectsGenuineLed() {
        val detector = FlashDetector(threshold = LedStateDetector.DEFAULT_ON_THRESHOLD)
        val cornerRoi = Rect(0, 0, FlashDetector.ROI_HALF * 2, FlashDetector.ROI_HALF * 2)

        val dark = uniformFrame(320, 240, 70.0)
        val bright = uniformFrame(320, 240, 125.0)
        val cornerLed = trackMat(dark.clone()).also { m ->
            Imgproc.circle(m, Point(24.0, 24.0), 16, Scalar(240.0), -1)
        }

        repeat(30) { detector.processFrame(dark, cornerRoi) }
        repeat(60) {
            val obs = detector.processFrame(bright, cornerRoi)
            assertFalse(obs.ledOn)
            assertEquals(LedEdge.NONE, obs.edge)
        }
        repeat(5) { detector.processFrame(dark, cornerRoi) }

        val on = detector.processFrame(cornerLed, cornerRoi)
        assertTrue(on.ledOn)
        assertEquals(LedEdge.ON, on.edge)
        val off = detector.processFrame(dark, cornerRoi)
        assertFalse(off.ledOn)
        assertEquals(LedEdge.OFF, off.edge)
    }

    @Test
    fun m3_ledOnOffInsideExcludedRoi_doesNotTriggerLightingEvent_whileRealSceneStepStillDoes() {
        val ledRoi = Rect(96, 16, FlashDetector.ROI_HALF * 2, FlashDetector.ROI_HALF * 2)

        fun darkLabFrame(bgLuma: Double, ledOn: Boolean): Mat {
            val m = trackMat(Mat(180, 240, CvType.CV_8UC1, Scalar(bgLuma)))
            // Two dark markers in the lower half, away from the trigger LED ROI.
            Imgproc.circle(m, Point(60.0, 130.0), 8, Scalar(5.0), -1)
            Imgproc.circle(m, Point(160.0, 130.0), 8, Scalar(5.0), -1)
            if (ledOn) {
                Imgproc.rectangle(
                    m,
                    Point(ledRoi.x.toDouble(), ledRoi.y.toDouble()),
                    Point((ledRoi.x + ledRoi.width).toDouble(), (ledRoi.y + ledRoi.height).toDouble()),
                    Scalar(255.0),
                    -1,
                )
            }
            return m
        }

        val ledOffFrame = darkLabFrame(bgLuma = 55.0, ledOn = false)
        val ledOnFrame = darkLabFrame(bgLuma = 55.0, ledOn = true)
        val realSceneStepFrame = darkLabFrame(bgLuma = 115.0, ledOn = false)

        // First confirm the reproduction: WITHOUT excluding the LED ROI, LED ON flips the
        // whole-frame mean by >10 luma (> 4.0 step threshold) and triggers a lighting event.
        val unexcluded = MarkerTracker()
        try {
            unexcluded.seedReference(60f, 130f, expectedArea = 200.0)
            unexcluded.seedArm(160f, 130f, expectedArea = 200.0)
            repeat(20) {
                unexcluded.processFrame(ledOffFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, it * 33L)
            }
            val falseLighting = unexcluded.processFrame(
                ledOnFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, 700L,
                excludeFromLightingMean = null,
            )
            assertTrue(
                "Without ROI exclusion, bright LED in dark lab should trip lightingEvent",
                falseLighting.diagnostics.lightingEvent,
            )
            assertEquals(TrackingFlags.HELD, falseLighting.flags)
        } finally {
            unexcluded.release()
        }

        // Now WITH excludeFromLightingMean = ledRoi: LED ON and OFF must NOT trigger a lighting
        // event or blank displacement, while a genuine scene brightness step still triggers it.
        val tracker = MarkerTracker()
        try {
            tracker.seedReference(60f, 130f, expectedArea = 200.0)
            tracker.seedArm(160f, 130f, expectedArea = 200.0)
            repeat(20) {
                val r = tracker.processFrame(
                    ledOffFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, it * 33L,
                    excludeFromLightingMean = ledRoi,
                )
                assertFalse(r.diagnostics.lightingEvent)
                assertEquals(TrackingFlags.OK, r.flags)
            }

            // LED turns ON and stays ON for 15 frames.
            repeat(15) { i ->
                val r = tracker.processFrame(
                    ledOnFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, 700L + i * 33L,
                    excludeFromLightingMean = ledRoi,
                )
                assertFalse("LED ON must not start a lighting event (frame $i)", r.diagnostics.lightingEvent)
                assertEquals(TrackingFlags.OK, r.flags)
                assertNotNull(r.displacementMmRaw)
            }

            // LED turns OFF -> still no lighting event.
            repeat(15) { i ->
                val r = tracker.processFrame(
                    ledOffFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, 1200L + i * 33L,
                    excludeFromLightingMean = ledRoi,
                )
                assertFalse("LED OFF must not start a lighting event (frame $i)", r.diagnostics.lightingEvent)
                assertEquals(TrackingFlags.OK, r.flags)
                assertNotNull(r.displacementMmRaw)
            }

            // Genuine whole-scene brightness step (55 -> 115) MUST still fire a lighting event.
            val realStep = tracker.processFrame(
                realSceneStepFrame, 0.1, 100.0, 1.0, 100.0, 40.0, 1000.0, 1800L,
                excludeFromLightingMean = ledRoi,
            )
            assertTrue("Genuine scene step must still trigger lightingEvent", realStep.diagnostics.lightingEvent)
            assertEquals(TrackingFlags.HELD, realStep.flags)
        } finally {
            tracker.release()
        }
    }
}
