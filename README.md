# SweepWave — independent synthetic waveform POC

## What it is

An educational Android waveform replay library and demo for synthetic ECG, plethysmograph and impedance respiration signals, written in Kotlin.

What it can do: show synthetic or own recorded samples at several sample rates, sample states and display filters; record a run; replay a saved recording; export the recording file through the system's create-document screen.

What it is not: no live sensor input, no patient data, no diagnosis or clinical use, not published, and no licence for distribution yet. See [docs/provenance.md](docs/provenance.md).

## Modules

- `waveform-core`: pure Kotlin/JVM rational sample timing, deterministic synthetic source and fault injection, fixed-grid replay engine, bounded primitive stores, geometry planner, frame leases, single-owner session, and the recording file format. Nothing beside the Kotlin standard library.
- `waveform-android`: Canvas-based sweep/scroll view and renderer; opt-in benchmark rendering experiments. Depends on `waveform-core`.
- `demo-app`: Compose-hosted offline demonstration with pause, restart, scroll/sweep and quality diagnostics. Depends on `waveform-android`, and with it on `waveform-core`.
- `ecg-native`: optional JVM library for offline ECG experiments. It is only built into the benchmark app, and only when the build is given `-PecgNativeLibs`; the repository and the default APK contain neither the model nor a built library. Depends on `waveform-core`.

To use them from another Gradle project: include `waveform-core` and `waveform-android` as source or in a composite build. There are no published artifacts.

## Build and test

JDK 17, Gradle wrapper 8.11.1, Kotlin 2.2.0, AGP 8.10.1, Android SDK 35 (minSdk 26). Set the local SDK path in `local.properties` or environment. On Windows:

```powershell
.\gradlew.bat :waveform-core:test :demo-app:assembleDebug
.\gradlew.bat :waveform-core:plannerMicrobench
.\gradlew.bat :demo-app:assembleBenchmark
```

Use `./gradlew` on Linux/macOS. Use `--offline` only when dependencies are already cached. The `ecg-native` tests skip when no `-PecgHostLib=<path>` is given. Debug package `dev.sweepwave.demo`; separate debug-signed, non-debuggable benchmark package `dev.sweepwave.demo.benchmark`. No publishing configuration or release distribution.

## Quickstart (JVM, no Android)

The block below is the marked code of `QuickstartTest.kt` in `waveform-core`; it is compiled and run as a test. It needs these imports: `dev.sweepwave.poc.api.RegularChannel`, `dev.sweepwave.poc.api.SampleQuality`, `dev.sweepwave.poc.api.SignalKind`, `dev.sweepwave.poc.recording.Recording`, `dev.sweepwave.poc.recording.RecordingBuilder`, `dev.sweepwave.poc.session.Control`, `dev.sweepwave.poc.session.ReplaySession`, `dev.sweepwave.poc.signal.FilterStage`, `dev.sweepwave.poc.signal.Response`, `dev.sweepwave.poc.time.ManualClock`, `dev.sweepwave.poc.time.RegularTimeline`, `dev.sweepwave.poc.time.SampleRate`, `java.io.ByteArrayInputStream`, `java.io.ByteArrayOutputStream`, `kotlin.math.PI`, `kotlin.math.sin`.

```kotlin
// quickstart:start
// Two channels: ECG 250 Hz in mV and PLETH 100 Hz without a unit.
val ecg = RegularChannel("ECG", SignalKind.ECG, "mV", RegularTimeline(SampleRate(250), 0, 501))
val ppg = RegularChannel("PLETH", SignalKind.PLETH, null, RegularTimeline(SampleRate(100), 0, 201))
val builder = RecordingBuilder(listOf(ecg, ppg))
// Sine values by timeline time; channels may come in any order.
for (i in 0 until 201) {
    val t = ppg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
    builder.append("PLETH", ppg.timeline.timeAt(i.toLong()), 0.5 + 0.5 * sin(2 * PI * t))
}
for (i in 0 until 501) {
    if (i in 125..249) continue // A skipped stretch of 0.5 s in the ECG.
    val t = ecg.timeline.timeAt(i.toLong()) / 1_000_000_000.0
    val q = if (i in 300..349) SampleQuality.SATURATED else SampleQuality.VALID
    builder.append("ECG", ecg.timeline.timeAt(i.toLong()), sin(2 * PI * 1.5 * t), q)
}
// Save as text, read back, then replay the file with a high-pass display filter on the ECG.
val recording = builder.build()
val bytes = ByteArrayOutputStream()
recording.writeTo(bytes)
val replayed = Recording.read(ByteArrayInputStream(bytes.toByteArray()))
val clock = ManualClock()
val session = ReplaySession(replayed.plan(), clock, source = replayed)
session.setDisplayFilters(mapOf("ECG" to listOf(FilterStage(Response.HIGH_PASS, 0.5)))).await(5000)
session.submit(Control.START).await(5000)
// quickstart:end
```

Rules a caller must know:

- A timestamp must be exactly on the grid of its channel; compute it with `timeline.timeAt(i)`. Nothing is moved, resampled or interpolated.
- Time must increase within a channel; a repeated or older timestamp is refused. Channels may come in any order.
- Skipped grid times become MISSING slots. They are counted and never filled with a value.
- The five states are VALID, MISSING, INVALID, SATURATED and WARMUP.
- A value that is not finite (NaN or infinity) or larger than 1e12 in size is kept with its value but marked INVALID, whatever quality was given.
- A refused call throws and changes nothing.
- Limits: 1,000,000 slots in all, 1 to 12 channels, 64 MiB for a file.
- Display filters never change samples or recordings; they are a second, display-only trace.

## Android view

The block below is `ExampleActivity.kt` exactly, between its markers.

```kotlin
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
```

Threads and lifecycle:

- `ReplaySession` starts its own daemon owner thread that ticks the engine, applies commands and builds frames.
- `WaveformView` is a plain view that draws in `onDraw` on the main thread. The SurfaceView renderer used by the benchmark app runs attach, acquire, draw and release on its own worker thread.
- `submit()` and `setDisplayFilters()` return a `Receipt` and are safe from any thread. `setDisplayFilters` throws at the calling thread on an unknown channel or a bad frequency and changes nothing.
- `status()` is a snapshot: a read of the last published status, never a live lock.
- The app closes the session: `ExampleActivity` calls `requestShutdown()` in `onDestroy`; the demo's `ReplayViewModel` calls it when the ViewModel is cleared or replaced.
- Rotation: keep the session in a `ReplayViewModel` (as the demo's `MainActivity` does); `ExampleActivity` does not and rebuilds everything in `onCreate`.
- `onStop` submits `Control.PAUSE`; `onStart` resumes only after a pause.

## Record, save, replay, export

This snippet is a sketch, not compiled by a test; the demo's `RecordingsActivity.kt` and `RecordingFiles.kt` are the working code.

```kotlin
val recorder = SessionRecorder("run one")
val session = ReplaySession(plan, recorder = recorder)
session.submit(Control.START)
// Later, at the end of the run or when the user stops. Before the first slot, recording() throws.
val recording = recorder.recording()
session.requestShutdown()
// On a background thread; nothing was on disk before this.
val file = File(filesDir, "run-1.csv")
file.outputStream().use { recording.writeTo(it) }
val back = file.inputStream().use { Recording.read(it) }
val replay = ReplaySession(back.plan(), source = back)
replay.submit(Control.START)
```

A saved file is one ASCII text file, a CSV with its manifest in `#` lines:

```
# sweepwave-recording 1
# note=synthetic%2C+research+only
# channel=0 id=ECG kind=ECG unit=mV rate=360/1 first_time_ns=0
channel,sequence,time_ns,value,quality
0,0,0,-0.0,VALID
0,1,2777777,,MISSING
# end channel=0 slots=2 valid=1 invalid=0 saturated=0 warmup=0 missing=1
# crc32=a0e3ffdf
```

What can go wrong:

- `Recording.read` throws `RecordingException` with one reason and never returns a partial result: `NOT_A_RECORDING`, `UNSUPPORTED_VERSION`, `TRUNCATED`, `CORRUPT`, `MALFORMED`, `TOO_LARGE`.
- The recorder's state says what happened: `FULL` when the slot limit is reached, `FAILED` when the engine ends in an error or the recorder hits a problem. What was recorded until then stays usable.
- Nothing is written to disk while recording. A running recording lives only in memory and is lost when the app dies; no broken file is left.

The rules, the file format and the Android Recordings screen: [docs/recording.md](docs/recording.md).

## Try it on a device

In **SweepWave Lab** choose a synthetic signal (normal, gaps, invalid, saturated, all states, late data, drift with 50 Hz) and a display filter (high-pass, notch, low-pass), and use Pause, Restart, Stop and Scroll. Coloured bands mark time without usable samples; the line breaks there and nothing is filled in. SETTLING marks values right after a filter start, here and in Filters. A white bar on the edge marks a trace that leaves the axis range ([method and results](docs/rendering-integrity.md)). Rules, tests and measured results: [sample states](docs/sample-states.md).

Open **Stress test** in SweepWave Lab. Choose a mixed three-channel workload (360, 125 and 50 Hz), twelve synthetic ECG channels at 1,000 Hz each, or twelve mixed rates from 50 to 1,000 Hz. Display filter and faulty samples (**All states**) are optional. The result shows updates per second, time between updates, drawing time, delay, sample accounting and memory. Smooth draws fewer line pieces, within a quarter of a pixel of every sample; Smooth, every sample is the earlier drawing, for comparison ([method and results](docs/render-performance.md)). Compare strokes at the same duration (15, 30 or 60 seconds), in Sweep or Scroll. Keep the device in one orientation and stay in the app. Stop ends a run early. Last result stores only the latest report locally, including interrupted runs. Copy results puts the report on the clipboard.

Check sample accounting and display updates separately. At 10 updates/s the 15-second run includes 151 positions counting both endpoints. The p95 delay measures publication to SurfaceView post for posted updates only. Check missed updates alongside it. This does not measure physical presentation, sensor latency or display refresh rate. Compare runs on the same build with similar device load.

Open **Filters** to explore three fixed synthetic recordings: ECG at 360 samples per second in mV (three seconds), plethysmograph at 125 samples per second in arbitrary units (three seconds), and impedance respiration at 50 samples per second in arbitrary units (twelve seconds). For ECG and pleth, choose 50 or 60 Hz noise, switch the matching notch on or off, and try the 0.5 Hz high-pass and 40 Hz low-pass filters; turn off all three to see the original input. Respiration has its own 0.05 Hz high-pass and 2 Hz low-pass and a fixed synthetic 0.02 Hz drift plus 10 Hz interference; a 50 or 60 Hz notch is rejected there because every filter frequency must stay below Nyquist (25 Hz at 50 samples per second), so its notch control stays disabled and the calibrated scale (mV only) is unavailable. Gap removes the declared slots (72 at 360 Hz for ECG); the shaded interval stays blank in both plots. With **Calibrated scale** on for the ECG, an opt-in **Amplitude x2** chip appears that scales the synthetic ECG input by 2 to exercise the clipping disclosure; it only affects the calibrated ECG view and makes no physical or clinical claim. All data is synthetic and educational, never clinical.

How to read the peak comparison, the filter combinations and the calibrated scale: [docs/filter-screens.md](docs/filter-screens.md).

DisplayFilter processes one ordered regular-rate channel per instance. Preserve explicit missing slots for the plotter. A sequence jump resets state but does not insert missing slots. Each stage starts from a constant first input after a break. The demo uses a causal high-pass, notch (Q 30), low-pass cascade with optional stages. These example settings apply only to the comparison screen. The Lab and the stress test can use the same filters as a display-only second trace; raw samples and analysis never see it ([sample states](docs/sample-states.md)). Synthetic checks do not establish clinical accuracy.

Open **Recordings** to record a synthetic signal, stop the run, replay a saved recording and delete recordings. Files stay in the app's private folder, at most 10. Export happens only after a tap, through the system's own create-document screen; cancel and errors are shown.

For an optional desktop-only experiment with an external recording, see [Reference comparison](docs/reference-comparison.md).

## Limits

- Smooth drawing has no false gaps up to about 25,000 line pieces per frame on the tested tablet. In the probe, scenes up to 25,850 pieces per frame had no hole and holes appeared from 34,200; the exact number is not known ([method and results](docs/rendering-integrity.md)).
- Each signal kind has a fixed axis range. A value beyond it is cut at the edge and marked by a white bar on that edge; the bar is a property of the view, not a sample state.
- The engine keeps 30 seconds of history in memory per channel.
- Samples are committed with a fixed 500 ms delay (the watermark).
- A sample that arrives too late becomes MISSING; it never rewrites a slot.
- Physical size on the glass is not checked: the calibrated scale uses the DPI values the device reports and verifies nothing.
- One tablet model was tested (Mason MGQ300, Android 14).
- There is no import screen for files. Export was exercised on the tablet through the system's create-document screen and cancelled there; no document was written in that check.
- No long run and no battery or thermal test.
- No clinical validation of any kind.

## Status

POC-01 through POC-06 are implemented; POC-07 measurement and review remains open. There is no final performance or endurance acceptance, and the benchmark app's SurfaceView renderer stays opt-in. This local working project is not published; distribution rights, licenses, public metadata and intended-use review must be evaluated separately.

- [Validation matrix](docs/validation-matrix.md)
- [Device validation](docs/device-validation.md)
- [Render performance](docs/render-performance.md)
- [Rendering integrity](docs/rendering-integrity.md)
- [Sample states](docs/sample-states.md)
- [Recording, replay and export](docs/recording.md)
- [Offline ECG AI](docs/offline-ecg-ai.md)
- [Provenance](docs/provenance.md)
- [Reference comparison](docs/reference-comparison.md)