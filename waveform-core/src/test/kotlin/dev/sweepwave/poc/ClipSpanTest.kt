package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** B1 to B5 of the clipping-mark protocol. B6 (vertex streams unchanged) has no frozen
 * oracle in GeometryTest — only planner-versus-planner comparisons — so it stays with
 * the existing geometry tests. */
class ClipSpanTest {
    private val sec = NS_PER_SECOND
    private fun trace(values: DoubleArray, rate: Long = 1,
                      quality: List<SampleQuality> = List(values.size) { SampleQuality.VALID },
                      first: Long = 0, total: Long = first + values.size,
                      filtered: Boolean = false): TraceSnapshot {
        val c = RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(rate), 0, total))
        return TraceSnapshot(c, first, values.copyOf(),
            ByteArray(quality.size) { quality[it].ordinal.toByte() }, filtered = filtered)
    }
    /** All three planners must produce the same clips and span counts. */
    private fun framesOf(s: TraceSnapshot, wm: Long, vp: Viewport): List<GeometryFrame> {
        val id = FrameIdentity(0, 0, 0, 0, 0)
        val fs = listOf(
            FramePlanner.planInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4)),
            FramePlanner.planFastInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4)),
            FramePlanner.planCursorInto(s, wm, vp, id, VertexBuffer(4 * s.size + 4))
        )
        val clips = fs.map { f -> (0 until f.clipCount).map { f.clipAt(it) } }
        assertEquals(clips[0], clips[1])
        assertEquals(clips[0], clips[2])
        assertEquals(fs[0].spanCount, fs[1].spanCount)
        assertEquals(fs[0].spanCount, fs[2].spanCount)
        return fs
    }
    private fun clipsOf(s: TraceSnapshot, wm: Long, vp: Viewport): List<ClipSpan> {
        val f = framesOf(s, wm, vp)[0]
        return (0 until f.clipCount).map { f.clipAt(it) }
    }
    // Scroll, 5 s window, 80 px per s, limits -1 .. 1.
    private fun scroll(duration: Long = 5 * sec, width: Int = 400) =
        Viewport(ViewMode.SCROLL, width, 200, duration, -1.0, 1.0)
    // Sweep, 4 s cycle, 1 s erase, origin 0, 100 px per s, limits -1 .. 1.
    private fun sweep(duration: Long = 4 * sec, erase: Long = sec, origin: Long = 0) =
        Viewport(ViewMode.SWEEP, 400, 200, duration, -1.0, 1.0, erase, origin)
    /** The test's own scroll formula: x = (t - lower) * width / duration. */
    private fun scrollPx(t: Long, wm: Long, duration: Long = 5 * sec, width: Int = 400): Float =
        ((t - (wm - duration)).toDouble() * width / duration).toFloat()
    /** The test's own sweep formula: x = phase * width / duration. */
    private fun sweepPx(t: Long, duration: Long = 4 * sec, width: Int = 400): Float =
        (Math.floorMod(t, duration).toDouble() * width / duration).toFloat()

    @Test fun b1DrawnSamplesAboveAndBelowClipWithNoBand() {
        // Scroll: rate 1, samples at 0..4 s, wm 5 s, lower 0.
        val s = trace(doubleArrayOf(0.0, 2.0, 0.0, -2.0, 0.0))
        val wm = 5 * sec
        assertEquals(listOf(ClipSpan(scrollPx(1 * sec, wm), scrollPx(2 * sec, wm), true),
            ClipSpan(scrollPx(3 * sec, wm), scrollPx(4 * sec, wm), false)),
            clipsOf(s, wm, scroll()))
        assertEquals(0, framesOf(s, wm, scroll())[0].spanCount)
        // Sweep: lower 2 s; the above slot covers [2,3) s, the below slot [3,4) s.
        val sw = trace(doubleArrayOf(0.0, 0.0, 2.0, -2.0, 0.0))
        assertEquals(listOf(ClipSpan(sweepPx(2 * sec), sweepPx(3 * sec), true),
            ClipSpan(sweepPx(3 * sec), 400f, false)),
            clipsOf(sw, wm, sweep()))
        assertEquals(0, framesOf(sw, wm, sweep())[0].spanCount)
    }

    @Test fun b2FaultSamplesClipNothingAndKeepTheirBands() {
        // Outside and inside the range; none of these qualities is drawn.
        val s = trace(doubleArrayOf(5.0, -3.0, Double.NaN, 0.5, 0.0, 0.0),
            quality = listOf(SampleQuality.SATURATED, SampleQuality.INVALID, SampleQuality.MISSING,
                SampleQuality.SATURATED, SampleQuality.VALID, SampleQuality.VALID))
        val wm = 5 * sec
        assertEquals(0, clipsOf(s, wm, scroll()).size)
        assertEquals(4, framesOf(s, wm, scroll())[0].spanCount)
        // Sweep cuts the first two slots before lower; the last two bands remain.
        assertEquals(0, clipsOf(s, wm, sweep()).size)
        assertEquals(2, framesOf(s, wm, sweep())[0].spanCount)
    }

    @Test fun b3ValuesExactlyOnALimitDoNotClip() {
        val s = trace(doubleArrayOf(1.0, -1.0, 0.0))
        assertEquals(0, clipsOf(s, 3 * sec, scroll()).size)
        // Sweep: the exact-max slot covers [2,3) s, the exact-min slot [3,4) s.
        val sw = trace(doubleArrayOf(0.0, 0.0, 1.0, -1.0, 0.0))
        assertEquals(0, clipsOf(sw, 5 * sec, sweep()).size)
    }

    @Test fun b4SpikeSeamAndErasedPart() {
        val wm5 = 5 * sec
        // One-sample spike: one run, one slot wide, both modes.
        val spike = trace(doubleArrayOf(0.0, 2.0, 0.0))
        assertEquals(listOf(ClipSpan(scrollPx(1 * sec, wm5), scrollPx(2 * sec, wm5), true)),
            clipsOf(spike, wm5, scroll()))
        val spikeSweep = trace(doubleArrayOf(0.0, 0.0, 2.0, 0.0, 0.0))
        assertEquals(listOf(ClipSpan(sweepPx(2 * sec), sweepPx(3 * sec), true)),
            clipsOf(spikeSweep, wm5, sweep()))
        // A run over the seam: two pieces touching the right and the left end
        // (the first piece runs phase 3 s to the seam, so it ends at x = 400).
        val seam = trace(doubleArrayOf(0.0, 0.0, 0.0, 2.0, 2.0, 0.0))
        assertEquals(listOf(ClipSpan(sweepPx(3 * sec), 400f, true),
            ClipSpan(0f, sweepPx(1 * sec), true)),
            clipsOf(seam, wm5, sweep()))
        // A run reaching into the erased part: nothing before lower (x 200 = phase 2 s).
        val erased = trace(doubleArrayOf(0.0, 2.0, 2.0, 2.0, 2.0, 0.0))
        assertEquals(listOf(ClipSpan(sweepPx(2 * sec), 400f, true),
            ClipSpan(0f, sweepPx(1 * sec), true)),
            clipsOf(erased, wm5, sweep()))
        // The same cut in scroll: the run starts exactly at x = px(lower) = 0.
        val wide = trace(doubleArrayOf(2.0, 2.0, 2.0, 2.0, 2.0, 0.0))
        val wm = 5 * sec
        assertEquals(listOf(ClipSpan(scrollPx(1 * sec, wm, duration = 4 * sec),
            scrollPx(5 * sec, wm, duration = 4 * sec), true)),
            clipsOf(wide, wm, scroll(duration = 4 * sec)))
    }

    @Test fun b5FilteredWarmupClipsAndBandsRawWarmupBandsOnly() {
        val wm = 5 * sec
        // Filtered: WARMUP is drawn, so one band and one clip over [0,2) s.
        val filtered = trace(doubleArrayOf(2.0, 2.0, 0.0), filtered = true,
            quality = List(3) { SampleQuality.WARMUP })
        val ff = framesOf(filtered, wm, scroll())[0]
        assertEquals(1, ff.clipCount)
        assertEquals(ClipSpan(scrollPx(0 * sec, wm), scrollPx(2 * sec, wm), true), ff.clipAt(0))
        assertEquals(1, ff.spanCount)
        assertEquals(SampleQuality.WARMUP, ff.spanAt(0).kind)
        // Unfiltered: the same slots are not drawn; band only.
        val raw = trace(doubleArrayOf(2.0, 2.0, 0.0),
            quality = List(3) { SampleQuality.WARMUP })
        assertEquals(0, clipsOf(raw, wm, scroll()).size)
        assertEquals(1, framesOf(raw, wm, scroll())[0].spanCount)
        // An above run directly followed by a below run: two runs, both modes.
        val flip = trace(doubleArrayOf(2.0, -2.0, 0.0))
        assertEquals(listOf(ClipSpan(scrollPx(0 * sec, wm), scrollPx(1 * sec, wm), true),
            ClipSpan(scrollPx(1 * sec, wm), scrollPx(2 * sec, wm), false)),
            clipsOf(flip, wm, scroll()))
        val flipSweep = trace(doubleArrayOf(0.0, 0.0, 2.0, -2.0, 0.0))
        assertEquals(listOf(ClipSpan(sweepPx(2 * sec), sweepPx(3 * sec), true),
            ClipSpan(sweepPx(3 * sec), 400f, false)),
            clipsOf(flipSweep, wm, sweep()))
    }

    /** A SpanBuffer too small for all clip runs: no exception, all bands kept, marks dropped. */
    @Test fun tooSmallSpanBufferKeepsAllBands() {
        // Scroll, 3 s window, wm 3 s, lower 0. One MISSING band over [0,1) s and
        // one above run over [1,3) s; capacity 2 leaves room for the band only.
        val s = trace(doubleArrayOf(Double.NaN, 2.0, 2.0),
            quality = listOf(SampleQuality.MISSING, SampleQuality.VALID, SampleQuality.VALID))
        val wm = 3 * sec
        val f = FramePlanner.planInto(s, wm, scroll(duration = 3 * sec),
            FrameIdentity(0, 0, 0, 0, 0), VertexBuffer(4 * s.size + 4), SpanBuffer(2))
        // x = (t - lower) * 400 / 3 s: the band runs 0 to 400/3 = 133.333 px.
        assertEquals(1, f.spanCount)
        assertEquals(SampleQuality.MISSING, f.spanAt(0).kind)
        assertEquals(scrollPx(0 * sec, wm, duration = 3 * sec), f.spanAt(0).x0)
        assertEquals(scrollPx(1 * sec, wm, duration = 3 * sec), f.spanAt(0).x1)
        assertEquals(0, f.clipCount)
    }

    // --- Session test through DrawLease ---
    private class Clock : MonotonicClock {
        val t = AtomicLong()
        override fun nowNs() = t.get()
        fun ms(n: Long) { t.addAndGet(n * 1_000_000) }
    }
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 3 * NS_PER_SECOND
        while (!condition()) { if (System.nanoTime() > end) fail("Condition timed out"); Thread.sleep(2) }
    }
    private fun view(lo: Double, hi: Double) =
        mapOf("ecg" to Viewport(ViewMode.SCROLL, 400, 100, 2 * sec, lo, hi))

    @Test fun sessionClipsThroughDrawLease() {
        val c = Clock()
        val plan = ReplayPlan(listOf(RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(100), 0, 501))))
        val s = ReplaySession(plan, c)
        try {
            // A range far inside the signal: every drawn sample is beyond a limit.
            val a = s.attach(view(-1e-9, 1e-9))
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            c.ms(1000)
            waitFor { s.status().watermarkNs == 500_000_000L }
            var lease: DrawLease? = null
            waitFor { lease = s.acquire(a); lease != null }
            val narrow = lease!!
            val narrowClips = narrow.clipCount(0)
            val committed = s.status().channels[0].counts.committed
            assertTrue(narrowClips > 0)
            // A release makes clip() unreadable like span().
            narrow.close()
            try { narrow.clip(0, 0); fail("expected a release error") } catch (_: IllegalStateException) {}
            try { narrow.span(0, 0); fail("expected a release error") } catch (_: IllegalStateException) {}
            // The same running replay with a range wider than any sample: no clips,
            // and the status sample count is unchanged by the view.
            assertTrue(s.configure(a, view(-1e9, 1e9)))
            var wideLease: DrawLease? = null
            waitFor { wideLease = s.acquire(a); wideLease != null }
            val wide = wideLease!!
            try {
                assertEquals(0, wide.clipCount(0))
                assertEquals(committed, s.status().channels[0].counts.committed)
            } finally { wide.close() }
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }
}