# ECG motion artifact gate: design and frozen protocol

Experimental engineering work. No clinical claim, no patient data. The gate is not wired to the app, to markers or to alarms.

The commit that adds this file is the freeze. It was pushed before any new record was scored, plotted or mixed. Only checksums and the .hea header lines of the records below had been read.

## Problem

The milestone 2 gate accepts windows with electrode motion noise (offline-ecg-ai.md, "Noise stress records"). The model then reports false QRS events in them.

## Data

MIT-BIH Arrhythmia Database 1.0.0 and MIT-BIH Noise Stress Test Database 1.0.0, both from physionet.org, checked against the published SHA256SUMS.txt (30 records, 90 of 90 files; em, bw and ma, 6 of 6 files). The files stay outside the repository.

| Set | Records | Use |
|---|---|---|
| Development | 100, 101, 103, 118, 105, 116, 201, 208, 210, 231 | design and selection |
| Stage 1 evaluation | 106, 109, 114, 119, 123, 200, 213, 219, 222, 234 | one run after the gate is committed |
| Stage 2 evaluation | 203, 205, 209, 212, 215, 220, 221, 223, 228, 233 | reserved for QRS stitching, not used in stage 1 |

- Records were chosen from ids and published general descriptions. Records 100, 101, 103 and 118 have results in earlier documents, so they are development records. 201 and 202 come from the same person, so 202 is not used.
- ECG lead: the signal named MLII in the header. This is signal 0 in every listed record except 114, where it is signal 1.
- Noise: signal 0 of em. Development uses noise time [0, 900) s, evaluation [905, 1805) s. bw and ma are split the same way and only reported.

Known weaknesses of the noise split:
- Both halves come from one recording, so they are separate in time and not independent.
- The published 118e files were made from the same em recording, and the milestone 2 gate was measured on them. Some of the evaluation half may already have been heard that way. The new gate is not tuned on the 118e files.
- All records of a set get the same noise segment, and windows overlap by 4 s. The 1490 windows of a level contain only about 149 different noise windows. They are not independent samples.

## Mixing

- ECG [300, 1200) s plus g times the noise segment. The whole segment is noisy.
- SNR in dB = 10 log10(S / (g^2 N)). S is the squared QRS peak-to-peak amplitude divided by 8. The amplitude is the mean over the annotated beats of the segment, each taken within 50 ms of the annotation, with 5% trimmed at each end.
- N is the square of the mean of the 1 s RMS values, each with its own mean removed, with 5% trimmed at each end.
- Levels: 24, 18, 12, 6, 0 and -6 dB. Windows are 10 s long and start every 6 s, so there are 149 per record and level.
- The definition follows the published nst method. The gain is compared with the 118e files, using only blocks whose noise comes from em time below 900 s. The difference is reported.
- "Unmixed" means the full original record, 300 windows. These recordings contain noise of their own.

## Scoring

- Model: the desktop openecg 0.14.0 wheel with the pinned codec_v7 weights. Its output differs from the Android output (offline-ecg-ai.md, milestone 4), so the figures do not transfer exactly to the device.
- Events and annotated beats are matched one to one within 150 ms over the full 10 s window. Only then are owned ones counted: beats and events with a time in [start+2 s, start+8 s). A beat close to an ownership edge therefore does not create an error by itself.
- Harmful window: at least one owned false or missed event. Harmless window: none. False rejection by level is the share of harmless windows that are rejected.
- The errors without any gate are reported beside the errors in accepted windows, so that model errors are not blamed on the gate. Results are given per record as well as pooled.

## Pass criteria

On the stage 1 evaluation records, em noise, pooled over the 10 records:

- G1, false rejection on the unmixed records: at most 5% of windows pooled and at most 15% in any one record.
- G2, rejection: at least 90% of windows at -6 dB and at 0 dB, at least 70% at 6 dB. The other levels are only reported.
- G3, accepted windows, at every level and unmixed: false events at most 5% and missed beats at most 5% of the annotated beats. A level with fewer than 30 accepted windows is reported as too few, not as a pass.
- G4, the milestone 2 gate is reported on the same data beside the new gate.

## Selection on the development records

- At most six candidate metrics. A candidate is a measure of the prepared 10 s window with one threshold. The gate may add at most two of them to the existing checks.
- Choose the candidate, or pair, that rejects the largest share of harmful em windows over all six levels, with unmixed false rejection of at most 3% pooled and 10% in any one record. On a tie, take the simpler one.
- Before choosing, report each candidate on harmless bw windows and on windows with ectopic beats.
- If no candidate meets G1 to G3 on the development records, freeze the best one by this rule, run the evaluation once and report the failure.

## Evaluation run

One run, after the gate and the scorer are committed. It may be restarted after a crash only if no result was seen. The gate, the thresholds and the criteria are not changed afterwards. A failed criterion is reported as failed.

## Results

The text above this heading is the frozen protocol and is unchanged.

### Mixer check (development data only)

- Record 100 at level "none" equals the original samples exactly.
- Noise shape: the noise in the six published 118e files matches em at the same time (correlation at least 0.9999 in the blocks at 300, 540 and 780 s).
- Gain: the protocol gain is 4.26 dB lower than the published one, at every level. The published gain is reproduced within 0.07 dB when the QRS amplitude comes from the first 300 beats and the noise RMS from the first 300 s of em. That part of em is quieter (trimmed RMS 65.9 counts) than the 900 s the protocol uses (103.8 counts).
- Consequence: at the same label, our mixtures hold 4.26 dB less noise than the published 118e files. The labels are not comparable with published nstdb results. The protocol definition is kept, because it was frozen first and it describes the noise that is actually mixed in.

### Development results and the choice (no evaluation record opened)

Six candidates were measured on the ten development records. "Harmful em rejected" pools all six levels and includes the milestone 2 checks. Each threshold comes from a grid of quantiles of the unmixed windows (400 steps for one metric, 60 by 60 for a pair) under the 3% and 10% limits. The grid was not refined afterwards.

| Candidate | Harmful em rejected | Harmless ectopic windows rejected | Harmless windows without ectopic beats rejected |
|---|---|---|---|
| milestone 2 gate alone | 37.0% | 0.5% | 0.5% |
| baseline range in 1 s | 40.2% | 2.1% | 3.3% |
| baseline spread in 2 s | 46.6% | 1.6% | 1.8% |
| 1 to 5 Hz activity | 57.8% | 3.3% | 1.4% |
| beat template mismatch | 64.0% | 4.7% | 0.8% |
| activity between beats | 70.5% | 1.8% | 1.2% |
| inverse kurtosis of the QRS band | 71.6% | 1.3% | 0.7% |
| kurtosis and template (chosen) | 77.6% | 5.6% | 0.8% |
| activity and template | 75.7% | 5.7% | 1.2% |
| kurtosis and activity | 74.1% | 2.0% | 1.2% |

Ectopic means an atrial, junctional or ventricular ectopic, fusion or escape beat (annotation codes a, A, J, S, V, F, e, j, E) anywhere in the unmixed 10 s window: 611 harmless windows, against 1863 without.

Chosen by the rule: reject when inverse kurtosis > 0.1426 or template mismatch > 0.6740. Known cost: more ectopic windows are lost, 19.2% of the harmless ones in record 201. The rule has no limit for this, so it does not change the choice.

Results with exactly these two constants (percent; "harmless" is the false rejection; FP and FN are relative to the annotated beats in accepted windows):

| Noise, level | Windows | Rejected old, new | Harmful rejected old, new | Harmless rejected old, new | Accepted new | FP old, new | FN old, new |
|---|---|---|---|---|---|---|---|
| unmixed | 3000 | 0.8, 5.1 | 2.5, 20.0 | 0.5, 2.0 | 2846 | 3.33, 2.54 | 1.27, 1.08 |
| em 24 dB | 1490 | 0.6, 6.1 | 0.7, 16.9 | 0.6, 3.6 | 1399 | 4.08, 3.50 | 0.70, 0.60 |
| em 18 dB | 1490 | 0.7, 7.5 | 1.2, 14.0 | 0.6, 5.7 | 1378 | 4.38, 3.89 | 0.45, 0.40 |
| em 12 dB | 1490 | 0.7, 20.8 | 1.5, 31.2 | 0.4, 16.1 | 1180 | 8.75, 7.66 | 0.41, 0.37 |
| em 6 dB | 1490 | 4.7, 66.7 | 3.4, 77.5 | 6.8, 49.4 | 496 | 28.3, 14.8 | 0.68, 0.73 |
| em 0 dB | 1490 | 35.0, 95.4 | 36.1, 97.3 | 26.4, 80.5 | 69 | 72.0, 24.6 | 5.42, 1.38 |
| em -6 dB | 1490 | 84.8, 99.9 | 84.8, 99.9 | 84.6, 96.2 | 2 | 107, 7.1 | 23.2, 0.0 |
| bw 24 dB | 1490 | 3.3, 8.3 | 1.7, 19.6 | 3.6, 6.1 | 1367 | 3.43, 2.78 | 0.90, 0.81 |
| bw 18 dB | 1490 | 13.2, 18.2 | 10.0, 24.4 | 13.9, 16.9 | 1219 | 3.77, 3.21 | 0.85, 0.75 |
| bw 12 dB | 1490 | 45.6, 50.1 | 43.8, 52.7 | 46.0, 49.4 | 744 | 3.91, 3.58 | 0.93, 0.81 |
| bw 6 dB | 1341 | 80.3, 82.9 | 86.1, 89.5 | 77.8, 80.0 | 229 | 4.77, 4.22 | 0.99, 0.93 |
| bw 0 dB | 447 | 92.4, 94.9 | 96.4, 98.6 | 86.0, 88.9 | 23 | 5.00, 1.09 | 0.83, 1.09 |
| ma 24 dB | 1490 | 0.8, 6.2 | 0.7, 16.3 | 0.8, 3.8 | 1398 | 3.81, 3.29 | 0.99, 0.81 |
| ma 18 dB | 1490 | 1.7, 8.6 | 0.6, 17.3 | 2.0, 6.0 | 1362 | 4.82, 4.13 | 0.81, 0.66 |
| ma 12 dB | 1490 | 13.6, 28.7 | 11.6, 36.0 | 14.8, 24.3 | 1063 | 9.02, 7.57 | 1.37, 1.15 |
| ma 6 dB | 1490 | 53.2, 84.4 | 56.2, 92.9 | 46.6, 65.5 | 233 | 22.7, 8.04 | 4.70, 1.19 |
| ma 0 dB | 1490 | 85.9, 94.0 | 90.3, 98.4 | 54.9, 63.0 | 89 | 31.6, 3.68 | 12.8, 1.07 |
| ma -6 dB | 1192 | 96.6, 97.7 | 98.6, 99.5 | 68.4, 71.1 | 28 | 18.0, 3.48 | 7.27, 1.00 |

- Missing cells, because a mixed sample does not fit 16 bits and is never clipped: bw -6 dB for all ten records, bw 0 dB for all except 100, 201 and 210, bw 6 dB for 116; ma -6 dB for 116 and 118. Rows with missing records are not comparable with the others.
- False rejection of harmless unmixed windows by record: 201 10.0% (20 of 200, exactly at the selection limit), 208 9.0%, 105 3.7%, all others below 2.5%.
- No candidate or pair meets G1 to G3 on the development records. The chosen pair misses G2 at 6 dB (66.7% against 70%) and the false event limit of G3 at 12, 6 and 0 dB. As the protocol says, the pair is frozen and the evaluation is run once.

### Declared before the evaluation run

- G1 is judged on harmless windows, as the Scoring section defines false rejection. The share of all unmixed windows is reported beside it. The two readings differ: on the development records the first gives 2.0% pooled and 10.0% worst, the second 5.1% and 19.0% (201), which would fail G1.
- Mixing is done per record and level. A cell that does not fit 16 bits is left out and listed, never clipped. Rates pool the cells that exist, and a G2 or G3 level with a missing em cell is marked incomplete.
- The constants are 0.1426 and 0.6740.
- Before the evaluation the Kotlin gate must give the same decision as the prototype on every development window.

### Kotlin gate against the prototype (development data only)

- The check is the last one in `EcgWindowPreparer.prepare`, with the reason `MOTION`, so every older reason keeps its precedence.
- All 26840 development windows (11940 em and unmixed, 6258 bw, 8642 ma) get the same decision and reason as the prototype. The two measures agree to the 6 decimals of the csv. The prepared samples are byte for byte the same as before the change.
- Scoring the em set again with the Kotlin decisions gives the accepted counts of the table above at every level. bw and ma were not scored again, because their decisions and samples are identical.
- Preparation time on the desktop host: 3582 windows took 39.1 s before and 41.2 s after in the one pair of bench runs made without other load. That is at most about 0.6 ms per window, single run, Gradle start included. Two more pairs ran beside other jobs and showed no increase. Not measured on the device.
- A 1 Hz sine is now rejected. Remaining limit: a regular train of narrow pulses that is not an ECG is still accepted.
- Windows with fewer than three usable beats count as a mismatch, so a very slow rhythm or a long pause is rejected.

## Evaluation results (one run, gate and scorer at de409e5)

**The gate fails the protocol.** It misses G1, G2 and G3. The gate, the limits and the scorer were not changed afterwards.

| Criterion | Limit | New gate | Milestone 2 gate (G4) |
|---|---|---|---|
| G1 pooled, harmless unmixed windows | at most 5% | 4.99% (110 of 2206), pass | 0.54% |
| G1 worst record | at most 15% | 27.8% (record 222, 65 of 234), **fail** | 2.0% (219) |
| G2 at -6 dB | at least 90% | 99.9%, pass | 90.9% |
| G2 at 0 dB | at least 90% | 98.0%, pass | 54.2% |
| G2 at 6 dB | at least 70% | 66.7%, **fail** | 7.2% |
| G3 unmixed, 24, 18 dB | false and missed at most 5% | pass | 18 dB fails (5.6% false) |
| G3 at 12, 6, 0 dB | the same | 9.9%, 21.2%, 19.4% false, **fail** | 11.3%, 30.0%, 64.6% false |
| G3 at -6 dB | the same | 1 window accepted, too few | 94.2% false |

- All ten em cells exist at every level. The 0 dB level has exactly 30 accepted windows, so it is judged, on little data.
- By the other reading of G1, the share of all unmixed windows, the gate also fails: 9.4% pooled and 33.7% in record 222.
- What it gains: fewer noisy windows accepted than with the milestone 2 gate at every em level. What it costs: 9.4% of unmixed windows instead of 0.5%, mostly in records 222, 200, 106 and 213.
- An accepted window is therefore no evidence of a clean signal. At 12 dB and below, accepted windows still hold many false events.

Percent, all ten evaluation records pooled. Pairs are milestone 2 gate, new gate; triples start with the errors without any gate. FP and FN are relative to the annotated beats.

| Noise, level | Windows | Rejected | Harmful rejected | Harmless rejected | Accepted | FP | FN |
|---|---|---|---|---|---|---|---|
| unmixed | 3000 | 0.5, 9.4 | 0.3, 21.7 | 0.5, 5.0 | 2986, 2718 | 2.7, 2.7, 2.1 | 4.2, 4.2, 3.5 |
| em 24 dB | 1490 | 0.7, 9.1 | 0.0, 18.9 | 0.9, 5.7 | 1480, 1355 | 4.2, 4.2, 3.4 | 2.3, 2.3, 2.1 |
| em 18 dB | 1490 | 0.9, 10.5 | 0.7, 18.0 | 1.1, 7.4 | 1476, 1333 | 5.6, 5.6, 4.8 | 1.5, 1.5, 1.3 |
| em 12 dB | 1490 | 1.3, 23.8 | 1.4, 30.7 | 1.3, 18.5 | 1470, 1136 | 11.3, 11.3, 9.9 | 0.9, 0.9, 0.9 |
| em 6 dB | 1490 | 7.2, 66.7 | 5.9, 73.9 | 9.8, 52.0 | 1383, 496 | 29.2, 29.9, 21.2 | 0.8, 0.8, 0.5 |
| em 0 dB | 1490 | 54.2, 98.0 | 54.3, 98.8 | 52.7, 90.4 | 683, 30 | 67.3, 64.6, 19.4 | 5.1, 5.4, 1.3 |
| em -6 dB | 1490 | 90.9, 99.9 | 91.0, 99.9 | 81.8, 100.0 | 135, 1 | 101.2, 94.2, 171.4 | 23.2, 21.1, 14.3 |
| bw 24 dB | 1490 | 4.0, 12.1 | 2.0, 25.3 | 4.6, 8.8 | 1430, 1309 | 2.6, 2.7, 2.2 | 2.9, 3.0, 2.2 |
| bw 18 dB | 1490 | 14.6, 22.0 | 12.3, 36.2 | 15.2, 18.4 | 1272, 1162 | 2.8, 2.7, 2.1 | 2.3, 2.6, 1.7 |
| bw 12 dB | 1490 | 54.9, 60.0 | 51.3, 65.9 | 56.0, 58.2 | 672, 596 | 3.9, 3.9, 2.9 | 1.3, 2.1, 1.3 |
| bw 6 dB | 1341 | 84.7, 87.1 | 87.1, 91.6 | 83.5, 84.8 | 205, 173 | 7.4, 5.6, 3.7 | 1.1, 1.6, 1.3 |
| bw 0 dB | 149 | 82.6, 90.6 | 87.3, 96.1 | 72.3, 78.7 | 26, 14 | 19.8, 11.9, 8.4 | 5.6, 0.5, 0.0 |
| ma 24 dB | 1490 | 0.6, 8.8 | 0.0, 21.9 | 0.8, 4.7 | 1481, 1359 | 3.3, 3.3, 2.8 | 2.9, 2.9, 2.1 |
| ma 18 dB | 1490 | 1.3, 9.6 | 0.5, 19.6 | 1.6, 5.8 | 1471, 1347 | 4.4, 4.4, 3.9 | 2.6, 2.6, 2.0 |
| ma 12 dB | 1490 | 15.8, 28.5 | 14.7, 37.9 | 16.5, 22.7 | 1254, 1065 | 7.3, 7.4, 6.3 | 2.0, 2.3, 1.6 |
| ma 6 dB | 1490 | 55.6, 76.2 | 60.1, 85.3 | 47.4, 59.9 | 662, 355 | 18.9, 15.3, 8.2 | 4.6, 3.9, 1.7 |
| ma 0 dB | 1490 | 88.5, 95.6 | 91.3, 98.5 | 63.6, 70.8 | 172, 65 | 41.0, 24.4, 5.1 | 20.1, 13.4, 0.8 |
| ma -6 dB | 1192 | 97.9, 99.2 | 98.7, 99.7 | 79.2, 89.6 | 25, 9 | 48.4, 22.5, 8.2 | 47.3, 17.8, 6.8 |

bw and ma are reported only. Missing cells, because a sample does not fit 16 bits: bw -6 dB for all ten records, bw 0 dB for all except 222, bw 6 dB for 213; ma -6 dB for 123 and 213.

New gate by record, em noise, percent (pairs are FP, FN in accepted windows):

| Record | Harmless unmixed rejected | All unmixed rejected | Unmixed | 12 dB | 6 dB rejected | 6 dB |
|---|---|---|---|---|---|---|
| 106 | 2.1 (4 of 188) | 11.0 | 3.2, 7.0 | 5.4, 1.1 | 58.4 | 14.0, 0.7 |
| 109 | 4.4 (11 of 248) | 4.7 | 2.0, 0.5 | 11.9, 0.1 | 83.9 | 19.7, 0.5 |
| 114 | 0.8 (2 of 256) | 0.7 | 2.4, 0.7 | 28.3, 0.1 | 51.0 | 61.8, 0.5 |
| 119 | 0.0 (0 of 133) | 0.0 | 2.8, 12.4 | 10.3, 0.9 | 64.4 | 12.4, 0.0 |
| 123 | 0.0 (0 of 297) | 0.0 | 0.1, 0.1 | 15.8, 0.2 | 63.1 | 52.2, 0.0 |
| 200 | 5.9 (3 of 51) | 31.3 | 5.4, 16.4 | 13.8, 6.9 | 69.8 | 10.2, 3.3 |
| 213 | 6.2 (16 of 257) | 9.0 | 1.1, 0.2 | 1.3, 0.0 | 85.9 | 1.7, 0.0 |
| 219 | 2.0 (5 of 244) | 2.3 | 2.7, 0.4 | 10.2, 0.0 | 52.3 | 21.0, 0.0 |
| 222 | 27.8 (65 of 234) | 33.7 | 2.7, 0.7 | 8.6, 0.2 | 84.6 | 21.6, 0.0 |
| 234 | 1.3 (4 of 298) | 1.3 | 0.1, 0.0 | 1.3, 0.0 | 53.7 | 3.6, 0.0 |

- Records 100, 101 and 103 (development) with the committed gate accept 300, 298 and 299 of 300 unmixed windows, the same as the milestone 2 gate.
- Noise windows are shared between records and overlap, so these rates have less support than the window counts suggest.
- Not measured on the device. Model training overlap with MIT-BIH is unresolved.
