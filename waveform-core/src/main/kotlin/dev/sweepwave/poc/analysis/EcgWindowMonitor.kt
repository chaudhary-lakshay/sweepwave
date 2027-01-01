package dev.sweepwave.poc.analysis

import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.EngineStatus
import dev.sweepwave.poc.engine.SessionEngine
import dev.sweepwave.poc.store.TraceSnapshot
import dev.sweepwave.poc.time.NS_PER_SECOND

/**
 * Experimental, opt-in window grid over one ECG channel of a running session.
 * Window k starts at `timeline.firstOffsetNs + k * WINDOW_STRIDE_NS` and is a
 * plain 10 s window; the grid exists only while start + 10 s is inside the
 * recorded coverage. There is no model and no detector here: a window is handed
 * out with a ticket, detections come back through [EcgWindowMonitor.submit],
 * and the owned central span decides who may claim a detection time.
 *
 * Nothing in the app calls this unless a session was given an [EcgAnalysis],
 * which is the only caller and is itself opt-in. No clinical claim, no alarm.
 *
 * One monitor is driven with either [poll] or [claim], never with both: the
 * two share the grid, the expiry rule and the ticket bookkeeping, but a ticket
 * handed out by [claim] carries a detached [TraceSnapshot] so that the window
 * preparation runs on another thread.
 */

/** Grid stride: consecutive windows start 6 s apart and overlap by 4 s. */
const val WINDOW_STRIDE_NS: Long = 6 * NS_PER_SECOND

/** A window owns the central [startNs + OWNED_FROM_NS, startNs + OWNED_TO_NS). */
const val OWNED_FROM_NS: Long = 2 * NS_PER_SECOND
const val OWNED_TO_NS: Long = 8 * NS_PER_SECOND

/**
 * Experimental engineering constant: two strides. A ticket whose window ended
 * more than this long before the watermark is no longer worth a result; it is
 * expired instead of accepted. Not a clinical value.
 */
const val MAX_RESULT_AGE_NS: Long = 12 * NS_PER_SECOND

/** Half-open span of timeline times: contains [fromNs, toNs). */
data class OwnedSpan(val fromNs: Long, val toNs: Long) {
    operator fun contains(timeNs: Long): Boolean = timeNs in fromNs until toNs
}

internal enum class EcgTicketState { OPEN, ACCEPTED, EXPIRED, REJECTED }

/**
 * One handed-out window. A plain class, NOT a data class: identity matters, so
 * only this very ticket object can ever complete its window.
 */
class EcgWindowTicket internal constructor(
    internal val owner: Any,
    val epoch: Long,
    val index: Long,
    val startNs: Long,
) {
    /** End of the full 10 s window, exclusive. */
    val endNs: Long = startNs + WINDOW_NS

    /** The central span this window owns: [startNs + 2 s, startNs + 8 s). */
    val owned: OwnedSpan = OwnedSpan(startNs + OWNED_FROM_NS, startNs + OWNED_TO_NS)

    internal var state: EcgTicketState = EcgTicketState.OPEN
}

/**
 * One monitor event. [Rejected] and [Expired] mean the owned span is
 * UNOBSERVED. That is not the same as "no detections".
 */
sealed interface EcgMonitorEvent {
    val epoch: Long
    val index: Long
    val startNs: Long
    val owned: OwnedSpan
}

/** An accepted window with a fresh open ticket; submit detections on [ticket]. */
class Ready(
    val ticket: EcgWindowTicket,
    val window: EcgWindow,
) : EcgMonitorEvent {
    override val epoch: Long = ticket.epoch
    override val index: Long = ticket.index
    override val startNs: Long = ticket.startNs
    override val owned: OwnedSpan = ticket.owned
}

/** The window was rejected by the gate; the owned span is UNOBSERVED. */
data class Rejected(
    override val epoch: Long,
    override val index: Long,
    override val startNs: Long,
    override val owned: OwnedSpan,
    val reason: EcgRejection,
    val metrics: EcgWindowMetrics?,
) : EcgMonitorEvent

/** The window was accepted but handed out too late; the owned span is UNOBSERVED. */
data class Expired(
    override val epoch: Long,
    override val index: Long,
    override val startNs: Long,
    override val owned: OwnedSpan,
) : EcgMonitorEvent

/** Why a submit was refused. */
enum class EcgRefusal { UNKNOWN_TICKET, STALE_EPOCH, DUPLICATE, TOO_LATE, INVALID_DETECTION }

/** Outcome of [EcgWindowMonitor.submit]. */
sealed interface EcgSubmitResult

/**
 * Detections accepted for this ticket. [detectionTimesNs] is a sorted copy of
 * the submitted times that lie in the owned span, so the caller's list is never
 * kept. [outsideOwned] counts the valid detections dropped because a neighbour
 * window owns that time, and [outsideTimesNs] is a sorted copy of exactly
 * those valid times outside the owned span (inside the full window), for the
 * stitching of boundary zones. An empty [detectionTimesNs] is valid and means
 * "observed, nothing detected".
 */
class Accepted(
    val epoch: Long,
    val index: Long,
    val owned: OwnedSpan,
    val detectionTimesNs: List<Long>,
    val outsideOwned: Int,
    val outsideTimesNs: List<Long>,
) : EcgSubmitResult

/** The submit was refused; see [reason]. */
data class Refused(val reason: EcgRefusal) : EcgSubmitResult

/**
 * One window claimed by [EcgWindowMonitor.claim]: a fresh open ticket and the
 * detached snapshot its window must be prepared from. The preparation itself
 * runs on the analysis thread, never on the owner.
 */
internal class Due(val ticket: EcgWindowTicket, val snapshot: TraceSnapshot)

/** Result of one [EcgWindowMonitor.claim]: expirations first, then due windows. */
internal class EcgClaim(val expired: List<Expired>, val due: List<Due>)

/**
 * Isolated, opt-in state machine walking one ECG channel in continuous 10 s
 * windows every 6 s.
 *
 * Owner-confined: call every method on the same thread as the engine, between
 * engine ticks. Only the window preparation behind [claim] and the model
 * inference may run elsewhere, and they may run only on detached values: the
 * [TraceSnapshot] of a [Due] and the [EcgWindow], both private copies. The
 * monitor itself never leaves the owner thread: [poll] prepares windows inline
 * and [claim] never prepares at all. One monitor is used with either [poll] or
 * [claim], never with both. The monitor never changes the engine or its
 * samples; it only reads [EngineStatus] and [TraceSnapshot] through the
 * supplied functions.
 *
 * Invariant: within one live epoch every due window ends as exactly one of
 * Accepted, Rejected or Expired, provided [poll] (or [claim] followed by a
 * submit or a [reject] per due window) keeps being called; an OPEN ticket is
 * the only other state. Submits may arrive in any index order.
 *
 * A window that is both late and evicted from history is a
 * Rejected(HISTORY_EVICTED) event in [poll] and an [Expired] event in [claim],
 * because [claim] applies the lateness rule before any preparation. In both
 * cases the owned span is UNOBSERVED.
 *
 * Documented limit: the first 2 s of the record and the tail after the last
 * owned span belong to no window. Two neighbouring windows can place one beat
 * on opposite sides of a boundary, so a beat there can be counted twice or
 * lost. All times are integer nanoseconds; ownership uses no floating point.
 */
class EcgWindowMonitor
internal constructor(
    private val channel: RegularChannel,
    private val status: () -> EngineStatus,
    private val snapshot: () -> TraceSnapshot,
) {

    /** Public seam for the app and the bench: delegates to the internal seam. */
    constructor(engine: SessionEngine, channelId: String) : this(
        engine.plan.channels.firstOrNull { it.id == channelId }
            ?: throw IllegalArgumentException("Unknown channel id: $channelId"),
        { engine.status() },
        { engine.snapshot(channelId) },
    )

    private var lastEpoch: Long? = null
    private var nextIndex = 0L
    private val outstanding = mutableListOf<EcgWindowTicket>()

    private fun ownedSpan(startNs: Long) =
        OwnedSpan(startNs + OWNED_FROM_NS, startNs + OWNED_TO_NS)

    private fun committedOf(s: EngineStatus): Long =
        s.channels.first { it.id == channel.id }.counts.committed

    /**
     * Terminal-state handling, epoch reset and expiry of outstanding tickets.
     * Returns null in STOPPED or ERROR (every ticket is dropped); otherwise the
     * current status and the expirations of this call in index order.
     */
    private fun advance(): Pair<EngineStatus?, List<Expired>> {
        val s = status()
        if (s.state == EngineState.STOPPED || s.state == EngineState.ERROR) {
            outstanding.clear()
            return null to emptyList()
        }
        if (s.epoch != lastEpoch) {
            outstanding.clear()
            nextIndex = 0
            lastEpoch = s.epoch
        }
        // Expire tickets whose window ended more than MAX_RESULT_AGE_NS ago.
        val expiring = mutableListOf<EcgWindowTicket>()
        val it = outstanding.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (s.watermarkNs - t.endNs > MAX_RESULT_AGE_NS) {
                t.state = EcgTicketState.EXPIRED
                it.remove()
                expiring += t
            }
        }
        return s to expiring.sortedBy { ticket -> ticket.index }
            .map { t -> Expired(t.epoch, t.index, t.startNs, t.owned) }
    }

    /**
     * The next grid start if its window is fully inside the recorded coverage
     * and fully committed (the committed sample count decides, because the
     * watermark stops at the last sample time), else null. Does not advance.
     */
    private fun dueStart(s: EngineStatus): Long? {
        val timeline = channel.timeline
        val start = timeline.firstOffsetNs + nextIndex * WINDOW_STRIDE_NS
        if (start + WINDOW_NS > timeline.coverageEndNs) return null
        if (committedOf(s) < timeline.expectedThrough(start + WINDOW_NS - 1)) return null
        return start
    }

    /**
     * Advances the grid, preparing every due window on this (owner) thread.
     * Returns the events of this poll in this order: expirations (index
     * order), then due windows in index order. An ended record still delivers
     * its last due windows; ENDED, PAUSED and RUNNING behave the same. In
     * STOPPED or ERROR every ticket is dropped.
     */
    fun poll(): List<EcgMonitorEvent> {
        val (s0, expired) = advance()
        val s = s0 ?: return expired
        val events = mutableListOf<EcgMonitorEvent>()
        events += expired
        var snap: TraceSnapshot? = null
        while (true) {
            val start = dueStart(s) ?: break
            if (snap == null) snap = snapshot()
            when (val result = EcgWindowPreparer.prepare(snap, start)) {
                is RejectedEcgWindow ->
                    events += Rejected(s.epoch, nextIndex, start, ownedSpan(start), result.reason, result.metrics)
                is EcgWindow -> {
                    if (s.watermarkNs - result.startNs - WINDOW_NS > MAX_RESULT_AGE_NS) {
                        events += Expired(s.epoch, nextIndex, start, ownedSpan(start))
                    } else {
                        val ticket = EcgWindowTicket(this, s.epoch, nextIndex, start)
                        outstanding += ticket
                        events += Ready(ticket, result)
                    }
                }
            }
            nextIndex++
        }
        return events
    }

    /**
     * Advances the grid exactly like [poll] but never prepares: every due
     * window that is not already too late (the watermark passed its end by more
     * than MAX_RESULT_AGE_NS) becomes a [Due] with a fresh open ticket and one
     * lazy detached snapshot shared by this call; a late window is an [Expired]
     * with no ticket and no snapshot. A due window that turns out to be
     * rejected once prepared must be completed with [reject]. At most one
     * snapshot is taken per call, and only when a Due is returned.
     */
    internal fun claim(): EcgClaim {
        val (s0, expired) = advance()
        val s = s0 ?: return EcgClaim(expired, emptyList())
        val late = mutableListOf<Expired>()
        late += expired
        val due = mutableListOf<Due>()
        var snap: TraceSnapshot? = null
        while (true) {
            val start = dueStart(s) ?: break
            if (s.watermarkNs - (start + WINDOW_NS) > MAX_RESULT_AGE_NS) {
                late += Expired(s.epoch, nextIndex, start, ownedSpan(start))
            } else {
                if (snap == null) snap = snapshot()
                val ticket = EcgWindowTicket(this, s.epoch, nextIndex, start)
                outstanding += ticket
                due += Due(ticket, snap)
            }
            nextIndex++
        }
        return EcgClaim(late, due)
    }

    /**
     * The checks shared by [submit] and [reject], in exactly this order:
     * unknown owner, stale epoch, duplicate (an ACCEPTED or REJECTED ticket),
     * too late (an EXPIRED ticket or an age beyond MAX_RESULT_AGE_NS).
     */
    private fun refusal(ticket: EcgWindowTicket): EcgRefusal? {
        if (ticket.owner !== this) return EcgRefusal.UNKNOWN_TICKET
        val s = status()
        if (s.state == EngineState.STOPPED || s.state == EngineState.ERROR || s.epoch != ticket.epoch)
            return EcgRefusal.STALE_EPOCH
        if (ticket.state == EcgTicketState.ACCEPTED || ticket.state == EcgTicketState.REJECTED)
            return EcgRefusal.DUPLICATE
        if (ticket.state == EcgTicketState.EXPIRED || s.watermarkNs - ticket.endNs > MAX_RESULT_AGE_NS)
            return EcgRefusal.TOO_LATE
        return null
    }

    /**
     * Completes one ticket. The refusal checks are the shared ones, in order:
     * unknown owner, stale epoch, duplicate, too late, then the invalid
     * detection time. A time outside the full window [startNs, endNs) refuses
     * the whole submit and leaves the ticket OPEN, so a corrected submit is
     * possible.
     */
    fun submit(ticket: EcgWindowTicket, detectionTimesNs: List<Long>): EcgSubmitResult {
        refusal(ticket)?.let { return Refused(it) }
        for (t in detectionTimesNs) {
            if (t < ticket.startNs || t >= ticket.endNs) return Refused(EcgRefusal.INVALID_DETECTION)
        }
        ticket.state = EcgTicketState.ACCEPTED
        outstanding.remove(ticket)
        val ownedTimes = detectionTimesNs.filter { it in ticket.owned }.sorted()
        val outsideTimes = detectionTimesNs.filter { it !in ticket.owned }.sorted()
        return Accepted(ticket.epoch, ticket.index, ticket.owned, ownedTimes,
            detectionTimesNs.size - ownedTimes.size, outsideTimes)
    }

    /**
     * Completes a claimed ticket as gate-rejected on the analysis thread's
     * result: null when the ticket was OPEN and is now REJECTED and removed
     * from outstanding; otherwise the reason of the refusal, in the shared
     * check order of [submit] — the ticket state does not change. A REJECTED
     * ticket can never be accepted by a later [submit]: that is refused
     * DUPLICATE.
     */
    internal fun reject(ticket: EcgWindowTicket): EcgRefusal? {
        refusal(ticket)?.let { return it }
        ticket.state = EcgTicketState.REJECTED
        outstanding.remove(ticket)
        return null
    }
}