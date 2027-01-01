package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.MAX_RESULT_AGE_NS
import dev.sweepwave.poc.analysis.OWNED_TO_NS

/** Why a QRS rate has no value, in the check order of the rule table;
 * STALE belongs to the latest rate only. */
enum class NoRate { STALE_RUN, NOT_ANALYSED, TOO_FEW, LOW_COVERAGE, STALE }

/** One QRS rate result. [Rate.intervals] holds the measured centre values
 * of the window in time order; the [RateValue.NoRateValue.intervals] and
 * [RateValue.NoRateValue.coveredNs] are filled whenever the window is
 * ANALYSED and of this run. */
sealed interface RateValue {
    /** [milliPerMinute] is the rate in thousandths per minute. */
    data class Rate(val window: Int, val intervals: List<Long>, val coveredNs: Long, val milliPerMinute: Long) : RateValue

    data class NoRateValue(
        val reason: NoRate,
        val coverage: Coverage? = null,
        val window: Int? = null,
        val intervals: Int? = null,
        val coveredNs: Long? = null,
    ) : RateValue
}

/** The Measured CENTRE values of the QRS regions of [window] in time
 * order, from [measureBeat]; no second interval rule. */
fun AnnotationState.centreIntervals(window: Int): List<Long> =
    centreMeasured(window).map { it.ns }

private fun AnnotationState.centreMeasured(window: Int): List<IntervalValue.Measured> =
    regions.filter { it.window == window && it.wave == Wave.QRS }
        .mapNotNull { measureBeat(BeatRef(run, window, it.onsetNs), Interval.CENTRE) as? IntervalValue.Measured }

/** One measured QRS centre value for the axis row: [fromNs] and [toNs] are
 * the centres of the two QRS regions, [text] is the interval in whole
 * milliseconds, half up, digits only. */
data class CentreMark(val fromNs: Long, val toNs: Long, val text: String)

/** Every measured CENTRE value of every ANALYSED window in time order, from
 * [measureBeat]; no second interval rule. */
fun AnnotationState.centreMarks(): List<CentreMark> {
    val out = ArrayList<CentreMark>()
    for (k in 0 until windowCount) {
        for (m in centreMeasured(k)) {
            out.add(CentreMark(m.fromNs, m.toNs,
                Math.floorDiv(m.ns + 500_000L, 1_000_000L).toString()))
        }
    }
    return out
}

/** The window rate, rule 2 of the document. Integer arithmetic only. */
fun AnnotationState.windowRate(run: Long, window: Int): RateValue {
    require(window in 0 until windowCount) { "window $window of $windowCount" }
    if (run != this.run) return RateValue.NoRateValue(NoRate.STALE_RUN)
    val state = coverage.firstOrNull { it.window == window }?.state ?: Coverage.NOT_COVERED
    if (state != Coverage.ANALYSED) return RateValue.NoRateValue(NoRate.NOT_ANALYSED, state, window)
    val intervals = centreIntervals(window)
    val covered = intervals.sum()
    if (intervals.size < 3) {
        return RateValue.NoRateValue(NoRate.TOO_FEW, null, window, intervals.size, covered)
    }
    if (covered < 3_000_000_000L) {
        return RateValue.NoRateValue(NoRate.LOW_COVERAGE, null, window, intervals.size, covered)
    }
    return RateValue.Rate(window, intervals, covered, 60_000_000_000_000L * intervals.size / covered)
}

/** The latest rate at [playheadNs], rule 3: the newest window that is
 * settled (not PENDING), its rate or its reason. A window settled as LATE
 * is settled. Exactly 12 s of age is not stale, 1 ns more is. Restart
 * clears everything, so a restarted state has no settled window. */
fun AnnotationState.latestRate(playheadNs: Long): RateValue {
    val latest = newestSettled()
    if (latest < 0) return RateValue.NoRateValue(NoRate.NOT_ANALYSED, Coverage.PENDING)
    if (playheadNs - (windowStartNs(latest) + OWNED_TO_NS) > MAX_RESULT_AGE_NS) {
        val analysed = coverage.firstOrNull { it.window == latest }?.state == Coverage.ANALYSED
        val intervals = if (analysed) centreIntervals(latest) else emptyList()
        return RateValue.NoRateValue(NoRate.STALE, null, latest,
            if (analysed) intervals.size else null, if (analysed) intervals.sum() else null)
    }
    return windowRate(run, latest)
}

/** The newest settled (not PENDING) window index, or -1 without one; the
 * single rule behind [latestRate] and [latestRateStaleNs]. */
private fun AnnotationState.newestSettled(): Int {
    var latest = -1
    for (k in 0 until windowCount) {
        val state = coverage.firstOrNull { it.window == k }?.state ?: continue
        if (state != Coverage.PENDING) latest = k
    }
    return latest
}

/** The last playhead time at which [latestRate] is not STALE for the newest
 * settled window: its owned span end plus MAX_RESULT_AGE_NS; null without a
 * settled window. */
fun AnnotationState.latestRateStaleNs(): Long? {
    val latest = newestSettled()
    if (latest < 0) return null
    return windowStartNs(latest) + OWNED_TO_NS + MAX_RESULT_AGE_NS
}

/** The QRS centre timing change of one run: number of measured intervals,
 * number of pairs, mean absolute difference of the pairs (null below 10
 * pairs), shortest, median and longest interval. A pair: the second
 * interval belongs to the next QRS region of the same window after the one
 * of the first; a region without a measured value between them breaks the
 * chain. The median of an even count is the floor of the mean of the two
 * middle values. */
data class Spread(
    val intervals: Int,
    val pairs: Int,
    val meanChangeNs: Long?,
    val minNs: Long?,
    val medianNs: Long?,
    val maxNs: Long?,
)

/** The timing change over all ANALYSED windows of the run; see [Spread]. */
fun AnnotationState.spread(): Spread {
    var count = 0
    var pairs = 0
    var sumDiff = 0L
    val all = ArrayList<Long>()
    for (k in 0 until windowCount) {
        val measured = centreMeasured(k)
        count += measured.size
        all += measured.map { it.ns }
        for (i in 1 until measured.size) {
            // A pair: the second starts at the QRS at which the first ends.
            if (measured[i].fromNs == measured[i - 1].toNs) {
                pairs++
                sumDiff += Math.abs(measured[i].ns - measured[i - 1].ns)
            }
        }
    }
    val sorted = all.sorted()
    val median = when {
        sorted.isEmpty() -> null
        sorted.size % 2 == 1 -> sorted[sorted.size / 2]
        else -> Math.floorDiv(sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2], 2)
    }
    return Spread(count, pairs,
        if (pairs >= 10) Math.floorDiv(sumDiff, pairs) else null,
        sorted.firstOrNull(), median, sorted.lastOrNull())
}

/** First line of the rates CSV. */
const val RATES_HEADER = "id,window,state,intervals,covered_ns,rate_mpm,reason"

/** First line of the spread CSV. */
const val SPREAD_HEADER = "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason"

/** The rows of one record without the header: one row per window in time
 * order. intervals and covered_ns are empty unless ANALYSED; exactly one
 * of rate_mpm and reason is filled. */
fun rateRows(id: String, state: AnnotationState): String {
    val out = StringBuilder()
    for (k in 0 until state.windowCount) {
        val stateName = (state.coverage.firstOrNull { it.window == k }?.state ?: Coverage.NOT_COVERED).name
        when (val value = state.windowRate(state.run, k)) {
            is RateValue.Rate -> out.append(id).append(',').append(k).append(',')
                .append(stateName).append(',').append(value.intervals.size).append(',')
                .append(value.coveredNs).append(',').append(value.milliPerMinute).append(",\n")
            is RateValue.NoRateValue -> out.append(id).append(',').append(k).append(',')
                .append(stateName).append(',')
                .append(value.intervals?.toString() ?: "")
                .append(',')
                .append(value.coveredNs?.toString() ?: "")
                .append(",")
                .append(",")
                .append(value.reason.name).append('\n')
        }
    }
    return out.toString()
}

/** The one row of one record; mean_change_ns is empty and reason is
 * TOO_FEW_PAIRS below 10 pairs, min, median and max are empty when there
 * is no interval. */
fun spreadRow(id: String, state: AnnotationState): String {
    val s = state.spread()
    fun orEmpty(v: Long?) = v?.toString() ?: ""
    val reason = if (s.pairs < 10) "TOO_FEW_PAIRS" else ""
    return listOf(id, s.intervals.toString(), s.pairs.toString(), orEmpty(s.meanChangeNs),
        orEmpty(s.minNs), orEmpty(s.medianNs), orEmpty(s.maxNs), reason).joinToString(",") + "\n"
}