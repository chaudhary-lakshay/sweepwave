# Contributing

Thanks for taking a look. sweepwave is intentionally small — a streaming sweep
primitive, not a charting kit — so contributions that keep it lean are the most
welcome.

## Dev setup

- Android Studio (AGP 8.0+, JDK 17) or plain CLI.
- Build: `./gradlew :sweepwave:assembleDebug`
- Tests: `./gradlew :sweepwave:testDebugUnitTest` — 37 unit tests, all pure JVM.
- Demo app: `./gradlew :demo:installDebug` — replays real captured sensor data,
  no hardware needed.

## Ground rules

- **Zero runtime dependencies** in `:sweepwave` (coroutines is the only exception).
  PRs adding dependencies to the library module will be declined.
- **Never block the main thread.** Rendering and ingest stay off it; if your change
  touches `SweepView.renderTrace` or the `SweepStream` tick path, say how you
  verified no new allocation/locking in the hot loop.
- Pure logic (mapping, eviction, scheduling, filtering) gets a JVM unit test —
  the existing tests show the pattern (no Android types needed).
- Match the surrounding comment style: comments explain *why*, not *what*.

## Workflow

1. Pick an issue (ones labeled `good first issue` are scoped to be approachable)
   or open one describing the change first.
2. Fork, branch from `main`, keep the diff focused.
3. `./gradlew :sweepwave:testDebugUnitTest` must pass; add tests for new logic.
4. Open a PR with a short description of what and why. Screenshots/screen
   recordings of the demo app are gold for anything visual.

## Reporting bugs

Include: device/emulator + API level, sampling rate and packet cadence of your
data source, and if possible a short capture (`ts;v1,v2,...` lines like the
demo's `.cap` assets) that reproduces it.
