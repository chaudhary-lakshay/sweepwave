package io.github.chaudharylakshay.sweepwave

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Monitor-style sweep waveform surface .
 *
 * Pure render sink: a data source appends (sweep-x ms, value) points into a [TraceBuffer]
 * and calls [renderTrace] from its ticker thread. Drawing uses lockHardwareCanvas (GPU-composited)
 * on the CALLER's thread — the main thread only handles layout/lifecycle. The erase-bar gap is
 * in the data itself (front trim keeps the retained span below one window), so a full
 * clear+polyline redraw per call reproduces the classic monitor look exactly.
 */
class SweepView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    companion object {
        /** Left inset (dp) so the trace starts at the ECG reference line, not the card border. */
        const val START_GUTTER_DP = 15f

        /** Pure x→px mapping: data x=0 → gutterPx, x=windowMs → width. Unit-testable. */
        @JvmStatic
        fun mapX(xMs: Double, windowMs: Double, widthPx: Float, gutterPx: Float): Float {
            if (windowMs <= 0.0 || widthPx <= gutterPx) return gutterPx
            return gutterPx + ((xMs / windowMs) * (widthPx - gutterPx)).toFloat()
        }

        /** Pure y→px mapping: yMax → 0, yMin → heightPx. */
        @JvmStatic
        fun mapY(v: Double, yMin: Double, yMax: Double, heightPx: Float): Float {
            val span = yMax - yMin
            if (span <= 0.0) return heightPx / 2f
            return ((yMax - v) / span * heightPx).toFloat()
        }
    }

    @Volatile var windowMs: Double = 10_000.0
    @Volatile var yMin: Double = -1.0
    @Volatile var yMax: Double = 1.0
    @Volatile var strokeColor: Int = Color.WHITE
    @Volatile var strokeWidthPx: Float = 3f
    /** Canvas clear color; taken from android:background when it is a ColorDrawable. */
    @Volatile var clearColor: Int = Color.BLACK

    @Volatile private var surfaceReady = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    // Reused snapshot arrays — grown on demand, zero steady-state allocation.
    private var snapX = FloatArray(0)
    private var snapY = FloatArray(0)

    init {
        context.obtainStyledAttributes(attrs, R.styleable.SweepView, defStyleAttr, 0).run {
            try {
                strokeColor = getColor(R.styleable.SweepView_sweepStrokeColor, strokeColor)
                strokeWidthPx = getDimension(R.styleable.SweepView_sweepStrokeWidth, strokeWidthPx)
                windowMs = getInt(R.styleable.SweepView_sweepWindowMs, windowMs.toInt()).toDouble()
                yMin = getFloat(R.styleable.SweepView_sweepYMin, yMin.toFloat()).toDouble()
                yMax = getFloat(R.styleable.SweepView_sweepYMax, yMax.toFloat()).toDouble()
            } finally {
                recycle()
            }
        }
        (background as? ColorDrawable)?.let { clearColor = it.color }
        // A background on a SurfaceView is drawn in the WINDOW layer, over the punched hole —
        // it would fully hide the surface. Capture its color for the canvas clear, then drop it.
        background = null
        // The View layer never draws — the Surface carries all pixels.
        setWillNotDraw(true)
        holder.addCallback(this)
    }

    fun setRange(range: AmplitudeRange) {
        yMin = range.min
        yMax = range.max
    }

    /**
     * Copy [buffer] under [lock], then draw without it. Safe from any thread; no-ops until the
     * surface exists. The lock is held only for the array copy, never across the draw.
     */
    fun renderTrace(buffer: TraceBuffer, lock: Any) {
        if (!surfaceReady) return
        val n: Int
        synchronized(lock) {
            if (snapX.size < buffer.size) {
                var cap = if (snapX.isEmpty()) 1024 else snapX.size
                while (cap < buffer.size) cap *= 2
                snapX = FloatArray(cap)
                snapY = FloatArray(cap)
            }
            n = buffer.copyOut(snapX, snapY)
        }
        drawSnapshot(n)
    }

    /** Blank the surface (detach / reset). */
    fun clearTrace() {
        if (surfaceReady) drawSnapshot(0)
    }

    private fun drawSnapshot(n: Int) {
        val h = holder
        val canvas: Canvas = (try { h.lockHardwareCanvas() } catch (_: Exception) { null })
            ?: (try { h.lockCanvas() } catch (_: Exception) { null })
            ?: return
        try {
            canvas.drawColor(clearColor)
            if (n > 1) {
                val w = canvas.width.toFloat()
                val ht = canvas.height.toFloat()
                val gutterPx = START_GUTTER_DP * resources.displayMetrics.density
                val win = windowMs
                val lo = yMin
                val hi = yMax
                paint.color = strokeColor
                paint.strokeWidth = strokeWidthPx
                path.rewind()
                var penDown = false
                for (i in 0 until n) {
                    val y = snapY[i]
                    if (y.isNaN()) {
                        penDown = false
                        continue
                    }
                    val px = mapX(snapX[i].toDouble(), win, w, gutterPx)
                    val py = mapY(y.toDouble(), lo, hi, ht)
                    if (penDown) path.lineTo(px, py) else { path.moveTo(px, py); penDown = true }
                }
                canvas.drawPath(path, paint)
            }
        } finally {
            try { h.unlockCanvasAndPost(canvas) } catch (_: Exception) {}
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        clearTrace()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }
}
