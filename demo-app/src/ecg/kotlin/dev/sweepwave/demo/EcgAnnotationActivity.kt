package dev.sweepwave.demo

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import dev.sweepwave.ecg.AnnotationState
import dev.sweepwave.ecg.DISCLAIMER
import dev.sweepwave.ecg.DemoStrip
import dev.sweepwave.ecg.DemoStrips
import dev.sweepwave.ecg.EcgCodec
import dev.sweepwave.ecg.EcgInference
import dev.sweepwave.ecg.EcgModel
import dev.sweepwave.ecg.EcgOpen
import dev.sweepwave.ecg.WindowOutcome
import dev.sweepwave.ecg.dueWindows
import dev.sweepwave.ecg.isSettled
import dev.sweepwave.ecg.regionText
import dev.sweepwave.ecg.regionsCsv
import dev.sweepwave.ecg.shown
import dev.sweepwave.poc.analysis.EcgWindow
import dev.sweepwave.poc.analysis.EcgWindowPreparer
import dev.sweepwave.poc.analysis.RejectedEcgWindow
import dev.sweepwave.poc.geometry.ViewMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Benchmark-only annotation run driven by extras like EcgStressActivity. RESEARCH
 * ONLY, NOT FOR DIAGNOSIS. Load and EcgCodec.open() run on one single-thread
 * executor, open() only when analysis is on. Playback is real speed on the
 * Choreographer, playhead = frame time - start time, unclamped for settle();
 * every frame submits dueWindows(...) to the executor. Only frameClass is read.
 * Only log lines: start and finish with the run id, tag "SweepEcgAnnot". */
class EcgAnnotationActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var regionInfo: TextView
    private lateinit var view: EcgAnnotationView
    private lateinit var seek: SeekBar
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val shotThread = HandlerThread("ecg-annot-shot").apply { start() }
    private val shotHandler = Handler(shotThread.looper)
    private val choreographer = Choreographer.getInstance()
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (finished.get()) return
            try {
                frame(frameTimeNanos)
            } catch (e: Throwable) {
                endRun("ERROR", e.javaClass.name + ": " + (e.message ?: "no message"))
                return
            }
            choreographer.postFrameCallback(this)
        }
    }
    @Volatile private var runId = ""
    private var stripId = "mitbih105"
    @Volatile private var analysisOn = false
    @Volatile private var analysisNext = false
    @Volatile private var annotationsOn = false
    private var shotAtMs = -1L
    private var shotSeconds = 10L
    private var ownsRun = false
    private var guardReleased = false
    private var reportDir: File? = null
    private var strip: DemoStrip? = null
    @Volatile private var state: AnnotationState? = null
    @Volatile private var codec: EcgCodec? = null
    @Volatile private var unavailable: String? = null
    private var codecOpens = 0
    private var firstRun = true
    private var reporting = false // UI thread only; Restart waits until the report is written.
    private var submitted = 0
    private var startNs = 0L
    private var lastFrameNs = 0L
    @Volatile private var playhead = 0L
    private val frameNs = LongArray(20_000)
    private var frameCount = 0
    private val inferNs = ArrayList<Long>()
    private val inferLock = Any()
    @Volatile private var touched = false
    private val finished = AtomicBoolean(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Read before the controls are built, so that the switches show the state of this run.
        analysisOn = intent.getBooleanExtra(EXTRA_ANALYSIS, false)
        annotationsOn = intent.getBooleanExtra(EXTRA_ANNOTATIONS, false)
        buildUi()
        if (savedInstanceState != null) { info.text = "failed: activity recreated"; return } // A recreated activity starts no run.
        val id = intent.getStringExtra(EXTRA_RUN)
        if (id == null || !RUN_ID_PATTERN.matches(id)) { info.text = "failed: bad run id"; return }
        val stripExtra = intent.getStringExtra(EXTRA_STRIP) ?: "mitbih105"
        if (stripExtra != "mitbih105" && stripExtra != "ludb10") { info.text = "failed: bad strip '$stripExtra'"; return }
        val shotSec = intent.getIntExtra(EXTRA_SHOT_SECONDS, 10)
        if (shotSec != 2 && shotSec != 5 && shotSec != 10 && shotSec != 20 && shotSec != 30) { info.text = "failed: bad shotSeconds $shotSec"; return }
        if (!RUNNING.compareAndSet(false, true)) { info.text = "failed: a run is already in progress"; return }
        ownsRun = true
        runId = id; stripId = stripExtra
        shotAtMs = intent.getLongExtra(EXTRA_SHOT_AT_MS, -1L)
        shotSeconds = shotSec.toLong()
        executor.execute { prepare() }
    }
    override fun onStop() {
        if (ownsRun && !finished.get()) endRun("INTERRUPTED", "onStop before the end")
        super.onStop()
    }
    override fun onDestroy() {
        executor.shutdownNow()
        shotThread.quitSafely()
        choreographer.removeFrameCallback(frameCallback)
        handler.removeCallbacksAndMessages(null)
        view.onRegionTap = null
        releaseGuard()
        super.onDestroy()
    }
    /** RUNNING is released exactly once on every path, failed starts included. */
    private fun releaseGuard() { if (ownsRun && !guardReleased) { RUNNING.set(false); guardReleased = true } }
    private fun touch() { touched = true }
    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.setOnClickListener { touch(); onClick() }
        return b
    }
    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true
        info = TextView(this); root.addView(info)
        regionInfo = TextView(this); regionInfo.setLines(3); root.addView(regionInfo) // Always 3 lines, so that a tap does not change the height of the view.
        view = EcgAnnotationView(this)
        root.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val show = Switch(this)
        show.text = "Show annotations"
        show.isChecked = annotationsOn
        show.setOnCheckedChangeListener { _, checked -> // Display only, no inference.
            touch(); annotationsOn = checked; regionInfo.text = ""
            view.shown = state?.shown(annotationsOn) ?: view.shown
            view.invalidate(); showState()
        }
        root.addView(show)
        val analysis = Switch(this)
        analysis.text = "Analysis (next run)"
        analysis.isChecked = analysisOn
        analysisNext = analysisOn
        analysis.setOnCheckedChangeListener { _, checked -> touch(); analysisNext = checked } // Fixed when a run starts.
        root.addView(analysis)
        val modeRow = LinearLayout(this)
        modeRow.addView(button("Sweep") { view.mode = ViewMode.SWEEP; view.invalidate() })
        modeRow.addView(button("Scroll") { view.mode = ViewMode.SCROLL; view.invalidate() })
        val zoomRow = LinearLayout(this)
        for (sec in intArrayOf(2, 5, 10, 20, 30)) zoomRow.addView(button("${sec}s") { view.durationNs = sec * 1_000_000_000L; view.invalidate() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(button("Restart") { restartRun() })
        root.addView(modeRow)
        root.addView(zoomRow)
        seek = SeekBar(this)
        seek.visibility = View.GONE
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                view.positionNs = progress.toLong() * SEEK_STEP_NS; view.invalidate()
            }
            override fun onStartTrackingTouch(bar: SeekBar) { touch() }
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
        root.addView(seek)
        setContentView(root)
        view.onRegionTap = { region -> regionInfo.text = if (region == null) "no region" else regionText(region) }
        showState()
    }
    private fun showState() {
        val b = StringBuilder()
        b.append(DISCLAIMER).append('\n') // Always, so that the switch does not change the height of the view.
        strip?.let { s ->
            b.append("source: ").append(s.source.source).append('\n')
            b.append("changes: ").append(s.source.changes).append('\n')
            b.append("licence: ").append(s.source.licence).append('\n')
        }
        b.append(if (analysisOn) "analysis on" else "analysis off").append(", ")
        b.append(if (annotationsOn) "annotations on" else "annotations off")
        info.text = b.toString()
    }
    private fun openCodec() {
        codecOpens++
        unavailable = null
        when (val opened = EcgCodec.open()) {
            is EcgOpen.Ready -> codec = opened.codec
            is EcgOpen.Unavailable -> unavailable = opened.reason.name + ": " + opened.detail
        }
    }
    /** On the executor: delete old files of this run, load, optional open. */
    private fun prepare() {
        Log.i(TAG, "started run=$runId")
        try {
            reportDir = getExternalFilesDir("ecg")
            if (reportDir == null) throw IllegalStateException("getExternalFilesDir returned null")
            for (name in arrayOf(".json", "-regions.csv", "-sweep.png", "-scroll.png")) File(reportDir!!, "annot-$runId$name").delete()
            strip = DemoStrips.load(stripId) { assets.open(it).readBytes() }
            if (analysisOn) openCodec() // Analysis off: EcgCodec is never touched at all.
        } catch (e: Throwable) {
            runOnUiThread { if (!isDestroyed) info.text = "failed: " + e.javaClass.name + ": " + (e.message ?: "no message") }
            releaseGuard()
            return
        }
        runOnUiThread { if (!isFinishing && !isDestroyed) startRun() }
    }
    private fun startRun() {
        val s = strip ?: return
        state = AnnotationState.start(1L, 0L, s.endNs)
        submitted = 0; playhead = 0L
        startNs = System.nanoTime(); lastFrameNs = 0L
        view.strip = s
        view.shown = state!!.shown(annotationsOn)
        view.runActive = true
        view.mode = ViewMode.SWEEP
        view.durationNs = 10_000_000_000L
        view.measuring = firstRun
        seek.visibility = View.GONE
        showState()
        choreographer.postFrameCallback(frameCallback)
    }
    private fun restartRun() {
        val st = state ?: return
        if (reporting) return
        regionInfo.text = "" // A region of the last run must not stay on screen.
        choreographer.removeFrameCallback(frameCallback) // A running strip must not get a second callback.
        if (analysisNext != analysisOn) { // Applied here, and only then may the codec be opened.
            analysisOn = analysisNext
            if (analysisOn && codec == null) executor.execute { openCodec() }
        }
        state = st.restart(st.run + 1)
        firstRun = false
        submitted = 0; playhead = 0L
        startNs = System.nanoTime(); lastFrameNs = 0L
        finished.set(false)
        view.runActive = true
        view.measuring = false
        view.shown = state!!.shown(annotationsOn)
        seek.visibility = View.GONE
        showState()
        choreographer.postFrameCallback(frameCallback)
    }
    private fun frame(frameTimeNanos: Long) {
        if (view.measuring && lastFrameNs != 0L && frameCount < frameNs.size) { frameNs[frameCount] = frameTimeNanos - lastFrameNs; frameCount++ }
        lastFrameNs = frameTimeNanos
        val ph = maxOf(0L, frameTimeNanos - startNs) // Not limited to endNs, for settle(). The first frame time can be before startNs.
        playhead = ph
        view.playheadNs = ph
        view.invalidate()
        val st = state ?: return
        if (analysisOn) {
            val due = dueWindows(st, submitted, ph)
            if (due.first <= due.last) {
                var cur = st
                for (k in due) {
                    if (codec == null) {
                        // Unavailable: every due window is settled as Failed and the trace still runs.
                        cur = cur.settle(cur.run, k, WindowOutcome.Failed(unavailable ?: "CODEC_UNAVAILABLE"), ph)
                    } else {
                        val from = st.windowStartNs(k)
                        executor.execute { runWindow(st.run, k, from) }
                    }
                }
                state = cur
                view.shown = cur.shown(annotationsOn)
                submitted = due.last + 1
            }
        }
        val now = state ?: return
        if (ph >= st.endNs && (!analysisOn || isSettled(now))) endRun("OK", "")
        else if (ph - st.endNs > 15_000_000_000L) endRun("INCOMPLETE", "not settled 15 s after endNs")
    }
    private fun runWindow(run: Long, index: Int, start: Long) {
        val outcome = try {
            val c = codec ?: throw IllegalStateException("codec missing")
            when (val prepared = EcgWindowPreparer.prepare(strip!!.snapshot, start)) {
                is RejectedEcgWindow -> WindowOutcome.Rejected(prepared.reason)
                else -> {
                    val w = prepared as EcgWindow
                    val t0 = System.nanoTime()
                    val result = try { c.infer(w.copyValues()) } finally {
                        synchronized(inferLock) { inferNs.add(System.nanoTime() - t0) }
                    }
                    when (result) {
                        is EcgInference.Output -> WindowOutcome.Analysed(IntArray(EcgModel.SAMPLES) { result.logits.frameClass(it) })
                        is EcgInference.Failed -> WindowOutcome.Failed(result.reason.name)
                    }
                }
            }
        } catch (e: Throwable) {
            WindowOutcome.Failed(e.javaClass.name) // An exception becomes Failed(class name).
        }
        // Results of an old run reach settle with their old number and change nothing.
        handler.post {
            if (finished.get()) return@post
            val st = state ?: return@post
            state = st.settle(run, index, outcome, playhead)
            view.shown = state!!.shown(annotationsOn)
            view.invalidate()
        }
    }
    /** At the end, in order: stop measuring; regions csv; sweep png; optional
     * scroll png; json LAST. Writing happens on the executor; measuring and the
     * report belong only to the first run. */
    private fun endRun(status: String, detail: String) {
        if (!finished.compareAndSet(false, true)) return
        choreographer.removeFrameCallback(frameCallback)
        view.measuring = false
        view.runActive = false
        view.invalidate()
        seek.max = ((strip?.endNs ?: 0L) / SEEK_STEP_NS).toInt()
        seek.visibility = View.VISIBLE
        val st = state
        if (!firstRun || st == null) {
            runOnUiThread { if (!isDestroyed) info.text = info.text.toString() + "\n" + status }
            return
        }
        firstRun = false
        reporting = true
        executor.execute { finishWork(st, status, detail) }
    }
    private fun finishWork(st: AnnotationState, status: String, detail: String) {
        var finalStatus = status
        var finalDetail = detail
        try {
            val s = strip ?: throw IllegalStateException("no strip")
            val dir = reportDir ?: throw IllegalStateException("no report folder")
            writeText(File(dir, "annot-$runId-regions.csv"), regionsCsv(s.id, st.regions))
            val visible = status != "INTERRUPTED" // No window to copy after onStop.
            if (visible) { waitFrames(); copyWindowPng(File(dir, "annot-$runId-sweep.png")) }
            if (visible && shotAtMs >= 0) {
                runOnUiThread {
                    view.mode = ViewMode.SCROLL
                    view.durationNs = shotSeconds * 1_000_000_000L
                    view.positionNs = shotAtMs * 1_000_000L
                    seek.progress = (view.positionNs / SEEK_STEP_NS).toInt()
                    view.invalidate()
                }
                waitFrames()
                copyWindowPng(File(dir, "annot-$runId-scroll.png"))
            }
        } catch (e: Throwable) {
            finalStatus = "ERROR"
            finalDetail = e.javaClass.name + ": " + (e.message ?: "no message")
        }
        try {
            writeReport(st, finalStatus, finalDetail)
        } catch (e: Throwable) {
            finalDetail = "report failed: " + e.javaClass.name + ": " + (e.message ?: "no message")
        }
        runOnUiThread { reporting = false; if (!isDestroyed) info.text = info.text.toString() + "\n" + finalStatus + " " + finalDetail }
        Log.i(TAG, "finished run=$runId status=$finalStatus")
    }
    /** Off the UI thread: returns after four more frames, so that the last invalidate is on screen. */
    private fun waitFrames() {
        repeat(4) {
            val latch = CountDownLatch(1)
            runOnUiThread { choreographer.postFrameCallback { latch.countDown() } }
            latch.await(2L, TimeUnit.SECONDS)
        }
    }
    /** PixelCopy of the own window (API 26); the file is written off the UI thread. */
    private fun copyWindowPng(target: File) {
        val vw = window.decorView.width
        val vh = window.decorView.height
        check(vw > 0 && vh > 0) { "screenshot: no window size" }
        val bitmap = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        val code = AtomicInteger(-1)
        PixelCopy.request(window, bitmap, { result -> code.set(result); done.countDown() }, shotHandler)
        check(done.await(5L, TimeUnit.SECONDS) && code.get() == PixelCopy.SUCCESS) { "screenshot: PixelCopy result ${code.get()}" }
        FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    private fun writeText(file: File, text: String) { FileOutputStream(file).use { it.write(text.toByteArray(Charsets.UTF_8)) } }
    private fun writeReport(st: AnnotationState, status: String, detail: String) {
        val dir = reportDir ?: throw IllegalStateException("no report folder")
        val report = JSONObject()
        report.put("format", REPORT_FORMAT).put("run", runId).put("strip", stripId)
            .put("analysis", analysisOn).put("annotations", annotationsOn)
            .put("device_model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT).put("build_time", Build.TIME)
            .put("refresh_hz", refreshHz())
        val draw = JSONArray()
        for (i in 0 until view.drawCount) draw.put(view.drawNs[i])
        report.put("draw_ns", draw).put("draw_overflow", view.drawOverflow)
        val frames = JSONArray()
        for (i in 0 until frameCount) frames.put(frameNs[i])
        report.put("frame_interval_ns", frames)
        val infer = JSONArray()
        synchronized(inferLock) { for (v in inferNs) infer.put(v) }
        report.put("infer_ns", infer).put("codec_opens", codecOpens)
        val windows = JSONArray()
        for (span in st.coverage) {
            if (span.window == null) continue
            windows.put(JSONObject().put("index", span.window).put("state", span.state.name)
                .put("reason", span.reason ?: JSONObject.NULL))
        }
        report.put("windows", windows).put("regions", st.regions.size)
            .put("touched", touched).put("status", status).put("detail", detail)
        writeText(File(dir, "annot-$runId.json"), report.toString()) // json LAST.
    }
    @Suppress("DEPRECATION")
    private fun refreshHz(): Double = windowManager.defaultDisplay.refreshRate.toDouble()
    companion object {
        private const val TAG = "SweepEcgAnnot"
        private const val REPORT_FORMAT = "sweepwave-ecg-annotation-1"
        private const val EXTRA_RUN = "run"; private const val EXTRA_STRIP = "strip"
        private const val EXTRA_ANALYSIS = "analysis"; private const val EXTRA_ANNOTATIONS = "annotations"
        private const val EXTRA_SHOT_AT_MS = "shotAtMs"; private const val EXTRA_SHOT_SECONDS = "shotSeconds"
        private const val SEEK_STEP_NS = 10_000_000L
        private val RUN_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,40}")
        /** One annotation run at a time, for the whole process. */
        private val RUNNING = AtomicBoolean(false)
    }
}