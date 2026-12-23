package dev.sweepwave.poc

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.time.SampleRate
import org.junit.Assert.*
import org.junit.Test

class PeakChangeTest {
    private val rate = SampleRate(360)
    private fun pulse(at: Int, height: Double) = List(60) {
        GeneratedSample(it.toLong(), rate.offsetAt(it.toLong()),
            if (it == at) height else 0.0, SampleQuality.VALID)
    }
    private val raw = pulse(20, 1.0)

    @Test fun measuresSignedChangeAtSourceTimestamps() {
        val out = pulse(23, 0.75)
        val change = comparePeak(raw, out, 10..30)!!
        assertEquals(out[23].timeNs - raw[20].timeNs, change.shiftNs)
        assertEquals(-0.25, change.valueChange, 0.0)
        assertEquals(-change.shiftNs, comparePeak(out, raw, 10..30)!!.shiftNs)
        assertEquals(0L, comparePeak(raw, raw, 10..30)!!.shiftNs)
    }

    @Test fun rejectsMissingInvalidOrMisalignedWindows() {
        for (bad in listOf(raw[18].copy(quality = SampleQuality.MISSING),
            raw[18].copy(value = Double.NaN), raw[18].copy(sequence = 19),
            raw[18].copy(timeNs = 1))) {
            val edited = raw.toMutableList().apply { this[18] = bad }
            assertNull(comparePeak(raw, edited, 10..30))
            assertNull(comparePeak(edited, raw, 10..30))
            assertNotNull(comparePeak(raw, edited, 19..30))
        }
    }

    @Test fun refusesTruncatedAndAmbiguousPeaks() {
        assertNull(comparePeak(raw, raw, 20..40))
        assertNull(comparePeak(raw, raw, 0..60))
        assertNull(comparePeak(raw, raw.toMutableList().apply { this[21] = raw[21].copy(value = 1.0) }, 0..40))
    }

    @Test fun lowPassImpulseHasExpectedDelayAndAttenuation() {
        val filter = DisplayFilter(rate, listOf(FilterStage(Response.LOW_PASS, 40.0)))
        val change = comparePeak(raw, raw.map(filter::process), 5..45)!!
        assertEquals(22L, change.output.sequence)
        assertTrue(change.output.value in 0.30..0.33)
    }
}
