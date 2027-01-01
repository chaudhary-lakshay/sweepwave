# QRS comparator: event time of ventricular beats and false events in motion noise. Frozen protocol

Status: frozen in commit dfd8899, before any code or experiment of this milestone. Results were added later in their own sections; no rule, record or limit was changed. **Result: both stages failed their limits. Nothing was adopted and the original detector stays.**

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

T2 moves even a plain upright beat about 38 ms early, to the lobe that the band-pass filter puts before the R. A synthetic test had expected it to stay; the rule was frozen, so the expectation was corrected, not the rule.

T1 and T3 do remove the shift of the median (219, 221, 233: from +36, +36, -37 ms to within 4 ms) and help record 111. But in 213 and 214 the largest V errors grow, and the rule looks at the worst record. There is no second round and the rule is not changed afterwards.

So in the final run "time only" is the original and "both" is N3. The time limits then measure the original detector, on set C for the first time on independent records.

# Result of the final run (sets B, C and D, once)

**Both stages failed. Nothing is adopted; the offline comparator keeps the original detector.** Event files were hashed before scoring. "Time only" is the original file and "both" is the N3 file, because T0 was kept.

| Limit | Set | Result | |
|---|---|---|---|
| T-a | B, seen | 109: 95% within 118 ms; 119: median +72, 95% 79 ms; 208: median +87, 95% 94 ms; limits 20 and 50 ms. The other 7 records pass | **fail** |
| T-b | B, seen | 109: N 95% within 49 ms; limit 25 | **fail** |
| T-c | C, independent | 95% within 24 ms (limit 25), 3 of 902 events more than 50 ms off (limit 2%) | pass, 1 ms below the limit |
| T-d | C, independent | 54 wide beats, 95% within 76 ms; limit 50. Model 35 ms | **fail** |
| M-a | B, seen | false per hour 217 against 112 at 12 dB, 512 against 326 at 6 dB | **fail** |
| M-b | B, seen | 101 and 114 below 0.90; 101, 106, 118, 119 and 220 more than 0.02 below the model | **fail** |
| M-c | D, new ECG, known noise | 369 against 179 per hour. N3 removed no event here | **fail** |
| G-a | B | time: pass. Rejection: in 109 it loses 1 of 37 V beats (0.027, limit 0.02) | pass / **fail** |
| G-b | B | time: pass. Rejection: V sensitivity at 6 dB falls by 0.046 (limit 0.02) | pass / **fail** |
| G-c | B | coverage falls by at most 0.0030 (limit 0.005); same windows in all files | pass |
| G-d | C | sensitivity and PPV 1.000 | pass |
| G-e | | original hash as before, second run the same, reviewer's program 0 differences in counts and time errors in all 20 files, 2.2 ms per window with the N3 stage on (95th percentile, Python, desktop) | pass |

| Set | Method | Sensitivity | V sensitivity | PPV | False per hour | Coverage, refused windows too | Coverage V |
|---|---|---|---|---|---|---|---|
| B unmixed | original | 0.9995 | 0.9972 | 0.9996 | 2.1 | 0.9529 | 0.8473 |
| B unmixed | N3 | 0.9991 | 0.9936 | 0.9996 | 1.8 | 0.9526 | 0.8443 |
| B unmixed | model, merged | 0.9786 | 0.7531 | 0.9996 | 1.9 | 0.9330 | 0.6400 |
| B 12 dB | original | 0.9994 | 0.9968 | 0.9562 | 219.3 | 0.7105 | 0.5497 |
| B 12 dB | N3 | 0.9979 | 0.9773 | 0.9565 | 217.3 | 0.7094 | 0.5390 |
| B 12 dB | model, merged | 0.9942 | 0.9341 | 0.9770 | 112.2 | 0.7068 | 0.5152 |
| B 6 dB | original | 0.9986 | 0.9877 | 0.8929 | 550.1 | 0.2505 | 0.1918 |
| B 6 dB | N3 | 0.9951 | 0.9417 | 0.8993 | 511.9 | 0.2497 | 0.1828 |
| B 6 dB | model, merged | 0.9931 | 0.9294 | 0.9333 | 326.0 | 0.2491 | 0.1805 |
| C | original | 1.0000 | - | 1.0000 | 0.0 | 0.8648 | - |
| C | N3 | 1.0000 | - | 1.0000 | 0.0 | 0.8648 | - |
| C | model, merged | 1.0000 | - | 1.0000 | 0.0 | 0.8648 | - |
| D | original | 1.0000 | - | 0.9156 | 369.2 | 0.7488 | - |
| D | N3 | 1.0000 | - | 0.9156 | 369.2 | 0.7488 | - |
| D | model, merged | 1.0000 | - | 0.9570 | 179.5 | 0.7488 | - |

Per record of B. Time errors are median / 95% absolute in ms, unmixed; PPV in % as original / N3 / model.

| Record | V beats | V: detector | V: model | N 95%: detector / model | V found: original / N3 | PPV 12 dB | PPV 6 dB |
|---|---|---|---|---|---|---|---|
| 101 | 0 | - | - | 2 / 7 | 0 / 0 | 83.5 / 83.5 / 89.4 | 75.0 / 76.2 / 85.0 |
| 106 | 409 | 0 / 45 | -5 / 25 | 2 / 5 | 409 / 409 | 93.8 / 93.8 / 98.8 | 85.5 / 85.8 / 93.3 |
| 109 | 37 | -0 / 118 | -13 / 69 | 49 / 7 | 37 / 36 | 100.0 / 100.0 / 100.0 | 97.6 / 98.0 / 100.0 |
| 114 | 43 | 0 / 2 | -3 / 24 | 2 / 13 | 43 / 43 | 89.2 / 89.3 / 86.9 | 71.8 / 73.0 / 72.3 |
| 116 | 108 | 0 / 38 | -41 / 65 | 2 / 6 | 108 / 108 | 97.8 / 97.8 / 99.7 | 98.8 / 98.8 / 100.0 |
| 118 | 15 | 1 / 45 | 1 / 67 | 2 / 12 | 15 / 15 | 97.2 / 97.3 / 99.9 | 93.2 / 93.9 / 99.2 |
| 119 | 443 | 72 / 79 | 1 / 17 | 2 / 5 | 443 / 443 | 90.7 / 90.8 / 97.8 | 86.2 / 87.1 / 96.5 |
| 203 | 286 | -0 / 49 | -5 / 59 | 2 / 17 | 280 / 276 | 97.9 / 98.0 / 99.1 | 94.4 / 95.2 / 97.4 |
| 205 | 32 | -0 / 38 | -8 / 40 | 2 / 4 | 32 / 32 | 99.9 / 99.9 / 99.9 | 99.4 / 99.4 / 99.4 |
| 208 | 852 | 87 / 94 | 2 / 29 | 4 / 5 | 851 / 846 | 99.0 / 99.0 / 99.9 | 98.6 / 98.9 / 99.3 |
| 209 | 1 | 37 / 37 | - | 2 / 7 | 1 / 1 | 100.0 / 100.0 / 99.8 | 99.2 / 99.2 / 99.6 |
| 215 | 164 | 0 / 38 | -3 / 24 | 2 / 11 | 164 / 164 | 100.0 / 100.0 / 100.0 | 100.0 / 100.0 / 100.0 |
| 220 | 0 | - | - | 2 / 6 | 0 / 0 | 90.1 / 90.1 / 96.9 | 83.3 / 84.9 / 94.7 |
| 223 | 421 | 0 / 39 | -3 / 44 | 2 / 16 | 420 / 420 | 99.2 / 99.2 / 100.0 | 98.7 / 98.7 / 98.7 |

Windows:

| Set | Accepted and refused |
|---|---|
| B unmixed | 4031 ACCEPTED, 24 BASELINE_UNSTABLE, 5 CLIPPED, 140 MOTION |
| B 12 dB | 1535 ACCEPTED, 12 BASELINE_UNSTABLE, 539 MOTION |
| B 6 dB | 565 ACCEPTED, 118 BASELINE_UNSTABLE, 1400 MOTION, 3 RANGE_TOO_LARGE |
| C | 136 ACCEPTED, 5 CLIPPED, 18 MOTION |
| D | 119 ACCEPTED, 40 MOTION |

Mixing noise into set C makes the gate accept 5 windows that it refuses without noise (1 MOTION, 4 CLIPPED), and refuse 22 others. So C and D are not the same windows.

LUDB set C, original detector against the model: 95% of the time errors within 24 against 16 ms, largest 88 against 71 ms; wide beats median 2 against 8 ms. Five paced records (not in the limits): 4 of 11 events more than 50 ms off, model 2. The six records with extrasystoles that are not paced: 33 beats, all found, 1 more than 50 ms off; these beats have no label.

What N3 removes, and events more than 50 ms off:

| Set | False events removed by N3 | True events lost by N3 | Over 50 ms: original | N3 ("both") | Model, merged |
|---|---|---|---|---|---|
| B unmixed | 2 of 14 | 11 | 1185 of 32868 (3.6%) | 1181 of 32857 (3.6%) | 82 of 32181 (0.3%) |
| B 12 dB | 5 of 561 | 19 | 339 of 12247 (2.8%) | 329 of 12228 (2.7%) | 25 of 12183 (0.2%) |
| B 6 dB | 36 of 518 | 15 | 119 of 4318 (2.8%) | 112 of 4303 (2.6%) | 20 of 4294 (0.5%) |
| C | 0 of 0 | 0 | 3 of 902 (0.3%) | 3 of 902 (0.3%) | 1 of 902 (0.1%) |
| D | 0 of 72 | 0 | 2 of 781 (0.3%) | 2 of 781 (0.3%) | 3 of 781 (0.4%) |

Set D, paced: 5 of 11 events more than 50 ms off, model 2; extrasystoles, not paced: 0 of 25.

# What this shows

- **Time:** no better rule was found, and the original detector misses the time limits too. T-a to T-d measured the unchanged original, not a new method. On B it has far more events over 50 ms than the model.

- **Independent part (set C):** the original detector found all 902 beats in analysed windows with no false event. No narrow beat is more than 50 ms off; 3 of the 54 wide ones are, and these three decide T-d. This is the first check on records that we had not seen. The model saw these records in training, so its better time there may be flattered.
- **V beats:** still only exploratory, because every record with V labels here was seen before.
- **Motion noise:** N3 is not a solution. It removes 1% of the false events at 12 dB and 7% at 6 dB on B, none on D. Unmixed and at 12 dB it drops about four to five true events for each false one, many of them V beats.
- On the development records every rule that removed clearly more false events also removed more V beats than allowed. With amplitude and flank rules alone there was no allowed setting near the model.
- T1 and T3 took away the median shift on the development records but were not chosen and were not run on B, C or D. Whether they would help there is unknown.

# Limits of this work

- One lead, two databases, adults; one recording of motion noise, heard before; LUDB gives one scored window of 6 s per record.
- 5% of the beats and 15% of the V beats of B are in refused windows or missed. This did not change.
- "Time error" compares with the annotation mark. An event time is not an R peak, and no class, interval or diagnosis follows from it.
- Sets B, C and D are now all seen. A new attempt on time or noise needs new public records with beat labels; that is a download and needs the user's approval.
- The reviewer's program is not in the repository.

| Event file | SHA256 |
|---|---|
| b_em_p06_orig | fe41279ec4ce72ba368a9b57cb6c8bc9c3018df6a4051c28d93498aa69c70aa7 |
| b_em_p06_rej | d1df3b18c64c23d87704cc9ee8edea1eef242ad31eaf091a1117893cb9440972 |
| b_em_p12_orig | eee1daa7f3ec6c6a76966fa93fed446636d061db06172d3fe7181b20da7f0f6c |
| b_em_p12_rej | 829581ab1222ee0f2e50cb604f46054a3a9f3f89638954f479d3f812897395c7 |
| b_none_orig | 96b77096c5f485b9a1431353d738674844a68f8ae25d3f858cda80d4a5de180e |
| b_none_rej | c46c2d22e0e27ce2ce3891232c6b8e41cb5dd18d14f4de7e520175fcc2022f82 |
| c_orig | c22a9a01220c9fcddf345db9703644d9b8578cdaeaa2dcbf20002f88580d1d04 |
| c_rej | c22a9a01220c9fcddf345db9703644d9b8578cdaeaa2dcbf20002f88580d1d04 |
| d_orig | 87f3d24282dd19fa21f391f2d12fea193f139a8fd9ea4737e6906a5356b03624 |
| d_rej | 87f3d24282dd19fa21f391f2d12fea193f139a8fd9ea4737e6906a5356b03624 |
