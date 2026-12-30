package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import org.junit.Assert.*
import org.junit.Test

class AmplitudeChallengeTest {
    private fun reject(block: () -> Unit) {
        try { block(); fail("expected rejection") } catch (_: IllegalArgumentException) {}
    }

    private fun sample(seq: Long, ns: Long, value: Double, quality: SampleQuality = SampleQuality.VALID) =
        GeneratedSample(seq, ns, value, quality)

    // Hand-built list with a nonzero first timestamp: t0 = 5 s, window = 2 s
    // (edge at 7 s), limit = 1.5 mV.
    private val t0 = 5_000_000_000L
    private val samples = listOf(
        sample(0, t0, 0.5),                                     // in band
        sample(1, t0 + 200_000_000L, 2.0),                      // above the limit
        sample(2, t0 + 400_000_000L, -2.0),                     // below the limit
        sample(3, t0 + 600_000_000L, 1.5),                      // exactly +limit: in band
        sample(4, t0 + 800_000_000L, -1.5),                     // exactly -limit: in band
        sample(5, t0 + 1_000_000_000L, Double.NaN, SampleQuality.MISSING), // missing in window
        sample(6, t0 + 1_200_000_000L, Double.POSITIVE_INFINITY),          // VALID but non-finite: missing
        sample(7, t0 + 1_400_000_000L, 50.0, SampleQuality.SATURATED),     // non-VALID in window: missing
        sample(8, t0 + 2_000_000_000L, 0.9),                    // exactly on the window edge: in band
        sample(9, t0 + 2_100_000_000L, 99.0),                   // large value after the window: off window
        sample(10, t0 + 2_200_000_000L, Double.NaN, SampleQuality.MISSING), // missing after the window
        sample(11, t0 + 2_300_000_000L, 70.0, SampleQuality.SATURATED)      // SATURATED after the window
    )

    @Test fun handBuiltCountsAreExactAndSumToSize() {
        val v = voltageVisibility(samples, 2.0, 1.5)
        assertEquals(4, v.inBand)      // 0.5, +1.5, -1.5, edge sample 0.9
        assertEquals(2, v.outOfBand)   // +2.0 and -2.0
        assertEquals(3, v.offWindow)   // the samples at 2.1, 2.2 and 2.3 s past t0
        assertEquals(3, v.missing)     // MISSING, non-finite VALID, SATURATED in window
        assertEquals(samples.size, v.inBand + v.outOfBand + v.offWindow + v.missing)
    }

    @Test fun missingAndOffWindowNeverCountAsClippedEvenWhenLarge() {
        // SATURATED with a huge value inside the window counts as missing, not out of band.
        val v = voltageVisibility(samples, 2.0, 1.5)
        assertEquals(2, v.outOfBand)      // only the two in-window VALID outliers are out of band
        // Large SATURATED and MISSING values after the window are off window whatever their quality.
        val offOnly = listOf(
            sample(0, t0, 0.5),                                             // VALID in band, sets t0
            sample(1, t0 + 2_100_000_000L, 120.0, SampleQuality.SATURATED),
            sample(2, t0 + 2_200_000_000L, Double.NaN, SampleQuality.MISSING),
            sample(3, t0 + 2_300_000_000L, Double.NEGATIVE_INFINITY, SampleQuality.INVALID)
        )
        val w = voltageVisibility(offOnly, 2.0, 1.5)
        assertEquals(3, w.offWindow)
        assertEquals(1, w.inBand)
        assertEquals(0, w.outOfBand)
        assertEquals(0, w.missing)
    }

    @Test fun challengeScalesOnlyValidFiniteValuesAndLeavesInputUnchanged() {
        val input = samples.map { it }
        val copy = input.toList()
        val scaled = amplitudeChallenge(input)
        // The input list is not modified.
        assertEquals(copy, input)
        assertEquals(input.size, scaled.size)
        for (i in input.indices) {
            val a = input[i]
            val b = scaled[i]
            assertEquals(a.sequence, b.sequence)
            assertEquals(a.timeNs, b.timeNs)
            assertEquals(a.quality, b.quality)
            if (a.quality == SampleQuality.VALID && a.value.isFinite())
                assertEquals(a.value * CHALLENGE_FACTOR, b.value, 0.0)
            else {
                // Value unchanged: exact match, including NaN and infinity, on both sides.
                assertUnchanged(a.value, b.value)
            }
        }
    }

    private fun assertUnchanged(expected: Double, actual: Double) {
        if (expected.isNaN()) assertTrue(actual.isNaN())
        else if (expected.isFinite()) assertEquals(expected, actual, 0.0)
        else assertTrue(expected == actual)
    }

    @Test fun emptyListGivesAllZeros() {
        val v = voltageVisibility(emptyList(), 2.0, 1.5)
        assertEquals(VoltageVisibility(0, 0, 0, 0), v)
        assertEquals(emptyList<GeneratedSample>(), amplitudeChallenge(emptyList()))
    }

    @Test fun rejectsBadArguments() {
        reject { voltageVisibility(samples, -1.0, 1.5) }
        reject { voltageVisibility(samples, Double.NaN, 1.5) }
        reject { voltageVisibility(samples, Double.POSITIVE_INFINITY, 1.5) }
        reject { voltageVisibility(samples, 2.0, 0.0) }
        reject { voltageVisibility(samples, 2.0, -1.5) }
        reject { voltageVisibility(samples, 2.0, Double.NaN) }
        reject { voltageVisibility(samples, 2.0, Double.NEGATIVE_INFINITY) }
    }

    // Every combination of gaps and mains for the ECG profile.
    private val profileCases = listOf(0 to 0, 0 to 50, 0 to 60, 1 to 0, 1 to 50, 1 to 60, 2 to 0, 2 to 50, 2 to 60)

    @Test fun unscaledEcgStaysInBandAndScaledEcgClips() {
        for ((gap, hz) in profileCases) {
            val raw = FilterProfile.ECG.generate(gap, hz.toDouble())
            val scaled = amplitudeChallenge(raw)
            val before = voltageVisibility(raw, 3.0, 1.5)
            val after = voltageVisibility(scaled, 3.0, 1.5)
            // Unscaled: nothing exceeds +/- 1.5 mV over the full 3 s at limit 1.5.
            assertEquals("gap $gap, mains $hz", 0, before.outOfBand)
            // Scaled: the same missing count, but now clipped.
            assertEquals(before.missing, after.missing)
            assertEquals("gap $gap, mains $hz", before.offWindow, after.offWindow)
            assertEquals("gap $gap, mains $hz", before.inBand, after.inBand + after.outOfBand)
            assertTrue("gap $gap, mains $hz", after.outOfBand > 0)
            for (i in raw.indices) {
                val a = raw[i]
                val b = scaled[i]
                assertEquals(a.sequence, b.sequence)
                assertEquals(a.timeNs, b.timeNs)
                assertEquals(a.quality, b.quality)
                if (a.quality == SampleQuality.VALID && a.value.isFinite())
                    assertEquals(a.value * CHALLENGE_FACTOR, b.value, 0.0)
                else assertUnchanged(a.value, b.value)
            }
        }
    }

    @Test fun filteredScaledInputAlsoClipsForMask0And5() {
        for (mask in listOf(0, 5)) {
            val raw = FilterProfile.ECG.generate(0, 50.0)
            val scaled = amplitudeChallenge(raw)
            val filter = DisplayFilter(FilterProfile.ECG.rate, FilterProfile.ECG.stages(mask, 50.0))
            val filtered = scaled.map(filter::process)
            val v = voltageVisibility(filtered, 3.0, 1.5)
            assertTrue("mask $mask", v.outOfBand > 0)
        }
    }

}