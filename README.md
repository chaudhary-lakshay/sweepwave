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

```kotlin
// 1. Put a SweepView in your layout (it is a SurfaceView).

// 2. Create and wire a data source per stream:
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

```
sensor thread ──feed()──▶ ConcurrentLinkedQueue
                                   │  (paced drain, display delay, flat-fill)
ticker (Dispatchers.Default) ──▶ TraceBuffer ──render()──▶ SweepView
                                                    (lockHardwareCanvas, caller thread)
```

## Not included (by design)

Axes, grid, labels, touch/zoom/pan, multi-series-per-surface. This is a streaming
sweep primitive, not a charting kit.

## Contributing

Issues and PRs welcome — see [CONTRIBUTING.md](CONTRIBUTING.md). Issues labeled
`good first issue` are scoped for a first contribution; the demo app replays
bundled real sensor data, so you can work on everything without any hardware.

## License

MIT
