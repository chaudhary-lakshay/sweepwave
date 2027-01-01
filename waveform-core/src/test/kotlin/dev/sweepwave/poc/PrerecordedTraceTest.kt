package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.analysis.RejectedEcgWindow
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrerecordedTraceTest {
    private val r360 = SampleRate(360)
    private val r500 = SampleRate(500)

    @Test
    fun timesAt360And500() {
        val s = PrerecordedTrace.ecg("a", DoubleArray(100) { 0.1 }, r360)
        val t = s.channel.timeline
        // Hand-written: 1e9/360 = 2_777_777 (remainder 280), 9*1e9/360 = 25_000_000.
        assertEquals(0L, t.timeAt(0))
        assertEquals(2_777_777L, t.timeAt(1))
        assertEquals(25_000_000L, t.timeAt(9))
        assertEquals(SignalKind.ECG, s.channel.kind)
        assertEquals("mV", s.channel.unit)
        assertEquals(0L, s.firstSequence)
        val b = PrerecordedTrace.ecg("b", DoubleArray(100) { 0.1 }, r500)
        assertEquals(2_000_000L, b.channel.timeline.timeAt(1))
        assertEquals(500L, b.channel.timeline.rate.numerator)
    }

    @Test
    fun timesWithNonZeroStart() {
        val s = PrerecordedTrace.ecg("a", DoubleArray(100) { 0.1 }, r360, 1_234_567)
        val t = s.channel.timeline
        assertEquals(1_234_567L, t.timeAt(0))
        assertEquals(1_234_567 + 2_777_777, t.timeAt(1))
        assertEquals(1_234_567 + 25_000_000, t.timeAt(9))
    }

    @Test
    fun nanBecomesMissingNeighboursValid() {
        val v = DoubleArray(10) { 0.25 }
        v[4] = Double.NaN
        val s = PrerecordedTrace.ecg("a", v, r360)
        assertEquals(SampleQuality.MISSING, s.sampleAt(4).quality)
        assertEquals(SampleQuality.VALID, s.sampleAt(3).quality)
        assertEquals(SampleQuality.VALID, s.sampleAt(5).quality)
    }

    @Test
    fun inputArrayIsCopied() {
        val v = DoubleArray(10) { 0.25 }
        val s = PrerecordedTrace.ecg("a", v, r360)
        v[7] = 9.5
        assertEquals(0.25, s.sampleAt(7).value, 0.0)
    }

    @Test
    fun infinityAndEmptyRefused() {
        val inf = DoubleArray(4) { 0.1 }
        inf[2] = Double.POSITIVE_INFINITY
        assertThrows(IllegalArgumentException::class.java) { PrerecordedTrace.ecg("a", inf, r360) }
        assertThrows(IllegalArgumentException::class.java) { PrerecordedTrace.ecg("a", DoubleArray(0), r360) }
    }

    @Test
    fun preparerRejectsMissingAndOutside() {
        val v = DoubleArray(5000) { 0.25 }
        v[100] = Double.NaN
        val s = PrerecordedTrace.ecg("a", v, r360)
        val missing = EcgWindowPreparer.prepare(s, 0)
        assertEquals(EcgRejection.MISSING_SAMPLE, (missing as RejectedEcgWindow).reason)
        val outside = EcgWindowPreparer.prepare(s, 13_000_000_000)
        assertEquals(EcgRejection.OUTSIDE_RECORD, (outside as RejectedEcgWindow).reason)
    }
}