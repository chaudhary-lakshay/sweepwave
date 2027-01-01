#!/usr/bin/env python3
"""Demo asset builder for the experimental ECG demo, per
docs/ecg-annotation-demo.md, section "Data" (frozen): writes the two
prerecorded strips from MIT-BIH record 105 (lead MLII) and LUDB record
10 (lead II) into one output folder.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Usage: python demo_assets.py --mitbih DIR --ludb DIR --out DIR
Every refusal: reason to stderr, exit 2, the out folder is not created.
Nothing is written before everything is read and checked. Dependencies:
numpy and the standard library only.
"""
from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path

import numpy as np

import ludb_score as ls
import openecg_desktop as od

VerificationError = od.VerificationError

MITBIH_RATE, MITBIH_SAMPLES = 360, 21600       # strip A: 0 to 60 s at 360 Hz
GAP_LO, GAP_HI = 10800, 10980                  # 30.0 s to 30.5 s removed
HOLD_LO, HOLD_HI = 16200, 17280                # 45 s to 48 s held at 45 s value
NS_PER_SAMPLE = 2_000_000                      # LUDB: one sample is 2 ms
SPAN_HI_NS = 10_000_000_000                    # LUDB window is 10 s
MARK_OPEN, MARK_CLOSE = 39, 40                 # "(" and ")"
PEAK_WAVE = {24: "P", 1: "QRS", 27: "T"}

SOURCES = (
    "mitbih105|MIT-BIH Arrhythmia Database 1.0.0 (PhysioNet), record 105, "
    "lead MLII, 0 to 60 s, 360 Hz|Changed by us: samples from 30.0 to 30.5 s "
    "removed; samples from 45 to 48 s held at the value at 45 s|"
    "Open Data Commons Attribution License v1.0",
    "ludb10|Lobachevsky University Electrocardiography Database 1.0.1 "
    "(PhysioNet), record 10, lead II, 10 s, 500 Hz|Not changed|"
    "Open Data Commons Attribution License v1.0",
)


def strip_a(phys, rate: int) -> np.ndarray:
    """float64 copy of the first 21600 samples of phys (mV): the half
    second from 30.0 s to 30.5 s becomes NaN, 45 s to 48 s is held at the
    value at 45 s. The input is not modified."""
    x = np.asarray(phys, dtype=np.float64)
    if rate != MITBIH_RATE:
        raise VerificationError(f"strip A needs rate {MITBIH_RATE}, got {rate}")
    if x.size < MITBIH_SAMPLES:
        raise VerificationError(
            f"strip A needs at least {MITBIH_SAMPLES} samples, has {x.size}")
    if not np.isfinite(x).all():
        raise VerificationError("strip A input has a non-finite sample")
    out = np.array(x[:MITBIH_SAMPLES])
    out[GAP_LO:GAP_HI] = np.nan
    out[HOLD_LO:HOLD_HI] = out[HOLD_LO]
    return out


def reference_rows(marks: list) -> list:
    """[(wave, onset_ns, offset_ns)] ascending by onset, from the output
    of ls.read_marks. A peak (24 P, 1 QRS, 27 T) needs "(" (39) directly
    before it and ")" (40) directly after it in the list."""
    rows = []
    for i, (sample, code) in enumerate(marks):
        if code not in PEAK_WAVE:
            continue
        if i == 0 or marks[i - 1][1] != MARK_OPEN:
            raise VerificationError(
                f"peak code {code} at sample {sample} has no '(' before it")
        if i + 1 >= len(marks) or marks[i + 1][1] != MARK_CLOSE:
            raise VerificationError(
                f"peak code {code} at sample {sample} has no ')' after it")
        on = marks[i - 1][0] * NS_PER_SAMPLE
        off = marks[i + 1][0] * NS_PER_SAMPLE
        if not 0 <= on <= off < SPAN_HI_NS:
            raise VerificationError(
                f"wave {PEAK_WAVE[code]} has times {on}..{off} ns, outside 0 to 10 s")
        rows.append((PEAK_WAVE[code], on, off))
    if not rows:
        raise VerificationError("the annotations have no P, QRS or T peak")
    return sorted(rows, key=lambda r: (r[1], r[2]))


def build(mitbih_dir, ludb_dir, out) -> list:
    """Read and check both records fully, then write manifest.txt,
    mitbih105.f64, ludb10.f64, reference.csv and sources.txt into out
    (created here, nowhere earlier). Returns [(name, bytes)]."""
    rec = od.load_record(Path(mitbih_dir), "105")
    phys = strip_a(rec["phys"], rec["header"]["rate"])
    ludb = Path(ludb_dir)
    ls.verify(ludb, ["data/10.hea", "data/10.dat", "data/10.ii"])
    header = ls.read_header(
        (ludb / "data" / "10.hea").read_text(encoding="utf-8"))
    x = ls.read_signals(header,
                        (ludb / "data" / "10.dat").read_bytes())["ii"]
    rows = reference_rows(
        ls.read_marks((ludb / "data" / "10.ii").read_bytes()))
    if x.size != header["nsamples"]:
        raise VerificationError(
            f"lead ii has {x.size} samples, header says {header['nsamples']}")
    manifest = "mitbih105 360 21600\nludb10 500 5000\n"
    csv = "id,wave,onset_ns,offset_ns\n" + "".join(
        f"ludb10,{w},{on},{off}\n" for w, on, off in rows)
    files = [
        ("mitbih105.f64", np.ascontiguousarray(phys, dtype="<f8").tobytes()),
        ("ludb10.f64", np.ascontiguousarray(x, dtype="<f8").tobytes()),
        ("manifest.txt", manifest.encode("ascii")),
        ("reference.csv", csv.encode("ascii")),
        ("sources.txt", ("\n".join(SOURCES) + "\n").encode("ascii")),
    ]
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    for name, data in files:
        ls._atomic_write(out / name, data)
    return files


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="ECG demo asset builder (docs/ecg-annotation-demo.md)")
    for opt in ("--mitbih", "--ludb", "--out"):
        parser.add_argument(opt, required=True)
    args = parser.parse_args(argv)
    try:
        out = ls._out_path(args.out)
        for name, data in build(args.mitbih, args.ludb, out):
            line = name
            if name.endswith(".f64"):
                line += f" samples={len(data) // 8}"
            line += f" sha256={hashlib.sha256(data).hexdigest()}"
            print(line)
        return 0
    except (od.VerificationError, OSError, UnicodeDecodeError, ValueError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())