package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.EcgEventStitcher
import java.io.File

/**
 * Experimental, research-only replay bench for [EcgEventStitcher]. It reads
 * the exchange format written by `export()` in tools/ecg-ai/stitch_score.py,
 * replays every session through the stitcher in prompt mode and then late
 * mode, exactly as settle_and_observed() in the reference, and writes one
 * line per released event. No clinical claim; nothing here runs in the app.
 *
 * Usage:
 *   gradlew :waveform-core:ecgStitchBench --args "EXPORT.txt OUT.txt M_MS"
 *
 * Export format:
 *   F id count
 *   W index U
 *   W index A t1,t2,...      (ms, integers; "W index A" alone = observed, no events)
 *
 * Output: one line per released event, in the returned order,
 *   E id mode time source owner basis uncertainty release
 * with time, uncertainty and release in ms ("-" for no uncertainty; release
 * is the settle time of the call that returned the event), then one summary
 * line per mode. An existing OUT file is refused.
 */
object EcgStitchBench {

    /** One observed window of a session, with its event times in ms. */
    internal class Window(val eventsMs: List<Long>)

    /** Lines plus counters of one mode over all sessions. */
    internal class ModeResult(
        val lines: List<String>,
        val events: Long,
        val suppressed: Long,
        val recovered: Long,
        val unpairedOutside: Long,
    )

    /** Late-mode settle offsets per k % 6, in ms, for answered ACCEPTED windows. */
    private val LATE_OFFSETS_MS = longArrayOf(0, 3000, 11000, 1000, 12000, 7000)
    private const val NEVER_ANSWER_SETTLE_MS = 12000L
    private const val STRIDE_MS = 6000L
    private const val WIN_MS = 10000L
    private const val MS_NS = 1_000_000L

    /**
     * Replays one session through a fresh stitcher per mode, prompt first
     * then late. Returns the output lines; the unit test calls this.
     */
    internal fun replaySession(id: String, windows: List<Window?>, mMs: Long): List<String> =
        replayMode(id, windows, mMs, "prompt").lines + replayMode(id, windows, mMs, "late").lines

    /** Replays one session in one mode and counts it. */
    internal fun replayMode(id: String, windows: List<Window?>, mMs: Long, mode: String): ModeResult {
        require(mMs >= 0) { "mMs must be >= 0" }
        require(mode == "prompt" || mode == "late") { "unknown mode $mode" }
        // (settle ms, index, observed), sorted by (settle, index); observed
        // follows settle_and_observed: in late mode an A window with k % 7 == 3
        // never answers and settles as unobserved.
        val settles = ArrayList<Triple<Long, Long, Boolean>>()
        for (k in windows.indices) {
            val end = k * STRIDE_MS + WIN_MS
            val w = windows[k]
            when {
                mode == "prompt" -> settles += Triple(end, k.toLong(), w != null)
                w == null -> settles += Triple(end, k.toLong(), false)
                k % 7 == 3 -> settles += Triple(end + NEVER_ANSWER_SETTLE_MS, k.toLong(), false)
                else -> settles += Triple(end + LATE_OFFSETS_MS[(k % 6).toInt()], k.toLong(), true)
            }
        }
        settles.sortWith(compareBy({ it.first }, { it.second }, { it.third }))
        val stitcher = EcgEventStitcher(0L, windows.size.toLong(), mMs * MS_NS)
        val lines = ArrayList<String>()
        for ((settleMs, k, observed) in settles) {
            val released = if (!observed) stitcher.settleUnobserved(k)
            else stitcher.settleObserved(
                k, requireNotNull(windows[k.toInt()]).eventsMs.map { it * MS_NS })
            for (e in released) {
                check(e.timeNs % MS_NS == 0L) { "event time $e is not whole ms" }
                val unc = if (e.uncertaintyNs == null) "-" else {
                    check(e.uncertaintyNs % MS_NS == 0L) { "uncertainty of $e is not whole ms" }
                    (e.uncertaintyNs / MS_NS).toString()
                }
                lines += "E $id $mode ${e.timeNs / MS_NS} ${e.sourceIndex} " +
                    "${e.ownerIndex} ${e.basis} $unc $settleMs"
            }
        }
        return ModeResult(lines, stitcher.released, stitcher.suppressed,
            stitcher.recovered, stitcher.unpairedOutside)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 3) { "usage: EcgStitchBench EXPORT.txt OUT.txt M_MS" }
        val export = File(args[0])
        val out = File(args[1])
        val mMs = args[2].toLong()
        require(!out.exists()) { "${out.path} already exists" }
        require(export.isFile) { "${export.path} not found" }

        val sessions = parseExport(export)
        val lines = ArrayList<String>()
        val total = HashMap<String, LongArray>() // mode -> [events, suppressed, recovered, outside]
        for (mode in arrayOf("prompt", "late")) total[mode] = LongArray(4)
        for ((sid, windows) in sessions) {
            for (mode in arrayOf("prompt", "late")) {
                val r = replayMode(sid, windows, mMs, mode)
                lines += r.lines
                val t = total[mode]!!
                t[0] += r.events; t[1] += r.suppressed; t[2] += r.recovered; t[3] += r.unpairedOutside
            }
        }
        if (lines.isNotEmpty()) out.writeText(lines.joinToString("\n") + "\n")
        for (mode in arrayOf("prompt", "late")) {
            val t = total[mode]!!
            println("S $mode sessions=${sessions.size} events=${t[0]} suppressed=${t[1]} " +
                "recovered=${t[2]} unpairedOutside=${t[3]}")
        }
    }

    /** Parses the export format; sessions keep file order. */
    internal fun parseExport(file: File): LinkedHashMap<String, List<Window?>> {
        val sessions = LinkedHashMap<String, List<Window?>>()
        var sid: String? = null
        var count = 0
        var windows = ArrayList<Window?>()
        for (raw in file.readLines()) {
            if (raw.isBlank()) continue
            val tok = raw.split(' ')
            when (tok[0]) {
                "F" -> {
                    require(tok.size == 3) { "bad F line: $raw" }
                    sid = tok[1]
                    count = tok[2].toInt()
                    require(sid !in sessions) { "duplicate session $sid" }
                    windows = ArrayList()
                }
                "W" -> {
                    check(sid != null) { "W line before F line" }
                    require(tok.size == 3 || tok.size == 4) { "bad W line: $raw" }
                    val index = tok[1].toLong()
                    require(index in 0 until count) { "window $index outside 0 until $count" }
                    require(windows.size == index.toInt()) { "window $index out of order" }
                    when (tok[2]) {
                        "U" -> windows += null
                        "A" -> {
                            val events = if (tok.size == 4 && tok[3].isNotEmpty()) {
                                tok[3].split(',').map { it.toLong() }
                            } else {
                                emptyList()
                            }
                            windows += Window(events)
                        }
                        else -> error("unknown window result ${tok[2]}")
                    }
                    if (windows.size == count) {
                        sessions[sid!!] = windows
                        sid = null
                    }
                }
                else -> error("unknown line ${tok[0]}")
            }
        }
        check(sid == null) { "session $sid has no windows" }
        return sessions
    }
}