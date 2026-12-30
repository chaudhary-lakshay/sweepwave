package dev.sweepwave.poc.signal

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.source.GeneratedSample

/**
 * Opt-in synthetic amplitude challenge for the Filters screen only.
 * Multiplies VALID finite sample values by [CHALLENGE_FACTOR] so the existing
 * calibrated-view clipping disclosure can be exercised on a synthetic signal.
 * Pure Kotlin, no Android. Synthetic demonstration only; no physical or
 * clinical claim.
 */
const val CHALLENGE_FACTOR = 2.0

/**
 * Returns a new list where every VALID sample with a finite value has its
 * value multiplied by [CHALLENGE_FACTOR]. Every other sample (MISSING, NaN,
 * non-finite or any other quality) is returned unchanged. Sequence, time and
 * quality never change; nothing is interpolated or clamped and the input list
 * is not modified.
 */
fun amplitudeChallenge(samples: List<GeneratedSample>): List<GeneratedSample> =
    samples.map { sample ->
        if (sample.quality == SampleQuality.VALID && sample.value.isFinite())
            sample.copy(value = sample.value * CHALLENGE_FACTOR)
        else
            sample
    }

/**
 * One-time-per-sample counts of where each sample lands, relative to the
 * first sample's time. Every sample is counted exactly once, in this order:
 * past the shown window (whatever its quality), else non-VALID or non-finite,
 * else outside +/- [limitMv], else in band. A value exactly on the limit and
 * a time exactly on the window edge count as in band / in window.
 */
data class VoltageVisibility(val inBand: Int, val outOfBand: Int, val offWindow: Int, val missing: Int)

/**
 * Counts how samples relate to the visible time window and voltage band.
 * Requires a finite [shownSeconds] >= 0 and a finite [limitMv] > 0. An empty
 * list gives all zeros.
 */
fun voltageVisibility(samples: List<GeneratedSample>, shownSeconds: Double, limitMv: Double): VoltageVisibility {
    require(shownSeconds.isFinite() && shownSeconds >= 0.0) { "shownSeconds must be finite and >= 0" }
    require(limitMv.isFinite() && limitMv > 0.0) { "limitMv must be finite and > 0" }
    if (samples.isEmpty()) return VoltageVisibility(0, 0, 0, 0)
    val t0 = samples.first().timeNs
    var inBand = 0
    var outOfBand = 0
    var offWindow = 0
    var missing = 0
    for (sample in samples) {
        if ((sample.timeNs - t0).toDouble() > shownSeconds * 1e9) offWindow++
        else if (sample.quality != SampleQuality.VALID || !sample.value.isFinite()) missing++
        else if (sample.value > limitMv || sample.value < -limitMv) outOfBand++
        else inBand++
    }
    return VoltageVisibility(inBand, outOfBand, offWindow, missing)
}
