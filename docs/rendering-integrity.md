# Rendering integrity: false gaps, clipping marks, noisy dense traces

Status: **protocol frozen before any candidate was measured** (baseline 45e4d11). [Results](#results-2027-01-02) are at the end; no limit was changed afterwards.

Synthetic signals on one tablet (Mason, Android 14, 1200 x 1920, 266 dpi). Nothing here supports diagnosis or monitoring.

# Where the false gaps come from

The dense stress screen sometimes showed about 95 empty columns in one trace although no sample was missing ([earlier finding](render-performance.md)). A benchmark-only probe (HardwareProbe, `--ez hw_probe true`) draws the same planned frame twice, with Android's software canvas and with its hardware canvas into an off-screen image. No screen and no screenshot is involved.

| Stage | Evidence | Result |
|---|---|---|
| Planner | line pieces inside every hole are bit-identically connected | 0 breaks in 120 holes: **not the planner** |
| Software drawing of the same frame | columns with strong ink | complete: **not our drawing calls** |
| Hardware drawing of the same frame | columns without any ink | 1 hole of 94 to 96 columns (507 to 518 pieces) in every frame of the dense scenes: **here** |
| Screenshot | not used in the probe; Lab view with 12 x 1,000 Hz on the screen: hardware 3 of 3 with a hole, same view with a software layer 0 of 3 | **not the capture** |

20 frames per case, rows 75 px high and 1,134 wide unless named:

| Scene | Lines per frame | Frames with a hole |
|---|---|---|
| 1, 2, 3, 4 channels x 1,000 Hz, every sample | 5,700 to 22,800 | 0 |
| 12 mixed rates, every sample | 25,850 | 0 |
| 6, 8, 10, 12 channels x 1,000 Hz, every sample, sweep | 34,200 to 68,400 | 20 of 20 each, in the third channel |
| 12 x 1,000 Hz, every sample, scroll; with drift and 50 Hz | 72,000; 68,400 | 20 of 20 each |
| 12 x 1,000 Hz, reduced lines (sweep, scroll, interference) and Hairline | | 0 |
| Lab: 360, 125 and 50 Hz, every sample, sweep and scroll, plain and with interference, 60 frames each | 3,050 to 3,210 | 0 |
| Filters picture: ECG, Pleth, Resp, with and without interference | one path | 0 |

Taking the failing scene apart (corrected on 2027-01-02, each case alone in 3 fresh processes, always the same lines): colours, clipping, the erase rectangle and calls of at most 512 lines make no difference. Without smoothing the hole of about 500 pieces does not appear; only scattered short pieces are missing there, which was not examined further. Without the per-row move of the canvas, or with flat lines, no line is lost. When all cases ran in one process, smoothed cases after the unsmoothed one lost nothing, so the loss also depends on what was drawn before.

- **Established:** the loss is in Android's hardware drawing of very many wide line pieces on this tablet. It is the same pieces every time, and the first missing one is near the 15,872nd line drawn in the scenes with all rows.
- **Not established:** why. Holes of about 512 pieces that appear only with smoothing fit the group size of 512 smoothed quads in the public source of Skia. That is a hint, not proof. Skia, the GPU driver or something between them is not separated. The exact number of lines at which it starts is not known: between 25,850 and 34,200 in these scenes.
- **Lab and Filters at their real load are not affected.** 18 of 18 Lab screenshots (sweep and scroll; normal, all states, saturated, interference) have no empty column except the erase band and 1 to 4 columns next to a state band, where the line ends at the last valid sample and the band starts at the next slot. That is right.
- **A different misleading picture does exist there:** a trace that leaves the axis range is cut at the edge without any mark. The pleth peaks with drift and high-pass do this in the Lab.

Screenshots and logs: `evidence/rendering-integrity` (not in the repository).

# Rules for every change

| Id | Rule | Check |
|---|---|---|
| R1 | No false gap: no empty column where the every-sample software drawing has ink | HardwareProbe; column check of screenshots |
| R2 | Nothing drawn across MISSING, INVALID or SATURATED slots | planner tests, RasterProbe presence check |
| R3 | Extrema, scale, seam, erase band and time positions as today | existing geometry tests unchanged |
| R4 | Raw samples, filtered samples, qualities, timestamps, accounting and ECG analysis untouched; no downsampling of stored data | existing tests unchanged; accounting in each run |
| R5 | **The strict pixel limit of the previous milestone, unchanged:** first and last strong pixel of each column within 1 row of the every-sample software drawing, 0 exceptions, and no ink in a column that had none. The reduced line **failed** it before (4 of 3,389 columns, by 2 rows) and that failure stands | RasterProbe, traces without marks |

# Candidates

**A. Reduced line in the Lab.** Adopted only if, in the real plot size (1,134 x 292 and x 279), R1 and R5 hold with 0 exceptions for all three channels in sweep and scroll, with the scenarios Normal, All states and Drift + 50 Hz, **and** the RenderThread CPU of the Lab falls by at least 20 %. One evaluation, no tuning. Otherwise the Lab keeps every sample. Filters is a static picture without holes and gets no candidate.

**B. Clipping mark.** A white bar on the upper or lower axis edge over the time of drawn samples beyond the axis limit. It is a property of the view, not a sample state.

| Id | Test | Pass |
|---|---|---|
| B1 | VALID above the upper limit, below the lower limit | mark on that edge, no band, counts unchanged |
| B2 | SATURATED, INVALID, MISSING, inside or outside the range | band, no mark |
| B3 | value exactly on a limit | no mark |
| B4 | one-sample spike; run over the seam; run into the erased part; sweep and scroll; all three planners | marks at the same x as the samples, cut at the seam, none in the erased part |
| B5 | settling values that are drawn and beyond the limit | band and mark |
| B6 | lines and bands of the frame | bit-identical to before |

**C. Settling band in Filters.** A blue band over the first settling samples after the start and after the gap. Filter values, qualities, peak table and trace stay as they are. With the ECG high-pass it covers 2.1 s of each part, nearly the whole 3 s picture; that is the truth about this example, not a fault.

**D. Noisy dense drawing (S7, 12 x 1,000 Hz with drift and 50 Hz).** Measured profile: about 1,900 pieces per channel remain after the reduction, RenderThread about 100 ms per update, 8.1 updates/s. Minimum and maximum per column would need more pieces than that. One candidate gets one probe run: every sample drawn as two hairlines one pixel apart. It goes on only if R1 and R5 hold with 0 exceptions and its RenderThread time is at most half of today's. Otherwise S7 stays a stated limit, with Hairline as the fast choice.

# Comparison with 45e4d11

Stress screen, 15 s, the 45e4d11 APK (sha256 41891bcc…88f0) and the new APK in turn (old, new, new, old, old, new), style Smooth: S1 3 channels, S2 12 x 1,000 Hz sweep, S3 the same in scroll, S4 12 mixed, S5 and S6 12 mixed with all states and filter in sweep and scroll, S7 noisy.

| Id | Limit (new, median of 3) |
|---|---|
| Q1 | S1 to S6: every update posted, at least 9.5 updates/s also from 6 s on |
| Q2 | delay p95 at most 5 ms, drawing p95 at most 3 ms and RenderThread CPU at most 10 % above the old APK |
| Q3 | all samples accounted for, or equal to the planned faults; no late, no overflow |
| Q4 | PSS after the run at most 10 MB above the old APK (equal runs differ by up to 20 MB) |
| Q5 | S7: reported, no limit |

# Soak

One run of 15 minutes, 12 x 1,000 Hz, Smooth, sweep, filter on, no faults, one session in one process, started and watched by the workflow. Every 60 s: battery level, temperature, USB power, thermal status, PSS, lag, process alive. 

Stop at once when: battery at 40 °C or thermal status 2 or more; USB power or the adb connection is lost; the process changes or ends; lag over 1 s in two samples in a row; PSS more than 100 MB above the sample at 2 minutes.

Pass: not stopped; at least 99 % of the updates posted; all 10,800,012 samples accounted for; PSS at the end at most 20 MB above the sample at 2 minutes. 15 minutes say nothing about hours.

# Rotation

Only with the app's own requested orientation behind a benchmark option. The tablet's rotation setting is not touched. Otherwise deferred.

# Results (2027-01-02)

| Candidate | Result |
|---|---|
| A, reduced line in the Lab | **not adopted**: fails R5 |
| B, clipping mark | adopted |
| C, settling band in Filters | adopted |
| D, two hairlines for noisy dense traces | **not adopted**: fails R5. S7 stays a stated limit |

**Real sizes.** The Lab and Filters cases of the hardware probe were repeated at the plot sizes of the tablet (Lab 1,134 x 292, 279, and 283, 270 after the new legend line; Filters 1,147 x 219): 960 Lab frames and 120 Filters drawings, 0 holes.

**A.** In software drawing at 1,134 x 292 and 279, 705,672 columns: 108 differ by more than one row (at most 2; ECG 92, Pleth 16, Resp 0) and 6 have ink on one side only. The limit is 0. The Lab keeps drawing every sample. Its possible saving in RenderThread time was not measured, because the rule was already failed.

**B.** Seven tests for B1 to B5 in the Lab and stress drawing, B6 by the unchanged geometry tests. The Filters screen has its own small drawing code for the mark, without a unit test; it was seen on the tablet only in the calibrated view with Amplitude x2, not in the normal view. Changing "beyond the limit" to "on or beyond", and swapping the edges, each make tests fail. On the tablet: Lab, Drift + 50 Hz with high-pass: white bars on exactly the cut pleth peaks; Saturated: purple band, no white bar. The mark is at least 6 px wide, so a single sample is visible; the mark is then wider than the time it stands for. If the buffer for bands and marks is full, marks are dropped, bands are not.

**C.** Band in the normal and the calibrated view, for ECG and Resp seen on the tablet. With the default ECG and Resp filters it covers the whole filtered picture, as announced.

**D.** Five moments of the noisy scene, one frame each, 64,452 columns, compared with the every-sample software drawing. Time: 100 renders of one frame.

| Drawing | Hardware: columns over 1 row (max), columns without ink | Same in software | RenderThread ms per frame |
|---|---|---|---|
| Every sample, smooth | 1,399 (5), 478 | 0, 0 | 264 |
| Reduced (Smooth, today) | 1,493 (3), 0 | 37 (2), 0 | 89 |
| Hairline | 27,433 (13), 0 | 26,608 (11), 111 | 6 |
| D without smoothing | 13,398 (12), 0 | 11,607 (11), 119 | 10 |
| D with smoothing | 3,512 (7), 0 | 5,224 (7), 0 | 475 |

The hardware column mixes two things: the line style and the different edge smoothing of hardware and software. Even the reduced line, close in software, has 1,493 columns there, mostly edge smoothing. D without smoothing is fast and closer than Hairline, but still up to 12 rows off; with smoothing it costs five times today's drawing. Hairline is a choice for speed, not for shape.

**Comparison with 45e4d11.** Three runs each, in the frozen order. All samples accounted for, no late, no overflow in all 48 runs. Battery 30 to 31 °C, thermal status 0. Columns with three numbers show each run; "p50 / p95 / max" are medians of p50 and p95 and the largest maximum, in ms.

| Scene | APK | Updates of 151 | Updates/s; from 6 s on | Delay p95 ms | Drawing p50 / p95 / max | Between updates p50 / p95 / max | RenderThread ms | PSS after, MB |
|---|---|---|---|---|---|---|---|---|
| S1 | old | 151, 151, 151 | 10.0; 10.0 | 21.9, 23.5, 22.7 | 3.4 / 8.7 / 21.5 | 104.2 / 123.3 / 140.1 | 25.6, 30.9, 30.0 | 96, 97, 97 |
| S1 | new | 151, 151, 151 | 10.0; 10.0 | 23.1, 22.8, 22.8 | 2.9 / 8.6 / 13.9 | 103.7 / 111.7 / 130.7 | 27.5, 26.8, 28.2 | 88, 94, 89 |
| S2 | old | 151, 151, 151 | 10.0; 10.0 | 32.3, 34.9, 32.9 | 5.2 / 8.6 / 15.9 | 104.5 / 135.3 / 141.7 | 34.1, 34.0, 33.1 | 130, 130, 130 |
| S2 | new | 151, 151, 151 | 10.0; 10.0 | 31.9, 31.6, 31.3 | 5.3 / 8.4 / 15.2 | 104.9 / 135.1 / 141.5 | 34.0, 34.0, 34.2 | 131, 131, 129 |
| S3 | old | 151, 151, 151 | 10.0; 10.0 | 33.3, 32.7, 33.7 | 5.4 / 9.3 / 32.1 | 104.1 / 135.5 / 146.7 | 34.0, 34.3, 34.9 | 129, 130, 130 |
| S3 | new | 151, 151, 151 | 10.0; 10.0 | 32.4, 31.5, 33.1 | 5.2 / 8.5 / 31.1 | 105.1 / 135.3 / 149.4 | 34.4, 33.1, 34.0 | 109, 109, 130 |
| S4 | old | 151, 151, 151 | 10.0; 10.0 | 27.9, 28.2, 28.6 | 4 / 6.7 / 15.6 | 105.2 / 108.6 / 140.6 | 22.8, 22.3, 23.5 | 104, 103, 105 |
| S4 | new | 151, 151, 151 | 10.0; 10.0 | 27.9, 26.9, 30 | 4.1 / 7.6 / 28.8 | 105.4 / 109.3 / 155.8 | 23.6, 22.9, 23.2 | 106, 114, 104 |
| S5 | old | 151, 151, 151 | 10.0; 10.0 | 31.1, 30.6, 29.1 | 4.9 / 9.6 / 17.6 | 106.1 / 110.6 / 140 | 21.5, 20.7, 21.4 | 110, 109, 116 |
| S5 | new | 151, 151, 151 | 10.0; 10.0 | 27.7, 29.5, 28.7 | 4.9 / 9.1 / 20.4 | 105.8 / 109.1 / 135.8 | 19.7, 19.5, 20.0 | 112, 112, 110 |
| S6 | old | 151, 151, 151 | 10.0; 10.0 | 30, 29.3, 30 | 4.7 / 9.5 / 25.4 | 105.9 / 110.7 / 139 | 23.0, 21.5, 22.6 | 109, 116, 109 |
| S6 | new | 151, 151, 151 | 10.0; 10.0 | 31, 30.1, 27.4 | 4.8 / 9.8 / 24.3 | 106 / 111.5 / 158.9 | 22.3, 21.5, 20.2 | 112, 112, 109 |
| S7 | old | 123, 122, 124 | 8.0; 7.2 | 231.7, 226.3, 229.8 | 87 / 142.3 / 156.5 | 119.7 / 169.1 / 182 | 99.5, 100.9, 100.7 | 139, 140, 144 |
| S7 | new | 122, 123, 124 | 8.0; 7.1 | 233, 240.7, 227.6 | 84 / 141.9 / 174.1 | 119.3 / 167.3 / 199.3 | 101.6, 100.7, 99.4 | 160, 160, 150 |
| S7 scroll | old | 117, 117, 116 | 7.6; 6.4 | 246.0, 257.9, 251.6 | 96.1 / 150.9 / 166.5 | 127.8 / 176.3 / 191.8 | 104.4, 103.7, 104.2 | 115, 118, 135 |
| S7 scroll | new | 116, 116, 117 | 7.6; 6.3 | 248.2, 249.1, 249.0 | 95.7 / 148.9 / 179.1 | 125.8 / 175.7 / 204.4 | 104.5, 105.0, 104.3 | 116, 134, 134 |

Q1 to Q4 pass. Q5: S7 is unchanged at 8 updates/s (7.1 with a full window). Its PSS was 150 to 160 MB against 139 to 144 MB before; there is no limit for S7 and equal runs scatter by up to 20 MB, but all three new runs are higher, so a small real increase is possible. S7 in scroll was added after the protocol, in the same order and without a limit: 7.6 updates/s (6.3 to 6.4 with a full window) in both versions, PSS alike.

**Soak: pass.** 15 minutes, 12 x 1,000 Hz, Smooth, sweep, display filter on (high-pass, 50 Hz notch and low-pass of the ECG profile), started and watched by the workflow, not stopped.

| Measure | Value |
|---|---|
| Updates posted | 9,001 of 9,001 |
| Samples accounted for | 10,800,012 of 10,800,012 |
| Delay p95; drawing p50 / p95 / max | 31.7 ms; 6.0 / 8.2 / 43.2 ms |
| Between updates p50 / p95 / max | 106.6 / 134.5 / 201.5 ms |
| Largest lag | 122 ms |
| PSS at 2 min; 3 to 14 min; the app's own report at the end | 121; 118 to 123; 138 MB |
| Battery; thermal status | 30.4 to 30.9 °C, 100 %, on USB power; 0 |

The running screen does not show the lag. It was therefore derived from the number of updates (never more than 6 updates, 0.6 s, behind), for the first 8 minutes only afterwards; the final report gives the largest lag of the whole run. Screenshots at 9, 11 and 13 minutes have no hole. On USB power at full charge this says nothing about battery use.

**Rotation.** The app asked for landscape and portrait itself (benchmark option `--es orientation`); the tablet's rotation setting was 0 before and after. The Lab starts and draws correctly in both. In landscape the plots are only about 55 px high, hard to read. Each orientation was a fresh start: turning during a run was not tested.

**Tests.** JVM 495, 0 failed, 7 skipped (before: 488, 0, 7; the skipped ones need local data). RasterProbe as in the previous milestone: 3 columns over the strict limit without and 4 with interference, still a failure of that limit for the reduced line on the stress screen.

# Evidence files

In `evidence/rendering-integrity`, not in the repository.

| Claim | Files |
|---|---|
| Hole on the screen, hardware and software layer | base-12x1000-full0 to 2.png, base-12x1000-software_view0 to 2.png |
| Lab without holes, before and after | base-lab-*.png, new-lab-*.png |
| White edge marks; saturated without them | ci-lab-clip.png, ci-lab-sat.png |
| Filters band and marks | ci-filt-ecg.png, ci-filt-resp.png, ci-filt-cal.png, ci-filt-final.png |
| Soak | soak-9, 11, 13 and soak-end.png, soak.json |
| Rotation | rot-land.png, rot-port.png |
| Stages, causes, sizes, A, D | hw-all.txt, hw-ablate-fresh.txt, hw-lab.txt, hw-rasterlab.txt, hw-s7.txt, raster-final.txt |
| Comparison | runs.json |

# Limits

- The cause inside Android, Skia or the GPU driver is not known. "Smooth, every sample" on the stress screen still loses pieces with 6 or more channels at 1,000 Hz; the app says so. Anyone using the SDK with more than about 25,000 lines per frame should use the reduced style.
- The reduced line on the stress screen still misses the strict limit by one row in a few columns.
- One tablet, one Android version, synthetic signals, 15 s runs and one soak. Nothing was measured on the panel itself.
- White marks show that the trace is cut, not by how much.

# Deviations

- The code for candidates A and B was written before this protocol was committed; nothing had been measured with it.
- The first results for Filters were drawn with a wrong paint (filled instead of stroked) and the first Lab raster result compared the ECG three times. Both were fixed and repeated; only the repeated numbers are used.
- The first probe run of D ended after the first drawing, because the replay clock cannot go back. It was rerun with one replay per drawing and fewer moments (5). The rule was not changed.
- "Without smoothing" was first drawn with smoothing, because a new Paint has it switched on by default on this Android version. The cause test and D were repeated with the flag set. This changed the text about the cause and the cost of D, not the decision about D.
- The comparison and the soak used the APK with sha256 38d8d176…1f80. Afterwards the probe file changed, and the normal Filters plot now clips at its edge (one word). The final APK is c6e2f57e…6d5b. Its Filters picture differs from the earlier one in 961 pixels; the status bar clock also changed.

# Who did what

Qwen 4 35B (Andorra) wrote the clip marks, the bands, the texts, the probes and most tests. Opus wrote this protocol, the briefs and this report, reviewed and ran everything, and edited directly: in HardwareProbe the line layout, the start of the timing, one replay per drawing and the real plot sizes; in RasterProbe one painter per channel; one quoted text in MainActivity; three formulas in ClipSpanTest.
