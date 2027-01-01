# Experimental beat rate, interval series and VPC-like candidates: design and frozen protocol

Status: the protocol was frozen (f6a3485) before any code of this milestone and before any beat class output was read or scored. Results were added later in their own sections: part 1 limit B3 failed, part 2 limits V2 and V4 failed, and candidate highlighting is disabled.

Research demo only. Not for diagnosis. Prerecorded public ECG, one pinned model (codec_v7_int8, docs/offline-ecg-ai.md). No live input, patient data, alarm, normal range, rhythm label or PAC claim. It is part of the opt-in annotation demo; default APKs do not contain it.

What was known when this was written: the LUDB boundary and interval scores and the strip pictures (docs/ecg-annotation-demo.md, docs/ecg-interval-demo.md), QRS detection results on many of the records below (docs/ecg-signal-quality.md, docs/ecg-event-stitching.md), and the published upstream score for this model: VPC F1 0.948 on MIT-BIH DS2, measured at annotated beats, not at detected ones. So the limits are not blind. Earlier work also read beat times of many of these records. For the choice of strip C, the V labels in the first 60 s of the primary records were counted.

# Part 1: QRS rate and interval series

## Names

- The model gives no R peak. The middle of a QRS region is not a verified R peak. So nothing here is called RR, NN, HRV, SDNN or RMSSD, and no beat is called normal.
- **QRS rate**: number of QRS centre intervals divided by the time they cover.
- **QRS centre timing change**: mean absolute difference of neighbouring centre intervals. It is descriptive. It contains the timing error of the model (median 4 ms, 95th percentile 12 ms per interval on LUDB) and ectopic beats, and has no clinical reading.

## Rules

1. The interval series is the centre to centre value of the interval demo for each QRS region, with its reasons, unchanged. All times are integer nanoseconds of the record timeline. A value never crosses a window seam, a gap, a cut or a rejected window.
2. **Window rate.** For one window: n = number of measured centre intervals, covered = their sum in ns. Rate in thousandths per minute = floor(60,000,000,000,000 x n / covered). First reason that applies:

| Reason | When |
|---|---|
| STALE_RUN | the request is for an earlier run |
| NOT_ANALYSED | the window is not in the state ANALYSED; the state is shown |
| TOO_FEW | n < 3 |
| LOW_COVERAGE | covered < 3,000,000,000 ns, half of the owned 6 s |

3. **Latest rate** at a playhead time: the newest window that is settled (not PENDING). If none is settled: NOT_ANALYSED with PENDING. If playhead minus the end of its owned span (window start + 8 s) is above 12 s: STALE. Otherwise the window rate of that window, or its reason. An older value never replaces an unavailable newer one. Restart clears everything.
4. **Timing change** over all ANALYSED windows of the run: a pair is two measured centre intervals of one window where the second starts at the QRS at which the first ends. Value = floor(sum of absolute differences / pairs). With fewer than 10 pairs: TOO_FEW_PAIRS. Also given: number of measured intervals, shortest, median (for an even count the floor of the mean of the two middle values) and longest.
5. Consequence: below about 40 per minute a 6 s span often has too few intervals, and the rate is then unavailable. This is a limit of the method.

## Screen

- The rate of a window is written in its coverage band under ANALYSED, or "no QRS rate: " and the reason.
- Two text lines: the latest rate with its span, count and covered time; and the timing change with range and counts, named "not HRV". The space is always reserved. Both are empty with annotations off.
- Each measured centre interval is written in ms between its two QRS regions in the free space under the axis, when it fits.
- The trace, its scale and the switch defaults stay as they are.

## Files

rates.csv, first line `id,window,state,intervals,covered_ns,rate_mpm,reason`. One row per window in time order. state is the coverage state name. intervals and covered_ns are empty unless ANALYSED. Exactly one of rate_mpm and reason is filled.

spread.csv, first line `id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason`. One row per record. mean_change_ns is empty and reason is TOO_FEW_PAIRS with fewer than 10 pairs, otherwise reason is empty. min, median and max are empty when there is no interval.

UTF-8, lines end with "\n", records in manifest order.

## Scoring

Data: the records of part 2, unmixed. Reference: annotated beats (all beat codes). Time of an annotation = floor(sample x 1,000,000,000 / 360).

- **Matching**: all QRS regions of a record, cut ones too, with time floor((onset + offset) / 2), against all annotated beats, one to one within 150 ms. All pairs within the limit in the order distance, region time, beat time; a pair is taken when both are free.
- **Measured interval**: *right* when both QRS are matched and the beats are neighbours in the annotation; *skipped beat* when both are matched with other beats in between; *false QRS* when one is unmatched. Errors (model minus annotation) for right ones.
- **Window rate**: reference = 60 (k-1) / (last - first) over the k annotated beats in the owned span [start + 2 s, start + 8 s), k at least 3. Error = model minus reference, per minute. The two use slightly different beats at the span edges; this is part of the error. Also reported, without a limit: the error against the annotated beats matched to the same measured intervals, which leaves out the edge effect (one beat more or less changes the rate in bigeminy).
- **Yield**: windows with a rate / ANALYSED windows, and / all windows. Reasons counted.
- Timing change: model and annotation value over the same right pairs, per record, reported only. The annotation time has a step of 2.8 ms and is not a verified peak either.

Limits, on the primary records, pooled:

- **B1**: an independent Python program, written without sight of the Kotlin code, gives the same rates.csv and spread.csv: 0 differences on all records and the demo strips.
- **B2**: at most 1.0% of the measured intervals are skipped beat or false QRS.
- **B3**: 95th percentile of the absolute rate error at most 5 per minute.

If B2 or B3 fails, it is reported as failed and the screen text says so.

## Results of part 1 (added after the run; no rule or limit was changed)

Code 9602a1b, one scoring run. 6600 windows, 6098 analysed, 502 refused by the gate (468 MOTION, 33 BASELINE_UNSTABLE, 1 NOISY).

| Limit | Result | |
|---|---|---|
| B1 | 0 differences in 6600 rate rows and 22 record rows, and on both demo strips | pass |
| B2 | 17 of 17,762 measured intervals are wrong: 10 skipped beat, 7 false QRS (0.10%) | pass |
| B3 | 95th percentile of the rate error 5.036 per minute, limit 5 | **fail** |

B3 is missed by less than 1%, but it is missed. The screen says that the accuracy check of the rate failed.

| | Primary (12) | Overlap (10) |
|---|---|---|
| Measured intervals | 17762 | 12549 |
| Skipped beat / false QRS | 10 / 7 (0.10%) | 77 / 1 (0.62%) |
| Interval error, median / 95% / largest, absolute | 2.3 / 10.4 / 74.9 ms | 2.1 / 11.2 / 94.3 ms |
| Windows with a rate, of analysed / of all | 84.4% / 77.2% | 73.2% / 68.4% |
| No rate: TOO_FEW / LOW_COVERAGE | 256 / 257 | 468 / 284 |
| Rate error, median / 95% / largest, absolute, per minute | 0.13 / 5.04 / 27.1 | 0.12 / 6.24 / 28.7 |
| The same over the same beats | 0.04 / 0.22 / 1.7 | 0.03 / 0.22 / 1.8 |

- Where the rate has a value, its beats are timed well (0.2 per minute over the same beats). So the large errors come from the intervals without a value, not from wrong times: what is left does not represent the 6 s. They are in records with irregular rhythm (200, 214, 222, 228, 232, 233), and the mean error is negative, which fits short intervals being lost more often. That cause was not measured. The worst case is 27 per minute too low (record 200, window 152).
- So the rate of a window with early beats can be clearly too low although it looks valid. The covered time on the screen is only a weak sign of this.
- Record 233 alone gives 77 of the 78 wrong intervals of the overlap set: skipped beats, 6.2% of its intervals.
- Record 232 (long pauses) has a rate in 58 of 290 analysed windows, record 200 in 80 of 206.
- Timing change, model against annotation over the same pairs: within 6 ms in every record, for values from 15 to 292 ms. It describes the pairs that were measured, not the whole rhythm.

Device (24AC00052B6A, build 22978d2, model MGQ300, 60 Hz):

| Check | Result |
|---|---|
| Files of the app against Python on the same device regions | 0 differences in 4 runs |
| Window results | 6 ANALYSED, 3 REJECTED on strip A in every run; none LATE or FAILED (D1) |
| 95th percentile of the draw time | 3.3 ms with annotations, 1.8 ms without; limit 8 ms (D2) |
| Long frame intervals | on 92 of 7071 (1.30%), off 85 of 7081 (1.20%); limit 1 point more (D3) |
| Codec opens with analysis off | 0 (D4) |
| Scripted touch | 8 of 8 steps on strip A, 7 of 7 on strip B; the view stays 1122 px high |

- The two text lines use the space reserved for the text of a selected beat and are hidden while a beat is selected.
- Touch was repeated on build 42e168e, now with a tap in sweep mode: 9 of 9 steps on strip A, 8 of 8 on strip B, same height, and the same files as build 22978d2. D1 to D4 were not repeated for this build. It changes two texts: "QRS rate accuracy check FAILED (limit B3)" stays on the screen while a beat is selected, and a band too narrow for its rate shows no rate. Before, a cut "82.1" could read "8".
- After Restart the rate is shown as not analysed PENDING (seen on the device). For the refused windows of strip A the file of the app gives the reason instead of a rate; that the text then hides the older rate is tested in the JVM only. Staleness after 12 s is tested in the JVM only: on these strips a newer window always settles first.
- On strip A the rates equal the desktop ones; the timing change differs by 0.06 ms (known parity difference).

# Part 2: VPC-like candidates

## What the model gives

The beat output has six classes per sample: none, sinus, vpc, paced, fusion, unknown. It is read only inside a QRS region. Its "sinus" means any beat that is not ventricular, paced or fusion; supraventricular early beats are in it. So nothing here can show or exclude a PAC.

A **VPC-like candidate** is model output. It is never called PVC, confirmed, or a diagnosis. Only the annotation in the public record is called "label".

## Candidate rule

1. A QRS region is **eligible** when its QRS duration is available under the rules of the interval demo (window ANALYSED, no overlap, no split QRS, not cut, not first or last region of the span, not DISAGREED, more than one sample). Otherwise its reason is that reason.
2. The class of a sample is the argmax of the beat output (lowest index on a tie). Class of the region = the most frequent class among its samples that are not none. If all are none, the class is none. A tie for the most samples gives TIE. Leaving out none follows the upstream reader (report.py): upstream trains this output to say none more than 40 ms away from the annotated peak, so none could outvote the class in a wide QRS.
3. Candidate = eligible and class vpc. No threshold, no use of timing.

beats.csv, first line `id,window,qrs_onset_ns,class,reason`. One row per QRS region in the order of the regions file. Exactly one of class (none, sinus, vpc, paced, fusion, unknown, TIE) and reason is filled. Beat class input: ID.bcl, like ID.cls, 5000 bytes 0 to 5 per accepted window.

## Labels

| Group | MIT-BIH symbols |
|---|---|
| ventricular (V) | V, E; E also counted alone |
| other (N) | N, L, R, B, e, j, n, A, a, J, S, r |
| fusion | F, f |
| paced | / |
| unknown | Q, ? |

This follows the upstream mapping (B and r added to other). A label is the work of two cardiologists on the original two leads; it is the reference here, not a new diagnosis.

## Records

MIT-BIH Arrhythmia Database 1.0.0, lead MLII, checked against SHA256SUMS.txt. DS2, the 22 records that upstream kept out of beat training:

- **Primary (12)**: 105, 111, 113, 121, 200, 210, 212, 214, 219, 222, 228, 234.
- **Overlap (10)**, reported separately: 100, 103, 117, 123, 213, 221, 231, 232, 233 have excerpts in QTDB, which is in the upstream frame training data; 202 is the same person as 201, which is in upstream beat training.

No record is removed after the freeze. Still not independent: upstream reported DS2 for several model versions and may have chosen between them on it. 15 of the 22 records were used in our own gate or stitching work, 8 of them primary (105, 200, 210, 212, 219, 222, 228, 234). Only 111, 113, 121 and 214 of the primary records were never used by us.

Windows and gate: 10 s every 6 s, EcgWindowPreparer, as in the demo. Inference: desktop wheel, pinned model file, once per window for both outputs.

## Scoring

Matching as in part 1, without looking at any class. Counted beats: annotated beats in the owned spans of ANALYSED windows.

- **Precision** is counted over candidates: right = matched to a V beat anywhere; wrong = matched to another group, or unmatched. Fusion counts as wrong; the value without fusion is also given. Candidates on unknown beats are only counted. Precision = right / (right + wrong).
- **Recall** is counted over counted V beats: found = matched to a candidate. Recall = found / all counted V beats. Ineligible, missed and other classes all count as not found, and are listed by cause.
- **Overall recall** = found / all V beats in all owned spans, refused windows too.
- **Recall among eligible** = found / counted V beats matched to an eligible region. It separates the class output from the eligibility rule. No limit.
- The classes sinus, vpc, paced, fusion and unknown get precision and recall the same way with their own label group, where the group has beats. none and TIE have no group and are only counted. The full table of label group against model class is given.
- Coverage: share of V and of N beats in ANALYSED spans, and share eligible. A gate that refuses more V than N beats is reported.
- Per record, primary pooled, overlap pooled, all. 95% bootstrap interval over records (1000 resamples, seed 17); a resample without a candidate (precision) or without a V beat (recall) is skipped and counted. False candidates per hour of ANALYSED owned time.
- Noise: the primary records with em noise at 12 dB (tools/ecg-ai/noise_mix.py, part evaluation) are scored the same way and reported without a limit.

## Check of the decoding (U1)

Before the main table, with the scorer already committed: the upstream method on all 22 records. Windows of 10 s without overlap, no gate, no QRS gating; at each annotated beat the most frequent class (none included, lowest index on a tie) within 10 samples; the upstream label mapping; pooled. The VPC F1 must be within 0.02 of the published 0.948. Our resampling and the INT8 model differ from upstream, so it need not be equal. If it is outside, the cause is looked for and reported before the main table is used.

## When highlighting is allowed

All must hold on the primary records, unmixed:

- **V1** pooled precision at least 0.90.
- **V2** pooled recall at least 0.80.
- **V3** lower end of the bootstrap interval of precision at least 0.75.
- **V4** every record with at least 20 counted V beats: precision at least 0.70 and recall at least 0.50.
- **V5** records with fewer than 10 counted V beats, pooled: at most 5 false candidates per hour.
- **V6** the independent Python beats.csv equals the Kotlin one: 0 differences on all records and strips.

The limits are engineering choices for a demo on prerecorded strips, set by us. Meeting them is not clinical accuracy. If one fails, no candidate is drawn, strip C is not built into the demo, and the document says why. No rule or limit changes after the score is seen. Code and scorer are committed before the one scoring run. A crash before any result allows a restart.

## Screen, only if allowed

- A candidate keeps its QRS region and gets a marker in the model row with the text "VPC-like?", and a dashed edge in the trace row. The colour is not an alarm colour; there is no sound, count, rate of candidates or message.
- Only eligible regions of ANALYSED windows of the current run on the prerecorded demo strips. Off and Restart remove it.
- A tap says "VPC-like candidate (model output, not a confirmed PVC)" or the class or the reason.
- The labels of a MIT-BIH strip are shown apart in the reference row as "label (MIT-BIH)", never mixed with model output.

**Strip C**: the first 60 s, unchanged, of the lowest-numbered primary record that was not used to develop our gate (105, 210) and has at least 3 V labels in [2 s, 56 s). By this rule it is record 200 (29 V labels). Chosen from the labels, before any model output. It is a strip chosen to contain such beats, and it is part of the scored data.

# Tests and device

Hand-written cases with known answers: constant and changing rhythm, missing beat, split QRS, first and last beat, too few, low coverage, every window state, gap, late and repeated result, restart, earlier run, age exactly 12 s and 1 ns more, seam, tie, each class, each ineligible reason, class byte above 5, scorer counts by hand for a small mixed record.

Device: only 24AC00052B6A and dev.sweepwave.demo.benchmark, battery at least 20%, at most 40 C. No settings change, log clearing, adb input or other device tool. Runs off, on, on, off on strip A, limits D1 to D4 of the annotation demo. The app writes its files; Python computes the same from the device's region and beat class data: 0 differences. Scripted touch check as in the interval demo, also in sweep mode. Device against desktop differences are reported.

# Known limits before any result

- The signal gate and event stitching failed their acceptance tests. An accepted window is not a clean window. Beats near seams are lost.
- The original float against INT8 and desktop against device parity test FAILED (docs/offline-ecg-ai.md). Scores come from the desktop.
- The validity rules can drop short coupled intervals, so the timing change may be too low in records with early beats.
- One lead, one database from the 1970s, 360 Hz, adults. One annotated source, no second check by us.
- Research-only model and licences; APKs with the model or records are not distributed.

# Results of part 2 (added after the run; no rule or limit was changed)

**Candidate highlighting stays disabled. V2 and V4 failed.** The annotation demo does not read the beat output (only the device parity self-test does), and strip C (record 200) is not built into the demo.

Code 0caa75f, one scoring run, after U1.

| Check | Result | |
|---|---|---|
| U1 | VPC F1 0.947 (precision 0.949, recall 0.946) at annotated beats, upstream 0.948 | pass: the decoding is right |
| V1 | precision 0.959 (463 of 483), limit 0.90 | pass |
| V2 | recall 0.355 (463 of 1305), limit 0.80 | **fail** |
| V3 | lower end of the precision interval 0.883, limit 0.75 | pass |
| V4 | records 200, 210 and 214 have a recall below 0.50 (0.18, 0.39, 0.32) | **fail** |
| V5 | 2.9 false candidates per hour (8 in 2.8 h, all in record 222), limit 5 | pass |
| V6 | 0 differences in 46,608 rows and 57 rows of the demo strips | pass |

| | Primary (12) | Overlap (10) |
|---|---|---|
| Counted V beats (E alone) | 1305 (1) | 1081 (0) |
| VPC precision, 95% interval | 0.959 (0.883 to 0.988) | 0.824 (0.569 to 0.987) |
| VPC precision without fusion | 0.965 | 0.935 |
| VPC recall, 95% interval | 0.355 (0.229 to 0.531) | 0.265 (0.140 to 0.650) |
| Overall recall, refused windows too | 0.266 | 0.195 |
| Recall among eligible | 0.821 (463 of 564) | 0.973 (286 of 294) |
| V / N beats with an eligible region | 43.2% / 92.0% | 27.2% / 88.6% |
| Wrong candidates per analysed hour | 3.6 | 13.0 |
| V / N beats in analysed windows | 74.9% / 91.4% | 73.6% / 94.1% |
| Sinus precision / recall | 0.995 / 0.918 | 0.984 / 0.884 |
| Fusion precision / recall | 0.000 / 0.000 (10 beats) | 1.000 / 0.009 (324 beats) |
| Unknown precision / recall | 0.000 / 0.000 (2 beats) | no beats |
| Paced | no beats | no beats |

All 22 records: precision 0.902 (749 of 830), recall 0.314 (749 of 2386), 8.0 wrong candidates per hour.

Counted beats of the primary records by label group (rows) and model class or reason (columns):

| Label | sinus | vpc | fusion | unknown | none | TIE | CUT | SPAN_EDGE | SPLIT_QRS | DISAGREED | NO_LENGTH | no region |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| V | 100 | 463 | 0 | 0 | 0 | 1 | 8 | 22 | 241 | 51 | 5 | 414 |
| N | 22009 | 16 | 7 | 4 | 0 | 1 | 473 | 768 | 246 | 425 | 0 | 16 |
| fusion | 6 | 3 | 0 | 0 | 0 | 0 | 1 | 0 | 0 | 0 | 0 | 0 |
| unknown | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 1 | 0 | 0 | 1 |
| no beat | 5 | 1 | 0 | 0 | 0 | 0 | 461 | 1 | 566 | 2 | 0 | 0 |

The same for the overlap records:

| Label | sinus | vpc | fusion | unknown | none | TIE | CUT | SPAN_EDGE | SPLIT_QRS | DISAGREED | NO_LENGTH | no region |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| V | 7 | 286 | 0 | 0 | 1 | 0 | 3 | 23 | 180 | 42 | 2 | 537 |
| N | 16432 | 20 | 0 | 0 | 1 | 1 | 319 | 767 | 580 | 417 | 3 | 39 |
| fusion | 256 | 41 | 3 | 0 | 0 | 0 | 5 | 14 | 5 | 0 | 0 | 0 |
| no beat | 1 | 0 | 0 | 0 | 0 | 0 | 314 | 3 | 960 | 3 | 0 | 0 |

Primary records:

| Record | V | found | recall | wrong candidates |
|---|---|---|---|---|
| 105 | 36 | 28 | 0.78 | 2 |
| 111 | 1 | 1 | 1.00 | 0 |
| 113 | 0 | 0 | - | 0 |
| 121 | 1 | 1 | 1.00 | 0 |
| 200 | 463 | 84 | 0.18 | 3 |
| 210 | 142 | 55 | 0.39 | 3 |
| 212 | 0 | 0 | - | 0 |
| 214 | 254 | 82 | 0.32 | 3 |
| 219 | 62 | 33 | 0.53 | 1 |
| 222 | 0 | 0 | - | 8 |
| 228 | 343 | 178 | 0.52 | 0 |
| 234 | 3 | 1 | 0.33 | 0 |

Overlap records:

| Record | V | found | recall | wrong candidates |
|---|---|---|---|---|
| 100 | 1 | 1 | 1.00 | 0 |
| 103 | 0 | 0 | - | 0 |
| 117 | 0 | 0 | - | 0 |
| 123 | 3 | 1 | 0.33 | 0 |
| 202 | 18 | 8 | 0.44 | 11 |
| 213 | 153 | 101 | 0.66 | 39 |
| 221 | 393 | 52 | 0.13 | 0 |
| 231 | 2 | 0 | 0.00 | 0 |
| 232 | 0 | 0 | - | 9 |
| 233 | 511 | 123 | 0.24 | 2 |

Why the recall is low:

- Only 43.2% of the V beats have an eligible region, against 92.0% of the N beats.
- Of the 842 V beats not found in the primary records, 414 have no QRS region, 241 have a split one, 100 are called sinus, and 87 are cut, disagreed, at a span edge, one sample long or a tie.
- Checked after the run: at all 414 beats without a region the wave output has no QRS sample within 60 ms, while the beat output says vpc at 406 of them. So this is not an error of the matching. The wave output of the model does not mark many ventricular beats as QRS, or marks only parts of them. Every part of this demo that starts from a QRS region loses them.
- The beat output alone is good (U1). Reading it without a QRS region would be another rule. It was not evaluated here, because U1 uses the annotated beat positions and so says nothing about false candidates between beats. It would need its own protocol, and these records have now been seen.
- The same gap may explain part of the rate errors of part 1: a missed or split ventricular beat can make the intervals around it unavailable. This was not measured.
- In the overlap set most wrong candidates are fusion beats (41 of 61, 39 of them in record 213). The model almost never says fusion.
- In record 222, without a V label, 8 beats labelled N are called vpc; in record 232 there are 9 and in record 202 11.
- The gate refuses more V than N beats.

Noise (em, 12 dB, 12 primary records, 15 minutes each, other time range than above, so not directly comparable): 605 counted V beats, precision 0.898 (0.774 to 0.942), recall 0.407. 72.3% of the V and 76.5% of the N beats were in analysed windows.

Not done, because highlighting is disabled: the marker on the screen, strip C, its touch and device checks, and the device cost. The model computes the beat output already; the demo ignores it.

A VPC-like candidate in these tables is model output that was compared with a label of a public record. It is not a confirmed PVC, and nothing here says anything about PACs.
