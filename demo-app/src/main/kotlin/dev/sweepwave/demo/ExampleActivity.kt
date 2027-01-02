package dev.sweepwave.demo

// example:start
import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import dev.sweepwave.android.WaveformView
import dev.sweepwave.poc.api.RegularChannel
import dev.sweepwave.poc.api.SampleQuality
import dev.sweepwave.poc.api.SignalKind
import dev.sweepwave.poc.geometry.ViewMode
import dev.sweepwave.poc.recording.RecordingBuilder
import dev.sweepwave.poc.session.Control
import dev.sweepwave.poc.session.ReplaySession
import dev.sweepwave.poc.signal.FilterStage
import dev.sweepwave.poc.signal.Response
import dev.sweepwave.poc.time.RegularTimeline
import dev.sweepwave.poc.time.SampleRate
import kotlin.math.PI
import kotlin.math.sin

/** The smallest complete use of the SDK. Rotation restarts this screen and rebuilds
 * everything in onCreate; keep a session across rotation with ReplayViewModel instead. */
class ExampleActivity : Activity() {
    private var session: ReplaySession? = null
    private var paused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Main thread: ECG 250 Hz, a 1.2 Hz sine of 0.4 mV; Resp 50 Hz, a 0.25 Hz sine of 0.5.
        // Resp leaves out the seconds 5 to 6 (those slots become MISSING); ECG is SATURATED in second 10 to 11.
        val ecg = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(250), 0, 250 * 20 + 1))
        val resp = RegularChannel("Resp", SignalKind.IMPEDANCE_RESP, null, RegularTimeline(SampleRate(50), 0, 50 * 20 + 1))
        val builder = RecordingBuilder(listOf(ecg, resp), "example")
        for (i in 0 until 250 * 20 + 1) {
            val t = ecg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            val quality = if (i in 2500..2749) SampleQuality.SATURATED else SampleQuality.VALID
            builder.append("ECG", ecg.timeline.timeAt(i.toLong()), 0.4 * sin(2.0 * PI * 1.2 * t), quality)
        }
        for (i in 0 until 50 * 20 + 1) {
            if (i in 250..299) continue // seconds 5 to 6: skipped, a gap never a value
            val t = resp.timeline.timeAt(i.toLong()) / 1_000_000_000.0
            builder.append("Resp", resp.timeline.timeAt(i.toLong()), 0.5 * sin(2.0 * PI * 0.25 * t))
        }
        val recording = builder.build()
        // The session has its own thread for samples and commands; the view draws on the main thread.
        val s = ReplaySession(recording.plan(), source = recording)
        // Display only: the drawn ECG loses its baseline, the samples stay as they are.
        s.setDisplayFilters(mapOf("ECG" to listOf(FilterStage(Response.HIGH_PASS, 0.5))))
        s.submit(Control.START)
        session = s
        val v = WaveformView(this, s)
        var sweep = true
        v.setMode(ViewMode.SWEEP)
        v.setOnClickListener {
            sweep = !sweep
            v.setMode(if (sweep) ViewMode.SWEEP else ViewMode.SCROLL)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(TextView(context).apply { text = "Synthetic sine waves. Not for patient data. Tap: sweep or scroll." })
            addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onStart() {
        super.onStart()
        // Resume only after a pause; a fresh screen already started in onCreate.
        if (paused) { session?.submit(Control.RESUME); paused = false }
    }

    override fun onStop() {
        session?.submit(Control.PAUSE); paused = true
        super.onStop()
    }

    override fun onDestroy() {
        // Returns at once; the session ends on its own threads.
        session?.requestShutdown()
        super.onDestroy()
    }
}
// example:end
