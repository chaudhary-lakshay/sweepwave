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
import kotlin.math.*

/** Settling samples of DisplayFilter: rule 12 of docs/sample-states.md (tests F1, F2, F3). */
class FilterSettlingTest {

    // F1: N = ceil(ln 0.01 / ln r) worked out by hand, literals only.
    @Test fun settlingSampleCountsAreExact() {
        val rate360 = SampleRate(360)
        val hp = FilterStage(Response.HIGH_PASS, 0.5)
        val notch = FilterStage(Response.NOTCH, 50.0, 30.0)
        val lp = FilterStage(Response.LOW_PASS, 40.0)
        // HP 0.5 Hz at 360: alpha = sin(pi/360)/sqrt(2) = 0.0061706, a2 = (1-alpha)/(1+alpha) = 0.987734,
        // complex poles, r = sqrt(a2) = 0.993848, ln r = -0.0061704, N = ceil(4.605170/0.0061704) = ceil(746.34) = 747.
        assertEquals(747, DisplayFilter(rate360, listOf(hp)).settlingSamples)
        // Notch 50 Hz Q 30 at 360: alpha = sin w/60 = 0.0127674, a2 = 0.974788, r = 0.987312,
        // ln r = -0.0127665, N = ceil(4.605170/0.0127665) = ceil(360.72) = 361.
        assertEquals(361, DisplayFilter(rate360, listOf(notch)).settlingSamples)
        // LP 40 Hz at 360: alpha = sin w*sqrt(2)/2 = 0.454520, a2 = 0.375020, complex,
        // r = sqrt(a2) = 0.612389, ln r = -0.490409, N = ceil(4.605170/0.490409) = ceil(9.39) = 10.
        assertEquals(10, DisplayFilter(rate360, listOf(lp)).settlingSamples)
        // All three at 360: the HP pole (0.993848) dominates the notch (0.987312) and LP (0.612389).
        assertEquals(747, DisplayFilter(rate360, listOf(hp, notch, lp)).settlingSamples)
        // All three at 125: HP 0.5 gives r = 0.982386 (N = 260); the notch dominates with
        // w = 0.8*pi, alpha = 0.0097964, a2 = 0.980598, r = 0.990252, ln r = -0.0097950,
        // N = ceil(4.605170/0.0097950) = ceil(470.16) = 471.
        assertEquals(471, DisplayFilter(SampleRate(125), listOf(hp, notch, lp)).settlingSamples)
        // All three at 1000: HP 0.5 gives alpha = 0.0022214, a2 = 0.995567,
        // r = 0.997780, ln r = -0.0022225, N = ceil(4.605170/0.0022225) = ceil(2073.05) = 2074.
        assertEquals(2074, DisplayFilter(SampleRate(1000), listOf(hp, notch, lp)).settlingSamples)
        // HP 0.05 at 50 Hz: alpha = 0.0044429, a2 = 0.991154, r = 0.995567, ln r = -0.0044427,
        // N = ceil(4.605170/0.0044427) = ceil(1036.56) = 1037; the LP 2 Hz pole is much smaller.
        assertEquals(1037, DisplayFilter(SampleRate(50), listOf(
            FilterStage(Response.HIGH_PASS, 0.05), FilterStage(Response.LOW_PASS, 2.0))).settlingSamples)
        assertEquals(0, DisplayFilter(rate360, emptyList()).settlingSamples)
        // Notch 50 Hz Q 0.3 at 360 (real poles), by hand:
        // w = 2*pi*50/360; sin w = 0.766044, cos w = 0.642788.
        // alpha = sin w/(2*0.3) = 1.276741; scale = 1/(1+alpha) = 0.439223.
        // a1 = -2*cos(w)*scale = -0.564654; a2 = (1-alpha)*scale = -0.121550.
        // a1^2 - 4*a2 = 0.318834 + 0.486201 = 0.805035 > 0 -> real poles, so
        // r = (|a1| + sqrt(0.805035))/2 = (0.564654 + 0.897237)/2 = 0.730946.
        // ln r = -0.313415; N = ceil(4.605170/0.313415) = ceil(14.69) = 15.
        assertEquals(15, DisplayFilter(rate360, listOf(
            FilterStage(Response.NOTCH, 50.0, 0.3))).settlingSamples)
    }

    // F2: marked against unmarked: values bit-identical; exactly the first N after every start are WARMUP.
    @Test fun markedMatchesUnmarkedAndMarksExactlyTheFirstNAfterEachStart() {
        val rate = SampleRate(360)
        val stages = listOf(FilterStage(Response.HIGH_PASS, 0.5))
        val n = DisplayFilter(rate, stages).settlingSamples
        val marked = DisplayFilter(rate, stages, true)
        val unmarked = DisplayFilter(rate, stages)
        var sinceStart = 0
        var lastSeq = -1
        fun feed(i: Int, quality: SampleQuality = SampleQuality.VALID) {
            val raw = GeneratedSample(i.toLong(), rate.offsetAt(i.toLong()), sin(i * 0.37), quality)
            val a = marked.process(raw)
            val b = unmarked.process(raw)
            assertEquals(b.sequence, a.sequence)
            assertEquals(b.timeNs, a.timeNs)
            assertEquals(b.value.toRawBits(), a.value.toRawBits())
            if (quality != SampleQuality.VALID) {
                // Passthrough keeps its own quality; the next valid sample starts a new warmup run.
                assertEquals(quality, a.quality)
                sinceStart = 0
            } else {
                if (lastSeq >= 0 && i != lastSeq + 1) sinceStart = 0 // sequence jump
                assertEquals("sequence $i, $sinceStart into the run",
                    if (sinceStart < n) SampleQuality.WARMUP else SampleQuality.VALID, a.quality)
                sinceStart++
            }
            lastSeq = i
        }
        var i = 0
        repeat(n + 14) { feed(i++) }            // construction: first N WARMUP, then VALID
        for (q in SampleQuality.entries) if (q != SampleQuality.VALID) feed(i++, q)
        repeat(10) { feed(i++) }                // a start shorter than N is WARMUP throughout
        repeat(n + 5) { feed(i++) }
        feed(i++); i++                         // sequence jump: one index skipped
        repeat(n + 5) { feed(i++) }
        marked.reset(); unmarked.reset(); sinceStart = 0
        repeat(n + 5) { feed(i++) }
    }

    // F3: recovery: a filter restarted at 60 places against one that never stopped.
    @Test fun restartedFiltersRecoverWithinOnePercentOfPeakToPeak() {
        val hp = FilterStage(Response.HIGH_PASS, 0.5)
        val notch = FilterStage(Response.NOTCH, 50.0, 30.0)
        val lp = FilterStage(Response.LOW_PASS, 40.0)
        for (rateHz in listOf(125L, 360L, 1000L)) {
            checkSettling(rateHz, listOf(hp), "HP $rateHz")
            checkSettling(rateHz, listOf(notch), "notch $rateHz")
            checkSettling(rateHz, listOf(lp), "LP $rateHz")
            checkSettling(rateHz, listOf(hp, notch, lp), "all three $rateHz")
        }
        checkSettling(50L, listOf(FilterStage(Response.HIGH_PASS, 0.05), FilterStage(Response.LOW_PASS, 2.0)),
            "HP 0.05 + LP 2 at 50")
    }

    /** One signal per rate; 60 restarts over 2 s (8 s at 50 Hz), each compared from N samples to 2N + 1 s. */
    private fun checkSettling(rateHz: Long, stages: List<FilterStage>, label: String) {
        val rate = SampleRate(rateHz)
        val n = DisplayFilter(rate, stages).settlingSamples
        val firstRestart = 2 * n + 20 * rateHz.toInt() // the continuous filter runs 2N + 20 s first
        val spreadSamples = if (rateHz == 50L) 8 * rateHz.toInt() else 2 * rateHz.toInt()
        val stride = max(1, spreadSamples / 60)
        // The last restart gets the full window from N samples to 2N + 1 s after the restart.
        val total = firstRestart + 59 * stride + 2 * n + rateHz.toInt()
        val channel = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(rate, 0, total.toLong()))
        val generator = SyntheticSignal(17)
        val samples = (0 until total).map { i ->
            val t = i.toDouble() / rateHz
            var v = generator.sample(channel, i.toLong()).value + 0.15 * sin(2 * PI * 0.5 * t)
            if (rateHz != 50L) v += 0.06 * sin(2 * PI * 50 * t) // the 50 Hz tone stays out at 50 Hz
            GeneratedSample(i.toLong(), rate.offsetAt(i.toLong()), v, SampleQuality.VALID)
        }
        val limit = 0.01 * (samples.maxOf { it.value } - samples.minOf { it.value })
        val reference = samples.map(DisplayFilter(rate, stages)::process)
        var worst = 0.0
        var worstAt = -1
        for (restart in 0 until 60) {
            val start = firstRestart + restart * stride
            val trial = DisplayFilter(rate, stages)
            var j = 0
            for (i in start until min(start + 2 * n + rateHz.toInt(), total)) {
                val out = trial.process(samples[i])
                if (j >= n) {
                    val diff = abs(out.value - reference[i].value)
                    if (diff > worst) { worst = diff; worstAt = i }
                }
                j++
            }
        }
        assertTrue("$label N=$n worst |diff| $worst at sequence $worstAt exceeds " +
            "1% of the peak-to-peak input (limit $limit)", worst <= limit)
    }
}