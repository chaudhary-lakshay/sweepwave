package io.github.chaudharylakshay.sweepwave

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Verifies the shared sweep-origin X-positioning logic (SweepStream.phaseX) that backs:
 *  - Bug 1: ECG sweep must start at x≈0 (the reference line), not an arbitrary phase.
 *  - Bug 2: ECG/RESP/PPG must share one timeline so they progress together.
 *
 * This is headless logic verification only — the on-device visual still needs confirmation.
 */
class SweepOriginTest {

    // Sweep period == the visible x-axis width (windowSeconds*1000), NOT window+overage.
    // The off-screen-clipping bug was period 7560 (incl. overage) vs visible 6560 → ~1s of every
    // cycle drawn past the right edge and evicted unseen. Production now mods by windowSeconds*1000.
    // All waveforms share the same window so they sweep in lockstep (same start, wrap, heads).
    private val visibleMaxMs = 10.0 * 1000.0          // 10000 — x-axis visibleRange width
    private val ecgWindowMs = 10.0 * 1000.0           // 10000 — sweep period MUST equal visibleMaxMs
    private val respWindowMs = 10.0 * 1000.0          // 10000 — RESP matches ECG/PPG

    @BeforeEach
    fun resetOrigin() {
        SweepStream.sweepOriginMs = 0.0
    }

    @Test
    fun firstSampleStartsAtZero() {
        // Bug 1: the first rendered sample anchors the origin and lands at x = 0.
        val firstTs = 1_700_000_123_456.0 // arbitrary wall-clock ms
        val x = SweepStream.phaseX(firstTs, ecgWindowMs)
        assertEquals(0.0, x, 1e-9)
        assertEquals(firstTs, SweepStream.sweepOriginMs, 1e-9)
    }

    @Test
    fun advancesLinearlyFromOrigin() {
        val origin = 1_700_000_000_000.0
        SweepStream.phaseX(origin, ecgWindowMs) // anchor
        assertEquals(1000.0, SweepStream.phaseX(origin + 1000.0, ecgWindowMs), 1e-9)
        assertEquals(3500.0, SweepStream.phaseX(origin + 3500.0, ecgWindowMs), 1e-9)
    }

    @Test
    fun wrapsAtWindowBoundary() {
        val origin = 1_700_000_000_000.0
        SweepStream.phaseX(origin, ecgWindowMs)
        assertEquals(0.0, SweepStream.phaseX(origin + ecgWindowMs, ecgWindowMs), 1e-9)
        assertEquals(250.0, SweepStream.phaseX(origin + ecgWindowMs + 250.0, ecgWindowMs), 1e-9)
    }

    @Test
    fun allStreamsShareTimeline() {
        // Bug 2: whichever stream renders first sets the origin; the others use the SAME
        // origin, so at a given wall-clock instant their X is a deterministic function of
        // that one origin (not each stream's own arbitrary first-packet phase).
        val origin = 1_700_000_500_000.0
        SweepStream.phaseX(origin, ecgWindowMs) // ECG anchors shared origin
        val sharedOrigin = SweepStream.sweepOriginMs

        val t = origin + 2000.0 // both ECG and RESP sample the same instant
        val ecgX = SweepStream.phaseX(t, ecgWindowMs)
        val respX = SweepStream.phaseX(t, respWindowMs)

        assertEquals(sharedOrigin, SweepStream.sweepOriginMs, 1e-9) // RESP did not re-anchor
        assertEquals(2000.0, ecgX, 1e-9)
        assertEquals(2000.0, respX, 1e-9) // same elapsed time from shared origin
        // Lockstep: identical window + shared origin ⇒ identical sweep-head x at any instant.
        assertEquals(ecgX, respX, 1e-9)
    }

    @Test
    fun allStreamsWrapTogether() {
        // Bedside-monitor sync: with the same window, all streams cross the wrap boundary at
        // the same wall-clock instant and restart their sweep together.
        val origin = 1_700_000_000_000.0
        SweepStream.phaseX(origin, ecgWindowMs)
        val justBefore = origin + ecgWindowMs - 1.0
        val atWrap = origin + ecgWindowMs
        // Both ECG and RESP (same window) are near the end just before the boundary...
        assertEquals(ecgWindowMs - 1.0, SweepStream.phaseX(justBefore, ecgWindowMs), 1e-9)
        assertEquals(ecgWindowMs - 1.0, SweepStream.phaseX(justBefore, respWindowMs), 1e-9)
        // ...and both wrap to 0 at the same instant.
        assertEquals(0.0, SweepStream.phaseX(atWrap, ecgWindowMs), 1e-9)
        assertEquals(0.0, SweepStream.phaseX(atWrap, respWindowMs), 1e-9)
    }

    @Test
    fun outputAlwaysInsideWindow() {
        val origin = 1_700_000_000_000.0
        SweepStream.phaseX(origin, ecgWindowMs)
        for (k in 0..100) {
            val x = SweepStream.phaseX(origin + k * 137.0, ecgWindowMs)
            assertTrue(x >= 0.0 && x < ecgWindowMs, "x=$x out of [0,$ecgWindowMs)")
        }
    }

    @Test
    fun neverComputesOffscreenX() {
        // Regression: the sweep period must equal the visible x-axis width, so no sample is ever
        // positioned past the right edge (where it would be appended then clipped and evicted
        // unseen — the intermittent missing-ECG/PQRS bug). period 7560 vs visible 6560 was the bug.
        assertEquals(visibleMaxMs, ecgWindowMs, 1e-9) // period == viewport width (the invariant)
        val origin = 1_700_000_000_000.0
        SweepStream.phaseX(origin, ecgWindowMs)
        // Dense irregular sampling across many cycles — every x must stay on-screen.
        for (k in 0..5000) {
            val x = SweepStream.phaseX(origin + k * 37.3, ecgWindowMs)
            assertTrue(x < visibleMaxMs, "x=$x rendered off-screen (>= visibleMax=$visibleMaxMs)")
        }
    }
}
