package dev.sweepwave.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.geometry.VertexOp
import dev.sweepwave.poc.session.Attachment
import dev.sweepwave.poc.session.DrawLease
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.time.NS_PER_SECOND
import java.util.Locale

/** Main-thread reference renderer. Core frame ownership is limited to onDraw. */
class WaveformView(context: Context, private val session: ReplaySession, private val renderEnabled:Boolean=true, private val forceRedraw:Boolean=false, private val traceStyle:TraceStyle=TraceStyle.REFERENCE, private val showGrid:Boolean=true, private val showTrace:Boolean=true, private val gridBackend:String="reference", timingName:String?=null, private val profileEnabled:Boolean=false) : View(context) {
    private var token: Attachment? = null
    private var mode = ViewMode.SWEEP
    private var configured = false
    private val scene=WaveformScene(session,resources.displayMetrics.density,traceStyle,profileEnabled,showGrid,showTrace,gridBackend)
    private val metrics=timingName?.let{DrawMetrics(it)}
    private var seenVersion = -1L
    private var seenFilters: Map<String, List<FilterStage>>? = null
    private val poll = object:Runnable {
        override fun run() {
            if(!isAttachedToWindow)return
            val version=session.presentationVersion
            if(renderEnabled && windowVisibility==VISIBLE && (forceRedraw || version!=seenVersion)) {
                seenVersion=version
                invalidate()
            }
            // A filter change alters the pleth range; reconfigure without a resize.
            val filters=session.displayFilters
            if(filters!==seenFilters) { seenFilters=filters; configureForSize() }
            postDelayed(this,if(forceRedraw)100 else 25)
        }
    }
    init {
        contentDescription = "Three synthetic educational waveforms: ECG, pleth and respiration"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    fun setMode(value: ViewMode) {
        if (mode != value) { mode = value; configureForSize(); invalidate() }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        seenFilters=session.displayFilters
        configureForSize()
        seenVersion=-1L
        removeCallbacks(poll)
        if(renderEnabled)post(poll)
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(poll)
        scene.clear()
        token?.let { session.detach(it) }
        token = null; configured = false
        super.onDetachedFromWindow()
    }
    override fun onSizeChanged(w: Int,h: Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        configureForSize()
    }
    private fun configureForSize() {
        if (!isAttachedToWindow) return
        val views=scene.viewports(width,height,mode)
        if (views == null) {
            token?.let { session.detach(it) }
            token=null
            configured=false
            return
        }
        try {
            val a=token
            if(a==null) { token=session.attach(views);configured=true }
            else configured=session.configure(a,views)
        } catch(_:IllegalStateException) { configured=false }
          catch(_:IllegalArgumentException) { configured=false }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawColor(scene.backgroundColor)
        val a=token
        if(renderEnabled && configured && a!=null) {
            session.acquire(a)?.use { lease ->
                if(metrics!=null)metrics.draw(this,lease){scene.drawChannels(canvas,lease)}
                else scene.drawChannels(canvas,lease)
            }
        }
        canvas.restoreToCount(save)
        // Only a changed publication requests a new draw.
    }

}

/** One renderer per host. Mutable paint and geometry buffers never cross rendering threads. */
internal class WaveformScene(
    private val session: ReplaySession,
    density: Float,
    private val traceStyle: TraceStyle,
    private val profileEnabled: Boolean,
    private val showGrid: Boolean = true,
    private val showTrace: Boolean = true,
    private val gridBackend: String = "reference",
    private val profileTag: String = "SweepUIProfile"
) {
    private val staticGrid = StaticGrid()
    fun clear() = staticGrid.clear()
    private var profFrames=0L
    private var profTotal=0L
    private var profLabelsGrid=0L
    private val painters = session.plan.channels.map { c ->
        val count = c.timeline.rate.ceilSamples(6*NS_PER_SECOND).toInt()+3
        WaveformPainter(4*count+4,traceStyle,profileEnabled)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val backgroundColor = Color.rgb(16, 25, 36)
    private val colors = intArrayOf(Color.rgb(92, 228, 171), Color.rgb(102, 197, 250), Color.rgb(249, 197, 107))
    private val defaultLabelHeight = (26 * density).toInt().coerceAtLeast(20)
    private var labelHeight = defaultLabelHeight
    private val gap = (8 * density).toInt().coerceAtLeast(4)
    // Prepared once: no per-frame allocations beyond what lease.span returns.
    private val spanColors = SampleQuality.entries.map { SpanStyle.color(it) }.toIntArray()
    private val spanFills = spanColors.map { Color.argb(77, Color.red(it), Color.green(it), Color.blue(it)) }.toIntArray()
    private val spanLabels = SampleQuality.entries.map { SpanStyle.label(it) }.toTypedArray()
    private val spanPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barHeight = (4 * density).toInt().coerceAtLeast(3).toFloat()
    private val rateText = session.plan.channels.map { c ->
        val r = c.timeline.rate
        if (r.numerator % r.denominator == 0L) "${r.numerator / r.denominator}"
        else String.format(Locale.US, "%.2f", r.numerator.toDouble() / r.denominator)
            .trimEnd('0').trimEnd('.')
    }
    fun viewports(width:Int, height:Int, mode:ViewMode): Map<String,Viewport>? {
        val w=width-2*gap
        val count = session.plan.channels.size
        val row = (height - gap * (count + 1)) / count
        // Reserve trace space in dense layouts. Recompute on each resize.
        labelHeight = minOf(defaultLabelHeight, (row / 2).coerceAtLeast(16))
        val h = row - labelHeight
        // The 300 ms sweep erase band must occupy at least one pixel of the 6 s window.
        if (w !in 2..4096 || h !in 1..4096 || (mode == ViewMode.SWEEP && w < 20)) {
            return null
        }
        return session.plan.channels.associate { c ->
            val (lo,hi)=when(c.kind) {
                SignalKind.ECG -> -0.5 to 1.3
                // High-pass centres the pleth on zero; the symmetric range keeps the lower half visible at the same span.
                SignalKind.PLETH -> if (session.displayFilters[c.id].orEmpty().any { it.response == Response.HIGH_PASS }) -0.6 to 0.6 else 0.0 to 1.2
                SignalKind.IMPEDANCE_RESP -> -1.0 to 1.0
            }
            c.id to Viewport(mode,w,h,6*NS_PER_SECOND,lo,hi,
                if(mode==ViewMode.SWEEP) 300_000_000L else 0)
        }
    }
    fun drawChannels(canvas:Canvas,lease:DrawLease) {
        val start=if(profileEnabled)System.nanoTime() else 0L
        val status=session.status()
        val rowHeight=lease.meta(0).viewport.height+labelHeight
        for(i in 0 until lease.channels()) {
            val channelStart=if(profileEnabled)System.nanoTime() else 0L
            val m=lease.meta(i)
            val top=gap+i*(rowHeight+gap)
            val c=session.plan.channels.first{it.id==m.channelId}
            val color=colors[i%colors.size]
            paint.style=Paint.Style.FILL;paint.isAntiAlias=true
            paint.color=color
            paint.textSize=labelHeight*0.62f
            val availability=status.channels.firstOrNull{it.id==c.id}?.availability?.name?.replace('_',' ') ?: "WAITING"
            val filtered=if(session.displayFilters[c.id].isNullOrEmpty())"" else "  •  FILTERED VIEW"
            canvas.drawText("${c.id.uppercase()}  •  ${c.unit ?: "a.u."}  •  ${rateText[i]} Hz  •  $availability$filtered",gap.toFloat(),top+labelHeight*0.72f,paint)
            canvas.save()
            canvas.translate(gap.toFloat(),(top+labelHeight).toFloat())
            canvas.clipRect(0f,0f,m.viewport.width.toFloat(),m.viewport.height.toFloat())
            paint.color=Color.rgb(39,53,67);paint.strokeWidth=1f
            val embeddedGrid = showTrace && traceStyle == TraceStyle.OPAQUE_TILES &&
                m.viewport.mode == ViewMode.SWEEP && SweepTileCache.fits(m.viewport.width,m.viewport.height)
            if(showGrid && !embeddedGrid && gridBackend!="reference") {
                staticGrid.draw(canvas,m.viewport.width,m.viewport.height,backgroundColor,gridBackend=="cached")
            } else if(showGrid && !embeddedGrid) { for(j in 0..4) {
                val y=m.viewport.height*j/4f
                canvas.drawLine(0f,y,m.viewport.width.toFloat(),y,paint)
            }
            for(j in 0..6) {
                val x=m.viewport.width*j/6f
                canvas.drawLine(x,0f,x,m.viewport.height.toFloat(),paint)
            }
            }
            if(profileEnabled)profLabelsGrid+=System.nanoTime()-channelStart
            if(showTrace)painters[i].draw(canvas,lease,i,paint,color,backgroundColor,showGrid)
            if(showTrace)drawSpans(canvas,lease,i,m.viewport.width,m.viewport.height)
            if(showTrace)drawClips(canvas,lease,i,m.viewport.width,m.viewport.height)
            canvas.restore()
        }
        if(profileEnabled){
            profFrames++;profTotal+=System.nanoTime()-start
            if(profFrames%100L==0L){
                if (traceStyle.tiled) android.util.Log.i("SweepTiles",
                    "frames=$profFrames refreshed=" + painters.sumOf { it.tilesRefreshed } +
                        " reused=" + painters.sumOf { it.tilesReused })
                val p=painters.map{it.profile()}
                android.util.Log.i(profileTag,"frames=$profFrames totalNs=$profTotal labelsGridNs=$profLabelsGrid copies=${p.sumOf{it.copies}} copyNs=${p.sumOf{it.copyNs}} reduceNs=${p.sumOf{it.reduceNs}} maskNs=${p.sumOf{it.maskNs}} traceSubmitNs=${p.sumOf{it.traceNs}} overlayNs=${p.sumOf{it.overlayNs}}")
            }
        }
    }

    /** Translucent band, top bar and label over each not-VALID run; over the trace, inside the plot. */
    private fun drawSpans(canvas:Canvas,lease:DrawLease,channel:Int,width:Int,height:Int) {
        val n=lease.spanCount(channel)
        if(n==0)return
        val p=spanPaint
        // The band label follows the label height at every draw.
        p.textSize=labelHeight*0.44f
        val w=width.toFloat();val h=height.toFloat()
        for(k in 0 until n) {
            val sp=lease.span(channel,k)
            var x0=sp.x0.coerceIn(0f,w)
            var x1=sp.x1.coerceIn(0f,w)
            if(x1-x0<1f)x1=x0+1f
            if(x1>w){x1=w;if(x1-x0<1f)x0=x1-1f}
            p.color=spanFills[sp.kind.ordinal]
            canvas.drawRect(x0,0f,x1,h,p)
            p.color=spanColors[sp.kind.ordinal]
            canvas.drawRect(x0,0f,x1,barHeight,p)
            val text=spanLabels[sp.kind.ordinal]
            p.color=Color.rgb(236,242,248)
            if(p.measureText(text)+8f<=x1-x0)canvas.drawText(text,x0+4f,barHeight+p.textSize,p)
        }
    }

    /** Solid bar on the axis edge over each run of drawn samples cut there; over the bands.
     * Not part of WaveformPainter: pixel comparisons use the painter alone. */
    private fun drawClips(canvas:Canvas,lease:DrawLease,channel:Int,width:Int,height:Int) {
        val n=lease.clipCount(channel)
        if(n==0)return
        val p=spanPaint
        p.color=SpanStyle.CLIP
        val w=width.toFloat();val h=height.toFloat()
        for(k in 0 until n) {
            val c=lease.clip(channel,k)
            var x0=c.x0;var x1=c.x1
            // At least 6 px, centred on the run, kept inside the plot.
            if(x1-x0<6f) {
                val mid=(x0+x1)*0.5f
                x0=mid-3f;x1=mid+3f
            }
            if(x0<0f){x1-=x0;x0=0f}
            if(x1>w){x0-=x1-w;x1=w;if(x0<0f)x0=0f}
            val y=if(c.above)0f else h-barHeight
            canvas.drawRect(x0,y,x1,y+barHeight,p)
        }
    }
}

/** Exact erase mask is painted after stroke rasterization, before distinct overlays. */
enum class TraceStyle(val aa:Boolean,val stroke:Float,val tiled:Boolean=false,val envelope:Boolean=false,val fastMask:Boolean=false,val pairedCopy:Boolean=false,val reduced:Boolean=false) {
    REFERENCE(true,1.8f), NO_AA(false,1.8f), HAIRLINE(true,0f), HAIRLINE_NO_AA(false,0f), TILED_REFERENCE(true,1.8f,true), TILED_HAIRLINE(false,0f,true), ENVELOPE_HAIRLINE(false,0f,false,true), RANGE_HAIRLINE(false,0f,fastMask=true), LOSSLESS_HAIRLINE(false,0f,fastMask=true,pairedCopy=true),
    PAIRED_AA(true,1.8f,fastMask=true,pairedCopy=true),
    OPAQUE_TILES(true,1.8f,tiled=true,fastMask=true,pairedCopy=true),
    REDUCED_AA(true,1.8f,fastMask=true,pairedCopy=true,reduced=true)
}
data class PainterProfile(val copies:Long,val copyNs:Long,val reduceNs:Long,val maskNs:Long,val traceNs:Long,val overlayNs:Long)
class WaveformPainter(vertexCapacity:Int,private val traceStyle:TraceStyle=TraceStyle.REFERENCE,private val profileEnabled:Boolean=false) {
    private var copies=0L
    private var copyNs=0L
    private var reduceNs=0L
    private var maskNs=0L
    private var traceNs=0L
    private var overlayNs=0L
    fun profile()=PainterProfile(copies,copyNs,reduceNs,maskNs,traceNs,overlayNs)
    private fun stamp()=if(profileEnabled)System.nanoTime() else 0L
    private val lines=FloatArray(vertexCapacity*4)
    private val points=FloatArray(vertexCapacity*2)
    private val tiles=if(traceStyle.tiled)SweepTileCache(lines.size,points.size) else null
    private val erase=IntArray(4)
    private var eraseCount=0
    private var lineCount=0
    private var pointCount=0
    private var identity:dev.sweepwave.poc.geometry.FrameIdentity?=null
    val tilesRefreshed get() = tiles?.refreshed ?: 0L
    val tilesReused get() = tiles?.reused ?: 0L

    fun draw(canvas:Canvas,lease:DrawLease,channel:Int,paint:Paint,color:Int,background:Int,grid:Boolean=false) {
        val m=lease.meta(channel)
        val changed=identity!=m.identity
        if(changed) {
            val t0=stamp()
            val counts=if(traceStyle.pairedCopy)lease.copyPrimitivesPaired(channel,lines,points) else lease.copyPrimitives(channel,lines,points)
            val t1=stamp()
            lineCount=when {
                traceStyle.envelope -> dev.sweepwave.poc.geometry.PixelEnvelope.reduceInPlace(lines,counts.first,m.viewport.width)
                traceStyle.reduced -> dev.sweepwave.poc.geometry.LineReducer.reduceInPlace(lines,counts.first)
                else -> counts.first
            }
            pointCount=counts.second
            val t2=stamp()
            if(profileEnabled){copies++;copyNs+=t1-t0;reduceNs+=t2-t1}
            if(traceStyle.envelope && m.identity.commit%5_000_000_000L==0L)
                android.util.Log.i("SweepEnvelope","channel=${m.channelId} commit=${m.identity.commit} width=${m.viewport.width} original=${counts.first/4} reduced=${lineCount/4}")
            if(profileEnabled && traceStyle.reduced && m.identity.commit%5_000_000_000L==0L)
                android.util.Log.i("SweepReduce","channel=${m.channelId} commit=${m.identity.commit} width=${m.viewport.width} original=${counts.first/4} reduced=${lineCount/4}")
            val maskStart=stamp()
            eraseCount=0
            if(traceStyle.fastMask)eraseCount=m.viewport.erasedRanges(m.watermarkNs,erase)
            else {
            var col=0
            while(col<m.viewport.width) {
                if(!lease.erased(channel,col)){col++;continue}
                val start=col
                do {col++} while(col<m.viewport.width && lease.erased(channel,col))
                check(eraseCount+2<=erase.size)
                erase[eraseCount++]=start;erase[eraseCount++]=col
            }
            }
            if(profileEnabled)maskNs+=System.nanoTime()-maskStart
            identity=m.identity
        }
        val traceStart=stamp()
        paint.isAntiAlias=traceStyle.aa;paint.color=color;paint.style=Paint.Style.FILL;paint.strokeWidth=traceStyle.stroke
        val cached=m.viewport.mode==ViewMode.SWEEP && tiles?.draw(canvas,m.viewport.width,m.viewport.height,
            lines,lineCount,points,pointCount,color,traceStyle.aa,traceStyle.stroke,changed,
            if(traceStyle==TraceStyle.OPAQUE_TILES) background else null, grid)==true
        if(!cached) {
            if(lineCount>0)canvas.drawLines(lines,0,lineCount,paint)
            if(pointCount>0){paint.strokeCap=Paint.Cap.ROUND;paint.strokeWidth=3f;canvas.drawPoints(points,0,pointCount,paint);paint.strokeCap=Paint.Cap.BUTT}
        }
        val overlayStart=stamp()
        if(profileEnabled)traceNs+=overlayStart-traceStart
        paint.isAntiAlias=false;paint.color=background
        for(i in 0 until eraseCount step 2)
            canvas.drawRect(erase[i].toFloat(),0f,erase[i+1].toFloat(),m.viewport.height.toFloat(),paint)
        paint.color=Color.rgb(132,149,166);paint.strokeWidth=1f
        m.headX?.let {canvas.drawLine(it,0f,it,m.viewport.height.toFloat(),paint)}
        paint.color=Color.rgb(255,170,85);paint.strokeWidth=2f
        m.finalMissingX?.let {canvas.drawLine(it,0f,it,8f,paint)}
        paint.isAntiAlias=true
        if(profileEnabled)overlayNs+=System.nanoTime()-overlayStart
    }
}