package dev.sweepwave.poc.signal

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.source.GeneratedSample

data class PeakChange(val input: GeneratedSample, val output: GeneratedSample) {
    val shiftNs: Long get() = output.timeNs - input.timeNs
    val valueChange: Double get() = output.value - input.value
}

/**
 * Compare sampled maxima in a known reference window, without estimating missing values.
 * Both lists must represent the same zero-based, regular recording. A partial window,
 * discontinuity or maximum on a boundary makes the comparison unavailable.
 */
fun comparePeak(
    input: List<GeneratedSample>,
    output: List<GeneratedSample>,
    window: IntRange
): PeakChange? {
    if (window.isEmpty() || window.first < 0 || window.last >= minOf(input.size, output.size)) return null
    var a = window.first
    var b = window.first
    for (i in window) {
        val x = input[i]
        val y = output[i]
        if (x.sequence != i.toLong() || x.sequence != y.sequence || x.timeNs != y.timeNs ||
            (i > window.first && x.timeNs <= input[i - 1].timeNs) ||
            x.quality != SampleQuality.VALID || y.quality != SampleQuality.VALID ||
            !x.value.isFinite() || !y.value.isFinite()) return null
        if (x.value > input[a].value) a = i
        if (y.value > output[b].value) b = i
    }
    if (a == window.first || b == window.first || a == window.last || b == window.last) return null
    if (window.any { (it != a && input[it].value == input[a].value) ||
            (it != b && output[it].value == output[b].value) }) return null
    return PeakChange(input[a], output[b])
}
