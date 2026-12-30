package dev.sweepwave.poc

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class FilterExampleTest {

    /** Independent copy of the historical ECG example, before the profiles move. */
    private fun legacyEcg(gap: Int, mains: Int): List<GeneratedSample> {
        val rate = SampleRate(360)
        val channel = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(rate, 0, 1081L))
        val generator = SyntheticSignal(17)
        return (0..1080).map { i ->
            val sample = generator.sample(channel, i.toLong())
            val t = i / 360.0
            if ((gap == 1 && i in 504 until 576) || (gap == 2 && i in 342 until 414)) {
                sample.copy(value = Double.NaN, quality = SampleQuality.MISSING)
            } else {
                if (mains == 0) sample else sample.copy(value = sample.value + 0.15*sin(PI*t) + 0.06*sin(2*PI*mains*t))
            }
        }
    }

    private fun missingIndices(samples: List<GeneratedSample>): List<Int> =
        samples.indices.filter { samples[it].quality == SampleQuality.MISSING }

    private fun firstMains(profile: FilterProfile): Double =
        profile.mainsFrequencies.firstOrNull()?.toDouble() ?: profile.syntheticInterferenceHz.toDouble()

    /** Every interference option a profile accepts; 50 and 60 Hz for ECG and Pleth. */
    private fun mainsOptions(profile: FilterProfile): List<Double> =
        if (profile.mainsFrequencies.isEmpty()) listOf(profile.syntheticInterferenceHz.toDouble())
        else profile.mainsFrequencies.map { it.toDouble() }

    @Test fun ecgIsBitIdenticalToTheHistoricalExample() {
        for (gap in 0..2) for (mains in listOf(0, 50, 60)) {
            assertEquals(legacyEcg(gap, mains), FilterProfile.ECG.generate(gap, mains.toDouble()))
        }
    }

    @Test fun missingIndicesAreExactlyTheDeclaredWindows() {
        assertEquals((504..575).toList(), missingIndices(FilterProfile.ECG.generate(1, 50.0)))
        assertEquals((342..413).toList(), missingIndices(FilterProfile.ECG.generate(2, 50.0)))
        assertEquals((175..199).toList(), missingIndices(FilterProfile.PLETH.generate(1, 50.0)))
        assertEquals((147..171).toList(), missingIndices(FilterProfile.PLETH.generate(2, 50.0)))
        assertEquals((280..319).toList(), missingIndices(FilterProfile.RESP.generate(1, 10.0)))
        assertEquals((220..259).toList(), missingIndices(FilterProfile.RESP.generate(2, 10.0)))
    }

    @Test fun ecgFilterTotalsMatchRecordedValues() {
        val reference = FilterProfile.ECG.generate(0, 0.0)
        val raw = FilterProfile.ECG.generate(0, 60.0)
        val bypass = measureFilter(SampleRate(360), emptyList(), reference, raw)
        val notchOnly = measureFilter(SampleRate(360), listOf(FilterStage(Response.NOTCH, 60.0)), reference, raw)
        assertEquals(0.1142, checkNotNull(bypass).total, 0.0001)
        assertEquals(0.1063, checkNotNull(notchOnly).total, 0.0001)
    }

    @Test fun plethAndRespShapes() {
        val pleth = FilterProfile.PLETH
        val plethSamples = pleth.generate(0, 50.0)
        assertEquals(376, plethSamples.size)
        assertEquals(3_000_000_000L, plethSamples.last().timeNs)
        assertEquals("a.u.", pleth.unit)
        for (i in 1 until plethSamples.size) assertEquals(8_000_000L, plethSamples[i].timeNs - plethSamples[i - 1].timeNs)
        val resp = FilterProfile.RESP
        val respSamples = resp.generate(0, 10.0)
        assertEquals(601, respSamples.size)
        assertEquals(12_000_000_000L, respSamples.last().timeNs)
        assertEquals("a.u.", resp.unit)
        for (i in 1 until respSamples.size) assertEquals(20_000_000L, respSamples[i].timeNs - respSamples[i - 1].timeNs)
    }

    @Test fun missingStaysMissingAndValidStaysValidForEveryUsableMask() {
        for (profile in FilterProfile.entries) {
            for (mains in mainsOptions(profile)) {
                val usable = profile.usableMask(mains)
                for (gap in 1..2) {
                    val raw = profile.generate(gap, mains)
                    val missing = missingIndices(raw).toSet()
                    assertFalse("profile ${profile.id} gap $gap needs a gap", missing.isEmpty())
                    for (mask in 0..7) {
                        if (mask and usable.inv() != 0) continue
                        val filter = DisplayFilter(profile.rate, profile.stages(mask, mains))
                        val filtered = raw.map(filter::process)
                        for (i in raw.indices) {
                            if (i in missing) assertEquals("missing ${profile.id} $mains mask $mask",
                                SampleQuality.MISSING, filtered[i].quality)
                            else assertEquals("valid ${profile.id} $mains mask $mask",
                                SampleQuality.VALID, filtered[i].quality)
                        }
                    }
                }
            }
        }
    }

    @Test fun peakComparisonsAreAvailableAndGapsSuppressExactlyOnePeak() {
        for (profile in FilterProfile.entries) {
            val usable = profile.usableMask(firstMains(profile))
            val clean = profile.generate(0, 0.0)
            for (mains in mainsOptions(profile)) {
                val raw = profile.generate(0, mains)
                for (mask in 0..7) {
                    if (mask and usable.inv() != 0) continue
                    // Fresh DisplayFilter for the noisy list; the filtered list is computed once.
                    val noisyFilter = DisplayFilter(profile.rate, profile.stages(mask, mains))
                    val noisyFiltered = raw.map(noisyFilter::process)
                    profile.peakCenters.forEach { center ->
                        assertNotNull("noisy ${profile.id} $mains mask $mask center $center",
                            comparePeak(raw, noisyFiltered, profile.peakWindow(center)))
                    }
                    // The clean reference as both input and output source, with its own filter instance.
                    val cleanFilter = DisplayFilter(profile.rate, profile.stages(mask, mains))
                    val cleanFiltered = clean.map(cleanFilter::process)
                    profile.peakCenters.forEach { center ->
                        assertNotNull("clean ${profile.id} mask $mask center $center",
                            comparePeak(clean, cleanFiltered, profile.peakWindow(center)))
                    }
                }
            }
            // Gap on peak makes exactly peak 2 null; a plain gap makes none null.
            val mains = firstMains(profile)
            // Each gapped input is compared with its own filtered output, as the app does.
            val onPeakFilter = DisplayFilter(profile.rate, profile.stages(usable, mains))
            val onPeakRaw = profile.generate(2, mains)
            val onPeakOut = onPeakRaw.map(onPeakFilter::process)
            profile.peakCenters.forEachIndexed { index, center ->
                val peak = comparePeak(onPeakRaw, onPeakOut, profile.peakWindow(center))
                if (index == 1) assertNull("${profile.id} peak 2 must be null", peak)
                else assertNotNull("${profile.id} peak ${index + 1} must survive", peak)
            }
            val gapFilter = DisplayFilter(profile.rate, profile.stages(usable, mains))
            val gapRaw = profile.generate(1, mains)
            val gapOut = gapRaw.map(gapFilter::process)
            profile.peakCenters.forEach { center ->
                assertNotNull("${profile.id} gapped center $center",
                    comparePeak(gapRaw, gapOut, profile.peakWindow(center)))
            }
        }
    }

    @Test fun valuesStayInsideThePlotRange() {
        for (profile in FilterProfile.entries) {
            val usable = profile.usableMask(firstMains(profile))
            for (mains in mainsOptions(profile)) for (gap in 0..2) {
                val raw = profile.generate(gap, mains)
                // Every usable mask, not only the full one.
                for (mask in 0..7) {
                    if (mask and usable.inv() != 0) continue
                    val filter = DisplayFilter(profile.rate, profile.stages(mask, mains))
                    for (sample in raw + raw.map(filter::process)) {
                        if (sample.quality == SampleQuality.VALID) {
                            assertTrue("${profile.id} $mains $gap mask $mask",
                                sample.value >= -1.0 && sample.value <= 1.5)
                        }
                    }
                }
            }
        }
    }

    @Test fun frequencyValidationRejectsAtAndAboveNyquist() {
        val r50 = SampleRate(50)
        val r125 = SampleRate(125)
        for (hz in listOf(25.0, 40.0, 50.0, 60.0)) {
            assertFalse("50 Hz accepts $hz", isValidFrequency(r50, hz))
            assertThrows(IllegalArgumentException::class.java) {
                DisplayFilter(r50, listOf(FilterStage(Response.NOTCH, hz)))
            }
        }
        assertFalse(isValidFrequency(r125, 62.5))
        assertThrows(IllegalArgumentException::class.java) {
            DisplayFilter(r125, listOf(FilterStage(Response.NOTCH, 62.5)))
        }
        assertTrue(isValidFrequency(r125, 60.0))
        for (hz in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFalse("accepted $hz", isValidFrequency(r50, hz))
            assertThrows(IllegalArgumentException::class.java) {
                DisplayFilter(r50, listOf(FilterStage(Response.LOW_PASS, hz)))
            }
        }
    }

    @Test fun usableMaskDropsOnlyTheNotchBitWhereTheNotchIsInvalid() {
        assertEquals(7, FilterProfile.ECG.usableMask(50.0))
        assertEquals(7, FilterProfile.ECG.usableMask(60.0))
        assertEquals(7, FilterProfile.PLETH.usableMask(50.0))
        assertEquals(7, FilterProfile.PLETH.usableMask(60.0))
        // Resp has no mains option at all, so the notch bit drops at any frequency.
        assertEquals(5, FilterProfile.RESP.usableMask(50.0))
        assertEquals(5, FilterProfile.RESP.usableMask(60.0))
        assertEquals(5, FilterProfile.RESP.usableMask(10.0))
        // An unusable mask is refused, not silently changed; any notch is refused for Resp.
        assertThrows(IllegalArgumentException::class.java) { FilterProfile.RESP.stages(2, 10.0) }
        assertThrows(IllegalArgumentException::class.java) { FilterProfile.RESP.stages(2, 50.0) }
        assertThrows(IllegalArgumentException::class.java) { FilterProfile.RESP.stages(2, 60.0) }
        assertThrows(IllegalArgumentException::class.java) { FilterProfile.RESP.stages(7, 50.0) }
        assertEquals(listOf(FilterStage(Response.HIGH_PASS, 0.05), FilterStage(Response.LOW_PASS, 2.0)),
            FilterProfile.RESP.stages(5, 10.0))
    }

    @Test fun filteringLeavesTheRawListUnchanged() {
        for (profile in FilterProfile.entries) {
            val raw = profile.generate(1, firstMains(profile))
            val before = raw.toList()
            val filter = DisplayFilter(profile.rate, profile.stages(profile.usableMask(firstMains(profile)),
                firstMains(profile)))
            raw.map(filter::process)
            assertEquals(before, raw)
        }
    }
}