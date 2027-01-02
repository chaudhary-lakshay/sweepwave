package dev.sweepwave.android

import android.content.Context
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.session.Attachment
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import java.util.concurrent.locks.LockSupport

/** Experimental benchmark host. Only callbacks touch the view, only the worker owns the lease. */
class WaveformSurface(
    context: Context,
    private val session: ReplaySession,
    private val style: TraceStyle,
    private val profile: Boolean,
    private val onFramePosted: ((Long, Long) -> Unit)? = null,
    private val onFrameWork: ((Long, Long) -> Unit)? = null
) : SurfaceView(context), SurfaceHolder.Callback {
    private data class Layout(val w: Int, val h: Int, val mode: ViewMode)
    private var layoutSpec = Layout(0, 0, ViewMode.SWEEP)
    private var worker: Worker? = null

    init {
        holder.addCallback(this)
        contentDescription = "Synthetic waveforms"
    }

    fun setMode(mode: ViewMode) {
        if (layoutSpec.mode != mode) update(layoutSpec.copy(mode = mode))
    }

    private fun update(layout: Layout) {
        layoutSpec = layout
        worker?.let { it.request = layout; LockSupport.unpark(it) }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        check(worker == null)
        val scene = WaveformScene(session, resources.displayMetrics.density, style, profile,
            profileTag = "SweepWorkerProfile")
        worker = Worker(holder, scene, session, profile, onFramePosted, onFrameWork).also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        update(Layout(width, height, layoutSpec.mode))
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val thread = worker ?: return
        worker = null
        layoutSpec = layoutSpec.copy(w = 0, h = 0)
        thread.stopping = true
        LockSupport.unpark(thread)
        // SurfaceHolder requires all drawing to finish before this callback returns.
        val start = System.nanoTime()
        var interrupted = false
        while (thread.isAlive) {
            try { thread.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (profile) Log.i("SweepSurface", "stopped waitMs=" + (System.nanoTime()-start)/1_000_000)
    }

    private class Worker(
        private val target: SurfaceHolder,
        private val scene: WaveformScene,
        private val session: ReplaySession,
        private val profile: Boolean,
        private val onFramePosted: ((Long, Long) -> Unit)?,
        private val onFrameWork: ((Long, Long) -> Unit)?
    ) : Thread("sweep-surface") {
        @Volatile var stopping = false
        @Volatile var request: Layout? = null
        private var active: Layout? = null
        private var token: Attachment? = null
        private var seen = -1L
        private var lastSerial = -1L
        private var posts = 0L
        private var skipped = 0L
        private var lastPost = 0L
        private var seenFilters: Map<String, List<FilterStage>>? = null

        override fun run() {
            try {
                while (!stopping && !session.isClosing) {
                    // A filter change alters the pleth range; reconfigure with the same layout.
                    val filters = session.displayFilters
                    if (filters !== seenFilters) { seenFilters = filters; active = null }
                    val layout = request
                    if (layout != null && layout != active) {
                        val views = scene.viewports(layout.w, layout.h, layout.mode)
                        val a = token
                        if (views == null) {
                            if (a != null) session.detach(a)
                            token = null
                        } else if (a == null) {
                            // A previous host may still be finishing its final draw.
                            try {
                                token = session.attach(views)
                            } catch (busy: IllegalStateException) {
                                if (session.isClosing) break
                                LockSupport.parkNanos(25_000_000L)
                                continue
                            }
                        } else if (!session.configure(a, views)) break
                        active = layout
                        seen = -1L
                    }
                    val version = session.presentationVersion
                    val a = token
                    if (!stopping && a != null && seen != version) draw(a, version)
                    LockSupport.parkNanos(25_000_000L)
                }
            } catch (e: IllegalStateException) {
                if (!stopping && !session.isClosing) throw e
            } finally {
                token?.let { session.detach(it) }
                scene.clear()
            }
        }

        private fun draw(a: Attachment, version: Long) {
            session.acquire(a)?.use { lease ->
                if (stopping || request != active) return
                val start = System.nanoTime()
                val canvas = target.lockHardwareCanvas() ?: return
                val locked = System.nanoTime()
                val drawn: Long
                try {
                    // Never post a blank canvas on a concurrent mode switch.
                    canvas.drawColor(scene.backgroundColor)
                    scene.drawChannels(canvas, lease)
                    drawn = System.nanoTime()
                } finally {
                    target.unlockCanvasAndPost(canvas)
                }
                seen = version
                // Frame work: post end time and duration before lock to after post, both in ns.
                val postedEnd = System.nanoTime()
                onFrameWork?.invoke(postedEnd, postedEnd - start)
                // Monotonic replay time and publication-to-post delay, both in ns.
                onFramePosted?.invoke(lease.meta(0).watermarkNs, System.nanoTime() - lease.publishedAtNs)
                if (profile) {
                    val now = System.nanoTime()
                    val serial = lease.publicationSerial
                    if (lastSerial >= 0) skipped += (serial - lastSerial - 1).coerceAtLeast(0)
                    lastSerial = serial
                    val gap = if (lastPost == 0L) 0 else (now-lastPost)/1000
                    lastPost = now
                    posts++
                    Log.i("SweepSurface", "posts=$posts skipped=$skipped gapUs=$gap " +
                        "lockUs=" + (locked-start)/1000 + " drawUs=" + (drawn-locked)/1000 +
                        " postUs=" + (now-drawn)/1000 + " workUs=" + (now-start)/1000 + " ageUs=" + (now-lease.publishedAtNs)/1000)
                }
            }
        }
    }
}