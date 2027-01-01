package dev.sweepwave.ecg

import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport

/** Visible part of one interval; [startVisible]/[endVisible] mark the true ends. */
data class PixelSpan(val x0: Double, val x1: Double, val startVisible: Boolean, val endVisible: Boolean)

/**
 * Pure record-time to pixel mapping, identical to FramePlanner: sweep
 * x = floorMod(t - origin, duration) * width / duration, visible when lower <
 * t <= watermark; scroll x = (t - lower) * width / duration, visible when
 * lower <= t <= watermark.
 */
object StripGeometry {
    /** Pixel of [timeNs], or null when not visible. */
    fun xOf(v: Viewport, watermarkNs: Long, timeNs: Long): Double? {
        if (!visible(v, watermarkNs, timeNs)) return null
        return if (v.mode == ViewMode.SWEEP)
            Math.floorMod(timeNs - v.originNs, v.durationNs).toDouble() * v.width / v.durationNs
        else (timeNs - v.lowerTime(watermarkNs)).toDouble() * v.width / v.durationNs
    }

    /** Visible part of [fromNs, toNs] in time order; 0, 1 or 2 spans. Requires fromNs <= toNs. */
    fun spans(v: Viewport, watermarkNs: Long, fromNs: Long, toNs: Long): List<PixelSpan> {
        require(fromNs <= toNs) { "$fromNs > $toNs" }
        val sweep = v.mode == ViewMode.SWEEP
        val lower = v.lowerTime(watermarkNs)
        var a = fromNs
        val b = minOf(toNs, watermarkNs)
        if (sweep && a <= lower) a = lower + 1 else if (!sweep && a < lower) a = lower
        if (b < a) return emptyList()
        val startVisible = visible(v, watermarkNs, fromNs)
        val endVisible = toNs <= watermarkNs
        val out = ArrayList<PixelSpan>(2)
        if (!sweep) {
            out.add(PixelSpan(xOf(v, watermarkNs, a)!!, xOf(v, watermarkNs, b)!!, startVisible, endVisible))
            return out
        }
        // Sweep: split where the phase wraps; the first part ends at width.
        val wrapFirst = v.originNs + ((Math.floorDiv(a - v.originNs, v.durationNs) + 1) * v.durationNs)
        if (wrapFirst <= b) {
            val xa = xOf(v, watermarkNs, a)!!
            out.add(PixelSpan(xa, v.width.toDouble(), startVisible, false))
            out.add(PixelSpan(0.0, xOf(v, watermarkNs, b)!!, false, endVisible))
        } else {
            out.add(PixelSpan(xOf(v, watermarkNs, a)!!, xOf(v, watermarkNs, b)!!, startVisible, endVisible))
        }
        return out
    }

    /** Record time at pixel [x], or null outside 0..width, erased, or before time 0. */
    fun timeAt(v: Viewport, watermarkNs: Long, x: Double): Long? {
        if (!x.isFinite() || x < 0.0 || x > v.width) return null
        val phase = Math.round(x * v.durationNs.toDouble() / v.width).toLong()
        return if (v.mode == ViewMode.SCROLL) {
            val t = v.lowerTime(watermarkNs) + phase
            if (t in v.lowerTime(watermarkNs)..watermarkNs && t >= 0) t else null
        } else {
            // Sweep: x gives only the phase, so t = originNs + phase + n * duration.
            // Take the largest n with t <= watermark; erased x gives none.
            val base = v.originNs + phase
            val t = base + Math.floorDiv(watermarkNs - base, v.durationNs) * v.durationNs
            if (t <= v.lowerTime(watermarkNs) || t < 0) null else t
        }
    }

    /** Region whose visible span is nearest to [x] within [slopPx]; a tie takes the earlier one. */
    fun regionAt(regions: List<WaveRegion>, v: Viewport, watermarkNs: Long, x: Double, slopPx: Double): WaveRegion? {
        var best: WaveRegion? = null
        var bestDist = Double.POSITIVE_INFINITY
        for (r in regions) {
            for (s in spans(v, watermarkNs, r.onsetNs, r.offsetNs)) {
                val d = if (x < s.x0) s.x0 - x else if (x > s.x1) x - s.x1 else 0.0
                if (d <= slopPx && d < bestDist) {
                    bestDist = d
                    best = r
                }
            }
        }
        return best
    }

    private fun visible(v: Viewport, watermarkNs: Long, t: Long): Boolean =
        t <= watermarkNs && if (v.mode == ViewMode.SWEEP) t > v.lowerTime(watermarkNs) else t >= v.lowerTime(watermarkNs)
}