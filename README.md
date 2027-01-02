# SweepWave — independent synthetic waveform POC

An educational Android waveform replay library and demo for synthetic ECG, pleth and impedance respiration. No sensor integration, patient data, clinical interpretation, or production/diagnostic use.

## Modules

- `waveform-core`: pure Kotlin/JVM rational sample timing, deterministic synthetic source and fault injection, fixed-grid replay engine, bounded primitive stores, geometry planner, frame leases and single-owner session.
- `waveform-android`: Canvas-based sweep/scroll view and renderer; opt-in benchmark rendering experiments.
- `demo-app`: Compose-hosted offline demonstration with pause, restart, scroll/sweep and quality diagnostics. The reference planner and original antialiased renderer remain the normal defaults.

## Build and test

JDK 17, Gradle wrapper 8.11.1, Kotlin 2.2.0, AGP 8.10.1, Android SDK 35 (minSdk 26). Set the local SDK path in `local.properties` or environment. On Windows:

```powershell
.\gradlew.bat :waveform-core:test :demo-app:assembleDebug
.\gradlew.bat :waveform-core:plannerMicrobench
.\gradlew.bat :demo-app:assembleBenchmark
```

Use `./gradlew` on Linux/macOS. Use `--offline` only when dependencies are already cached. Debug package `dev.sweepwave.demo`; separate debug-signed, non-debuggable benchmark package `dev.sweepwave.demo.benchmark`. No publishing configuration or release distribution.

## Status — 23 Dec 2026

The [SurfaceView benchmark](docs/validation-matrix.md#poc-07-dedicated-surfaceview-worker-23-december-2026) runs on a dedicated thread. The original View remains the default. Rotation now preserves the session and display mode. See [rotation, Perfetto and replay results](docs/validation-matrix.md#poc-07-rotation-and-perfetto-follow-up-23-december-2026). Mason testing found that paired copying and erase ranges reduce CPU drawing time while frame deadlines remain a problem. The new PAIRED_AA style is opt-in. See the [Mason results](docs/validation-matrix.md#poc-07-mason-mgq300-measurements-23-december-2026). POC-01 through POC-06 implemented; POC-07 measurement and review remains open. Latest test counts and actual evidence are in `docs/validation-matrix.md`. The timestamp cursor is an opt-in experimental planner; the previous common-edge planner and lossy pixel envelope are not accepted. Cached-grid and lossless range/copy variants remain candidates, not default. Short 12-channel stress runs retained sample integrity but missed display-frame deadlines. Software raster checks do not establish hardware/clinical equivalence. No final performance or endurance acceptance.

See `docs/device-validation.md` for the remaining device gates, and `docs/provenance.md` for the independent development scope. The raw local benchmark artifacts live under `evidence/perf/` and are excluded from Git. This local working project is not published. Distribution rights, licenses, public metadata and intended-use review must be evaluated separately.


## Try it on a device

In **SweepWave Lab** choose a synthetic signal (normal, gaps, invalid, saturated, all states, late data, drift with 50 Hz) and a display filter (high-pass, notch, low-pass), and use Pause, Restart, Stop and Scroll. Coloured bands mark time without usable samples; the line breaks there and nothing is filled in. SETTLING marks values right after a filter start, here and in Filters. A white bar on the edge marks a trace that leaves the axis range ([method and results](docs/rendering-integrity.md)). Rules, tests and measured results: [sample states](docs/sample-states.md).

Open **Stress test** in SweepWave Lab. Choose a mixed three-channel workload (360, 125 and 50 Hz), twelve synthetic ECG channels at 1,000 Hz each, or twelve mixed rates from 50 to 1,000 Hz. Display filter and faulty samples (**All states**) are optional. The result shows updates per second, time between updates, drawing time, delay, sample accounting and memory. Smooth draws fewer line pieces, within a quarter of a pixel of every sample; Smooth, every sample is the earlier drawing, for comparison ([method and results](docs/render-performance.md)). Compare strokes at the same duration (15, 30 or 60 seconds), in Sweep or Scroll. Keep the device in one orientation and stay in the app. Stop ends a run early. Last result stores only the latest report locally, including interrupted runs. Copy results puts the report on the clipboard.

Check sample accounting and display updates separately. At 10 updates/s the 15-second run includes 151 positions counting both endpoints. The p95 delay measures publication to SurfaceView post for posted updates only. Check missed updates alongside it. This does not measure physical presentation, sensor latency or display refresh rate. Compare runs on the same build with similar device load.

Open **Filters** to explore three fixed synthetic recordings: ECG at 360 samples per second in mV (three seconds), plethysmograph at 125 samples per second in arbitrary units (three seconds), and impedance respiration at 50 samples per second in arbitrary units (twelve seconds). For ECG and pleth, choose 50 or 60 Hz noise, switch the matching notch on or off, and try the 0.5 Hz high-pass and 40 Hz low-pass filters; turn off all three to see the original input. Respiration has its own 0.05 Hz high-pass and 2 Hz low-pass and a fixed synthetic 0.02 Hz drift plus 10 Hz interference; a 50 or 60 Hz notch is rejected there because every filter frequency must stay below Nyquist (25 Hz at 50 samples per second), so its notch control stays disabled and the calibrated scale (mV only) is unavailable. Gap removes the declared slots (72 at 360 Hz for ECG); the shaded interval stays blank in both plots. With **Calibrated scale** on for the ECG, an opt-in **Amplitude x2** chip appears that scales the synthetic ECG input by 2 to exercise the clipping disclosure; it only affects the calibrated ECG view and makes no physical or clinical claim. All data is synthetic and educational, never clinical.

DisplayFilter processes one ordered regular-rate channel per instance. Preserve explicit missing slots for the plotter. A sequence jump resets state but does not insert missing slots. Each stage starts from a constant first input after a break. The demo uses a causal high-pass, notch (Q 30), low-pass cascade with optional stages. These example settings apply only to the comparison screen. The Lab and the stress test can use the same filters as a display-only second trace; raw samples and analysis never see it ([sample states](docs/sample-states.md)). Synthetic checks do not establish clinical accuracy.


### Reading the peak comparison

In **Filters**, choose **No gap**, **Gap** (between peaks) or **Gap on peak** (0.95 to 1.15 seconds). Each row compares the sampled maximum in the output with the sampled maximum in the noisy input. White dots mark the values being compared. A positive time shift means a later maximum. A negative mV change means a lower maximum.

The four windows are centered on known synthetic pulse locations, each extending 25 samples on either side. Timing comes from the sampled timestamps at 360 Hz, about 2.78 ms per sample. The display rounds to two decimals. It does not estimate between samples. Missing, misaligned, tied or edge maxima suppress that comparison. A complete window after a gap can still show filter restart effects. These differences measure changes to the input and do not score denoising quality or detect heartbeats.


### Compare filter combinations

Open **Filters** and tap **Compare filters**. Tap a row to apply a combination, then hide the table to inspect peaks and traces. HP is 0.5 Hz high-pass, N is a notch matching the selected 50 or 60 Hz interference, and LP is 40 Hz low-pass. Order is HP, N, LP. The original synthetic signal includes the generator's own small variations. Added interference is a 0.15 mV, 0.5 Hz sinusoid and a 0.06 mV mains tone.

With original x, contaminated y and filter F, the three columns are RMS values in mV on the same valid slots.

- Total measures F(y) minus x, including delay and baseline changes.
- Change measures F(x) minus x, isolating filter effects.
- Noise measures F(y) minus F(x), isolating the remaining injected signal.

Each branch starts fresh and resets at gaps. No time alignment, baseline correction or warm-up exclusion is applied. These RMS values are not additive. The peak section separately compares against the noisy input.

### Calibrated scale (opt-in, experimental)

In **Filters**, turn on **Calibrated scale** (default off). The plot then maps time and amplitude through a physical scale of your choosing: 25 or 50 mm/s horizontally and 5, 10 or 20 mm/mV vertically. The plot height always holds a 3 mV band (±1.5 mV around 0) at the chosen gain, so the box grows with finer gains and the page scrolls. A separate reference box draws a 1 mV by 200 ms rectangular pulse and time and voltage rulers with the same mapping functions as the trace, on a visibly separate background, with its labels in text rows outside the drawing. The grid follows the calibrated scale and the caption states the actual grid steps. If the trace does not fit, it is clipped at the plot edges, never squeezed or rescaled: the on-screen text gives the visible time and voltage ranges, says "Showing 0 to X s of 3.00 s" when the width shows less than the whole recording, and discloses any voltage clipping. Pixels per millimetre come from the display-reported x and y DPI, kept separate for the two axes, and the view always shows "Physical scale unverified" with both reported values.

The pixel math (pixels per second and per mV, x and y mapping, visible ranges, rejected inputs) is covered by hand-computed unit tests in `waveform-core` (`CalibratedScaleTest`). Physical size on the glass is **not measured**: DPI values are what the device reports, the rulers confirm nothing, and no physical verification is claimed. This does not make the view suitable for any clinical use.

For an optional desktop-only experiment with an external recording, see [Reference comparison](docs/reference-comparison.md).
