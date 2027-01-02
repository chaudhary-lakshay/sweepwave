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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.sweepwave.android.SpanStyle
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.CalibratedScale
import dev.sweepwave.poc.signal.*
import dev.sweepwave.poc.source.GeneratedSample

private val accent = Color(0xFF68E1B4)
private val warning = Color(0xFFFFCE7A)
// Readable default text color for the dark background; explicit accents keep their own colors.
private val textInk = Color(0xFFE6EDF3)
// Fallback pixel density when the device reports no usable value. Disclosed on screen.
private const val NOMINAL_DPI = 96.0
// Typical mains frequencies named in the Resp notch explanation; rates come from the profile.
private val typicalMains = listOf(50, 60)

private fun pretty(value: Double): String {
    val text = value.toString()
    return if (text.contains('.')) text.trimEnd('0').trimEnd('.') else text
}

/** Everything the calibrated Trace path needs; built only while calibration is on. */
private class Calibration(
    val scale: CalibratedScale,
    val gridStepSeconds: Double, // one 5 mm horizontal grid step, in seconds
    val gridStepMv: Double,      // one 5 mm vertical grid step, in mV
    val xDpiLabel: String,
    val yDpiLabel: String,
    val usedFallback: Boolean
)

class FilterActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = accent)) {
                Surface(color = Color(0xFF101924), contentColor = textInk) {
                    Comparison { finish() }
                }
            }
        }
    }
}

@Composable
private fun Comparison(back: () -> Unit) {
    // rememberSaveable stores the enum name; a plain class would not survive.
    var signalName by rememberSaveable { mutableStateOf(FilterProfile.ECG.name) }
    val signal = FilterProfile.valueOf(signalName)
    var high by rememberSaveable { mutableStateOf(true) }
    var low by rememberSaveable { mutableStateOf(true) }
    var notch by rememberSaveable { mutableStateOf(false) }
    var gap by rememberSaveable { mutableStateOf(1) }
    var mains by rememberSaveable { mutableStateOf(50) }
    var compare by rememberSaveable { mutableStateOf(false) }
    var calibrated by rememberSaveable { mutableStateOf(false) }
    // Opt-in synthetic amplitude challenge. Saved while another signal is shown
    // or calibration is off, but effective only for the calibrated ECG view.
    var challenge by rememberSaveable { mutableStateOf(false) }
    var speed by rememberSaveable { mutableStateOf(25) }
    var gain by rememberSaveable { mutableStateOf(10) }
    // A notch is only buildable when its frequency is valid at this signal's rate.
    // The effective mask is computed synchronously from saved state, before any
    // DisplayFilter is built; the user's saved notch and calibration are kept
    // untouched so ECG restores them on return.
    val notchPossible = isValidFrequency(signal.rate, mains.toDouble())
    val effectiveNotch = notch && notchPossible
    val mask = (if (high) 1 else 0) + (if (effectiveNotch) 2 else 0) + (if (low) 4 else 0)
    // Signals without a mains option always carry their fixed synthetic interference.
    val effectiveMainsHz =
        if (signal.mainsFrequencies.isEmpty()) signal.syntheticInterferenceHz else mains
    val raw = remember(signal, gap, effectiveMainsHz) {
        signal.generate(gap, effectiveMainsHz.toDouble())
    }
    val reference = remember(signal, gap) { signal.generate(gap, 0.0) }
    // Opt-in, default OFF, mV signals only. With calibration off, calibration stays
    // null and the original Trace code path below is the only path that runs.
    val calibrationEnabled = calibrated && signal == FilterProfile.ECG
    val challengeEffective = calibrationEnabled && challenge
    val calibration = if (!calibrationEnabled) null else {
        val metrics = LocalContext.current.resources.displayMetrics
        fun reported(v: Float) = if (v.isFinite() && v > 0f) v.toDouble() else null
        val xdpi = reported(metrics.xdpi)
        val ydpi = reported(metrics.ydpi)
        fun label(v: Double?) = if (v == null) "not reported" else "%.1f dpi".format(java.util.Locale.US, v)
        // Pixels per mm stay separate for the two axes and are device-reported values only.
        val xPerMm = (xdpi ?: NOMINAL_DPI) / 25.4
        val yPerMm = (ydpi ?: NOMINAL_DPI) / 25.4
        Calibration(CalibratedScale(speed.toDouble(), gain.toDouble(), xPerMm, yPerMm),
            5.0 / speed, 5.0 / gain, label(xdpi), label(ydpi), xdpi == null || ydpi == null)
    }
    // The challenge is applied to BOTH the raw input and the reference before
    // filtering, table and peaks so all of them stay comparable. When not
    // effective the original lists pass through and the uncalibrated plot never
    // receives scaled samples.
    val challengeRaw = remember(raw, challengeEffective) {
        if (challengeEffective) amplitudeChallenge(raw) else raw
    }
    val challengeReference = remember(reference, challengeEffective) {
        if (challengeEffective) amplitudeChallenge(reference) else reference
    }
    val filtered = remember(challengeRaw, mask, signal) {
        // The user's mains value: profiles without a mains option can never carry a notch bit.
        val filter = DisplayFilter(signal.rate, signal.stages(mask, mains.toDouble()))
        challengeRaw.map(filter::process)
    }
    // Settling band source: same filter with markWarmup, same keys as 'filtered'; null without filters.
    val settling = remember(challengeRaw, mask, signal) {
        if (mask == 0) null
        else {
            val warmFilter = DisplayFilter(signal.rate, signal.stages(mask, mains.toDouble()), markWarmup = true)
            challengeRaw.map { warmFilter.process(it).quality == SampleQuality.WARMUP }.toBooleanArray()
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = back) { Text("Back to lab") }
        Text("Filters and gaps", style = MaterialTheme.typography.headlineSmall)
        Text("${signal.description}  /  ${signal.rateHz} samples per second")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterProfile.entries.forEach { profile ->
                FilterChip(signal == profile, { signalName = profile.name }, { Text(profile.id) })
            }
        }
        if (signal.mainsFrequencies.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (hz in signal.mainsFrequencies) {
                    FilterChip(mains == hz, { mains = hz }, { Text("$hz Hz noise") })
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("No gap", "Gap", "Gap on peak").forEachIndexed { i, label ->
                FilterChip(gap == i, { gap = i }, { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(high, { high = !high }, { Text("HP ${pretty(signal.highPassHz)}") })
            if (notchPossible) {
                FilterChip(notch, { notch = !notch }, { Text("Notch $mains") })
            } else {
                FilterChip(selected = false, onClick = {}, enabled = false, label = { Text("Notch $mains") })
            }
            FilterChip(low, { low = !low }, { Text("LP ${pretty(signal.lowPassHz)}") })
        }
        if (!notchPossible) {
            Text("Notch ${typicalMains.joinToString(" or ")} Hz is not possible at ${signal.rateHz} " +
                "samples per second. A filter frequency must be below ${pretty(signal.rateHz / 2.0)} Hz.",
                color = warning, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (signal == FilterProfile.ECG) {
                FilterChip(calibrated, { calibrated = !calibrated }, { Text("Calibrated scale") })
            } else {
                FilterChip(selected = false, onClick = {}, enabled = false, label = { Text("Calibrated scale") })
            }
        }
        if (signal != FilterProfile.ECG) {
            Text("Calibrated scale applies to mV signals only.",
                color = warning, style = MaterialTheme.typography.bodySmall)
        }
        if (calibration != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(challenge, { challenge = !challenge }, { Text("Amplitude x2") })
            }
            if (challengeEffective) {
                Text("Synthetic ECG scaled x${pretty(CHALLENGE_FACTOR)} to test clipping. Not a recorded signal.",
                    color = warning, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mm in listOf(25, 50)) {
                    FilterChip(speed == mm, { speed = mm }, { Text("$mm mm/s") })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mm in listOf(5, 10, 20)) {
                    FilterChip(gain == mm, { gain = mm }, { Text("$mm mm/mV") })
                }
            }
        }
        Text("High-pass, notch and low-pass in Hz. Turn all off to compare identical traces.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { compare = !compare }) {
            Text(if (compare) "Hide comparison" else "Compare filters")
        }
        if (compare) FilterTable(signal, challengeReference, challengeRaw, mains, mask) { choice ->
            high = choice and 1 != 0
            notch = choice and 2 != 0
            low = choice and 4 != 0
        }
        val missing = filtered.count { it.quality == SampleQuality.MISSING }
        val interval = signal.gapText(gap == 2)
        Text(if (missing > 0) "$missing missing samples from $interval s. Filters restart after the gap."
            else "Continuous input / 0 missing samples", color = warning)
        if (mask != 0) {
            // Same DisplayFilter construction as the filtered trace above.
            val settlingCount = DisplayFilter(signal.rate, signal.stages(mask, mains.toDouble())).settlingSamples
            Text("Settling after a start or gap: $settlingCount samples (" +
                String.format(java.util.Locale.US, "%.1f", settlingCount.toDouble() / signal.rateHz) +
                " s). The blue band marks them in the filtered plot.",
                color = warning, style = MaterialTheme.typography.bodySmall)
        }
        val peaks = remember(challengeRaw, filtered, signal) {
            signal.peakWindows.map { window -> comparePeak(challengeRaw, filtered, window) }
        }
        Text("Peak changes vs raw input", style = MaterialTheme.typography.titleMedium)
        peaks.forEachIndexed { index, peak ->
            val change = if (peak == null) "Unavailable / incomplete or ambiguous peak"
                else "%+.2f ms    %+.3f ${signal.unit}".format(java.util.Locale.US,
                    peak.shiftNs / 1e6, peak.valueChange)
            Text("Peak ${index + 1}    $change", color = if (peak == null) warning else accent,
                style = MaterialTheme.typography.bodyMedium)
        }
        Text("Positive values mean later or higher. Dots mark sampled maxima in fixed windows.",
            style = MaterialTheme.typography.bodySmall)
        if (signal != FilterProfile.ECG) {
            Text("Broad peaks, so shifts against noisy input partly reflect the noise.",
                color = Color(0xFFC5D0DA), style = MaterialTheme.typography.bodySmall)
        }
        if (signal == FilterProfile.PLETH && effectiveNotch && mains == 60) {
            Text("At 60 Hz the notch settles slowly near Nyquist (${pretty(signal.rateHz / 2.0)} Hz); " +
                "expect limited hum removal, not strong removal.",
                color = Color(0xFFC5D0DA), style = MaterialTheme.typography.bodySmall)
        }
        Trace("Raw input", challengeRaw, Color(0xFF8ECDFF), peaks.mapNotNull { it?.input }, calibration)
        Trace(if (high || low || effectiveNotch) "Filtered output" else "Bypass", filtered, accent,
            peaks.mapNotNull { it?.output }, calibration, settling)
        if (calibration != null) {
            Text("Physical scale unverified. Display reports x ${calibration.xDpiLabel} and y ${calibration.yDpiLabel}."
                + " Reported values are not measurements; nothing on this screen confirms a physical length."
                + if (calibration.usedFallback) " A nominal ${NOMINAL_DPI.toInt()} dpi value stands in for anything not reported." else "",
                color = warning, style = MaterialTheme.typography.bodySmall)
            CalibrationReference(calibration)
        }
        Text(if (calibration == null)
            // The unit may end with a period ("a.u."); one sentence-ending period only.
            "Both plots span 0 to ${pretty(signal.durationSeconds)} s and -1 to +1.5 ${signal.unit.removeSuffix(".")}. " +
                "Grid steps are ${pretty(signal.durationSeconds / 12)} s and 0.5 ${signal.unit.removeSuffix(".")}."
        else
            "Calibrated view: horizontal grid every ${pretty(calibration.gridStepSeconds)} s, vertical grid every ${pretty(calibration.gridStepMv)} mV. The trace is clipped to the plot, never squeezed or rescaled.",
            color = Color(0xFFC5D0DA), style = MaterialTheme.typography.bodySmall)
        Text("Illustrative settings only. Filtering can shift peaks and change amplitude. No diagnostic use.",
            color = warning)
    }
}

/** Solid 4 dp bar on the top (top=true) or bottom edge, at least 6 px wide, kept on the canvas. */
private fun DrawScope.edgeBar(x0: Float, x1: Float, color: Color, top: Boolean) {
    val barHeight = 4.dp.toPx()
    val width = maxOf(x1 - x0, 6f)
    val left = x0.coerceIn(0f, maxOf(0f, size.width - width))
    drawRect(color, Offset(left, if (top) 0f else size.height - barHeight), Size(width, barHeight))
}

@Composable
private fun Trace(label: String, samples: List<GeneratedSample>, ink: Color,
                  markers: List<GeneratedSample>, calibration: Calibration? = null,
                  settling: BooleanArray? = null) {
    Text(label, color = ink)
    // Drawn samples beyond the plot limits; exactly on a limit does not count.
    val clipCount = samples.count { it.quality == SampleQuality.VALID && it.value.isFinite() &&
        (it.value > 1.5 || it.value < -1.0) }
    if (calibration == null) {
        Canvas(Modifier.fillMaxWidth().height(132.dp).clipToBounds().background(Color(0xFF07121B))) {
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
            // Settling band under the trace, one rect per run of WARMUP slots.
            settling?.let { band ->
                val warm = Color(SpanStyle.color(SampleQuality.WARMUP))
                var i = 0
                while (i < band.size) {
                    if (!band[i]) { i++; continue }
                    var j = i
                    while (j + 1 < band.size && band[j + 1]) j++
                    val x0 = i*dx
                    drawRect(warm.copy(alpha = 0.30f), Offset(x0, 0f),
                        Size(minOf((j + 1)*dx, size.width) - x0, size.height))
                    edgeBar(x0, (j + 1)*dx, warm, top = true)
                    i = j + 1
                }
            }
            val clipInk = Color(SpanStyle.CLIP)
            var clipEdge = 0   // 0 none, 1 above, -1 below
            var clipX0 = 0f
            for ((i, sample) in samples.withIndex()) {
                val x = i*dx
                val edge = if (sample.quality == SampleQuality.VALID && sample.value.isFinite())
                    when {
                        sample.value > 1.5 -> 1
                        sample.value < -1.0 -> -1
                        else -> 0
                    }
                else 0
                if (edge != clipEdge) {
                    // Close the previous run at the last sample x plus one slot.
                    if (clipEdge != 0) edgeBar(clipX0, i*dx, clipInk, clipEdge > 0)
                    clipEdge = edge
                    clipX0 = x
                }
                if (sample.quality != SampleQuality.VALID || !sample.value.isFinite()) {
                    drawRect(Color(0xFF493B2A), Offset(x, 0f), Size(dx, size.height))
                    connected = false
                    continue
                }
                val y = size.height*(1.5f - sample.value.toFloat())/2.5f
                if (connected) path.lineTo(x, y) else path.moveTo(x, y)
                connected = true
            }
            if (clipEdge != 0) edgeBar(clipX0, size.width, clipInk, clipEdge > 0)
            drawPath(path, ink, style = Stroke(1.2.dp.toPx()))
            for (peak in markers) {
                val point = Offset(peak.sequence.toFloat()*dx, size.height*(1.5f - peak.value.toFloat())/2.5f)
                drawCircle(Color.White, 3.dp.toPx(), point)
            }
        }
        if (clipCount > 0) Text("White bar: trace beyond the axis, cut at the edge.",
            color = warning, style = MaterialTheme.typography.bodySmall)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val scale = calibration.scale
        // The plot height holds exactly 3 mV (+/- 1.5 mV around 0) at the chosen gain.
        // One number drives the Canvas height, the visible range and the clipped check.
        val heightPx = 3.0 * scale.pixelsPerMv
        val plotHeight = with(density) { heightPx.toFloat().toDp() }
        val visibleSeconds = scale.visibleSeconds(widthPx.toDouble())
        val visibleLimit = scale.visibleMv(heightPx) / 2.0
        val t0 = samples.first().timeNs
        val recordingSeconds = (samples.last().timeNs - t0) / 1_000_000_000.0
        // Never claim more visible time than the recording actually spans.
        val shownSeconds = minOf(visibleSeconds, recordingSeconds)
        val visibility = voltageVisibility(samples, shownSeconds, visibleLimit)
        val clipped = visibility.outOfBand > 0
        Column {
            Canvas(Modifier.fillMaxWidth().height(plotHeight).clipToBounds().background(Color(0xFF07121B))) {
                val grid = Color(0xFF263747)
                // Grid follows the calibrated scale in 5 mm steps.
                var gt = calibration.gridStepSeconds
                while (gt <= visibleSeconds) {
                    val x = scale.xForTime(gt).toFloat()
                    drawLine(grid, Offset(x, 0f), Offset(x, size.height))
                    gt += calibration.gridStepSeconds
                }
                var gv = calibration.gridStepMv
                while (gv <= visibleLimit) {
                    drawLine(grid, Offset(0f, scale.yForValue(gv, heightPx).toFloat()),
                        Offset(size.width, scale.yForValue(gv, heightPx).toFloat()))
                    drawLine(grid, Offset(0f, scale.yForValue(-gv, heightPx).toFloat()),
                        Offset(size.width, scale.yForValue(-gv, heightPx).toFloat()))
                    gv += calibration.gridStepMv
                }
                drawLine(Color(0xFF547185), Offset(0f, scale.yForValue(0.0, heightPx).toFloat()),
                    Offset(size.width, scale.yForValue(0.0, heightPx).toFloat()))
                // Same mapping functions as the reference box; nothing is rescaled.
                val secondsPerSample = recordingSeconds / samples.lastIndex
                val gapWidth = (secondsPerSample * scale.pixelsPerSecond).toFloat()
                // Settling band under the trace, one rect per run of WARMUP slots.
                settling?.let { band ->
                    val warm = Color(SpanStyle.color(SampleQuality.WARMUP))
                    var i = 0
                    while (i < band.size && i < samples.size) {
                        if (!band[i]) { i++; continue }
                        var j = i
                        while (j + 1 < band.size && band[j + 1] && j + 1 < samples.size) j++
                        val x0 = scale.xForTime((samples[i].timeNs - t0) / 1_000_000_000.0).toFloat()
                        val x1 = scale.xForTime((samples[j].timeNs - t0) / 1_000_000_000.0).toFloat() + gapWidth
                        drawRect(warm.copy(alpha = 0.30f), Offset(x0, 0f),
                            Size(minOf(x1, size.width) - x0, size.height))
                        edgeBar(x0, x1, warm, top = true)
                        i = j + 1
                    }
                }
                val path = Path()
                var connected = false
                val clipInk = Color(SpanStyle.CLIP)
                var clipEdge = 0   // 0 none, 1 above, -1 below
                var clipX0 = 0f
                var clipX1 = 0f
                for (sample in samples) {
                    val x = scale.xForTime((sample.timeNs - t0) / 1_000_000_000.0).toFloat()
                    // Clipping keeps the stroke to the edge: run one sample past it, no more.
                    if (x > size.width + gapWidth) break
                    val edge = if (sample.quality == SampleQuality.VALID && sample.value.isFinite())
                        when {
                            sample.value > visibleLimit -> 1
                            sample.value < -visibleLimit -> -1
                            else -> 0
                        }
                    else 0
                    if (edge != clipEdge) {
                        // Close the previous run at the last sample x plus one slot.
                        if (clipEdge != 0) edgeBar(clipX0, clipX1 + gapWidth, clipInk, clipEdge > 0)
                        clipEdge = edge
                        clipX0 = x
                    }
                    if (edge != 0) clipX1 = x
                    if (sample.quality != SampleQuality.VALID || !sample.value.isFinite()) {
                        drawRect(Color(0xFF493B2A), Offset(x, 0f), Size(gapWidth, size.height))
                        connected = false
                        continue
                    }
                    val y = scale.yForValue(sample.value, heightPx).toFloat()
                    if (connected) path.lineTo(x, y) else path.moveTo(x, y)
                    connected = true
                }
                if (clipEdge != 0) edgeBar(clipX0, clipX1 + gapWidth, clipInk, clipEdge > 0)
                drawPath(path, ink, style = Stroke(1.2.dp.toPx()))
                for (peak in markers) {
                    drawCircle(Color.White, 3.dp.toPx(),
                        Offset(scale.xForTime((peak.timeNs - t0) / 1_000_000_000.0).toFloat(),
                            scale.yForValue(peak.value, heightPx).toFloat()))
                }
            }
            val timeText = if (shownSeconds < recordingSeconds - 1e-9)
                "Showing 0 to ${"%.2f".format(java.util.Locale.US, shownSeconds)} s of " +
                    "${"%.2f".format(java.util.Locale.US, recordingSeconds)} s"
            else
                "Visible time 0.00 to ${"%.2f".format(java.util.Locale.US, shownSeconds)} s"
            Text("$timeText; visible voltage ${"%.2f".format(java.util.Locale.US, -visibleLimit)} to "
                + "+${"%.2f".format(java.util.Locale.US, visibleLimit)} mV, 0 mV centred.",
                color = Color(0xFFC5D0DA), style = MaterialTheme.typography.bodySmall)
            if (clipped) {
                Text("Voltage clipped: some samples within the visible time exceed the visible band and are hidden at the plot edge. The trace is not rescaled. " +
                    "White bar: trace beyond the axis, cut at the edge.",
                    color = warning, style = MaterialTheme.typography.bodySmall)
                Text("${visibility.outOfBand} of ${visibility.inBand + visibility.outOfBand} valid samples in the visible time are outside the band.",
                    color = warning, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Separate box so the pulse and rulers stay clear of and visibly apart from the traces. */
@Composable
private fun CalibrationReference(calibration: Calibration) {
    Text("Calibration reference — drawn with the same mapping as the traces",
        color = Color(0xFFC5D0DA), style = MaterialTheme.typography.titleMedium)
    val density = LocalDensity.current
    val scale = calibration.scale
    // Box height is derived from the pulse height in pixels (1 mV at the chosen
    // gain) plus fixed room for a small top margin and a ruler row below.
    val pulsePx = scale.pixelsPerMv // pixels for exactly 1 mV
    val topRoomPx = 6f
    val rulerRowPx = 28f
    val boxHeight = with(density) { (pulsePx + topRoomPx + rulerRowPx).toFloat().toDp() }
    Column {
        Text("pulse 1 mV × 200 ms", color = warning, style = MaterialTheme.typography.bodySmall)
        Canvas(Modifier.fillMaxWidth().height(boxHeight).clipToBounds().background(Color(0xFF0E1E2C))) {
            drawRect(Color(0xFF3A5068), Offset.Zero, Size(size.width, size.height), style = Stroke(1.dp.toPx()))
            // Rectangular reference pulse: 1 mV by 200 ms, baseline above the ruler row.
            val baseY = topRoomPx + pulsePx.toFloat()
            val topY = topRoomPx
            val x0 = 14f
            val x1 = x0 + scale.xForTime(0.2).toFloat()
            drawLine(warning, Offset(x0, baseY), Offset(x0, topY), 2.dp.toPx())
            drawLine(warning, Offset(x0, topY), Offset(x1, topY), 2.dp.toPx())
            drawLine(warning, Offset(x1, topY), Offset(x1, baseY), 2.dp.toPx())
            // Horizontal time ruler: one calibrated grid step, with end ticks.
            val rulerY = baseY + rulerRowPx / 2f
            val rx0 = 14f
            val rx1 = rx0 + scale.xForTime(calibration.gridStepSeconds).toFloat()
            drawLine(warning, Offset(rx0, rulerY), Offset(rx1, rulerY), 2.dp.toPx())
            drawLine(warning, Offset(rx0, rulerY - 5f), Offset(rx0, rulerY + 5f), 2.dp.toPx())
            drawLine(warning, Offset(rx1, rulerY - 5f), Offset(rx1, rulerY + 5f), 2.dp.toPx())
            // Vertical voltage ruler: one calibrated grid step, right of the pulse.
            val vx = size.width - 18f
            val vy0 = baseY
            val vy1 = baseY - (calibration.gridStepMv * pulsePx).toFloat()
            drawLine(warning, Offset(vx, vy0), Offset(vx, vy1), 2.dp.toPx())
            drawLine(warning, Offset(vx - 5f, vy0), Offset(vx + 5f, vy0), 2.dp.toPx())
            drawLine(warning, Offset(vx - 5f, vy1), Offset(vx + 5f, vy1), 2.dp.toPx())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("time ruler ${pretty(calibration.gridStepSeconds)} s",
                color = warning, style = MaterialTheme.typography.bodySmall)
            Text("voltage ruler ${pretty(calibration.gridStepMv)} mV",
                color = warning, style = MaterialTheme.typography.bodySmall)
        }
    }
    Text("Rulers show calibrated pixel lengths only. They do not measure the physical screen.",
        color = Color(0xFFC5D0DA), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun FilterTable(signal: FilterProfile, reference: List<GeneratedSample>,
    raw: List<GeneratedSample>, mains: Int, selected: Int, choose: (Int) -> Unit) {
    // Decided by isValidFrequency, not by the signal name: at 50 Hz a notch at
    // 50 or 60 Hz is not a valid frequency, so those rows cannot be built.
    val notchUsable = isValidFrequency(signal.rate, mains.toDouble())
    val results = remember(signal, reference, raw, mains) {
        (0..7).map { i ->
            if (i and 2 != 0 && !notchUsable) null
            else measureFilter(signal.rate, signal.stages(i, mains.toDouble()), reference, raw)
        }
    }
    Text("Compare with the original synthetic signal", style = MaterialTheme.typography.titleMedium)
    Text("RMS in ${signal.unit} across ${results.firstNotNullOfOrNull { it?.count } ?: 0} valid samples. Tap a row to apply it.",
        style = MaterialTheme.typography.bodySmall)
    val noiseWord = if (signal.mainsFrequencies.isEmpty()) "interference" else "hum"
    Text("Total compares filtered input with the original. Change measures the filter alone on the original. Noise measures remaining injected drift and $noiseWord.",
        style = MaterialTheme.typography.bodySmall)
    val names = listOf("Bypass", "HP", "Notch", "HP + N", "LP", "HP + LP", "N + LP", "HP + N + LP")
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Text("Filters", Modifier.weight(1.6f))
        for (heading in listOf("Total", "Change", "Noise")) Text(heading, Modifier.weight(1f))
    }
    results.forEachIndexed { i, result ->
        val active = selected == i
        // Rows needing an unusable notch are never clickable and never measured.
        val invalid = result == null && i and 2 != 0 && !notchUsable
        Row(Modifier.fillMaxWidth().background(if (active) Color(0xFF184039) else Color(0xFF0A1420))
            .then(if (invalid) Modifier else Modifier.clickable { choose(i) })
            .heightIn(min = 48.dp).padding(horizontal = 8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(names[i], Modifier.weight(1.6f), color = if (active) accent else Color.White,
                style = MaterialTheme.typography.labelMedium)
            for (value in listOf(result?.total, result?.distortion, result?.residual)) {
                Text(if (invalid) "invalid"
                    else value?.let { "%.4f".format(java.util.Locale.US, it) } ?: "n/a",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Text("N = notch. Startup and gap restarts count. The columns do not add together.",
        style = MaterialTheme.typography.bodySmall)
}
