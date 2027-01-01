# Experimental ECG annotation demo: design and frozen protocol

Status: the design was frozen (362681f) before any code and before any LUDB score was computed; results are at the end. Rules, metrics and limits below are not changed after a score is seen.

Research demo only. Not for diagnosis. It draws what one pinned model (codec_v7_int8, see docs/offline-ecg-ai.md) says about prerecorded public ECG. There is no live input, no alarm, no PVC or PAC or rhythm label: the beat and rhythm heads are never read.

## Where it lives

- The pure Kotlin model and geometry go into `ecg-native`, which default APKs do not contain. The activity and view go into `demo-app/src/ecg`, which is compiled only into the benchmark build and only with `-PecgNativeLibs`.
- `waveform-core` gets one small public factory that builds a detached `TraceSnapshot` from prerecorded values. Nothing in the default app calls it. `WaveformView`, `WaveformScene` and `Viewport` do not change.
- Records are not in the repository. They come from a local folder given with `-PecgDemoAssets`, so the demo needs no file pushed to the device. APKs that hold the model or records are not distributed.
- The motion gate stays opt-in: only this demo and the existing opt-in analysis use it.

## Data

| Strip | Source | Changes made by us, shown on screen |
|---|---|---|
| A | MIT-BIH Arrhythmia Database 1.0.0, record 105, MLII, 0 to 60 s, 360 Hz | samples in [30.0 s, 30.5 s) removed; samples in [45 s, 48 s) held at the value at 45 s |
| B | LUDB 1.0.1, record 10, lead II, 10 s, 500 Hz | none |

Both records were chosen by rule, not by looks. Record 10 is the lowest number in the upstream validation split. Record 105 is the lowest MIT-BIH number that is neither in the upstream beat training list (DS1) nor among the MIT-BIH records used in QTDB, which is in the frame training data. Record 100 was dropped because QTDB contains it as sel100. Record 105 was one of the development records of our own signal gate, so strip A is not a test of that gate.

Both databases are on PhysioNet under the Open Data Commons Attribution License v1.0. The source and licence are shown on screen. Files are checked against the published SHA256SUMS.txt.

Strip B also shows the cardiologist annotation in its own row, labelled "reference (LUDB)", never mixed with the model row.

### How independent LUDB is

Upstream splits LUDB into 159 training and 41 validation records (`data/splits/ludb_v1.json`). The published cache builder puts only the training part into training data. Upstream used the 41 validation records to accept and choose checkpoints, v7 included. We could not check the real training run. So the 41 records are called "upstream validation split", not held out, and the result is likely to be optimistic. No P, QRS or T boundary reference is used for strip A, so its regions are unvalidated model output.

## Region rule

1. Windows are 10 s long and start every 6 s, as in `EcgWindowMonitor`. `EcgWindowPreparer` accepts or rejects each one. Its thresholds do not change.
2. An accepted and successfully analysed window owns only its central [2 s, 8 s). Nothing is drawn outside an owned span.
3. The class of a sample is the argmax of the frame head (other, P, QRS, T). A region is a maximal run of one class P, QRS or T. No smoothing, no minimum length, no merging.
4. Onset is the time of the first sample of the run and offset is the time of the last one: window start + index x 2 ms, in integer nanoseconds on the original record timeline.
5. A run that crosses the edge of the owned span is clipped there. The clipped end is marked "cut" and is not an onset or offset.
6. Regions of two neighbouring windows are never joined, because event stitching failed its acceptance test. A wave across a seam is shown as two cut regions.
7. Neighbouring windows overlap by 4 s, so the first and last 2 s of an owned span can be compared with one neighbour. Each region, after clipping, has one cross-check status:
   - **agreed**: a neighbour that was analysed covers the whole region and has a run of the same class that overlaps it;
   - **disagreed**: such a neighbour covers the whole region and has no such run;
   - **not cross-checked**: no analysed neighbour covers the whole region. This is the case in the middle 2 s, in all of strip B, beside a rejected, failed or late window, and while the neighbour is pending. The status is updated when the neighbour is settled.

A region is **uncertain** when it is cut or disagreed. This uses no threshold. "Not cross-checked" is shown as its own status and is never shown as agreed. An agreed region is not thereby correct: both answers come from the same model.

## States on screen

Every moment of the record has exactly one state:

| State | Meaning |
|---|---|
| NOT COVERED | no window owns it: the first 2 s and the tail |
| PENDING | the window is not analysed yet |
| ANALYSED | accepted, model output shown; no region here means the model saw none |
| REJECTED + reason | the gate refused the window |
| FAILED | inference failed |
| LATE | the result came more than 12 s of record time after the window ended |

Results carry the run number. A result of an earlier run, or a second result for a window, changes nothing. Restart clears all regions.

There are two switches:

- **Analysis** is fixed when a run starts. Off means that the codec is never opened.
- **Show annotations** changes the display only. Off removes regions and coverage and leaves the trace as it was. On shows the same regions again without new inference.

Views: sweep and scroll, 2 to 30 s wide. In sweep the erased band hides regions as it hides the trace. In scroll the position can be chosen, so that a finished strip can be reviewed. A time axis shows record seconds. Tapping a region shows its class, onset and offset in record time, cut ends and cross-check status.

Missing samples break the trace and have their own marked band, "no samples", at their exact times, separate from the longer REJECTED span around them.

Text that is always visible while annotations are on:

> RESEARCH DEMO, NOT FOR DIAGNOSIS. Prerecorded public ECG. Model output, may be wrong. The signal gate and event stitching FAILED their acceptance tests.

## Boundary scoring on LUDB

Lead II of the 41 validation records goes through the same gate and window rule as the demo, one window per record. Inference runs on the desktop wheel with the pinned model file.

- Scored span: the intersection of [2 s, 8 s) and the annotated range of that lead. LUDB does not annotate the first and last beats.
- Reference boundaries: P, QRS and T onset and offset. Predicted boundaries: region ends that are not cut, all inside the owned span.
- Matching, per boundary type and record: one to one, nearest first, within the upstream tolerances: P on 50, P off 50, QRS on 40, QRS off 40, T on 50, T off 100 ms.
- Any prediction may match any reference of the record, so that an error of a few ms at the edge of the annotated range is not a miss plus a false boundary. An unmatched prediction in the scored span is a false boundary (FP). An unmatched prediction outside it is neutral and only counted.
- An unmatched reference in the scored span is a miss (FN). Misses where a cut region of the same class overlaps the tolerance range are also counted separately, and stay misses.
- TP is the number of matched references in the scored span. Matches of references outside it are neutral. Sensitivity = TP / (TP + FN), PPV = TP / (TP + FP), F1 = 2 TP / (2 TP + FP + FN). Counts are pooled over records.
- Reported per type: references, sensitivity, PPV, F1, median signed error, median and 95th percentile absolute error, and a 95% bootstrap interval of F1 over records (1000 resamples, seed 17). Errors exist only for matched boundaries, so they are always shown together with sensitivity.
- Rejected records are reported with their reason and are not scored.
- No record is excluded for odd labels.

**Check of the scorer (R1).** All 41 records, 12 leads, whole 10 s window, no gate, scored with the upstream functions `boundaries_ms` and `boundary_error` and the upstream mean of per-window F1, which counts an empty window as 0. Label edges follow the upstream cache builder. The mean F1 must be within 0.01 of the published 0.854. If not, the cause is looked for and reported before the main table is used.

**Same regions as the demo (R2).** The scored regions come from the Kotlin region code, or the Python regions must be equal to the Kotlin ones on all 41 records for the same class arrays. Limit: 0 differences.

There is no pass limit for the main table. Nobody has approved one, and the number describes this model on this split, not clinical accuracy.

## Tests

Mapping of sample index to time at 360 and 500 Hz and with a non-zero start; gaps and rejected windows give no region; clipping at both edges; seams; cross-check status, also while a neighbour is pending; missing-sample bands; sweep wrap, erase band and zoom; late, stale and repeated results; restart; toggles; a class array with other values than 0 to 3 is refused. Plotting geometry is verified by these tests. Model annotations are not validated by them.

## Device protocol

Only device 24AC00052B6A and package dev.sweepwave.demo.benchmark. Before each batch: device attached, battery at least 20%, battery temperature at most 40 C. No settings change, no log clearing. Reports and the screenshot are written by the app into its own files folder; the app copies its own window, so no device screenshot command is used.

Four runs of strip A at real speed in sweep mode, with analysis and annotations both off, on, on, off. Limits:

- D1: every window ends as ANALYSED or REJECTED; none is LATE, FAILED or PENDING at the end.
- D2: P95 of the view's draw time with annotations on is at most 8 ms.
- D3: the share of frame intervals longer than 1.5 refresh periods is at most 1 percentage point higher with annotations on than off (pooled per state).
- D4: with analysis off the codec is never opened.

The regions from the device are compared with the desktop regions for both strips. Differences are reported; Android and desktop output are already known to differ slightly.

## Results: LUDB boundary scoring

One run on 2027-01-01, with the scorer committed before it (9e5a6ba). No rule or limit changed afterwards.

- **R1 passes.** The upstream score over 492 windows (41 records, 12 leads) is 0.8543. The published value is 0.854. The upstream script that built the label cache is not published, so our label edges (onset to offset, both included) are an inference from the other published code. The match supports it.
- **R2 passes.** The Kotlin and Python regions differ in 0 places.
- The gate accepted 37 of 41 records. Not scored: 35, 74 and 95 (MOTION), 115 (CLIPPED).

Lead II, 37 records, central [2 s, 8 s) inside the annotated range:

| Boundary (tolerance) | References | Missed | False | Sensitivity | PPV | F1 (95% interval) | Median signed error | Median / P95 absolute error |
|---|---|---|---|---|---|---|---|---|
| P onset (50 ms) | 222 | 3 | 23 | 0.986 | 0.905 | 0.944 (0.883 to 0.986) | 0 ms | 4 / 22.2 ms |
| P offset (50 ms) | 219 | 1 | 21 | 0.995 | 0.912 | 0.952 (0.890 to 0.994) | 0 ms | 6 / 16.3 ms |
| QRS onset (40 ms) | 240 | 1 | 2 | 0.996 | 0.992 | 0.994 (0.983 to 1.000) | 0 ms | 4 / 18.0 ms |
| QRS offset (40 ms) | 240 | 6 | 7 | 0.975 | 0.971 | 0.973 (0.935 to 1.000) | 0 ms | 6 / 28.0 ms |
| T onset (50 ms) | 239 | 4 | 8 | 0.983 | 0.967 | 0.975 (0.944 to 0.996) | 0 ms | 10 / 36.6 ms |
| T offset (100 ms) | 245 | 3 | 7 | 0.988 | 0.972 | 0.980 (0.949 to 0.998) | 0 ms | 8 / 32.0 ms |

How to read this:

- It is likely to be optimistic. Upstream chose its checkpoints on these 41 records, and the 4 records that our gate refused are left out.
- P has the most false boundaries: 23 onsets and 21 offsets, about 9% of the P boundaries drawn.
- It is higher than the R1 value for several possible reasons: one lead, pooled counts, no empty windows counted as 0, and only the middle of accepted windows. The two numbers must not be compared.
- It covers 10 s resting records at 500 Hz. It says nothing about strip A (MIT-BIH 105), where the regions stay unvalidated.

## Results: device, first batch

2027-01-01, Mason 24AC00052B6A (Android 14, 60 Hz), code 727663d, battery 53%, 29.2 to 29.5 C, no touch during the runs. Order: off, on, on, off.

| Limit | Result | |
|---|---|---|
| D1 | 6 windows ANALYSED, 3 REJECTED (4 and 5 MISSING_SAMPLE, 7 FLAT) in both runs; none LATE, FAILED or PENDING | pass |
| D2 | P95 draw time 1.8 ms with annotations on (5850 frames, both runs) | pass |
| D3 | long frame intervals: on 1328 of 5850 (22.7%), off 1159 of 6024 (19.2%), 3.5 points more | **fail** (limit 1 point) |
| D4 | codec opens: 0 in both off runs, 1 in each on run | pass |

- The second run was first sent to the activity that was still open and did not start. It was started again in a fresh process, like the two after it. No started run was left out.
- Draw time is the time of `onDraw` on the UI thread. It does not contain GPU or render thread time.
- About one frame interval in five is long even with everything off. This demo does not draw smoothly at 60 Hz. Few are long from about second 2 to 10, and about 11 per second after that, when two sweep cycles are drawn. The cause is not proven.
- Inference took 0.95 to 1.02 s per window.
- Regions: both strip A runs gave the same 152 regions. Against the desktop, 145 are equal and 7 differ by 2 ms at one end. Strip B: all 20 are equal.
- Two short trial runs of strip B came before the batch. They showed unreadable colours and a draw time counter that never counted; both were fixed in 727663d.

## Results: device, second batch

2027-01-01, same device, code 29f3100, battery 53 to 54%, 29.6 to 30.2 C. Same order: off, on, on, off. The view was changed after the first batch was seen: each sweep cycle of the trace is now drawn once into a bitmap and reused. The limits did not change and the first batch stays valid for 727663d.

| Limit | Result | |
|---|---|---|
| D1 | same window results as in the first batch, in both runs | pass |
| D2 | P95 draw time 3.0 ms with annotations on (both runs) | pass |
| D3 | long frame intervals: on 79 of 7092 (1.1%), off 86 of 7075 (1.2%), 0.1 points fewer | pass |
| D4 | codec opens: 0 in both off runs, 1 in each on run | pass |

- Most long frames (28 to 32 per run) are in the first two seconds after the start. Each new sweep cycle adds about one, when its bitmap is made. The longest single draw was 75 to 99 ms.
- The regions are the same files as in the first batch, for both strips.
- Inference took 0.93 to 1.00 s per window.
- One strip B trial came before this batch: 5.1% long frames, against 18.2% in the first batch.
- **Known fault in both batches:** the two lines of warning text disappear when annotations are off. The view then gets taller and the trace is drawn at a slightly larger height. The protocol says that the switch leaves the trace as it was, so this is not met yet. The off runs therefore drew a slightly larger view than the on runs.

## Results: device, third batch

2027-01-01, same device, code feeb3c2, battery 53%, 29.9 to 30.0 C, no touch. Same order: off, on, on, off. The known fault of the first two batches is fixed: the warning text is now always visible, so the view has the same size in both states. The limits did not change.

| Limit | Result | |
|---|---|---|
| D1 | same window results as in the first two batches, in both runs | pass |
| D2 | P95 draw time 3.1 ms with annotations on (7097 frames, both runs) | pass |
| D3 | long frame intervals: on 75 of 7097 (1.1%), off 97 of 7065 (1.4%), 0.3 points fewer | pass |
| D4 | codec opens: 0 in both off runs, 1 in each on run | pass |

- The trace stays where it was. This compares the app's own pictures of the off runs with the first on run. In the last 4 s of the sweep picture, where no region is drawn, all trace row pixels are equal. Over the whole trace row of the sweep picture, 38 of about 26,000 dark pixels (below 20% grey) differ. We read those as smoothed line edges over a tinted region, but did not look at each one. The scroll pictures are equal too, but they show 26 to 36 s, where both windows are rejected and no region is drawn.
- The off and on states were compared between runs. The switch itself was not pressed during a run on the device.
- 25 to 31 long frames per run are in the first two seconds. The longest single draw was 89 to 107 ms.
- The regions are the same files as in the earlier batches, for both strips.
- Inference took 0.92 to 0.99 s per window.

**Small change after this batch.** The text of a tapped region stayed on screen after annotations were switched off or the run was restarted. It is now cleared in both cases, and its three lines are always reserved, so that a tap does not change the height of the view. The view is therefore a little lower than in the measured runs (1257 instead of 1311 pixels). The batch was not repeated, because no run was touched and the drawing code is the same.

Two short strip B runs on the changed code, both with analysis on: with annotations off the app still computes the same 20 regions, and the picture shows the trace without coverage, model row or reference row. With annotations on it shows them as before. 120 dark pixels of the trace differ between the two pictures. Tapping, the switches and the buttons were not pressed on the device, and the activity and view have no automated tests. Only the code for regions, geometry and texts has.
