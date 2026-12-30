# POC-01 validation — 2026-12-11

Scope: time/configuration/clock primitives, not the full waveform engine.
Environment: Windows, JDK 17.0.12, Kotlin 1.9.25, Gradle 8.1, JUnit 4.13.2.

| Check | Result |
|---|---|
| Exact rational 360 Hz timestamps against BigInteger | PASS |
| Fractional rate and reduction | PASS |
| Capacity ceil against BigInteger | PASS |
| Channel offsets and inclusive final slot | PASS |
| Exact greedy chunk partition | PASS |
| Fixed grid peek/seal and unique final cutoff | PASS |
| Reviewed late-delivery boundary arithmetic | PASS |
| Pause/resume clock | PASS |
| Logical reservation formula | PASS |
| Defensive channel list copy | PASS |
| Invalid configuration rejection | PASS |

First offline Gradle build failed plugin resolution. Normal Gradle dependency resolution then succeeded: :waveform-core:test exit 0, 11/11 tests. Independent direct Kotlin compiler + JUnit run exit 0, OK (11 tests). Gradle wrapper generation exit 0; pinned 8.1. Reports under waveform-core/build/reports/tests/test and local poc01-*.log files. Run gradlew.bat :waveform-core:test to reproduce.

V35/V40/V44 partially exercised at primitive level; full event oracle, actor, raster, lifecycle and performance tests still pending. No medical validation or actual memory measurement. No remote configured or publication performed. No employer repository or waveform asset imported.

## POC-02 validation

Added SyntheticSignal.kt, EventOracle.kt and SourceTest.kt. Pure indexed mathematical ECG (Gaussian bumps), pleth (pulse envelope and bump) and respiration (sinusoids); seed-derived noise, shared source time. No recorded data or physiological validation. Normal chunks use exact greedy maximal span; deterministic fault script supports drop, delay, duplicate, conflicting duplicate and selected quality flag. One cursor per channel, bounded script (4096 entries), no full-record samples allocated. Script metadata currently uses bounded JVM objects; packed memory formula and actual allocation peaks remain unverified.

Command: gradlew.bat --offline --console=plain :waveform-core:test. Exit 0; BUILD SUCCESSFUL; 24 tests passed (11 existing + 13 new). Evidence: poc02-build.log and Gradle test XML/report. New tests cover finite/nonconstant waveforms, seeded indexing, expected sequence coverage, non-consuming peek, stable channel ordering, dropped/delayed replacement, duplicates/conflicts, quality selection, beyond-end exclusion, exact end cutoff, partition-invariant ordering, invalid scripts and first chunks of a 24-hour synthetic plan. The latter is not a 24-hour endurance or heap test. V40/V52 source-level checks pass; engine integration and actual late classification remain pending POC-03.

## POC-03 validation

Added ChannelStore.kt (primitive-array pending and dense trace rings, detached snapshots) and SessionEngine.kt (single-owner synchronous tick engine, fixed-grid cutoff, per-sample disposition, atomic commit, inclusive missing slots, bounded retention, pause/restart and lag auto-pause). No renderer or actual asynchronous scheduler yet; owner serialization is a caller contract, to be enforced in POC-05. Snapshot allocation and restart temporarily overlapping arrays are not measured; final frame-pool/peak budget still pending.

Command: gradlew.bat --offline --console=plain :waveform-core:test. Exit 0, BUILD SUCCESSFUL. Test XML: CoreTest 11, SourceTest 13, EngineTest 10; all 34 passed, zero failures/errors/skipped. New checks: pre-roll and final inclusive end, final missing and offsets, first-admitted precedence and late non-rewrite, exact reviewed delivery boundary (1575/1600 admitted for t=1020ms; 1601 missing), 1.5s stall and 3s auto-pause/resume equivalence, pause mid-event with atomic visibility, discard/restart epoch, trailing silence and flags, 35s simulated retention and snapshot isolation, singleton off-grid end. V03/V07/V08/V34/V41/V42/V43/V48/V52 exercised for this synchronous synthetic core, not full platform validation. No measured throughput, heap, 24h endurance, clinical or actual device testing. Evidence: poc03-build.log, poc03-exit.txt, Gradle XML/report. Next POC-04 geometry.

## POC-04 validation

Added Viewport.kt, FramePlanner.kt and GeometryTest.kt. Full-resolution platform-independent scroll/sweep geometry, fixed scale and display-only inversion, time/amplitude clipping, seam splitting with explicit path starts, isolated valid points, no joins across invalid/missing slots, final-missing marker and history-unavailable flag, bounded primitive vertex arrays, identity metadata, and exact integer pixel-center erase oracle. Source samples remain unchanged.

Command: gradlew.bat --offline --console=plain :waveform-core:test. Exit 0; BUILD SUCCESSFUL; 47 tests passed (34 existing + 13 geometry tests), zero failures/errors/skipped. New checks include exact time/amplitude mapping, clipping crossings, inversion, all invalid qualities, valid zero vs nonfinite values, sweep seam and exact seam endpoint, negative phase and erase endpoint, randomized BigInteger erase oracle, waiting/future exclusion, final missing and eviction metadata, invalid viewport rejection and randomized bounded geometry without wrap bridges. V01/V02/V18/V21/V23/V37/V38/V50 exercised at pure geometry level; V49 snapshot isolation previously tested. Actual Canvas raster/AA, paint mask application, UI attachment and frame retirement not yet tested. Current immutable input copies full bounded trace retention rather than only visible slots; output arrays allocated per plan, not yet pooled. Geometry and logical bounds are not actual measured memory or throughput. POC-05 must enforce ownership, visible-window copying, lease and lifecycle limits; POC-06 actual Android drawing. Evidence: poc04-build.log, poc04-exit.txt, Gradle test XML/report. No commit/push or clinical validation.

## POC-05 validation

Added ReplaySession.kt with one background owner, bounded 32-command FIFO, conflated frame requests, three preallocated multi-channel vertex-buffer groups, one reusable visible snapshot buffer per channel, single active draw lease, identity-scoped attachment tokens and configuration revision, asynchronous detach acknowledgement, reserved shutdown, independent timeout supervisor and explicit error result. Restart reuses primitive sample arrays. Frame planning is serialized inline with the background owner, not a separate planner worker. The renderer must perform attach/draw/release/detach on its UI thread and never block it waiting for receipts; already acquired frames remain readable until lease release. Actual Android drawing and UI retirement behavior not yet tested. Attach/configure/detach use a short shared gate rather than the FIFO; attach/configure inputs are validated before acceptance. Per-frame metadata objects and fault descriptors are bounded JVM objects, actual allocation/GC and catch-up throughput still unmeasured.

Command: gradlew.bat --offline --console=plain :waveform-core:test. Initial 56/56 passed; fixed token equality to prevent cross-session reuse and distinguished invalid commands from internal owner failures. Final rerun exit 0, BUILD SUCCESSFUL. Gradle XML: CoreTest 11, EngineTest 10, GeometryTest 13, SessionTest 12, SourceTest 13 = 59 passed, 0 failures/errors/skipped. Session checks: owner commits without renderer, command legality, pause/resume, detach while lease outstanding, new attachment, config revision, epoch restart, shutdown waiting for draw, shutdown timeout, released lease unreadable, conflated requests/pool bounds, caller wait timeout, cross-session token rejection, multi-channel frame identity and full mailbox cancellation with blocked owner. V09/V27/V33/V36/V39/V46/V51 exercised for JVM reference owner; real Android lifecycle/raster and stress/endurance remain pending. Evidence poc05-build.log, poc05-final-build.log, poc05-final-exit.txt and Gradle XML/report. No commit/push/publication. Next POC-06 Android reference renderer/demo.

## POC-06 build evidence

Added waveform-android reference Canvas View/painter and demo-app Compose host with synthetic ECG/Pleth/Resp, sweep/scroll, pause/resume/restart and diagnostics. Application ID dev.sweepwave.demo; no sensor/network permission requested. Build toolchain upgraded to AGP 8.10.1, Kotlin 2.2.0, SDK 35, Gradle 8.11.1, Java 17. Command: cached Gradle 8.11.1 executable --console=plain :demo-app:assembleDebug :waveform-core:test. BUILD SUCCESSFUL, exit 0, 58 tasks executed, all 59 JVM tests passed. APK demo-app/build/outputs/apk/debug/demo-app-debug.apk, 8,840,412 bytes. Wrapper distribution URL updated to 8.11.1 after build. Build emitted a Kotlin data-class copy visibility warning (EventOracle.kt), to resolve before future Kotlin upgrade.

Device validation blocked: Samsung USB transport reported unauthorized before and after adb reconnect offline and adb server restart; no installation attempted while unauthorized. Android raster, actual controls/lifecycle and performance remain untested; POC-06 implementation built but device verification pending. Existing iBSM untouched. No commit/push/publication. Evidence poc06-build.log, poc06-exit.txt, Gradle XML report and APK.

### POC-06 Samsung smoke test — 2026-12-11

Secure wireless ADB paired; model SM-T570, Android 13, 1200x1920. First APK installed successfully and launched cold in 2454 ms. Screenshots showed all three synthetic waveforms and ECG dropout; UI dump confirmed pause and scroll operation, 259 missing slots and zero late samples. Defect: Canvas drawColor overpainted the Compose header/buttons in captured screenshots despite accessible controls. Fixed with explicit Canvas bounds clip and bounded background rectangle, Compose clipToBounds. Corrective Gradle build exit 0 (core tests up-to-date; prior 59 passed), installed successfully; cold launch 1748 ms. Visual inspection confirmed title, educational warning, controls and all waveforms visible. UI-driven restart (missing reset to 0), pause, scroll while paused (missing count held at 90), resume (259 missing, 0 late), return to sweep running (259 missing, 0 late) verified by UI dump; process remained alive and no matching recent AndroidRuntime fatal lines. Evidence: evidence/sweep-running.png, sweep-paused.png, scroll-paused.png, ui-fix-running.png, ui-fix-verified.png; poc06-ui-fix.log and exit marker. These are smoke checks, not formal raster pixel equivalence, comprehensive lifecycle/stress or performance validation. No patient data, no existing iBSM changes, no push/publication.

## POC-07 initial performance investigation — 2026-12-11

Samsung SM-T570 Android 13, 1200x1920, wireless ADB, debug APK, three synthetic channels (360/125/50 Hz), 6s sweep window. Procedure for each of five variants: cold launch, 8s warmup, gfxinfo reset, top -b -d 2 -n 12, gfxinfo and meminfo. Mean CPU excludes first sample (100% = one core); PSS in MiB; single short run per variant, not production benchmark. Original: 507 frames, jank 402/507=79.29%, median/p95 36/57 ms, CPU 118.9%, PSS 128.7. Batched lines + publication-only redraw: 273/275=99.27%, 44/77 ms, CPU 100.5%, PSS 127.3. Bitmap layer: 251/282=89.01%, 53/69 ms, CPU 104.0%, PSS 145.8; 226 slow bitmap uploads. Continuous path: 273/274=99.64%, 48/65 ms, CPU 114.5%, PSS 141.6. Primitive geometry hot-loop + batched lines (current experimental APK): 272/275=98.91%, 48/77 ms, CPU 99.45%, PSS 127.19. Not accepted for performance; no variant resolves jank. Original has best observed frame times, current experiment lower CPU but worse frame timing. Path thread samples: owner 34–47% core, main ~21–22%, RenderThread ~19–24%, JIT ~15–19%; paused process 6.4–9% CPU. No proof of sole bottleneck. Hot-loop uses primitive snapshot reads, enum entries and in-range clipping fast path; 59/59 existing JVM tests passed after changes; visual screenshot all three traces/warning, 259 scripted missing, 0 late. Three background/foreground cycles on same PID 14058 passed (paused each return), then resumed RUNNING; filtered recent AndroidRuntime no fatal matches. Raw logs/screenshots and experimental source backups under evidence/perf; build logs poc07-*.log. Current variant installed for diagnosis only, not selected as release renderer. Need production-like profiled benchmark, owner vs renderer isolation, exact raster equivalence, 12-channel stress, repeat runs/rotation and endurance. No commit/push/publication. POC-07 OPEN.

## POC-07 release-like isolation — 2026-12-11

Added separate local benchmark application ID dev.sweepwave.demo.benchmark, non-debuggable, unminified, debug-signed, release library fallback; package flags verified without DEBUGGABLE. Online :demo-app:assembleBenchmark :waveform-core:test succeeded including release annotations and lint vital after offline missing lint dependency and unsuccessful task-skip attempt. Prior 59 JVM tests up-to-date. Installed benchmark only on Samsung SM-T570; cmd package compile -m speed -f succeeded. Script run-isolation-benchmark.ps1: four independent cold launches, 12s warm-up, gfxinfo reset, nine top samples at 1s intervals, memory/GFX/thread/UI evidence. CPU mean last eight readings; PSS KiB/1024. Engine only (no renderer attached): 9.0% CPU, 12/23 jank, median/p95 18/28ms, 94.45 MiB PSS. Geometry only (attached, no drawing): 15.625%, 11/21 jank, 18/26ms, 92.14 MiB. Draw-only frozen frame (paused after 8s, forced redraw every 100ms): 60.75%, 86/86 jank, 57/69ms, 99.35 MiB. Full: 60.75%, 98/98 jank, 46/65ms, 99.25 MiB. All four UI dumps report expected 259 missing and zero late; full RUNNING, draw PAUSED. Draw-only RenderThread 48–54% core, owner 0–2%; slow issue draw commands 86/86, slow UI 0, GPU p95 8ms. Full RenderThread 43–47%, owner 8–12.5%; slow issue draw commands 98/98, slow UI 6, GPU p95 10ms. Single short run per scenario with differing draw frequencies; cannot subtract means to estimate exact cost, but render-command submission is demonstrated as dominant bottleneck on this setup. No 60fps claim; POC-07 open. Evidence evidence/perf/isolation/; benchmark stopped at end, original demo untouched. Next controlled AA/stroke trial then incremental sweep dirty-region/tile strategy if needed, subject to raster correctness. Production release, formal raster and endurance not validated.

## POC-07 stroke and tile experiments — 2026-12-11

Samsung SM-T570, same separate non-debuggable benchmark APK profile, AOT speed compilation, 12s warmup, gfxinfo reset, nine 1s top samples (mean of last eight), 3 channels, 6s sweep. Four stroke variants and two tiled variants, each one short run. Reference 1.8px AA: CPU 60.625%, jank 96/102=94.12%, median/p95 42/69ms, PSS 101.00 MiB, 96 slow draw events. 1.8px no AA: 48.375%, 97/99=97.98%, 34/61ms, 116.01 MiB, 97 slow draw. Hairline AA: 58.375%, 100/104=96.15%, 38/61ms, 96.95 MiB, 100 slow draw. Hairline no AA: 34.625%, 67/99=67.68%, 19/27ms, 94.19 MiB, 39 slow draw. Tiled reference: 60.75%, 102/106=96.23%, 42/57ms, 112.11 MiB, 30 slow draw. Tiled hairline no AA: 36.125%, 72/110=65.45%, 18/36ms, 108.97 MiB, 13 slow draw. All six reported RUNNING, expected 259 missing, 0 late. Visual screenshots reviewed for hairline no-AA and both tiled variants; all three traces visible, hairline thinner. No pixel equivalence or readability validation. Tile experiment compares actual coordinate sequences with previous content (not only hashes), uses 128px tiles, 3px gutters, 3MiB per-channel bitmap budget, fallback to reference drawing for oversize/scroll, overlays outside tile cache. Additional bitmap and scratch-array allocation/lifecycle not yet fully validated; remains benchmark-only. Both benchmark builds succeeded including lint; previous 59 JVM tests up-to-date, no new raster tests. Current normal default remains reference AA 1.8px; benchmark stopped after measurement. Best practical candidate is simple hairline without AA (42.9% less CPU, 26.44 percentage-point lower jank, p95 27 vs 69ms), not yet accepted. Tiled cache marginal jank benefit over hairline but worse p95 and PSS; no reason to promote yet. Evidence: evidence/perf/stroke and evidence/perf/tiles, run-stroke-benchmark.ps1, run-tile-benchmark.ps1, poc07-stroke-build.log, poc07-tile-build.log. Next: repeat controlled hairline/reference benchmarks; exact raster and visibility tests; inspect baseline Compose/grid/RenderThread overhead and consider alternative draw primitive only if justified. POC-07 still open; no endurance, stress, release or clinical acceptance.

## POC-07 repeat benchmark, grid isolation and software raster — 2026-12-11

Benchmark-only RasterProbe.kt invokes the actual WaveformPainter on Samsung Android software Canvas bitmaps (397x151) with deterministic manual clock, 100Hz synthetic ECG, four dropped chunks, 4s sweep and 300ms erase. Seven committed watermarks (including 3.9/4.0/4.1s wrap) × two styles (reference AA and hairline no AA). Independent BigInteger pixel-center mask and per-column fill reference, same geometry/Android raster primitives. Device log PASS frames=14 erasedColumns=376 gapChecks=2 wrapChecks=6: all compared pixels equal their style-specific reference, no residual pixels in checked erased columns excluding head overlay vicinity, no trace in tested interior missing interval. This is selected software raster coverage only; not GPU equivalence, tiled-cache validation, full geometry oracle or clinical/readability validation. Build :demo-app:assembleBenchmark :waveform-core:test exit 0 including lint; prior 59 tests up-to-date.

Repeat AOT speed benchmark on SM-T570, 12s warmup, nine 1s CPU readings mean last eight, six-second sweep three channels. Reference repeat: 61.875% CPU, 101/103 jank (98.06%), median/p95 44/65ms, PSS 104.78 MiB, slow draw 101. Hairline no-AA repeat: 36.375% CPU, 70/109 jank (64.22%), 17/26ms, PSS 100.73 MiB, slow draw 37. Hairline without grid: 29.875% CPU, 32/99 jank (32.32%), 15/23ms, PSS 96.87 MiB, slow draw 21. Grid-only (owner and geometry active; waveform, mask and head skipped): 25.125% CPU, 20/100 jank (20%), 12/22ms, PSS 92.30 MiB, slow draw 16. All RUNNING, expected 259 missing, 0 late. Grid omission is a diagnostic, not a proposed default; it removes grid information and grid-only also omits trace/mask/overlay. Results are individual short runs, not additive cost estimates or a release gate. Repeat hairline benefit confirmed. Next test static grid caching/batched grid and publication-to-presentation latency independently of display-vsync jank; preserve grid/erase behavior and readability. Source adds benchmark-only modes; regular demo default unchanged. Evidence evidence/perf/grid-raster/, run-grid-raster-benchmark.ps1, poc07-grid-raster-build.log. No commit, push or clinical use. POC-07 OPEN; hardware raster, 12-channel stress and endurance pending.

## POC-07 static grid and sweep timing — 2026-12-11

Implemented benchmark-only static grid variants (original per-line grid, batched vector, cached opaque bitmap up to 3 MiB shared across plots) and publication serial/time telemetry in frame leases. DrawMetrics measures acquire and CPU drawing completion using monotonic clock; Android frame-commit callback is a swapchain-submission notification, not physical presentation. Records 100 unique post-warmup updates, counts commit-grid and publication serial gaps within stable epoch/config; bounded arrays. Build :demo-app:assembleBenchmark :waveform-core:test exit 0 including lint and fresh 59/59 JVM tests. Samsung SM-T570, AOT speed, 3 channels/6s window, hairline no-AA across all scenarios; same short benchmark (12s warmup, nine 1s top samples, mean last eight). Original grid: 31.75% CPU, 48/105 jank (45.71%), median/p95 16/25ms, PSS 100.23 MiB, 21 slow draw events; acquire/draw completion/submission callback p95 38/43/164ms. Batched grid: 36.25%, 66/104 jank (63.46%), 18/29ms, PSS 95.75 MiB, 37 slow draw; p95 42/46/166ms. Cached grid: 27.75%, 30/109 jank (27.52%), 13/23ms, PSS 103.64 MiB, 12 slow draw; p95 39/42/162ms. Each scenario logged unique=100 skippedGrid=0 skippedPublications=0 callbacks=99; 259 scripted missing, 0 late. No skipped acquired update in these samples, not proof all frames physically displayed. Submission callback p95 still >100ms; no physical display latency measurement. Cached grid is candidate, not promoted: ~12.6% CPU reduction, 18.19 percentage-point jank improvement and ~3.4 MiB higher PSS vs same-run original-grid hairline. Single short run per variant; current 14 prior software raster comparisons did not cover new cached grid. Must validate grid pixels/mask and repeat longer runs, then 12-channel stress, lifecycle/rotation and endurance. Regular demo unchanged; only separate benchmark installed/stopped. Evidence: evidence/perf/grid-cache/, run-grid-cache-benchmark.ps1, poc07-grid-cache-build.log. POC-07 OPEN; no commit/push/publication/clinical claim.

## POC-07 cached-grid raster and 12-channel stress — 11 Dec 2026 (OPEN)

Build :demo-app:assembleBenchmark :waveform-core:test exit 0 including lint, previous 59 JVM tests up-to-date. GridRasterProbe compares actual cached grid alone and full waveform/mask composition against original per-line grid in software Canvas, 14 cases at 397x151, 839258 pixel positions per comparison stage, no differences. Device log PASS frames=14 erasedColumns=376 gapChecks=2 wrapChecks=6 gridChecks=14 gridPixels=839258. Cache background invalidation corrected. Hardware raster equivalence, resize/rotation and readability not established.

Samsung SM-T570, non-debuggable AOT-speed benchmark, cached grid + hairline no-AA, 6s window, 12s warmup then 17 CPU readings at 2s interval (mean last 16). Three channels 535 samples/s with scripted dropout vs 12 synthetic ECG channels at 1000Hz each without injected faults. Both ~45 seconds observed, not endurance. Three-channel: 31.94% CPU, 175/401 jank (43.64%), median/p95 16/26ms, PSS 108.62MiB, 79 slow draw commands; 23917 committed including 259 scripted missing, 23882 attempted/accounted, zero late/overflow. 12-channel: 80.97% CPU, 376/396 jank (94.95%), median/p95 40/57ms, PSS 140.38MiB, 369 slow draw commands; 535212 committed, 541576 attempted/accounted, zero missing/late/overflow. Logical stress reservation 46030104 bytes (43.90 MiB), not actual process heap. All 12 traces visible in screenshot; all channels AVAILABLE; both RUNNING throughout logged interval. Both 300 measured unique acquired updates, zero skipped grid/publications; p95 acquire/draw complete/commit callback respectively 40/44/163ms (3ch), 40/62/209ms (12ch), 299 callbacks each. Callback != physical presentation. Stress data integrity passes for observed interval; rendering performance fails, 12ch not accepted. No claim of no unobserved failures or completed endurance. Normal demo unchanged; benchmark stopped. Evidence evidence/perf/stress, run-stress-benchmark.ps1, poc07-stress-build.log. Next: separate stress data-path vs rendering acceptance; investigate pixel-column min/max envelope geometry with explicit gaps, seams, original sample preservation and raster oracle before adopting; longer lifecycle/rotation and endurance remain open. No publication or clinical use.

## POC-07 pixel-envelope experiment — 11 Dec 2026 (NOT PROMOTED)

Added experimental ENVELOPE_HAIRLINE preset and PixelEnvelope.reduceInPlace. Only merges exactly touching monotonic clipped line segments within one pixel column, preserving their y extrema (flat runs keep extent), leaving cross-column edges, independent points and reference sample store untouched. Intra-column ordering and subpixel shape intentionally not preserved. Eight targeted JVM tests added; fresh total 67/67 passed, build including lint exit 0. Existing Android raster probe passed 14 reference/hairline and 14 cached-grid cases; it does NOT test envelope raster fidelity. Same AOT speed cached-grid benchmark on SM-T570, 12s warmup and 17 CPU samples at 2s (last 16 mean), approximately 45s observations. 3ch envelope: 34.00% CPU, 237/400 jank (59.25%), median/p95 17/27ms, PSS 110.83 MiB, 81 slow draw commands; steady lines ECG 2052->2052, Pleth 712->712, Resp 285->285, no reduction. 23917 committed including 259 scripted missing, zero late/overflow, attempted/accounted 23882. 12ch envelope: 85.1875% CPU, 376/404 jank (93.07%), median/p95 42/53ms, PSS 123.86 MiB, 279 slow draw commands; at 45s commit each channel 5700->2128 segments (62.67% reduction; 68400->25536 across 12). 535212 committed, zero missing/late/overflow; attempted/accounted 540808. Both 300 acquired unique updates, zero skipped grid/publications; 299 callbacks. P95 acquire/draw done/submission callback: 40/44/164ms (3ch), 39/68/203ms (12ch). Compared to preceding full-resolution cached-grid runs (3ch CPU 31.94%, 43.64% jank; 12ch CPU 80.97%, 94.95% jank), no clear performance win; runs sequential, not randomized. 12ch hardware screenshot shows dotted-looking trace segments despite AVAILABLE status and no missing samples: visible regression, not acceptable. Likely subpixel/zero-length hairline rasterization effects, not established root cause. REJECT promotion; reference remains default, prior cached-grid/hairline full-resolution candidate retained. Envelope benchmark-only. Evidence evidence/perf/envelope/, run-envelope-benchmark.ps1, poc07-envelope-build.log. Benchmark stopped, normal demo unchanged. Next: profile 12ch owner, UI and RenderThread separately; avoid extra reduction work on main thread and do not pursue lossy variants without independent column-coverage/raster tests. Longer endurance and rotation still pending. POC-07 remains OPEN; no publication or clinical use.

## POC-07 12-channel thread/stage profiling — 11 Dec 2026 (OPEN)

Added opt-in owner wall-clock counters and UI painter counters, runtime ART GC stats in benchmark only; normal demo mode unchanged. Build :demo-app:assembleBenchmark :waveform-core:test succeeded including lint, fresh 67/67 JVM tests. Samsung SM-T570, 12x1000Hz synthetic channels, 6s window, AOT speed, 12s warmup, top -H 8 samples at 2s intervals, mean last 7, four short scenarios. Device battery 22%, temperature 31.2C reported before/after. Thread CPU means (owner/main/RenderThread/HeapTaskDaemon): engine-only 10.79/2.50/2.29/0.64%; geometry-only 37.07/2.14/2.07/0.36%; full-resolution cached-grid hairline 35.14/23.29/21.29/0.50%; envelope cached-grid 33.50/23.21/12.29/0.50%. Full 174/184 jank 94.57%, median/p95 40/57ms; envelope 150/170 jank 88.24%, 32/53ms. Both 100 acquired updates, zero skips and 99 submit callbacks; no late/missing/overflow in logged 12-channel stress. Full owner steady delta builds 200->251: mean build 30.91ms, geometry 29.93ms, snapshot 0.92ms (wall time). UI delta frames 100->200 means ms/frame total/labels-grid/copy/reduce/mask scan/trace Canvas calls/overlays: full 19.30/3.86/7.03/0.05/4.81/2.82/0.33; envelope 18.92/2.84/5.12/5.85/3.54/0.97/0.22. Remaining overhead not measured separately; instrumented wall times include scheduling, not render/GPU execution. Envelope reduces RenderThread load but moves ~5.85ms/frame reduction into UI, preserving prior visual rejection. Full ART bytes allocated delta 10s->25s ~1.49MB/s, 2 GC cumulative (150ms total), zero blocking GC in sample; not dominant observed cost, not proof against future GC issues. Data from sequential short runs, not randomized, trace overhead possible. Next evidence-based priority: remove per-column synchronized erase queries via exact integer interval/range computation and property-test against column oracle; optimize lossless primitive transfer (bulk array copy / precomputed packed primitives, preserve memory budget and lease ownership); only then consider planner hot path. No renderer promotion, no endurance/rotation or hardware raster acceptance. Benchmark stopped; normal demo unchanged. Evidence evidence/perf/profile, run-thread-profile.ps1, poc07-profile-build.log; no independent code review in this round, no commit/push/publication.

## POC-07 lossless erase ranges and paired-copy experiment — 11 Dec 2026 (OPEN)

Added Viewport.erasedRanges(watermarkNs,out) returning 0/2/4 integers for sorted half-open erased ranges. Exact integer floor division from strict-head/inclusive-end pixel-center oracle; at most two intervals; no per-column lease monitor calls. Added GeometryFrame.copyPrimitivesPaired and synchronized DrawLease.copyPrimitivesPaired: MOVE/LINE fast path preserves original Float primitives and points, caller-owned arrays, no additional persistent buffers. Benchmark-only RANGE_HAIRLINE and LOSSLESS_HAIRLINE presets; regular demo/reference unchanged. Added two JVM tests (exhaustive small viewport/time/erase combinations, 500 randomized large configurations all columns, waiting/scroll, 150 randomized geometry stream comparisons). Build :demo-app:assembleBenchmark :waveform-core:test succeeded including lint, 69/69 fresh JVM tests. Device software Canvas probe expanded to four styles: PASS frames=28 erasedColumns=752 gapChecks=4 wrapChecks=12 gridChecks=28 gridPixels=1678516, zero differences vs original per-style primitive stream/reference mask and grid. Not hardware equivalence.

SM-T570, AOT speed, 12x1000Hz synthetic, cached grid/no-AA hairline, 6s sweep, 12s warmup, eight top -H readings at 2s, mean last seven, sequential short runs. Baseline/range/lossless mean owner CPU 35.00/35.57/35.43%, main CPU 23.64/19.21/18.07%, RenderThread CPU 21.79/22.64/23.14%. UI stage wall time delta frames 101–200: total 19.27/13.01/13.29ms, copy 6.99/6.41/6.05ms, mask 5.32/0.064/0.079ms. Range-only mask cost ~98.8% lower; combined main CPU ~23.6% lower vs baseline. Baseline/range/lossless jank 170/182=93.41%,168/177=94.92%,169/182=92.86%; median/p95 42/57,38/53,38/53ms. PSS 158.02/149.42/148.42 MiB. 100 measured acquired updates each, zero skips, 99 submission callbacks, p95 callback 205/195/202ms. Last stress logs all RUNNING, zero missing/late/overflow; attempted/accounted matched, committed 296412/295212/296412. No acceptance on display performance. Paired copy modest measured benefit, not bulk prepacking; range-only total UI wall time slightly better than combined so no isolated definitive winner. Keep both as lossless candidates pending repeated tests and independent review. Owner geometry still ~29–31ms/build; next optimize planner with independent reference equivalence and avoid additional persistent memory. Battery 19->18%, 30.9C; benchmark stopped; charge before endurance. Evidence evidence/perf/lossless/, run-lossless-profile.ps1, poc07-lossless-build.log. No commit/push/publication, no independent code review this round. POC-07 remains OPEN; hardware raster/readability, rotation and endurance pending.

## POC-07 planner common-edge optimization — 11 Dec 2026 (NOT PROMOTED)

Added opt-in FramePlanner.planFastInto and VertexBuffer.putPair, preserving reference planner, same arrays and capacity. Fast path bypasses general clipping for uncut in-range edges, caches previous phase/value and checks right neighbour only for isolated-point cases. Exceptional edges retain original drawEdge. Benchmark-only fast_planner intent flag; session default false. Added 1,200 randomized reference comparison cases spanning seven rational/integer rates, invalid flags/values, inversion, clipping, watermark and sweep boundaries; compares raw float bits, vertex operations and geometry metadata. Fresh 70/70 JVM tests passed, build/lint exit 0. Existing device raster probe passed 28 waveform and 28 cached-grid software cases with zero differences; uses reference planner, not direct candidate raster test. No added persistent buffers.

Samsung SM-T570, separate AOT-speed benchmark, same 12x1000Hz synthetic channels, 6s sweep, cached-grid LOSSLESS_HAIRLINE both runs, 12s warmup and eight 2s thread samples, mean last seven. Reference vs candidate: steady owner geometry wall time (final ~5s delta) 30.82 vs 34.61ms/build, total build 31.60 vs 36.47ms, owner CPU 35.29 vs 40.86%, main CPU 15.21 vs 16.64%, RenderThread 20.71 vs 21.07%. UI stage wall time frames 101–200: 11.93 vs 11.67ms. Jank 170/184 (92.39%) vs 173/183 (94.54%), median/p95 32/48 vs 34/48ms, PSS 152.60 vs 144.41MiB. Both RUNNING, 296412 committed at last log, 301788 attempted/accounted, zero missing/late/overflow, 100 acquired unique updates with zero skipped grid/publication and 99 submit callbacks; callback p95 197 vs 206ms (not physical presentation). Sequential short runs, schedule variance and profiling overhead; no demonstrated performance benefit. Candidate NOT promoted; default reference retained. Battery 17% before/after, 30.8C, benchmark stopped. Evidence evidence/perf/planner/, run-planner-profile.ps1, poc07-planner-build.log. Next: target exact timestamp/phase cursor or incremental reuse only after separate host benchmark and independent review; no repeated speculative broad rewrites. Charge before longer testing. No independent code review this round; hardware raster/readability, rotation/endurance, performance acceptance still open. No commit/push/publication/clinical use.

## POC-07 host microbenchmark — 11 Dec 2026 (OPEN)

Added test-only PlannerMicrobench.kt and Gradle JavaExec task :waveform-core:plannerMicrobench (512MiB heap). Windows Ryzen 5 8645HS, HotSpot 17.0.12, two separate JVM executions, four warm-up and seven randomized-order measured rounds per execution. Timed timestamp and projection loops 1.2M samples/case/round, complete planner 48 single-channel frames/case/round, preallocated geometry writer, checksum consumption included. Initial harness projection-array off-by-one failed; fixed and retained initial-harness-failure.log. Both corrected runs exit 0; 70/70 JVM tests rerun and passed. Each fork checked exact sequential timestamp/phase cursor across 204,800 samples and equal workload checksums across all nine reference/candidate pairs. Fork1/fork2 medians (ns/sample): timestamp 1000Hz reference 2.379/2.396, cursor 0.385/0.394; 360Hz 2.328/2.335 vs 0.435/0.422; 1000/3Hz 2.384/2.432 vs 0.386/0.383. Projection 1000Hz 3.241/4.280 vs 1.647/2.293; 360Hz 1.799/4.154 vs 1.517/2.130; 1000/3Hz 2.059/4.414 vs 1.019/2.212. Full planner medians (microseconds/frame) 1000Hz reference 103.88/111.24, prior fast candidate 68.45/69.33; 360Hz 37.12/37.65 vs 24.92/25.31; 1000/3Hz 34.56/34.60 vs 24.29/22.92. Prior fast candidate still rejected on Android: desktop HotSpot improvement conflicts with actual ARM/ART stress result. Microbench is custom diagnostic, not JMH, not device timing, possible JVM loop optimization and host load variance; checksum cost included, synthetic single-channel windows; projection timing variable; cursor test-only and not integrated in actual planner. No inference of sixfold whole-renderer speedup. Next isolate cursor as one opt-in change in original reference planner, verify exact reference geometry and independent review, then Android A/B after charging. No tablet operation, production code or APK changes this round, no commit/push/publication. Evidence evidence/perf/microbench/fork1.log, fork2.log, exit files and initial failure log. POC-07 remains open.

## POC-07 integrated exact timestamp cursor — 11 Dec 2026 (OPEN)

Added internal TimelineCursor and reference-equivalent planCursorInto opt-in (cursor_planner benchmark extra, default off); original reference/previous fast planner unchanged. Integer quotient/remainder initialized from absolute first index, advances within timeline coverage, no persistent sample/geometry arrays; one cursor allocated per channel/build. New tests: exact cursor across six rates and near coverage boundary, 1,200 randomized raw-float-bit geometry comparisons, deterministic empty coverage snapshot and right-neighbour watermark cases. Fresh 73/73 JVM tests after adding boundary test; initial benchmark APK build including lint passed at 72 tests, subsequent change test-only. Two complete host benchmark forks exit 0: 1000Hz ref/cursor 107.76/89.96 and 105.56/89.18 us/frame (16.5%/15.5% less elapsed time); 360Hz 37.50/32.28 and 36.77/33.04 (13.9%/10.1% less); 1000/3Hz 35.34/30.47 and 34.50/28.93 (13.8%/16.1% less). All paired checksums match; isolated cursor/phase rows use test-only duplicate implementation, not integrated production cursor, and phase optimization not integrated. Full planner rows exercise actual candidate, synthetic all-valid in-range single-channel workload with common checksum overhead, custom diagnostic not JMH or Android. Both Codex and Claude read-only implementation review PASS, no blocking correctness issues; neither independently executed tests. Codex suggested deterministic boundary cases, added and passed. Claude noted reference/cursor differ for malformed out-of-timeline snapshots (outside store invariants), cursor allocation per channel/build, duplicate arithmetic, simultaneous flags prioritize cursor, lack of malformed/true mid-record reusable buffer and advance-at-N tests, dense workload bias. These are outstanding robustness/performance checks, not demonstrated valid-input defects. Review input and output in separate SweepWave-cursor-review-20261211 directory; Claude initially had environment warnings but completed exit 0. Samsung 14% unplugged; no device install or benchmark; defer until charged. Evidence evidence/perf/cursor/fork1.log, fork2.log, boundary-tests.log and exits. No promotion, commit/push/publication; POC-07 open. Next: cover genuine sliced snapshots and advance-at-N; measure actual cursor allocation and planner performance on Android A/B, then decide adoption.

## POC-07 cursor review follow-up — 11 Dec 2026 (OPEN, device blocked)

Added three tests: actual TraceStore ring wrap/eviction and reused SnapshotBuffer slices across 360, 1000/3 and 1000 Hz, comparing raw coordinate bits and metadata vs reference; advance at exclusive N rejected without mutating cursor; conflicting planner flags rejected. Fresh 76/76 JVM tests, benchmark APK build and lint passed. Initial harness compile error from accidental import replacement corrected; failed log preserved. Replaced duplicate timestamp benchmark cursor with actual TimelineCursor and added mixed missing/clipping workloads alongside dense. One host fork, four warm-ups/seven measured rounds, matching checksums and 204800 exact timestamp/phase checks. Actual timestamp reference/cursor ns/sample 1000Hz 1.910/0.387, 360Hz 1.853/0.509, 1000/3Hz 1.899/0.389. Complete planner medians us/frame dense reference/cursor: 107.77/96.58, 39.44/35.04, 35.98/32.15; mixed: 81.38/70.90, 31.06/25.76, 27.20/24.93. Synthetic host diagnostic, not JMH or Android; isolated phase experiment still not integrated. Added twin independent reference/cursor replay sessions to benchmark software raster probe, compiled but not run. Prepared run-cursor-android.ps1 with battery guard before installation, syntax checked, invoked and correctly blocked at Samsung 13% unplugged. No install or stress run; requires charging and >=30% as conservative local test gate. Script intended to run cursor raster comparison, reference/cursor 12-channel A/B with owner, UI, RenderThread, ART GC and sample integrity logs, finally stop benchmark. Full script runtime not verified beyond guard. Evidence evidence/perf/cursor-followup and cursor-android/battery-before.txt. Reference remains default; allocation and on-device pixel/performance tests, rotation/endurance pending. No new independent review, push or publication. POC-07 open.

## POC-07 accelerated retention regression and device handoff — 11 Dec 2026 (OPEN)

Samsung now AC powered; 12% initially, 13% on final check. Existing conservative 30% powered guard retained; no device APK install or benchmark. Added actual SessionEngine fake-clock accelerated replay test, no faults: normal 360/125/50Hz three-channel profile 600 seconds logical time, 321003 committed, 6005 clock steps, 183 retention snapshots checked; stress twelve 1000Hz channels 60 seconds logical time, 720012 committed, 605 steps, 84 retention snapshots checked. Both reach ENDED, exact expected committed slots and attempted/accounted equality checked each step, zero missing/late/overflow, pending empty at end, bounded 30s retention, evictions and first/last sequence exact, tail sample equals deterministic generator. Total 1041015 committed slots. Host wall times 86/112ms as logged by test, not throughput benchmark or actual-device endurance. Fresh 77/77 JVM tests, Gradle exit 0. README updated from obsolete POC01 scope; docs/device-validation.md records controlled test handoff and remaining gates, no unapproved quantitative acceptance targets. No code change beyond test; benchmark APK from prior build unchanged. Evidence evidence/perf/host-endurance/test.log and exit.txt, EngineTest XML system-out. Next physical step: charge to >=30%, run prepared cursor A/B/raster script; rotation, hardware raster, real endurance, integrated review and acceptance still open. No commit/push/publication.


## POC-07 Mason MGQ300 measurements, 23 December 2026

Android 14, USB, 1200 x 1920 at 60 Hz. The three-channel demo generates ECG at 360 Hz, pleth at 125 Hz and respiration at 50 Hz. ECG drops seven 37-sample chunks by design. The display updates at about 10 Hz. Android gfxinfo describes window frames, including Compose. Jank percentages do not measure sample loss or missed waveform updates.

### Rendering

The initial isolation run measured 17 ms median for engine and UI alone, 18 ms for grid alone and 48 ms for reference traces without the grid. Removing the grid and keeping a thin antialiased stroke produced 57 ms. Disabling smoothing on the thin stroke gave 17 ms, with different edge appearance. These are single runs.

The next experiment held the grid, planner, 1.8 px stroke and antialiasing constant. It compared the original renderer, paired primitive copying plus exact erase ranges, and a software layer on WaveformView. Each fresh launch had a nine-second warmup and a 13-second gfxinfo measurement. The second pass reversed the order.

| Variant | Median ms | P95 ms | Janky frames | UI drawing ms per update |
| --- | --- | --- | --- | --- |
| Reference | 40 / 48 | 77 / 81 | 134 of 147 / 137 of 152 | 2.65 / 2.80 |
| PAIRED_AA | 38 / 38 | 77 / 77 | 138 of 156 / 136 of 156 | 1.48 / 1.36 |
| Software layer | 53 / 53 | 97 / 97 | 133 of 146 / 133 of 146 | 39.03 / 36.58 |

UI drawing is cumulative drawChannels wall time divided by 200 draws, including warmup. Erase mask calculation fell from about 1.27 ms to 0.021 ms per draw. Frame deadlines still suffer. Keep the reference default. Profile RenderThread and GPU submission in a system trace before choosing a backend. Neither changing the stroke nor moving to a software layer is justified by these results.

The software raster probe passed all 35 comparisons at seven watermarks across five styles with cursor enabled. This includes the new paired style, gap, erase and wrap checks at 397 x 151. It does not establish hardware pixel equivalence. Both APK variants built and all 77 core tests passed.

### Lifecycle

Portrait to landscape and back recreated the view at 1160 x 1438, 1830 x 728 and 1160 x 1438. Each recreation restarted replay in the same process. Home and return left replay paused at 6.9 seconds. Tapping Resume advanced it to 11.4 seconds. The original portrait lock was restored. Decide if rotation should preserve playback before changing this behavior.

### Reproduction

Build the benchmark APK from this checkout. In Windows PowerShell run `./run-mason-aa.ps1 -Serial <Mason-USB-serial>` for the six timing cases. Add `-FullReplay` for the two-minute paired replay instead. Both runs install only the benchmark package, run a software raster check first and stop the app on exit. Use the powered test tablet and keep the app visible.

Local evidence under `evidence/perf/` includes `mason-isolate-101204`, `mason-aa-20261223-101413`, `mason-life-101700` and `mason-replay-101743`. The recorded runs used the test commands before consolidation. The final script adds end-of-run focus and process checks. The capture validator was checked against the saved profiles.

### Complete two-minute synthetic replay

PAIRED_AA reached ENDED at 120 seconds with zero remaining lag. All 63,944 attempted samples were accounted for. The 64,203 committed slots include exactly 259 scripted missing samples. Late and overflow counts were zero. PSS went from 83,581 to 96,076 KiB. This single replay cannot establish long-term memory stability. Bounded telemetry recorded zero skipped grid updates or skipped publications in the first 300 unique updates after warmup. It stops collecting at that point. Multi-cycle endurance, hardware visual checks and frame performance remain open.


## POC-07 rotation and Perfetto follow-up, 23 December 2026

### Rotation fix

The earlier restart on rotation was reproduced and fixed. A ViewModel now owns the replay, keeping the same session through configuration changes. The view detaches and reattaches with a fresh viewport. Sweep/Scroll mode uses saved instance state. Leaving the app still pauses playback. A new process starts a new synthetic replay.

The final Mason run retained one session. The replay watermark advanced from 4.8 s in portrait to 13.3 s in landscape. Pausing in Scroll mode held it at 18.7 s on return to portrait, then Resume advanced it to 25.6 s. In-memory screen samples detected all three trace colors across multiple columns at each of five checkpoints. This smoke check detects blank traces but cannot verify the accuracy of every pixel. The original portrait lock was restored. The software raster probe passed 35 comparisons. The core suite passed 78 tests including a paused reattachment regression. Both APK variants built.

### RenderThread measurements

One 10-second Perfetto trace per setting on the Mason MGQ300, after nine seconds of warmup. Three channels, full grid, original copy and mask logic, ART speed compilation. All values below are milliseconds. Slice means are computed with docs/render-timing.sql. GPU wait can overlap other stages. It is not direct GPU execution time.

| Stroke | Smoothing | Main draw mean | RenderThread draw mean | GPU wait mean | Window median / P95 | Janky frames |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1.8 px | On | 5.24 | 33.57 | 8.05 | 42 / 81 | 93.80% |
| 1.8 px | Off | 5.40 | 32.97 | 9.09 | 40 / 77 | 93.89% |
| Hairline | On | 5.95 | 37.62 | 8.09 | 44 / 77 | 93.44% |
| Hairline | Off | 5.24 | 13.90 | 5.80 | 25 / 36 | 93.55% |

Only the combined change lowered RenderThread time substantially. The window still missed most deadlines. Retain the original appearance. A future experiment should reduce the number of unchanged segments submitted to RenderThread and compare boundaries against the reference before considering a default change. Perfetto v60 reported 19 to 41 dropped negative timestamps per trace. Treat the comparisons as directional. Tracing overhead, one run per style and different sample counts limit precision.

Local evidence under evidence/perf/ includes mason-trace-102106 (exploratory), mason-trace-102442 (four stroke variants) and rotation-20261223-102715 (final rotation run). Keep raw system traces local because they include other process names and scheduling events.


### Repeat replay

The paired antialiased renderer completed two 120-second runs in one process via the Restart button. Each run accounted for 63,944 attempted samples, committed 64,203 slots including exactly 259 injected missing samples, and ended with zero late samples, overflow and lag. End-of-run PSS readings were 80,588 and 82,645 KiB, about 2.0 MiB apart. Two runs do not establish long-term stability. See evidence/perf/replay-repeat-20261223-102811. The benchmark was stopped and portrait lock verified.


## POC-07 opaque sweep tiles, 23 December 2026

The OPAQUE_TILES experiment uses the same 1.8 px antialiased stroke, paired primitive copy, erase ranges and original sample resolution as PAIRED_AA. In sweep mode it redraws changed 128 px tiles against the opaque background with the grid included. Erase and cursor overlays are drawn last. Scroll mode and plots exceeding the 3 MiB per-channel bitmap budget use direct drawing. This limit excludes primitive arrays and GPU copies.

The independent software reference passed seven additional waveform and grid comparisons at 397 x 151, including wrap and gap checkpoints. Each checkpoint also checked grid removal and unchanged-frame redraw. The seven checkpoints are separate from the original 35 raster comparisons. The probe is not proof of GPU pixel equivalence. Both builds passed, as did 78 core tests.

### Mason MGQ300 timing

Three synthetic channels, full grid, speed-compiled benchmark APK. Each case used a fresh launch, nine seconds of warmup and thirteen seconds of gfxinfo measurement. Values below follow execution order. UI drawing is cumulative drawChannels time divided by the first 200 draws including warmup. PSS was sampled at the end of each case.

| Case | Median ms | P95 ms | Janky frames | UI ms/draw | PSS KiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Paired 1 | 38 | 73 | 141/156 | 1.25 | 91,029 |
| Tiles 1 | 42 | 65 | 145/157 | 17.97 | 96,719 |
| Tiles 2 | 44 | 61 | 139/148 | 17.79 | 97,219 |
| Paired 2 | 38 | 89 | 138/155 | 1.20 | 87,840 |

In each tiled run 4,461 of 5,400 tile draws reused existing pixels. P95 decreased but both medians and memory increased. The number of slow UI thread frames rose from 2 and 16 to 132 and 129. Keep this experiment off by default. Before another implementation, measure primitive lookup, bitmap rasterization and upload separately. Avoid assuming that a higher reuse rate guarantees faster presentation.

All four samples had 259 scripted missing slots, zero late samples and no overflow. Evidence is under evidence/perf/mason-aa-20261223-103841.

The device rotation run retained the same session and showed all three colors at six checkpoints. The watermark advanced from 4.8 to 13.1 seconds during rotation, held at 18.2 seconds while paused in Scroll, and reached 22.2 seconds after restoring Sweep and resuming. See evidence/perf/rotation-20261223-104042.


## POC-07 dedicated SurfaceView worker, 23 December 2026

The opt-in surface benchmark uses the shared WaveformScene, the original 1.8 px antialiased stroke, paired copying, three synthetic channels and a six-second sweep. The normal app still uses WaveformView. The worker serializes attachment, viewport changes, frame leases, hardware canvas posts and detachment. A new surface gets a new worker. No frame lease is retained between draws.

### Mason MGQ300 results

Final build e574df3. Each fresh launch warmed up for nine seconds. The runner waited thirteen more seconds after resetting gfxinfo, sampled SurfaceFlinger and then read gfxinfo. Window statistics and layer intervals measure different things. The View shares the app layer with controls and labels, while SurfaceView has its own waveform layer. The separate paths change which frames contribute to Android's jank statistics. Use these values as diagnostics only.

| Host, in run order | gfxinfo janky frames | Presentation gap median / P95 ms | Maximum gap ms | PSS KiB |
| --- | ---: | ---: | ---: | ---: |
| View 1 | 144/163 (88.34%) | 99.99 / 133.35 | 166.68 | 90,515 |
| Surface 1 | 19/174 (10.92%) | 100 / 116.70 | 133.36 | 106,616 |
| Surface 2 | 18/167 (10.78%) | 100 / 133.33 | 150.02 | 106,157 |
| View 2 | 146/162 (90.12%) | 99.99 / 133.35 | 166.67 | 89,964 |

Each row uses the last 126 or 127 valid layer presentation timestamps. The median interval matches the 10 Hz replay schedule. Both surface runs posted 242 frames with no skipped publications. After excluding the first 100 posts, P95 time from publication to return from unlockCanvasAndPost was 19.51 and 18.77 ms. P95 lock-through-post time was 4.38 and 4.33 ms. These figures do not measure physical display latency. PSS was roughly 16 MiB higher. All cases retained expected accounting, including 259 deliberately missing ECG slots. The original 35 software raster checks, additional tile checks and 78 core tests passed. Software comparisons do not verify the separate hardware surface pixel by pixel.

Evidence under evidence/perf includes mason-aa-20261223-111140 (pilot) and mason-aa-20261223-111347 (final). Keep the renderer experimental pending longer lifecycle and memory testing. In particular, shutdown must wait for any outstanding canvas post before surfaceDestroyed returns, so a graphics driver stall can still block the main thread.


### Surface lifecycle and initial 12-channel failure

In rotation-20261223-111552 the same session continued through both rotations. Scroll remained paused at 18.6 seconds. After returning to Sweep, playback advanced to 22.4 seconds. Home paused the replay at 28.2 seconds and manual resume advanced it to 34 seconds. Color checks passed at all eight checkpoints. Three observed shutdown waits were 0, 2 and 0 ms.

The first 12-channel run (surface-stress-20261223-111718) failed. PAIRED_AA posted 85 frames and skipped 178 publications. The last post took 1,018 ms and no shutdown line appeared in the three-second capture window. All 317,544 attempted samples were accounted for at the last running snapshot. The process was force-stopped by the harness. Sample accounting and rendering must be checked separately.


### Dense viewport fix and stress comparison

At 266 dpi, the 1830 x 681 landscape surface left 42 px per row after gaps. The previous 43 px label consumed the row and prevented attachment. Runs 134049 and 134118 produced no frames and are excluded from timing comparisons. Label height now adapts to the available row, leaving 21 px of plot height here. The normal three-channel layout is unchanged.

Portrait comparisons on the previous build used twelve synthetic ECG channels at 1,000 Hz each. These short runs are diagnostic. Counts cover the captured interval and the runs differ slightly in duration.

| Style | Evidence suffix | Posts | Skipped publications | Worker stop wait |
| --- | --- | ---: | ---: | ---: |
| LOSSLESS_HAIRLINE | 134148 | 259 | 0 | 0 ms |
| OPAQUE_TILES | 134215 | 228 | 31 | 0 ms |
| PAIRED_AA | 134243 | 86 | 195 | 2 ms |

On the fixed build, LOSSLESS_HAIRLINE posted 270 frames in landscape (134328) and 269 in portrait (134359), with zero skipped publications. The final running snapshots accounted for 304,212 and 303,000 samples respectively with no missing, late or overflow samples. Both shutdown waits measured 0 ms. Twelve regularly spaced colored bands were present in both captures. The tightened spacing check was replayed against the saved row coordinates and rejected a displaced row in each negative control. This checks trace presence, not shape accuracy. Evidence directories use the prefix evidence/perf/surface-stress-20261223-. Both APK builds and the 78 core tests passed. The unsmoothed hairline changes the appearance, and the antialiased stress performance remains unresolved. No default change.


## User-facing lab checks on Mason MGQ300, Android 14

- Benchmark APK, 15 s Hairline, 12 simulated ECG channels at 1,000 Hz. Report showed 180,012 of 180,012 valid, zero missing, late or overflow, 151 of 151 updates posted and 29.9 ms p95 publication-to-post. Single run, no device rating or physical display timing implied.
- Stop during a three-channel test showed incomplete status. New test allowed a fresh run.
- Filters at 360 Hz showed 72 missing slots with Gap on and zero with it off. Switching to 60 Hz updated the notch option. In portrait, screenshot probes at 48, 49, 50, 51 and 52 percent of screen width found no trace in the shaded gap on either plot. Control probes at 41 and 59 percent detected trace pixels.
- The core suite passed 83 tests. Synthetic response and continuity checks do not validate patient signals, clinical accuracy or suitability for monitoring.


## Peak comparison on Mason MGQ300, Android 14

Wireless ADB, benchmark build, 360 Hz fixture. Default HP 0.5 and LP 40 with 50 Hz interference and a gap between peaks showed +5.56 ms on all four peaks and -0.149, -0.185, +0.011 and -0.286 mV respectively. Moving the gap onto peak 2 suppressed only its comparison. No gap with all stages off gave zero timing and value changes on all four peaks. Verified through the app UI. Core suite passed 87 tests. These are observations for this fixture only.


## Filter table on Mason MGQ300

Benchmark build over wireless ADB. Verified eight rows with 1,009 valid slots (50 Hz, 72 missing). Selected Notch, changed to 60 Hz and No gap, and verified 1,081 valid slots. Total RMS read 0.1063 mV for notch vs 0.1142 mV for bypass. Hiding the table preserved the selection and showed zero sampled shift on all four synthetic peaks. Core tests passed 91 of 91. See the separate [desktop reference experiment](reference-comparison.md).


## SweepWave milestone verification, 2026-12-30

- e800736 verified MIT-BIH records 100, 101 and 103 with 17 checks each. A modified file and an unregistered record were rejected.
- dbbb56e added optional speed and gain controls. On the Mason MGQ300, three seconds at 25 mm/s occupied 612 pixels as predicted by reported DPI. Physical dimensions still need ruler verification. The synthetic fixture did not trigger the voltage clipping warning.
- ed301fd passed 131 core tests with no failures or skips. Debug and benchmark builds succeeded. The Android 14 Mason benchmark run preserved all 24 ECG comparison values and switched ECG to respiration to pleth and back with no observed crash. The respiration profile disabled the notch as expected.
- Peak gaps for pleth and respiration, unavailable table rows and signal switching with calibration enabled were exercised on the preceding trial build only. The final UI change corrected caption punctuation.
- Device log incident. The coordinator cleared the shared crash buffer before the final check, losing older entries across apps from that buffer. The check cannot establish earlier crash history.

These are engineering checks. Clinical accuracy remains unverified.

## SweepWave final verification and amplitude challenge, 2026-12-30

Mason MGQ300 24AC00052B6A, Android 14, 20 percent battery on USB, benchmark package only. Two builds were checked: ed301fd, then 3ed7309, which adds the opt-in Amplitude x2 chip. The results in the first two groups were the same on both builds unless stated.

Gap on peak, 50 Hz noise where it applies, default high-pass and low-pass:

| Signal | Missing | Peak 1 | Peak 2 | Peak 3 | Peak 4 |
| --- | --- | --- | --- | --- | --- |
| Pleth | 25, 1.176 to 1.376 s | +8.00 ms, -0.479 a.u. | unavailable | +8.00 ms, -0.271 a.u. | +8.00 ms, -0.489 a.u. |
| Resp | 40, 4.4 to 5.2 s | +40.00 ms, -0.195 a.u. | unavailable | +40.00 ms, -0.110 a.u. | none |

Resp comparison with gap on peak, 561 valid samples, RMS in a.u.:

| Filters | Total | Change | Noise |
| --- | ---: | ---: | ---: |
| Bypass | 0.1132 | 0.0000 | 0.1132 |
| HP | 0.2290 | 0.2291 | 0.0453 |
| LP | 0.1365 | 0.0849 | 0.1042 |
| HP + LP | 0.1805 | 0.1854 | 0.0160 |
| Notch, HP + N, N + LP, HP + N + LP | invalid | invalid | invalid |

- Signal switching with calibration on: ECG, Resp, Pleth and back to ECG ran without a crash and restored the calibrated ECG screen text. Calibration is unavailable for Resp and Pleth.
- Stress, 12 ECG channels at 1,000 Hz, 15 s, Hairline, one run per build: 180,012 of 180,012 valid, zero missing, late or overflow, 151 of 151 updates posted. P95 publication-to-post was 29.5 ms on ed301fd and 30.3 ms on 3ed7309. This does not measure physical display timing.
- Amplitude x2 (3ed7309) at 25 mm/s and 20 mm/mV, 50 Hz noise, Gap, HP 0.5 and LP 40: 16 of 1,009 valid raw samples and 9 of 1,009 filtered samples were outside plus and minus 1.5 mV, and the clipping message appeared for both traces. Table and peak values were twice the unscaled ones within rounding. With the chip off, on Resp or Pleth, or with calibration off, no scaling notice or clipping message appeared.
- Default ECG on 3ed7309 matched all 24 earlier comparison values. The screen text after turning calibration off matched the text before turning it on.
- 3ed7309 passed 138 core tests with no failures or skips, and both APKs built. The installed benchmark APK has SHA-256 87aab5d4d965946ab1e291d566f460a6b7f1297a68823ef98896369f733e869e.
- The crash buffer had no entries from the start of either run. No log buffer was cleared and no system setting was changed. The app was stopped after each run.

Limits. The visible band stays plus and minus 1.5 mV at every gain because plot height follows gain, so the clipping comes from doubling the synthetic input, not from the gain setting. Clipping was viewed on screen at one speed and gain only. Physical size is not measured with a ruler, Pleth and Resp have no external dataset comparison, and stress figures are single runs. These are engineering checks on synthetic signals, not clinical validation.
