package dev.sweepwave.demo

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sweepwave.android.WaveformView
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.source.Fault
import dev.sweepwave.poc.source.FaultKind
import dev.sweepwave.poc.time.*
import kotlinx.coroutines.delay

/** Only the replay survives configuration changes. Each view owns its own attachment. */
class ReplayViewModel : ViewModel() {
    private var current: ReplaySession? = null

    fun getOrStart(create: () -> ReplaySession): ReplaySession =
        current?.takeUnless { it.isClosing } ?: create().also {
            current = it
            it.submit(Control.START)
        }

    override fun onCleared() {
        current?.requestShutdown()
    }
}

class MainActivity:ComponentActivity() {
    private lateinit var session:ReplaySession
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val stress=BuildConfig.BUILD_TYPE=="benchmark" && intent.getBooleanExtra("stress12",false)
        val plan=if(stress)ReplayPlan((1..12).map{channel("S"+it,SignalKind.ECG,"mV",1000)},true) else ReplayPlan(listOf(
            channel("ECG",SignalKind.ECG,"mV",360),
            channel("Pleth",SignalKind.PLETH,"a.u.",125),
            channel("Resp",SignalKind.IMPEDANCE_RESP,"a.u.",50)))
        // A deterministic visible gap near 6 s in ECG (synthetic, not an alarm).
        val faults=if(stress)emptyList() else (55L..61L).map{Fault("ECG",it,FaultKind.DROP)}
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
        if (BuildConfig.BUILD_TYPE == "benchmark") {
            android.util.Log.i("SweepConfig",
                "mode=$scenario style=$traceStyle stress=$stress cursor=$cursorPlanner fast=$fastPlanner")
        }
        session = ViewModelProvider(this)[ReplayViewModel::class.java].getOrStart {
            ReplaySession(plan, MonotonicClock { SystemClock.elapsedRealtimeNanos() }, 17, faults,
                profileEnabled = profile, fastPlanner = fastPlanner, cursorPlanner = cursorPlanner)
        }
        if (profile) android.util.Log.i("SweepLifecycle",
            "session=" + System.identityHashCode(session) + " state=" + session.status().state)
        setContent { MaterialTheme(colorScheme=darkColorScheme()) { Lab(session,scenario,traceStyle,profile) } }
    }
    private fun channel(id:String,kind:SignalKind,unit:String,rate:Long)=
        RegularChannel(id,kind,unit,RegularTimeline(SampleRate(rate),0,rate*120+1))
    override fun onStop() {
        if (::session.isInitialized && !isChangingConfigurations) session.submit(Control.PAUSE)
        super.onStop()
    }

}

@Composable private fun Lab(session:ReplaySession,scenario:String,traceStyle:TraceStyle,profile:Boolean) {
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("SweepWave Lab", Modifier.weight(1f), style=MaterialTheme.typography.titleLarge, color=Color(0xFFE2EBF4))
            TextButton(onClick = {
                context.startActivity(android.content.Intent(context, FilterActivity::class.java))
            }) { Text("Filters") }
            TextButton(onClick = {
                context.startActivity(android.content.Intent(context, StressActivity::class.java))
            }) { Text("Stress test") }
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
            OutlinedButton(onClick={mode=if(mode==ViewMode.SWEEP)ViewMode.SCROLL else ViewMode.SWEEP}){
                Text(if(mode==ViewMode.SWEEP)"Scroll" else "Sweep")
            }
        }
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
        if(BuildConfig.BUILD_TYPE=="benchmark")Text("Benchmark: "+scenario+" / "+traceStyle.name,style=MaterialTheme.typography.labelSmall)
        val missing=status.channels.sumOf{it.counts.missing}
        val late=status.channels.sumOf{it.counts.late}
        Text("${mode.name} · ${status.state.name} · 6 s window",color=Color(0xFFE2EBF4),style=MaterialTheme.typography.labelMedium)
        Text("Missing slots: $missing  |  Late: $late  |  Lag: ${status.lagNs/1_000_000} ms",
            color=Color(0xFFB8C7D5),style=MaterialTheme.typography.bodySmall)
    }
}
