package dev.sweepwave.ecg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DemoTextTest {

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
}