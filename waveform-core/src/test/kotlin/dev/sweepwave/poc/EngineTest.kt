package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.source.*
import dev.sweepwave.poc.time.*
import org.junit.Assert.*
import org.junit.Test

class EngineTest {
    private val ms = 1_000_000L
    private fun channel(id: String="ecg", hz: Long=100, count: Long=201, offset: Long=0) =
        RegularChannel(id,SignalKind.ECG,"mV",RegularTimeline(SampleRate(hz),offset,count))
    private fun engine(c: ManualClock, p: ReplayPlan, f: List<Fault> = emptyList()) =
        SessionEngine(p,c,17,f).also { it.start() }
    private fun drain(e: SessionEngine, quantum: Int=256) {
        var calls=0
        while (e.tick(quantum)) check(++calls < 100_000) { "Did not drain" }
    }
    private fun advance(c: ManualClock,e:SessionEngine,delta:Long, quantum:Int=256) {
        c.advance(delta); drain(e,quantum)
    }
    private fun runToEnd(c:ManualClock,e:SessionEngine,step:Long=20_000_000L,quantum:Int=256) {
        var i=0
        while (e.status().state==EngineState.RUNNING) {
            check(++i<100_000)
            advance(c,e,step,quantum)
        }
        assertEquals(EngineState.ENDED,e.status().state)
    }
    private fun samples(e:SessionEngine,id:String="ecg")=e.snapshot(id).let { s -> (0 until s.size).map(s::sampleAt) }
    private fun counts(e:SessionEngine,id:String="ecg")=e.status().channels.single{it.id==id}.counts

    @Test fun prerollAndInclusiveEndWithoutRenderer() {
        val p=ReplayPlan(listOf(channel()))
        val c=ManualClock(); val e=engine(c,p)
        drain(e); assertEquals(-1L,e.status().watermarkNs); assertEquals(0,e.snapshot("ecg").size)
        advance(c,e,499*ms); assertEquals(-1L,e.status().watermarkNs)
        advance(c,e,ms); assertEquals(0L,e.status().watermarkNs)
        assertEquals(1,e.snapshot("ecg").size)
        runToEnd(c,e)
        assertEquals(p.recordEndNs,e.status().watermarkNs)
        assertEquals(201L,counts(e).valid); assertEquals(0L,counts(e).missing)
        assertEquals(201L,counts(e).attempted); assertEquals(0,counts(e).pending)
    }
    @Test fun finalMissingAndOffsets() {
        val p=ReplayPlan(listOf(channel(count=12),channel("b",10,2,1000*ms)))
        val c=ManualClock(); val e=engine(c,p,listOf(Fault("ecg",1,FaultKind.DROP)))
        advance(c,e,600*ms)
        assertEquals(Availability.BEFORE_START,e.status().channels.single{it.id=="b"}.availability)
        runToEnd(c,e)
        assertEquals(1100*ms,e.status().watermarkNs)
        val s=samples(e); assertEquals(12,s.size)
        assertEquals(SampleQuality.MISSING,s.last().quality)
        assertEquals(1L,counts(e).missing)
        assertEquals(Availability.ENDED_WITH_MISSING,e.status().channels.single{it.id=="ecg"}.availability)
        assertEquals(2L,counts(e,"b").valid)
    }
    @Test fun firstAdmittedWinsAndLateDoesNotRewrite() {
        val p=ReplayPlan(listOf(channel()))
        val f=listOf(Fault("ecg",0,FaultKind.DUPLICATE),Fault("ecg",0,FaultKind.CONFLICT,sampleOffset=2),
            Fault("ecg",1,FaultKind.DELAY,900*ms))
        val c=ManualClock();val e=engine(c,p,f);runToEnd(c,e)
        val s=samples(e);assertEquals(SyntheticSignal(17).sample(p.channels[0],2),s[2])
        assertTrue(s.subList(11,22).all{it.quality==SampleQuality.MISSING})
        val n=counts(e);assertEquals(21L,n.duplicate);assertEquals(1L,n.conflict)
        assertEquals(11L,n.late);assertEquals(11L,n.missing);assertEquals(n.attempted,n.accounted)
    }
    @Test fun exactReviewedDeliveryBoundary() {
        val p=ReplayPlan(listOf(channel(hz=1000,count=2001)))
        // Chunk 10 starts at 1010ms, ends 1110ms. Sample 1020ms belongs to it.
        fun observed(delivery:Long): SampleQuality {
            val c=ManualClock()
            val e=engine(c,p,listOf(Fault("ecg",10,FaultKind.DELAY,delivery-1110*ms)))
            runToEnd(c,e)
            return samples(e)[1020].quality
        }
        assertEquals(SampleQuality.VALID,observed(1575*ms))
        assertEquals(SampleQuality.VALID,observed(1600*ms))
        assertEquals(SampleQuality.MISSING,observed(1601*ms))
    }
    @Test fun stallAndQuantumPartitionEquivalent() {
        val p=ReplayPlan(listOf(channel(hz=1000,count=4001),channel("ppg",64,256)))
        val f=listOf(Fault("ecg",5,FaultKind.DELAY,700*ms),Fault("ppg",2,FaultKind.DUPLICATE))
        val a=ManualClock();val x=engine(a,p,f);runToEnd(a,x)
        val b=ManualClock();val y=engine(b,p,f)
        advance(b,y,1500*ms,17);assertEquals(EngineState.RUNNING,y.status().state)
        advance(b,y,3000*ms,17);assertEquals(EngineState.PAUSED,y.status().state)
        assertEquals(PauseReason.ENGINE_LAG,y.status().pauseReason)
        y.resume();runToEnd(b,y,73*ms,17)
        assertEquals(samples(x),samples(y));assertEquals(samples(x,"ppg"),samples(y,"ppg"))
        assertEquals(x.status().channels,y.status().channels)
        assertEquals(0L,counts(y).overflow)
    }
    @Test fun pauseMidEventRetainsCursorAndAtomicVisibility() {
        val p=ReplayPlan(listOf(channel(hz=1000,count=2001)))
        val c=ManualClock();val e=engine(c,p)
        advance(c,e,500*ms)
        c.advance(100*ms);assertTrue(e.tick(1))
        val before=e.status()
        assertNotNull(before.activeCutoffNs)
        val snapshot=samples(e)
        e.pause();c.advance(3000*ms);assertFalse(e.tick())
        assertEquals(snapshot,samples(e));assertEquals(before.activeCutoffNs,e.status().activeCutoffNs)
        e.resume();runToEnd(c,e,20*ms,13)
        assertEquals(2001L,counts(e).valid);assertEquals(2001L,counts(e).attempted)
    }
    @Test fun restartDiscardsPendingAndHidesOldEpoch() {
        val p=ReplayPlan(listOf(channel()))
        val c=ManualClock();val e=engine(c,p)
        advance(c,e,300*ms)
        assertTrue(counts(e).pending>0)
        e.stop();assertTrue(counts(e).discarded>0);assertEquals(counts(e).attempted,counts(e).accounted)
        try{e.snapshot("ecg");fail("Old trace exposed")}catch(_:IllegalStateException){}
        val old=e.status().epoch;e.start()
        assertEquals(old+1,e.status().epoch);assertEquals(0L,counts(e).attempted)
        assertEquals(0,e.snapshot("ecg").size);assertEquals(-1L,e.status().watermarkNs)
        runToEnd(c,e);assertEquals(201L,counts(e).valid)
    }
    @Test fun trailingSilenceAndQualityAreExplicit() {
        val p=ReplayPlan(listOf(channel(count=401)))
        val f=(3L..20L).map{Fault("ecg",it,FaultKind.DROP)}+Fault("ecg",0,FaultKind.INVALID,sampleOffset=1)
        val c=ManualClock();val e=engine(c,p,f)
        advance(c,e,1500*ms)
        assertEquals(Availability.STALE,e.status().channels.single().availability)
        assertEquals(SampleQuality.INVALID,samples(e)[1].quality)
        assertEquals(1L,counts(e).invalid)
        assertTrue(counts(e).missing>0);assertEquals(counts(e).attempted,counts(e).accounted)
    }
    @Test fun retentionBoundAndDetachedSnapshot() {
        val p=ReplayPlan(listOf(channel(hz=100,count=3501)))
        val c=ManualClock();val e=engine(c,p)
        advance(c,e,1000*ms);val old=e.snapshot("ecg");val first=old.sampleAt(0)
        runToEnd(c,e,500*ms)
        val current=e.snapshot("ecg")
        assertTrue(current.size<=3002);assertTrue(current.firstSequence>0)
        assertEquals(3501L,counts(e).committed);assertTrue(counts(e).evicted>0)
        assertEquals(first,old.sampleAt(0));assertEquals(3500L,current.sampleAt(current.size-1).sequence)
    }
    @Test fun singletonAndOffGridFinalCutoff() {
        val p=ReplayPlan(listOf(channel(count=1,offset=37*ms)))
        val c=ManualClock();val e=engine(c,p);runToEnd(c,e)
        assertEquals(537*ms,e.status().frontierNs)
        assertEquals(37*ms,e.status().watermarkNs)
        assertEquals(1,e.snapshot("ecg").size)
    }

    /** Accelerated logical-time replay; not Android wall-clock endurance. */
    @Test fun acceleratedRetentionAndAccountingAtNormalAndStressRates(){
        val scenarios=listOf(
            ReplayPlan(listOf(
                RegularChannel("ecg",SignalKind.ECG,"mV",RegularTimeline(SampleRate(360),0,216001)),
                RegularChannel("pleth",SignalKind.PLETH,null,RegularTimeline(SampleRate(125),0,75001)),
                RegularChannel("resp",SignalKind.IMPEDANCE_RESP,null,RegularTimeline(SampleRate(50),0,30001)))),
            ReplayPlan((1..12).map{channel("stress"+it,1000,60001)},true)
        )
        for(p in scenarios){
            val start=System.nanoTime()
            val c=ManualClock();val e=engine(c,p)
            var steps=0;var checked=0
            while(e.status().state==EngineState.RUNNING){
                advance(c,e,100*ms,4096)
                steps++
                check(steps<10000)
                val st=e.status()
                assertNull(st.error)
                assertTrue(st.state==EngineState.RUNNING || st.state==EngineState.ENDED)
                for(ch in p.channels){
                    val n=st.channels.single{it.id==ch.id}.counts
                    assertEquals(ch.timeline.expectedThrough(st.watermarkNs),n.committed)
                    assertEquals(n.attempted,n.accounted)
                    assertEquals(0L,n.missing);assertEquals(0L,n.late);assertEquals(0L,n.overflow)
                    if(steps%100==0 || st.state==EngineState.ENDED){
                        val snap=e.snapshot(ch.id)
                        assertTrue(snap.size<=ch.timeline.rate.ceilSamples(30*NS_PER_SECOND)+2)
                        assertEquals(n.committed-n.evicted,snap.size.toLong())
                        if(snap.size>0){
                            val first=snap.sampleAt(0);val last=snap.sampleAt(snap.size-1)
                            assertEquals(n.evicted,first.sequence)
                            assertEquals(n.committed-1,last.sequence)
                            assertEquals(ch.timeline.timeAt(last.sequence),last.timeNs)
                            assertEquals(SyntheticSignal(17).sample(ch,last.sequence),last)
                        }
                        checked++
                    }
                }
            }
            assertEquals(EngineState.ENDED,e.status().state)
            assertEquals(p.recordEndNs,e.status().watermarkNs)
            var committed=0L
            for(ch in p.channels){
                val n=counts(e,ch.id)
                assertEquals(ch.timeline.sampleCount,n.valid)
                assertEquals(0,n.pending);assertTrue(n.evicted>0)
                committed+=n.committed
            }
            println("ENDURANCE_SIM channels=${p.channels.size} virtualNs=${p.recordEndNs} committed=$committed cutoffs=$steps snapshots=$checked hostMs=${(System.nanoTime()-start)/1_000_000}")
        }
    }
}
