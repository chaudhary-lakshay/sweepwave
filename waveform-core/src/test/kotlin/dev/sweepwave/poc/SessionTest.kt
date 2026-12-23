package dev.sweepwave.poc

import dev.sweepwave.poc.api.*
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.session.*
import dev.sweepwave.poc.time.*
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private class Clock:MonotonicClock {
        val t=AtomicLong()
        override fun nowNs()=t.get()
        fun ms(n:Long){t.addAndGet(n*1_000_000)}
    }
    private fun plan()=ReplayPlan(listOf(RegularChannel("ecg",SignalKind.ECG,"mV",
        RegularTimeline(SampleRate(100),0,501))))
    private fun view(width:Int=400)=mapOf("ecg" to Viewport(ViewMode.SWEEP,width,100,2*NS_PER_SECOND,-2.0,2.0,100_000_000))
    private fun waitFor(condition:()->Boolean) {
        val end=System.nanoTime()+3*NS_PER_SECOND
        while(!condition()) { if(System.nanoTime()>end) fail("Condition timed out"); Thread.sleep(2) }
    }
    private fun acquire(s:ReplaySession,a:Attachment):DrawLease {
        var lease:DrawLease?=null
        waitFor { lease=s.acquire(a);lease!=null }
        return lease!!
    }
    private fun setup(block:(ReplaySession,Clock)->Unit) {
        val c=Clock();val s=ReplaySession(plan(),c)
        try { block(s,c) } finally { assertEquals(CloseOutcome.CLOSED,s.requestShutdown().await(6000).outcome) }
    }

    @Test fun commitsWithoutRendererAndControlReceipts()=setup { s,c ->
        assertEquals(Outcome.APPLIED,s.submit(Control.START).await(3000))
        c.ms(1000);waitFor{s.status().watermarkNs==500_000_000L}
        assertEquals(Outcome.APPLIED,s.submit(Control.PAUSE).await(3000))
        c.ms(1000);Thread.sleep(40);assertEquals(500_000_000L,s.status().watermarkNs)
        assertEquals(Outcome.APPLIED,s.submit(Control.RESUME).await(3000))
        c.ms(100);waitFor{s.status().watermarkNs==600_000_000L}
    }
    @Test fun detachRetiresOldDrawAndReattachUsesNewToken()=setup { s,c ->
        val a=s.attach(view());s.submit(Control.START).await(3000)
        c.ms(600);waitFor{s.status().watermarkNs>=0}
        val old=acquire(s,a)
        try {
            val d=s.detach(a);assertFalse(d.isDone)
            assertNull(s.acquire(a))
            val b=s.attach(view(300));assertNotEquals(a,b)
            assertFalse(s.requestFrame(a));assertNull(s.acquire(b))
            old.close();assertEquals(Outcome.APPLIED,d.await(3000))
            acquire(s,b).use { assertEquals(b.generation,it.meta(0).identity.attachment) }
        } finally { old.close() }
    }
    @Test fun pausedReplaySurvivesNewViewportAndResumesFromSameEpoch() = setup { s, clock ->
        val portrait = s.attach(view(300))
        assertEquals(Outcome.APPLIED, s.submit(Control.START).await(3000))
        clock.ms(1200)
        waitFor { s.status().watermarkNs == 700_000_000L }
        assertEquals(Outcome.APPLIED, s.submit(Control.PAUSE).await(3000))
        val paused = s.status()
        assertEquals(Outcome.APPLIED, s.detach(portrait).await(3000))
        clock.ms(3000)
        val landscape = s.attach(view(600))
        acquire(s, landscape).use {
            val frame = it.meta(0)
            assertEquals(600, frame.viewport.width)
            assertEquals(landscape.generation, frame.identity.attachment)
            assertEquals(paused.epoch, frame.identity.epoch)
            assertEquals(paused.watermarkNs, frame.watermarkNs)
        }
        assertNull(s.acquire(portrait))
        assertEquals(EngineState.PAUSED, s.status().state)
        assertEquals(Outcome.APPLIED, s.submit(Control.RESUME).await(3000))
        clock.ms(200)
        waitFor { s.status().watermarkNs == 900_000_000L }
        assertEquals(paused.epoch, s.status().epoch)
    }

    @Test fun configureInvalidatesAndFramesCannotRegress()=setup { s,c ->
        val a=s.attach(view());s.submit(Control.START).await(3000)
        c.ms(600);waitFor{s.status().watermarkNs>=0}
        var old:FrameMeta?=null
        acquire(s,a).use{old=it.meta(0)}
        assertTrue(s.configure(a,view(333)))
        acquire(s,a).use{
            val m=it.meta(0);assertEquals(333,m.viewport.width)
            assertTrue(m.identity.config>old!!.identity.config)
        }
        c.ms(100);waitFor{s.status().watermarkNs>=200_000_000L}
        waitFor {
            val lease=s.acquire(a)?:return@waitFor false
            lease.use{it.meta(0).identity.commit>=700_000_000L}
        }
    }
    @Test fun restartInvalidatesOldEpochAndRetainsHeldFrame()=setup { s,c ->
        val a=s.attach(view());s.submit(Control.START).await(3000)
        c.ms(1000);waitFor{s.status().watermarkNs==500_000_000L}
        val l=acquire(s,a)
        try {
            val old=l.meta(0)
            assertEquals(Outcome.APPLIED,s.submit(Control.RESTART).await(3000))
            assertEquals(old,l.meta(0))
            assertEquals(old.identity.epoch+1,s.status().epoch)
        } finally {l.close()}
        acquire(s,a).use{assertEquals(s.status().epoch,it.meta(0).identity.epoch)}
    }
    @Test fun shutdownWaitsForDrawAndRejectsCommands() {
        val c=Clock();val s=ReplaySession(plan(),c)
        val a=s.attach(view());val lease=acquire(s,a)
        try {
            assertEquals(false, s.isClosing)
            val r=s.requestShutdown()
            assertEquals(true, s.isClosing)
            assertSame(r,s.requestShutdown())
            assertFalse(r.isDone);assertEquals(Outcome.CLOSED,s.submit(Control.START).await(100))
            assertNull(s.acquire(a))
            lease.close();assertEquals(CloseOutcome.CLOSED,r.await(3000).outcome)
            assertEquals(3,s.poolStatus().free)
        } finally {lease.close();s.requestShutdown().await(6000)}
    }
    @Test fun timeoutReportsUnreleasedDrawAndDoesNotReopen() {
        val s=ReplaySession(plan(),Clock(),shutdownTimeoutMs=100)
        val a=s.attach(view());val lease=acquire(s,a)
        try {
            val r=s.requestShutdown()
            val result=r.await(3000)
            assertEquals(CloseOutcome.CLOSED_WITH_ERROR,result.outcome)
            assertTrue(result.unreleased!!.contains("draw lease"))
            lease.close();assertEquals(result,r.await(100));assertNull(s.acquire(a))
        } finally {lease.close();s.requestShutdown().await(3000)}
    }
    @Test fun leaseIsIdempotentAndUnreadableAfterClose()=setup {s,_ ->
        val a=s.attach(view());val l=acquire(s,a)
        l.close();l.close()
        try{l.meta(0);fail("Released frame readable")}catch(_:IllegalStateException){}
        assertEquals(0,s.poolStatus().drawing)
    }
    @Test fun poolStaysBoundedUnderConflatedRequests()=setup {s,c ->
        val a=s.attach(view());s.submit(Control.START).await(3000)
        val l=acquire(s,a)
        try {
            repeat(10){c.ms(100);repeat(100){s.requestFrame(a)};Thread.sleep(10)}
            val p=s.poolStatus()
            assertTrue(p.building<=1 && p.latest<=1 && p.drawing<=1 && p.free in 0..3)
            waitFor{s.status().watermarkNs>=500_000_000L}
            assertNull(s.acquire(a))
        }finally{l.close()}
    }
    @Test fun shutdownWithoutAttachmentAndTimedOutWaiter() {
        val s=ReplaySession(plan(),Clock())
        val r=s.requestShutdown()
        try{r.await(0)}catch(_:java.util.concurrent.TimeoutException){}
        assertEquals(CloseOutcome.CLOSED,r.await(3000).outcome)
    }

    @Test fun attachmentTokenCannotCrossSessions() {
        val a=ReplaySession(plan(),Clock())
        val b=ReplaySession(plan(),Clock())
        try {
            val ta=a.attach(view());val tb=b.attach(view())
            assertEquals(ta.generation,tb.generation)
            assertFalse(b.requestFrame(ta))
            assertNull(b.acquire(ta))
            assertEquals(Outcome.INVALID_STATE,b.detach(ta).await(100))
            acquire(b,tb).use { assertEquals(tb.generation,it.meta(0).identity.attachment) }
        } finally {
            assertEquals(CloseOutcome.CLOSED,a.requestShutdown().await(6000).outcome)
            assertEquals(CloseOutcome.CLOSED,b.requestShutdown().await(6000).outcome)
        }
    }
    @Test fun multiChannelFrameSharesCommitAndIdentity() {
        val p=ReplayPlan(plan().channels+RegularChannel("ppg",SignalKind.PLETH,"a.u.",
            RegularTimeline(SampleRate(64),0,321)))
        val c=Clock();val s=ReplaySession(p,c)
        try {
            val a=s.attach(view()+("ppg" to Viewport(ViewMode.SCROLL,200,80,2*NS_PER_SECOND,0.0,2.0)))
            assertEquals(Outcome.INVALID_STATE,s.submit(Control.RESUME).await(3000))
            assertEquals(Outcome.APPLIED,s.submit(Control.START).await(3000))
            c.ms(1000);waitFor{s.status().watermarkNs==500_000_000L}
            waitFor {
                val l=s.acquire(a)?:return@waitFor false
                l.use {
                    if(it.meta(0).watermarkNs!=500_000_000L)return@use false
                    assertEquals(2,it.channels())
                    assertEquals(it.meta(0).identity,it.meta(1).identity)
                    assertEquals(it.meta(0).watermarkNs,it.meta(1).watermarkNs)
                    assertEquals("ppg",it.meta(1).channelId)
                    true
                }
            }
        } finally { assertEquals(CloseOutcome.CLOSED,s.requestShutdown().await(6000).outcome) }
    }
    @Test fun reservedShutdownCancelsFullMailboxEvenWhenOwnerBlocked() {
        val entered=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val armed=java.util.concurrent.atomic.AtomicBoolean(false)
        val clock=MonotonicClock {
            if(armed.get()) {
                entered.countDown()
                check(release.await(10,java.util.concurrent.TimeUnit.SECONDS))
            }
            0L
        }
        val s=ReplaySession(plan(),clock)
        try {
            assertEquals(Outcome.APPLIED,s.submit(Control.START).await(3000))
            armed.set(true)
            assertTrue(entered.await(3,java.util.concurrent.TimeUnit.SECONDS))
            val queued=List(32){s.submit(Control.PAUSE)}
            assertEquals(Outcome.BUSY,s.submit(Control.STOP).await(100))
            val r=s.requestShutdown()
            queued.forEach{assertEquals(Outcome.CANCELLED,it.await(100))}
            assertFalse(r.isDone)
            release.countDown()
            assertEquals(CloseOutcome.CLOSED,r.await(6000).outcome)
        } finally { release.countDown();s.requestShutdown().await(6000) }
    }

    @Test fun conflictingPlannerFlagsAreRejected(){
        try{
            val s=ReplaySession(plan(),Clock(),fastPlanner=true,cursorPlanner=true)
            s.requestShutdown().await(6000)
            fail("conflicting planner flags must be rejected")
        }catch(_:IllegalArgumentException){}
    }
}