# Recording durability and import

Status: contract frozen before the code was written. Results are added below when the work is done. It extends [recording.md](recording.md); the rules there stay valid unless this page says otherwise. Synthetic data only, research and education only.

# Problem

A running recording was only in memory, so it was lost when the app died. Files could be exported but not imported, and no real document had been written through the system screen.

# Design

**Journal.** While a session is recorded, a second thread copies new raw slots from the recorder into one journal file in the app's private folder, every second. The recorder stays the only place that collects samples; the journal only reads it. The journal copies at most one block of new slots under the recorder's lock; encoding, writing and forcing happen outside it, so the session thread never waits for the disk.

- J1. One writer thread per journal and one journal per recording. The file is created new; an existing file is never opened for writing. The folder entry is forced to disk where the system allows it.
- J2. The journal is a sequence of blocks: a header block (note and channels), data blocks (a run of slots per channel: value bits and state), and one end block. Every block has its length, its number and a CRC32 over all its bytes. After each block the data is forced to the disk; only then do its slots count as journaled.
- J3. Time stamps are not stored per slot; they follow from the channel's exact grid and the slot number, as everywhere. Value bits are stored as they are.
- J4. Backpressure: there is no queue that can overflow. If the disk is slow, the writer falls behind and takes more slots in its next blocks (at most 65,536 slots per block). `journaled` and `recorded` counts show the distance. Memory and file are bounded by the recorder's limit of 1,000,000 slots: about 10 MB.
- J5. If writing fails (for example disk full), the journal stops for good, says so with the reason, and keeps what it wrote. The recording goes on in memory, and the screen says from which point it is not protected.
- J6. The end block says how the recorder ended: ENDED, STOPPED, FULL or FAILED, and the slot count of every channel.
- J7. Order at the end: shut the session down and wait for it, write the remaining slots and the end block, then take `recording()`. All of it off the main thread. Waiting for the journal is limited to 5 seconds; a stuck disk never keeps the recording in memory from being used. Slots and the end state are taken under one lock.

**Recovery.** Limits are checked before anything is allocated: a file of at most 64 MiB, a block of at most 1 MiB, 65,536 slots per data block and 1,000,000 in all, 12 channels. `RecordingJournal.recover(file)` reads blocks until the end of the file or the first block that is cut, damaged or out of order. Everything before it is used, nothing after it.

- R1. A journal with a valid end block whose counts fit gives the same recording as the recorder had, with the same ending.
- R2. Every other journal gives a recording marked **incomplete, RECOVERED**. It is a true beginning of the original: no slot is invented, changed or moved. How much was lost after the last block cannot be known and is never given as a number.
- R3. A journal without a valid header block, or without a slot in every channel, gives a `RecordingException`; nothing is saved. The screen then offers only to delete it.
- R4. Recovery never changes the journal. The journal is deleted only after the recovered recording is saved and read back, or when the user deletes it.
- R5. Journal and recording share one name (`name.journal`, `name.csv`). If the app dies after saving and before deleting, the next start finds both: when the saved file is valid and equals the recovered journal, the journal is removed without a question. Otherwise it is offered as interrupted and saved under a new name.

**Ending in the file.** `Recording.incomplete` is null, RECOVERED, FULL or FAILED.

- E1. A recording without this mark is written exactly as before: format version 1, same bytes.
- E2. A recording with the mark is written as format version 2, which differs in two lines only: the first line ends in 2, and `# incomplete=RECOVERED` (or FULL, FAILED) follows it. An older reader refuses it with UNSUPPORTED_VERSION instead of showing it as complete.
- E3. Version 1 files are read as before. Version 2 without a valid mark is MALFORMED. Version 3 and higher is UNSUPPORTED_VERSION.
- E4. The mark is part of `sameAs`, is shown in the replay, and survives import and export.

**Files.**

- S1. Saving stays: temporary name, force to disk, read back, compare, rename. One lock for the whole process covers saving, importing, cleaning up and creating a journal; an existing name is refused under that lock, and after the rename the folder entry is forced to disk where the system allows it.
- S2. At most 10 recordings and at most one journal. A new recording cannot start while an interrupted one waits; the user recovers or deletes it first. A journal that is being written is known to the process and is never offered, cleaned or deleted by a second screen.
- S3. A failed save keeps the recording in memory and its journal on disk.

**Import.** A button opens the system document picker (all types, because apps name CSV types differently; local documents only). The strict reader is the gate. The app gets one document, chosen by the user, for reading only.

- I-1. The document is read with the same strict reader (64 MiB, 1,000,000 slots, 12 channels, 2,048 bytes per line). The size given by the other app is not trusted. Nothing is saved unless the whole file is valid.
- I-2. It is saved under a new name made by the app (`imported-` and the time). The document's name is not used. Nothing is overwritten; 10 files stay the limit.
- I-3. Cancel closes the stream and frees the screen at once, also when the other app does not answer; a late result is dropped. Then nothing is saved. Every refusal is shown with its reason. Texts from the file are shown with control and direction characters replaced. Imported files are labelled "Imported, origin not checked".
- I-4. No permission is added, no network, and no lasting access to the document is kept.

**Export** stays an explicit tap followed by the system's create-document screen, local places only.

# Tests (frozen)

| Id | Test | Pass |
|---|---|---|
| U1 | journal of sessions with all scenarios, mixed rates, special values (-0.0, smallest, NaN bits, infinities) | recovered recording equals `recording()` of the recorder |
| U2 | journal cut at every byte length | a true beginning with the mark, or R3's exception; never another result |
| U3 | every single changed byte of a small journal; blocks swapped, repeated, left out; random bytes; a length field of 2 GB | a true beginning or an exception; no large allocation |
| U4 | disk full after every possible number of blocks and inside a block, by a stream that fails; also a failing force | J5; the session runs on, `recording()` is complete, the journal gives a true beginning |
| U5 | a disk that blocks for seconds | the session is not delayed, no slot lost, the journal catches up; the lag is reported |
| U6 | a second Java process records with a journal and is killed without warning, at several moments | the parent recovers a true beginning, not shorter than the last count the child reported as journaled; or R3's exception when a channel had no slot yet |
| U7 | stop, restart, close, error and slot limit while journaling; closing twice | right end mark |
| U8 | version 1 bytes unchanged; version 2 round trip for the three marks; bad marks | E1 to E4 |
| U9 | save with disk full at every stage; two threads saving the same name; existing name; cleaning while another thread saves; death between saving and deleting the journal (R5); a live journal seen by a second instance | no partial or overwritten file, no temporary file left, no second copy |
| U10 | import: every reason of the format table, a stream that fails, a stream closed by cancel while reading, endless stream | nothing saved, right message |
| U11 | largest recording (1,000,000 slots, 1 and 12 channels) on the desktop: journal, recovery, file | equal; sizes reported |
| U12 | the whole existing suite; one test changes on purpose: the unknown version in it becomes 3 | no failure |
| M1 | tablet: app process ended during a recording, app started again, recovered, compared slot by slot with the synthetic source | true beginning, marked RECOVERED |
| M2 | tablet: export to a new document in Downloads with a unique name, compared with the private file, read on the desktop, imported through the picker | same bytes, same samples |
| M3 | tablet: a damaged copy of that test document is refused | clear message, nothing saved |
| M4 | tablet: recording time cost of the journal | reported, no limit set |
| B1 | battery soak of at most 20 minutes, only if the tablet already runs on battery, starting above 30 %; stops below 30 %, at a thermal status above 0 or when the tablet is not reachable | otherwise deferred and said so |
| A1 | APKs: no model, recording or ECG library; permissions as before | checked |

The one change of an old rule: `UNSUPPORTED_VERSION` now starts at version 3.

**What the tests do not show.** Ending a process does not test the force to disk, because the system still has the data. Recovery after the death of the app is tested; after a power loss it is not. Expected loss is about one second of waiting plus the 0.5 seconds after which a slot is final, and more if the disk is slow.

A replay of a marked recording that is recorded again gives a new recording without the mark.

Not part of this work: live sensors, encryption, network, AI, a history of several interrupted recordings, repairing damaged files.
