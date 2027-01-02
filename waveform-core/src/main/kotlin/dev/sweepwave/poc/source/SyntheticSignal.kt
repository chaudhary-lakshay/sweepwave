package dev.sweepwave.poc.source

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.time.NS_PER_SECOND
import kotlin.math.*

/** Synthetic mathematical examples only; not a physiological or diagnostic model. */
data class GeneratedSample(val sequence: Long, val timeNs: Long, val value: Double, val quality: SampleQuality)

/**
 * Raw sample source. Called on the session's own thread, one slot at a time.
 * It must return the asked sequence with its exact timeline time; a MISSING
 * quality result means there is no sample for that slot.
 */
fun interface SampleSource {
    fun sample(channel: RegularChannel, sequence: Long): GeneratedSample
}

/** Optional slow drift and mains interference; synthetic only. */
data class SyntheticArtifacts(
    val driftHz: Double,
    val driftAmplitude: Double,
    val toneHz: Double,
    val toneAmplitude: Double
) {
    init {
        require(driftHz.isFinite() && driftAmplitude.isFinite() && toneHz.isFinite() && toneAmplitude.isFinite())
        require(driftHz > 0 && toneHz > 0)
    }
}

class SyntheticSignal(private val seed: Long, private val artifacts: SyntheticArtifacts? = null) : SampleSource {
    override fun sample(channel: RegularChannel, sequence: Long): GeneratedSample {
        require(sequence in 0 until channel.timeline.sampleCount)
        val t = channel.timeline.timeAt(sequence)
        // Use shared source time, not per-channel arrival or first sample time.
        val cardiac = phase(t, 800_000_000L)
        val respiratory = phase(t, 4 * NS_PER_SECOND)
        val noise = noise(channel.id, sequence)
        var value = when (channel.kind) {
            SignalKind.ECG ->
                0.13 * bump(cardiac, 0.15, 0.035) -
                0.18 * bump(cardiac, 0.29, 0.012) +
                1.05 * bump(cardiac, 0.32, 0.009) -
                0.25 * bump(cardiac, 0.35, 0.015) +
                0.30 * bump(cardiac, 0.59, 0.07) + 0.012 * sin(2 * PI * respiratory) + 0.003 * noise
            SignalKind.PLETH -> {
                val p = (cardiac + 0.48) % 1.0
                val pulse = (1 - exp(-p / 0.035)) * exp(-p / 0.26)
                0.18 + pulse + 0.09 * bump(p, 0.38, 0.045) + 0.015 * sin(2 * PI * respiratory) + 0.002 * noise
            }
            SignalKind.IMPEDANCE_RESP -> 0.65 * sin(2 * PI * respiratory) + 0.09 * sin(4 * PI * respiratory) + 0.002 * noise
        }
        artifacts?.let {
            // Slot time in seconds; the tone needs headroom below the Nyquist rate.
            val seconds = t.toDouble() / NS_PER_SECOND
            value += it.driftAmplitude * sin(2 * PI * it.driftHz * seconds)
            val nyquist = channel.timeline.rate.numerator.toDouble() / (2 * channel.timeline.rate.denominator)
            if (it.toneHz < nyquist)
                value += it.toneAmplitude * sin(2 * PI * it.toneHz * seconds)
        }
        check(value.isFinite())
        return GeneratedSample(sequence, t, value, SampleQuality.VALID)
    }

    private fun phase(timeNs: Long, periodNs: Long) = Math.floorMod(timeNs, periodNs).toDouble() / periodNs
    private fun bump(phase: Double, center: Double, width: Double): Double {
        val distance = abs(phase - center).let { min(it, 1.0 - it) }
        return exp(-0.5 * (distance / width).pow(2))
    }
    // Fixed integer mixing: intentional modulo-2^64 arithmetic, no mutable RNG.
    private fun noise(id: String, index: Long): Double {
        var x = seed xor index
        for (c in id) x = (x xor c.code.toLong()) * 1099511628211L
        x = (x xor (x ushr 30)) * -4658895280553007687L
        x = (x xor (x ushr 27)) * -7723592293110705685L
        x = x xor (x ushr 31)
        return ((x ushr 11).toDouble() / 9007199254740992.0) * 2 - 1
    }
}
