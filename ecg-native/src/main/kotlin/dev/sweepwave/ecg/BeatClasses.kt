package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.OUTPUT_STEP_NS

/**
 * The six beat classes of the model output, in the order of the model
 * output 0..5. SINUS is every beat that is not ventricular, paced or
 * fusion; model output, no diagnosis; it cannot show or exclude a PAC.
 */
enum class BeatClass(val text: String) {
    NONE("none"),
    SINUS("sinus"),
    VPC("vpc"),
    PACED("paced"),
    FUSION("fusion"),
    UNKNOWN("unknown"),
}

/** One beat class result: a class, a TIE, or why there is none. */
sealed interface BeatClassValue {
    data class Of(val beatClass: BeatClass) : BeatClassValue
    object Tie : BeatClassValue
    /** [coverage] is set only for NOT_ANALYSED. */
    data class Unavailable(val reason: NoValue, val coverage: Coverage? = null) : BeatClassValue
}

/**
 * The class of the beat at [beat]: the most frequent class among the
 * samples of the QRS region that are not none; if all samples are none
 * the class is none; a tie for the most samples is TIE. Leaving out
 * none follows the upstream reader. Eligibility is exactly the
 * availability of the QRS duration ([measureBeat] measured); no second
 * eligibility rule. [beats] holds the 5000 values 0..5 of the window of
 * the beat; no threshold, no use of timing.
 */
fun AnnotationState.beatClass(beat: BeatRef, beats: ByteArray): BeatClassValue {
    require(beats.size == EcgModel.SAMPLES) { "beat class size ${beats.size}" }
    for (b in beats) require(b.toInt() in 0..5) { "beat class byte ${b.toInt()}" }
    val first: Int
    val last: Int
    when (val measured = measureBeat(beat, Interval.QRS)) {
        is IntervalValue.Unavailable ->
            return BeatClassValue.Unavailable(measured.reason, measured.coverage)
        is IntervalValue.Measured -> {
            val start = windowStartNs(beat.window)
            val from = Math.floorDiv(measured.fromNs - start, OUTPUT_STEP_NS)
            val to = Math.floorDiv(measured.toNs - start, OUTPUT_STEP_NS)
            require(start + from * OUTPUT_STEP_NS == measured.fromNs) {
                "onset ${measured.fromNs} is not on the output step"
            }
            require(start + to * OUTPUT_STEP_NS == measured.toNs) {
                "offset ${measured.toNs} is not on the output step"
            }
            require(from >= 0 && to < beats.size) { "samples $from..$to outside the window" }
            first = from.toInt()
            last = to.toInt()
        }
    }
    // Count the classes without NONE: none could outvote the class in a
    // wide QRS (document, part 2, rule 2).
    val counts = IntArray(BeatClass.entries.size)
    var nonNone = 0
    for (i in first..last) {
        val c = beats[i].toInt()
        if (c == BeatClass.NONE.ordinal) continue
        counts[c]++
        nonNone++
    }
    if (nonNone == 0) return BeatClassValue.Of(BeatClass.NONE)
    var bestCount = 0
    for (c in 1 until counts.size) if (counts[c] > bestCount) bestCount = counts[c]
    val winners = (1 until counts.size).count { counts[it] == bestCount }
    return if (winners > 1) BeatClassValue.Tie
    else BeatClassValue.Of(BeatClass.entries[(1 until counts.size).first { counts[it] == bestCount }])
}

/** A candidate is not a confirmed PVC; model output only, no threshold,
 * no timing. */
fun isVpcLike(value: BeatClassValue): Boolean =
    value is BeatClassValue.Of && value.beatClass == BeatClass.VPC

/** First line of the beats CSV. */
const val BEATS_HEADER = "id,window,qrs_onset_ns,class,reason"

/**
 * The rows of one record without the header: one row per QRS region in
 * the order of the regions file. Exactly one of class (none, sinus,
 * vpc, paced, fusion, unknown, TIE) and reason is filled. [beatsOf]
 * gives the 5000 values 0..5 of each window; a window without an array
 * has no regions, and if it has one, this refuses.
 */
fun beatRows(id: String, state: AnnotationState, beatsOf: (window: Int) -> ByteArray?): String {
    val out = StringBuilder()
    for (r in state.regions.filter { it.wave == Wave.QRS }) {
        val beats = beatsOf(r.window)
        require(beats != null) { "window ${r.window} has QRS regions but no beat class array" }
        val (classText, reason) = when (val value = state.beatClass(BeatRef(state.run, r.window, r.onsetNs), beats)) {
            is BeatClassValue.Of -> value.beatClass.text to ""
            BeatClassValue.Tie -> "TIE" to ""
            is BeatClassValue.Unavailable -> "" to value.reason.name
        }
        out.append(id).append(',').append(r.window).append(',').append(r.onsetNs).append(',')
            .append(classText).append(',').append(reason).append('\n')
    }
    return out.toString()
}