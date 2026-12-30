# Provenance
2026-12-11: user confirmed authorization for independent personal development with newly authored code and synthetic waveform data, without employer IP. This is a user attestation, not legal advice or distribution clearance.
This directory is a newly created independent project; no source, assets, history, binaries or recordings copied from the existing SweepWave or employer repositories. Implementation derives from the reviewed independent design specification and general integer arithmetic.
Dependencies: Kotlin JVM plugin and standard library 1.9.25; JUnit 4.13.2 (test only); Gradle local build tool; Java 17. Verify dependency licenses and distribution obligations before release. No external fixture/data dependency at POC-01.

POC-02: synthetic signal shapes newly authored from general mathematical Gaussian bumps, exponential envelopes and sinusoids, with deterministic integer-mixed noise. No patient records, downloaded fixture data or third-party waveform code. These are educational approximations only.

Toolchain update (POC-06 onward, 2026-12-11): Kotlin and Compose plugin 2.2.0, AGP 8.10.1, Gradle wrapper 8.11.1, JDK 17, Android compile/target SDK 35, minimum 26; Compose UI/foundation 1.7.8, Material3 1.3.0, Activity Compose 1.10.1; Android test dependencies declared (JUnit extension 1.1.5, runner 1.5.2). Versions reflect build declarations; full transitive dependency inventory and license/distribution review not complete. Prior POC-01 dependency record is historical.


The optional desktop referenceBench task reads separately obtained PhysioNet MIT-BIH Arrhythmia Database v1.0.0 record files (currently registered: records 100, 101 and 103) from paths supplied at run time. The repository and APK contain no recording samples. Before use, each record must pass SHA-256, lead, WFDB format, sample rate, gain, baseline and checksum verification against a manually reviewed catalog entry. The comparison report includes per-record and aggregate experimental results. See [reference comparison](reference-comparison.md) for attribution and reproduction steps.
