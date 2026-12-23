package dev.sweepwave.demo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.android.WaveformPainter
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.time.*
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicLong

/** Local benchmark-only software Canvas raster probe, not clinical validation. */
object RasterProbe {
    private const val TAG="SweepRaster"
    private const val W=397
    private const val H=151
    private val bg=Color.rgb(16,25,36)
    private val fg=Color.rgb(92,228,171)
    private val sec=NS_PER_SECOND
    private fun waitUntil(test:()->Boolean) {
        val end=System.nanoTime()+3*sec
        while(!test()) { check(System.nanoTime()<end){"timeout"};Thread.sleep(2) }
    }
    private fun oracle(m:FrameMeta,x:Int):Boolean {
        val v=m.viewport
        if(v.mode!=ViewMode.SWEEP || m.watermarkNs<0)return false
        val w=BigInteger.valueOf(v.width.toLong())
        val t=BigInteger.valueOf(v.durationNs)
        val h=BigInteger.valueOf(Math.floorMod(m.watermarkNs-v.originNs,v.durationNs))
        val two=w*BigInteger.TWO
        val r=(BigInteger.valueOf(2L*x+1)*t-two*h).mod(two*t)
        return r.signum()>0 && r<=two*BigInteger.valueOf(v.eraseNs)
    }
    private fun reference(c:Canvas,l:DrawLease,style:TraceStyle) {
        val m=l.meta(0)
        val lines=FloatArray(m.size*4)
        val points=FloatArray(m.size*2)
        val (n,p)=l.copyPrimitives(0,lines,points)
        val paint=Paint().apply { color=fg;isAntiAlias=style.aa;strokeWidth=style.stroke }
        if(n>0)c.drawLines(lines,0,n,paint)
        if(p>0){paint.strokeCap=Paint.Cap.ROUND;paint.strokeWidth=3f;c.drawPoints(points,0,p,paint);paint.strokeCap=Paint.Cap.BUTT}
        paint.isAntiAlias=false;paint.color=bg
        for(x in 0 until W)if(oracle(m,x))c.drawRect(x.toFloat(),0f,x+1f,H.toFloat(),paint)
        paint.color=Color.rgb(132,149,166);paint.strokeWidth=1f
        m.headX?.let{c.drawLine(it,0f,it,H.toFloat(),paint)}
        paint.color=Color.rgb(255,170,85);paint.strokeWidth=2f
        m.finalMissingX?.let{c.drawLine(it,0f,it,8f,paint)}
    }
    fun run(cursor:Boolean=false):String {
        val clock=AtomicLong()
        val c=RegularChannel("test",SignalKind.ECG,"mV",RegularTimeline(SampleRate(100),0,801))
        val s=ReplaySession(ReplayPlan(listOf(c)),MonotonicClock{clock.get()},17,
            (20L..23L).map{Fault("test",it,FaultKind.DROP)},cursorPlanner=cursor)
        val baseline=if(cursor)ReplaySession(ReplayPlan(listOf(c)),MonotonicClock{clock.get()},17,
            (20L..23L).map{Fault("test",it,FaultKind.DROP)}) else null
        val styles=listOf(TraceStyle.REFERENCE,TraceStyle.HAIRLINE_NO_AA,TraceStyle.RANGE_HAIRLINE,TraceStyle.LOSSLESS_HAIRLINE,TraceStyle.PAIRED_AA)
        val painters=styles.associateWith{WaveformPainter(2000,it)}
        val a=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888)
        val b=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888)
        val actual=IntArray(W*H);val expected=IntArray(W*H)
        var frames=0;var erased=0;var gapChecks=0;var wrapChecks=0;var gridChecks=0;var gridPixels=0L
        val gridProbe=dev.sweepwave.android.GridRasterProbe()
        val tiled = WaveformPainter(2000,TraceStyle.OPAQUE_TILES)
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=Color.rgb(39,53,67)
            strokeWidth=1f
        }
        try {
            val vp=Viewport(ViewMode.SWEEP,W,H,4*sec,-1.0,1.3,300_000_000)
            val token=s.attach(mapOf(c.id to vp))
            val baselineToken=baseline?.attach(mapOf(c.id to vp))
            check(s.submit(Control.START).await(3000)==Outcome.APPLIED)
            if(baseline!=null)check(baseline.submit(Control.START).await(3000)==Outcome.APPLIED)
            val targets=listOf(2_700_000_000L,3_900_000_000L,4_000_000_000L,4_100_000_000L,5_800_000_000L,7_900_000_000L,8_000_000_000L)
            for(target in targets) {
                val time=target+500_000_000
                while(clock.get()<time) {
                    val n=minOf(time,clock.get()+100_000_000)
                    clock.set(n);waitUntil{s.status().frontierNs>=n && (baseline==null || baseline.status().frontierNs>=n)}
                }
                var lease:DrawLease?=null
                waitUntil {
                    val l=s.acquire(token)?:return@waitUntil false
                    if(l.meta(0).watermarkNs==target){lease=l;true}else{l.close();false}
                }
                lease!!.use { l ->
                    var referenceLease:DrawLease?=null
                    if(baseline!=null)waitUntil {
                        val other=baseline.acquire(checkNotNull(baselineToken))?:return@waitUntil false
                        if(other.meta(0).watermarkNs==target){referenceLease=other;true}else{other.close();false}
                    }
                    try {
                    val m=l.meta(0)
                    // Reuse one cache across wraps and the gap. The reference never sees tiles.
                    a.eraseColor(bg)
                    b.eraseColor(bg)
                    val expectedCanvas = Canvas(b)
                    for (j in 0..4) {
                        val y = H*j/4f
                        expectedCanvas.drawLine(0f,y,W.toFloat(),y,gridPaint)
                    }
                    for (j in 0..6) {
                        val x = W*j/6f
                        expectedCanvas.drawLine(x,0f,x,H.toFloat(),gridPaint)
                    }
                    reference(expectedCanvas,referenceLease ?: l,TraceStyle.REFERENCE)
                    tiled.draw(Canvas(a),l,0,Paint(),fg,bg,grid=true)
                    a.getPixels(actual,0,W,0,0,W,H)
                    b.getPixels(expected,0,W,0,0,W,H)
                    val differences = actual.indices.count { actual[it] != expected[it] }
                    check(differences == 0) { "tile differences=$differences t=$target first=" +
                        actual.indices.first { actual[it] != expected[it] } }
                    // Repeat the same lease without a grid, then restore it. Both transitions
                    // must invalidate the backing even though the frame identity is unchanged.
                    a.eraseColor(bg)
                    tiled.draw(Canvas(a),l,0,Paint(),fg,bg,grid=false)
                    b.eraseColor(bg)
                    reference(Canvas(b),referenceLease ?: l,TraceStyle.REFERENCE)
                    a.getPixels(actual,0,W,0,0,W,H)
                    b.getPixels(expected,0,W,0,0,W,H)
                    check(actual.contentEquals(expected)) { "grid toggle mismatch at $target" }
                    tiled.draw(Canvas(a),l,0,Paint(),fg,bg,grid=true)
                    val before = tiled.tilesRefreshed
                    a.eraseColor(bg)
                    tiled.draw(Canvas(a),l,0,Paint(),fg,bg,grid=true)
                    check(tiled.tilesRefreshed == before) { "unchanged tiles rebuilt" }
                    a.getPixels(actual,0,W,0,0,W,H)
                    b.eraseColor(bg)
                    for (j in 0..4) {
                        val y = H*j/4f
                        expectedCanvas.drawLine(0f,y,W.toFloat(),y,gridPaint)
                    }
                    for (j in 0..6) {
                        val x = W*j/6f
                        expectedCanvas.drawLine(x,0f,x,H.toFloat(),gridPaint)
                    }
                    reference(expectedCanvas,referenceLease ?: l,TraceStyle.REFERENCE)
                    b.getPixels(expected,0,W,0,0,W,H)
                    check(actual.contentEquals(expected)) { "cached redraw mismatch at $target" }
                    for(style in styles) {
                        a.eraseColor(bg);b.eraseColor(bg)
                        painters.getValue(style).draw(Canvas(a),l,0,Paint(),fg,bg)
                        reference(Canvas(b),referenceLease?:l,style)
                        a.getPixels(actual,0,W,0,0,W,H);b.getPixels(expected,0,W,0,0,W,H)
                        val diff=actual.indices.count{actual[it]!=expected[it]}
                        check(diff==0){"${style.name} W=$target raster differences=$diff"}
                        for(x in 0 until W) {
                            check(l.erased(0,x)==oracle(m,x)){"mask disagreement x=$x"}
                            if(oracle(m,x) && kotlin.math.abs(x+0.5f-(m.headX?:-100f))>3f) {
                                for(y in 0 until H)check(actual[y*W+x]==bg){"erase residue $x,$y"}
                                erased++
                            }
                        }
                        if(target==5_800_000_000L) {
                            // Four dropped normal chunks occupy 2.20..2.63s;
                            // 2.30..2.50s is safely inside the gap and visible window.
                            for(x in 230..245)for(y in 0 until H)
                                check(actual[y*W+x]==bg){"trace bridged missing interval $x,$y"}
                            gapChecks++
                        }
                        if(target in 3_900_000_000L..4_100_000_000L)wrapChecks++
                        gridPixels+=gridProbe.compare(l,style);gridChecks++
                        frames++
                    }
                    }finally{referenceLease?.close()}
                }
            }
            check(tiled.tilesRefreshed > 0 && tiled.tilesReused > 0) { "tile reuse not exercised" }
            Log.i(TAG,"opaque comparisons=7 refreshed=" + tiled.tilesRefreshed + " reused=" + tiled.tilesReused)
            return "PASS frames=$frames cursor=$cursor erasedColumns=$erased gapChecks=$gapChecks wrapChecks=$wrapChecks gridChecks=$gridChecks gridPixels=$gridPixels opaque=7 reused=" + tiled.tilesReused
        } finally {
            gridProbe.clear();a.recycle();b.recycle()
            try{check(s.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)}
            finally{if(baseline!=null)check(baseline.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)}
        }
    }
}
