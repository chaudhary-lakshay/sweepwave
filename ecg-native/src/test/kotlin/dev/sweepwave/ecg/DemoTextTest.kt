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

    // --- QRS rate and timing change texts ------------------------------------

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

    /** Window 1 (start 6 s) of a 16 s record with the rhythm at window
     * time 2500, 3500, 4500, 5500 and 6500 ms: four 1 s intervals of
     * window 1. */
    private fun rateRhythmState(): AnnotationState =
        AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(rhythm(2500, 3500, 4500, 5500, 6500)), 16 * SEC)

    @Test
    fun rateTexts() {
        assertEquals("84.5 per minute",
            rateText(RateValue.Rate(0, listOf(1_000_000_000L), 1_000_000_000L, 84_471)))
        // Half up: 84.450 is 84.5, 84.449 is 84.4.
        assertEquals("84.5 per minute",
            rateText(RateValue.Rate(0, listOf(1_000_000_000L), 1_000_000_000L, 84_450)))
        assertEquals("84.4 per minute",
            rateText(RateValue.Rate(0, listOf(1_000_000_000L), 1_000_000_000L, 84_449)))
        // The largest realistic rate: 999 intervals over 3 s.
        assertEquals("19980.0 per minute",
            rateText(RateValue.Rate(0, List(999) { 3_003_003L }, 3_000_000_000L, 19_980_000)))
        assertEquals("earlier run", rateText(RateValue.NoRateValue(NoRate.STALE_RUN)))
        assertEquals("not analysed PENDING",
            rateText(RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING)))
        assertEquals("too few intervals",
            rateText(RateValue.NoRateValue(NoRate.TOO_FEW, null, 0, 2, 2_000_000_000L)))
        assertEquals("too little covered",
            rateText(RateValue.NoRateValue(NoRate.LOW_COVERAGE, null, 0, 3, 2_999_000_000L)))
        assertEquals("older than 12 s", rateText(RateValue.NoRateValue(NoRate.STALE, null, 0)))
    }

    @Test
    fun bandRateTexts() {
        assertEquals("QRS rate 84.5/min",
            bandRateText(RateValue.Rate(0, listOf(1_000_000_000L), 1_000_000_000L, 84_471)))
        assertEquals("no QRS rate: too few intervals",
            bandRateText(RateValue.NoRateValue(NoRate.TOO_FEW, null, 0, 2, 2_000_000_000L)))
        assertEquals("no QRS rate: older than 12 s",
            bandRateText(RateValue.NoRateValue(NoRate.STALE, null, 0)))
    }

    @Test
    fun latestRateTextsWithSpan() {
        assertEquals(
            "QRS rate (model, 8 to 14 s): 60.0 per minute, 4 intervals, 4.0 of 6.0 s covered",
            latestRateText(rateRhythmState(), 10 * SEC))
        // Without a settled window.
        assertEquals("QRS rate (model): unavailable, not analysed PENDING",
            latestRateText(AnnotationState.start(1, 0, 16 * SEC), 10 * SEC))
        // A settled window without a rate: span, then the reason.
        val tooFew = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500)), 10 * SEC)
        assertEquals("QRS rate (model, 2 to 8 s): unavailable, too few intervals",
            latestRateText(tooFew, 10 * SEC))
    }

    @Test
    fun latestRateTextSpanWithoutWholeSeconds() {
        // firstNs 0.5 s: the owned span of window 0 is 2.5 s to 8.5 s.
        val st = AnnotationState.start(1, 500_000_000L, 16_500_000_000L)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500)), 10 * SEC)
        assertEquals("QRS rate (model, 2.500 to 8.500 s): unavailable, too few intervals",
            latestRateText(st, 10 * SEC))
    }

    @Test
    fun spreadTexts() {
        // Centres 2500, 2900, 3300, 3700, 4100, 4500, 4900, 5300, 5700,
        // 6100, 6500, 7100 ms: ten intervals of 400 ms and one of 600 ms,
        // ten pairs. Mean change = sum of |difference| over the pairs:
        // one difference of 200 ms, nine of 0: 20 ms. Min 400, median 400,
        // max 600.
        val st = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(
                rhythm(2500, 2900, 3300, 3700, 4100, 4500, 4900, 5300, 5700, 6100, 6500, 7100)), 10 * SEC)
        assertEquals(
            "QRS centre timing change (not HRV): 20 ms mean, intervals 400 to 600, " +
                "median 400 ms, 11 intervals, 10 pairs",
            spreadText(st))
        // Below 10 pairs: unavailable with the pair count.
        val tooFew = AnnotationState.start(1, 0, 10 * SEC)
            .settle(1, 0, WindowOutcome.Analysed(rhythm(2500, 3500, 4500)), 10 * SEC)
        assertEquals("QRS centre timing change (not HRV): unavailable, 1 of 10 pairs",
            spreadText(tooFew))
    }

    @Test
    fun rateCheckTextIsExact() {
        assertEquals(
            "The accuracy check of the QRS rate failed (limit B3). Experimental, not for diagnosis.",
            RATE_CHECK_TEXT)
    }

    @Test
    fun rateInfoTextCombinesThreeLines() {
        assertEquals(
            "QRS rate (model, 8 to 14 s): 60.0 per minute, 4 intervals, 4.0 of 6.0 s covered\n" +
                "QRS centre timing change (not HRV): unavailable, 3 of 10 pairs\n" + RATE_CHECK_TEXT,
            rateInfoText(rateRhythmState(), 10 * SEC))
        // Without a settled window and without any interval.
        assertEquals(
            "QRS rate (model): unavailable, not analysed PENDING\n" +
                "QRS centre timing change (not HRV): unavailable, 0 of 10 pairs\n" + RATE_CHECK_TEXT,
            rateInfoText(AnnotationState.start(1, 0, 16 * SEC), 10 * SEC))
    }

    @Test
    fun bandTextsCarryTheWindowRate() {
        val st = rateRhythmState() // Window 1 (start 6 s) ANALYSED, window 0 PENDING.
        assertEquals("ANALYSED, QRS rate 60.0/min",
            bandText(CoverageSpan(8 * SEC, 14 * SEC, Coverage.ANALYSED, 1, null), st))
        // Not ANALYSED: the coverage text alone.
        assertEquals("PENDING", bandText(CoverageSpan(2 * SEC, 8 * SEC, Coverage.PENDING, 0, null), st))
        assertEquals("NOT COVERED", bandText(CoverageSpan(14 * SEC, 16 * SEC, Coverage.NOT_COVERED, null, null), st))
        // An ANALYSED span without a window carries no rate.
        assertEquals("ANALYSED",
            bandText(CoverageSpan(0 * SEC, 1 * SEC, Coverage.ANALYSED, null, null), st))
    }

    @Test
    fun ratesAndSpreadCsvText() {
        val st = rateRhythmState()
        assertEquals(
            "id,window,state,intervals,covered_ns,rate_mpm,reason\n" +
                "r,0,PENDING,,,,NOT_ANALYSED\n" +
                "r,1,ANALYSED,4,4000000000,60000,\n",
            ratesCsv("r", st))
        assertEquals(
            "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason\n" +
                "r,4,3,,1000000000,1000000000,1000000000,TOO_FEW_PAIRS\n",
            spreadCsv("r", st))
    }

    @Test
    fun rateAndSpreadLinesStayWithin110Characters() {
        // One dense window: QRS samples i..i+1 and T samples i+4..i+5 for
        // i = 1012..3982 step 10, a P at 1004..1005, window 1 of a 16 s
        // record only: 298 QRS, so 297 intervals of 20 ms and 296 pairs,
        // covered 5.94 s. Window 0 stays PENDING, so nothing is
        // cross-checked.
        val w1 = IntArray(EcgModel.SAMPLES)
        for (i in 1012..3982 step 10) {
            w1[i] = 2; w1[i + 1] = 2
            w1[i + 4] = 3; w1[i + 5] = 3
        }
        w1[1004] = 1; w1[1005] = 1
        val st = AnnotationState.start(1, 0, 16 * SEC)
            .settle(1, 1, WindowOutcome.Analysed(w1), 16 * SEC)
        val rateLine = latestRateText(st, 16 * SEC)
        val spreadLine = spreadText(st)
        assertEquals(
            "QRS rate (model, 8 to 14 s): 3000.0 per minute, 297 intervals, 5.9 of 6.0 s covered",
            rateLine)
        assertEquals(
            "QRS centre timing change (not HRV): 0 ms mean, intervals 20 to 20, " +
                "median 20 ms, 297 intervals, 296 pairs",
            spreadLine)
        assertTrue("rate line too long: $rateLine", rateLine.length <= 110)
        assertTrue("spread line too long: $spreadLine", spreadLine.length <= 110)
    }
}