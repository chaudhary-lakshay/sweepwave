package io.github.chaudharylakshay.sweepwave

import io.github.chaudharylakshay.sweepwave.signal.HighPass
import io.github.chaudharylakshay.sweepwave.signal.LowPass

/**
 * Respiration waveform bandpass processor — standard respiration bandpass design.
 *
 * Pipeline: HPF(0.1 Hz) → LPF(0.8 Hz)
 * Passband isolates respiratory frequency range (6–48 breaths/min).
 *
 * @param samplingRate sensor sampling rate in Hz (typically 26 Hz)
 */
class RespFilter(
    samplingRate: Double,
    hpfCutoff: Double = 0.1,
    lpfCutoff: Double = 0.8
) : SampleFilter {

    private val hpf = HighPass(samplingRate, hpfCutoff)
    private val lpf = LowPass(samplingRate, lpfCutoff)

    override fun process(data: Double): Double {
        if (data.isInfinite() || data.isNaN()) return data
        return lpf.process(hpf.process(data))
    }
}
