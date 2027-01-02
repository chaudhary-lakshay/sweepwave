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
import dev.sweepwave.poc.signal.FilterProfile
import dev.sweepwave.poc.signal.FilterStage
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
            val ink=inkCheck(null)
            val inkI=" interference:"+inkCheck(ReplayScenario.INTERFERENCE.artifacts)
            return "PASS frames=$frames cursor=$cursor erasedColumns=$erased gapChecks=$gapChecks wrapChecks=$wrapChecks gridChecks=$gridChecks gridPixels=$gridPixels opaque=7 reused=" + tiled.tilesReused + ink + inkI
        } finally {
            gridProbe.clear();a.recycle();b.recycle()
            try{check(s.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)}
            finally{if(baseline!=null)check(baseline.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)}
        }
    }

    /** Per-column ink counters shared by inkCheck and labInk. */
    private class InkCounts {
        var compared=0;var weak=0;var topDiff=0;var over1=0;var maxRows=0
        var strong=0;var unmatched=0;var presenceDiff=0
    }

    /**
     * The column rules of inkCheck, unchanged: two pictures, per-column first and last
     * strong pixel, head columns within 3 px skipped. fatal turns an ink presence
     * difference into check(), false counts it instead.
     */
    private fun inkCompare(a:Bitmap,b:Bitmap,reduced:WaveformPainter,paired:WaveformPainter,
                           l:DrawLease,channel:Int,w:Int,h:Int,counts:InkCounts,fatal:Boolean) {
        val px=IntArray(w*h);val qx=IntArray(w*h)
        val m=l.meta(channel)
        a.eraseColor(bg);b.eraseColor(bg)
        reduced.draw(Canvas(a),l,channel,Paint(),fg,bg)
        paired.draw(Canvas(b),l,channel,Paint(),fg,bg)
        a.getPixels(px,0,w,0,0,w,h);b.getPixels(qx,0,w,0,0,w,h)
        fun dist(p:Int,q:Int)=kotlin.math.abs(Color.red(p)-Color.red(q))+
            kotlin.math.abs(Color.green(p)-Color.green(q))+kotlin.math.abs(Color.blue(p)-Color.blue(q))
        val half=dist(fg,bg)/2
        val rRows=IntArray(h);val pRows=IntArray(h)
        fun hasStrong(other:IntArray,w:Int,h:Int,x:Int,y:Int):Boolean {
            for(dy in -1..1)for(dx in -1..1) {
                val yy=y+dy;val xx=x+dx
                if(xx>=0 && xx<w && yy>=0 && yy<h && dist(other[yy*w+xx],bg)>=half)return true
            }
            return false
        }
        for(x in 0 until w) {
            if(kotlin.math.abs(x+0.5f-(m.headX?:-100f))<=3f)continue
            var anyReduced=false;var anyPaired=false
            var rTop=-1;var rBot=-1;var pTop=-1;var pBot=-1
            var rn=0;var pn=0
            for(y in 0 until h) {
                val dr=dist(px[y*w+x],bg);val dp=dist(qx[y*w+x],bg)
                if(dr>0)anyReduced=true
                if(dp>0)anyPaired=true
                if(dr>=half){if(rTop<0)rTop=y;rBot=y;rRows[rn++]=y;counts.strong++}
                if(dp>=half){if(pTop<0)pTop=y;pBot=y;pRows[pn++]=y;counts.strong++}
            }
            if(anyReduced!=anyPaired) {
                if(fatal)check(false){"ink presence x=$x watermark=${m.watermarkNs}"}
                counts.presenceDiff++
            }
            // Counted, not fatal: a strong pixel must have a strong neighbour in the other picture.
            for(k in 0 until rn)if(!hasStrong(qx,w,h,x,rRows[k]))counts.unmatched++
            for(k in 0 until pn)if(!hasStrong(px,w,h,x,pRows[k]))counts.unmatched++
            if(rTop>=0 && pTop>=0) {
                val dt=maxOf(kotlin.math.abs(rTop-pTop),kotlin.math.abs(rBot-pBot))
                if(dt==1)counts.topDiff++
                if(dt>1) {
                    counts.over1++
                    if(dt>counts.maxRows)counts.maxRows=dt
                    Log.i(TAG,"ink rows x=$x watermark=${m.watermarkNs} mode=${m.viewport.mode} reduced=$rTop..$rBot paired=$pTop..$pBot")
                }
            } else if(rTop>=0 || pTop>=0) counts.weak++
            counts.compared++
        }
    }

    /** Ink of REDUCED_AA against PAIRED_AA on a dense clipped ECG, sweep and scroll, in software. */
    private fun inkCheck(artifacts: SyntheticArtifacts?): String {
        val iw=1134; val ih=75
        val clock=AtomicLong()
        val c=RegularChannel("ink",SignalKind.ECG,"mV",RegularTimeline(SampleRate(1000),0,9001))
        // 100 ms chunks at 1,000 Hz: DROP at ordinals 50..52 (~5.0-5.3 s), INVALID at 80 (~8.0 s).
        val faults=listOf(Fault("ink",50L,FaultKind.DROP),Fault("ink",51L,FaultKind.DROP),
            Fault("ink",52L,FaultKind.DROP),Fault("ink",80L,FaultKind.INVALID,sampleCount=100))
        val s=ReplaySession(ReplayPlan(listOf(c)),MonotonicClock{clock.get()},17,faults,artifacts=artifacts)
        val a=Bitmap.createBitmap(iw,ih,Bitmap.Config.ARGB_8888)
        val b=Bitmap.createBitmap(iw,ih,Bitmap.Config.ARGB_8888)
        val reduced=WaveformPainter(40000,TraceStyle.REDUCED_AA)
        val paired=WaveformPainter(40000,TraceStyle.PAIRED_AA)
        val counts=InkCounts()
        // Clock in 100 ms steps as run() does; the watermark lags the frontier by 500 ms.
        fun drive(watermark: Long) {
            val time=watermark+500_000_000L
            while(clock.get()<time) {
                val n=minOf(time,clock.get()+100_000_000L)
                clock.set(n);waitUntil{s.status().frontierNs>=n}
            }
        }
        val token=s.attach(mapOf(c.id to Viewport(ViewMode.SWEEP,iw,ih,6*sec,-0.5,0.9,300_000_000L)))
        // Acquire the frame whose viewport mode and watermark both match; close others.
        fun frameAt(mode: ViewMode, watermark: Long): DrawLease {
            var lease: DrawLease?=null
            waitUntil{
                val l=s.acquire(token)?:return@waitUntil false
                if(l.meta(0).watermarkNs==watermark && l.meta(0).viewport.mode==mode){lease=l;true}else{l.close();false}
            }
            return lease!!
        }
        try {
            check(s.submit(Control.START).await(3000)==Outcome.APPLIED)
            drive(5_800_000_000L)
            frameAt(ViewMode.SWEEP,5_800_000_000L).use{inkCompare(a,b,reduced,paired,it,0,iw,ih,counts,true)}
            drive(8_500_000_000L)
            frameAt(ViewMode.SWEEP,8_500_000_000L).use{inkCompare(a,b,reduced,paired,it,0,iw,ih,counts,true)}
            check(s.configure(token,mapOf(c.id to Viewport(ViewMode.SCROLL,iw,ih,6*sec,-0.5,0.9))))
            // Configure republishes a frame for the same watermark by itself; no drive needed.
            frameAt(ViewMode.SCROLL,8_500_000_000L).use{inkCompare(a,b,reduced,paired,it,0,iw,ih,counts,true)}
        } finally {
            a.recycle();b.recycle()
            check(s.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)
        }
        return " ink=${counts.compared} weak=${counts.weak} topBottomDiff=${counts.topDiff} over1=${counts.over1} maxRows=${counts.maxRows} strong=${counts.strong} unmatched=${counts.unmatched}"
    }

    /**
     * Candidate A of docs/rendering-integrity.md: the real Lab plan in software,
     * REDUCED_AA against REFERENCE, plain painters, no spans, no marks.
     * Ink presence differences are counted, not fatal.
     */
    private fun labInk():String {
        val iw=1134
        fun labChannel(id:String,kind:SignalKind,unit:String,rate:Long)=
            RegularChannel(id,kind,unit,RegularTimeline(SampleRate(rate),0,rate*120+1))
        val plan=ReplayPlan(listOf(labChannel("ECG",SignalKind.ECG,"mV",360),
            labChannel("Pleth",SignalKind.PLETH,"a.u.",125),
            labChannel("Resp",SignalKind.IMPEDANCE_RESP,"a.u.",50)))
        // MainActivity.filtersFor with mask 1: high-pass on every channel that allows it.
        fun highPass():Map<String,List<FilterStage>> = plan.channels.associate { c ->
            val p=FilterProfile.entries.first { it.id == c.id }
            c.id to p.stages(1 and p.usableMask(50.0),50.0)
        }
        val cases=listOf(Triple("NORMAL",ReplayScenario.NORMAL,false),
            Triple("MIXED",ReplayScenario.MIXED,false),
            Triple("INTERFERENCE",ReplayScenario.INTERFERENCE,false),
            Triple("INTERFERENCE-HP",ReplayScenario.INTERFERENCE,true))
        var total=InkCounts()
        for((name,scenario,hp) in cases)
            for(ih in listOf(292,279))
                for(mode in listOf(ViewMode.SWEEP,ViewMode.SCROLL)) {
                    val clock=AtomicLong()
                    val s=ReplaySession(plan,MonotonicClock{clock.get()},17,
                        scenario.faults(plan),artifacts=scenario.artifacts)
                    val a=Bitmap.createBitmap(iw,ih,Bitmap.Config.ARGB_8888)
                    val b=Bitmap.createBitmap(iw,ih,Bitmap.Config.ARGB_8888)
                    // One painter per channel: a painter keeps the lines of its last frame identity.
                    val reduced=List(3){WaveformPainter(40000,TraceStyle.REDUCED_AA)}
                    val reference=List(3){WaveformPainter(40000,TraceStyle.REFERENCE)}
                    // Lab ranges as WaveformView; PLETH centres on zero with the high-pass.
                    fun ranges(kind:SignalKind)=when(kind) {
                        SignalKind.ECG -> -0.5 to 1.3
                        SignalKind.PLETH -> if(hp)-0.6 to 0.6 else 0.0 to 1.2
                        SignalKind.IMPEDANCE_RESP -> -1.0 to 1.0
                    }
                    val token=s.attach(plan.channels.associate { c ->
                        val (lo,hi)=ranges(c.kind)
                        c.id to Viewport(mode,iw,ih,6*sec,lo,hi,
                            if(mode==ViewMode.SWEEP)300_000_000L else 0L)
                    })
                    // One counter set per channel, for one log line per channel.
                    val counts=Array(3){InkCounts()}
                    try {
                        check(s.submit(Control.START).await(3000)==Outcome.APPLIED)
                        if(hp)check(s.setDisplayFilters(highPass()).await(3000)==Outcome.APPLIED)
                        fun drive(watermark: Long) {
                            val time=watermark+500_000_000L
                            while(clock.get()<time) {
                                val n=minOf(time,clock.get()+100_000_000L)
                                clock.set(n);waitUntil{s.status().frontierNs>=n}
                            }
                        }
                        var wm=8_000_000_000L
                        while(wm<=14_000_000_000L) {
                            drive(wm)
                            var lease:DrawLease?=null
                            waitUntil{
                                val l=s.acquire(token)?:return@waitUntil false
                                if(l.meta(0).watermarkNs==wm && l.meta(0).viewport.mode==mode){lease=l;true}else{l.close();false}
                            }
                            lease!!.use{l->for(ch in 0 until 3)inkCompare(a,b,reduced[ch],reference[ch],l,ch,iw,ih,counts[ch],false)}
                            wm+=500_000_000L
                        }
                    } finally {
                        a.recycle();b.recycle()
                        check(s.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)
                    }
                    for(ch in plan.channels.indices) {
                        val k=counts[ch]
                        Log.i(TAG,"lab $name mode=$mode h=$ih ch=${plan.channels[ch].id} compared=${k.compared} over1=${k.over1} maxRows=${k.maxRows} presenceDiff=${k.presenceDiff} unmatched=${k.unmatched}")
                        total.over1+=k.over1;total.presenceDiff+=k.presenceDiff
                        total.unmatched+=k.unmatched;total.compared+=k.compared
                    }
                }
        val summary="LAB over1=${total.over1} presenceDiff=${total.presenceDiff} unmatched=${total.unmatched} compared=${total.compared}"
        Log.i(TAG,summary)
        return summary
    }

    /** Entry point of the hardware probe part "rasterlab". */
    fun runLab():String = labInk()
}