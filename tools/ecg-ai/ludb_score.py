#!/usr/bin/env python3
"""LUDB boundary scorer for the experimental ECG demo, per
docs/ecg-annotation-demo.md ("Region rule", "Boundary scoring on LUDB").

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: export, infer, score, r1 (see main). Every refusal: reason
to stderr, exit 2, no output file. Outputs are written to a temporary
name and renamed; --out inside the checkout is refused. Only counts are
printed, never samples. Dependencies: numpy and the standard library
only; openecg is imported inside the functions that need it, so the
tests run without it.
"""
from __future__ import annotations

import argparse
import ast
import csv
import json
import re
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import openecg_desktop as od

VerificationError = od.VerificationError

VAL_IDS = (10, 11, 14, 20, 21, 22, 28, 33, 34, 35, 39, 47, 48, 53, 55,
           56, 66, 67, 70, 72, 73, 74, 78, 91, 92, 93, 95, 101, 115,
           119, 120, 133, 135, 154, 174, 178, 179, 189, 191, 194, 196)
LEADS = ("i", "ii", "iii", "avr", "avl", "avf",
         "v1", "v2", "v3", "v4", "v5", "v6")
TYPES = ("p_on", "p_off", "qrs_on", "qrs_off", "t_on", "t_off")
TOL_MS = {"p_on": 50, "p_off": 50, "qrs_on": 40, "qrs_off": 40,
          "t_on": 50, "t_off": 100}
WAVES = ("P", "QRS", "T")
WAVE_CLASS = {"P": 1, "QRS": 2, "T": 3}
WAVE_OF_TYPE = {"p_on": "P", "p_off": "P", "qrs_on": "QRS",
                "qrs_off": "QRS", "t_on": "T", "t_off": "T"}
RATE = 500
WINDOW_SAMPLES = 5000
SPAN_LO_MS = 2000
SPAN_HI_MS = 8000
PUBLISHED_F1 = 0.854
# The Kotlin EcgRejection names, in the enum's order.
REJECTION_NAMES = (
    "UNSUPPORTED_SIGNAL", "UNSUPPORTED_RATE", "OUTSIDE_RECORD",
    "HISTORY_EVICTED", "NOT_YET_COMPLETE", "MISSING_SAMPLE",
    "INVALID_SAMPLE", "NONFINITE_SAMPLE", "FLAT", "CLIPPED",
    "RANGE_TOO_LARGE", "BASELINE_UNSTABLE", "NOISY", "MOTION")
CROSS_CHECK_NAMES = ("AGREED", "DISAGREED", "NOT_CROSS_CHECKED")

# read_marks codes: 1 = N, 24 = p, 27 = t, 39 = "(", 40 = ")".
_MARK_N, _MARK_P, _MARK_T = 1, 24, 27
_MARK_OPEN, _MARK_CLOSE = 39, 40
_PEAK = {_MARK_P: "p", _MARK_N: "qrs", _MARK_T: "t"}


# --- Reading LUDB -----------------------------------------------------------

def verify(ludb, names) -> None:
    """Verify each "data/NAME" against SHA256SUMS.published; a missing
    entry, a missing file or a different hash is a VerificationError."""
    ludb = Path(ludb)
    sums_path = ludb / "SHA256SUMS.published"
    if not sums_path.is_file():
        raise VerificationError(f"missing {sums_path}")
    table = od.parse_sha256sums(sums_path)
    for name in names:
        if name not in table:
            raise VerificationError(f"{name} has no entry in SHA256SUMS.published")
        path = ludb / name
        if not path.is_file():
            raise VerificationError(f"missing record file {path}")
        actual = od.sha256_file(path)
        if actual != table[name]:
            raise VerificationError(
                f"{name} sha256 {actual} != SHA256SUMS entry {table[name]}")


_GAIN_RE = re.compile(r"^(-?[0-9]+(?:\.[0-9]+)?)\((-?[0-9]+(?:\.[0-9]+)?)\)/mV$")


def read_header(text: str) -> dict:
    """Record line "ID 12 500 5000"; signal lines "FILE 16 GAIN(BASELINE)
    /mV ADCRES ADCZERO INIT CHECKSUM BLOCK LEAD"; # lines ignored.
    Everything not exactly so is refused; exactly the 12 leads, no
    duplicate."""
    lines = [ln for ln in text.splitlines()
             if ln.strip() and not ln.lstrip().startswith("#")]
    if len(lines) != 13:
        raise VerificationError(
            f"header needs a record line and 12 signal lines, has {len(lines)}")
    rec = lines[0].split()
    if len(rec) != 4 or rec[1] != "12" or rec[2] != "500" \
            or rec[3] != str(WINDOW_SAMPLES):
        raise VerificationError(f"bad record line: {lines[0]!r}")
    signals = []
    for line in lines[1:]:
        tok = line.split()
        m = _GAIN_RE.match(tok[2]) if len(tok) == 9 else None
        if m is None or tok[1] != "16":
            raise VerificationError(f"bad signal line: {line!r}")
        try:
            signals.append({"file": tok[0], "gain": float(m.group(1)),
                            "baseline": float(m.group(2)),
                            "init": int(tok[5]), "checksum": int(tok[6]),
                            "lead": tok[8]})
        except ValueError as exc:
            raise VerificationError(f"bad signal line fields: {line!r}") from exc
    leads = [s["lead"] for s in signals]
    if set(leads) != set(LEADS) or len(set(leads)) != len(LEADS):
        raise VerificationError(f"signal leads are not the 12 LUDB leads: {leads}")
    return {"record_id": rec[0], "rate": 500, "nsamples": WINDOW_SAMPLES,
            "signals": signals}


def read_signals(header: dict, dat: bytes) -> dict:
    """Interleaved little-endian int16, exact size. Checks INIT and the
    16-bit wrapped checksum of every lead; -32768 becomes NaN;
    mV = (count - baseline) / gain. Selected by lead NAME, never by
    position. Returns {lead: float64 array}."""
    n, nlead = header["nsamples"], len(header["signals"])
    if len(dat) != n * nlead * 2:
        raise VerificationError(
            f"dat size {len(dat)} != {n * nlead * 2} bytes "
            f"({n} samples x {nlead} leads, int16)")
    counts = np.frombuffer(dat, dtype="<i2")
    out = {}
    for j, sig in enumerate(header["signals"]):
        col = counts[j::nlead].astype(np.int64)
        if int(col[0]) != sig["init"]:
            raise VerificationError(
                f"{sig['lead']} first sample {int(col[0])} != header INIT {sig['init']}")
        if int(np.sum(col) & 0xFFFF) != sig["checksum"] & 0xFFFF:
            raise VerificationError(
                f"{sig['lead']} 16-bit sum {int(np.sum(col) & 0xFFFF)} != checksum {sig['checksum']}")
        f = col.astype(np.float64)
        f[f == -32768.0] = np.nan
        out[sig["lead"]] = (f - sig["baseline"]) / sig["gain"]
    return out


def read_marks(atr_bytes: bytes) -> list:
    """Like od.decode_annotations, but returns [(sample, code)] for every
    time-advancing annotation (codes 1, 24, 27, 39, 40 and others)."""
    if len(atr_bytes) % 2 != 0:
        raise VerificationError(
            f"annotation file length {len(atr_bytes)} is not a whole number of 16-bit words")
    words = np.frombuffer(atr_bytes, dtype="<u2")
    n, t, marks, i = len(words), 0, [], 0
    while True:
        if i >= n:
            raise VerificationError("annotation file is truncated: no terminating end word")
        word = int(words[i])
        i += 1
        if word == od.ANN_END:
            break
        code, value = word >> 10, word & 0x3FF
        if code == od.ANN_CODE_SKIP:
            if i + 2 > n:
                raise VerificationError("truncated SKIP data: 32-bit interval past end of file")
            hi, lo = int(words[i]), int(words[i + 1])
            i += 2
            delta = (hi << 16) | lo
            if delta >= (1 << 31):
                delta -= 1 << 32
            t += delta
        elif code in (od.ANN_CODE_NUM, od.ANN_CODE_SUB, od.ANN_CODE_CHN):
            continue
        elif code == od.ANN_CODE_AUX:
            nwords = (value + 1) // 2
            if i + nwords > n:
                raise VerificationError("truncated AUX data: text past end of file")
            i += nwords
        else:
            t += value
            marks.append((t, code))
    return marks


def edges(marks: list) -> dict:
    """The rule of upstream openecg/ludb.py load_annotations: for each
    peak at list position i (p, N, t) the onset is the mark at i-1 if
    that is "(" and the offset is the mark at i+1 if that is ")"; a peak
    with only one bracket gives only that boundary. Returns six
    ascending lists of sample numbers in TYPES order."""
    out = {t: [] for t in TYPES}
    for i, (_s, code) in enumerate(marks):
        if code not in _PEAK:
            continue
        w = _PEAK[code]
        if i > 0 and marks[i - 1][1] == _MARK_OPEN:
            out[f"{w}_on"].append(marks[i - 1][0])
        if i + 1 < len(marks) and marks[i + 1][1] == _MARK_CLOSE:
            out[f"{w}_off"].append(marks[i + 1][0])
    return {t: sorted(v) for t, v in out.items()}


def annotated_range_ms(edge_lists: dict):
    """Smallest and largest of all six lists times 2, both inclusive, or
    None when there is no annotation at all."""
    all_pos = [s for t in TYPES for s in edge_lists[t]]
    if not all_pos:
        return None
    return 2 * min(all_pos), 2 * max(all_pos)


# --- Regions and scoring (integers in ms; one sample = 2 ms) ----------------

def python_regions(classes) -> list:
    """The region rule for ONE window, written independently of the
    Kotlin code: maximal runs of P/QRS/T clipped to samples 1000..3999
    (owned span [2 s, 8 s)), clipped ends marked cut. Returns tuples
    (wave, onset_ms, offset_ms, cut_start, cut_end), ascending."""
    cls = np.asarray(classes)
    if cls.shape != (WINDOW_SAMPLES,):
        raise VerificationError(f"classes have shape {cls.shape}, expected ({WINDOW_SAMPLES},)")
    if cls.min() < 0 or cls.max() > 3:
        raise VerificationError("class values must be in 0..3")
    out, i, n = [], 0, WINDOW_SAMPLES
    while i < n:
        c = int(cls[i])
        if c == 0:
            i += 1
            continue
        j = i
        while j + 1 < n and int(cls[j + 1]) == c:
            j += 1
        wave = next(w for w, k in WAVE_CLASS.items() if k == c)
        first, last = max(i, 1000), min(j, 3999)
        if first <= last:
            out.append((wave, first * 2, last * 2, i < 1000, j > 3999))
        i = j + 1
    return out


def _as_tuples(rows) -> Counter:
    return Counter((str(r[0]), int(r[1]), int(r[2]), bool(r[3]), bool(r[4]))
                   for r in rows)


def compare_regions(python, kotlin) -> int:
    """Multiset difference of two region lists, counted in both directions."""
    a, b = _as_tuples(python), _as_tuples(kotlin)
    return sum((a - b).values()) + sum((b - a).values())


def score_record(edge_lists: dict, regions: list) -> dict:
    """Per type: tp, fn, fp, neutral_pred, neutral_ref_matches, fn_cut
    and the signed errors (prediction minus reference) of the tp.

    Scored span: 2000 <= t < 8000 AND range_lo <= t <= range_hi; no
    annotated range is a VerificationError. Predictions are the onsets
    that are not cut_start and the offsets that are not cut_end;
    references are ALL references of the record of this type, also
    outside the scored span. Matching: all pairs with |difference| <=
    tolerance (inclusive), sorted by (difference, reference time,
    prediction time), one to one."""
    rng = annotated_range_ms(edge_lists)
    if rng is None:
        raise VerificationError("record has no annotated range")
    lo, hi = rng

    def scored(t: int) -> bool:
        return SPAN_LO_MS <= t < SPAN_HI_MS and lo <= t <= hi

    out = {}
    for t in TYPES:
        wave, is_on = WAVE_OF_TYPE[t], t.endswith("on")
        refs = [s * 2 for s in edge_lists[t]]
        preds = [r[1] if is_on else r[2]
                 for r in regions if r[0] == wave and not (r[3] if is_on else r[4])]
        tol = TOL_MS[t]
        pairs = sorted((abs(p - r), r, p)
                       for r in refs for p in preds if abs(p - r) <= tol)
        used_r, used_p, matched = set(), set(), []
        for _d, r, p in pairs:
            if r in used_r or p in used_p:
                continue
            used_r.add(r)
            used_p.add(p)
            matched.append((p, r))
        tp = sum(1 for _p, r in matched if scored(r))
        fn = [r for r in refs if scored(r) and r not in used_r]
        fn_cut = sum(1 for r in fn
                     if any(w == wave and (cs or ce)
                            and w_on <= r + tol and w_off >= r - tol
                            for w, w_on, w_off, cs, ce in regions))
        out[t] = {"tp": tp, "fn": len(fn),
                  "fp": sum(1 for p in preds if scored(p) and p not in used_p),
                  "neutral_pred": sum(1 for p in preds
                                      if not scored(p) and p not in used_p),
                  "neutral_ref_matches": sum(1 for _p, r in matched if not scored(r)),
                  "fn_cut": fn_cut,
                  "errors": [p - r for p, r in matched if scored(r)]}
    return out


def _ratio(a, b):
    return a / b if b else None


def pool(records: list) -> dict:
    """Per type over the scored records: references (tp + fn), tp, fn,
    fp, sensitivity, ppv, f1, fn_cut, neutral counts, median signed
    error, median and 95th percentile absolute error (numpy default).
    A ratio with denominator 0 is null, never 0 or NaN."""
    out = {}
    for t in TYPES:
        tp = sum(r[t]["tp"] for r in records)
        fn = sum(r[t]["fn"] for r in records)
        fp = sum(r[t]["fp"] for r in records)
        errors = [e for r in records for e in r[t]["errors"]]
        row = {"references": tp + fn, "tp": tp, "fn": fn, "fp": fp,
               "sensitivity": _ratio(tp, tp + fn), "ppv": _ratio(tp, tp + fp),
               "f1": _ratio(2 * tp, 2 * tp + fp + fn),
               "fn_cut": sum(r[t]["fn_cut"] for r in records),
               "neutral_pred": sum(r[t]["neutral_pred"] for r in records),
               "neutral_ref_matches": sum(r[t]["neutral_ref_matches"] for r in records),
               "median_signed_error_ms": None, "median_abs_error_ms": None,
               "p95_abs_error_ms": None}
        if errors:
            e = np.asarray(errors, dtype=np.float64)
            row["median_signed_error_ms"] = float(np.median(e))
            row["median_abs_error_ms"] = float(np.median(np.abs(e)))
            row["p95_abs_error_ms"] = float(np.percentile(np.abs(e), 95))
        out[t] = row
    return out


def bootstrap(records: list, resamples: int = 1000) -> dict:
    """95% bootstrap interval of F1 over whole scored records: seed 17,
    `resamples` resamples, the SAME draws for all six types; resamples
    with a null f1 are left out and counted."""
    rng = np.random.default_rng(17)
    n = len(records)
    if n == 0:
        raise VerificationError("bootstrap needs at least one record")
    draws = rng.integers(0, n, size=(resamples, n))
    per_type, skipped = {t: [] for t in TYPES}, {t: 0 for t in TYPES}
    for row in draws:
        pooled = pool([records[i] for i in row])
        for t in TYPES:
            f = pooled[t]["f1"]
            if f is None:
                skipped[t] += 1
            else:
                per_type[t].append(f)
    out = {}
    for t in TYPES:
        if per_type[t]:
            lo, hi = np.percentile(per_type[t], [2.5, 97.5])
            out[t] = {"low": float(lo), "high": float(hi), "skipped": skipped[t]}
        else:
            out[t] = {"low": None, "high": None, "skipped": skipped[t]}
    return out


# --- R1: the upstream check --------------------------------------------------

def load_upstream(path, ee=None) -> dict:
    """Take ONLY the assignment TOL_MS and the function boundaries_ms out
    of the upstream scripts/eval_boundary_sweep.py with ast (the script
    imports torch, which is not installed) and execute them in a
    namespace with np and ee = openecg.eval. Refuse if one is missing or
    TOL_MS differs from ours. Records the file's SHA-256."""
    if ee is None:
        import openecg.eval as ee  # imported inside; tests run without it
    src = Path(path).read_text(encoding="utf-8")
    ns = {"np": np, "ee": ee}
    found_tol = found_bounds = False
    for node in ast.parse(src).body:
        if isinstance(node, ast.Assign) and any(
                isinstance(t, ast.Name) and t.id == "TOL_MS" for t in node.targets):
            exec(compile(ast.Module(body=[node], type_ignores=[]), "<upstream TOL_MS>", "exec"), ns)
            found_tol = True
        elif isinstance(node, ast.FunctionDef) and node.name == "boundaries_ms":
            exec(compile(ast.Module(body=[node], type_ignores=[]), "<upstream boundaries_ms>", "exec"), ns)
            found_bounds = True
    if not found_tol or not found_bounds:
        raise VerificationError(f"{path} has no TOL_MS or no boundaries_ms")
    if ns["TOL_MS"] != TOL_MS:
        raise VerificationError(f"upstream TOL_MS {ns['TOL_MS']} != ours {TOL_MS}")
    return {"tol_ms": ns["TOL_MS"], "boundaries_ms": ns["boundaries_ms"],
            "sha256": od.sha256_file(path)}


def labels(edge_lists: dict) -> np.ndarray:
    """uint8[5000] of 0; for P then QRS then T, for (on, off) in zip of
    the onset and offset lists: labels[on:off + 1] = class, so a later
    wave overwrites an overlap. NOTE: the published source lacks the
    script that built this cache; this follows eval.gt_to_super_frames
    and the QTDB loader."""
    a = np.zeros(WINDOW_SAMPLES, dtype=np.uint8)
    for wave, cls in (("P", 1), ("QRS", 2), ("T", 3)):
        w = wave.lower()
        for on, off in zip(edge_lists[f"{w}_on"], edge_lists[f"{w}_off"]):
            a[on:off + 1] = cls
    return a


def _real_model(payload: bytes):
    """The pinned model worker; openecg is imported inside this function
    only, so the tests run without it."""
    from openecg import _core
    return _core.codec_logits(payload)


def _real_boundary_error(pred, gt, tolerance_ms, fs):
    from openecg import eval as ee
    return ee.boundary_error(pred, gt, tolerance_ms=tolerance_ms, fs=fs)


def r1(ludb, upstream_path, model_fn=None, boundary_error_fn=None, ee=None) -> dict:
    """41 records x 12 leads, whole window, no gate, raw mV to
    codec_logits, argmax; per window and type the upstream
    boundary_error with tolerance TOL_MS at fs 1000, f = 2sp/(s+p) or
    0.0, mean over the windows per type, then mean over the six types.
    An empty window counts as 0. A NaN in a window is a refusal. The
    model, boundary_error and eval module are injectable for tests."""
    if model_fn is None:
        model_fn = _real_model
    if boundary_error_fn is None:
        boundary_error_fn = _real_boundary_error
    up = load_upstream(upstream_path, ee=ee)
    boundaries_ms = up["boundaries_ms"]
    f1s, no_ref = {t: [] for t in TYPES}, {t: 0 for t in TYPES}
    windows, ludb = 0, Path(ludb)
    for rid in VAL_IDS:
        # LUDB has no ".atr": every lead has its own annotation file
        # named by the lead, data/ID.LEAD.
        verify(ludb, [f"data/{rid}.hea", f"data/{rid}.dat"]
                     + [f"data/{rid}.{lead}" for lead in LEADS])
        header = read_header((ludb / "data" / f"{rid}.hea").read_text(encoding="utf-8"))
        signals = read_signals(header, (ludb / "data" / f"{rid}.dat").read_bytes())
        for lead in LEADS:
            x = signals[lead]
            if not np.isfinite(x).all():
                raise VerificationError(f"record {rid} lead {lead}: NaN in the window")
            gm = boundaries_ms(labels(edges(
                read_marks((ludb / "data" / f"{rid}.{lead}").read_bytes()))))
            logits = model_fn(np.ascontiguousarray(x, dtype="<f8").tobytes())
            pm = boundaries_ms(od.decode_logits(*logits, WINDOW_SAMPLES).argmax(axis=1))
            windows += 1
            for t in TYPES:
                if not gm[t]:
                    no_ref[t] += 1
                r = boundary_error_fn(pm[t], gm[t], tolerance_ms=TOL_MS[t], fs=1000)
                s, p = r["sensitivity"], r["ppv"]
                f1s[t].append(2 * s * p / (s + p) if (s + p) > 0 else 0.0)
    per_type = {t: float(np.mean(f1s[t])) for t in TYPES}
    return {"per_type_f1": per_type,
            "macro_f1": float(np.mean([per_type[t] for t in TYPES])),
            "windows": windows, "windows_without_reference": no_ref,
            "upstream_sha256": up["sha256"]}


# --- Commands ---------------------------------------------------------------

def _out_path(out) -> Path:
    """Resolve --out; refuse anything inside the checkout or existing."""
    p = Path(out)
    root = Path(__file__).resolve().parents[2]
    try:
        rp = p.resolve()
    except OSError as exc:
        raise VerificationError(f"bad --out {out}") from exc
    if rp == root or root in rp.parents:
        raise VerificationError("--out must be outside the checkout")
    if p.exists():
        raise VerificationError(f"{p} already exists")
    return p


def _atomic_write(path: Path, data: bytes) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_bytes(data)
    tmp.replace(path)


def _read_windows_csv(path: Path) -> list:
    if not path.is_file():
        raise VerificationError(f"missing {path}")
    with open(path, newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration as exc:
            raise VerificationError(f"{path} is empty") from exc
        if header != ["id", "index", "start_ns", "result"]:
            raise VerificationError(f"{path} has the wrong header {header}")
        rows = []
        for row in reader:
            if not row:
                continue
            if len(row) != 4:
                raise VerificationError(f"bad windows.csv row {row}")
            rid, idx_s, start_s, result = row
            if result != "ACCEPTED" and result not in REJECTION_NAMES:
                raise VerificationError(f"unknown result {result!r}")
            try:
                rows.append((rid, int(idx_s), int(start_s), result))
            except ValueError as exc:
                raise VerificationError(f"bad windows.csv row {row}") from exc
    if not rows:
        raise VerificationError(f"{path} has no rows")
    return rows


def _read_regions_csv(path: Path) -> dict:
    """{id: [(wave, onset_ns, offset_ns, cut_start, cut_end, window)]};
    refusals: bad header, wave, cut flag or check name."""
    if not path.is_file():
        raise VerificationError(f"missing {path}")
    out = {}
    with open(path, newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration as exc:
            raise VerificationError(f"{path} is empty") from exc
        if header != ["id", "window", "wave", "onset_ns", "offset_ns",
                      "cut_start", "cut_end", "check"]:
            raise VerificationError(f"{path} has the wrong header {header}")
        for row in reader:
            if not row:
                continue
            if len(row) != 8:
                raise VerificationError(f"bad regions.csv row {row}")
            rid, widx_s, wave, on_s, off_s, cs, ce, check = row
            if wave not in WAVES:
                raise VerificationError(f"bad wave {wave!r}")
            if check not in CROSS_CHECK_NAMES:
                raise VerificationError(f"bad check {check!r}")
            if cs not in ("true", "false") or ce not in ("true", "false"):
                raise VerificationError(f"bad cut flag in row {row}")
            try:
                widx, on, off = int(widx_s), int(on_s), int(off_s)
            except ValueError as exc:
                raise VerificationError(f"bad regions.csv row {row}") from exc
            if widx != 0:
                raise VerificationError(
                    f"regions.csv row for {rid} has window {widx} != 0")
            out.setdefault(rid, []).append((wave, on, off, cs == "true", ce == "true"))
    return out


def cmd_export(args) -> int:
    ludb, out = Path(args.ludb), _out_path(args.out)
    ids = [str(r) for r in VAL_IDS]
    verify(ludb, [f"data/{r}.{e}" for r in ids for e in ("hea", "dat")])
    out.mkdir(parents=True, exist_ok=True)
    lines = []
    for rid in VAL_IDS:
        header = read_header((ludb / "data" / f"{rid}.hea").read_text(encoding="utf-8"))
        signals = read_signals(header, (ludb / "data" / f"{rid}.dat").read_bytes())
        x = signals["ii"]
        if x.size != WINDOW_SAMPLES:
            raise VerificationError(f"record {rid} lead ii has {x.size} samples")
        _atomic_write(out / f"ludb{rid}.f64", np.asarray(x, dtype="<f8").tobytes())
        lines.append(f"ludb{rid} {RATE} {WINDOW_SAMPLES}")
    _atomic_write(out / "manifest.txt", ("\n".join(lines) + "\n").encode())
    print(f"exported records={len(lines)}")
    return 0


def infer(prepared, out, model_fn) -> int:
    """One ID.cls per DISTINCT id in windows.csv: read ID.win.f64, require
    size = accepted windows of that id x WINDOW_SAMPLES * 8 bytes, run
    the model once per accepted window in order, write the concatenation
    of the class rows (an empty file when none is accepted). Returns the
    number of accepted windows inferred. model_fn is injectable."""
    prepared, out = Path(prepared), Path(out)
    rows = _read_windows_csv(prepared / "windows.csv")
    accepted = {}
    for rid, _idx, _start, result in rows:
        accepted[rid] = accepted.get(rid, 0) + (result == "ACCEPTED")
    chunk = WINDOW_SAMPLES * 8
    written = 0
    for rid, n_acc in accepted.items():
        win = prepared / f"{rid}.win.f64"
        if not win.is_file():
            raise VerificationError(f"missing {win}")
        size = win.stat().st_size
        if size != n_acc * chunk:
            raise VerificationError(
                f"{win.name} size {size} != {n_acc} accepted windows x {chunk} bytes")
        raw = win.read_bytes()
        parts = []
        for k in range(n_acc):
            logits = model_fn(raw[k * chunk:(k + 1) * chunk])
            classes = od.decode_logits(*logits, WINDOW_SAMPLES).argmax(axis=1)
            parts.append(classes.astype(np.uint8).tobytes())
        _atomic_write(out / f"{rid}.cls", b"".join(parts))
        written += n_acc
    return written


def cmd_infer(args) -> int:
    model_path = Path(args.model)
    od.verify_model_file(model_path)
    od.verify_openecg_version()
    od.verify_model_embedded(model_path.read_bytes())
    out = _out_path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    written = infer(Path(args.prepared), out, _real_model)
    print(f"inferred windows={written}")
    return 0


def cmd_score(args) -> int:
    ludb = Path(args.ludb)
    prepared, classes_dir = Path(args.prepared), Path(args.classes)
    regions_csv, out = Path(args.regions), _out_path(args.out)
    by_id = {}
    for rid, idx, start, result in _read_windows_csv(prepared / "windows.csv"):
        if idx != 0:
            raise VerificationError(f"windows.csv row {rid} has index {idx} != 0")
        if start != 0:
            raise VerificationError(f"windows.csv row {rid} has start_ns {start} != 0")
        if rid in by_id:
            raise VerificationError(f"windows.csv has more than one row for {rid}")
        by_id[rid] = result
    expected = [f"ludb{r}" for r in VAL_IDS]
    extra = sorted(set(by_id) - set(expected))
    if extra:
        raise VerificationError(
            f"windows.csv has ids that are not in the 41 validation ids: {extra}")
    missing = [eid for eid in expected if eid not in by_id]
    if missing:
        raise VerificationError(f"windows.csv is missing ids {missing}")
    regions = _read_regions_csv(regions_csv)
    for eid in regions:
        if eid not in by_id:
            raise VerificationError(f"regions.csv has id {eid} that is not in windows.csv")
        if by_id[eid] != "ACCEPTED":
            raise VerificationError(
                f"regions.csv has rows for the rejected record {eid}")

    # R2 first: the independent Python region rule against the Kotlin
    # rows, over ALL accepted records, so the refusal gives the total.
    r2_diff, py_regions = 0, {}
    for eid in expected:
        if by_id[eid] != "ACCEPTED":
            continue
        cls_path = classes_dir / f"{eid}.cls"
        if not cls_path.is_file():
            raise VerificationError(f"missing {cls_path}")
        if cls_path.stat().st_size != WINDOW_SAMPLES:
            raise VerificationError(f"{cls_path.name} size {cls_path.stat().st_size} != 5000")
        py_regions[eid] = python_regions(np.fromfile(cls_path, dtype=np.uint8))
        krows = []
        for wave, on, off, cs, ce in regions.get(eid, []):
            if on % 1_000_000 or off % 1_000_000:
                raise VerificationError(f"{eid}: region time is not a whole number of ms")
            krows.append((wave, on // 1_000_000, off // 1_000_000, cs, ce))
        r2_diff += compare_regions(py_regions[eid], krows)
    if r2_diff:
        raise VerificationError(
            f"R2: the Python regions differ from the Kotlin rows in {r2_diff} places")

    # The scores come FROM THE KOTLIN ROWS. LUDB has no ".atr": the
    # references come from lead ii's own annotation file.
    accepted, records = [], []
    for eid in expected:
        if by_id[eid] != "ACCEPTED":
            continue
        krows = [(wave, on // 1_000_000, off // 1_000_000, cs, ce)
                 for wave, on, off, cs, ce in regions.get(eid, [])]
        rid = eid[len("ludb"):]
        verify(ludb, [f"data/{rid}.ii"])
        marks = ludb / "data" / f"{rid}.ii"
        edge_lists = edges(read_marks(marks.read_bytes()))
        records.append(score_record(edge_lists, krows))
        accepted.append(eid)
    rejected = {eid: by_id[eid] for eid in expected if by_id[eid] != "ACCEPTED"}

    pooled = pool(records) if records else None
    boot = bootstrap(records) if records else None
    report = {"tool": "ludb_score.py", "disclaimer": od.DISCLAIMER,
              "accepted": accepted, "rejected": rejected,
              "r2_differences": r2_diff,
              "regions_sha256": od.sha256_file(regions_csv),
              "windows_csv_sha256": od.sha256_file(prepared / "windows.csv"),
              "per_type": None, "bootstrap": None}
    if pooled is not None:
        report["per_type"] = {t: dict(pooled[t], tolerance_ms=TOL_MS[t],
                                      scored_span_ms=[SPAN_LO_MS, SPAN_HI_MS],
                                      interval=boot[t]) for t in TYPES}
        report["bootstrap"] = boot
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    print(f"scored accepted={len(accepted)} rejected={len(rejected)} r2_differences={r2_diff}")
    return 0


def cmd_r1(args) -> int:
    model_path = Path(args.model)
    od.verify_model_file(model_path)
    od.verify_openecg_version()
    od.verify_model_embedded(model_path.read_bytes())
    out = _out_path(args.out)
    result = r1(Path(args.ludb), args.upstream)
    diff = abs(result["macro_f1"] - PUBLISHED_F1)
    report = dict(result)
    report.update({"published_f1": PUBLISHED_F1, "absolute_difference": diff,
                   "within_0_01": diff <= 0.01,
                   "model_sha256": od.sha256_file(model_path)})
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    print(f"r1 windows={result['windows']} types={len(TYPES)}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="LUDB boundary scorer (docs/ecg-annotation-demo.md)")
    sub = parser.add_subparsers(dest="cmd", required=True)
    for name, opts in (("export", ("--ludb", "--out")),
                       ("infer", ("--prepared", "--model", "--out")),
                       ("score", ("--ludb", "--prepared", "--classes",
                                  "--regions", "--out")),
                       ("r1", ("--ludb", "--model", "--upstream", "--out"))):
        p = sub.add_parser(name)
        for o in opts:
            p.add_argument(o, required=True)
    args = parser.parse_args(argv)
    handlers = {"export": cmd_export, "infer": cmd_infer,
                "score": cmd_score, "r1": cmd_r1}
    try:
        return handlers[args.cmd](args)
    except (od.VerificationError, OSError, UnicodeDecodeError, ValueError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())