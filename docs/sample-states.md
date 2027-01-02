# Sample states, display filter and replay: contract and acceptance tests

Status: **protocol frozen before implementation** (baseline 6cec12b). Results are added at the end; no rule or limit below is changed afterwards without a dated note.

Synthetic replay and research only. Nothing here supports diagnosis, monitoring or any clinical equivalence. The ECG analysis and its models are not changed and stay off in the default build.

# Map of the SDK at the baseline

| Stage | Contract today | Gap |
|---|---|---|
| Time (SampleRate, RegularTimeline) | a sample's time is computed from its sequence number with exact integers; never from arrival | none |
| Arrival (EventOracle, PendingStore) | slots are keyed by sequence, so order of arrival does not matter until the watermark (500 ms). First value wins; duplicates, conflicts and late samples are counted and never rewrite a slot | INVALID, SATURATED and WARMUP faults change one sample per chunk only, so no visible span can be simulated |
| Commit (SessionEngine, TraceStore) | every slot gets exactly one quality; an empty one is NaN, MISSING. Values are kept as received, 30 s | SATURATED and WARMUP are counted only together with INVALID |
| Filter (DisplayFilter) | causal, restarts at every non-VALID slot or sequence jump, no interpolation | first values after a restart are marked VALID. Used only by the Filters screen; the live replay has no filter |
| Geometry (FramePlanner, three planners) | no line across a slot that is not VALID | the frame does not say where or why data is absent |
| Drawing (WaveformView, WaveformSurface) | erase band, head line | a gap is only empty space; just the last missing slot of a recording has a mark |
| Analysis (EcgWindowMonitor, EcgWindowPreparer) | reads SessionEngine.snapshot, the raw store; refuses a window with any non-VALID slot | nothing stops a caller from passing a filtered trace |
| Export | there is no file export. TraceSnapshot (values, qualities, sequence, exact time) is the only way out | stays so; the raw snapshot is the export contract |
| Prerecorded (PrerecordedTrace) | NaN becomes MISSING | none. The marker -32768 is NaN in the Python tools and INVALID in EcgGateBench; not changed here, because that would change recorded reasons |
| Demo | Lab: pause, restart, sweep or scroll, one fixed gap. Filters: static comparison with filters, gaps and three rates. Stress: 3 mixed or 12 equal channels, updates posted, delay p95, sample accounting | no live filter choice, no choice of gaps or artifacts, no Stop, no frame times, no memory, no mixed-rate load |

# Contract

## States

| Quality | Meaning | Raw store | Line | Band |
|---|---|---|---|---|
| VALID | measured and usable | value | yes | none |
| MISSING | no sample arrived before the watermark | NaN | no | MISSING |
| INVALID | arrived, marked unusable, or not finite | value as received | no | INVALID |
| SATURATED | arrived at the limit of its range | value as received | no | SATURATED |
| WARMUP from the source | arrived before the source settled | value as received | no | SETTLING |
| WARMUP from the display filter | computed, the filter has not settled | the raw slot stays VALID | yes, under the band | SETTLING |

1. Raw values, qualities, sequence numbers and times are never changed by a filter, a view or a frame.
2. No value is made up for a slot that is not VALID. The raw value of such a slot stays readable with its quality, but it is never drawn and never filtered.
3. In ChannelCounts, `saturated` and `warmup` are parts of `invalid` (new fields at the end, default 0). The accounting equation does not change.

## Spans

4. A slot covers the time from its own timestamp to that of the next slot. A span is a longest run of slots with the same state that is not VALID; it goes from the first slot to the next slot after the run, and not past the watermark. A VALID value that is not finite counts as INVALID.
5. Spans are cut to the visible time. In sweep mode a span across the seam is two rectangles and nothing is joined across it.
6. Time before the first slot, after the last slot of the recording, after the watermark and older than the kept history is not a span.
7. The lines and points of a frame do not depend on spans: without a display filter they are identical to the baseline.
8. A band is at least 1 px wide on the screen, so that one missing slot can be seen.

## Display filter

9. The filter is a second, display-only trace per channel, computed once per committed slot. Frames use it; `snapshot()` and the ECG analysis always use the raw trace. A filtered snapshot says so (`filtered`), and EcgWindowPreparer refuses it as a caller error.
10. In a filtered trace a slot whose raw quality is not VALID keeps that quality and has the value NaN, so an unfiltered value can never appear in it.
11. The filter restarts at the first slot, after every slot that is not VALID, at a new epoch and when the filter is changed. A change computes the trace again from the kept raw history (at most 30 s).
12. After a start, N samples are marked WARMUP, the first one included. N = ceil(ln 0.01 / ln r), r = the largest pole radius of all stages; no stages: N = 0. This is a fixed rule from the coefficients, not tuned to a signal. Examples: 0.5 Hz high-pass at 360 Hz: 747 samples, 2.1 s; 0.05 Hz at 50 Hz: 1037 samples, 20.7 s; 40 Hz low-pass alone: 10 samples.
13. DisplayFilter marks WARMUP only when asked (`markWarmup`, default false). Marking never changes a value. The RMS table and the peak list of the Filters screen compare unmarked runs, as before.
14. The result depends only on the slots, never on tick size, pauses, arrival order before the watermark, or view.

**Intended changes:** the logical memory reservation grows by the display trace and the span buffers; frames and the draw lease get spans; a live view shows bands where it was empty. Everything else keeps its default.

# Acceptance tests (JVM)

| Id | Test | Pass |
|---|---|---|
| S1 | all four states, one slot long, several slots, and runs next to each other with different states | exact start, end and kind by hand |
| S2 | span across the sweep seam, ending and starting exactly at the seam, at the head, at the left end of the visible time, open at the watermark, at the last slot of the recording | exact rectangles; none outside 0..width |
| S3 | before the start, after the end, evicted history | no span |
| S4 | random traces (at least 300), sweep and scroll: spans of all three planners | equal to a slow per-slot check written in the test |
| S5 | the same random traces: lines and points of the three planners | no line over a span of a slot that is not drawn; the existing geometry tests pass unchanged |
| S6 | a filtered trace with WARMUP | line drawn under the span; a raw trace with WARMUP still breaks |
| F1 | N for the examples in rule 12 and for a low-Q notch (real poles) | exact by hand |
| F2 | marked and unmarked runs | values bit-identical; exactly the first N after every start are WARMUP |
| F3 | recovery: a filter restarted at 60 places of a long synthetic signal with drift and mains, against one that never stopped; HP, notch, LP, all three, at 125, 360, 1000 Hz, and HP 0.05 with LP 2 at 50 Hz | after N samples the difference is at most 1% of the input's peak-to-peak value |
| F4 | samples delivered out of order within the watermark | filtered and raw traces identical to in-order delivery |
| F5 | delivery after the watermark | counted late, slot MISSING, filter restarts there |
| F6 | tick(1) against tick(4096), pause and resume, restart | filtered traces identical |
| F7 | filter chosen before the start against chosen in the middle, history complete | identical |
| R1 | raw snapshots with and without a filter, with faults | bit-identical values, qualities, times |
| R2 | EcgAnalysis results with and without a filter | identical; a filtered snapshot is refused by EcgWindowPreparer |
| R3 | ChannelCounts with INVALID, SATURATED and WARMUP spans | exact; accounting equation holds |
| R4 | session: filter changed while running, paused and attached | a new frame appears, also when paused; unknown channel or frequency is refused and nothing changes |
| M1 | reservation for 1, 3 and 12 channels at 1000 Hz | exact; 12 channels stay under 64 MiB |
| G1 | whole suite | no failure; only the reservation numbers in CoreTest change |

# Demo

- Lab: signal scenario (normal with the known gap, gaps, invalid, saturated, out of order and late, drift and mains), display filter (off, high-pass, notch, low-pass), Stop beside Pause and Restart, a legend for the bands, and the sample rate of each channel. All data is synthetic and labelled so.
- Stress: a mixed-rate load (12 channels from 50 to 1000 Hz), display filter on or off, faults on or off; result with updates per second, time between updates, drawing time (p50, p95, largest), publication delay, samples not delivered, memory. The replay publishes 10 times per second by design, so this is an **update rate, not a display refresh rate**, and the 500 ms watermark is a fixed part of the latency.
- Filters: no new controls, only the number of settling samples.

# Device check (Mason MGQ300 only, package dev.sweepwave.demo.benchmark)

Same day, same tablet, default build without ECG files. Baseline APK 6cec12b, then the final APK. Stress screen, Smooth, 15 s, 3 runs each with 3 and 12 channels.

| Id | Check | Pass |
|---|---|---|
| D1 | all samples accounted for in every run without faults | yes |
| D2 | updates missed, 3 and 12 channels | no more than the baseline in the sum of 3 runs, plus 2 |
| D3 | publication-to-post delay p95, median of 3 runs | at most baseline x 1.20 or baseline + 5 ms |
| D4 | Lab: bands for the four states, a span across the seam, a settling band after a gap with a filter, in screenshots | visible and labelled |
| D5 | Stop, Restart, Pause, filter and scenario changes by script | state as expected, no crash |
| D6 | 12 mixed channels with faults and filter, 30 s | samples match the expected counts; numbers reported, no limit |

No log is cleared, no setting changed, no other app touched. Without an eligible device the check is reported as not done.

# Results (2 January 2027)

Code 04070ed..488ca2a. Synthetic data only; no clinical meaning.

## JVM

478 tests, 0 failures, 7 skipped (the same optional native and data tests as before): waveform-core 287, ecg-native 191. The Python tools are unchanged, 567 tests pass. S1 to S6, F1 to F7, R1 to R4, M1 and G1 pass. Of the existing tests only the three reservation numbers in CoreTest changed.

- R2 runs EcgAnalysis in a live session with a fake detector computed from all samples, with and without a filter: same windows bit for bit, same outputs, same refusals. No real model runs in this test.
- Reservation: 4,887,077 bytes per 1000 Hz channel (was 3,806,978); 15,007,599 for 3 and 58,991,292 for 12 channels (was 46,030,104). Limit 67,108,864.
- No JVM test covers waveform-android or the demo screens; they were built and checked on the tablet.

## Tablet (Mason MGQ300, Android 14, USB power, battery 100%)

Baseline APK 6cec12b, sha256 7ff572df...b18af. Final APK 488ca2a, sha256 c6bc64132a8423890ccf9cca9ced1d15904c4ace818665fbb2f0f46402e08cf4, no ECG or model files. Smooth, 15 s, 3 runs each.

| | 3 channels, baseline | 3 channels, final | 12 x 1000 Hz, baseline | 12 x 1000 Hz, final |
|---|---|---|---|---|
| samples accounted for, each run | 8,028 of 8,028 | 8,028 of 8,028 | 180,012 of 180,012 | 180,012 of 180,012 |
| updates missed, 3 runs | 0 of 453 | 0 of 453 | 264 of 453 | 265 of 453 |
| delay p95, ms | 22.0 / 21.2 / 20.8 | 20.7 / 20.8 / 20.9 | 442.6 / 440.5 / 442.7 | 472.1 / 474.8 / 463.5 |
| updates per second | not measured | 10.0 | not measured | 3.9 |
| time between updates p50 / p95 / max, ms | not measured | 104 / 110 / 131 | not measured | 304 / 389 / 446 |
| drawing time p50 / p95 / max, ms | not measured | 2.9 / 4.2 / 9.4 | not measured | 267 / 364 / 421 |
| memory PSS after, MB | not measured | 96 to 100 | not measured | 159 to 161 |

Where three runs gave different values, the last three rows show the largest (time and drawing) or the range (memory).

| Mixed load, 12 channels from 50 to 1000 Hz, filter on, all states, 30 s | |
|---|---|
| samples | 114,159 valid of 136,062; 16,395 invalid and 5,508 missing, as planned |
| updates | 217 of 301 posted, 7.1 per second |
| time between updates p50 / p95 / max | 153 / 176 / 181 ms |
| drawing time p50 / p95 / max | 128 / 151 / 155 ms |
| delay p95, largest replay lag | 239 ms, 109 ms |
| memory PSS before, after | 116, 123 MB |

| Id | Result |
|---|---|
| D1 | pass |
| D2 | pass: 0 (limit 2) and 265 (limit 266) |
| D3 | pass: median 20.8 ms (limit 26.2) and 472.1 ms (limit 531.1). With 12 channels the delay is 5 to 7% longer than the baseline median in the three runs; the cause was not isolated |
| D4 | pass, screenshots: all four states labelled, a gap across the sweep seam, settling band after gaps |
| D5 | pass: Pause, Resume, Stop, Start, Restart, sweep and scroll, filter change while paused and running, scenario changes, filter and view change while stopped and then Start, Stop in a stress run; no crash recorded for the app |
| D6 | pass |

All results come from the final APK. Commits after 488ca2a change only tests and documents.

12 channels of 1000 Hz did not keep up with 10 updates per second before this work and do not now: about six of ten updates are skipped. No sample is lost. Drawing takes the time.

## Found on the tablet and corrected

- With the high-pass filter the pleth is centred on zero and the fixed axis cut its lower half off. Its range is now -0.6 to 0.6 in that case, same scale.
- The word SATURATED did not fit into a 0.6 s band. The label is a little smaller now.

## Limits and open points

- The traces have fixed axis ranges. A value outside is cut at the edge, for example a filtered pleth peak during strong drift. Since the [next milestone](rendering-integrity.md) a white bar on the edge marks this; it is a property of the view, not a sample state.
- A band that is too narrow for its word has only its colour and the legend; the seam can split a band into two narrow parts.
- SETTLING from the source and from the filter share one label. Where no line is drawn under it, the source had not settled.
- With the 0.05 Hz high-pass respiration needs 20.7 s to settle, so with gaps every 3.6 s it never leaves SETTLING. This is the rule, not a fault.
- The settling rule is for the decay of the filter, 1% of the input range in the tested signals. It says nothing about the shape of a filtered ECG, which a 0.5 Hz high-pass changes also after settling.
- The Filters screen showed settling values without a band; it has one since the [next milestone](rendering-integrity.md).
- Skipped: RasterProbe and plannerMicrobench. Rotation was not tested on the tablet, because that would change a device setting. No long run, no battery or thermal test, no measurement of when the panel shows a frame, and only one device.
- SATURATED comes from the source or the scenario. The SDK does not detect saturation in values.

## Who did what

Qwen 4 35B (Andorra) wrote the code and tests in tasks s1, s1r1, s2, s2r1, s3, s4, s5a, s345r1, s345r2, s5b, s6, s56r1, s56r2, s7 and s8 (two added tests). Opus wrote this contract, the briefs and this report, reviewed and ran everything, and made small direct edits: one line in FilterSettlingTest, two removed `true` lines in DisplayTraceTest so that it really waits for the right frame, and in WaveformView the label colour (2 lines), the order of 2 lines and the label size.
