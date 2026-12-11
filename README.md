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

## Status — 11 Dec 2026

POC-01 through POC-06 implemented; POC-07 measurement and review remains open. Latest test counts and actual evidence are in `docs/validation-matrix.md`. The timestamp cursor is an opt-in experimental planner; the previous common-edge planner and lossy pixel envelope are not accepted. Cached-grid and lossless range/copy variants remain candidates, not default. Short 12-channel stress runs retained sample integrity but missed display-frame deadlines. Software raster checks do not establish hardware/clinical equivalence. No final performance or endurance acceptance.

See `docs/device-validation.md` for the remaining device gates, and `docs/provenance.md` for the independent development scope. The raw local benchmark artifacts live under `evidence/perf/` and are excluded from Git. This local working project is not published. Distribution rights, licenses, public metadata and intended-use review must be evaluated separately.
