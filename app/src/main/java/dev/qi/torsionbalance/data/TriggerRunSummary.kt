package dev.qi.torsionbalance.data

import dev.qi.torsionbalance.vision.LedEdge
import java.util.Locale

data class LedEdgeRecord(
    val timestampMs: Long,
    val frameIndex: Long,
    val on: Boolean,
    val suspiciousLongHold: Boolean = false,
    val uncertainDueToGap: Boolean = false,
) {
    val state: String get() = if (on) "ON" else "OFF"
    val needsAnnotation: Boolean get() = suspiciousLongHold || uncertainDueToGap
}

data class TriggerRunSummary(
    val processedFrames: Long,
    val durationMs: Long,
    val measuredFps: Double,
    val ledLogging: Boolean,
    val pressCount: Int,
    val totalLedOnMs: Long,
    val edges: List<LedEdgeRecord>,
    val firstCaptureNs: Long,
    val lastCaptureNs: Long,
    val suspiciousLongHolds: Int = 0,
    val captureTimestampFallbacks: Int = 0,
    val captureGapCount: Int = 0,
    val totalCaptureGapMs: Long = 0L,
    val uncertainGapHolds: Int = 0,
    val confirmedLedOnMs: Long = totalLedOnMs,
)

/**
 * Accumulates processed-frame timestamps, capture gaps, and LED edges for a single recording.
 */
class TriggerRunAccumulator(
    var suspiciousHoldMs: Long = DEFAULT_SUSPICIOUS_HOLD_MS,
    private val gapDetector: CaptureGapDetector = CaptureGapDetector(),
) {
    private val edges = mutableListOf<LedEdgeRecord>()
    private var processedFrames = 0L
    private var firstTsMs: Long? = null
    private var lastTsMs: Long = 0L
    private var lastFrameIndex: Long = 0L
    private var firstCaptureNs: Long = 0L
    private var lastCaptureNs: Long = 0L
    private var totalOnMs: Long = 0L
    private var uncertainOnMs: Long = 0L
    private var openOnStartMs: Long? = null
    private var openOnFrameIndex: Long? = null
    private var openHoldSpannedGap: Boolean = false
    private var lastLedLoggedTsMs: Long = 0L
    private var lastLedLoggedFrameIndex: Long = 0L
    private var ledLogging = false
    private var captureTimestampFallbacks = 0
    private var suspiciousLongHolds = 0
    private var captureGapCount = 0
    private var totalCaptureGapMs = 0L
    private var uncertainGapHolds = 0

    fun onFrame(
        timestampMs: Long,
        frameIndex: Long,
        captureNs: Long,
        ledLogging: Boolean,
        ledOn: Boolean,
        edge: LedEdge,
        usedCaptureFallback: Boolean = false,
    ): CaptureGap? {
        this.ledLogging = this.ledLogging || ledLogging
        if (usedCaptureFallback) captureTimestampFallbacks++
        val gap = gapDetector.onFrame(timestampMs, usedCaptureFallback)
        if (gap != null) {
            captureGapCount++
            totalCaptureGapMs += gap.gapMs
            if (openOnStartMs != null) {
                openHoldSpannedGap = true
            }
        }
        if (processedFrames == 0L) {
            firstTsMs = timestampMs
            firstCaptureNs = captureNs
            if (ledLogging && ledOn) {
                // Hold already in progress at record start (live detector was ON).
                openOnStartMs = timestampMs
                openOnFrameIndex = frameIndex
                openHoldSpannedGap = false
                edges.add(LedEdgeRecord(timestampMs, frameIndex, on = true))
            }
        }
        processedFrames++
        lastTsMs = timestampMs
        lastFrameIndex = frameIndex
        lastCaptureNs = captureNs

        if (!ledLogging) {
            // If LED logging is turned off mid-run while a hold is open, close it at the last
            // frame where LED logging was active so the hold cannot stay stuck open until Stop.
            if (openOnStartMs != null) {
                closeOpenHold(lastLedLoggedTsMs, lastLedLoggedFrameIndex)
            }
            return gap
        }

        lastLedLoggedTsMs = timestampMs
        lastLedLoggedFrameIndex = frameIndex

        when (edge) {
            LedEdge.ON -> {
                if (openOnStartMs == null) {
                    openOnStartMs = timestampMs
                    openOnFrameIndex = frameIndex
                    openHoldSpannedGap = false
                    edges.add(LedEdgeRecord(timestampMs, frameIndex, on = true))
                }
            }
            LedEdge.OFF -> closeOpenHold(timestampMs, frameIndex)
            LedEdge.NONE -> Unit
        }
        return gap
    }

    fun hasOpenHold(): Boolean = openOnStartMs != null

    /** True when the currently open LED hold has already spanned at least one capture gap. */
    fun isOpenHoldUncertain(): Boolean = openOnStartMs != null && openHoldSpannedGap

    /** Last processed frame index (0-based), or 0 if none. */
    fun lastProcessedFrameIndex(): Long = lastFrameIndex

    /** Whether the open hold at [atTimestampMs] would be flagged suspicious. */
    fun isOpenHoldSuspicious(atTimestampMs: Long): Boolean {
        val start = openOnStartMs ?: return false
        return (atTimestampMs - start).coerceAtLeast(0L) >= suspiciousHoldMs
    }

    /**
     * True when the edge recorded for [frameIndex] / [on] is marked suspicious.
     * For OFF, this is set when the hold closes; for ON, when that hold later proves long.
     */
    fun isEdgeSuspicious(frameIndex: Long, on: Boolean): Boolean {
        return edges.any {
            it.frameIndex == frameIndex && it.on == on && it.suspiciousLongHold
        }
    }

    /**
     * True when the edge recorded for [frameIndex] / [on] belongs to a hold that spanned a capture gap.
     */
    fun isEdgeUncertain(frameIndex: Long, on: Boolean): Boolean {
        return edges.any {
            it.frameIndex == frameIndex && it.on == on && it.uncertainDueToGap
        }
    }

    fun finish(
        stopTimestampMs: Long = lastTsMs,
        stopFrameIndex: Long = lastFrameIndex,
    ): TriggerRunSummary {
        val start = firstTsMs ?: 0L
        val end = maxOf(stopTimestampMs, lastTsMs)
        var onMs = totalOnMs
        var uncertainMs = uncertainOnMs
        val closedEdges = edges.toMutableList()
        if (openOnStartMs != null) {
            val holdMs = (end - openOnStartMs!!).coerceAtLeast(0L)
            onMs += holdMs
            val suspicious = holdMs >= suspiciousHoldMs
            val uncertain = openHoldSpannedGap
            if (suspicious) suspiciousLongHolds++
            if (uncertain) {
                uncertainGapHolds++
                uncertainMs += holdMs
            }
            closedEdges.add(
                LedEdgeRecord(
                    timestampMs = end,
                    frameIndex = stopFrameIndex,
                    on = false,
                    suspiciousLongHold = suspicious,
                    uncertainDueToGap = uncertain,
                ),
            )
            // Mark the matching ON edge so CSV notes can carry the flags too.
            if (suspicious || uncertain) {
                val onIdx = closedEdges.indexOfLast { it.on && it.frameIndex == openOnFrameIndex }
                    .takeIf { it >= 0 }
                    ?: closedEdges.indexOfLast { it.on }
                if (onIdx >= 0) {
                    closedEdges[onIdx] = closedEdges[onIdx].copy(
                        suspiciousLongHold = closedEdges[onIdx].suspiciousLongHold || suspicious,
                        uncertainDueToGap = closedEdges[onIdx].uncertainDueToGap || uncertain,
                    )
                }
            }
            openOnStartMs = null
            openOnFrameIndex = null
            openHoldSpannedGap = false
        }
        val duration = (end - start).coerceAtLeast(0L)
        val fps = if (duration > 0L && processedFrames > 1L) {
            (processedFrames - 1).toDouble() * 1000.0 / duration.toDouble()
        } else {
            0.0
        }
        return TriggerRunSummary(
            processedFrames = processedFrames,
            durationMs = duration,
            measuredFps = fps,
            ledLogging = ledLogging,
            pressCount = closedEdges.count { it.on },
            totalLedOnMs = onMs,
            edges = closedEdges,
            firstCaptureNs = firstCaptureNs,
            lastCaptureNs = lastCaptureNs,
            suspiciousLongHolds = suspiciousLongHolds,
            captureTimestampFallbacks = captureTimestampFallbacks,
            captureGapCount = captureGapCount,
            totalCaptureGapMs = totalCaptureGapMs,
            uncertainGapHolds = uncertainGapHolds,
            confirmedLedOnMs = (onMs - uncertainMs).coerceAtLeast(0L),
        )
    }

    private fun closeOpenHold(timestampMs: Long, frameIndex: Long) {
        val start = openOnStartMs ?: return
        val holdMs = (timestampMs - start).coerceAtLeast(0L)
        totalOnMs += holdMs
        val suspicious = holdMs >= suspiciousHoldMs
        val uncertain = openHoldSpannedGap
        if (suspicious) suspiciousLongHolds++
        if (uncertain) {
            uncertainGapHolds++
            uncertainOnMs += holdMs
        }
        if (suspicious || uncertain) {
            val onIdx = edges.indexOfLast { it.on && it.frameIndex == openOnFrameIndex }
            if (onIdx >= 0) {
                edges[onIdx] = edges[onIdx].copy(
                    suspiciousLongHold = edges[onIdx].suspiciousLongHold || suspicious,
                    uncertainDueToGap = edges[onIdx].uncertainDueToGap || uncertain,
                )
            }
        }
        openOnStartMs = null
        openOnFrameIndex = null
        openHoldSpannedGap = false
        edges.add(
            LedEdgeRecord(
                timestampMs = timestampMs,
                frameIndex = frameIndex,
                on = false,
                suspiciousLongHold = suspicious,
                uncertainDueToGap = uncertain,
            ),
        )
    }

    companion object {
        /** Holds longer than this are flagged as suspicious (ambient/AE drift stuck ON). */
        const val DEFAULT_SUSPICIOUS_HOLD_MS = 30_000L
    }
}

object TriggerSummaryFormat {
    /**
     * Parser-safe summary as normal event rows (same column count as the header).
     * Notes use `key=value` without commas so Excel/pandas/R never see extra columns.
     */
    fun summaryEventRows(
        summary: TriggerRunSummary,
        timestampMs: Long,
        frameIndex: Long,
    ): List<String> {
        val notes = mutableListOf(
            "total_led_on_ms=${summary.totalLedOnMs}",
            "press_count=${summary.pressCount}",
            "measured_fps=${fmt(summary.measuredFps)}",
            "processed_frames=${summary.processedFrames}",
            "duration_ms=${summary.durationMs}",
            "suspicious_long_holds=${summary.suspiciousLongHolds}",
            "capture_timestamp_fallbacks=${summary.captureTimestampFallbacks}",
            "sparks_est=firing_rate_hz*total_led_on_ms/1000",
        )
        if (summary.captureGapCount > 0 || summary.uncertainGapHolds > 0) {
            notes.add("capture_gaps=${summary.captureGapCount}")
            notes.add("total_capture_gap_ms=${summary.totalCaptureGapMs}")
            notes.add("uncertain_gap_holds=${summary.uncertainGapHolds}")
            notes.add("confirmed_led_on_ms=${summary.confirmedLedOnMs}")
        }
        return notes.map { note ->
            ExperimentCsvFormat.eventRow(
                timestampMs = timestampMs,
                flags = "LED_SUMMARY",
                note = note,
                frameIndex = frameIndex,
                ledOn = null,
            )
        }
    }

    /**
     * Comma-free event note. [existing] may already hold tokens like `record_stop`.
     */
    fun edgeNote(
        suspiciousLongHold: Boolean,
        existing: String = "",
        uncertainCaptureGap: Boolean = false,
    ): String {
        var result = existing.trim()
        if (suspiciousLongHold && !result.contains("suspicious_long_hold=true")) {
            result = if (result.isEmpty()) "suspicious_long_hold=true" else "$result suspicious_long_hold=true"
        }
        if (uncertainCaptureGap && !result.contains("uncertain_capture_gap=true")) {
            result = if (result.isEmpty()) "uncertain_capture_gap=true" else "$result uncertain_capture_gap=true"
        }
        return result
    }

    /** Set of `(timestampMs, frameIndex, on)` keys for all suspicious edges. */
    fun suspiciousEdgeIndex(edges: List<LedEdgeRecord>): Set<Triple<Long, Long, Boolean>> =
        edges.asSequence()
            .filter { it.suspiciousLongHold }
            .map { Triple(it.timestampMs, it.frameIndex, it.on) }
            .toSet()

    /** Map of `(timestampMs, frameIndex, on)` to edges needing post-close note annotations. */
    fun edgeAnnotations(edges: List<LedEdgeRecord>): Map<Triple<Long, Long, Boolean>, LedEdgeRecord> =
        edges.asSequence()
            .filter { it.needsAnnotation }
            .associateBy { Triple(it.timestampMs, it.frameIndex, it.on) }

    /**
     * Annotates a single CSV line in O(1) memory if it matches a key in [suspicious].
     * Ordinary sample rows return immediately without splitting.
     */
    fun annotateEdgeLine(line: String, suspicious: Set<Triple<Long, Long, Boolean>>): String {
        if (suspicious.isEmpty()) return line
        val annotations = suspicious.associateWith { (ts, frame, on) ->
            LedEdgeRecord(timestampMs = ts, frameIndex = frame, on = on, suspiciousLongHold = true)
        }
        return annotateEdgeLine(line, annotations)
    }

    /**
     * Annotates a single CSV line in O(1) memory if it matches a key in [annotations].
     * Stamps `suspicious_long_hold=true` and/or `uncertain_capture_gap=true` without commas.
     */
    fun annotateEdgeLine(
        line: String,
        annotations: Map<Triple<Long, Long, Boolean>, LedEdgeRecord>,
    ): String {
        if (annotations.isEmpty() || line.startsWith("#")) return line
        if (!line.contains(",event,") || (!line.contains(",LED_ON,") && !line.contains(",LED_OFF,"))) {
            return line
        }
        val cols = line.split(",").toMutableList()
        if (cols.size < ExperimentCsvFormat.COLUMN_COUNT) return line
        if (cols[1] != "event") return line
        val on = when (cols[9]) {
            "LED_ON" -> true
            "LED_OFF" -> false
            else -> return line
        }
        val ts = cols[0].toLongOrNull() ?: return line
        val frame = cols[11].toLongOrNull() ?: return line
        val edge = annotations[Triple(ts, frame, on)] ?: return line
        cols[10] = edgeNote(
            suspiciousLongHold = edge.suspiciousLongHold,
            existing = cols[10],
            uncertainCaptureGap = edge.uncertainDueToGap,
        )
        return cols.joinToString(",")
    }

    /**
     * Ensures LED_ON / LED_OFF rows carry `suspicious_long_hold=true` and/or
     * `uncertain_capture_gap=true` when [edges] say so.
     * ON edges are often written before hold duration or capture gaps are known;
     * call this after [TriggerRunAccumulator.finish].
     */
    fun annotateEdgeNotes(lines: List<String>, edges: List<LedEdgeRecord>): List<String> {
        val annotations = edgeAnnotations(edges)
        if (annotations.isEmpty()) return lines
        return lines.map { line -> annotateEdgeLine(line, annotations) }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
}
