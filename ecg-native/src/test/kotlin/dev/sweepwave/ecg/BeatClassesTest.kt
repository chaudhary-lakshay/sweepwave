package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [beatClass], [isVpcLike], [beatRows] and the beats CSV, per
 * docs/ecg-beat-demo.md part 2. Every expected value is a hand-written
 * literal. Window fixtures paint a P before and a T after the QRS under
 * test, so the QRS is neither the first nor the last region of a span
 * and no second QRS lies directly beside it (two QRS without a P or T
 * between would be SPLIT_QRS); sample numbers are relative to the
 * window start, one sample is 2 ms.
 */
class BeatClassesTest {
    private companion object {
        const val SEC = NS_PER_SECOND
    }

    /** A window with the given sample ranges painted with the given
     * wave class; everything else is 0. */
    private fun painted(vararg runs: Pair<IntRange, Int>): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        for ((range, wave) in runs) for (i in range) a[i] = wave
        return a
    }

    /** P 1000..1050, QRS 1500..1600 (3.0..3.2 s), T 2000..2100: the QRS
     * duration is measured and the region is eligible. */
    private fun eligibleState(): AnnotationState =
        AnnotationState.start(1, 0, 10 * SEC).settle(
            1, 0,
            WindowOutcome.Analysed(painted(1000..1050 to 1, 1500..1600 to 2, 2000..2100 to 3)),
            10 * SEC)

    private val qrs = BeatRef(1, 0, 3_000_000_000L)

    /** 5000 zeros; the inclusive range [from]..[to] gets [value]. */
    private fun beats(value: Int = 0, from: Int = 0, to: Int = 0): ByteArray {
        val b = ByteArray(EcgModel.SAMPLES)
        for (i in from..to) b[i] = value.toByte()
        return b
    }

    // --- enum and value shape -------------------------------------------------

    @Test
    fun classOrderAndText() {
        // Model output order 0..5 with the lower case text of the document.
        assertEquals(
            listOf("none", "sinus", "vpc", "paced", "fusion", "unknown"),
            BeatClass.entries.map { it.text })
    }

    @Test
    fun isVpcLikeIsOnlyOfVpc() {
        assertTrue(isVpcLike(BeatClassValue.Of(BeatClass.VPC)))
        assertFalse(isVpcLike(BeatClassValue.Of(BeatClass.SINUS)))
        assertFalse(isVpcLike(BeatClassValue.Of(BeatClass.NONE)))
        assertFalse(isVpcLike(BeatClassValue.Tie))
        assertFalse(isVpcLike(BeatClassValue.Unavailable(NoValue.CUT)))
    }

    // --- counting ---------------------------------------------------------------

    @Test
    fun eachClassWinsOverNone() {
        val st = eligibleState()
        for (c in 1..5) {
            assertEquals("class $c",
                BeatClassValue.Of(BeatClass.entries[c]), st.beatClass(qrs, beats(c, 1500, 1600)))
        }
    }

    @Test
    fun noneSamplesAtBothEdgesDoNotOutvote() {
        // 71 none at both edges, 30 VPC in the middle: none is left out.
        val b = beats(0, 1500, 1600)
        for (i in 1535..1564) b[i] = 2
        assertEquals(BeatClassValue.Of(BeatClass.VPC), eligibleState().beatClass(qrs, b))
    }

    @Test
    fun allNoneGivesNone() {
        assertEquals(BeatClassValue.Of(BeatClass.NONE),
            eligibleState().beatClass(qrs, beats(0, 1500, 1600)))
    }

    @Test
    fun oneSingleVpcSampleAmongNoneWins() {
        val b = beats(0, 1500, 1600)
        b[1550] = 2
        assertEquals(BeatClassValue.Of(BeatClass.VPC), eligibleState().beatClass(qrs, b))
    }

    @Test
    fun tieOfTwoClasses() {
        // 50 VPC and 50 FUSION samples in the region: no winner.
        val b = beats(0, 1500, 1600)
        for (i in 1500..1549) b[i] = 2
        for (i in 1550..1599) b[i] = 4
        assertEquals(BeatClassValue.Tie, eligibleState().beatClass(qrs, b))
    }

    @Test
    fun tieWithNoneOnlyIsNoTie() {
        // A tie of none counts as nothing: one VPC sample and 100 none is
        // Of(VPC), and all none is Of(NONE), never Tie.
        val b = beats(0, 1500, 1600)
        b[1500] = 2
        assertEquals(BeatClassValue.Of(BeatClass.VPC), eligibleState().beatClass(qrs, b))
        assertEquals(BeatClassValue.Of(BeatClass.NONE), eligibleState().beatClass(qrs, beats(0, 1500, 1600)))
    }

    @Test
    fun aClassOutsideTheRegionIsIgnored() {
        // One VPC sample before and one after the region; inside only
        // sinus.
        val b = beats(1, 1500, 1600)
        b[1499] = 2
        b[1601] = 2
        assertEquals(BeatClassValue.Of(BeatClass.SINUS), eligibleState().beatClass(qrs, b))
    }

    // --- eligibility, through the QRS duration ----------------------------------

    @Test
    fun staleRunIsUnavailable() {
        assertEquals(BeatClassValue.Unavailable(NoValue.STALE_RUN),
            eligibleState().beatClass(BeatRef(0, 0, 3_000_000_000L), beats()))
    }

    @Test
    fun pendingAndRejectedWindowsAreNotAnalysed() {
        val pending = AnnotationState.start(1, 0, 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.PENDING),
            pending.beatClass(BeatRef(1, 0, 3_000_000_000L), beats()))
        val rejected = pending.settle(1, 0, WindowOutcome.Rejected(EcgRejection.MOTION), 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.REJECTED),
            rejected.beatClass(BeatRef(1, 0, 0L), beats()))
    }

    @Test
    fun cutRegionIsUnavailable() {
        // QRS 900..1600 reaches before the owned edge and is clipped to
        // the sample 1000; the region is cut.
        val a = painted(850..890 to 1, 900..1600 to 2, 2000..2100 to 3)
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.CUT),
            st.beatClass(BeatRef(1, 0, 2_000_000_000L), beats()))
    }

    @Test
    fun spanEdgeRegionIsUnavailable() {
        // The only region of the span: first and last at once.
        val a = painted(1500..1600 to 2)
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.SPAN_EDGE),
            st.beatClass(BeatRef(1, 0, 3_000_000_000L), beats()))
    }

    @Test
    fun disagreedRegionIsUnavailable() {
        // Window 0: P 3450..3460, QRS 3500..3600 (7.0..7.2 s), T
        // 3650..3700. Window 1 (start 6 s) is ANALYSED and contains the
        // whole region, but its own runs have no QRS at its samples
        // 500..600, so the cross-check disagrees.
        val w0 = painted(3450..3460 to 1, 3500..3600 to 2, 3650..3700 to 3)
        val w1 = painted(1000..1050 to 1, 1500..1600 to 2, 2000..2100 to 3)
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(w0), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(w1), 16 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.DISAGREED),
            st.beatClass(BeatRef(1, 0, 7_000_000_000L), beats()))
    }

    @Test
    fun singleSampleRegionHasNoLength() {
        // One QRS sample: onset equals offset.
        val a = painted(1480..1489 to 1, 1500..1500 to 2, 1501..1510 to 3)
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.NO_LENGTH),
            st.beatClass(BeatRef(1, 0, 3_000_000_000L), beats()))
    }

    @Test
    fun splitQrsComesThroughStateOverlapThroughMeasure() {
        // Two QRS runs with class 0 between them and no P or T: the state
        // holds both as QRS regions, so SPLIT_QRS is reachable through
        // beatClass (samples 1500..1560 and 1650..1700: 3.0..3.12 s and
        // 3.3..3.4 s).
        val a = painted(1500..1560 to 2, 1650..1700 to 2)
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        assertEquals(BeatClassValue.Unavailable(NoValue.SPLIT_QRS),
            st.beatClass(BeatRef(1, 0, 3_000_000_000L), beats()))
        assertEquals(BeatClassValue.Unavailable(NoValue.SPLIT_QRS),
            st.beatClass(BeatRef(1, 0, 3_300_000_000L), beats()))
        // OVERLAP cannot arise from an AnnotationState: its regions are
        // disjoint maximal runs of one window; measure answers it for a
        // hand-built span.
        val overlap = listOf(
            SpanRegion(Wave.QRS, 0, 600, false, false),
            SpanRegion(Wave.T, 400, 1_000, false, false))
        assertEquals(IntervalValue.Unavailable(NoValue.OVERLAP),
            measure(overlap, 0, Interval.QRS))
    }

    // --- second window -----------------------------------------------------------

    @Test
    fun theSecondWindowMapsTheSamplesOfItsOwnArray() {
        // Both windows: P 2450..2470, QRS 2500..2600, T 2650..2750. The
        // QRS of window 0 is at record time 5.0..5.2 s and of window 1
        // (start 6 s) at 11.0..11.2 s, so neither region is cross-checked
        // and both are eligible.
        val w = painted(2450..2470 to 1, 2500..2600 to 2, 2650..2750 to 3)
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(w), 10 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(w), 16 * SEC)
        // The array of window 1 paints FUSION at its own samples
        // 2500..2600, the same positions the array of window 0 leaves
        // none.
        val b = beats(0)
        for (i in 2500..2600) b[i] = 4
        assertEquals(BeatClassValue.Of(BeatClass.FUSION),
            st.beatClass(BeatRef(1, 1, 11_000_000_000L), b))
        assertEquals(BeatClassValue.Of(BeatClass.NONE),
            st.beatClass(BeatRef(1, 0, 5_000_000_000L), beats()))
    }

    // --- refusals ------------------------------------------------------------------

    @Test
    fun wrongSizeAndBadBytesAreRefused() {
        val st = eligibleState()
        // A wrong size.
        assertThrows(IllegalArgumentException::class.java) { st.beatClass(qrs, ByteArray(4_999)) }
        // A value above 5.
        val above = beats()
        above[10] = 6
        assertThrows(IllegalArgumentException::class.java) { st.beatClass(qrs, above) }
        // A negative byte.
        val negative = beats()
        negative[10] = -1
        assertThrows(IllegalArgumentException::class.java) { st.beatClass(qrs, negative) }
    }

    // --- CSV rows --------------------------------------------------------------------

    @Test
    fun beatsHeader() {
        assertEquals("id,window,qrs_onset_ns,class,reason", BEATS_HEADER)
    }

    @Test
    fun beatRowsExactText() {
        // P 1000..1050, QRS 1500..1600 (eligible, VPC), T 2000..2100 and
        // a last QRS 3000..3100 (SPAN_EDGE). The rows follow the order
        // of the regions file: by onset.
        val a = painted(1000..1050 to 1, 1500..1600 to 2, 2000..2100 to 3, 3000..3100 to 2)
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(a), 10 * SEC)
        val b = beats(0)
        for (i in 1500..1600) b[i] = 2
        assertEquals(
            "r,0,3000000000,vpc,\n" +
                "r,0,6000000000,,SPAN_EDGE\n",
            beatRows("r", st) { b })
    }

    @Test
    fun beatRowsRefusesAWindowWithoutAnArray() {
        // A window without an array has no regions; if it has one, this
        // refuses.
        assertThrows(IllegalArgumentException::class.java) {
            beatRows("r", eligibleState()) { null }
        }
        // A state without regions needs no array.
        val empty = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(IntArray(EcgModel.SAMPLES)), 10 * SEC)
        assertEquals("", beatRows("r", empty) { null })
    }
}