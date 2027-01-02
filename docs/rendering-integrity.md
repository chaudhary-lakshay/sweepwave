# Rendering integrity: false gaps, clipping marks, noisy dense traces

Status: **protocol frozen before any candidate was built** (baseline 45e4d11). Results are added at the end; no limit below is changed afterwards without a dated note.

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

Taking the failing scene apart (3 repetitions each, always the same lines): colours, clipping, the erase rectangle, smoothing and calls of at most 512 lines make no difference. Without the per-row move of the canvas, or with flat lines, no line is lost.

- **Established:** the loss is in Android's hardware drawing of very many wide line pieces on this tablet. It is the same pieces every time, and the first missing one is near the 15,872nd line drawn in the scenes with all rows.
- **Not established:** why. Holes of about 512 pieces fit the group size of 512 quads in the public source of Skia, but the loss is the same without smoothing, where that source uses larger groups. Skia, the GPU driver or something between them is not separated. The exact number of lines at which it starts is not known: between 25,850 and 34,200 in these scenes.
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
