package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.*
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.store.TraceSnapshot

/** Frame-head wave classes; [frameClass] matches the model output values 1, 2, 3. */
enum class Wave(val frameClass: Int) { P(1), QRS(2), T(3) }

/** Cross-check status of one region against a neighbouring window. */
enum class CrossCheck { AGREED, DISAGREED, NOT_CROSS_CHECKED }

/** On-screen coverage state of one instant of the record. */
enum class Coverage { NOT_COVERED, PENDING, ANALYSED, REJECTED, FAILED, LATE }

/** A maximal run of one class, both sample indices inclusive. */
data class WaveRun(val wave: Wave, val first: Int, val last: Int)

/** Maximal ascending runs of wave classes 1, 2, 3; 0 (other) ends runs. */
fun waveRuns(classes: IntArray): List<WaveRun> {
    require(classes.size == EcgModel.SAMPLES) { "window size ${classes.size}" }
    for (c in classes) require(c in 0..3) { "class $c" }
    val out = ArrayList<WaveRun>()
    var i = 0
    while (i < classes.size) {
        val c = classes[i]
        if (c == 0) { i++; continue }
        var j = i
        while (j + 1 < classes.size && classes[j + 1] == c) j++
        out.add(WaveRun(Wave.entries.first { it.frameClass == c }, i, j))
        i = j + 1
    }
    return out
}

/** One drawn region: a run clipped to the owned span, with cross-check status. */
data class WaveRegion(
    val wave: Wave, val window: Int, val onsetNs: Long, val offsetNs: Long,
    val cutStart: Boolean, val cutEnd: Boolean, val check: CrossCheck,
) {
    val uncertain: Boolean get() = cutStart || cutEnd || check == CrossCheck.DISAGREED
}

/** Half-open coverage span [fromNs, toNs). */
data class CoverageSpan(val fromNs: Long, val toNs: Long, val state: Coverage, val window: Int?, val reason: String?)

/** Outcome of analysing one window. */
sealed interface WindowOutcome {
    /** Classes are turned into runs at once; only the runs are kept. */
    class Analysed(classes: IntArray) : WindowOutcome {
        val runs: List<WaveRun> = waveRuns(classes)
    }

    data class Rejected(val reason: EcgRejection) : WindowOutcome
    data class Failed(val reason: String) : WindowOutcome
}

/** A maximal run of MISSING samples, half-open [fromNs, toNs). */
data class TimeBand(val fromNs: Long, val toNs: Long)

/** Maximal runs of MISSING samples of [snapshot]; NaN slots only. */
fun missingBands(snapshot: TraceSnapshot): List<TimeBand> {
    val timeline = snapshot.channel.timeline
    fun time(sequence: Long) = timeline.timeAt(sequence)
    val out = ArrayList<TimeBand>()
    var start = -1
    for (i in 0 until snapshot.size) {
        val missing = snapshot.sampleAt(i).quality == SampleQuality.MISSING
        if (missing && start < 0) start = i
        if (!missing && start >= 0) {
            out.add(TimeBand(time(snapshot.firstSequence + start), time(snapshot.firstSequence + i)))
            start = -1
        }
    }
    if (start >= 0) out.add(TimeBand(time(snapshot.firstSequence + start), time(snapshot.firstSequence + snapshot.size)))
    return out
}

/** Annotation state as the view shows it; the state itself never changes. */
data class Shown(val regions: List<WaveRegion>, val coverage: List<CoverageSpan>)

/** Off: both empty. On: the regions and coverage of the state. */
fun AnnotationState.shown(annotationsOn: Boolean): Shown =
    if (annotationsOn) Shown(regions, coverage) else Shown(emptyList(), emptyList())

private const val STEP = OUTPUT_STEP_NS
private val OWNED_FIRST = (OWNED_FROM_NS / STEP).toInt()
private val OWNED_LAST_EXCL = (OWNED_TO_NS / STEP).toInt()

/** Immutable per-window annotation state of one analysis run. */
class AnnotationState private constructor(
    val run: Long,
    val firstNs: Long,
    val endNs: Long,
    val windowCount: Int,
    private val status: IntArray,
    private val reason: Array<String?>,
    private val runs: Array<List<WaveRun>?>,
) {
    // 0 PENDING, 1 ANALYSED, 2 REJECTED, 3 FAILED, 4 LATE.
    companion object {
        private const val PENDING = 0
        private const val ANALYSED = 1
        private const val REJECTED = 2
        private const val FAILED = 3
        private const val LATE = 4

        /** All windows PENDING; requires 0 <= firstNs < endNs. */
        fun start(run: Long, firstNs: Long, endNs: Long): AnnotationState {
            require(firstNs >= 0 && firstNs < endNs) { "firstNs $firstNs, endNs $endNs" }
            val count = if (endNs - firstNs - WINDOW_NS >= 0)
                ((endNs - firstNs - WINDOW_NS) / WINDOW_STRIDE_NS + 1).toInt() else 0
            return AnnotationState(run, firstNs, endNs, count,
                IntArray(count), Array(count) { null }, Array(count) { null })
        }
    }

    /** Start of window [index]; range-checked. */
    fun windowStartNs(index: Int): Long {
        require(index in 0 until windowCount) { "window $index of $windowCount" }
        return firstNs + index * WINDOW_STRIDE_NS
    }

    /** A stale run or a settled index returns this same object; a bad index throws only for the current run. */
    fun settle(run: Long, index: Int, outcome: WindowOutcome, playheadNs: Long): AnnotationState {
        if (run != this.run) return this
        require(index in 0 until windowCount) { "window $index of $windowCount" }
        if (status[index] != PENDING) return this
        val windowEnd = windowStartNs(index) + WINDOW_NS
        val next = AnnotationState(run, firstNs, endNs, windowCount, status.copyOf(), reason.copyOf(), runs.copyOf())
        when (outcome) {
            is WindowOutcome.Analysed -> {
                next.status[index] = ANALYSED
                next.runs[index] = outcome.runs
            }
            is WindowOutcome.Rejected -> {
                next.status[index] = REJECTED
                next.reason[index] = outcome.reason.name
            }
            is WindowOutcome.Failed -> {
                next.status[index] = FAILED
                next.reason[index] = outcome.reason
            }
        }
        if (playheadNs - windowEnd > MAX_RESULT_AGE_NS) next.status[index] = LATE
        return next
    }

    /** Everything PENDING again; requires a newer run number. */
    fun restart(newRun: Long): AnnotationState {
        require(newRun > run) { "run $newRun not newer than $run" }
        return AnnotationState(newRun, firstNs, endNs, windowCount,
            IntArray(windowCount), Array(windowCount) { null }, Array(windowCount) { null })
    }

    /** Regions of ANALYSED windows, clipped to owned spans, ascending by onset. */
    val regions: List<WaveRegion> by lazy(LazyThreadSafetyMode.NONE) { buildRegions() }

    /** Coverage of [firstNs, endNs) without gap or overlap, ascending. */
    val coverage: List<CoverageSpan> by lazy(LazyThreadSafetyMode.NONE) { buildCoverage() }

    private fun coverageState(index: Int): Coverage = when (status[index]) {
        ANALYSED -> Coverage.ANALYSED
        REJECTED -> Coverage.REJECTED
        FAILED -> Coverage.FAILED
        LATE -> Coverage.LATE
        else -> Coverage.PENDING
    }

    private fun buildRegions(): List<WaveRegion> {
        val out = ArrayList<WaveRegion>()
        for (k in 0 until windowCount) {
            if (status[k] != ANALYSED) continue
            val start = windowStartNs(k)
            for (raw in runs[k] ?: emptyList()) {
                val first = maxOf(raw.first, OWNED_FIRST)
                val last = minOf(raw.last, OWNED_LAST_EXCL - 1)
                if (first > last) continue
                val onset = start + first * STEP
                val offset = start + last * STEP
                out.add(WaveRegion(raw.wave, k, onset, offset,
                    (raw.first < OWNED_FIRST), (raw.last > OWNED_LAST_EXCL - 1), crossCheck(k, raw.wave, onset, offset)))
            }
        }
        out.sortBy { it.onsetNs }
        return out
    }

    /** First analysed neighbour whose whole window contains the region decides; its unclipped runs count. */
    private fun crossCheck(k: Int, wave: Wave, onset: Long, offset: Long): CrossCheck {
        for (j in intArrayOf(k - 1, k + 1)) {
            if (j < 0 || j >= windowCount || status[j] != ANALYSED) continue
            val start = windowStartNs(j)
            if (onset < start || offset >= start + WINDOW_NS) continue
            val from = (onset - start) / STEP
            val to = (offset - start) / STEP
            val hit = runs[j]!!.any { it.wave == wave && it.first <= to && from <= it.last }
            return if (hit) CrossCheck.AGREED else CrossCheck.DISAGREED
        }
        return CrossCheck.NOT_CROSS_CHECKED
    }

    private fun buildCoverage(): List<CoverageSpan> {
        val out = ArrayList<CoverageSpan>()
        if (windowCount == 0) {
            out.add(CoverageSpan(firstNs, endNs, Coverage.NOT_COVERED, null, null))
            return out
        }
        fun add(fromNs: Long, toNs: Long, state: Coverage, window: Int?, reason: String?) {
            if (toNs > fromNs) out.add(CoverageSpan(fromNs, toNs, state, window, reason))
        }
        var cursor = firstNs
        for (k in 0 until windowCount) {
            val start = windowStartNs(k)
            add(cursor, start + OWNED_FROM_NS, Coverage.NOT_COVERED, null, null)
            add(start + OWNED_FROM_NS, start + OWNED_TO_NS, coverageState(k), k, reason[k])
            cursor = start + OWNED_TO_NS
        }
        add(cursor, endNs, Coverage.NOT_COVERED, null, null)
        return out
    }
}