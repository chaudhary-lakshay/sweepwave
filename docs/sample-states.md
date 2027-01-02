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
