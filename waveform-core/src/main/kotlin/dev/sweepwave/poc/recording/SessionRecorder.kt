package dev.sweepwave.poc.recording

import dev.sweepwave.poc.api.ReplayPlan
import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.engine.EngineState
import dev.sweepwave.poc.engine.EngineStatus
import dev.sweepwave.poc.engine.SessionEngine

/**
 * Copies every committed raw slot of a session run into a [RecordingBuilder],
 * in the session's own thread and only after a slot is final. A problem here
 * never ends the session; the state says what happened.
 */
class SessionRecorder internal constructor(
    val note: String,
    private val maxSlots: Int
) {
    enum class State { RECORDING, ENDED, STOPPED, FULL, FAILED }

    constructor(note: String = "") : this(note, RecordingBuilder.MAX_SLOTS)

    private val lock = Any()
    private var builder: RecordingBuilder? = null
    // The bound plan channels, in builder channel-number order.
    private var chans: List<RegularChannel> = emptyList()
    // Next sequence to copy, per builder channel index.
    private var copied = LongArray(0)
    private var firstEpoch = 0L
    private var lastWatermark = -1L
    private var current = State.RECORDING

    val state: State get() = synchronized(lock) { current }
    val slots: Int get() = synchronized(lock) { builder?.slots ?: 0 }

    /** Bind once to the plan the engine plays. */
    internal fun bind(plan: ReplayPlan) = synchronized(lock) {
        check(builder == null) { "Recorder already bound" }
        val b = RecordingBuilder(plan.channels, note)
        chans = plan.channels
        copied = LongArray(chans.size)
        builder = b
    }

    /** Called by the session owner after each published status; never throws. */
    internal fun step(engine: SessionEngine, status: EngineStatus) = synchronized(lock) {
        val b = builder ?: return@synchronized
        if (current != State.RECORDING) return@synchronized
        try {
            // Nothing recorded before the first start.
            if (status.epoch == 0L || status.state == EngineState.IDLE) return@synchronized
            if (firstEpoch == 0L) firstEpoch = status.epoch
            // A restart or a stop ends the run; one recording covers one run.
            if (status.epoch != firstEpoch || status.state == EngineState.STOPPED) {
                current = State.STOPPED
                return@synchronized
            }
            if (status.state == EngineState.ERROR) {
                current = State.FAILED
                return@synchronized
            }
            if (status.watermarkNs != lastWatermark) {
                lastWatermark = status.watermarkNs
                for (i in chans.indices) {
                    val id = chans[i].id
                    engine.rawFrom(id, copied[i]) { s ->
                        if (b.slots >= maxSlots) { current = State.FULL; return@rawFrom }
                        b.put(i, s.value, s.quality)
                        copied[i] = s.sequence + 1
                    }
                    if (current == State.FULL) return@synchronized
                }
            }
            if (status.state == EngineState.ENDED) current = State.ENDED
        } catch (t: Throwable) {
            current = State.FAILED
        }
    }

    /** A still recording run at close time becomes FAILED or STOPPED. */
    internal fun close(failed: Boolean) = synchronized(lock) {
        if (current == State.RECORDING) current = if (failed) State.FAILED else State.STOPPED
    }

    /** An unchangeable copy; usable while recording. */
    fun recording(): Recording = synchronized(lock) {
        val b = builder ?: throw IllegalStateException("Recorder was never bound")
        // build() throws when a channel has no slot yet.
        b.build()
    }
}