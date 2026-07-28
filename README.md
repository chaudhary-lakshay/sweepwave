# sweepwave

[![CI](https://github.com/chaudhary-lakshay/sweepwave/actions/workflows/ci.yml/badge.svg)](https://github.com/chaudhary-lakshay/sweepwave/actions/workflows/ci.yml)
[![JitPack](https://jitpack.io/v/chaudhary-lakshay/sweepwave.svg)](https://jitpack.io/#chaudhary-lakshay/sweepwave)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

Bedside-monitor-style **sweep waveform renderer** for Android — built for continuous
streaming vitals (ECG / PPG / respiration), not static charts.

Unlike general charting libraries (MPAndroidChart etc.), sweepwave never blocks the
main thread: drawing happens on the data ticker thread via `SurfaceView.lockHardwareCanvas`,
and the main thread only handles layout and lifecycle.

## Demo

Real captured sensor data (ECG / pleth / respiration) replayed through the demo app:

| Clean sweep | Transport-pathology toggles |
|---|---|
| ![clean sweep](docs/clean_sweep.gif) | ![burst and dropout toggles](docs/toggles_on.gif) |

The right clip switches on bursty BLE delivery and periodic 2 s dropouts — the sweep
head never stops: the paced drain meters bursts out smoothly, the adaptive display
delay absorbs sustained lag, and flat-fill bridges genuine gaps until data returns.

## Features

- **Sweep rendering** — fixed window, moving head with erase bar, exactly like a patient monitor. No scrolling.
- **Off-main-thread drawing** — GPU-composited hardware canvas driven from a background ticker; zero steady-state allocation.
- **Smoothness pipeline** (`SweepStream`):
  - Paced leaky-bucket drain — BLE burst deliveries are metered out at the sampling rate instead of freeze-then-jump.
  - Adaptive shared display delay — one slew-limited extra delay shared by all streams, so heads stay aligned and sustained transport lag never stalls the trace.
  - Never-stop head — starvation flat-fill keeps the sweep moving through any gap; real data resumes at the head.
  - Monotonic render clock — out-of-order / re-anchored timestamps can never wipe the trace or cause a false wrap.
  - Time-based front eviction — the retained span can never exceed one window (no ghost/overlap traces after gaps).
  - Pre-roll priming — a flat baseline is injected on (re)start so the first samples draw smoothly instead of stuttering.
- **Timestamp calibration** (`ClockAligner`) — NTP-style minimum-filter offset with slew-limited drift tracking (sensor clocks drift; delivery delay is never negative).
- **Per-sweep dynamic Y-rescale** — hospital-monitor auto-zoom at the sweep wrap, with noise gates, outlier holds and settle windows so transients never zoom the trace out.
- **Signal processors** — second-order Butterworth HPF/LPF chains for respiration (0.1–0.8 Hz) and pleth (0.15–5 Hz morphology band), plus an ECG filter chain.

## Why not MPAndroidChart or SciChart?

- **MPAndroidChart** — excellent for static/analytics charts, but it redraws via
  main-thread `invalidate()`; continuous high-rate streaming (256 Hz ECG) stutters
  under load, and the project is in maintenance mode. sweepwave draws off the main
  thread by design and its whole ingest path is built around jittery BLE delivery.
- **SciChart** — strong real-time performance, but commercially licensed. sweepwave
  covers the bedside-monitor sweep use case with zero dependencies, MIT.

If you need axes, zoom/pan, annotations or general-purpose charting, use those
libraries — sweepwave is deliberately just the streaming sweep primitive.

## Installation

Via [JitPack](https://jitpack.io) (Maven Central coming — tracked in issue #5):

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://jitpack.io") }
    }
}

// module build.gradle.kts
dependencies {
    implementation("com.github.chaudhary-lakshay.sweepwave:sweepwave:v0.1.0")
}
```

## Usage

```xml
<!-- 1. Put a SweepView in your layout (it is a SurfaceView). -->
<io.github.chaudharylakshay.sweepwave.SweepView
    android:id="@+id/waveformView"
    android:layout_width="match_parent"
    android:layout_height="160dp"
    android:background="#000000"
    app:sweepStrokeColor="#00E676"
    app:sweepStrokeWidth="2dp"
    app:sweepWindowMs="10000"
    app:sweepYMin="-1.25"
    app:sweepYMax="1.25" />
```

Declare `xmlns:app="http://schemas.android.com/apk/res-auto"` on the layout's root
element. Every `app:sweep*` attribute is optional and defaults to the corresponding
`SweepView` property value.

```kotlin
// 2. Create and wire a data source per stream.
val ecg = EcgSweepStream().apply {
    configure(SweepStream.StreamKind.ECG)
    attach(waveformView, Color.GREEN, yMin = -1.25f, yMax = 1.25f)
    start()
}

// 3. Feed samples from your BLE/sensor callback thread:
val calTs = ClockAligner.alignStream(sensorTs, "CHEST", "ECG")
ecg.feed(sampleValue, calTs)

// 4. On sensor detach / teardown:
ecg.setDetached(true)   // blanks once, stops stale trace
ecg.stop()
```

`BandedSweepStream` covers PPG and respiration presets (dynamic band windows, artifact
gates); subclass `SweepStream` for custom streams.

## Architecture

Three lanes, and the main thread isn't one of them:

```mermaid
flowchart LR
    subgraph ingest["sensor / BLE callback thread"]
        A["raw sample + sensor ts"] --> B["ClockAligner<br/>slew-limited offset"]
        B --> C["feed(value, calTs)"]
        C --> Q["ConcurrentLinkedQueue"]
    end
    subgraph ticker["ticker coroutine (Dispatchers.Default, 16 ms)"]
        Q --> D["paced drain<br/>rate-budgeted release"]
        D --> E["SampleFilter<br/>(ECG / resp / pleth chains)"]
        E --> F["TraceBuffer<br/>(x = sweep phase, y = value)"]
        F --> G["renderTrace()<br/>lockHardwareCanvas"]
    end
    G --> H["SweepView surface<br/>(GPU-composited)"]
    M["main thread"] -.->|"layout + lifecycle only"| H
```

**Ingest** is non-blocking: the BLE callback stamps each sample with a calibrated
wall-clock time and enqueues. `ClockAligner` treats lateness like NTP treats delay —
the minimum observed lateness is the best offset estimate, adopted instantly when it
improves and otherwise slewed at ≤2 ms/s so sensor-clock drift is tracked but delivery
jitter never yanks the timeline.

**The ticker** owns everything else. Each 16 ms tick it releases queued samples against
a display edge of `now − displayDelayMs − sharedExtraDelayMs`, maps each sample's
timestamp to a sweep phase (`(ts − origin) mod window`), appends to the trace, and
draws. Drawing happens on this same thread via `lockHardwareCanvas`: one clear + one
polyline per tick, zero steady-state allocation, and the main thread never sees any
of it.

**Timestamps are the spine.** Every decision — drain gating, x-position, eviction,
wrap detection — keys on the calibrated sample time, never on arrival time or sample
counts. That single rule is what makes the pipeline immune to BLE's delivery pattern.

### Why the trace never stutters

Each transport pathology has a dedicated mechanism, and each is a pure function with
its own unit tests:

| Pathology | Mechanism |
|---|---|
| Packets arrive in bursts | **Paced drain** — per-tick release budget (~2× real time) meters a backlog out as smooth sweep advance instead of a freeze-then-jump |
| Sustained lag (sensor near range edge) | **Adaptive shared delay** — one extra display delay, slewed toward observed lateness, shared by all streams so their heads stay aligned; capped at 4 s |
| Buffer runs dry | **Flat-fill** — the head keeps advancing on a paced flat line at the last value; real data resumes at the head. The head never stops |
| Out-of-order / re-anchored timestamps | **Monotonic render clock** — backward step is absorbed into a correction term; render time never decreases, so no ghost traces and no false wraps |
| Gap shorter than one sweep | **Time-based eviction** — the retained span is capped below one window of *sensor* time, so a stale tail can never overlap the new head |
| Stream (re)start | **Pre-roll priming** — a flat baseline spanning the display delay is injected so the first real samples draw immediately and the buffer starts deep |

The three sweeps also share one `sweepOrigin` and one display delay, which is why
ECG, pleth and respiration wrap in lockstep like a real bedside monitor.

## Not included (by design)

Axes, grid, labels, touch/zoom/pan, multi-series-per-surface. This is a streaming
sweep primitive, not a charting kit.

## Contributing

Issues here are **first come, first merged**. Assignment is not reservation: if an issue is assigned to someone and you open a working PR first, yours is the one that gets merged. Commenting "I'd like to work on this" is welcome and I'll assign it, but it does not hold the issue against a PR that arrives sooner. If you want an issue, the reliable way to get it is to open the PR.

Issues and PRs welcome — see [CONTRIBUTING.md](CONTRIBUTING.md). Issues labeled
`good first issue` are scoped for a first contribution; the demo app replays
bundled real sensor data, so you can work on everything without any hardware.

## License

MIT
