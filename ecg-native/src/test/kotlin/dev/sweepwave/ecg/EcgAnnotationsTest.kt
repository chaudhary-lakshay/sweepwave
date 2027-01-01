package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.NS_PER_SECOND
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EcgAnnotationsTest {
    private companion object {
        const val S = 2_000_000L // ns per window sample
        const val SEC = NS_PER_SECOND
    }

    /** Zeros everywhere except [cls] on every range. */
    private fun paint(cls: Int, vararg ranges: IntRange): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        for (r in ranges) for (i in r) a[i] = cls
        return a
    }

    private fun qrs(vararg ranges: IntRange) = paint(2, *ranges)
    private fun tWave(vararg ranges: IntRange) = paint(3, *ranges)

    // --- waveRuns ---

    @Test
    fun waveRunsReal() {
        // Touching classes split; a P directly followed by QRS is two runs.
        val a = IntArray(EcgModel.SAMPLES)
        for (i in 10..19) a[i] = 1
        for (i in 20..24) a[i] = 2 // P directly followed by QRS: two runs
        a[100] = 3 // a single sample
        a[0] = 1
        a[4999] = 3
        assertEquals(
            listOf(
                WaveRun(Wave.P, 0, 0),
                WaveRun(Wave.P, 10, 19),
                WaveRun(Wave.QRS, 20, 24),
                WaveRun(Wave.T, 100, 100),
                WaveRun(Wave.T, 4999, 4999),
            ),
            waveRuns(a)
        )
    }

    @Test
    fun waveRunsAllZeroAndBadInput() {
        assertEquals(emptyList<WaveRun>(), waveRuns(IntArray(EcgModel.SAMPLES)))
        assertThrows(IllegalArgumentException::class.java) { waveRuns(IntArray(EcgModel.SAMPLES - 1)) }
        assertThrows(IllegalArgumentException::class.java) { waveRuns(paint(4, 7..7)) }
        assertThrows(IllegalArgumentException::class.java) { waveRuns(paint(-1, 7..7)) }
    }

    // --- Mapping ---

    @Test
    fun mappingWindow0() {
        val st = AnnotationState.start(1, 0, 10 * SEC)
        val s = st.settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 10 * SEC)
        assertEquals(listOf(WaveRegion(Wave.QRS, 0, 3_000_000_000L, 3_038_000_000L, false, false, CrossCheck.NOT_CROSS_CHECKED)), s.regions)
    }

    @Test
    fun mappingNonZeroStart() {
        val st = AnnotationState.start(1, 1_234_567, 1_234_567 + 10 * SEC)
        val s = st.settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 10 * SEC + 1_234_567)
        assertEquals(1_234_567 + 3_000_000_000L, s.regions.single().onsetNs)
        assertEquals(1_234_567 + 3_038_000_000L, s.regions.single().offsetNs)
    }

    @Test
    fun mappingWindow1Adds6s() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
        val s = st.settle(1, 1, WindowOutcome.Analysed(qrs(1500..1519)), 20 * SEC)
        assertEquals(6 * SEC + 3_000_000_000L, s.regions.single().onsetNs)
        assertEquals(6 * SEC + 3_038_000_000L, s.regions.single().offsetNs)
    }

    // --- Clipping ---

    @Test
    fun clipping() {
        fun one(range: IntRange): List<WaveRegion> =
            AnnotationState.start(1, 0, 10 * SEC).settle(1, 0, WindowOutcome.Analysed(qrs(range)), 10 * SEC).regions
        // 990..1010 clips to 1000..1010, cut start only.
        val a = one(990..1010).single()
        assertEquals(2 * SEC, a.onsetNs)
        assertEquals(1010 * S, a.offsetNs)
        assertTrue(a.cutStart); assertFalse(a.cutEnd); assertTrue(a.uncertain)
        // 3990..4005 clips to 3990..3999, cut end only.
        val b = one(3990..4005).single()
        assertEquals(3990 * S, b.onsetNs)
        assertEquals(3999 * S, b.offsetNs)
        assertFalse(b.cutStart); assertTrue(b.cutEnd)
        // 900..4100 clips at both edges.
        val c = one(900..4100).single()
        assertEquals(2 * SEC, c.onsetNs)
        assertEquals(3999 * S, c.offsetNs)
        assertTrue(c.cutStart && c.cutEnd)
        // Outside the owned span: dropped.
        assertEquals(emptyList<WaveRegion>(), one(0..999))
        assertEquals(emptyList<WaveRegion>(), one(4000..4999))
        // Exactly owned: not cut.
        val d = one(1000..3999).single()
        assertFalse(d.cutStart); assertFalse(d.cutEnd); assertFalse(d.uncertain)
    }

    // --- Seam ---

    @Test
    fun seamGivesTwoCutRegions() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(3975..4025)), 20 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(qrs(975..1025)), 20 * SEC)
        assertEquals(2, st.regions.size)
        val r0 = st.regions[0]
        val r1 = st.regions[1]
        assertEquals(0, r0.window)
        assertEquals(7_950_000_000L, r0.onsetNs)
        assertEquals(3999 * S, r0.offsetNs)
        assertTrue(r0.cutEnd)
        assertEquals(1, r1.window)
        assertEquals(8 * SEC, r1.onsetNs)
        assertEquals(8_050_000_000L, r1.offsetNs)
        assertTrue(r1.cutStart)
        // Never joined, both uncertain, both agreed by the neighbour.
        assertTrue(r0.uncertain && r1.uncertain)
        assertEquals(CrossCheck.AGREED, r0.check)
        assertEquals(CrossCheck.AGREED, r1.check)
    }

    // --- Cross-check ---

    private fun twoWindows(w0: WindowOutcome?, w1: WindowOutcome?, playhead: Long = 20 * SEC): AnnotationState {
        var s = AnnotationState.start(1, 0, 20 * SEC)
        if (w0 != null) s = s.settle(1, 0, w0, playhead)
        if (w1 != null) s = s.settle(1, 1, w1, playhead)
        return s
    }

    @Test
    fun crossCheckAgreedByOneSample() {
        // Region 6.0..6.5 s of window 0; window 1 run starts exactly at 6.5 s.
        val s = twoWindows(WindowOutcome.Analysed(qrs(3000..3250)), WindowOutcome.Analysed(qrs(250..260)))
        assertEquals(CrossCheck.AGREED, s.regions.single { it.window == 0 }.check)
    }

    @Test
    fun crossCheckDisagreed() {
        // One sample short: no overlap.
        val short = twoWindows(WindowOutcome.Analysed(qrs(3000..3250)), WindowOutcome.Analysed(qrs(251..260)))
        assertEquals(CrossCheck.DISAGREED, short.regions.single { it.window == 0 }.check)
        // Same place, different class.
        val other = twoWindows(WindowOutcome.Analysed(qrs(3000..3250)), WindowOutcome.Analysed(tWave(250..260)))
        val region = other.regions.single { it.window == 0 }
        assertEquals(CrossCheck.DISAGREED, region.check)
        assertTrue(region.uncertain)
    }

    @Test
    fun crossCheckOnlyFromAnalysedNeighbour() {
        val region0 = WindowOutcome.Analysed(qrs(3000..3250))
        val pending = twoWindows(region0, null)
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, pending.regions.single().check)
        val rejected = twoWindows(region0, WindowOutcome.Rejected(EcgRejection.FLAT))
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, rejected.regions.single().check)
        val failed = twoWindows(region0, WindowOutcome.Failed("boom"))
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, failed.regions.single().check)
        // A late neighbour: settle window 1 with a playhead that makes it late.
        val late = pending.settle(1, 1, WindowOutcome.Analysed(qrs(250..260)), 100 * SEC)
        assertEquals(Coverage.LATE, late.coverage[2].state)
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, late.regions.single { it.window == 0 }.check)
        // After the pending neighbour settles the status changes.
        val settled = pending.settle(1, 1, WindowOutcome.Analysed(qrs(250..260)), 20 * SEC)
        assertEquals(CrossCheck.AGREED, settled.regions.single { it.window == 0 }.check)
    }

    @Test
    fun crossCheckMiddleAndPartial() {
        // Middle [4 s, 6 s): no neighbour window contains it.
        val mid = twoWindows(WindowOutcome.Analysed(qrs(2000..3000)), WindowOutcome.Analysed(qrs(2000..3000)))
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, mid.regions.single { it.window == 0 }.check)
        // Region 9.9..10.1 s of window 1 lies only partly in window 0's window.
        val part = twoWindows(WindowOutcome.Analysed(qrs(2000..3000)), WindowOutcome.Analysed(qrs(1950..2050)))
        assertEquals(CrossCheck.NOT_CROSS_CHECKED, part.regions.single { it.window == 1 }.check)
        // A neighbour run outside its owned span counts.
        val unowned = twoWindows(
            WindowOutcome.Analysed(qrs(3000..3100)),
            WindowOutcome.Analysed(qrs(50..950)),
        )
        assertEquals(CrossCheck.AGREED, unowned.regions.single { it.window == 0 }.check)
    }

    // --- Coverage ---

    @Test
    fun coverage60s() {
        val st = AnnotationState.start(1, 0, 60 * SEC)
        assertEquals(9, st.windowCount)
        val cov = st.coverage
        assertEquals(11, cov.size)
        assertEquals(CoverageSpan(0, 2 * SEC, Coverage.NOT_COVERED, null, null), cov.first())
        assertEquals(CoverageSpan(56 * SEC, 60 * SEC, Coverage.NOT_COVERED, null, null), cov.last())
        // Owned spans run continuously from 2 s to 56 s, one per window.
        for (k in 0 until 9) {
            assertEquals(CoverageSpan(6 * SEC * k + 2 * SEC, 6 * SEC * k + 8 * SEC, Coverage.PENDING, k, null), cov[k + 1])
        }
        // No gap, no overlap.
        for (i in 0 until cov.size - 1) assertEquals(cov[i].toNs, cov[i + 1].fromNs)
        assertEquals(0L, cov.first().fromNs)
        assertEquals(60 * SEC, cov.last().toNs)
    }

    @Test
    fun coverageSmall() {
        assertEquals(1, AnnotationState.start(1, 0, 10 * SEC).windowCount)
        assertEquals(0, AnnotationState.start(1, 0, 9_999_000_000L).windowCount)
        val none = AnnotationState.start(1, 0, 9_999_000_000L).coverage
        assertEquals(listOf(CoverageSpan(0, 9_999_000_000L, Coverage.NOT_COVERED, null, null)), none)
    }

    @Test
    fun rejectedAndFailedKeepReason() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Rejected(EcgRejection.FLAT), 20 * SEC)
            .settle(1, 1, WindowOutcome.Failed("boom"), 20 * SEC)
        assertEquals(emptyList<WaveRegion>(), st.regions)
        assertEquals(Coverage.REJECTED, st.coverage[1].state)
        assertEquals("FLAT", st.coverage[1].reason)
        assertEquals(Coverage.FAILED, st.coverage[2].state)
        assertEquals("boom", st.coverage[2].reason)
    }

    // --- Settle ---

    @Test
    fun lateBoundary() {
        val good = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 22 * SEC)
        assertEquals(1, good.regions.size)
        assertEquals(Coverage.ANALYSED, good.coverage[1].state)
        // Exactly MAX_RESULT_AGE_NS is not late; 1 ns more is.
        val late = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 22 * SEC + 1)
        assertEquals(emptyList<WaveRegion>(), late.regions)
        assertEquals(Coverage.LATE, late.coverage[1].state)
    }

    @Test
    fun repeatedAndStaleSettlesReturnSameObject() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 20 * SEC)
        assertSame(st, st.settle(1, 0, WindowOutcome.Failed("x"), 20 * SEC))
        assertSame(st, st.settle(1, 0, WindowOutcome.Rejected(EcgRejection.FLAT), 20 * SEC))
        // Stale run: same object, also with a wild index.
        assertSame(st, st.settle(0, 0, WindowOutcome.Failed("x"), 20 * SEC))
        assertSame(st, st.settle(0, 999, WindowOutcome.Failed("x"), 20 * SEC))
        // Wrong index for the current run is refused.
        assertThrows(IllegalArgumentException::class.java) { st.settle(1, 2, WindowOutcome.Failed("x"), 20 * SEC) }
        assertThrows(IllegalArgumentException::class.java) { st.settle(1, -1, WindowOutcome.Failed("x"), 20 * SEC) }
    }

    @Test
    fun settleOrderDoesNotMatter() {
        val a = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(3975..4025)), 20 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(qrs(975..1025)), 20 * SEC)
        val b = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(qrs(975..1025)), 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(3975..4025)), 20 * SEC)
        assertEquals(a.regions, b.regions)
        assertEquals(a.coverage, b.coverage)
    }

    @Test
    fun restartClearsEverything() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 20 * SEC)
            .settle(1, 1, WindowOutcome.Rejected(EcgRejection.FLAT), 20 * SEC)
        val fresh = st.restart(2)
        assertEquals(emptyList<WaveRegion>(), fresh.regions)
        assertTrue(fresh.coverage.all { it.state == Coverage.PENDING || it.state == Coverage.NOT_COVERED })
        // A result of the old run then changes nothing.
        assertSame(fresh, fresh.settle(1, 0, WindowOutcome.Failed("x"), 20 * SEC))
        assertEquals(emptyList<WaveRegion>(), fresh.regions)
        assertThrows(IllegalArgumentException::class.java) { fresh.restart(2) }
    }

    @Test
    fun analysedArrayIsDetached() {
        val classes = qrs(1500..1519)
        val st = AnnotationState.start(1, 0, 10 * SEC).settle(1, 0, WindowOutcome.Analysed(classes), 10 * SEC)
        classes[1500] = 0
        classes[1519] = 0
        assertEquals(1, st.regions.size)
        assertEquals(3_000_000_000L, st.regions.single().onsetNs)
    }

    // --- shown ---

    @Test
    fun shownToggle() {
        val st = AnnotationState.start(1, 0, 20 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(qrs(1500..1519)), 20 * SEC)
        val off = st.shown(false)
        assertEquals(emptyList<WaveRegion>(), off.regions)
        assertEquals(emptyList<CoverageSpan>(), off.coverage)
        val on = st.shown(true)
        assertEquals(st.regions, on.regions)
        assertEquals(st.coverage, on.coverage)
        // The state itself does not change.
        assertEquals(1, st.regions.size)
        assertEquals(Coverage.PENDING, st.coverage[2].state)
    }

    // --- missingBands ---

    private fun traceWith(vararg missing: IntRange): TraceSnapshot {
        val v = DoubleArray(21600) { 0.5 }
        for (r in missing) for (i in r) v[i] = Double.NaN
        return PrerecordedTrace.ecg("a", v, SampleRate(360))
    }

    @Test
    fun missingBands() {
        assertEquals(emptyList<TimeBand>(), missingBands(traceWith()))
        // Samples 10800..10979 of 21600 at 360 Hz: [30.0 s, 30.5 s).
        assertEquals(listOf(TimeBand(30_000_000_000L, 30_500_000_000L)), missingBands(traceWith(10800..10979)))
        // At the start: [0, timeAt(5)) = [0, 13_888_888).
        assertEquals(listOf(TimeBand(0L, 13_888_888L)), missingBands(traceWith(0..4)))
        // At the end: [floor(21590e9/360), 60 s).
        assertEquals(
            listOf(TimeBand(59_972_222_222L, 60_000_000_000L)),
            missingBands(traceWith(21590..21599))
        )
        // Two bands, ascending.
        assertEquals(
            listOf(
                TimeBand(277_777_777L, 305_555_555L),
                TimeBand(1_388_888_888L, 1_416_666_666L),
            ),
            missingBands(traceWith(100..109, 500..509))
        )
    }
}