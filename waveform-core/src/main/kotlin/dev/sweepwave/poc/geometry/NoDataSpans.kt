package dev.sweepwave.poc.geometry

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.store.TraceSnapshot
import kotlin.math.abs

/** One rectangle of a not-VALID run, in view pixels; seam pieces stay separate. */
data class NoDataSpan(val x0: Float, val x1: Float, val kind: SampleQuality)

/** Caller-owned span scratch; capacity is slots + 1 for the extra seam piece. */
internal class SpanBuffer(capacity: Int) {
    val x0 = FloatArray(capacity)
    val x1 = FloatArray(capacity)
    val kind = ByteArray(capacity)
    fun reset() { size = 0 }
    var size = 0
        private set
    fun put(a: Double, b: Double, st: SampleQuality) {
        check(size < x0.size)
        x0[size] = a.toFloat()
        x1[size] = b.toFloat()
        kind[size] = st.ordinal.toByte()
        size++
    }
}

/** Rules 4 to 6: one pass over snapshot qualities, cut to the visible time. */
internal fun planSpans(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport, out: SpanBuffer) {
    out.reset()
    if (watermarkNs < 0) return
    val lower = viewport.lowerTime(watermarkNs)
    val sweep = viewport.mode == ViewMode.SWEEP
    val duration = viewport.durationNs
    val width = viewport.width.toDouble()
    fun stateOf(i: Int): SampleQuality {
        val q = SampleQuality.entries[snapshot.qualityAt(i)]
        if (q != SampleQuality.VALID) return q
        val v = snapshot.valueAt(i)
        return if (!v.isFinite() || abs(v) > 1e12) SampleQuality.INVALID else q
    }
    var i = 0
    while (i < snapshot.size) {
        if (snapshot.timeAt(i) > watermarkNs) break
        val st = stateOf(i)
        if (st == SampleQuality.VALID) { i++; continue }
        var j = i
        while (j + 1 < snapshot.size && snapshot.timeAt(j + 1) <= watermarkNs && stateOf(j + 1) == st) j++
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
                        (phase + (stop - t)).toDouble() * width / duration, st)
                    t = stop
                }
            } else {
                out.put((t0 - lower).toDouble() * width / duration,
                    (t1 - lower).toDouble() * width / duration, st)
            }
        }
        i = j + 1
    }
}