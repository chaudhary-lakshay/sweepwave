package dev.sweepwave.poc.analysis

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Experimental engineering measures on the 5000-sample 500 Hz output of one
 * window. No clinical meaning; waveform engineering proof of concept only.
 *
 * inverseKurtosis: 1 / kurtosis (floored at 1e-3) of the mean-removed fast
 * difference signal in seven 4 s spans; a motion-like, more noise-shaped
 * signal has a lower kurtosis, so a higher value here.
 *
 * templateMismatch: 1 - (25th percentile of the correlation of each beat
 * with the per-column median template). Fewer than 3 usable beats counts
 * as a mismatch (2.0), so very slow rhythms and long pauses are rejected;
 * ectopic rhythms raise the mismatch.
 */
internal object EcgMotionMetrics {

    class Result(val inverseKurtosis: Double, val templateMismatch: Double)

    /** Pure; [x] is never modified. */
    fun compute(x: DoubleArray): Result {
        // 1000 samples at 100 Hz: mean of each five output samples.
        val y = DoubleArray(1000) { i ->
            (x[5 * i] + x[5 * i + 1] + x[5 * i + 2] + x[5 * i + 3] + x[5 * i + 4]) / 5.0
        }
        val b = rmed(rmed(y, 21), 61)
        val d = DoubleArray(1000) { i -> y[i] - b[i] }
        // scale = median of the five 2 s block ranges of d.
        val scales = DoubleArray(5) { blk ->
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            for (j in 0 until 200) {
                val v = d[blk * 200 + j]
                if (v > hi) hi = v
                if (v < lo) lo = v
            }
            hi - lo
        }
        scales.sort()
        if (scales[2] <= 0.0) return Result(9.0, 9.0)
        val ma3 = ma(y, 3)
        val ma13 = ma(y, 13)
        val q = DoubleArray(1000) { i -> ma3[i] - ma13[i] }
        // inverseKurtosis from the seven 4 s spans, start every 1 s.
        var minK = Double.POSITIVE_INFINITY
        for (start in 0..600 step 100) {
            var sum = 0.0
            for (j in start until start + 400) sum += q[j]
            val mean = sum / 400.0
            var m2 = 0.0
            var m4 = 0.0
            for (j in start until start + 400) {
                val s = q[j] - mean
                val s2 = s * s
                m2 += s2
                m4 += s2 * s2
            }
            m2 /= 400.0
            m4 /= 400.0
            val k = if (m2 > 0.0) m4 / (m2 * m2) else 0.0
            if (k < minK) minK = k
        }
        val inverseKurtosis = 1.0 / max(minK, 1e-3)
        // Envelope e = sqrt(ma(q*q, 11)); q*q >= 0 and the sums are direct,
        // so the argument of sqrt is never negative.
        val e = DoubleArray(1000) { i -> sqrt(maSq(q, i)) }
        val tops = DoubleArray(5) { blk ->
            var hi = Double.NEGATIVE_INFINITY
            for (j in 0 until 200) {
                val v = e[blk * 200 + j]
                if (v > hi) hi = v
            }
            hi
        }
        tops.sort()
        val top = tops[2]
        // Greedy peak picking on e, 50 samples excluded around each peak.
        val ee = e.copyOf()
        val peaks = mutableListOf<Int>()
        while (true) {
            var idx = 0
            for (j in 1 until ee.size) if (ee[j] > ee[idx]) idx = j
            val v = ee[idx]
            if (v < 0.4 * top || v <= 0.0) break
            peaks += idx
            for (j in max(0, idx - 25) until min(ee.size, idx + 26)) ee[j] = 0.0
        }
        // 31-sample beats fully inside the 1000 samples.
        val beats = peaks.filter { it >= 15 && it + 16 <= 1000 }
            .map { i -> DoubleArray(31) { j -> d[i - 15 + j] } }
        if (beats.size < 3) return Result(inverseKurtosis, 2.0)
        val n = beats.size
        // Per-column median over the beats (even count: mean of the middle two).
        val t = DoubleArray(31) { j ->
            val col = DoubleArray(n) { beats[it][j] }
            col.sort()
            if (n % 2 == 1) col[n / 2] else (col[n / 2 - 1] + col[n / 2]) / 2.0
        }
        var tMean = 0.0
        for (v in t) tMean += v
        tMean /= 31.0
        var tEnergy = 0.0
        for (j in 0 until 31) {
            t[j] -= tMean
            tEnergy += t[j] * t[j]
        }
        // Correlation of each mean-removed beat with the template.
        val r = DoubleArray(n) { row ->
            var mean = 0.0
            for (v in beats[row]) mean += v
            mean /= 31.0
            var dot = 0.0
            var energy = 0.0
            for (j in 0 until 31) {
                val z = beats[row][j] - mean
                dot += z * t[j]
                energy += z * z
            }
            val den = sqrt(energy * tEnergy)
            dot / if (den > 0.0) den else 1.0
        }
        r.sort()
        // 25th percentile, linear interpolation at position 0.25 * (n - 1).
        val pos = 0.25 * (n - 1)
        val lo = pos.toInt()
        val p25 = r[lo] + (r[min(lo + 1, n - 1)] - r[lo]) * (pos - lo)
        return Result(inverseKurtosis, 1.0 - p25)
    }

    /** Edge-repeated access: indices below 0 or above the end clamp to the edge value. */
    private fun edge(x: DoubleArray, i: Int): Double = x[i.coerceIn(0, x.size - 1)]

    /** Moving mean, edge values repeated; [k] is odd. Direct sum per output. */
    private fun ma(x: DoubleArray, k: Int): DoubleArray {
        val h = k / 2
        return DoubleArray(x.size) { i ->
            var acc = 0.0
            for (j in -h..h) acc += edge(x, i + j)
            acc / k
        }
    }

    /** ma of the squares q*q, direct sum per output (never negative). */
    private fun maSq(q: DoubleArray, i: Int): Double {
        var acc = 0.0
        for (j in -5..5) acc += edge(q, i + j) * edge(q, i + j)
        return acc / 11.0
    }

    /** Running median with edge padding; [k] is odd, window reused per output. */
    private fun rmed(x: DoubleArray, k: Int): DoubleArray {
        val h = k / 2
        val scratch = DoubleArray(k)
        return DoubleArray(x.size) { i ->
            for (j in 0 until k) scratch[j] = edge(x, i - h + j)
            scratch.sort()
            scratch[h]
        }
    }
}