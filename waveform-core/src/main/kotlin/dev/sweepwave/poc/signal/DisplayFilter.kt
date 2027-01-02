package dev.sweepwave.poc.signal

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import kotlin.math.*

enum class Response { LOW_PASS, HIGH_PASS, NOTCH }

data class FilterStage(val response: Response, val hz: Double, val notchQ: Double = 30.0)

/** The one frequency rule: finite hz strictly between 0 and the Nyquist rate fs/2. */
fun isValidFrequency(rate: SampleRate, hz: Double): Boolean {
    val fs = rate.numerator.toDouble() / rate.denominator
    return hz.isFinite() && hz > 0.0 && hz < fs / 2.0
}

/**
 * Single-channel, ordered, regular-rate processing. Feed each committed slot exactly once.
 * A missing slot stays missing. Restart a new epoch with reset(). No interpolation.
 * With markWarmup, the first [settlingSamples] computed outputs after every start are
 * returned as WARMUP; values never change. N is a fixed rule from the coefficients alone
 * (docs/sample-states.md rule 12), not tuned to a signal.
 */
class DisplayFilter(rate: SampleRate, stages: List<FilterStage>, private val markWarmup: Boolean = false) {
    init {
        // The single frequency check for every stage; the UI decides usability with isValidFrequency.
        require(stages.all { isValidFrequency(rate, it.hz) }) { "Frequency must be below Nyquist" }
    }
    private val sections = stages.map { Biquad(rate.numerator.toDouble()/rate.denominator, it) }
    private var previous: Long? = null
    // Rule 12: N = ceil(ln 0.01 / ln r), r the largest pole radius over all stages, 0 without stages.
    val settlingSamples: Int = if (sections.isEmpty()) 0 else {
        val r = sections.maxOf { section ->
            val disc = section.a1 * section.a1 - 4 * section.a2
            if (disc < 0) sqrt(section.a2) else (abs(section.a1) + sqrt(disc)) / 2
        }
        ceil(ln(0.01) / ln(r)).toInt()
    }
    private var computedSinceStart = 0

    fun reset() {
        previous = null
        sections.forEach { it.primed = false }
        computedSinceStart = 0
    }

    fun process(raw: GeneratedSample): GeneratedSample {
        val last = previous
        if (last != null && raw.sequence != last + 1) reset()
        if (raw.quality != SampleQuality.VALID || !raw.value.isFinite()) {
            reset()
            return if (raw.quality == SampleQuality.VALID) raw.copy(quality=SampleQuality.INVALID) else raw
        }
        previous = raw.sequence
        if (sections.isEmpty()) return raw
        var x = raw.value
        for (section in sections) {
            x = section.next(x)
            if (!x.isFinite()) {
                reset()
                return raw.copy(value=Double.NaN, quality=SampleQuality.INVALID)
            }
        }
        computedSinceStart++
        return if (markWarmup && computedSinceStart <= settlingSamples) {
            raw.copy(value=x, quality=SampleQuality.WARMUP)
        } else {
            raw.copy(value=x)
        }
    }

    // Normalized two-pole Butterworth cutoffs or a fixed-Q notch.
    private class Biquad(fs: Double, spec: FilterStage) {
        val high = spec.response == Response.HIGH_PASS
        private val b0: Double
        private val b1: Double
        private val b2: Double
        val a1: Double
        val a2: Double
        var primed = false
        private var x1=0.0
        private var x2=0.0
        private var y1=0.0
        private var y2=0.0

        init {
            // Frequency validity is checked once in DisplayFilter via isValidFrequency.
            val notch = spec.response == Response.NOTCH
            val q = if (notch) spec.notchQ else 1.0/sqrt(2.0)
            require(q.isFinite() && q>0)
            val w = 2*PI*spec.hz/fs
            val c = cos(w)
            val alpha = sin(w)/(2*q)
            val scale = 1/(1+alpha)
            a1 = -2*c*scale
            a2 = (1-alpha)*scale
            require(abs(a2)<1 && 1+a2>abs(a1)) { "Unstable coefficients" }
            b0 = when {
                notch -> scale
                high -> (1+c)*scale/2
                else -> (1-c)*scale/2
            }
            b1 = when {
                notch -> a1
                high -> -2*b0
                else -> 2*b0
            }
            b2 = b0
        }

        fun next(x: Double): Double {
            if (!primed) {
                // Assume the first input was constant before this segment.
                x1=x; x2=x
                y1=if(high) 0.0 else x
                y2=y1
                primed=true
                return y1
            }
            val y=b0*x+b1*x1+b2*x2-a1*y1-a2*y2
            x2=x1; x1=x; y2=y1; y1=y
            return y
        }
    }
}