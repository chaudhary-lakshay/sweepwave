package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgWindow
import dev.sweepwave.poc.analysis.EcgWindowMonitor
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.analysis.Ready
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

/** Display filter in the live session: engine, session and planner level. */
class DisplayTraceTest {
    private val ms = 1_000_000L
    private fun channel(hz: Long = 100, count: Long = 401, offset: Long = 0) =
        RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(hz), offset, count))
    private fun plan(hz: Long = 100, count: Long = 401) = ReplayPlan(listOf(channel(hz, count)))
    private fun lp(hz: Double) = listOf(FilterStage(Response.LOW_PASS, hz))

    /** Two detached traces must agree on sequences, times, qualities and value bits. */
    private fun assertSameTrace(x: TraceSnapshot, y: TraceSnapshot) {
        assertEquals(x.firstSequence, y.firstSequence)
        assertEquals(x.size, y.size)
        for (i in 0 until x.size) {
            val a = x.sampleAt(i); val b = y.sampleAt(i)
            assertEquals("sequence at $i", a.sequence, b.sequence)
            assertEquals("time at $i", a.timeNs, b.timeNs)
            assertEquals("quality at $i", a.quality, b.quality)
            assertEquals("value bits at $i", x.valueAt(i).toRawBits(), y.valueAt(i).toRawBits())
        }
    }

    private fun drain(c: ManualClock, e: SessionEngine, quantum: Int = 256) {
        var inner = 0
        while (e.tick(quantum)) check(++inner < 1_000_000) { "Did not drain" }
    }
    /** A clock jump of 2 s or more pauses the engine, so step by at most 100 ms. */
    private fun advance(c: ManualClock, e: SessionEngine, delta: Long, quantum: Int = 256) {
        var left = delta
        while (left > 0) {
            val step = minOf(left, 100 * ms)
            c.advance(step); left -= step
            drain(c, e, quantum)
        }
    }
    private fun drainToEnd(c: ManualClock, e: SessionEngine, quantum: Int = 256) {
        var guard = 0
        while (e.status().state == EngineState.RUNNING) {
            advance(c, e, 20 * ms, quantum)
            check(++guard < 100_000) { "Did not finish" }
        }
        assertEquals(EngineState.ENDED, e.status().state)
    }
    private fun runToEnd(faults: List<Fault> = emptyList(), quantum: Int = 256,
                         filters: Map<String, List<FilterStage>> = emptyMap(),
                         hz: Long = 100, count: Long = 401): SessionEngine {
        val c = ManualClock()
        val e = SessionEngine(plan(hz, count), c, 17, faults).also { it.start() }
        if (filters.isNotEmpty()) e.setDisplayFilters(filters)
        drainToEnd(c, e, quantum)
        return e
    }

    private class Clock : MonotonicClock {
        val t = AtomicLong()
        override fun nowNs() = t.get()
        fun ms(n: Long) { t.addAndGet(n * 1_000_000) }
    }
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 3 * NS_PER_SECOND
        while (!condition()) { if (System.nanoTime() > end) fail("Condition timed out"); Thread.sleep(2) }
    }

    // ---------- S6: a filtered trace draws inside the settling span ----------

    private fun lineSegments(f: GeometryFrame): List<Pair<Float, Float>> {
        val segs = mutableListOf<Pair<Float, Float>>()
        var px = 0f
        for (j in 0 until f.size) {
            val v = f.vertexAt(j)
            if (v.op == VertexOp.MOVE) px = v.x
            if (v.op == VertexOp.LINE) { segs += minOf(px, v.x) to maxOf(px, v.x); px = v.x }
        }
        return segs
    }
    private fun overlaps(seg: Pair<Float, Float>, lo: Float, hi: Float) =
        seg.first < hi - 0.01f && seg.second > lo + 0.01f

    @Test fun s6FilteredSettlingDrawsAndRawWarmupStillBreaks() {
        // rate 100: 30 slots of 10 ms; scroll 300 ms over 400 px.
        val ch = RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(100), 0, 30))
        val values = DoubleArray(30) { 0.01 * it }
        val q = MutableList(30) { SampleQuality.VALID }
        q[5] = SampleQuality.WARMUP; q[6] = SampleQuality.WARMUP
        values[15] = Double.NaN; q[15] = SampleQuality.MISSING
        values[20] = Double.NaN; q[20] = SampleQuality.INVALID
        fun snap(filtered: Boolean) = TraceSnapshot(ch, 0, values.copyOf(),
            ByteArray(30) { q[it].ordinal.toByte() }, filtered = filtered)
        val wm = 290_000_000L
        val vp = Viewport(ViewMode.SCROLL, 400, 100, 300_000_000L, -1.0, 1.0)
        // The settling span covers 50..70 ms; the INVALID/MISSING slots stay undrawn.
        val warmLo = 200.0f / 3.0f; val warmHi = 280.0f / 3.0f
        val badLo = 200.0f; val badHi = 640.0f / 3.0f
        // Slot 20 (INVALID, 200..210 ms) covers x 266.67..280 at 4/3 px per ms.
        val invLo = 800.0f / 3.0f; val invHi = 280.0f
        fun planners(s: TraceSnapshot) = listOf(
            FramePlanner.planInto(s, wm, vp, FrameIdentity(0, 0, 0, 0, 0), VertexBuffer(4 * s.size + 4)),
            FramePlanner.planFastInto(s, wm, vp, FrameIdentity(0, 0, 0, 0, 0), VertexBuffer(4 * s.size + 4)),
            FramePlanner.planCursorInto(s, wm, vp, FrameIdentity(0, 0, 0, 0, 0), VertexBuffer(4 * s.size + 4)))
        for (f in planners(snap(true))) {
            val segs = lineSegments(f)
            assertTrue("No line inside the settling span", segs.any { overlaps(it, warmLo, warmHi) })
            assertTrue("Line over a non-VALID source slot", segs.none { overlaps(it, badLo, badHi) })
            assertTrue("Line over the INVALID slot 20", segs.none { overlaps(it, invLo, invHi) })
        }
        for (f in planners(snap(false))) {
            assertTrue("Raw WARMUP must break the line",
                lineSegments(f).none { overlaps(it, warmLo, warmHi) })
            assertTrue("Raw line over the INVALID slot 20",
                lineSegments(f).none { overlaps(it, invLo, invHi) })
        }
    }

    // ---------- F4: out of order inside the watermark ----------

    @Test fun f4OutOfOrderWithinWatermarkMatchesPlainDelivery() {
        val filters = mapOf("ecg" to lp(10.0))
        val plain = runToEnd(filters = filters)
        // Chunk 3 (sequences 33..43) is delayed 200 ms: it lands after chunk 4
        // but before the watermark passes its own times.
        val delayed = runToEnd(listOf(Fault("ecg", 3, FaultKind.DELAY, 200 * ms)), filters = filters)
        val n = delayed.status().channels.single().counts
        assertEquals(0L, n.late)
        assertEquals(401L, n.committed)
        assertTrue(delayed.displaySnapshot("ecg").filtered)
        assertSameTrace(plain.snapshot("ecg"), delayed.snapshot("ecg"))
        assertSameTrace(plain.displaySnapshot("ecg"), delayed.displaySnapshot("ecg"))
    }

    // ---------- F5: late delivery, missing slots and the filter restart ----------

    @Test fun f5LateChunkIsMissingAndTheFilterRestartsThere() {
        val stages = lp(10.0)
        val e = runToEnd(listOf(Fault("ecg", 3, FaultKind.DELAY, 900 * ms)), filters = mapOf("ecg" to stages))
        val n = e.status().channels.single().counts
        assertEquals(11L, n.late)
        assertEquals(11L, n.missing)
        val raw = e.snapshot("ecg"); val disp = e.displaySnapshot("ecg")
        // Chunk 3 covers sequences 33..43: MISSING with NaN in both traces.
        for (seq in 33..43) {
            assertEquals(SampleQuality.MISSING, raw.sampleAt(seq).quality)
            assertTrue(raw.valueAt(seq).isNaN())
            assertEquals(SampleQuality.MISSING, disp.sampleAt(seq).quality)
            assertTrue(disp.valueAt(seq).isNaN())
        }
        // The raw slots after the gap stay VALID; the display restarts and settles.
        // N = ceil(ln 0.01 / ln r) for this 10 Hz low-pass at 100 Hz is 11.
        val settled = DisplayFilter(SampleRate(100), stages).settlingSamples
        assertEquals(11, settled)
        for (seq in 44 until 44 + settled) {
            assertEquals(SampleQuality.VALID, raw.sampleAt(seq).quality)
            assertEquals(SampleQuality.WARMUP, disp.sampleAt(seq).quality)
            assertTrue(disp.valueAt(seq).isFinite())
        }
        assertEquals(SampleQuality.VALID, disp.sampleAt(44 + settled).quality)
    }

    // ---------- F6: tick size, pause and restart ----------

    @Test fun f6TickSizePauseAndRestartDoNotChangeTheFilteredTrace() {
        val filters = mapOf("ecg" to lp(10.0))
        val plain = runToEnd(filters = filters)
        val fine = runToEnd(quantum = 1, filters = filters)
        val coarse = runToEnd(quantum = 4096, filters = filters)
        assertSameTrace(plain.displaySnapshot("ecg"), fine.displaySnapshot("ecg"))
        assertSameTrace(plain.displaySnapshot("ecg"), coarse.displaySnapshot("ecg"))
        // Pause and resume in the middle.
        val c = ManualClock()
        val paused = SessionEngine(plan(), c, 17).also { it.start() }
        paused.setDisplayFilters(filters)
        advance(c, paused, 100 * ms)
        paused.pause(); c.advance(3_000 * ms); assertFalse(paused.tick())
        paused.resume()
        drainToEnd(c, paused)
        assertSameTrace(plain.displaySnapshot("ecg"), paused.displaySnapshot("ecg"))
        // Stop and start again: the second epoch equals a plain run.
        val c2 = ManualClock()
        val restarted = SessionEngine(plan(), c2, 17).also { it.start() }
        restarted.setDisplayFilters(filters)
        advance(c2, restarted, 200 * ms)
        restarted.stop(); restarted.start()
        drainToEnd(c2, restarted)
        assertSameTrace(plain.displaySnapshot("ecg"), restarted.displaySnapshot("ecg"))
    }

    // ---------- F7: before start, mid-run change and back to raw ----------

    @Test fun f7BeforeStartEqualsMidRunAndEmptyMapGivesRawBack() {
        // A 4 s record: the whole history is kept, so a mid-run change recomputes fully.
        val a = lp(10.0); val b = lp(1.0)
        // A chosen before start.
        val c0 = ManualClock(); val e0 = SessionEngine(plan(), c0, 17)
        e0.setDisplayFilters(mapOf("ecg" to a))
        e0.start(); drainToEnd(c0, e0)
        // A chosen in the middle of a run.
        val c1 = ManualClock(); val e1 = SessionEngine(plan(), c1, 17).also { it.start() }
        advance(c1, e1, 2_000 * ms)
        e1.setDisplayFilters(mapOf("ecg" to a))
        drainToEnd(c1, e1)
        assertSameTrace(e0.displaySnapshot("ecg"), e1.displaySnapshot("ecg"))
        // A changed to B in the middle equals B from the start.
        val c2 = ManualClock(); val e2 = SessionEngine(plan(), c2, 17).also { it.start() }
        e2.setDisplayFilters(mapOf("ecg" to a))
        advance(c2, e2, 2_000 * ms)
        e2.setDisplayFilters(mapOf("ecg" to b))
        drainToEnd(c2, e2)
        val c3 = ManualClock(); val e3 = SessionEngine(plan(), c3, 17)
        e3.setDisplayFilters(mapOf("ecg" to b))
        e3.start(); drainToEnd(c3, e3)
        assertSameTrace(e2.displaySnapshot("ecg"), e3.displaySnapshot("ecg"))
        // An empty map gives back exactly the raw trace.
        e3.setDisplayFilters(emptyMap())
        val raw = e3.snapshot("ecg"); val disp = e3.displaySnapshot("ecg")
        assertSameTrace(raw, disp)
        assertFalse(disp.filtered)
    }

    @Test fun f7AChannelAbsentFromTheMapLosesItsFilter() {
        val a = lp(10.0); val b = lp(1.0)
        val two = ReplayPlan(listOf(
            RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(100), 0, 401)),
            RegularChannel("pleth", SignalKind.PLETH, null, RegularTimeline(SampleRate(100), 0, 401))))
        val c = ManualClock(); val e = SessionEngine(two, c, 17).also { it.start() }
        e.setDisplayFilters(mapOf("ecg" to a, "pleth" to b))
        advance(c, e, 2_000 * ms)
        // A map with only "ecg" removes the filter of the other channel.
        e.setDisplayFilters(mapOf("ecg" to a))
        assertTrue(e.displaySnapshot("ecg").filtered)
        val raw = e.snapshot("pleth"); val gone = e.displaySnapshot("pleth")
        assertSameTrace(raw, gone)
        assertFalse(gone.filtered)
        drainToEnd(c, e)
        assertSameTrace(e.snapshot("pleth"), e.displaySnapshot("pleth"))
    }

    // ---------- R1: raw snapshots untouched, no values under non-VALID slots ----------

    @Test fun r1RawSnapshotIsUntouchedAndDisplayHoldsNoInventedValues() {
        val faults = listOf(
            Fault("ecg", 0, FaultKind.INVALID, sampleOffset = 1),
            Fault("ecg", 1, FaultKind.SATURATED),
            Fault("ecg", 2, FaultKind.WARMUP),
            Fault("ecg", 3, FaultKind.DROP),
            Fault("ecg", 4, FaultKind.DELAY, 900 * ms))
        val plain = runToEnd(faults)
        val filtered = runToEnd(faults, filters = mapOf("ecg" to lp(10.0)))
        assertSameTrace(plain.snapshot("ecg"), filtered.snapshot("ecg"))
        assertTrue(filtered.displaySnapshot("ecg").filtered)
        val raw = filtered.snapshot("ecg"); val disp = filtered.displaySnapshot("ecg")
        assertEquals(raw.size, disp.size)
        for (i in 0 until raw.size) {
            if (raw.sampleAt(i).quality != SampleQuality.VALID)
                assertTrue("Finite display value under a non-VALID raw slot",
                    disp.valueAt(i).isNaN())
        }
    }

    // ---------- history longer than 30 s ----------

    @Test fun historyBeyondThirtySecondsKeepsDisplayAndRawAligned() {
        // 32 s at rate 100: eviction runs while the replay proceeds.
        val a = runToEnd(filters = mapOf("ecg" to lp(10.0)), count = 3201)
        val rawA = a.snapshot("ecg"); val dispA = a.displaySnapshot("ecg")
        assertTrue(rawA.firstSequence > 0)
        assertEquals(rawA.firstSequence, dispA.firstSequence)
        assertEquals(rawA.size, dispA.size)
        // The filter is set only after eviction began.
        val c = ManualClock(); val e = SessionEngine(plan(count = 3201), c, 17).also { it.start() }
        advance(c, e, 31_000 * ms)
        assertTrue(e.snapshot("ecg").firstSequence > 0)
        e.setDisplayFilters(mapOf("ecg" to lp(10.0)))
        drainToEnd(c, e)
        val raw = e.snapshot("ecg"); val disp = e.displaySnapshot("ecg")
        assertEquals(raw.firstSequence, disp.firstSequence)
        assertEquals(raw.size, disp.size)
        assertSameTrace(rawA, raw)
    }

    // ---------- R2: the analysis refuses a filtered snapshot and is unchanged ----------

    @Test fun r2AnalysisRefusesFilteredAndMatchesWithoutFilters() {
        val ch = RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(360), 0, 3600))
        val filteredSnap = TraceSnapshot(ch, 0, DoubleArray(10), ByteArray(10), filtered = true)
        try { EcgWindowPreparer.prepare(filteredSnap, 0); fail("Filtered snapshot accepted") }
        catch (_: IllegalArgumentException) {}
        // Two engines with the same plan and seed, one with a display filter.
        fun windows(withFilter: Boolean): List<EcgWindow> {
            val clock = ManualClock()
            val e = SessionEngine(ReplayPlan(listOf(RegularChannel("ecg", SignalKind.ECG, "mV",
                RegularTimeline(SampleRate(360), 0, 360 * 17L)))), clock, 17)
            if (withFilter) e.setDisplayFilters(mapOf("ecg" to lp(10.0)))
            e.start()
            val m = EcgWindowMonitor(e, "ecg")
            val out = mutableListOf<EcgWindow>()
            fun poll() { for (ev in m.poll()) if (ev is Ready) out += ev.window }
            var guard = 0
            while (e.status().state == EngineState.RUNNING) {
                advance(clock, e, 100_000_000L)
                poll()
                check(++guard < 1_000_000) { "Did not finish" }
            }
            poll()
            return out
        }
        val plain = windows(false); val withFilter = windows(true)
        // A 17 s record has the windows starting at 0 s and 6 s.
        assertEquals(2, plain.size)
        assertEquals(plain.size, withFilter.size)
        for (i in plain.indices) {
            assertEquals("firstSequence of window $i", plain[i].firstSequence, withFilter[i].firstSequence)
            assertEquals("endSequence of window $i", plain[i].endSequence, withFilter[i].endSequence)
            assertEquals("metrics of window $i", plain[i].metrics, withFilter[i].metrics)
            val pv = plain[i].copyValues(); val fv = withFilter[i].copyValues()
            for (j in pv.indices)
                assertEquals("value $j of window $i", pv[j].toRawBits(), fv[j].toRawBits())
        }
    }

    // ---------- R4: the live session ----------

    private fun sessionView() = mapOf("ecg" to Viewport(ViewMode.SCROLL, 400, 100,
        2 * NS_PER_SECOND, -2.0, 2.0))

    @Test fun r4FilterWhileRunningAndPausedAndRefusals() {
        val c = Clock()
        val s = ReplaySession(ReplayPlan(listOf(RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(100), 0, 501)))), c)
        try {
            val a = s.attach(sessionView())
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            c.ms(700)
            waitFor { s.status().watermarkNs >= 200_000_000L }
            assertEquals(emptyMap<String, List<FilterStage>>(), s.displayFilters)
            val stages = lp(5.0)
            // While running: a new frame appears.
            assertEquals(Outcome.APPLIED, s.setDisplayFilters(mapOf("ecg" to stages)).await(3000))
            assertEquals(mapOf("ecg" to stages), s.displayFilters)
            waitFor {
                val l = s.acquire(a) ?: return@waitFor false
                l.use { assertEquals(1, it.channels()) }
                true
            }
            // While paused and attached: a new frame proves the change, the clock stays still.
            assertEquals(Outcome.APPLIED, s.submit(Control.PAUSE).await(3000))
            val paused = s.status()
            // An empty map removes the filter: a frame without a WARMUP span arrives.
            assertEquals(Outcome.APPLIED, s.setDisplayFilters(emptyMap()).await(3000))
            waitFor {
                val l = s.acquire(a) ?: return@waitFor false
                l.use {
                    assertEquals(paused.watermarkNs, it.meta(0).watermarkNs)
                    !(0 until it.spanCount(0)).any { k -> it.span(0, k).kind == SampleQuality.WARMUP }
                }
            }
            // The stages again: a new frame with a WARMUP span arrives.
            assertEquals(Outcome.APPLIED, s.setDisplayFilters(mapOf("ecg" to stages)).await(3000))
            waitFor {
                val l = s.acquire(a) ?: return@waitFor false
                l.use {
                    assertEquals(paused.watermarkNs, it.meta(0).watermarkNs)
                    (0 until it.spanCount(0)).any { k -> it.span(0, k).kind == SampleQuality.WARMUP }
                }
            }
            assertEquals(paused.frontierNs, s.status().frontierNs)
            // An unknown channel and 200 Hz at rate 100 throw and change nothing.
            try { s.setDisplayFilters(mapOf("nope" to stages)); fail("Unknown channel accepted") }
            catch (_: IllegalArgumentException) {}
            try { s.setDisplayFilters(mapOf("ecg" to listOf(FilterStage(Response.LOW_PASS, 200.0))))
                fail("200 Hz at rate 100 accepted") }
            catch (_: IllegalArgumentException) {}
            assertEquals(mapOf("ecg" to stages), s.displayFilters)
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
            // After shutdown the receipt is CLOSED.
            assertEquals(Outcome.CLOSED,
                s.setDisplayFilters(mapOf("ecg" to lp(5.0))).await(100))
        }
    }

    // ---------- R2 in a stopped session: the filter applies, then a WARMUP frame ----------

    @Test fun r2StoppedSessionAppliesTheFilterAndStartsWithAWarmupFrame() {
        val c = Clock()
        val s = ReplaySession(ReplayPlan(listOf(RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(100), 0, 501)))), c)
        try {
            val a = s.attach(sessionView())
            assertEquals(Outcome.APPLIED, s.submit(Control.STOP).await(3000))
            assertEquals(EngineState.STOPPED, s.status().state)
            // A 0.5 Hz high-pass while stopped: applied, state and error stay.
            val stages = listOf(FilterStage(Response.HIGH_PASS, 0.5))
            assertEquals(Outcome.APPLIED, s.setDisplayFilters(mapOf("ecg" to stages)).await(3000))
            assertEquals(EngineState.STOPPED, s.status().state)
            assertNull(s.status().error)
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            c.ms(700)
            // A frame with a WARMUP span arrives; the filter settles for
            // hundreds of samples at this rate, so the span is open.
            waitFor {
                val l = s.acquire(a) ?: return@waitFor false
                l.use {
                    (0 until it.spanCount(0)).any { k -> it.span(0, k).kind == SampleQuality.WARMUP }
                }
            }
        } finally {
            assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome)
        }
    }
}