package dev.sweepwave.demo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import androidx.annotation.RequiresApi
import dev.sweepwave.android.TraceStyle
import dev.sweepwave.android.WaveformPainter
import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.LineReducer
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.geometry.Viewport
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.signal.FilterProfile
import dev.sweepwave.poc.source.GeneratedSample
import dev.sweepwave.poc.source.ReplayScenario
import dev.sweepwave.poc.source.SyntheticArtifacts
import dev.sweepwave.poc.time.*
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Local benchmark-only comparison of hardware and software drawing off screen, not clinical validation. */
@RequiresApi(29)
object HardwareProbe {
    private const val TAG="SweepHw"
    private const val W=1134
    private const val ROW_GAP=10
    // Plot width of the Filters screen on the test tablet, portrait.
    private const val FILTER_W=1147
    private val bg=Color.rgb(16,25,36)
    private val colors=intArrayOf(Color.rgb(92,228,171),Color.rgb(102,197,250),Color.rgb(249,197,107))
    private val filtBg=Color.rgb(7,18,27)
    private val filtTrace=Color.rgb(104,225,180)

    private fun dist(p:Int,b:Int)=abs(Color.red(p)-Color.red(b))+
        abs(Color.green(p)-Color.green(b))+abs(Color.blue(p)-Color.blue(b))
    private fun waitUntil(test:()->Boolean) {
        val end=System.nanoTime()+3*NS_PER_SECOND
        while(!test()) { check(System.nanoTime()<end){"timeout"};Thread.sleep(2) }
    }
    // Watermarks from 8.5 s in 0.1 s steps.
    private fun marks(count:Int)=List(count){8_500_000_000L+it*100_000_000L}
    private fun channel(id:String,kind:SignalKind,hz:Long)=RegularChannel(
        id,kind,if(kind==SignalKind.ECG)"mV" else "a.u.",RegularTimeline(SampleRate(hz),0,hz*120+1))
    private fun plan(channels:List<RegularChannel>)=ReplayPlan(channels,channels.size>3)

    /** A hardware picture without any screen. API 29 renderer objects only. */
    private class Offscreen(private val w:Int,private val h:Int) {
        private val reader=ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2,
            HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN)
        private val node=RenderNode("probe")
        private val renderer=HardwareRenderer()
        init {
            node.setPosition(0,0,w,h)
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(node)
            renderer.isOpaque=true
        }
        fun render(draw:(Canvas)->Unit,dest:IntArray) {
            // Drop pending frames so a later acquire can only return a new one.
            var old=reader.acquireLatestImage()
            while(old!=null){old.close();old=reader.acquireLatestImage()}
            val c=node.beginRecording(w,h)
            try{draw(c)}finally{node.endRecording()}
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            val end=System.nanoTime()+3_000_000_000L
            var image:android.media.Image?=null
            while(image==null) {
                image=reader.acquireLatestImage()
                if(image==null){check(System.nanoTime()<end){"no hardware frame"};Thread.sleep(2)}
            }
            image.use {
                val row=it.planes[0]
                val b=row.buffer
                val rs=row.rowStride
                val ps=row.pixelStride
                for(y in 0 until h) {
                    val base=y*rs
                    for(x in 0 until w) {
                        val k=base+x*ps
                        // Bytes are R, G, B, A.
                        val r=b.get(k).toInt() and 0xFF
                        val g=b.get(k+1).toInt() and 0xFF
                        val bl=b.get(k+2).toInt() and 0xFF
                        val a=b.get(k+3).toInt() and 0xFF
                        dest[y*w+x]=(a shl 24) or (r shl 16) or (g shl 8) or bl
                    }
                }
            }
        }
        fun close(){renderer.destroy();reader.close()}
    }

    /** One replay scene with a fake clock, driven to a requested watermark. */
    private class Scene(val plan:ReplayPlan,artifacts:SyntheticArtifacts?,val rowH:Int,mode:ViewMode) {
        val clock=AtomicLong()
        val session=ReplaySession(plan,MonotonicClock{clock.get()},17,artifacts=artifacts)
        private val token=session.attach(plan.channels.associate { c ->
            val (lo,hi)=when(c.kind) {
                SignalKind.ECG -> -0.5 to 1.3
                SignalKind.PLETH -> 0.0 to 1.2
                SignalKind.IMPEDANCE_RESP -> -1.0 to 1.0
            }
            c.id to Viewport(mode,W,rowH,6*NS_PER_SECOND,lo,hi,
                if(mode==ViewMode.SWEEP) 300_000_000L else 0L)
        })
        init { check(session.submit(Control.START).await(3000)==Outcome.APPLIED) }
        // Clock in 100 ms steps as RasterProbe does; the watermark lags the frontier by 500 ms.
        fun frameAt(watermark:Long):DrawLease {
            val time=watermark+500_000_000
            while(clock.get()<time) {
                val n=minOf(time,clock.get()+100_000_000)
                clock.set(n);waitUntil{session.status().frontierNs>=n}
            }
            var lease:DrawLease?=null
            waitUntil {
                val l=session.acquire(token)?:return@waitUntil false
                if(l.meta(0).watermarkNs==watermark){lease=l;true}else{l.close();false}
            }
            return lease!!
        }
        fun close(){check(session.requestShutdown().await(6000).outcome==CloseOutcome.CLOSED)}
    }

    private class Tally {
        var frames=0
        var segments=0
        var framesWithHoles=0
        var runs=0
        var holeCols=0
        var longest=0
        var extra=0
        var breaks=0
    }

    /** Draws every channel row on both pictures and compares them for one watermark list. */
    private fun compare(name:String,scene:Scene,style:TraceStyle,watermarks:List<Long>):Boolean {
        val channels=scene.plan.channels
        val n=channels.size
        val rowH=scene.rowH
        val h=n*(rowH+ROW_GAP)
        // Capacity as WaveformScene, so neither side can overflow.
        val caps=channels.map { 4*(it.timeline.rate.numerator.toInt()*6+3)+4 }
        val swPainters=channels.indices.map { WaveformPainter(caps[it],style) }
        val hwPainters=channels.indices.map { WaveformPainter(caps[it],style) }
        // Own raw copies of the planned primitives, taken before any reduction.
        val rawLines=channels.indices.map { FloatArray(caps[it]*4) }
        val rawPoints=channels.indices.map { FloatArray(caps[it]*2) }
        val tally=Tally()
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h)
        val hw=IntArray(W*h)
        val paint=Paint()
        fun drawAll(canvas:Canvas,lease:DrawLease,painters:List<WaveformPainter>) {
            for(i in 0 until n) {
                canvas.save()
                canvas.translate(0f,(i*(rowH+ROW_GAP)).toFloat())
                canvas.clipRect(0f,0f,W.toFloat(),rowH.toFloat())
                painters[i].draw(canvas,lease,i,paint,colors[i%colors.size],bg)
                canvas.restore()
            }
        }
        val off=Offscreen(W,h)
        try {
            for(wm in watermarks) {
                scene.frameAt(wm).use { lease ->
                    val segCounts=IntArray(n)
                    for(i in 0 until n) {
                        val (lc,_)=lease.copyPrimitivesPaired(i,rawLines[i],rawPoints[i])
                        segCounts[i]=lc/4
                    }
                    bitmap.eraseColor(bg)
                    drawAll(Canvas(bitmap),lease,swPainters)
                    bitmap.getPixels(sw,0,W,0,0,W,h)
                    off.render({ canvas ->
                        canvas.drawColor(bg)
                        drawAll(canvas,lease,hwPainters)
                    },hw)
                    tally.frames++
                    tally.segments=segCounts.sum()
                    var anyHole=false
                    for(i in 0 until n) {
                        val top=i*(rowH+ROW_GAP)
                        val traceDist=dist(colors[i%colors.size],bg)
                        val half=traceDist/2
                        val tenth=traceDist/10
                        // Prefix of segment indices over all channels drawn before this one.
                        var base=0
                        for(j in 0 until i) base+=segCounts[j]
                        var runStart=-1
                        // x==W with hole=false closes a run reaching the last column.
                        for(x in 0..W) {
                            var swStrong=false
                            var hwInk=false
                            var hwStrong=false
                            if(x<W)for(y in top until top+rowH) {
                                val d=dist(sw[y*W+x],bg)
                                if(d>=half)swStrong=true
                                val e=dist(hw[y*W+x],bg)
                                if(e>tenth)hwInk=true
                                if(e>=half)hwStrong=true
                            }
                            if(hwStrong && !swStrong)tally.extra++
                            val hole=x<W && swStrong && !hwInk
                            if(hole && runStart<0)runStart=x
                            if(!hole && runStart>=0) {
                                val x0=runStart
                                runStart=-1
                                anyHole=true
                                tally.runs++
                                tally.holeCols+=x-x0
                                tally.longest=maxOf(tally.longest,x-x0)
                                // Attribute the run to planned segments with both ends in range.
                                val lo=x0-1
                                val hi=x+1
                                val lines=rawLines[i]
                                var first=-1
                                var last=-1
                                var cnt=0
                                var brk=0
                                var prevEnd=0f
                                var havePrev=false
                                for(j in 0 until segCounts[i]) {
                                    val sx=lines[4*j]
                                    val ex=lines[4*j+2]
                                    if(sx>=lo && sx<=hi && ex>=lo && ex<=hi) {
                                        if(first<0)first=j
                                        last=j
                                        cnt++
                                        if(havePrev && prevEnd!=sx)brk++
                                        prevEnd=ex
                                        havePrev=true
                                    }
                                }
                                tally.breaks+=brk
                                Log.i(TAG,"hole $name wm=$wm ch=$i x=$x0..${x-1} seg=$first..$last n=$cnt global=${base+first}..${base+last} breaks=$brk")
                            }
                        }
                    }
                    if(anyHole)tally.framesWithHoles++
                }
            }
        } finally {
            off.close()
            bitmap.recycle()
        }
        Log.i(TAG,"$name $style frames=${tally.frames} segments=${tally.segments} framesWithHoles=${tally.framesWithHoles} runs=${tally.runs} holeCols=${tally.holeCols} longest=${tally.longest} extra=${tally.extra} plannerBreaks=${tally.breaks}")
        return tally.holeCols>0
    }

    /** One filters-path picture: hardware against software, same hole rule. */
    private fun compareFilters(name:String,path:Path):Boolean {
        val W=FILTER_W
        val h=219
        val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=filtTrace
            strokeWidth=2.0f
            style=Paint.Style.STROKE
            strokeCap=Paint.Cap.BUTT
            strokeJoin=Paint.Join.MITER
        }
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h)
        val hw=IntArray(W*h)
        val traceDist=dist(filtTrace,filtBg)
        val half=traceDist/2
        val tenth=traceDist/10
        val off=Offscreen(W,h)
        var runs=0
        var holeCols=0
        var longest=0
        var extra=0
        try {
            for(rep in 0 until 20) {
                bitmap.eraseColor(filtBg)
                Canvas(bitmap).drawPath(path,paint)
                bitmap.getPixels(sw,0,W,0,0,W,h)
                off.render({ canvas ->
                    canvas.drawColor(filtBg)
                    canvas.drawPath(path,paint)
                },hw)
                var runStart=-1
                // x==W with hole=false closes a run reaching the last column.
                for(x in 0..W) {
                    var swStrong=false
                    var hwInk=false
                    var hwStrong=false
                    if(x<W)for(y in 0 until h) {
                        val d=dist(sw[y*W+x],filtBg)
                        if(d>=half)swStrong=true
                        val e=dist(hw[y*W+x],filtBg)
                        if(e>tenth)hwInk=true
                        if(e>=half)hwStrong=true
                    }
                    if(hwStrong && !swStrong)extra++
                    val hole=x<W && swStrong && !hwInk
                    if(hole && runStart<0)runStart=x
                    if(!hole && runStart>=0) {
                        runs++
                        holeCols+=x-runStart
                        longest=maxOf(longest,x-runStart)
                        Log.i(TAG,"hole $name rep=$rep x=$runStart..${x-1}")
                        runStart=-1
                    }
                }
            }
        } finally {
            off.close()
            bitmap.recycle()
        }
        Log.i(TAG,"$name reps=20 runs=$runs holeCols=$holeCols longest=$longest extra=$extra")
        return holeCols>0
    }

    private fun filterPath(samples:List<GeneratedSample>,
                           pts:MutableList<FloatArray>?=null,w:Int=W):Path {
        // As FilterActivity.Trace draws it without calibration.
        val path=Path()
        var connected=false
        val dx=w.toFloat()/samples.lastIndex
        for((i,sample) in samples.withIndex()) {
            if(sample.quality!=SampleQuality.VALID || !sample.value.isFinite()) {
                connected=false
                continue
            }
            val x=i*dx
            val y=219f*(1.5f-sample.value.toFloat())/2.5f
            if(connected)path.lineTo(x,y) else path.moveTo(x,y)
            if(pts!=null)pts.add(floatArrayOf(x,y))
            connected=true
        }
        return path
    }

    /** Consecutive indices as joined ranges, at most 12 ranges. */
    private fun ranges(idxs:List<Int>):String {
        val sb=StringBuilder()
        var k=0
        var shown=0
        while(k<idxs.size && shown<12) {
            var e=k
            while(e+1<idxs.size && idxs[e+1]==idxs[e]+1)e++
            if(sb.isNotEmpty())sb.append(",")
            sb.append(if(e==k)""+idxs[k] else "${idxs[k]}..${idxs[e]}")
            shown++
            k=e+1
        }
        return sb.toString()
    }

    /** Log text as lines of at most 3,000 characters. */
    private fun logChunked(msg:String,text:String) {
        var s=text
        while(s.isNotEmpty()) {
            val k=minOf(3000-msg.length-1,s.length)
            Log.i(TAG,"$msg ${s.substring(0,k)}")
            s=s.substring(k)
        }
    }

    /** One count case: n plain straight lines in 72 lanes, drawn in 'calls' drawLines calls. */
    private fun lineCase(n:Int,aa:Boolean,width:Float,calls:Int,tag:String) {
        val h=600
        val trace=colors[0]
        val paint=Paint().apply{isAntiAlias=aa}
        paint.strokeWidth=width
        paint.strokeCap=Paint.Cap.BUTT
        val rectPaint=Paint().apply{color=bg;isAntiAlias=false}
        val chunk=n/calls
        fun drawAll(c:Canvas) {
            var from=0
            for(k in 0 until calls) {
                // Equal chunks, the last call takes the rest.
                val m=if(k==calls-1)n-from else chunk
                val pts=FloatArray(4*m)
                for(j in 0 until m) {
                    val i=from+j
                    val x0=(i%1000)*1.1f+4f
                    val y0=((i/1000)*8+4).toFloat()
                    pts[4*j]=x0
                    pts[4*j+1]=y0
                    pts[4*j+2]=(i%1000+1)*1.1f+4f
                    pts[4*j+3]=y0+if(i%2==0)1.0f else -1.0f
                }
                if(tag=="+clip"){c.save();c.clipRect(0f,0f,W.toFloat(),h.toFloat())}
                c.drawLines(pts,paint)
                if(tag=="+clip")c.restore()
                // The background rect goes between two calls only.
                if(tag=="+rect" && k<calls-1)c.drawRect(0f,599f,1f,600f,rectPaint)
                from+=m
            }
        }
        val traceDist=dist(trace,bg)
        val half=traceDist/2
        val tenth=traceDist/10
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h)
        val hw=IntArray(W*h)
        val off=Offscreen(W,h)
        val lostPerRep=IntArray(5)
        var rep0=emptyList<Int>()
        try {
            for(rep in 0 until 5) {
                bitmap.eraseColor(bg)
                drawAll(Canvas(bitmap))
                bitmap.getPixels(sw,0,W,0,0,W,h)
                off.render({c->c.drawColor(bg);drawAll(c)},hw)
                val lost=ArrayList<Int>()
                for(i in 0 until n) {
                    val laneY=(i/1000)*8+4
                    val xa=((i%1000)*1.1f+4f).toInt()
                    val xb=((i%1000+1)*1.1f+4f).toInt()
                    var swStrong=false
                    var hwInk=false
                    // x is positive here, so toInt() is the floor.
                    for(x in xa..xb)for(y in laneY-2..laneY+3) {
                        val p=y*W+x
                        if(dist(sw[p],bg)>=half)swStrong=true
                        if(dist(hw[p],bg)>tenth)hwInk=true
                    }
                    if(swStrong && !hwInk)lost+=i
                }
                lostPerRep[rep]=lost.size
                if(rep==0)rep0=lost
            }
        } finally { off.close(); bitmap.recycle() }
        Log.i(TAG,"line $n/aa=$aa/w=$width/c=$calls$tag lost=${lostPerRep.joinToString(",")} rep0=${ranges(rep0)} equal=${lostPerRep.all{it==lostPerRep[0]}}")
    }

    /** part "count": plain straight lines, no ECG, no session. */
    private fun countCases():String {
        var cases=0
        var failed=0
        fun guarded(name:String,body:()->Unit) {
            cases++
            try{body()}catch(t:Throwable) { failed++;Log.e(TAG,"$name failed",t) }
        }
        for(n in listOf(8000,16000,16384,16385,16896,20000,24000,28000,32000,32767,32768,32769,
                        33000,36000,48000,64000,65536,65537,72000))
            for(calls in listOf(1,12)) guarded("line-$n-c$calls") { lineCase(n,true,1.8f,calls,"") }
        for(n in listOf(36000,72000)) {
            guarded("line-$n-noaa") { lineCase(n,false,1.8f,12,"") }
            guarded("line-$n-w0aa") { lineCase(n,true,0f,12,"") }
            guarded("line-$n-w0") { lineCase(n,false,0f,12,"") }
            guarded("line-$n-rect") { lineCase(n,true,1.8f,12,"+rect") }
            guarded("line-$n-clip") { lineCase(n,true,1.8f,12,"+clip") }
        }
        return "DONE cases=$cases failed=$failed"
    }

    /** part "pleth": pixel and point report for the PLETH filters picture. */
    private fun plethCases():String {
        var cases=0
        var failed=0
        fun guarded(name:String,body:()->Unit) {
            cases++
            try{body()}catch(t:Throwable) { failed++;Log.e(TAG,"$name failed",t) }
        }
        guarded("pleth-filters-50Hz") { plethPart() }
        return "DONE cases=$cases failed=$failed"
    }

    private fun plethPart() {
        val samples=FilterProfile.PLETH.generate(0,50.0)
        val pts=ArrayList<FloatArray>()
        val path=filterPath(samples,pts)
        val h=219
        val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=filtTrace
            strokeWidth=2.0f
            style=Paint.Style.STROKE
            strokeCap=Paint.Cap.BUTT
            strokeJoin=Paint.Join.MITER
        }
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h)
        val hw=IntArray(W*h)
        bitmap.eraseColor(filtBg)
        Canvas(bitmap).drawPath(path,paint)
        bitmap.getPixels(sw,0,W,0,0,W,h)
        val off=Offscreen(W,h)
        try { off.render({c->c.drawColor(filtBg);c.drawPath(path,paint)},hw) }
        finally { off.close() }
        val traceDist=dist(filtTrace,filtBg)
        val tenth=traceDist/10
        for((label,pix) in listOf("sw" to sw,"hw" to hw)) {
            val sb=StringBuilder()
            for(x in 14..20)for(y in 0 until h) {
                val d=dist(pix[y*W+x],filtBg)
                if(d>=tenth)sb.append("$x:$y=${d*100/traceDist}% ")
            }
            logChunked("pleth $label",sb.toString())
        }
        val sb=StringBuilder()
        for(p in pts)if(p[0]>=5f && p[0]<=40f)sb.append("${String.format("%.2f,%.2f",p[0],p[1])} ")
        logChunked("pleth points",sb.toString())
    }

    /** Options of one ablate variant; every flag is one change from the base row. */
    private class AblOpts(
        val translate:Boolean=true,val clip:Boolean=true,val rect:Boolean=true,
        val oneColor:Boolean=false,val width:Float=1.8f,val aa:Boolean=true,
        val chunk:Int=0,val layer:Boolean=false)

    /** Draws one variant of the raw lines, compares against software, logs one line. */
    private fun variant(name:String,rows:List<FloatArray>,gstart:IntArray,o:AblOpts) {
        val h=12*85
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h)
        val hw=IntArray(W*h)
        val paint=Paint().apply{isAntiAlias=o.aa}
        paint.strokeWidth=o.width
        paint.strokeCap=Paint.Cap.BUTT
        val rectPaint=Paint().apply{color=bg;isAntiAlias=false}
        fun drawAll(c:Canvas) {
            for(i in rows.indices) {
                paint.color=if(o.oneColor)colors[0] else colors[i%colors.size]
                c.save()
                if(o.translate)c.translate(0f,(i*85).toFloat())
                if(o.clip)c.clipRect(0f,0f,W.toFloat(),75f)
                if(o.layer)c.saveLayer(null,null)
                var from=0
                val total=rows[i].size/4
                while(from<total) {
                    val m=if(o.chunk>0)minOf(o.chunk,total-from) else total-from
                    val pts=if(o.chunk>0)rows[i].copyOfRange(from*4,(from+m)*4) else rows[i]
                    c.drawLines(pts,paint)
                    from+=m
                }
                if(o.rect) {
                    // The erase band, then its 1 px edge line.
                    c.drawRect(1077f,0f,W.toFloat(),75f,rectPaint)
                    paint.strokeWidth=1f
                    c.drawLine(1076.5f,0f,1076.5f,75f,paint)
                    paint.strokeWidth=o.width
                }
                if(o.layer)c.restore()
                c.restore()
            }
        }
        val off=Offscreen(W,h)
        val perRep=IntArray(3)
        var lost=emptyList<IntArray>()  // rep 0: global index, first x, last x
        try {
            for(rep in 0 until 3) {
                bitmap.eraseColor(bg)
                drawAll(Canvas(bitmap))
                bitmap.getPixels(sw,0,W,0,0,W,h)
                off.render({c->c.drawColor(bg);drawAll(c)},hw)
                val lostRep=ArrayList<IntArray>()
                for(i in rows.indices) {
                    val lines=rows[i]
                    val traceDist=dist(if(o.oneColor)colors[0] else colors[i%colors.size],bg)
                    val half=traceDist/2
                    val tenth=traceDist/10
                    var k=0
                    while(k<lines.size) {
                        val x0=lines[k]
                        val y0=lines[k+1]
                        val x1=lines[k+2]
                        // x is not negative here, so toInt() is the floor.
                        val row=if(o.translate)i else (y0/85f).toInt()
                        val xa=maxOf(0,x0.toInt())
                        val xb=minOf(W-1,x1.toInt())
                        var swStrong=false
                        var hwInk=false
                        for(x in xa..xb)for(y in row*85 until row*85+75) {
                            val p=y*W+x
                            if(dist(sw[p],bg)>=half)swStrong=true
                            if(dist(hw[p],bg)>tenth)hwInk=true
                        }
                        if(swStrong && !hwInk)lostRep+=intArrayOf(gstart[i]+k/4,xa,xb)
                        k+=4
                    }
                }
                perRep[rep]=lostRep.size
                if(rep==0)lost=lostRep
            }
        } finally { off.close(); bitmap.recycle() }
        // Ranges of the global index, joining ranges less than 8 apart, at most 6.
        val rs=ArrayList<IntArray>()
        if(lost.isNotEmpty()) {
            var s=lost[0][0];var e=lost[0][0]
            for(k in 1 until lost.size) {
                val v=lost[k][0]
                if(v-e<8)e=v else { rs+=intArrayOf(s,e);s=v;e=v }
            }
            rs+=intArrayOf(s,e)
        }
        var bi=-1
        var big=-1
        for(k in rs.indices)if(rs[k][1]-rs[k][0]>big){big=rs[k][1]-rs[k][0];bi=k}
        val bigX=if(bi>=0) {
            val s=rs[bi][0];val e=rs[bi][1]
            "${lost.first{it[0]==s}[1]}..${lost.last{it[0]==e}[2]}"
        } else "-"
        val sb=StringBuilder()
        for(k in 0 until minOf(6,rs.size)) {
            if(k>0)sb.append(",")
            sb.append(if(rs[k][0]==rs[k][1])""+rs[k][0] else "${rs[k][0]}..${rs[k][1]}")
        }
        Log.i(TAG,"ablate $name lines=${rows.sumOf{it.size/4}} lost=${if(rs.isEmpty())"-" else sb.toString()} perRep=${perRep.joinToString(",")} bigX=$bigX")
    }

    /** part "ablate": raw lines of one 12 x 1,000 Hz ECG scene, differences one by one. */
    private fun ablateCases(only:String=""):String {
        val n=12
        val chs=(1..n).map { channel("A$it",SignalKind.ECG,1000L) }
        val scene=Scene(plan(chs),null,75,ViewMode.SWEEP)
        var cases=0
        var failed=0
        fun guarded(name:String,body:()->Unit) {
            if(!name.startsWith(only))return
            cases++
            try{body()}catch(t:Throwable) { failed++;Log.e(TAG,"ablate $name failed",t) }
        }
        try {
            // Raw lines of every channel once; the lease closes before any drawing.
            val rows=ArrayList<FloatArray>()
            val base=IntArray(n)
            scene.frameAt(9_000_000_000L).use { lease ->
                var acc=0
                for(i in 0 until n) {
                    val cap=4*(1000*6+3)+4
                    val pts=FloatArray(cap)
                    val pp=FloatArray(cap/2+2)
                    val (lc,_)=lease.copyPrimitivesPaired(i,pts,pp)
                    rows.add(pts.copyOf(lc))
                    base[i]=acc
                    acc+=lc/4
                }
            }
            // Array helpers; each keeps row-local coordinates unless shifted.
            fun shifted(rs:List<FloatArray>):List<FloatArray> = rs.mapIndexed { i,a ->
                val o=a.copyOf()
                var k=1
                while(k<a.size) { o[k]+=(i*85).toFloat();k+=4 }
                o
            }
            fun joined(rs:List<FloatArray>):FloatArray {
                val o=FloatArray(rs.sumOf{it.size})
                var p=0
                for(a in rs) { a.copyInto(o,p);p+=a.size }
                return o
            }
            fun cut(a:FloatArray,lines:Int)=a.copyOf(minOf(lines*4,a.size))
            val shiftRows=shifted(rows)
            val j6=joined(shiftRows)
            val jg=intArrayOf(0)
            val o6=AblOpts(translate=false,clip=false,rect=false,oneColor=true)
            guarded("a01-base") { variant("a01-base",rows,base,AblOpts()) }
            // 2 no rect and no vertical line.
            guarded("a02-norect") { variant("a02-norect",rows,base,AblOpts(rect=false)) }
            // 3 one colour for all rows.
            guarded("a03-onecolor") { variant("a03-onecolor",rows,base,AblOpts(oneColor=true)) }
            // 4 no clipRect.
            guarded("a04-noclip") { variant("a04-noclip",rows,base,AblOpts(clip=false)) }
            // 5 no translate, the y of the lines is moved in the array, no clip.
            guarded("a05-notranslate") { variant("a05-notranslate",shiftRows,base,AblOpts(translate=false,clip=false)) }
            // 6 all rows joined in one array, one drawLines call, no clip, no rects.
            guarded("a06-joined") { variant("a06-joined",listOf(j6),jg,o6) }
            // 7 as 6 but each line longer: x1 = x0+1.1, y the same.
            guarded("a07-longer") {
                val a=j6.copyOf()
                var k=0
                while(k<a.size) { a[k+2]=a[k]+1.1f;k+=4 }
                variant("a07-longer",listOf(a),jg,o6)
            }
            // 8 as 6 but all lines flat at the row centre.
            guarded("a08-flat") {
                val a=j6.copyOf()
                var k=0
                while(k<a.size) {
                    val cy=((a[k+1]/85f).toInt()*85+37.5f)
                    a[k+1]=cy
                    a[k+3]=cy
                    k+=4
                }
                variant("a08-flat",listOf(a),jg,o6)
            }
            // 9 as 6 but every line reversed, ends swapped.
            guarded("a09-reversed") {
                val a=j6.copyOf()
                var k=0
                while(k<a.size) {
                    var t=a[k];a[k]=a[k+2];a[k+2]=t
                    t=a[k+1];a[k+1]=a[k+3];a[k+3]=t
                    k+=4
                }
                variant("a09-reversed",listOf(a),jg,o6)
            }
            // 10 base with the first row left out.
            guarded("a10-norow0") { variant("a10-norow0",rows.drop(1),base.copyOfRange(1,n),AblOpts()) }
            // 11 base with the first row cut to its first 5,000 lines.
            guarded("a11-cut5000") {
                val rs=rows.toTypedArray()
                rs[0]=cut(rs[0],5000)
                variant("a11-cut5000",rs.toList(),base,AblOpts())
            }
            // 12 as 6 cut to the first N lines.
            for(nl in listOf(16384,20480,22800,24576,26000,28000,28672,30000,32000,32768,32769,33280,34200))
                guarded("a12-cut$nl") { variant("a12-cut$nl",listOf(cut(j6,nl)),jg,o6) }
            // 13 base with width 1.0.
            guarded("a13-w1") { variant("a13-w1",rows,base,AblOpts(width=1.0f)) }
            // 14 base not AA.
            guarded("a14-noaa") { variant("a14-noaa",rows,base,AblOpts(aa=false)) }
            // 15 base where every row is drawn in calls of at most 512 lines.
            guarded("a15-chunk512") { variant("a15-chunk512",rows,base,AblOpts(chunk=512)) }
            // 16 base where saveLayer surrounds the row.
            guarded("a16-layer") { variant("a16-layer",rows,base,AblOpts(layer=true)) }
            // 17 base where every row is reduced with LineReducer first.
            guarded("a17-reduced") {
                val rs=rows.map { a ->
                    val b=a.copyOf()
                    b.copyOf(LineReducer.reduceInPlace(b,a.size/4))
                }
                val gs=IntArray(n)
                var acc=0
                for(i in 0 until n) { gs[i]=acc;acc+=rs[i].size/4 }
                variant("a17-reduced",rs,gs,AblOpts())
            }
        } finally { scene.close() }
        return "DONE cases=$cases failed=$failed"
    }

    /** Total RenderThread CPU time in ms; copied from StressActivity, null on any problem. */
    private fun renderCpuMs(): Long? = try {
        var ticks=0L
        var found=false
        val tasks=java.io.File("/proc/self/task").listFiles()
        if(tasks!=null) for(task in tasks) {
            if(java.io.File(task,"comm").readText().trim()!="RenderThread") continue
            // After the last ')': index 0 is the state letter, 11 and 12 are utime and stime.
            val fields=java.io.File(task,"stat").readText().substringAfterLast(')').trim().split(" ")
            ticks+=fields[11].toLong()+fields[12].toLong()
            found=true
        }
        if(!found) null
        else ticks*1000/android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
    } catch(e: Exception) { null }

    /**
     * part "s7": candidate D of docs/rendering-integrity.md, 12 x 1,000 Hz with
     * interference. The software PAIRED_AA picture is the truth for hole columns as in
     * compare(), plus the R5 count against it and the RenderThread CPU per frame.
     */
    private fun s7Cases():String {
        val n=12
        val rowH=75
        val h=n*(rowH+ROW_GAP)
        val chs=(1..n).map { channel("S$it",SignalKind.ECG,1000L) }
        // The fake clock cannot go back: one scene per candidate.
        fun newScene()=Scene(plan(chs),ReplayScenario.INTERFERENCE.artifacts,rowH,ViewMode.SWEEP)
        // Only the watermarks 8.5, 8.9, 9.3, 9.7 and 10.1 s.
        val wms=listOf(8_500_000_000L,8_900_000_000L,9_300_000_000L,9_700_000_000L,10_100_000_000L)
        val caps=IntArray(n){4*(chs[it].timeline.rate.numerator.toInt()*6+3)+4}
        val bitmap=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val bitmap2=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888)
        val sw=IntArray(W*h);val hw=IntArray(W*h);val swPix=IntArray(W*h)
        val off=Offscreen(W,h)
        val paint=Paint()
        val overlay=Paint().apply{isAntiAlias=false}
        val truth=Array(n){WaveformPainter(caps[it],TraceStyle.PAIRED_AA)}
        fun rows(c:Canvas,i:Int,block:()->Unit) {
            c.save()
            c.translate(0f,(i*(rowH+ROW_GAP)).toFloat())
            c.clipRect(0f,0f,W.toFloat(),rowH.toFloat())
            block()
            c.restore()
        }
        fun drawTruth(c:Canvas,lease:DrawLease) {
            for(i in 0 until n)rows(c,i){truth[i].draw(c,lease,i,paint,colors[i%colors.size],bg)}
        }
        // Candidate d/e: the same pieces drawn twice, half a pixel apart in y, then the
        // erase and head overlays exactly as WaveformPainter draws them.
        fun customDraw(aa:Boolean):(Canvas,DrawLease)->Unit = { c,lease ->
            // A new Paint may already have anti-aliasing on, so it is set explicitly.
            val p=Paint().apply{isAntiAlias=aa}
            p.strokeWidth=0f
            for(i in 0 until n) {
                val lines=FloatArray(caps[i]*4)
                val points=FloatArray(caps[i]*2)
                val (lc,_)=lease.copyPrimitivesPaired(i,lines,points)
                rows(c,i) {
                    p.color=colors[i%colors.size]
                    c.save();c.translate(0f,-0.5f);if(lc>0)c.drawLines(lines,0,lc,p);c.restore()
                    c.save();c.translate(0f,0.5f);if(lc>0)c.drawLines(lines,0,lc,p);c.restore()
                    val m=lease.meta(i)
                    val erase=IntArray(4)
                    val ec=m.viewport.erasedRanges(m.watermarkNs,erase)
                    overlay.color=bg
                    for(k in 0 until ec step 2)
                        c.drawRect(erase[k].toFloat(),0f,erase[k+1].toFloat(),rowH.toFloat(),overlay)
                    overlay.color=Color.rgb(132,149,166);overlay.strokeWidth=1f
                    m.headX?.let{c.drawLine(it,0f,it,rowH.toFloat(),overlay)}
                    overlay.color=Color.rgb(255,170,85);overlay.strokeWidth=2f
                    m.finalMissingX?.let{c.drawLine(it,0f,it,8f,overlay)}
                }
            }
        }
        fun painterDraw(style:TraceStyle):(Canvas,DrawLease)->Unit = { c,lease ->
            val ps=Array(n){WaveformPainter(caps[it],style)}
            for(i in 0 until n)rows(c,i){ps[i].draw(c,lease,i,paint,colors[i%colors.size],bg)}
        }
        /** One candidate over all watermarks: hole runs, R5 count, CPU and wall per render. */
        fun measure(label:String,draw:(Canvas,DrawLease)->Unit):String {
            // R5 counters of the hardware and of the software picture.
            val hwC=IntArray(4);val swC=IntArray(4)
            var holeRuns=0;var holeCols=0;var cpuMs=0L;var cpuFrames=0;var wallNs=0L
            val scene=newScene()
            try{for(wm in wms) {
                scene.frameAt(wm).use { lease ->
                    bitmap.eraseColor(bg)
                    drawTruth(Canvas(bitmap),lease)
                    bitmap.getPixels(sw,0,W,0,0,W,h)
                    // The same candidate in software, read back with getPixels.
                    bitmap2.eraseColor(bg)
                    draw(Canvas(bitmap2),lease)
                    bitmap2.getPixels(swPix,0,W,0,0,W,h)
                    off.render({c->c.drawColor(bg);draw(c,lease)},hw)
                    // R5 rules of one picture against the software truth.
                    // c is compared, over1, maxRows, presenceDiff.
                    fun count(picture:IntArray,c:IntArray) {
                        val headX=lease.meta(0).headX?:-100f
                        for(i in 0 until n) {
                            val top=i*(rowH+ROW_GAP)
                            val traceDist=dist(colors[i%colors.size],bg)
                            val half=traceDist/2
                            for(x in 0 until W) {
                                // Head columns within 3 px are left out, as in RasterProbe.
                                if(abs(x+0.5f-headX)<=3f)continue
                                var topY=-1;var botY=-1;var strong=false
                                var swTop=-1;var swBot=-1;var swStrong=false
                                for(y in top until top+rowH) {
                                    val p=y*W+x
                                    val dsw=dist(sw[p],bg)
                                    if(dsw>=half){swStrong=true;if(swTop<0)swTop=y;swBot=y}
                                    val dp=dist(picture[p],bg)
                                    if(dp>=half){strong=true;if(topY<0)topY=y;botY=y}
                                }
                                if(swStrong && strong) {
                                    c[0]++
                                    val d=maxOf(abs(swTop-topY),abs(swBot-botY))
                                    if(d>1) { c[1]++; if(d>c[2])c[2]=d }
                                } else if(swStrong!=strong)c[3]++
                            }
                        }
                    }
                    count(hw,hwC)
                    count(swPix,swC)
                    // Hole runs of the hardware picture: software ink, no hardware ink.
                    val headX=lease.meta(0).headX?:-100f
                    for(i in 0 until n) {
                        val top=i*(rowH+ROW_GAP)
                        val traceDist=dist(colors[i%colors.size],bg)
                        val half=traceDist/2
                        val tenth=traceDist/10
                        var prevHole=false
                        for(x in 0 until W) {
                            if(abs(x+0.5f-headX)<=3f)continue
                            var swStrong=false;var hwInk=false
                            for(y in top until top+rowH) {
                                val p=y*W+x
                                if(dist(sw[p],bg)>=half)swStrong=true
                                if(dist(hw[p],bg)>tenth)hwInk=true
                            }
                            val hole=swStrong && !hwInk
                            if(hole) { holeCols++; if(!prevHole)holeRuns++ }
                            prevHole=hole
                        }
                    }
                    // RenderThread CPU and wall time over 100 extra renders of this frame.
                    if(wm!=wms[0])return@use
                    val cpu0=renderCpuMs()
                    val t0=System.nanoTime()
                    repeat(100){off.render({c->c.drawColor(bg);draw(c,lease)},hw)}
                    wallNs+=System.nanoTime()-t0
                    val cpu1=renderCpuMs()
                    if(cpu0!=null && cpu1!=null) { cpuMs+=cpu1!!-cpu0!!; cpuFrames+=100 }
                }
            }}finally{scene.close()}
            val cpuPer=if(cpuFrames>0)"%.4f".format(cpuMs.toDouble()/cpuFrames) else "n/a"
            val wallPer="%.3f".format(wallNs.toDouble()/100/1e6)
            val line="s7 $label compared=${hwC[0]} over1=${hwC[1]} maxRows=${hwC[2]} presenceDiff=${hwC[3]} holes=$holeRuns/$holeCols cpuMsPerFrame=$cpuPer wallMsPerFrame=$wallPer soft: compared=${swC[0]} over1=${swC[1]} maxRows=${swC[2]} presenceDiff=${swC[3]}"
            Log.i(TAG,line)
            return line
        }
        val lines=ArrayList<String>()
        try {
            lines+=measure("a-PAIRED_AA",painterDraw(TraceStyle.PAIRED_AA))
            lines+=measure("b-REDUCED_AA",painterDraw(TraceStyle.REDUCED_AA))
            lines+=measure("c-LOSSLESS_HAIRLINE",painterDraw(TraceStyle.LOSSLESS_HAIRLINE))
            lines+=measure("d-paired-noaa",customDraw(false))
            lines+=measure("e-paired-aa",customDraw(true))
        } finally { off.close(); bitmap.recycle(); bitmap2.recycle() }
        Log.i(TAG,"DONE s7")
        return lines.joinToString("\n")
    }

    // The 12 mixed channels of StressActivity, copied.
    private val MIXED_RATES = longArrayOf(50,100,125,200,250,300,360,400,500,500,750,1000)
    private val MIXED_KINDS = listOf(SignalKind.ECG,SignalKind.PLETH,SignalKind.IMPEDANCE_RESP)

    @Synchronized
    fun run(part:String="all"):String {
        // New parts run alone; "all" keeps the cases below unchanged.
        Log.i(TAG,"default Paint isAntiAlias=${Paint().isAntiAlias}")
        if(part=="count")return countCases()
        if(part=="pleth")return plethCases()
        // "ablate:a14" runs one case alone: cases in one process influence each other.
        if(part.startsWith("ablate"))return ablateCases(part.substringAfter(":",""))
        if(part=="s7")return s7Cases()
        if(part=="rasterlab") { val r=RasterProbe.runLab(); Log.i(TAG,r); return r }
        var cases=0
        var failed=0
        val withHoles=linkedSetOf<String>()
        // One failing case must not stop the others.
        fun guarded(name:String,body:()->Boolean) {
            cases++
            try { if(body())withHoles+=name }
            catch(t:Throwable) { failed++;Log.e(TAG,"$name failed",t) }
        }
        fun sceneCase(name:String,plan:ReplayPlan,artifacts:SyntheticArtifacts?,rowH:Int,
                      mode:ViewMode,style:TraceStyle,watermarks:List<Long>) {
            guarded(name) {
                val scene=Scene(plan,artifacts,rowH,mode)
                try { compare(name,scene,style,watermarks) }
                finally { scene.close() }
            }
        }
        val interference=ReplayScenario.INTERFERENCE.artifacts
        // part "lab": only the Lab and Filters cases.
        if(part!="lab") {
        // a) n x 1,000 Hz ECG, sweep, PAIRED_AA.
        for(n in listOf(1,2,3,4,6,8,10,12)) {
            val chs=(1..n).map { channel("E$it",SignalKind.ECG,1000L) }
            sceneCase("ecg1000x$n-sweep-paired",plan(chs),null,75,ViewMode.SWEEP,
                TraceStyle.PAIRED_AA,marks(20))
        }
        // b) 12 x 1,000 Hz across styles and modes.
        val dense=(1..12).map { channel("S$it",SignalKind.ECG,1000L) }
        sceneCase("ecg1000x12-sweep-reduced",plan(dense),null,75,ViewMode.SWEEP,
            TraceStyle.REDUCED_AA,marks(20))
        sceneCase("ecg1000x12-sweep-lossless",plan(dense),null,75,ViewMode.SWEEP,
            TraceStyle.LOSSLESS_HAIRLINE,marks(20))
        sceneCase("ecg1000x12-scroll-paired",plan(dense),null,75,ViewMode.SCROLL,
            TraceStyle.PAIRED_AA,marks(20))
        sceneCase("ecg1000x12-scroll-reduced",plan(dense),null,75,ViewMode.SCROLL,
            TraceStyle.REDUCED_AA,marks(20))
        // c) 12 x 1,000 Hz with interference artifacts.
        sceneCase("ecg1000x12-sweep-paired-interf",plan(dense),interference,75,
            ViewMode.SWEEP,TraceStyle.PAIRED_AA,marks(20))
        sceneCase("ecg1000x12-sweep-reduced-interf",plan(dense),interference,75,
            ViewMode.SWEEP,TraceStyle.REDUCED_AA,marks(20))
        // d) The mixed StressActivity channels.
        val mixed=plan(MIXED_RATES.mapIndexed { i,hz ->
            channel("M${i+1}",MIXED_KINDS[i%MIXED_KINDS.size],hz)
        })
        sceneCase("mixed-sweep-paired",mixed,null,75,ViewMode.SWEEP,
            TraceStyle.PAIRED_AA,marks(20))
        sceneCase("mixed-sweep-reduced",mixed,null,75,ViewMode.SWEEP,
            TraceStyle.REDUCED_AA,marks(20))
        }
        // e) The Lab picture, REFERENCE, sweep and scroll, plain and with interference.
        val lab=plan(listOf(channel("ECG",SignalKind.ECG,360L),
            channel("Pleth",SignalKind.PLETH,125L),channel("Resp",SignalKind.IMPEDANCE_RESP,50L)))
        // Plot heights seen on the tablet, without and with the filter text line.
        for(rowH in listOf(292,279,283,270)) for(mode in listOf(ViewMode.SWEEP,ViewMode.SCROLL)) {
            sceneCase("lab-${mode.name.lowercase()}-reference-$rowH",lab,null,rowH,mode,
                TraceStyle.REFERENCE,marks(60))
            sceneCase("lab-${mode.name.lowercase()}-reference-interf-$rowH",lab,interference,rowH,mode,
                TraceStyle.REFERENCE,marks(60))
        }
        // f) The Filters picture, every profile, with and without interference.
        for(profile in FilterProfile.entries) {
            val mains=if(profile.mainsFrequencies.isNotEmpty()) 50.0
                else profile.syntheticInterferenceHz.toDouble()
            for(mhz in listOf(mains,0.0)) {
                guarded("filters-${profile.id}-${mhz}Hz") {
                    compareFilters("filters-${profile.id}-${mhz}Hz",
                        filterPath(profile.generate(0,mhz),w=FILTER_W))
                }
            }
        }
        return "DONE cases=$cases failed=$failed casesWithHoles=${withHoles.joinToString(",")}"
    }
}