# ECG event stitching at window boundaries: design and frozen protocol

Experimental engineering work. No clinical claim, no patient data. Nothing here is connected to the renderer, to markers or to alarms.

The commit that adds this file is the freeze. It was pushed before any stitching code was written and before any boundary measurement. Of the stage 2 evaluation records only checksums and .hea header lines had been read.

## Problem

Windows are 10 s long and start every 6 s. Each window owns its central span [start+2 s, start+8 s). Two neighbouring windows can place one beat on opposite sides of their boundary. The beat is then counted twice, or not at all.

## Rule

The boundary is B = start(k)+8 s = start(k+1)+2 s. Windows k and k+1 both see [B-2 s, B+2 s).

1. Observed and unobserved. A window is observed only when its result was accepted by the monitor. Gate-rejected, failed, queue-full, refused and expired windows are unobserved. No released event time lies in the owned span of an unobserved window.
2. Pairing. When both windows are observed, their events in [B-2 s, B+2 s) are paired one to one: all pairs with distance <= M, ordered by distance, then event order in k, then event order in k+1. Two events of the same window are never paired.
3. Pair a (from k) and b (from k+1):
   - a < B <= b: duplicate. a is released, b is suppressed.
   - b < B <= a: neither window owns its own event. a is released once (recovered). Its time lies in the span of k+1, which is observed.
   - both on one side of B: the owner's event is released with its own time.
4. An unpaired event is released by its owner. An unpaired outside event is not released; it is counted.
5. Two close beats that both windows see stay two events, also when they are closer together than M.
6. An event of k with a < B is always released. Window k+1 can only change its basis and uncertainty. Events in [B-M, B) are still held until k+1 is settled, so that a released event is final and is never corrected.
7. Every released event carries: time, source window index, owner index (the span that holds the time), basis and uncertainty.
   - INTERIOR: outside [B-M, B+M) of both boundaries of its span. Uncertainty unknown (null).
   - AGREED: inside such a zone and paired. Uncertainty |a-b|. This is the disagreement of two windows, not the error against the true beat.
   - NOT_AGREED: inside a zone, both windows observed, not paired. Uncertainty null.
   - NEIGHBOUR_UNOBSERVED: inside a zone, the other window is unobserved or does not exist. Uncertainty null.
8. Order. Windows are released in index order and events in ascending time. Results may arrive in any order.
9. Settling. Each index is settled once, by its first outcome. Gate rejection, detector failure, full queue and a refused result settle it at once as unobserved; the monitor's expiry (window end more than 12 s before the watermark) settles the rest. A later outcome of a settled index is ignored, so nothing is released twice.
10. Ends. The first and last grid window follow from the record coverage, not from the session state. Their outer zones have no neighbour. The first 2 s and the tail after the last owned span stay unobserved.
11. Restart. STOP, ERROR, a new epoch, close and an internal failure discard every pending event. Nothing is released for an old epoch afterwards.
12. Delay, in signal time from event to release: at most 8 s + M when the neighbour's result is prompt, and at most 20 s + M always, plus one owner step and the watermark advance of that step. While playback is paused signal time does not advance.

## Data

MIT-BIH Arrhythmia Database 1.0.0 and the em record of the Noise Stress Test Database 1.0.0, as in ecg-signal-quality.md, which also describes lead, mixing, noise split and its weaknesses.

| Set | Records |
|---|---|
| Development | 100, 101, 103, 118, 105, 116, 201, 208, 210, 231 |
| Evaluation, one run | 203, 205, 209, 212, 215, 220, 221, 223, 228, 233 |

- Beats near a boundary are rare on one grid. Every file is therefore cut at 0, 1, 2, 3, 4 and 5 s, which gives six grid phases. Each phase is a separate session. The same beats appear in all six phases, so the cases are not independent samples.
- Sets: unmixed full records, and em at 12 and 6 dB, all at six phases, for development and for evaluation.
- Gate: the committed motion gate, which failed its own protocol. Events of windows that are not ACCEPTED are never used.
- Model: the desktop wheel, as in ecg-signal-quality.md. Event times are multiples of 1 ms and are handled as integers.

## Choice of M

Candidates: 20, 40, 60, 80, 100, 120 and 150 ms, on the unmixed development files at six phases.

- Take the smallest M with zero harmed beats that fixes at least 95% of the duplicates and at least 95% of the lost beats.
- If there is none, take the M with zero harmed beats that fixes the most cases; on a tie the smallest.
- If every M harms a beat, take the one with the fewest harmed beats, then the most fixed cases, then the smallest, and report that S3 fails on development data.
- M is committed and pushed before the evaluation.

## Definitions

- Plain stream: owned events of observed windows, which is what the code did before. Stitched stream: the events released by the rule.
- Reference beats: annotated beats in the owned spans of observed windows. Both streams use the same set. Events are matched one to one within 150 ms against all annotated beats. A missed beat is an unmatched reference beat. A false event is an unmatched event, so an event matched to a beat in an unobserved span is not false.
- Cases are counted only at boundaries where both windows are observed.
- Duplicate: an event of k and one of k+1, each owned by its window, with the same nearest annotated beat, both within 150 ms of it. Fixed when one of the two is not released.
- Lost beat: a beat within 150 ms of an event a >= B of k and of an event b < B of k+1, and unmatched in the plain stream. Fixed when it is matched in the stitched stream.
- Harmed beat: a reference beat matched in the plain stream and unmatched in the stitched stream.
- Exposure for harm: the number of neighbouring annotated beat pairs that lie on two sides of such a boundary and are closer than M, and closer than 300 ms. Zero harm with little exposure proves little. Spacings just below, at and above M, seen by one or both windows, are therefore tested with synthetic events.

## Pass criteria on the evaluation records

- S1, invariants, no exception allowed, all sets: times ascend; no event in an unobserved span; released = owned - suppressed + recovered; suppressed and recovered events lie within M of a boundary and everything else equals the plain stream; no owned event of k before B is removed.
- S2, unmixed: at least 90% of the duplicates and at least 90% of the lost beats fixed, pooled, judged separately. Fewer than 10 cases of a kind is reported as too few, not as a pass.
- S3, all sets: zero harmed beats, reported with the exposure.
- S4, unmixed: false events and missed beats within 300 ms of a boundary are each not above those of the plain stream, pooled.
- S5, all sets: the delay bounds hold in the replay, with prompt results, and with a fixed pattern of late, missing and out-of-order results.
- S2 and S4 are also reported for em at 12 and 6 dB, without a verdict.
- The distribution of |a-b| is reported.

Before the evaluation the Kotlin class must give the same released events as the Python rule on all development files. The replay does not run EcgAnalysis, so restart, stale results, failures, full queue and close are covered by unit tests of the wiring, not by the replay.

One run, after code and scorer are committed. It may be restarted after a crash only if no result was seen. Rule, M and criteria are not changed afterwards. A failed criterion is reported as failed.

## Results

The text above this heading is the frozen protocol.

### Development results and choice of M

Ten development records at six phases, desktop wheel, committed motion gate, `stitch_score.py score`. 17097 of 17960 unmixed windows were accepted, 7084 of 8910 at 12 dB and 2973 of 8910 at 6 dB. The six phases share the same beats, so the cases are not independent.

| Set | M | Duplicates fixed | Lost beats fixed | Harmed | False events within 300 ms, plain / stitched | Missed beats within 300 ms, plain / stitched |
|---|---|---|---|---|---|---|
| unmixed | 20 ms | 26 of 41 | 46 of 47 | 0 | 295 / 272 | 271 / 225 |
| unmixed | 40 to 150 ms, all equal | 27 of 41 | 47 of 47 | 0 | 295 / 271 | 271 / 224 |
| 12 dB | 40 ms | 15 of 31 | 16 of 16 | 0 | 338 / 325 | 33 / 17 |
| 6 dB | 40 ms | 4 of 21 | 9 of 9 | 0 | 215 / 212 | 17 / 8 |

**M = 40 ms.** No candidate fixes 95% of the duplicates. The second line of the rule applies: zero harmed beats, most fixed cases (74), smallest M.

- No S1 or S5 violation in any set, in prompt and late mode.
- The exposure for harm is 0 in every set: no annotated beat pair closer than 300 ms lies across a boundary with both windows observed. Zero harm therefore proves little here. Close beats are covered by synthetic tests only.
- The 14 unmixed duplicates that stay were read one by one at M = 40 ms. In all 14, one window by itself reports two events near the beat, one on each side of the boundary (window k+1 in 13 cases, window k in one case in record 210; spacing 17 to 102 ms; 7 of the 14 are in record 118). That is a double detection inside one window. The rule never pairs two events of one window (rule 2) and lets an owner release its unpaired event (rules 4 and 6), because two events can be two beats. No M can fix these cases. The frozen definition of a duplicate counts them all the same.
- S2 asks for 90% of the duplicates. On development data the share is 66%, so a failed S2 on the evaluation records is likely. It will be reported, not repaired: rule, definition and criteria stay as frozen.

### Kotlin stitcher against the reference

`EcgEventStitcher` was replayed on all 180 development sessions at M = 40 ms, in prompt and late mode, with `ecgStitchBench` and `stitch_score.py compare`: 392962 released events (211986 prompt, 180976 late), 0 different positions in time, source, owner, basis, uncertainty or release time. At that point the class was not connected to `EcgAnalysis` and no evaluation record had been opened.

### Wiring

`EcgAnalysis` runs one `EcgEventStitcher` per epoch at M = 40 ms. An accepted result settles its window as observed. Gate rejection, failure, full queue, refusal and expiry settle it as unobserved. A window with a gap is rejected by the gate as MISSING_SAMPLE and takes the same path; the rejected-window test uses that reason, with a simulated gate result and not a real gap in the samples. Unit tests cover a merged duplicate and a recovered beat, a failure at the record end, a rejected, late and queue-full window, and stop, restart, close and internal failure with events pending. Without the epoch check four of the stop and restart tests fail.

Released events reach only an internal test listener and three counters. There is no marker, no alarm and no renderer change.

### Evaluation results

One run on the ten evaluation records at six phases, M = 40 ms, at commit c162926. No rule, limit or definition was changed afterwards. **S2 fails for duplicates, so the protocol as a whole is not passed.**

| Criterion | Result | Verdict |
|---|---|---|
| S1 invariants, all sets | 0 violations, prompt and late | pass |
| S2 duplicates, unmixed, at least 90% | 42 of 68 fixed, 61.8% | **FAIL** |
| S2 lost beats, unmixed, at least 90% | 21 of 21 fixed | pass |
| S3 harmed beats, all sets | 0, with very little exposure (below) | pass |
| S4 false events within 300 ms, unmixed | 415 plain, 375 stitched | pass |
| S4 missed beats within 300 ms, unmixed | 484 plain, 463 stitched | pass |
| S5 delay bounds, all sets | 0 violations, prompt and late | pass |

| Set | Windows accepted | Duplicates fixed | Lost beats fixed | False within 300 ms, plain / stitched | Missed within 300 ms, plain / stitched | Close pairs across a boundary, under 40 / 300 ms |
|---|---|---|---|---|---|---|
| unmixed | 16767 of 17960 | 42 of 68 | 21 of 21 | 415 / 375 | 484 / 463 | 0 / 3 |
| 12 dB, no verdict | 6077 of 8910 | 20 of 31 | 9 of 10 | 234 / 217 | 78 / 69 | 0 / 1 |
| 6 dB, no verdict | 2250 of 8910 | 10 of 14 | 4 of 4 | 114 / 104 | 17 / 13 | 0 / 0 |

- **Unfixed duplicates.** In 25 of the 26 unmixed cases one window by itself reports two or more events near the beat, on both sides of the boundary (only k+1 in 11, only k in 10, both in 4). The rule keeps them on purpose: it never pairs two events of one window (rule 2), and an owner releases its unpaired event (rules 4 and 6). In the last case (record 221) the two windows place one event each, 55 ms apart, which is more than M. 223 has 12 of the 26 and 221 has 7.
- **Harm.** No annotated beat pair closer than M lies across a counted boundary, and only 4 pairs closer than 300 ms do. Zero harm on these records is weak evidence. Close beats are covered by synthetic tests only, with spacings below, at and above M, seen by both windows or by one.
- **Agreement |a-b|** of the AGREED events, unmixed: 1798 events, median 2 ms, 95% at most 8 ms, largest 27 ms. Largest at 12 dB 40 ms and at 6 dB 30 ms. This is the disagreement of two windows, not the error against the true beat.
- **Detector errors remain.** In the whole unmixed stitched stream 4270 of 148963 reference beats are missed and 4319 events are false (six phases, same beats). Stitching changes only what happens at boundaries.
- **Kotlin.** `EcgEventStitcher` gives the same released events as the reference on these 180 sessions too: 417725 lines, 0 different positions. This check was added after the run and is not a criterion.

### Limits

- A number for the uncertainty exists only for AGREED events: 1798 of 149027 released unmixed events, about 1%. All others carry null, which means unknown.
- A double detection inside one window is not repaired. That needs a rule within a window, such as a refractory check, with its own protocol and unseen records. These evaluation records are now used.
- Six phases repeat the same beats, so the counts are not independent samples.
- Training overlap of the model with these public records is not excluded.
- Event times come from the desktop wheel. The device output differs (offline-ecg-ai.md) and was not stitched or scored here.
- The stitcher's cost on a device was not measured. It handles a few integers per window, once every 6 s. Inference did not change in this stage.
