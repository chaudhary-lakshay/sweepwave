package dev.sweepwave.demo

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import dev.sweepwave.android.WaveformView
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.recording.Recording
import dev.sweepwave.poc.recording.RecordingFiles
import dev.sweepwave.poc.recording.SessionRecorder
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterProfile
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.signal.isValidFrequency
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.time.MonotonicClock
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The one export path; the Recordings screen and the recording probe both use it. */
internal fun exportTo(context: Context, files: RecordingFiles, file: File, uri: Uri) {
    val out = context.contentResolver.openOutputStream(uri, "wt")
        ?: throw IOException("Cannot open the document for writing")
    out.use { files.copyTo(file, it) }
}

internal const val REC_NOTE = "synthetic, research only"

/** One synthetic session: ECG mV 360, Pleth a.u. 125, Resp a.u. 50, all from time 0, 120 s long. */
internal fun recordingPlan(): ReplayPlan = ReplayPlan(listOf(
    RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(360), 0, 360 * 120 + 1)),
    RegularChannel("Pleth", SignalKind.PLETH, "a.u.", RegularTimeline(SampleRate(125), 0, 125 * 120 + 1)),
    RegularChannel("Resp", SignalKind.IMPEDANCE_RESP, "a.u.", RegularTimeline(SampleRate(50), 0, 50 * 120 + 1))))

/** The high-pass of each channel's kind, chosen by kind, never by id. */
internal fun highPassFilters(plan: ReplayPlan): Map<String, List<FilterStage>> =
    plan.channels.associate { ch ->
        val profile = when (ch.kind) {
            SignalKind.ECG -> FilterProfile.ECG
            SignalKind.PLETH -> FilterProfile.PLETH
            SignalKind.IMPEDANCE_RESP -> FilterProfile.RESP
        }
        ch.id to (if (isValidFrequency(ch.timeline.rate, profile.highPassHz))
            listOf(FilterStage(Response.HIGH_PASS, profile.highPassHz)) else emptyList())
    }

private fun text(e: Exception): String = e.message ?: e.javaClass.simpleName

/** Everything the screen shows survives rotation; file work runs off the main thread. */
class RecordingsViewModel(app: Application) : AndroidViewModel(app) {
    enum class Phase { IDLE, RECORDING, UNSAVED, REPLAY }

    val files = RecordingFiles(File(app.filesDir, "recordings"))
    // Compose state is set on the main thread; only file work leaves it, in withContext(Dispatchers.IO).
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var phase by mutableStateOf(Phase.IDLE); private set
    var session by mutableStateOf<ReplaySession?>(null); private set
    var recorder by mutableStateOf<SessionRecorder?>(null); private set
    var unsaved by mutableStateOf<Recording?>(null); private set
    var stopReason by mutableStateOf("")
    var saved by mutableStateOf(emptyList<File>()); private set
    var message by mutableStateOf("")
    var busy by mutableStateOf(false)
    var scenario by mutableStateOf(ReplayScenario.NORMAL)
    var highpass by mutableStateOf(false)
    var replayTitle by mutableStateOf("")
    var replayRecording by mutableStateOf<Recording?>(null); private set

    init { refresh() }

    fun refresh() {
        io.launch {
            try {
                val list = withContext(Dispatchers.IO) { files.clean(); files.list() }
                saved = list
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = text(e)
            }
        }
    }

    fun start() {
        if (busy) return
        session?.requestShutdown()
        try {
            val plan = recordingPlan()
            val r = SessionRecorder(REC_NOTE)
            val s = ReplaySession(plan, MonotonicClock { SystemClock.elapsedRealtimeNanos() }, 17,
                scenario.faults(plan), artifacts = scenario.artifacts, recorder = r)
            // The filter choice applies before the START command, as in the stress test.
            if (highpass) s.setDisplayFilters(highPassFilters(plan))
            recorder = r; session = s; unsaved = null; stopReason = ""; message = ""
            phase = Phase.RECORDING
            s.submit(Control.START)
        } catch (e: Exception) { message = text(e) }
    }

    /** Takes the recording first, then shuts the session down (S4). */
    fun stop(reason: String) {
        val r = recorder
        try {
            if (r == null) { phase = Phase.IDLE; return }
            unsaved = r.recording()
            stopReason = reason + when (r.state) {
                SessionRecorder.State.FULL -> " The recording is full: later samples are not in it."
                SessionRecorder.State.FAILED -> " Recording failed before the end: later samples are not in it."
                else -> ""
            }
            message = ""
            phase = Phase.UNSAVED
        } catch (e: IllegalStateException) {
            message = "Nothing recorded yet."
            phase = Phase.IDLE
        } finally {
            session?.requestShutdown()
            session = null; recorder = null
        }
    }

    fun save() {
        val rec = unsaved ?: return
        if (busy) return
        busy = true
        io.launch {
            try {
                val name = "sweepwave-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                withContext(Dispatchers.IO) { files.save(name, rec) }
                message = "Saved $name.csv"
                unsaved = null
                phase = Phase.IDLE
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Stay in UNSAVED with the recording kept; only success goes to IDLE.
                message = text(e)
            }
            busy = false
        }
    }

    fun discard() {
        session?.requestShutdown()
        unsaved = null; session = null; recorder = null; message = ""
        phase = Phase.IDLE
    }

    fun replay(file: File) {
        if (busy) return
        busy = true
        io.launch {
            try {
                val rec = withContext(Dispatchers.IO) { files.load(file) }
                // The session is made only after the file work returns on the main thread:
                // a cleared scope stops here and never publishes a half state.
                session?.requestShutdown()
                val s = ReplaySession(rec.plan(), MonotonicClock { SystemClock.elapsedRealtimeNanos() }, 17,
                    source = rec)
                s.submit(Control.START)
                replayTitle = "Replay of " + file.name
                replayRecording = rec
                session = s
                message = ""
                phase = Phase.REPLAY
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = text(e)
            }
            busy = false
        }
    }

    fun export(name: String?, uri: Uri) {
        if (busy) return
        busy = true
        io.launch {
            try {
                val slots = withContext(Dispatchers.IO) {
                    val file = files.list().firstOrNull { it.name == name } ?: throw IOException("the recording is gone.")
                    val rec = files.load(file)
                    val n = rec.channels.sumOf { rec.counts(it.id).slots }
                    exportTo(getApplication<Application>(), files, file, uri)
                    n
                }
                message = "Exported $slots slots, raw values, not filtered."
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val deleted = try {
                    withContext(Dispatchers.IO) {
                        DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, uri)
                    }
                } catch (e2: Exception) { false }
                message = "Export failed: " + text(e) +
                    if (deleted) " The document is incomplete and was deleted."
                    else " The document is incomplete and could not be deleted."
            }
            busy = false
        }
    }

    fun closeReplay() {
        session?.requestShutdown()
        session = null; replayRecording = null
        phase = Phase.IDLE
    }

    fun delete(file: File) {
        if (busy) return
        busy = true
        io.launch {
            try {
                val deleted = withContext(Dispatchers.IO) { file.delete() }
                if (!deleted) message = "Cannot delete " + file.name
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = text(e)
            }
            busy = false
            refresh()
        }
    }

    /** Leaving the app pauses a running session. */
    fun pauseIfRunning() {
        if (session?.status()?.state == EngineState.RUNNING) session?.submit(Control.PAUSE)
    }

    override fun onCleared() {
        session?.requestShutdown()
        io.cancel()
    }
}

class RecordingsActivity : ComponentActivity() {
    private lateinit var vm: RecordingsViewModel
    // The file name waiting for export lives in the saved state: the system screen may outlive the process.
    private var exportName: String? = null
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { onExportResult(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportName = savedInstanceState?.getString("exportName")
        vm = ViewModelProvider(this)[RecordingsViewModel::class.java]
        // Benchmark-only check: turn the screen during a recording; the device setting is not touched.
        if (BuildConfig.BUILD_TYPE == "benchmark" && savedInstanceState == null && intent.getBooleanExtra("rec_rotate", false))
            window.decorView.postDelayed({ requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }, 8_000)
        setContent {
            RecordingsScreen(vm, ::startExport) { onBackPressedDispatcher.onBackPressed() }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exportName", exportName)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isChangingConfigurations) vm.pauseIfRunning()
        super.onStop()
    }

    private fun startExport(file: File) {
        exportName = file.name
        exportLauncher.launch(file.name)
    }

    private fun onExportResult(uri: Uri?) {
        val name = exportName
        exportName = null
        if (uri == null) { vm.message = "Export cancelled."; return }
        vm.export(name, uri)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordingsScreen(vm: RecordingsViewModel, onExport: (File) -> Unit, onBack: () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        var mode by rememberSaveable { mutableStateOf(ViewMode.SWEEP) }
        var askDiscard by remember { mutableStateOf(false) }
        var confirmDelete by remember { mutableStateOf<File?>(null) }
        val live = vm.phase == RecordingsViewModel.Phase.RECORDING || vm.unsaved != null
        BackHandler(live) { askDiscard = true }
        // Back in REPLAY closes the replay, not the screen.
        BackHandler(vm.phase == RecordingsViewModel.Phase.REPLAY) { vm.closeReplay() }
        if (askDiscard) AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("Discard this recording?") },
            confirmButton = { TextButton(onClick = { vm.discard(); askDiscard = false }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { askDiscard = false }) { Text("Keep") } })
        confirmDelete?.let { file ->
            AlertDialog(
                onDismissRequest = { confirmDelete = null },
                title = { Text("Delete " + file.name + "?") },
                confirmButton = { TextButton(onClick = { vm.delete(file); confirmDelete = null }) { Text("Delete") } },
                dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Keep") } })
        }
        Column(Modifier.fillMaxSize().background(Color(0xFF101924)).safeDrawingPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val context = LocalContext.current
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("Recordings", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    color = Color(0xFFE2EBF4))
                if (vm.phase == RecordingsViewModel.Phase.IDLE)
                    TextButton(onClick = { context.startActivity(Intent(context, ExampleActivity::class.java)) }) {
                        Text("Minimal example")
                    }
                TextButton(onClick = onBack) { Text("Back") }
            }
            Text("SYNTHETIC DATA", color = Color(0xFFFFCD83), style = MaterialTheme.typography.labelMedium)
            Text("Research and education only. Not for patient data, monitoring or diagnosis.",
                color = Color(0xFFB8C7D5), style = MaterialTheme.typography.bodySmall)
            if (vm.message.isNotEmpty())
                Text(vm.message, color = Color(0xFFFFCD83), style = MaterialTheme.typography.bodySmall)
            if (vm.busy) Text("Working...", color = Color(0xFFB8C7D5), style = MaterialTheme.typography.bodySmall)
            val session = vm.session
            when (vm.phase) {
                RecordingsViewModel.Phase.IDLE -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Signal (synthetic)", color = Color(0xFFB8C7D5), style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ReplayScenario.entries.forEach { entry ->
                                FilterChip(selected = vm.scenario == entry, onClick = { vm.scenario = entry },
                                    label = { Text(entry.label) })
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(selected = vm.highpass, onClick = { vm.highpass = !vm.highpass },
                                label = { Text("High-pass (view only)") })
                        }
                        Button(onClick = { vm.start() }, enabled = !vm.busy) { Text("Record") }
                        Text("Saved recordings", color = Color(0xFFB8C7D5), style = MaterialTheme.typography.labelMedium)
                        if (vm.saved.isEmpty())
                            Text("None yet.", color = Color(0xFFB8C7D5), style = MaterialTheme.typography.bodySmall)
                        vm.saved.forEach { file ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(file.name.removeSuffix(".csv"), color = Color(0xFFE2EBF4),
                                        style = MaterialTheme.typography.bodyMedium)
                                    Text("%.1f KiB".format(Locale.US, file.length() / 1024.0),
                                        color = Color(0xFFB8C7D5), style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = { vm.replay(file) }, enabled = !vm.busy) { Text("Replay") }
                                TextButton(onClick = { onExport(file) }, enabled = !vm.busy) { Text("Export CSV") }
                                TextButton(onClick = { confirmDelete = file }, enabled = !vm.busy) { Text("Delete") }
                            }
                        }
                    }
                }
                RecordingsViewModel.Phase.RECORDING -> RecordingContent(vm, session!!, mode,
                    onMode = { mode = if (mode == ViewMode.SWEEP) ViewMode.SCROLL else ViewMode.SWEEP })
                RecordingsViewModel.Phase.UNSAVED -> vm.unsaved?.let { rec ->
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(vm.stopReason, color = Color(0xFFE2EBF4), style = MaterialTheme.typography.bodyMedium)
                        CountsTable(rec)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { vm.save() }, enabled = !vm.busy) { Text("Save") }
                            OutlinedButton(onClick = { vm.discard() }, enabled = !vm.busy) { Text("Discard") }
                        }
                    }
                }
                RecordingsViewModel.Phase.REPLAY -> ReplayContent(vm, session!!, mode,
                    onMode = { mode = if (mode == ViewMode.SWEEP) ViewMode.SCROLL else ViewMode.SWEEP })
            }
        }
    }
}

/** The rate as one number: 360, or 62.5. */
private fun hz(rate: SampleRate): String =
    if (rate.denominator == 1L) rate.numerator.toString()
    else (rate.numerator.toDouble() / rate.denominator).toString()

private val countsWeights = listOf(2f, 1f, 1f, 1f, 1f, 1f)

/** One row per channel: channel, Hz, slots, valid, invalid, missing; header and rows share weights. */
@Composable
private fun CountsTable(rec: Recording) {
    val counts = rec.channels.map { rec.counts(it.id) }
    @Composable
    fun row(cells: List<String>, color: Color) {
        Row(Modifier.fillMaxWidth()) {
            cells.forEachIndexed { i, cell ->
                Text(cell, Modifier.weight(countsWeights[i]), color = color, maxLines = 1,
                    textAlign = if (i == 0) TextAlign.Start else TextAlign.End, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        row(listOf("Channel", "Hz", "Slots", "Valid", "Invalid", "Missing"), Color(0xFFB8C7D5))
        rec.channels.forEachIndexed { i, ch ->
            val c = counts[i]
            row(listOf(ch.id, hz(ch.timeline.rate), c.slots.toString(), c.valid.toString(),
                c.invalid.toString(), c.missing.toString()), Color(0xFFE2EBF4))
        }
    }
    Text("Invalid includes saturated ${counts.sumOf { it.saturated }} and settling ${counts.sumOf { it.warmup }}.",
        color = Color(0xFFB8C7D5), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RecordingContent(vm: RecordingsViewModel, session: ReplaySession, mode: ViewMode, onMode: () -> Unit) {
    var slots by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf(session.status()) }
    LaunchedEffect(session) {
        while (true) {
            slots = vm.recorder?.slots ?: 0
            status = session.status()
            when (status.state) {
                EngineState.ENDED -> { vm.stop("The run reached its end."); return@LaunchedEffect }
                EngineState.ERROR -> { vm.stop("Stopped by an error: " + (status.error ?: "unknown")); return@LaunchedEffect }
                else -> {}
            }
            delay(500)
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // WaveformView keeps its session, so the view is re-created with the session.
        key(session) {
            AndroidView(factory = { WaveformView(it, session) },
                modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                update = { it.setMode(mode) })
        }
        Text("Recorded slots: $slots  •  ${status.state.name}", color = Color(0xFFE2EBF4),
            style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { vm.stop("Stopped by you.") }) { Text("Stop and keep") }
            if (status.state == EngineState.PAUSED)
                OutlinedButton(onClick = { session.submit(Control.RESUME) }) { Text("Resume") }
            OutlinedButton(onClick = onMode) { Text(if (mode == ViewMode.SWEEP) "Scroll" else "Sweep") }
        }
    }
}

@Composable
private fun ReplayContent(vm: RecordingsViewModel, session: ReplaySession, mode: ViewMode, onMode: () -> Unit) {
    var status by remember { mutableStateOf(session.status()) }
    LaunchedEffect(session) { while (true) { status = session.status(); delay(500) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(vm.replayTitle, color = Color(0xFFE2EBF4), style = MaterialTheme.typography.titleMedium)
        key(session) {
            AndroidView(factory = { WaveformView(it, session) },
                modifier = Modifier.fillMaxWidth().height(480.dp).clipToBounds(),
                update = { it.setMode(mode) })
        }
        vm.replayRecording?.let { CountsTable(it) }
        if (status.state == EngineState.ERROR)
            Text(status.error ?: "unknown error", color = Color(0xFFFFCD83),
                style = MaterialTheme.typography.bodySmall)
        if (status.state == EngineState.ENDED) {
            val rec = vm.replayRecording
            val equal = rec != null && rec.channels.all { ch ->
                val c = status.channels.first { it.id == ch.id }.counts
                val r = rec.counts(ch.id)
                c.valid == r.valid && c.invalid == r.invalid && c.saturated == r.saturated &&
                    c.warmup == r.warmup && c.missing == r.missing
            }
            Text(if (equal) "Replay counts equal the recording" else "Replay counts differ",
                color = Color(0xFF68E1B4), style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = {
                session.submit(if (status.state == EngineState.RUNNING) Control.PAUSE else Control.RESUME)
            }, enabled = status.state != EngineState.ENDED && status.state != EngineState.ERROR) {
                Text(if (status.state == EngineState.RUNNING) "Pause" else "Resume")
            }
            OutlinedButton(onClick = onMode) { Text(if (mode == ViewMode.SWEEP) "Scroll" else "Sweep") }
            OutlinedButton(onClick = { vm.closeReplay() }) { Text("Close") }
        }
    }
}