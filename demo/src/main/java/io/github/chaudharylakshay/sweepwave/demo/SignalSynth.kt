package io.github.chaudharylakshay.sweepwave.demo

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

private fun bump(u: Double, center: Double, width: Double): Double {
    val d = u - center
    return exp(-(d * d) / (2.0 * width * width))
}

/** Synthetic PQRST ECG in millivolts, 72 bpm. Values match what a filtered chest lead yields. */
class EcgSynth(private val rateHz: Double = 256.0) {
    var noisy = false
    private var t = 0.0
    private val beatSec = 60.0 / 72.0

    fun next(): Double {
        val u = (t % beatSec) / beatSec
        t += 1.0 / rateHz
        var v = 0.12 * bump(u, 0.15, 0.025) -
            0.10 * bump(u, 0.37, 0.008) +
            1.00 * bump(u, 0.40, 0.010) -
            0.18 * bump(u, 0.43, 0.009) +
            0.25 * bump(u, 0.60, 0.040)
        if (noisy) v += (Random.nextDouble() - 0.5) * 0.6
        return v
    }
}

/** Synthetic pleth in display-band units (centered 2112): systolic peak + dicrotic notch. */
class PlethSynth(private val rateHz: Double = 64.0) {
    private var t = 0.0
    private val beatSec = 60.0 / 72.0

    fun next(): Double {
        val u = (t % beatSec) / beatSec
        val breathe = sin(2.0 * PI * t / 3.75) * 25.0
        t += 1.0 / rateHz
        val pulse = 180.0 * bump(u, 0.30, 0.060) + 80.0 * bump(u, 0.55, 0.050)
        return 2112.0 + pulse - 90.0 + breathe
    }
}

/** Synthetic respiration in display-band units, 16 breaths/min. */
class RespSynth(private val rateHz: Double = 26.0) {
    private var t = 0.0

    fun next(): Double {
        val v = 2112.0 + 230.0 * sin(2.0 * PI * t / 3.75) + (Random.nextDouble() - 0.5) * 12.0
        t += 1.0 / rateHz
        return v
    }
}
