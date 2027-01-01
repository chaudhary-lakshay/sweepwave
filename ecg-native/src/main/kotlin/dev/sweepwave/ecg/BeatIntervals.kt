package dev.sweepwave.ecg

/** The four measured interval types of the interval demo. */
enum class Interval { PR, QRS, QT, CENTRE }

/** Why a value is unavailable, in the check order of the reason table. */
enum class NoValue {
    STALE_RUN, NOT_ANALYSED, OVERLAP, SPLIT_QRS, AMBIGUOUS, CUT, SPAN_EDGE,
    MISSING_P, MISSING_T, DISAGREED, NO_LENGTH
}

/** One interval result: measured ends, or one reason. */
sealed interface IntervalValue {
    /** [fromNs] and [toNs] are the two region ends; [ns] = toNs - fromNs,
     * except CENTRE, where [ns] is the document formula. */
    data class Measured(val fromNs: Long, val toNs: Long, val ns: Long) : IntervalValue
    /** [coverage] is set only for NOT_ANALYSED. */
    data class Unavailable(val reason: NoValue, val coverage: Coverage? = null) : IntervalValue
}

/** One region of a span; [cut] is cut on either edge, [disagreed] the
 * DISAGREED status. */
data class SpanRegion(val wave: Wave, val onsetNs: Long, val offsetNs: Long, val cut: Boolean, val disagreed: Boolean)

/** Full span order: onset, then offset, then P, QRS, T. */
val SPAN_ORDER: Comparator<SpanRegion> =
    compareBy({ it.onsetNs }, { it.offsetNs }, { it.wave.ordinal })

/** Measures one interval around the QRS at [qrsIndex]. [span] must be
 * sorted in [SPAN_ORDER] and hold a QRS at [qrsIndex]. Never returns
 * STALE_RUN or NOT_ANALYSED. */
fun measure(span: List<SpanRegion>, qrsIndex: Int, interval: Interval): IntervalValue {
    require(qrsIndex in span.indices) { "qrsIndex $qrsIndex outside ${span.size}" }
    require(span[qrsIndex].wave == Wave.QRS) { "region $qrsIndex is not a QRS" }
    require(span.sortedWith(SPAN_ORDER) == span) { "span is not in span order" }
    val qrs = span[qrsIndex]
    var prevQrs = -1
    for (i in 0 until qrsIndex) if (span[i].wave == Wave.QRS) prevQrs = i
    val nextQrs = span.indices.firstOrNull { it > qrsIndex && span[it].wave == Wave.QRS }
    val gap = when (interval) {
        Interval.PR -> ((prevQrs + 1) until qrsIndex).toList()
        Interval.QRS -> emptyList<Int>()
        Interval.QT, Interval.CENTRE -> ((qrsIndex + 1) until (nextQrs ?: span.size)).toList()
    }
    val used = when (interval) {
        Interval.QRS -> listOf(qrsIndex)
        Interval.CENTRE -> listOf(qrsIndex) + listOfNotNull(nextQrs)
        else -> listOf(qrsIndex) + gap.filter {
            val wave = span[it].wave
            (interval == Interval.PR && wave == Wave.P) || (interval == Interval.QT && wave == Wave.T)
        }
    }
    // OVERLAP: a used QRS or any region of the used gap shares an instant
    // with any other region of the span; both ends belong to a region.
    for (i in used + gap) {
        val r = span[i]
        for (j in span.indices) {
            if (j == i) continue
            val s = span[j]
            if (r.onsetNs <= s.offsetNs && s.onsetNs <= r.offsetNs) {
                return IntervalValue.Unavailable(NoValue.OVERLAP)
            }
        }
    }
    // SPLIT_QRS: a used QRS has another QRS directly before or after it.
    for (i in used) {
        if (span[i].wave == Wave.QRS &&
            ((i > 0 && span[i - 1].wave == Wave.QRS) || (i + 1 < span.size && span[i + 1].wave == Wave.QRS))) {
            return IntervalValue.Unavailable(NoValue.SPLIT_QRS)
        }
    }
    // AMBIGUOUS: more than one P or T, or a P before a T, in the used gap;
    // never for QRS duration. The gap is in time order, so the first P
    // before the last T is enough.
    if (interval != Interval.QRS) {
        val ps = gap.count { span[it].wave == Wave.P }
        val ts = gap.count { span[it].wave == Wave.T }
        val firstP = gap.firstOrNull { span[it].wave == Wave.P }
        val lastT = gap.lastOrNull { span[it].wave == Wave.T }
        val pBeforeT = firstP != null && lastT != null && firstP < lastT
        if (ps > 1 || ts > 1 || pBeforeT) return IntervalValue.Unavailable(NoValue.AMBIGUOUS)
    }
    // CUT, then SPAN_EDGE, then MISSING, DISAGREED, NO_LENGTH.
    if (used.any { span[it].cut }) return IntervalValue.Unavailable(NoValue.CUT)
    if (interval == Interval.CENTRE && nextQrs == null) return IntervalValue.Unavailable(NoValue.SPAN_EDGE)
    if (used.any { it == 0 || it == span.size - 1 }) return IntervalValue.Unavailable(NoValue.SPAN_EDGE)
    if (interval == Interval.PR && gap.none { span[it].wave == Wave.P }) {
        return IntervalValue.Unavailable(NoValue.MISSING_P)
    }
    if (interval == Interval.QT && gap.none { span[it].wave == Wave.T }) {
        return IntervalValue.Unavailable(NoValue.MISSING_T)
    }
    if (used.any { span[it].disagreed }) return IntervalValue.Unavailable(NoValue.DISAGREED)
    if (used.any { span[it].onsetNs == span[it].offsetNs }) {
        return IntervalValue.Unavailable(NoValue.NO_LENGTH)
    }
    val a = when (interval) {
        Interval.PR -> {
            val p = span[gap.first { span[it].wave == Wave.P }]
            IntervalValue.Measured(p.onsetNs, qrs.onsetNs, qrs.onsetNs - p.onsetNs)
        }
        Interval.QRS -> IntervalValue.Measured(qrs.onsetNs, qrs.offsetNs, qrs.offsetNs - qrs.onsetNs)
        Interval.QT -> {
            val t = span[gap.first { span[it].wave == Wave.T }]
            IntervalValue.Measured(qrs.onsetNs, t.offsetNs, t.offsetNs - qrs.onsetNs)
        }
        Interval.CENTRE -> {
            val next = span[nextQrs!!]
            val sum = qrs.onsetNs + qrs.offsetNs
            val nextSum = next.onsetNs + next.offsetNs
            IntervalValue.Measured(sum / 2, nextSum / 2, (nextSum - sum) / 2)
        }
    }
    return a
}

/** One selected beat: its run, window and QRS onset. */
data class BeatRef(val run: Long, val window: Int, val qrsOnsetNs: Long)

/** Tap on a region selects its beat: a QRS itself, a P the next QRS after
 * it, a T the last QRS before it, same window only; null if the region is
 * not in [AnnotationState.regions]. */
fun AnnotationState.beatOf(region: WaveRegion): BeatRef? {
    val mine = regions.firstOrNull { it == region } ?: return null
    fun ref(q: WaveRegion) = BeatRef(run, q.window, q.onsetNs)
    return when (mine.wave) {
        Wave.QRS -> ref(mine)
        Wave.P -> regions.filter {
            it.wave == Wave.QRS && it.window == mine.window && it.onsetNs > mine.offsetNs
        }.minByOrNull { it.onsetNs }?.let(::ref)
        Wave.T -> regions.filter {
            it.wave == Wave.QRS && it.window == mine.window && it.onsetNs < mine.onsetNs
        }.maxByOrNull { it.onsetNs }?.let(::ref)
    }
}

private fun spanRegions(regions: List<WaveRegion>): List<SpanRegion> =
    regions.map { SpanRegion(it.wave, it.onsetNs, it.offsetNs, it.cutStart || it.cutEnd, it.check == CrossCheck.DISAGREED) }
        .sortedWith(SPAN_ORDER)

/** Measures one interval of one beat; the regions of one window only. */
fun AnnotationState.measureBeat(beat: BeatRef, interval: Interval): IntervalValue {
    if (beat.run != run) return IntervalValue.Unavailable(NoValue.STALE_RUN)
    require(beat.window in 0 until windowCount) { "window ${beat.window} of $windowCount" }
    val state = coverage.firstOrNull { it.window == beat.window }?.state
        ?: Coverage.NOT_COVERED
    if (state != Coverage.ANALYSED) return IntervalValue.Unavailable(NoValue.NOT_ANALYSED, state)
    val mine = spanRegions(regions.filter { it.window == beat.window })
    val index = mine.indexOfFirst { it.wave == Wave.QRS && it.onsetNs == beat.qrsOnsetNs }
    require(index >= 0) { "window ${beat.window} has no QRS at ${beat.qrsOnsetNs}" }
    return measure(mine, index, interval)
}

/** Reference side of one beat. */
sealed interface ReferenceValue {
    data class Given(val value: IntervalValue) : ReferenceValue
    object NoReference : ReferenceValue
    object Unmatched : ReferenceValue
}

/** The reference value of one beat, or why there is none. Matching: model
 * QRS regions of all windows against reference QRS waves, ends included,
 * one to one in both directions, no tolerance. Model values never use the
 * reference. */
fun AnnotationState.referenceFor(beat: BeatRef, interval: Interval, reference: List<ReferenceWave>): ReferenceValue {
    if (beat.run != run) return ReferenceValue.Unmatched
    if (reference.isEmpty()) return ReferenceValue.NoReference
    val model = regions.firstOrNull {
        it.wave == Wave.QRS && it.window == beat.window && it.onsetNs == beat.qrsOnsetNs
    } ?: return ReferenceValue.Unmatched
    fun overlaps(a: Long, b: Long, c: Long, d: Long) = a <= d && c <= b
    val hits = reference.filter {
        it.wave == Wave.QRS && overlaps(it.onsetNs, it.offsetNs, model.onsetNs, model.offsetNs)
    }
    if (hits.size != 1) return ReferenceValue.Unmatched
    val hit = hits[0]
    if (regions.any { it.wave == Wave.QRS && it !== model && overlaps(it.onsetNs, it.offsetNs, hit.onsetNs, hit.offsetNs) }) {
        return ReferenceValue.Unmatched
    }
    // The whole reference as one span; no region is cut or disagreed.
    val span = reference.map { SpanRegion(it.wave, it.onsetNs, it.offsetNs, false, false) }
        .sortedWith(SPAN_ORDER)
    val index = span.indexOfFirst { it.wave == Wave.QRS && it.onsetNs == hit.onsetNs && it.offsetNs == hit.offsetNs }
    require(index >= 0) { "matched QRS not in the reference span" }
    return ReferenceValue.Given(measure(span, index, interval))
}

/** First line of the intervals file. */
const val INTERVALS_HEADER = "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason"

/** The rows of one record without the header: windows in time order, QRS
 * regions by onset, four rows each in the order PR, QRS, QT, CENTRE. */
fun intervalRows(id: String, state: AnnotationState, reference: List<ReferenceWave>): String {
    val out = StringBuilder()
    for (r in state.regions.filter { it.wave == Wave.QRS }) {
        val beat = BeatRef(state.run, r.window, r.onsetNs)
        for (interval in Interval.entries) {
            val (vText, rText) = when (val value = state.measureBeat(beat, interval)) {
                is IntervalValue.Measured -> value.ns.toString() to ""
                is IntervalValue.Unavailable -> "" to value.reason.name
            }
            val (refText, refReason) = when (val ref = state.referenceFor(beat, interval, reference)) {
                is ReferenceValue.Given -> when (val value = ref.value) {
                    is IntervalValue.Measured -> value.ns.toString() to ""
                    is IntervalValue.Unavailable -> "" to value.reason.name
                }
                ReferenceValue.NoReference -> "" to "NO_REFERENCE"
                ReferenceValue.Unmatched -> "" to "UNMATCHED"
            }
            out.append(id).append(',').append(r.window).append(',').append(r.onsetNs).append(',')
                .append(interval.name).append(',').append(vText).append(',').append(rText).append(',')
                .append(refText).append(',').append(refReason).append('\n')
        }
    }
    return out.toString()
}