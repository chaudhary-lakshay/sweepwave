# Drawing many dense traces on Android: profile, protocol and results

Status: **protocol frozen before the optimization** (baseline 6bad6d1). Results are added at the end; no limit below is changed afterwards without a dated note.

Synthetic replay on one tablet (Mason, Android 14, 1200 x 1920 at 60 Hz, 266 dpi). Nothing here supports diagnosis or monitoring. The ECG analysis is not touched.

# Profile of the baseline

Existing profile build options, app 488ca2a, 12 channels at 1,000 Hz, 6 s window, one run each. p50/p95 in ms.

| Style, mode | Updates/s | Lock | Record the drawing | Unlock and post | RenderThread CPU per update |
|---|---|---|---|---|---|
| Smooth (1.8 px, smoothed), sweep | 3.9 | 0.1/0.1 | 3.6/6.3 | 259/355 | 322 |
| Smooth, scroll | 3.5 | 0.1/0.1 | 3.6/6.8 | 310/369 | 328 |
| 1.8 px, not smoothed, sweep | 5.7 | 0.1/0.1 | 3.5/5.2 | 181/205 | |
| 1 px, smoothed, sweep | 5.3 | 0.1/0.1 | 3.5/5.3 | 188/229 | |
| Hairline (0 px), sweep | 10.0 | 0.1/0.1 | 4.2/6.4 | 0.5/7.1 | 11 |
| Hairline, scroll | 10.0 | 0.1/0.1 | 4.1/5.8 | 0.5/6.6 | |
| Tiles, sweep | 9.5 | 0.1/0.1 | 67/96 | 2.5/6.8 | |
| Tiles, scroll | 5.0 | 0.1/0.1 | 38/87 | 3.9/367 | |
| Smooth, 3 channels, sweep | 10 | | | | 29 |

- **Cause:** Android's RenderThread turning about 72,000 short wide strokes per frame into pixels, 5.3 samples per pixel column. One core is busy all the time, about 4.5 µs per segment. A hairline takes another path and is cheap.
- **Not the cause:** the surface lock (0.1 ms), waiting for a frame (the same for Hairline at 10 updates/s), copying and recording (4 ms, with grid, labels and overlays), planning (18 to 33 ms per update on the owner thread; Hairline reaches 10 updates/s with the same work), publication (10 per second in every run).
- **The old number hides work.** "Drawing time" ends when unlockCanvasAndPost returns, which waits for the previous frame only. With 3 channels it says 4 ms while the RenderThread uses 29 ms. A faster drawing could look perfect there and still load the device, so RenderThread CPU is measured too.

# Change to be tested

One reduction step between the copy and drawLines, for the Smooth style of the stress screen only (the Lab and the Filters screen keep their reference drawing):

1. Consecutive segments are merged only when the end of one is bit-identical to the start of the next and time moves forward. A gap, a state boundary, the sweep seam and a clipped exit already break the chain in the planner, so nothing is joined across them.
2. A merged line passes within **0.25 px** vertically of every sample point it replaces. Kept vertices are original vertices; no point is made up. Extrema are therefore kept within 0.25 px on the screen, not exactly.
3. The chain starts again at the first vertex of each 32 px block, so old data keeps its shape while a sweep moves on.
4. Raw samples, filtered samples, timestamps, qualities, planners, bands, points, accounting and analysis are not touched. It works only on the worker's own copy of the screen coordinates.

Not chosen: per-column min/max (up to 4 points per column at 5.3 samples per column saves little, and it loses the order inside a column), tiles (no gain in scroll, more memory), planner changes (not the limit).

# Measurement protocol

Stress screen of one benchmark APK, portrait, 15 s, sweep unless named. A = Smooth with every sample (today's drawing), B = the reduced drawing. Three runs each in the order A B B A A B. Medians of the three are compared; every run is listed.

| Scenario | Content |
|---|---|
| S1 | 3 channels, sweep |
| S2 | 12 x 1,000 Hz, sweep |
| S3 | 12 x 1,000 Hz, scroll |
| S4 | 12 mixed rates, sweep |
| S5 | 12 mixed rates, all states, filter on, sweep |
| S6 | 12 mixed rates, all states, filter on, scroll |
| S7 | 12 x 1,000 Hz with drift and 50 Hz interference, sweep (worst case for the reduction) |

Each report gives: updates posted of those scheduled, updates per second, delay p95, time between updates and drawing time p50/p95/max, the same rate and drawing time from 6 s on (window full), RenderThread CPU per update (it includes the app's own screen elements), lag, PSS before and after, sample accounting.

**Stop rules:** before each scenario battery at least 30 % and below 40 °C and overall thermal status 0; stop the block at status 2 or more, or battery at 42 °C. No run over 60 s, no block over 5 min without a check. Only the benchmark app is started and stopped. No settings, no log clearing.

# Limits

| Id | Limit (B, median of 3) |
|---|---|
| P1 | S2 and S3: at least 9.5 updates/s, also from 6 s on; drawing p95 at most 100 ms; RenderThread CPU per update at most one third of A |
| P2 | S4, S5 and S6: at least 9.5 updates/s, also from 6 s on |
| P3 | S1: 151 of 151 updates in every run; delay p95 not more than 5 ms above A; RenderThread CPU per update not more than 10 % above A |
| P4 | every run: all samples accounted for, or equal to the planned faults; no late, no overflow |
| P5 | PSS after the run not more than 5 MB above A in every scenario |
| P6 | S7: reported, no limit. If it misses 9.5 updates/s this is stated as a limit of the method |

# Equivalence tests (JVM, independent oracle)

| Id | Test | Pass |
|---|---|---|
| E1 | every original vertex against the reduced line at the same x | at most 0.25 px (+ 0.001 rounding), on fixed signals and random ones |
| E2 | first and last vertex of each connected run | bit-identical |
| E3 | every kept vertex is an original one, in order | yes |
| E4 | one-sample spikes up and down, dense and flat surroundings | extreme within 0.25 px |
| E5 | one missing slot, INVALID span, seam, clipping exit and re-entry, in the real planner, sweep and scroll | no reduced line over an x range that has no line in the original; number of connected runs unchanged |
| E6 | two consecutive sweep updates | the vertices of old data beyond the first block after the erase band and before the block of the old head are identical |
| E7 | sparse signal (50 Hz), empty input | no failure; sparse vertices above the tolerance are all kept |

On the device, software raster (RasterProbe): top and bottom ink of each pixel column within 1 px of today's drawing, and no ink in a column that had none. Note of 2 January 2027, after the first probe run and before the next: this limit **failed** at one steep column (x 502, sweep at 5.8 s, lower end of the ink at row 24 instead of 22). The limit stays as written and its violations are counted. A column measure is very sensitive on a flank of about 20 rows per column, where a shift of 0.1 px sideways moves the edge by 2 rows, so a second measure is added, fixed before it was run: every strong pixel (at least half the trace colour) of one picture has a strong pixel of the other within 1 px in any direction; limit 0 exceptions. Ink in a column that had none stays a hard failure.

Pixel equality is **not** claimed: today's drawing puts about five partly covered strokes on one pixel, so its edges are a little heavier than those of a single line. Screenshots of both are compared by eye.
