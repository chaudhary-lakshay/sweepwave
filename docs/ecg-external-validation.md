# QRS detector on an external database (INCART). Frozen protocol

Status: frozen before any signal or annotation file of this database was downloaded. Results are added later in their own sections; no rule, record or limit is changed afterwards.

Offline research tool only. No app, Kotlin, device, screen, count or label. No training. Not for diagnosis. Words (QRS event, event time, V) as in docs/ecg-qrs-timing-noise.md.

# Database

St Petersburg INCART 12-lead Arrhythmia Database 1.0.0, PhysioNet, doi 10.13026/C2V88N. 75 records of 30 minutes from 32 Holter recordings, 12 leads, 257 Hz, more than 175,000 beat annotations with ventricular and supraventricular types. Open access without login, "Open Data Commons Attribution License v1.0" on https://physionet.org/content/incartdb/1.0.0/ (there is no licence file in the folder). Cite Goldberger et al., Circulation 101(23):e215 (2000).

Source of the files: https://physionet-open.s3.amazonaws.com/incartdb/1.0.0/, PhysioNet's own open-data mirror. SHA256SUMS.txt is taken from physionet.org and every file is checked against it. 40 records with .dat, .atr and .hea are 444,317,171 bytes by the server's list; the limit for this work is 500 MB. Kept outside Git in %USERPROFILE%\SweepWave-datasets\incartdb-1.0.0.

**Marks are not exact.** PhysioNet: an algorithm placed the beat annotations, generally in the middle of the QRS over all 12 leads; the beat annotations were corrected by hand, the positions were not. The merged model event is also the middle of a run, while our detector takes the largest band-passed deflection. So the time comparison favours the model, and a time error here is a distance from a mark, never from an R peak.

Not used:

| Database | Reason |
|---|---|
| MIT-BIH Supraventricular (svdb) | 128 Hz; our window check refuses rates below 250 Hz. Also in the beat training data of the model |
| European ST-T (edb) | In upstream's list of beat data, and 33 excerpts are in QTDB, which trained the wave output. Overlap of the rest is not documented |
| MIT-BIH Arrhythmia, LUDB | All seen before |

# Records

Chosen by patient number and by upstream's split, not by content. What was read before the freeze: the patient list (files-patients-diagnoses.txt), the first lines of record-descriptions.txt (I01 to I06), file sizes, and upstream's own INCART results (sensitivity 0.96 to 0.97, lower for V). No limit below was relaxed because of them.

| Set | Records | Patients | Status |
|---|---|---|---|
| D, development | I01 to I08 | 1 to 4 | only for choosing |
| E1, evaluation | I09 to I22 | 5 to 10 | never seen by us. Upstream's rust/README.md says I09 to I23 were held out from codec training. That is their statement; we could not check it in code |
| E2, evaluation | I25 I27 I29 I33 I35 I38 I40 I42 I44 I47 I49 I51 I54 I57 I59 I62 I65 I68 (first record of each patient) | 12 to 29 | never seen by us, but **in the model's training range**. Independent for the detector only |

I23 is left out because the same patient's I24 was in training. Records I01 to I08 have no documented role upstream. The detector has no training; its settings were chosen on MIT-BIH records only.

Lead II in all records. Lead I to V6 are not read.

Noise: E1 and D also with the electrode motion recording "em" of the MIT-BIH Noise Stress Test Database at 12 and 6 dB: **new ECG, known noise**. The first 900 s of the record get the 900 s of em signal 0 of part dev (D) or part eval (E1), resampled from 360 to 257 Hz. Gain as in noise_mix.py: trimmed mean of the peak-to-peak value within 13 samples of each mark, and the noise RMS of the 360 Hz segment. All records of a set get the same noise, so these results are less certain than the number of records suggests.

# Methods

- Windows: EcgWindowPreparer, unchanged, from 257 Hz. 10 s windows every 6 s, each owns [start + 2 s, start + 8 s). Refused windows give no event.
- Original: qrs_detect.py configuration 1, unchanged.
- Model: merged QRS runs of the pinned INT8 model, as before. Raw runs are reported too.
- Matching one to one within 150 ms, qrs_score.py.
- Beat groups: V = V, E. **S = A, a, J, S**. N = N, L, R, B, e, j, n, r. Fusion, paced and unknown are counted in "all" only. The groups come from the annotation; neither method gives a class here.

# One refined candidate, chosen on development data only

Rejection keeps an event when its strength is at least a x median strength **or** at least k x flank (flank and its exception as in docs/ecg-qrs-timing-noise.md). Reason: N1 removed 45% of the false events but lost small V beats; a small beat in a quiet signal stands out from its flank, a motion artefact usually does not.

| Rule | N7 | N8 | N9 | N10 | N11 | N12 |
|---|---|---|---|---|---|---|
| a | 0.3 | 0.3 | 0.3 | 0.4 | 0.4 | 0.4 |
| k | 4 | 5 | 6 | 4 | 5 | 6 |

Event time: u = centred mean of y squared over 25 samples. Range s - 75 to s + 75, cut at the middle to the neighbours that were kept and at the window ends. M = middle, rounded down, between the first and the last sample of the range where u is at least 0.2 x its largest value there.

| Rule | New time |
|---|---|
| T5 | M |
| T6 | M when it is more than 15 samples (30 ms) from s, else s |
| T7 | M when it is more than 10 samples (20 ms) from s, else s |

Choice, one round, on set A (22 seen MIT-BIH development records, unmixed, 12 and 6 dB) and set D. Differences are against the original and must hold for A and for D separately:

- Rejection allowed: unmixed sensitivity at most 0.001 lower, V and S at most 0.002 lower; at 12 and at 6 dB sensitivity at most 0.005 lower, V and S at most 0.02 lower. (S is not separate on A.) Best: fewest false events per hour, A and D, 12 and 6 dB pooled; the first in the table within 1%. It must be at least 20% below the original, else no rejection is chosen.
- Time allowed (unmixed, no rejection): the 95th percentile of the absolute N error grows by more than 5 ms in no record, sensitivity limits as above, and on D the worst-record V P95, centred, grows by at most 5 ms. Best: smallest worst-record V P95 on A (20 or more V beats); the first within 2 ms. It must be at least 5 ms below the original, else no time rule is chosen.
- The candidate is the chosen rejection with the chosen time rule. If neither is chosen, the evaluation runs for the original and the model only and this is reported as a failure to improve. Groups with no beats do not block.

The choice is committed before the files of E1 and E2 are downloaded.

# Evaluation, once, on E1 and E2

Event files are hashed before scoring. All counts are given per record, per patient group and pooled, for accepted windows and for all owned spans (refused windows count as missed). 95% intervals of sensitivity and PPV come from 1000 resamples of **patients**, seed 17. A per-record group with fewer than 20 beats, or a pooled group with fewer than 50, is "insufficient", not a pass.

Centred error = error minus the median N error of the same record and method.

**Baseline limits** (original detector; the model is shown beside it):

| | Sets | Limit |
|---|---|---|
| B1 | E1, E2 | sensitivity at least 0.990 pooled |
| B2 | E1, E2 | V sensitivity at least 0.950 pooled and at least 0.80 in every record |
| B3 | E1, E2 | S sensitivity at least 0.950 pooled and at least 0.80 in every record |
| B4 | E1, E2 | PPV at least 0.990 pooled and at least 0.950 in every record |
| B5 | E1, E2 | all owned spans: found share at least 0.90 pooled for all beats, 0.80 for V |
| B6 | E1, E2 | centred time, every record: N P95 at most 25 ms; V median within 20 ms and V P95 at most 50 ms |
| B7 | E1 12 dB, 6 dB | false events per hour not above the model |
| B8 | E1 12 dB | PPV in every record at least 0.90 and at most 0.02 below the model |

**Candidate limits** (against the original):

| | Limit |
|---|---|
| K1 | B7 and B8 pass for the candidate (only when a rejection was chosen) |
| K2 | E1 and E2 unmixed, pooled: sensitivity at most 0.001, V and S at most 0.005, PPV at most 0.0005 lower. Every record: sensitivity at most 0.005, V and S at most 0.02 lower |
| K3 | E1 at 12 and 6 dB, pooled: sensitivity at most 0.005, V and S at most 0.02 lower |
| K4 | all owned spans, E1 and E2: found share, all and V, at most 0.005 lower; the same windows |
| K5 | B6 passes for the candidate and N P95 grows by more than 5 ms in no record (only when a time rule was chosen) |

The candidate becomes the default of the offline tool only when every K limit that applies passes. A value that cannot be computed fails, except "insufficient", which is listed and not judged.

A second run must give the same files, and a separate program of the reviewer the same counts and time errors. Model results on E2 are never used as evidence for or against the detector.

# Development result and choice (set D and set A)

Written and committed before any E1 or E2 file was downloaded. Set D is the first ECG from outside MIT-BIH and LUDB that this detector has seen.

| Set D | Windows kept | Method | Sensitivity | V | S | PPV | False per hour |
|---|---|---|---|---|---|---|---|
| unmixed | 1151 of 2392 | original | 0.9981 | 583 of 583 | 106 of 106 | 0.9969 | 15.1 |
| | | N9 | 0.9979 | 583 of 583 | 106 of 106 | 0.9987 | 6.3 |
| | | model | 0.9978 | 565 of 583 | 106 of 106 | 0.9986 | 6.8 |
| 12 dB | 435 of 1192 | original | 0.9989 | 187 of 187 | 47 of 47 | 0.9688 | 154.5 |
| | | N9 | 0.9989 | 187 of 187 | 47 of 47 | 0.9770 | 113.1 |
| | | model | 0.9983 | 183 of 187 | 47 of 47 | 0.9889 | 53.8 |
| 6 dB | 177 of 1192 | original | 0.9986 | 63 of 63 | 16 of 16 | 0.9361 | 318.6 |
| | | N9 | 0.9986 | 63 of 63 | 16 of 16 | 0.9623 | 183.1 |
| | | model | 0.9986 | 62 of 63 | 16 of 16 | 0.9603 | 193.2 |

**Window check:** half of the unmixed windows of D are refused, mostly MOTION. Found share over all owned spans is 0.485 for all beats and 0.410 for V. Limit B5 was frozen at 0.90 and 0.80 and stays there.

Unmixed, per record. Sensitivity and false events as original / N9 / model:

| Record | Patient | Windows kept | N / V / S | Sens. original | Sens. N9 | Sens. model | False |
|---|---|---|---|---|---|---|---|
| 01 | 1 | 43/299 | 358/39/0 | 0.9975 | 0.9975 | 0.9975 | 2 / 2 / 1 |
| 02 | 1 | 243/299 | 1929/196/0 | 0.9995 | 0.9995 | 0.9991 | 1 / 1 / 3 |
| 03 | 2 | 7/299 | 39/21/0 | 1.0000 | 1.0000 | 1.0000 | 1 / 1 / 0 |
| 04 | 2 | 75/299 | 413/70/4 | 0.9959 | 0.9959 | 1.0000 | 0 / 0 / 4 |
| 05 | 2 | 17/299 | 41/102/0 | 0.9021 | 0.8881 | 0.9860 | 0 / 0 / 1 |
| 06 | 3 | 268/299 | 2180/7/41 | 1.0000 | 1.0000 | 0.9996 | 0 / 0 / 0 |
| 07 | 3 | 267/299 | 2344/1/61 | 1.0000 | 1.0000 | 1.0000 | 0 / 0 / 0 |
| 08 | 4 | 231/299 | 1410/147/0 | 1.0000 | 1.0000 | 0.9904 | 25 / 8 / 4 |

Rejection. False events per hour, A and D at 12 and 6 dB pooled:

| Rule | False per hour | Allowed |
|---|---|---|
| original | 413.0 | |
| N7 | 370.0 | yes |
| N8 | 332.8 | yes |
| **N9** | **300.1** (27% lower) | yes, **chosen** |
| N10 | 356.1 | yes |
| N11 | 306.0 | no: V on A 0.0038 lower unmixed, 0.0245 lower at 6 dB |
| N12 | 258.0 | no: V lower by 0.0050 on A and 0.0034 on D unmixed, 0.0266 on A at 6 dB |

Time. Worst-record V P95 on A is 47.8 ms for the original and 44.6 ms for T5, T6 and T7. That is 3.2 ms better, less than the 5 ms asked for, and the N P95 grows by 33.7 ms in record 222 and by up to 28.2 ms in D. **No time rule is chosen.**

**Candidate: N9 with the original event time.** K5 does not apply. K1 to K4 apply.

# Evaluation result

One run with the code of commit 1c07adc. All 120 record files match the SHA-256 list; the folder is 444,334,000 bytes. Event files were hashed before scoring.

**Nothing is adopted. Candidate N9 fails K1, K2 and K4 on E1, so the offline tool keeps the original detector. The original itself fails six of its eight baseline limits** (B2, B4, B5, B6, B7, B8; only B1 and B3 pass).

Kept windows, pooled. In brackets the 95% interval over patients:

| Set | Method | Sensitivity | V | S | PPV | False per hour |
|---|---|---|---|---|---|---|
| E1 unmixed | original | 0.9967 (0.992 to 1.000) | 0.9303 (1108/1191) | 1.0000 (404/404) | 0.9944 (0.985 to 1.000) | 27.3 |
|  | N9 | 0.9957 (0.990 to 1.000) | 0.9110 (1085/1191) | 1.0000 (404/404) | 0.9946 (0.985 to 1.000) | 26.5 |
|  | model | 0.9959 (0.988 to 1.000) | 0.9177 (1093/1191) | 0.9950 (402/404) | 0.9916 (0.980 to 1.000) | 41.1 |
| E1 12 dB | original | 0.9985 (0.997 to 1.000) | 0.9737 (481/494) | 1.0000 (173/173) | 0.9506 (0.928 to 0.973) | 244.5 |
|  | N9 | 0.9978 (0.995 to 1.000) | 0.9595 (474/494) | 1.0000 (173/173) | 0.9619 (0.945 to 0.978) | 186.0 |
|  | model | 0.9955 (0.987 to 0.999) | 0.9190 (454/494) | 1.0000 (173/173) | 0.9695 (0.959 to 0.982) | 147.4 |
| E1 6 dB | original | 0.9984 (0.995 to 1.000) | 0.9872 (231/234) | 1.0000 (117/117) | 0.8705 (0.832 to 0.923) | 673.7 |
|  | N9 | 0.9974 (0.994 to 1.000) | 0.9701 (227/234) | 1.0000 (117/117) | 0.9096 (0.877 to 0.942) | 449.5 |
|  | model | 0.9932 (0.978 to 0.999) | 0.9017 (211/234) | 1.0000 (117/117) | 0.9152 (0.893 to 0.948) | 417.4 |
| E2 unmixed | original | 0.9995 (0.999 to 1.000) | 0.9976 (4939/4951) | 0.9984 (610/611) | 0.9971 (0.993 to 0.999) | 14.1 |
|  | N9 | 0.9993 (0.999 to 1.000) | 0.9968 (4935/4951) | 0.9984 (610/611) | 0.9979 (0.994 to 1.000) | 10.5 |
|  | model | 0.9878 (0.981 to 0.994) | 0.9204 (4557/4951) | 0.9984 (610/611) | 0.9979 (0.996 to 1.000) | 10.3 |

Model rows of E2 are on records from the model's own training range and prove nothing about the model.

All owned spans; a refused window counts as missed:

| Set | Windows kept | Original: all / V / S | N9 | Model |
|---|---|---|---|---|
| E1 unmixed | 3165 of 4186 (76%) | 0.747 / 0.562 / 0.993 | 0.746 / 0.550 / 0.993 | 0.746 / 0.554 / 0.988 |
| E1 12 dB | 1303 of 2086 (62%) | 0.612 / 0.481 / 0.940 | 0.611 / 0.474 / 0.940 | 0.610 / 0.454 / 0.940 |
| E1 6 dB | 562 of 2086 (27%) | 0.254 / 0.231 / 0.636 | 0.254 / 0.227 / 0.636 | 0.253 / 0.211 / 0.636 |
| E2 unmixed | 4126 of 5382 (77%) | 0.741 / 0.685 / 0.973 | 0.741 / 0.685 / 0.973 | 0.733 / 0.632 / 0.973 |

Distance from the annotation mark in ms, pooled. Raw is median / P95 of the absolute value; centred is after removing each record's median N error:

| Set | Method | N raw | N centred P95 | V raw | V centred median / P95 | S centred median / P95 |
|---|---|---|---|---|---|---|
| E1 unmixed | original | 1.3 / 11.0 | 5.2 | 15.1 / 83.6 | 10.3 / 81.5 | 1.1 / 4.4 |
| E1 unmixed | model | 1.4 / 11.5 | 8.6 | 6.6 / 29.0 | 3.8 / 28.6 | 0.0 / 7.8 |
| E1 12 dB | original | 1.0 / 9.2 | 4.2 | 14.6 / 80.3 | 9.0 / 77.3 | 0.9 / 3.9 |
| E1 12 dB | model | 3.1 / 16.8 | 12.0 | 3.2 / 28.7 | -2.1 / 30.3 | -0.5 / 10.9 |
| E1 6 dB | original | 1.4 / 9.1 | 4.3 | 14.8 / 78.8 | 9.5 / 76.6 | 0.7 / 4.0 |
| E1 6 dB | model | 4.6 / 21.2 | 16.4 | 5.1 / 33.0 | -1.2 / 31.7 | -0.7 / 15.1 |
| E2 unmixed | original | -3.3 / 21.7 | 6.0 | 18.5 / 66.3 | 21.6 / 63.7 | -0.4 / 4.8 |
| E2 unmixed | model | -0.7 / 9.2 | 7.4 | 0.0 / 22.5 | 0.5 / 22.8 | -1.1 / 8.0 |

## Baseline limits

| | E1 | E2 |
|---|---|---|
| B1 sensitivity | pass, 0.9967 | pass, 0.9995 |
| B2 V | **fail**, 0.9303 pooled; I20 0.704, I22 0.735 | pass, 0.9976 |
| B3 S | pass, 404 of 404 | pass, 610 of 611 |
| B4 PPV | **fail**, pooled 0.9944 is enough, I11 has 0.9425 | pass, 0.9971 |
| B5 found share | **fail**, 0.747 all, 0.562 V | **fail**, 0.741 all, 0.685 V |
| B6 time | **fail**, I16 I17 (N), I18 I19 I20 I22 (V) | **fail**, I40 I47 (N), I27 I38 I40 I44 I47 I49 I51 I65 I68 (V) |
| B7 false per hour | **fail**, 12 dB 244.5 against 147.4; 6 dB 673.7 against 417.4 | |
| B8 PPV at 12 dB | **fail**, I11 I13 I14 I16 I17 I19 | |

"Insufficient" and so not judged per record: V in I09 I11 I12 I15 I16 I17 I21 I25 I33 I54 I57 I59. S has 20 or more beats only in I20, I21, I22 and I33, so nearly all S evidence is from 2 patients.

## Candidate limits

| | Result |
|---|---|
| K1 | **fail**: 186.0 false per hour at 12 dB and 449.5 at 6 dB, both above the model; PPV in I13 I16 I17 I19 |
| K2 | **fail** on E1: V 0.0193 lower pooled (limit 0.005), I22 0.0919 and I20 0.0556 lower; all beats 0.0055 lower in I22. Pass on E2 |
| K3 | pass |
| K4 | **fail** on E1: found share of V 0.0117 lower. Pass on E2 |
| K5 | does not apply |

N9 did remove 24% (12 dB) and 33% (6 dB) of the false events per hour, similar to development data. It also removed 23 of the 1108 V beats that were found. On the development sets its V loss was within the limits (none on D, 0.0017 on A unmixed).

## Per record

Time in ms, original detector, centred. V time only with 20 or more V beats. E1:

| Record | Patient | Windows | N/V/S | Sensitivity: original / N9 / model | V sensitivity | False events | PPV original | Found share, all spans | N P95 | V median / P95 |
|---|---|---|---|---|---|---|---|---|---|---|
| I09 | 5 | 166/299 | 1692/15/0 | 1.0000 / 1.0000 / 0.9994 | 1.000 / 1.000 / 0.933 | 1 / 1 / 2 | 0.9994 | 0.571 | 5 | – |
| I10 | 5 | 116/299 | 1392/35/0 | 0.9986 / 0.9979 / 1.0000 | 1.000 / 1.000 / 1.000 | 0 / 0 / 0 | 1.0000 | 0.388 | 7 | 13 / 18 |
| I11 | 5 | 299/299 | 2095/4/0 | 1.0000 / 1.0000 / 0.9995 | 1.000 / 1.000 / 0.750 | 128 / 125 / 166 | 0.9425 | 1.000 | 4 | – |
| I12 | 6 | 298/299 | 2779/5/1 | 0.9996 / 0.9996 / 0.9989 | 0.800 / 0.800 / 0.400 | 0 / 0 / 0 | 1.0000 | 0.995 | 6 | – |
| I13 | 6 | 299/299 | 1787/229/0 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 0 / 0 / 0 | 1.0000 | 1.000 | 4 | 11 / 16 |
| I14 | 6 | 296/299 | 1773/64/0 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 0 / 0 / 0 | 1.0000 | 0.988 | 4 | 10 / 13 |
| I15 | 7 | 289/299 | 2535/3/0 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 1 / 1 / 3 | 0.9996 | 0.966 | 4 | – |
| I16 | 8 | 190/299 | 943/0/0 | 1.0000 / 1.0000 / 1.0000 | – / – / – | 2 / 2 / 0 | 0.9979 | 0.622 | 58 | – |
| I17 | 8 | 68/299 | 357/9/0 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 4 / 4 / 0 | 0.9892 | 0.219 | 32 | – |
| I18 | 9 | 123/299 | 1012/164/0 | 0.9983 / 0.9983 / 0.9900 | 0.994 / 0.994 / 0.933 | 2 / 2 / 3 | 0.9983 | 0.390 | 5 | 77 / 84 |
| I19 | 9 | 135/299 | 579/362/0 | 1.0000 / 1.0000 / 0.9394 | 1.000 / 1.000 / 0.843 | 0 / 0 / 1 | 1.0000 | 0.458 | 3 | -8 / 78 |
| I20 | 10 | 294/299 | 2309/108/175 | 0.9877 / 0.9853 / 0.9969 | 0.704 / 0.648 / 0.963 | 3 / 3 / 11 | 0.9988 | 0.969 | 4 | 15 / 51 |
| I21 | 10 | 293/299 | 2019/8/104 | 1.0000 / 1.0000 / 0.9981 | 1.000 / 1.000 / 0.750 | 2 / 1 / 24 | 0.9991 | 0.979 | 3 | – |
| I22 | 10 | 299/299 | 2805/185/124 | 0.9843 / 0.9788 / 0.9939 | 0.735 / 0.643 / 0.897 | 1 / 1 / 7 | 0.9997 | 0.984 | 4 | 13 / 55 |

E2:

| Record | Patient | Windows | N/V/S | Sensitivity: original / N9 / model | V sensitivity | False events | PPV original | Found share, all spans | N P95 | V median / P95 |
|---|---|---|---|---|---|---|---|---|---|---|
| I25 | 12 | 230/299 | 1304/0/1 | 1.0000 / 1.0000 / 1.0000 | – / – / – | 20 / 5 / 1 | 0.9849 | 0.764 | 3 | – |
| I27 | 13 | 281/299 | 1770/667/0 | 1.0000 / 1.0000 / 0.9631 | 1.000 / 1.000 / 0.867 | 0 / 0 / 0 | 1.0000 | 0.938 | 6 | 34 / 40 |
| I29 | 14 | 238/299 | 1370/629/0 | 0.9950 / 0.9950 / 0.9695 | 0.986 / 0.986 / 0.903 | 13 / 10 / 11 | 0.9935 | 0.761 | 8 | -2 / 20 |
| I33 | 15 | 298/299 | 1235/1/586 | 0.9989 / 0.9989 / 0.9995 | 0.000 / 0.000 / 1.000 | 3 / 1 / 0 | 0.9984 | 0.995 | 3 | – |
| I35 | 16 | 225/299 | 2350/361/0 | 1.0000 / 1.0000 / 0.9798 | 1.000 / 1.000 / 0.848 | 0 / 0 / 0 | 1.0000 | 0.744 | 6 | 17 / 24 |
| I38 | 17 | 204/299 | 1497/338/0 | 0.9995 / 0.9995 / 0.9700 | 0.997 / 0.997 / 0.837 | 0 / 0 / 0 | 1.0000 | 0.682 | 4 | 22 / 32 |
| I40 | 18 | 81/299 | 613/68/1 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 2 / 1 / 0 | 0.9971 | 0.257 | 31 | -21 / 25 |
| I42 | 19 | 229/299 | 1185/1085/0 | 0.9996 / 0.9996 / 0.9693 | 0.999 / 0.999 / 0.935 | 0 / 0 / 0 | 1.0000 | 0.734 | 4 | 18 / 25 |
| I44 | 20 | 235/299 | 1423/531/8 | 1.0000 / 1.0000 / 0.9980 | 1.000 / 1.000 / 0.992 | 0 / 0 / 0 | 1.0000 | 0.789 | 4 | 26 / 30 |
| I47 | 21 | 231/299 | 1429/70/1 | 1.0000 / 1.0000 / 0.9960 | 1.000 / 1.000 / 0.914 | 2 / 2 / 1 | 0.9987 | 0.771 | 32 | 35 / 38 |
| I49 | 22 | 299/299 | 2113/27/0 | 1.0000 / 1.0000 / 1.0000 | 1.000 / 1.000 / 1.000 | 0 / 0 / 19 | 1.0000 | 1.000 | 3 | -49 / 55 |
| I51 | 23 | 237/299 | 1427/606/2 | 1.0000 / 1.0000 / 0.9931 | 1.000 / 1.000 / 0.977 | 0 / 0 / 0 | 1.0000 | 0.735 | 7 | 58 / 67 |
| I54 | 24 | 232/299 | 1765/19/1 | 0.9994 / 0.9978 / 0.9950 | 1.000 / 0.842 / 1.000 | 53 / 50 / 31 | 0.9712 | 0.758 | 7 | – |
| I57 | 25 | 266/299 | 2505/16/1 | 0.9988 / 0.9988 / 0.9960 | 1.000 / 1.000 / 0.375 | 1 / 1 / 0 | 0.9996 | 0.881 | 8 | – |
| I59 | 26 | 269/299 | 1841/18/0 | 1.0000 / 1.0000 / 0.9968 | 1.000 / 1.000 / 0.722 | 0 / 0 / 6 | 1.0000 | 0.868 | 6 | – |
| I62 | 27 | 206/299 | 1234/173/5 | 1.0000 / 0.9993 / 0.9936 | 1.000 / 0.994 / 0.948 | 1 / 1 / 0 | 0.9993 | 0.626 | 4 | 3 / 27 |
| I65 | 28 | 257/299 | 1913/295/4 | 1.0000 / 1.0000 / 0.9928 | 1.000 / 1.000 / 0.949 | 1 / 1 / 2 | 0.9995 | 0.834 | 4 | 62 / 72 |
| I68 | 29 | 108/299 | 887/47/1 | 1.0000 / 1.0000 / 0.9989 | 1.000 / 1.000 / 0.979 | 1 / 0 / 0 | 0.9989 | 0.355 | 7 | -24 / 29 |

E1 with noise, windows kept and PPV as original / N9 / model:

| Record | Kept, 12 dB | PPV 12 dB | Kept, 6 dB | PPV 6 dB |
|---|---|---|---|---|
| I09 | 30 | 0.987 / 0.987 / 0.997 | 2 | 0.850 / 0.850 / 1.000 |
| I10 | 38 | 1.000 / 1.000 / 1.000 | 10 | 0.992 / 0.992 / 1.000 |
| I11 | 115 | 0.878 / 0.919 / 0.915 | 38 | 0.814 / 0.840 / 0.863 |
| I12 | 148 | 0.994 / 0.995 / 0.996 | 73 | 0.972 / 0.979 / 0.990 |
| I13 | 142 | 0.900 / 0.925 / 0.966 | 69 | 0.800 / 0.855 / 0.880 |
| I14 | 146 | 0.886 / 0.909 / 0.916 | 86 | 0.736 / 0.826 / 0.818 |
| I15 | 139 | 0.997 / 0.998 / 0.998 | 55 | 0.988 / 0.990 / 0.988 |
| I16 | 36 | 0.921 / 0.921 / 1.000 | 4 | 0.760 / 0.760 / 0.950 |
| I17 | 6 | 0.923 / 0.923 / 1.000 | 3 | 1.000 / 1.000 / 1.000 |
| I18 | 31 | 0.994 / 0.997 / 0.997 | 6 | 0.984 / 0.984 / 0.984 |
| I19 | 61 | 0.866 / 0.898 / 0.922 | 31 | 0.783 / 0.818 / 0.844 |
| I20 | 132 | 0.975 / 0.979 / 0.979 | 60 | 0.866 / 0.934 / 0.903 |
| I21 | 138 | 0.931 / 0.939 / 0.941 | 73 | 0.840 / 0.881 / 0.890 |
| I22 | 141 | 0.996 / 0.997 / 0.996 | 52 | 0.987 / 0.990 / 0.985 |

E1 per patient, unmixed, original / N9 / model. In E2 every patient is one record:

| Patient | Records | Sensitivity | V | PPV |
|---|---|---|---|---|
| 5 | 3 | 0.9996 / 0.9994 / 0.9996 | 1.0000 / 1.0000 / 0.9630 | 0.9759 / 0.9765 / 0.9689 |
| 6 | 3 | 0.9998 / 0.9998 / 0.9995 | 0.9966 / 0.9966 / 0.9899 | 1.0000 / 1.0000 / 1.0000 |
| 7 | 1 | 1.0000 / 1.0000 / 1.0000 | 1.0000 / 1.0000 / 1.0000 | 0.9996 / 0.9996 / 0.9988 |
| 8 | 2 | 1.0000 / 1.0000 / 1.0000 | 1.0000 / 1.0000 / 1.0000 | 0.9954 / 0.9954 / 1.0000 |
| 9 | 2 | 0.9991 / 0.9991 / 0.9678 | 0.9981 / 0.9981 / 0.8707 | 0.9991 / 0.9991 / 0.9981 |
| 10 | 3 | 0.9897 / 0.9867 / 0.9960 | 0.7309 / 0.6545 / 0.9169 | 0.9992 / 0.9994 / 0.9946 |

## What failed, described after the run

Nothing was changed because of this. Causes were not tested.

- **Missed V beats:** 81 of the 83 missed V beats of E1 are in I20 and I22, both of patient 10. Each comes 354 to 498 ms after the previous beat, and for almost all of them the detector has no event nearby (median distance about 0.4 s). The model finds 72 of the 83. Together the two methods miss 11 of 1191. In patient 9 and in most of E2 it is the other way round: the model misses V beats that the detector finds.
- **Events without a mark:** 128 of the 144 false events of E1 are in I11, and the model has 166 there. They lie about 0.49 s after a beat, in gaps of about 0.89 s, where the median beat interval is 0.78 s. For most of them the gap is too short for one unmarked normal beat, but a quarter of the gaps are 1.1 to 1.7 s. Whether they are artefact, T waves or unmarked beats is not decided.
- **Window check:** it refuses 24% of E1 and 23% of E2, mostly for motion and baseline, and with them 40% of the V beats of E1 and 31% of E2. This is the largest loss by far and no detector change can repair it. Good numbers in kept windows are numbers on chosen windows.
- **V time:** the detector takes the largest deflection, the mark is the middle over 12 leads. In I18, I49, I51 and I65 the centred V median is 49 to 77 ms away. Part of this is definition, so it is no proof of a wrong time, but the time limit is not met.

## Checks

- A second complete run, from export to scores, gave the same bytes for event files, windows, classes and scores, and the same limit verdicts.
- The reviewer's separate program agreed on all eight score files (7920 checks, no difference), and on four development files.

SHA-256 of the event files:

```
6124bc6ee413968a908eefea1c1f01121d73504521543138004a8b5a4006deea  ev_e1_none_cand.csv
9bcb7be2c8780c479b82be16c51ce9d099a831af38f032dcb4efd9d168b7c50a  ev_e1_none_orig.csv
5f8d7b59295f8eba5b77fb0fbf714975dc5ef9b540ece193fc1f21e1c8b03d3c  ev_e1_p06_cand.csv
93d2492f684a55b887e717d47c374b30375ec5fe276b38d5e12c5e7ca56a7007  ev_e1_p06_orig.csv
8c7e94d61381d422ce733f6f36f9beff1b4611fe078fd926e7369f0a44403544  ev_e1_p12_cand.csv
e9281c3a3c76035eec8a81041f686623c81a4a550b0196b605444b58f9f2215f  ev_e1_p12_orig.csv
84e71d2d4d1ba611bc22b14e0af913ff9b8b2bbfff44f0800551e9bff8ece478  ev_e2_none_cand.csv
8a9813fb1efa9fe320295864c2f8b464031b42aacfe9f6dbc821f669d4cb9e33  ev_e2_none_orig.csv
```

## Reproduce

`$d` is the dataset folder, `$n` the nstdb folder. Example for E1 at 12 dB; without noise leave out `--noise-dir` and `--snr`.

```powershell
& $py -B tools\ecg-ai\incart_score.py export --data $d --set e1 --out in --noise-dir $n --snr 12
.\gradlew.bat --offline -q :ecg-native:ecgDemoBench --args="prepare <abs>\in <abs>\prepared"
& $py -B tools\ecg-ai\ludb_score.py infer --prepared prepared --out classes --model $model
& $py -B tools\ecg-ai\qrs_refine.py run --prepared prepared --out cand.csv --n N9 --t T0
& $py -B tools\ecg-ai\incart_score.py score --set e1 --data $d --prepared prepared --classes classes --events cand.csv --snr 12 --out e1_p12_cand.json
& $py -B tools\ecg-ai\incart_score.py limits --dir . --rejection yes --time no --out limits.json
```

E1 and E2 are now seen. A new rule needs new evaluation records.

# What this cannot show

- Ambulatory Holter ECG of 32 people in one clinic, one lead. Not our device, not motion on our device.
- E1 has 6 patients. Several records of one patient are not independent.
- Nothing about beat types, arrhythmias or diagnosis.
