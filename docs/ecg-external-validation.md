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

# What this cannot show

- Ambulatory Holter ECG of 32 people in one clinic, one lead. Not our device, not motion on our device.
- E1 has 6 patients. Several records of one patient are not independent.
- Nothing about beat types, arrhythmias or diagnosis.
