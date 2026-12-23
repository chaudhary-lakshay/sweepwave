package dev.sweepwave.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.SyntheticSignal
import dev.sweepwave.poc.time.*
import kotlin.math.PI
import kotlin.math.sin

private val rate = SampleRate(360)
private val accent = Color(0xFF68E1B4)
private val warning = Color(0xFFFFCE7A)

private fun example(gap: Int, mains: Int): List<GeneratedSample> {
    val channel = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(rate, 0, 1081L))
    val generator = SyntheticSignal(17)
    return (0..1080).map { i ->
        val sample = generator.sample(channel, i.toLong())
        val t = i / 360.0
        if ((gap == 1 && i in 504 until 576) || (gap == 2 && i in 342 until 414)) {
            sample.copy(value = Double.NaN, quality = SampleQuality.MISSING)
        } else {
            if (mains == 0) sample else sample.copy(value = sample.value + 0.15*sin(PI*t) + 0.06*sin(2*PI*mains*t))
        }
    }
}

class FilterActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = accent)) {
                Surface(color = Color(0xFF101924)) {
                    Comparison { finish() }
                }
            }
        }
    }
}

@Composable
private fun Comparison(back: () -> Unit) {
    var high by rememberSaveable { mutableStateOf(true) }
    var low by rememberSaveable { mutableStateOf(true) }
    var notch by rememberSaveable { mutableStateOf(false) }
    var gap by rememberSaveable { mutableStateOf(1) }
    var mains by rememberSaveable { mutableStateOf(50) }
    val raw = remember(gap, mains) { example(gap, mains) }
    val reference = remember(gap) { example(gap, 0) }
    var compare by rememberSaveable { mutableStateOf(false) }
    val mask = (if (high) 1 else 0) + (if (notch) 2 else 0) + (if (low) 4 else 0)
    val filtered = remember(raw, mask, mains) {
        val filter = DisplayFilter(rate, stages(mask, mains))
        raw.map(filter::process)
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = back) { Text("Back to lab") }
        Text("Filters and gaps", style = MaterialTheme.typography.headlineSmall)
        Text("Synthetic ECG with drift and mains noise  /  360 samples per second")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (hz in listOf(50, 60)) {
                FilterChip(mains == hz, { mains = hz }, { Text("$hz Hz noise") })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("No gap", "Gap", "Gap on peak").forEachIndexed { i, label ->
                FilterChip(gap == i, { gap = i }, { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(high, { high = !high }, { Text("HP 0.5") })
            FilterChip(notch, { notch = !notch }, { Text("Notch $mains") })
            FilterChip(low, { low = !low }, { Text("LP 40") })
        }
        Text("High-pass, notch and low-pass in Hz. Turn all off to compare identical traces.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { compare = !compare }) {
            Text(if (compare) "Hide comparison" else "Compare filters")
        }
        if (compare) FilterTable(reference, raw, mains, mask) { choice ->
            high = choice and 1 != 0
            notch = choice and 2 != 0
            low = choice and 4 != 0
        }
        val missing = filtered.count { it.quality == SampleQuality.MISSING }
        val interval = if (gap == 2) "0.95 to 1.15" else "1.4 to 1.6"
        Text(if (missing > 0) "$missing missing samples from $interval s. Filters restart after the gap."
            else "Continuous input / 0 missing samples", color = warning)
        // Synthetic centers at phase 0.32 of each 800 ms period, rounded to 360 Hz slots.
        val peaks = remember(raw, filtered) {
            List(4) { beat ->
                val center = 92 + beat * 288
                comparePeak(raw, filtered, (center - 25)..(center + 25))
            }
        }
        Text("Peak changes vs raw input", style = MaterialTheme.typography.titleMedium)
        peaks.forEachIndexed { index, peak ->
            val change = if (peak == null) "Unavailable / incomplete or ambiguous peak"
                else "%+.2f ms    %+.3f mV".format(java.util.Locale.US,
                    peak.shiftNs / 1e6, peak.valueChange)
            Text("Peak ${index + 1}    $change", color = if (peak == null) warning else accent,
                style = MaterialTheme.typography.bodyMedium)
        }
        Text("Positive values mean later or higher. Dots mark sampled maxima in fixed windows.",
            style = MaterialTheme.typography.bodySmall)
        Trace("Raw input", raw, Color(0xFF8ECDFF), peaks.mapNotNull { it?.input })
        Trace(if (high || low || notch) "Filtered output" else "Bypass", filtered, accent,
            peaks.mapNotNull { it?.output })
        Text("Both plots span 0 to 3 s and -1 to +1.5 mV. Grid steps are 0.25 s and 0.5 mV.",
            style = MaterialTheme.typography.bodySmall)
        Text("Illustrative settings only. Filtering can shift peaks and change amplitude. No diagnostic use.",
            color = warning)
    }
}

@Composable
private fun Trace(label: String, samples: List<GeneratedSample>, ink: Color, markers: List<GeneratedSample>) {
    Text(label, color = ink)
    Canvas(Modifier.fillMaxWidth().height(132.dp).background(Color(0xFF07121B))) {
        val grid = Color(0xFF263747)
        for (i in 1..11) {
            val x = size.width*i/12
            drawLine(grid, Offset(x, 0f), Offset(x, size.height))
        }
        for (i in 1..4) {
            val y = size.height*i/5
            drawLine(if (i == 3) Color(0xFF547185) else grid, Offset(0f, y), Offset(size.width, y))
        }
        val path = Path()
        var connected = false
        val dx = size.width / samples.lastIndex
        for ((i, sample) in samples.withIndex()) {
            val x = i*dx
            if (sample.quality != SampleQuality.VALID || !sample.value.isFinite()) {
                drawRect(Color(0xFF493B2A), Offset(x, 0f), Size(dx, size.height))
                connected = false
                continue
            }
            val y = size.height*(1.5f - sample.value.toFloat())/2.5f
            if (connected) path.lineTo(x, y) else path.moveTo(x, y)
            connected = true
        }
        drawPath(path, ink, style = Stroke(1.2.dp.toPx()))
        for (peak in markers) {
            val point = Offset(peak.sequence.toFloat()*dx, size.height*(1.5f - peak.value.toFloat())/2.5f)
            drawCircle(Color.White, 3.dp.toPx(), point)
        }
    }
}

private fun stages(mask: Int, mains: Int) = buildList {
    if (mask and 1 != 0) add(FilterStage(Response.HIGH_PASS, 0.5))
    if (mask and 2 != 0) add(FilterStage(Response.NOTCH, mains.toDouble()))
    if (mask and 4 != 0) add(FilterStage(Response.LOW_PASS, 40.0))
}

@Composable
private fun FilterTable(reference: List<GeneratedSample>, raw: List<GeneratedSample>,
    mains: Int, selected: Int, choose: (Int) -> Unit) {
    val results = remember(reference, raw, mains) {
        (0..7).map { measureFilter(rate, stages(it, mains), reference, raw) }
    }
    Text("Compare with the original synthetic signal", style = MaterialTheme.typography.titleMedium)
    Text("RMS in mV across ${results.first()?.count ?: 0} valid samples. Tap a row to apply it.",
        style = MaterialTheme.typography.bodySmall)
    Text("Total compares filtered input with the original. Change measures the filter alone on the original. Noise measures remaining injected drift and hum.",
        style = MaterialTheme.typography.bodySmall)
    val names = listOf("Bypass", "HP", "Notch", "HP + N", "LP", "HP + LP", "N + LP", "HP + N + LP")
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Text("Filters", Modifier.weight(1.6f))
        for (heading in listOf("Total", "Change", "Noise")) Text(heading, Modifier.weight(1f))
    }
    results.forEachIndexed { i, result ->
        val active = selected == i
        Row(Modifier.fillMaxWidth().background(if (active) Color(0xFF184039) else Color(0xFF0A1420))
            .clickable { choose(i) }.heightIn(min = 48.dp).padding(horizontal = 8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(names[i], Modifier.weight(1.6f), color = if (active) accent else Color.White,
                style = MaterialTheme.typography.labelMedium)
            for (value in listOf(result?.total, result?.distortion, result?.residual)) {
                Text(value?.let { "%.4f".format(java.util.Locale.US, it) } ?: "n/a",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Text("N = notch. Startup and gap restarts count. The columns do not add together.",
        style = MaterialTheme.typography.bodySmall)
}
