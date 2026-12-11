package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import kotlin.random.Random

class GeometryTest {
    private val sec=NS_PER_SECOND
    private fun trace(values:DoubleArray, rate:Long=1, offset:Long=0,
                      quality:List<SampleQuality> = List(values.size){SampleQuality.VALID},
                      first:Long=0, total:Long=first+values.size):TraceSnapshot {
        val c=RegularChannel("ecg",SignalKind.ECG,"mV",RegularTimeline(SampleRate(rate),offset,total))
        return TraceSnapshot(c,first,values.copyOf(),ByteArray(quality.size){quality[it].ordinal.toByte()})
    }
    private fun vertices(frame:GeometryFrame)=(0 until frame.size).map(frame::vertexAt)
    private fun scroll(duration:Long=4*sec, min:Double=-1.0,max:Double=1.0,invert:Boolean=false)=
        Viewport(ViewMode.SCROLL,400,200,duration,min,max,invert=invert)
    private fun sweep(duration:Long=4*sec,erase:Long=sec,origin:Long=0)=
        Viewport(ViewMode.SWEEP,400,200,duration,-1.0,1.0,erase,origin)

    @Test fun scrollTimeAndAmplitudeMapping() {
        val f=FramePlanner.plan(trace(doubleArrayOf(-1.0,0.0,1.0)),2*sec,scroll())
        assertEquals(listOf(Vertex(200f,200f,VertexOp.MOVE),Vertex(300f,100f,VertexOp.LINE),
            Vertex(300f,100f,VertexOp.MOVE),Vertex(400f,0f,VertexOp.LINE)),vertices(f))
    }
    @Test fun inversionDoesNotChangeSource() {
        val s=trace(doubleArrayOf(0.5))
        val f=FramePlanner.plan(s,0,scroll(invert=true))
        assertEquals(Vertex(400f,150f,VertexOp.POINT),f.vertexAt(0))
        assertEquals(0.5,s.sampleAt(0).value,0.0)
    }
    @Test fun noLineAcrossAnyInvalidQuality() {
        for(q in listOf(SampleQuality.MISSING,SampleQuality.INVALID,SampleQuality.WARMUP,SampleQuality.SATURATED)) {
            val s=trace(doubleArrayOf(0.0,0.0,0.0,0.0,0.0),quality=listOf(SampleQuality.VALID,SampleQuality.VALID,q,SampleQuality.VALID,SampleQuality.VALID))
            val f=FramePlanner.plan(s,4*sec,scroll())
            assertEquals(listOf(VertexOp.MOVE,VertexOp.LINE,VertexOp.MOVE,VertexOp.LINE),vertices(f).map{it.op})
            assertEquals(listOf(0f,100f,300f,400f),vertices(f).map{it.x})
        }
    }
    @Test fun validZeroAndInvalidNumericAreDistinct() {
        val f=FramePlanner.plan(trace(doubleArrayOf(0.0,Double.NaN,0.0,Double.POSITIVE_INFINITY,0.0)),4*sec,scroll())
        assertEquals(listOf(0f,200f,400f),vertices(f).map{it.x})
        assertTrue(vertices(f).all{it.op==VertexOp.POINT && it.y==100f})
    }
    @Test fun clipsCrossingRatherThanFlatteningToRails() {
        val f=FramePlanner.plan(trace(doubleArrayOf(-2.0,2.0,3.0)),2*sec,scroll())
        assertEquals(2,f.size)
        assertEquals(225f,f.vertexAt(0).x,0.001f)
        assertEquals(275f,f.vertexAt(1).x,0.001f)
        assertEquals(200f,f.vertexAt(0).y,0.001f)
        assertEquals(0f,f.vertexAt(1).y,0.001f)
    }
    @Test fun sweepCrossesSeamAsSeparateSegments() {
        val f=FramePlanner.plan(trace(doubleArrayOf(-0.5,0.5),offset=3500_000_000L),4500_000_000L,sweep())
        val v=vertices(f)
        assertEquals(listOf(VertexOp.MOVE,VertexOp.LINE,VertexOp.MOVE,VertexOp.LINE),v.map{it.op})
        assertEquals(listOf(350f,400f,0f,50f),v.map{it.x})
        assertEquals(v[1].y,v[2].y,0.001f)
        assertEquals(50f,f.headX!!,0.001f)
    }
    @Test fun exactSeamSampleIsVisibleAtZero() {
        val f=FramePlanner.plan(trace(doubleArrayOf(0.0,0.5),offset=3*sec),4*sec,sweep())
        assertTrue(vertices(f).any{it.op==VertexOp.POINT && it.x==0f && it.y==50f})
    }
    @Test fun negativePhaseAndExcludedEraseEndpoint() {
        val v=sweep(origin=3*sec)
        assertEquals(sec,v.headPhase(0))
        val f=FramePlanner.plan(trace(doubleArrayOf(0.1,0.2,0.3,0.4)),3*sec,v)
        // Lower endpoint is 0, head is phase 0; erase is (0,1s].
        assertFalse(f.erasedColumn(100))
        assertTrue(f.erasedColumn(99))
        assertFalse(vertices(f).any{it.op==VertexOp.POINT && it.x==100f})
    }
    @Test fun exactPixelCenterOracleMatchesBigInteger() {
        val random=Random(42)
        repeat(100) {
            val width=random.nextInt(2,4097)
            val t=random.nextLong(sec,10*sec)
            val e=(t+width-1)/width + random.nextLong(0,t/3)
            val v=Viewport(ViewMode.SWEEP,width,100,t,-1.0,1.0,e,random.nextLong(-5*sec,5*sec))
            val w=random.nextLong(0,MAX_EPOCH_NS)
            val h=v.headPhase(w)
            val b=BigInteger.valueOf(2L*width)
            val mod=b*BigInteger.valueOf(t)
            for(x in listOf(0,width/2,width-1,random.nextInt(width))) {
                val r=(BigInteger.valueOf(2L*x+1)*BigInteger.valueOf(t)-b*BigInteger.valueOf(h)).mod(mod)
                assertEquals(r.signum()>0 && r<=b*BigInteger.valueOf(e),v.erasedColumn(x,w))
            }
        }
        val exact=Viewport(ViewMode.SWEEP,4,10,8,-1.0,1.0,3)
        assertTrue(exact.erasedColumn(1,0)) // center=3, exactly erase end
        assertFalse(exact.erasedColumn(2,0))
        val exactHead=Viewport(ViewMode.SWEEP,4,10,8,-1.0,1.0,2)
        assertFalse(exactHead.erasedColumn(0,1)) // center=head
    }
    @Test fun exactRangesMatchEveryColumnAcrossWrapAndBoundaries(){
        val r=Random(2026)
        val out=IntArray(4)
        fun verify(v:Viewport,w:Long){
            val n=v.erasedRanges(w,out)
            assertTrue(n==0 || n==2 || n==4)
            for(i in 0 until n step 2){
                assertTrue(out[i] in 0 until v.width)
                assertTrue(out[i+1] in out[i]+1..v.width)
                if(i>0)assertTrue(out[i]>=out[i-1])
            }
            for(x in 0 until v.width){
                val actual=(0 until n step 2).any{x>=out[it] && x<out[it+1]}
                assertEquals("viewport=$v watermark=$w column=$x",v.erasedColumn(x,w),actual)
            }
        }
        for(width in 2..12)for(t in 2L..25L)for(e in 1 until t){
            if(e*width<t)continue
            val v=Viewport(ViewMode.SWEEP,width,10,t,-1.0,1.0,e)
            for(w in 0 until t)verify(v,w)
        }
        repeat(500){
            val width=r.nextInt(2,4097)
            val t=r.nextLong(1_000_000,30*sec+1)
            val e=r.nextLong((t+width-1)/width,t)
            verify(Viewport(ViewMode.SWEEP,width,100,t,-1.0,1.0,e,r.nextLong(-MAX_EPOCH_NS,MAX_EPOCH_NS)),r.nextLong(0,MAX_EPOCH_NS))
        }
        verify(sweep(),-1)
        verify(scroll(),0)
    }
    @Test fun pairedPrimitiveCopyIsBitExact(){
        val r=Random(2027)
        repeat(150){
            val values=DoubleArray(500){r.nextDouble(-3.0,3.0)}
            val flags=List(values.size){if(r.nextInt(10)==0)SampleQuality.MISSING else SampleQuality.VALID}
            val s=trace(values,100,quality=flags)
            val vp=if(it%2==0)sweep(origin=r.nextLong(-sec,sec)) else scroll()
            val f=FramePlanner.plan(s,4990_000_000L,vp)
            val a=FloatArray(f.size*4);val b=FloatArray(f.size*2)
            val c=FloatArray(a.size);val d=FloatArray(b.size)
            assertEquals(f.copyPrimitives(a,b),f.copyPrimitivesPaired(c,d))
            assertArrayEquals(a,c,0f);assertArrayEquals(b,d,0f)
        }
    }
    @Test fun fastPlannerMatchesReferenceRawFloatBits(){
        val r=Random(20261211)
        val rates=listOf(SampleRate(1),SampleRate(26),SampleRate(360),SampleRate(1000),
            SampleRate(1000,3),SampleRate(257,2),SampleRate(999983,1000))
        repeat(1200){i ->
            val rate=rates[i%rates.size]
            val n=r.nextInt(1,650)
            val first=r.nextLong(0,300)
            val offset=r.nextLong(0,2*sec)
            val channel=RegularChannel("test",SignalKind.ECG,"mV",RegularTimeline(rate,offset,first+n))
            val values=DoubleArray(n){
                when(r.nextInt(20)){
                    0->Double.NaN
                    1->Double.POSITIVE_INFINITY
                    2->-0.0
                    3->1e13
                    else->r.nextDouble(-3.0,3.0)
                }
            }
            val flags=ByteArray(n){if(i%3==0)SampleQuality.VALID.ordinal.toByte() else SampleQuality.entries[r.nextInt(SampleQuality.entries.size)].ordinal.toByte()}
            val snap=TraceSnapshot(channel,first,values,flags)
            val duration=r.nextLong(1_000_000, 10*sec)
            val width=r.nextInt(2,4097)
            val mode=if(i%2==0)ViewMode.SWEEP else ViewMode.SCROLL
            val erase=if(mode==ViewMode.SWEEP)r.nextLong((duration+width-1)/width,duration)else 0L
            val origin=if(i%5==0)channel.timeline.timeAt(first) else r.nextLong(-MAX_EPOCH_NS,MAX_EPOCH_NS)
            val vp=Viewport(mode,width,r.nextInt(1,4097),duration,-1.0,1.0,erase,origin,i%4==0)
            val mark=when(i%6){0->-1L;1->channel.timeline.lastTimeNs;2->channel.timeline.timeAt(first);3->channel.timeline.timeAt(first)+duration;else->r.nextLong(0,channel.timeline.lastTimeNs+1)}
            val a=FramePlanner.plan(snap,mark,vp)
            val b=FramePlanner.planFastInto(snap,mark,vp,FrameIdentity(0,0,0,0,0),VertexBuffer(n*4+4))
            assertEquals("size case $i",a.size,b.size)
            assertEquals(a.headX?.toRawBits(),b.headX?.toRawBits())
            assertEquals(a.finalMissingX?.toRawBits(),b.finalMissingX?.toRawBits())
            assertEquals(a.historyUnavailable,b.historyUnavailable)
            for(j in 0 until a.size){
                val av=a.vertexAt(j);val bv=b.vertexAt(j)
                assertEquals("op $i/$j",av.op,bv.op)
                assertEquals("x $i/$j",av.x.toRawBits(),bv.x.toRawBits())
                assertEquals("y $i/$j",av.y.toRawBits(),bv.y.toRawBits())
            }
        }
    }

    @Test fun cursorPlannerMatchesReferenceRawFloatBits(){
        val r=Random(20261212)
        val rates=listOf(SampleRate(1),SampleRate(26),SampleRate(360),SampleRate(1000),
            SampleRate(1000,3),SampleRate(257,2),SampleRate(999983,1000))
        repeat(1200){i ->
            val rate=rates[i%rates.size]
            val n=r.nextInt(0,650)
            val first=r.nextLong(0,60_000)
            val offset=r.nextLong(0,2*sec)
            val channel=RegularChannel("test",SignalKind.ECG,"mV",RegularTimeline(rate,offset,first+n))
            val values=DoubleArray(n){
                when(r.nextInt(20)){
                    0->Double.NaN
                    1->Double.POSITIVE_INFINITY
                    2->-0.0
                    3->1e13
                    else->r.nextDouble(-3.0,3.0)
                }
            }
            val flags=ByteArray(n){if(i%3==0)SampleQuality.VALID.ordinal.toByte() else SampleQuality.entries[r.nextInt(SampleQuality.entries.size)].ordinal.toByte()}
            val snap=TraceSnapshot(channel,first,values,flags)
            val duration=r.nextLong(1_000_000, 10*sec)
            val width=r.nextInt(2,4097)
            val mode=if(i%2==0)ViewMode.SWEEP else ViewMode.SCROLL
            val erase=if(mode==ViewMode.SWEEP)r.nextLong((duration+width-1)/width,duration)else 0L
            val origin=if(i%5==0)channel.timeline.timeAt(first) else r.nextLong(-MAX_EPOCH_NS,MAX_EPOCH_NS)
            val vp=Viewport(mode,width,r.nextInt(1,4097),duration,-1.0,1.0,erase,origin,i%4==0)
            val mark=when(i%6){0->-1L;1->channel.timeline.lastTimeNs;2->channel.timeline.timeAt(first);3->channel.timeline.timeAt(first)+duration;else->r.nextLong(0,channel.timeline.lastTimeNs+1)}
            val a=FramePlanner.plan(snap,mark,vp)
            val b=FramePlanner.planCursorInto(snap,mark,vp,FrameIdentity(0,0,0,0,0),VertexBuffer(n*4+4))
            assertEquals("size case $i",a.size,b.size)
            assertEquals(a.headX?.toRawBits(),b.headX?.toRawBits())
            assertEquals(a.finalMissingX?.toRawBits(),b.finalMissingX?.toRawBits())
            assertEquals(a.historyUnavailable,b.historyUnavailable)
            for(j in 0 until a.size){
                val av=a.vertexAt(j);val bv=b.vertexAt(j)
                assertEquals("op $i/$j",av.op,bv.op)
                assertEquals("x $i/$j",av.x.toRawBits(),bv.x.toRawBits())
                assertEquals("y $i/$j",av.y.toRawBits(),bv.y.toRawBits())
            }
        }
    }

    @Test fun waitingAndFutureSamplesAreNotDrawn() {
        val s=trace(doubleArrayOf(0.0,1.0),offset=sec)
        assertEquals(0,FramePlanner.plan(s,-1,sweep()).size)
        assertEquals(0,FramePlanner.plan(s,0,sweep()).size)
        val f=FramePlanner.plan(s,sec,scroll())
        assertEquals(listOf(Vertex(400f,100f,VertexOp.POINT)),vertices(f))
    }
    @Test fun finalMissingAndEvictedHistoryMetadata() {
        val s=trace(doubleArrayOf(0.0,Double.NaN),quality=listOf(SampleQuality.VALID,SampleQuality.MISSING),first=5,total=7)
        val f=FramePlanner.plan(s,6*sec,scroll())
        assertTrue(f.historyUnavailable)
        assertEquals(400f,f.finalMissingX!!,0f)
        assertEquals(1,f.size)
    }
    @Test fun viewportRejectsInvalidGeometry() {
        fun reject(b:()->Unit){try{b();fail("expected rejection")}catch(_:IllegalArgumentException){}}
        reject{Viewport(ViewMode.SWEEP,400,100,sec,-1.0,1.0,0)}
        reject{Viewport(ViewMode.SWEEP,400,100,sec,-1.0,1.0,1)}
        reject{Viewport(ViewMode.SCROLL,0,100,sec,-1.0,1.0)}
        reject{scroll(min=Double.NaN)}
        reject{scroll(min=1.0,max=1.0)}
        reject{FramePlanner.plan(trace(doubleArrayOf(0.0)),0,scroll(30*sec))}
    }
    @Test fun randomizedGeometryIsBoundedAndNeverBridgesWrap() {
        val r=Random(9)
        repeat(100) {
            val values=DoubleArray(500){r.nextDouble(-3.0,3.0)}
            val flags=List(values.size){if(r.nextInt(10)==0)SampleQuality.MISSING else SampleQuality.VALID}
            val s=trace(values,100,quality=flags)
            val vp=sweep(origin=r.nextLong(-sec,sec))
            val f=FramePlanner.plan(s,4990_000_000L,vp)
            assertTrue(f.size<=4*s.size+4)
            val verts=vertices(f)
            for(i in verts.indices){
                val p=verts[i]
                assertTrue(p.x.isFinite() && p.y.isFinite() && p.x in 0f..400f && p.y in 0f..200f)
                if(p.op==VertexOp.LINE) {
                    assertEquals(VertexOp.MOVE,verts[i-1].op)
                    assertTrue(p.x>=verts[i-1].x)
                }
            }
        }
    }

    @Test fun cursorPlannerEmptyCoverageAndExactRightNeighbour(){
        val t=RegularTimeline(SampleRate(360),0,3)
        val channel=RegularChannel("boundary",SignalKind.ECG,"mV",t)
        val id=FrameIdentity(0,0,0,0,0)
        val vp=Viewport(ViewMode.SCROLL,400,200,sec,-1.0,1.0)
        val empty=TraceSnapshot(channel,t.sampleCount,DoubleArray(0),ByteArray(0))
        val snap=TraceSnapshot(channel,0,doubleArrayOf(0.1,0.2,0.3),
            ByteArray(3){SampleQuality.VALID.ordinal.toByte()})
        for(s in listOf(empty,snap))for(mark in listOf(-1L,0L,t.timeAt(1)-1,t.timeAt(1),t.coverageEndNs)){
            val ref=FramePlanner.plan(s,mark,vp,id)
            val candidate=FramePlanner.planCursorInto(s,mark,vp,id,VertexBuffer(s.size*4+4))
            assertEquals(ref.historyUnavailable,candidate.historyUnavailable)
            assertEquals(ref.headX,candidate.headX)
            assertEquals(ref.finalMissingX,candidate.finalMissingX)
            assertEquals(vertices(ref),vertices(candidate))
        }
    }
    @Test fun cursorPlannerMatchesActualReusedRingSnapshots(){
        for(rate in listOf(SampleRate(360),SampleRate(1000,3),SampleRate(1000))){
            val timeline=RegularTimeline(rate,12345,9000)
            val channel=RegularChannel("ring",SignalKind.ECG,"mV",timeline)
            val store=dev.sweepwave.poc.store.TraceStore(channel,2400)
            val buffer=dev.sweepwave.poc.store.SnapshotBuffer(2400)
            val id=FrameIdentity(0,0,0,0,0)
            val writer=VertexBuffer(2400*4+4)
            val views=listOf(scroll(duration=2*sec),sweep(duration=2*sec,erase=100_000_000,origin=-12345))
            var slices=0;var empty=0;var evicted=0
            for(i in 0L until 9000L){
                val quality=if(i%37L in 0L..5L)SampleQuality.MISSING else SampleQuality.VALID
                val raw=if(quality==SampleQuality.VALID)kotlin.math.sin(i*0.071)*2 else Double.NaN
                store.append(dev.sweepwave.poc.source.GeneratedSample(i,timeline.timeAt(i),raw,quality))
                if(i%71L!=0L && i!=8999L)continue
                for(v in views){
                    val mark=timeline.timeAt(i)
                    for(w in listOf(mark,0L,timeline.timeAt(1),mark+100_000_000L)){
                        val s=store.visibleSnapshot(v.lowerTime(w),w,buffer)
                        assertTrue(s.size<=2400)
                        val a=FramePlanner.plan(s,w,v,id)
                        val b=FramePlanner.planCursorInto(s,w,v,id,writer)
                        assertEquals(a.historyUnavailable,b.historyUnavailable)
                        assertEquals(a.headX?.toRawBits(),b.headX?.toRawBits())
                        assertEquals(a.finalMissingX?.toRawBits(),b.finalMissingX?.toRawBits())
                        assertEquals(a.size,b.size)
                        for(j in 0 until a.size){
                            val x=a.vertexAt(j);val y=b.vertexAt(j)
                            assertEquals(x.op,y.op);assertEquals(x.x.toRawBits(),y.x.toRawBits());assertEquals(x.y.toRawBits(),y.y.toRawBits())
                        }
                        if(s.firstSequence>s.retainedFirstSequence && s.size>0 && s.firstSequence+s.size<timeline.sampleCount)slices++
                        if(s.size==0)empty++
                        if(a.historyUnavailable)evicted++
                    }
                }
            }
            assertTrue("sliced cases",slices>0)
            assertTrue("empty cases",empty>0)
            assertTrue("evicted cases",evicted>0)
        }
    }
}
