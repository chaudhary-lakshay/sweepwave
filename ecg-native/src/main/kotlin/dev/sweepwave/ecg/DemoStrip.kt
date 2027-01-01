package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.WINDOW_NS
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.SampleRate
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Provenance of one demo strip; all fields are display text. */
data class DemoSource(val id: String, val source: String, val changes: String, val licence: String)

/** One cardiologist reference wave of a strip, times on the record timeline. */
data class ReferenceWave(val wave: Wave, val onsetNs: Long, val offsetNs: Long)

/** A demo strip with derived on-screen ranges; built by [DemoStrips.load]. */
class DemoStrip(
    val id: String,
    val snapshot: TraceSnapshot,
    val source: DemoSource,
    val reference: List<ReferenceWave>,
) {
    val endNs: Long = snapshot.channel.timeline.coverageEndNs
    val missing: List<TimeBand> = missingBands(snapshot)

    /** Smallest and largest VALID value, widened by 10 % of the span on each side; fails when none is VALID. */
    val minMv: Double
    val maxMv: Double
    init {
        var lo = Double.NaN
        var hi = Double.NaN
        for (i in 0 until snapshot.size) {
            val s = snapshot.sampleAt(i)
            if (s.quality != SampleQuality.VALID) continue
            if (lo.isNaN() || s.value < lo) lo = s.value
            if (hi.isNaN() || s.value > hi) hi = s.value
        }
        require(!lo.isNaN()) { "strip $id has no VALID sample" }
        val span = hi - lo
        val pad = if (span == 0.0) 0.5 else span * 0.10
        minMv = lo - pad
        maxMv = hi + pad
    }
}

/** Loads the four demo files of one strip through a caller-owned reader. */
object DemoStrips {
    fun load(id: String, read: (String) -> ByteArray): DemoStrip {
        val rows = ArrayList<Triple<String, Long, Long>>()
        for (line in lines(read("manifest.txt"))) {
            val parts = line.split(" ")
            val rate = parts.getOrNull(1)?.toLongOrNull()
            val count = parts.getOrNull(2)?.toLongOrNull()
            require(parts.size == 3 && parts[0].isNotEmpty() && rate != null && count != null) { "manifest line is malformed: $line" }
            require(rate in 1..10000) { "manifest rate $rate outside 1..10000" }
            require(count in 1..10000000) { "manifest count $count outside 1..10000000" }
            rows += Triple(parts[0], rate, count)
        }
        require(rows.count { it.first == id } == 1) { "id $id not present exactly once in manifest.txt" }
        val row = rows.first { it.first == id }
        var source: DemoSource? = null
        var sourceCount = 0
        for (line in lines(read("sources.txt"))) {
            val parts = line.split("|")
            require(parts.size == 4 && parts.all { it.isNotBlank() }) { "sources line is malformed: $line" }
            if (parts[0] == id) {
                sourceCount++
                source = DemoSource(parts[0], parts[1], parts[2], parts[3])
            }
        }
        require(sourceCount == 1) { "id $id not present exactly once in sources.txt" }
        val bytes = read("$id.f64")
        require(bytes.size == (row.third * 8L).toInt()) { "$id.f64 has ${bytes.size} bytes, expected ${row.third * 8}" }
        val values = DoubleArray(row.third.toInt())
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer().get(values)
        val snapshot = PrerecordedTrace.ecg(id, values, SampleRate(row.second))
        val end = snapshot.channel.timeline.coverageEndNs
        val refLines = lines(read("reference.csv"))
        require(refLines.firstOrNull() == "id,wave,onset_ns,offset_ns") { "reference.csv has the wrong header" }
        val reference = ArrayList<ReferenceWave>()
        for (line in refLines.drop(1)) {
            val parts = line.split(",")
            require(parts.size == 4) { "reference row is malformed: $line" }
            val wave = Wave.entries.firstOrNull { it.name == parts[1] }
            require(wave != null) { "unknown wave in reference row: $line" }
            val onset = parts[2].toLongOrNull()
            val offset = parts[3].toLongOrNull()
            require(onset != null && offset != null) { "reference row is malformed: $line" }
            if (parts[0] != id) continue
            require(onset <= offset) { "reference row has onset after offset: $line" }
            require(onset >= 0 && offset < end) { "reference row time outside 0 until $end: $line" }
            reference += ReferenceWave(wave, onset, offset)
        }
        reference.sortBy { it.onsetNs }
        return DemoStrip(id, snapshot, source!!, reference)
    }

    /** Decodes bytes as UTF-8 lines; one trailing line end is not a line. */
    private fun lines(bytes: ByteArray): List<String> {
        val out = bytes.toString(Charsets.UTF_8).split("\n").toMutableList()
        if (out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out.map { it.trimEnd('\r') }
    }
}

/** Windows submitted, submitted+1, ... whose end is at or before the playhead. */
fun dueWindows(state: AnnotationState, submitted: Int, playheadNs: Long): IntRange {
    if (submitted < 0 || submitted >= state.windowCount) return IntRange.EMPTY
    var last = submitted - 1
    for (k in submitted until state.windowCount) {
        if (state.windowStartNs(k) + WINDOW_NS > playheadNs) break
        last = k
    }
    return if (last < submitted) IntRange.EMPTY else IntRange(submitted, last)
}

/** True when no coverage span is PENDING. */
fun isSettled(state: AnnotationState): Boolean = state.coverage.none { it.state == Coverage.PENDING }

/** Draw-ready geometry: x0,y0,x1,y1 per MOVE+LINE edge, and x,y per point. */
class TraceLines(val lines: FloatArray, val points: FloatArray)

/** [FramePlanner] refuses 30 s minus one sample interval or more; at 1 Hz and above, 29 s is always accepted. */
private const val MAX_PLAN_NS = 29_000_000_000L

/**
 * Exact-size line and point arrays of one viewport. A SCROLL viewport too long for one
 * plan is planned in two halves and put together; an edge over the middle is split there.
 */
fun traceLines(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport): TraceLines {
    if (viewport.mode != ViewMode.SCROLL || viewport.durationNs <= MAX_PLAN_NS) return planned(snapshot, watermarkNs, viewport)
    val leftNs = viewport.durationNs / 2
    val rightNs = viewport.durationNs - leftNs
    val middleNs = watermarkNs - rightNs
    val right = planned(snapshot, watermarkNs, viewport.copy(durationNs = rightNs))
    val leftShare = leftNs.toDouble() / viewport.durationNs
    val offset = viewport.width * leftShare
    squeezeX(right, 1.0 - leftShare, offset)
    if (middleNs < 0) return right
    val left = planned(snapshot, middleNs, viewport.copy(durationNs = leftNs))
    squeezeX(left, leftShare, 0.0)
    return TraceLines(left.lines + right.lines, left.points + right.points)
}

private fun squeezeX(t: TraceLines, scale: Double, offset: Double) {
    for (a in arrayOf(t.lines, t.points)) for (i in a.indices step 2) a[i] = (a[i] * scale + offset).toFloat()
}

/** One [FramePlanner.plan] turned into exact-size line and point arrays. */
private fun planned(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport): TraceLines {
    val frame = FramePlanner.plan(snapshot, watermarkNs, viewport)
    var nLines = 0
    var nPoints = 0
    for (i in 0 until frame.size) {
        when (frame.vertexAt(i).op) {
            VertexOp.LINE -> nLines++
            VertexOp.POINT -> nPoints++
            VertexOp.MOVE -> {}
        }
    }
    val lines = FloatArray(nLines * 4)
    val points = FloatArray(nPoints * 2)
    var l = 0; var p = 0; var px = 0f; var py = 0f
    for (i in 0 until frame.size) {
        val v = frame.vertexAt(i)
        when (v.op) {
            VertexOp.MOVE -> { px = v.x; py = v.y }
            VertexOp.LINE -> { lines[l++] = px; lines[l++] = py; lines[l++] = v.x; lines[l++] = v.y; px = v.x; py = v.y }
            VertexOp.POINT -> { points[p++] = v.x; points[p++] = v.y }
        }
    }
    return TraceLines(lines, points)
}

/** Cached sweep cycles for the device view: cycle k covers record time [k*D, (k+1)*D), planned once with a SCROLL viewport of the same shape, so scroll x = (t - k*D) * width / D equals the sweep x of that cycle. */
class SweepCycles(private val snapshot: TraceSnapshot, private val sweep: Viewport) {
    private val scroll =
        Viewport(ViewMode.SCROLL, sweep.width, sweep.height, sweep.durationNs, sweep.minValue, sweep.maxValue, eraseNs = 0L, invert = sweep.invert)
    private val cache = HashMap<Long, TraceLines>()

    init {
        require(sweep.mode == ViewMode.SWEEP) { "a SWEEP viewport is required" }
        require(sweep.originNs == 0L) { "originNs must be 0" }
    }

    fun cycle(k: Long): TraceLines {
        require(k >= 0) { "cycle $k is negative" }
        return cache.getOrPut(k) { traceLines(snapshot, (k + 1) * sweep.durationNs, scroll) }
    }
}

/** Time of the last sample slot at or before the watermark; null when none. */
fun lastSampleNs(snapshot: TraceSnapshot, watermarkNs: Long): Long? {
    val timeline = snapshot.channel.timeline
    if (watermarkNs < timeline.timeAt(0)) return null
    var lo = 0L
    var hi = timeline.sampleCount - 1
    var found = -1L
    while (lo <= hi) {
        val mid = lo + (hi - lo) / 2
        if (timeline.timeAt(mid) <= watermarkNs) { found = mid; lo = mid + 1 } else hi = mid - 1
    }
    return timeline.timeAt(found)
}