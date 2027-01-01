package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.*
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Unit tests for the experimental motion measures. Every expected value is
 * an engineering value from the reference computation, not a clinical one.
 */
class EcgMotionMetricsTest {

    /** Base signal: slow wander, 3.1 Hz component and 13 Gaussian beats. */
    private fun beats(t: Double, ectopic: Boolean): Double {
        var v = 0.3 * sin(2 * PI * 0.3 * t) + 0.05 * sin(2 * PI * 3.1 * t)
        for (k in 0..12) {
            val odd = ectopic && k % 3 == 2
            val a = if (odd) -0.8 else 1.0
            val w = if (odd) 0.03 else 0.012
            val c = 0.4 + 0.77 * k
            v += a * exp(-0.5 * ((t - c) / w) * ((t - c) / w))
        }
        return v
    }

    private fun reg(t: Double) = beats(t, ectopic = false)

    private fun alt(t: Double) = beats(t, ectopic = true)

    private fun wave(t: Double) =
        reg(t) + 0.5 * sin(2 * PI * 4.3 * t + 1.0) * exp(-0.5 * ((t - 6.0) / 1.0) * ((t - 6.0) / 1.0))

    private fun signal(f: (Double) -> Double) =
        DoubleArray(OUTPUT_SAMPLES) { i -> f(i / 500.0) }

    @Test fun regularBeats() {
        val r = EcgMotionMetrics.compute(signal(::reg))
        assertEquals(0.07851268283919384, r.inverseKurtosis, 1e-9)
        assertEquals(0.1500809740089477, r.templateMismatch, 1e-9)
    }

    @Test fun ectopicBeatsRaiseTheTemplateMismatch() {
        val r = EcgMotionMetrics.compute(signal(::alt))
        assertEquals(0.07711780589760749, r.inverseKurtosis, 1e-9)
        assertEquals(1.3801958289039846, r.templateMismatch, 1e-9)
    }

    @Test fun motionWaveRaisesTheInverseKurtosis() {
        val r = EcgMotionMetrics.compute(signal(::wave))
        assertEquals(0.15125229756189745, r.inverseKurtosis, 1e-9)
        assertEquals(0.6095948923264842, r.templateMismatch, 1e-9)
    }

    @Test fun allZerosGivesNineNine() {
        val r = EcgMotionMetrics.compute(DoubleArray(OUTPUT_SAMPLES))
        assertEquals(9.0, r.inverseKurtosis, 0.0)
        assertEquals(9.0, r.templateMismatch, 0.0)
    }

    @Test fun inputIsNeverModified() {
        val x = signal(::reg)
        val before = x.copyOf()
        EcgMotionMetrics.compute(x)
        assertArrayEquals(before, x, 0.0)
    }

    // ---------- Through the window gate ----------

    private fun snapshot500(f: (Double) -> Double): TraceSnapshot {
        val rate = SampleRate(500)
        val count = rate.ceilSamples(12 * NS_PER_SECOND)
        val ch = RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(rate, 0, count))
        val values = DoubleArray(count.toInt()) { i -> f(i / 500.0) }
        val quals = ByteArray(count.toInt()) { SampleQuality.VALID.ordinal.toByte() }
        return TraceSnapshot(ch, 0, values, quals)
    }

    @Test fun regularBeatsAreAcceptedThroughPrepare() {
        val r = EcgWindowPreparer.prepare(snapshot500(::reg), 0)
        assertTrue("Expected acceptance but got ${r as? RejectedEcgWindow}", r is EcgWindow)
    }

    @Test fun ectopicAndWaveSignalsAreRejectedWithMotion() {
        for ((name, f) in listOf("alt" to ::alt, "wave" to ::wave)) {
            val r = EcgWindowPreparer.prepare(snapshot500(f), 0)
            if (r !is RejectedEcgWindow) throw AssertionError("$name was accepted")
            assertEquals("$name reason", EcgRejection.MOTION, r.reason)
            assertNotNull("$name metrics", r.metrics)
        }
    }

    @Test fun noisyIsReportedBeforeMotion() {
        // REG plus 0.3 mV at 50 Hz: the older NOISY check runs first.
        val r = EcgWindowPreparer.prepare(
            snapshot500 { reg(it) + 0.3 * sin(2 * PI * 50.0 * it) }, 0)
        if (r !is RejectedEcgWindow) throw AssertionError("Expected rejection")
        assertEquals(EcgRejection.NOISY, r.reason)
    }
}