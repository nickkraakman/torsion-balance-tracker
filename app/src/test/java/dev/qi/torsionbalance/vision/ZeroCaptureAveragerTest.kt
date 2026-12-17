package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.MarkerDiagnostics
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc

class ZeroCaptureAveragerTest {

    private fun trackingResult(
        frameIndex: Long,
        flags: TrackingFlags = TrackingFlags.OK,
        lightingEvent: Boolean = false,
        armFound: Boolean = true,
        refFound: Boolean = true,
        armHeld: Boolean = false,
        refHeld: Boolean = false,
        armX: Float = 200f,
        refX: Float = 100f,
        xRelPx: Double? = if (flags == TrackingFlags.OK && !lightingEvent && armFound && refFound) {
            (armX - refX).toDouble()
        } else {
            null
        },
    ) = TrackingResult(
        frameIndex = frameIndex,
        timestampMs = frameIndex * 33L,
        arm = MarkerDetection(found = armFound, x = armX, y = 180f, held = armHeld),
        reference = MarkerDetection(found = refFound, x = refX, y = 180f, held = refHeld),
        xRelPx = xRelPx,
        yRelPx = 0.0,
        displacementMmRaw = null,
        displacementMmFilt = null,
        angleRad = null,
        flags = flags,
        imageWidth = 640,
        imageHeight = 360,
        diagnostics = MarkerDiagnostics(lightingEvent = lightingEvent),
    )

    @Test
    fun captureZero_rejectsLightingEventFrameEvenWhenBothMarkersAreFound() {
        val averager = ZeroCaptureAverager()
        // Build up a clean stable window first.
        for (i in 1L..8L) {
            averager.record(trackingResult(frameIndex = i, armX = 200f, refX = 100f))
        }
        // Now a lighting step arrives: both markers are still found, xRelPx is null, flags == HELD.
        averager.record(
            trackingResult(
                frameIndex = 9L,
                flags = TrackingFlags.HELD,
                lightingEvent = true,
                armFound = true,
                refFound = true,
                armHeld = true,
                refHeld = true,
                armX = 205f,
                refX = 100f,
                xRelPx = null,
            ),
        )

        val result = averager.captureZero()
        assertTrue("Lighting-event frame must be rejected, not fall back to arm.x - ref.x", result is ZeroCaptureAverager.Result.Rejected)
        val reason = (result as ZeroCaptureAverager.Result.Rejected).reason
        assertTrue("Expected lighting explanation in status message, got: $reason", reason.contains("lighting", ignoreCase = true))
    }

    @Test
    fun captureZero_rejectsHeldAndLostFrames_andRequiresFreshStableWindowAfterRecovery() {
        val averager = ZeroCaptureAverager(windowSize = 8, minSamples = 5)
        for (i in 1L..8L) {
            averager.record(trackingResult(frameIndex = i, armX = 200f, refX = 100f))
        }

        // Single HELD frame (arm missed) clears the stable window.
        averager.record(
            trackingResult(
                frameIndex = 9L,
                flags = TrackingFlags.HELD,
                armFound = false,
                armHeld = true,
                xRelPx = null,
            ),
        )
        assertTrue(averager.captureZero() is ZeroCaptureAverager.Result.Rejected)

        // Only 3 OK frames after recovery: still below minSamples (5).
        for (i in 10L..12L) {
            averager.record(trackingResult(frameIndex = i, armX = 200f, refX = 100f))
        }
        val tooFew = averager.captureZero()
        assertTrue(tooFew is ZeroCaptureAverager.Result.Rejected)
        assertTrue((tooFew as ZeroCaptureAverager.Result.Rejected).reason.contains("3/5"))

        // 2 more OK frames complete the 5-frame stable window.
        averager.record(trackingResult(frameIndex = 13L, armX = 200f, refX = 100f))
        averager.record(trackingResult(frameIndex = 14L, armX = 200f, refX = 100f))
        val accepted = averager.captureZero()
        assertTrue(accepted is ZeroCaptureAverager.Result.Accepted)
        assertEquals(100.0, (accepted as ZeroCaptureAverager.Result.Accepted).zeroXRelPx, 1e-6)
        assertEquals(5, accepted.sampleCount)
    }

    @Test
    fun captureZero_averagesShortStableWindowAndReducesSingleFrameJitter() {
        val averager = ZeroCaptureAverager(windowSize = 8, minSamples = 5, maxSpreadPx = 3.0)
        // Old value that should fall off the 8-frame rolling window.
        averager.record(trackingResult(frameIndex = 1L, armX = 250f, refX = 100f))
        val windowOffsets = listOf(100.0, 100.4, 99.6, 100.2, 99.8, 100.1, 99.9, 100.0)
        windowOffsets.forEachIndexed { idx, xRel ->
            averager.record(
                trackingResult(
                    frameIndex = idx + 2L,
                    armX = (100.0 + xRel).toFloat(),
                    refX = 100f,
                    xRelPx = xRel,
                ),
            )
        }

        val result = averager.captureZero()
        assertTrue(result is ZeroCaptureAverager.Result.Accepted)
        val accepted = result as ZeroCaptureAverager.Result.Accepted
        assertEquals(8, accepted.sampleCount)
        assertEquals(100.0, accepted.zeroXRelPx, 1e-6)
        assertEquals(0.8, accepted.spreadPx, 1e-6)
    }

    @Test
    fun captureZero_rejectsMovingBeamWhenWindowSpreadExceedsLimit() {
        val averager = ZeroCaptureAverager(windowSize = 8, minSamples = 5, maxSpreadPx = 3.0)
        // Arm drifting 1 px/frame (spread = 7 px over 8 frames).
        for (i in 0 until 8) {
            averager.record(
                trackingResult(
                    frameIndex = i + 1L,
                    armX = 200f + i,
                    refX = 100f,
                    xRelPx = 100.0 + i,
                ),
            )
        }

        val result = averager.captureZero()
        assertTrue(result is ZeroCaptureAverager.Result.Rejected)
        val reason = (result as ZeroCaptureAverager.Result.Rejected).reason
        assertTrue("Expected movement/spread message, got: $reason", reason.contains("moving", ignoreCase = true))
    }

    @Test
    fun trackerIntegration_lightingStepDuringZero_rejectedEndToEnd() {
        assumeTrue("OpenCV native library not available on JVM", OpenCvTestSupport.isReady)
        val tracker = MarkerTracker()
        val averager = ZeroCaptureAverager(windowSize = 6, minSamples = 5)
        try {
            fun makeFrame(bg: Double, dot: Double): Mat {
                val m = Mat(360, 640, CvType.CV_8UC1, Scalar(bg))
                Imgproc.circle(m, Point(160.0, 180.0), 8, Scalar(dot), -1)
                Imgproc.circle(m, Point(420.0, 180.0), 8, Scalar(dot), -1)
                return m
            }

            val seedFrame = makeFrame(bg = 180.0, dot = 30.0)
            try {
                tracker.seedFromFrame(seedFrame, 420f, 180f, 160f, 180f)
            } finally {
                seedFrame.release()
            }

            // 8 normal frames establish stable tracking.
            for (i in 1..8) {
                val f = makeFrame(bg = 180.0, dot = 30.0)
                try {
                    val res = tracker.processFrame(f, 0.1, 0.0, 1.0, 100.0, 50.0, 1000.0, i * 33L)
                    averager.record(res)
                } finally {
                    f.release()
                }
            }
            assertTrue(averager.captureZero() is ZeroCaptureAverager.Result.Accepted)

            // Sudden whole-frame brightness drop triggers a lighting event while both dots remain detectable.
            val stepFrame = makeFrame(bg = 110.0, dot = 20.0)
            try {
                val res = tracker.processFrame(stepFrame, 0.1, 0.0, 1.0, 100.0, 50.0, 1000.0, 9 * 33L)
                assertTrue("Expected tracker to flag lighting event", res.diagnostics.lightingEvent)
                assertEquals(TrackingFlags.HELD, res.flags)
                averager.record(res)
            } finally {
                stepFrame.release()
            }

            val afterStep = averager.captureZero()
            assertTrue("Zero must be rejected on tracker lighting-event frame", afterStep is ZeroCaptureAverager.Result.Rejected)
        } finally {
            tracker.release()
        }
    }
}
