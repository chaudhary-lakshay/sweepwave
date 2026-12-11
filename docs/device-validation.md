# POC-07 device validation handoff

## Preconditions

- Only the authorized Samsung Galaxy Tab Active3 SM-T570 (wireless ADB serial R52TA0GZ4EX; endpoint may change). Do not operate the connected Advantech or employer application.
- Charge the Samsung and keep it powered; current cursor A/B runner requires AC/USB/wireless power and battery >=30% before install. Confirm model, benchmark package and fresh APK.
- Run `:waveform-core:test :demo-app:assembleBenchmark` with JDK 17; capture build/test logs and preserve old raw evidence. Reference defaults remain unchanged.

## Next run

From the local Windows project, `powershell -NoProfile -ExecutionPolicy Bypass -File .\run-cursor-android.ps1`. The runner is syntax-checked; full execution has not been verified. It installs only the isolated benchmark package, compiles it in ART speed mode, runs the twin-session cursor/reference software Canvas raster probe, and runs reference/cursor 12x1000 Hz cached-grid LOSSLESS_HAIRLINE profiles. Compare owner geometry and build wall time, CPU per thread, UI stages, PSS, ART allocation/GC, frame deadlines, commit-grid/publication gaps, sample accounting, lag and runtime errors. Require successful cursor=true raster log and preserve raw logs for both cases. Frame commit callback is not physical presentation. Repeat if observed benefit is small or inconsistent. No automatic promotion from a single favorable run.

## Remaining gates

| Gate | Existing evidence | Required follow-up |
|---|---|---|
| Functional JVM | Exact geometry/lease/clock tests pass; see latest test log | Regression after any code change |
| Cursor geometry | Host raw-float equivalence, actual sliced/reused ring snapshots, independent review with caveats | Twin-session device software raster, compare cursor/reference |
| 3-channel baseline | Short measured benchmark, reference smoke | Repeat representative demo, capture frame/update and allocation/heap/native/PSS metrics |
| 12-channel stress | Short data integrity pass; high display jank | Isolate cursor A/B, retain full resolution; stress is diagnostic, not required normal profile |
| Lifecycle | Three background/foreground smoke cycles | Rotation, detach/reattach, restart and pause/resume without stale frames or leaks; record expected reset behavior |
| Endurance | Short physical samples and host accelerated logical-time test (see logs) | Longer actual-device repeated replay, sample accounting, memory/GC trend, UI responsiveness and crashes; agree duration and performance targets before final acceptance |
| Hardware raster and readability | Software raster probes and screenshot smoke | Hardware-accelerated visual checks at resize/rotation, gap/seam/erase boundaries, valid zero, label/scale readability |
| Review & closure | Claude/Codex cursor review only, design review completed | Independent integrated implementation review; document known failures and exact acceptance criteria; do not claim production/clinical readiness |

The original LLD and Notion POC plan are authoritative; this handoff does not silently create numerical acceptance thresholds or change scope. POC completion and distribution authorization are separate decisions. No publication or clinical use.
