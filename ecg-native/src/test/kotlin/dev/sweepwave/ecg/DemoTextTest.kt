package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.MAX_RESULT_AGE_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoTextTest {
    private companion object {
        const val SEC = NS_PER_SECOND
    }

    /** Paints window classes into a zeroed class array of one window. */
    private fun paint(vararg runs: Pair<Int, IntRange>): IntArray {
        val a = IntArray(EcgModel.SAMPLES)
        for ((cls, range) in runs) for (i in range) a[i] = cls
        return a
    }

    /** One beat: T 2..2.1, P 3..3.2, QRS 4..4.2, T 6..6.2, P 7.4..7.5 s, window 0 only. */
    private fun beatState() = AnnotationState.start(1, 0, 10 * SEC)
        .settle(1, 0, WindowOutcome.Analysed(paint(
            3 to 1000..1050, 1 to 1500..1600, 2 to 2000..2100, 3 to 3000..3100, 1 to 3700..3750)), 10 * SEC)
    private val beat = BeatRef(1, 0, 4_000_000_000L)

    /** A whole reference around the model beat, with a next QRS at 8..8.05 s
     * and a T at 8.3..8.5 s behind it. */
    private val fullReference = listOf(
        ReferenceWave(Wave.T, 3_500_000_000L, 3_600_000_000L),
        ReferenceWave(Wave.P, 3_900_000_000L, 3_950_000_000L),
        ReferenceWave(Wave.QRS, 4_100_000_000L, 4_150_000_000L),
        ReferenceWave(Wave.T, 6_100_000_000L, 6_200_000_000L),
        ReferenceWave(Wave.QRS, 8_000_000_000L, 8_050_000_000L),
        ReferenceWave(Wave.T, 8_300_000_000L, 8_500_000_000L))

    @Test
    fun disclaimer() {
        assertEquals(
            "RESEARCH DEMO, NOT FOR DIAGNOSIS. Prerecorded public ECG. Model output, may be wrong. " +
                "The signal gate and event stitching FAILED their acceptance tests.",
            DISCLAIMER
        )
    }

    @Test
    fun secondsText() {
        assertEquals("0.000 s", seconds(0))
        assertEquals("1.364 s", seconds(1_364_000_000L))
        assertEquals("0.000 s", seconds(499_999L))
        assertEquals("0.001 s", seconds(500_000L))
        // Rounding is half up.
        assertEquals("2.000 s", seconds(1_999_999_500L))
        assertThrows(IllegalArgumentException::class.java) { seconds(-1) }
    }

    @Test
    fun coverageStateTexts() {
        assertEquals("NOT COVERED", coverageText(CoverageSpan(0, 1, Coverage.NOT_COVERED, null, null)))
        assertEquals("PENDING", coverageText(CoverageSpan(0, 1, Coverage.PENDING, 0, null)))
        assertEquals("ANALYSED", coverageText(CoverageSpan(0, 1, Coverage.ANALYSED, 0, null)))
        assertEquals("REJECTED MISSING_SAMPLE", coverageText(CoverageSpan(0, 1, Coverage.REJECTED, 0, "MISSING_SAMPLE")))
        assertEquals("FAILED INFERENCE_FAILED", coverageText(CoverageSpan(0, 1, Coverage.FAILED, 0, "INFERENCE_FAILED")))
        assertEquals("LATE", coverageText(CoverageSpan(0, 1, Coverage.LATE, 0, null)))
    }

    @Test
    fun checkStatusTexts() {
        assertEquals("agreed with the neighbouring window", checkText(CrossCheck.AGREED))
        assertEquals("disagreed with the neighbouring window", checkText(CrossCheck.DISAGREED))
        assertEquals("not cross-checked", checkText(CrossCheck.NOT_CROSS_CHECKED))
    }

    @Test
    fun regionTexts() {
        assertEquals(
            "P region, model output, unvalidated\nonset 1.364 s, offset 1.458 s\nagreed with the neighbouring window",
            regionText(WaveRegion(Wave.P, 0, 1_364_000_000L, 1_458_000_000L, false, false, CrossCheck.AGREED))
        )
        assertEquals(
            "QRS region, model output, unvalidated\nonset cut at 2.000 s, offset 2.100 s\nUNCERTAIN: not cross-checked",
            regionText(WaveRegion(Wave.QRS, 1, 2_000_000_000L, 2_100_000_000L, true, false, CrossCheck.NOT_CROSS_CHECKED))
        )
        assertEquals(
            "T region, model output, unvalidated\nonset 7.900 s, offset cut at 7.998 s\nUNCERTAIN: not cross-checked",
            regionText(WaveRegion(Wave.T, 2, 7_900_000_000L, 7_998_000_000L, false, true, CrossCheck.NOT_CROSS_CHECKED))
        )
        // Uncertain regions carry the prefix on the third line.
        assertEquals(
            "P region, model output, unvalidated\nonset 1.364 s, offset 1.458 s\nUNCERTAIN: disagreed with the neighbouring window",
            regionText(WaveRegion(Wave.P, 0, 1_364_000_000L, 1_458_000_000L, false, false, CrossCheck.DISAGREED))
        )
    }

    @Test
    fun regionsCsvText() {
        val csv = regionsCsv("AAA", listOf(
            WaveRegion(Wave.P, 0, 1_364_000_000L, 1_458_000_000L, false, false, CrossCheck.AGREED),
            WaveRegion(Wave.QRS, 1, 2_000_000_000L, 2_002_000_000L, true, false, CrossCheck.NOT_CROSS_CHECKED),
        ))
        assertEquals(
            "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n" +
                "AAA,0,P,1364000000,1458000000,false,false,AGREED\n" +
                "AAA,1,QRS,2000000000,2002000000,true,false,NOT_CROSS_CHECKED\n",
            csv
        )
        assertEquals("id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n", regionsCsv("AAA", emptyList()))
    }

    @Test
    fun reasonTexts() {
        assertEquals("earlier run", reasonText(IntervalValue.Unavailable(NoValue.STALE_RUN)))
        assertEquals("not analysed NOT_COVERED",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.NOT_COVERED)))
        assertEquals("not analysed PENDING",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.PENDING)))
        assertEquals("not analysed ANALYSED",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.ANALYSED)))
        assertEquals("not analysed REJECTED",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.REJECTED)))
        assertEquals("not analysed FAILED",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.FAILED)))
        assertEquals("not analysed LATE",
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED, Coverage.LATE)))
        assertEquals("regions overlap", reasonText(IntervalValue.Unavailable(NoValue.OVERLAP)))
        assertEquals("QRS may be split", reasonText(IntervalValue.Unavailable(NoValue.SPLIT_QRS)))
        assertEquals("ambiguous waves", reasonText(IntervalValue.Unavailable(NoValue.AMBIGUOUS)))
        assertEquals("cut at window edge", reasonText(IntervalValue.Unavailable(NoValue.CUT)))
        assertEquals("near window edge", reasonText(IntervalValue.Unavailable(NoValue.SPAN_EDGE)))
        assertEquals("no P found", reasonText(IntervalValue.Unavailable(NoValue.MISSING_P)))
        assertEquals("no T found", reasonText(IntervalValue.Unavailable(NoValue.MISSING_T)))
        assertEquals("neighbour disagrees", reasonText(IntervalValue.Unavailable(NoValue.DISAGREED)))
        assertEquals("one-sample wave", reasonText(IntervalValue.Unavailable(NoValue.NO_LENGTH)))
        // NOT_ANALYSED refuses a null coverage.
        assertThrows(IllegalArgumentException::class.java) {
            reasonText(IntervalValue.Unavailable(NoValue.NOT_ANALYSED))
        }
    }

    @Test
    fun msTextRoundsHalfUp() {
        assertEquals("0 ms", msText(0))
        assertEquals("208 ms", msText(208_000_000L))
        // Half up: 0.5 ms is 1 ms, 1.5 ms is 2 ms.
        assertEquals("1 ms", msText(500_000L))
        assertEquals("1 ms", msText(1_499_999L))
        assertEquals("2 ms", msText(1_500_000L))
        assertThrows(IllegalArgumentException::class.java) { msText(-1) }
    }

    @Test
    fun intervalNames() {
        assertEquals("PR", intervalName(Interval.PR))
        assertEquals("QRS duration", intervalName(Interval.QRS))
        assertEquals("QT", intervalName(Interval.QT))
        assertEquals("QRS centre to centre", intervalName(Interval.CENTRE))
    }

    @Test
    fun beatTextWithValuesAndReference() {
        assertEquals(
            "PR: 1000 ms | reference (LUDB): 200 ms\n" +
                "QRS duration: 200 ms | reference (LUDB): 50 ms\n" +
                "QT: 2200 ms | reference (LUDB): 2100 ms\n" +
                "QRS centre to centre: unavailable, near window edge | reference (LUDB): 3900 ms",
            beatText(beatState(), beat, fullReference)
        )
    }

    @Test
    fun beatTextWithoutReference() {
        assertEquals(
            "PR: 1000 ms | no reference\n" +
                "QRS duration: 200 ms | no reference\n" +
                "QT: 2200 ms | no reference\n" +
                "QRS centre to centre: unavailable, near window edge | no reference",
            beatText(beatState(), beat, emptyList())
        )
    }

    @Test
    fun beatTextUnmatched() {
        // A reference QRS that does not overlap the model QRS.
        val ref = listOf(ReferenceWave(Wave.QRS, 5_000_000_000L, 5_100_000_000L))
        assertEquals(
            "PR: 1000 ms | reference (LUDB): none, no match\n" +
                "QRS duration: 200 ms | reference (LUDB): none, no match\n" +
                "QT: 2200 ms | reference (LUDB): none, no match\n" +
                "QRS centre to centre: unavailable, near window edge | reference (LUDB): none, no match",
            beatText(beatState(), beat, ref)
        )
    }

    @Test
    fun beatTextUnavailableOnBothSides() {
        // Model side: two QRS regions with nothing between them, both SPLIT_QRS.
        val split = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(2 to 2000..2100, 2 to 2150..2250)), 10 * SEC)
        assertEquals(
            "PR: unavailable, QRS may be split | no reference\n" +
                "QRS duration: unavailable, QRS may be split | no reference\n" +
                "QT: unavailable, QRS may be split | no reference\n" +
                "QRS centre to centre: unavailable, QRS may be split | no reference",
            beatText(split, BeatRef(1, 0, 4_000_000_000L), emptyList())
        )
        // Reference side: no T before the reference T and no next reference QRS,
        // so QT and CENTRE are SPAN_EDGE.
        val ref = listOf(
            ReferenceWave(Wave.T, 3_500_000_000L, 3_600_000_000L),
            ReferenceWave(Wave.P, 3_900_000_000L, 3_950_000_000L),
            ReferenceWave(Wave.QRS, 4_100_000_000L, 4_150_000_000L),
            ReferenceWave(Wave.T, 6_100_000_000L, 6_200_000_000L))
        assertEquals(
            "PR: 1000 ms | reference (LUDB): 200 ms\n" +
                "QRS duration: 200 ms | reference (LUDB): 50 ms\n" +
                "QT: 2200 ms | reference (LUDB): none, SPAN_EDGE\n" +
                "QRS centre to centre: unavailable, near window edge | reference (LUDB): none, SPAN_EDGE",
            beatText(beatState(), beat, ref)
        )
    }

    @Test
    fun beatTextAlwaysHasFourLines() {
        val split = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(paint(2 to 2000..2100, 2 to 2150..2250)), 10 * SEC)
        val stale = beatState().restart(2)
        for (text in listOf(
            beatText(beatState(), beat, fullReference),
            beatText(beatState(), beat, emptyList()),
            beatText(beatState(), beat, listOf(ReferenceWave(Wave.QRS, 5_000_000_000L, 5_100_000_000L))),
            beatText(split, BeatRef(1, 0, 4_000_000_000L), emptyList()),
            beatText(stale, beat, emptyList()),
        )) {
            assertEquals(4, text.split("\n").size)
        }
    }

    @Test
    fun noBeatTexts() {
        assertEquals("no QRS for this P in its window, nothing measured",
            noBeatText(WaveRegion(Wave.P, 0, 3 * SEC, 3_200_000_000L, false, false, CrossCheck.AGREED)))
        assertEquals("no QRS for this QRS in its window, nothing measured",
            noBeatText(WaveRegion(Wave.QRS, 0, 4 * SEC, 4_200_000_000L, false, false, CrossCheck.AGREED)))
        assertEquals("no QRS for this T in its window, nothing measured",
            noBeatText(WaveRegion(Wave.T, 0, 6 * SEC, 6_200_000_000L, false, false, CrossCheck.AGREED)))
    }

    @Test
    fun emptyTapTexts() {
        // firstNs 1 s, endNs 21 s: w0 owned [3,9) s, w1 owned [9,15) s.
        val base = AnnotationState.start(1, SEC, 21 * SEC)
        assertEquals("no region", emptyTapText(base, null))
        assertEquals("no region", emptyTapText(base, 0))
        assertEquals("no region", emptyTapText(base, 21 * SEC))
        assertEquals("nothing measured here: NOT COVERED", emptyTapText(base, 2 * SEC))
        // Pending window.
        assertEquals("nothing measured here: PENDING", emptyTapText(base, 3 * SEC))
        // Both ends of a span: the first and the last instant of the span.
        val st = base.settle(1, 0, WindowOutcome.Analysed(paint(2 to 2000..2100)), 10 * SEC)
            .settle(1, 1, WindowOutcome.Rejected(EcgRejection.MOTION), 16 * SEC)
        assertEquals("no region here", emptyTapText(st, 3 * SEC))
        assertEquals("no region here", emptyTapText(st, 9 * SEC - 1))
        assertEquals("nothing measured here: REJECTED MOTION", emptyTapText(st, 9 * SEC))
        assertEquals("nothing measured here: NOT COVERED", emptyTapText(st, 15 * SEC))
        // Failed and late.
        val failed = base.settle(1, 0, WindowOutcome.Failed("boom"), 10 * SEC)
        assertEquals("nothing measured here: FAILED boom", emptyTapText(failed, 3 * SEC))
        val late = base.settle(1, 0, WindowOutcome.Analysed(IntArray(EcgModel.SAMPLES)),
            11 * SEC + MAX_RESULT_AGE_NS + 1)
        assertEquals("nothing measured here: LATE", emptyTapText(late, 3 * SEC))
    }

    @Test
    fun intervalsCsvText() {
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(
                paint(3 to 1000..1050, 1 to 1200..1300, 2 to 2000..2100, 3 to 3000..3100,
                    1 to 3700..3750)), 10 * SEC)
        assertEquals(
            "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason\n" +
                "AAA,0,4000000000,PR,1600000000,,,NO_REFERENCE\n" +
                "AAA,0,4000000000,QRS,200000000,,,NO_REFERENCE\n" +
                "AAA,0,4000000000,QT,2200000000,,,NO_REFERENCE\n" +
                "AAA,0,4000000000,CENTRE,,SPAN_EDGE,,NO_REFERENCE\n",
            intervalsCsv("AAA", st, emptyList())
        )
    }

    @Test
    fun beatLinesStayWithin95Characters() {
        // The model side over every reason and every coverage; the reference
        // side over every outcome, with the largest realistic texts.
        val models = ArrayList<String>()
        for (r in NoValue.entries) {
            if (r == NoValue.NOT_ANALYSED) {
                for (c in listOf(Coverage.NOT_COVERED, Coverage.PENDING, Coverage.ANALYSED, Coverage.LATE,
                        Coverage.REJECTED, Coverage.FAILED))
                    models += "unavailable, " + reasonText(IntervalValue.Unavailable(r, c))
            } else {
                models += "unavailable, " + reasonText(IntervalValue.Unavailable(r))
            }
        }
        // STALE_RUN and NOT_ANALYSED cannot occur in the reference.
        val refs = listOf(
            "no reference",
            "reference (LUDB): 3900 ms",
            "reference (LUDB): none, no match",
        ) + listOf(
            NoValue.OVERLAP, NoValue.SPLIT_QRS, NoValue.AMBIGUOUS, NoValue.CUT,
            NoValue.SPAN_EDGE, NoValue.MISSING_P, NoValue.MISSING_T, NoValue.NO_LENGTH,
        ).map { "reference (LUDB): none, " + it.name }
        for (interval in Interval.entries) for (m in models) for (rf in refs) {
            val line = intervalName(interval) + ": " + m + " | " + rf
            assertTrue("line too long: $line", line.length <= 95)
        }
    }
}