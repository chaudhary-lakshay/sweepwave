# Recording, replay and CSV export

Status: **contract and tests frozen before any code was written** (baseline bba5da4). Results are added at the end.

Synthetic signals, for education and research. Nothing here is for patient data, diagnosis or monitoring.

# What existed before

| Area | Found | Decision |
|---|---|---|
| Sample source | the session could only play its own synthetic generator; no way to give it samples | add one interface, `SampleSource`; the generator already has the needed function |
| Recording | none. `PrerecordedTrace` makes a detached one-channel ECG snapshot for analysis, it cannot be replayed | add |
| File format, reader, writer, export | none | add one text format |
| Replay | `ReplaySession` with accounting, gaps, filters, sweep and scroll | reuse, unchanged rules |
| Display filter | separate derived trace, raw store untouched | reuse; the raw store is what gets recorded |

# Contract

**Ingestion.** `RecordingBuilder(channels).append(channelId, timeNs, value, quality)` takes samples with a timestamp, each channel at its own rate.

- I1. A channel has a fixed rational rate and a first time. A timestamp must be exactly on that grid (`RegularTimeline.timeAt`). Anything else is refused with an error. Nothing is moved, resampled or interpolated.
- I2. Time must increase within a channel. A repeated or older timestamp is refused. Channels may be mixed in any order.
- I3. Skipped grid times become MISSING slots, without a value. They are counted.
- I4. A refused call changes nothing.
- I5. A sample whose value is not finite or is larger than 1e12 in size is kept with its value and marked INVALID, whatever its quality was. This is the rule of the engine. VALID, SATURATED and WARMUP therefore always have a normal number. A MISSING sample may be given; its value is ignored.
- I6. Limits: 1 to 12 channels (and the limits of `ReplayPlan`), 1,000,000 slots in all. The limit is an error, never a silent stop.

This is ingestion into a recording that is played afterwards. It is not a live sensor interface.

**Recording a session.** `SessionRecorder` is given to a `ReplaySession` and copies every committed raw slot, in the session's own thread, after it is final.

- S1. It records one run from its first slot. A recording never starts in the middle, so no time is cut out or shifted.
- S2. It sees the raw store only. Display filters, views, pausing and drawing do not change it.
- S3. It stops by itself at the end of the run, at a stop or restart of the session, when the session closes or fails, and at the slot limit. The state says which. What was recorded until then stays usable.
- S4. `recording()` can be called from any thread at any time and gives an unchangeable copy. If a channel has no slot yet it is an explicit error.
- S5. Nothing is written to disk while recording. If the process dies, the running recording is lost and no broken file is left.

**Replay.** `Recording` is a `SampleSource`; `recording.plan()` is its plan.

- P1. Same ids, kinds, units, rates and timestamps; same value bits and quality in every slot; real time, no compression.
- P2. MISSING slots are not delivered and come out as MISSING. This needs one engine change: a sample that the source itself gives as MISSING is skipped before it is counted as attempted. After a full replay valid, invalid, saturated, warmup and missing of each channel equal the recording.
- P3. Recording a replay, with the same note, gives the same file, byte for byte, on the same Java runtime. Different runtimes may write other digits for the same number; the value bits are always equal.
- P4. Only the final slots are kept. A sample that came too late is MISSING in the recording; the counters for late, repeated and conflicting samples are not stored.
- P5. A source that throws, or returns another slot than asked for, ends the session with an explicit error (`status().error`, `CLOSED_WITH_ERROR`). A problem in the recorder never ends the session.

**File.** One ASCII text file: a CSV with its manifest in `#` lines. The same file is stored and exported.

```
# sweepwave-recording 1
# note=synthetic%2C+research+only
# channel=0 id=ECG kind=ECG unit=mV rate=360/1 first_time_ns=0
channel,sequence,time_ns,value,quality
0,0,0,-0.0,VALID
0,1,2777777,,MISSING
# end channel=0 slots=2 valid=1 invalid=0 saturated=0 warmup=0 missing=1
# crc32=a0e3ffdf
```

- F0. The rows are written channel by channel, each in time order; then one end line per channel; then the CRC. Lines end with a line feed.
- F1. Note (at most 200 characters), id and unit are URL-encoded UTF-8; no unit means no `unit=`. Values are Java decimal text that reads back to the same 64-bit number, including -0.0 and the smallest numbers. NaN, Infinity and -Infinity are written as such; the payload bits of a NaN are not kept.
- F2. `invalid` counts INVALID, SATURATED and WARMUP together; `saturated` and `warmup` are parts of it, as in `ChannelCounts`.
- F3. The raw samples are exported, never filtered values.
- F4. The CRC covers all bytes before its line. It finds damage, not manipulation.

**Reading.** `Recording.read(stream)` returns a complete recording or throws `RecordingException` with a reason; there is no partial result.

| Reason | When |
|---|---|
| NOT_A_RECORDING | first line is not this format |
| UNSUPPORTED_VERSION | other version number |
| TRUNCATED | the end lines are missing or the last line is cut |
| CORRUPT | CRC or counts do not fit |
| MALFORMED | bad line, unknown or repeated key, wrong order, time not on the grid, bad number, value with MISSING or none without it, a value that is not finite or too large without INVALID, data after the end |
| TOO_LARGE | more than 64 MiB, 1,000,000 slots, 12 channels or 2,048 bytes in a line |

Reading never allocates from a number in the file before the limit is checked. The file is only parsed as text; nothing in it is executed, and no path or name from it is used.

**Android demo.** One new screen, Recordings: record a synthetic signal, stop, replay, export, delete. Labelled synthetic and research only.

- D1. Files only in the app's private folder, at most 10. Written to a temporary name, read back and compared, then renamed. A leftover temporary file is removed.
- D2. Export only after a tap, through the system's own "create document" screen. No permission, no network, no sharing provider. Cancel and errors are shown.
- D3. Leaving the app pauses; rotation keeps the recording; Back with an unsaved recording asks first; file work is off the main thread. A failed export tries to delete the unfinished document and says so.
- D4. Manifest permissions unchanged, AI parts stay behind their build option.

# Tests (frozen)

| Id | Test | Pass |
|---|---|---|
| T1 | round trip of special values: 0.0, -0.0, smallest, largest allowed, 1/3, repeated values, NaN and infinities as INVALID; the same given as SATURATED and WARMUP; longest id, unit and note in non-Latin letters; 1 Hz and a late first time | same bits (NaN as NaN), qualities, times |
| T2 | session with 360, 125 and 50 Hz and all scenarios; 12 mixed rates incl. a fractional rate and different first times | recording equals the raw samples of the source slot by slot; counts equal `status()` |
| T3 | record, write, read, replay, record again | files byte-identical; replay counts equal |
| T4 | same run with and without display filter, view, pause | same file |
| T5 | ingestion rules I1 to I6, each refusal changes nothing | exact errors |
| T6 | every truncation point of a small file; every single changed byte of it | always an exception, never a result |
| T7 | each reason of the table; wrong CRC; counts that lie; limits with an endless stream | right reason, bounded reading |
| T8 | stop, restart, close, error and slot limit while recording; `recording()` from another thread | right state, usable copy |
| T9 | a source that returns a wrong slot or throws | session ends in an explicit error, the recorder says failed |
| T10 | whole existing suite unchanged | no failure |
| T11 | the quickstart code of the README is compiled and run as a test | passes |
| T12 | tablet: record all states with a filter, save, read, replay, compare, copy through the export function to a private file; cancel the system screen; rotation by the app's own orientation request | equal, no crash |
| T13 | APK: no model, recording or data file; permissions as before | checked |

# Results, 2 January 2027

**Tests.** 545 tests, 0 failed, 7 skipped (the `ecg-native` tests without their desktop library); 50 of them are new. The 495 earlier tests are unchanged. The build with the optional AI option compiles.

**Does a broken program fail the tests?** Eight faults were put into the code on purpose: no size limit, no CRC check, end counts not compared, time not compared, restart not noticed, values changed slightly, a fault mark over a missing sample, no file limit. Six were caught by the first tests. The fault mark and the size limit got a test afterwards, which fails with the fault.

**Tablet** (Mason MGQ300, benchmark app, no device setting changed):

- T12, run five times, passed each time: 12 seconds of all sample states with a display filter, saved, read, replayed in real time and recorded again. Same samples, same file bytes. The export function wrote an identical copy to a private file. A cut file and a file with one changed byte were refused. About 264 KB; saving with read-back 191 to 208 ms, reading about 70 ms, exporting 73 to 78 ms.
- Runs that stopped at the same slot have the same CRC (three runs at one slot, two at another).
- By hand through the screen: record, Back asks first, stop, save, replay to the end ("Replay counts equal the recording"), delete.
- Rotation in the middle of a recording: it went on without a lost slot beyond the planned gaps. Home button: paused with its data and could be resumed.
- The system's create-document screen was opened and left with Back: "Export cancelled."

**APK (T13).** Default 9,269,425 bytes, sha256 `e9a2aebfe4514bf245e1b2ff6347b2457dbaee386b0fb7f2c6e3ab6e48d16420`. Benchmark 6,772,496 bytes, sha256 `bf301bd42dbd8054d4a6ee7b75f9d4f354c3757ae4a2889c75a7835b31270edc`. Neither contains a model, recording or data file. Permissions as before: only the app's own receiver permission that AndroidX adds.

**Found in review and corrected.** The screen did not say when the recorder had failed or was full. A failed save threw the recording away. Discard left the session running. The read-back stream stayed open. An endless list of channels was not stopped.

# Limits

- A running recording is only in memory. If the app dies, it is lost.
- No document was written through the system screen on the tablet, because that would put a file in the user's folders. The same export function was checked with a private file. Errors of other storage apps, and the deletion of an unfinished document, are not tested.
- Full disk, and the largest file (1,000,000 slots), were not tried on the tablet. On the desktop the largest recording with 1, 3 and 12 channels is written and read back, and the size and slot limits are tested.
- The file does not say whether the run ended, was stopped, failed or was full. The recorder state and the screen say it.
- There is no import screen. `Recording.read` can read any stream that an app opens itself.
- Counters of late, duplicate and conflicting deliveries are not in the file. A late sample is a missing slot there.
- The decimal text of a number can differ between Java versions. The value read back is the same; byte-identical files are only promised on the same runtime. Files were not exchanged between tablet and desktop.
- Recorded sessions are synthetic. This is not a live sensor interface.
- A benchmark-only start option turns the Recordings screen once, for the rotation check.

# Who did what

Code, tests and the README were written by Qwen 4 35B (Andorra) from written tasks. Planning, contract, review, test runs, tablet checks, these results and small corrections were done by Claude Opus. The small corrections: compile errors, the channel limit while reading, the count of invalid slots, the end-line reason, closing the read-back stream, the test for missing samples, the label and comments in the example, the rotation option, and wrong statements in the README.
