package io.github.chaudharylakshay.sweepwave

import io.github.chaudharylakshay.sweepwave.signal.EcgCascade

class EcgFilter : SampleFilter {

    private val jimFilter = EcgCascade()
    override fun process(data: Double): Double {
        if (data.isInfinite() || data.isNaN()) return data
        return jimFilter.process(data)
    }

    fun reset() = jimFilter.reset()
}
