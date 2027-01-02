package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class NoDataSpanTest {
    private val sec = NS_PER_SECOND
    private fun trace(values: DoubleArray, rate: Long = 1, offset: Long = 0,
                      quality: List<SampleQuality> = List(values.size) { SampleQuality.VALID },
                      first: Long = 0, total: Long = first + values.size): TraceSnapshot {
        val c = RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(rate), offset, total))
        return TraceSnapshot(c, first, values.copyOf(), ByteArray(quality.size) { quality[it].ordinal.toByte() })
    }
    /** All three planners must produce the same spans (S4). */
    private fun spansOf(s: TraceSnapshot, wm: Long, vp: Viewport): List<NoDataSpan> {
        val id = FrameIdentity(0, 0, 0, 0, 0)
        val lists = listOf(
            FramePlanner.planInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4), SpanBuffer(s.size + 1)),
            FramePlanner.planFastInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4), SpanBuffer(s.size + 1)),
            FramePlanner.planCursorInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4), SpanBuffer(s.size + 1))
        ).map { f -> (0 until f.spanCount).map { f.spanAt(it) } }
        assertEquals(lists[0], lists[1])
        assertEquals(lists[0], lists[2])
        return lists[0]
    }
    private fun assertRects(expected: List<Triple<Float, Float, SampleQuality>>, actual: List<NoDataSpan>) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals(expected[i].third, actual[i].kind)
            assertEquals(expected[i].first, actual[i].x0, 0.001f)
            assertEquals(expected[i].second, actual[i].x1, 0.001f)
            assertTrue(actual[i].x0 >= 0f && actual[i].x1 <= 400f)
        }
    }
    private fun scroll(duration: Long = 4 * sec, width: Int = 400) =
        Viewport(ViewMode.SCROLL, width, 200, duration, -1.0, 1.0)
    private fun sweep(duration: Long = 4 * sec, erase: Long = sec, origin: Long = 0) =
        Viewport(ViewMode.SWEEP, 400, 200, duration, -1.0, 1.0, erase, origin)

    @Test fun s1StatesSingleSlotsAndAdjacentRuns() {
        // rate 1: slot i covers [i, i+1) s; lower = 2 s, 100 px per s.
        val s = trace(doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, Double.NaN),
            quality = listOf(SampleQuality.VALID, SampleQuality.MISSING, SampleQuality.MISSING,
                SampleQuality.INVALID, SampleQuality.SATURATED, SampleQuality.WARMUP, SampleQuality.VALID),
            total = 9)
        val spans = spansOf(s, 6 * sec, scroll())
        assertRects(listOf(Triple(0f, 100f, SampleQuality.MISSING),
            Triple(100f, 200f, SampleQuality.INVALID),
            Triple(200f, 300f, SampleQuality.SATURATED),
            Triple(300f, 400f, SampleQuality.WARMUP)), spans)
        // A NaN VALID slot right at the watermark is cut away completely.
        assertEquals(4, spansOf(s, 6 * sec, scroll()).size)
    }

    @Test fun s2SweepSeamEdgesAndEnds() {
        // rate 2: slot times 0, 0.5, ... 4.5 s; wm 4.5 s, lower 1.5 s.
        val missing = { i: Int -> i in 7..9 }
        val warm = { i: Int -> if (i == 8) SampleQuality.WARMUP else SampleQuality.VALID }
        fun snap(flags: (Int) -> SampleQuality) = trace(DoubleArray(10) { 0.0 }, rate = 2, total = 11,
            quality = List(10) { flags(it) })
        // A run across the seam: one piece ending at width and one starting at 0.
        assertRects(listOf(Triple(350f, 400f, SampleQuality.MISSING),
            Triple(0f, 50f, SampleQuality.MISSING)),
            spansOf(snap { if (missing(it)) SampleQuality.MISSING else SampleQuality.VALID },
                4500_000_000L, sweep()))
        // A run ending exactly at the seam ends at width with no second piece.
        assertRects(listOf(Triple(300f, 400f, SampleQuality.MISSING)),
            spansOf(trace(DoubleArray(10) { 0.0 }, rate = 2, total = 11,
                quality = List(10) { if (it in 6..7) SampleQuality.MISSING else SampleQuality.VALID }),
                4500_000_000L, sweep()))
        // At the head (the watermark): the run starts at x = 0.
        assertRects(listOf(Triple(0f, 50f, SampleQuality.WARMUP)),
            spansOf(snap(warm), 4500_000_000L, sweep()))
        // At the left end of the visible time in scroll mode.
        assertRects(listOf(Triple(0f, 100f, SampleQuality.MISSING)),
            spansOf(trace(DoubleArray(8) { 0.0 },
                quality = List(8) { if (it == 0) SampleQuality.MISSING else SampleQuality.VALID }, total = 8),
                4 * sec, scroll()))
        // At the last slot of the recording: timeAt(sampleCount) is the run end.
        assertRects(listOf(Triple(350f, 400f, SampleQuality.MISSING)),
            spansOf(trace(DoubleArray(6) { 0.0 },
                quality = List(6) { if (it == 5) SampleQuality.MISSING else SampleQuality.VALID }, total = 6),
                6 * sec, scroll(duration = 8 * sec)))
    }

    @Test fun s3BeforeStartAfterEndAndEvictedHistoryHaveNoSpan() {
        // The recording has not started: the only visible slot is beyond the watermark.
        val early = trace(DoubleArray(3) { 0.0 }, offset = 5 * sec,
            quality = List(3) { SampleQuality.MISSING }, total = 3)
        assertEquals(0, spansOf(early, 5 * sec, scroll()).size)
        // After the end of the recording the visible window no longer reaches it.
        val late = trace(DoubleArray(2) { 0.0 },
            quality = listOf(SampleQuality.MISSING, SampleQuality.VALID), total = 2)
        assertEquals(0, spansOf(late, 10 * sec, scroll()).size)
        // Waiting watermark: nothing at all.
        assertEquals(0, spansOf(late, -1, scroll()).size)
        // Evicted history: a span starts at the retained first slot, never before it.
        val evicted = trace(DoubleArray(4) { 0.0 },
            quality = listOf(SampleQuality.MISSING, SampleQuality.VALID, SampleQuality.VALID, SampleQuality.VALID),
            first = 5, total = 10)
        assertRects(listOf(Triple(300f, 400f, SampleQuality.MISSING)), spansOf(evicted, 6 * sec, scroll()))
    }

    @Test fun s4s5RandomizedSpansMatchSlowPerSlotCheck() {
        val r = Random(4242)
        // Independent slow check: per slot, cut the slot's own interval to the visible
        // time and map it; pieces join the previous span only across a neighbour slot
        // (sequence i and i + 1) of the same state with no seam between them.
        fun slow(snap: TraceSnapshot, wm: Long, vp: Viewport): List<NoDataSpan> {
            if (wm < 0) return emptyList()
            val lower = vp.lowerTime(wm)
            val dur = vp.durationNs.toDouble(); val w = vp.width.toDouble()
            val merged = mutableListOf<NoDataSpan>()
            var lastSlot = -1 // slot the last emitted piece belongs to
            for (i in 0 until snap.size) {
                val t = snap.timeAt(i)
                if (t > wm) break
                val q = SampleQuality.entries[snap.qualityAt(i)]
                val v = snap.valueAt(i)
                val st = if (q == SampleQuality.VALID && (!v.isFinite() || abs(v) > 1e12))
                    SampleQuality.INVALID else q
                if (st == SampleQuality.VALID) continue
                var a = maxOf(t, lower)
                val b = minOf(snap.timeAt(i + 1), wm)
                if (a >= b) continue // empty slot piece, as in the planner
                // A seam exactly at the slot boundary keeps the two pieces apart.
                val seam = vp.mode != ViewMode.SCROLL &&
                    Math.floorMod(t - vp.originNs, vp.durationNs) == 0L
                fun emit(x0: Double, x1: Double) {
                    val last = merged.lastOrNull()
                    if (last != null && last.kind == st && i == lastSlot + 1 && !seam)
                        merged[merged.size - 1] = NoDataSpan(last.x0, maxOf(last.x1, x1.toFloat()), st)
                    else merged.add(NoDataSpan(x0.toFloat(), x1.toFloat(), st))
                    lastSlot = i
                }
                if (vp.mode != ViewMode.SCROLL) {
                    while (a < b) {
                        val phase = Math.floorMod(a - vp.originNs, vp.durationNs)
                        val stop = minOf(b, a + vp.durationNs - phase)
                        emit(phase.toDouble() * w / dur, (phase + (stop - a)).toDouble() * w / dur)
                        a = stop
                    }
                } else emit((a - lower) * w / dur, (b - lower) * w / dur)
            }
            return merged
        }
        repeat(300) {
            val rate = r.nextLong(1, 1001)
            val n = r.nextInt(1, 200)
            val offset = r.nextLong(0, 2 * sec)
            val channel = RegularChannel("t", SignalKind.ECG, null, RegularTimeline(SampleRate(rate), offset, n.toLong()))
            val values = DoubleArray(n) {
                when (r.nextInt(20)) {
                    0 -> Double.NaN
                    1 -> 1e13
                    else -> r.nextDouble(-1.0, 1.0)
                }
            }
            val flags = Array(n) { SampleQuality.VALID }
            var i = 0
            while (i < n) {
                if (r.nextInt(3) == 0) {
                    val q = SampleQuality.entries[1 + r.nextInt(4)]
                    var j = i
                    while (j < n && r.nextInt(4) != 0) j++
                    for (k in i until j) flags[k] = q
                    i = j
                } else i++
            }
            val snap = TraceSnapshot(channel, 0, values,
                ByteArray(n) { flags[it].ordinal.toByte() })
            val width = r.nextInt(50, 801)
            val duration = r.nextLong(100_000_000, 5 * sec)
            val wm = when (r.nextInt(10)) {
                0 -> -1L
                1 -> channel.timeline.lastTimeNs
                else -> channel.timeline.timeAt(r.nextLong(0, n.toLong()))
            }
            val vp = if (r.nextBoolean()) {
                val erase = ((duration + width - 1) / width + r.nextLong(0, duration / 2))
                    .coerceIn(1, duration - 1)
                Viewport(ViewMode.SWEEP, width, 60, duration, -1.0, 1.0, erase, r.nextLong(-2 * sec, 2 * sec))
            } else Viewport(ViewMode.SCROLL, width, 60, duration, -1.0, 1.0)
            val actual = spansOf(snap, wm, vp)
            val expected = slow(snap, wm, vp)
            for (q in SampleQuality.entries) {
                val e = expected.filter { it.kind == q }.sortedBy { it.x0 }
                val a = actual.filter { it.kind == q }.sortedBy { it.x0 }
                assertEquals("traces=$it kind=$q", e.size, a.size)
                for (k in e.indices) {
                    assertEquals("traces=$it kind=$q x0", e[k].x0, a[k].x0, 0.01f)
                    assertEquals("traces=$it kind=$q x1", e[k].x1, a[k].x1, 0.01f)
                    assertTrue(a[k].x0 >= 0f && a[k].x1 <= vp.width.toFloat())
                }
            }
            // No line of the frame overlaps a span by more than 0.01 px in x.
            val f = FramePlanner.planInto(snap, wm, vp, FrameIdentity(0, 0, 0, 0, 0), VertexBuffer(4 * snap.size + 4))
            var moveX = 0f
            for (j in 0 until f.size) {
                val v = f.vertexAt(j)
                if (v.op == VertexOp.MOVE) moveX = v.x
                if (v.op == VertexOp.LINE) {
                    val lo = minOf(moveX, v.x); val hi = maxOf(moveX, v.x)
                    for (k in 0 until f.spanCount) {
                        val sp = f.spanAt(k)
                        assertTrue("traces=$it line $j over span $k",
                            minOf(hi, sp.x1) - maxOf(lo, sp.x0) <= 0.01f)
                    }
                }
            }
        }
    }
}