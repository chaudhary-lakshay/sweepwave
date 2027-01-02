package dev.sweepwave.demo

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.android.WaveformSurface
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.signal.FilterProfile
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.signal.isValidFrequency
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.source.expectedCounts
import dev.sweepwave.poc.time.*
import kotlinx.coroutines.delay
import java.util.Locale

private val mint = Color(0xFF68E1B4)
private val muted = Color(0xFFB5C7D6)
private val amber = Color(0xFFFFCE7A)

// Mixed-rate workload: M1..M12, kinds ECG, PLETH, RESP in turn.
private val MIXED_RATES = longArrayOf(50, 100, 125, 200, 250, 300, 360, 400, 500, 500, 750, 1000)
private val MIXED_KINDS = listOf(SignalKind.ECG, SignalKind.PLETH, SignalKind.IMPEDANCE_RESP)

// Stroke choice words: Hairline, Smooth (reduced), Smooth with every sample.
private val STROKES = listOf("Hairline", "Smooth", "Smooth, every sample")

private fun ms(v: Long) = "%.1f ms".format(Locale.US, v / 1e6)

/** p50/p95/max as "p50 A   p95 B   max C ms", same index rule as the old delay p95. */
private fun timing(values: LongArray): String {
    if (values.isEmpty()) return "Unavailable"
    val sorted = values.sortedArray()
    fun num(v: Long) = "%.1f".format(Locale.US, v / 1e6)
    fun at(pct: Int) = num(sorted[(maxOf(1, sorted.size * pct) - 1) / 100])
    return "p50 " + at(50) + "   p95 " + at(95) + "   max " + num(sorted[sorted.size - 1]) + " ms"
}

/** Updates per second: (count-1) frames over their time span, one decimal. */
private fun ratePerSecond(endNs: LongArray, count: Int): String {
    if(count<2) return "Unavailable"
    val span=endNs[count-1]-endNs[0]
    if(span<=0) return "Unavailable"
    return "%.1f".format(Locale.US,(count - 1) * 1e9 / span)
}

/** Total RenderThread CPU time in ms; null on any problem or when the task is gone. */
private fun renderCpuMs(): Long? = try {
    var ticks=0L
    var found=false
    val tasks=java.io.File("/proc/self/task").listFiles()
    if(tasks!=null) for(task in tasks) {
        if(java.io.File(task,"comm").readText().trim()!="RenderThread") continue
        // After the last ')': index 0 is the state letter, 11 and 12 are utime and stime.
        val fields=java.io.File(task,"stat").readText().substringAfterLast(')').trim().split(" ")
        ticks+=fields[11].toLong()+fields[12].toLong()
        found=true
    }
    if(!found) null
    else ticks*1000/android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
} catch(e: Exception) { null }

private class Trial(
    val workload: Int, val seconds: Int, val stroke: Int,
    val filterOn: Boolean, val signal: Int, val scroll: Boolean, val pssBeforeKb: Long
) {
    val allStates=signal==1
    private fun channel(name:String, kind:SignalKind, hz:Long) = RegularChannel(
        name, kind, if(kind == SignalKind.ECG) "mV" else "a.u.",
        RegularTimeline(SampleRate(hz),0,hz*seconds+1))
    val plan = ReplayPlan(when(workload) {
        1 -> (1..12).map { channel("S$it",SignalKind.ECG,1000) }
        2 -> MIXED_RATES.mapIndexed { i, hz -> channel("M${i + 1}", MIXED_KINDS[i % 3], hz) }
        else -> listOf(channel("ECG",SignalKind.ECG,360),channel("Pleth",SignalKind.PLETH,125),
            channel("Resp",SignalKind.IMPEDANCE_RESP,50))
    }, workload >= 1)
    val faults = if(allStates) ReplayScenario.MIXED.faults(plan) else emptyList()
    // Per kind: the profile's high-pass, 50 Hz notch for ECG and PLETH, low-pass,
    // dropping any stage whose frequency is not valid at this channel's rate.
    val filters: Map<String, List<FilterStage>> = plan.channels.associate { ch ->
        val profile = when(ch.kind) {
            SignalKind.ECG -> FilterProfile.ECG
            SignalKind.PLETH -> FilterProfile.PLETH
            SignalKind.IMPEDANCE_RESP -> FilterProfile.RESP
        }
        ch.id to buildList {
            if(isValidFrequency(ch.timeline.rate,profile.highPassHz))
                add(FilterStage(Response.HIGH_PASS,profile.highPassHz))
            if(ch.kind != SignalKind.IMPEDANCE_RESP && isValidFrequency(ch.timeline.rate,50.0))
                add(FilterStage(Response.NOTCH,50.0))
            if(isValidFrequency(ch.timeline.rate,profile.lowPassHz))
                add(FilterStage(Response.LOW_PASS,profile.lowPassHz))
        }
    }
    val style = when(stroke) {
        1 -> TraceStyle.REDUCED_AA
        2 -> TraceStyle.PAIRED_AA
        else -> TraceStyle.LOSSLESS_HAIRLINE
    }
    val session = ReplaySession(plan,MonotonicClock { SystemClock.elapsedRealtimeNanos() },17,faults,
        artifacts=if(signal==2) ReplayScenario.INTERFERENCE.artifacts else null)
    val started = SystemClock.elapsedRealtime()
    val title = ((when(workload) {
        1 -> "12 ECG × 1,000 Hz"
        2 -> "12 channels, 50 to 1,000 Hz"
        else -> "ECG 360 • Pleth 125 • Resp 50 Hz"
    }) + " / $seconds s / " + STROKES[stroke] + (if(scroll) " / scroll" else "")) +
        (if(filterOn) " / filter on" else "") + (if(allStates) " / all states" else "") +
        (if(signal==2) " / drift + mains" else "")
    // Count unique 100 ms replay positions, including the sample at time zero.
    private val ages = LongArray(seconds*10+1) { -1L }
    // Frame work from onFrameWork: end and work time of each posted frame; extra frames counted only.
    private val frameCap = seconds*12+50
    private val frameEndNs = LongArray(frameCap)
    private val frameWorkNs = LongArray(frameCap)
    private var frameCount = 0
    // RenderThread CPU when the first counted frame is stored, for the per-update line.
    private var renderStartMs: Long? = null
    @Volatile var maxLagNs = 0L
    @Synchronized fun posted(time:Long,age:Long) {
        if(time !in 0..plan.recordEndNs || time % 100_000_000L != 0L) return
        val index=(time/100_000_000L).toInt()
        if(ages[index]<0) ages[index]=age
    }
    @Synchronized fun frameWork(endNs:Long,workNs:Long) {
        // Ignore frames before the first visible sample: the 500 ms start delay
        // before it would otherwise give a wrong long gap.
        if(count()==0) return
        if(frameCount==0) renderStartMs=renderCpuMs()
        frameCount++
        if(frameCount<=frameCap) {
            frameEndNs[frameCount-1]=endNs
            frameWorkNs[frameCount-1]=workNs
        }
    }
    @Synchronized fun count() = ages.count { it>=0 }
    @Synchronized fun finalPosted() = ages.last()>=0
    @Synchronized fun report(reason:String,pssAfterKb:Long,renderEndMs:Long?):String {
        val st=session.status()
        val complete=st.state==EngineState.ENDED && st.watermarkNs==plan.recordEndNs &&
            st.frontierNs==plan.endCutoffNs && st.error==null
        val counts=st.channels.map { it.counts }
        val expected=plan.channels.sumOf { it.timeline.sampleCount }
        val validTotal=counts.sumOf { it.valid }
        // Intact: complete and every channel matches expectedCounts(channel, faults), with a clean tally.
        val intact=complete && plan.channels.all { ch ->
            val e=expectedCounts(ch,faults)
            val c=st.channels.first { it.id==ch.id }.counts
            c.run { valid==e.valid && invalid==e.invalid && missing==e.missing &&
                accounted==attempted && pending==0 && overflow==0L }
        }
        val plannedInvalid=plan.channels.sumOf { expectedCounts(it,faults).invalid }
        val plannedMissing=plan.channels.sumOf { expectedCounts(it,faults).missing }
        val posted=ages.filter { it>=0 }.sorted()
        val p95=if(posted.isEmpty()) "Unavailable" else "%.1f ms".format(Locale.US,
            posted[(posted.size*95-1)/100]/1e6)
        val stored=frameCount.coerceAtMost(frameCap)
        val gaps=LongArray((stored-1).coerceAtLeast(0)) { frameEndNs[it+1]-frameEndNs[it] }
        val work=frameWorkNs.copyOf(stored)
        val ups=ratePerSecond(frameEndNs,stored)
        // Stored frames whose end is at or after the 6 s window filled.
        val full=(0 until stored).filter { frameEndNs[it]>=frameEndNs[0]+6_000_000_000L }
        val fullWindow=if(full.size<2) "Unavailable" else
            ratePerSecond(LongArray(full.size) { frameEndNs[full[it]] }, full.size) + " updates/s, drawing " +
            timing(LongArray(full.size) { frameWorkNs[full[it]] })
        val s=renderStartMs
        val e=renderEndMs
        val renderLine=if(s==null || e==null || frameCount<2) "Unavailable"
            else "%.1f ms".format(Locale.US,(e-s).toDouble()/(frameCount-1))
        return buildString {
            appendLine(reason + "  •  " + Build.MODEL + " / Android " + Build.VERSION.RELEASE)
            appendLine(title)
            appendLine()
            if(faults.isEmpty())
                appendLine(if(intact) "All input samples accounted for" else "Sample check incomplete or failed")
            else
                appendLine(if(intact) "Samples match the planned faults" else "Sample check incomplete or failed")
            appendLine("$validTotal of $expected valid samples")
            if(faults.isNotEmpty()) {
                appendLine("Planned faults: $plannedInvalid invalid, $plannedMissing missing")
                appendLine("Saturated ${counts.sumOf { it.saturated }}   Settling at source ${counts.sumOf { it.warmup }}")
            }
            appendLine("Missing ${counts.sumOf { it.missing }}   Late ${counts.sumOf { it.late }}   Overflow ${counts.sumOf { it.overflow }}")
            appendLine()
            appendLine(if(!complete) "Display test incomplete" else if(posted.size==ages.size)
                "All display updates posted" else "${ages.size-posted.size} display updates missed")
            appendLine("${posted.size} of ${ages.size} scheduled updates posted")
            appendLine("P95 publication-to-post delay   $p95")
            appendLine("Target   10 updates per second")
            appendLine()
            appendLine("Updates per second   $ups")
            appendLine("Time between updates   " + timing(gaps))
            appendLine("Drawing time per update   " + timing(work))
            appendLine("From 6 s on (window full)   " + fullWindow)
            appendLine("Render thread CPU per update   " + renderLine)
            appendLine("Largest replay lag   " + ms(maxLagNs))
            appendLine("Memory (PSS)   " + "before %.1f MB, after %.1f MB".format(Locale.US,
                pssBeforeKb/1024.0,pssAfterKb/1024.0))
            appendLine("Fixed delay before display   500 ms (watermark)")
            appendLine()
            append("Synthetic replay • SurfaceView • " + BuildConfig.BUILD_TYPE)
        }
    }
}

class StressActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("device-test", MODE_PRIVATE) }
    private var running by mutableStateOf<Trial?>(null)
    private var result by mutableStateOf<String?>(null)

    private fun end(reason:String) {
        val t=running ?: return
        // PSS before the session is shut down, as the task asks.
        val pssAfter=Debug.getPss()
        val text=t.report(reason,pssAfter,renderCpuMs())
        running=null
        t.session.requestShutdown()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        result=text
        prefs.edit().putString("last",text).apply()
    }

    override fun onStop() {
        end("Interrupted")
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        end("Interrupted")
        outState.putString("report", result)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        result=savedInstanceState?.getString("report")
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=mint,background=Color(0xFF101924))) {
                var workload by remember { mutableStateOf(0) }
                var stroke by remember { mutableStateOf(0) }
                var seconds by remember { mutableIntStateOf(15) }
                var filterOn by remember { mutableStateOf(false) }
                var signal by remember { mutableIntStateOf(0) }
                var scroll by remember { mutableStateOf(false) }
                val t=running
                val report=result
                BackHandler(t!=null || report!=null) {
                    if(t!=null) end("Stopped") else result=null
                }
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                    .safeDrawingPadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    if(t!=null) {
                        var elapsed by remember(t) { mutableLongStateOf(0) }
                        LaunchedEffect(t) {
                            // Filter choice applies before the START command.
                            if(t.filterOn) t.session.setDisplayFilters(t.filters)
                            t.session.submit(Control.START)
                            var endedAt=0L
                            while(running===t) {
                                elapsed=SystemClock.elapsedRealtime()-t.started
                                val status=t.session.status()
                                if(status.lagNs>t.maxLagNs) t.maxLagNs=status.lagNs
                                when(status.state) {
                                    EngineState.ENDED -> {
                                        if(endedAt==0L) endedAt=elapsed
                                        if(t.finalPosted()) end("Complete")
                                        else if(elapsed-endedAt>5000) end("Final update not posted")
                                    }
                                    EngineState.ERROR,EngineState.STOPPED,EngineState.PAUSED -> end("Replay interrupted")
                                    else -> if(elapsed>t.seconds*1000+8000) end("Timed out")
                                }
                                delay(250)
                            }
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("${(elapsed/1000).coerceAtMost(t.seconds.toLong())} / ${t.seconds} s   •   ${t.count()} updates",color=mint)
                            OutlinedButton(onClick={end("Stopped")}) { Text("Stop") }
                        }
                        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                            val density = androidx.compose.ui.platform.LocalDensity.current.density
                            val gap = (8*density).toInt().coerceAtLeast(4)
                            val rows = t.plan.channels.size
                            if (constraints.maxHeight < (rows+1)*gap + rows*17 || constraints.maxWidth < 2*gap+20) {
                                LaunchedEffect(t) { end("Plot too small. Try portrait or fewer channels.") }
                            } else {
                                AndroidView(factory={ WaveformSurface(it,t.session,t.style,false,t::posted,t::frameWork).apply {
                                    if(t.scroll) setMode(ViewMode.SCROLL)
                                } },
                                    modifier=Modifier.fillMaxSize())
                            }
                        }
                        Text("Synthetic test   •   "+t.title,color=muted,style=MaterialTheme.typography.bodySmall)
                    } else {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick={finish()}) { Text("Back to lab") }
                            Text(if(report==null) "Device stress test" else "Test results",
                                style=MaterialTheme.typography.headlineMedium,color=Color.White)
                            if(report!=null) {
                                val clipboard=LocalClipboardManager.current
                                Text(report,color=Color.White)
                                Text("A posted update is a frame sent to Android. This does not measure when the screen displayed it. " +
                                    "Updates per second is the rate of new waveform frames (the replay makes 10 per second). " +
                                    "It is not the refresh rate of the screen. " +
                                    "Drawing time covers locking, drawing and posting on the worker thread. " +
                                    "Android finishes the picture later on its render thread; the render thread CPU time shows that work and includes the app's own buttons and text.",color=muted)
                                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                    Button(onClick={result=null}) { Text("New test") }
                                    OutlinedButton(onClick={clipboard.setText(AnnotatedString(report))}) { Text("Copy results") }
                                }
                            } else {
                                Text("Measure how this device handles a six-second waveform sweep. No sensors needed.",color=muted)
                                Text("Workload",color=mint)
                                Choice(listOf("3 channels","12 channels","12 mixed rates"),workload){workload=it}
                                Text(when(workload) {
                                    1 -> "12 synthetic ECG streams at 1,000 Hz each. Use portrait for more room."
                                    2 -> "12 mixed-rate streams from 50 to 1,000 Hz."
                                    else -> "ECG 360 Hz, pleth 125 Hz and respiration 50 Hz."
                                },color=muted)
                                Text("Stroke",color=mint)
                                Choice(STROKES,stroke){stroke=it}
                                if(stroke==1)Text("Draws fewer line pieces. The line stays within a quarter of a pixel of every sample; the samples themselves are not changed.",color=muted)
                                if(stroke==2)Text("For comparison. With many dense channels this is slow, and on the test tablet Android left short pieces of a trace out of the picture although no sample was missing.",color=muted)
                                Text("View",color=mint)
                                Choice(listOf("Sweep","Scroll"),if(scroll) 1 else 0){scroll=it==1}
                                Text("Duration",color=mint)
                                // Benchmark only: the 15 min soak duration (900 s).
                                val durations=if(BuildConfig.BUILD_TYPE=="benchmark") listOf(15,30,60,900) else listOf(15,30,60)
                                val durationLabels=if(BuildConfig.BUILD_TYPE=="benchmark")
                                    listOf("15 s","30 s","60 s","15 min") else listOf("15 s","30 s","60 s")
                                Choice(durationLabels,durations.indexOf(seconds)){seconds=durations[it]}
                                Text("Display filter",color=mint)
                                Choice(listOf("Filter off","Filter on"),if(filterOn) 1 else 0){filterOn=it==1}
                                Text("Signal",color=mint)
                                Choice(listOf("No faults","All states","Drift + mains"),signal){signal=it}
                                Text("Keep the app open and hold the device in one orientation. Leaving the screen interrupts the test.",color=muted)
                                // 900 s with "All states": ReplayScenario.MIXED.faults passes
                                // EventOracle.MAX_FAULTS (4096) for every workload.
                                val needsNoFaults=seconds==900 && signal==1
                                Button(onClick={
                                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                    // PSS before the session is made.
                                    running=Trial(workload,seconds,stroke,filterOn,signal,scroll,Debug.getPss())
                                },enabled=!needsNoFaults,modifier=Modifier.fillMaxWidth()) { Text("Start test") }
                                if(needsNoFaults) Text("15 min needs a signal without faults.",color=muted)
                                if(prefs.contains("last")) TextButton(onClick={result=prefs.getString("last",null)}) { Text("Last result") }
                            }
                            Text("Synthetic data only. This test does not establish medical accuracy.",color=amber)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Choice(labels:List<String>, selected:Int, choose:(Int)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i,label ->
            FilterChip(selected=i==selected,onClick={choose(i)},label={Text(label)})
        }
    }
}