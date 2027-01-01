package dev.sweepwave.ecg

import dev.sweepwave.poc.analysis.EcgRejection
import dev.sweepwave.poc.analysis.EcgWindow
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.analysis.RejectedEcgWindow
import dev.sweepwave.poc.analysis.WINDOW_NS
import dev.sweepwave.poc.analysis.WINDOW_STRIDE_NS
import dev.sweepwave.poc.store.PrerecordedTrace
import dev.sweepwave.poc.time.SampleRate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Experimental desktop bench for the ECG annotation demo, per
 * docs/ecg-annotation-demo.md and the task d2 brief. It only moves bytes
 * between files: it never prints samples, only counts, and makes no
 * clinical claim.
 *
 * File formats (one folder per step, all outside the checkout):
 * - manifest.txt: one line per record, "ID RATE_HZ SAMPLE_COUNT", single
 *   spaces, ID matches [A-Za-z0-9_]+.
 * - ID.f64: SAMPLE_COUNT little-endian doubles in mV, NaN = no sample.
 * - windows.csv: header "id,index,start_ns,result"; result is ACCEPTED or
 *   an EcgRejection name; one row per window that fits completely,
 *   start = index * WINDOW_STRIDE_NS.
 * - ID.win.f64: the 5000 prepared doubles of each ACCEPTED window, in
 *   index order; written also when empty.
 * - ID.cls: 5000 bytes (0..3) for each ACCEPTED window, in index order.
 * - regions file: header "id,window,wave,onset_ns,offset_ns,cut_start,
 *   cut_end,check".
 *
 * Usage:
 *   EcgDemoBench prepare IN OUT
 *   EcgDemoBench regions IN PREPARED CLASSES OUTFILE
 */
object EcgDemoBench {

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.getOrNull(0)) {
            "prepare" -> {
                require(args.size == 3) { "usage: prepare IN OUT" }
                val (windows, accepted) = prepare(File(args[1]), File(args[2]))
                println("windows=$windows accepted=$accepted")
            }
            "regions" -> {
                require(args.size == 5) { "usage: regions IN PREPARED CLASSES OUTFILE" }
                val (settled, regions) = regions(File(args[1]), File(args[2]), File(args[3]), File(args[4]))
                println("windows=$settled regions=$regions")
            }
            else -> error("usage: EcgDemoBench prepare IN OUT | regions IN PREPARED CLASSES OUTFILE")
        }
    }

    // --- prepare -------------------------------------------------------------

    /** One manifest row. */
    data class ManifestRow(val id: String, val rateHz: Long, val sampleCount: Long)

    /** Reads IN/manifest.txt; refuses malformed lines, malformed or
     * duplicate IDs. */
    fun readManifest(inDir: File): List<ManifestRow> {
        val file = File(inDir, "manifest.txt")
        require(file.isFile) { "missing ${file.path}" }
        val seen = HashSet<String>()
        val rows = ArrayList<ManifestRow>()
        file.readLines().forEachIndexed { lineNo, line ->
            if (line.isBlank()) return@forEachIndexed
            val parts = line.split(" ")
            require(parts.size == 3) { "manifest line ${lineNo + 1}: malformed ${'"'}$line${'"'}" }
            val id = parts[0]
            require(ID_REGEX.matches(id)) { "manifest line ${lineNo + 1}: malformed ID ${'"'}$id${'"'}" }
            require(seen.add(id)) { "manifest line ${lineNo + 1}: duplicate ID $id" }
            val rate = parts[1].toLongOrNull()
            val count = parts[2].toLongOrNull()
            require(rate != null && rate > 0 && count != null && count > 0) {
                "manifest line ${lineNo + 1}: malformed $line"
            }
            rows += ManifestRow(id, rate, count)
        }
        require(rows.isNotEmpty()) { "manifest has no entries" }
        return rows
    }

    /** Every window that fits completely in the record, in index order:
     * start = index * WINDOW_STRIDE_NS while start + WINDOW_NS <= end. */
    fun windowStarts(coverageEndNs: Long): List<Long> {
        val starts = ArrayList<Long>()
        var start = 0L
        var index = 0L
        while (start + WINDOW_NS <= coverageEndNs) {
            starts += start
            start += WINDOW_STRIDE_NS
            index++
        }
        require(index <= Int.MAX_VALUE) { "too many windows" }
        return starts
    }

    /** prepare IN OUT: windows.csv plus one ID.win.f64 per record (also
     * when empty). Returns (windows, acceptedWindows). */
    fun prepare(inDir: File, outDir: File): Pair<Int, Int> {
        val rows = readManifest(inDir)
        outDir.mkdirs()
        val csv = StringBuilder("id,index,start_ns,result\n")
        var windows = 0
        var accepted = 0
        for (row in rows) {
            val values = readDoubles(File(inDir, "${row.id}.f64"), row.sampleCount * 8)
            val snapshot = PrerecordedTrace.ecg(row.id, values, SampleRate(row.rateHz))
            val acceptedValues = ArrayList<DoubleArray>()
            var index = 0
            for (start in windowStarts(snapshot.channel.timeline.coverageEndNs)) {
                val result = EcgWindowPreparer.prepare(snapshot, start)
                when (result) {
                    is EcgWindow -> {
                        accepted++
                        acceptedValues += result.copyValues()
                        csv.append(row.id).append(',').append(index).append(',')
                            .append(start).append(",ACCEPTED\n")
                    }
                    is RejectedEcgWindow -> csv.append(row.id).append(',').append(index).append(',')
                        .append(start).append(',').append(result.reason.name).append('\n')
                }
                windows++
                index++
            }
            val flat = DoubleArray(acceptedValues.size * EcgModel.SAMPLES)
            acceptedValues.forEachIndexed { i, w -> w.copyInto(flat, i * EcgModel.SAMPLES) }
            writeDoubles(File(outDir, "${row.id}.win.f64"), flat)
        }
        File(outDir, "windows.csv").writeText(csv.toString())
        return windows to accepted
    }

    // --- regions -------------------------------------------------------------

    /** regions IN PREPARED CLASSES OUTFILE: once per manifest record, in
     * manifest order, settles every row of PREPARED/windows.csv for that
     * record (Analysed from a slice of CLASSES/ID.cls, or Rejected) with
     * playheadNs = end of that window, and writes state.regions of every
     * record to OUTFILE. Returns (settledWindows, regions). */
    fun regions(inDir: File, preparedDir: File, classesDir: File, outFile: File): Pair<Int, Int> {
        val manifest = readManifest(inDir)
        val manifestIds = manifest.mapTo(HashSet()) { it.id }
        val rows = readWindowsCsv(File(preparedDir, "windows.csv"))
        val rowsById = HashMap<String, MutableList<WindowRow>>()
        for (r in rows) {
            require(r.id in manifestIds) { "windows.csv id ${r.id} is not in the manifest" }
            rowsById.getOrPut(r.id) { ArrayList() }.add(r)
        }
        val out = StringBuilder(REGIONS_HEADER).append('\n')
        var settled = 0
        var regionCount = 0
        for (meta in manifest) {
            val values = readDoubles(File(inDir, "${meta.id}.f64"), meta.sampleCount * 8)
            val snapshot = PrerecordedTrace.ecg(meta.id, values, SampleRate(meta.rateHz))
            val end = snapshot.channel.timeline.coverageEndNs
            val state0 = AnnotationState.start(1, 0, end)
            val mine = rowsById[meta.id]
            if (mine == null) {
                require(state0.windowCount == 0) {
                    "${meta.id}: no rows in windows.csv but windowCount is ${state0.windowCount}"
                }
                continue
            }
            require(mine.size == state0.windowCount) {
                "${meta.id}: ${mine.size} rows != windowCount ${state0.windowCount}"
            }
            // ID.cls holds 5000 bytes for EACH accepted window, in index
            // order; a record without accepted windows needs no file.
            val acceptedCount = mine.count { it.result == "ACCEPTED" }
            val clsBytes = if (acceptedCount > 0) {
                val file = File(classesDir, "${meta.id}.cls")
                require(file.isFile) { "missing ${file.path}" }
                val bytes = file.readBytes()
                require(bytes.size == acceptedCount * EcgModel.SAMPLES) {
                    "${file.name} size ${bytes.size} != $acceptedCount accepted windows x ${EcgModel.SAMPLES} bytes"
                }
                bytes
            } else null
            var state = state0
            var acceptedIndex = 0
            for (k in mine.indices) {
                val w = mine[k]
                require(w.index == k.toLong()) {
                    "${meta.id}: row $k has index ${w.index}, expected $k"
                }
                require(w.startNs == state0.windowStartNs(k)) {
                    "${meta.id}: row $k has start_ns ${w.startNs}, expected ${state0.windowStartNs(k)}"
                }
                val outcome = if (w.result == "ACCEPTED") {
                    val from = acceptedIndex * EcgModel.SAMPLES
                    val cls = classBytes(clsBytes!!.copyOfRange(from, from + EcgModel.SAMPLES))
                    acceptedIndex++
                    WindowOutcome.Analysed(cls)
                } else {
                    val reason = try {
                        EcgRejection.valueOf(w.result)
                    } catch (e: IllegalArgumentException) {
                        error("unknown result ${'"'}${w.result}${'"'}")
                    }
                    WindowOutcome.Rejected(reason)
                }
                // The playhead is the end of that window: never LATE.
                state = state.settle(1, k, outcome, state0.windowStartNs(k) + WINDOW_NS)
                settled++
            }
            for (r in state.regions) {
                out.append(meta.id).append(',')
                    .append(r.window).append(',')
                    .append(r.wave.name).append(',')
                    .append(r.onsetNs).append(',')
                    .append(r.offsetNs).append(',')
                    .append(r.cutStart).append(',')
                    .append(r.cutEnd).append(',')
                    .append(r.check.name).append('\n')
                regionCount++
            }
        }
        outFile.writeText(out.toString())
        return settled to regionCount
    }

    private const val REGIONS_HEADER =
        "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check"

    private val ID_REGEX = Regex("[A-Za-z0-9_]+")

    /** One parsed windows.csv row. */
    data class WindowRow(val id: String, val index: Long, val startNs: Long, val result: String)

    private fun readWindowsCsv(file: File): List<WindowRow> {
        require(file.isFile) { "missing ${file.path}" }
        val lines = file.readLines().filter { it.isNotBlank() }
        require(lines.isNotEmpty() && lines[0] == "id,index,start_ns,result") {
            "${file.path} has the wrong header"
        }
        return lines.drop(1).map { line ->
            val parts = line.split(",")
            require(parts.size == 4) { "windows.csv row is malformed: $line" }
            val index = parts[1].toLongOrNull() ?: error("bad index in row $line")
            val start = parts[2].toLongOrNull() ?: error("bad start_ns in row $line")
            WindowRow(parts[0], index, start, parts[3])
        }
    }

    /** One 5000-byte class slice of one ACCEPTED window; a byte above 3
     * is refused. */
    private fun classBytes(bytes: ByteArray): IntArray {
        return IntArray(bytes.size) { i ->
            val b = bytes[i].toInt()
            require(b in 0..3) { "class byte $b above 3" }
            b
        }
    }

    // --- little-endian double I/O ---------------------------------------------

    /** Reads exactly [expectedBytes] little-endian doubles; a wrong file
     * size is refused. */
    internal fun readDoubles(file: File, expectedBytes: Long): DoubleArray {
        require(file.isFile) { "missing ${file.path}" }
        val size = file.length()
        check(size == expectedBytes) { "${file.name} size $size != $expectedBytes bytes" }
        check(size % 8 == 0L) { "${file.name} size $size is not a multiple of 8" }
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val out = DoubleArray((size / 8).toInt())
        buf.asDoubleBuffer().get(out)
        return out
    }

    internal fun writeDoubles(file: File, values: DoubleArray) {
        val buf = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.asDoubleBuffer().put(values)
        file.writeBytes(buf.array())
    }
}