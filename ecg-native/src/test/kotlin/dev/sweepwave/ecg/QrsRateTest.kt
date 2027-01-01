package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.MAX_RESULT_AGE_NS
import dev.sweepwave.poc.analysis.OWNED_TO_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for [centreIntervals], [windowRate], [latestRate], [spread] and
 * the rates CSV rows, per docs/ecg-beat-demo.md part 1. Every expected
 * value is a hand-written literal. A rhythm around centre milliseconds c
 * (even) paints a QRS at samples c/2-1..c/2+1 (centre exactly c ms), a T
 * at c/2+20..c/2+22 after EVERY QRS and a P at c/2-22..c/2-20 before the
 * FIRST QRS only, so every CENTRE gap holds exactly one T; the owned span
 * of window 0 of a record from 0 is samples 1000..3999, that is 2 s to 8 s.
 */
class QrsRateTest {
    private companion object {
        const val SEC = NS_PER_SECOND
        const val G = 1_000_000_000L
    }

    /** QRS samples c/2-1..c/2+1, T samples c/2+20..c/2+22 after EVERY
     * QRS, P samples c/2-22..c/2-20 before the FIRST QRS only; c is even
     * and sample numbers are relative to the window start. */
    private fun rhythm(vararg centres: Int): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        centres.forEachIndexed { i, c ->
            for (s in c / 2 - 1..c / 2 + 1) a[s] = 2
            for (s in c / 2 + 20..c / 2 + 22) a[s] = 3
            if (i == 0) for (s in c / 2 - 22..c / 2 - 20) a[s] = 1
        }
        return a
    }

    /** One window of a 10 s record with the rhythm at the given centre
     * milliseconds (even, 2500 to 7500). */
    private fun rhythmState(vararg centreMs: Int): AnnotationState =
        AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(*centreMs)), 10 * SEC)

    // --- window rate ---------------------------------------------------------

    @Test
    fun constantRhythm() {
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        assertEquals(listOf(G, G, G, G), st.centreIntervals(0))
        assertEquals(RateValue.Rate(0, listOf(G, G, G, G), 4 * G, 60_000), st.windowRate(1, 0))
    }

    @Test
    fun changingRhythm() {
        // Centres 2.5, 3.5, 4.5, 5.5 and 7.5 s: the last interval is 2 s.
        val st = rhythmState(2500, 3500, 4500, 5500, 7500)
        assertEquals(listOf(G, G, G, 2 * G), st.centreIntervals(0))
        assertEquals(RateValue.Rate(0, listOf(G, G, G, 2 * G), 5 * G, 48_000), st.windowRate(1, 0))
    }

    @Test
    fun twoIntervalsAreTooFewAndThreeAreEnough() {
        val two = rhythmState(2500, 3500, 4500)
        assertEquals(RateValue.NoRateValue(NoRate.TOO_FEW, null, 0, 2, 2 * G), two.windowRate(1, 0))
        // n = 3 with covered exactly 3 s: not low coverage.
        val three = rhythmState(2500, 3500, 4500, 5500)
        assertEquals(RateValue.Rate(0, listOf(G, G, G), 3 * G, 60_000), three.windowRate(1, 0))
    }

    @Test
    fun coveredOneMillisecondBelowThreeSecondsIsLowCoverage() {
        // Centres 2500, 3500, 4500 and 5499 ms: the last run is two
        // samples 2749..2750 (centre (2*2749+1) ms) with its T behind it,
        // so the intervals are 1000, 1000, 999 ms.
        val a = rhythm(2500, 3500, 4500)
        for (i in 2749..2750) a[i] = 2
        for (i in 2769..2771) a[i] = 3
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(listOf(G, G, 999_000_000L), st.centreIntervals(0))
        assertEquals(RateValue.NoRateValue(NoRate.LOW_COVERAGE, null, 0, 3, 2_999_000_000L),
            st.windowRate(1, 0))
    }

    @Test
    fun missingBeatWithTwoTBetweenTheQrsIsNotMeasured() {
        // QRS centres 2500, 3500, 5500, 6500 ms: the beat at 4500 ms is
        // missing. Two T waves (samples 1770..1772 and 1790..1792) lie
        // between the QRS at 3500 and 5500 ms, so that CENTRE is
        // ambiguous and not measured.
        val a = rhythm(2500, 3500, 5500, 6500)
        for (i in 1790..1792) a[i] = 3
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(listOf(G, G), st.centreIntervals(0))
        assertEquals(RateValue.NoRateValue(NoRate.TOO_FEW, null, 0, 2, 2 * G), st.windowRate(1, 0))
    }

    @Test
    fun everyWindowState() {
        val pending = AnnotationState.start(1, 0, 10 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING, 0),
            pending.windowRate(1, 0))
        val rejected = pending.settle(1, 0, WindowOutcome.Rejected(EcgRejection.MOTION), 10 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.REJECTED, 0),
            rejected.windowRate(1, 0))
        val failed = pending.settle(1, 0, WindowOutcome.Failed("boom"), 10 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.FAILED, 0),
            failed.windowRate(1, 0))
        val analysed = rhythmState(2500, 3500, 4500, 5500, 6500)
        assertEquals(RateValue.Rate(0, listOf(G, G, G, G), 4 * G, 60_000), analysed.windowRate(1, 0))
        // A late window is settled with state LATE.
        val late = pending.settle(1, 0,
            WindowOutcome.Analysed(rhythm(2500, 3500, 4500, 5500, 6500)),
            23 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.LATE, 0),
            late.windowRate(1, 0))
    }

    @Test
    fun staleRunAndRestart() {
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        assertEquals(RateValue.NoRateValue(NoRate.STALE_RUN), st.windowRate(0, 0))
        val restarted = st.restart(2)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING, 0),
            restarted.windowRate(2, 0))
        // Restart clears everything: no settled window.
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING),
            restarted.latestRate(10 * SEC))
    }

    // --- latest rate ---------------------------------------------------------

    @Test
    fun latestRateUsesTheNewestSettledWindow() {
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500, 4500, 5500, 6500)), 10 * SEC)
        assertEquals(RateValue.Rate(0, listOf(G, G, G, G), 4 * G, 60_000), st.latestRate(10 * SEC))
        // A newer rejected window hides the older good one.
        val hidden = st.settle(1, 1, WindowOutcome.Rejected(EcgRejection.MOTION), 16 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.REJECTED, 1),
            hidden.latestRate(16 * SEC))
        // Nothing settled: NOT_ANALYSED with PENDING.
        val pending = AnnotationState.start(1, 0, 16 * SEC)
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING),
            pending.latestRate(16 * SEC))
    }

    @Test
    fun ageExactlyTwelveSecondsIsNotStaleAndOneNsMoreIs() {
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        // Window 0: owned end 8 s; 8 s + 12 s is not stale, 1 ns more is.
        val age = OWNED_TO_NS + MAX_RESULT_AGE_NS
        assertEquals(RateValue.Rate(0, listOf(G, G, G, G), 4 * G, 60_000), st.latestRate(age))
        assertEquals(RateValue.NoRateValue(NoRate.STALE, null, 0, 4, 4 * G), st.latestRate(age + 1))
    }

    @Test
    fun lateWindowThroughLatestRateIsStale() {
        val pending = AnnotationState.start(1, 0, 10 * SEC)
        val late = pending.settle(1, 0,
            WindowOutcome.Analysed(rhythm(2500, 3500, 4500, 5500, 6500)),
            23 * SEC)
        // 23 s - 10 s = 13 s past the window end: the window is LATE, and
        // the age rule of the latest rate gives STALE. A LATE window is
        // not ANALYSED, so intervals and coveredNs stay null.
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.LATE, 0),
            late.windowRate(1, 0))
        assertEquals(RateValue.NoRateValue(NoRate.STALE, null, 0, null, null),
            late.latestRate(23 * SEC))
    }

    // --- centre marks and the stale time ---------------------------------------

    @Test
    fun centreMarksOfOneWindow() {
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        assertEquals(
            listOf(
                CentreMark(2_500_000_000L, 3_500_000_000L, "1000"),
                CentreMark(3_500_000_000L, 4_500_000_000L, "1000"),
                CentreMark(4_500_000_000L, 5_500_000_000L, "1000"),
                CentreMark(5_500_000_000L, 6_500_000_000L, "1000"),
            ),
            st.centreMarks())
        // No ANALYSED window: empty.
        assertEquals(emptyList<CentreMark>(), AnnotationState.start(1, 0, 10 * SEC).centreMarks())
        // Centres as in coveredOneMillisecondBelowThreeSecondsIsLowCoverage:
        // the 999 ms interval, digits only.
        val a = rhythm(2500, 3500, 4500)
        for (i in 2749..2750) a[i] = 2
        for (i in 2769..2771) a[i] = 3
        val odd = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(
            listOf(
                CentreMark(2_500_000_000L, 3_500_000_000L, "1000"),
                CentreMark(3_500_000_000L, 4_500_000_000L, "1000"),
                CentreMark(4_500_000_000L, 5_499_000_000L, "999"),
            ),
            odd.centreMarks())
    }

    @Test
    fun centreMarksOfAllAnalysedWindowsInTimeOrder() {
        // The two windows of noPairCrossesWindows: window 0 starts at 0 s,
        // window 1 at 6 s, so its centres are at 10.5, 11.5 and 12.5 s.
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500, 4500)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(rhythm(4500, 5500, 6500)), 16 * SEC)
        assertEquals(
            listOf(
                CentreMark(2_500_000_000L, 3_500_000_000L, "1000"),
                CentreMark(3_500_000_000L, 4_500_000_000L, "1000"),
                CentreMark(10_500_000_000L, 11_500_000_000L, "1000"),
                CentreMark(11_500_000_000L, 12_500_000_000L, "1000"),
            ),
            st.centreMarks())
    }

    @Test
    fun latestRateStaleNsIsTheOwnedEndPlusTwelveSeconds() {
        // No settled window: null.
        assertEquals(null, AnnotationState.start(1, 0, 16 * SEC).latestRateStaleNs())
        // Window 0 of a record from 0: owned end 8 s plus 12 s.
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        assertEquals(20L * SEC, st.latestRateStaleNs())
        // The newest settled window decides; a settled window 1 (start 6 s)
        // is not STALE at its own time, and the latest rate agrees.
        val st2 = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Rejected(EcgRejection.MOTION), 16 * SEC)
        assertEquals(26L * SEC, st2.latestRateStaleNs())
        assertEquals(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.REJECTED, 1),
            st2.latestRate(26L * SEC))
        assertEquals(RateValue.NoRateValue(NoRate.STALE, null, 1, null, null),
            st2.latestRate(26L * SEC + 1))
    }

    // --- spread ---------------------------------------------------------------

    @Test
    fun spreadOfAConstantRhythm() {
        val st = rhythmState(2500, 3500, 4500, 5500, 6500)
        // Every difference of neighbouring intervals is 0, but 3 pairs
        // are fewer than 10, so the mean change is null.
        assertEquals(Spread(4, 3, null, G, G, G), st.spread())
    }

    @Test
    fun aPairChainIsBrokenByAnUnmeasuredInterval() {
        // QRS centres 2500, 3500, 4500, 5500, 6500 ms; two T waves
        // (samples 2270..2272 and 2290..2292) between the QRS at 4500 and
        // 5500 ms make that CENTRE ambiguous. Measured: 2500 to 3500,
        // 3500 to 4500 and 5500 to 6500; only the first two form a pair,
        // the chain is broken at 4500.
        val a = rhythm(2500, 3500, 4500, 5500, 6500)
        for (i in 2290..2292) a[i] = 3
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(listOf(G, G, G), st.centreIntervals(0))
        // Below 10 pairs the mean change is null.
        assertEquals(Spread(3, 1, null, G, G, G), st.spread())
    }

    @Test
    fun noPairCrossesWindows() {
        // Each window: three QRS centres, two intervals, one pair. All
        // beats of window 0 lie before record time 5.9 s and all beats of
        // window 1 after record time 10 s, so nothing is cross-checked and
        // no pair joins the two windows.
        val w0 = rhythm(2500, 3500, 4500)
        val w1 = rhythm(4500, 5500, 6500)
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(w0), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(w1), 16 * SEC)
        // 2 pairs per window, both below 10 in total: no mean change.
        assertEquals(Spread(4, 2, null, G, G, G), st.spread())
    }

    @Test
    fun ninePairsHaveNoMeanAndAnEvenCountMedian() {
        // Centres 2500, 2600, 2700, 2800, 2900, 3400, 4000, 4700, 5500,
        // 6400, 7400 ms: 10 intervals of 100, 100, 100, 100, 500, 600,
        // 700, 800, 900, 1000 ms in one chain, so 9 pairs and no mean.
        // The even-count median is the floor of (500 + 600) / 2 = 550 ms.
        val st = rhythmState(2500, 2600, 2700, 2800, 2900, 3400, 4000, 4700, 5500, 6400, 7400)
        assertEquals(Spread(10, 9, null, 100_000_000L, 550_000_000L, 1_000_000_000L), st.spread())
    }

    @Test
    fun tenPairsHaveAMeanAndAnOddCountMedian() {
        // Centres 2500, 2900, 3300, 3700, 4100, 4500, 4900, 5300, 5700,
        // 6100, 6500, 7100 ms: 11 intervals, ten of 400 ms and one of
        // 600 ms, so 10 pairs. The mean change is the sum of |difference|
        // over the pairs: one difference of 200 ms, nine of 0, ten pairs:
        // 20 ms. The median of 11 values is the 6th, 400 ms.
        val st = rhythmState(2500, 2900, 3300, 3700, 4100, 4500, 4900, 5300, 5700, 6100, 6500, 7100)
        assertEquals(Spread(11, 10, 20_000_000L, 400_000_000L, 400_000_000L, 600_000_000L), st.spread())
    }

    // --- CSV rows -------------------------------------------------------------

    @Test
    fun headers() {
        assertEquals("id,window,state,intervals,covered_ns,rate_mpm,reason", RATES_HEADER)
        assertEquals("id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason", SPREAD_HEADER)
    }

    @Test
    fun rateRowsExactText() {
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500, 4500, 5500, 6500)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Rejected(EcgRejection.MOTION), 16 * SEC)
        assertEquals(
            "r,0,ANALYSED,4,4000000000,60000,\n" +
                "r,1,REJECTED,,,,NOT_ANALYSED\n",
            rateRows("r", st))
    }

    @Test
    fun spreadRowExactText() {
        // Ten pairs: the rhythm of tenPairsHaveAMeanAndAnOddCountMedian,
        // mean change 20 ms, min 400 ms, median 400 ms, max 600 ms.
        assertEquals("r,11,10,20000000,400000000,400000000,600000000,\n",
            spreadRow("r", rhythmState(2500, 2900, 3300, 3700, 4100, 4500, 4900, 5300, 5700, 6100, 6500, 7100)))
        // Three intervals of 1000 ms, two pairs: below 10 pairs the mean is
        // empty and the reason is TOO_FEW_PAIRS.
        assertEquals("r,3,2,,1000000000,1000000000,1000000000,TOO_FEW_PAIRS\n",
            spreadRow("r", rhythmState(2500, 3500, 4500, 5500)))
        // No interval at all: mean, min, median and max are empty.
        assertEquals("r,0,0,,,,,TOO_FEW_PAIRS\n",
            spreadRow("r", AnnotationState.start(1, 0, 10 * SEC)
                .settle(1, 0, WindowOutcome.Analysed(IntArray(EcgModel.SAMPLES)), 10 * SEC)))
    }
}