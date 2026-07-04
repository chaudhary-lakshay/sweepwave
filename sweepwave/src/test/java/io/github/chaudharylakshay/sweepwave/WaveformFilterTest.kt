package io.github.chaudharylakshay.sweepwave

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Headless verification of the waveform signal processors at the rates used on device.
 *
 * Directly tests the bug-3 hypothesis "is the filter flattening PPG?":
 *  - PlethFilter(28 Hz) must preserve a pulsatile AC component (≈1.2 Hz) and
 *    reject the large DC offset — i.e. NOT output a flat line.
 *  - RespFilter(26 Hz) must preserve a respiration-band component (≈0.3 Hz).
 *
 * If PPG is still flat on device after this passes, the cause is amplitude/scale or the
 * detach-blank — not the filter.
 */
class WaveformFilterTest {

    private fun peakToPeak(xs: DoubleArray): Double = (xs.maxOrNull() ?: 0.0) - (xs.minOrNull() ?: 0.0)
    private fun mean(xs: DoubleArray): Double = if (xs.isEmpty()) 0.0 else xs.sum() / xs.size

    @Test
    fun plethProcessorPreservesPulseAndRemovesDc() {
        val rate = 28.0
        val proc = PlethFilter(rate)
        val dc = 5.0e8            // large DC offset, like raw IR (×78125)
        val acAmp = 1.0e6         // pulsatile component amplitude
        val pulseHz = 1.2         // ~72 bpm
        val n = (rate * 12).toInt() // 12 s to let the 0.5 Hz HPF settle

        val out = DoubleArray(n)
        for (i in 0 until n) {
            val t = i / rate
            val sample = dc + acAmp * sin(2.0 * PI * pulseHz * t)
            out[i] = proc.process(sample)
        }
        // Measure the settled tail (last 4 s).
        val tail = out.copyOfRange(n - (rate * 4).toInt(), n)

        // DC must be rejected: settled mean ≈ 0 relative to the original DC.
        assertTrue(abs(mean(tail)) < dc * 0.01, "DC not rejected: mean=${mean(tail)}")
        // AC must survive: settled peak-to-peak is a meaningful fraction of input AC (2*acAmp).
        val pp = peakToPeak(tail)
        assertTrue(pp > acAmp * 0.5, "Pulse flattened: peak-to-peak=$pp (input AC pp=${2 * acAmp})")
    }

    @Test
    fun respProcessorPreservesRespirationBand() {
        val rate = 26.0
        val proc = RespFilter(rate)
        val dc = 1.0e6
        val acAmp = 1.0e4
        val respHz = 0.3 // ~18 breaths/min, inside 0.1–0.8 Hz passband
        val n = (rate * 30).toInt() // 30 s — low cutoffs settle slowly

        val out = DoubleArray(n)
        for (i in 0 until n) {
            val t = i / rate
            out[i] = proc.process(dc + acAmp * sin(2.0 * PI * respHz * t))
        }
        val tail = out.copyOfRange(n - (rate * 8).toInt(), n)

        assertTrue(abs(mean(tail)) < dc * 0.01, "DC not rejected: mean=${mean(tail)}")
        assertTrue(peakToPeak(tail) > acAmp * 0.3, "Respiration flattened: pp=${peakToPeak(tail)}")
    }

    @Test
    fun respProcessorRejectsOutOfBandPulse() {
        // A 1.2 Hz pulse (above the 0.8 Hz resp cutoff) should be strongly attenuated,
        // confirming the band actually filters rather than passing everything through.
        val rate = 26.0
        val proc = RespFilter(rate)
        val acAmp = 1.0e4
        val n = (rate * 30).toInt()
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val t = i / rate
            out[i] = proc.process(acAmp * sin(2.0 * PI * 1.2 * t))
        }
        val tail = out.copyOfRange(n - (rate * 8).toInt(), n)
        // Unattenuated peak-to-peak would be 2*acAmp; a real band-pass must cut it well below.
        assertTrue(peakToPeak(tail) < 2 * acAmp * 0.6, "Out-of-band not attenuated: pp=${peakToPeak(tail)}")
    }
}
