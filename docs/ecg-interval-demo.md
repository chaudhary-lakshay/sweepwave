# Experimental ECG interval measurement demo: design and frozen protocol

Status: rules, scoring, screen and device check done (results below). The protocol was frozen before any interval was computed. Rules, matching, metrics and limits below are not changed after an interval result is seen. One marked section, "Clarifications added after the freeze", was added later, also before any interval was computed.

What was already known when this was written: the boundary scores on LUDB (docs/ecg-annotation-demo.md) and the pictures of both demo strips. So the rules are fixed before the interval scores, but not blind to the model. One case was known: on strip B the model draws a 2 ms P region beside a real P.

Research demo only. Not for diagnosis. It measures time between region ends that one pinned model (codec_v7_int8) drew on prerecorded public ECG. There is no QTc, no normal range, no threshold on any interval, no alarm, no rhythm or beat class and no live input. It is part of the opt-in annotation demo; default APKs do not contain it.

## What is measured

All times are integer nanoseconds on the original record timeline. Onset is the time of the first sample of a region, offset the time of its last one (region rule 4 of the annotation demo). The model grid is 2 ms, so the values are multiples of 2 ms, centre to centre multiples of 1 ms.

| Name on screen | Definition |
|---|---|
| PR | QRS onset minus P onset |
| QRS | QRS offset minus QRS onset |
| QT | T offset minus QRS onset |
| QRS centre to centre | middle of the next QRS region minus middle of this one |

The last one is **never called R-R**. This demo has no verified R peak: the middle of a QRS region is not an R peak. LUDB has a peak mark per QRS, but the model gives none here, so the reference value is also taken from QRS middles. Both sides then measure the same thing.

## When a value is given

A beat is one QRS region. Waves are the regions of one window, in time order. A value needs complete, unambiguous regions; otherwise it is *unavailable* with one reason. There is no default, no estimate and no last known value.

1. **One window.** All regions of a value come from the owned span of one analysed window, and one ANALYSED coverage span contains the whole interval. Values never cross a window seam, because event stitching failed its acceptance test. This costs values near every seam; the loss is counted.
2. **Complete.** Every region that the value uses must have both ends: not cut at the start or the end. It must have a length above zero.
3. **Not disagreed.** A region with the status DISAGREED is not used. "Not cross-checked" is allowed and shown.
4. **Wave order.** Between two neighbouring QRS regions of a window, the only clear sequences are T; P; and T then P. Two QRS regions with nothing between them (a possible split QRS), more than one P, more than one T, or a P before a T are ambiguous. Overlapping regions are ambiguous too.
5. **PR** uses the P between the previous QRS region (or the start of the span) and this QRS.
6. **QT** uses the T between this QRS and the next QRS region (or the end of the span).
7. **Seen on both sides.** Every region that is used (P, QRS, T, and the next QRS) must have another region before it and after it in the same span. That neighbour may be cut. Otherwise a part of the same wave could lie outside the span unseen.
8. **Centre to centre** needs the next QRS in the same window, both complete, and a clear sequence between them. An unclear sequence can hide a missed beat. The value belongs to the earlier beat.
9. An ambiguous gap between two QRS regions makes PR of the later beat, QT of the earlier beat and centre to centre of the pair unavailable. Two QRS regions with nothing between them are both SPLIT_QRS: every value that would use either of them is unavailable, also on their outer sides, because an onset, offset or middle of a fragment is not that of the beat.

Reasons, checked in this order; the first that applies is given:

| Reason | Meaning |
|---|---|
| STALE_RUN | the selected beat belongs to an earlier run |
| NOT_ANALYSED | the place is not covered, pending, rejected, failed or late; the coverage state is shown with it |
| OVERLAP | regions of the window overlap in time in the gap or beat that is used |
| SPLIT_QRS | two QRS regions with nothing between them |
| AMBIGUOUS | more than one P or T, or a P before a T, in the gap that is used |
| CUT | a region that is used is cut by the edge of the owned span |
| SPAN_EDGE | the wave or the next QRS is not found before the edge of the span, or a region that is used has no neighbour on one side |
| MISSING_P, MISSING_T | a region lies on that side of the QRS in the span, but there is no P or T in the gap |
| DISAGREED | a region that is used is disagreed by the neighbouring window |
| NO_LENGTH | a region that is used has only one sample |

SPAN_EDGE comes before MISSING: when nothing at all lies on that side of the QRS in the span, the wave can be outside it.

There is no check of the value itself. A wrong region gives a wrong value, and no limit hides that.

## Reference values

They come only from the annotators' marks of LUDB, and only for LUDB (strip B and the scoring). They go through the same rules 2 and 4 to 9 with the whole annotated range as one span. Onset and offset are paired per peak mark: the bracket directly before the peak and the one directly after it. Separate sorted lists are not zipped, because one missing bracket would shift all later waves. A wave with only one of its two marks counts as cut; the missing end is set to the peak. On screen they are in their own column, named "reference (LUDB)". Model values never use them. Strip A has beat marks only, no wave ends, so it shows "no reference".

A model beat and a reference beat are the same beat when their QRS regions overlap in time and neither overlaps another one. There is no tolerance. Otherwise the beat is unmatched and no reference value is shown beside it. Only the QRS is matched. If the model used a P or T that does not overlap the P or T of the reference, the value keeps its error in the results, and such cases are also counted. The same holds for centre to centre when the next QRS of the model is not matched to the next QRS of the reference. Leaving them out would hide the largest errors.

## Clarifications added after the freeze

Added on 2027-01-01 at the user's choice, after the freeze, but before any interval was computed on any record and before any interval code existed. Two independent programs (limit I1) need the same exact reading. No rule, reason, order, metric or limit elsewhere in this document is changed; if a line here ever contradicts the rest of the document, the rest holds.

### Exact reading of the rules

- **Span list**: all regions of the window (for the reference: all waves of the record), sorted by onset, then offset, then P, QRS, T. The **left gap** of a QRS is the P and T regions between it and the previous QRS in the list, or the start of the list; the **right gap** is those between it and the next QRS, or the end of the list. PR uses the left gap, QT and centre to centre the right gap, QRS duration none.
- **Used regions**: always the QRS itself; for PR also every P of the left gap; for QT also every T of the right gap; for centre to centre also the next QRS, if there is one.
- OVERLAP: a used QRS, or any region of the used gap, shares an instant with any other region of the span list. Both ends belong to a region, so one shared sample is an overlap.
- SPLIT_QRS: a used QRS has another QRS directly before or after it in the list.
- AMBIGUOUS: the used gap has more than one P, more than one T, or a P before a T. This also holds for the gap at the start or end of the list. It is never given for QRS duration.
- CUT, DISAGREED, NO_LENGTH: true for any used region.
- SPAN_EDGE: a used region is the first or the last of the list, or centre to centre has no next QRS.
- MISSING_P: the left gap has no P. MISSING_T: the right gap has no T.
- Centre to centre = ((onset + offset) of the next QRS - (onset + offset) of this QRS) / 2, rounded down to a whole nanosecond.
- Matching: all QRS regions of the model from all windows, cut ones too, against all QRS waves of the reference. Overlap has the same meaning as above.

### Intervals file

- UTF-8, lines end with "\n", first line: `id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason`
- Records in the order of the manifest, windows in time order, QRS regions by onset. Four rows for each QRS region of the model, in the order PR, QRS, QT, CENTRE.
- Exactly one of `value_ns` and `reason` is filled, and exactly one of `ref_ns` and `ref_reason`. The reasons are the names of the table above.
- `ref_reason` can also be NO_REFERENCE (the record has no reference in the demo input) or UNMATCHED (the QRS has no one to one match).
- Both programs fill the two reference columns only from `reference.csv` in the demo input folder. The LUDB scoring folder has none, so all its rows say NO_REFERENCE. The LUDB marks enter only in the scoring step, not in this file.
- I1 compares every column. So on the 41 LUDB records it checks the model values and reasons. Reference values and matching for the scoring exist only in Python; the comparison with Kotlin covers them on strip B, and hand-written tests cover them on each side.

## Scoring on LUDB

The same 41 records, lead II, one window each, the same model classes as in the boundary scoring (Temp/ludb-run1). No new inference.

- **Reference set** of an interval type: reference beats whose QRS lies wholly in [2 s, 8 s) and whose reference value is available.
- **Measured**: the beat is matched and the model value is available. **Yield** = measured / reference set. It is given for the accepted records and for all 41 records, where the beats of refused records count as not measured. Yield is always printed beside the errors. A part of the SPAN_EDGE loss comes from the setup: each record has only one span of 6 s.
- Beats of the reference set that are not measured are counted by reason: refused record, unmatched, or the reason of the table above.
- Model values that are available without a reference value are counted by cause (unmatched beat, or reference unavailable). They have no error and are never dropped silently.
- **Error** = model minus reference, for measured beats. Per type: count, mean and standard deviation, median, 5th and 95th percentile of the signed error, median and 95th percentile and largest absolute error. No outlier is removed.
- 95% bootstrap interval of the mean signed error and of the median absolute error over records (1000 resamples, seed 17).
- There is no pass limit for these numbers. Nobody has approved one. They describe this model on this split and are not clinical accuracy.

**Limits that must hold:**

- **I1:** an independent Python implementation of the rules, written in a separate worker run from this document without sight of the Kotlin code, gives the same values and reasons as the Kotlin code: 0 differences on all 41 LUDB records and both strips.
- **I2:** every value given equals the difference of two ends in the region file, checked in Python: 0 differences.
- **I3:** values computed in Python from the device's own region file equal the device's interval file: 0 differences. Device against desktop values are reported, not limited; the regions are known to differ by 2 ms at 7 of 152 places.

The scorer is committed before the run. It is run once.

## Results on LUDB (one run, 2027-01-01, scorer 4718ee9 committed before it)

Inputs: the regions of the boundary scoring (Temp/ludb-run1, regions.csv sha256 fea734f7...). Outputs: Temp/ecg-intervals-run1 (score.json sha256 5412884e..., ludb-intervals.csv d6eb830c...).

- **I1: 0 differences** in 972 rows of LUDB and 228 rows of both strips (strip B with its reference columns).
- **I2: 0 failures** in the same rows.
- 37 records accepted, 4 refused (3 MOTION, 1 CLIPPED). Four reference waves have only one mark, all in the refused record 95; none has no mark.

Errors are model minus reference in ms, for measured beats only. In brackets the 95% bootstrap interval over records.

| | PR | QRS | QT | QRS centre to centre |
|---|---|---|---|---|
| Measured / reference set, accepted records | 193 / 217 | 230 / 237 | 201 / 237 | 186 / 206 |
| Yield, accepted records | 88.9% | 97.0% | 84.8% | 90.3% |
| Yield, all 41 records | 86.9% (of 222) | 87.5% (of 263) | 76.4% (of 263) | 80.2% (of 232) |
| Mean signed error | 0.9 (-2.3 to 4.2) | 2.0 (-2.8 to 7.4) | 3.6 (-1.3 to 8.7) | 0.0 (-0.5 to 0.6) |
| Standard deviation | 14.3 | 18.3 | 20.0 | 6.2 |
| Median signed error | 0 | 0 | 2 | 0 |
| 5th to 95th percentile, signed | -18.8 to 22.8 | -23.1 to 30.0 | -26.0 to 30.0 | -9.8 to 10.0 |
| Median absolute error | 6 (4 to 10) | 8 (6 to 10) | 10 (6 to 12) | 4 (3 to 5) |
| 95th percentile, absolute | 28.8 | 43.1 | 34.0 | 12.0 |
| Largest absolute error | 78 | 76 | 122 | 24 |

Beats of the reference set that were not measured, accepted records:

| Reason | PR | QRS | QT | Centre |
|---|---|---|---|---|
| SPAN_EDGE | 15 | 6 | 21 | 11 |
| CUT | 4 | 0 | 7 | 1 |
| AMBIGUOUS | 4 | 0 | 7 | 6 |
| SPLIT_QRS | 0 | 1 | 1 | 2 |
| MISSING_P | 1 | | | |

The refused records add 5, 26, 26 and 26 beats. No beat was unmatched. 12 PR values of the model have no reference value (reference unavailable) and so no error. No measured value came from a wrong P, T or next QRS.

How to read this:

- Errors cluster by record. The three largest QT errors (122, 92 and 90 ms) are all in record 101; QRS duration is 52 to 66 ms too long in several beats of record 91. Nothing on the screen warns of that: such values look like any other.
- A QRS error with a 95th percentile of 43 ms is large against a duration of about 100 ms. Centre to centre is the steadiest value, partly because equal errors of neighbouring beats cancel.
- The yield depends on the setup: one 6 s span per record, so the edges cost more than in a long recording.
- The limits below apply: training overlap, one lead, 10 s of rest, and a failed signal gate, stitching and original parity test.

## Screen

- A tap on a region selects its beat: a QRS selects itself, a P the QRS after it, a T the QRS before it, in the same window. A tap on nothing clears the selection.
- The text shows the region as before and then one line per interval: the model value in ms or "unavailable" with the reason, and the reference value if there is one. A tap outside an analysed span says why nothing is measured there.
- The selected intervals are drawn as thin lines in the upper padding inside the trace row, which is kept free by the 10% margin above the largest sample. They must fit there together with the "no samples" label.
- The number of text lines is always reserved. So the height of the view, the trace and its scale are the same with and without a selection and for both switch positions. More text lines than in the build at 76de709 make the view lower than it was there.
- "Show annotations" off clears the selection, the lines and the text. So does Restart. When a later window changes a cross-check status, the selected beat is measured again.
- The switches are off by default, as before.

## Tests

Each rule and each reason; exact times at the 2 ms grid and with a start that is not zero; first and last beat of a span; seams; cut, disagreed, one-sample and overlapping regions; split QRS; extra P; P before T; rejected, failed, late and pending windows; stale run; tap on each wave; one to one matching and unmatched beats; text width and line count; selection cleared by Off and Restart; line positions equal to the region ends. The synthetic cases are hand-written region lists with known answers.

## Device protocol

Only 24AC00052B6A and dev.sweepwave.demo.benchmark; if it is not attached, this part is reported as not done. Battery at least 20%, at most 40 C. No settings change, no log clearing, no adb input events and no other device tool.

- **Interaction check.** The app sends touch events to its own window: a tap on a P, a QRS and a T region, on an empty place and in a rejected span, both directions of the switch, and Restart. It starts only with its own intent extra, writes the text shown after each step into its report, and is reported apart from real touches. This tests the real touch path of the view, but it is scripted; it is not a person using the demo, and is reported as such.
- **Performance.** Four runs of strip A as before: off, on, on, off. In the on runs a beat is selected by the app in every window that has one. Limits D1 to D4 of the annotation demo apply unchanged.

## Device results (24AC00052B6A, 2027-01-01, build b1d29ba)

Package dev.sweepwave.demo.benchmark only, battery 58%, 28.6 to 28.8 C. Five runs of strip A and one of strip B, all with status OK. No real touch on a control was recorded; taps on the trace itself are not counted in the report. An earlier trial on strip B with the first version of the screen failed the Restart step: the view became 30 px higher because the seek bar was hidden during a run. Reading the code showed a second jump, a status line that the next switch change removed. Both spaces are now always reserved; the runs below are from the corrected build.

| Check | Result | |
|---|---|---|
| I3 | device intervals file = Python from the device's region file: 0 differences, 204 rows of strip A (three runs, files identical) and 24 rows of strip B | pass |
| D1 | 6 windows ANALYSED, 3 REJECTED (4 and 5 MISSING_SAMPLE, 7 FLAT) in both on runs, as before | pass |
| D2 | P95 draw time 3.0 ms with a selected beat (7084 frames, both on runs) | pass |
| D3 | long frame intervals: on 86 of 7084 (1.2%), off 94 of 7070 (1.3%), 0.1 points fewer | pass |
| D4 | codec opens: 0 in both off runs, 1 in each on run | pass |
| Interaction, strip A | 8 of 8 steps: P, QRS, T, empty place, rejected span, switch off, switch on, Restart | pass |
| Interaction, strip B | 7 of 7 steps; it has no rejected span, so that step was skipped | pass |

In each step the text and the number of lines were as expected, and the view height (1122 px) and the value range did not change. The touches were sent by the app itself. **Nobody has used this screen by hand in this check.** All scripted taps were made after the run, in scroll mode at 5 s; taps in sweep mode or during a run were not tested.

Trace geometry: in the pictures of strip A with a selected beat and with annotations off, the trace has the same pixels in every column without a region colour. In coloured columns 96 of about 13,400 dark pixels cross the darkness limit of the comparison, because their soft edge lies on a coloured background; none moved.

Measured values on the device: strip A, 51 beats: PR 43, QRS 48, QT 44, centre to centre 41. Strip B, 6 beats: 4, 6, 5, 4.

Device against desktop: strip B is identical. On strip A 7 of 176 values differ, by 2 ms (centre to centre by 1 ms), in four beats; no value became unavailable or the other way round. The cause is the known parity difference of the region ends. The LUDB scores above are from the desktop and were not repeated on the device.

## Known limits before any result

- Training overlap: upstream trained this output on LUDB (its training part), QTDB and ISP, and chose checkpoints on the 41 records used here. The scores are likely to be optimistic.
- The signal gate and event stitching failed their acceptance tests. An accepted window is not a good window.
- Original parity: the frozen desktop/device parity test FAILED (docs/offline-ecg-ai.md). On strip A the two region files differ at 7 ends by 2 ms. The LUDB scores come from the desktop wheel. The original float model was not scored.
- Strip A has no wave reference. Its values are unvalidated. Its source has 360 Hz (2.78 ms per sample), so the 2 ms grid is finer than the recording.
- LUDB is 10 s of resting ECG, one lead here. QT is normally measured over several leads; a single lead value can differ from it.
