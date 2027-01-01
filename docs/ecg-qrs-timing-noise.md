# QRS comparator: event time of ventricular beats and false events in motion noise. Frozen protocol

Status: frozen by the commit that adds this file, before any code or experiment of this milestone. Results are added later in their own sections. No rule, record or limit changes after that.

Offline research tool only, as in docs/ecg-qrs-comparator.md. No app, Kotlin, device, screen, count or label. Not for diagnosis.

# Words

- **QRS event**: the detector says "a QRS is here". It has one time and nothing else.
- **Event time**: a place on the QRS chosen by a rule. It is compared with the mark in the annotation file. MIT-BIH marks are not exact peaks; LUDB marks the peak. So an event time is never called an R peak, also when it is close to the mark.
- **V** is a label in the MIT-BIH annotation. It is used only to group the errors. The detector gives no class, and nothing here says PVC or PAC.
- **Wide QRS** (LUDB): annotated onset to offset at least 120 ms. It is a width, not a class.

# What is known before the freeze

From docs/ecg-qrs-comparator.md: V event times are up to about 90 ms off in records 208 and 119, N beats 49 ms in 109; at 12 dB motion noise the detector has 190 false events per hour, the merged model 101.

Read for this protocol from the stored development scores (original detector): median V error by record 219 +36 ms, 221 +36 ms, 233 -37 ms, 105, 200, 210, 213, 214 and 228 within 5 ms; 95% of the absolute V error between 37 and 48 ms in all but 105 (3 ms). N beats: 95% within 2 ms, but 37 ms in 111 and 27 ms in 117. So a shift to another deflection also exists in the development records, but it is smaller than in 208 and 119.

Read from the LUDB list (ludb.csv), not from signals: of the 159 unused records, 7 have ventricular extrasystoles (38, 45, 83, 105, 106, 110, 125) and 5 a pacemaker (8, 45, 90, 104, 111).

# Data and what it can show

| Set | Use | Status |
|---|---|---|
| A: the 22 development records, unmixed and with em 12 and 6 dB (part dev) | the only data for choosing | seen |
| B: the 14 former held-out records, unmixed and with em 12 and 6 dB (part eval) | one final run | **seen, exploratory**. Their failures are the reason for this work |
| C: the 159 LUDB records outside the 41, lead II, unmixed | one final run | **independent of our work**: no signal, mark or score of them was ever read by us |
| D: set C with em 12 dB | one final run | new ECG, but noise that was heard before |

- No local data is independent for the timing of V beats: LUDB has no beat labels. Results on V beats are exploratory, whatever they are.
- There is one recording of motion noise. In A and B all records get the same 15 minutes of it, so the same artefacts repeat and a bootstrap over records would make the result look more certain than it is. None is given for noise.
- The 159 records are in the upstream training data of the model. This helps the model in every comparison on C and D.
- The 5 paced records of C and D are reported apart and do not count for limits. That leaves 154.
- Nothing is downloaded.

# Methods

Original: qrs_detect.py, configuration 1, unchanged. Two stages come after it, each can be off. They see only the window, never the model, the annotation or the record name. No window is refused more or less than before.

y is the band-passed window and m(s) the median of x over s - 150 to s + 150. x5 is the centred mean of x over 5 samples. Ranges stop at the window ends.

**Stage 1, rejection** only drops events. The strength of an event is |y| at its time; the median strength is over the events of the original detector in the window.

| No. | Keep an event when |
|---|---|
| N0 | always (off) |
| N1 | strength at least 0.3 x median strength |
| N2 | strength at least 0.4 x median strength |
| N3 | strength at least 3 x flank |
| N4 | strength at least 4 x flank |
| N5 | strength at least 5 x flank |
| N6 | N1 and N3 |

flank = root mean square of y over the samples 60 to 125 away from the event on both sides, without samples within 50 of any other event of the original detector. Fewer than 30 samples left: the event is kept. Idea: in a burst of motion the signal around an event is also large.

**Stage 2, event time** only moves events that were kept. The search range of an event is s - 60 to s + 60 (120 ms), cut at the middle between it and its neighbours that were kept (each sample belongs to one event only, the middle one to the earlier).

| No. | New time |
|---|---|
| T0 | unchanged (off) |
| T1 | largest abs(x5 - m) in the range |
| T2 | first local maximum of abs(y) that is at least half of the largest abs(y) in the range |
| T3 | largest x5 - m when it is positive and at least half of the largest abs(x5 - m) in the range, else as T1 |
| T4 | first local maximum of abs(x5 - m) that is at least half of the largest in the range |

The first sample wins a tie. A local maximum is not smaller than the sample before and larger than the sample after; at the ends of the range only the inner neighbour counts. T3 is the habit of marking an upright R wave.

# Choice, on set A only, one round

- **Rejection**: a candidate is allowed when, against the original, unmixed sensitivity falls by at most 0.001 and V sensitivity by at most 0.002, and at 12 and at 6 dB sensitivity by at most 0.005 and V sensitivity by at most 0.02 (all pooled). Among the allowed the one with the fewest false events per hour, 12 and 6 dB pooled; the first in the table within 1% of it.
- **Time**: with N0, unmixed. Allowed when in no record the 95th percentile of the N error grows by more than 5 ms, and the sensitivity limits above hold. Among the allowed the one with the smallest worst-record 95th percentile of the absolute V error (records with 20 or more V beats); the first in the table within 2 ms of it.
- If only N0 or T0 is left, or wins, that stage is not changed and this is reported as a failure to improve. There is no second round.

# Final run, once, on B, C and D

Four event files per set: original, rejection only, time only, both. Hashes written down before scoring. Matching, owned span, merged model baseline and counts as in docs/ecg-qrs-comparator.md, on the same windows. Everything is reported per record for B.

Set D: LUDB record number i of the 159 (from 0, by number) gets 10 s of em signal 0, part eval, resampled to 500 Hz with resample_windowed_sinc, from sample floor(i x 445000 / 158) of the 450,000 on, its mean removed. Gain as in noise_mix.py for 12 dB: trimmed mean QRS amplitude of the record (within 50 ms of each mark), noise RMS of the whole 900 s.

Limits. P95 = nearest-rank 95th percentile of the absolute time error. "Model" = merged model events.

**Time** (file "time only"):
- **T-a** (B, exploratory) in each of the 10 records with 20 or more V beats (106, 109, 114, 116, 119, 203, 205, 208, 215, 223): V median within 20 ms and V P95 at most 50 ms.
- **T-b** (B, exploratory) in every record: N P95 at most 25 ms.
- **T-c** (C, independent) all beats: P95 at most 25 ms and at most 2% of the matched events more than 50 ms off.
- **T-d** (C, independent) wide QRS, at least 20 beats: P95 at most 50 ms.

**Motion** (file "rejection only"):
- **M-a** (B, exploratory) pooled over 14 records: false events per hour not above the model at 12 dB and at 6 dB.
- **M-b** (B, exploratory) at 12 dB in every record: PPV at least 0.90 and at most 0.02 below the model.
- **M-c** (D, new ECG, known noise): false events per hour not above the model.

**Guardrails** (each stage file against the original):
- **G-a** (B unmixed) pooled: sensitivity at most 0.001 lower, V sensitivity at most 0.005 lower, PPV at most 0.0005 lower. In every record: sensitivity at most 0.005 lower, V sensitivity (20 or more) at most 0.02 lower.
- **G-b** (B at 12 and 6 dB) pooled: sensitivity at most 0.005 lower, V sensitivity at most 0.02 lower.
- **G-c** coverage over all owned spans, refused windows counted as missed (B unmixed), all and V: at most 0.005 lower. Accepted and refused windows are exactly the same.
- **G-d** (C) sensitivity and PPV at least 0.980.
- **G-e** original file of B unmixed has the known hash 96b77096...; a second run gives the same files; the reviewer's separate program finds the same counts and the same time errors; detector with both stages at most 20 ms per window (95th percentile).

A value that cannot be computed has failed. **The time stage is adopted** in the offline comparator when T-a to T-d and its guardrails all pass, **the rejection stage** when M-a to M-c and its guardrails all pass. Otherwise the stage stays off by default and the failure is reported. Adopted means: the default of the offline tool. Nothing else uses it.

Also reported without a limit: V P95 and median for the model; errors with both stages; the share of events over 50 ms; the 7 records with ventricular extrasystoles and the 5 paced ones; false events that the rejection removes and true events it costs.

# Code and checks

tools/ecg-ai/qrs_refine.py (stages) and qrs_refine_score.py (scorer); qrs_detect.py and qrs_score.py keep their behaviour. Synthetic checks with known answers: wide biphasic beat in both polarities, small beat beside a large one, burst of noise, event near the window ends, two events 200 ms apart, order after moving, both stages off gives the original list.

# Result on the development records (set A, before the final run)

Code 7fcb19e (stages) and 2455dcf (scorer). Both stages off gives the original event file byte for byte.

**Rejection: N3 is chosen.** It was the only allowed candidate besides the original.

| | False per hour, 12 and 6 dB together | Unmixed: sensitivity / V | 12 dB: PPV / V sensitivity | 6 dB: PPV / V sensitivity | Allowed |
|---|---|---|---|---|---|
| N0 | 448.7 | 0.9997 / 0.9971 | 0.929 / 0.996 | 0.863 / 0.994 | yes |
| N1 | 246.4 | 0.9991 / 0.9874 | 0.965 / 0.991 | 0.910 / 0.992 | no: V unmixed |
| N2 | 142.7 | 0.9974 / 0.9619 | 0.980 / 0.962 | 0.944 / 0.963 | no: four reasons |
| **N3** | 423.3 | 0.9997 / 0.9966 | 0.932 / 0.993 | 0.872 / 0.980 | **yes** |
| N4 | 368.9 | 0.9993 / 0.9929 | 0.938 / 0.977 | 0.891 / 0.949 | no: V |
| N5 | 301.7 | 0.9978 / 0.9711 | 0.945 / 0.944 | 0.915 / 0.906 | no: six reasons |
| N6 | 236.3 | 0.9991 / 0.9874 | 0.966 / 0.989 | 0.913 / 0.980 | no: V unmixed |
| Model, merged | 210.1 | 0.9777 / 0.6014 | 0.970 / 0.876 | 0.920 / 0.928 | |

N3 removes only 6% of the false events. The model has 133.7 per hour at 12 dB and 377.2 at 6 dB; N3 has 324.2 and 640.2. So M-a is not expected to pass. The rules that remove more also remove small V beats.

**Event time: the original (T0) stays. The stage failed to improve.**

| | Worst record: 95% of the V error, ms | Allowed |
|---|---|---|
| T0 | 47.8 (213) | yes |
| T1 | 71.4 (214) | yes |
| T2 | 87.8 (213) | no: N beats in 21 records |
| T3 | 54.4 (213) | yes |
| T4 | 54.4 (213) | no: N beats in 111 and 228 |

T1 and T3 do remove the shift of the median (219, 221, 233: from +36, +36, -37 ms to within 4 ms) and help record 111. But in 213 and 214 the largest V errors grow, and the rule looks at the worst record. There is no second round and the rule is not changed afterwards.

So in the final run "time only" is the original and "both" is N3. The time limits then measure the original detector, on set C for the first time on independent records.
