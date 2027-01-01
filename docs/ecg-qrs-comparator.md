# Independent QRS detector as an offline comparator: audit and frozen protocol

Status: frozen by the commit that adds this file, before any detector or scorer code exists. Results are added later in their own section. No rule, record or limit changes after that.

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
