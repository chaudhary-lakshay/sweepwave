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
