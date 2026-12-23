package dev.sweepwave.poc.signal

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import kotlin.math.sqrt

/** RMS values in input units. Each pair runs through independent state. */
data class FilterError(val count: Int, val total: Double, val distortion: Double, val residual: Double)

fun measureFilter(
    rate: SampleRate,
    stages: List<FilterStage>,
    reference: List<GeneratedSample>,
    noisy: List<GeneratedSample>
): FilterError? {
    require(reference.size == noisy.size)
    val baseline = DisplayFilter(rate, stages)
    val trial = DisplayFilter(rate, stages)
    var count = 0
    var total = 0.0
    var distortion = 0.0
    var residual = 0.0
    for (i in reference.indices) {
        val x = reference[i]
        val y = noisy[i]
        require(x.sequence == y.sequence && x.timeNs == y.timeNs && x.quality == y.quality)
        val a = baseline.process(x)
        val b = trial.process(y)
        if (x.quality != SampleQuality.VALID) continue
        if (a.quality != SampleQuality.VALID || b.quality != SampleQuality.VALID) return null
        val error = b.value - x.value
        val change = a.value - x.value
        val remaining = b.value - a.value
        total += error * error
        distortion += change * change
        residual += remaining * remaining
        count++
    }
    if (count == 0 || !total.isFinite() || !distortion.isFinite() || !residual.isFinite()) return null
    return FilterError(count, sqrt(total/count), sqrt(distortion/count), sqrt(residual/count))
}
