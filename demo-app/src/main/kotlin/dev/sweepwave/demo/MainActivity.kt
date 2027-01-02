package dev.sweepwave.demo

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sweepwave.android.SpanStyle
import dev.sweepwave.android.WaveformView
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.signal.DisplayFilter
import dev.sweepwave.poc.signal.FilterProfile
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.time.*
import java.util.Locale
import kotlinx.coroutines.delay

/** Only the replay survives configuration changes. Each view owns its own attachment. */
class ReplayViewModel : ViewModel() {
    var session by mutableStateOf<ReplaySession?>(null)
        private set
    var signal by mutableStateOf(ReplayScenario.NORMAL)
    var mask by mutableIntStateOf(0)

    fun getOrStart(create: () -> ReplaySession): ReplaySession =
        session?.takeUnless { it.isClosing } ?: create().also {
            session = it
            it.submit(Control.START)
        }

    /** Retire the old session and start a fresh one with the same owner rules. */
    fun replace(create: () -> ReplaySession): ReplaySession {
        session?.requestShutdown()
        val fresh = create().also { it.submit(Control.START) }
        session = fresh
        return fresh
    }

    override fun onCleared() {
        session?.requestShutdown()
    }
}

class MainActivity:ComponentActivity() {
    private lateinit var vm:ReplayViewModel
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        // Benchmark-only: fixed orientation for probe runs; the device setting is not touched.
        if(BuildConfig.BUILD_TYPE=="benchmark") when(intent.getStringExtra("orientation")) {
            "landscape"->requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait"->requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        val stress=BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("stress12",false)
        val plan=if(stress)ReplayPlan((1..12).map{channel("S"+it,SignalKind.ECG,"mV",1000)},true) else ReplayPlan(listOf(
            channel("ECG",SignalKind.ECG,"mV",360),
            channel("Pleth",SignalKind.PLETH,"a.u.",125),
            channel("Resp",SignalKind.IMPEDANCE_RESP,"a.u.",50)))
        // NORMAL keeps today's deterministic visible gap near 6 s in ECG.
        val faults=if(stress)emptyList() else ReplayScenario.NORMAL.faults(plan)
        val profile=BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("profile",false)
        val fastPlanner=BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("fast_planner",false)
        val cursorPlanner=BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("cursor_planner",false)

        val scenario=if(BuildConfig.BUILD_TYPE=="benchmark")
            intent.getStringExtra("benchmark_mode")?.takeIf{it in setOf("full","engine","geometry","draw","no_grid","grid_only","cached_grid","batched_grid","software_view","surface")} ?: "full"
            else "full"
        if(BuildConfig.BUILD_TYPE=="benchmark")
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val traceStyle=if(BuildConfig.BUILD_TYPE=="benchmark")
            TraceStyle.entries.firstOrNull{it.name==intent.getStringExtra("trace_style")} ?: TraceStyle.REFERENCE
            else TraceStyle.REFERENCE
        if(BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("raster_probe",false)) {
            setContent { Text("Raster probe running") }
            Thread {
                val result=try{RasterProbe.run(cursorPlanner)}catch(t:Throwable){
                    android.util.Log.e("SweepRaster","Probe failed",t)
                    "FAIL "+t.message
                }
                android.util.Log.i("SweepRaster",result)
                runOnUiThread{setContent{Text(result)}}
            }.start()
            return
        }
        if(BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("hw_probe",false)) {
            // The hardware renderer needs API 29; below that the probe cannot run.
            if(android.os.Build.VERSION.SDK_INT>=29) {
                setContent { Text("Hardware probe running") }
                Thread {
                    val result=try{HardwareProbe.run(intent.getStringExtra("hw_part") ?: "all")}catch(t:Throwable){
                        android.util.Log.e("SweepHw","Probe failed",t)
                        "FAIL "+t.message
                    }
                    android.util.Log.i("SweepHw",result)
                    runOnUiThread{setContent{Text(result)}}
                }.start()
            } else android.util.Log.w("SweepHw","hw_probe needs API 29+")
            return
        }
        if (BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("rec_probe",false)) {
            setContent { Text("Recording probe running") }
            Thread {
                val result=try{RecordingProbe.run(this)}catch(t:Throwable){
                    android.util.Log.e("SweepRec","Probe failed",t)
                    "FAIL "+t.message
                }
                android.util.Log.i("SweepRec",result)
                runOnUiThread{setContent{Text(result)}}
            }.start()
            return
        }
        if (BuildConfig.BUILD_TYPE == "benchmark") {
            android.util.Log.i("SweepConfig",
                "mode=$scenario style=$traceStyle stress=$stress cursor=$cursorPlanner fast=$fastPlanner")
        }
        vm = ViewModelProvider(this)[ReplayViewModel::class.java]
        val session = vm.getOrStart {
            ReplaySession(plan, MonotonicClock { SystemClock.elapsedRealtimeNanos() }, 17, faults,
                profileEnabled = profile, fastPlanner = fastPlanner, cursorPlanner = cursorPlanner)
        }
        if (profile) android.util.Log.i("SweepLifecycle",
            "session=" + System.identityHashCode(session) + " state=" + session.status().state)
        setContent {
            val current = vm.session
            MaterialTheme(colorScheme=darkColorScheme()) {
                // New controls only for the normal Lab.
                if (current != null)
                    Lab(current, vm, plan, scenario, traceStyle, profile,
                        fastPlanner, cursorPlanner, !stress && scenario == "full")
            }
        }
    }
    private fun channel(id:String,kind:SignalKind,unit:String,rate:Long)=
        RegularChannel(id,kind,unit,RegularTimeline(SampleRate(rate),0,rate*120+1))
    override fun onStop() {
        if (::vm.isInitialized && !isChangingConfigurations) vm.session?.submit(Control.PAUSE)
        super.onStop()
    }

}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Lab(session:ReplaySession,vm:ReplayViewModel,plan:ReplayPlan,scenario:String,
                            traceStyle:TraceStyle,profile:Boolean,fastPlanner:Boolean,cursorPlanner:Boolean,
                            controls:Boolean) {
    var mode by rememberSaveable { mutableStateOf(ViewMode.SWEEP) }
    var status by remember { mutableStateOf(session.status()) }
    LaunchedEffect(session){while(true){status=session.status();delay(500)}}
    if(BuildConfig.BUILD_TYPE=="benchmark")LaunchedEffect(session){
        while(true){
            delay(5000)
            val st=session.status();val counts=st.channels.map{it.counts}
            if(profile){
                val p=session.ownerProfile()
                android.util.Log.i("SweepOwnerProfile","ticks=${p.ticks} tickNs=${p.tickNs} statusNs=${p.statusNs} builds=${p.builds} snapshotNs=${p.snapshotNs} geometryNs=${p.geometryNs} buildNs=${p.buildNs}")
                val stats=android.os.Debug.getRuntimeStats()
                android.util.Log.i("SweepGCProfile",listOf("art.gc.gc-count","art.gc.gc-time","art.gc.bytes-allocated","art.gc.bytes-freed","art.gc.blocking-gc-count","art.gc.blocking-gc-time").joinToString(" "){it+"="+(stats[it]?:"NA")})
            }
            android.util.Log.i("SweepStress","channels=${counts.size} state=${st.state} watermark=${st.watermarkNs} lag=${st.lagNs} attempted=${counts.sumOf{it.attempted}} committed=${counts.sumOf{it.committed}} missing=${counts.sumOf{it.missing}} late=${counts.sumOf{it.late}} overflow=${counts.sumOf{it.overflow}} accounted=${counts.sumOf{it.accounted}} reserved=${session.plan.reservedBytes}")
        }
    }
    var drawPaused by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(session, scenario) {
        if (scenario == "draw" && !drawPaused) {
            delay(8000)
            session.submit(Control.PAUSE)
            drawPaused = true
        }
    }
    Column(Modifier.fillMaxSize().background(Color(0xFF101924)).safeDrawingPadding().padding(12.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        val context = androidx.compose.ui.platform.LocalContext.current
        // FlowRow keeps the row readable on narrow (400 dp) screens.
        FlowRow(Modifier.fillMaxWidth()) {
            Text("SweepWave Lab", style=MaterialTheme.typography.titleLarge, color=Color(0xFFE2EBF4),
                modifier=Modifier.align(androidx.compose.ui.Alignment.CenterVertically).padding(end=8.dp))
            TextButton(onClick = {
                context.startActivity(android.content.Intent(context, FilterActivity::class.java))
            }) { Text("Filters") }
            TextButton(onClick = {
                context.startActivity(android.content.Intent(context, StressActivity::class.java))
            }) { Text("Stress test") }
            TextButton(onClick = {
                context.startActivity(android.content.Intent(context, RecordingsActivity::class.java)
                    .putExtra("rec_rotate", (context as? android.app.Activity)?.intent?.getBooleanExtra("rec_rotate", false) == true))
            }) { Text("Recordings") }
        }
        Text("SYNTHETIC DATA • EDUCATIONAL ONLY",color=Color(0xFFFFCD83),style=MaterialTheme.typography.labelMedium)
        Text("Not for patient monitoring or diagnosis.",color=Color(0xFFB8C7D5),style=MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Button(onClick={
                session.submit(when(status.state){
                    EngineState.RUNNING->Control.PAUSE
                    EngineState.PAUSED->Control.RESUME
                    else->Control.RESTART
                })
            }){Text(when(status.state){EngineState.RUNNING->"Pause";EngineState.PAUSED->"Resume";else->"Start"})}
            OutlinedButton(onClick={session.submit(Control.RESTART)}){Text("Restart")}
            if(controls) OutlinedButton(onClick={session.submit(Control.STOP)}){Text("Stop")}
            OutlinedButton(onClick={mode=if(mode==ViewMode.SWEEP)ViewMode.SCROLL else ViewMode.SWEEP}){
                Text(if(mode==ViewMode.SWEEP)"Scroll" else "Sweep")
            }
        }
        // Scenario and mask live in the view model: they live and die with the session.
        fun newSession(name:ReplayScenario)=ReplaySession(plan,
            MonotonicClock { SystemClock.elapsedRealtimeNanos() }, 17, name.faults(plan),
            profileEnabled=profile, fastPlanner=fastPlanner, cursorPlanner=cursorPlanner,
            artifacts=name.artifacts)
        // Mask bits as in FilterProfile: 1 high-pass, 2 notch, 4 low-pass.
        fun filtersFor(m:Int):Map<String,List<FilterStage>> {
            if(m==0)return emptyMap()
            return plan.channels.associate { ch ->
                val p=FilterProfile.entries.first { it.id == ch.id }
                ch.id to p.stages(m and p.usableMask(50.0), 50.0)
            }
        }
        if(controls) {
            Text("Signal (synthetic)",color=Color(0xFFB8C7D5),style=MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                ReplayScenario.entries.forEach { entry ->
                    FilterChip(selected = vm.signal==entry, onClick = {
                        vm.signal=entry
                        val fresh=vm.replace { newSession(entry) }
                        if(vm.mask!=0) fresh.setDisplayFilters(filtersFor(vm.mask))
                    }, label = { Text(entry.label) })
                }
            }
            Text("Display filter (view only)",color=Color(0xFFB8C7D5),style=MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                listOf(1 to "High-pass", 2 to "Notch 50 Hz", 4 to "Low-pass").forEach { (bit, label) ->
                    FilterChip(selected = (vm.mask and bit) != 0, onClick = {
                        vm.mask = vm.mask xor bit
                        session.setDisplayFilters(filtersFor(vm.mask))
                    }, label = { Text(label) })
                }
            }
            if(vm.mask!=0) {
                val settling=plan.channels.mapNotNull { ch ->
                    val p=FilterProfile.entries.first { it.id == ch.id }
                    val stages=p.stages(vm.mask and p.usableMask(50.0), 50.0)
                    if(stages.isEmpty())null
                    else "${p.id} %.1f s".format(Locale.US,DisplayFilter(p.rate,stages).settlingSamples.toDouble()/p.rateHz)
                }.joinToString(", ")
                Text("Settling after a start or gap: $settling",
                    color=Color(0xFFB8C7D5),style=MaterialTheme.typography.bodySmall)
            }
        }
        // WaveformView keeps its session, so the views are re-created with the session.
        key(session) {
            if(scenario=="engine") {
                Box(Modifier.weight(1f).fillMaxWidth())
            } else if (scenario == "surface") {
                AndroidView(
                    factory = { dev.sweepwave.android.WaveformSurface(it, session, traceStyle, profile) },
                    modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                    update = { it.setMode(mode) }
                )
            } else {
                AndroidView(factory={WaveformView(it,session,scenario!="geometry",scenario=="draw",traceStyle,scenario!="no_grid",scenario!="grid_only",
                    when(scenario){"cached_grid"->"cached";"batched_grid"->"batched";else->"reference"},
                    if(BuildConfig.BUILD_TYPE=="benchmark")scenario+"/"+traceStyle.name else null,profile).apply {
                        // Isolate Canvas backend cost without changing the replay or stroke.
                        if (scenario == "software_view") setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                    }},
                    modifier=Modifier.weight(1f).fillMaxWidth().clipToBounds(),update={it.setMode(mode)})
            }
        }
        if(controls) {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                listOf(SampleQuality.MISSING to "Missing",SampleQuality.INVALID to "Invalid",
                    SampleQuality.SATURATED to "Saturated",SampleQuality.WARMUP to "Settling"
                ).forEach { (kind,label) ->
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(4.dp)){
                        Box(Modifier.size(10.dp).background(Color(SpanStyle.color(kind))))
                        Text(label,color=Color(0xFFB8C7D5),style=MaterialTheme.typography.labelSmall)
                    }
                }
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    Box(Modifier.size(10.dp).background(Color(SpanStyle.CLIP)))
                    Text(SpanStyle.CLIP_LABEL,color=Color(0xFFB8C7D5),style=MaterialTheme.typography.labelSmall)
                }
            }
            Text("Bands mark time without usable samples. Nothing is filled in. Settling values are computed by the filter and not yet reliable. " +
                "White bars on the edge: trace beyond the axis, no sample is lost.",
                color=Color(0xFFB8C7D5),style=MaterialTheme.typography.bodySmall)
        }
        if(BuildConfig.BUILD_TYPE=="benchmark")Text("Benchmark: "+scenario+" / "+traceStyle.name,style=MaterialTheme.typography.labelSmall)
        val missing=status.channels.sumOf{it.counts.missing}
        val late=status.channels.sumOf{it.counts.late}
        val invalid=status.channels.sumOf{it.counts.invalid}
        val saturated=status.channels.sumOf{it.counts.saturated}
        Text("${mode.name} · ${status.state.name} · 6 s window",color=Color(0xFFE2EBF4),style=MaterialTheme.typography.labelMedium)
        Text("Missing slots: $missing  |  Late: $late  |  Lag: ${status.lagNs/1_000_000} ms"+
            if(invalid>0)"  |  Invalid: $invalid (saturated $saturated)" else "",
            color=Color(0xFFB8C7D5),style=MaterialTheme.typography.bodySmall)
    }
}
