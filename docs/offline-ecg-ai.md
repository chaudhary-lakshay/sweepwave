# Offline ECG AI — experimental integration

## Model acquisition (verified 2026-12-30)

Upstream: https://github.com/vitaldb/openecg at `d741a4e81f1463a70fc9adceb18dc8372528b56b`.
Both artifacts were downloaded directly from this revision and verified against the previously recorded SHA-256 values. Store outside Git in `%USERPROFILE%\Downloads\SweepWave-AI-Models`.

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| `rust/crates/openecg-core/weights/codec_v7_int8.oecq` | 1966373 | `731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7` |
| `openecg/models/codec_v7.pt` | 4926411 | `762de655366e6d5a58e03257a8874532b21734611a828e14581ae691a7d9366c` |

The INT8 model is the primary candidate; the float checkpoint is for reference comparison only. No training is planned. Review upstream model/data terms and research-use limitations before distribution. The INT8 model has been run on the desktop only (milestone 1 below); the float checkpoint has not been run. Neither is clinically validated.

## Engineering milestones

1. Verify upstream codec API, license/model card, and desktop inference using known annotated public records. Record input rate, shape, output classes, accuracy, latency, and model revision.
2. Add an opt-in analysis adapter separate from the rendering path. Use raw timestamped ECG, resample to the codec's 500 Hz input, reject invalid/gapped windows, and preserve index-to-time mapping. Do not fabricate samples across gaps.
3. Evaluate 10-second windows with 6-second stride and central [2 s, 8 s) ownership to avoid duplicate and edge detections. Count no observation until an eligible window has completed. Test discontinuities, missing samples, stale results, and stop/restart.
4. Prototype a Rust/JNI Android module for arm64-v8a; benchmark actual native footprint, CPU, memory and interference with the plotter on Mason before enabling overlays.
5. Experimental P/QRS/T and ventricular-pattern markers only after validation. No automatic diagnostic label, alarm, or confirmed PAC count. Early-beat timing is not sufficient to establish PAC identity. Suppress observations on unusable or unsupported signals.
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

The 28 tests do not need the model.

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

Experimental and opt-in. `EcgWindowPreparer.prepare(snapshot, startNs)` in `waveform-core`, package `dev.sweepwave.poc.analysis`, turns one 10 s window of retained raw samples into 5000 samples at 500 Hz, or returns a typed rejection. Nothing in the app calls it. It reads a detached `TraceSnapshot`, never changes the raw samples, and is not part of the rendering path. It never fills a gap: one missing, invalid or nonfinite sample rejects the whole window.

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

The folder needs `.dat`, `.hea` and `SHA256SUMS.txt`. TP, FN and FP came from local reviewer scripts that are not in the repository, so those columns cannot be reproduced from the repository alone.

### Limits

- Four different recordings in total, all from MIT-BIH, one lead. Record 118 and the others are not held out from the model's training.
- Rates other than 360 Hz were tested with synthetic signals only.
- Only samples inside the window are used, so about 65 ms at each end (130 ms at 250 Hz) is less accurate. This lies outside the central 6 s.
- No Android or device measurement was made.

## Milestone 3: continuous windows (measured 2026-12-31)

Experimental and opt-in. `EcgWindowMonitor` in the same package walks one ECG channel of a running session in 10 s windows that start every 6 s. The caller runs `poll()` between engine ticks and gives detection times back through `submit(ticket, times)`. It contains no model and no detector, and nothing in the app calls it: `ReplaySession` keeps its engine private. It only reads detached snapshots, never the raw samples in place.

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

- The bench submits empty lists. It checks windows and ownership, not detections. The model has not been run through the monitor.
- An accepted window is still not a clean window. The electrode motion result of milestone 2 applies unchanged.
- The first 2 s of a record and the tail after the last owned span belong to no window.
- Two windows can place one beat on opposite sides of a boundary, so a beat there can be counted twice or lost. There is no merge rule.
- A gap in the 4 s overlap of two windows rejects both, which leaves 12 s not observed.
- Lateness is measured in signal time. While the engine is paused or after the record has ended, an unanswered ticket never expires.
- Tickets dropped by a stop, error or restart give no event. A caller must count every unanswered `Ready` window as not observed.
- The error state was tested with a simulated engine status, because the replay engine could not be brought into it from a test.
- The monitor must run on the engine's thread. Its cost was not measured, and no Android or device test was made.

## Current state

Milestones 1 (desktop inference), 2 (window preparation and quality gate) and 3 (continuous windows) are measured on public records and synthetic input. The gate does not reliably reject electrode motion noise. The model and the window monitor have not been connected to each other or to the app. The JNI module, overlays and device tests have not been started. The Android app and the plotter are unchanged.
