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