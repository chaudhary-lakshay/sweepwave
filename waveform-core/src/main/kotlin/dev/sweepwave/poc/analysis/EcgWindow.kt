package dev.sweepwave.poc.analysis

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.NS_PER_SECOND
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Experimental, opt-in conversion of one 10 s window of retained raw ECG samples
 * into [OUTPUT_SAMPLES] samples at 500 Hz, or a typed rejection.
 *
 * This is a waveform engineering proof of concept only. It makes no clinical,
 * diagnostic or physiological claim, nothing in the app calls it, and no value
 * is ever synthesized across a gap: an incomplete window is rejected instead.
 */
const val WINDOW_NS: Long = 10 * NS_PER_SECOND
const val OUTPUT_RATE_HZ: Int = 500
const val OUTPUT_STEP_NS: Long = 2_000_000L
const val OUTPUT_SAMPLES: Int = 5000

/**
 * Experimental engineering values for this proof of concept. The older
 * threshold values were fixed before any measurement and were not changed
 * after measurement, but the noise metric was changed to the noisiest 2 s
 * span (sliding by 0.5 s) after the first synthetic artifact table showed
 * that bursts passed. The motion thresholds were chosen on development
 * records only. These are NOT clinical values and must not be used for any
 * medical decision.
 */
object EcgGateThresholds {
    const val MIN_RATE_HZ = 250
    const val MAX_RATE_HZ = 1000
    const val FLAT_SPAN_NS: Long = 2 * NS_PER_SECOND
    const val FLAT_STEP_NS: Long = NS_PER_SECOND / 2
    const val FLAT_RANGE_MV = 0.05
    const val CLIP_RUN_NS: Long = 20_000_000L
    const val MAX_RANGE_MV = 10.0
    const val MAX_BASELINE_SPAN_MV = 2.0
    const val MAX_NOISE_RATIO = 0.05
    // Chosen on development records only, see docs/ecg-signal-quality.md.
    const val MAX_INVERSE_KURTOSIS = 0.1426
    const val MAX_TEMPLATE_MISMATCH = 0.6740
}

/** First failing gate decides; ordering follows the documented check order. */
enum class EcgRejection {
    UNSUPPORTED_SIGNAL, UNSUPPORTED_RATE, OUTSIDE_RECORD, HISTORY_EVICTED,
    NOT_YET_COMPLETE, MISSING_SAMPLE, INVALID_SAMPLE, NONFINITE_SAMPLE,
    FLAT, CLIPPED, RANGE_TOO_LARGE, BASELINE_UNSTABLE, NOISY, MOTION
}

/** Engineering measurements of one candidate window, in millivolts unless named otherwise. */
data class EcgWindowMetrics(
    val rangeMv: Double,
    val lowestSpanRangeMv: Double,
    val longestExtremeRunNs: Long,
    val baselineSpanMv: Double,
    val noiseRatio: Double,
    val inverseKurtosis: Double,
    val templateMismatch: Double,
)

/** Outcome of preparing one candidate window: resampled values or a typed rejection. */
sealed interface EcgWindowResult {
    val startNs: Long
}

/**
 * An accepted 10 s window at 500 Hz. Values are a private copy taken at prepare
 * time; the underlying snapshot is never mutated and callers cannot write back.
 */
class EcgWindow internal constructor(
    override val startNs: Long,
    val firstSequence: Long,
    val endSequence: Long,
    val metrics: EcgWindowMetrics,
    private val values: DoubleArray,
) : EcgWindowResult {

    /** Number of output samples, always [OUTPUT_SAMPLES]. */
    val size: Int get() = values.size

    /** Resampled value at output index [i] in 0 until [size]. */
    fun valueAt(i: Int): Double {
        require(i in 0 until size)
        return values[i]
    }

    /** Output sample time; output i has time startNs + i * [OUTPUT_STEP_NS]. */
    fun timeNsAt(i: Int): Long {
        require(i in 0 until size)
        return startNs + i * OUTPUT_STEP_NS
    }

    /** Detached copy of the output values; mutating it cannot change this window. */
    fun copyValues(): DoubleArray = values.copyOf()
}

/** A rejected window. [metrics] is null for every rejection before [EcgRejection.FLAT]. */
data class RejectedEcgWindow(
    override val startNs: Long,
    val reason: EcgRejection,
    val metrics: EcgWindowMetrics?,
) : EcgWindowResult

/**
 * Prepares one candidate window from a detached [TraceSnapshot]. Read-only:
 * the snapshot is never modified and no value is invented for a gap or a bad
 * sample; any problem yields a typed [RejectedEcgWindow] instead. [prepare]
 * itself never throws for a bad signal; only a negative [startNs] is a
 * programming error.
 */
object EcgWindowPreparer {

    fun prepare(snapshot: TraceSnapshot, startNs: Long): EcgWindowResult {
        require(startNs >= 0)
        require(!snapshot.filtered) { "A filtered snapshot is not an analysis input" }
        val t = snapshot.channel.timeline
        val rate = t.rate
        fun rejected(reason: EcgRejection, metrics: EcgWindowMetrics? = null) =
            RejectedEcgWindow(startNs, reason, metrics)

        // 1. Signal kind and unit.
        if (snapshot.channel.kind != SignalKind.ECG || snapshot.channel.unit != "mV")
            return rejected(EcgRejection.UNSUPPORTED_SIGNAL)
        // 2. Sampling rate envelope (exact rational comparison).
        if (rate.numerator < EcgGateThresholds.MIN_RATE_HZ * rate.denominator ||
            rate.numerator > EcgGateThresholds.MAX_RATE_HZ * rate.denominator)
            return rejected(EcgRejection.UNSUPPORTED_RATE)
        // 3. Window must lie inside recorded coverage. The bound is checked
        // before end is formed so startNs + WINDOW_NS cannot overflow.
        if (startNs < t.firstOffsetNs || startNs > t.coverageEndNs - WINDOW_NS)
            return rejected(EcgRejection.OUTSIDE_RECORD)
        val end = startNs + WINDOW_NS
        // 4. Sequences with time in [startNs, end).
        val from = t.expectedThrough(startNs - 1)
        val to = t.expectedThrough(end - 1)
        if (from < snapshot.firstSequence) return rejected(EcgRejection.HISTORY_EVICTED)
        if (to > snapshot.firstSequence + snapshot.size) return rejected(EcgRejection.NOT_YET_COMPLETE)
        val n = (to - from).toInt()
        // Snapshot arrays are relative to firstSequence, not to the window.
        val base = (from - snapshot.firstSequence).toInt()
        // 5. Missing slots carry NaN; check the whole window BEFORE finiteness.
        for (i in 0 until n) if (snapshot.qualityAt(base + i) == SampleQuality.MISSING.ordinal)
            return rejected(EcgRejection.MISSING_SAMPLE)
        // 6. Any other non-valid quality.
        for (i in 0 until n) if (snapshot.qualityAt(base + i) != SampleQuality.VALID.ordinal)
            return rejected(EcgRejection.INVALID_SAMPLE)
        // 7. Finiteness of every value in the window.
        val x = DoubleArray(n)
        for (i in 0 until n) {
            val v = snapshot.valueAt(base + i)
            if (!v.isFinite()) return rejected(EcgRejection.NONFINITE_SAMPLE)
            x[i] = v
        }
        val times = LongArray(n) { t.timeAt(from + it) }

        // 8. Compute all metrics, then decide in gate order.
        var rangeMax = Double.NEGATIVE_INFINITY
        var rangeMin = Double.POSITIVE_INFINITY
        for (v in x) { if (v > rangeMax) rangeMax = v; if (v < rangeMin) rangeMin = v }
        val out = resample(t.firstOffsetNs, rate.numerator, rate.denominator, from, startNs, n, x)
        val motion = EcgMotionMetrics.compute(out)
        val metrics = EcgWindowMetrics(
            rangeMax - rangeMin,
            lowestSpanRange(x, times, startNs),
            longestExtremeRunNs(x, times, rangeMax, rangeMin),
            baselineSpanMv(out),
            noiseRatio(out),
            motion.inverseKurtosis,
            motion.templateMismatch,
        )
        if (metrics.lowestSpanRangeMv < EcgGateThresholds.FLAT_RANGE_MV)
            return rejected(EcgRejection.FLAT, metrics)
        if (metrics.longestExtremeRunNs >= EcgGateThresholds.CLIP_RUN_NS)
            return rejected(EcgRejection.CLIPPED, metrics)
        if (metrics.rangeMv > EcgGateThresholds.MAX_RANGE_MV)
            return rejected(EcgRejection.RANGE_TOO_LARGE, metrics)
        if (metrics.baselineSpanMv > EcgGateThresholds.MAX_BASELINE_SPAN_MV)
            return rejected(EcgRejection.BASELINE_UNSTABLE, metrics)
        if (metrics.noiseRatio > EcgGateThresholds.MAX_NOISE_RATIO)
            return rejected(EcgRejection.NOISY, metrics)
        if (metrics.inverseKurtosis > EcgGateThresholds.MAX_INVERSE_KURTOSIS ||
            metrics.templateMismatch > EcgGateThresholds.MAX_TEMPLATE_MISMATCH)
            return rejected(EcgRejection.MOTION, metrics)
        return EcgWindow(startNs, from, to, metrics, out)
    }

    /** Smallest max-min range of any raw 2 s span sliding by 0.5 s inside the window. */
    private fun lowestSpanRange(x: DoubleArray, times: LongArray, startNs: Long): Double {
        var lowest = Double.POSITIVE_INFINITY
        var k = 0L
        while (k * EcgGateThresholds.FLAT_STEP_NS + EcgGateThresholds.FLAT_SPAN_NS <= WINDOW_NS) {
            val lo = startNs + k * EcgGateThresholds.FLAT_STEP_NS
            val hi = lo + EcgGateThresholds.FLAT_SPAN_NS
            var spanMax = Double.NEGATIVE_INFINITY
            var spanMin = Double.POSITIVE_INFINITY
            var any = false
            for (i in x.indices) {
                if (times[i] in lo until hi) {
                    any = true
                    if (x[i] > spanMax) spanMax = x[i]
                    if (x[i] < spanMin) spanMin = x[i]
                }
            }
            if (any && spanMax - spanMin < lowest) lowest = spanMax - spanMin
            k++
        }
        return lowest
    }

    /**
     * Longest run of consecutive raw samples exactly equal to the window maximum
     * or exactly equal to the window minimum. Run length is time(last) - time(first).
     */
    private fun longestExtremeRunNs(x: DoubleArray, times: LongArray, highest: Double, lowest: Double): Long {
        var longest = 0L
        var runValue = Double.NaN
        var runStart = 0
        for (i in x.indices) {
            if (x[i] == highest || x[i] == lowest) {
                if (runValue == x[i]) longest = max(longest, times[i] - times[runStart])
                else { runValue = x[i]; runStart = i }
            } else {
                runValue = Double.NaN
            }
        }
        return longest
    }

    /** Largest minus smallest median of the ten 1 s (500 output sample) blocks. */
    private fun baselineSpanMv(out: DoubleArray): Double {
        var spanMax = Double.NEGATIVE_INFINITY
        var spanMin = Double.POSITIVE_INFINITY
        for (b in 0 until 10) {
            val m = median(out.copyOfRange(b * 500, b * 500 + 500))
            if (m > spanMax) spanMax = m
            if (m < spanMin) spanMin = m
        }
        return spanMax - spanMin
    }

    /**
     * noise / scale on the output. r[i] = x[i] - mean(x[i-5..i+5]) for i in
     * 5 until 4995; noise = the LARGEST median |r| over the seventeen 2 s
     * (1000 output sample) spans sliding by 0.5 s, so a noise burst confined
     * to less than half the window is still seen; scale = median of the five
     * 2 s (1000 output sample) block ranges; ratio is 0 when scale is 0.
     */
    private fun noiseRatio(x: DoubleArray): Double {
        val residuals = DoubleArray(4995 - 5) { i ->
            val idx = i + 5
            var acc = 0.0
            for (j in idx - 5..idx + 5) acc += x[j]
            abs(x[idx] - acc / 11.0)
        }
        var noise = 0.0
        for (k in 0..16) {
            val lo = max(0, k * 250 - 5)
            val hi = min(4990, k * 250 + 995)
            val m = median(residuals.copyOfRange(lo, hi))
            if (m > noise) noise = m
        }
        val ranges = DoubleArray(5) { b ->
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            for (j in 0 until 1000) {
                val v = x[b * 1000 + j]
                if (v > hi) hi = v
                if (v < lo) lo = v
            }
            hi - lo
        }
        val scale = median(ranges)
        return if (scale == 0.0) 0.0 else noise / scale
    }

    /** Median; for an even count, the mean of the two middle values. [scratch] is sorted in place. */
    private fun median(scratch: DoubleArray): Double {
        scratch.sort()
        val n = scratch.size
        return if (n % 2 == 1) scratch[n / 2] else (scratch[n / 2 - 1] + scratch[n / 2]) / 2.0
    }

    /**
     * Windowed-sinc resampler onto the exact 500 Hz output grid. Only samples
     * inside the window are used, so the renormalised edges (about 65 ms at
     * each end, up to 130 ms at 250 Hz) are less accurate; they lie outside
     * the central [2 s, 8 s) of the window.
     */
    internal fun resample(
        firstOffsetNs: Long, numerator: Long, denominator: Long,
        from: Long, startNs: Long, n: Int, x: DoubleArray,
    ): DoubleArray {
        val num = numerator.toDouble()
        val den = denominator.toDouble()
        val rate = num / den
        val widen = max(1.0, rate / 500.0)
        val half = 32.5 * widen
        val fc2 = min(1.0, 500.0 / rate)
        val out = DoubleArray(OUTPUT_SAMPLES)
        for (i in 0 until OUTPUT_SAMPLES) {
            val p = ((startNs + i * OUTPUT_STEP_NS - firstOffsetNs).toDouble() * num / den / 1e9) - from
            val lo = ceil(p - half).toInt()
            val hi = floor(p + half).toInt()
            var wsum = 0.0
            var acc = 0.0
            var j = if (lo < 0) 0 else lo
            while (j <= hi && j < n) {
                val d = p - j
                val u = fc2 * d
                val sinc = if (abs(u) < 1e-12) 1.0 else sin(PI * u) / (PI * u)
                val w = sinc * 0.5 * (1.0 + cos(PI * d / half))
                acc += w * x[j]
                wsum += w
                j++
            }
            out[i] = if (wsum != 0.0) acc / wsum else Double.NaN
        }
        return out
    }
}