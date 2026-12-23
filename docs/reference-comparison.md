# Reference comparison

Moody G, Mark R (2005). [MIT-BIH Arrhythmia Database v1.0.0](https://physionet.org/content/mitdb/1.0.0/), PhysioNet, DOI [10.13026/C2F305](https://doi.org/10.13026/C2F305). See also the [WFDB signal formats](https://physionet.org/physiotools/wag/signal-5.htm).

## Reproduce on Windows

Obtain [100.dat](https://physionet.org/files/mitdb/1.0.0/100.dat) outside the checkout. Set SW_RECORD to its absolute path and run `.\gradlew.bat :waveform-core:referenceBench`. The runner verifies the published SHA-256, first channel initial value and header checksum. It reads 650,000 MLII samples at 360 Hz from format 212, subtracting 1024 and dividing by 200 for mV. The task is independent of the Android builds and ordinary unit tests.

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

The notch alone minimizes total error here. High-pass plus notch minimizes centered error. High-pass removes a substantial offset, which contributes to total error. Centering does not correct time shifts or local drift. Neither ranking establishes a general preset. This experiment covers one recording, one channel and two injected interference scenarios. It does not evaluate diagnoses, beat annotations or clinical suitability.
