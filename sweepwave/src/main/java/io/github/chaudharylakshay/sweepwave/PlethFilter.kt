package io.github.chaudharylakshay.sweepwave

import io.github.chaudharylakshay.sweepwave.signal.HighPass
import io.github.chaudharylakshay.sweepwave.signal.LowPass

/**
 * PPG (plethysmograph) bandpass processor — standard pleth bandpass design.
 *
 * Pipeline: HPF(0.15 Hz) → LPF(5.0 Hz) → sign invert (× -1)
 *
 * Band choice is for MORPHOLOGY fidelity, not HR extraction. The old 0.5 Hz HPF is the standard
 * heart-rate-extraction cutoff — it strips the low-frequency content that IS the pleth's rounded
 * diastolic envelope, leaving only the sharp systolic transient on a flat baseline (the "R-peak"
 * look), and a too-high HPF also rings. Waveform-fidelity references use ~0.1-15 Hz (keeps the
 * rounded shape + dicrotic notch). So HPF 0.5 → 0.15 Hz restores the rounded envelope; LPF back to
 * 5.0 Hz keeps the notch detail (the earlier 6→4→2.5 LPF sweep did nothing because the pointiness
 * is a LOW-frequency loss from the HPF, not high-frequency content). Residual baseline wander below
 * 0.15 Hz is removed here; slower drift is re-centred by the normalizer's 2 s auto-gain. draw ==
 * send, so this fixes the uploaded SNS morphology too. TUNING KNOBS — raise HPF toward 0.3 Hz if
 * baseline sway is too strong; lower LPF toward 4 Hz for a softer notch.
 *
 * @param samplingRate sensor sampling rate in Hz (reference PPG sampling rate = 64)
 */
class PlethFilter(
    samplingRate: Double,
    hpfCutoff: Double = 0.15,
    lpfCutoff: Double = 5.0
) : SampleFilter {

    private val hpf = HighPass(samplingRate, hpfCutoff)
    private val lpf = LowPass(samplingRate, lpfCutoff)

    override fun process(data: Double): Double {
        if (data.isInfinite() || data.isNaN()) return data
        return lpf.process(hpf.process(data)) * (-1.0)
    }
}
