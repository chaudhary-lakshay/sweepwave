package io.github.chaudharylakshay.sweepwave

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.ArrayDeque

/**
 * Verifies the time-based front eviction (SweepStream.evictCount) that fixes the sweep
 * OVERLAP bug: ECG/RESP showing two traces at the same screen-x after the sweep head passed,
 * clearing only "after some time".
 *
 * Root cause: x is sweep-modded sensor time (ts % windowMs) but eviction used to be a fixed FIFO
 * COUNT. A BLE gap shorter than one window (so feed's full reset never fires) jumps the head
 * forward while the count-based FIFO still holds the pre-gap tail → the retained set spans MORE
 * than one window of sensor time → it wraps onto itself → two traces overlap until the stale
 * points churn out. Trimming the front so the retained sensor-time span stays < windowMs makes
 * that impossible by construction and self-heals after the gap.
 *
 * The "overlap" metric here is the retained sensor-time SPAN vs windowMs: span >= windowMs means
 * the modded-x positions necessarily repeat (the trace overwrites itself) = visual overlap.
 *
 * Headless logic only — the on-device visual still needs confirmation. The cross-thread
 * rawTimestamps<->series invariant and the legacy chart lib removeRange wiring live in pump() and are
 * not exercised here (no the legacy chart lib surface in unit tests).
 */
class SweepTrimTest {

    private val rate = 256                       // ECG Hz
    private val stepMs = 1000.0 / rate
    private val windowMs = 6.56 * 1000.0
    private val eraseBarMs = 0.328 * 1000.0
    private val maxSpanMs = windowMs - eraseBarMs // retained-span cap used by the production trim

    // The exact count-FIFO cap the OLD code used: rate*(window-eraseBar)+1.
    private val oldFifoCap = (rate * (windowMs - eraseBarMs) / 1000.0).toInt() + 1 // = 1596

    @BeforeEach
    fun resetOrigin() {
        SweepStream.sweepOriginMs = 0.0
    }

    // ---- evictCount unit behaviour ----------------------------------------------------

    @Test
    fun trimsNothingWhenWithinSpan() {
        val ts = ArrayDeque(listOf(0.0, 1000.0, 2000.0, 3000.0))
        assertEquals(0, SweepStream.evictCount(ts, 3000.0, maxSpanMs))
    }

    @Test
    fun trimsOnlyFrontPointsOlderThanSpan() {
        // newest=8000, maxSpan=6232 → keep ts >= 1768; drop 0.0 and 1000.0 (2 points).
        val ts = ArrayDeque(listOf(0.0, 1000.0, 2000.0, 5000.0, 8000.0))
        assertEquals(2, SweepStream.evictCount(ts, 8000.0, maxSpanMs))
    }

    @Test
    fun stopsAtFirstInSpanPoint_doesNotScanWholeDeque() {
        val ts = ArrayDeque(listOf(0.0, 6300.0, 6400.0, 6500.0))
        assertEquals(1, SweepStream.evictCount(ts, 6500.0, maxSpanMs))
    }

    @Test
    fun neverDropsTheNewestPoint() {
        // Production always passes the newest retained ts (rawTimestamps.peekLast()) as newestTs,
        // so the newest element's own delta (newestTs - it == 0) is never > maxSpan → the loop
        // breaks there and drop <= size-1. A sweep must always keep its current head. Even with
        // a huge jump that makes every older point stale, the newest survives.
        val ts = ArrayDeque(listOf(0.0, 1.0, 2.0, 1_000_000.0))
        val newest = ts.peekLast()!!
        val drop = SweepStream.evictCount(ts, newest, maxSpanMs)
        assertEquals(3, drop)              // the 3 stale ones go; the head stays
        assertTrue(drop <= ts.size - 1)    // removeRange(0, drop) can never empty the series
    }

    // ---- gap scenario: old count-FIFO overlaps, new time-trim does not --------------------

    /** Replay ~13s clean ECG, a 2s gap (< window so no full reset), then ~3s, returning the
     *  retained-set sensor-time span under the given eviction policy. */
    private fun retainedSpanAfterGap(evictByCount: Boolean): Double {
        val retained = ArrayDeque<Double>()
        fun append(ts: Double) {
            retained.addLast(ts)
            if (evictByCount) {
                while (retained.size > oldFifoCap) retained.pollFirst()
            } else {
                val drop = SweepStream.evictCount(retained, ts, maxSpanMs)
                repeat(drop) { retained.pollFirst() }
            }
        }
        var t = 1_700_000_000_000.0
        repeat(rate * 13) { append(t); t += stepMs }   // ~2 windows of clean data → FIFO full
        t += 2000.0                                     // 2s gap (no full reset in production)
        repeat(rate * 3) { append(t); t += stepMs }
        return retained.peekLast()!! - retained.peekFirst()!!
    }

    @Test
    fun oldCountFifoOverlapsAfterSubWindowGap() {
        // Counterfactual locking in the bug: the old fixed-count FIFO retains a span GREATER than
        // one window after the gap → the sweep wraps onto itself → overlap. (~8230 ms > 6560.)
        val span = retainedSpanAfterGap(evictByCount = true)
        assertTrue(
            span > windowMs,
            "expected the old count-FIFO to overlap (span $span > window $windowMs) — if this " +
                "fails the regression test no longer discriminates old vs new"
        )
    }

    @Test
    fun timeTrimDoesNotOverlapAfterSubWindowGap() {
        // The fix: same scenario, time-based trim keeps the span under one window → no overlap,
        // and self-heals immediately after the gap.
        val span = retainedSpanAfterGap(evictByCount = false)
        assertTrue(
            span <= maxSpanMs + stepMs,
            "time-trim span $span exceeds cap $maxSpanMs after gap"
        )
        assertTrue(span < windowMs, "time-trim span $span must stay below window $windowMs")
    }
}
