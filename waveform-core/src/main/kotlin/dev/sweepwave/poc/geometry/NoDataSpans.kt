package dev.sweepwave.poc.geometry

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.store.TraceSnapshot
import kotlin.math.abs

/** One rectangle of a not-VALID run, in view pixels; seam pieces stay separate. */
data class NoDataSpan(val x0: Float, val x1: Float, val kind: SampleQuality)

/** One run of drawn samples beyond an axis limit, in view pixels; above = beyond maxValue. */
data class ClipSpan(val x0: Float, val x1: Float, val above: Boolean)

/** Caller-owned span scratch; capacity is slots + 1 for the extra seam piece.
 * The kind byte is an Int code: the quality ordinal for spans, 1 above / 0 below for clips. */
internal class SpanBuffer(capacity: Int) {
    val x0 = FloatArray(capacity)
    val x1 = FloatArray(capacity)
    val kind = ByteArray(capacity)
    fun reset() { size = 0 }
    var size = 0
        private set
    fun put(a: Double, b: Double, code: Int) {
        check(size < x0.size)
        x0[size] = a.toFloat()
        x1[size] = b.toFloat()
        kind[size] = code.toByte()
        size++
    }
}

/** The shared walk: runs of classify() != -1, each covering its slots up to the next
 * slot time, cut to lower..watermark and split at the sweep seam. Appends to out. */
private inline fun planRuns(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport,
                            out: SpanBuffer, classify: (Int) -> Int) {
    if (watermarkNs < 0) return
    val lower = viewport.lowerTime(watermarkNs)
    val sweep = viewport.mode == ViewMode.SWEEP
    val duration = viewport.durationNs
    val width = viewport.width.toDouble()
    var i = 0
    while (i < snapshot.size) {
        if (snapshot.timeAt(i) > watermarkNs) break
        val code = classify(i)
        if (code == -1) { i++; continue }
        var j = i
        while (j + 1 < snapshot.size && snapshot.timeAt(j + 1) <= watermarkNs && classify(j + 1) == code) j++
        // A run covers its own slots up to the next slot time; timeAt(size) is legal.
        val t0 = maxOf(snapshot.timeAt(i), lower)
        val t1 = minOf(snapshot.timeAt(j + 1), watermarkNs)
        if (t1 > t0) {
            if (sweep) {
                var t = t0
                while (t < t1) {
                    val phase = Math.floorMod(t - viewport.originNs, duration)
                    val stop = minOf(t1, t + duration - phase)
                    out.put(phase.toDouble() * width / duration,
                        (phase + (stop - t)).toDouble() * width / duration, code)
                    t = stop
                }
            } else {
                out.put((t0 - lower).toDouble() * width / duration,
                    (t1 - lower).toDouble() * width / duration, code)
            }
        }
        i = j + 1
    }
}

/** Rules 4 to 6: one pass over snapshot qualities, cut to the visible time. */
internal fun planSpans(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport, out: SpanBuffer) {
    out.reset()
    planRuns(snapshot, watermarkNs, viewport, out) { i ->
        val q = SampleQuality.entries[snapshot.qualityAt(i)]
        if (q != SampleQuality.VALID) return@planRuns q.ordinal
        val v = snapshot.valueAt(i)
        if (!v.isFinite() || abs(v) > 1e12) SampleQuality.INVALID.ordinal else -1
    }
}

/** Clip marks: runs of DRAWN samples (the FramePlanner.valid rule) whose display value is
 * beyond an axis limit. Exactly on a limit is no clip. Codes: 1 above, 0 below.
 * Appends after the bands; never resets. */
internal fun planClips(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport, out: SpanBuffer) {
    val lo = viewport.minValue
    val hi = viewport.maxValue
    planRuns(snapshot, watermarkNs, viewport, out) { i ->
        // A mark is left out only when bands and marks together exceed the slots of
        // 30 s; the 6 s window uses a fifth of it.
        if (out.size > out.x0.size - 2) return@planRuns -1
        val q = snapshot.qualityAt(i)
        // A filtered snapshot draws display WARMUP; a raw one breaks there.
        val drawn = q == SampleQuality.VALID.ordinal ||
            (snapshot.filtered && q == SampleQuality.WARMUP.ordinal)
        if (!drawn) return@planRuns -1
        val v = viewport.displayValue(snapshot.valueAt(i))
        if (!v.isFinite() || abs(v) > 1e12) -1
        else if (v > hi) 1
        else if (v < lo) 0
        else -1
    }
}