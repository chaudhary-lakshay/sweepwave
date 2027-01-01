package dev.sweepwave.ecg

/** One selected interval drawn as a line between two record times. */
data class IntervalLine(val interval: Interval, val fromNs: Long, val toNs: Long)

/** The measured intervals of one beat, in the order of [Interval]. */
fun intervalLines(state: AnnotationState, beat: BeatRef): List<IntervalLine> =
    Interval.entries.mapNotNull { interval ->
        when (val value = state.measureBeat(beat, interval)) {
            is IntervalValue.Measured -> IntervalLine(interval, value.fromNs, value.toNs)
            is IntervalValue.Unavailable -> null
        }
    }

/** Drawing level of one interval, top to bottom: CENTRE 0, PR and QT 1, QRS 2.
 * PR and QT only touch at the QRS onset. */
fun lineLevel(interval: Interval): Int = when (interval) {
    Interval.CENTRE -> 0
    Interval.PR, Interval.QT -> 1
    Interval.QRS -> 2
}

/** Number of line levels; see [lineLevel]. */
const val LINE_LEVELS = 3

/** Y pixel of [level] within a padding of [paddingPx], strictly inside it. */
fun lineY(level: Int, paddingPx: Float): Float {
    require(level in 0 until LINE_LEVELS) { "level $level of $LINE_LEVELS" }
    return paddingPx * (level + 1) / (LINE_LEVELS + 1)
}