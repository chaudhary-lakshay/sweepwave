# Offline ECG AI — experimental integration

## Model acquisition (verified 2026-12-30)

Upstream: https://github.com/vitaldb/openecg at `d741a4e81f1463a70fc9adceb18dc8372528b56b`.
Both artifacts were downloaded directly from this revision and verified against the previously recorded SHA-256 values. Store outside Git in `%USERPROFILE%\Downloads\SweepWave-AI-Models`.

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| `rust/crates/openecg-core/weights/codec_v7_int8.oecq` | 1966373 | `731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7` |
| `openecg/models/codec_v7.pt` | 4926411 | `762de655366e6d5a58e03257a8874532b21734611a828e14581ae691a7d9366c` |

The INT8 model is the primary candidate; the float checkpoint is for reference comparison only. No training is planned. Review upstream model/data terms and research-use limitations before distribution. Neither model has been executed or clinically validated by this project yet.

## Engineering milestones

1. Verify upstream codec API, license/model card, and desktop inference using known annotated public records. Record input rate, shape, output classes, accuracy, latency, and model revision.
2. Add an opt-in analysis adapter separate from the rendering path. Use raw timestamped ECG, resample to the codec's 500 Hz input, reject invalid/gapped windows, and preserve index-to-time mapping. Do not fabricate samples across gaps.
3. Evaluate 10-second windows with 6-second stride and central [2 s, 8 s) ownership to avoid duplicate and edge detections. Count no observation until an eligible window has completed. Test discontinuities, missing samples, stale results, and stop/restart.
4. Prototype a Rust/JNI Android module for arm64-v8a; benchmark actual native footprint, CPU, memory and interference with the plotter on Mason before enabling overlays.
5. Experimental P/QRS/T and ventricular-pattern markers only after validation. No automatic diagnostic label, alarm, or confirmed PAC count. Early-beat timing is not sufficient to establish PAC identity. Suppress observations on unusable or unsupported signals.
6. Retain stable plotter behavior with AI disabled. Run existing regression suite and annotated ECG validation; commit small reviewable milestones with measured results. Do not claim clinical readiness from engineering tests.

## Current state

Model files acquired and verified; feature branch published. Desktop inference, JNI, overlays, and device tests remain pending. The installed Rust/Python commands were not visible on the remote shell PATH at acquisition time.
