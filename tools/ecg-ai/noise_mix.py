#!/usr/bin/env python3
"""ECG noise mixer: adds pinned MIT-BIH Noise Stress Test noise at fixed
SNR levels to pinned MIT-BIH Arrhythmia records, per docs/ecg-signal-quality.md.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Usage:
    python noise_mix.py --ecg-dir DIR --noise-dir DIR --out DIR \
        --records 100,101 --noise em --part dev|eval \
        --levels none,24,18,12,6,0,-6

Every input file (.dat .hea .atr of a record, .dat .hea of the noise) must
match SHA256SUMS.txt in its folder. On any verification failure the reason
goes to stderr and the exit code is 2. --out must not exist yet.

A record/level cell whose mixed output does not fit int16 no longer stops
the run: no file is written for it, one line goes to stderr, and the
manifest carries a "missing" list of {"id", "record", "noise", "snr_db"}
entries (empty when none). If no cell at all could be written, the run is
refused. mixed_counts itself still raises and never clips, and every other
VerificationError (hash, header, no beats) still stops the run.

Dependencies: numpy and the Python standard library only.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np

import openecg_desktop as od

RATE = 360
ECG_FROM_S = 300
SEGMENT_S = 900
NOISE_FROM_S = {"dev": 0, "eval": 905}
TRIM = 0.05
BEAT_HALF_S = 0.05
OUT_GAIN = 1000          # counts per mV
LEAD = "MLII"


def level_token(snr):
    """Output id token: none, p24, p18, p12, p06, p00, m06."""
    if snr is None:
        return "none"
    if snr == 0:
        return "p00"
    if snr > 0:
        return "p%02d" % snr
    return "m%02d" % (-snr)


# ---------------------------------------------------------------------------
# Hash verification of a folder against its SHA256SUMS.txt
# ---------------------------------------------------------------------------

def verify_folder_sums(folder: Path, names) -> dict:
    """Check every listed file against SHA256SUMS.txt in the folder."""
    folder = Path(folder)
    sums_path = folder / "SHA256SUMS.txt"
    if not sums_path.is_file():
        raise od.VerificationError(f"missing {sums_path}")
    table = od.parse_sha256sums(sums_path)
    hashes = {}
    for name in names:
        path = folder / name
        if not path.is_file():
            raise od.VerificationError(f"missing file {path}")
        if name not in table:
            raise od.VerificationError(f"{name} has no entry in SHA256SUMS.txt")
        actual = od.sha256_file(path)
        if actual != table[name]:
            raise od.VerificationError(
                f"{name} sha256 {actual} != SHA256SUMS entry {table[name]}"
            )
        hashes[name] = actual
    return hashes


# ---------------------------------------------------------------------------
# Small header parsers (own, because od.parse_mit_header demands MLII as
# signal 0 and gain 200)
# ---------------------------------------------------------------------------

def _parse_header_lines(hea_text: str, expect_gain: float | None):
    """Parse a MIT header; return (name, nsamples, signals list).

    Record line: '<name> <nsig> <rate> <nsamples>'.
    Signal lines: '<file> <format> <gain> <adc_bits> <adc_zero>
                   <first_value> <checksum> <block_size> <label>'.
    Requires 2 signals, rate 360, format 212 on both, the .dat name equal
    to the record name. If expect_gain is not None every signal must have
    that gain.
    """
    lines = [ln for ln in hea_text.splitlines()
             if ln.strip() and not ln.lstrip().startswith("#")]
    if len(lines) < 2:
        raise od.VerificationError("header has no signal lines")
    rec = lines[0].split()
    if len(rec) < 4:
        raise od.VerificationError(f"bad record line: {lines[0]!r}")
    try:
        name, nsig, rate, nsamples = rec[0], int(rec[1]), int(rec[2]), int(rec[3])
    except ValueError as exc:
        raise od.VerificationError(f"bad record line fields: {lines[0]!r}") from exc
    if nsig != 2:
        raise od.VerificationError(f"signal count {nsig} != 2")
    if rate != RATE:
        raise od.VerificationError(f"rate {rate} != {RATE}")
    if nsamples <= 0:
        raise od.VerificationError(f"sample count {nsamples} is not > 0")
    if len(lines) != 1 + nsig:
        raise od.VerificationError(
            f"{len(lines) - 1} signal lines != signal count {nsig}")
    signals = []
    for line in lines[1:]:
        tokens = line.split()
        if len(tokens) < 9:
            raise od.VerificationError(f"bad signal line: {line!r}")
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
            raise od.VerificationError(f"bad signal line fields: {line!r}") from exc
        if sig["format"] != 212:
            raise od.VerificationError(
                f"{sig['label']} format {sig['format']} != 212")
        if sig["file"] != f"{name}.dat":
            raise od.VerificationError(
                f"signal file {sig['file']!r} != record name {name}.dat")
        if expect_gain is not None and sig["gain"] != expect_gain:
            raise od.VerificationError(
                f"{sig['label']} gain {sig['gain']} != {expect_gain}")
        signals.append(sig)
    return name, nsamples, signals


def parse_record_header(hea_text: str):
    """Record header: gain 200 and ADC zero 1024 on both signals and
    exactly one signal labelled MLII, which may be signal 0 or 1."""
    name, nsamples, signals = _parse_header_lines(hea_text, expect_gain=200.0)
    for sig in signals:
        if sig["adc_zero"] != 1024:
            raise od.VerificationError(
                f"{sig['label']} ADC zero {sig['adc_zero']} != 1024")
    mlii = [i for i, s in enumerate(signals) if s["label"] == LEAD]
    if len(mlii) != 1:
        raise od.VerificationError(
            f"expected exactly one {LEAD} signal, found {len(mlii)}")
    return {"name": name, "nsamples": nsamples,
            "signals": signals, "mlii_index": mlii[0]}


def parse_noise_header(hea_text: str):
    """Noise header: signal 0 is used; its gain field is 0 (uncalibrated)
    and the samples stay in counts."""
    name, nsamples, signals = _parse_header_lines(hea_text, expect_gain=None)
    return {"name": name, "nsamples": nsamples, "signals": signals}


# ---------------------------------------------------------------------------
# Loading
# ---------------------------------------------------------------------------

def load_record(ecg_dir, rec_id: str) -> dict:
    """Verify, decode and convert one ECG record. Returns millivolts of
    the MLII signal plus reference beat times and input hashes."""
    ecg_dir = Path(ecg_dir)
    hashes = verify_folder_sums(ecg_dir, [f"{rec_id}.hea", f"{rec_id}.dat",
                                          f"{rec_id}.atr"])
    header = parse_record_header((ecg_dir / f"{rec_id}.hea").read_text(
        encoding="utf-8", errors="replace"))
    sig0, sig1 = od.decode_format212((ecg_dir / f"{rec_id}.dat").read_bytes())
    od.verify_decoded_signals(sig0, sig1, header)
    mlii = sig0 if header["mlii_index"] == 0 else sig1
    mv = (mlii - 1024) / 200.0
    beats = od.decode_annotations((ecg_dir / f"{rec_id}.atr").read_bytes(), RATE)
    return {"mv": mv, "beats": beats, "hashes": hashes, "name": rec_id}


def load_noise(noise_dir, noise_name: str) -> dict:
    """Verify and decode the noise .dat; signal 0 stays in counts."""
    noise_dir = Path(noise_dir)
    hashes = verify_folder_sums(noise_dir, [f"{noise_name}.hea",
                                            f"{noise_name}.dat"])
    header = parse_noise_header((noise_dir / f"{noise_name}.hea").read_text(
        encoding="utf-8", errors="replace"))
    sig0, sig1 = od.decode_format212((noise_dir / f"{noise_name}.dat").read_bytes())
    od.verify_decoded_signals(sig0, sig1, header)
    return {"counts": sig0, "hashes": hashes, "name": noise_name}


# ---------------------------------------------------------------------------
# Amplitude, noise RMS, gain
# ---------------------------------------------------------------------------

def trimmed_mean(values):
    """Sort, drop floor(0.05 * n) at each end, mean of the rest."""
    v = sorted(float(x) for x in values)
    n = len(v)
    k = int(n * TRIM)
    if n - 2 * k < 1:
        return sum(v) / n
    rest = v[k:n - k]
    return sum(rest) / len(rest)


def qrs_amplitude(ecg_mv, beat_samples) -> float:
    """For each beat whose [b-18, b+18] samples lie fully inside the
    segment, max - min there; trimmed mean of these. No beat: error."""
    ecg_mv = np.asarray(ecg_mv, dtype=np.float64)
    half = int(BEAT_HALF_S * RATE)
    n = ecg_mv.size
    values = []
    for b in beat_samples:
        lo, hi = int(b) - half, int(b) + half
        if lo < 0 or hi > n - 1:
            continue
        window = ecg_mv[lo:hi + 1]
        values.append(float(window.max() - window.min()))
    if not values:
        raise od.VerificationError(
            "no annotated beat lies fully inside the segment")
    return trimmed_mean(values)


def noise_rms(noise) -> float:
    """Per full 1 s block sqrt(mean((x - mean(x))^2)); trimmed mean of
    these. Empty or zero-block noise: error."""
    noise = np.asarray(noise, dtype=np.float64)
    n = noise.size
    values = []
    for i in range(n // RATE):
        block = noise[i * RATE:(i + 1) * RATE]
        values.append(float(np.sqrt(np.mean((block - block.mean()) ** 2))))
    if not values:
        raise od.VerificationError("noise segment has no full 1 s block")
    result = trimmed_mean(values)
    if result <= 0.0:
        raise od.VerificationError("noise RMS is zero")
    return result


def gain_for(amplitude: float, rms: float, snr_db: float) -> float:
    """g = sqrt(amplitude^2 / 8 / (rms^2 * 10^(snr_db / 10)))."""
    return float(np.sqrt(amplitude ** 2 / 8.0 /
                         (rms ** 2 * (10.0 ** (snr_db / 10.0)))))


# ---------------------------------------------------------------------------
# Output building
# ---------------------------------------------------------------------------

def mixed_counts(mixed_mv):
    """Output counts = rint(mV * 1000) as int16; any absolute value
    above 32767 is a VerificationError, never clipped."""
    counts = np.rint(np.asarray(mixed_mv, dtype=np.float64) * OUT_GAIN)
    if counts.size and np.any(np.abs(counts) > 32767):
        raise od.VerificationError(
            "mixed output sample exceeds int16 range, never clipped")
    return counts.astype(np.int64)


def wrapped_checksum(counts) -> int:
    """Signed 16-bit wrapped sum of all samples."""
    total = int(np.rint(np.asarray(counts, dtype=np.float64))
                .astype(np.int64).sum()) & 0xFFFF
    return total - 0x10000 if total >= 0x8000 else total


def write_output(out_dir: Path, out_id: str, counts: np.ndarray) -> None:
    """Write ID.dat (two interleaved int16 signals, the second a copy of
    the first), ID.hea, and return nothing."""
    n = int(counts.size)
    data = np.empty(2 * n, dtype="<i2")
    data[0::2] = counts.astype("<i2")
    data[1::2] = counts.astype("<i2")
    (out_dir / f"{out_id}.dat").write_bytes(data.tobytes())
    first = int(counts[0])
    checksum = wrapped_checksum(counts)
    line = (f"{out_id}.dat 16 1000 16 0 {first} {checksum} 0 {LEAD}\n")
    hea = f"{out_id} 2 360 {n}\n" + line + line
    (out_dir / f"{out_id}.hea").write_text(hea, encoding="utf-8")


# ---------------------------------------------------------------------------
# Run
# ---------------------------------------------------------------------------

def run(ecg_dir, noise_dir, records, noise_name, part: str, levels,
        out_dir) -> dict:
    """Mix every record at every level; write outputs, SHA256SUMS.txt and
    manifest.json. Returns the manifest."""
    out_dir = Path(out_dir)
    if len(set(records)) != len(records):
        raise od.VerificationError("repeated record id")
    if len(set(levels)) != len(levels):
        raise od.VerificationError("repeated level")
    if part not in NOISE_FROM_S:
        raise od.VerificationError(f"unknown part {part!r}")
    noise_from_s = NOISE_FROM_S[part]

    input_hashes = {}
    rec_infos = [(rec_id, load_record(ecg_dir, rec_id)) for rec_id in records]
    for _rec_id, info in rec_infos:
        for name, digest in info["hashes"].items():
            input_hashes[f"{info['name']}/{name}"] = digest
    noise_info = load_noise(noise_dir, noise_name)
    for name, digest in noise_info["hashes"].items():
        input_hashes[f"{noise_name}/{name}"] = digest

    noise_full = noise_info["counts"]
    noise_seg = noise_full[noise_from_s * RATE:
                           (noise_from_s + SEGMENT_S) * RATE]
    if noise_seg.size < SEGMENT_S * RATE:
        raise od.VerificationError("noise segment is shorter than 900 s")
    seg_rms = noise_rms(noise_seg)
    noise_centered = noise_seg - noise_seg.mean()

    seg_lo, seg_hi = ECG_FROM_S * RATE, (ECG_FROM_S + SEGMENT_S) * RATE

    # All inputs are verified before anything is written.
    out_dir.mkdir(parents=True, exist_ok=True)
    entries = []
    written = []
    missing = []
    for rec_id, info in rec_infos:
        mv = info["mv"]
        beat_samples = [int(round(b * RATE)) - seg_lo
                        for b in info["beats"]
                        if seg_lo <= b * RATE < seg_hi]
        amplitude = qrs_amplitude(mv[seg_lo:seg_hi], beat_samples)
        for snr in levels:
            if snr is None:
                out_id = f"{rec_id}_none"
                try:
                    counts = mixed_counts(mv)
                except od.VerificationError as exc:
                    # Only int16 overflow may skip a cell; nothing else
                    # reaches mixed_counts as a VerificationError.
                    missing.append({"id": out_id, "record": rec_id,
                                    "noise": noise_name,
                                    "snr_db": None})
                    print(f"missing {out_id}: {exc}", file=sys.stderr)
                    continue
                gain = None
            else:
                gain = gain_for(amplitude, seg_rms, snr)
                mixed_mv = mv[seg_lo:seg_hi] + gain * noise_centered
                out_id = f"{rec_id}_{noise_name}_{level_token(snr)}"
                try:
                    counts = mixed_counts(mixed_mv)
                except od.VerificationError as exc:
                    missing.append({"id": out_id, "record": rec_id,
                                    "noise": noise_name, "snr_db": float(snr)})
                    print(f"missing {out_id}: {exc}", file=sys.stderr)
                    continue
            write_output(out_dir, out_id, counts)
            written.append(out_id)
            entries.append({
                "id": out_id,
                "record": rec_id,
                "noise": noise_name,
                "snr_db": None if snr is None else float(snr),
                "offset_s": 0 if snr is None else float(ECG_FROM_S),
                "amplitude_mv": amplitude,
                "noise_rms_counts": seg_rms,
                "gain_mv_per_count": gain,
            })

    if not written:
        raise od.VerificationError(
            "no output cell could be written: every cell exceeds int16 range")

    sums = []
    for out_id in written:
        for ext in ("dat", "hea"):
            name = f"{out_id}.{ext}"
            sums.append(f"{od.sha256_file(out_dir / name)}  {name}")
    (out_dir / "SHA256SUMS.txt").write_text("\n".join(sums) + "\n",
                                            encoding="utf-8")

    manifest = {
        "tool": "noise_mix.py",
        "disclaimer": od.DISCLAIMER,
        "part": part,
        "noise": noise_name,
        "constants": {
            "rate": RATE,
            "ecg_from_s": ECG_FROM_S,
            "segment_s": SEGMENT_S,
            "noise_from_s": NOISE_FROM_S[part],
            "trim": TRIM,
            "beat_half_s": BEAT_HALF_S,
            "out_gain": OUT_GAIN,
            "lead": LEAD,
        },
        "sha256_inputs": input_hashes,
        "entries": entries,
        "missing": missing,
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def parse_levels(text: str):
    """'none,24,18,12,6,0,-6' -> [None, 24, 18, 12, 6, 0, -6]."""
    levels = []
    for token in text.split(","):
        token = token.strip()
        if token == "none":
            levels.append(None)
        else:
            try:
                levels.append(int(token))
            except ValueError as exc:
                raise od.VerificationError(f"bad level {token!r}") from exc
    if not levels:
        raise od.VerificationError("no levels given")
    return levels


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="ECG noise mixer")
    parser.add_argument("--ecg-dir", required=True)
    parser.add_argument("--noise-dir", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--records", required=True,
                        help="comma-separated record ids")
    parser.add_argument("--noise", required=True)
    parser.add_argument("--part", required=True, choices=sorted(NOISE_FROM_S))
    parser.add_argument("--levels", required=True)
    args = parser.parse_args(argv)

    out_path = Path(args.out)
    if out_path.exists():
        print(f"FAIL: --out {args.out} already exists", file=sys.stderr)
        return 2
    try:
        records = [r.strip() for r in args.records.split(",") if r.strip()]
        if not records:
            raise od.VerificationError("no records given")
        run(Path(args.ecg_dir), Path(args.noise_dir), records, args.noise,
            args.part, parse_levels(args.levels), out_path)
        return 0
    except od.VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())