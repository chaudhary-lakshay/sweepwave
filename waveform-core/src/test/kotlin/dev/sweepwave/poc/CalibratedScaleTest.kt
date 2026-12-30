package dev.sweepwave.poc

import dev.sweepwave.poc.geometry.CalibratedScale
import org.junit.Assert.*
import org.junit.Test

class CalibratedScaleTest {
    private fun reject(block: () -> Unit) {
        try { block(); fail("expected rejection") } catch (_: IllegalArgumentException) {}
    }

    // Hand-computed: 25 mm/s at 8 px/mm horizontally, 10 mm/mV at 10 px/mm vertically.
    // pixelsPerSecond = 25 * 8 = 200, so 1 s = 200 px and 200 ms = 40 px.
    // pixelsPerMv = 10 * 10 = 100, so 1 mV = 100 px. Unequal x/y px-per-mm on purpose.
    private val unequal = CalibratedScale(25.0, 10.0, 8.0, 10.0)

    @Test fun pixelsPerSecondAndPerMvUseSeparateChains() {
        assertEquals(200.0, unequal.pixelsPerSecond, 0.0)
        assertEquals(100.0, unequal.pixelsPerMv, 0.0)
        // Changing only the horizontal px/mm must not move the vertical chain.
        val other = CalibratedScale(25.0, 10.0, 9.0, 10.0)
        assertEquals(225.0, other.pixelsPerSecond, 0.0)
        assertEquals(100.0, other.pixelsPerMv, 0.0)
        val taller = CalibratedScale(25.0, 10.0, 8.0, 11.0)
        assertEquals(200.0, taller.pixelsPerSecond, 0.0)
        assertEquals(110.0, taller.pixelsPerMv, 0.0)
    }

    @Test fun knownTimeIntervals() {
        assertEquals(200.0, unequal.xForTime(1.0), 0.0)
        assertEquals(40.0, unequal.xForTime(0.2), 0.0)      // 200 ms reference pulse width
        assertEquals(10.0, unequal.xForTime(0.05), 0.0)
        assertEquals(0.0, unequal.xForTime(0.0), 0.0)
        // 50 mm/s at the same 8 px/mm: 400 px per second, 200 ms = 80 px.
        val fast = CalibratedScale(50.0, 10.0, 8.0, 10.0)
        assertEquals(400.0, fast.pixelsPerSecond, 0.0)
        assertEquals(80.0, fast.xForTime(0.2), 0.0)
        assertEquals(100.0, fast.xForTime(0.25), 0.0)
    }

    @Test fun knownVoltageIntervals() {
        assertEquals(-100.0, unequal.yForValue(1.0, 400.0) - unequal.yForValue(0.0, 400.0), 1e-9)
        // 2 mV is 200 px, independent of the plot height.
        assertEquals(-200.0, unequal.yForValue(2.0, 400.0) - unequal.yForValue(0.0, 400.0), 1e-9)
        assertEquals(-200.0, unequal.yForValue(2.0, 97.0) - unequal.yForValue(0.0, 97.0), 1e-9)
        // 5 mm/mV at 10 px/mm vertical: 50 px per mV. 20 mm/mV: 200 px per mV.
        val coarse = CalibratedScale(25.0, 5.0, 8.0, 10.0)
        assertEquals(50.0, coarse.pixelsPerMv, 0.0)
        val fine = CalibratedScale(25.0, 20.0, 8.0, 10.0)
        assertEquals(200.0, fine.pixelsPerMv, 0.0)
        // 0.1 mV at 200 px/mV is 20 px upward: y decreases as voltage rises.
        assertEquals(-20.0, fine.yForValue(0.1, 500.0) - fine.yForValue(0.0, 500.0), 1e-9)
    }

    @Test fun higherVoltageIsSmallerYAndZeroIsCentered() {
        val h = 400.0
        assertEquals(h / 2.0, unequal.yForValue(0.0, h), 0.0)
        assertTrue(unequal.yForValue(1.0, h) < unequal.yForValue(0.0, h))
        assertTrue(unequal.yForValue(0.0, h) < unequal.yForValue(-1.0, h))
        assertEquals(h / 2.0 - 100.0, unequal.yForValue(1.0, h), 0.0)
        assertEquals(h / 2.0 + 100.0, unequal.yForValue(-1.0, h), 0.0)
        // The center does not depend on the horizontal chain.
        assertEquals(unequal.yForValue(1.0, h), CalibratedScale(50.0, 10.0, 2.0, 10.0).yForValue(1.0, h), 0.0)
    }

    @Test fun visibleRangesAreTheReciprocalOfVisibleIntervals() {
        // 400 px wide at 200 px/s shows 2 s; 250 px tall at 100 px/mV shows 2.5 mV total.
        assertEquals(2.0, unequal.visibleSeconds(400.0), 0.0)
        assertEquals(2.5, unequal.visibleMv(250.0), 0.0)
        // Symmetric disclosure: the visible voltage band is +/- visibleMv/2.
        val limit = unequal.visibleMv(250.0) / 2.0
        assertEquals(1.25, limit, 0.0)
        // At the band edge the mapping lands exactly on the plot edge.
        assertEquals(0.0, unequal.yForValue(limit, 250.0), 0.0)
        assertEquals(250.0, unequal.yForValue(-limit, 250.0), 0.0)
        // Round trip through the mapping.
        assertEquals(0.2, unequal.visibleSeconds(unequal.xForTime(0.2)), 1e-9)
        assertEquals(0.7, unequal.visibleMv(unequal.pixelsPerMv * 0.7), 1e-9)
    }

    @Test fun referencePulseAndRulerLengthsFollowTheTraceMapping() {
        // 1 mV by 200 ms pulse at 25 mm/s and 10 mm/mV: 40 px wide, 100 px tall.
        assertEquals(40.0, unequal.xForTime(0.2) - unequal.xForTime(0.0), 0.0)
        assertEquals(100.0, unequal.yForValue(0.0, 400.0) - unequal.yForValue(1.0, 400.0), 0.0)
        // A one-grid-step ruler of 5 mm is 5 mm wide at any allowed setting.
        for ((speed, gain) in listOf(25 to 5, 25 to 10, 25 to 20, 50 to 5, 50 to 10, 50 to 20)) {
            val scale = CalibratedScale(speed.toDouble(), gain.toDouble(), 8.0, 10.0)
            assertEquals(40.0, scale.xForTime(5.0 / speed), 1e-9)   // 5 mm horizontal
            assertEquals(50.0, scale.pixelsPerMv * (5.0 / gain), 1e-9) // 5 mm vertical
        }
    }

    @Test fun rejectsZeroNegativeAndNonFiniteInputs() {
        val bad = listOf(0.0, -1.0, -0.001, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (value in bad) {
            reject { CalibratedScale(value, 10.0, 8.0, 10.0) }
            reject { CalibratedScale(25.0, value, 8.0, 10.0) }
            reject { CalibratedScale(25.0, 10.0, value, 10.0) }
            reject { CalibratedScale(25.0, 10.0, 8.0, value) }
        }
    }

    @Test fun rejectsBadQueryArguments() {
        reject { unequal.xForTime(Double.NaN) }
        reject { unequal.xForTime(Double.POSITIVE_INFINITY) }
        reject { unequal.yForValue(Double.NaN, 400.0) }
        reject { unequal.yForValue(1.0, Double.NaN) }
        reject { unequal.yForValue(1.0, 0.0) }
        reject { unequal.yForValue(1.0, -5.0) }
        reject { unequal.visibleSeconds(0.0) }
        reject { unequal.visibleSeconds(Double.NaN) }
        reject { unequal.visibleMv(0.0) }
        reject { unequal.visibleMv(Double.NEGATIVE_INFINITY) }
    }
}