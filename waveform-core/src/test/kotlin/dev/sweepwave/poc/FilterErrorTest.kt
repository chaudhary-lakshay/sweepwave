package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.*
import org.junit.Test

class FilterErrorTest {
    private val rate = SampleRate(360)
    private val baseline = List(4) { GeneratedSample(it.toLong(), rate.offsetAt(it.toLong()),
        it.toDouble(), SampleQuality.VALID) }
    private val stages = listOf(FilterStage(Response.LOW_PASS, 40.0))

    @Test fun bypassHasOnlyInjectedError() {
        val noisy = baseline.map { it.copy(value = it.value + 0.25) }
        assertEquals(FilterError(4, 0.25, 0.0, 0.25), measureFilter(rate, emptyList(), baseline, noisy))
    }

    @Test fun identicalInputsIsolateDistortion() {
        val result = measureFilter(rate, stages, baseline, baseline)!!
        assertTrue(result.distortion > 0)
        assertEquals(result.total, result.distortion, 0.0)
        assertEquals(0.0, result.residual, 0.0)
    }

    @Test fun alignedGapsResetAndExcludeBothBranches() {
        val gaps = baseline.map { it.copy(quality = SampleQuality.MISSING, value = Double.NaN) }
        val partial = listOf(baseline[0], gaps[1], baseline[2], gaps[3])
        assertEquals(FilterError(2, 0.0, 0.0, 0.0), measureFilter(rate, stages, partial, partial))
        assertNull(measureFilter(rate, stages, gaps, gaps))
        assertThrows(IllegalArgumentException::class.java) { measureFilter(rate, stages, baseline, partial) }
    }

    @Test fun rejectsTimestampMismatchAndNonfiniteData() {
        assertThrows(IllegalArgumentException::class.java) {
            measureFilter(rate, stages, baseline, baseline.map { it.copy(timeNs = it.timeNs + 1) })
        }
        assertNull(measureFilter(rate, stages, baseline, baseline.map { it.copy(value = Double.NaN) }))
    }
}
