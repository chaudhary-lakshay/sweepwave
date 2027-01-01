package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.*
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.*

/**
 * Unit tests for the experimental ECG window gate. Every threshold exercised
 * here is an engineering value, not a clinical one.
 */
class EcgWindowTest {

    private val generator = SyntheticSignal(17)

    // ---------- snapshot construction helpers ----------

    private fun timeline(rate: SampleRate, count: Long, offset: Long = 0) =
        RegularTimeline(rate, offset, count)

    /** Build a snapshot directly; missing slots are the caller's job (NaN + MISSING). */
    private fun snapshot(
        rate: SampleRate,
        count: Long,
        offsetNs: Long = 0,
        kind: SignalKind = SignalKind.ECG,
        unit: String? = "mV",
        firstSequence: Long = 0,
        quality: SampleQuality = SampleQuality.VALID,
        values: (RegularChannel, Long) -> Double,
    ): TraceSnapshot {
        val ch = RegularChannel("ecg", kind, unit, timeline(rate, firstSequence + count, offsetNs))
        val vals = DoubleArray(count.toInt()) { i -> values(ch, firstSequence + i) }
        val quals = ByteArray(count.toInt()) { quality.ordinal.toByte() }
        return TraceSnapshot(ch, firstSequence, vals, quals)
    }

    private val cleanValues: (RegularChannel, Long) -> Double =
        { ch, seq -> generator.sample(ch, seq).value }

    private fun cleanSnapshot(
        rate: SampleRate, seconds: Long = 12, offsetNs: Long = 0, firstSequence: Long = 0,
        kind: SignalKind = SignalKind.ECG, unit: String? = "mV",
        values: (RegularChannel, Long) -> Double = cleanValues,
    ): TraceSnapshot {
        val count = rate.ceilSamples(seconds * NS_PER_SECOND)
        return snapshot(rate, count, offsetNs, kind, unit, firstSequence, values = values)
    }

    private fun assertAccepted(r: EcgWindowResult) {
        assertTrue("Expected acceptance but got ${r as? RejectedEcgWindow}", r is EcgWindow)
    }

    private fun assertRejected(r: EcgWindowResult, expected: EcgRejection) {
        if (r !is RejectedEcgWindow) throw AssertionError("Expected $expected but window was accepted")
        assertEquals(expected, r.reason)
    }

    // ---------- 1. Clean acceptance across rates ----------

    @Test fun cleanEcgAcceptedAtAllSupportedRates() {
        val rates = listOf(250L, 360L, 500L, 1000L).map { SampleRate(it) } + SampleRate(360000, 1001)
        for (rate in rates) {
            val s = cleanSnapshot(rate)
            val r = EcgWindowPreparer.prepare(s, 0)
            assertAccepted(r)
            val w = r as EcgWindow
            assertEquals(OUTPUT_SAMPLES, w.size)
            assertEquals(0L, w.timeNsAt(0))
            assertEquals(9_998_000_000L, w.timeNsAt(OUTPUT_SAMPLES - 1))
        }
    }

    @Test fun cleanEcgAcceptedWithNonZeroChannelOffset() {
        val rate = SampleRate(360)
        val start = 1_500_000_000L
        val s = cleanSnapshot(rate, offsetNs = 1_234_567)
        val r = EcgWindowPreparer.prepare(s, start)
        assertAccepted(r)
        val w = r as EcgWindow
        assertEquals(start, w.timeNsAt(0))
        assertEquals(start + 9_998_000_000L, w.timeNsAt(OUTPUT_SAMPLES - 1))
    }

    // ---------- 2. Resampler exactness at 500 Hz and offset invariance ----------

    @Test fun aligned500HzOutputMatchesRawSamples() {
        val rate = SampleRate(500)
        val s = cleanSnapshot(rate)
        val w = EcgWindowPreparer.prepare(s, 0) as EcgWindow
        val ch = s.channel
        for (i in 0 until w.size) {
            val seq = i.toLong() * OUTPUT_STEP_NS * rate.numerator / (rate.denominator * NS_PER_SECOND)
            assertEquals(generator.sample(ch, seq).value, w.valueAt(i), 1e-9)
        }
    }

    @Test fun constantOffsetIsAcceptedAndPreserved() {
        val rate = SampleRate(500)
        val offset = 300.0
        val s = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND), values = { ch, seq -> cleanValues(ch, seq) + offset })
        val w = EcgWindowPreparer.prepare(s, 0) as EcgWindow
        val ch = s.channel
        for (i in 0 until w.size) {
            val seq = i.toLong() * OUTPUT_STEP_NS * rate.numerator / (rate.denominator * NS_PER_SECOND)
            assertEquals(generator.sample(ch, seq).value + offset, w.valueAt(i), 1e-6)
        }
    }

    // ---------- 3. Sine fidelity through the resampler ----------

    @Test fun sineFidelityThroughResampler() {
        for (hz in listOf(250L, 360L, 1000L)) {
            val rate = SampleRate(hz)
            val count = rate.ceilSamples(12 * NS_PER_SECOND).toInt()
            val t = timeline(rate, count.toLong())
            val x = DoubleArray(count) { sin(2 * PI * 10.0 * it / hz) }
            val out = EcgWindowPreparer.resample(0L, rate.numerator, rate.denominator, 0L, 0L, count, x)
            for (i in 500 until 4500) {
                val expected = sin(2 * PI * 10.0 * (i * OUTPUT_STEP_NS) / 1e9)
                assertEquals("sine mismatch at $hz Hz, i=$i", expected, out[i], 2e-3)
            }
        }
    }

    @Test fun outOfBandSineIsAttenuatedAt1000Hz() {
        val rate = SampleRate(1000)
        val count = rate.ceilSamples(12 * NS_PER_SECOND).toInt()
        val x = DoubleArray(count) { sin(2 * PI * 400.0 * it / 1000.0) }
        val out = EcgWindowPreparer.resample(0L, rate.numerator, rate.denominator, 0L, 0L, count, x)
        for (i in 500 until 4500) assertTrue("400 Hz leaked: ${out[i]} at i=$i", abs(out[i]) < 0.01)
    }

    // ---------- 4. Burst timing ----------

    @Test fun gaussianBurstKeepsItsTime() {
        // The signal is zero outside the burst, so prepare would correctly
        // return FLAT; call resample directly, as the sine test does.
        val rate = SampleRate(360)
        val count = 3600
        val x = DoubleArray(count) { i ->
            val t = i / 360.0
            exp(-0.5 * ((t - 5.0) / 0.010).pow(2))
        }
        val out = EcgWindowPreparer.resample(0L, rate.numerator, rate.denominator, 0L, 0L, count, x)
        var best = 0
        for (i in 1 until out.size) if (out[i] > out[best]) best = i
        assertTrue("Burst drifted: peak at ${best * OUTPUT_STEP_NS} ns",
            abs(best * OUTPUT_STEP_NS - 5_000_000_000L) <= 2_000_000L)
    }

    /** Time in seconds of a sequence, offset 0. */
    private fun s0(seq: Long, rate: SampleRate): Double = rate.offsetAt(seq) / 1e9

    // ---------- 5. Every rejection reason, asserted exactly ----------

    @Test fun unsupportedSignal() {
        assertRejected(EcgWindowPreparer.prepare(
            cleanSnapshot(SampleRate(360), kind = SignalKind.PLETH), 0), EcgRejection.UNSUPPORTED_SIGNAL)
        assertRejected(EcgWindowPreparer.prepare(
            cleanSnapshot(SampleRate(360), unit = null), 0), EcgRejection.UNSUPPORTED_SIGNAL)
    }

    @Test fun unsupportedRate() {
        assertRejected(EcgWindowPreparer.prepare(
            cleanSnapshot(SampleRate(125)), 0), EcgRejection.UNSUPPORTED_RATE)
    }

    @Test fun outsideRecord() {
        val s = cleanSnapshot(SampleRate(360))
        val end = s.channel.timeline.coverageEndNs
        assertRejected(EcgWindowPreparer.prepare(s, end), EcgRejection.OUTSIDE_RECORD)
        val s2 = cleanSnapshot(SampleRate(360), offsetNs = 2 * NS_PER_SECOND)
        assertRejected(EcgWindowPreparer.prepare(s2, 0), EcgRejection.OUTSIDE_RECORD)
    }

    @Test fun historyEvicted() {
        val rate = SampleRate(360)
        val first = rate.ceilSamples(2 * NS_PER_SECOND) // 2 s of history already gone
        val s = cleanSnapshot(rate, firstSequence = first)
        assertRejected(EcgWindowPreparer.prepare(s, 0), EcgRejection.HISTORY_EVICTED)
    }

    @Test fun notYetComplete() {
        val rate = SampleRate(360)
        // A 12 s CHANNEL whose arrays hold only the first 8 s: the window
        // end is beyond the stored samples, so NOT_YET_COMPLETE (not
        // OUTSIDE_RECORD, which is answered by the channel coverage).
        val ch = RegularChannel("ecg", SignalKind.ECG, "mV", timeline(rate, rate.ceilSamples(12 * NS_PER_SECOND)))
        val n8 = rate.ceilSamples(8 * NS_PER_SECOND).toInt()
        val values = DoubleArray(n8) { generator.sample(ch, it.toLong()).value }
        val quals = ByteArray(n8) { SampleQuality.VALID.ordinal.toByte() }
        assertRejected(EcgWindowPreparer.prepare(TraceSnapshot(ch, 0, values, quals), 0),
            EcgRejection.NOT_YET_COMPLETE)
        // Empty snapshot at sequence 0 is NOT_YET_COMPLETE, not HISTORY_EVICTED.
        val empty = TraceSnapshot(
            RegularChannel("ecg", SignalKind.ECG, "mV", timeline(rate, rate.ceilSamples(12 * NS_PER_SECOND))),
            0, DoubleArray(0), ByteArray(0))
        assertRejected(EcgWindowPreparer.prepare(empty, 0), EcgRejection.NOT_YET_COMPLETE)
    }

    @Test fun missingSampleBeatsNonfiniteAndIsOnlyCheckedInsideWindow() {
        val rate = SampleRate(360)
        val t = timeline(rate, rate.ceilSamples(12 * NS_PER_SECOND))
        val count = t.expectedThrough(10 * NS_PER_SECOND - 1).toInt()
        val ch = RegularChannel("ecg", SignalKind.ECG, "mV", t)
        for (slot in listOf(0, count / 2, count - 1)) {
            val values = DoubleArray(count.toInt()) { i ->
                if (i == slot) Double.NaN else cleanValues(ch, i.toLong())
            }
            val quals = ByteArray(count.toInt()) { if (it == slot) SampleQuality.MISSING.ordinal.toByte() else SampleQuality.VALID.ordinal.toByte() }
            val snap = TraceSnapshot(ch, 0, values, quals)
            assertRejected(EcgWindowPreparer.prepare(snap, 0), EcgRejection.MISSING_SAMPLE)
        }
        // Missing slots just outside the window on either side: accepted.
        val start = NS_PER_SECOND
        val from = t.expectedThrough(start - 1)
        val to = t.expectedThrough(start + 10 * NS_PER_SECOND - 1)
        val full = rate.ceilSamples(12 * NS_PER_SECOND).toInt()
        val values = DoubleArray(full) { i ->
            if (i == from.toInt() - 1 || i == to.toInt()) Double.NaN else cleanValues(ch, i.toLong())
        }
        val quals = ByteArray(full) {
            if (it == from.toInt() - 1 || it == to.toInt()) SampleQuality.MISSING.ordinal.toByte() else SampleQuality.VALID.ordinal.toByte()
        }
        val snap = TraceSnapshot(RegularChannel("ecg", SignalKind.ECG, "mV", t), 0, values, quals)
        assertAccepted(EcgWindowPreparer.prepare(snap, start))
    }

    @Test fun invalidSaturatedAndWarmupQualities() {
        for (q in listOf(SampleQuality.INVALID, SampleQuality.SATURATED, SampleQuality.WARMUP)) {
            val s = cleanSnapshot(SampleRate(360))
            val ch = s.channel
            val count = (360L * 10).toInt()
            val values = DoubleArray(count) { cleanValues(ch, it.toLong()) }
            val quals = ByteArray(count) { SampleQuality.VALID.ordinal.toByte() }
            quals[count / 2] = q.ordinal.toByte()
            val snap = TraceSnapshot(ch, 0, values, quals)
            assertRejected(EcgWindowPreparer.prepare(snap, 0), EcgRejection.INVALID_SAMPLE)
        }
    }

    @Test fun nonfiniteSamplesAreRejectedEvenWhenValid() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val s = cleanSnapshot(SampleRate(360))
            val ch = s.channel
            val count = (360L * 10).toInt()
            val values = DoubleArray(count) { if (it == 100) bad else cleanValues(ch, it.toLong()) }
            val quals = ByteArray(count) { SampleQuality.VALID.ordinal.toByte() }
            val snap = TraceSnapshot(ch, 0, values, quals)
            assertRejected(EcgWindowPreparer.prepare(snap, 0), EcgRejection.NONFINITE_SAMPLE)
        }
    }

    @Test fun flatSignals() {
        // All zeros.
        val zeros = cleanSnapshot(SampleRate(360)) { _, _ -> 0.0 }
        assertRejected(EcgWindowPreparer.prepare(zeros, 0), EcgRejection.FLAT)
        // Constant 300 mV.
        val constant = cleanSnapshot(SampleRate(360)) { _, _ -> 300.0 }
        assertRejected(EcgWindowPreparer.prepare(constant, 0), EcgRejection.FLAT)
        // Constant plus +-0.005 mV random noise stays flat.
        val rnd = Random(3)
        val jittery = cleanSnapshot(SampleRate(360)) { _, _ -> rnd.nextDouble() * 0.01 - 0.005 }
        assertRejected(EcgWindowPreparer.prepare(jittery, 0), EcgRejection.FLAT)
        // Clean signal with 3 s held at one value in the middle.
        val rate = SampleRate(360)
        val held = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            val t = s0(seq, rate)
            if (t in 4.5..7.5) 0.1 else cleanValues(ch, seq)
        }
        assertRejected(EcgWindowPreparer.prepare(held, 0), EcgRejection.FLAT)
    }

    @Test fun clippedSignal() {
        // Clean signal limited to at most 0.2 mV: T and R tops are cut flat.
        val rate = SampleRate(360)
        val clipped = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            min(cleanValues(ch, seq), 0.2)
        }
        assertRejected(EcgWindowPreparer.prepare(clipped, 0), EcgRejection.CLIPPED)
    }

    @Test fun rangeTooLarge() {
        val scaled = cleanSnapshot(SampleRate(360)) { ch, seq -> 20.0 * cleanValues(ch, seq) }
        assertRejected(EcgWindowPreparer.prepare(scaled, 0), EcgRejection.RANGE_TOO_LARGE)
    }

    @Test fun baselineUnstable() {
        // Clean signal with a 3 mV step at 5 s.
        val rate = SampleRate(360)
        val stepped = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            cleanValues(ch, seq) + if (s0(seq, rate) >= 5.0) 3.0 else 0.0
        }
        assertRejected(EcgWindowPreparer.prepare(stepped, 0), EcgRejection.BASELINE_UNSTABLE)
    }

    @Test fun noisySignals() {
        // Clean plus Gaussian noise sigma 0.3 mV.
        val rnd = Random(1)
        val gaussianNoise = cleanSnapshot(SampleRate(360)) { ch, seq -> cleanValues(ch, seq) + 0.3 * rnd.nextGaussian() }
        assertRejected(EcgWindowPreparer.prepare(gaussianNoise, 0), EcgRejection.NOISY)
        // Clean plus 0.3 mV at 50 Hz.
        val rate = SampleRate(360)
        val mains = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            cleanValues(ch, seq) + 0.3 * sin(2 * PI * 50.0 * s0(seq, rate))
        }
        assertRejected(EcgWindowPreparer.prepare(mains, 0), EcgRejection.NOISY)
        // Pure Gaussian noise sigma 0.3 mV.
        val pure = Random(7)
        val noiseOnly = cleanSnapshot(SampleRate(360)) { _, _ -> 0.3 * pure.nextGaussian() }
        assertRejected(EcgWindowPreparer.prepare(noiseOnly, 0), EcgRejection.NOISY)
    }

    @Test fun burstNoiseIsRejectedEvenWhenItFillsLessThanHalfTheWindow() {
        // Clean ECG at 360 Hz, window start 1 s, plus sigma 0.5 mV Gaussian
        // noise on a limited time span: the whole-window median used to miss
        // these; the noisiest 2 s span must catch all three spans.
        val rate = SampleRate(360)
        for ((lo, hi) in listOf(5.0 to 7.0, 3.0 to 9.0, 4.0 to 6.0)) {
            val rnd = Random(1)
            val s = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
                val t = s0(seq, rate)
                cleanValues(ch, seq) + if (t in lo..hi) 0.5 * rnd.nextGaussian() else 0.0
            }
            assertRejected(EcgWindowPreparer.prepare(s, NS_PER_SECOND), EcgRejection.NOISY)
        }
    }

    // ---------- 5b. Snapshot-relative indexing, overflow and exact boundary ----------

    @Test fun partialSnapshotFromWindowStartMatchesFullSnapshot() {
        for (rate in listOf(SampleRate(360), SampleRate(500))) {
            for (start in listOf(NS_PER_SECOND, 1_500_000_000L, 2 * NS_PER_SECOND)) {
                val full = cleanSnapshot(rate)
                val ch = full.channel
                val rFull = EcgWindowPreparer.prepare(full, start)
                assertAccepted(rFull)
                val wFull = rFull as EcgWindow
                val first = ch.timeline.expectedThrough(start - 1) - 7
                val tail = full.size - first.toInt()
                val values = DoubleArray(tail) { full.valueAt(first.toInt() + it) }
                val quals = ByteArray(tail) { full.qualityAt(first.toInt() + it).toByte() }
                val rPartial = EcgWindowPreparer.prepare(TraceSnapshot(ch, first, values, quals), start)
                assertAccepted(rPartial)
                val wPartial = rPartial as EcgWindow
                for (i in 0 until OUTPUT_SAMPLES)
                    assertEquals("rate=$rate start=$start i=$i",
                        wFull.valueAt(i).toBits(), wPartial.valueAt(i).toBits())
                if (rate.numerator == 500L && rate.denominator == 1L) {
                    for (i in 0 until OUTPUT_SAMPLES) {
                        val seq = start / OUTPUT_STEP_NS + i
                        assertEquals(generator.sample(ch, seq).value, wFull.valueAt(i), 1e-9)
                    }
                }
            }
        }
    }

    @Test fun missingAndNonfiniteOneSecondIntoAShiftedWindow() {
        val rate = SampleRate(360)
        val start = NS_PER_SECOND
        val full = cleanSnapshot(rate)
        val ch = full.channel
        val idx = ch.timeline.expectedThrough(start + NS_PER_SECOND).toInt()
        val values = DoubleArray(full.size) { if (it == idx) Double.NaN else full.valueAt(it) }
        val quals = ByteArray(full.size) { full.qualityAt(it).toByte() }
        quals[idx] = SampleQuality.MISSING.ordinal.toByte()
        assertRejected(EcgWindowPreparer.prepare(TraceSnapshot(ch, 0, values, quals), start),
            EcgRejection.MISSING_SAMPLE)
        quals[idx] = SampleQuality.VALID.ordinal.toByte()
        assertRejected(EcgWindowPreparer.prepare(TraceSnapshot(ch, 0, values, quals), start),
            EcgRejection.NONFINITE_SAMPLE)
    }

    @Test fun hugeStartNsIsOutsideRecordWithoutOverflow() {
        val s = cleanSnapshot(SampleRate(360))
        assertRejected(EcgWindowPreparer.prepare(s, Long.MAX_VALUE), EcgRejection.OUTSIDE_RECORD)
        assertRejected(EcgWindowPreparer.prepare(s, Long.MAX_VALUE - WINDOW_NS), EcgRejection.OUTSIDE_RECORD)
    }

    @Test fun exactlyTenSecondsIsTheAcceptedBoundary() {
        val rate = SampleRate(360)
        val ch10 = RegularChannel("ecg", SignalKind.ECG, "mV", timeline(rate, 3600))
        val v10 = DoubleArray(3600) { generator.sample(ch10, it.toLong()).value }
        val q10 = ByteArray(3600) { SampleQuality.VALID.ordinal.toByte() }
        assertAccepted(EcgWindowPreparer.prepare(TraceSnapshot(ch10, 0, v10, q10), 0))
        val ch1 = RegularChannel("ecg", SignalKind.ECG, "mV", timeline(rate, 3599))
        val v1 = DoubleArray(3599) { generator.sample(ch1, it.toLong()).value }
        val q1 = ByteArray(3599) { SampleQuality.VALID.ordinal.toByte() }
        assertRejected(EcgWindowPreparer.prepare(TraceSnapshot(ch1, 0, v1, q1), 0),
            EcgRejection.OUTSIDE_RECORD)
    }

    // ---------- 6. Immutability ----------

    @Test fun prepareDoesNotMutateSnapshotAndCopiesAreDetached() {
        val s = cleanSnapshot(SampleRate(360))
        val ch = s.channel
        val n = s.size
        val before = DoubleArray(n) { s.valueAt(it) }
        EcgWindowPreparer.prepare(s, 0)
        val after = DoubleArray(n) { s.valueAt(it) }
        for (i in 0 until n) assertEquals(before[i].toBits(), after[i].toBits())
        val w = s.let { EcgWindowPreparer.prepare(it, 0) } as EcgWindow
        val copy = w.copyValues()
        copy[0] = 12345.0
        assertEquals(w.valueAt(0), w.copyValues()[0], 0.0)
        assertNotEquals(copy[0], w.valueAt(0), 0.0)
    }

    // ---------- 7. Through the engine ----------

    private fun engineSession(faults: List<Fault> = emptyList()): SessionEngine {
        val p = ReplayPlan(listOf(
            RegularChannel("ecg", SignalKind.ECG, "mV", RegularTimeline(SampleRate(360), 0, 4321))))
        val c = ManualClock()
        val e = SessionEngine(p, c, 17, faults).also { it.start() }
        var calls = 0
        while (e.status().state == EngineState.RUNNING) {
            c.advance(20_000_000L)
            while (e.tick(256)) check(++calls < 100_000)
        }
        assertEquals(EngineState.ENDED, e.status().state)
        return e
    }

    @Test fun engineSnapshotFeedsGateAndGateLeavesEngineUntouched() {
        val e = engineSession()
        val countsBefore = e.status().channels.single().counts
        val samplesBefore = (0 until e.snapshot("ecg").size).map { e.snapshot("ecg").sampleAt(it) }
        val r = EcgWindowPreparer.prepare(e.snapshot("ecg"), 0)
        assertAccepted(r)
        val countsAfter = e.status().channels.single().counts
        val samplesAfter = (0 until e.snapshot("ecg").size).map { e.snapshot("ecg").sampleAt(it) }
        assertEquals(countsBefore, countsAfter)
        assertEquals(samplesBefore, samplesAfter)
    }

    @Test fun engineDropoutInsideWindowIsMissingSample() {
        val e = engineSession(listOf(Fault("ecg", 50, FaultKind.DROP)))
        assertRejected(EcgWindowPreparer.prepare(e.snapshot("ecg"), 0), EcgRejection.MISSING_SAMPLE)
    }

    // ---------- 8. Documented limit ----------

    // A 1 Hz sine with no QRS complexes is now rejected with MOTION: the
    // motion gate sees a waveform that is not an ECG-like rhythm.
    @Test fun oneHzSineIsRejectedWithMotion() {
        val rate = SampleRate(500)
        val sine = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            sin(2 * PI * s0(seq, rate))
        }
        assertRejected(EcgWindowPreparer.prepare(sine, 0), EcgRejection.MOTION)
    }

    /**
     * Documented limit that remains: a train of Gaussian pulses that is not
     * an ECG (1 per second, 1 mV) is accepted. The gate measures waveform
     * engineering properties only; it does not detect that the signal is not
     * an ECG.
     */
    @Test fun documentedLimit_acceptsGaussianPulseTrainThatIsNotAnEcg() {
        val rate = SampleRate(500)
        val pulses = snapshot(rate, rate.ceilSamples(12 * NS_PER_SECOND)) { ch, seq ->
            val t = s0(seq, rate)
            var v = 0.0
            for (k in 0..11) v += exp(-0.5 * ((t - (0.5 + k)) / 0.02).pow(2))
            v
        }
        assertAccepted(EcgWindowPreparer.prepare(pulses, 0))
    }
}