package dev.qi.torsionbalance.vision

import dev.qi.torsionbalance.TrackingFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class DetectorConcurrencyTest {

    @Before
    fun loadOpenCv() {
        assumeTrue("OpenCV native library unavailable", OpenCvTestSupport.isReady)
    }

    private fun twoDotFrame(
        width: Int = 320,
        height: Int = 200,
        armX: Double = 220.0,
        armY: Double = 100.0,
        refX: Double = 80.0,
        refY: Double = 100.0,
        radius: Int = 8,
    ): Mat {
        val mat = Mat(height, width, CvType.CV_8UC1, Scalar(200.0))
        Imgproc.circle(mat, Point(refX, refY), radius, Scalar(30.0), -1)
        Imgproc.circle(mat, Point(armX, armY), radius, Scalar(30.0), -1)
        return mat
    }

    @Test
    fun markerTracker_concurrentProcessFrameAndCalibrationTaps_neverCrashOrCorruptCentroids() {
        val tracker = MarkerTracker()
        val frameAnalysis = twoDotFrame()
        val frameCalibration = twoDotFrame()
        val startGate = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        try {
            tracker.seedReference(80f, 100f, expectedArea = 200.0)
            tracker.seedArm(220f, 100f, expectedArea = 200.0)

            val analysisThread = Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until 120) {
                        val res = tracker.processFrame(
                            gray = frameAnalysis,
                            mmPerPixel = 0.1,
                            zeroXRelPx = 140.0,
                            signMultiplier = 1.0,
                            armLengthMm = 100.0,
                            blobAreaMin = 50.0,
                            blobAreaMax = 1000.0,
                            timestampMs = i * 33L,
                        )
                        if (res.flags == TrackingFlags.OK) {
                            assertTrue(
                                "Arm x corrupted: ${res.arm.x}",
                                abs(res.arm.x - 220f) < 2.5f,
                            )
                            assertTrue(
                                "Ref x corrupted: ${res.reference.x}",
                                abs(res.reference.x - 80f) < 2.5f,
                            )
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            val calibrationThread = Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until 120) {
                        when (i % 4) {
                            0 -> {
                                val seeded = tracker.detectAndSeedArm(frameCalibration, 221f, 101f)
                                assertTrue(abs(seeded.x - 220f) < 2.5f)
                            }
                            1 -> {
                                val seeded = tracker.detectAndSeedReference(frameCalibration, 81f, 99f)
                                assertTrue(abs(seeded.x - 80f) < 2.5f)
                            }
                            2 -> {
                                val tuned = tracker.autoTuneAreaFromTap(frameCalibration, 220f, 100f)
                                assertTrue(tuned != null && tuned.first > 0.0 && tuned.second > tuned.first)
                            }
                            3 -> {
                                tracker.setKalmanParams(0.05, 0.02)
                                tracker.updateConfig(MarkerTrackLogic.Config())
                            }
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            analysisThread.start()
            calibrationThread.start()
            startGate.countDown()
            analysisThread.join(15_000)
            calibrationThread.join(15_000)

            assertFalse("Analysis thread hung", analysisThread.isAlive)
            assertFalse("Calibration thread hung", calibrationThread.isAlive)
            failure.get()?.let { throw AssertionError("Concurrent tracker failure", it) }
        } finally {
            tracker.release()
            frameAnalysis.release()
            frameCalibration.release()
        }
    }

    @Test
    fun markerTracker_releaseDuringConcurrentFrames_waitsCleanlyAndBlocksUseAfterRelease() {
        val tracker = MarkerTracker()
        val frame = twoDotFrame()
        val started = CountDownLatch(1)
        val stopLoop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)

        try {
            tracker.seedReference(80f, 100f)
            tracker.seedArm(220f, 100f)

            val analysisThread = Thread {
                try {
                    var i = 0L
                    while (!stopLoop.get()) {
                        tracker.processFrame(
                            gray = frame,
                            mmPerPixel = 0.1,
                            zeroXRelPx = 140.0,
                            signMultiplier = 1.0,
                            armLengthMm = 100.0,
                            blobAreaMin = 50.0,
                            blobAreaMax = 1000.0,
                            timestampMs = i * 33L,
                        )
                        if (i == 5L) started.countDown()
                        i++
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            analysisThread.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))

            // Release while frames are actively running on the analysis thread.
            tracker.release()
            // Calling release() a second time must be a safe no-op.
            tracker.release()
            assertTrue(tracker.isReleased)

            Thread.sleep(30)
            stopLoop.set(true)
            analysisThread.join(5_000)
            assertFalse("Analysis thread hung after release", analysisThread.isAlive)
            failure.get()?.let { throw AssertionError("Crash during/after release", it) }

            // Post-release calls must safely bail without touching freed native Mats.
            val postResult = tracker.processFrame(
                gray = frame,
                mmPerPixel = 0.1,
                zeroXRelPx = 140.0,
                signMultiplier = 1.0,
                armLengthMm = 100.0,
                blobAreaMin = 50.0,
                blobAreaMax = 1000.0,
                timestampMs = 999L,
            )
            assertEquals(TrackingFlags.BOTH_LOST, postResult.flags)
            assertNull(tracker.detectAtPoint(frame, 220f, 100f))
            assertNull(tracker.autoTuneAreaFromTap(frame, 220f, 100f))
            assertNull(tracker.measureAreaAt(frame, 220f, 100f))
        } finally {
            tracker.release()
            frame.release()
        }
    }

    @Test
    fun flashDetector_concurrentProcessFrameThresholdAndReset_isThreadSafe() {
        val detector = FlashDetector(threshold = 40.0)
        val darkFrame = Mat(120, 120, CvType.CV_8UC1, Scalar(60.0))
        val brightFrame = Mat(120, 120, CvType.CV_8UC1, Scalar(180.0))
        val roi = Rect(36, 36, 48, 48)
        val startGate = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        try {
            val analysisThread = Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until 300) {
                        val obs = detector.processFrame(if (i % 10 == 0) brightFrame else darkFrame, roi)
                        assertTrue(obs.mean.isFinite())
                        assertTrue(obs.baseline.isFinite())
                        assertTrue(obs.delta.isFinite())
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            val uiThread = Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until 300) {
                        detector.threshold = 20.0 + (i % 60)
                        if (i % 25 == 0) {
                            detector.reset()
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            analysisThread.start()
            uiThread.start()
            startGate.countDown()
            analysisThread.join(10_000)
            uiThread.join(10_000)

            assertFalse(analysisThread.isAlive)
            assertFalse(uiThread.isAlive)
            failure.get()?.let { throw AssertionError("Concurrent FlashDetector failure", it) }
        } finally {
            darkFrame.release()
            brightFrame.release()
        }
    }
}
