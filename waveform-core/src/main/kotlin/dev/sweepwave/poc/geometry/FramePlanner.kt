package dev.sweepwave.poc.geometry

import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.MAX_EPOCH_NS
import dev.sweepwave.poc.time.NS_PER_SECOND
import kotlin.math.abs

enum class VertexOp { MOVE, LINE, POINT }
data class Vertex(val x: Float, val y: Float, val op: VertexOp)
data class FrameIdentity(val epoch: Long, val attachment: Long, val config: Long, val commit: Long, val request: Long)

/** Detached geometry; the backend must apply the erase-column mask after stroking. */
class GeometryFrame internal constructor(
    val identity: FrameIdentity,
    val viewport: Viewport,
    val watermarkNs: Long,
    val channelId: String,
    val headX: Float?,
    val finalMissingX: Float?,
    val historyUnavailable: Boolean,
    val size: Int,
    private val x: FloatArray,
    private val y: FloatArray,
    private val op: ByteArray,
    val spanCount: Int,
    private val spanX0: FloatArray,
    private val spanX1: FloatArray,
    private val spanKind: ByteArray,
    val clipCount: Int
) {
    fun vertexAt(index: Int): Vertex {
        require(index in 0 until size)
        return Vertex(x[index], y[index], VertexOp.entries[op[index].toInt()])
    }
    fun spanAt(index: Int): NoDataSpan {
        require(index in 0 until spanCount)
        return NoDataSpan(spanX0[index], spanX1[index], SampleQuality.entries[spanKind[index].toInt()])
    }
    /** Clips live right after the bands in the shared span arrays; kind 1 = above. */
    fun clipAt(index: Int): ClipSpan {
        require(index in 0 until clipCount)
        return ClipSpan(spanX0[spanCount+index], spanX1[spanCount+index], spanKind[spanCount+index].toInt() != 0)
    }
    /** Copy to caller-owned scratch arrays; no pooled buffer is exposed. */
    internal fun copyPrimitives(lines: FloatArray, points: FloatArray): Pair<Int,Int> {
        var l=0; var p=0; var px=0f; var py=0f
        for(i in 0 until size) {
            when(op[i].toInt()) {
                0 -> { px=x[i];py=y[i] }
                1 -> { lines[l++]=px;lines[l++]=py;lines[l++]=x[i];lines[l++]=y[i];px=x[i];py=y[i] }
                2 -> { points[p++]=x[i];points[p++]=y[i] }
            }
        }
        return l to p
    }
    /** Same primitive stream, paired MOVE/LINE fast path; no extra persistent buffers. */
    internal fun copyPrimitivesPaired(lines:FloatArray,points:FloatArray):Pair<Int,Int>{
        var i=0;var l=0;var p=0;var px=0f;var py=0f
        val xs=x;val ys=y;val ops=op;val n=size
        while(i<n){
            when(ops[i].toInt()){
                0 -> {
                    px=xs[i];py=ys[i]
                    if(i+1<n && ops[i+1].toInt()==1){
                        lines[l]=px;lines[l+1]=py
                        px=xs[i+1];py=ys[i+1]
                        lines[l+2]=px;lines[l+3]=py
                        l+=4;i+=2;continue
                    }
                }
                1 -> {
                    lines[l]=px;lines[l+1]=py;px=xs[i];py=ys[i]
                    lines[l+2]=px;lines[l+3]=py;l+=4
                }
                2 -> {points[p]=xs[i];points[p+1]=ys[i];p+=2}
            }
            i++
        }
        return l to p
    }
    fun erasedColumn(column: Int): Boolean = viewport.erasedColumn(column, watermarkNs)
}

internal class VertexBuffer(capacity: Int) {
    val x = FloatArray(capacity)
    val y = FloatArray(capacity)
    val op = ByteArray(capacity)
    fun reset() { size = 0 }
    var size = 0
        private set
    fun putPair(x0:Double,y0:Double,x1:Double,y1:Double){
        check(size+1<x.size && x0.isFinite() && y0.isFinite() && x1.isFinite() && y1.isFinite())
        val i=size
        x[i]=x0.toFloat();y[i]=y0.toFloat();op[i]=VertexOp.MOVE.ordinal.toByte()
        x[i+1]=x1.toFloat();y[i+1]=y1.toFloat();op[i+1]=VertexOp.LINE.ordinal.toByte()
        size=i+2
    }
    fun put(px: Double, py: Double, kind: VertexOp) {
        check(size < x.size && px.isFinite() && py.isFinite())
        x[size] = px.toFloat()
        y[size] = py.toFloat()
        op[size] = kind.ordinal.toByte()
        size++
    }
}

/** Full-resolution reference geometry. No interpolation over missing slots or future data. */
object FramePlanner {
    fun plan(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport,
             identity: FrameIdentity = FrameIdentity(0,0,0,0,0)): GeometryFrame {
        require(watermarkNs in -1..MAX_EPOCH_NS)
        val timeline = snapshot.channel.timeline
        // Leave at least one nominal sample interval of retention slack.
        val intervalCeil = (NS_PER_SECOND * timeline.rate.denominator + timeline.rate.numerator - 1) / timeline.rate.numerator
        require(viewport.durationNs <= 30 * NS_PER_SECOND - intervalCeil)
        val cap = Math.addExact(Math.multiplyExact(snapshot.size, 4), 4)
        return planInto(snapshot,watermarkNs,viewport,identity,VertexBuffer(cap))
    }

    internal fun planInto(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport,
                          identity: FrameIdentity, writer: VertexBuffer,
                          spans: SpanBuffer = SpanBuffer(snapshot.size + 1)): GeometryFrame {
        require(watermarkNs in -1..MAX_EPOCH_NS)
        val timeline = snapshot.channel.timeline
        val intervalCeil = (NS_PER_SECOND * timeline.rate.denominator + timeline.rate.numerator - 1) / timeline.rate.numerator
        require(viewport.durationNs <= 30 * NS_PER_SECOND - intervalCeil)
        planSpans(snapshot, watermarkNs, viewport, spans)
        val bands = spans.size
        planClips(snapshot, watermarkNs, viewport, spans)
        writer.reset()
        val lower = viewport.lowerTime(watermarkNs)
        val sweep = viewport.mode == ViewMode.SWEEP
        val head = if (watermarkNs >= 0 && sweep) viewport.headPhase(watermarkNs).toDouble() * viewport.width / viewport.durationNs else null
        fun xAt(t: Long): Double = if (sweep)
            Math.floorMod(t - viewport.originNs, viewport.durationNs).toDouble() * viewport.width / viewport.durationNs
        else (t - lower).toDouble() * viewport.width / viewport.durationNs
        fun visible(t: Long) = t <= watermarkNs && (if (sweep) t > lower else t >= lower)
        // A filtered snapshot draws display WARMUP; a raw one breaks there.
        fun valid(i:Int, value:Double) = (snapshot.qualityAt(i)==SampleQuality.VALID.ordinal ||
            (snapshot.filtered && snapshot.qualityAt(i)==SampleQuality.WARMUP.ordinal)) &&
            value.isFinite() && abs(value)<=1e12
        var finalMissing: Float? = null
        var historyUnavailable = false
        if (watermarkNs >= 0) {
            val earliestExpected = maxOf(lower, timeline.firstOffsetNs)
            historyUnavailable = snapshot.retainedFirstSequence > 0 &&
                earliestExpected < timeline.timeAt(snapshot.retainedFirstSequence) &&
                earliestExpected <= minOf(watermarkNs, timeline.lastTimeNs)
            var prevTime=0L
            var prevValue=0.0
            var prevValid=false
            for (i in 0 until snapshot.size) {
                val t=snapshot.timeAt(i)
                if(t>watermarkNs)break
                val raw=snapshot.valueAt(i)
                val good=valid(i,raw)
                if(snapshot.firstSequence+i==timeline.sampleCount-1 &&
                    snapshot.qualityAt(i)==SampleQuality.MISSING.ordinal && visible(t))
                    finalMissing=xAt(t).toFloat()
                if(prevValid && good)drawEdge(prevTime,prevValue,t,raw,lower,watermarkNs,viewport,writer)
                if(good && visible(t)) {
                    val right=i+1<snapshot.size && snapshot.timeAt(i+1)<=watermarkNs &&
                        valid(i+1,snapshot.valueAt(i+1))
                    val value=viewport.displayValue(raw)
                    if((!prevValid && !right || !sweep && t==lower && prevValid && !right) &&
                        value in viewport.minValue..viewport.maxValue)
                        writer.put(xAt(t),viewport.y(value),VertexOp.POINT)
                }
                prevTime=t;prevValue=raw;prevValid=good
            }
        }
        return GeometryFrame(identity,viewport,watermarkNs,snapshot.channel.id,head?.toFloat(),
            finalMissing,historyUnavailable,writer.size,writer.x,writer.y,writer.op,
            bands,spans.x0,spans.x1,spans.kind,spans.size-bands)
    }

    /** Experimental timestamp-only variant; reference clipping and projection retained. */
    internal fun planCursorInto(snapshot: TraceSnapshot, watermarkNs: Long, viewport: Viewport,
                          identity: FrameIdentity, writer: VertexBuffer,
                          spans: SpanBuffer = SpanBuffer(snapshot.size + 1)): GeometryFrame {
        require(watermarkNs in -1..MAX_EPOCH_NS)
        val timeline = snapshot.channel.timeline
        val intervalCeil = (NS_PER_SECOND * timeline.rate.denominator + timeline.rate.numerator - 1) / timeline.rate.numerator
        require(viewport.durationNs <= 30 * NS_PER_SECOND - intervalCeil)
        planSpans(snapshot, watermarkNs, viewport, spans)
        val bands = spans.size
        planClips(snapshot, watermarkNs, viewport, spans)
        writer.reset()
        val lower = viewport.lowerTime(watermarkNs)
        val sweep = viewport.mode == ViewMode.SWEEP
        val head = if (watermarkNs >= 0 && sweep) viewport.headPhase(watermarkNs).toDouble() * viewport.width / viewport.durationNs else null
        fun xAt(t: Long): Double = if (sweep)
            Math.floorMod(t - viewport.originNs, viewport.durationNs).toDouble() * viewport.width / viewport.durationNs
        else (t - lower).toDouble() * viewport.width / viewport.durationNs
        fun visible(t: Long) = t <= watermarkNs && (if (sweep) t > lower else t >= lower)
        // A filtered snapshot draws display WARMUP; a raw one breaks there.
        fun valid(i:Int, value:Double) = (snapshot.qualityAt(i)==SampleQuality.VALID.ordinal ||
            (snapshot.filtered && snapshot.qualityAt(i)==SampleQuality.WARMUP.ordinal)) &&
            value.isFinite() && abs(value)<=1e12
        var finalMissing: Float? = null
        var historyUnavailable = false
        if (watermarkNs >= 0) {
            val earliestExpected = maxOf(lower, timeline.firstOffsetNs)
            historyUnavailable = snapshot.retainedFirstSequence > 0 &&
                earliestExpected < timeline.timeAt(snapshot.retainedFirstSequence) &&
                earliestExpected <= minOf(watermarkNs, timeline.lastTimeNs)
            var prevTime=0L
            var prevValue=0.0
            var prevValid=false
            val cursor=timeline.cursor(snapshot.firstSequence)
            for (i in 0 until snapshot.size) {
                val t=cursor.timeNs
                if(i+1<snapshot.size)cursor.advance()
                if(t>watermarkNs)break
                val raw=snapshot.valueAt(i)
                val good=valid(i,raw)
                if(snapshot.firstSequence+i==timeline.sampleCount-1 &&
                    snapshot.qualityAt(i)==SampleQuality.MISSING.ordinal && visible(t))
                    finalMissing=xAt(t).toFloat()
                if(prevValid && good)drawEdge(prevTime,prevValue,t,raw,lower,watermarkNs,viewport,writer)
                if(good && visible(t)) {
                    val right=i+1<snapshot.size && cursor.timeNs<=watermarkNs &&
                        valid(i+1,snapshot.valueAt(i+1))
                    val value=viewport.displayValue(raw)
                    if((!prevValid && !right || !sweep && t==lower && prevValid && !right) &&
                        value in viewport.minValue..viewport.maxValue)
                        writer.put(xAt(t),viewport.y(value),VertexOp.POINT)
                }
                prevTime=t;prevValue=raw;prevValid=good
            }
        }
        return GeometryFrame(identity,viewport,watermarkNs,snapshot.channel.id,head?.toFloat(),
            finalMissing,historyUnavailable,writer.size,writer.x,writer.y,writer.op,
            bands,spans.x0,spans.x1,spans.kind,spans.size-bands)
    }

    /** Candidate: common uncut, in-range edges bypass general clipping.
     * Unusual edges use the unchanged reference algorithm. Projection order
     * and Float conversion are identical to the reference.
     */
    internal fun planFastInto(snapshot:TraceSnapshot,watermarkNs:Long,viewport:Viewport,
                              identity:FrameIdentity,writer:VertexBuffer,
                              spans:SpanBuffer=SpanBuffer(snapshot.size+1)):GeometryFrame {
        require(watermarkNs in -1..MAX_EPOCH_NS)
        val timeline=snapshot.channel.timeline
        val intervalCeil=(NS_PER_SECOND*timeline.rate.denominator+timeline.rate.numerator-1)/timeline.rate.numerator
        require(viewport.durationNs<=30*NS_PER_SECOND-intervalCeil)
        planSpans(snapshot,watermarkNs,viewport,spans)
        val bands=spans.size
        planClips(snapshot,watermarkNs,viewport,spans)
        writer.reset()
        val lower=viewport.lowerTime(watermarkNs)
        val sweep=viewport.mode==ViewMode.SWEEP
        val duration=viewport.durationNs
        val width=viewport.width
        val height=viewport.height
        val lo=viewport.minValue
        val hi=viewport.maxValue
        val span=hi-lo
        val origin=viewport.originNs
        val head=if(watermarkNs>=0 && sweep)viewport.headPhase(watermarkNs).toDouble()*width/duration else null
        fun visible(t:Long)=t<=watermarkNs && (if(sweep)t>lower else t>=lower)
        // A filtered snapshot draws display WARMUP; a raw one breaks there.
        fun valid(i:Int,raw:Double)=(snapshot.qualityAt(i)==SampleQuality.VALID.ordinal ||
            (snapshot.filtered && snapshot.qualityAt(i)==SampleQuality.WARMUP.ordinal)) &&
            raw.isFinite() && abs(raw)<=1e12
        var finalMissing:Float?=null
        var historyUnavailable=false
        if(watermarkNs>=0){
            val earliestExpected=maxOf(lower,timeline.firstOffsetNs)
            historyUnavailable=snapshot.retainedFirstSequence>0 &&
                earliestExpected<timeline.timeAt(snapshot.retainedFirstSequence) &&
                earliestExpected<=minOf(watermarkNs,timeline.lastTimeNs)
            var prevTime=0L
            var prevRaw=0.0
            var prevValue=0.0
            var prevPhase=0L
            var prevValid=false
            for(i in 0 until snapshot.size){
                val t=snapshot.timeAt(i)
                if(t>watermarkNs)break
                val raw=snapshot.valueAt(i)
                val good=valid(i,raw)
                val value=viewport.displayValue(raw)
                val phase=if(sweep)Math.floorMod(t-origin,duration) else t-lower
                if(snapshot.firstSequence+i==timeline.sampleCount-1 &&
                    snapshot.qualityAt(i)==SampleQuality.MISSING.ordinal && visible(t))
                    finalMissing=(phase.toDouble()*width/duration).toFloat()
                if(prevValid && good){
                    if(prevTime>=lower && t>prevTime &&
                        (!sweep || (phase>prevPhase && t-prevTime==phase-prevPhase)) &&
                        prevValue>=lo && prevValue<=hi && value>=lo && value<=hi){
                        // Same arithmetic evaluation order as the reference fast amplitude path.
                        val x0=(prevPhase.toDouble()*width/duration).coerceIn(0.0,width.toDouble())
                        val x1=(phase.toDouble()*width/duration).coerceIn(0.0,width.toDouble())
                        val y0=(height*(hi-prevValue)/span).coerceIn(0.0,height.toDouble())
                        val y1=(height*(hi-value)/span).coerceIn(0.0,height.toDouble())
                        writer.putPair(x0,y0,x1,y1)
                    }else drawEdge(prevTime,prevRaw,t,raw,lower,watermarkNs,viewport,writer)
                }
                // Right-neighbour validity only matters for an isolated point.
                if(good && visible(t) && (!prevValid || !sweep && t==lower) && value in lo..hi){
                    val right=i+1<snapshot.size && snapshot.timeAt(i+1)<=watermarkNs &&
                        valid(i+1,snapshot.valueAt(i+1))
                    if(!right)writer.put(phase.toDouble()*width/duration,viewport.y(value),VertexOp.POINT)
                }
                prevTime=t;prevRaw=raw;prevValue=value;prevPhase=phase;prevValid=good
            }
        }
        return GeometryFrame(identity,viewport,watermarkNs,snapshot.channel.id,head?.toFloat(),
            finalMissing,historyUnavailable,writer.size,writer.x,writer.y,writer.op,
            bands,spans.x0,spans.x1,spans.kind,spans.size-bands)
    }

    private fun drawEdge(at:Long,araw:Double,bt:Long,braw:Double,lower: Long,upper: Long,
                         v: Viewport,w: VertexBuffer) {
        val start = maxOf(at,lower)
        val end = minOf(bt,upper)
        if (end <= start) return
        val av = v.displayValue(araw); val bv = v.displayValue(braw)
        fun valueAt(t: Long): Double = when(t){at->av;bt->bv;else->av + (bv-av) * ((t-at).toDouble()/(bt-at))}
        if (v.mode == ViewMode.SCROLL) {
            val x0 = (start-lower).toDouble()*v.width/v.durationNs
            val x1 = (end-lower).toDouble()*v.width/v.durationNs
            clipAmplitude(x0,valueAt(start),x1,valueAt(end),v,w)
        } else {
            // Split before projecting; a cycle-ending intersection uses x=width,
            // while the next cycle starts at x=0. Never connect the two.
            var t = start
            while (t < end) {
                val phase = Math.floorMod(t-v.originNs,v.durationNs)
                val untilSeam = v.durationNs-phase
                val stop = minOf(end,t+untilSeam)
                val x0 = phase.toDouble()*v.width/v.durationNs
                val x1 = (phase+stop-t).toDouble()*v.width/v.durationNs
                clipAmplitude(x0,valueAt(t),x1,valueAt(stop),v,w)
                t=stop
            }
            // A measured point exactly on a seam belongs at x=0, not the right edge.
            if (end == bt && end > lower && Math.floorMod(end-v.originNs,v.durationNs)==0L &&
                bv in v.minValue..v.maxValue)
                w.put(0.0,v.y(bv),VertexOp.POINT)
        }
    }

    /** Clip a linear edge against the amplitude interval; no rail clamping of raw samples. */
    private fun clipAmplitude(x0:Double,y0:Double,x1:Double,y1:Double,v:Viewport,w:VertexBuffer) {
        if(y0>=v.minValue && y0<=v.maxValue && y1>=v.minValue && y1<=v.maxValue) {
            w.put(x0.coerceIn(0.0,v.width.toDouble()),v.y(y0).coerceIn(0.0,v.height.toDouble()),VertexOp.MOVE)
            w.put(x1.coerceIn(0.0,v.width.toDouble()),v.y(y1).coerceIn(0.0,v.height.toDouble()),VertexOp.LINE)
            return
        }
        val dy = y1-y0
        var u0=0.0; var u1=1.0
        if (dy == 0.0) {
            if (y0 !in v.minValue..v.maxValue) return
        } else {
            val lo=(v.minValue-y0)/dy
            val hi=(v.maxValue-y0)/dy
            u0=maxOf(0.0,minOf(lo,hi));u1=minOf(1.0,maxOf(lo,hi))
            if (u1<u0) return
        }
        fun xx(u:Double)=(x0+(x1-x0)*u).coerceIn(0.0,v.width.toDouble())
        // Roundoff-only clamp of clipped geometry, not input samples.
        fun yy(u:Double)=v.y((y0+dy*u).coerceIn(v.minValue,v.maxValue)).coerceIn(0.0,v.height.toDouble())
        if (u1==u0) w.put(xx(u0),yy(u0),VertexOp.POINT)
        else { w.put(xx(u0),yy(u0),VertexOp.MOVE);w.put(xx(u1),yy(u1),VertexOp.LINE) }
    }
}
