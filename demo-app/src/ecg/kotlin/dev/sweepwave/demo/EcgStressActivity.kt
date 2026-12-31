package dev.sweepwave.demo

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.android.WaveformSurface
import dev.sweepwave.ecg.EcgCodec
import dev.sweepwave.ecg.EcgModel
import dev.sweepwave.ecg.EcgOpen
import dev.sweepwave.poc.analysis.EcgAnalysis
import dev.sweepwave.poc.analysis.EcgAnalysisStats
import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.EngineStatus
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.time.MonotonicClock
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Experimental benchmark-only stress run, with the ECG analysis optionally
 * attached to channel S1. RESEARCH ONLY, NOT FOR DIAGNOSIS: no markers, no
 * alarms, and nothing beat-like is ever shown or logged. The screen only
 * carries the disclaimer, the mode, the elapsed seconds, the number of
 * posted display updates, the WINDOW counters when analysis is on, and the
 * final status; the only log lines are the start and the finish with the run
 * id, under the tag "SweepEcgStress".
 */
class EcgStressActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var text: TextView

    private val plan = ReplayPlan(
        (1..12).map {
            RegularChannel(
                "S$it", SignalKind.ECG, "mV", RegularTimeline(SampleRate(1000), 0, 1000 * 60 + 1)
            )
        },
        true
    )
    private val ages = Ages(plan.recordEndNs)

    private val handler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (finished.get()) return
            tick()
            if (finished.get()) return
            handler.postDelayed(this, TICK_MS)
        }
    }

    @Volatile private var runId = ""
    @Volatile private var analysisOn = false
    private var ownsRun = false
    private var reportDir: File? = null
    private val memory = JSONObject()

    @Volatile private var codec: EcgCodec? = null
    @Volatile private var detector: EcgCodecDetector? = null
    @Volatile private var ecgAnalysis: EcgAnalysis? = null
    @Volatile private var session: ReplaySession? = null
    @Volatile private var surface: WaveformSurface? = null
    @Volatile private var openNs = -1L

    private var startedAt = 0L
    @Volatile private var startElapsedNs = 0L
    @Volatile private var startCpuMs = -1L

    private var lastWindowSteps = 0L
    private var lastWindowStepNsTotal = 0L
    private var windowStepNs = ArrayList<Long>()
    private var windowStepMerged = 0L
    private var lastTextMs = 0L
    private var endedAt = 0L

    private val finished = AtomicBoolean(false)

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true
        text = TextView(this)
        root.addView(
            text, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(root)
        text.text = DISCLAIMER
        // A recreated activity starts no run.
        if (savedInstanceState != null) return
        val id = intent.getStringExtra(EXTRA_RUN)
        if (id == null || !RUN_ID_PATTERN.matches(id)) {
            text.text = "failed: bad run id"
            return
        }
        if (!RUNNING.compareAndSet(false, true)) {
            text.text = "failed: a run is already in progress"
            return
        }
        runId = id
        analysisOn = intent.getBooleanExtra(EXTRA_ANALYSIS, false)
        ownsRun = true
        val worker = Thread({ prepare() })
        worker.name = "ecg-stress"
        worker.isDaemon = true
        worker.start()
    }

    override fun onStop() {
        if (ownsRun) {
            endRun("INTERRUPTED", "onStop before the end")
        }
        super.onStop()
    }

    // ------------------------------------------------------------------
    // Step 1, background: memory, optional timed open, memory
    // ------------------------------------------------------------------

    private fun prepare() {
        Log.i(TAG, "started run=$runId")
        var unavailable: String? = null
        var error: String? = null
        try {
            reportDir = getExternalFilesDir("ecg")
            if (reportDir == null) {
                error = "getExternalFilesDir returned null"
            } else {
                File(reportDir, "stress-$runId.json").delete()
                memory.put("before", memoryRecord())
                if (analysisOn) {
                    val openStart = System.nanoTime()
                    val opened = EcgCodec.open()
                    openNs = System.nanoTime() - openStart
                    if (opened is EcgOpen.Unavailable) {
                        unavailable = opened.reason.name + ": " + opened.detail
                    } else {
                        codec = (opened as EcgOpen.Ready).codec
                        memory.put("ready", memoryRecord())
                    }
                } else {
                    // Analysis off: EcgCodec is never touched at all.
                    memory.put("ready", memoryRecord())
                }
            }
        } catch (e: Throwable) {
            error = e.javaClass.name + ": " + (e.message ?: "no message")
        }
        when {
            error != null -> endRun("ERROR", error)
            unavailable != null -> endRun("UNAVAILABLE", unavailable)
            else -> runOnUiThread {
                if (!isFinishing && !isDestroyed && !finished.get()) {
                    startReplay()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Step 2, UI thread: session, surface, START, tick
    // ------------------------------------------------------------------

    private fun startReplay() {
        try {
            if (finished.get() || session != null) return
            if (analysisOn) {
                val det = EcgCodecDetector(codec ?: error("codec missing with analysis on"))
                detector = det
                ecgAnalysis = EcgAnalysis("S1", det)
            }
            val s = ReplaySession(
                plan,
                MonotonicClock { SystemClock.elapsedRealtimeNanos() },
                17,
                analysis = ecgAnalysis
            )
            session = s
            val view = WaveformSurface(this, s, TraceStyle.LOSSLESS_HAIRLINE, false, ages::posted)
            surface = view
            root.addView(
                view, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
            s.submit(Control.START)
            startedAt = SystemClock.elapsedRealtime()
            startElapsedNs = SystemClock.elapsedRealtimeNanos()
            startCpuMs = Process.getElapsedCpuTime()
            lastTextMs = startedAt
            updateText(null)
            handler.postDelayed(tickRunnable, TICK_MS)
        } catch (e: Throwable) {
            endRun("ERROR", e.javaClass.name + ": " + (e.message ?: "no message"))
        }
    }

    // ------------------------------------------------------------------
    // Step 3, the 250 ms tick; step 4, the finish decision
    // ------------------------------------------------------------------

    private fun tick() {
        try {
            if (finished.get()) return
            val s = session ?: return
            val st = s.status()
            if (analysisOn) {
                val stats = ecgAnalysis?.stats
                if (stats != null) {
                    val delta = stats.windowSteps - lastWindowSteps
                    val nsDelta = stats.windowStepNsTotal - lastWindowStepNsTotal
                    lastWindowSteps = stats.windowSteps
                    lastWindowStepNsTotal = stats.windowStepNsTotal
                    if (delta == 1L) {
                        windowStepNs.add(nsDelta)
                    } else if (delta > 1L) {
                        windowStepMerged += 1L
                    }
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastTextMs >= 1000L) {
                lastTextMs = now
                updateText(null)
            }
            when (st.state) {
                EngineState.ENDED -> {
                    if (endedAt == 0L) endedAt = now
                    val stats = ecgAnalysis?.stats
                    val accounted = stats == null || stats.due ==
                        stats.accepted + stats.refused + stats.failed +
                        stats.rejected + stats.queueFull + stats.dropped
                    if (ages.finalPosted() && accounted) {
                        endRun("OK", "")
                    } else if (now - endedAt > 5000L) {
                        var why = ""
                        if (!ages.finalPosted()) why += "final display update not posted "
                        if (!accounted) why += "window counters not balanced"
                        endRun("INCOMPLETE", why.trim())
                    }
                }
                EngineState.ERROR, EngineState.STOPPED, EngineState.PAUSED ->
                    endRun("SESSION_ERROR", st.error ?: st.state.name)
                else -> if (startedAt > 0L && now - startedAt > 75_000L) {
                    endRun("TIMEOUT", "more than 75 s after START")
                }
            }
        } catch (e: Throwable) {
            endRun("ERROR", e.javaClass.name + ": " + (e.message ?: "no message"))
        }
    }

    private fun updateText(finalStatus: String?) {
        val elapsed = if (startedAt > 0L) (SystemClock.elapsedRealtime() - startedAt) / 1000L else 0L
        val builder = StringBuilder()
        builder.append(DISCLAIMER)
        builder.append('\n')
        builder.append(if (analysisOn) "analysis on" else "analysis off")
        builder.append('\n')
        builder.append(elapsed)
        builder.append(" s")
        builder.append('\n')
        builder.append(ages.count())
        builder.append(" display updates posted")
        if (analysisOn) {
            val stats = ecgAnalysis?.stats
            if (stats != null) {
                builder.append('\n')
                builder.append("WINDOW due=").append(stats.due)
                builder.append(" ready=").append(stats.ready)
                builder.append(" accepted=").append(stats.accepted)
                builder.append(" rejected=").append(stats.rejected)
                builder.append(" expired=").append(stats.expired)
                builder.append(" failed=").append(stats.failed)
            }
        }
        if (finalStatus != null) {
            builder.append('\n')
            builder.append(finalStatus)
        }
        text.text = builder.toString()
    }

    // ------------------------------------------------------------------
    // Step 5: figures, shutdown, report; every path releases the guard
    // ------------------------------------------------------------------

    private fun endRun(status: String, detail: String) {
        if (!ownsRun || !finished.compareAndSet(false, true)) return
        handler.removeCallbacksAndMessages(null)
        var finalStatus = status
        var finalDetail = detail
        val report = JSONObject()
        report.put("format", REPORT_FORMAT)
        report.put("run", runId)
        report.put("analysis", analysisOn)
        report.put("device_model", Build.MODEL)
        report.put("sdk", Build.VERSION.SDK_INT)
        report.put("build_time", Build.TIME)
        report.put("seconds", SECONDS)
        val worker = Thread {
            try {
                removeSurface()
                if (analysisOn && openNs >= 0L) {
                    report.put("open_ns", openNs)
                    report.put("model_sha256", EcgModel.SHA256)
                }
                val s = session
                if (s != null) {
                    // Stats and CPU/elapsed figures are taken BEFORE requestShutdown.
                    val st = s.status()
                    takeFigures(st, report)
                    memory.put("after", memoryRecord())
                } else {
                    takeFigures(null, report)
                }
            } catch (e: Throwable) {
                finalStatus = "ERROR"
                finalDetail = e.javaClass.name + ": " + (e.message ?: "no message")
            }
            try {
                report.put("memory", memory)
                report.put("shutdown", shutdownAndAwait(safeSession()))
            } catch (e: Throwable) {
                report.put("shutdown", JSONObject()
                    .put("outcome", "SHUTDOWN_FAILED")
                    .put("error", e.javaClass.name + ": " + (e.message ?: "no message")))
            }
            report.put("status", finalStatus)
            report.put("detail", finalDetail)
            try {
                writeReport(report)
            } catch (e: Throwable) {
                // Last resort: a minimal ERROR report so the run is never silent.
                try {
                    writeReport(
                        JSONObject()
                            .put("format", REPORT_FORMAT)
                            .put("run", runId)
                            .put("status", "ERROR")
                            .put("detail", e.javaClass.name + ": " + (e.message ?: "no message"))
                    )
                } catch (_: Throwable) {
                }
            }
            RUNNING.set(false)
            Log.i(TAG, "finished run=$runId status=$finalStatus")
            runOnUiThread {
                if (!isDestroyed) {
                    updateText(finalStatus)
                }
            }
        }
        worker.name = "ecg-stress-final"
        worker.isDaemon = true
        worker.start()
    }

    private fun safeSession(): ReplaySession? = session

    private fun removeSurface() {
        val view = surface ?: return
        val done = CountDownLatch(1)
        val remove = Runnable {
            try {
                root.removeView(view)
            } catch (_: Throwable) {
            } finally {
                surface = null
                done.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            remove.run()
        } else {
            runOnUiThread(remove)
            done.await(10L, TimeUnit.SECONDS)
        }
    }

    private fun takeFigures(st: EngineStatus?, report: JSONObject) {
        val det = detector
        if (det != null) {
            report.put("infer_ns", longArray(det.inferNs()))
            report.put("infer_cpu_ns", longArray(det.inferCpuNs()))
            val reasons = JSONObject()
            for ((name, count) in det.failureCounts()) {
                reasons.put(name, count)
            }
            report.put("failure_reasons", reasons)
        }
        val an = ecgAnalysis
        if (an != null) {
            report.put("stats", statsJson(an.stats))
        }
        val posted = JSONArray()
        for (v in ages.snapshot()) posted.put(v)
        report.put("posted_age_ns", posted)
        val postedAt = JSONArray()
        for (v in ages.postedAtSnapshot()) postedAt.put(if (v >= 0L) v - startElapsedNs else -1L)
        report.put("posted_at_ns", postedAt)
        if (analysisOn) {
            val stepNs = JSONArray()
            for (v in windowStepNs) stepNs.put(v)
            report.put("window_step_ns", stepNs)
            report.put("window_step_merged", windowStepMerged)
        }
        val expected = plan.channels.sumOf { it.timeline.sampleCount }
        report.put("expected_samples", expected)
        if (st == null) {
            report.put("valid", 0L)
            report.put("missing", 0L)
            report.put("late", 0L)
            report.put("overflow", 0L)
            report.put("all_accounted", false)
            report.put("wall_ns", -1L)
            report.put("process_cpu_ms", -1L)
            return
        }
        val counts = st.channels.map { it.counts }
        report.put("valid", counts.sumOf { it.valid })
        report.put("missing", counts.sumOf { it.missing })
        report.put("late", counts.sumOf { it.late })
        report.put("overflow", counts.sumOf { it.overflow })
        val complete = st.state == EngineState.ENDED && st.watermarkNs == plan.recordEndNs &&
            st.frontierNs == plan.endCutoffNs && st.error == null
        val intact = complete && st.channels.all { ch ->
            val n = plan.channels.first { it.id == ch.id }.timeline.sampleCount
            ch.counts.run { valid == n && attempted == n && accounted == n && pending == 0 }
        }
        report.put("all_accounted", intact)
        val endElapsed = SystemClock.elapsedRealtimeNanos()
        val endCpu = Process.getElapsedCpuTime()
        if (startElapsedNs > 0L) {
            report.put("wall_ns", endElapsed - startElapsedNs)
        } else {
            report.put("wall_ns", -1L)
        }
        if (startCpuMs >= 0L) {
            report.put("process_cpu_ms", endCpu - startCpuMs)
        } else {
            report.put("process_cpu_ms", -1L)
        }
    }

    private fun shutdownAndAwait(s: ReplaySession?): JSONObject {
        val out = JSONObject()
        if (s == null) {
            out.put("outcome", "NO_SESSION")
            return out
        }
        try {
            val receipt = s.requestShutdown()
            val result = receipt.await(10_000L)
            out.put("outcome", result.outcome.name)
            result.unreleased?.let { out.put("unreleased", it) }
        } catch (e: Throwable) {
            out.put("outcome", "AWAIT_FAILED")
            out.put("error", e.javaClass.name + ": " + (e.message ?: "no message"))
        }
        return out
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** gc, then PSS, native heap and /proc/self/status; never inside a timed section. */
    private fun memoryRecord(): JSONObject {
        Runtime.getRuntime().gc()
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        var vmRss = -1L
        var vmHwm = -1L
        try {
            for (line in File("/proc/self/status").readLines()) {
                if (line.startsWith("VmRSS:")) {
                    vmRss = line.substring(6).trim().removeSuffix("kB").trim().toLong()
                } else if (line.startsWith("VmHWM:")) {
                    vmHwm = line.substring(6).trim().removeSuffix("kB").trim().toLong()
                }
            }
        } catch (_: Throwable) {
            // keep -1 markers if the status file cannot be read
        }
        val record = JSONObject()
        record.put("total_pss_kb", info.totalPss)
        record.put("native_pss_kb", info.nativePss)
        record.put("dalvik_pss_kb", info.dalvikPss)
        record.put("native_heap_allocated", Debug.getNativeHeapAllocatedSize())
        record.put("vm_rss_kb", vmRss)
        record.put("vm_hwm_kb", vmHwm)
        return record
    }

    private fun statsJson(stats: EcgAnalysisStats): JSONObject {
        val out = JSONObject()
        out.put("ready", stats.ready)
        out.put("rejected", stats.rejected)
        out.put("expired", stats.expired)
        out.put("accepted", stats.accepted)
        out.put("refused", stats.refused)
        out.put("failed", stats.failed)
        out.put("queueFull", stats.queueFull)
        out.put("dropped", stats.dropped)
        out.put("ownedDetections", stats.ownedDetections)
        out.put("steps", stats.steps)
        out.put("stepNsTotal", stats.stepNsTotal)
        out.put("stepNsMax", stats.stepNsMax)
        out.put("windowSteps", stats.windowSteps)
        out.put("windowStepNsTotal", stats.windowStepNsTotal)
        out.put("due", stats.due)
        out.put("prepareNsTotal", stats.prepareNsTotal)
        out.put("prepareNsMax", stats.prepareNsMax)
        out.put("windowStepNsMax", stats.windowStepNsMax)
        out.put(
            "disabledReason",
            if (stats.disabledReason == null) JSONObject.NULL else stats.disabledReason
        )
        return out
    }

    private fun longArray(values: LongArray): JSONArray {
        val array = JSONArray()
        for (v in values) array.put(v)
        return array
    }

    /** stress-<run>.json, written as .tmp, flush, fsync, close, then rename. */
    private fun writeReport(report: JSONObject) {
        val dir = reportDir
        if (dir == null) {
            throw IllegalStateException("getExternalFilesDir returned null")
        }
        val tmp = File(dir, "stress-$runId.json.tmp")
        val out = FileOutputStream(tmp)
        try {
            out.write(report.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        } finally {
            out.close()
        }
        val final = File(dir, "stress-$runId.json")
        if (!tmp.renameTo(final)) {
            throw IllegalStateException("could not rename stress-$runId.json.tmp to stress-$runId.json")
        }
    }

    /**
     * A private copy of the Trial.posted logic of StressActivity: one slot per
     * 100 ms replay position, first value wins, -1 means not posted. The age
     * starts at frame publication, so the posted_at_ns figure is the one that
     * shows late publication. The callback comes from the surface thread, so
     * every access is synchronised.
     */
    private class Ages(private val recordEndNs: Long) {
        private val slots = LongArray(SECONDS * 10 + 1) { -1L }
        private val postedAtSlots = LongArray(SECONDS * 10 + 1) { -1L }

        @Synchronized
        fun posted(time: Long, age: Long) {
            if (time !in 0..recordEndNs || time % 100_000_000L != 0L) return
            val index = (time / 100_000_000L).toInt()
            if (slots[index] < 0L) {
                slots[index] = age
                postedAtSlots[index] = SystemClock.elapsedRealtimeNanos()
            }
        }

        @Synchronized
        fun count(): Int = slots.count { it >= 0L }

        @Synchronized
        fun finalPosted(): Boolean = slots.last() >= 0L

        @Synchronized
        fun snapshot(): LongArray = slots.copyOf()

        @Synchronized
        fun postedAtSnapshot(): LongArray = postedAtSlots.copyOf()
    }

    companion object {
        private const val TAG = "SweepEcgStress"
        private const val DISCLAIMER = "Experimental engineering run, not for diagnosis"
        private const val EXTRA_RUN = "run"
        private const val EXTRA_ANALYSIS = "analysis"
        private const val REPORT_FORMAT = "sweepwave-ecg-stress-3"
        private const val SECONDS = 60
        private const val TICK_MS = 250L
        private val RUN_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,40}")

        /** One stress run at a time, for the whole process. */
        private val RUNNING = AtomicBoolean(false)
    }
}