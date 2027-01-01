package dev.sweepwave.demo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathEffect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import dev.sweepwave.ecg.CentreMark
import dev.sweepwave.ecg.Coverage
import dev.sweepwave.ecg.CrossCheck
import dev.sweepwave.ecg.DemoStrip
import dev.sweepwave.ecg.Interval
import dev.sweepwave.ecg.IntervalLine
import dev.sweepwave.ecg.Shown
import dev.sweepwave.ecg.StripGeometry
import dev.sweepwave.ecg.SweepCycles
import dev.sweepwave.ecg.TraceLines
import dev.sweepwave.ecg.Wave
import dev.sweepwave.ecg.WaveRegion
import dev.sweepwave.ecg.coverageText
import dev.sweepwave.ecg.lastSampleNs
import dev.sweepwave.ecg.lineLevel
import dev.sweepwave.ecg.lineY
import dev.sweepwave.ecg.traceLines
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.store.TraceSnapshot

/** The annotation demo screen, drawn in onDraw on the UI thread. RESEARCH ONLY,
 * NOT FOR DIAGNOSIS. Rows top to bottom: coverage band, the trace with light
 * region fills and "no samples" bands, the model row, the reference row (only
 * with a reference, "reference (LUDB)"), a time axis of whole record seconds.
 * All x values come from StripGeometry; erased sweep columns are clipped out of
 * EVERY row. The trace is identical with annotations on and off. No Paint or
 * Path is allocated in onDraw; body time is recorded in a preallocated
 * LongArray of 20000 while measuring is on, counting overflow. In SWEEP mode each
 * cycle's trace is drawn once into a cached ALPHA_8 bitmap. Selected interval
 * lines, when any, are drawn last in the upper padding of the trace row. */
class EcgAnnotationView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    // Inputs, set by the activity.
    var strip: DemoStrip? = null
    var mode: ViewMode = ViewMode.SWEEP
    var durationNs: Long = 10_000_000_000L
    var playheadNs: Long = 0L
    var runActive = true
    var positionNs = 0L
    var shown: Shown = Shown(emptyList(), emptyList())
    var bandTexts: Map<Int, String> = emptyMap()
    var centreMarks: List<CentreMark> = emptyList()
    var selectedLines: List<IntervalLine> = emptyList()
    var onRegionTap: ((WaveRegion?, Long?) -> Unit)? = null
    var measuring = false
    val drawNs = LongArray(20_000)
    var drawCount = 0
        private set
    var drawOverflow = 0
        private set
    private var lastViewport: Viewport? = null
    private var lastWatermark = 0L
    private val eraseScratch = IntArray(4)
    private val path = Path()
    private val density = resources.displayMetrics.density
    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.rgb(20, 20, 20) }
    private val cyclePaint = Paint().apply { color = Color.rgb(20, 20, 20) } // ALPHA_8 cycle bitmaps take the colour of this paint.
    private val bandPaint = Paint().apply { color = Color.argb(110, 150, 150, 150) }
    private val missingText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(70, 70, 70); textSize = 10f * density }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 30, 30); textSize = 11f * density }
    private val smallText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 30, 30); textSize = 9f * density }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = Color.rgb(90, 90, 90) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = Color.rgb(60, 60, 60) }
    private val fillOnly = Paint()
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dash: PathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
    private val coverageColors = mapOf(Coverage.NOT_COVERED to Color.rgb(205, 205, 205), Coverage.PENDING to Color.rgb(255, 238, 150),
        Coverage.ANALYSED to Color.rgb(160, 220, 160), Coverage.REJECTED to Color.rgb(245, 190, 130),
        Coverage.FAILED to Color.rgb(240, 150, 150), Coverage.LATE to Color.rgb(205, 170, 230))
    private val waveColors = mapOf(Wave.P to Color.rgb(60, 110, 220), Wave.QRS to Color.rgb(200, 40, 40), Wave.T to Color.rgb(30, 150, 60))
    private val waveFills = mapOf(Wave.P to Color.argb(40, 60, 110, 220), Wave.QRS to Color.argb(40, 200, 40, 40), Wave.T to Color.argb(40, 30, 150, 60))
    // One cached scroll plan by (watermark, duration, size); one SweepCycles by shape.
    private var cachedScroll: TraceLines? = null
    private var cachedKey: Pair<Long, Viewport>? = null
    private var cachedSnapshot: TraceSnapshot? = null
    private var cycles: SweepCycles? = null
    private var cyclesKey: Viewport? = null
    private var cyclesSnapshot: TraceSnapshot? = null
    // Up to two cycle bitmaps (current and previous), keyed by cycle; no recycle() (the render thread may still hold them).
    private val cycleBitmaps = HashMap<Long, Bitmap>()
    private var bitmapKey: Viewport? = null
    private var bitmapSnapshot: TraceSnapshot? = null

    init { setBackgroundColor(Color.WHITE) } // The theme is dark and all colours here are made for white.

    private fun fillPaint(color: Int): Paint { fillOnly.color = color; return fillOnly }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val vp = lastViewport ?: return false
            onRegionTap?.invoke(StripGeometry.regionAt(shown.regions, vp, lastWatermark, event.x.toDouble(), (12f * density).toDouble()),
                StripGeometry.timeAt(vp, lastWatermark, event.x.toDouble()))
        }
        return true
    }
    override fun onDraw(canvas: Canvas) {
        val t0 = System.nanoTime()
        try { drawBody(canvas) } finally {
            if (measuring) { if (drawCount < drawNs.size) drawNs[drawCount++] = System.nanoTime() - t0 else drawOverflow++ }
        }
    }

    private fun drawBody(canvas: Canvas) {
        val s = strip ?: return
        val w = width; val h = height
        if (w < 24 || h < 40) return
        // Row layout; identical with annotations on and off.
        val traceH = (h * 0.6f).toInt().coerceAtLeast(1)
        val rowH = ((h - traceH) / 4f).toInt().coerceAtLeast(1)
        val traceTop = rowH; val traceBot = traceTop + traceH
        val refTop = traceBot + rowH; val refBot = refTop + rowH
        val vp = try {
            Viewport(mode, w, traceH, durationNs, s.minMv, s.maxMv, eraseNs = if (mode == ViewMode.SWEEP) durationNs / 20 else 0L)
        } catch (_: IllegalArgumentException) {
            return // A shape that cannot be planned draws nothing.
        }
        lastViewport = vp
        val watermark = when {
            mode == ViewMode.SWEEP -> minOf(playheadNs, s.endNs)
            runActive -> maxOf(playheadNs, 0L)
            else -> positionNs + durationNs
        }
        lastWatermark = watermark
        val eraseN = vp.erasedRanges(watermark, eraseScratch)
        canvas.save()
        var i = 0
        while (i < eraseN) { canvas.clipOutRect(eraseScratch[i], 0, eraseScratch[i + 1], h); i += 2 }
        drawCoverage(canvas, vp, watermark, 0, traceTop)
        canvas.save(); canvas.translate(0f, traceTop.toFloat())
        drawTraceRow(canvas, s, vp, watermark, traceH)
        canvas.restore()
        drawModelRow(canvas, vp, watermark, traceBot, refTop)
        if (s.reference.isNotEmpty()) drawReferenceRow(canvas, s, vp, watermark, refTop, refBot)
        drawAxis(canvas, vp, watermark, s.endNs, refBot)
        drawCentreMarks(canvas, vp, watermark, refBot)
        canvas.restore()
        if (shown.coverage.isNotEmpty()) { // Outside the erase clip, so that the row names stay readable.
            canvas.drawText(if (s.reference.isEmpty()) "model output (no reference, not validated)" else "model output", 4f, traceBot + textPaint.textSize, textPaint)
            if (s.reference.isNotEmpty()) canvas.drawText("reference (LUDB)", 4f, refTop + textPaint.textSize, textPaint)
        }
    }

    private fun drawCoverage(canvas: Canvas, vp: Viewport, watermark: Long, top: Int, bot: Int) {
        for (span in shown.coverage) {
            val label = span.window?.let { bandTexts[it] }
            // Half-open span: spans(fromNs, toNs - 1); 1 px minimum width; text clipped to its span.
            // A band text is drawn only when it fully fits its piece (4 px spare);
            // a cut number is a wrong number, so a piece too narrow falls back
            // to the clipped coverageText, as spans without a band text always do.
            for (sp in StripGeometry.spans(vp, watermark, span.fromNs, span.toNs - 1)) {
                val x0 = maxOf(0f, sp.x0.toFloat()); val x1 = maxOf(x0 + 1f, sp.x1.toFloat())
                canvas.drawRect(x0, top.toFloat(), x1, bot.toFloat(), fillPaint(coverageColors.getValue(span.state)))
                canvas.save(); canvas.clipRect(x0, top.toFloat(), x1, bot.toFloat())
                val text = if (label != null && textPaint.measureText(label) + 4f <= x1 - x0) label else coverageText(span)
                canvas.drawText(text, x0 + 2f, (top + bot + textPaint.textSize) / 2f, textPaint)
                canvas.restore()
            }
        }
    }

    private fun drawTraceRow(canvas: Canvas, s: DemoStrip, vp: Viewport, watermark: Long, traceH: Int) {
        for (r in shown.regions) { // Light region fills behind the trace.
            for (sp in StripGeometry.spans(vp, watermark, r.onsetNs, r.offsetNs)) {
                val x0 = maxOf(0f, sp.x0.toFloat())
                canvas.drawRect(x0, 0f, maxOf(x0 + 1f, sp.x1.toFloat()), traceH.toFloat(), fillPaint(waveFills.getValue(r.wave)))
            }
        }
        for (b in s.missing) { // "No samples" bands, always visible.
            for (sp in StripGeometry.spans(vp, watermark, b.fromNs, b.toNs - 1)) {
                val x0 = maxOf(0f, sp.x0.toFloat()); val x1 = maxOf(x0 + 1f, sp.x1.toFloat())
                canvas.drawRect(x0, 0f, x1, traceH.toFloat(), bandPaint)
                canvas.drawText("no samples", x0 + 2f, 12f * density, missingText) // May be wider than a short gap.
            }
        }
        val last = lastSampleNs(s.snapshot, watermark)
        if (mode == ViewMode.SWEEP) {
            val d = durationNs
            var k = maxOf(0L, Math.floorDiv(vp.lowerTime(watermark), d))
            while (k * d <= watermark) {
                var tHi = minOf((k + 1) * d, watermark)
                if (last != null) tHi = minOf(tHi, last)
                // From the oldest visible time, or the previous cycle shows under the new one, to lastSampleNs.
                val tLo = maxOf(k * d, vp.lowerTime(watermark))
                if (tHi >= tLo) {
                    canvas.save()
                    canvas.clipRect(((tLo - k * d).toDouble() * width / d).toFloat(), 0f, ((tHi - k * d).toDouble() * width / d).toFloat(), traceH.toFloat())
                    canvas.drawBitmap(cycleBitmap(k, vp), 0f, 0f, cyclePaint)
                    canvas.restore()
                }
                k++
            }
        } else {
            drawLines(canvas, scrollLines(vp, watermark))
        }
        drawIntervalLines(canvas, vp, watermark, traceH) // Last, over the trace; nothing when the list is empty.
    }

    // The selected interval lines in the padding above the largest sample: the trace row keeps it free,
    // traceH * (maxMv - largest) / (maxMv - minMv) = traceH / 12 because DemoStrip widens by 10 % per side.
    private fun drawIntervalLines(canvas: Canvas, vp: Viewport, watermark: Long, traceH: Int) {
        if (selectedLines.isEmpty()) return
        val padding = traceH / 12f
        val half = 1.5f * density // A tick of 3 * density px height, kept inside the padding.
        for (line in selectedLines) {
            linePaint.color = when (line.interval) { // PR and QT share a level.
                Interval.PR -> waveColors.getValue(Wave.P)
                Interval.QT -> waveColors.getValue(Wave.T)
                Interval.QRS -> waveColors.getValue(Wave.QRS)
                Interval.CENTRE -> Color.rgb(60, 60, 60)
            }
            val y = lineY(lineLevel(line.interval), padding)
            for (sp in StripGeometry.spans(vp, watermark, line.fromNs, line.toNs)) {
                val x0 = sp.x0.toFloat().coerceIn(0f, width.toFloat())
                val x1 = sp.x1.toFloat().coerceIn(0f, width.toFloat())
                canvas.drawLine(x0, y, x1, y, linePaint)
                if (sp.startVisible) canvas.drawLine(x0, (y - half).coerceAtLeast(0f), x0, (y + half).coerceAtMost(padding), linePaint)
                if (sp.endVisible) canvas.drawLine(x1, (y - half).coerceAtLeast(0f), x1, (y + half).coerceAtMost(padding), linePaint)
            }
        }
    }

    private fun drawLines(canvas: Canvas, tl: TraceLines) {
        canvas.drawLines(tl.lines, tracePaint)
        canvas.drawPoints(tl.points, tracePaint)
    }

    private fun drawModelRow(canvas: Canvas, vp: Viewport, watermark: Long, top: Int, bot: Int) {
        for (r in shown.regions) {
            for (sp in StripGeometry.spans(vp, watermark, r.onsetNs, r.offsetNs)) {
                regionBox(canvas, sp.x0, sp.x1, top, bot, r.wave, r.uncertain, r.check == CrossCheck.NOT_CROSS_CHECKED,
                    r.cutStart || !sp.startVisible, r.cutEnd || !sp.endVisible)
            }
        }
    }

    private fun drawReferenceRow(canvas: Canvas, s: DemoStrip, vp: Viewport, watermark: Long, top: Int, bot: Int) {
        if (shown.coverage.isEmpty()) return // Annotations off.
        for (rw in s.reference) {
            for (sp in StripGeometry.spans(vp, watermark, rw.onsetNs, rw.offsetNs)) {
                regionBox(canvas, sp.x0, sp.x1, top, bot, rw.wave, uncertain = false, thin = false, skipLeft = !sp.startVisible, skipRight = !sp.endVisible)
            }
        }
    }

    // One region box. Colour is never the only sign: the letter is always drawn,
    // agreed a solid outline, not cross-checked thin, uncertain dashed with a
    // "?". A cut end has no vertical edge; under 1 px is drawn 1 px wide.
    private fun regionBox(canvas: Canvas, x0: Double, x1: Double, top: Int, bot: Int, wave: Wave,
                          uncertain: Boolean, thin: Boolean, skipLeft: Boolean, skipRight: Boolean) {
        val l = maxOf(0.0, x0)
        val r = maxOf(l + 1.0, x1).coerceAtMost(width.toDouble())
        if (r <= l) return
        val tf = top + textPaint.textSize * 1.4f // Room for the row name.
        val bf = bot - 3f
        boxPaint.strokeWidth = if (uncertain || !thin) 3f else 1.5f
        boxPaint.color = waveColors.getValue(wave)
        boxPaint.pathEffect = if (uncertain) dash else null
        path.reset()
        path.moveTo(l.toFloat(), tf); path.lineTo(r.toFloat(), tf)
        path.moveTo(l.toFloat(), bf); path.lineTo(r.toFloat(), bf)
        if (!skipRight) { path.moveTo(r.toFloat(), tf); path.lineTo(r.toFloat(), bf) }
        if (!skipLeft) { path.moveTo(l.toFloat(), tf); path.lineTo(l.toFloat(), bf) }
        canvas.drawPath(path, boxPaint)
        val letter = wave.name + if (uncertain) "?" else ""
        val tw = textPaint.measureText(letter)
        // One height per wave, because a name can be wider than its box and reach the next one.
        val y = tf + (bf - tf) * (wave.ordinal + 1) / (Wave.entries.size + 1) + textPaint.textSize / 3f
        canvas.drawText(letter, (((l + r) / 2.0).toFloat() - tw / 2f).coerceIn(0f, maxOf(0f, width - tw)), y, textPaint)
    }

    private fun drawAxis(canvas: Canvas, vp: Viewport, watermark: Long, endNs: Long, top: Int) {
        var sec = 0L
        while (sec <= endNs / 1_000_000_000L) {
            val x = StripGeometry.xOf(vp, watermark, sec * 1_000_000_000L)
            if (x != null && x >= 0.0 && x <= width) {
                canvas.drawLine(x.toFloat(), top.toFloat(), x.toFloat(), top + 6f, axisPaint)
                val label = "$sec s"
                if (textPaint.measureText(label) < vp.width - x) canvas.drawText(label, (x + 2).toFloat(), top + 6f + smallText.textSize, smallText)
            }
            sec++
        }
    }

    // The measured centre values in the axis row under the second labels,
    // centred between the two QRS middles. Only when the interval is one
    // piece with both ends visible and the text is at least 4 px narrower
    // than the span; inside the erase clip of drawBody. No allocation here
    // beyond what spans() already does.
    private fun drawCentreMarks(canvas: Canvas, vp: Viewport, watermark: Long, top: Int) {
        if (centreMarks.isEmpty()) return
        val y = top + 6f + 2.3f * smallText.textSize
        for (m in centreMarks) {
            val sp = StripGeometry.spans(vp, watermark, m.fromNs, m.toNs)
            if (sp.size != 1) continue
            val s = sp[0]
            if (!s.startVisible || !s.endVisible) continue
            val tw = smallText.measureText(m.text)
            if (s.x1 - s.x0 - tw < 4f) continue
            canvas.drawText(m.text, ((s.x0 + s.x1) / 2.0).toFloat() - tw / 2f, y, smallText)
        }
    }

    // The viewport is the key: it holds width, height, duration and range. The snapshot object (===) must match too.
    private fun scrollLines(vp: Viewport, watermark: Long): TraceLines {
        val key = Pair(watermark, vp)
        val cached = cachedScroll
        val snapshot = strip!!.snapshot
        if (cached != null && cachedKey == key && cachedSnapshot === snapshot) return cached
        return traceLines(snapshot, watermark, vp).also { cachedScroll = it; cachedKey = key; cachedSnapshot = snapshot }
    }

    private fun cyclesFor(vp: Viewport): SweepCycles {
        val cached = cycles
        val snapshot = strip!!.snapshot
        if (cached != null && cyclesKey == vp && cyclesSnapshot === snapshot) return cached
        return SweepCycles(snapshot, vp).also { cycles = it; cyclesKey = vp; cyclesSnapshot = snapshot }
    }

    // One ALPHA_8 bitmap per visible sweep cycle, drawn once and reused. Kept only for k-1..k+1;
    // cleared when the viewport or the snapshot object changes.
    private fun cycleBitmap(k: Long, vp: Viewport): Bitmap {
        val snapshot = strip!!.snapshot
        if (bitmapKey != vp) { cycleBitmaps.clear(); bitmapKey = vp }
        if (bitmapSnapshot !== snapshot) { cycleBitmaps.clear(); bitmapSnapshot = snapshot }
        cycleBitmaps[k]?.let { return it }
        val bits = Bitmap.createBitmap(vp.width, vp.height, Bitmap.Config.ALPHA_8)
        drawLines(Canvas(bits), cyclesFor(vp).cycle(k))
        val it = cycleBitmaps.keys.iterator()
        while (it.hasNext()) { val key = it.next(); if (key < k - 1 || key > k + 1) it.remove() }
        cycleBitmaps[k] = bits
        return bits
    }
}
