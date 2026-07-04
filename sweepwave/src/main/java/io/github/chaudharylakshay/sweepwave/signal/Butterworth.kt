package io.github.chaudharylakshay.sweepwave.signal

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

/**
 * Second-order Butterworth biquad filters — standard pleth bandpass design.
 * HighPass.java and LowPass.java.
 *
 * Uses bilinear transform to compute filter coefficients from
 * sampling rate and half-power (-3 dB) frequency.
 */

internal class HighPass(samplingRate: Double, halfPowerFrequency: Double) {
    private val a = DoubleArray(3)
    private val b = DoubleArray(3)
    private val x = DoubleArray(3)
    private val y = DoubleArray(3)

    init {
        val t = tan(PI * halfPowerFrequency / samplingRate)
        val t2 = t * t
        val sinTerm = 2.0 * t * sin(PI / 4.0)
        val denom = t2 + sinTerm + 1.0
        val k = 1.0 / denom
        b[0] = k
        b[1] = -2.0 * k
        a[1] = -(2.0 * (1.0 - t2) / denom)
        a[2] = -(-(t2 - sinTerm + 1.0) / denom)
    }

    fun process(x0: Double): Double {
        x[2] = x[1]; x[1] = x[0]; x[0] = x0
        val py1 = y[0]; val py2 = y[1]
        y[2] = py2; y[1] = py1
        val out = b[0] * (x0 + x[2]) + b[1] * x[1] - a[1] * py1 - a[2] * py2
        y[0] = out
        return out
    }
}

internal class LowPass(samplingRate: Double, halfPowerFrequency: Double) {
    private val a = DoubleArray(3)
    private val b = DoubleArray(3)
    private val x = DoubleArray(3)
    private val y = DoubleArray(3)

    init {
        val t = tan(PI * halfPowerFrequency / samplingRate)
        val t2 = t * t
        val sinTerm = 2.0 * t * sin(PI / 4.0)
        val denom = t2 + sinTerm + 1.0
        val k = t2 / denom
        b[0] = k
        b[1] = 2.0 * k
        a[1] = -(2.0 * (1.0 - t2) / denom)
        a[2] = -(-(t2 - sinTerm + 1.0) / denom)
    }

    fun process(x0: Double): Double {
        x[2] = x[1]; x[1] = x[0]; x[0] = x0
        val py1 = y[0]; val py2 = y[1]
        y[2] = py2; y[1] = py1
        val out = b[0] * (x0 + x[2]) + b[1] * x[1] - a[1] * py1 - a[2] * py2
        y[0] = out
        return out
    }
}
