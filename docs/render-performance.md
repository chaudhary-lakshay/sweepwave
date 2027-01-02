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

# Results, 2 January 2027

App 5a9ca70 (sha256 af909ce2…0697), 42 runs of 15 s, A B B A A B per scenario, battery 100 %, 29.8 to 30.1 °C, thermal status 0 before every run. Milliseconds unless named; "upd/s" is the whole run / from 6 s on. Medians of three, maximum over the three, single values where three are listed.

| | Updates of 151 | Upd/s | Delay p95 | Drawing p50/p95/max | Between updates p50/p95/max | RenderThread CPU per update | PSS after, MB |
|---|---|---|---|---|---|---|---|
| S1 A | 151, 151, 151 | 10.0 / 10.0 | 23.7, 21.5, 20.9 | 2.8 / 4.3 / 28.4 | 104.1 / 129 / 147.3 | 30.1, 39.3, 35.8 | 94.1, 96.1, 99.3 |
| S1 B | 151, 151, 151 | 10.0 / 10.0 | 23.2, 20.4, 20.4 | 3.1 / 4.6 / 14.6 | 104.4 / 112 / 136.7 | 35.8, 38.1, 37.2 | 93.7, 96.5, 95.7 |
| S2 A | 63, 63, 63 | 3.9 / 2.7 | 461.5, 467.4, 463.1 | 236.8 / 358.4 / 423 | 272.9 / 384.1 / 448.2 | 222.0, 224.8, 225.9 | 174.8, 177.6, 179.1 |
| S2 B | 151, 151, 151 | 10.0 / 10.0 | 32.2, 33.1, 32.7 | 5.3 / 8.2 / 14.4 | 104.8 / 135.2 / 141.8 | 35.2, 34.2, 34.3 | 131.6, 132.1, 151.2 |
| S3 A | 61, 62, 61 | 3.8 / 2.5 | 488.9, 480.1, 488.0 | 230.7 / 377.5 / 384.8 | 258.8 / 403.2 / 410.1 | 229.2, 225.8, 228.6 | 159.3, 162.3, 163.4 |
| S3 B | 151, 151, 151 | 10.0 / 10.0 | 33.2, 32.6, 32.9 | 5.4 / 8.4 / 30 | 104.9 / 135.5 / 141.8 | 34.9, 35.2, 36.2 | 147.1, 154.4, 148.6 |
| S4 A | 108, 107, 109 | 7.0 / 5.8 | 242.1, 233.2, 241.8 | 132.5 / 156.4 / 166.1 | 157.8 / 181.6 / 191.3 | 117.5, 116.2, 116.0 | 129.0, 129.8, 134.7 |
| S4 B | 151, 151, 151 | 10.0 / 10.0 | 28.2, 28.6, 27.8 | 4 / 8.1 / 14.8 | 105.4 / 111 / 158.5 | 26.2, 26.0, 24.3 | 117.0, 117.1, 118.6 |
| S5 A | 118, 118, 118 | 7.7 / 6.7 | 234.2, 237.8, 230.2 | 93.2 / 149.5 / 160.4 | 124.2 / 174.9 / 185.6 | 103.6, 104.4, 103.2 | 134.9, 135.1, 135.2 |
| S5 B | 151, 151, 151 | 10.0 / 10.0 | 30.1, 29.8, 29.4 | 4.7 / 9.3 / 24.1 | 106 / 110.6 / 141.2 | 22.9, 24.0, 23.8 | 125.4, 125.5, 125.4 |
| S6 A | 114, 114, 115 | 7.4 / 6.2 | 233.5, 236.7, 238.9 | 102.5 / 151.8 / 163.6 | 132.1 / 177.1 / 189 | 107.7, 107.2, 106.7 | 125.2, 126.4, 128.6 |
| S6 B | 151, 151, 151 | 10.0 / 10.0 | 33.4, 29.5, 30.8 | 4.8 / 9.7 / 29.1 | 105.5 / 114.1 / 142.6 | 21.7, 22.0, 24.1 | 114.1, 114.6, 125.5 |
| S7 A | 63, 64, 63 | 4.0 / 2.7 | 470.3, 450.9, 450.5 | 220.8 / 356.5 / 370 | 259.7 / 381.8 / 395.3 | 221.1, 221.8, 223.0 | 183.6, 173.9, 189.6 |
| S7 B | 124, 124, 125 | 8.1 / 7.3 | 224.9, 229.8, 221.6 | 84.4 / 139.6 / 148.5 | 118.6 / 164.9 / 173.7 | 100.4, 100.2, 99.9 | 147.8, 135.8, 151.9 |

| Id | Result |
|---|---|
| P1 | **pass**: S2 and S3 at 10.0 updates/s, also with a full window (A: 2.7 and 2.5); drawing p95 8.2 and 8.4 ms; RenderThread CPU 34.3 and 35.2 ms, 15 % of A |
| P2 | **pass**: S4, S5, S6 at 10.0 updates/s, every update posted |
| P3 | **pass**: S1 151 of 151 in all runs; delay p95 20.4 against 21.5 ms; RenderThread CPU 37.2 against 35.8 ms (+4 %, inside the spread of A, 30 to 39). **There is no gain with 3 channels** |
| P4 | **pass**: 42 of 42 runs; 8,028, 68,037 and 180,012 samples accounted for; S5 and S6 57,014 valid and the rest exactly the planned faults; late 0, overflow 0 |
| P5 | **pass**: PSS after the run is lower in B or equal within 0.4 MB. PSS moves by up to 20 MB between equal runs |
| P6 | **misses 10 updates/s**: S7 posts 124 or 125 of 151, 8.1 per second, 7.3 with a full window (A: 4.0 and 2.7), drawing p95 139.6 ms. 50 Hz interference leaves few pieces to merge |

With a full window the reduction turns 5,700 line pieces per 1,000 Hz ECG channel into about 330. It costs about 2.5 ms per update for 12 channels on the worker thread. The owner thread (making, storing and planning the samples) is unchanged and now uses about as much CPU as the RenderThread: 4.4 against 4.0 s in an 11 s profile run.

Presentation times of the surface layer, one profile run each, p50/p95 in ms (the only numbers here that go beyond "posted"; still not a measurement of the panel): S2 317/391 before, 100/167 after; S3 333/400 before, 83/167 after; S1 100/133 before and after.

## Equivalence

- E1 to E7 pass (LineReducerTest, 10 tests), the real-planner test with the plain signal and with drift and 50 Hz interference. The single missing slot of E5, the sparse signal of E7 and the interference were missing in the first version of the tests; they were added after the device block and passed without a change to the reducer. Broken copies of the reducer (tolerance doubled, y not compared at a joint, no 32 px blocks, last piece of a chain lost) each fail at least one test. The block test did not catch its broken copy at first; its signal was changed from noise to a smooth curve.
- Software raster, 3 pictures of 1134 x 75 (sweep at 5.8 and 8.5 s, scroll at 8.5 s; dropped, invalid and clipped parts): no ink in an empty column and none missing in 3,389 columns.
- **The frozen column limit fails:** 3 columns on steep flanks differ by 2 rows instead of at most 1. 878 columns (26 %) differ by 1 row, 3 have strong ink in only one picture.
- The same pictures with drift and 50 Hz interference: no ink in an empty column, **4 columns differ by 2 rows (fails too)**, 776 by 1 row, 0 with strong ink in only one picture.
- The second measure, fixed after the first failure, passes: of 20,550 strong pixels (40,301 with interference) none is without a strong pixel of the other picture within 1 px.
- On the screen the reduced line looks a little brighter and thinner than today's, which is dull where many short pieces meet.

## Found on the way: the full drawing leaves out parts of a trace

Screenshots of A show a hole of about 95 px (0.5 s) in one channel, with no fault planned and every sample accounted for. In sweep it moves from one screenshot to the next; in scroll it stayed at the same place of the screen in all four. Counted with a script, as columns where one channel has no trace and at least 8 others do:

| Screenshots with a hole | A | B |
|---|---|---|
| S2, 12 x 1,000 Hz, sweep | 5 of 5 (2 runs) | 0 of 5 (2 runs) |
| S3, scroll | 4 of 4 (1 run) | 0 of 4 (1 run) |
| S4, mixed rates | 1 of 4 (1 run, 81 px) | 0 of 4 (1 run) |
| S7, interference, sweep | 2 of 6 (1 run) | 0 of 22 (4 runs) |
| S7 in scroll | not taken | 0 of 6 (1 run) |
| S2, Hairline | 0 of 4 (1 run) | |

In S4 B the script also marks one column of the 125 Hz channel, always the one left of the head line: its last sample is 4 ms before the watermark. This is right and not a hole.

Hairline uses the same planner, the same copy and the same draw call with every line piece and shows no hole. This points to Android's drawing of wide smoothed strokes on this tablet, not to the samples or the planner. The exact cause is not known, and a screenshot is not a photo of the panel. It looks like missing data but has no band. This was there before this work and was not noticed. The stress screen says so under "Smooth, every sample". B is safer only because it draws few pieces; a limit at which the loss starts was not measured.

## Final app

The drawing code is that of 5a9ca70; added are that sentence on the stress screen and the interference part of the raster probe. Installed on the tablet: sha256 41891bcc…88f0, no ECG files. One run each: S1 151 of 151, drawing p95 5.0 ms, RenderThread 35.1 ms; S2 151 of 151, p95 9.9 ms, RenderThread 34.0 ms. All samples accounted for. JVM tests 488, 0 failures, 7 skipped. The Python tests were not run; nothing there changed.

## Deviations

- The first S4 A run overlapped with a second script that touched the screen by mistake. It was discarded (108 of 151) and repeated at the end (109 of 151).
- Before the block, one A run per scenario was made with the harness alone (7cd02c0): S1 151, S2 62, S3 61, S4 107, S5 118, S6 113, S7 63 updates.
- USB dropped out once during the screenshots; the remaining ones were taken after it came back.

## Limits and what is open

- One tablet, short synthetic runs, no long run, no rotation or landscape test. An update posted is not a measurement of the panel.
- Dense interference or noise still misses 10 updates/s.
- In scroll the blocks are fixed to the screen, so the shape of old data may move by up to 0.25 px between updates.
- The Lab and the Filters screen keep the old drawing. With their 3 channels no hole was seen in the stress screen, but it was not searched for in the Lab.
- Not done: clipping mark and settling band in Filters (deferred), RasterProbe with the cursor planner.
