# POC-07 device validation handoff

## Mason MGQ300

The Mason MGQ300 is also authorized for the isolated benchmark. Use the Mason runner and procedure in [the validation matrix](validation-matrix.md#poc-07-mason-mgq300-measurements-23-december-2026). The Samsung runner below remains specific to that device.

## Samsung preconditions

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


## Mason follow-up checks

Build and install the latest benchmark with `./gradlew.bat :demo-app:assembleBenchmark` and `adb -s <serial> install -r demo-app/build/outputs/apk/benchmark/demo-app-benchmark.apk`. Use an unlocked, USB-powered MGQ300 with the screen locked to portrait orientation. Leave the demo in the foreground and run one check at a time.

- `./run-mason-rotation.ps1 -Serial <serial>` checks running and paused rotations, Scroll mode, session identity, frame activity and trace presence. It restores the portrait lock in a finally block. If interrupted externally, verify with `adb -s <serial> shell wm user-rotation`.
- `./run-mason-repeat.ps1 -Serial <serial>` checks two consecutive 120-second synthetic replays in one process using the Restart control. It samples PSS roughly every ten seconds.
- `./run-mason-trace.ps1 -Serial <serial>` captures four local Perfetto traces and window frame statistics. For each trace, use `trace_processor_shell -q docs/render-timing.sql <trace.pftrace>` locally. Review trace health messages before interpreting slice means. The final script adds capture guards to the commands used on 23 December.

All three stop the benchmark on exit. Logs are under the ignored evidence/perf directory. Full screen images are processed in memory only during the rotation test.


### Opaque tile experiment

Run `./run-mason-aa.ps1 -Serial <serial> -Tiles` to install the benchmark APK, require the additional tile raster checks, then compare PAIRED_AA with OPAQUE_TILES in both orders. Use `./run-mason-rotation.ps1 -Serial <serial> -Tiles` on the installed APK for rotation, paused Scroll, return to Sweep and resume. The pixel check counts colored columns and cannot detect every seam or shape error.


### SurfaceView experiment

Use the same powered, portrait-locked Mason MGQ300. Build the benchmark APK before running the comparison. These scripts target only the benchmark package.

1. Run `./run-mason-aa.ps1 -Serial <serial> -Surface`. This installs the APK and runs the raster probe, then the regular View, SurfaceView twice, and the regular View again. Each uses PAIRED_AA, three synthetic channels and the same layout. The script prints the evidence directory name.
2. Run `./measure-mason-surface.ps1 -Directory evidence/perf/<directory-name>` on the completed capture. Check the layer names if another Android version produces an ambiguous match. Report the actual layer intervals separately from gfxinfo.
3. Run `./run-mason-rotation.ps1 -Serial <serial> -Surface` for rotation, mode change, Home and foreground recovery. It restores portrait lock.
4. Run `./run-mason-surface-stress.ps1 -Serial <serial>` for a 12-channel replay at 1,000 Hz per channel and a background shutdown check.

The worker redraws only when the session publishes data or changes its viewport. It owns one scene, one attachment and at most one draw lease. Surface destruction wakes the worker and waits for cleanup before returning. A stalled graphics driver could delay that callback, so retain the stop-time measurements. This remains a benchmark option.


For the dense display test, run `./run-mason-surface-stress.ps1 -Serial <serial> -Style LOSSLESS_HAIRLINE -CheckBands` in each orientation. The script uses the installed benchmark APK and leaves the rotation setting alone. With the band check enabled, it samples the foreground screen in memory and saves only the band coordinates. Other available styles are PAIRED_AA (default) and OPAQUE_TILES. Missing posts, skipped publications, fewer than 100 profiled draws, unconfirmed worker shutdown or sample accounting errors fail the check.
