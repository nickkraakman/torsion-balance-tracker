package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.CalibrationState
import dev.qi.torsionbalance.MarkerDetection
import dev.qi.torsionbalance.MarkerDiagnostics
import dev.qi.torsionbalance.Point2D
import dev.qi.torsionbalance.TrackingFlags
import dev.qi.torsionbalance.TrackingResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class PostLockReseedCoordinatorTest {

    private fun tracking(
        frameIndex: Long,
        armX: Float,
        armY: Float,
        refX: Float = 160f,
        refY: Float = 180f,
        armFound: Boolean = true,
        refFound: Boolean = true,
        armHeld: Boolean = false,
        refHeld: Boolean = false,
        lightingEvent: Boolean = false,
    ) = TrackingResult(
        frameIndex = frameIndex,
        timestampMs = frameIndex * 33L,
        arm = MarkerDetection(found = armFound, x = armX, y = armY, held = armHeld),
        reference = MarkerDetection(found = refFound, x = refX, y = refY, held = refHeld),
        xRelPx = if (armFound && refFound && !lightingEvent) (armX - refX).toDouble() else null,
        yRelPx = 0.0,
        displacementMmRaw = null,
        displacementMmFilt = null,
        angleRad = null,
        flags = if (armFound && refFound && !lightingEvent) TrackingFlags.OK else TrackingFlags.HELD,
        imageWidth = 640,
        imageHeight = 360,
        diagnostics = MarkerDiagnostics(lightingEvent = lightingEvent),
    )

    @Test
    fun awaitSettledTargets_waitsForPostLockFramesAndLightingSettle_andUsesLivePosition() = runBlocking {
        val frameSeq = AtomicLong(10L)
        val latest = AtomicReference(
            tracking(frameIndex = 10L, armX = 360f, armY = 180f, lightingEvent = true),
        )
        val cal = CalibrationState(
            armSeedX = 350f,
            armSeedY = 180f,
            refSeedX = 160f,
            refSeedY = 180f,
        )
        val coordinator = PostLockReseedCoordinator(
            settleFrames = 4,
            settleTimeoutMs = 500L,
            pollIntervalMs = 5L,
        )

        val producer = launch(Dispatchers.Default) {
            // 4 frames still settling exposure (lightingEvent = true), arm moving to live position.
            for (i in 1..4) {
                delay(12)
                latest.set(tracking(10L + i, armX = 420f + i * 5f, armY = 182f, lightingEvent = true))
                frameSeq.incrementAndGet()
            }
            // 5th frame post-lock has settled exposure and final live position.
            delay(12)
            latest.set(tracking(15L, armX = 465f, armY = 183f, lightingEvent = false))
            frameSeq.incrementAndGet()
        }

        val outcome = coordinator.awaitSettledTargets(
            frameSeqAtLock = 10L,
            currentFrameSeq = { frameSeq.get() },
            latestTracking = { latest.get() },
            fallbackCalibration = { cal },
        )
        producer.join()

        assertTrue("Expected lock settling to succeed before timeout", outcome.settled)
        assertTrue("Expected >= 5 frames observed (4 settle + lighting clear)", outcome.framesObserved >= 5L)
        assertTrue(outcome.targets.usedLiveArm)
        assertTrue(outcome.targets.usedLiveReference)
        assertEquals(Point2D(465f, 183f), outcome.targets.arm)
        assertEquals(Point2D(160f, 180f), outcome.targets.reference)
    }

    @Test
    fun resolveTargets_fallsBackToOriginalSeedsOnlyWhenLivePositionUnavailable() {
        val cal = CalibrationState(
            armSeedX = 350f,
            armSeedY = 180f,
            refSeedX = 160f,
            refSeedY = 180f,
        )

        // When arm is lost (found=false, held=false) and ref is found, arm falls back while ref uses live.
        val partial = tracking(
            frameIndex = 20L,
            armX = 0f,
            armY = 0f,
            refX = 162.5f,
            refY = 181.2f,
            armFound = false,
            armHeld = false,
            refFound = true,
        )
        val targets = PostLockReseedCoordinator.resolveTargets(partial, cal)
        assertFalse(targets.usedLiveArm)
        assertTrue(targets.usedLiveReference)
        assertEquals(Point2D(350f, 180f), targets.arm)
        assertEquals(Point2D(162.5f, 181.2f), targets.reference)

        // When arm is briefly held at its last live centroid, still prefer that over an old tap seed.
        val heldArm = tracking(
            frameIndex = 21L,
            armX = 445f,
            armY = 181f,
            refX = 162f,
            refY = 181f,
            armFound = false,
            armHeld = true,
            refFound = true,
        )
        val heldTargets = PostLockReseedCoordinator.resolveTargets(heldArm, cal)
        assertTrue(heldTargets.usedLiveArm)
        assertEquals(Point2D(445f, 181f), heldTargets.arm)
    }

    @Test
    fun trackerIntegration_reseedAfterArmDrift_tracksLivePositionInsteadOfTeleportingToOldTap() {
        assumeTrue("OpenCV native library not available on JVM", OpenCvTestSupport.isReady)

        fun makeFrame(armX: Double, bg: Double = 180.0, dot: Double = 30.0): Mat {
            val m = Mat(360, 640, CvType.CV_8UC1, Scalar(bg))
            Imgproc.circle(m, Point(160.0, 180.0), 8, Scalar(dot), -1)
            Imgproc.circle(m, Point(armX, 180.0), 8, Scalar(dot), -1)
            return m
        }

        val initialArmX = 360f
        val driftedArmX = 490f // 130 px away from initial tap — outside a fresh seed ROI at 360
        val cal = CalibrationState(armSeedX = initialArmX, armSeedY = 180f, refSeedX = 160f, refSeedY = 180f)

        val tracker = MarkerTracker()
        try {
            val f0 = makeFrame(initialArmX.toDouble())
            try {
                tracker.seedFromFrame(f0, initialArmX, 180f, 160f, 180f)
            } finally {
                f0.release()
            }

            // Beam smoothly drifts to driftedArmX before Lock Camera runs.
            var lastTracking: TrackingResult? = null
            var x = initialArmX.toDouble()
            var frameIdx = 1L
            while (x <= driftedArmX.toDouble()) {
                val f = makeFrame(x)
                try {
                    lastTracking = tracker.processFrame(f, 0.1, 0.0, 1.0, 100.0, 40.0, 1200.0, frameIdx * 33L)
                } finally {
                    f.release()
                }
                x += 10.0
                frameIdx++
            }
            assertNotNull(lastTracking)
            assertEquals(TrackingFlags.OK, lastTracking!!.flags)
            assertEquals(driftedArmX, lastTracking.arm.x, 1.5f)

            // Post-lock frames arrive with slightly different brightness after AE lock settles.
            // LightingStepDetector settles after 10 stable frames and clears on frame 11.
            val postLockFrame = makeFrame(driftedArmX.toDouble(), bg = 165.0, dot = 25.0)
            try {
                repeat(11) {
                    val settledRes = tracker.processFrame(
                        postLockFrame, 0.1, 0.0, 1.0, 100.0, 40.0, 1200.0, frameIdx * 33L,
                    )
                    frameIdx++
                    lastTracking = settledRes
                }
                assertFalse("Expected lighting step to have settled", lastTracking!!.diagnostics.lightingEvent)

                // Old buggy behaviour: auto-tuning at original tap (360, 180) finds no dot.
                assertEquals(null, tracker.autoTuneAreaFromTap(postLockFrame, cal.armSeedX, cal.armSeedY))

                // New behaviour: resolve live tracked targets and re-seed at (490, 180).
                val targets = PostLockReseedCoordinator.resolveTargets(lastTracking, cal)
                assertTrue(targets.usedLiveArm)
                val tunedArm = tracker.autoTuneAreaFromTap(postLockFrame, targets.arm.x, targets.arm.y)
                val tunedRef = tracker.autoTuneAreaFromTap(postLockFrame, targets.reference.x, targets.reference.y)
                assertNotNull("Auto-tune at live arm position must succeed", tunedArm)
                assertNotNull("Auto-tune at live ref position must succeed", tunedRef)

                tracker.seedFromFrame(
                    postLockFrame,
                    targets.arm.x,
                    targets.arm.y,
                    targets.reference.x,
                    targets.reference.y,
                )
                val afterReseed = tracker.processFrame(
                    gray = postLockFrame,
                    mmPerPixel = 0.1,
                    zeroXRelPx = 0.0,
                    signMultiplier = 1.0,
                    armLengthMm = 100.0,
                    blobAreaMin = tunedArm!!.first,
                    blobAreaMax = tunedArm.second,
                    timestampMs = frameIdx * 33L,
                    refBlobAreaMin = tunedRef!!.first,
                    refBlobAreaMax = tunedRef.second,
                )
                assertEquals(TrackingFlags.OK, afterReseed.flags)
                assertTrue(afterReseed.arm.found)
                assertEquals(driftedArmX, afterReseed.arm.x, 1.5f)
            } finally {
                postLockFrame.release()
            }
        } finally {
            tracker.release()
        }
    }
}
