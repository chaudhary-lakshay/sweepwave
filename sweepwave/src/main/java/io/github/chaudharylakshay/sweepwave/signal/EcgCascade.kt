package io.github.chaudharylakshay.sweepwave.signal

import java.util.Arrays

/**
 * Multi-stage ECG filter chain — standard pleth bandpass design. EcgCascade.java.
 *
 * Pipeline per sample:
 *   raw → LPF → Notch50 → Notch60 → HannHPF → delay-subtract → output
 *
 * The delay buffer compensates Hann HPF group delay (340 samples).
 * Returns 0.0 for the first `delaySamples` calls while the filter initialises.
 * NOT thread-safe — call only from a single thread.
 */
internal class EcgCascade(
    lpfCoeffs: FilterDesign = EcgCoefficients.LPF_M,
    hannHpfCoeffs: FilterDesign = EcgCoefficients.HANN_HPF,
    notch50Coeffs: FilterDesign = EcgCoefficients.NOTCH_50,
    notch60Coeffs: FilterDesign = EcgCoefficients.NOTCH_60,
) {
    private var lfilterLp = IirFilter(lpfCoeffs.b, lpfCoeffs.a)
    private var notch50 = IirFilter(notch50Coeffs.b, notch50Coeffs.a)
    private var notch60 = IirFilter(notch60Coeffs.b, notch60Coeffs.a)
    private var lfilterHp = IirFilter(hannHpfCoeffs.b, hannHpfCoeffs.a)

    // Delay buffer: holds LPF+notch output to compensate Hann HPF group delay
    private val buffer = DoubleArray(hannHpfCoeffs.delaySamples) { 0.0 }

    // Startup blackout: sum of all filter group delays
    private val delaySamples: Int =
        lpfCoeffs.delaySamples * 2 +
        (notch50Coeffs.a.size - 1) +
        (notch60Coeffs.a.size - 1) +
        hannHpfCoeffs.delaySamples * 2

    private var sampleCounter = 0

    fun process(ecgSample: Double): Double {
        // Stage 1-3: LPF → Notch50 → Notch60
        val d = notch60.step(notch50.step(lfilterLp.step(ecgSample)))

        // Stage 4: Hann HPF (baseline estimator)
        val hp = lfilterHp.step(d)

        // Stage 5: delay compensation — grab oldest sample from ring buffer
        val oldest = buffer[0]
        buffer.copyInto(buffer, destinationOffset = 0, startIndex = 1, endIndex = buffer.size)
        buffer[buffer.size - 1] = d

        // Bandpass = delayed(LPF+notch) − HPF(LPF+notch)
        val output = oldest - hp

        return if (sampleCounter++ < delaySamples) 0.0 else output
    }

    fun reset() {
        lfilterLp = IirFilter(EcgCoefficients.LPF_M.b, EcgCoefficients.LPF_M.a)
        notch50 = IirFilter(EcgCoefficients.NOTCH_50.b, EcgCoefficients.NOTCH_50.a)
        notch60 = IirFilter(EcgCoefficients.NOTCH_60.b, EcgCoefficients.NOTCH_60.a)
        lfilterHp = IirFilter(EcgCoefficients.HANN_HPF.b, EcgCoefficients.HANN_HPF.a)
        Arrays.fill(buffer, 0.0)
        sampleCounter = 0
    }
}
