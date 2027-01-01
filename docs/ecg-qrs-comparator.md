# Independent QRS detector as an offline comparator: audit and frozen protocol

Status: frozen in commit 3fde8d8, before any detector or scorer code existed. The choice on development records and the held-out results were added later in their own sections; no rule, record or limit was changed. Result: all limits passed. The detector is still an offline tool only and is not switched on anywhere.

Offline research tool only. It reads prerecorded public ECG and writes files. Nothing here is shown in the app, counted, or switched on. Default APKs and the annotation demo stay as they are, whatever the result. Not for diagnosis.

A detected event is a **QRS event time**. It is not a verified R peak, has no onset, offset or class, and says nothing about PVC or PAC. So a pass here does not make any region eligible in docs/ecg-beat-demo.md, and VPC-like highlighting stays disabled.

# Audit of the missed QRS

Data: the 22 records of docs/ecg-beat-demo.md, its accepted windows and stored wave classes. Beats and wave output events (centre of each run of QRS samples) matched one to one within 150 ms per window, counted in the owned span [start + 2 s, start + 8 s).

| Group | Missed | Counted |
|---|---|---|
| V (V, E) | 951, of these 414 in the 12 primary records | 2386 |
| N | 55 (39 in record 232, 11 in 222) | 42544 |
| fusion | 0 | 334 |

- The 414 are the same number as in the earlier report, found here by another route.
- 820 of the 951 are in three records: 200 (293 of 463), 221 (238 of 393), 233 (289 of 511).
- At the missed V beats 99% of the samples within 100 ms have the wave class "other", 1% T, none QRS. The beats are not hidden under another wave.
- They are not small and not wider than the found ones (within 150 ms, half-height width): median 1.79 mV and 56 ms, found V beats 1.88 mV and 54 ms. N beats: 24 ms. So height and width alone do not explain which V beats are missed. The cause inside the model is not known.
- 1532 wave events match no beat; 1513 of them are within 300 ms of a beat. Most are parts of a split QRS.

So the deflections are there and are large. A simple energy detector may find them. That is the question of this document.

# Data

| Set | Records | Use |
|---|---|---|
| Development | the 22 records above | choice of the configuration |
| Held-out primary | 106, 109, 114, 119, 203, 205, 209, 215, 220, 223 | one run, limits apply |
| Held-out secondary | 101, 116, 118, 208 | same run, reported apart: our motion gate was developed on them |
| LUDB | the 41 records of docs/ecg-annotation-demo.md, lead II | same run, limit Q7 |

MIT-BIH Arrhythmia Database 1.0.0 (MLII; signal 1 in record 114), LUDB 1.0.1, MIT-BIH noise record em. All files are already on this computer and are checked against their SHA256SUMS.txt. Nothing is downloaded. Record 201 is not used: it is the same person as 202.

How blind this is:

- The detector and its configuration never see a held-out record before the run. But the model was scored by us on all of them earlier (docs/ecg-signal-quality.md, docs/ecg-event-stitching.md), so their difficulty is partly known.
- The published constants of this kind of detector were chosen by others with MIT-BIH records, maybe these. So "held-out" is weak for MIT-BIH. LUDB is newer and is the better check, but small, 10 s per record, with few ventricular beats.
- All 14 held-out MIT-BIH records are in the upstream beat training or validation list (DS1); 114, 116 and 223 also have excerpts in QTDB, the frame training data. So the model may look better on them than on new records, and may miss few V beats there. This works against the detector in the comparison.

# Input

The same accepted, prepared 10 s windows as the model: EcgWindowPreparer, 5000 samples in mV at 500 Hz, one every 6 s. No state passes between windows. A refused window (gap, clipping, flat, motion, noise) is not read and gives no event. This is not "no beats".

# Detector

Two moving averages, after the published method of Elgendi, rewritten here. Input: one window x. A window with a wrong length or a value that is not finite is an error, never an empty result.

1. Band-pass y: symmetric FIR of 251 taps, the difference of two Hamming-windowed sinc low-passes, each scaled to sum 1. The ends are extended with the first and last value.
2. Energy e = |y| or y squared.
3. Short average: centred over 49 samples (about one QRS). Long average: centred over 305 samples (about one beat). Near the ends the mean is over the samples that exist.
4. Block = maximal run where short average > long average + b x mean(e). Blocks shorter than 49 samples are dropped.
5. Event = sample of the largest |y| in the block, the first one on a tie.
6. Events with |y| below 0.05 mV are dropped.
7. Events are taken in the order of falling |y| (first one on a tie) and kept when at least 100 samples (200 ms) from every kept event.
8. Kept events with |y| below 0.2 x the median |y| of the kept events are dropped.

Event time = window start + sample x 2 ms. It belongs to the window when it is in the owned span.

Configurations, in this order (12): energy squared then absolute; band 8 to 20 Hz then 5 to 15 Hz; b = 0.08, 0.04, 0.12.

**Choice** on the unmixed development records: the largest value of the smallest of (sensitivity, PPV, sensitivity for V beats), pooled; the first in the order when the difference is at most 0.0005. If the choice is clearly poor, one more round of at most 12 configurations or rule changes is allowed, on development data only, and is written down here. Then the configuration is committed and the held-out run is made once, pass or fail on development.

# Baseline

On the same windows, from the stored wave classes of the model (codec_v7_int8, desktop):

- **Raw**: the centre of each run of QRS samples.
- **Merged**: the same events after the 200 ms rule, longest run first (first one on a tie). Without this the detector would gain PPV only because it removes doubles.

# Scoring

- Annotated beats: all beat codes; time floor(sample x 1,000,000,000 / 360). Groups as in docs/ecg-beat-demo.md. LUDB: the QRS peak marks, 2 ms per sample; only the annotated range of a record is scored.
- Per window: all events and all beats of the full 10 s are matched one to one within 150 ms, nearest pairs first, without looking at the group. Then beats (found, missed) and events (right, false) in the owned span are counted.
- Sensitivity = found / beats. PPV = right / events. False events per analysed hour (6 s per accepted window). Also with a limit of 50 ms for matching, reported only.
- Sensitivity for V, N and fusion beats; no PPV per group, since an event has no class.
- Coverage of V and of all beats over all owned spans, with beats in refused windows counted as missed.
- Localization, for matched owned beats: event minus annotation, signed median, 95th percentile of the absolute value and largest, for all, V and N, and for the baseline. A MIT-BIH mark is not an exact peak; LUDB marks the peak. For LUDB also the share of events between the annotated onset and offset.
- Comparison with the merged baseline: beats found by both, by one, by none; false events of the detector more than 150 ms from any model event; of the beats the model misses, how many the detector finds.
- Per record, pooled per set, 95% bootstrap interval over the records of a set (1000 resamples, seed 17).
- Noise: em at 12 and 6 dB (tools/ecg-ai/noise_mix.py, part eval) on the held-out MIT-BIH records.
- Runtime: one window at a time, Python with numpy on this desktop, after 50 windows of warm-up. It says nothing about the tablet.

# Limits

On the held-out primary records, unmixed, unless said otherwise:

- **Q1** sensitivity and PPV at least 0.990 each, pooled.
- **Q2** sensitivity for V beats at least 0.950 pooled, and at least 0.80 in every record with 20 or more counted V beats.
- **Q3** in every record sensitivity and PPV at least 0.95.
- **Q4** lower ends of both bootstrap intervals at least 0.975.
- **Q5** against the merged baseline: sensitivity not lower, and PPV at most 0.005 lower.
- **Q6** 95th percentile of the absolute time error at most 50 ms.
- **Q7** LUDB: sensitivity and PPV at least 0.980 each, 95th percentile of the time error at most 40 ms.
- **Q8** em 12 dB, accepted windows: sensitivity and PPV at least 0.950 each.
- **Q9** 95th percentile of the time per window at most 20 ms.
- **Q10** a second run gives the same file byte for byte; a separate scoring program of the reviewer gives the same counts for every record and set.

A limit that cannot be evaluated has failed. These are engineering limits set by us, not clinical ones. If one fails, the detector is **not approved** as a source of events for anything; it stays an offline tool and the failure is reported. If all pass, it is still not switched on: that would need its own milestone, with a port, a device check and a decision by the user.

# Files and checks

tools/ecg-ai/qrs_detect.py reads prepared windows and writes events.csv, first line `id,window,sample`, all events of the 10 s window. It takes no annotation, model output or record list. tools/ecg-ai/qrs_score.py reads events.csv, the wave classes and the annotations. The SHA256 of events.csv is written down before scoring.

Synthetic checks with known answers: regular beats, both polarities, small narrow beside large wide beats, a tall T wave, a long pause with small noise, a baseline step, flat, noise only, wrong length, NaN, a refused window between two accepted ones, a beat exactly at 2 s and at 8 s.

# Development result and choice (added before any held-out record was opened)

Code 432d0f7, 22 development records, 6098 accepted windows, 45,266 counted beats, 2386 of them V.

| No. | Energy, band, b | Sensitivity | PPV | V sensitivity | Smallest |
|---|---|---|---|---|---|
| 0 | squared, 8 to 20 Hz, 0.08 | 0.9996 | 0.9991 | 0.9954 | 0.9954 |
| 1 | squared, 8 to 20 Hz, 0.04 | 0.9997 | 0.9985 | 0.9971 | 0.9971 |
| 2 | squared, 8 to 20 Hz, 0.12 | 0.9994 | 0.9993 | 0.9925 | 0.9925 |
| 3 | squared, 5 to 15 Hz, 0.08 | 0.9998 | 0.9594 | 0.9996 | 0.9594 |
| 4 | squared, 5 to 15 Hz, 0.04 | 0.9998 | 0.9464 | 0.9996 | 0.9464 |
| 5 | squared, 5 to 15 Hz, 0.12 | 0.9997 | 0.9644 | 0.9987 | 0.9644 |
| 6 | absolute, 8 to 20 Hz, 0.08 | 0.9998 | 0.9890 | 0.9987 | 0.9890 |
| 7 | absolute, 8 to 20 Hz, 0.04 | 0.9998 | 0.9845 | 0.9987 | 0.9845 |
| 8 | absolute, 8 to 20 Hz, 0.12 | 0.9998 | 0.9958 | 0.9987 | 0.9958 |
| 9 | absolute, 5 to 15 Hz, 0.08 | 0.9998 | 0.9215 | 0.9996 | 0.9215 |
| 10 | absolute, 5 to 15 Hz, 0.04 | 0.9998 | 0.9151 | 0.9996 | 0.9151 |
| 11 | absolute, 5 to 15 Hz, 0.12 | 0.9998 | 0.9254 | 0.9996 | 0.9254 |
| | model, raw | 0.9778 | 0.9666 | 0.6014 | |
| | model, merged | 0.9777 | 0.9994 | 0.6014 | |

- By the rule, **configuration 1** is chosen: squared energy, 8 to 20 Hz, b = 0.04. There was no second round. The qrs_detect.py default is now 1.
- The reviewer's separate program gives the same counts for all 22 records and the three methods.
- These values are for choosing only. The same records led to this work, so they are no evidence that the detector works on others.

# Held-out results (added after the run; no rule or limit was changed)

Detector and configuration 2228be2, one run. The hashes of the event files were written down before scoring. **All limits Q1 to Q10 passed.** Read the weak points below before using this for anything.

| Limit | Result | |
|---|---|---|
| Q1 | sensitivity 0.9993 (23,839 of 23,855), PPV 0.9996 (9 false of 23,848); limit 0.990 | pass |
| Q2 | V sensitivity 0.9962 (1829 of 1836), lowest record 203 with 0.979; limits 0.950 and 0.80 | pass |
| Q3 | lowest record 203: sensitivity 0.9940, PPV 0.9966; limit 0.95 | pass |
| Q4 | lower ends 0.9980 and 0.9989; limit 0.975 | pass |
| Q5 | sensitivity 0.9993 against 0.9774, PPV 0.9996 against 0.9996 | pass |
| Q6 | 95% of the time errors within 2.6 ms; limit 50 ms. This hides the V beats, see below | pass |
| Q7 | LUDB 239 of 239 beats, no false event, 95% of the errors within 34 ms; limits 0.980 and 40 ms | pass |
| Q8 | em 12 dB: sensitivity 0.9992, PPV 0.9624; limit 0.950. Worse PPV than the model, see below | pass |
| Q9 | 0.62 ms median, 0.93 ms 95th percentile, 2.4 ms longest per window, 3981 windows; limit 20 ms | pass |
| Q10 | second run byte for byte the same; the reviewer's program: 0 differing counts in all records, methods and noise levels, LUDB too | pass |

| | Primary: detector | Primary: model, merged | Primary: model, raw | Secondary: detector | Secondary: model, merged |
|---|---|---|---|---|---|
| Sensitivity | 0.9993 | 0.9774 | 0.9774 | 0.9999 | 0.9818 |
| 95% interval | 0.9980 to 1.0000 | 0.9526 to 0.9935 | 0.9526 to 0.9935 | 0.9997 to 1.0000 | 0.9534 to 0.9993 |
| PPV | 0.9996 | 0.9996 | 0.9747 | 0.9994 | 0.9995 |
| 95% interval | 0.9989 to 1.0000 | 0.9990 to 1.0000 | 0.9585 to 0.9881 | 0.9989 to 1.0000 | 0.9991 to 1.0000 |
| False events per hour | 1.9 | 1.9 | 126.3 | 2.6 | 2.1 |
| V sensitivity | 0.9962 (1829 of 1836) | 0.7097 (1303 of 1836) | 0.7097 (1303 of 1836) | 0.9990 (974 of 975) | 0.8349 (814 of 975) |
| N sensitivity | 0.9997 | 0.9997 | 0.9997 | 1.0000 | 1.0000 |
| Fusion sensitivity | 1.0000 (30 beats) | 1.0000 (30 beats) | 1.0000 (30 beats) | 1.0000 (338 beats) | 0.9941 (338 beats) |
| Coverage of all beats, refused windows too | 0.9531 | 0.9322 | 0.9322 | 0.9524 | 0.9352 |
| Coverage of V beats, refused windows too | 0.8336 | 0.5939 | 0.5939 | 0.8743 | 0.7307 |
| Time error, N: median / 95% absolute, ms | -0.3 / 2.2 | 0.0 / 12.3 | 0.0 / 12.3 | -0.1 / 2.2 | 0.3 / 7.2 |
| Time error, V: median / 95% absolute, ms | 0.3 / 75.8 | -3.2 / 36.0 | -3.0 / 29.8 | 86.1 / 93.6 | 0.4 / 51.0 |
| Largest time error, ms | 120.0 | 138.2 | 138.2 | 116.2 | 79.1 |
| With a 50 ms limit: sensitivity / PPV | 0.9810 / 0.9813 | 0.9757 / 0.9979 | 0.9762 / 0.9735 | 0.9171 / 0.9166 | 0.9771 / 0.9946 |

Against the merged model events, beats in analysed windows of the primary records:

| | Both | Detector only | Model only | None |
|---|---|---|---|---|
| All | 23307 | 532 | 8 | 8 |
| V | 1300 | 529 | 3 | 4 |

So of the 533 V beats that the model misses there, the detector finds 529. Six of its 9 false events are more than 150 ms from every model event.

| Record | Windows analysed | Found, all | Found, V | V found by the model | False: detector / model | 95% time error, ms | PPV at 12 dB, %: detector / model |
|---|---|---|---|---|---|---|---|
| 101 (sec.) | 298 of 300 | 1846 of 1846 | 0 of 0 | 0 | 2 / 1 | 2 | 83.5 / 89.4 |
| 106 | 267 of 300 | 1782 of 1782 | 409 of 409 | 284 | 0 / 0 | 2 | 93.8 / 98.8 |
| 109 | 286 of 300 | 2398 of 2398 | 37 of 37 | 25 | 0 / 0 | 49 | 100.0 / 100.0 |
| 114 | 298 of 300 | 1860 of 1860 | 43 of 43 | 30 | 0 / 0 | 2 | 89.2 / 86.9 |
| 116 (sec.) | 289 of 300 | 2316 of 2316 | 108 of 108 | 104 | 0 / 0 | 2 | 97.8 / 99.7 |
| 118 (sec.) | 297 of 300 | 2245 of 2245 | 15 of 15 | 13 | 0 / 0 | 2 | 97.2 / 99.9 |
| 119 | 300 of 300 | 1981 of 1981 | 443 of 443 | 198 | 0 / 0 | 75 | 90.7 / 97.8 |
| 203 | 242 of 300 | 2318 of 2332 | 280 of 286 | 198 | 8 / 6 | 36 | 97.9 / 99.1 |
| 205 | 295 of 300 | 2585 of 2586 | 32 of 32 | 12 | 0 / 0 | 2 | 99.9 / 99.9 |
| 208 (sec.) | 267 of 300 | 2622 of 2623 | 851 of 852 | 697 | 3 / 3 | 91 | 99.0 / 99.9 |
| 209 | 300 of 300 | 2997 of 2997 | 1 of 1 | 0 | 0 / 3 | 2 | 100.0 / 99.8 |
| 215 | 300 of 300 | 3353 of 3353 | 164 of 164 | 153 | 0 / 0 | 2 | 100.0 / 100.0 |
| 220 | 300 of 300 | 2041 of 2041 | 0 of 0 | 0 | 0 / 0 | 2 | 90.1 / 96.9 |
| 223 | 292 of 300 | 2524 of 2525 | 420 of 421 | 403 | 1 / 0 | 2 | 99.2 / 100.0 |

Motion noise (em), primary records, accepted windows, 15 minutes per record, another time range than above:

| | Detector: sensitivity | PPV | False per hour | Model, merged: sensitivity | PPV | False per hour |
|---|---|---|---|---|---|---|
| 12 dB | 0.9992 | 0.9624 | 190.1 | 0.9929 | 0.9795 | 101.4 |
| 6 dB | 0.9985 | 0.8975 | 529.4 | 0.9921 | 0.9323 | 334.6 |

LUDB: 37 of 41 records analysed. All 239 events lie between the annotated onset and offset. The model has the same counts there, and a smaller time error (95% within 18.0 ms).

## Answer to the audit

On the development records (not held out) the chosen detector finds 948 of the 951 V beats without a model event, and 411 of the 414 in the 12 primary records of docs/ecg-beat-demo.md; in records 200, 221 and 233 all 820. The held-out counterpart is 529 of 533.

## Signal quality and gaps

| Held-out windows | All | Accepted | MOTION | BASELINE_UNSTABLE | CLIPPED | RANGE_TOO_LARGE |
|---|---|---|---|---|---|---|
| Unmixed | 4200 | 4031 | 140 | 24 | 5 | 0 |
| em 12 dB | 2086 | 1535 | 539 | 12 | 0 | 0 |
| em 6 dB | 2086 | 565 | 1400 | 118 | 0 | 3 |

No held-out window has a gap. So the demo strips, which have one, were run as a check without a score: the two MISSING_SAMPLE windows and the FLAT window of strip A have no events, the 7 accepted windows have 10 to 14 each.

## Weak points

- **The event time is not a peak time, for any beat.** V beats are the worst: 95% of their errors are within 76 ms in the primary and 94 ms in the secondary records (largest 120 and 113 ms). In records 208 and 119 the median for V beats is +87 and +72 ms: the detector seems to mark another deflection of the same beat than the annotators do. N beats can be off too: in record 109 95% are within 49 ms (model 7 ms), largest 59 ms. On LUDB, which marks the peak, 95% are within 34 ms (model 18 ms), the largest error is 92 ms, and 5 of 239 events are more than 50 ms off. Q6 did not show this, because it is pooled and most N beats are within 2 ms. With a 50 ms limit the PPV is below that of the merged model events in both MIT-BIH sets. So the events are good for "a QRS is here", not for intervals or exact timing.
- **Motion noise gives more false events than the model has.** At 12 dB 190 against 101 per hour, and a PPV below 0.90 in records 101 (0.835, model 0.894) and 114 (0.892, model 0.869) and just above it in 119 and 220 (model 0.98 and 0.97). At 6 dB the pooled PPV is 0.898. Q8 is pooled and has no comparison with the model, so it did not show this. The failed motion gate lets these windows through.
- **Refused windows stay empty.** 17% of the V beats of the primary records are in windows without any output or are missed; 5% of all beats.
- The held-out records are not fully blind (section Data): known to us from model scores, and detectors of this kind were developed on this database by others. LUDB is clean but small, and has no labelled V beats in this count.
- One lead, adults, two databases. Runtime is Python on a desktop; nothing was measured on the tablet and no Android code exists.
- The reviewer's program repeats the counts, not the time errors or the bootstrap. It is not in the repository.

## What happened during the run

The scorer stopped on LUDB before any LUDB result, on a record whose only window is refused (empty class file). Fixed in eb916c6 with a test; the detector was not touched and the unmixed MIT-BIH score file stayed byte for byte the same.

## Decision

The detector meets its limits as an **offline comparator**. It is not used by the app, the annotation demo or any count. VPC-like highlighting stays disabled: these events have no onset, offset or class, so they make no region eligible.

A next step, if wanted, needs its own protocol. It should set limits for V beat timing and for noise per record against the model. The records used here have now been seen.

| File | SHA256 |
|---|---|
| events, unmixed | 96b77096c5f485b9a1431353d738674844a68f8ae25d3f858cda80d4a5de180e |
| events, em 12 dB | eee1daa7f3ec6c6a76966fa93fed446636d061db06172d3fe7181b20da7f0f6c |
| events, em 6 dB | fe41279ec4ce72ba368a9b57cb6c8bc9c3018df6a4051c28d93498aa69c70aa7 |
| events, LUDB | 0b69fd447026cb9c4842ddcdadfb873afc8c6f6ec44d2cd2333637bd7b7ff039 |
