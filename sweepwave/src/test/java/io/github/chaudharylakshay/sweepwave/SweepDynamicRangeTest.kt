package io.github.chaudharylakshay.sweepwave

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Verifies the per-sweep dynamic Y-range math (SweepStream.autoRange) used by the
 * RESP + SpO2 hospital-monitor rescale: yMax = max*1.1, yMin = min - |max|*0.1, with a static
 * fallback when the sweep had no usable signal (empty, or pk-pk below the noise gate).
 */
class SweepDynamicRangeTest {

    @Test
    fun appliesFormulaForRealSignal() {
        val (lo, hi) = SweepStream.autoRange(-100.0, 200.0, -1.0, 1.0, 0.0)
        assertEquals(-100.0 - 20.0, lo, 1e-9) // min - |max|*0.1
        assertEquals(200.0 * 1.1, hi, 1e-9)   // max * 1.1
    }

    @Test
    fun emptySweepUsesFallback() {
        // No samples accumulated ⇒ sweepMin/Max stay at their init sentinels (min > max).
        val (lo, hi) = SweepStream.autoRange(Double.MAX_VALUE, -Double.MAX_VALUE, -5.0, 5.0, 0.0)
        assertEquals(-5.0, lo, 1e-9)
        assertEquals(5.0, hi, 1e-9)
    }

    @Test
    fun noiseGateBelowMinSpanUsesFallback() {
        // Tiny pk-pk (flat/detached) must NOT be auto-gained into a fake full-amplitude wave.
        val (lo, hi) = SweepStream.autoRange(-10.0, 10.0, -250_000.0, 250_000.0, 500_000.0)
        assertEquals(-250_000.0, lo, 1e-9)
        assertEquals(250_000.0, hi, 1e-9)
    }

    @Test
    fun pkPkAtOrAboveMinSpanAppliesFormula() {
        val (lo, hi) = SweepStream.autoRange(-300_000.0, 300_000.0, -250_000.0, 250_000.0, 500_000.0)
        assertEquals(-300_000.0 - 30_000.0, lo, 1e-9)
        assertEquals(300_000.0 * 1.1, hi, 1e-9)
    }
}
