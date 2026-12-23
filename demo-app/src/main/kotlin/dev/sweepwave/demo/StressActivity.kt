package dev.sweepwave.demo

import android.os.Build
import android.os.Bundle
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
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.time.*
import kotlinx.coroutines.delay
import java.util.Locale

private val mint = Color(0xFF68E1B4)
private val muted = Color(0xFFB5C7D6)
private val amber = Color(0xFFFFCE7A)

private class Trial(val heavy: Boolean, val seconds: Int, val smooth: Boolean) {
    private fun channel(name:String, kind:SignalKind, hz:Long) = RegularChannel(
        name, kind, if(kind == SignalKind.ECG) "mV" else "a.u.",
        RegularTimeline(SampleRate(hz),0,hz*seconds+1))
    val plan = ReplayPlan(if(heavy) (1..12).map { channel("S$it",SignalKind.ECG,1000) }
        else listOf(channel("ECG",SignalKind.ECG,360),channel("Pleth",SignalKind.PLETH,125),
            channel("Resp",SignalKind.IMPEDANCE_RESP,50)), heavy)
    val style = if(smooth) TraceStyle.PAIRED_AA else TraceStyle.LOSSLESS_HAIRLINE
    val session = ReplaySession(plan,MonotonicClock { SystemClock.elapsedRealtimeNanos() },17)
    val started = SystemClock.elapsedRealtime()
    val title = (if(heavy) "12 ECG × 1,000 Hz" else "ECG 360 • Pleth 125 • Resp 50 Hz") +
        " / $seconds s / " + if(smooth) "Smooth" else "Hairline"
    // Count unique 100 ms replay positions, including the sample at time zero.
    private val ages = LongArray(seconds*10+1) { -1L }
    @Synchronized fun posted(time:Long,age:Long) {
        if(time !in 0..plan.recordEndNs || time % 100_000_000L != 0L) return
        val index=(time/100_000_000L).toInt()
        if(ages[index]<0) ages[index]=age
    }
    @Synchronized fun count() = ages.count { it>=0 }
    @Synchronized fun finalPosted() = ages.last()>=0
    @Synchronized fun report(reason:String):String {
        val st=session.status()
        val complete=st.state==EngineState.ENDED && st.watermarkNs==plan.recordEndNs &&
            st.frontierNs==plan.endCutoffNs && st.error==null
        val counts=st.channels.map { it.counts }
        val expected=plan.channels.sumOf { it.timeline.sampleCount }
        val validTotal=counts.sumOf { it.valid }
        val intact=complete && st.channels.all { ch ->
            val n=plan.channels.first { it.id==ch.id }.timeline.sampleCount
            ch.counts.run { valid==n && attempted==n && accounted==n && pending==0 }
        }
        val posted=ages.filter { it>=0 }.sorted()
        val p95=if(posted.isEmpty()) "Unavailable" else "%.1f ms".format(Locale.US,
            posted[(posted.size*95-1)/100]/1e6)
        return buildString {
            appendLine(reason + "  •  " + Build.MODEL + " / Android " + Build.VERSION.RELEASE)
            appendLine(title)
            appendLine()
            appendLine(if(intact) "All input samples accounted for" else "Sample check incomplete or failed")
            appendLine("$validTotal of $expected valid samples")
            appendLine("Missing ${counts.sumOf { it.missing }}   Late ${counts.sumOf { it.late }}   Overflow ${counts.sumOf { it.overflow }}")
            appendLine()
            appendLine(if(!complete) "Display test incomplete" else if(posted.size==ages.size)
                "All display updates posted" else "${ages.size-posted.size} display updates missed")
            appendLine("${posted.size} of ${ages.size} scheduled updates posted")
            appendLine("P95 publication-to-post delay   $p95")
            appendLine("Target   10 updates per second")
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
        val text=t.report(reason)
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
                var heavy by remember { mutableStateOf(false) }
                var smooth by remember { mutableStateOf(false) }
                var seconds by remember { mutableIntStateOf(15) }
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
                            t.session.submit(Control.START)
                            var endedAt=0L
                            while(running===t) {
                                elapsed=SystemClock.elapsedRealtime()-t.started
                                when(t.session.status().state) {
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
                                AndroidView(factory={ WaveformSurface(it,t.session,t.style,false,t::posted) },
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
                                Text("A posted update is a frame sent to Android. This does not measure when the screen displayed it.",color=muted)
                                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                    Button(onClick={result=null}) { Text("New test") }
                                    OutlinedButton(onClick={clipboard.setText(AnnotatedString(report))}) { Text("Copy results") }
                                }
                            } else {
                                Text("Measure how this device handles a six-second waveform sweep. No sensors needed.",color=muted)
                                Text("Workload",color=mint)
                                Choice(listOf("3 channels","12 channels"),if(heavy) 1 else 0){heavy=it==1}
                                Text(if(heavy) "12 synthetic ECG streams at 1,000 Hz each. Use portrait for more room." else "ECG 360 Hz, pleth 125 Hz and respiration 50 Hz.",color=muted)
                                Text("Stroke",color=mint)
                                Choice(listOf("Hairline","Smooth"),if(smooth) 1 else 0){smooth=it==1}
                                Text("Duration",color=mint)
                                Choice(listOf("15 s","30 s","60 s"),listOf(15,30,60).indexOf(seconds)){seconds=listOf(15,30,60)[it]}
                                Text("Keep the app open and hold the device in one orientation. Leaving the screen interrupts the test.",color=muted)
                                Button(onClick={
                                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                    running=Trial(heavy,seconds,smooth)
                                },modifier=Modifier.fillMaxWidth()) { Text("Start test") }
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