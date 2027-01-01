package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.OWNED_FROM_NS
import dev.sweepwave.poc.analysis.OWNED_TO_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import java.util.Locale

/** Always-visible disclaimer, the quoted block of the protocol "States on screen". */
const val DISCLAIMER =
    "RESEARCH DEMO, NOT FOR DIAGNOSIS. Prerecorded public ECG. Model output, may be wrong. " +
        "The signal gate and event stitching FAILED their acceptance tests."

/** Record seconds with 3 decimals, rounded half up; refuses negative times. */
fun seconds(ns: Long): String {
    require(ns >= 0) { "negative time $ns" }
    val scaled = Math.floorDiv(ns + 500_000L, 1_000_000L)
    return "${scaled / 1000}.${String.format(Locale.ROOT, "%03d", scaled % 1000)} s"
}

/** One on-screen coverage state; REJECTED and FAILED carry their reason. */
fun coverageText(span: CoverageSpan): String = when (span.state) {
    Coverage.NOT_COVERED -> "NOT COVERED"
    Coverage.PENDING -> "PENDING"
    Coverage.ANALYSED -> "ANALYSED"
    Coverage.REJECTED -> "REJECTED " + requireNotNull(span.reason) { "rejected without a reason" }
    Coverage.FAILED -> "FAILED " + requireNotNull(span.reason) { "failed without a reason" }
    Coverage.LATE -> "LATE"
}

/** Cross-check status of one region. */
fun checkText(check: CrossCheck): String = when (check) {
    CrossCheck.AGREED -> "agreed with the neighbouring window"
    CrossCheck.DISAGREED -> "disagreed with the neighbouring window"
    CrossCheck.NOT_CROSS_CHECKED -> "not cross-checked"
}

/** Three lines: class, ends in record seconds, then the cross-check status. */
fun regionText(r: WaveRegion): String {
    val onset = if (r.cutStart) "onset cut at ${seconds(r.onsetNs)}" else "onset ${seconds(r.onsetNs)}"
    val offset = if (r.cutEnd) "offset cut at ${seconds(r.offsetNs)}" else "offset ${seconds(r.offsetNs)}"
    val check = if (r.uncertain) "UNCERTAIN: " + checkText(r.check) else checkText(r.check)
    return "${r.wave.name} region, model output, unvalidated\n$onset, $offset\n$check"
}

/** The "when" text of one unavailable reason. NOT_ANALYSED carries its coverage. */
fun reasonText(value: IntervalValue.Unavailable): String = when (value.reason) {
    NoValue.STALE_RUN -> "earlier run"
    NoValue.NOT_ANALYSED -> "not analysed " +
        requireNotNull(value.coverage) { "NOT_ANALYSED without a coverage" }.name
    NoValue.OVERLAP -> "regions overlap"
    NoValue.SPLIT_QRS -> "QRS may be split"
    NoValue.AMBIGUOUS -> "ambiguous waves"
    NoValue.CUT -> "cut at window edge"
    NoValue.SPAN_EDGE -> "near window edge"
    NoValue.MISSING_P -> "no P found"
    NoValue.MISSING_T -> "no T found"
    NoValue.DISAGREED -> "neighbour disagrees"
    NoValue.NO_LENGTH -> "one-sample wave"
}

/** Whole milliseconds, rounded half up; refuses negative times. */
fun msText(ns: Long): String {
    require(ns >= 0) { "negative ns $ns" }
    return "${Math.floorDiv(ns + 500_000L, 1_000_000L)} ms"
}

/** Name of one interval type on screen. */
fun intervalName(interval: Interval): String = when (interval) {
    Interval.PR -> "PR"
    Interval.QRS -> "QRS duration"
    Interval.QT -> "QT"
    Interval.CENTRE -> "QRS centre to centre"
}

/** Four lines, in the order PR, QRS, QT, CENTRE: name, model side, reference side. */
fun beatText(state: AnnotationState, beat: BeatRef, reference: List<ReferenceWave>): String {
    fun line(interval: Interval): String {
        val model = when (val value = state.measureBeat(beat, interval)) {
            is IntervalValue.Measured -> msText(value.ns)
            is IntervalValue.Unavailable -> "unavailable, " + reasonText(value)
        }
        val ref = when (val ref = state.referenceFor(beat, interval, reference)) {
            is ReferenceValue.Given -> when (val value = ref.value) {
                is IntervalValue.Measured -> "reference (LUDB): " + msText(value.ns)
                is IntervalValue.Unavailable -> "reference (LUDB): none, " + value.reason.name
            }
            ReferenceValue.NoReference -> "no reference"
            ReferenceValue.Unmatched -> "reference (LUDB): none, no match"
        }
        return intervalName(interval) + ": " + model + " | " + ref
    }
    return Interval.entries.joinToString("\n", transform = ::line)
}

/** Text of a tapped region that has no QRS beat in its window. */
fun noBeatText(region: WaveRegion): String =
    "no QRS for this ${region.wave.name} in its window, nothing measured"

/** Text of a tap on nothing: why no interval is measured at [timeNs]. */
fun emptyTapText(state: AnnotationState, timeNs: Long?): String {
    if (timeNs == null) return "no region"
    // Coverage covers [firstNs, endNs) without gap, so a time outside it has no span.
    val span = state.coverage.firstOrNull { timeNs in it.fromNs until it.toNs } ?: return "no region"
    return if (span.state == Coverage.ANALYSED) "no region here"
    else "nothing measured here: " + coverageText(span)
}

/** The intervals CSV: the header, then the rows of [intervalRows]. */
fun intervalsCsv(id: String, state: AnnotationState, reference: List<ReferenceWave>): String =
    INTERVALS_HEADER + "\n" + intervalRows(id, state, reference)

/** Header of the regions CSV, as [dev.sweepwave.ecg] bench output writes it. */
const val REGIONS_HEADER = "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check"

/** The regions CSV text: header, then one "\n"-terminated line per region. */
fun regionsCsv(id: String, regions: List<WaveRegion>): String {
    val out = StringBuilder(REGIONS_HEADER).append('\n')
    for (r in regions) {
        out.append(id).append(',').append(r.window).append(',').append(r.wave.name).append(',')
            .append(r.onsetNs).append(',').append(r.offsetNs).append(',')
            .append(r.cutStart).append(',').append(r.cutEnd).append(',').append(r.check.name).append('\n')
    }
    return out.toString()
}

// --- QRS rate and timing change texts ---------------------------------------

/** Thousandths per minute with one decimal, half up; integer arithmetic. */
private fun perMinuteText(milliPerMinute: Long): String {
    val tenths = Math.floorDiv(milliPerMinute + 50L, 100L)
    return "${tenths / 10}.${tenths % 10}"
}

/** Nanoseconds as seconds with one decimal, half up; integer arithmetic. */
private fun secondsTenthsText(ns: Long): String {
    val tenths = Math.floorDiv(ns + 50_000_000L, 100_000_000L)
    return "${tenths / 10}.${tenths % 10}"
}

/** Seconds of the owned span edge; without decimals when whole. */
private fun spanSecondText(ns: Long): String =
    if (ns % NS_PER_SECOND == 0L) "${ns / NS_PER_SECOND}"
    else "${Math.floorDiv(ns, NS_PER_SECOND)}." +
        String.format(Locale.ROOT, "%03d", Math.floorMod(ns, NS_PER_SECOND) / 1_000_000)

/** The reason of a rate without a value, in words. */
private fun rateReasonText(value: RateValue.NoRateValue): String = when (value.reason) {
    NoRate.STALE_RUN -> "earlier run"
    NoRate.NOT_ANALYSED -> "not analysed " +
        requireNotNull(value.coverage) { "NOT_ANALYSED without a coverage" }.name
    NoRate.TOO_FEW -> "too few intervals"
    NoRate.LOW_COVERAGE -> "too little covered"
    NoRate.STALE -> "older than 12 s"
}

/** One value: the rate with one decimal, or the reason in words. */
fun rateText(value: RateValue): String = when (value) {
    is RateValue.Rate -> perMinuteText(value.milliPerMinute) + " per minute"
    is RateValue.NoRateValue -> rateReasonText(value)
}

/** The coverage band text of one rate. */
fun bandRateText(value: RateValue): String = when (value) {
    is RateValue.Rate -> "QRS rate " + perMinuteText(value.milliPerMinute) + "/min"
    is RateValue.NoRateValue -> "no QRS rate: " + rateReasonText(value)
}

/** One line: the latest rate with its span, count and covered time. */
fun latestRateText(state: AnnotationState, playheadNs: Long): String {
    fun span(window: Int): String {
        val start = state.windowStartNs(window)
        return "${spanSecondText(start + OWNED_FROM_NS)} to ${spanSecondText(start + OWNED_TO_NS)} s"
    }
    return when (val value = state.latestRate(playheadNs)) {
        is RateValue.Rate -> "QRS rate (model, ${span(value.window)}): " +
            rateText(value) + ", ${value.intervals.size} intervals, " +
            secondsTenthsText(value.coveredNs) + " of " +
            secondsTenthsText(OWNED_TO_NS - OWNED_FROM_NS) + " s covered"
        is RateValue.NoRateValue -> {
            val head = value.window?.let { "QRS rate (model, ${span(it)})" } ?: "QRS rate (model)"
            head + ": unavailable, " + rateReasonText(value)
        }
    }
}

/** The accuracy-check sentence: the document says the screen text says so
 * when a limit fails. */
const val RATE_CHECK_TEXT =
    "The accuracy check of the QRS rate failed (limit B3). Experimental, not for diagnosis."

/** The rate info block: the latest rate line, the timing change line, then
 * [RATE_CHECK_TEXT]. */
fun rateInfoText(state: AnnotationState, playheadNs: Long): String =
    latestRateText(state, playheadNs) + "\n" + spreadText(state) + "\n" + RATE_CHECK_TEXT

/** One coverage band label: the coverage text; an ANALYSED span with a
 * window also carries the window rate. */
fun bandText(span: CoverageSpan, state: AnnotationState): String = coverageText(span) +
    (if (span.state == Coverage.ANALYSED && span.window != null)
        ", " + bandRateText(state.windowRate(state.run, span.window)) else "")

/** The rates CSV: the header, then the rows. */
fun ratesCsv(id: String, state: AnnotationState): String = RATES_HEADER + "\n" + rateRows(id, state)

/** The spread CSV: the header, then the row. */
fun spreadCsv(id: String, state: AnnotationState): String = SPREAD_HEADER + "\n" + spreadRow(id, state)

/** One line: the QRS centre timing change, named "not HRV". Whole ms,
 * half up. */
fun spreadText(state: AnnotationState): String {
    val s = state.spread()
    fun ms(ns: Long) = Math.floorDiv(ns + 500_000L, 1_000_000L)
    val mean = s.meanChangeNs
    val min = s.minNs
    val median = s.medianNs
    val max = s.maxNs
    if (mean == null || min == null || median == null || max == null) {
        return "QRS centre timing change (not HRV): unavailable, ${s.pairs} of 10 pairs"
    }
    return "QRS centre timing change (not HRV): ${ms(mean)} ms mean, " +
        "intervals ${ms(min)} to ${ms(max)}, median ${ms(median)} ms, " +
        "${s.intervals} intervals, ${s.pairs} pairs"
}