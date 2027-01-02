# ECG window check: audit of filters and gaps, and a bounded experiment

Status: finished. The sections up to "Results" were committed before any candidate was run on set A, E1, E2 or the synthetic challenges; no rule, grid or limit changed afterwards.

**Outcome: R (accept windows with two kinds of beats) fails its choice rule and is dropped. H (refuse repeated values) passes its limits and is recommended for a later test on new records. What that shows is few false refusals on seen records; that it finds exactly repeated values follows from its definition, and real dropouts are untested. Both are off. The app keeps the present check.**

Offline research only. No app, Kotlin, device, screen or default changes. No training, no download. Not for diagnosis.

**Everything here is exploratory.** All records were seen before. The refused windows of E1 and E2 were described (below) before the limits were set, and candidate values were explored on set D. No result here is a held-out accuracy claim.

Sets: **D** = INCART I01 to I08, **A** = 22 seen MIT-BIH development records, **E1** = INCART I09 to I22, **E2** = 18 INCART records of patients 12 to 29. Windows, owned spans, matching and the detector ("original") as in docs/ecg-external-validation.md. Noise: the "em" recording at 12 and 6 dB as in that document.

# Audit: filters and gaps

| Stage | What it does | Filter | Missing data |
|---|---|---|---|
| Arrival (SessionEngine, PendingStore) | one slot per sample number | none | a slot not filled at the watermark becomes NaN, MISSING. A late sample is counted and dropped. Of two different values the first stays (CONFLICT) |
| Store (TraceStore, 30 s in memory) | values and quality per slot | none | kept as stored. There is no long-term recording in this repository |
| Prerecorded (PrerecordedTrace, incart_score.py) | record to mV | none | NaN becomes MISSING. The marker -32768 becomes NaN here, but INVALID in EcgGateBench |
| Analysis (EcgWindowPreparer) | window check, then 500 Hz by windowed sinc | resampling only | any MISSING, other non-VALID or non-finite sample refuses the whole 10 s window. Nothing is interpolated |
| Detector (qrs_detect.py) | band-pass on its own copy | symmetric, no delay | only complete windows |
| Events (EcgEventStitcher, QrsRate, BeatIntervals) | joins windows | none | a refused window is UNOBSERVED, not "no beats". Rates and intervals stay inside one analysed span |
| Drawing (FramePlanner, PixelEnvelope) | lines between two VALID neighbours | none | no line across any non-VALID sample |
| Filters screen (DisplayFilter in FilterActivity) | synthetic example only | high-pass 0.5, notch 50 or 60, low-pass 40 Hz, causal | a gap stays a gap; the filter starts again after it |

Display filtering and analysis are separate: outside tests, DisplayFilter is used only by FilterActivity, and EcgWindowPreparer reads the unfiltered store. The original samples are never changed.

Weak points found by reading, to be measured below:

1. **Undeclared gaps.** If a source repeats the last value, or writes 0, instead of declaring a gap, only FLAT can see it. FLAT needs a 2 s span on a 0.5 s grid, so a repeated value is certain to be seen only from 2.5 s.
2. **Clipping** is seen only as 20 ms of exactly equal samples at the window maximum or minimum. Short or slightly noisy clipping passes.
3. **Restart after a gap.** DisplayFilter marks its first values after a gap as VALID. The quality WARMUP exists but this filter never sets it, so the restart is not visible as such.
4. **Only MISSING gets a "no samples" band** in the annotation view. INVALID and SATURATED break the line without a band.
5. **One missing sample costs 10 s.** It refuses every window that contains it: on average 10 s plus the gap length of owned time.

# Description of the refused windows (seen records)

An independent program of the reviewer repeats the window check. All 18,516 decisions (D, E1, E2 and the noise sets) equal Kotlin's. None of these records has a missing or invalid sample on lead II, so they say nothing about real gaps.

First failing check, windows, and V beats lost:

| Set | Windows | Kept | BASELINE | MOTION | RANGE | NOISY | V beats refused: BASELINE, MOTION, RANGE, NOISY |
|---|---|---|---|---|---|---|---|
| D | 2392 | 1151 | 209 | 891 | 11 | 130 | 187, 610, 6, 36 |
| E1 | 4186 | 3165 | 362 | 610 | 41 | 8 | 567, 172, 42, 1 |
| E2 | 5382 | 4126 | 304 | 845 | 55 | 52 | 371, 1806, 68, 11 |

- Refusals come in short runs: the median is 2 windows. The longest are 146 windows (D), 57 (E1) and 40 (E2).
- FLAT and CLIPPED never fire.
- BASELINE and RANGE: 84 to 97% of the power is below 0.7 Hz (medians), the block medians move by 3 mV and more, and the largest step between two seconds is about 1.5 mV or more.
- NOISY is not mains hum: the 50 Hz share is at most 6% in nine of ten windows. In D it is a weak lead (median QRS 0.39 mV, against 1.44 mV in kept windows).
- MOTION has two parts. **Kurtosis alone** (443 windows in E1): beats nearly alike, but small (median 0.77 against 2.10 mV) with much power from 0.7 to 5 Hz. **Template alone** (170, 113 and 494 windows in D, E1, E2): 81%, 42% and 69% of them hold a V beat.
- Inside one record, a window with a V beat fails the template check more often in E1 and E2 (odds ratio 1.6 in both), not in D (0.9).

Detector against the reference marks in the refused windows. This is agreement with marks. **It is not a measure of signal quality:** a mark can exist in an unusable signal.

| First failing check | Set | False per hour | Missed beats |
|---|---|---|---|
| kept windows | D, E1, E2 | 15, 27, 14 | 0.2, 0.3, 0.1% |
| BASELINE | D, E1, E2 | 161, 13, 182 | 0.5, 0.3, 0.7% |
| MOTION, template alone | D, E1, E2 | 35, 21, 27 | 0.0, 0.2, 0.1% |
| MOTION, kurtosis alone | D, E1, E2 | 46, 27, 47 | 1.7, 0.1, 0.1% |
| MOTION, both | D, E1, E2 | 151, 11, 272 | 1.5, 0.7, 1.5% |
| NOISY | D, E1, E2 | 346, 150, 669 | 5.8, 0.0, 1.5% |

Consequence: the baseline check is not touched, because in D and E2 these windows do carry many false events, and a moving baseline changes levels and shapes. That also means that most V beats refused in E1 stay refused.

# Experiment

## Candidates

Everything else in the check stays: order, all other limits, samples. A candidate only changes a decision.

- **R (repeat)** replaces the template mismatch. Today each beat is compared with the median beat, so two kinds of beats in one window look like motion. R asks if each beat has a similar partner in the same window. Beats, their 31 points and the 100 Hz signal are those of EcgMotionMetrics. For each beat take the largest correlation with any other beat; repeat mismatch = 1 minus the 25th percentile (linear interpolation) of these; fewer than 3 beats gives 2. MOTION when inverse kurtosis > 0.1426 or repeat mismatch > T. T from 0.04, 0.06, 0.08, 0.10, 0.12, 0.14, 0.16, 0.18, 0.20, 0.25.
- **H (held)** only adds a refusal: HELD when at least h of consecutive raw samples are exactly equal (time of the last minus the first). h from 100, 200, 300, 500 ms. Checked after FLAT.

Known limits of R: an artifact that repeats with the same shape passes, a single V beat of its own shape is tolerated only by the 25th percentile, and two noise bumps can be alike by chance.

## Label of a noisy window

Independent of marks and detector. In the noise sets the added noise is known: mixed minus clean. A window is **noisy** when the RMS of the added noise about its mean in the worst 2 s span (0.5 s grid) is at least 0.177 of the record's QRS amplitude, which is a local 6 dB in the definition of noise_mix.py. Noise already in the record is not in the label.

## Choice, on D and A, one round

Largest T for which all hold in D and in A separately, against the original:

1. 12 and 6 dB: number of noisy windows kept, noisy share of kept windows, and false events per kept hour, each not higher.
2. Unmixed, kept windows: sensitivity at most 0.001, V and S at most 0.005, PPV at most 0.0005 lower (the earlier limits K2, pooled).
3. Unmixed: found share over all owned spans, all beats, higher.

Smallest h that newly refuses at most 0.5% of the unmixed windows in D and in A. Without such a value the candidate is dropped and the original stays.

## Limits, on E1 and E2, one run

R and H are judged separately. A group with fewer than 30 windows, or fewer than 50 beats, is "insufficient": listed, not judged, not a pass.

| | Limit for R, against the original |
|---|---|
| Q1 | E1 at 12 and at 6 dB: noisy windows kept, and their share of kept windows, not higher |
| Q2 | E1 at 12 and at 6 dB: false events per kept hour not higher; at least 70% of windows refused at 6 dB (the earlier G2) |
| Q3 | E1 and E2 unmixed, kept windows: sensitivity at most 0.001, V and S at most 0.005, PPV at most 0.0005 lower |
| Q4 | Newly kept windows alone: unmixed E1 and E2 at most 5% false and 5% missed, relative to the marks; E1 at 12 and 6 dB not more false events per hour than the original's kept windows |
| Q5 | Synthetic challenges: in no cell more windows kept than by the original on the same windows. On windows that only R keeps, the kept share in a cell is at most 0.05 above the original's share on its own windows. Declared gaps: none kept |
| Q6 | Coverage: found share over all owned spans at least 0.02 (all) and 0.03 (V) higher in E1 and in E2; in no record more than 0.02 lower (all) |

| | Limit for H |
|---|---|
| H1 | E1 and E2 unmixed: at most 0.5% of windows newly refused, in no record more than 2%; no window newly kept |
| H2 | Repeated values longer than h plus 50 ms: at least 95% refused |

A candidate is **recommended for a later test on new records** only when all its limits pass. It stays off by default in every case, and the app keeps the present check. Otherwise the failure is reported and the original stays. Nothing is tuned after this run.

## Synthetic challenges

An artifact is added to a **copy** of a seen window; the result is a test signal, never ECG data. Base windows: kept by the original in D, E1 and E2, unmixed, window number modulo 12 equal to 5. The same rule gives the windows only R keeps, without the modulo. Positions come from a fixed seed. Applied to the raw samples, before the check.

| Artifact | Levels |
|---|---|
| declared gap (NaN) | 1 sample, 0.1, 1, 3 s |
| last value repeated | 0.1, 0.25, 0.5, 1, 2, 3 s |
| zeros written | 0.1, 0.5, 1, 2, 3 s |
| clipping at a share of the largest distance from the median | 0.95, 0.8, 0.5; 0.5 also with random -1, 0, +1 times 0.003 mV |
| baseline sine 0.3 Hz, peak to peak | 1, 3, 5 mV |
| step | 1, 3 mV |
| mains 50 Hz, peak | 0.05, 0.1, 0.2, 0.5 mV; 60 Hz 0.1, 0.5 mV |
| three electrode pops, decay 0.2 s | 1, 3 mV |
| motion burst, 2 s of 1 to 5 Hz noise, RMS | 0.5, 1 mV |

Reported per cell: share kept by each check, and the detector's false and missed events in kept windows. For the original this shows which weak points of the audit are real.

## Distortion

No candidate changes a sample. For the filters that exist, on synthetic beats with known shape (narrow, wide, raised ST) at 257, 360 and 500 Hz, in the steady state: change of the peak (%), shift of the peak (ms), change of the width at half height (ms), change of the ST level (mV). Measured for the display stages (high-pass, notch, low-pass, all), and for the resampler of the analysis path. Also the restart of the display filter after a gap: largest difference from the same filter without a gap, and the time until it stays below 0.05 mV. The Python copy of DisplayFilter is first compared with the Kotlin class.

## Checks

Qwen writes the candidate module and the challenge and scoring tool with tests. The reviewer's separate program recounts all counts. A second run must give identical files. Full JVM and Python suites at the end.

# Results

## Choice, on D and A

Written before E1, E2 and the challenges were run. The reviewer's recount gives the same rows (D, all 4,776 windows), the same values and the same choice.

**R: no value of T meets all conditions, so R is dropped and the original stays.** It is not run on E1 and E2.

| T | Fails on |
|---|---|
| 0.04 | found share, D and A; false per hour, D at 6 dB |
| 0.06, 0.08 | found share, D; false per hour, D at 6 dB |
| 0.10, 0.12 | noisy share and false per hour, D at 6 dB |
| 0.14 | false per hour, D at 6 dB: 333 against 319 |
| 0.16 | noisy share, D at 12 dB: 0.062 against 0.057 |
| 0.18 | noisy windows and share, D and A at 12 dB; false per hour, D at 6 dB |
| 0.20 | noisy windows and share, D and A at 12 dB; false per hour, D at 6 dB |
| 0.25 | noisy windows and share at 12 and 6 dB, D and A; false per hour at 6 dB, D and A, and at 12 dB, A |

What R would have changed, T = 0.14 (the nearest miss), kept windows:

| | Windows kept | V beats found, of all | False per hour | Noisy windows kept |
|---|---|---|---|---|
| D unmixed | 1151 to 1222 of 2392 | 0.410 to 0.526 | 15.1 to 12.3 | |
| A unmixed | 6098 to 6339 of 6600 | 0.741 to 0.945 | 6.9 to 5.7 | |
| D 12 dB | 435 to 344 of 1192 | 0.304 to 0.258 | 154 to 68 | 25 to 19 |
| D 6 dB | 177 to 83 of 1192 | 0.102 to 0.086 | 319 to 333 | 112 to 49 |
| A 12 dB | 2481 to 2174 of 3278 | 0.683 to 0.728 | 336 to 240 | 240 to 186 |
| A 6 dB | 1130 to 792 of 3278 | 0.300 to 0.291 | 692 to 546 | 803 to 528 |

The failing value rests on 83 kept windows (46 false events, against 94 in 177 windows for the original). The rule was fixed before, so this stays a failure. It is a reason to test the idea again under a new protocol with new records, not a reason to change this one.

**H: h = 100 ms.** No window of D or A is newly refused at any h (the longest run of equal samples in D is 39 ms). H goes on to E1, E2 and the challenges.

The first run of the choice was void: the scorer read the INCART beat times in the wrong unit, so D had no beats. The reviewer's recount found it. It was corrected before the run above; no rule changed.

## H on E1 and E2

H passes H1 and H2. All of it is exploratory.

| | Limit | Result |
|---|---|---|
| H1 newly refused, E1 | 0.5% | 3 of 4186 windows (0.07%) |
| H1 newly refused, E2 | 0.5% | 0 of 5382 |
| H1 worst record | 2% | 1.0% (I16, 3 windows) |
| H1 newly kept | 0 | 0 |
| H2 repeated values of 0.25 s and longer | 95% refused | 694 of 694 at each of five lengths (true by definition of H, so a check of the code, not evidence) |

Scored windows and full coverage, original against H:

| Set | Kept | Sensitivity, V, PPV in kept windows | False per hour | Found, all | Found, V |
|---|---|---|---|---|---|
| E1 | 3165, 3162 | 0.9967, 0.930, 0.9944, both | 27.3, both | 0.7465, 0.7462 | 0.562, both |
| E2 | 4126, both | 0.9995, 0.998, 0.9971, both | 14.1, both | 0.7411, both | 0.685, both |

So H does not improve coverage and was not meant to. About a quarter of all beats still lies in refused windows.

Limits of H:

- It sees exactly equal values only. A held value with the smallest noise on it passes.
- The margin to real signals is small: runs of equal samples reach 121 ms in E1 (I16), 51 ms in E2, 39 ms in D and 25 ms in A. A recorder with coarser steps or a strong smoothing filter will have longer ones. h must be checked for each recorder.
- It has not been tested on a real dropout. None of the records used has one.

## Synthetic challenges

694 base windows kept by the original. Windows still kept after the artifact was added; false events per hour and missed beats in those, for the original. H changes only the rows marked.

| Artifact | Kept by the original | False per hour | Missed | Kept by H |
|---|---|---|---|---|
| declared gap, 1 sample to 3 s | 0 | | | 0 |
| value repeated 0.1 s | 687 | 23 | 0.9% | **0** |
| 0.25 s | 688 | 42 | 2.8% | **0** |
| 0.5 s | 679 | 34 | 5.6% | **0** |
| 1 s | 667 | 49 | 12.2% | **0** |
| 2 s | 585 | 41 | 28.1% | **0** |
| 3 s | 0 | | | 0 |
| zeros 0.1 s (97 ms) | 219 | 90 | 0.8% | 218 |
| zeros 0.5, 1, 2 s | 202, 176, 175 | 217, 228, 199 | 4.1, 10.1, 25.8% | **0** |
| zeros 3 s | 0 | | | 0 |
| clipped at 0.95, 0.8, 0.5 | 686, 541, 259 | 19, 24, 25 | 0.3, 0.2, 0.1% | same |
| clipped at 0.5, last digit noisy | 572 | 18 | 0.1% | same |
| baseline 1, 3, 5 mV | 674, 0, 0 | 19 | 0.3% | same |
| step 1, 3 mV | 641, 0 | 152 | 0.4% | same |
| 50 Hz 0.05, 0.1, 0.2, 0.5 mV | 673, 544, 121, 1 | 19, 13, 5, 0 | 0.3% at most | same |
| 60 Hz 0.1, 0.5 mV | 496, 0 | 13 | 0.3% | same |
| three pops 1, 3 mV | 610, 447 | 235, 553 | 0.4, 3.8% | same |
| motion burst 0.5, 1 mV | 346, 68 | 35, 62 | 0.4, 0.2% | same |

What this shows about the present check:

1. **Undeclared gaps are its largest hole.** With 2 s of a repeated value, 84% of the windows are kept and 28% of their beats are missed. To a reader that looks like a pause in the heart rhythm.
2. **Electrode pops pass**, also at 3 mV (64% kept), with up to 553 false events per hour. No candidate here addresses that.
3. **Clipping passes** when it is short or when the last digit is noisy (82% kept at half height). Beats are still found, but the height and shape of the QRS are wrong.
4. Declared gaps, 3 mV baseline movement and strong mains are refused.

## Cost of a declared gap

From the window timing alone (simulation, 20,000 random positions): one missing sample refuses 1 or 2 windows, 10.0 s of owned time on average. 0.1 s costs 10.1 s, 1 s costs 11.0 s, 3 s costs 13.0 s, 10 s costs 20.0 s. This time is marked as not analysed. A recorder that loses one sample every 10 s would have almost no analysed time. Shorter windows or a rule for very short gaps would need their own protocol; filling gaps is not an option here.

## Distortion

The Python copy of DisplayFilter equals the Kotlin class in all 12 cases (257, 360, 500 Hz; four stage sets; two gaps; difference 0). Values at 360 Hz; 257 and 500 Hz differ by at most 0.25% in peak and 0.4 ms in time.

| Path | Beat | Peak | Peak shift | Width | ST level |
|---|---|---|---|---|---|
| High-pass 0.5 Hz | narrow | -5.4% | -0.6 ms | -0.8 ms | -0.06 mV |
| | wide | -16.3% | -6.6 ms | -11.8 ms | **-0.42 mV** |
| | raised ST (0.2 mV) | -4.7% | -0.6 ms | -0.8 ms | **-0.11 mV** |
| Notch 50 Hz | all | 0.0% | 0.1 ms | 0.0 ms | 0.00 mV |
| Low-pass 40 Hz | narrow | -1.4% | 5.8 ms | 0.5 ms | 0.00 mV |
| | wide | 0.0% | 5.5 ms | 0.0 ms | 0.01 mV |
| All three | narrow | -6.9% | 5.3 ms | -0.3 ms | -0.06 mV |
| | wide | -16.3% | -1.0 ms | -11.8 ms | **-0.42 mV** |
| | raised ST (0.2 mV) | -6.2% | 5.3 ms | -0.2 ms | **-0.11 mV** |
| Analysis path (resampling to 500 Hz) | all | 0.0% | 0.0 ms | 0.0 ms | 0.00 mV |

ST level is measured against the value 0.15 s before the peak.

- The 0.5 Hz display high-pass is not fit for reading ST or wide beats: it halves a raised ST segment and makes a wide beat look followed by a deep depression. It is used only on the synthetic Filters screen. It must not reach analysis, and a later ECG screen that uses it must say so.
- **Restart after a gap:** if the signal returns in the middle of a QRS, the high-pass is wrong by up to 1.0 mV and needs 1.4 s to come within 0.05 mV. If it returns between beats, 0.1 mV and 0.4 s at most. These values are marked VALID; WARMUP was never set in the 12 cases. Notch and low-pass: 0.12 mV at most, for no longer than 4 ms.
- H and R change no sample, so they add no distortion.

## Decisions

1. The app and the original check stay as they are. Nothing was adopted.
2. R is dropped under this protocol.
3. H goes, unchanged, to a later test on records that were not seen and that contain real dropouts.
4. Before a real recorder is used: lost samples must arrive as MISSING, never as a repeated value or 0. That is the better fix for weak point 1; H is only a second line.
5. Open, with no candidate: electrode pops, short or noisy clipping, WARMUP after a restart, a "no samples" band for INVALID and SATURATED, one meaning for the invalid marker (MISSING in one loader, INVALID in another).

## Limitations

- All records were seen; every number is exploratory.
- There is no expert label of signal quality. The noisy label covers added electrode motion noise only.
- The challenges are simple models of artifacts, on one lead at 257 Hz, in windows the original already keeps.
- Nothing was measured on a device, and no Kotlin code was changed.

## Checks and attribution

- The reviewer's own programs give the same decisions and counts in all 18,516 INCART windows (D, E1, E2 and the noise sets), the same choice, and the same counts in all 34 challenge cells.
- Kotlin itself gives the same decision in all 13,156 windows of set A. The missed and false counts of set A come from the same code as the checked INCART counts and were not recomputed separately.
- A second run gave identical files for all 14 results.
- Qwen 4 35B (Andorra) wrote gate_lab.py, gate_challenge.py and gate_lab_score.py with their tests, in three briefs (the first two shared two retries, the third used two). Two more corrections of the scorer, for faults that showed only on real data, went out as a fourth brief with one retry. In substance that is four corrections of the scorer, more than the agreed two per brief. The reviewer wrote this document, the briefs, and the separate check programs, and edited none of the Qwen files.
- Faults found in review and corrected before the results above: edge samples counted twice in the resampler, a wrong rate in the distortion rows, a comparison of unmixed with 6 dB values in Q6, the time unit of the INCART beats, and empty values for gap cells.

SHA-256 of the result files (not in Git):

| File | SHA-256 |
|---|---|
| d_none.json | 579d315898b268f487b8922d2f5bcd4b95105e36fc1ea38a533930f119f050fa |
| d_12.json | 12012bb00f8428f167797fe6e414c86fa6917b3505374d891a3812ec1d6c7fbe |
| d_6.json | f9fbacc258564c034aa7944c53808b4adfec1ab722890eee7e4fbd33df12d895 |
| a_none.json | d185edc76c073d30110c61c3d77a72e7e45236ec460b6b8c95d40cfca4ab8c3f |
| a_12.json | ac6d08db67bab9fd567a0589875c585865f51094dd0ac1deb59c63bc056fa39e |
| a_6.json | f536e36cc3edf6559e9b86c2e8e4f4a0e26be93029af08a50e40dcf6b7758dcf |
| choice.json | 886ab9424097a70299257360bf57008324ef076e7244a89a4eb2f625afd6566b |
| limits.json | 3d8103633704ae2e930a56a136153353c57487b3e9ee85028ea47c50d51b70f0 |
| ch.json | 5ef0536fb7021b8ecfd6614dc85423e6ea74dc511d6b814aaaf2fbf6f7aea406 |
| distort.json | 36a4005d4031b53ae4b1370dcd45eccff0b73c571003353bb3cc2fffa69e3967 |
| e1_none.json | 8abf151a33128c2437d63c1003866c54d071e85e8a1fb2b1873cc809e94848a0 |
| e1_12.json | 1cf95d5b2ba5aab97ff8b136f1f2b07defeaefafdc5eb52644446765b76bd669 |
| e1_6.json | 9e3763420892f9de28dccade5a24278f007d76caa505909d76505eccb0195fc5 |
| e2_none.json | ca5d0f6bf42bbb8a7cf3357c82f594fe05404791aaf6c63d49243b615e4ee890 |
