package io.github.chaudharylakshay.sweepwave

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Verifies SweepStream.penLiftThresholdMs — the two-tier gap policy that fixes the
 * "waveform looks disconnected on a far sensor" complaint. Below the threshold a dropped-packet
 * gap is BRIDGED (renderer connects the two real samples with a straight line = linear
 * interpolation); above it the trace pen-lifts (NaN) so genuine multi-second dropouts stay
 * visibly honest. Pure logic, no the legacy chart lib, mirrors SweepTrimTest.
 */
class GapBridgeThresholdTest {

    /** The production rule inside pump(): a gap breaks the pen only when it exceeds the threshold. */
    private fun breaks(gapMs: Double, rate: Int, ceilingMs: Double): Boolean =
        gapMs > SweepStream.penLiftThresholdMs(rate, ceilingMs)

    @Test
    fun ecgCeilingDominatesThe3xFloor() {
        // ECG 256Hz: 3x period = ~11.7ms, well below the 250ms clinical ceiling.
        assertEquals(250.0, SweepStream.penLiftThresholdMs(256, 250.0))
    }

    @Test
    fun respCeilingDominates() {
        // RESP 26Hz: 3x period = ~115ms, below the 1000ms ceiling.
        assertEquals(1000.0, SweepStream.penLiftThresholdMs(26, 1000.0))
    }

    @Test
    fun slowStreamFloorWinsOverCeiling() {
        // Hypothetical 3Hz stream: 3x period = 1000ms > 250ms ceiling, so the floor dominates.
        assertEquals(1000.0, SweepStream.penLiftThresholdMs(3, 250.0))
    }

    @Test
    fun zeroRateFallsBackToDefaultPeriod() {
        // rate<=0 uses the 40ms fallback period: 3x = 120ms < 250ms ceiling.
        assertEquals(250.0, SweepStream.penLiftThresholdMs(0, 250.0))
    }

    @Test
    fun ecgShortPacketLossIsBridgedNotBroken() {
        // Losing a few BLE packets on a far ECG sensor (~200ms hole) must NOT break the trace.
        assertFalse(breaks(200.0, 256, 250.0))
    }

    @Test
    fun ecgLongDropoutStillBreaks() {
        // A genuine multi-second dropout (600ms here, > 250ms ceiling) must still pen-lift.
        assertTrue(breaks(600.0, 256, 250.0))
    }

    @Test
    fun respPacketSizedGapIsBridged() {
        // One RESP packet is ~269ms; at the 1000ms ceiling that single-packet loss bridges.
        assertFalse(breaks(269.0, 26, 1000.0))
    }

    // --- Paced-drain (leaky-bucket) budget: meters a bursty delivery into a smooth sweep advance ---

    @Test
    fun budgetAlwaysReleasesAtLeastOne() {
        // Never fully stall while data is eligible: a tiny elapsed still drains >= 1 sample.
        assertTrue(SweepStream.releaseBudget(256, 1) >= 1)
    }

    @Test
    fun budgetCatchesUpFasterThanRealTime() {
        // A backlog must clear: the per-tick budget exceeds the samples produced in that tick
        // (realtime = rate * elapsed / 1000), so the queue drains down over successive ticks.
        val elapsedMs = 16L
        val realtime = 256 * elapsedMs / 1000.0 // ~4.1 samples produced in 16ms
        assertTrue(SweepStream.releaseBudget(256, elapsedMs) > realtime)
    }

    @Test
    fun budgetNeverStarvesAtWorstCappedTick() {
        // Worst case: frame time = DRAIN_MAX_TICK_MS (elapsed is capped there). Drain capacity/sec
        // (budget * fps) must still exceed the sample rate, or the buffer would grow without bound.
        val cap = SweepStream.DRAIN_MAX_TICK_MS
        val fps = 1000.0 / cap
        assertTrue(SweepStream.releaseBudget(256, cap) * fps >= 256)
    }

    @Test
    fun budgetZeroRateFallsBack() {
        // rate<=0 uses the 64Hz fallback so a mis-initialized stream still advances.
        assertTrue(SweepStream.releaseBudget(0, 16) >= 1)
    }
}
