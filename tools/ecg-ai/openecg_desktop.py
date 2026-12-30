#!/usr/bin/env python3
"""ECG AI milestone 1: reproducible desktop evaluation of the pinned
OpenECG codec_v7 INT8 model on public MIT-BIH records and synthetic ECGs.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Usage:
    python openecg_desktop.py --model codec_v7_int8.oecq --records <folder> \
        [--ids 100 101 103] [--out results.json]

Fail-closed policy: on ANY verification failure (model hash/size, model not
embedded in openecg._core, wrong openecg version, record hash mismatch
against SHA256SUMS.txt, unexpected header, decoded data not matching the
header checksum, unexpected logits, missing .atr, ...) the tool prints the
reason to stderr, exits 1 and writes NO JSON output.

No downloads are performed. No raw samples appear in the output JSON.
Dependencies: numpy and the Python standard library only.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib
import importlib.metadata
import json
import platform
import sys
import time
from pathlib import Path

import numpy as np

# --------------------------------------------------------------------------
# Pinned expectations (verified by the reviewer; do not change silently).
# --------------------------------------------------------------------------
EXPECTED_OPENECG_VERSION = "0.14.0"
EXPECTED_MODEL_SHA256 = (
    "731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7"
)
EXPECTED_MODEL_SIZE = 1966373  # bytes

EXPECTED_SIGNAL_COUNT = 2
EXPECTED_INPUT_RATE = 360      # Hz, MIT-BIH (record header line)
EXPECTED_FORMAT = 212          # MIT-BIH .dat format
EXPECTED_LEAD = "MLII"         # must be signal 0
EXPECTED_GAIN = 200.0          # counts per millivolt
EXPECTED_ADC_ZERO = 1024       # ADC zero (digital mid-scale)
TARGET_RATE = 500              # Hz, codec_v7 input rate

WINDOW_S = 10.0                # analysis window length
STRIDE_S = 6.0                 # window stride
KEEP_LO_S = 2.0                # detections kept with peak in [2 s, 8 s)
KEEP_HI_S = 8.0
MATCH_TOL_S = 0.150            # one-to-one matching tolerance (150 ms)

RESAMPLE_TAPS = 65             # windowed-sinc FIR taps (odd)

FRAME_CLASSES = ["other", "P", "QRS", "T"]
BEAT_CLASSES = ["none", "sinus", "vpc", "paced", "fusion", "unknown"]
RHYTHM_CLASSES = ["sinus", "avb", "paced", "afib", "bbb", "ventricular"]
QRS_CLASS_INDEX = FRAME_CLASSES.index("QRS")

# .atr annotation codes (16-bit words: code = word >> 10, value = word & 0x3FF).
ANN_CODE_SKIP = 59   # next 4 bytes: signed 32-bit sample interval
ANN_CODE_NUM = 60    # annotation number: no time change
ANN_CODE_SUB = 61    # subset marker: no time change
ANN_CODE_CHN = 62    # channel change: no time change
ANN_CODE_AUX = 63    # auxiliary text: value bytes follow, no time change
ANN_END = 0          # word 0 ends the file

# Beat codes (numeric). Everything else (e.g. 14 noise, 16 artifact,
# 28 rhythm) advances time by its value but is NOT a reference beat.
BEAT_CODES = frozenset(range(1, 14)) | {25, 30, 34, 35, 38, 41}

DISCLAIMER = (
    "Experimental research tool. Not a medical device. "
    "No clinical use or claim."
)

SYNTH_DURATION_S = 30.0
SYNTH_R_PERIOD_S = 0.83
SYNTH_R_START_S = 1.5


class VerificationError(RuntimeError):
    """Raised for any fail-closed verification problem."""


# --------------------------------------------------------------------------
# Hashing helpers
# --------------------------------------------------------------------------

def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# --------------------------------------------------------------------------
# Model verification
# --------------------------------------------------------------------------

def verify_model_file(model_path) -> str:
    """Check the pinned codec_v7 model size and SHA256. Returns its hash."""
    model_path = Path(model_path)
    if not model_path.is_file():
        raise VerificationError(f"model file not found: {model_path}")
    size = model_path.stat().st_size
    if size != EXPECTED_MODEL_SIZE:
        raise VerificationError(
            f"model size {size} != expected {EXPECTED_MODEL_SIZE}"
        )
    digest = hashlib.sha256(model_path.read_bytes()).hexdigest()
    if digest != EXPECTED_MODEL_SHA256:
        raise VerificationError(
            f"model sha256 {digest} != expected {EXPECTED_MODEL_SHA256}"
        )
    return digest


def verify_openecg_version() -> str:
    try:
        version = importlib.metadata.version("openecg")
    except importlib.metadata.PackageNotFoundError as exc:
        raise VerificationError("openecg package is not installed") from exc
    if version != EXPECTED_OPENECG_VERSION:
        raise VerificationError(
            f"openecg version {version} != expected {EXPECTED_OPENECG_VERSION}"
        )
    return version


def verify_model_embedded(model_bytes: bytes) -> str:
    """Fail closed unless the pinned model bytes are embedded in the
    openecg._core module that is really loaded.

    Returns the SHA256 of the loaded _core binary that contains the model.
    """
    core = importlib.import_module("openecg._core")
    core_path = Path(core.__file__)
    blob = core_path.read_bytes()
    if model_bytes not in blob:
        raise VerificationError(
            "pinned model bytes are not embedded in openecg._core"
        )
    return hashlib.sha256(blob).hexdigest()


# --------------------------------------------------------------------------
# Record verification (SHA256SUMS.txt, header, .atr presence)
# --------------------------------------------------------------------------

def parse_sha256sums(sums_path: Path) -> dict:
    """Parse an official SHA256SUMS.txt: lines '<sha256>  <filename>'."""
    table = {}
    text = Path(sums_path).read_text(encoding="utf-8", errors="replace")
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        table[parts[1].lstrip("*")] = parts[0].lower()
    return table


def verify_record_hashes(records_dir, rec_id: str) -> dict:
    """Verify .hea/.dat/.atr against SHA256SUMS.txt; return the hash map.

    A missing sums file, a missing entry, a missing file on disk (including
    a missing .atr) or any mismatch is a hard failure (fail closed).
    """
    records_dir = Path(records_dir)
    sums_path = records_dir / "SHA256SUMS.txt"
    if not sums_path.is_file():
        raise VerificationError(f"missing {sums_path}")
    table = parse_sha256sums(sums_path)
    result = {}
    for ext in ("hea", "dat", "atr"):
        name = f"{rec_id}.{ext}"
        path = records_dir / name
        if not path.is_file():
            raise VerificationError(f"missing record file {path}")
        if name not in table:
            raise VerificationError(f"{name} has no entry in SHA256SUMS.txt")
        actual = sha256_file(path)
        if actual != table[name]:
            raise VerificationError(
                f"{name} sha256 {actual} != SHA256SUMS entry {table[name]}"
            )
        result[name] = actual
    return result


def parse_mit_header(hea_text: str) -> dict:
    """Parse a MIT-BIH .hea header with the real (reviewer-verified) format.

    Record line: '<name> <nsig> <rate> <nsamples>'.
    Signal lines: '<file> <format> <gain> <adc_bits> <adc_zero>
                   <first_value> <checksum> <block_size> <label>'.

    Physical value in millivolts: (digital - adc_zero) / gain.

    Requires: exactly 2 signals, rate 360, both formats 212, MLII is
    signal 0, gain 200, ADC zero 1024, sample count > 0. Anything else
    raises VerificationError.
    """
    lines = [ln for ln in hea_text.splitlines()
             if ln.strip() and not ln.lstrip().startswith("#")]
    if len(lines) < 2:
        raise VerificationError("header has no signal lines")
    rec = lines[0].split()
    if len(rec) < 4:
        raise VerificationError(f"bad record line: {lines[0]!r}")
    try:
        nsig = int(rec[1])
        rate = int(rec[2])
        nsamples = int(rec[3])
    except ValueError as exc:
        raise VerificationError(f"bad record line fields: {lines[0]!r}") from exc
    if nsig != EXPECTED_SIGNAL_COUNT:
        raise VerificationError(
            f"signal count {nsig} != {EXPECTED_SIGNAL_COUNT}"
        )
    if len(lines) != 1 + nsig:
        raise VerificationError(
            f"{len(lines) - 1} signal lines != signal count {nsig}"
        )
    if rate != EXPECTED_INPUT_RATE:
        raise VerificationError(f"rate {rate} != {EXPECTED_INPUT_RATE}")
    if nsamples <= 0:
        raise VerificationError(f"sample count {nsamples} is not > 0")
    signals = []
    for line in lines[1:]:
        tokens = line.split()
        if len(tokens) < 9:
            raise VerificationError(f"bad signal line: {line!r}")
        try:
            sig = {
                "file": tokens[0],
                "format": int(tokens[1]),
                "gain": float(tokens[2]),
                "adc_bits": int(tokens[3]),
                "adc_zero": int(tokens[4]),
                "first_value": int(tokens[5]),
                "checksum": int(tokens[6]),
                "block_size": int(tokens[7]),
                "label": tokens[8],
            }
        except ValueError as exc:
            raise VerificationError(f"bad signal line fields: {line!r}") from exc
        if sig["format"] != EXPECTED_FORMAT:
            raise VerificationError(
                f"{sig['label']} format {sig['format']} != {EXPECTED_FORMAT}"
            )
        if sig["gain"] != EXPECTED_GAIN:
            raise VerificationError(
                f"{sig['label']} gain {sig['gain']} != {EXPECTED_GAIN}"
            )
        if sig["adc_zero"] != EXPECTED_ADC_ZERO:
            raise VerificationError(
                f"{sig['label']} ADC zero {sig['adc_zero']} "
                f"!= {EXPECTED_ADC_ZERO}"
            )
        signals.append(sig)
    if signals[0]["label"] != EXPECTED_LEAD:
        raise VerificationError(
            f"signal 0 is {signals[0]['label']!r}, not {EXPECTED_LEAD}"
        )
    return {"signals": signals, "rate": rate, "nsamples": nsamples,
            "lead": signals[0]}


def verify_decoded_signals(sig0, sig1, header: dict) -> None:
    """Post-decode checks against the header, for both signals.

    Requires: sample count equals the header count, first sample equals
    the header first value, and the 16-bit (two's-complement wrapped)
    sum of all samples equals the header checksum.
    """
    for idx, (sig, name) in enumerate(((sig0, "signal 0"), (sig1, "signal 1"))):
        meta = header["signals"][idx]
        if len(sig) != header["nsamples"]:
            raise VerificationError(
                f"{name} has {len(sig)} samples, header says "
                f"{header['nsamples']}"
            )
        if len(sig) == 0:
            raise VerificationError(f"{name} is empty")
        first = int(round(float(sig[0])))
        if first != meta["first_value"]:
            raise VerificationError(
                f"{name} first sample {first} != header {meta['first_value']}"
            )
        total = int(np.sum(np.rint(np.asarray(sig)).astype(np.int64))) & 0xFFFF
        expected = meta["checksum"] & 0xFFFF
        if total != expected:
            raise VerificationError(
                f"{name} 16-bit sum {total} != checksum {meta['checksum']}"
            )


# --------------------------------------------------------------------------
# Format 212 decoding
# --------------------------------------------------------------------------

def decode_format212(data: bytes):
    """Decode MIT-BIH format 212 (.dat) into (signal0, signal1) float64.

    Every 3 bytes b0 b1 b2 hold two 12-bit two's-complement samples:
        signal 0 = b0 | ((b1 & 0x0F) << 8)
        signal 1 = b2 | ((b1 & 0xF0) << 4)
    Returned in digital units. Millivolts = (digital - ADC zero) / gain.
    """
    if len(data) % 3 != 0:
        raise VerificationError(
            f"format 212 data length {len(data)} is not a multiple of 3"
        )
    arr = np.frombuffer(data, dtype=np.uint8)
    b0 = arr[0::3].astype(np.int32)
    b1 = arr[1::3].astype(np.int32)
    b2 = arr[2::3].astype(np.int32)
    s0 = b0 | ((b1 & 0x0F) << 8)
    s0 = np.where(s0 >= 0x800, s0 - 0x1000, s0)
    s1 = b2 | ((b1 & 0xF0) << 4)
    s1 = np.where(s1 >= 0x800, s1 - 0x1000, s1)
    return s0.astype(np.float64), s1.astype(np.float64)


# --------------------------------------------------------------------------
# .atr annotation decoding (MIT binary annotation format)
# --------------------------------------------------------------------------

def decode_annotations(atr_bytes: bytes, rate: int):
    """Decode a .atr annotation file into reference beat times (seconds).

    The file is a sequence of 16-bit little-endian words. Each word
    holds code = word >> 10 and value = word & 0x3FF. Word 0 ends the
    file. There is no header and no channel field.

      - 59 SKIP: the next 4 bytes are a signed 32-bit sample interval,
        high 16-bit word first, each word little-endian; it is added to
        the running sample time. The value field of SKIP is not used.
      - 60 NUM, 61 SUB, 62 CHN: no time change.
      - 63 AUX: value is the byte count of a text that follows, padded
        to an even length; it is skipped. No time change.
      - Any other code: time += value, and this is an annotation at that
        time.

    Beat codes are the numbers 1..13, 25, 30, 34, 35, 38, 41. All other
    codes (for example 14 noise, 16 artifact, 28 rhythm) are not beats.

    A truncated file (missing end word, or SKIP/AUX data past the end)
    raises VerificationError.
    """
    if len(atr_bytes) % 2 != 0:
        raise VerificationError(
            f"annotation file length {len(atr_bytes)} is not a whole "
            "number of 16-bit words"
        )
    words = np.frombuffer(atr_bytes, dtype="<u2")
    n = len(words)
    time_samples = 0
    beats = []
    i = 0
    while True:
        if i >= n:
            raise VerificationError(
                "annotation file is truncated: no terminating end word"
            )
        word = int(words[i])
        i += 1
        if word == ANN_END:
            break
        code = word >> 10
        value = word & 0x3FF
        if code == ANN_CODE_SKIP:
            if i + 2 > n:
                raise VerificationError(
                    "truncated SKIP data: 32-bit interval past end of file"
                )
            hi = int(words[i])
            lo = int(words[i + 1])
            i += 2
            delta = (hi << 16) | lo
            if delta >= (1 << 31):  # signed 32-bit
                delta -= 1 << 32
            time_samples += delta
        elif code in (ANN_CODE_NUM, ANN_CODE_SUB, ANN_CODE_CHN):
            continue
        elif code == ANN_CODE_AUX:
            nwords = (value + 1) // 2  # text bytes padded to even length
            if i + nwords > n:
                raise VerificationError(
                    "truncated AUX data: text past end of file"
                )
            i += nwords
        else:
            time_samples += value
            if code in BEAT_CODES:
                beats.append(time_samples / float(rate))
    return beats


# --------------------------------------------------------------------------
# Resampling: windowed-sinc FIR, 360 -> 500 Hz
# --------------------------------------------------------------------------

def resample_windowed_sinc(x, fs_in: int, fs_out: int,
                           taps: int = RESAMPLE_TAPS, block: int = 8192):
    """Resample x from fs_in to fs_out with a Hann-windowed-sinc FIR.

    Documented method: for each output sample n the input time is
    t = n * fs_in / fs_out (mapping t = index / rate). Around the
    nearest input sample, `taps` taps are evaluated at their REAL
    distances dt from t with a Hann window (half width taps/2) and a
    sinc kernel with cutoff min(fs_in, fs_out)/2; weights are 0 where
    |dt| is past the half width. The output is the weighted sum divided
    by the sum of the weights, so the DC gain is exactly 1.

    At the record edges only the samples that exist are used (weight 0
    for the missing ones), so only non-finite INPUT samples give NaN.
    A NaN input sample makes every output whose support contains it NaN;
    those samples are counted and returned separately.

    Returns (out, nonfinite_resampled_samples), where out has length
    round(len(x) * fs_out / fs_in) and the second value counts the NaN
    samples of out.
    """
    x = np.asarray(x, dtype=np.float64)
    n_in = x.size
    n_out = int(round(n_in * fs_out / fs_in))
    out = np.full(n_out, np.nan)
    if n_out == 0:
        return out, 0
    if taps % 2 == 0:
        raise ValueError("taps must be odd")
    fc = min(fs_in, fs_out) / (2.0 * fs_in)
    half = taps / 2.0                       # Hann half width, in samples
    offsets = np.arange(taps) - taps // 2
    t = np.arange(n_out, dtype=np.float64) * (fs_in / float(fs_out))
    centre = np.rint(t).astype(np.int64)
    finite_x = np.isfinite(x)
    skipped = 0
    for lo in range(0, n_out, block):
        hi = min(lo + block, n_out)
        tb = t[lo:hi]
        idx = centre[lo:hi, None] + offsets[None, :]
        dt = tb[:, None] - idx.astype(np.float64)
        inside = (idx >= 0) & (idx < n_in)
        hann = 0.5 * (1.0 + np.cos(np.pi * dt / half))
        w = 2.0 * fc * np.sinc(2.0 * fc * dt) * hann
        w = np.where(inside & (np.abs(dt) <= half), w, 0.0)
        idxc = np.clip(idx, 0, max(n_in - 1, 0))
        rows = x[idxc]
        ok = np.isfinite(np.where(inside, rows, 1.0)).all(axis=1)
        wsum = w.sum(axis=1)
        good = ok & (wsum != 0.0)
        safe = np.where(good, wsum, 1.0)
        out[lo:hi] = np.where(good, (rows * w).sum(axis=1) / safe, np.nan)
        skipped += int((~good).sum())
    return out, skipped


# --------------------------------------------------------------------------
# Windowing and event handling
# --------------------------------------------------------------------------

def window_starts(n_samples: int,
                  win_samples: int = int(WINDOW_S * TARGET_RATE),
                  stride_samples: int = int(STRIDE_S * TARGET_RATE)):
    """Starts of full fixed-length windows inside n_samples."""
    if n_samples < win_samples:
        return []
    return list(range(0, n_samples - win_samples + 1, stride_samples))


def detection_band(start_samples: int,
                   lo_s: float = KEEP_LO_S, hi_s: float = KEEP_HI_S,
                   fs: int = TARGET_RATE):
    """Peak-ownership band of a window: sample indices [start+lo, start+hi).

    With a 10 s window, 6 s stride and the [2 s, 8 s) band, consecutive
    bands tile the record exactly: no detection sample is owned twice and
    none is lost at the 6 s joins.
    """
    return start_samples + int(lo_s * fs), start_samples + int(hi_s * fs)


def qrs_event_times(frame_argmax, fs: int = TARGET_RATE):
    """Times (s) of QRS events: centre of each run of argmax == QRS."""
    mask = np.asarray(frame_argmax) == QRS_CLASS_INDEX
    times = []
    idx = 0
    n = len(mask)
    while idx < n:
        if mask[idx]:
            j = idx
            while j < n and mask[j]:
                j += 1
            times.append(((idx + j - 1) / 2.0) / fs)
            idx = j
        else:
            idx += 1
    return times


def decode_logits(frame_b: bytes, beat_b: bytes, rhythm_b: bytes,
                  n_samples: int):
    """Validate the three logits byte strings and return the frame array.

    For n input samples codec_logits returns n*16, n*24 and n*24 bytes
    (frame n x 4, beat n x 6, rhythm n x 6, float32 LE), all finite;
    otherwise this refuses with VerificationError.
    """
    if (len(frame_b) != n_samples * 16
            or len(beat_b) != n_samples * 24
            or len(rhythm_b) != n_samples * 24):
        raise VerificationError(
            f"logits sizes frame={len(frame_b)} beat={len(beat_b)} "
            f"rhythm={len(rhythm_b)} != expected "
            f"{n_samples * 16}/{n_samples * 24}/{n_samples * 24} bytes "
            f"for {n_samples} input samples"
        )
    frame = np.frombuffer(frame_b, dtype="<f4").reshape(n_samples, 4)
    beat = np.frombuffer(beat_b, dtype="<f4").reshape(n_samples, 6)
    rhythm = np.frombuffer(rhythm_b, dtype="<f4").reshape(n_samples, 6)
    if not (np.isfinite(frame).all() and np.isfinite(beat).all()
            and np.isfinite(rhythm).all()):
        raise VerificationError("logits contain non-finite values")
    return frame


def match_events(det_times, ref_times, tol_s: float = MATCH_TOL_S):
    """One-to-one matching of detections to references within tol.

    ALL pairs within tol_s are sorted by absolute offset (ties broken
    deterministically by indices) and each pair is accepted if both of
    its members are still unused. Greedy nearest-in-detection-order can
    take the wrong reference; global sorting cannot.

    Returns (tp, offsets), offsets being the signed detection-minus-
    reference times of the matched pairs.
    """
    pairs = []
    for di, d in enumerate(det_times):
        for ri, r in enumerate(ref_times):
            dt = abs(float(d) - float(r))
            if dt <= tol_s:
                pairs.append((dt, di, ri))
    pairs.sort()
    used_det = set()
    used_ref = set()
    offsets = []
    for _dt, di, ri in pairs:
        if di in used_det or ri in used_ref:
            continue
        used_det.add(di)
        used_ref.add(ri)
        offsets.append(float(det_times[di]) - float(ref_times[ri]))
    return len(offsets), offsets


def summarise(tp: int, fn: int, fp: int, offsets) -> dict:
    sens = tp / (tp + fn) if (tp + fn) > 0 else None
    ppv = tp / (tp + fp) if (tp + fp) > 0 else None
    med = float(np.median(np.abs(np.asarray(offsets))) * 1000.0) \
        if len(offsets) else None
    return {
        "tp": tp, "fn": fn, "fp": fp,
        "sensitivity": sens, "ppv": ppv,
        "median_abs_offset_ms": med,
    }


def latency_summary(latencies_ms) -> dict:
    """Median and p95 in ms over all evaluated windows (warm-up excluded
    by construction: the warm-up call is untimed and not appended)."""
    if not latencies_ms:
        return {"median_ms": None, "p95_ms": None, "windows": 0}
    arr = np.asarray(latencies_ms, dtype=np.float64)
    return {
        "median_ms": float(np.median(arr)),
        "p95_ms": float(np.percentile(arr, 95)),
        "windows": int(arr.size),
    }


def in_bands(time_s: float, bands) -> bool:
    """True when the sample index of time_s falls in an evaluated band."""
    sample = time_s * TARGET_RATE
    return any(lo <= sample < hi for lo, hi in bands)


# --------------------------------------------------------------------------
# Synthetic signals
# --------------------------------------------------------------------------

def synthetic_r_times(fs: int = TARGET_RATE,
                      duration_s: float = SYNTH_DURATION_S):
    """Known, deterministic R-peak times (seconds) of synthetic_ecg()."""
    n = int((duration_s - 2.0 * SYNTH_R_START_S) / SYNTH_R_PERIOD_S) + 1
    return [SYNTH_R_START_S + k * SYNTH_R_PERIOD_S for k in range(n)]


def synthetic_ecg(fs: int = TARGET_RATE,
                  duration_s: float = SYNTH_DURATION_S):
    """Deterministic synthetic ECG (millivolts) at TARGET_RATE.

    Each beat is a sum of Gaussian bumps (P, R, T) plus a small
    deterministic sinusoidal baseline. No random component: fully
    reproducible.
    """
    n = int(duration_s * fs)
    t = np.arange(n) / float(fs)
    y = 0.02 * np.sin(2.0 * np.pi * 0.5 * t)
    for r in synthetic_r_times(fs, duration_s):
        y += 1.00 * np.exp(-0.5 * ((t - r) / 0.020) ** 2)
        y += 0.15 * np.exp(-0.5 * ((t - (r - 0.16)) / 0.030) ** 2)
        y += 0.35 * np.exp(-0.5 * ((t - (r + 0.30)) / 0.050) ** 2)
    return y


def flatline_ecg(fs: int = TARGET_RATE,
                 duration_s: float = SYNTH_DURATION_S) -> np.ndarray:
    return np.zeros(int(duration_s * fs), dtype=np.float64)


# --------------------------------------------------------------------------
# Model inference driver
# --------------------------------------------------------------------------

WIN_SAMPLES = int(WINDOW_S * TARGET_RATE)
STRIDE_SAMPLES = int(STRIDE_S * TARGET_RATE)


def run_windows(core, resampled, starts):
    """Run codec_logits over each window once.

    Returns (events, bands, latencies_ms, logits_sha256):
      - events are QRS event times at ABSOLUTE record time,
        t = (start + centre) / TARGET_RATE, from runs of frame argmax
        == QRS, kept only when the peak is inside the window's
        [2 s, 8 s) ownership band;
      - bands are the [lo, hi) sample bands that were actually
        evaluated (skipped windows produce no band, so they cannot
        cause false negatives);
      - latencies times EVERY evaluated window; one untimed warm-up
        codec_logits call is made before the timed ones;
      - logits_sha256 hashes the concatenated frame, beat and rhythm
        logits byte strings of every evaluated window.
    Windows shorter than WIN_SAMPLES or containing non-finite samples
    are skipped (never interpolated) and counted in skipped_windows.
    """
    events = []
    bands = []
    latencies = []
    skipped_windows = 0
    hasher = hashlib.sha256()

    # Warm-up: one untimed codec_logits call before the timed ones.
    for start in starts:
        seg = resampled[start:start + WIN_SAMPLES]
        if seg.shape[0] == WIN_SAMPLES and np.isfinite(seg).all():
            warm = np.ascontiguousarray(seg, dtype="<f8").tobytes()
            core.codec_logits(warm)
            break

    for start in starts:
        seg = resampled[start:start + WIN_SAMPLES]
        if seg.shape[0] != WIN_SAMPLES or not np.isfinite(seg).all():
            skipped_windows += 1
            continue
        payload = np.ascontiguousarray(seg, dtype="<f8").tobytes()
        t0 = time.perf_counter()
        frame_b, beat_b, rhythm_b = core.codec_logits(payload)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        hasher.update(frame_b)
        hasher.update(beat_b)
        hasher.update(rhythm_b)
        latencies.append(elapsed_ms)
        frame = decode_logits(frame_b, beat_b, rhythm_b, WIN_SAMPLES)
        lo, hi = detection_band(start)
        for centre_s in qrs_event_times(frame.argmax(axis=1)):
            peak = start + centre_s * TARGET_RATE  # absolute sample index
            if lo <= peak < hi:
                events.append(peak / float(TARGET_RATE))
        bands.append((lo, hi))
    return events, bands, latencies, hasher.hexdigest(), skipped_windows


def load_record(records_dir: Path, rec_id: str):
    """Verify and decode one MIT-BIH record. Returns record metadata."""
    hashes = verify_record_hashes(records_dir, rec_id)
    hea_text = (records_dir / f"{rec_id}.hea").read_text(
        encoding="utf-8", errors="replace"
    )
    header = parse_mit_header(hea_text)
    dat_bytes = (records_dir / f"{rec_id}.dat").read_bytes()
    sig0, sig1 = decode_format212(dat_bytes)
    verify_decoded_signals(sig0, sig1, header)
    lead = header["lead"]
    phys = (sig0 - lead["adc_zero"]) / lead["gain"]  # millivolts
    ref_times = decode_annotations(
        (records_dir / f"{rec_id}.atr").read_bytes(), header["rate"]
    )
    return {"phys": phys, "ref": ref_times, "gain": lead["gain"],
            "hashes": hashes, "header": header}


def evaluate_mitbih(core, records_dir: Path, rec_id: str) -> dict:
    rec = load_record(records_dir, rec_id)
    phys, ref = rec["phys"], rec["ref"]
    resampled, nonfinite = resample_windowed_sinc(
        phys, EXPECTED_INPUT_RATE, TARGET_RATE
    )
    starts = window_starts(len(resampled))
    # Run the record twice: determinism from the logits hashes of both
    # runs; the second run's events/bands are scored.
    _events1, _bands1, _lat1, hash1, _skip1 = run_windows(
        core, resampled, starts)
    events, bands, latencies, hash2, skipped_windows = run_windows(
        core, resampled, starts)

    ref_total = len(ref)
    ref_in = [t for t in ref if in_bands(t, bands)]
    det_in = [t for t in events if in_bands(t, bands)]
    tp, offsets = match_events(det_in, ref_in)
    evaluated_seconds = sum(hi - lo for lo, hi in bands) / float(TARGET_RATE)
    return {
        "duration_s": len(phys) / float(EXPECTED_INPUT_RATE),
        "lead": EXPECTED_LEAD,
        "gain": rec["gain"],
        "hashes": rec["hashes"],
        "reference_beats_total": ref_total,
        "reference_beats_evaluated": len(ref_in),
        "evaluated_seconds": evaluated_seconds,
        "nonfinite_resampled_samples": nonfinite,
        "skipped_model_windows": skipped_windows,
        "latency": latency_summary(latencies),
        "determinism": {
            "logits_sha256_run1": hash1,
            "logits_sha256_run2": hash2,
            "identical": hash1 == hash2,
        },
        **summarise(tp, len(ref_in) - tp, len(det_in) - tp, offsets),
        "_offsets": offsets,  # internal; removed before JSON output
    }


def evaluate_synthetic(core, signal: np.ndarray, refs) -> dict:
    """Evaluate a TARGET_RATE signal against known reference times."""
    starts = window_starts(len(signal))
    events, bands, latencies, hash1, skipped_windows = run_windows(
        core, signal, starts
    )
    _e2, _b2, _l2, hash2, _s2 = run_windows(core, signal, starts)
    refs_in = [t for t in refs if in_bands(t, bands)]
    det_in = [t for t in events if in_bands(t, bands)]
    tp, offsets = match_events(det_in, refs_in)
    evaluated_seconds = sum(hi - lo for lo, hi in bands) / float(TARGET_RATE)
    return {
        "duration_s": len(signal) / float(TARGET_RATE),
        "sample_rate_hz": TARGET_RATE,
        "reference_beats_total": len(refs),
        "reference_beats_evaluated": len(refs_in),
        "evaluated_seconds": evaluated_seconds,
        "event_count": len(det_in),
        "skipped_model_windows": skipped_windows,
        "latency": latency_summary(latencies),
        "determinism": {
            "logits_sha256_run1": hash1,
            "logits_sha256_run2": hash2,
            "identical": hash1 == hash2,
        },
        **summarise(tp, len(refs_in) - tp, len(det_in) - tp, offsets),
    }


def evaluate_flatline(core, signal: np.ndarray) -> dict:
    starts = window_starts(len(signal))
    events, bands, latencies, hash1, skipped_windows = run_windows(
        core, signal, starts
    )
    _e2, _b2, _l2, hash2, _s2 = run_windows(core, signal, starts)
    return {
        "duration_s": len(signal) / float(TARGET_RATE),
        "sample_rate_hz": TARGET_RATE,
        "event_count": len(events),
        "skipped_model_windows": skipped_windows,
        "latency": latency_summary(latencies),
        "determinism": {
            "logits_sha256_run1": hash1,
            "logits_sha256_run2": hash2,
            "identical": hash1 == hash2,
        },
    }


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------

def cpu_name() -> str:
    """CPU name: on Windows read ProcessorNameString from the registry,
    otherwise platform.processor()."""
    if sys.platform == "win32":
        try:
            import winreg
            with winreg.OpenKey(
                winreg.HKEY_LOCAL_MACHINE,
                r"HARDWARE\DESCRIPTION\System\CentralProcessor\0",
            ) as key:
                name, _ = winreg.QueryValueEx(key, "ProcessorNameString")
            if name:
                return str(name).strip()
        except OSError:
            pass
    return platform.processor()


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="ECG AI milestone 1 tool")
    parser.add_argument("--model", required=True,
                        help="path to the pinned codec_v7_int8.oecq")
    parser.add_argument("--records", required=True,
                        help="folder with MIT-BIH .hea/.dat/.atr and "
                             "SHA256SUMS.txt")
    parser.add_argument("--ids", nargs="+", default=["100", "101", "103"],
                        help="MIT-BIH record ids")
    parser.add_argument("--out", required=True, help="output JSON path")
    args = parser.parse_args(argv)

    try:
        model_sha = verify_model_file(args.model)
        model_bytes = Path(args.model).read_bytes()
        openecg_version = verify_openecg_version()
        core_sha = verify_model_embedded(model_bytes)
        core = importlib.import_module("openecg._core")
        opendsp_version = importlib.metadata.version("opendsp")

        report = {
            "tool": "openecg_desktop.py",
            "disclaimer": DISCLAIMER,
            "versions": {
                "python": platform.python_version(),
                "numpy": np.__version__,
                "openecg": openecg_version,
                "opendsp": opendsp_version,
            },
            "hashes": {
                "model_sha256": model_sha,
                "model_size": EXPECTED_MODEL_SIZE,
                "openecg_core_sha256": core_sha,
                "records": {},
            },
            "input_rate_hz": {"mitbih": EXPECTED_INPUT_RATE,
                              "synthetic": TARGET_RATE},
            "window": {
                "seconds": WINDOW_S,
                "stride_seconds": STRIDE_S,
                "samples": WIN_SAMPLES,
                "stride_samples": STRIDE_SAMPLES,
                "keep_peak_interval_s": [KEEP_LO_S, KEEP_HI_S],
                "match_tolerance_ms": MATCH_TOL_S * 1000.0,
            },
            "resampler": {
                "method": "hann-windowed sinc FIR evaluated at the real "
                          "sample distances, weights normalised to unit "
                          "DC gain, edges use only existing samples, "
                          "non-finite inputs are never interpolated",
                "taps": RESAMPLE_TAPS,
            },
            "classes": {
                "frame": FRAME_CLASSES,
                "beat": BEAT_CLASSES,
                "rhythm": RHYTHM_CLASSES,
            },
            "cpu": cpu_name(),
            "results": {"records": {}, "pooled": None,
                        "synthetic": None, "flatline": None},
        }

        pooled_tp = pooled_fn = pooled_fp = 0
        pooled_offsets = []
        for rec_id in args.ids:
            res = evaluate_mitbih(core, Path(args.records), rec_id)
            report["hashes"]["records"][rec_id] = res.pop("hashes")
            pooled_offsets.extend(res.pop("_offsets"))
            report["results"]["records"][rec_id] = res
            pooled_tp += res["tp"]
            pooled_fn += res["fn"]
            pooled_fp += res["fp"]

        pooled = summarise(pooled_tp, pooled_fn, pooled_fp, pooled_offsets)
        pooled["records"] = len(args.ids)
        report["results"]["pooled"] = pooled

        report["results"]["synthetic"] = evaluate_synthetic(
            core, synthetic_ecg(), synthetic_r_times()
        )
        report["results"]["flatline"] = evaluate_flatline(
            core, flatline_ecg()
        )

        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2) + "\n",
                            encoding="utf-8")
        return 0
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    except Exception as exc:  # fail closed on any unexpected error
        print(f"FAIL: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())