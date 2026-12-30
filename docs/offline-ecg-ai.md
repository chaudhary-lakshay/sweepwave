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

## Current state

Milestone 1 (desktop inference) is measured on three public records and synthetic input. The adapter, JNI module, overlays and device tests have not been started. The Android app and the plotter are unchanged.
