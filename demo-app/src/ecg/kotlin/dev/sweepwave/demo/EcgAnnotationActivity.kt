package dev.sweepwave.demo

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import dev.sweepwave.ecg.AnnotationState
import dev.sweepwave.ecg.BeatRef
import dev.sweepwave.ecg.Coverage
import dev.sweepwave.ecg.DISCLAIMER
import dev.sweepwave.ecg.DemoStrip
import dev.sweepwave.ecg.DemoStrips
import dev.sweepwave.ecg.EcgCodec
import dev.sweepwave.ecg.EcgInference
import dev.sweepwave.ecg.EcgModel
import dev.sweepwave.ecg.EcgOpen
import dev.sweepwave.ecg.Interval
import dev.sweepwave.ecg.IntervalValue
import dev.sweepwave.ecg.Wave
import dev.sweepwave.ecg.WaveRegion
import dev.sweepwave.ecg.WindowOutcome
import dev.sweepwave.ecg.bandText
import dev.sweepwave.ecg.beatOf
import dev.sweepwave.ecg.beatText
import dev.sweepwave.ecg.centreMarks
import dev.sweepwave.ecg.dueWindows
import dev.sweepwave.ecg.emptyTapText
import dev.sweepwave.ecg.intervalLines
import dev.sweepwave.ecg.intervalsCsv
import dev.sweepwave.ecg.isSettled
import dev.sweepwave.ecg.latestRateStaleNs
import dev.sweepwave.ecg.measureBeat
import dev.sweepwave.ecg.noBeatText
import dev.sweepwave.ecg.rateInfoText
import dev.sweepwave.ecg.ratesCsv
import dev.sweepwave.ecg.regionText
import dev.sweepwave.ecg.regionsCsv
import dev.sweepwave.ecg.shown
import dev.sweepwave.ecg.spreadCsv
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
    private lateinit var rateInfo: TextView
    private lateinit var view: EcgAnnotationView
    private lateinit var seek: SeekBar
    private lateinit var showSwitch: Switch
    private lateinit var restartButton: Button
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
    @Volatile private var selectExtra = false
    @Volatile private var interactExtra = false
    private var selections = 0
    @Volatile private var scripting = false // True during the scripted touch check.
    private var scriptedTouches = 0
    // UI thread only.
    private var selected: BeatRef? = null
    private var selectedRegion: WaveRegion? = null
    private var statusLine = "" // UI thread only; the last line of info, always reserved so the view height never changes.
    // UI thread only; set by publish(), read by frame(): the one stale-rate comparison per frame.
    private var rateStaleAtNs = -1L
    private var rateStaleDone = true
    private val finished = AtomicBoolean(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Read before the controls are built, so that the switches show the state of this run.
        analysisOn = intent.getBooleanExtra(EXTRA_ANALYSIS, false)
        annotationsOn = intent.getBooleanExtra(EXTRA_ANNOTATIONS, false)
        selectExtra = intent.getBooleanExtra(EXTRA_SELECT, false)
        interactExtra = intent.getBooleanExtra(EXTRA_INTERACT, false)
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
    private fun touch() { if (scripting) scriptedTouches++ else touched = true }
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
        // Region (3) + beat (4) lines and the rate info (3 lines) share one reserved height, so neither a tap nor the rate changes the height of the view.
        regionInfo = TextView(this); regionInfo.setLines(7)
        rateInfo = TextView(this); rateInfo.setLines(7)
        val regionRow = FrameLayout(this)
        regionRow.addView(regionInfo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        regionRow.addView(rateInfo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        root.addView(regionRow)
        view = EcgAnnotationView(this)
        root.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        showSwitch = Switch(this)
        showSwitch.text = "Show annotations"
        showSwitch.isChecked = annotationsOn
        showSwitch.setOnCheckedChangeListener { _, checked -> // Display only, no inference.
            touch(); annotationsOn = checked; clearSelection()
            publish()
            view.invalidate(); showState()
        }
        root.addView(showSwitch)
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
        restartButton = button("Restart") { restartRun() }
        modeRow.addView(restartButton)
        root.addView(modeRow)
        root.addView(zoomRow)
        seek = SeekBar(this)
        seek.visibility = View.INVISIBLE // INVISIBLE, not GONE, so its space is always reserved.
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
        view.onRegionTap = { region, timeNs -> select(region, timeNs) }
        showState()
    }
    /** The one path for the region text: rateInfo is VISIBLE only when
     * regionInfo has no text, otherwise INVISIBLE. */
    private fun setRegionText(text: String) {
        regionInfo.text = text
        rateInfo.visibility = if (text.isEmpty()) View.VISIBLE else View.INVISIBLE
    }
    /** The single screen update from the current state and playhead: shown,
     * band texts, centre marks and rateInfo. Annotations off: everything
     * empty. Also (re)arms the one stale-rate comparison of the frames. */
    private fun publish() {
        val st = state
        if (!annotationsOn || st == null) {
            view.shown = st?.shown(false) ?: view.shown
            view.bandTexts = emptyMap()
            view.centreMarks = emptyList()
            rateInfo.text = ""
            rateStaleAtNs = -1L
            rateStaleDone = true
        } else {
            view.shown = st.shown(true)
            view.bandTexts = st.coverage.filter { it.window != null }.associate { it.window!! to bandText(it, st) }
            view.centreMarks = st.centreMarks()
            rateInfo.text = rateInfoText(st, playhead)
            rateStaleAtNs = st.latestRateStaleNs() ?: -1L
            rateStaleDone = false
        }
        setRegionText(regionInfo.text.toString())
    }
    /** The single tap path, UI thread only: off, nothing, region without beat, or a selected beat. */
    private fun select(region: WaveRegion?, timeNs: Long?) {
        val s = strip ?: return
        val st = state ?: return
        if (!annotationsOn) { clearSelection(); setRegionText("annotations off"); return }
        if (region == null) { clearSelection(); setRegionText(emptyTapText(st, timeNs)); return }
        val beat = st.beatOf(region)
        if (beat == null) { clearSelection(); setRegionText(regionText(region) + "\n" + noBeatText(region)); return }
        selected = beat; selectedRegion = region
        setRegionText(regionText(region) + "\n" + beatText(st, beat, s.reference))
        view.selectedLines = intervalLines(st, beat)
        view.invalidate()
    }
    private fun clearSelection() {
        selected = null; selectedRegion = null
        view.selectedLines = emptyList()
        setRegionText("")
        view.invalidate()
    }
    /** After a window result changed the state: show the selected region again from the new state. */
    private fun reselect() {
        val region = selectedRegion ?: return
        val next = state?.regions?.firstOrNull {
            it.wave == region.wave && it.window == region.window && it.onsetNs == region.onsetNs
        }
        if (next == null) { clearSelection(); return }
        select(next, null)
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
        // With annotations on, the rate check result stays on this line, so that it does not
        // disappear while a beat is selected; same line, no new line, the view height never changes.
        b.append(if (annotationsOn) "annotations on; QRS rate accuracy check FAILED (limit B3)" else "annotations off")
        b.append('\n').append(statusLine) // Always, even when empty, so the view height never changes.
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
            for (name in arrayOf(".json", "-regions.csv", "-intervals.csv", "-rates.csv", "-spread.csv", "-sweep.png", "-scroll.png", "-tap.png", "-off.png")) File(reportDir!!, "annot-$runId$name").delete()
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
        publish()
        view.runActive = true
        view.mode = ViewMode.SWEEP
        view.durationNs = 10_000_000_000L
        view.measuring = firstRun
        seek.visibility = View.INVISIBLE
        showState()
        choreographer.postFrameCallback(frameCallback)
    }
    private fun restartRun() {
        val st = state ?: return
        if (reporting) return
        clearSelection() // A region of the last run must not stay on screen.
        choreographer.removeFrameCallback(frameCallback) // A running strip must not get a second callback.
        if (analysisNext != analysisOn) { // Applied here, and only then may the codec be opened.
            analysisOn = analysisNext
            if (analysisOn && codec == null) executor.execute { openCodec() }
        }
        state = st.restart(st.run + 1)
        firstRun = false
        statusLine = "" // The status of the last run goes away with the restart.
        submitted = 0; playhead = 0L
        startNs = System.nanoTime(); lastFrameNs = 0L
        finished.set(false)
        view.runActive = true
        view.measuring = false
        publish()
        seek.visibility = View.INVISIBLE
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
                var changed = false
                for (k in due) {
                    if (codec == null) {
                        // Unavailable: every due window is settled as Failed and the trace still runs.
                        cur = cur.settle(cur.run, k, WindowOutcome.Failed(unavailable ?: "CODEC_UNAVAILABLE"), ph)
                        changed = true
                    } else {
                        val from = st.windowStartNs(k)
                        executor.execute { runWindow(st.run, k, from) }
                    }
                }
                state = cur
                publish()
                submitted = due.last + 1
                if (changed) reselect() // A beat is measured again after the Failed settlement.
            }
        }
        val now = state ?: return
        if (rateStaleAtNs >= 0 && !rateStaleDone && ph > rateStaleAtNs) {
            rateInfo.text = rateInfoText(now, ph) // The one rate calculation in a frame, once per publish.
            rateStaleDone = true
        }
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
            publish()
            view.invalidate()
            if (selectExtra && annotationsOn && run == 1L) {
                val qrs = state!!.regions.filter { it.wave == Wave.QRS && it.window == index }
                val mid = qrs.getOrNull(qrs.size / 2)
                if (mid == null) reselect()
                else { selections++; select(mid, null) }
            } else reselect()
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
            statusLine = status
            showState()
            return
        }
        firstRun = false
        reporting = true
        executor.execute { finishWork(st, status, detail) }
    }
    private fun finishWork(st: AnnotationState, status: String, detail: String) {
        var finalStatus = status
        var finalDetail = detail
        var interaction: JSONArray? = null
        try {
            val s = strip ?: throw IllegalStateException("no strip")
            val dir = reportDir ?: throw IllegalStateException("no report folder")
            writeText(File(dir, "annot-$runId-regions.csv"), regionsCsv(s.id, st.regions))
            writeText(File(dir, "annot-$runId-intervals.csv"), intervalsCsv(s.id, st, s.reference))
            writeText(File(dir, "annot-$runId-rates.csv"), ratesCsv(s.id, st))
            writeText(File(dir, "annot-$runId-spread.csv"), spreadCsv(s.id, st))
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
            if (visible && status == "OK" && interactExtra && analysisOn && annotationsOn) {
                interaction = interactionCheck(st)
            }
        } catch (e: Throwable) {
            finalStatus = "ERROR"
            finalDetail = e.javaClass.name + ": " + (e.message ?: "no message")
        }
        try {
            writeReport(st, finalStatus, finalDetail, interaction)
        } catch (e: Throwable) {
            finalDetail = "report failed: " + e.javaClass.name + ": " + (e.message ?: "no message")
        }
        runOnUiThread { reporting = false; statusLine = finalStatus + " " + finalDetail; showState() }
        Log.i(TAG, "finished run=$runId status=$finalStatus")
    }
    /** Runs block on the UI thread and waits at most 2 s; executor thread only. An
     * exception in block is caught on the UI thread, the wait always ends, and the
     * exception is thrown again on the calling thread. */
    private fun <T> onUi(block: () -> T): T {
        val latch = CountDownLatch(1)
        var value: Any? = null
        var error: Throwable? = null
        runOnUiThread {
            try { value = block() } catch (e: Throwable) { error = e } finally { latch.countDown() }
        }
        check(latch.await(2L, TimeUnit.SECONDS)) { "onUi: the UI thread did not answer within 2 s" }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
    /** One scripted tap: DOWN and UP at (x, y) relative to [target], through decorView, like a real touch. */
    private fun tap(target: View, x: Float, y: Float) {
        onUi {
            val loc = IntArray(2)
            target.getLocationInWindow(loc)
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, loc[0] + x, loc[1] + y, 0)
            val up = MotionEvent.obtain(t, t, MotionEvent.ACTION_UP, loc[0] + x, loc[1] + y, 0)
            try {
                window.decorView.dispatchTouchEvent(down)
                window.decorView.dispatchTouchEvent(up)
            } finally {
                down.recycle(); up.recycle()
            }
        }
        waitFrames()
    }
    /** The scripted touch check, executor thread; scripted touches do not count as touched. */
    private fun interactionCheck(st: AnnotationState): JSONArray {
        val s = strip ?: throw IllegalStateException("no strip")
        val dir = reportDir ?: throw IllegalStateException("no report folder")
        val out = JSONArray()
        val baseHeight = onUi { view.height }
        val viewWidth = onUi { view.width }
        val mvBase = onUi { view.strip?.let { it.minMv to it.maxMv } }
        scripting = true
        try {
            // One beat whose four intervals are all Measured, with a P before and a T after it in its window.
            var pRegion: WaveRegion? = null; var qrsRegion: WaveRegion? = null; var tRegion: WaveRegion? = null
            for (r in st.regions.filter { it.wave == Wave.QRS }) {
                val b = st.beatOf(r) ?: continue
                if (Interval.entries.any { st.measureBeat(b, it) !is IntervalValue.Measured }) continue
                val mine = st.regions.filter { it.window == b.window }
                val p = mine.filter { it.wave == Wave.P && it.offsetNs <= r.onsetNs }.maxByOrNull { it.onsetNs }
                val t = mine.filter { it.wave == Wave.T && it.onsetNs >= r.offsetNs }.minByOrNull { it.onsetNs }
                if (p != null && t != null) { pRegion = p; qrsRegion = r; tRegion = t; break }
            }
            val qrsMid = qrsRegion?.let { (it.onsetNs + it.offsetNs) / 2 }
            val qrsLines = qrsRegion?.let { st.beatOf(it) }?.let { intervalLines(st, it).size } ?: 0
            // Longest stretch without a region inside an ANALYSED span, its centre at least
            // 12 * density px + 2 px from regions on both sides. Walked over the regions in
            // onset order, so the inside of a long region never counts as a stretch.
            val thrNs = ((12f * resources.displayMetrics.density + 2f) * 5_000_000_000L / viewWidth).toLong()
            var emptyMid = -1L; var gapLen = -1L
            for (span in st.coverage.filter { it.state == Coverage.ANALYSED }) {
                var cursor = span.fromNs
                for (r in st.regions.filter { it.window == span.window }.sortedBy { it.onsetNs }) {
                    val gap = r.onsetNs - cursor
                    if (gap >= 2 * thrNs && gap > gapLen) { emptyMid = (cursor + r.onsetNs) / 2; gapLen = gap }
                    cursor = maxOf(cursor, r.offsetNs)
                }
                val last = span.toNs - cursor
                if (last >= 2 * thrNs && last > gapLen) { emptyMid = (cursor + span.toNs) / 2; gapLen = last }
            }
            val rejectedMid = st.coverage.firstOrNull { it.state == Coverage.REJECTED }?.let { (it.fromNs + it.toNs) / 2 }

            fun tapAt(midNs: Long) { // SCROLL, 5 s, the wanted place in the middle.
                onUi {
                    view.mode = ViewMode.SCROLL
                    view.durationNs = 5_000_000_000L
                    view.positionNs = (midNs - 2_500_000_000L).coerceAtLeast(0L)
                    view.invalidate()
                }
                waitFrames()
                val x = onUi { ((midNs - view.positionNs) * view.width / 5_000_000_000.0).toFloat() }
                val y = onUi { view.height / 2f }
                tap(view, x, y)
            }
            fun record(e: JSONObject, expected: String, expectedLines: Int,
                       okMore: (Boolean) -> Boolean = { true },
                       rateOk: (JSONObject) -> Boolean = { true }) {
                val text = onUi { regionInfo.text.toString() }
                val lines = onUi { view.selectedLines.size }
                val h = onUi { view.height }
                val annot = onUi { annotationsOn }
                val mv = onUi { view.strip?.let { it.minMv to it.maxMv } }
                val rateText = onUi { rateInfo.text.toString() }
                val rateVisible = onUi { rateInfo.visibility == View.VISIBLE }
                e.put("expected", expected).put("text", text).put("lines", lines)
                    .put("view_height", h).put("annotations_on", annot)
                    .put("rate_text", rateText).put("rate_visible", rateVisible)
                    .put("min_mv", mv?.first ?: JSONObject.NULL).put("max_mv", mv?.second ?: JSONObject.NULL)
                e.put("ok", text == expected && lines == expectedLines && h == baseHeight
                    && mv == mvBase && okMore(annot) && rateOk(e))
            }
            fun step(name: String, body: (JSONObject) -> Unit) {
                val e = JSONObject().put("step", name)
                try {
                    body(e)
                } catch (err: Throwable) {
                    e.put("error", err.javaClass.name + ": " + (err.message ?: "no message")).put("ok", false)
                }
                out.put(e)
            }
            step("P") { e ->
                if (pRegion == null) { e.put("skipped", "no place found"); return@step }
                val b = st.beatOf(pRegion) ?: throw IllegalStateException("no beat for the region")
                tapAt((pRegion.onsetNs + pRegion.offsetNs) / 2)
                record(e, regionText(pRegion) + "\n" + beatText(st, b, s.reference), intervalLines(st, b).size,
                    rateOk = { !it.optBoolean("rate_visible") })
            }
            step("QRS") { e ->
                if (qrsRegion == null) { e.put("skipped", "no place found"); return@step }
                val b = st.beatOf(qrsRegion) ?: throw IllegalStateException("no beat for the region")
                tapAt((qrsRegion.onsetNs + qrsRegion.offsetNs) / 2)
                copyWindowPng(File(dir, "annot-$runId-tap.png"))
                record(e, regionText(qrsRegion) + "\n" + beatText(st, b, s.reference), intervalLines(st, b).size,
                    rateOk = { !it.optBoolean("rate_visible") })
            }
            step("T") { e ->
                if (tRegion == null) { e.put("skipped", "no place found"); return@step }
                val b = st.beatOf(tRegion) ?: throw IllegalStateException("no beat for the region")
                tapAt((tRegion.onsetNs + tRegion.offsetNs) / 2)
                record(e, regionText(tRegion) + "\n" + beatText(st, b, s.reference), intervalLines(st, b).size,
                    rateOk = { !it.optBoolean("rate_visible") })
            }
            step("empty") { e ->
                if (emptyMid < 0) { e.put("skipped", "no place found"); return@step }
                tapAt(emptyMid)
                record(e, emptyTapText(st, emptyMid), 0)
            }
            step("rejected") { e ->
                if (rejectedMid == null) { e.put("skipped", "no rejected span"); return@step }
                tapAt(rejectedMid)
                record(e, emptyTapText(st, rejectedMid), 0)
            }
            step("sweep") { e ->
                e.put("mode", "SWEEP")
                try {
                    onUi {
                        view.mode = ViewMode.SWEEP
                        view.durationNs = 5_000_000_000L
                        view.invalidate()
                    }
                    waitFrames()
                    val watermark = onUi { minOf(view.playheadNs, s.endNs) } // The sweep watermark of the view.
                    val density = resources.displayMetrics.density
                    fun xOf(midNs: Long) = midNs % 5_000_000_000L * viewWidth / 5_000_000_000.0 // The sweep place of a time.
                    // The last QRS region with a beat, before the watermark and clear of the
                    // erase band, whose centre x is at least 24 * density px from both edges.
                    val region = st.regions.lastOrNull { r ->
                        r.wave == Wave.QRS && st.beatOf(r) != null &&
                            r.onsetNs > watermark - 4_500_000_000L && r.offsetNs < watermark - 300_000_000L &&
                            xOf((r.onsetNs + r.offsetNs) / 2) >= 24 * density &&
                            viewWidth - xOf((r.onsetNs + r.offsetNs) / 2) >= 24 * density
                    }
                    if (region == null) { e.put("skipped", "no place found"); return@step }
                    val b = st.beatOf(region) ?: throw IllegalStateException("no beat for the region")
                    val mid = (region.onsetNs + region.offsetNs) / 2
                    tap(view, xOf(mid).toFloat(), onUi { view.height / 2f })
                    copyWindowPng(File(dir, "annot-$runId-sweeptap.png"))
                    record(e, regionText(region) + "\n" + beatText(st, b, s.reference), intervalLines(st, b).size,
                        rateOk = { !it.optBoolean("rate_visible") })
                } finally {
                    onUi { view.mode = ViewMode.SCROLL; view.invalidate() } // Also after an error.
                }
            }
            step("off") { e ->
                if (qrsMid == null) { e.put("skipped", "no place found"); return@step }
                tapAt(qrsMid) // The QRS again.
                val linesBefore = onUi { view.selectedLines.size }
                val textBefore = onUi { regionInfo.text.toString() }
                e.put("lines_before", linesBefore).put("text_before", textBefore)
                val sw = onUi { showSwitch.width to showSwitch.height }
                tap(showSwitch, sw.first / 2f, sw.second / 2f)
                copyWindowPng(File(dir, "annot-$runId-off.png"))
                record(e, "", 0, { annot -> !annot && linesBefore == qrsLines && textBefore.isNotEmpty() },
                    rateOk = { it.optString("rate_text").isEmpty() })
            }
            step("on") { e ->
                if (qrsMid == null) { e.put("skipped", "no place found"); return@step }
                val sw = onUi { showSwitch.width to showSwitch.height }
                tap(showSwitch, sw.first / 2f, sw.second / 2f)
                record(e, "", 0, { annot -> annot })
            }
            step("restart") { e ->
                if (qrsMid == null) { e.put("skipped", "no place found"); return@step }
                onUi { reporting = false } // restartRun refuses while reporting is true.
                tapAt(qrsMid) // The QRS again.
                val linesBefore = onUi { view.selectedLines.size }
                val textBefore = onUi { regionInfo.text.toString() }
                e.put("lines_before", linesBefore).put("text_before", textBefore)
                val rb = onUi { restartButton.width to restartButton.height }
                tap(restartButton, rb.first / 2f, rb.second / 2f)
                record(e, "", 0, { _ ->
                    (onUi { state?.run } ?: -1L) > st.run && linesBefore == qrsLines && textBefore.isNotEmpty()
                }, rateOk = { it.optString("rate_text").contains("not analysed PENDING") })
            }
        } finally {
            scripting = false
        }
        return out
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
    private fun writeReport(st: AnnotationState, status: String, detail: String, interaction: JSONArray?) {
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
            .put("select", selectExtra).put("selections", selections)
            .put("touched", touched).put("scripted_touches", scriptedTouches)
            .put("interaction", interaction ?: JSONObject.NULL)
            .put("rate_text", onUi { rateInfo.text.toString() })
            .put("view_height", onUi { view.height })
            .put("status", status).put("detail", detail)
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
        private const val EXTRA_SELECT = "select"; private const val EXTRA_INTERACT = "interact"
        private const val SEEK_STEP_NS = 10_000_000L
        private val RUN_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,40}")
        /** One annotation run at a time, for the whole process. */
        private val RUNNING = AtomicBoolean(false)
    }
}