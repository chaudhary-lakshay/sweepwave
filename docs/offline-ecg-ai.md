# Offline ECG AI — experimental integration

## Model acquisition (verified 2026-12-30)

Upstream: https://github.com/vitaldb/openecg at `d741a4e81f1463a70fc9adceb18dc8372528b56b`.
Both artifacts were downloaded directly from this revision and verified against the previously recorded SHA-256 values. Store outside Git in `%USERPROFILE%\Downloads\SweepWave-AI-Models`.

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| `rust/crates/openecg-core/weights/codec_v7_int8.oecq` | 1966373 | `731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7` |
| `openecg/models/codec_v7.pt` | 4926411 | `762de655366e6d5a58e03257a8874532b21734611a828e14581ae691a7d9366c` |

The INT8 model is the primary candidate; the float checkpoint is for reference comparison only. No training is planned. Review upstream model/data terms and research-use limitations before distribution. The INT8 model has been run on the desktop (milestone 1 below) and on one Android device (milestone 4); the float checkpoint has not been run. Neither is clinically validated.

## Engineering milestones

1. Verify upstream codec API, license/model card, and desktop inference using known annotated public records. Record input rate, shape, output classes, accuracy, latency, and model revision.
2. Add an opt-in analysis adapter separate from the rendering path. Use raw timestamped ECG, resample to the codec's 500 Hz input, reject invalid/gapped windows, and preserve index-to-time mapping. Do not fabricate samples across gaps.
3. Evaluate 10-second windows with 6-second stride and central [2 s, 8 s) ownership to avoid duplicate and edge detections. Count no observation until an eligible window has completed. Test discontinuities, missing samples, stale results, and stop/restart.
4. Prototype a Rust/JNI Android module for arm64-v8a; benchmark actual native footprint, CPU, memory and interference with the plotter on Mason before enabling overlays.
5. Experimental P/QRS/T and ventricular-pattern markers only after validation. No automatic diagnostic label, alarm, or confirmed PAC count. Early-beat timing is not sufficient to establish PAC identity. Suppress observations on unusable or unsupported signals. Status: VPC-like candidates were evaluated and stay disabled, because too many labelled ventricular beats were missed (recall 0.355, limit 0.80); see `ecg-beat-demo.md`, which also covers the experimental QRS rate. An independent QRS detector finds most of the missed beats, but only as an offline comparator; see `ecg-qrs-comparator.md`. An attempt to improve its event times and its false events in motion noise failed its limits; see `ecg-qrs-timing-noise.md`. On an external database (INCART) the detector fails six of its eight limits, by type: a quarter of the windows is refused, one patient's ventricular beats are missed, false events in one record and in motion noise, and event times away from the marks; see `ecg-external-validation.md`.
6. Retain stable plotter behavior with AI disabled. Run existing regression suite and annotated ECG validation; commit small reviewable milestones with measured results. Do not claim clinical readiness from engineering tests.

## Milestone 1: desktop inference (measured 2026-12-30)

Research only. These are engineering results for QRS timing on three public records. They are not clinical validation.

### Reproduce

The tool is `tools/ecg-ai/openecg_desktop.py`. It needs Windows x64, Python 3.12 (through `uv`) and no Rust or torch. From the repository root in PowerShell, with a new folder outside Git:

```powershell
$work = "$env:TEMP\sweepwave-ecg-ai"
$py = "$work\venv\Scripts\python.exe"
New-Item -ItemType Directory "$work\records" | Out-Null
foreach ($f in 'SHA256SUMS.txt', '100.hea', '100.dat', '100.atr', '101.hea', '101.dat', '101.atr', '103.hea', '103.dat', '103.atr') { curl.exe -fsSL -o "$work\records\$f" "https://physionet.org/files/mitdb/1.0.0/$f" }
uv venv --python 3.12 "$work\venv"
uv pip install --require-hashes --only-binary :all: --python $py -r tools\ecg-ai\requirements.txt
& $py -B -m unittest discover -s tools\ecg-ai
& $py -B tools\ecg-ai\openecg_desktop.py --model "$env:USERPROFILE\Downloads\SweepWave-AI-Models\codec_v7_int8.oecq" --records "$work\records" --out "$work\result.json"
```

The tests do not need the model (28 at this milestone, 51 since milestone 4).

The runtime is the PyPI `openecg` 0.14.0 wheel. The INT8 model is compiled into its `_core` module, and the tool refuses to run unless the pinned file is found there byte for byte. It also refuses a wrong model hash, a wrong package version, a record that does not match `SHA256SUMS.txt`, or an unexpected header. A refusal exits with 1 and writes no result. One flipped byte in the model, `.dat`, `.atr` or `.hea` was refused in each case.

### Method

- Input: lead MLII, 360 Hz, resampled to 500 Hz (65-tap Hann-windowed sinc). Each window is 5000 float64 samples (10 s).
- Output per sample: frame (other, P, QRS, T), beat (none, sinus, vpc, paced, fusion, unknown) and rhythm (sinus, avb, paced, afib, bbb, ventricular). Only the QRS frame class is scored here.
- Windows start every 6 s. Only events with a centre in the central [2 s, 8 s) count, so 1800 s of each 1805.6 s record is evaluated.
- An event is one unbroken run of QRS samples, with no merging or minimum length. It matches at most one reference beat, within 150 ms.

### Results

| Input | Reference beats | TP | FN | FP | Sensitivity | PPV | Median offset |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 2264 | 2264 | 0 | 2 | 100.00% | 99.91% | 7.6 ms |
| 101 | 1859 | 1858 | 1 | 4 | 99.95% | 99.79% | 2.7 ms |
| 103 | 2078 | 2077 | 1 | 1 | 99.95% | 99.95% | 1.6 ms |
| Pooled | 6201 | 6199 | 2 | 7 | 99.97% | 99.89% | 3.4 ms |
| Synthetic ECG, 30 s | 29 | 29 | 0 | 0 | 100.00% | 100.00% | 6.0 ms |

**Flat line, 30 s of zeros: 8 QRS events, all false.** The model does not reject an input with no signal.

Latency per 10 s window, three runs on an AMD Ryzen 5 8645HS in normal use: median 72 to 84 ms and p95 82 to 117 ms on the records. This says nothing about Mason.

Three complete runs, the last from the exact commands above, gave identical results apart from latency, and identical logits hashes for every input.

The reviewer also scored the records with separate code: its own decoder, FFT resampling and matching. TP and FN were the same on all three records. FP on record 100 was 4 instead of 2: these are second events 41 to 44 ms after a beat, and they appear or vanish with resampling differences under 0.003 mV. On 103 the FP is also 48 ms after a beat. The four on 101 are 61 to 278 ms from the nearest beat and were not examined further.

### Limitations

- Three mostly normal records on one lead. They contain very few ventricular beats, so this says nothing about ventricular beats, noise, pacing or other rhythms.
- The results may be optimistic because of training overlap. Upstream trained the QRS (frame) output on LUDB, QTDB and ISP. QTDB includes excerpts of MIT-BIH 100 and 103 (`sel100`, `sel103`), and the upstream loading code shows no held-out part of QTDB. We could not confirm the exact training list. Record 101 is in upstream's training list (DS1) for the beat output. Do not treat any of the three as held out.
- P, T, beat-class and rhythm outputs were not scored. Upstream reports a ventricular rhythm sensitivity of 0.46.
- A signal-quality gate for flat or unusable input is needed before any marker is shown. Split QRS runs also need a merge rule, tested on other records.
- The 150 ms match window is a project choice. The hashes in `requirements.txt` cover Windows x64 and Python 3.12 only.
- Upstream states research and educational use only, not for diagnosis. One of its training teachers (CARMEN) is under PolyForm Noncommercial 1.0.0. Review the licences before any distribution.

## Milestone 2: window preparation and quality gate (measured 2026-12-31)

Experimental and opt-in. `EcgWindowPreparer.prepare(snapshot, startNs)` in `waveform-core`, package `dev.sweepwave.poc.analysis`, turns one 10 s window of retained raw samples into 5000 samples at 500 Hz, or returns a typed rejection. Nothing in the app called it at this milestone; see milestone 4. It reads a detached `TraceSnapshot`, never changes the raw samples, and is not part of the rendering path. It never fills a gap: one missing, invalid or nonfinite sample rejects the whole window.

### Checks and thresholds

The first failing check gives the reason. The threshold values were chosen before measurement and are engineering values, not clinical ones.

| Reason | Rule |
| --- | --- |
| `UNSUPPORTED_SIGNAL` | Not an ECG channel in mV |
| `UNSUPPORTED_RATE` | Below 250 Hz or above 1000 Hz |
| `OUTSIDE_RECORD`, `HISTORY_EVICTED`, `NOT_YET_COMPLETE` | The full window is not available |
| `MISSING_SAMPLE`, `INVALID_SAMPLE`, `NONFINITE_SAMPLE` | Any such sample in the window |
| `FLAT` | A 2 s span (sliding by 0.5 s) has a range below 0.05 mV |
| `CLIPPED` | The window maximum or minimum is held for 20 ms or longer |
| `RANGE_TOO_LARGE` | Range above 10 mV |
| `BASELINE_UNSTABLE` | Medians of the ten 1 s blocks differ by more than 2 mV |
| `NOISY` | Noise ratio above 0.05 |

The noise ratio is the noisiest 2 s span (sliding by 0.5 s) of the median absolute difference from an 11-sample mean, divided by the median 2 s range.

**The noise metric was changed after measurement.** Version A took the median over the whole window and accepted 0.5 mV noise bursts at 5 to 7 s and 3 to 9 s. Version B (fixed 2 s blocks) still accepted a burst at 4 to 6 s. Version C, the current one, rejects all three. All versions accept the same number of windows on 100, 101 and 103. The synthetic and 100/101/103 results are therefore in-sample for C. The noise stress records below were run once, after C was fixed, and nothing was tuned on them.

### False rejection on normal records

Windows of 10 s every 6 s, 300 per record. All rejections are `BASELINE_UNSTABLE`. The highest noise ratio was 0.022732.

| Record | Accepted | Rejected | TP | FN | FP |
| --- | ---: | ---: | ---: | ---: | ---: |
| 100 | 300 | 0 | 2262 | 2 | 3 |
| 101 | 298 | 2 | 1846 | 0 | 2 |
| 103 | 299 | 1 | 2069 | 1 | 1 |
| Pooled | 897 | 3 (0.33%) | 6177 | 3 | 6 |

TP, FN and FP are the model's QRS events in the central [2 s, 8 s) of accepted windows only, matched within 150 ms per window. They differ slightly from milestone 1 because of other resampler edges, rejected windows and per-window matching. The difference was not analysed further.

### Noise stress records: the gate does not detect electrode motion noise

MIT-BIH Noise Stress Test Database 1.0.0, record 118 with electrode motion noise added in alternating 2 minute blocks after the first 5 minutes. "Noise" means the whole window is in a noise block. "Mixed" means part of it is.

| Record (SNR) | Noise windows accepted | TP | FN | FP | Mixed accepted |
| --- | ---: | ---: | ---: | ---: | ---: |
| 118e24 (24 dB) | 124 of 124 | 935 | 0 | 23 | 13 of 13 |
| 118e18 (18 dB) | 124 of 124 | 933 | 2 | 21 | 13 of 13 |
| 118e12 (12 dB) | 124 of 124 | 933 | 2 | 63 | 12 of 13 |
| 118e06 (6 dB) | 61 of 124 | 450 | 7 | 176 | 7 of 13 |

- At 12 dB the gate rejected no noise window, although false QRS events rose from 23 to 63. At 6 dB it accepted 49% of them, and those gave 176 false events beside 450 true ones.
- `NOISY` never fired on these records. All rejections were `BASELINE_UNSTABLE` except two `RANGE_TOO_LARGE` at 6 dB. The noise metric sees fast noise, not slow electrode motion.
- On the clean parts, 161 of 163 windows were accepted (false rejection 1.2%), with 1219 TP, 1 FN and 21 to 27 FP. The clean parts are the same recording in all four files, so this is one result, not four.
- **118e00 (0 dB) and 118e_6 (-6 dB), the two noisiest, were not measured.** They use format 16 and their values do not fit the bench's 12-bit reader.
- The original files were verified against the published `SHA256SUMS.txt`. The bench's header reader refuses the gain field `200(1024)`, so a derived copy with `200` and its own checksums was used. This leaves a constant offset of 5.12 mV, which no check depends on. Sample bytes were not changed.

**An accepted window is not a clean window.** Do not show markers on the strength of this gate alone.

### Synthetic artifacts

One 360 Hz synthetic ECG, seed 17, printed by `ecgGateBench --args "synthetic"`. A 30 s record of zeros gave no accepted window (4 of 4 `FLAT`).

| Input | Rejected | Wrongly or doubtfully accepted |
| --- | --- | --- |
| Amplitude | x0.02, x9, x12 | x0.05 |
| Held value | 2 s and longer | 1 s and 1.5 s |
| White noise, sigma | 0.2 mV and more | up to 0.1 mV |
| 50 Hz, amplitude | 0.1 mV and more | up to 0.05 mV |
| 0.3 Hz wander, amplitude | 2 mV and more | up to 1 mV |
| Baseline step | 2.1 mV and more | up to 1.9 mV |
| Noise burst, 0.5 mV | 2 s and longer | 1 s and 0.8 s |
| Upper limiting | at 0.2 mV | at 0.9 mV |
| 40 ms spikes | all, as `CLIPPED` | |
| No heartbeat | square wave, white noise | sine 1 Hz and 0.2 Hz, triangle, random walk |

### Reproduce

```powershell
.\gradlew.bat --offline :waveform-core:test
.\gradlew.bat --offline -q :waveform-core:ecgGateBench --args "synthetic"
.\gradlew.bat --offline -q :waveform-core:ecgGateBench --args "100=<folder>/100.dat,101=<folder>/101.dat,103=<folder>/103.dat <dump folder outside the checkout>"
```

The folder needs `.dat`, `.hea` and `SHA256SUMS.txt`. TP, FN and FP came from local reviewer scripts that are not in the repository. For records 100, 101 and 103 the `score` command of milestone 4 now gives the same counts, once the logits have been generated: `ecg-parity` with kernel bits 31 matched the desktop reference on all of these windows. The noise stress columns still cannot be reproduced from the repository alone.

### Limits

- Four different recordings in total, all from MIT-BIH, one lead. Record 118 and the others are not held out from the model's training.
- Rates other than 360 Hz were tested with synthetic signals only.
- Only samples inside the window are used, so about 65 ms at each end (130 ms at 250 Hz) is less accurate. This lies outside the central 6 s.
- No Android or device measurement was made at this milestone.

## Milestone 3: continuous windows (measured 2026-12-31)

Experimental and opt-in. `EcgWindowMonitor` in the same package walks one ECG channel of a running session in 10 s windows that start every 6 s. The caller runs `poll()` between engine ticks and gives detection times back through `submit(ticket, times)`. It contains no model and no detector. At this milestone nothing in the app called it; milestone 4 connects it to `ReplaySession`. It only reads detached snapshots, never the raw samples in place.

### Behaviour

- **Due:** a window is prepared when all its samples are committed, so a record of exactly 10 s gives one window.
- **Ownership:** each window owns [start + 2 s, start + 8 s), in integer nanoseconds. Valid detections outside that span are dropped and counted.
- **Events:** `Ready` (window and ticket), `Rejected` (reason from the milestone 2 gate) or `Expired`. **`Rejected` and `Expired` mean the owned span was not observed. They do not mean "no detections".** An accepted empty list means "observed, nothing detected".
- **Late results:** a result is refused, and its ticket expires, when the newest sample is more than 12 s past the window end. A window first polled that late gives `Expired`, never `Ready`. The 12 s is an experimental constant, not a clinical value.
- **Refusals:** `UNKNOWN_TICKET`, `STALE_EPOCH`, `DUPLICATE`, `TOO_LATE`, `INVALID_DETECTION`. One time outside the full window refuses the whole result and leaves the ticket open.
- **Stop, error, restart:** all open tickets become invalid. A restart begins again at window 0, and an old ticket is refused even if the new one has the same index and start. Pause and end of record keep tickets valid.

### Results

Public records, fed in 1 s steps with 30 s of history. Every window was compared with milestone 2 preparation on the full record.

| Record | Windows | Accepted | Rejected | Expired | Mismatches | Owned time accepted |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 300 | 300 | 0 | 0 | 0 | 1800 s |
| 101 | 300 | 298 | 2 | 0 | 0 | 1788 s |
| 103 | 300 | 299 | 1 | 0 | 0 | 1794 s |
| Total | 900 | 897 | 3 (0.33%) | 0 | 0 | 5382 s |

A match means the same decision and reason, and bit-equal values. The three rejections are the `BASELINE_UNSTABLE` windows of milestone 2.

Synthetic ECG through the real replay engine:

| Case | Result |
| --- | --- |
| 600 s at 360 Hz | 99 windows, owned spans contiguous, bit-equal |
| 40 s at 250, 500, 1000 and 360000/1001 Hz, and at 360 Hz with a start offset | All windows delivered, bit-equal |
| One dropped chunk at 8 s | Windows 0 and 1 rejected, 12 s not observed, later windows accepted |
| 60 s without polling, then one poll | Windows 0 to 4 `HISTORY_EVICTED`, 5 and 6 `Expired`, 7 and 8 `Ready` |

Retained raw samples and engine counts were identical with and without the monitor. The core suite passed 187 of 187 tests, 20 of them for the monitor.

### Reproduce

```powershell
.\gradlew.bat --offline :waveform-core:test
.\gradlew.bat --offline -q :waveform-core:ecgGateBench --args "monitor 100=<folder>/100.dat,101=<folder>/101.dat,103=<folder>/103.dat"
```

### Limits

- The bench submits empty lists. It checks windows and ownership, not detections. The model was first run through the monitor in milestone 4, on synthetic ECG only.
- An accepted window is still not a clean window. The electrode motion result of milestone 2 applies unchanged.
- The first 2 s of a record and the tail after the last owned span belong to no window.
- Two windows can place one beat on opposite sides of a boundary, so a beat there can be counted twice or lost. A stitching rule was added later; see ecg-event-stitching.md.
- A gap in the 4 s overlap of two windows rejects both, which leaves 12 s not observed.
- Lateness is measured in signal time. While the engine is paused or after the record has ended, an unanswered ticket never expires.
- Tickets dropped by a stop, error or restart give no event. A caller must count every unanswered `Ready` window as not observed.
- The error state was tested with a simulated engine status, because the replay engine could not be brought into it from a test.
- The monitor must run on the engine's thread. Its cost on a device is measured in milestone 4.

## Milestone 4: Rust/JNI on Android arm64 (measured 2026-12-31)

Experimental, optional and research only. **One result is negative: device output does not match the desktop within the limit fixed beforehand.** A second one, analysis delaying the plotter, was fixed in a follow-up and measured again. Do not build overlays on this yet.

### What was added

- `native/ecg-codec`: a Rust JNI library around upstream `openecg-core` at the pinned revision, with the pinned INT8 model compiled in. The build script refuses any other model file and checks that the `.so` holds the model exactly once.
- `ecg-native`: the Kotlin wrapper. It checks the model's SHA-256 before first use and accepts exactly 5000 finite samples. Every other outcome is a typed failure. Output is typed: 5000 rows with 4 frame, 6 beat and 6 rhythm logits.
- `EcgAnalysis` in `waveform-core`: connects the milestone 3 monitor to `ReplaySession` through a constructor parameter that is null by default. Window preparation and inference run on its own low-priority thread. The session's owner thread only claims a due window, copies its samples and collects results.
- `demo-app/src/ecg`: a self-test and a stress activity, compiled only into the benchmark build and only with `-PecgNativeLibs`. They show engineering counters, no beat times, classes, markers or alarms.

Analysis is connected only in the stress activity, on synthetic ECG. `MainActivity` does not offer it. The renderer was not changed. Default debug and benchmark APKs contain no native ECG library, no model and none of these activities. The default app was not compared on the device with the version before milestone 4.

### Desktop/device parity: FAILED

The criterion was fixed before the device run and was not changed: logit difference at most 0.01, class flips only where the desktop's top-two margin is at most 0.02, the same number of QRS runs per window, and centres within 1 sample. Input: 150 accepted windows, 50 each from records 100, 101 and 103, with the same SHA-256 on both sides. Desktop reference: the `openecg` 0.14.0 wheel.

| Output | Largest difference | Class flips (of 750000 samples) | Flips not allowed |
| --- | ---: | ---: | ---: |
| Frame | 0.1917 | 295 | 78 |
| Beat | 0.1678 | 50 | 9 |
| Rhythm | 0.1287 | 0 | 0 |

- Only 10% of the windows stay within 0.01.
- The number of QRS runs differs in 4 of 150 windows (1702 desktop runs in total). Two centres moved by more than 1 sample, at most 5 samples (10 ms).
- The accuracy tables of milestones 1 and 2 come from the desktop. Device output was scored separately in the follow-up below.

These checks passed on the device: a repeated call and four parallel threads gave bit-equal output, wrong length and nonfinite input gave typed errors, and a missing library gave a typed "unavailable".

The follow-up repeated the comparison on all 897 accepted windows of the three records (300, 298 and 299), again with equal input hashes on both sides. The 150 windows above are a subset of these. The criterion was not changed. **It still fails.**

| Output | Largest difference | Class flips (of 4485000 samples) | Flips not allowed |
| --- | ---: | ---: | ---: |
| Frame | 0.2107 | 1713 | 395 |
| Beat | 0.2763 | 257 | 47 |
| Rhythm | 0.1549 | 0 | 0 |

- No window is bit-equal; 68 of 897 stay within 0.01.
- The number of QRS runs differs in 21 windows. In 2 more, a centre moved by more than 1 sample.

#### Cause

`native/ecg-parity` is a diagnostic build of the pinned upstream crate with a switch for each fast kernel and a hash of each intermediate stage. It is never packaged in an APK.

| Compared over 897 windows | Bit-equal windows |
| --- | ---: |
| Device and diagnostic desktop build, fast kernels off, exact rounding | 897 |
| Device and diagnostic desktop build, fast kernels off | 892 |
| Desktop reference (wheel) and diagnostic desktop build, fast kernels on, exact rounding | 897 |
| Desktop reference (wheel) and diagnostic desktop build, fast kernels on | 895 |
| Device and desktop reference | 0 |

- **The difference comes from the AVX2/FMA version of the float matrix multiplication (`gemm`).** arm64 has no such path in this crate. On the 150 windows, the first differing stage is the attention scores of the first attention layer, in every window. Switching off only `gemm` gives the same output as switching off all four fast kernels, so the integer matrix, GELU and softmax versions change nothing there. The effect of FMA was not separated from that of the summation order.
- **Window 34 was an error of the control, not of the device.** The desktop control was built for `x86_64-pc-windows-gnu`, where `round()` turned 0.49999997 into 1 instead of 0. One such value in the quantized activations changed the rest of that window. The device and the wheel both round correctly. The device gave the same bytes for window 34 in every run.
- The JNI library for desktop tests is built with the same toolchain and may have this rounding error. It was not checked for it. It is not the reference.
- The diagnostic tool was also run as an arm64 program on the device, on the 150 windows. All stage hashes, rank normalization included, are equal to those of the desktop build with fast kernels off and exact rounding. For this run it was placed in its own folder under `/data/local/tmp`, outside the benchmark package, and removed afterwards.

The builds with exact rounding are modified diagnostics. They explain the difference and do not replace the reference.

#### Detection on device output

Because the outputs differ, the device logits were scored on their own against the public beat annotations, with the scoring rules of milestone 2. The rules were written down before the device was scored. No pass limit was set. The windows were prepared and gated on the desktop and run through the self-test activity, so this covers inference on the device, not window preparation on the device or the live monitor.

| Record | Desktop TP / FN / FP | Device TP / FN / FP |
| --- | ---: | ---: |
| 100 | 2262 / 2 / 3 | 2262 / 2 / 4 |
| 101 | 1846 / 0 / 2 | 1846 / 0 / 2 |
| 103 | 2069 / 1 / 1 | 2069 / 1 / 1 |
| Pooled | 6177 / 3 / 6 | 6177 / 3 / 7 |

- The device has one false detection more, in record 100, in the window that starts at 240 s.
- Among detections in the owned spans, 782 windows are identical, 1 differs in count, and in 114 only centres move, by at most 1.5 samples (3 ms).
- **This is not a claim that device and desktop are equivalent.** It covers QRS detection only, on three clean records that may overlap with the training data.

### Size, latency and memory

MGQ300, Android 14 (API 34).

| Measure | Value |
| --- | ---: |
| `libsweepwave_ecg.so`, stripped, model included | 2378720 bytes |
| Benchmark APK, default | 6641376 bytes |
| Benchmark APK with the ECG property | 9050039 bytes (+2408663) |
| Load library and check model | 14.9 ms |
| First inference | 1044.1 ms |
| Inference per 10 s window, 150 windows | median 909.0, p95 932.2, max 959.7 ms |
| Inference during the stress runs, 27 windows | 910.5 to 1015.5 ms |
| Self-test PSS: before load, after load, after first call, after 150 windows | 11.6, 30.0, 47.7, 66.0 MB |

One window every 6 s therefore takes about 15% of one core. The self-test PSS includes the test's own buffers.

### Effect on the plotter

#### First measurement: preparation on the owner thread (35c5ad2)

Synthetic ECG, 12 channels at 1000 Hz, Hairline, 60 s, same APK, six runs alternating analysis off and on. Every run had 720012 of 720012 samples valid. Each run with analysis had 9 of 9 windows accepted.

Lateness is the time an update was published against its 100 ms schedule, relative to the median of the same run. Percentiles are nearest rank over 601 updates.

| Per run | Analysis off | Analysis on |
| --- | ---: | ---: |
| Lateness p95, ms | 11.4, 27.1, 34.1 | 20.0, 36.2, 17.6 |
| Lateness p99, ms | 40.8, 50.3, 50.4 | 42.0, 52.5, 36.7 |
| **Lateness max, ms** | **48.8, 54.0, 52.5** | **140.7, 106.7, 95.7** |
| Longest time between posted updates, ms | 167.6, 165.0, 168.3 | 218.7, 214.6, 211.5 |
| **Updates never posted** | **0, 0, 0** | **0, 0, 1** |
| Process CPU, % of one core | 53.0, 53.5, 54.9 | 66.2, 67.6, 65.6 |
| PSS after the run, MB | 66.4, 67.1, 67.5 | 73.9, 72.8, 74.7 |
| Peak resident memory (VmHWM), MB | 185.9, 192.0, 191.5 | 202.1, 202.0, 203.1 |

- The delay follows windows 0 and 1. Of the six updates due right after them in the three runs, five were 88.3 to 140.7 ms late and one was never posted. p95 and p99 do not show this.
- Preparing a window on the owner thread took 149.2 to 175.1 ms for windows 0 and 1, and 62.2 to 91.7 ms for the other seven. Why the first two cost more was not established. The delays fit this cost, and the skipped update probably has the same cause.
- Timing recovers within about two updates and the delay does not build up. Later windows stay inside or near the range without analysis.

#### After the fix: preparation on the analysis thread (f6ec2cc)

Same protocol and device. The limits were fixed before any run with the new build. One run of the old build the same day still showed the stall: at most 90.5 ms late, owner step up to 150.0 ms.

| Per run | Analysis off | Analysis on |
| --- | ---: | ---: |
| Lateness p95, ms | 19.6, 37.2, 14.0 | 19.1, 9.8, 20.6 |
| Lateness p99, ms | 40.9, 53.5, 39.6 | 40.0, 29.4, 39.5 |
| **Lateness max, ms** | **44.0, 56.6, 46.3** | **52.4, 45.0, 55.4** |
| Lateness max in the 1.2 s after a due window, ms | 24.3, 56.6, 45.6 | 28.0, 40.4, 13.0 |
| Longest time between posted updates, ms | 164.3, 168.3, 164.4 | 168.4, 168.7, 168.8 |
| **Updates never posted** | **0, 0, 0** | **0, 0, 0** |
| Longest owner step that claims a window, ms | | 4.7, 4.0, 3.4 |
| Longest preparation, analysis thread, ms | | 187.5, 173.4, 213.4 |
| Process CPU, % of one core | 53.4, 57.8, 52.1 | 65.8, 65.0, 66.9 |
| PSS after the run, MB | 67.0, 66.9, 66.6 | 73.5, 73.8, 73.1 |
| Peak resident memory (VmHWM), MB | 191.1, 191.0, 190.2 | 202.6, 202.2, 202.0 |

| Limit fixed beforehand | Result |
| --- | --- |
| Every run complete, 720012 valid samples, 9 windows due and accepted | pass |
| No update missing | pass |
| No update more than 100 ms late with analysis on | pass, 55.4 ms |
| After a due window: at most 5 ms above the worst run without analysis (61.6 ms) | pass, 40.4 ms |
| After a due window: median at most 10 ms above the runs without analysis | pass, 11.5 ms below |
| Longest time between updates at most 17 ms above the runs without analysis (185.3 ms) | pass, 168.8 ms |
| Owner step that claims a window at most 10 ms | pass, 4.7 ms |

- No stall caused by analysis is visible any more. The work did not get cheaper, it moved: CPU and memory cost are unchanged.
- The median limit alone would not have found the original stall. The maximum and the owner step do.
- A first attempt at this batch was void: two test scripts overlapped and stopped each other's runs. Five of its six runs left no report. The sixth finished and showed no stall, but is not counted. The table is the complete repeat.
- Three runs per mode cannot exclude rare stalls.

"Posted" means the canvas was handed to the system, not that it was seen on the display. There is no clean memory figure taken during inference in the stress runs, because the one run sampled that way was disturbed by the sampling.

### Reproduce

Needs Rust 1.86.0 (`x86_64-pc-windows-gnu` host, `aarch64-linux-android` target) in `.rust-toolchain-local` and NDK 27.0.12077973. The script installs nothing. The `.so`, the model and the toolchain are not in Git.

```powershell
$model = "$env:USERPROFILE\Downloads\SweepWave-AI-Models\codec_v7_int8.oecq"
powershell -NoProfile -ExecutionPolicy Bypass -File tools\Build-EcgNative.ps1 -Model $model -Test
.\gradlew.bat --offline :ecg-native:test --rerun "-PecgHostLib=$PWD\native\out\host\sweepwave_ecg.dll"
.\gradlew.bat --offline :waveform-core:test --rerun
.\gradlew.bat --offline assembleBenchmark "-PecgNativeLibs=$PWD\native\out\jniLibs"
```

Install the APK with `adb -s <serial> install -r`. The activities need the `DUMP` permission, so only the adb shell or system apps can start them:

```powershell
$app = 'dev.sweepwave.demo.benchmark'
adb -s <serial> shell am start -n $app/dev.sweepwave.demo.EcgSelfTestActivity --es run <id>
adb -s <serial> shell am start -n $app/dev.sweepwave.demo.EcgStressActivity --es run <id> --ez analysis true
```

The self-test reads `windows.f64le` from the app's external files folder `ecg` and writes `report.json` and `logits.f32le` there. The stress run writes `stress-<id>.json`. Build the input from the milestone 2 dump and compare with (`$py` and `$model` as above):

```powershell
& $py -B tools\ecg-ai\device_parity.py pack --out windows.f64le --per-record 50 100.f64 101.f64 103.f64
& $py -B tools\ecg-ai\device_parity.py compare --model $model --windows windows.f64le --report report.json --logits logits.f32le --out result.json
```

Build the diagnostic tool, run it, and score stored logits. Kernel bits: 1 `gemm`, 2 integer matrix, 4 GELU, 8 softmax, 16 exact rounding; 15 is upstream behaviour, 16 matched the device and 31 matched the wheel:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\Build-EcgParity.ps1
native\out\parity\host\ecg-parity.exe run 100.f64 16 stages16.tsv logits16.f32le
native\out\parity\host\ecg-parity.exe run 100.f64 31 stages31.tsv logits31.f32le
native\out\parity\host\ecg-parity.exe diff stages16.tsv stages31.tsv
& $py -B tools\ecg-ai\device_parity.py score --out score.json --record 100 100.csv logits.f32le 100.atr
```

`logits.f32le` from the self-test gives the device column of the score table, `logits31.f32le` the desktop column.

`compare` exits with 1 when parity fails, which is the expected result today. The lateness figures come from a local reviewer script over the raw times in the stress reports.

### Limits

- **Noise gate, unresolved:** the motion gate added later fails its own protocol (ecg-signal-quality.md, "Evaluation results"). It accepts fewer windows with electrode motion noise than the milestone 2 gate, but not few enough, and it rejects too many unmixed windows in record 222. An accepted window is not a clean window. A later offline audit and experiment (ecg-quality-gate.md) found that it also keeps windows with an undeclared dropout of up to 2 s and with electrode pops; one of two experimental changes passed its exploratory limits, and none is switched on.
- **Boundary beats, partly resolved:** the stitching rule added later recovered 21 of 21 lost beats on its evaluation records, but removed only 42 of 68 duplicates and so fails its own 90% limit. Most of the rest are double detections inside one window (ecg-event-stitching.md, "Evaluation results").
- **Training overlap, unresolved:** records 100, 101 and 103 cannot be treated as held out (milestone 1).
- **Licence:** research and education only. One training teacher (CARMEN) is under a noncommercial licence. Do not distribute an APK that contains the model.
- One device, three runs per mode, synthetic signal for the stress runs. No battery, heat or long-run test. No clinical validation.

## Current state

Milestones 1 (desktop inference), 2 (window preparation and quality gate), 3 (continuous windows) and 4 (Rust/JNI on Android) are measured on public records and synthetic input. The model runs on the device and is connected to the window monitor, only in an opt-in benchmark activity.

Open before milestone 5 (markers):

- Device output does not match the desktop within the fixed limit. The cause is known and not removed. QRS detection on device output was scored on three records only; other outputs were not scored.
- The gate does not reliably reject electrode motion noise.
- Boundary stitching fails its duplicate limit. Double detections inside one window have no rule.
- Training overlap is not excluded.

Overlays and markers have not been started. Default builds contain no model and no native ECG library.
