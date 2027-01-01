package dev.sweepwave.ecg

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