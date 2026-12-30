# Reference comparison

Moody G, Mark R (2005). [MIT-BIH Arrhythmia Database v1.0.0](https://physionet.org/content/mitdb/1.0.0/), PhysioNet, DOI [10.13026/C2F305](https://doi.org/10.13026/C2F305). See also the [WFDB signal formats](https://physionet.org/physiotools/wag/signal-5.htm).

## Reproduce on Windows

Obtain any registered record's `.dat` and `.hea` files outside the checkout; the repository and APK never contain recordings. Registered records live in `MitBih.CATALOG` (`waveform-core/src/test/kotlin/dev/sweepwave/poc/MitBihRecord.kt`). Records 100, 101 and 103 are registered from the published PhysioNet SHA256SUMS hashes for both files, with the first values and checksums independently recomputed against the published data: all three are MLII, 650,000 samples at 360 Hz, format 212, gain 200, ADC zero 1024 and 11-bit ADCs.

Single record (retained behavior): set `SW_RECORD` to the absolute `.dat` path. The record id is taken from the file name.

```powershell
$env:SW_RECORD = 'C:\path\to\100.dat'
.\gradlew.bat :waveform-core:referenceBench
```

Multiple records: set `SW_RECORDS` to comma-separated `id=path.dat` pairs, or pass the same pairs via `--args`. Each `.hea` file is read from the same directory with the same stem.

```powershell
$env:SW_RECORDS = '100=C:\path\to\100.dat,101=C:\path\to\101.dat,103=C:\path\to\103.dat'
.\gradlew.bat :waveform-core:referenceBench
```

Registering a new record is deliberately manual: a human verifies the published PhysioNet SHA256SUMS entries for both files and the header values and decoded checksums, then adds a catalog entry. Unregistered ids and mismatching hashes fail closed: the record is reported and skipped, never measured. Duplicate ids in one run are rejected.

Before use, every record must pass all of: SHA-256 of the `.dat` and of the `.hea` against the catalog; the header record name and both signal file names against the requested id; header lead of the first signal (the only channel decoded; the second signal carries V5, V1 or V2 on the registered records), WFDB format (212 only on both signals), sample rate, gain, baseline (ADC zero), ADC resolution (11) and block size (0) against the registered spec; data length against the sample count; the absence of the format-212 invalid-sample marker (-2048, never converted to a voltage); the header initial value and decoded first sample; and both the header checksum and the 16-bit wrapped checksum of the decoded first lead against the registered checksum. Each check prints a `CHECK <id> <name> PASS|FAIL` line, followed by `REJECTED` or per-row `REF <id> ...` results and a final `REF <id> DONE` line. After all records, if at least two passed and none was rejected, `AGG` lines print the unweighted mean and the min and max of total, distortion, residual and centered per hz and mask across accepted records; they describe these recordings only. Any failure exits non-zero after all requested records are reported. The runner reads 650,000 samples at 360 Hz from format 212, converting to mV with the registered gain and baseline (200 and 1024 for the registered records). The task is independent of the Android builds and ordinary unit tests.

This is a recovery experiment. The original recording is the target and may contain its own noise. Add 0.15 mV at 0.5 Hz and 0.06 mV at the stated mains frequency. Compare at original timestamps without lag compensation, including startup. Each row runs from fresh filter state. Mask bits 1, 2 and 4 enable 0.5 Hz high-pass, matching notch (Q 30) and 40 Hz low-pass in that order.

Total, Change and Noise follow the README definitions. Bias is mean signed error. Centered is RMS after subtracting that single mean error over the entire record. All five are in mV.

| Hz | Filter | Total | Change | Noise | Bias | Centered |
|---|---|---|---|---|---|---|
| 50 | Bypass | 0.114238 | 0.000000 | 0.114238 | 0.000022 | 0.114238 |
| 50 | HP | 0.325287 | 0.313637 | 0.086155 | 0.306280 | 0.109563 |
| 50 | N | 0.106278 | 0.006680 | 0.106068 | 0.000022 | 0.106278 |
| 50 | HP + N | 0.322524 | 0.313653 | 0.074985 | 0.306280 | 0.101067 |
| 50 | LP | 0.149477 | 0.103007 | 0.108340 | 0.000025 | 0.149477 |
| 50 | HP + LP | 0.336919 | 0.327699 | 0.078166 | 0.306282 | 0.140376 |
| 50 | N + LP | 0.149232 | 0.104984 | 0.106067 | 0.000025 | 0.149232 |
| 50 | HP + N + LP | 0.336771 | 0.328285 | 0.074985 | 0.306282 | 0.140021 |
| 60 | Bypass | 0.114238 | 0.000000 | 0.114238 | 0.000022 | 0.114238 |
| 60 | HP | 0.325287 | 0.313637 | 0.086155 | 0.306280 | 0.109564 |
| 60 | N | 0.106320 | 0.007320 | 0.106068 | 0.000022 | 0.106320 |
| 60 | HP + N | 0.322550 | 0.313680 | 0.074985 | 0.306280 | 0.101149 |
| 60 | LP | 0.148666 | 0.103007 | 0.107218 | 0.000025 | 0.148666 |
| 60 | HP + LP | 0.336559 | 0.327699 | 0.076604 | 0.306282 | 0.139512 |
| 60 | N + LP | 0.148832 | 0.104414 | 0.106067 | 0.000025 | 0.148832 |
| 60 | HP + N + LP | 0.336602 | 0.328112 | 0.074985 | 0.306282 | 0.139614 |

The table above is record 100. The three-record run reproduces those rows exactly.

### Records 100, 101 and 103

Run on 2026-12-30; all 17 checks passed for each record. Cells show the unweighted mean across the three records, with the minimum and maximum in parentheses, in mV. Noise is identical for every record to six decimals, as expected for linear filters given the same injected signal.

| Hz | Filter | Total | Change | Noise | Centered |
|---|---|---|---|---|---|
| 50 | Bypass | 0.114238 (0.114238 to 0.114238) | 0.000000 (0.000000 to 0.000000) | 0.114238 | 0.114238 (0.114238 to 0.114238) |
| 50 | HP | 0.313300 (0.281265 to 0.333349) | 0.300891 (0.267631 to 0.321404) | 0.086155 | 0.147879 (0.109563 to 0.174217) |
| 50 | N | 0.106240 (0.106191 to 0.106278) | 0.006011 (0.005124 to 0.006680) | 0.106068 | 0.106240 (0.106191 to 0.106278) |
| 50 | HP + N | 0.310361 (0.277938 to 0.330621) | 0.300852 (0.267518 to 0.321386) | 0.074985 | 0.141312 (0.101067 to 0.168939) |
| 50 | LP | 0.159536 (0.147051 to 0.182082) | 0.116271 (0.099446 to 0.146361) | 0.108340 | 0.159536 (0.147051 to 0.182082) |
| 50 | HP + LP | 0.329153 (0.308196 to 0.342343) | 0.319469 (0.298014 to 0.332696) | 0.078166 | 0.178261 (0.140376 to 0.203542) |
| 50 | N + LP | 0.159645 (0.146648 to 0.183056) | 0.118501 (0.101310 to 0.149210) | 0.106067 | 0.159645 (0.146648 to 0.183056) |
| 50 | HP + N + LP | 0.329177 (0.308654 to 0.342106) | 0.320259 (0.299300 to 0.333192) | 0.074985 | 0.178231 (0.140021 to 0.204234) |
| 60 | Bypass | 0.114238 (0.114238 to 0.114238) | 0.000000 (0.000000 to 0.000000) | 0.114238 | 0.114238 (0.114238 to 0.114238) |
| 60 | HP | 0.313300 (0.281266 to 0.333348) | 0.300891 (0.267631 to 0.321404) | 0.086155 | 0.147880 (0.109564 to 0.174216) |
| 60 | N | 0.106333 (0.106320 to 0.106341) | 0.007500 (0.007320 to 0.007625) | 0.106068 | 0.106333 (0.106320 to 0.106341) |
| 60 | HP + N | 0.310415 (0.278030 to 0.330665) | 0.300908 (0.267613 to 0.321431) | 0.074985 | 0.141422 (0.101149 to 0.169024) |
| 60 | LP | 0.158752 (0.146234 to 0.181356) | 0.116271 (0.099446 to 0.146361) | 0.107218 | 0.158752 (0.146234 to 0.181356) |
| 60 | HP + LP | 0.328774 (0.307768 to 0.341993) | 0.319469 (0.298014 to 0.332696) | 0.076604 | 0.177547 (0.139512 to 0.202893) |
| 60 | N + LP | 0.159170 (0.146280 to 0.182399) | 0.117865 (0.100776 to 0.148404) | 0.106067 | 0.159170 (0.146280 to 0.182399) |
| 60 | HP + N + LP | 0.328951 (0.308290 to 0.341962) | 0.320027 (0.298925 to 0.333044) | 0.074985 | 0.177826 (0.139614 to 0.203684) |

The notch alone has the lowest total error on each of the three records. High-pass plus notch has the lowest centered error on record 100 only; on 101 and 103 the notch alone does. The centered ranking therefore does not carry over between recordings.

High-pass removes a substantial offset, which contributes to total error. Centering does not correct time shifts or local drift. Neither ranking establishes a general preset. These results cover three recordings, one channel each and two injected interference scenarios. It does not evaluate diagnoses, beat annotations or clinical suitability. Only format 212 is supported; records whose published headers use another format are rejected by design until a reviewed decoder extension lands.
