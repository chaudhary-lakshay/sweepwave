package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.store.*
import dev.sweepwave.poc.time.*
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SampleStateTest {
    private val sec = NS_PER_SECOND
    private val ms = 1_000_000L
    private fun channel(rate: Long = 100, n: Long = 121, offset: Long = 0) =
        RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(rate), offset, n))
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) {}
    }

    @Test fun r3SaturatedAndWarmupCountsArePartsOfInvalid() {
        // rate 100 -> chunk size 11 samples; faults target three different chunks.
        val p = ReplayPlan(listOf(channel()))
        val f = listOf(
            Fault("ecg", 0, FaultKind.INVALID, sampleOffset = 1, sampleCount = 3),
            Fault("ecg", 1, FaultKind.SATURATED, sampleOffset = 0, sampleCount = 2),
            Fault("ecg", 2, FaultKind.WARMUP, sampleCount = 4))
        val c = ManualClock()
        val e = SessionEngine(p, c, 17, f).also { it.start() }
        var guard = 0
        while (e.status().state == EngineState.RUNNING) {
            c.advance(20 * ms)
            var inner = 0
            while (e.tick(256)) check(++inner < 100_000)
            check(++guard < 100_000)
        }
        assertEquals(EngineState.ENDED, e.status().state)
        val n = e.status().channels.single().counts
        assertEquals(9L, n.invalid)
        assertEquals(2L, n.saturated)
        assertEquals(4L, n.warmup)
        assertEquals(112L, n.valid)
        assertEquals(0L, n.missing)
        // The accounting equation is unchanged; saturated and warmup are parts of invalid.
        assertEquals(n.attempted, n.accounted)
        assertEquals(n.valid + n.invalid + n.missing, n.committed)
        assertTrue(n.saturated + n.warmup <= n.invalid)
    }

    @Test fun multiSampleFaultsChangeEveryTargetedOffset() {
        val p = ReplayPlan(listOf(channel()))
        val events = mutableListOf<SourceEvent>()
        val s = EventOracle(p, listOf(Fault("ecg", 0, FaultKind.INVALID, sampleOffset = 1, sampleCount = 3)))
        while (true) events.add(s.takeDue(s.plan.endCutoffNs) ?: break)
        val gen = SyntheticSignal(17)
        val first = events.first { it.mutation == FaultKind.INVALID }
        assertEquals(SampleQuality.VALID, first.sampleAt(0, gen).quality)
        for (o in 1..3) assertEquals(SampleQuality.INVALID, first.sampleAt(o, gen).quality)
        assertEquals(SampleQuality.VALID, first.sampleAt(4, gen).quality)
        // Raw values are kept as received, including NaN, with the slot's quality.
        val store = TraceStore(channel(rate = 1, n = 4), 8)
        store.append(GeneratedSample(0, 0, 0.5, SampleQuality.VALID))
        store.append(GeneratedSample(1, sec, Double.NaN, SampleQuality.INVALID))
        store.append(GeneratedSample(2, 2 * sec, 3.5, SampleQuality.SATURATED))
        store.append(GeneratedSample(3, 3 * sec, Double.NaN, SampleQuality.MISSING))
        val snap = store.snapshot()
        assertTrue(snap.valueAt(1).isNaN())
        assertTrue(snap.valueAt(3).isNaN())
        assertEquals(SampleQuality.INVALID, snap.sampleAt(1).quality)
        assertEquals(3.5, snap.valueAt(2), 0.0)
    }

    @Test fun invalidFaultAndSpanValuesAndFaultBounds() {
        rejects { Fault("ecg", 0, FaultKind.INVALID, sampleCount = 0) }
        rejects { Fault("ecg", 0, FaultKind.INVALID, sampleCount = 257) }
        rejects { Fault("ecg", 0, FaultKind.DROP, sampleCount = 2) }
        rejects { Fault("ecg", 0, FaultKind.DELAY, sampleCount = 2) }
        rejects { Fault("ecg", 0, FaultKind.DUPLICATE, sampleCount = 2) }
        val p = ReplayPlan(listOf(channel()))
        // Chunk size at rate 100 is 11; offset 9 + 3 samples leaves the chunk.
        rejects { EventOracle(p, listOf(Fault("ecg", 0, FaultKind.INVALID, sampleOffset = 9, sampleCount = 3))) }
        EventOracle(p, listOf(Fault("ecg", 0, FaultKind.INVALID, sampleOffset = 8, sampleCount = 3)))
    }

    @Test fun nullArtifactsIsBitExactAndDriftToneAreExact() {
        val c = channel(rate = 360, n = 400)
        val plain = SyntheticSignal(17)
        val nullArtifacts = SyntheticSignal(17, null)
        for (i in 0 until 400) {
            assertEquals(plain.sample(c, i.toLong()).value.toRawBits(), nullArtifacts.sample(c, i.toLong()).value.toRawBits())
            assertEquals(plain.sample(c, i.toLong()), nullArtifacts.sample(c, i.toLong()))
        }
        // rate 1000: slot 250 is t = 0.25 s, slot 125 is t = 0.125 s.
        val t = channel(rate = 1000, n = 300)
        val gen = SyntheticSignal(17)
        val a = SyntheticArtifacts(driftHz = 1.0, driftAmplitude = 0.5, toneHz = 2.0, toneAmplitude = 0.25)
        val g = SyntheticSignal(17, a)
        // sin(pi/2) = 1; the tone term is sin(pi) ~ 3e-17 and negligible here.
        assertEquals(gen.sample(t, 250).value + 0.5, g.sample(t, 250).value, 1e-14)
        // At 0.125 s: drift 0.5*sin(pi/4), tone 0.25*sin(pi/2) = 0.25.
        assertEquals(gen.sample(t, 125).value + 0.5 * sin(PI / 4) + 0.25, g.sample(t, 125).value, 1e-12)
        // The tone is left out for a channel where toneHz is not below half its rate.
        val slow = channel(rate = 50, n = 100)
        val plainSlow = SyntheticSignal(17)
        val noTone = SyntheticSignal(17, SyntheticArtifacts(0.5, 0.0, 100.0, 1.0))
        val withTone = SyntheticSignal(17, SyntheticArtifacts(0.5, 0.0, 20.0, 1.0))
        for (i in 0 until 100) {
            // 100 Hz tone at a 50 Hz rate: only the zero drift term is added.
            assertEquals(plainSlow.sample(slow, i.toLong()).value.toRawBits(), noTone.sample(slow, i.toLong()).value.toRawBits())
        }
        // At a 1000 Hz rate the same 100 Hz tone is below Nyquist and must change values.
        val fast = channel(rate = 1000, n = 100)
        assertNotEquals(plainSlow.sample(fast, 1).value, withTone.sample(fast, 1).value)
    }

    private class Clock : MonotonicClock {
        val t = AtomicLong()
        override fun nowNs() = t.get()
        fun ms(n: Long) { t.addAndGet(n * 1_000_000) }
    }
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 3 * sec
        while (!condition()) { if (System.nanoTime() > end) fail("Condition timed out"); Thread.sleep(2) }
    }

    @Test fun drawLeaseReturnsSpansForDroppedChunkAndRefusesAfterClose() {
        val c = Clock()
        // rate 100 -> chunk 5 is sequences 55..65, times 550..660 ms.
        val p = ReplayPlan(listOf(RegularChannel("ecg", SignalKind.ECG, "mV",
            RegularTimeline(SampleRate(100), 0, 501))))
        val s = ReplaySession(p, c, faults = listOf(Fault("ecg", 5, FaultKind.DROP)))
        try {
            val a = s.attach(mapOf("ecg" to Viewport(ViewMode.SCROLL, 400, 100, 2 * sec, -2.0, 2.0)))
            assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
            c.ms(1300)
            waitFor { s.status().watermarkNs >= 700_000_000L }
            var lease: DrawLease? = null
            waitFor { lease = s.acquire(a); lease != null }
            val drawn = lease!!
            drawn.use {
                assertTrue(it.spanCount(0) >= 1)
                for (i in 0 until it.spanCount(0)) {
                    val sp = it.span(0, i)
                    assertEquals(SampleQuality.MISSING, sp.kind)
                    assertTrue(sp.x0 >= 0f && sp.x1 <= 400f && sp.x1 > sp.x0)
                }
            }
            try { drawn.spanCount(0); fail("Released frame readable") } catch (_: IllegalStateException) {}
            try { drawn.span(0, 0); fail("Released frame readable") } catch (_: IllegalStateException) {}
        } finally { assertEquals(CloseOutcome.CLOSED, s.requestShutdown().await(6000).outcome) }
    }
}