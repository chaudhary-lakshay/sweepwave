package dev.sweepwave.poc.session

import dev.sweepwave.poc.analysis.EcgAnalysis
import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.engine.*
import dev.sweepwave.poc.geometry.*
import dev.sweepwave.poc.recording.SessionRecorder
import dev.sweepwave.poc.signal.DisplayFilter
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.source.Fault
import dev.sweepwave.poc.source.SampleSource
import dev.sweepwave.poc.source.SyntheticArtifacts
import dev.sweepwave.poc.store.SnapshotBuffer
import dev.sweepwave.poc.time.*
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

enum class Control { START, PAUSE, RESUME, STOP, RESTART }
enum class Outcome { APPLIED, INVALID_STATE, BUSY, CLOSED, CANCELLED, ERROR }
enum class CloseOutcome { CLOSED, CLOSED_WITH_ERROR }
data class CloseResult(val outcome: CloseOutcome, val unreleased: String? = null)
class Receipt<T> internal constructor() {
    private val future = CompletableFuture<T>()
    val isDone: Boolean get() = future.isDone
    fun await(timeoutMs: Long): T = future.get(timeoutMs, TimeUnit.MILLISECONDS)
    internal fun finish(value: T) { future.complete(value) }
}
class Attachment internal constructor(val generation: Long)
data class FrameMeta(val identity: FrameIdentity, val viewport: Viewport, val watermarkNs: Long,
                     val channelId: String, val headX: Float?, val finalMissingX: Float?,
                     val historyUnavailable: Boolean, val size: Int)
data class PoolStatus(val building: Int, val latest: Int, val drawing: Int, val free: Int)
/** Optional cumulative owner wall-clock instrumentation. Durations are not thread CPU time. */
data class OwnerProfile(val ticks:Long=0,val tickNs:Long=0,val statusNs:Long=0,
    val builds:Long=0,val snapshotNs:Long=0,val geometryNs:Long=0,val buildNs:Long=0)

/** Only one draw lease can be active; no raw frame or pooled array escapes. */
class DrawLease internal constructor(
    private val frames: List<GeometryFrame>,
    val publishedAtNs:Long,
    val publicationSerial:Long,
    private val release: () -> Unit
) : AutoCloseable {
    private var closed = false
    @Synchronized fun channels(): Int { check(!closed); return frames.size }
    @Synchronized fun meta(channel: Int): FrameMeta {
        check(!closed)
        val f = frames[channel]
        return FrameMeta(f.identity,f.viewport,f.watermarkNs,f.channelId,f.headX,f.finalMissingX,f.historyUnavailable,f.size)
    }
    @Synchronized fun vertex(channel: Int, index: Int): Vertex {
        check(!closed); return frames[channel].vertexAt(index)
    }
    @Synchronized fun spanCount(channel: Int): Int {
        check(!closed); return frames[channel].spanCount
    }
    @Synchronized fun span(channel: Int, index: Int): NoDataSpan {
        check(!closed); return frames[channel].spanAt(index)
    }
    @Synchronized fun clipCount(channel: Int): Int {
        check(!closed); return frames[channel].clipCount
    }
    @Synchronized fun clip(channel: Int, index: Int): ClipSpan {
        check(!closed); return frames[channel].clipAt(index)
    }
    @Synchronized fun copyPrimitives(channel:Int, lines:FloatArray, points:FloatArray):Pair<Int,Int> {
        check(!closed);return frames[channel].copyPrimitives(lines,points)
    }
    @Synchronized fun copyPrimitivesPaired(channel:Int,lines:FloatArray,points:FloatArray):Pair<Int,Int>{
        check(!closed);return frames[channel].copyPrimitivesPaired(lines,points)
    }
    @Synchronized fun erased(channel: Int, column: Int): Boolean {
        check(!closed); return frames[channel].erasedColumn(column)
    }
    @Synchronized override fun close() {
        if (!closed) { closed = true; release() }
    }
}

/** A single serialized owner, three preallocated frame groups and one reusable input per channel.
 * Each Android renderer serializes attach, acquire, draw, release and detach on one thread.
 * No UI callbacks are invoked under the gate, or required to advance samples.
 */
class ReplaySession(
    val plan: ReplayPlan,
    clock: MonotonicClock = MonotonicClock { System.nanoTime() },
    seed: Long = 17,
    faults: List<Fault> = emptyList(),
    private val shutdownTimeoutMs: Long = 5000,
    private val profileEnabled:Boolean=false,
    private val fastPlanner:Boolean=false,
    private val cursorPlanner:Boolean=false,
    private val analysis: EcgAnalysis? = null,
    artifacts: SyntheticArtifacts? = null,
    source: SampleSource? = null,
    private val recorder: SessionRecorder? = null
) {
    private class Command(val receipt: Receipt<Outcome>, val control: Control? = null,
                          val filters: Map<String, List<FilterStage>>? = null)
    private data class Config(val token: Attachment, val revision: Long, val views: Map<String,Viewport>)
    private data class Request(val config: Config, val number: Long)
    private class Slot(plan: ReplayPlan) {
        val buffers = plan.channels.associate { c ->
            val cap = (c.timeline.rate.ceilSamples(30 * NS_PER_SECOND)+2).toInt()
            c.id to VertexBuffer(4*cap+4)
        }
        val spanBuffers = plan.channels.associate { c ->
            val cap = (c.timeline.rate.ceilSamples(30 * NS_PER_SECOND)+2).toInt()
            c.id to SpanBuffer(cap + 1)
        }
        var frames: List<GeometryFrame> = emptyList()
        var publishedAtNs=0L
        var publicationSerial=0L
        var building = false
        var latest = false
        var drawing = false
        fun free() = !building && !latest && !drawing
    }
    private val gate = Object()
    private val engine = SessionEngine(plan,clock,seed,faults,artifacts,source)
    private val slots = List(3) { Slot(plan) }
    private val inputs = plan.channels.associate { c ->
        c.id to SnapshotBuffer((c.timeline.rate.ceilSamples(30 * NS_PER_SECOND)+2).toInt())
    }
    private val commands = ArrayDeque<Command>(32)
    private var attachment: Config? = null
    private var attachmentNumber=0L
    private var revision=0L
    private var requestNumber=0L
    private var request: Request?=null
    private var latest: Slot?=null
    private var drawing: Slot?=null
    private var drawingToken: Attachment?=null
    private var retirement: Receipt<Outcome>?=null
    private var retiringToken: Attachment?=null
    private var closing=false
    private var closeReceipt: Receipt<CloseResult>?=null
    private var fatal: String?=null
    private var ownerExited=false
    private var lastPublished: FrameIdentity?=null
    private var publicationSerial=0L
    @Volatile private var publishedStatus = engine.status()
    @Volatile var presentationVersion = 0L
        private set
    private var tickCount=0L
    private var tickNs=0L
    private var statusNs=0L
    private var buildCount=0L
    private var snapshotNs=0L
    private var geometryNs=0L
    private var buildNs=0L
    @Volatile private var profile=OwnerProfile()
    fun ownerProfile():OwnerProfile=profile
    private fun stamp()=if(profileEnabled)System.nanoTime() else 0L
    private fun publishProfile(){if(profileEnabled)profile=OwnerProfile(tickCount,tickNs,statusNs,buildCount,snapshotNs,geometryNs,buildNs)}
    /** The applied display filter choice; empty until the first change. */
    val displayFilters: Map<String, List<FilterStage>> get() = appliedFilters
    @Volatile private var appliedFilters: Map<String, List<FilterStage>> = emptyMap()
    private val owner: Thread
    init {
        require(shutdownTimeoutMs in 1..60_000)
        require(!(fastPlanner && cursorPlanner)){"Select only one experimental planner"}
        analysis?.bind(engine)
        recorder?.bind(engine.plan)
        owner=Thread({ runOwner() },"sweepwave-owner").apply { isDaemon=true }
        owner.start()
    }

    /** A shutdown request is irreversible, even while cleanup is still pending. */
    val isClosing: Boolean get() = synchronized(gate) { closing }

    fun status(): EngineStatus = publishedStatus
    fun submit(control: Control): Receipt<Outcome> = synchronized(gate) {
        val r=Receipt<Outcome>()
        when {
            closing -> r.finish(Outcome.CLOSED)
            commands.size>=32 -> r.finish(Outcome.BUSY)
            else -> { commands.addLast(Command(r,control)); gate.notifyAll() }
        }
        r
    }

    private fun validated(views: Map<String,Viewport>): Map<String,Viewport> {
        require(views.isNotEmpty() && views.keys.all { key -> plan.channels.any{it.id==key} })
        for ((id,v) in views) {
            val t=plan.channels.first{it.id==id}.timeline
            val interval=(NS_PER_SECOND*t.rate.denominator+t.rate.numerator-1)/t.rate.numerator
            require(v.durationNs<=30*NS_PER_SECOND-interval)
        }
        return Collections.unmodifiableMap(LinkedHashMap(views))
    }

    fun attach(views: Map<String,Viewport>): Attachment {
        val config=validated(views)
        return synchronized(gate) {
            check(!closing && attachment==null)
            val token=Attachment(Math.incrementExact(attachmentNumber)).also{attachmentNumber=it.generation}
            attachment=Config(token,++revision,config)
            invalidateLatest()
            enqueueRequest(attachment!!)
            token
        }
    }
    fun configure(token: Attachment, views: Map<String,Viewport>): Boolean {
        val v=validated(views)
        return synchronized(gate) {
            if(closing || attachment?.token!=token) return@synchronized false
            attachment=Config(token,++revision,v)
            invalidateLatest()
            enqueueRequest(attachment!!)
            true
        }
    }
    fun requestFrame(token: Attachment): Boolean = synchronized(gate) {
        val c=attachment
        if(closing || c?.token!=token) false else { enqueueRequest(c); true }
    }
    private fun enqueueRequest(c: Config) {
        request=Request(c,++requestNumber)
        gate.notifyAll()
    }
    private fun invalidateLatest() {
        presentationVersion++
        latest?.latest=false
        latest=null
        lastPublished=null
        request=null
    }

    /** Detach invalidates publication immediately; receipt waits for any old draw lease. */
    fun detach(token: Attachment): Receipt<Outcome> = synchronized(gate) {
        val r=Receipt<Outcome>()
        if(attachment?.token!=token) {
            if(retiringToken==token) return@synchronized retirement!!
            r.finish(Outcome.INVALID_STATE);return@synchronized r
        }
        attachment=null
        invalidateLatest()
        if(drawingToken==token) { retirement=r;retiringToken=token }
        else r.finish(Outcome.APPLIED)
        gate.notifyAll()
        r
    }

    fun acquire(token: Attachment): DrawLease? = synchronized(gate) {
        val slot=latest
        if(closing || attachment?.token!=token || drawing!=null || slot==null) return@synchronized null
        slot.drawing=true; drawing=slot; drawingToken=token
        DrawLease(slot.frames,slot.publishedAtNs,slot.publicationSerial) {
            synchronized(gate) {
                slot.drawing=false;drawing=null;drawingToken=null
                if(retiringToken==token){retirement?.finish(Outcome.APPLIED);retirement=null;retiringToken=null}
                gate.notifyAll()
            }
        }
    }

    fun poolStatus(): PoolStatus = synchronized(gate) {
        PoolStatus(slots.count{it.building},slots.count{it.latest},slots.count{it.drawing},slots.count{it.free()})
    }

    /** Caller-thread check, then the same bounded queue as submit; legal in every state. */
    fun setDisplayFilters(filters: Map<String, List<FilterStage>>): Receipt<Outcome> {
        // An unknown channel or a bad frequency throws here and changes nothing.
        for ((id, stages) in filters) {
            val ch = plan.channels.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown channel: $id")
            if (stages.isNotEmpty()) DisplayFilter(ch.timeline.rate, stages)
        }
        val copy = Collections.unmodifiableMap(filters.mapValues { it.value.toList() })
        return synchronized(gate) {
            val r = Receipt<Outcome>()
            when {
                closing -> r.finish(Outcome.CLOSED)
                commands.size >= 32 -> r.finish(Outcome.BUSY)
                else -> { commands.addLast(Command(r, filters = copy)); gate.notifyAll() }
            }
            r
        }
    }

    private fun apply(c: Command) {
        val filters = c.filters
        if (filters != null) {
            engine.setDisplayFilters(filters)
            appliedFilters = filters
            // Drop the latest frame and ask for a new one, also while paused.
            synchronized(gate) {
                invalidateLatest()
                if (!closing) attachment?.let { enqueueRequest(it) }
            }
            c.receipt.finish(Outcome.APPLIED)
            return
        }
        val action = c.control!!
        val current=publishedStatus.state
        val legal=when(action) {
            Control.START->current==EngineState.IDLE || current==EngineState.STOPPED
            Control.PAUSE->current==EngineState.RUNNING
            Control.RESUME->current==EngineState.PAUSED
            Control.STOP->true
            Control.RESTART->current!=EngineState.ERROR
        }
        if(!legal){c.receipt.finish(Outcome.INVALID_STATE);return}
        try {
            when(action) {
                Control.START->engine.start()
                Control.PAUSE->engine.pause()
                Control.RESUME->engine.resume()
                Control.STOP->engine.stop()
                Control.RESTART->engine.restart()
            }
            publishedStatus=engine.status()
            if(action in listOf(Control.START,Control.STOP,Control.RESTART)) synchronized(gate) {
                invalidateLatest()
                if(!closing && action!=Control.STOP) attachment?.let{enqueueRequest(it)}
            }
            c.receipt.finish(Outcome.APPLIED)
        } catch(t: Throwable) {
            c.receipt.finish(Outcome.ERROR);throw t
        }
    }

    private fun produce() {
        val job: Pair<Request,Slot> = synchronized(gate) {
            val r=request ?: return
            if(closing) return
            val st=publishedStatus
            if(st.state==EngineState.STOPPED || st.state==EngineState.ERROR){request=null;return}
            val old=lastPublished
            if(old!=null && old.epoch==st.epoch && old.attachment==r.config.token.generation &&
                old.config==r.config.revision && old.commit==st.frontierNs) { request=null;return }
            val free=slots.firstOrNull{it.free()} ?: return
            free.building=true
            request=null
            r to free
        }
        val (r,slot)=job
        try {
            val st=publishedStatus
            val id=FrameIdentity(st.epoch,r.config.token.generation,r.config.revision,st.frontierNs,r.number)
            val buildStart=stamp()
            val frames=plan.channels.mapNotNull { c ->
                val v=r.config.views[c.id] ?: return@mapNotNull null
                val t0=stamp()
                val snapshot=engine.visibleDisplaySnapshot(c.id,v.lowerTime(st.watermarkNs),st.watermarkNs,inputs.getValue(c.id))
                val t1=stamp()
                val frame=if(cursorPlanner)FramePlanner.planCursorInto(snapshot,st.watermarkNs,v,id,slot.buffers.getValue(c.id),slot.spanBuffers.getValue(c.id))
                else if(fastPlanner)FramePlanner.planFastInto(snapshot,st.watermarkNs,v,id,slot.buffers.getValue(c.id),slot.spanBuffers.getValue(c.id))
                else FramePlanner.planInto(snapshot,st.watermarkNs,v,id,slot.buffers.getValue(c.id),slot.spanBuffers.getValue(c.id))
                if(profileEnabled){snapshotNs+=t1-t0;geometryNs+=System.nanoTime()-t1}
                frame
            }
            if(profileEnabled){buildCount++;buildNs+=System.nanoTime()-buildStart}
            synchronized(gate) {
                if(!closing && attachment==r.config && publishedStatus.epoch==id.epoch) {
                    latest?.latest=false
                    slot.frames=frames
                    slot.publishedAtNs=System.nanoTime();slot.publicationSerial=++publicationSerial
                    slot.latest=true; latest=slot;lastPublished=id;presentationVersion++
                }
            }
        } finally {
            synchronized(gate){slot.building=false;gate.notifyAll()}
        }
    }

    private fun runOwner() {
        try {
            while(true) {
                val command=synchronized(gate){if(closing) null else commands.pollFirst()}
                if(synchronized(gate){closing}) {
                    command?.receipt?.finish(Outcome.CANCELLED)
                    break
                }
                if(command!=null) apply(command)
                val t0=stamp()
                val more=engine.tick()
                val t1=stamp()
                val before=publishedStatus
                publishedStatus=engine.status()
                recorder?.step(engine,publishedStatus)
                if(profileEnabled){tickCount++;tickNs+=t1-t0;statusNs+=System.nanoTime()-t1}
                if(publishedStatus.state==EngineState.ERROR) throw IllegalStateException(publishedStatus.error)
                if(before.frontierNs!=publishedStatus.frontierNs) synchronized(gate) {
                    if(!closing) attachment?.let{enqueueRequest(it)}
                }
                produce()
                analysis?.step(engine)
                if(profileEnabled && tickCount%25L==0L)publishProfile()
                synchronized(gate) {
                    if(!closing && commands.isEmpty() && !more && request==null) gate.wait(20)
                }
            }
        } catch(t:Throwable) {
            synchronized(gate){fatal=t.javaClass.simpleName+": "+(t.message?:"owner failure").take(160)}
            requestShutdown()
        } finally {
            try { engine.stop();publishedStatus=engine.status() } catch(t:Throwable) {
                synchronized(gate){if(fatal==null)fatal="Owner cleanup failed"}
            }
            recorder?.close(fatal != null)
            analysis?.close()
            synchronized(gate) {
                invalidateLatest()
                while(commands.isNotEmpty()) commands.removeFirst().receipt.finish(Outcome.CANCELLED)
                ownerExited=true
                gate.notifyAll()
            }
        }
    }

    /** Reserved shutdown path; caller timeout/interruption cannot cancel cleanup. */
    fun requestShutdown(): Receipt<CloseResult> {
        val r:Receipt<CloseResult>
        synchronized(gate) {
            closeReceipt?.let{return it}
            r=Receipt()
            closeReceipt=r;closing=true;attachment=null
            invalidateLatest()
            while(commands.isNotEmpty())commands.removeFirst().receipt.finish(Outcome.CANCELLED)
            gate.notifyAll()
        }
        Thread({ completeShutdown(r) },"sweepwave-shutdown").apply{isDaemon=true;start()}
        return r
    }
    private fun completeShutdown(receipt:Receipt<CloseResult>) {
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(shutdownTimeoutMs)
        synchronized(gate) {
            while(!ownerExited || drawing!=null || slots.any{it.building || it.latest}) {
                val left=deadline-System.nanoTime()
                if(left<=0) break
                TimeUnit.NANOSECONDS.timedWait(gate,left)
            }
        }
        val left=deadline-System.nanoTime()
        if(left>0 && owner.isAlive) owner.join(TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(1))
        synchronized(gate) {
            val issues=mutableListOf<String>()
            fatal?.let{issues.add(it)}
            if(!ownerExited || owner.isAlive)issues.add("owner")
            if(drawing!=null)issues.add("draw lease")
            if(slots.any{it.building || it.latest})issues.add("frame slot")
            receipt.finish(if(issues.isEmpty())CloseResult(CloseOutcome.CLOSED)
                else CloseResult(CloseOutcome.CLOSED_WITH_ERROR,issues.joinToString(", ")))
        }
    }
}
