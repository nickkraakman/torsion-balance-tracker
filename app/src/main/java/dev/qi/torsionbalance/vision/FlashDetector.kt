package dev.qi.torsionbalance.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect

/**
 * Measures mean luma in a small ROI and classifies a trigger LED via [LedStateDetector].
 */
class FlashDetector(
    threshold: Double = LedStateDetector.DEFAULT_ON_THRESHOLD,
) {
    private val lock = Any()
    private val detector = LedStateDetector(onThreshold = threshold)

    var threshold: Double
        get() = synchronized(lock) { detector.onThreshold }
        set(value) {
            synchronized(lock) {
                detector.onThreshold = value
            }
        }

    fun reset() = synchronized(lock) { detector.reset() }

    fun processFrame(gray: Mat, roi: Rect): LedObservation = synchronized(lock) {
        val roiMean = measureMean(gray, roi)
        val bgMean = measureBackgroundRingMean(gray, roi)
        detector.process(mean = roiMean, backgroundMean = bgMean)
    }

    companion object {
        const val ROI_HALF = 24
        /** Gap (px) outside the LED ROI to skip immediate LED optical bloom. */
        const val BG_RING_GAP = 12
        /** Width (px) of the nearby background ring around the guard gap. */
        const val BG_RING_WIDTH = 24

        fun measureMean(gray: Mat, roi: Rect): Double {
            val clipped = clipRect(gray, roi) ?: return 0.0
            val sub = gray.submat(clipped)
            return try {
                Core.mean(sub).`val`[0]
            } finally {
                sub.release()
            }
        }

        /**
         * Measures the mean luma of a nearby background ring surrounding [roi] (separated by
         * [BG_RING_GAP] px and extending [BG_RING_WIDTH] px outward), clamped to [gray].
         * Returns `null` if the image is too small to leave any background pixels outside the gap.
         */
        fun measureBackgroundRingMean(gray: Mat, roi: Rect): Double? {
            val clipped = clipRect(gray, roi) ?: return null
            val cols = gray.cols()
            val rows = gray.rows()
            val inner = expandAndClip(clipped, BG_RING_GAP, cols, rows)
            val outer = expandAndClip(clipped, BG_RING_GAP + BG_RING_WIDTH, cols, rows)
            val innerPixels = inner.width.toLong() * inner.height.toLong()
            val outerPixels = outer.width.toLong() * outer.height.toLong()
            val ringPixels = outerPixels - innerPixels
            if (ringPixels <= 0L) return null

            val outerSub = gray.submat(outer)
            val innerSub = gray.submat(inner)
            return try {
                val outerSum = Core.sumElems(outerSub).`val`[0]
                val innerSum = Core.sumElems(innerSub).`val`[0]
                (outerSum - innerSum) / ringPixels.toDouble()
            } finally {
                innerSub.release()
                outerSub.release()
            }
        }

        private fun clipRect(gray: Mat, roi: Rect): Rect? {
            val cols = gray.cols()
            val rows = gray.rows()
            if (cols <= 0 || rows <= 0 || roi.width <= 0 || roi.height <= 0) return null
            val x0 = roi.x.coerceIn(0, cols)
            val y0 = roi.y.coerceIn(0, rows)
            val x1 = (roi.x + roi.width).coerceIn(x0, cols)
            val y1 = (roi.y + roi.height).coerceIn(y0, rows)
            if (x1 <= x0 || y1 <= y0) return null
            return Rect(x0, y0, x1 - x0, y1 - y0)
        }

        private fun expandAndClip(roi: Rect, pad: Int, cols: Int, rows: Int): Rect {
            val x0 = (roi.x - pad).coerceIn(0, cols)
            val y0 = (roi.y - pad).coerceIn(0, rows)
            val x1 = (roi.x + roi.width + pad).coerceIn(x0, cols)
            val y1 = (roi.y + roi.height + pad).coerceIn(y0, rows)
            return Rect(x0, y0, x1 - x0, y1 - y0)
        }
    }
}
