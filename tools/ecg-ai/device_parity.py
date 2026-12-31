#!/usr/bin/env python3
"""ECG AI milestone 4, step C: device self-test parity and latency tool.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Three subcommands:

    python device_parity.py pack --out FILE --per-record K IN.f64 [IN.f64 ...]
    python device_parity.py compare --model codec_v7_int8.oecq \
        --windows FILE --report report.json --logits logits.f32le \
        --out result.json [--run ID]
    python device_parity.py score --out result.json --record ID WINDOWS.csv \
        LOGITS.f32le ANN.atr [--record ID WINDOWS.csv LOGITS.f32le ANN.atr ...]

pack: take K windows evenly spread over each input (index floor(i*n/K)),
concatenate them as little-endian float64 and print a JSON manifest with
the SHA-256 and the sources. The result is the file windows.f64le for the
device self-test activity; at most 400 windows in total.

compare: verify the device report and the device bytes fail-closed (exit
2, no result), run the desktop model on the same bytes and apply the
FIXED PARITY CRITERION below. Exit 0 if pass, 1 if not.

score: score stored device logits against public MIT-BIH beat
annotations under the FIXED SCORING RULES below. It does not run the
model. No pass or fail verdict: exit 0 when scoring completed.

At import time only numpy and the standard library are used; the openecg
package is imported only inside the function that runs the desktop model,
the way openecg_desktop.py does it.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import importlib
import json
import struct
import sys
from pathlib import Path

import numpy as np

import openecg_desktop as od

# --------------------------------------------------------------------------
# FIXED PARITY CRITERION. Constants only; no command line option changes
# any of these.
# --------------------------------------------------------------------------
LOGIT_ABS_TOL = 0.01          # max |device - desktop| per head
ARGMAX_MARGIN_TOL = 0.02      # argmax flip allowed only if desktop
                              # top-two margin of that row is <= this
QRS_CENTRE_TOL = 1            # QRS run centre match, in samples
HEADS = (("frame", 4), ("beat", 6), ("rhythm", 6))
QRS_CLASS_INDEX = 2           # frame class index of a QRS sample

SAMPLES = 5000
WINDOW_BYTES = SAMPLES * 8    # one float64 window
LOGITS_PER_WINDOW = SAMPLES * (4 + 6 + 6) * 4  # 320000 bytes
MAX_WINDOWS = 400
REPORT_FORMAT = "sweepwave-ecg-selftest-1"
EXPECTED_MODEL_SHA256 = od.EXPECTED_MODEL_SHA256
EXPECTED_MISSING_LIBRARY = "LIBRARY_MISSING"
EXPECTED_ERRORS = ["WRONG_LENGTH", "WRONG_LENGTH",
                   "NONFINITE_INPUT", "NONFINITE_INPUT"]

# --------------------------------------------------------------------------
# FIXED SCORING RULES. Constants only; no command line option changes
# any of these.
# --------------------------------------------------------------------------
ATR_RATE_HZ = 360              # MIT annotation sample rate
DEVICE_RATE_HZ = 500           # window sample rate
MATCH_TOL_S = 0.15             # |event - reference| for a true positive
OWNED_LO = 1000                # owned samples: 1000 <= centre < 4000
OWNED_HI = 4000
OWNED_START_S = 2.0            # owned time: [start + 2 s, start + 8 s)
OWNED_END_S = 8.0
BEAT_CODES = set(range(1, 14)) | {25, 30, 34, 35, 38, 41}


class Refusal(RuntimeError):
    """Fail-closed refusal: exit 2 and no result file."""


# --------------------------------------------------------------------------
# pack
# --------------------------------------------------------------------------

def select_indices(n: int, k: int):
    """K window indices evenly spread over n windows: floor(i*n/K)."""
    return [(i * n) // k for i in range(k)]


def pack(out_path, per_record: int, inputs) -> dict:
    """Select windows from every input, write the concatenation and
    return the manifest dict. Raises Refusal on any bad request."""
    if per_record < 1:
        raise Refusal(f"per-record {per_record} < 1")
    inputs = [Path(p) for p in inputs]
    for path in inputs:
        if not path.is_file():
            raise Refusal(f"input file not found: {path}")
    out_path = Path(out_path)
    if out_path.exists():
        raise Refusal(f"output file already exists: {out_path}")

    total = per_record * len(inputs)
    if total > MAX_WINDOWS:
        raise Refusal(f"{total} windows in total exceeds {MAX_WINDOWS}")

    chunks = []
    sources = []
    for path in inputs:
        size = path.stat().st_size
        if size % WINDOW_BYTES != 0:
            raise Refusal(
                f"{path} has {size} bytes, not a whole number of "
                f"{WINDOW_BYTES}-byte windows"
            )
        data = np.fromfile(path, dtype="<f8")
        if data.size % SAMPLES != 0:
            raise Refusal(
                f"{path} has {data.size} float64 values, "
                f"not a whole number of {SAMPLES}-sample windows"
            )
        n = data.size // SAMPLES
        if n < 1:
            raise Refusal(f"{path} has no windows")
        if per_record > n:
            raise Refusal(
                f"per-record {per_record} > {n} windows in {path}"
            )
        if not np.isfinite(data).all():
            raise Refusal(f"{path} contains non-finite values")
        data = data.reshape(n, SAMPLES)
        for idx in select_indices(n, per_record):
            chunks.append(data[idx])
            sources.append({"file": str(path), "index": int(idx)})

    blob = np.concatenate(chunks).astype("<f8").tobytes()
    out_path.write_bytes(blob)
    return {
        "sha256": hashlib.sha256(blob).hexdigest(),
        "windows": len(chunks),
        "sources": sources,
    }


# --------------------------------------------------------------------------
# compare: fail-closed file and report checks (no model needed)
# --------------------------------------------------------------------------

def verify_report(report: dict, run_id=None) -> None:
    if report.get("format") != REPORT_FORMAT:
        raise Refusal(
            f"report format {report.get('format')!r} != {REPORT_FORMAT!r}"
        )
    if report.get("status") != "OK":
        raise Refusal(f"report status {report.get('status')!r} != 'OK'")
    if run_id is not None and report.get("run") != run_id:
        raise Refusal(
            f"report run {report.get('run')!r} != {run_id!r}"
        )
    if report.get("model_sha256") != EXPECTED_MODEL_SHA256:
        raise Refusal(
            f"report model sha256 {report.get('model_sha256')!r} != "
            f"{EXPECTED_MODEL_SHA256}"
        )


def _positive_int(report, key, where: str) -> int:
    value = report.get(key)
    if (not isinstance(value, int) or isinstance(value, bool)
            or value <= 0):
        raise Refusal(f"{where}{key} {value!r} is not an integer > 0")
    return value


def verify_timings(report: dict) -> None:
    """Every timing figure must be present and a positive integer, every
    result must carry its index and its qrs_runs list."""
    _positive_int(report, "open_ns", "report ")
    _positive_int(report, "first_call_ns", "report ")
    results = report.get("results") or []
    for i, rec in enumerate(results):
        _positive_int(rec, "infer_ns", f"results[{i}] ")
        _positive_int(rec, "cpu_ns", f"results[{i}] ")
        if rec.get("index") != i:
            raise Refusal(
                f"results[{i}].index {rec.get('index')!r} != {i}"
            )
        if "qrs_runs" not in rec:
            raise Refusal(f"results[{i}] has no qrs_runs")


def verify_window_lengths(report: dict, windows_path: Path,
                          logits_path: Path) -> int:
    n = report.get("windows")
    if not isinstance(n, int) or n < 1 or n > MAX_WINDOWS:
        raise Refusal(f"report window count {n!r} is not 1..{MAX_WINDOWS}")
    results = report.get("results")
    if not isinstance(results, list) or len(results) != n:
        raise Refusal(f"report has {len(results or [])} results, "
                      f"expected {n}")
    wsize = windows_path.stat().st_size
    if wsize != n * WINDOW_BYTES:
        raise Refusal(
            f"windows file {wsize} bytes != {n} * {WINDOW_BYTES}"
        )
    lsize = logits_path.stat().st_size
    if lsize != n * LOGITS_PER_WINDOW:
        raise Refusal(
            f"logits file {lsize} bytes != {n} * {LOGITS_PER_WINDOW}"
        )
    return n


def verify_window_hashes(report: dict, windows_path: Path,
                         logits_path: Path) -> None:
    """Per window: SHA-256 of the input bytes as packed, and of the
    output bytes in the logits file, must match the report."""
    with open(windows_path, "rb") as wf, open(logits_path, "rb") as lf:
        for i, rec in enumerate(report["results"]):
            in_bytes = wf.read(WINDOW_BYTES)
            if len(in_bytes) != WINDOW_BYTES:
                raise Refusal(f"windows file truncated at window {i}")
            want_in = rec.get("input_sha256")
            got_in = hashlib.sha256(in_bytes).hexdigest()
            if got_in != want_in:
                raise Refusal(
                    f"window {i} input sha256 {got_in} != report {want_in}"
                )
            out_bytes = lf.read(LOGITS_PER_WINDOW)
            if len(out_bytes) != LOGITS_PER_WINDOW:
                raise Refusal(f"logits file truncated at window {i}")
            want_out = rec.get("output_sha256")
            got_out = hashlib.sha256(out_bytes).hexdigest()
            if got_out != want_out:
                raise Refusal(
                    f"window {i} output sha256 {got_out} != report {want_out}"
                )


def split_logits(block: bytes, index: int):
    """One 320000-byte block into the three finite float32 heads."""
    if len(block) != LOGITS_PER_WINDOW:
        raise Refusal(f"window {index}: logits block {len(block)} bytes "
                      f"!= {LOGITS_PER_WINDOW}")
    arrays = {}
    offset = 0
    for name, cols in HEADS:
        raw = np.frombuffer(block[offset:offset + SAMPLES * cols * 4],
                            dtype="<f4")
        if not np.isfinite(raw).all():
            raise Refusal(f"window {index}: {name} logits non-finite")
        arrays[name] = raw.reshape(SAMPLES, cols).astype(np.float64)
        offset += SAMPLES * cols * 4
    return arrays


# --------------------------------------------------------------------------
# compare: the pure numeric criterion (arrays only, no files, no model)
# --------------------------------------------------------------------------

def qrs_runs_of(frame_argmax) -> list:
    """Maximal runs of consecutive samples with frame argmax == QRS,
    each end inclusive, over the full window."""
    mask = np.asarray(frame_argmax) == QRS_CLASS_INDEX
    runs = []
    idx = 0
    n = len(mask)
    while idx < n:
        if mask[idx]:
            j = idx
            while j < n and mask[j]:
                j += 1
            runs.append((idx, j - 1))
            idx = j
        else:
            idx += 1
    return runs


def compare_head(device: np.ndarray, desktop: np.ndarray) -> dict:
    """One head: max |device - desktop| and the argmax difference
    counts, split into allowed (desktop top-two margin <= tol) and
    not allowed."""
    absdiff = np.abs(device - desktop)
    max_abs = float(absdiff.max())
    device_arg = np.argmax(device, axis=1)
    desktop_arg = np.argmax(desktop, axis=1)
    flips = np.nonzero(device_arg != desktop_arg)[0]
    allowed = 0
    for row in flips:
        top2 = np.partition(desktop[row], -2)[-2:]
        margin = float(top2.max() - top2.min())
        if margin <= ARGMAX_MARGIN_TOL:
            allowed += 1
    diffs = int(flips.size)
    not_allowed = diffs - allowed
    return {
        "max_abs": max_abs,
        "argmax_diffs": diffs,
        "argmax_allowed": allowed,
        "argmax_not_allowed": not_allowed,
        "passed": max_abs <= LOGIT_ABS_TOL and not_allowed == 0,
    }


def compare_window(device: dict, desktop: dict, report_runs) -> dict:
    """Pure comparison of one window. device, desktop: dict head ->
    (5000, C) arrays. report_runs: the qrs_runs list from the report.
    Returns {passed, heads, qrs, worst_head}."""
    heads = {}
    worst_head = None
    worst_abs = -1.0
    for name, _cols in HEADS:
        figure = compare_head(device[name], desktop[name])
        heads[name] = figure
        if figure["max_abs"] > worst_abs:
            worst_abs = figure["max_abs"]
            worst_head = name

    device_runs = qrs_runs_of(np.argmax(device["frame"], axis=1))
    desktop_runs = qrs_runs_of(np.argmax(desktop["frame"], axis=1))
    report_ok = [[int(a), int(b)] for a, b in report_runs] == \
        [[int(a), int(b)] for a, b in device_runs]
    count_ok = len(device_runs) == len(desktop_runs)
    centres_ok = count_ok and all(
        abs((df + dl) / 2.0 - (kf + kl) / 2.0) <= QRS_CENTRE_TOL
        for (df, dl), (kf, kl) in zip(device_runs, desktop_runs)
    )
    qrs = {
        "device_runs": len(device_runs),
        "desktop_runs": len(desktop_runs),
        "count_match": count_ok,
        "centres_within_tol": centres_ok,
        "report_matches_device": report_ok,
        "passed": count_ok and centres_ok and report_ok,
    }
    passed = all(h["passed"] for h in heads.values()) and qrs["passed"]
    return {"passed": passed, "heads": heads, "qrs": qrs,
            "worst_head": worst_head}


def latency_summary(infer_ns) -> dict:
    """Latency in ms from the per-window infer_ns figures."""
    arr = np.asarray(infer_ns, dtype=np.float64) / 1e6
    if arr.size == 0:
        return {"min_ms": None, "median_ms": None, "p90_ms": None,
                "p95_ms": None, "max_ms": None}
    return {
        "min_ms": float(arr.min()),
        "median_ms": float(np.median(arr)),
        "p90_ms": float(np.percentile(arr, 90, method="linear")),
        "p95_ms": float(np.percentile(arr, 95, method="linear")),
        "max_ms": float(arr.max()),
    }


# --------------------------------------------------------------------------
# compare: the desktop model run (the only place openecg is imported)
# --------------------------------------------------------------------------

def desktop_head_logits(core, payload: bytes) -> dict:
    """Run the desktop codec on one window payload (float64 LE bytes)
    and return the three heads as (5000, C) float64 arrays."""
    frame_b, beat_b, rhythm_b = core.codec_logits(payload)
    n = SAMPLES
    if (len(frame_b) != n * 16 or len(beat_b) != n * 24
            or len(rhythm_b) != n * 24):
        raise Refusal("desktop logits sizes do not match 5000 samples")
    frame = np.frombuffer(frame_b, dtype="<f4").reshape(n, 4)
    beat = np.frombuffer(beat_b, dtype="<f4").reshape(n, 6)
    rhythm = np.frombuffer(rhythm_b, dtype="<f4").reshape(n, 6)
    if not (np.isfinite(frame).all() and np.isfinite(beat).all()
            and np.isfinite(rhythm).all()):
        raise Refusal("desktop logits contain non-finite values")
    return {"frame": frame.astype(np.float64),
            "beat": beat.astype(np.float64),
            "rhythm": rhythm.astype(np.float64)}


def run_desktop_core(model_path: Path):
    """Verify the model the way openecg_desktop.py does (reusing its
    functions, not copies) and return the loaded openecg._core module."""
    try:
        od.verify_model_file(model_path)
        model_bytes = Path(model_path).read_bytes()
        od.verify_openecg_version()
        od.verify_model_embedded(model_bytes)
        return importlib.import_module("openecg._core")
    except od.VerificationError as exc:
        raise Refusal(str(exc)) from exc


# --------------------------------------------------------------------------
# compare: command
# --------------------------------------------------------------------------

def cmd_compare(args) -> int:
    out_path = Path(args.out)
    if out_path.exists():
        raise Refusal(f"output file already exists: {out_path}")
    windows_path = Path(args.windows)
    report_path = Path(args.report)
    logits_path = Path(args.logits)
    for path in (windows_path, report_path, logits_path):
        if not path.is_file():
            raise Refusal(f"file not found: {path}")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    verify_report(report, args.run)
    verify_timings(report)
    n = verify_window_lengths(report, windows_path, logits_path)
    verify_window_hashes(report, windows_path, logits_path)

    core = run_desktop_core(Path(args.model))

    results = []
    with open(windows_path, "rb") as wf, open(logits_path, "rb") as lf:
        for i in range(n):
            payload = wf.read(WINDOW_BYTES)
            block = lf.read(LOGITS_PER_WINDOW)
            device = split_logits(block, i)
            desktop = desktop_head_logits(
                core, np.frombuffer(payload, dtype="<f8").tobytes())
            figure = compare_window(device, desktop,
                                    report["results"][i]["qrs_runs"])
            figure["window"] = i
            results.append(figure)

    all_passed = all(r["passed"] for r in results)
    worst_window = None
    worst_head = None
    worst_abs = -1.0
    for figure in results:
        for name, _cols in HEADS:
            value = figure["heads"][name]["max_abs"]
            if value > worst_abs:
                worst_abs = value
                worst_window = figure["window"]
                worst_head = name

    infer_ns = [rec["infer_ns"] for rec in report["results"]]
    cpu_ms = [rec["cpu_ns"] / 1e6 for rec in report["results"]]
    errors = report.get("errors")
    gates = {
        "all_windows_parity": all_passed,
        "first_equals_repeat": bool(report.get("first_equals_repeat")),
        "threads_bit_equal": bool(
            (report.get("threads") or {}).get("bit_equal")),
        "missing_library": report.get("missing_library")
        == EXPECTED_MISSING_LIBRARY,
        "typed_errors": errors == EXPECTED_ERRORS,
    }
    passed = all(gates.values())

    result = {
        "tool": "device_parity.py compare",
        "disclaimer": od.DISCLAIMER,
        "pass": passed,
        "gates": gates,
        "criterion": {
            "logit_abs_tol": LOGIT_ABS_TOL,
            "argmax_margin_tol": ARGMAX_MARGIN_TOL,
            "qrs_centre_tol_samples": QRS_CENTRE_TOL,
        },
        "windows": n,
        "worst_window": worst_window,
        "worst_head": worst_head,
        "worst_abs": worst_abs,
        "heads": {name: {
            "max_abs": max(r["heads"][name]["max_abs"] for r in results),
            "argmax_diffs": sum(r["heads"][name]["argmax_diffs"]
                                for r in results),
            "argmax_allowed": sum(r["heads"][name]["argmax_allowed"]
                                  for r in results),
            "argmax_not_allowed": sum(
                r["heads"][name]["argmax_not_allowed"] for r in results),
        } for name, _cols in HEADS},
        "per_window": results,
        "latency_ms": latency_summary(infer_ns),
        "median_cpu_ms": float(np.median(cpu_ms)),
        "open_ms": float(report["open_ns"]) / 1e6,
        "first_call_ms": float(report["first_call_ns"]) / 1e6,
        "first_equals_repeat": report.get("first_equals_repeat"),
        "threads": report.get("threads"),
        "errors": errors,
        "missing_library": report.get("missing_library"),
        "memory": report.get("memory"),
    }
    Path(args.out).write_text(json.dumps(result, indent=2) + "\n",
                              encoding="utf-8")
    return 0 if passed else 1


# --------------------------------------------------------------------------
# score
# --------------------------------------------------------------------------

def read_atr(data: bytes) -> list:
    """MIT annotation bytes to a list of beat sample numbers. Little-
    endian 16-bit words; code = word >> 10, value = word & 1023. Word 0
    ends the file. SKIP (59) adds the next 4 bytes as a signed 32-bit
    interval, high word first. AUX (63) skips value bytes plus one pad
    byte if value is odd. Codes 60, 61, 62 do not change the time. Any
    other code adds value to the time and, when in BEAT_CODES, records
    the sample. Raises Refusal on truncation or decreasing beat times."""
    beats = []
    time = 0
    last = None
    pos = 0
    while True:
        if pos + 2 > len(data):
            raise Refusal("atr data ends before the end word")
        word = struct.unpack("<H", data[pos:pos + 2])[0]
        pos += 2
        if word == 0:
            return beats
        code = word >> 10
        value = word & 1023
        if code == 59:  # SKIP
            if pos + 4 > len(data):
                raise Refusal("atr data ends inside a SKIP")
            hi = struct.unpack("<H", data[pos:pos + 2])[0]
            lo = struct.unpack("<H", data[pos + 2:pos + 4])[0]
            pos += 4
            interval = (hi << 16) | lo
            if interval >= 1 << 31:
                interval -= 1 << 32
            time += interval
        elif code == 63:  # AUX
            if pos + value > len(data):
                raise Refusal("atr data ends inside an AUX")
            pos += value
            if value % 2 == 1:
                if pos + 1 > len(data):
                    raise Refusal("atr data ends inside an AUX pad")
                pos += 1
        elif code in (60, 61, 62):  # NUM, SUB, CHN
            continue
        else:
            time += value
            if code in BEAT_CODES:
                if last is not None and time < last:
                    raise Refusal("atr beat times decrease")
                last = time
                beats.append(time)


def match_events(events, refs) -> int:
    """True positives between ascending event and reference times in
    seconds: two pointers, a pair within MATCH_TOL_S is a match."""
    i = j = tp = 0
    while i < len(events) and j < len(refs):
        d = events[i] - refs[j]
        if abs(d) <= MATCH_TOL_S:
            tp += 1
            i += 1
            j += 1
        elif d < 0:
            i += 1
        else:
            j += 1
    return tp


def score_record(record_id, csv_path, logits_path, atr_path) -> dict:
    """Score one record's device logits against its ATR annotations.
    Raises Refusal on any bad input."""
    csv_path = Path(csv_path)
    logits_path = Path(logits_path)
    atr_path = Path(atr_path)
    for path in (csv_path, logits_path, atr_path):
        if not path.is_file():
            raise Refusal(f"file not found: {path}")

    atr_bytes = atr_path.read_bytes()
    beats = read_atr(atr_bytes)
    if not beats:
        raise Refusal(f"record {record_id}: no beats in {atr_path}")

    csv_bytes = csv_path.read_bytes()
    rows = []
    with open(csv_path, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        names = reader.fieldnames or []
        if "start_ns" not in names or "result" not in names:
            raise Refusal(f"{csv_path} is missing start_ns or result")
        for row in reader:
            try:
                start_ns = int((row["start_ns"] or "").strip())
            except ValueError:
                raise Refusal(
                    f"{csv_path}: start_ns {row['start_ns']!r} "
                    "is not an integer")
            rows.append((start_ns, (row["result"] or "").strip()))
    prev = None
    for start_ns, _ in rows:
        if prev is not None and start_ns <= prev:
            raise Refusal(f"{csv_path}: start_ns not strictly increasing")
        prev = start_ns
    accepted = [s for s, r in rows if r == "ACCEPTED"]
    if not accepted:
        raise Refusal(f"{csv_path}: no ACCEPTED window")

    lsize = logits_path.stat().st_size
    if lsize != len(accepted) * LOGITS_PER_WINDOW:
        raise Refusal(f"logits file {lsize} bytes != {len(accepted)} * "
                      f"{LOGITS_PER_WINDOW}")

    per_window = []
    tp_all = fn_all = fp_all = 0
    block_index = 0
    with open(logits_path, "rb") as lf:
        for start_ns, result in rows:
            if result != "ACCEPTED":
                continue
            block = lf.read(LOGITS_PER_WINDOW)
            heads = split_logits(block, block_index)
            block_index += 1
            base = start_ns / 1e9
            centres = []
            events = []
            for first, last_run in qrs_runs_of(
                    np.argmax(heads["frame"], axis=1)):
                centre = (first + last_run) / 2
                if OWNED_LO <= centre < OWNED_HI:
                    centres.append(centre)
                    events.append(base + centre / DEVICE_RATE_HZ)
            refs = [b / ATR_RATE_HZ for b in beats
                    if base + OWNED_START_S <= b / ATR_RATE_HZ
                    < base + OWNED_END_S]
            tp = match_events(events, refs)
            fn = len(refs) - tp
            fp = len(events) - tp
            tp_all += tp
            fn_all += fn
            fp_all += fp
            per_window.append({"start_ns": start_ns, "tp": tp, "fn": fn,
                               "fp": fp, "events": centres})

    return {
        "record": record_id,
        "windows": len(rows),
        "accepted": len(accepted),
        "tp": tp_all,
        "fn": fn_all,
        "fp": fp_all,
        "sha256": {
            "csv": hashlib.sha256(csv_bytes).hexdigest(),
            "logits": hashlib.sha256(logits_path.read_bytes()).hexdigest(),
            "atr": hashlib.sha256(atr_bytes).hexdigest(),
        },
        "per_window": per_window,
    }


def cmd_score(args) -> int:
    out_path = Path(args.out)
    if out_path.exists():
        raise Refusal(f"output file already exists: {out_path}")
    seen = set()
    records = []
    for rec in args.record:
        if rec[0] in seen:
            raise Refusal(f"duplicate record id: {rec[0]}")
        seen.add(rec[0])
        records.append(score_record(rec[0], rec[1], rec[2], rec[3]))
    pooled = {k: sum(r[k] for r in records)
              for k in ("windows", "accepted", "tp", "fn", "fp")}
    result = {
        "tool": "device_parity.py score",
        "disclaimer": od.DISCLAIMER,
        "rules": {
            "atr_rate_hz": ATR_RATE_HZ,
            "device_rate_hz": DEVICE_RATE_HZ,
            "match_tol_s": MATCH_TOL_S,
            "owned_samples": f"{OWNED_LO} <= centre < {OWNED_HI}",
            "owned_time_s": f"[start + {OWNED_START_S}, "
                            f"start + {OWNED_END_S})",
            "beat_codes": sorted(BEAT_CODES),
        },
        "records": records,
        "pooled": pooled,
    }
    out_path.write_text(json.dumps(result, indent=2) + "\n",
                        encoding="utf-8")
    for r in records:
        print(f"{r['record']}: windows={r['windows']} "
              f"accepted={r['accepted']} tp={r['tp']} fn={r['fn']} "
              f"fp={r['fp']}")
    print(f"pooled: windows={pooled['windows']} "
          f"accepted={pooled['accepted']} tp={pooled['tp']} "
          f"fn={pooled['fn']} fp={pooled['fp']}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="ECG AI milestone 4: device parity and latency")
    sub = parser.add_subparsers(dest="command", required=True)

    p_pack = sub.add_parser("pack")
    p_pack.add_argument("--out", required=True)
    p_pack.add_argument("--per-record", type=int, required=True)
    p_pack.add_argument("inputs", nargs="+")

    p_cmp = sub.add_parser("compare")
    p_cmp.add_argument("--model", required=True,
                       help="path to the pinned codec_v7_int8.oecq")
    p_cmp.add_argument("--windows", required=True)
    p_cmp.add_argument("--report", required=True)
    p_cmp.add_argument("--logits", required=True)
    p_cmp.add_argument("--out", required=True)
    p_cmp.add_argument("--run", default=None)

    p_score = sub.add_parser("score")
    p_score.add_argument("--out", required=True)
    p_score.add_argument("--record", action="append", nargs=4, required=True,
                         metavar=("ID", "WINDOWS", "LOGITS", "ATR"))

    args = parser.parse_args(argv)
    try:
        if args.command == "pack":
            manifest = pack(args.out, args.per_record, args.inputs)
            print(json.dumps(manifest, indent=2))
            return 0
        if args.command == "score":
            return cmd_score(args)
        return cmd_compare(args)
    except Refusal as exc:
        print(f"REFUSED: {exc}", file=sys.stderr)
        return 2
    except Exception as exc:  # fail closed on anything unexpected
        print(f"FAIL: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())