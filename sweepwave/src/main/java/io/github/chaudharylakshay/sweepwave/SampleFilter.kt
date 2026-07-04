package io.github.chaudharylakshay.sweepwave

interface SampleFilter {
    fun process(data: Double): Double

    companion object {
        val None: SampleFilter = object : SampleFilter {
            override fun process(data: Double) = data
        }
    }
}
