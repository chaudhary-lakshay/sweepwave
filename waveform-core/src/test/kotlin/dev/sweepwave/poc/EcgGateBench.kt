package dev.sweepwave.poc

import dev.sweepwave.poc.analysis.*
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.Availability
import dev.sweepwave.poc.engine.ChannelCounts
import dev.sweepwave.poc.engine.ChannelStatus
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.EngineStatus
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * Local, opt-in measurement of the experimental ECG gate (see
 * [EcgWindowPreparer]) on public PhysioNet MIT-BIH 1.0.0 records. Experimental
 * engineering only; nothing here makes a clinical claim and nothing is bundled
 * or downloaded. Every record must pass SHA-256 verification against
 * SHA256SUMS.txt in its own folder before any measurement runs; a failing
 * record prints REJECTED and makes the run exit nonzero.
 *
 * Usage:
 *   gradlew :waveform-core:ecgGateBench --args "id=path.dat[,id=path.dat] [dumpFolder] [all]"
 *   gradlew :waveform-core:ecgGateBench --args "synthetic"
 *   gradlew :waveform-core:ecgGateBench --args "monitor id=path.dat[,id=path.dat]"
 *
 * The `monitor` mode feeds each verified record through [EcgWindowMonitor] via
 * its internal seam, simulating a session that commits one second of samples
 * per step, and compares every delivered window with [EcgWindowPreparer] on
 * the full record at the same start (same acceptance and reason, values
 * bit-equal). It prints one MON line per record plus a total; a mismatch or a
 * REJECTED record makes the run exit nonzero.
 *
 * The single word `synthetic` as the only argument prints a table of synthetic
 * artifact cases and reads no file.
 *
 * dumpFolder is optional and must be outside the checkout: it is rejected when
 * it lies under the git root found by walking up for a .git directory. When
 * present, each record additionally writes <id>.csv (one row per window) and
 * <id>.f64 (accepted windows only, 5000 little-endian doubles each).
 *
 * The third argument, exactly the word `all`, is allowed only with a dumpFolder:
 * each record then also writes <id>.all.f64 with 5000 little-endian doubles for
 * every csv row that has metrics (accepted or rejected), in csv order. Accepted
 * windows use the window copy; rejected windows with metrics are re-resampled
 * with [EcgWindowPreparer.resample] from the same samples prepare() uses. The
 * file is streamed window by window. Any other third argument is an error.
 * Raw samples are never printed to stdout.
 */
object EcgGateBench {

    private const val STEP_NS = 6 * NS_PER_SECOND

    private data class ReasonTally(var windows: Int = 0, var accepted: Int = 0,
        val reasons: MutableMap<EcgRejection, Int> = linkedMapOf(),
        val metrics: MutableList<EcgWindowMetrics> = mutableListOf())

    /** One synthetic artifact case; [f] maps (clean base, time in s, random, accumulator) to mV. */
    private data class SynCase(val name: String, val f: (Double, Double, Random, DoubleArray) -> Double)

    @JvmStatic fun main(args: Array<String>) {
        require(args.isNotEmpty()) {
            "Usage: gradlew :waveform-core:ecgGateBench --args \"id=path.dat[,id=path.dat] [dumpFolder] [all]\"" +
                " or --args \"synthetic\" for the synthetic artifact table (reads no file)" +
                " or --args \"monitor id=path.dat[,id=path.dat]\" for the window monitor cross-check"
        }
        if (args.size == 1 && args[0] == "synthetic") {
            runSynthetic()
            return
        }
        if (args[0] == "monitor") {
            require(args.size == 2) { "monitor mode takes exactly one argument: id=path.dat[,id=path.dat]" }
            runMonitorMode(parseRequests(args[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }))
            return
        }
        val requests = parseRequests(args[0].split(',').map { it.trim() }.filter { it.isNotEmpty() })
        val dumpFolder = if (args.size >= 2) {
            File(args[1]).absoluteFile.also { requireDumpFolderOutsideCheckout(it) }
        } else null
        val dumpAll = when (args.size) {
            3 -> {
                require(args[2] == "all") { "The third argument must be exactly \"all\"" }
                true
            }
            else -> false
        }
        if (args.size > 3) error("Too many arguments; the optional arguments are dumpFolder and \"all\"")
        var rejected = 0
        val totals = ReasonTally()
        for ((id, path) in requests) {
            val tally = runRecord(id, path, dumpFolder, dumpAll)
            if (tally == null) rejected++ else merge(totals, tally)
        }
        printTotals(totals)
        if (rejected > 0) error("$rejected of ${requests.size} record(s) failed SHA-256 verification")
    }

    /** Parse `id=path` pairs; duplicate ids in one run are rejected. */
    internal fun parseRequests(items: List<String>): List<Pair<String, String>> {
        val requests = items.map { item ->
            val sep = item.indexOf('=')
            require(sep > 0) { "Request '$item' must be id=path.dat" }
            item.substring(0, sep) to item.substring(sep + 1)
        }
        val ids = requests.map { it.first }
        require(ids.toSet().size == ids.size) { "Duplicate record ids in one run: $ids" }
        return requests
    }

    /** The dump folder must never live inside the checkout. */
    private fun requireDumpFolderOutsideCheckout(folder: File) {
        var dir: File? = File("").absoluteFile
        var root: File? = null
        while (dir != null) {
            if (File(dir, ".git").exists()) { root = dir; break }
            dir = dir.parentFile
        }
        val rootDir = root ?: error("No git root (.git) found at or above ${File("").absoluteFile.path}; cannot check dumpFolder")
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        val folderPath = folder.toPath().toAbsolutePath().normalize()
        if (folderPath == rootPath || folderPath.startsWith(rootPath))
            error("dumpFolder ${folder.path} must be outside the checkout under ${rootDir.path}")
    }

    /** SHA-256 of both files against "hash  name" lines in SHA256SUMS.txt of the same folder. */
    private fun verifyAgainstSums(folder: File, names: List<String>): Boolean {
        val sums = File(folder, "SHA256SUMS.txt")
        if (!sums.isFile) return false
        val byName = sums.readLines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size == 2 && parts[0].length == 64) parts[1].substringAfterLast('/') to parts[0] else null
        }.toMap()
        return names.all { byName[it] == MitBih.sha256Hex(File(folder, it).readBytes()) }
    }

    /** A verified, decoded record ready for measurement. */
    private class LoadedRecord(val channel: RegularChannel, val values: DoubleArray, val qualities: ByteArray)

    /**
     * The one verified loading path for both modes: file presence, SHA-256
     * verification, header format and gain checks, decode. Returns null (after
     * printing the REJECTED line) when the record must not be measured.
     */
    private fun loadVerifiedRecord(id: String, datPath: String): LoadedRecord? {
        val dat = File(datPath)
        if (!dat.isFile) { println("ECG $id REJECTED missing data file $datPath"); return null }
        val folder = dat.absoluteFile.parentFile!!
        val heaFile = File(folder, dat.nameWithoutExtension + ".hea")
        if (!heaFile.isFile) { println("ECG $id REJECTED missing header ${heaFile.path}"); return null }
        if (!verifyAgainstSums(folder, listOf(dat.name, heaFile.name))) {
            println("ECG $id REJECTED SHA-256 of ${dat.name} or ${heaFile.name} does not match SHA256SUMS.txt")
            return null
        }
        val header = MitBih.parseHeader(heaFile.readBytes().toString(Charsets.US_ASCII))
        val signal = header.signals[0]
        val formats = header.signals.map { it.format }
        val adc: IntArray
        val invalidMarker: Int
        when {
            formats.all { it == MitBih.FORMAT_212 } -> {
                adc = MitBih.decodeFormat212(dat.readBytes(), header.sampleCount.toInt())
                invalidMarker = MitBih.INVALID_SAMPLE
            }
            formats.all { it == MitBih.FORMAT_16 } -> {
                adc = MitBih.decodeFormat16(dat.readBytes(), header.sampleCount.toInt())
                invalidMarker = MitBih.INVALID_SAMPLE_16
            }
            else -> {
                println("ECG $id REJECTED formats $formats are not all 212 or all 16"); return null
            }
        }
        if (signal.gain <= 0) {
            println("ECG $id REJECTED non-positive gain ${signal.gain}"); return null
        }
        val gain = signal.gain.toDouble()
        val values = DoubleArray(adc.size) { (adc[it] - signal.adcZero) / gain }
        val qualities = ByteArray(adc.size) {
            if (adc[it] == invalidMarker) SampleQuality.INVALID.ordinal.toByte()
            else SampleQuality.VALID.ordinal.toByte()
        }
        val timeline = RegularTimeline(SampleRate(header.sampleRateHz.toLong()), 0, header.sampleCount)
        return LoadedRecord(RegularChannel(id, SignalKind.ECG, "mV", timeline), values, qualities)
    }

    /** Returns the tally for a verified record, or null when the record was REJECTED. */
    private fun runRecord(id: String, datPath: String, dumpFolder: File?, dumpAll: Boolean): ReasonTally? {
        val loaded = loadVerifiedRecord(id, datPath) ?: return null
        val channel = loaded.channel
        val snapshot = TraceSnapshot(channel, 0, loaded.values, loaded.qualities)
        val timeline = channel.timeline
        val tally = ReasonTally()
        val csv = StringBuilder()
        val acceptedOut = mutableListOf<DoubleArray>()
        // Streaming sink for <id>.all.f64: one 5000-double block per csv row with
        // metrics, written window by window; no list of all-window values is kept.
        val allSink = if (dumpFolder != null && dumpAll)
            File(dumpFolder, "$id.all.f64").outputStream().buffered() else null
        val block = ByteBuffer.allocate(OUTPUT_SAMPLES * 8).order(ByteOrder.LITTLE_ENDIAN)
        var start = 0L
        while (start + WINDOW_NS <= timeline.coverageEndNs) {
            val result = EcgWindowPreparer.prepare(snapshot, start)
            tally.windows++
            when (result) {
                is EcgWindow -> {
                    tally.accepted++
                    tally.metrics += result.metrics
                    csv.append(start).append(",ACCEPTED,")
                        .append(fmt(result.metrics.rangeMv)).append(',')
                        .append(fmt(result.metrics.lowestSpanRangeMv)).append(',')
                        .append(result.metrics.longestExtremeRunNs).append(',')
                        .append(fmt(result.metrics.baselineSpanMv)).append(',')
                        .append(fmt(result.metrics.noiseRatio)).append(',')
                        .append(fmt(result.metrics.inverseKurtosis)).append(',')
                        .append(fmt(result.metrics.templateMismatch)).append('\n')
                    acceptedOut += result.copyValues()
                    if (allSink != null) writeWindowBlock(allSink, block, result.copyValues())
                }
                is RejectedEcgWindow -> {
                    tally.reasons[result.reason] = (tally.reasons[result.reason] ?: 0) + 1
                    csv.append(start).append(',').append(result.reason.name).append(',')
                    val m = result.metrics
                    if (m == null) csv.append(",,,,,,\n")
                    else csv.append(fmt(m.rangeMv)).append(',').append(fmt(m.lowestSpanRangeMv))
                        .append(',').append(m.longestExtremeRunNs).append(',')
                        .append(fmt(m.baselineSpanMv)).append(',')
                        .append(fmt(m.noiseRatio)).append(',')
                        .append(fmt(m.inverseKurtosis)).append(',')
                        .append(fmt(m.templateMismatch)).append('\n')
                    if (allSink != null && m != null) {
                        // A rejection past FLAT means every gate up to finiteness
                        // passed, so the same samples resample exactly as in prepare().
                        val from = timeline.expectedThrough(start - 1)
                        val to = timeline.expectedThrough(start + WINDOW_NS - 1)
                        val n = (to - from).toInt()
                        val base = (from - snapshot.firstSequence).toInt()
                        val x = DoubleArray(n) { loaded.values[base + it] }
                        val out = EcgWindowPreparer.resample(timeline.firstOffsetNs,
                            timeline.rate.numerator, timeline.rate.denominator, from, start, n, x)
                        writeWindowBlock(allSink, block, out)
                    }
                }
            }
            start += STEP_NS
        }
        allSink?.close()
        printRecord(id, tally)
        if (dumpFolder != null) {
            File(dumpFolder, "$id.csv").writeText(
                "start_ns,result,range,lowest_span,extreme_run_ns,baseline_span,noise_ratio,"
                    + "inverse_kurtosis,template_mismatch\n" + csv)
            val out = ByteBuffer.allocate(acceptedOut.size * OUTPUT_SAMPLES * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (window in acceptedOut) for (v in window) out.putDouble(v)
            File(dumpFolder, "$id.f64").writeBytes(out.array())
        }
        return tally
    }

    /** Writes one window of 5000 little-endian doubles through the buffered sink. */
    private fun writeWindowBlock(sink: java.io.OutputStream, block: ByteBuffer, values: DoubleArray) {
        block.clear()
        for (v in values) block.putDouble(v)
        sink.write(block.array(), 0, block.position())
    }

    /** Totals for the monitor cross-check mode. */
    private class MonitorTally {
        var windows = 0
        var accepted = 0
        var rejected = 0
        var expired = 0
        var mismatches = 0
        var ownedNs = 0L
    }

    /**
     * Monitor cross-check: each verified record is fed through
     * [EcgWindowMonitor] via its internal seam. The simulated session commits
     * one second of samples per step (state RUNNING, ENDED on the last step,
     * epoch 1, watermark at the last committed sample), and the snapshot is
     * the last 30 s of committed samples. Every Ready window is compared with
     * [EcgWindowPreparer] on the full record at the same start: same acceptance
     * and reason, values bit-equal. An empty detection list is submitted to
     * every Ready ticket.
     */
    private fun runMonitorMode(requests: List<Pair<String, String>>) {
        var rejected = 0
        var mismatched = 0
        val totals = MonitorTally()
        for ((id, path) in requests) {
            val loaded = loadVerifiedRecord(id, path)
            if (loaded == null) { rejected++; continue }
            val tally = runMonitorRecord(loaded)
            if (tally.mismatches > 0) mismatched++
            mergeMonitor(totals, tally)
            println("MON $id windows=${tally.windows} accepted=${tally.accepted}" +
                " rejected=${tally.rejected} expired=${tally.expired}" +
                " mismatches=${tally.mismatches}" +
                " owned_seconds=${fmt(tally.ownedNs.toDouble() / NS_PER_SECOND)}")
        }
        println("TOTAL windows=${totals.windows} accepted=${totals.accepted}" +
            " rejected=${totals.rejected} expired=${totals.expired}" +
            " mismatches=${totals.mismatches}" +
            " owned_seconds=${fmt(totals.ownedNs.toDouble() / NS_PER_SECOND)} records=${requests.size}")
        if (rejected > 0) error("$rejected of ${requests.size} record(s) failed verification")
        if (mismatched > 0) error("$mismatched record(s) mismatched the full-record comparison")
    }

    private fun mergeMonitor(into: MonitorTally, from: MonitorTally) {
        into.windows += from.windows
        into.accepted += from.accepted
        into.rejected += from.rejected
        into.expired += from.expired
        into.mismatches += from.mismatches
        into.ownedNs += from.ownedNs
    }

    private fun runMonitorRecord(loaded: LoadedRecord): MonitorTally {
        val channel = loaded.channel
        val timeline = channel.timeline
        val total = timeline.sampleCount
        val perStep = timeline.rate.ceilSamples(NS_PER_SECOND).coerceAtMost(total)
        val historySamples = timeline.rate.ceilSamples(30 * NS_PER_SECOND)
        val tally = MonitorTally()
        val full = TraceSnapshot(channel, 0, loaded.values, loaded.qualities)
        var committed = 0L
        var watermark = -1L
        var state = EngineState.RUNNING
        // One monitor for the whole simulated session; the seam lambdas read
        // the mutable simulation state.
        val monitor = EcgWindowMonitor(channel,
            {
                EngineStatus(state, 1L, watermark, watermark, null, 0L, null,
                    listOf(ChannelStatus(channel.id,
                        ChannelCounts(committed, 0, committed, 0, 0, 0, 0, 0, 0, 0, 0),
                        Availability.AVAILABLE)),
                    0L, 0L, null)
            },
            {
                val from = (committed - historySamples).coerceAtLeast(0L)
                TraceSnapshot(channel, from,
                    loaded.values.copyOfRange(from.toInt(), committed.toInt()),
                    loaded.qualities.copyOfRange(from.toInt(), committed.toInt()))
            })
        // The grid of this record: every window is polled in time here, so the
        // monitor must deliver exactly these windows, in index order.
        var expectedWindows = 0
        var gridStart = timeline.firstOffsetNs
        while (gridStart + WINDOW_NS <= timeline.coverageEndNs) {
            expectedWindows++
            gridStart += STEP_NS
        }
        var expectedIndex = 0L
        while (true) {
            val atEnd = committed >= total
            if (atEnd) {
                state = EngineState.ENDED
                watermark = timeline.timeAt(total - 1)
            } else {
                committed = (committed + perStep).coerceAtMost(total)
                watermark = timeline.timeAt(committed - 1)
            }
            val events = monitor.poll()
            for (ev in events) {
                if (ev.index != expectedIndex) {
                    tally.mismatches++
                    println("MON ${channel.id} MISMATCH index=${ev.index} expected=$expectedIndex " +
                        "start=${ev.startNs}")
                }
                expectedIndex++
                when (ev) {
                    is Ready -> {
                        tally.windows++
                        tally.accepted++
                        tally.ownedNs += ev.owned.toNs - ev.owned.fromNs
                        val expected = EcgWindowPreparer.prepare(full, ev.startNs)
                        if (!sameWindowOutcome(ev.window, expected)) {
                            tally.mismatches++
                            println("MON ${channel.id} MISMATCH start=${ev.startNs} " +
                                "monitor=ACCEPTED " +
                                "full=${if (expected is EcgWindow) "ACCEPTED" else (expected as RejectedEcgWindow).reason}")
                        }
                        // An empty detection list is valid: observed, nothing detected.
                        val result = monitor.submit(ev.ticket, emptyList())
                        check(result is Accepted) { "Empty submit must be accepted" }
                    }
                    is Rejected -> {
                        tally.windows++
                        tally.rejected++
                        val expected = EcgWindowPreparer.prepare(full, ev.startNs)
                        if (expected !is RejectedEcgWindow || expected.reason != ev.reason) {
                            tally.mismatches++
                            println("MON ${channel.id} MISMATCH start=${ev.startNs} " +
                                "monitor=${ev.reason} full=${if (expected is EcgWindow) "ACCEPTED" else (expected as RejectedEcgWindow).reason}")
                        }
                    }
                    // Every window is polled in time in this mode, so an Expired is a mismatch.
                    is Expired -> {
                        tally.windows++
                        tally.expired++
                        tally.mismatches++
                        println("MON ${channel.id} MISMATCH index=${ev.index} start=${ev.startNs} " +
                            "monitor=expired full=polled-in-time")
                    }
                }
            }
            if (atEnd) break
        }
        if (tally.windows != expectedWindows) {
            tally.mismatches++
            println("MON ${channel.id} MISMATCH windows=${tally.windows} expected=$expectedWindows")
        }
        return tally
    }

    /** Same acceptance and reason; accepted values bit-equal. */
    private fun sameWindowOutcome(a: EcgWindowResult, b: EcgWindowResult): Boolean {
        if (a is EcgWindow && b is EcgWindow) {
            if (a.startNs != b.startNs) return false
            for (i in 0 until OUTPUT_SAMPLES)
                if (a.valueAt(i).toBits() != b.valueAt(i).toBits()) return false
            return true
        }
        if (a is RejectedEcgWindow && b is RejectedEcgWindow)
            return a.reason == b.reason && a.startNs == b.startNs
        return false
    }

    /** Prints the synthetic artifact table; the table reports what happens, with no expected values. */
    private fun runSynthetic() {
        val rate = SampleRate(360)
        val timeline = RegularTimeline(rate, 0, rate.ceilSamples(12 * NS_PER_SECOND))
        val channel = RegularChannel("synthetic", SignalKind.ECG, "mV", timeline)
        val gen = SyntheticSignal(17)
        val start = NS_PER_SECOND
        val count = timeline.sampleCount.toInt()
        for (case in SYN_CASES) {
            val rnd = Random(1)
            val acc = DoubleArray(1)
            val values = DoubleArray(count) { i ->
                val seq = i.toLong()
                case.f(gen.sample(channel, seq).value, timeline.timeAt(seq) / 1e9, rnd, acc)
            }
            val quals = ByteArray(count) { SampleQuality.VALID.ordinal.toByte() }
            val result = EcgWindowPreparer.prepare(TraceSnapshot(channel, 0, values, quals), start)
            val verdict = when (result) {
                is EcgWindow -> "ACCEPTED"
                is RejectedEcgWindow -> result.reason.name
            }
            val m = (result as? EcgWindow)?.metrics ?: (result as? RejectedEcgWindow)?.metrics
            val tail = if (m == null) "none"
            else "range=${fmt(m.rangeMv)} lowest_span=${fmt(m.lowestSpanRangeMv)}" +
                " extreme_run_ns=${m.longestExtremeRunNs} baseline_span=${fmt(m.baselineSpanMv)}" +
                " noise_ratio=${fmt(m.noiseRatio)}"
            println("SYN ${case.name} $verdict $tail")
        }
    }

    private fun synCases(): List<SynCase> {
        val cases = mutableListOf(
            SynCase("clean", { b, _, _, _ -> b }),
            SynCase("inverted", { b, _, _, _ -> -b }),
        )
        for (k in listOf(0.02, 0.05, 0.1, 0.2, 2.0, 5.0, 9.0, 12.0))
            cases += SynCase("scaled_x$k", { b, _, _, _ -> k * b })
        for (d in listOf(1.0, 1.5, 2.0, 2.25, 2.5, 3.0))
            cases += SynCase("held_${d}s", { b, t, _, _ -> if (t >= 5.0 && t < 5.0 + d) 0.1 else b })
        for (s in listOf(0.01, 0.02, 0.05, 0.1, 0.2, 0.3))
            cases += SynCase("gauss_$s", { b, _, rnd, _ -> b + s * rnd.nextGaussian() })
        for (a in listOf(0.02, 0.05, 0.1, 0.2, 0.3))
            cases += SynCase("mains50hz_a$a", { b, t, _, _ -> b + a * sin(2 * PI * 50.0 * t) })
        for (a in listOf(0.5, 1.0, 2.0, 4.0))
            cases += SynCase("wander03hz_a$a", { b, t, _, _ -> b + a * sin(2 * PI * 0.3 * t) })
        for (d in listOf(0.5, 1.0, 1.9, 2.1, 3.0))
            cases += SynCase("step6_d$d", { b, t, _, _ -> b + if (t >= 6.0) d else 0.0 })
        for (h in listOf(3.0, 8.0, 12.0))
            cases += SynCase("spike40ms_$h", { b, t, _, _ -> if (t % 1.0 < 0.04) h else b })
        cases += SynCase("burst_5to7_g0.5", { b, t, rnd, _ -> if (t >= 5.0 && t <= 7.0) b + 0.5 * rnd.nextGaussian() else b })
        cases += SynCase("burst_3to9_g0.5", { b, t, rnd, _ -> if (t >= 3.0 && t <= 9.0) b + 0.5 * rnd.nextGaussian() else b })
        cases += SynCase("burst_4to6_g0.5", { b, t, rnd, _ -> if (t >= 4.0 && t <= 6.0) b + 0.5 * rnd.nextGaussian() else b })
        cases += SynCase("burst_5to6_g0.5", { b, t, rnd, _ -> if (t >= 5.0 && t <= 6.0) b + 0.5 * rnd.nextGaussian() else b })
        cases += SynCase("burst_5to5.8_g0.5", { b, t, rnd, _ -> if (t >= 5.0 && t <= 5.8) b + 0.5 * rnd.nextGaussian() else b })
        cases += SynCase("limited_0.2mv", { b, _, _, _ -> min(b, 0.2) })
        cases += SynCase("limited_0.9mv", { b, _, _, _ -> min(b, 0.9) })
        cases += SynCase("noecg_sine1hz", { _, t, _, _ -> sin(2 * PI * 1.0 * t) })
        cases += SynCase("noecg_sine02hz", { _, t, _, _ -> sin(2 * PI * 0.2 * t) })
        cases += SynCase("noecg_square1hz", { _, t, _, _ -> if (t % 1.0 < 0.5) 1.0 else -1.0 })
        cases += SynCase("noecg_triangle1hz", { _, t, _, _ -> 1.0 - 4.0 * abs(t % 1.0 - 0.5) })
        cases += SynCase("noecg_randomwalk", { _, _, rnd, acc -> acc[0] += 0.02 * rnd.nextGaussian(); acc[0] })
        cases += SynCase("noecg_gauss0.02", { _, _, rnd, _ -> 0.02 * rnd.nextGaussian() })
        cases += SynCase("noecg_gauss0.3", { _, _, rnd, _ -> 0.3 * rnd.nextGaussian() })
        return cases
    }

    private val SYN_CASES: List<SynCase> = synCases()

    private fun fmt(v: Double): String = String.format(Locale.ROOT, "%.6f", v)

    private fun printRecord(id: String, t: ReasonTally) {
        println("ECG $id windows=${t.windows} accepted=${t.accepted} rejected=${t.windows - t.accepted}")
        println("ECG $id reasons " + EcgRejection.entries.joinToString(" ") { "${it.name}=${t.reasons[it] ?: 0}" })
        if (t.metrics.isEmpty()) {
            println("ECG $id metrics none")
            return
        }
        for ((name, values) in metricColumns(t.metrics)) {
            val sorted = values.sorted()
            val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
            else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
            println("ECG $id metric $name min=${fmt(sorted.first())} median=${fmt(median)} max=${fmt(sorted.last())}")
        }
    }

    private fun metricColumns(metrics: List<EcgWindowMetrics>): List<Pair<String, List<Double>>> = listOf(
        "range" to metrics.map { it.rangeMv },
        "lowest_span" to metrics.map { it.lowestSpanRangeMv },
        "baseline_span" to metrics.map { it.baselineSpanMv },
        "noise_ratio" to metrics.map { it.noiseRatio },
        "inverse_kurtosis" to metrics.map { it.inverseKurtosis },
        "template_mismatch" to metrics.map { it.templateMismatch },
        "extreme_run_ns" to metrics.map { it.longestExtremeRunNs.toDouble() },
    )

    private fun merge(into: ReasonTally, from: ReasonTally) {
        into.windows += from.windows
        into.accepted += from.accepted
        for ((k, v) in from.reasons) into.reasons[k] = (into.reasons[k] ?: 0) + v
        into.metrics += from.metrics
    }

    private fun printTotals(t: ReasonTally) {
        println("TOTAL windows=${t.windows} accepted=${t.accepted} rejected=${t.windows - t.accepted}")
        println("TOTAL reasons " + EcgRejection.entries.joinToString(" ") { "${it.name}=${t.reasons[it] ?: 0}" })
        if (t.metrics.isEmpty()) {
            println("TOTAL metrics none")
            return
        }
        for ((name, values) in metricColumns(t.metrics)) {
            val sorted = values.sorted()
            val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
            else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
            println("TOTAL metric $name min=${fmt(sorted.first())} median=${fmt(median)} max=${fmt(sorted.last())}")
        }
    }
}