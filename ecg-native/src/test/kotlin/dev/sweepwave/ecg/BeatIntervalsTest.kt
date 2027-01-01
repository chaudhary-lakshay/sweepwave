package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.MAX_RESULT_AGE_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Tests for [measure] and the beat functions of the interval demo, per
 * docs/ecg-interval-demo.md. Every expected value is a hand-written
 * literal; times are in ns, M = 1 ms.
 */
class BeatIntervalsTest {
    private companion object {
        const val M = 1_000_000L
        const val SEC = NS_PER_SECOND
    }

    private fun sr(wave: Wave, onset: Long, offset: Long, cut: Boolean = false, dis: Boolean = false) =
        SpanRegion(wave, onset, offset, cut, dis)

    private fun unavailable(reason: NoValue) = IntervalValue.Unavailable(reason)

    /** T0, P, QRS, T1, P2, QRS2, T2, P3: two complete beats. */
    private fun twoBeats() = listOf(
        sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
        sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 66 * M),
        sr(Wave.P, 80 * M, 84 * M), sr(Wave.QRS, 120 * M, 122 * M),
        sr(Wave.T, 140 * M, 144 * M), sr(Wave.P, 160 * M, 164 * M))

    // --- exact values on the 2 ms grid -------------------------------------

    @Test
    fun exactValuesOnGrid() {
        val span = twoBeats()
        assertEquals(IntervalValue.Measured(10 * M, 40 * M, 30 * M), measure(span, 2, Interval.PR))
        assertEquals(IntervalValue.Measured(40 * M, 42 * M, 2 * M), measure(span, 2, Interval.QRS))
        assertEquals(IntervalValue.Measured(40 * M, 66 * M, 26 * M), measure(span, 2, Interval.QT))
        assertEquals(IntervalValue.Measured(41 * M, 121 * M, 80 * M), measure(span, 2, Interval.CENTRE))
        // The last beat: PR and QT still given, CENTRE has no next QRS.
        assertEquals(IntervalValue.Measured(80 * M, 120 * M, 40 * M), measure(span, 5, Interval.PR))
        assertEquals(IntervalValue.Measured(120 * M, 144 * M, 24 * M), measure(span, 5, Interval.QT))
        assertEquals(unavailable(NoValue.SPAN_EDGE), measure(span, 5, Interval.CENTRE))
    }

    @Test
    fun exactValuesWithNonZeroRecordStart() {
        val BASE = 1_234_567L
        val span = twoBeats().map { it.copy(onsetNs = it.onsetNs + BASE, offsetNs = it.offsetNs + BASE) }
        assertEquals(IntervalValue.Measured(BASE + 10 * M, BASE + 40 * M, 30 * M), measure(span, 2, Interval.PR))
        assertEquals(IntervalValue.Measured(BASE + 40 * M, BASE + 42 * M, 2 * M), measure(span, 2, Interval.QRS))
    }

    @Test
    fun centreOnOddMillisecond() {
        // Sums 5_000_001 and 16_000_002: the middles are 2_500_000 and
        // 8_000_001, ns is (16_000_002 - 5_000_001) / 2 rounded down.
        val span = listOf(
            sr(Wave.T, 0, 1 * M), sr(Wave.QRS, 2 * M, 3 * M + 1),
            sr(Wave.T, 4 * M, 6 * M), sr(Wave.QRS, 7 * M, 9 * M + 2),
            sr(Wave.P, 10 * M, 12 * M))
        assertEquals(IntervalValue.Measured(2_500_000L, 8_000_001L, 5_500_000L), measure(span, 1, Interval.CENTRE))
    }

    @Test
    fun centreOfOddMilliseconds() {
        // QRS 40..42 ms and 120..124 ms: sums 82 and 244 ms, middles 41
        // and 122 ms, ns is (244 - 82) / 2 = 81 ms.
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 64 * M),
            sr(Wave.QRS, 120 * M, 124 * M), sr(Wave.P, 140 * M, 144 * M))
        assertEquals(IntervalValue.Measured(41 * M, 122 * M, 81 * M), measure(span, 2, Interval.CENTRE))
    }

    @Test
    fun unsortedSpanAndNonQrsAreRefused() {
        val span = twoBeats()
        assertThrows(IllegalArgumentException::class.java) {
            measure(span.reversed(), 0, Interval.QRS)
        }
        assertThrows(IllegalArgumentException::class.java) { measure(span, 1, Interval.PR) }
    }

    // --- split QRS blocks everything ---------------------------------------

    @Test
    fun splitQrsBlocksAllFourOfBothFragments() {
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.QRS, 43 * M, 45 * M),
            sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        for (i in 2..3) {
            for (interval in Interval.entries) {
                assertEquals("fragment $i, $interval", unavailable(NoValue.SPLIT_QRS), measure(span, i, interval))
            }
        }
    }

    // --- ambiguous gaps ------------------------------------------------------

    @Test
    fun extraPBlocksPrOnly() {
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M), sr(Wave.P, 16 * M, 20 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 3, Interval.PR))
        assertEquals(IntervalValue.Measured(40 * M, 42 * M, 2 * M), measure(span, 3, Interval.QRS))
    }

    @Test
    fun ambiguousGapBlocksBothSidesButNotQrsDurations() {
        // Two T between the QRS: QT and CENTRE of the earlier beat and PR
        // of the later one are blocked; both QRS durations are given.
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.T, 64 * M, 68 * M),
            sr(Wave.QRS, 120 * M, 122 * M), sr(Wave.P, 140 * M, 144 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.QT))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.CENTRE))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 5, Interval.PR))
        assertEquals(IntervalValue.Measured(40 * M, 42 * M, 2 * M), measure(span, 2, Interval.QRS))
        assertEquals(IntervalValue.Measured(120 * M, 122 * M, 2 * M), measure(span, 5, Interval.QRS))
    }

    @Test
    fun pBeforeTBlocksQtAndCentre() {
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.P, 60 * M, 62 * M), sr(Wave.T, 64 * M, 68 * M),
            sr(Wave.QRS, 120 * M, 122 * M), sr(Wave.P, 140 * M, 144 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.QT))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.CENTRE))
    }

    @Test
    fun tThenPInLeftGapIsClearAndPBeforeTIsNot() {
        // T then P in the left gap is a clear sequence: CENTRE of the
        // first beat and PR of the later beat are given.
        val span = listOf(
            sr(Wave.P, 10 * M, 14 * M), sr(Wave.QRS, 40 * M, 42 * M),
            sr(Wave.T, 60 * M, 64 * M), sr(Wave.P, 70 * M, 74 * M),
            sr(Wave.QRS, 100 * M, 102 * M), sr(Wave.T, 120 * M, 124 * M))
        // Sums 82 M and 202 M: middles 41 M and 101 M, ns 60 M.
        assertEquals(IntervalValue.Measured(41 * M, 101 * M, 60 * M), measure(span, 1, Interval.CENTRE))
        assertEquals(IntervalValue.Measured(70 * M, 100 * M, 30 * M), measure(span, 4, Interval.PR))
        // A P before a T in the left gap blocks PR.
        val pBeforeT = listOf(
            sr(Wave.P, 0, 4 * M), sr(Wave.T, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(pBeforeT, 2, Interval.PR))
    }

    @Test
    fun twoPAtTheStartOfTheListIsAmbiguous() {
        val span = listOf(
            sr(Wave.P, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.PR))
    }

    @Test
    fun twoTAtTheEndOfTheListIsAmbiguousNotSpanEdge() {
        // The two T are the last regions and there is no next QRS, but
        // AMBIGUOUS comes before SPAN_EDGE.
        val span = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 64 * M), sr(Wave.T, 70 * M, 74 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.QT))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(span, 2, Interval.CENTRE))
    }

    // --- overlap -------------------------------------------------------------

    @Test
    fun oneSharedInstantIsOverlapEverywhereItIsUsed() {
        // PR: P 38..40 and QRS 40..42 share exactly the sample 40 M.
        val pr = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 38 * M, 40 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.OVERLAP), measure(pr, 2, Interval.PR))
        // The same regions with 1 ns between them: no overlap, a value.
        val pr1ns = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 38 * M, 40 * M - 1),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(IntervalValue.Measured(38 * M, 40 * M, 2 * M), measure(pr1ns, 2, Interval.PR))
        // QRS duration: QRS 40..42 and T 42..62 share exactly the sample 42 M.
        val qrs = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 42 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.OVERLAP), measure(qrs, 2, Interval.QRS))
        // QT: T 42..44 shares exactly the sample 42 M with the QRS.
        val qt = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 42 * M, 44 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.OVERLAP), measure(qt, 2, Interval.QT))
        // CENTRE: the T of the right gap shares exactly the sample 42 M
        // with the used QRS.
        val centre = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 42 * M, 44 * M),
            sr(Wave.QRS, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.OVERLAP), measure(centre, 2, Interval.CENTRE))
    }

    @Test
    fun regionsThatOnlyFollowEachOtherDoNotOverlap() {
        // T ends at 66 M and P2 starts at 80 M: no shared instant.
        assertEquals(IntervalValue.Measured(40 * M, 66 * M, 26 * M), measure(twoBeats(), 2, Interval.QT))
    }

    // --- edges ---------------------------------------------------------------

    @Test
    fun cutPAtTheLeftEdgeIsCutNotSpanEdge() {
        val span = listOf(
            sr(Wave.P, 0, 4 * M, cut = true),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.CUT), measure(span, 1, Interval.PR))
    }

    @Test
    fun cutAndDisagreedAndNoLengthForEveryInterval() {
        val base = twoBeats()
        // A cut P blocks PR; a cut T blocks QT; a cut QRS2 blocks CENTRE.
        val cutP = base.toMutableList().also { it[1] = it[1].copy(cut = true) }
        assertEquals(unavailable(NoValue.CUT), measure(cutP, 2, Interval.PR))
        val cutT = base.toMutableList().also { it[3] = it[3].copy(cut = true) }
        assertEquals(unavailable(NoValue.CUT), measure(cutT, 2, Interval.QT))
        val cutQ2 = base.toMutableList().also { it[5] = it[5].copy(cut = true) }
        assertEquals(unavailable(NoValue.CUT), measure(cutQ2, 2, Interval.CENTRE))
        // A cut QRS blocks its own QRS duration.
        val cutQ = base.toMutableList().also { it[2] = it[2].copy(cut = true) }
        assertEquals(unavailable(NoValue.CUT), measure(cutQ, 2, Interval.QRS))
        // Disagreed regions.
        val disP = base.toMutableList().also { it[1] = it[1].copy(disagreed = true) }
        assertEquals(unavailable(NoValue.DISAGREED), measure(disP, 2, Interval.PR))
        val disT = base.toMutableList().also { it[3] = it[3].copy(disagreed = true) }
        assertEquals(unavailable(NoValue.DISAGREED), measure(disT, 2, Interval.QT))
        val disQ2 = base.toMutableList().also { it[5] = it[5].copy(disagreed = true) }
        assertEquals(unavailable(NoValue.DISAGREED), measure(disQ2, 2, Interval.CENTRE))
        val disQ = base.toMutableList().also { it[2] = it[2].copy(disagreed = true) }
        assertEquals(unavailable(NoValue.DISAGREED), measure(disQ, 2, Interval.QRS))
        // One-sample regions.
        val shortP = base.toMutableList().also { it[1] = sr(Wave.P, 10 * M, 10 * M) }
        assertEquals(unavailable(NoValue.NO_LENGTH), measure(shortP, 2, Interval.PR))
        val shortQ = base.toMutableList().also { it[2] = sr(Wave.QRS, 40 * M, 40 * M) }
        assertEquals(unavailable(NoValue.NO_LENGTH), measure(shortQ, 2, Interval.QRS))
        val shortT = base.toMutableList().also { it[3] = sr(Wave.T, 60 * M, 60 * M) }
        assertEquals(unavailable(NoValue.NO_LENGTH), measure(shortT, 2, Interval.QT))
        val shortQ1 = base.toMutableList().also { it[2] = sr(Wave.QRS, 40 * M, 40 * M) }
        assertEquals(unavailable(NoValue.NO_LENGTH), measure(shortQ1, 2, Interval.CENTRE))
    }

    @Test
    fun spanEdgeBeforeMissingAndLastRegionHasNoQt() {
        // QRS at index 0: SPAN_EDGE, not MISSING_P.
        val head = listOf(sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.SPAN_EDGE), measure(head, 0, Interval.PR))
        // The last region in the list blocks the QT that would use it.
        val tail = listOf(sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M), sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M))
        assertEquals(unavailable(NoValue.SPAN_EDGE), measure(tail, 2, Interval.QT))
    }

    @Test
    fun missingPAndMissingT() {
        // A single T in the left gap: MISSING_P.
        val noP = listOf(
            sr(Wave.QRS, 0, 2 * M), sr(Wave.T, 20 * M, 24 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.MISSING_P), measure(noP, 2, Interval.PR))
        // A single P in the right gap: MISSING_T.
        val noT = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.P, 60 * M, 62 * M),
            sr(Wave.QRS, 80 * M, 82 * M), sr(Wave.T, 100 * M, 104 * M))
        assertEquals(unavailable(NoValue.MISSING_T), measure(noT, 2, Interval.QT))
    }

    // --- neighbouring pairs of reasons: the first in the table wins ----------

    @Test
    fun reasonOrderOfNeighbouringPairs() {
        // OVERLAP before SPLIT_QRS: the two QRS overlap and are adjacent.
        val overlapSplit = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.QRS, 41 * M, 45 * M),
            sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.OVERLAP), measure(overlapSplit, 2, Interval.QRS))
        // SPLIT_QRS before AMBIGUOUS: two P before the split pair.
        val splitAmbiguous = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M), sr(Wave.P, 16 * M, 20 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.QRS, 43 * M, 45 * M),
            sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.SPLIT_QRS), measure(splitAmbiguous, 3, Interval.PR))
        // AMBIGUOUS before CUT: a cut P among two P.
        val ambiguousCut = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M, cut = true), sr(Wave.P, 16 * M, 20 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(ambiguousCut, 3, Interval.PR))
        // CUT before SPAN_EDGE: the cut P is first of the list.
        val cutEdge = listOf(
            sr(Wave.P, 0, 4 * M, cut = true),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.CUT), measure(cutEdge, 1, Interval.PR))
        // SPAN_EDGE before MISSING_P: the QRS is first of the list.
        val edgeMissing = listOf(sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.SPAN_EDGE), measure(edgeMissing, 0, Interval.PR))
        // MISSING_P and MISSING_T belong to different intervals (PR and QT)
        // and can never occur together in one measurement.
        // MISSING_T before DISAGREED: the disagreed QRS also sits in a
        // right gap without a T.
        val missingDis = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M, dis = true), sr(Wave.P, 60 * M, 62 * M),
            sr(Wave.QRS, 80 * M, 82 * M), sr(Wave.T, 100 * M, 104 * M))
        assertEquals(unavailable(NoValue.MISSING_T), measure(missingDis, 2, Interval.QT))
        // DISAGREED before NO_LENGTH: the one-sample QRS is disagreed.
        val disShort = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 40 * M, dis = true), sr(Wave.T, 60 * M, 62 * M), sr(Wave.P, 80 * M, 82 * M))
        assertEquals(unavailable(NoValue.DISAGREED), measure(disShort, 2, Interval.QRS))
    }

    @Test
    fun moreNeighbouringPairsOfReasons() {
        // AMBIGUOUS before CUT for QT: two T in the right gap, the first cut.
        val ambiguousCutQt = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 64 * M, cut = true), sr(Wave.T, 70 * M, 74 * M))
        assertEquals(unavailable(NoValue.AMBIGUOUS), measure(ambiguousCutQt, 2, Interval.QT))
        // CUT before SPAN_EDGE for QT: the only T is the last region and cut.
        val cutTail = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 64 * M, cut = true))
        assertEquals(unavailable(NoValue.CUT), measure(cutTail, 2, Interval.QT))
        // SPAN_EDGE before MISSING_T: the QRS is the last region.
        val lastQrs = listOf(sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M), sr(Wave.QRS, 40 * M, 42 * M))
        assertEquals(unavailable(NoValue.SPAN_EDGE), measure(lastQrs, 2, Interval.QT))
        // MISSING_P before DISAGREED: the only left-gap region is a
        // disagreed T.
        val missingDis = listOf(
            sr(Wave.QRS, 0, 2 * M), sr(Wave.T, 20 * M, 24 * M, dis = true),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 62 * M))
        assertEquals(unavailable(NoValue.MISSING_P), measure(missingDis, 2, Interval.PR))
        // A one-sample next QRS: CENTRE is NO_LENGTH.
        val shortNext = listOf(
            sr(Wave.T, 0, 4 * M), sr(Wave.P, 10 * M, 14 * M),
            sr(Wave.QRS, 40 * M, 42 * M), sr(Wave.T, 60 * M, 64 * M),
            sr(Wave.QRS, 120 * M, 120 * M), sr(Wave.P, 140 * M, 144 * M))
        assertEquals(unavailable(NoValue.NO_LENGTH), measure(shortNext, 2, Interval.CENTRE))
    }

    // --- seams: AnnotationState ---------------------------------------------

    private fun paint(vararg runs: Pair<Int, IntRange>): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        for ((cls, range) in runs) for (i in range) a[i] = cls
        return a
    }

    @Test
    fun beatsOfTwoWindowsAreNeverCombined() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(3 to 1000..1050, 2 to 2000..2100, 3 to 3000..3100)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(paint(1 to 1000..1050, 2 to 2000..2100)), 16 * SEC)
        // Window 0 has T 2e9, QRS 4e9..4.2e9 and T 6e9..6.2e9; window 1
        // starts with a P at 8e9. QT of the window-0 beat would be
        // measured if the P of window 1 joined the span; alone the T is
        // the last of the window, so SPAN_EDGE.
        assertEquals(unavailable(NoValue.SPAN_EDGE), st.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.QT))
        // The P of window 1 would give PR if window 0 joined; alone the P
        // is first of the window, so SPAN_EDGE.
        assertEquals(unavailable(NoValue.SPAN_EDGE), st.measureBeat(BeatRef(1, 1, 10_000_000_000L), Interval.PR))
    }

    @Test
    fun seamCentreIsSpanEdgeAlthoughNextWindowHasQrs() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(1 to 1500..1600, 2 to 2000..2100, 3 to 3000..3100)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(paint(2 to 1000..1100)), 16 * SEC)
        // Window 1 has a QRS at 8e9, but the next QRS of the window-0 beat
        // is never taken from another window: SPAN_EDGE.
        assertEquals(unavailable(NoValue.SPAN_EDGE), st.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.CENTRE))
    }

    @Test
    fun measureBeatGivesCutAndDisagreed() {
        // A QRS run that crosses the left edge of the owned span is cut.
        val cut = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(2 to 900..1100)), 10 * SEC)
        assertEquals(unavailable(NoValue.CUT), cut.measureBeat(BeatRef(1, 0, 2_000_000_000L), Interval.QRS))
        // Window 0: P 3e9, QRS 4e9, T 5e9, P 5.4e9, QRS 6e9, T 6.8e9,
        // QRS 7.4e9. Window 1 has only a QRS at 10e9, so the window-0
        // QRS at 6e9 is disagreed by window 1.
        val dis = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(
                paint(1 to 1500..1600, 2 to 2000..2100, 3 to 2500..2600,
                    1 to 2700..2800, 2 to 3000..3100, 3 to 3400..3500, 2 to 3700..3800)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(paint(2 to 2000..2100)), 16 * SEC)
        // QT of the 6e9 beat: no earlier reason applies, the QRS is
        // disagreed, so DISAGREED.
        assertEquals(unavailable(NoValue.DISAGREED), dis.measureBeat(BeatRef(1, 0, 6_000_000_000L), Interval.QT))
    }

    @Test
    fun unanalysedWindowsGiveNotAnalysedWithCoverage() {
        // Pending.
        val pending = AnnotationState.start(1, 0, 10 * SEC)
        assertEquals(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.PENDING),
            pending.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.PR))
        // Rejected.
        val rejected = pending.settle(1, 0, WindowOutcome.Rejected(EcgRejection.MISSING_SAMPLE), 10 * SEC)
        assertEquals(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.REJECTED),
            rejected.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.PR))
        // Failed.
        val failed = pending.settle(1, 0, WindowOutcome.Failed("boom"), 10 * SEC)
        assertEquals(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.FAILED),
            failed.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.PR))
        // Late: settled, but the playhead is more than MAX_RESULT_AGE_NS past.
        val late = pending.settle(1, 0, WindowOutcome.Analysed(IntArray(EcgModel.SAMPLES)),
            10 * SEC + MAX_RESULT_AGE_NS + 1)
        assertEquals(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.LATE),
            late.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.PR))
    }

    @Test
    fun staleRunGivesStaleRunEvenWhenNotAnalysed() {
        val settled = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(3 to 1000..1050, 2 to 2000..2100, 3 to 3000..3100)), 10 * SEC)
        val restarted = settled.restart(2)
        assertEquals(unavailable(NoValue.STALE_RUN), restarted.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.PR))
        // The current run measures normally.
        assertEquals(IntervalValue.Measured(4_000_000_000L, 4_200_000_000L, 200_000_000L),
            settled.measureBeat(BeatRef(1, 0, 4_000_000_000L), Interval.QRS))
    }

    @Test
    fun beatOfSelectsTheRightQrs() {
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(3 to 1000..1050, 1 to 1500..1600, 2 to 2000..2100, 3 to 3000..3100)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(paint(2 to 1000..1100)), 16 * SEC)
        val t0 = WaveRegion(Wave.T, 0, 2_000_000_000L, 2_100_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        val p = WaveRegion(Wave.P, 0, 3_000_000_000L, 3_200_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        val qrs = WaveRegion(Wave.QRS, 0, 4_000_000_000L, 4_200_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        // Window 0's last T lies inside window 1 and disagrees with it.
        val t1 = WaveRegion(Wave.T, 0, 6_000_000_000L, 6_200_000_000L, false, false, CrossCheck.DISAGREED)
        // A QRS gives itself.
        assertEquals(BeatRef(1, 0, 4_000_000_000L), st.beatOf(qrs))
        // A P gives the next QRS after it, same window only (window 1 has
        // a QRS at 8e9; window 0's is the one after the P).
        assertEquals(BeatRef(1, 0, 4_000_000_000L), st.beatOf(p))
        // A T gives the last QRS before it.
        assertEquals(BeatRef(1, 0, 4_000_000_000L), st.beatOf(t1))
        // A T without an earlier QRS: null.
        assertNull(st.beatOf(t0))
        // A region that is not in the state: null.
        assertNull(st.beatOf(WaveRegion(Wave.QRS, 7, 90_000_000_000L, 90_000_002_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)))
    }

    @Test
    fun pWithoutALaterQrsAndTWithoutAnEarlierOne() {
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(1 to 1500..1600, 3 to 3000..3100)), 10 * SEC)
        val p = WaveRegion(Wave.P, 0, 3_000_000_000L, 3_200_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        val t = WaveRegion(Wave.T, 0, 6_000_000_000L, 6_200_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)
        assertNull(st.beatOf(p))
        assertNull(st.beatOf(t))
    }

    // --- reference matching --------------------------------------------------

    private fun matchState() = AnnotationState.start(1, 0, 10 * SEC)
        .settle(1, 0, WindowOutcome.Analysed(paint(2 to 2000..2100)), 10 * SEC)

    private val beat = BeatRef(1, 0, 4_000_000_000L)

    @Test
    fun matchingIsOneToOneWithEndsIncluded() {
        val st = matchState()
        // The model QRS is 4e9..4.2e9.
        val ref = listOf(
            ReferenceWave(Wave.T, 3_000_000_000L, 3_200_000_000L),
            ReferenceWave(Wave.P, 3_600_000_000L, 3_800_000_000L),
            ReferenceWave(Wave.QRS, 4_100_000_000L, 4_300_000_000L),
            ReferenceWave(Wave.T, 4_600_000_000L, 5_000_000_000L),
            ReferenceWave(Wave.P, 5_200_000_000L, 5_400_000_000L))
        // Matched on the ends: 4.1e9 is inside 4e9..4.2e9.
        assertEquals(ReferenceValue.Given(IntervalValue.Measured(3_600_000_000L, 4_100_000_000L, 500_000_000L)),
            st.referenceFor(beat, Interval.PR, ref))
        assertEquals(ReferenceValue.Given(IntervalValue.Measured(4_100_000_000L, 5_000_000_000L, 900_000_000L)),
            st.referenceFor(beat, Interval.QT, ref))
        // Empty reference: NoReference.
        assertEquals(ReferenceValue.NoReference, st.referenceFor(beat, Interval.PR, emptyList()))
        // No overlap: Unmatched.
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(beat, Interval.PR,
            listOf(ReferenceWave(Wave.QRS, 9_000_000_000L, 9_200_000_000L))))
        // One model QRS over two reference QRS: Unmatched.
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(beat, Interval.QRS,
            listOf(ReferenceWave(Wave.QRS, 4_100_000_000L, 4_250_000_000L),
                ReferenceWave(Wave.QRS, 4_150_000_000L, 4_300_000_000L))))
    }

    @Test
    fun matchingShareOneInstantOrOneNs() {
        val st = matchState()
        // The model QRS is 4e9..4.2e9; the reference QRS 4.2e9..4.4e9
        // shares exactly one sample with it, so they match.
        val shared = listOf(
            ReferenceWave(Wave.P, 3_800_000_000L, 4_000_000_000L),
            ReferenceWave(Wave.QRS, 4_200_000_000L, 4_400_000_000L),
            ReferenceWave(Wave.T, 5_000_000_000L, 5_200_000_000L))
        assertEquals(ReferenceValue.Given(IntervalValue.Measured(4_200_000_000L, 4_400_000_000L, 200_000_000L)),
            st.referenceFor(beat, Interval.QRS, shared))
        // With 1 ns between them there is no overlap: Unmatched.
        val gap = listOf(
            ReferenceWave(Wave.P, 3_800_000_000L, 4_000_000_000L),
            ReferenceWave(Wave.QRS, 4_200_000_001L, 4_400_000_000L),
            ReferenceWave(Wave.T, 5_000_000_000L, 5_200_000_000L))
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(beat, Interval.QRS, gap))
    }

    @Test
    fun referenceOfAnEarlierRunBeatIsUnmatched() {
        val st = matchState().restart(2)
            .settle(2, 0, WindowOutcome.Analysed(paint(2 to 2000..2100)), 10 * SEC)
        // Run 2 has the same QRS at 4e9, but the beat names run 1.
        val ref = listOf(
            ReferenceWave(Wave.P, 3_800_000_000L, 4_000_000_000L),
            ReferenceWave(Wave.QRS, 3_900_000_000L, 4_300_000_000L))
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(beat, Interval.QRS, ref))
    }

    @Test
    fun oneReferenceQrsOverTwoModelQrsIsUnmatchedBothWays() {
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(2 to 2000..2100, 2 to 2200..2300)), 10 * SEC)
        val ref = listOf(ReferenceWave(Wave.QRS, 4_100_000_000L, 4_500_000_000L))
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(BeatRef(1, 0, 4_000_000_000L), Interval.QRS, ref))
        assertEquals(ReferenceValue.Unmatched, st.referenceFor(BeatRef(1, 0, 4_400_000_000L), Interval.QRS, ref))
    }

    // --- intervalRows ----------------------------------------------------------

    private fun rowsState() = AnnotationState.start(1, 0, 10 * SEC)
        .settle(1, 0, WindowOutcome.Analysed(paint(3 to 1000..1050, 1 to 1200..1300, 2 to 2000..2100, 3 to 3000..3100)), 10 * SEC)

    @Test
    fun intervalRowsExactTextWithoutReference() {
        // T 2e9..2.1e9, P 2.4e9..2.6e9, QRS 4e9..4.2e9, T 6e9..6.2e9.
        val text = intervalRows("r", rowsState(), emptyList())
        assertEquals(
            "r,0,4000000000,PR,1600000000,,,NO_REFERENCE\n" +
                "r,0,4000000000,QRS,200000000,,,NO_REFERENCE\n" +
                "r,0,4000000000,QT,,SPAN_EDGE,,NO_REFERENCE\n" +
                "r,0,4000000000,CENTRE,,SPAN_EDGE,,NO_REFERENCE\n",
            text)
    }

    @Test
    fun intervalRowsExactTextWithReference() {
        val ref = listOf(
            ReferenceWave(Wave.T, 1_500_000_000L, 1_700_000_000L),
            ReferenceWave(Wave.P, 2_300_000_000L, 2_500_000_000L),
            ReferenceWave(Wave.QRS, 3_900_000_000L, 4_300_000_000L),
            ReferenceWave(Wave.T, 5_900_000_000L, 6_300_000_000L),
            ReferenceWave(Wave.P, 6_500_000_000L, 6_700_000_000L))
        val text = intervalRows("r", rowsState(), ref)
        // Reference PR 3.9e9 - 2.3e9, QRS 0.4e9, QT 6.3e9 - 3.9e9; the
        // reference has no second QRS, so CENTRE is SPAN_EDGE.
        assertEquals(
            "r,0,4000000000,PR,1600000000,,1600000000,\n" +
                "r,0,4000000000,QRS,200000000,,400000000,\n" +
                "r,0,4000000000,QT,,SPAN_EDGE,2400000000,\n" +
                "r,0,4000000000,CENTRE,,SPAN_EDGE,,SPAN_EDGE\n",
            text)
    }
}