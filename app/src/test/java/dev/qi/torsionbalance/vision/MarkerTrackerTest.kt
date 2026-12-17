package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.TrackingFlags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.PI

/**
 * Synthetic-image tests for [MarkerTracker] using desktop OpenCV natives (openpnp).
 */
class MarkerTrackerTest {

    private lateinit var tracker: MarkerTracker
    private val mats = mutableListOf<Mat>()

    @Before
    fun setUp() {
        assumeTrue("OpenCV native library not loaded", openCvReady)
        tracker = MarkerTracker(
            config = MarkerTrackLogic.Config(
                lostFrameThreshold = 10,
                armJumpMaxPx = 20f,
                refJumpMaxPx = 3f,
            ),
        )
    }

    @After
    fun tearDown() {
        if (::tracker.isInitialized) tracker.release()
        mats.forEach { it.release() }
        mats.clear()
    }

    @Test
    fun singleFrameDropout_flagsHeldAndKeepsPosition() {
        val frame = brightFrameWithDots(armX = 400.0, armY = 200.0, refX = 200.0, refY = 200.0)
        tracker.seedArm(400f, 200f, expectedArea = 180.0)
        tracker.seedReference(200f, 200f, expectedArea = 180.0)

        val ok = process(frame)
        assertEquals(TrackingFlags.OK, ok.flags)
        assertTrue(ok.arm.found)

        val blank = brightFrame()
        val held = process(blank)
        assertEquals(TrackingFlags.HELD, held.flags)
        assertTrue(held.arm.held)
        assertEquals(ok.arm.x, held.arm.x, 0.5f)
    }

    @Test
    fun edgeClippedDistractor_doesNotStealLock() {
        val frame = brightFrame()
        Imgproc.circle(frame, Point(400.0, 200.0), 8, Scalar(20.0), -1)
        Imgproc.circle(frame, Point(200.0, 200.0), 8, Scalar(20.0), -1)
        Imgproc.rectangle(frame, Point(0.0, 180.0), Point(40.0, 220.0), Scalar(10.0), -1)

        tracker.seedArm(400f, 200f, expectedArea = 180.0)
        tracker.seedReference(200f, 200f, expectedArea = 180.0)
        val result = process(frame)
        assertTrue(result.arm.found)
        assertEquals(400f, result.arm.x, 8f)
    }

    @Test
    fun brightnessDrift_stillTracksWithAdaptiveArea() {
        tracker.seedArm(400f, 200f, expectedArea = 200.0)
        tracker.seedReference(200f, 200f, expectedArea = 200.0)

        for (r in listOf(7, 7, 8, 8, 9, 9, 10)) {
            val frame = brightFrame(bg = 200.0)
            Imgproc.circle(frame, Point(400.0, 200.0), r, Scalar(25.0), -1)
            Imgproc.circle(frame, Point(200.0, 200.0), r, Scalar(25.0), -1)
            val result = process(frame)
            assertEquals("radius=$r", TrackingFlags.OK, result.flags)
        }
    }

    /**
     * Large marker (~r=30, area≈2800) must be accepted at missFrames=0 — ROI half grows
     * from expected area so the contour does not touch the border.
     */
    @Test
    fun largeMarker_acceptedAtMissFramesZero_noAlternatingHeld() {
        val radius = 30
        val area = PI * radius * radius
        val frame = brightFrame()
        Imgproc.circle(frame, Point(320.0, 180.0), radius, Scalar(20.0), -1)
        Imgproc.circle(frame, Point(160.0, 180.0), 8, Scalar(20.0), -1)

        tracker.seedArm(320f, 180f, expectedArea = area)
        tracker.seedReference(160f, 180f, expectedArea = 180.0)

        repeat(5) {
            val result = process(frame)
            assertEquals("frame=$it flags=${result.flags}", TrackingFlags.OK, result.flags)
            assertTrue(result.arm.found)
            assertFalse(result.arm.held)
        }
    }

    /**
     * Two-frame jump-gate sequence on real images: a 50 px shadow is rejected on the
     * first miss and still rejected on the next frame (gate grows, not disabled).
     */
    @Test
    fun jumpGate_twoFrameSequence_shadowNotAcceptedOnSecondFrame() {
        val trueX = 400.0
        val shadowX = 350.0 // 50 px left of true centre
        tracker.seedArm(trueX.toFloat(), 200f, expectedArea = 180.0)
        tracker.seedReference(200f, 200f, expectedArea = 180.0)

        // Frame 0: only the true marker — lock on.
        val good = brightFrame()
        Imgproc.circle(good, Point(trueX, 200.0), 8, Scalar(20.0), -1)
        Imgproc.circle(good, Point(200.0, 200.0), 8, Scalar(20.0), -1)
        assertEquals(TrackingFlags.OK, process(good).flags)

        // Frame 1: true marker gone; only a shadow 50 px away.
        val shadowOnly = brightFrame()
        Imgproc.circle(shadowOnly, Point(shadowX, 200.0), 8, Scalar(20.0), -1)
        Imgproc.circle(shadowOnly, Point(200.0, 200.0), 8, Scalar(20.0), -1)
        val miss1 = process(shadowOnly)
        assertEquals(TrackingFlags.HELD, miss1.flags)
        assertFalse(miss1.arm.found)
        assertEquals(trueX.toFloat(), miss1.arm.x, 1f)

        // Frame 2: same shadow — must still reject (allowed jump = 40 < 50).
        val miss2 = process(shadowOnly)
        assertEquals(TrackingFlags.HELD, miss2.flags)
        assertFalse(miss2.arm.found)
        assertEquals(trueX.toFloat(), miss2.arm.x, 1f)
    }

    @Test
    fun runBlobSearch_rejectsBorderTouchingContour() {
        val roi = Mat(120, 120, CvType.CV_8UC1, Scalar(220.0))
        mats += roi
        // Contour glued to left edge.
        Imgproc.rectangle(roi, Point(0.0, 40.0), Point(20.0, 80.0), Scalar(10.0), -1)
        // Valid centre blob.
        Imgproc.circle(roi, Point(60.0, 60.0), 8, Scalar(20.0), -1)

        val result = tracker.runBlobSearch(
            roiGray = roi,
            blobAreaMin = 20.0,
            blobAreaMax = 8000.0,
            preferX = 60f,
            preferY = 60f,
            expectedArea = 180.0,
            allowedJumpPx = 20f,
        )
        assertTrue(result.found)
        assertEquals(60f, result.x, 6f)
    }

    /**
     * Fix (d): the reference is fixed, so a LOST reference must not re-lock onto a blob
     * 35 px away (the old open gate did), but must be re-found a few px from its last spot.
     */
    @Test
    fun referenceLost_neverRelocksOnDistantBlob_butRecoversNearby() {
        tracker.seedArm(400f, 200f, expectedArea = 200.0)
        tracker.seedReference(200f, 200f, expectedArea = 200.0)
        assertEquals(TrackingFlags.OK, process(brightFrameWithDots(400.0, 200.0, 200.0, 200.0)).flags)

        val distractorOnly = brightFrame()
        Imgproc.circle(distractorOnly, Point(400.0, 200.0), 8, Scalar(20.0), -1)
        Imgproc.circle(distractorOnly, Point(235.0, 200.0), 8, Scalar(20.0), -1)
        var last = process(distractorOnly)
        repeat(30) {
            last = process(distractorOnly)
            assertFalse("frame=$it", last.reference.found)
            assertEquals(200f, last.reference.x, 0.5f)
        }
        assertEquals(TrackingFlags.REF_LOST, last.flags)

        val back = process(brightFrameWithDots(400.0, 200.0, 203.0, 200.0))
        assertTrue(back.reference.found)
        assertEquals(203f, back.reference.x, 0.5f)
        assertEquals(TrackingFlags.OK, back.flags)
    }

    /**
     * Fix (e): a sudden whole-frame dimming with the dots unreadable for longer than the
     * LOST threshold is a lighting event — rows are HELD (never LOST), gates stay tight, and
     * the threshold re-learns before OK resumes.
     */
    @Test
    fun lightingStep_isHeldNotLost_andThresholdRelearns() {
        tracker.seedArm(400f, 200f, expectedArea = 200.0)
        tracker.seedReference(200f, 200f, expectedArea = 200.0)
        repeat(30) {
            assertEquals(TrackingFlags.OK, process(frameWithDots(bg = 200.0, dot = 30.0)).flags)
        }
        val before = tracker.armLearnedThreshold!!
        assertEquals(115.0, before, 10.0)

        val results = mutableListOf<dev.qi.torsionbalance.TrackingResult>()
        // Flickering transition with no readable dots, longer than lostFrameThreshold (10).
        repeat(14) { i -> results += process(brightFrame(bg = if (i % 2 == 0) 100.0 else 110.0)) }
        repeat(25) { results += process(frameWithDots(bg = 100.0, dot = 15.0)) }

        val lostFlags = setOf(TrackingFlags.ARM_LOST, TrackingFlags.REF_LOST, TrackingFlags.BOTH_LOST)
        results.forEachIndexed { i, r -> assertFalse("frame=$i flags=${r.flags}", r.flags in lostFlags) }
        results.take(14).forEach { r ->
            assertEquals(TrackingFlags.HELD, r.flags)
            assertTrue(r.diagnostics.lightingEvent)
            assertEquals(null, r.displacementMmRaw)
        }
        val firstOk = results.indexOfFirst { it.flags == TrackingFlags.OK }
        assertTrue("never recovered", firstOk > 14)
        assertTrue(results.subList(firstOk, results.size).all { it.flags == TrackingFlags.OK })
        assertTrue(results.subList(14, firstOk).all { it.diagnostics.lightingEvent })
        val end = results.last()
        assertEquals(400f, end.arm.x, 0.5f)
        assertEquals(200f, end.reference.x, 0.5f)
        assertEquals(57.5, tracker.armLearnedThreshold!!, 10.0)
    }

    /** A learned threshold that no longer separates the dot falls back to Otsu and re-learns. */
    @Test
    fun learnedThresholdMiss_fallsBackToOtsuAndRelearns() {
        tracker.seedArm(400f, 200f, expectedArea = 200.0)
        tracker.seedReference(200f, 200f, expectedArea = 200.0)
        repeat(20) { process(frameWithDots(bg = 220.0, dot = 20.0)) }
        assertEquals(120.0, tracker.armLearnedThreshold!!, 10.0)

        // Dots fade to 160 (below the old threshold of ~120 nothing is foreground).
        repeat(5) {
            val r = process(frameWithDots(bg = 220.0, dot = 160.0))
            assertEquals("frame=$it", TrackingFlags.OK, r.flags)
            assertFalse(r.diagnostics.lightingEvent)
        }
        assertTrue(tracker.armLearnedThreshold!! > 160.0)
    }

    /** Fix (f): pixel noise must not change the binarization threshold frame to frame. */
    @Test
    fun noisyLowContrastScene_thresholdConstantAfterWarmup() {
        tracker.seedArm(400f, 200f, expectedArea = 200.0)
        tracker.seedReference(200f, 200f, expectedArea = 200.0)
        val armThresholds = mutableListOf<Double>()
        val refThresholds = mutableListOf<Double>()
        for (i in 0 until 80) {
            val r = process(noisyFrameWithDots(bg = 50.0, dot = 20.0, sigma = 2.5, seed = i))
            assertEquals("frame=$i", TrackingFlags.OK, r.flags)
            if (i >= 20) {
                armThresholds += r.diagnostics.armThreshold!!
                refThresholds += r.diagnostics.refThreshold!!
            }
        }
        assertEquals(armThresholds.toString(), 1, armThresholds.distinct().size)
        assertEquals(refThresholds.toString(), 1, refThresholds.distinct().size)
        assertEquals(35.0, armThresholds.first(), 3.0)
    }

    @Test
    fun runBlobSearch_backgroundIsLocalRingNotWholeRoi() {
        val roi = Mat(120, 120, CvType.CV_8UC1, Scalar(220.0))
        mats += roi
        Imgproc.circle(roi, Point(60.0, 60.0), 8, Scalar(20.0), -1)
        // Large dark structure elsewhere in the ROI (e.g. the beam).
        Imgproc.rectangle(roi, Point(85.0, 10.0), Point(110.0, 110.0), Scalar(10.0), -1)

        val result = tracker.runBlobSearch(
            roiGray = roi,
            blobAreaMin = 20.0,
            blobAreaMax = 8000.0,
            preferX = 60f,
            preferY = 60f,
            expectedArea = 200.0,
            allowedJumpPx = 20f,
        )
        assertTrue(result.found)
        assertEquals(220.0, result.backgroundMean!!, 1.0)
        assertEquals(20.0, result.blobMean!!, 5.0)
    }

    @Test
    fun runBlobSearch_usesFixedThresholdWhenGiven() {
        val roi = Mat(120, 120, CvType.CV_8UC1, Scalar(220.0))
        mats += roi
        Imgproc.circle(roi, Point(60.0, 60.0), 8, Scalar(20.0), -1)
        val result = tracker.runBlobSearch(
            roiGray = roi,
            blobAreaMin = 20.0,
            blobAreaMax = 8000.0,
            preferX = 60f,
            preferY = 60f,
            expectedArea = 200.0,
            allowedJumpPx = 20f,
            fixedThreshold = 100.0,
        )
        assertTrue(result.found)
        assertEquals(100.0, result.threshold!!, 0.0)
    }

    /**
     * Regression for A-H01: hiding the arm dot must never let the arm tracker lock onto the
     * reference dot (even at 40/80/120 px separation). It must report HELD then ARM_LOST,
     * and recover cleanly once the real arm dot returns.
     */
    @Test
    fun occludedArm_neverStealsReference_transitionsHeldToArmLost_andRecoversWhenArmReturns() {
        val refX = 200.0
        val y = 200.0
        for (sep in listOf(40.0, 80.0, 120.0, 200.0, 300.0)) {
            for (occludeFrames in listOf(3, 15, 60)) {
                val localTracker = MarkerTracker(
                    config = MarkerTrackLogic.Config(
                        lostFrameThreshold = 10,
                        armJumpMaxPx = 20f,
                        refJumpMaxPx = 3f,
                    ),
                )
                try {
                    val armX = refX + sep
                    localTracker.seedArm(armX.toFloat(), y.toFloat(), expectedArea = 200.0)
                    localTracker.seedReference(refX.toFloat(), y.toFloat(), expectedArea = 200.0)

                    fun step(armPresent: Boolean, ax: Double = armX) = localTracker.processFrame(
                        gray = brightFrame().also { m ->
                            if (armPresent) Imgproc.circle(m, Point(ax, y), 8, Scalar(20.0), -1)
                            Imgproc.circle(m, Point(refX, y), 8, Scalar(20.0), -1)
                        },
                        mmPerPixel = 0.1,
                        zeroXRelPx = sep,
                        signMultiplier = 1.0,
                        armLengthMm = 100.0,
                        blobAreaMin = 20.0,
                        blobAreaMax = 8000.0,
                        timestampMs = 0L,
                    )

                    val start = step(armPresent = true)
                    assertEquals("sep=$sep start", TrackingFlags.OK, start.flags)
                    assertEquals("sep=$sep start armX", armX.toFloat(), start.arm.x, 1.5f)
                    assertEquals("sep=$sep start disp", 0.0, start.displacementMmRaw!!, 0.2)

                    for (i in 1..occludeFrames) {
                        val r = step(armPresent = false)
                        assertFalse(
                            "sep=$sep occlude=$occludeFrames frame=$i stole ref at x=${r.arm.x}",
                            r.arm.found,
                        )
                        assertEquals(
                            "sep=$sep occlude=$occludeFrames frame=$i disp must be null",
                            null,
                            r.displacementMmRaw,
                        )
                        assertEquals(
                            "sep=$sep occlude=$occludeFrames frame=$i arm.x must stay at last position",
                            armX.toFloat(),
                            r.arm.x,
                            1.5f,
                        )
                        val expectedFlag = if (i < 10) TrackingFlags.HELD else TrackingFlags.ARM_LOST
                        assertEquals(
                            "sep=$sep occlude=$occludeFrames frame=$i flag",
                            expectedFlag,
                            r.flags,
                        )
                    }

                    // When the real arm returns, tracking recovers onto the arm, not the reference.
                    var recovered = step(armPresent = true)
                    repeat(29) { recovered = step(armPresent = true) }
                    assertEquals("sep=$sep occlude=$occludeFrames recover flag", TrackingFlags.OK, recovered.flags)
                    assertTrue("sep=$sep occlude=$occludeFrames recover armFound", recovered.arm.found)
                    assertEquals("sep=$sep occlude=$occludeFrames recover armX", armX.toFloat(), recovered.arm.x, 1.5f)
                    assertEquals("sep=$sep occlude=$occludeFrames recover disp", 0.0, recovered.displacementMmRaw!!, 0.2)
                } finally {
                    localTracker.release()
                }
            }
        }
    }

    @Test
    fun armLargeContinuousMotion_tracksEveryFrameNearAndFarFromReference() {
        val refX = 200.0
        val y = 200.0
        tracker.seedArm(230f, y.toFloat(), expectedArea = 200.0)
        tracker.seedReference(refX.toFloat(), y.toFloat(), expectedArea = 200.0)

        // Swing arm continuously from 230 px (30 px from ref) out to 430 px (230 px from ref) and back.
        val positions = (230..430 step 8) + (422 downTo 230 step 8)
        for (ax in positions) {
            val r = process(brightFrameWithDots(armX = ax.toDouble(), armY = y, refX = refX, refY = y))
            assertEquals("ax=$ax", TrackingFlags.OK, r.flags)
            assertTrue("ax=$ax", r.arm.found)
            assertEquals("ax=$ax", ax.toFloat(), r.arm.x, 1.5f)
        }
    }

    @Test
    fun armLost_distantReacquisitionRequiresConsecutiveFrames_ignoresSingleFrameFlash() {
        val refX = 200.0
        val armX = 320.0
        val y = 200.0
        tracker.seedArm(armX.toFloat(), y.toFloat(), expectedArea = 200.0)
        tracker.seedReference(refX.toFloat(), y.toFloat(), expectedArea = 200.0)
        assertEquals(TrackingFlags.OK, process(brightFrameWithDots(armX, y, refX, y)).flags)

        val refOnly = brightFrame().also {
            Imgproc.circle(it, Point(refX, y), 8, Scalar(20.0), -1)
        }
        repeat(12) { process(refOnly) }
        val lost = process(refOnly)
        assertEquals(TrackingFlags.ARM_LOST, lost.flags)

        // Single-frame flash 70 px away must not reacquire.
        val flash = process(brightFrameWithDots(armX + 70.0, y, refX, y))
        assertEquals(TrackingFlags.ARM_LOST, flash.flags)
        assertFalse(flash.arm.found)
        assertEquals(armX.toFloat(), flash.arm.x, 1.5f)

        // Next frame flash is gone -> stays lost at original arm position.
        val afterFlash = process(refOnly)
        assertEquals(TrackingFlags.ARM_LOST, afterFlash.flags)
        assertEquals(armX.toFloat(), afterFlash.arm.x, 1.5f)

        // Real arm reappears 70 px away and persists -> confirmed on 2nd consecutive frame.
        val re1 = process(brightFrameWithDots(armX + 70.0, y, refX, y))
        assertEquals(TrackingFlags.ARM_LOST, re1.flags)
        val re2 = process(brightFrameWithDots(armX + 70.0, y, refX, y))
        assertEquals(TrackingFlags.OK, re2.flags)
        assertTrue(re2.arm.found)
        assertEquals((armX + 70.0).toFloat(), re2.arm.x, 1.5f)
    }

    /**
     * Regression for C3 / H11: a 3 mm dot vs 5 mm dot differ by ~2.78x in area (outside 0.5x..2x).
     * Tuning blob-area bounds per marker allows both combinations to track cleanly.
     */
    @Test
    fun differentSizedArmAndReferenceDots_trackedWithPerMarkerAreaBounds() {
        for ((armRadius, refRadius) in listOf(6 to 10, 10 to 6)) {
            val localTracker = MarkerTracker(
                config = MarkerTrackLogic.Config(
                    lostFrameThreshold = 10,
                    armJumpMaxPx = 20f,
                    refJumpMaxPx = 3f,
                ),
            )
            try {
                val frame = brightFrame()
                Imgproc.circle(frame, Point(400.0, 200.0), armRadius, Scalar(20.0), -1)
                Imgproc.circle(frame, Point(200.0, 200.0), refRadius, Scalar(20.0), -1)

                val armBounds = localTracker.autoTuneAreaFromTap(frame, 400f, 200f)!!
                val refBounds = localTracker.autoTuneAreaFromTap(frame, 200f, 200f)!!
                val armArea = localTracker.measureAreaAt(frame, 400f, 200f)!!
                val refArea = localTracker.measureAreaAt(frame, 200f, 200f)!!

                // Sanity: the old bug applied armBounds to the reference, which excludes refArea.
                assertTrue(
                    "expected refArea=$refArea outside armBounds=$armBounds for ($armRadius,$refRadius)",
                    refArea < armBounds.first || refArea > armBounds.second,
                )

                localTracker.seedArm(400f, 200f, expectedArea = armArea)
                localTracker.seedReference(200f, 200f, expectedArea = refArea)

                repeat(5) { i ->
                    val r = localTracker.processFrame(
                        gray = frame,
                        mmPerPixel = 0.1,
                        zeroXRelPx = 200.0,
                        signMultiplier = 1.0,
                        armLengthMm = 100.0,
                        blobAreaMin = armBounds.first,
                        blobAreaMax = armBounds.second,
                        timestampMs = i * 33L,
                        refBlobAreaMin = refBounds.first,
                        refBlobAreaMax = refBounds.second,
                    )
                    assertEquals("r=($armRadius,$refRadius) frame=$i", TrackingFlags.OK, r.flags)
                    assertTrue("r=($armRadius,$refRadius) arm found", r.arm.found)
                    assertTrue("r=($armRadius,$refRadius) ref found", r.reference.found)
                }
            } finally {
                localTracker.release()
            }
        }
    }

    private fun process(gray: Mat) = tracker.processFrame(
        gray = gray,
        mmPerPixel = 0.1,
        zeroXRelPx = 0.0,
        signMultiplier = 1.0,
        armLengthMm = 100.0,
        blobAreaMin = 20.0,
        blobAreaMax = 8000.0,
        timestampMs = 0L,
    )

    private fun brightFrame(bg: Double = 220.0): Mat {
        val m = Mat(360, 640, CvType.CV_8UC1, Scalar(bg))
        mats += m
        return m
    }

    private fun brightFrameWithDots(
        armX: Double,
        armY: Double,
        refX: Double,
        refY: Double,
        radius: Int = 8,
    ): Mat {
        val m = brightFrame()
        Imgproc.circle(m, Point(armX, armY), radius, Scalar(20.0), -1)
        Imgproc.circle(m, Point(refX, refY), radius, Scalar(20.0), -1)
        return m
    }

    private fun frameWithDots(bg: Double, dot: Double): Mat {
        val m = brightFrame(bg)
        Imgproc.circle(m, Point(400.0, 200.0), 8, Scalar(dot), -1)
        Imgproc.circle(m, Point(200.0, 200.0), 8, Scalar(dot), -1)
        return m
    }

    private fun noisyFrameWithDots(bg: Double, dot: Double, sigma: Double, seed: Int): Mat {
        val base = Mat(360, 640, CvType.CV_32FC1, Scalar(bg))
        Imgproc.circle(base, Point(400.0, 200.0), 8, Scalar(dot), -1)
        Imgproc.circle(base, Point(200.0, 200.0), 8, Scalar(dot), -1)
        val noise = Mat(360, 640, CvType.CV_32FC1)
        Core.setRNGSeed(seed)
        Core.randn(noise, 0.0, sigma)
        Core.add(base, noise, base)
        val out = Mat()
        base.convertTo(out, CvType.CV_8UC1)
        base.release()
        noise.release()
        mats += out
        return out
    }

    companion object {
        private var openCvReady = false

        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            openCvReady = OpenCvTestSupport.isReady
        }
    }
}
