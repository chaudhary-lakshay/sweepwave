#!/usr/bin/env python3
"""Independent Python implementation and scorer of the ECG interval
protocol, per docs/ecg-interval-demo.md. This is the independent side of
limit I1: written from that document alone.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: check, score (see main). Every refusal: reason on stderr,
exit 2, no output file. Differences on check: written and printed, exit 1.
Only numpy and the standard library. Only counts are printed.
"""
from __future__ import annotations

import argparse
import csv
import json
import sys
from collections import Counter, OrderedDict
from pathlib import Path

import numpy as np

import openecg_desktop as od
from ludb_score import (VerificationError, VAL_IDS, verify, read_marks,
                        _out_path, _atomic_write, _read_windows_csv)

WAVES = ("P", "QRS", "T")
WAVE_ORDER = {"P": 0, "QRS": 1, "T": 2}
TYPES = ("PR", "QRS", "QT", "CENTRE")
# The reasons of the table, in the checking order.
REASONS = ("STALE_RUN", "NOT_ANALYSED", "OVERLAP", "SPLIT_QRS", "AMBIGUOUS",
           "CUT", "SPAN_EDGE", "MISSING_P", "MISSING_T", "DISAGREED",
           "NO_LENGTH")
REF_REASONS = REASONS + ("NO_REFERENCE", "UNMATCHED")
CHECKS = ("AGREED", "DISAGREED", "NOT_CROSS_CHECKED")
NS_MS = 1_000_000
REF_LO_NS = 2_000_000_000   # 2 s
REF_HI_NS = 8_000_000_000   # 8 s
# read_marks codes: 1 = N, 24 = p, 27 = t, 39 = "(", 40 = ")".
_PEAK_CODE = {1: "QRS", 24: "P", 27: "T"}
_MARK_OPEN, _MARK_CLOSE = 39, 40

INTERVAL_HEADER = ["id", "window", "qrs_onset_ns", "interval",
                   "value_ns", "reason", "ref_ns", "ref_reason"]
REGIONS_HEADER = ["id", "window", "wave", "onset_ns", "offset_ns",
                  "cut_start", "cut_end", "check"]
REFERENCE_HEADER = ["id", "wave", "onset_ns", "offset_ns"]


# --- Readers (malformed input is refused, as in ludb_score.py) --------------

def _read_csv_rows(path: Path, header) -> list:
    if not path.is_file():
        raise VerificationError(f"missing {path}")
    with open(path, newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        try:
            got = next(reader)
        except StopIteration as exc:
            raise VerificationError(f"{path} is empty") from exc
        if got != header:
            raise VerificationError(f"{path} has the wrong header {got}")
        return [row for row in reader if row]


def read_regions(path: Path) -> list:
    """Region rows in file order as dicts with id, window (int >= 0),
    wave, onset_ns, offset_ns, cut_start, cut_end (bool), check. A bad
    flag, wave, check, number, a negative window or an offset before the
    onset is a refusal."""
    rows = []
    for row in _read_csv_rows(path, REGIONS_HEADER):
        if len(row) != 8:
            raise VerificationError(f"bad regions row {row}")
        rid, w_s, wave, on_s, off_s, cs, ce, check = row
        if not rid:
            raise VerificationError(f"bad regions row {row}")
        if wave not in WAVES:
            raise VerificationError(f"bad wave {wave!r} in row {row}")
        if check not in CHECKS:
            raise VerificationError(f"bad check {check!r} in row {row}")
        if cs not in ("true", "false") or ce not in ("true", "false"):
            raise VerificationError(f"bad cut flag in row {row}")
        try:
            window, on, off = int(w_s), int(on_s), int(off_s)
        except ValueError as exc:
            raise VerificationError(f"bad regions row {row}") from exc
        if window < 0:
            raise VerificationError(f"negative window in row {row}")
        if off < on:
            raise VerificationError(f"offset before onset in row {row}")
        rows.append({"id": rid, "window": window, "wave": wave,
                     "onset_ns": on, "offset_ns": off,
                     "cut_start": cs == "true", "cut_end": ce == "true",
                     "check": check})
    if not rows:
        raise VerificationError(f"{path} has no rows")
    return rows


def read_reference(path):
    """Optional reference.csv -> OrderedDict {id: [(wave, on, off)]} in
    file order, or None when no path was given."""
    if path is None:
        return None
    out = OrderedDict()
    for row in _read_csv_rows(Path(path), REFERENCE_HEADER):
        if len(row) != 4:
            raise VerificationError(f"bad reference row {row}")
        rid, wave, on_s, off_s = row
        if not rid:
            raise VerificationError(f"bad reference row {row}")
        if wave not in WAVES:
            raise VerificationError(f"bad wave {wave!r} in row {row}")
        try:
            on, off = int(on_s), int(off_s)
        except ValueError as exc:
            raise VerificationError(f"bad reference row {row}") from exc
        if off < on:
            raise VerificationError(f"offset before onset in row {row}")
        out.setdefault(rid, []).append((wave, on, off))
    if not out:
        raise VerificationError(f"{path} has no rows")
    return out


def read_intervals(path: Path) -> list:
    """Interval rows in file order as dicts. Exactly one of value_ns and
    reason, exactly one of ref_ns and ref_reason; names from the table.
    An empty field is None everywhere."""
    rows = []
    for row in _read_csv_rows(path, INTERVAL_HEADER):
        if len(row) != 8:
            raise VerificationError(f"bad intervals row {row}")
        rid, w_s, qrs_s, itype, v_s, reason, r_s, r_reason = row
        if not rid:
            raise VerificationError(f"bad intervals row {row}")
        if itype not in TYPES:
            raise VerificationError(f"bad interval {itype!r} in row {row}")
        if (v_s == "") == (reason == ""):
            raise VerificationError(f"row needs exactly one of value/reason: {row}")
        if (r_s == "") == (r_reason == ""):
            raise VerificationError(f"row needs exactly one of ref/ref_reason: {row}")
        if reason and reason not in REASONS:
            raise VerificationError(f"bad reason {reason!r} in row {row}")
        if r_reason and r_reason not in REF_REASONS:
            raise VerificationError(f"bad ref_reason {r_reason!r} in row {row}")
        try:
            window, qrs_on = int(w_s), int(qrs_s)
            value = int(v_s) if v_s else None
            ref_ns = int(r_s) if r_s else None
        except ValueError as exc:
            raise VerificationError(f"bad intervals row {row}") from exc
        if window < 0:
            raise VerificationError(f"negative window in row {row}")
        rows.append({"id": rid, "window": window, "qrs_onset_ns": qrs_on,
                     "interval": itype, "value_ns": value,
                     "reason": reason or None,
                     "ref_ns": ref_ns, "ref_reason": r_reason or None})
    if not rows:
        raise VerificationError(f"{path} has no rows")
    return rows


# --- The rules (part 1) -------------------------------------------------------

def sort_span(regions: list) -> list:
    """Span list: sorted by onset, then offset, then P, QRS, T."""
    return sorted(regions, key=lambda r: (r["onset_ns"], r["offset_ns"],
                                          WAVE_ORDER[r["wave"]]))


def _overlaps(a: tuple, b: tuple) -> bool:
    """Closed intervals share an instant; both ends belong to a region."""
    return max(a[0], b[0]) <= min(a[1], b[1])


def value_or_reason(span: list, itype: str, i: int,
                    stale: bool = False) -> tuple:
    """(value_ns, None) or (None, reason) for the QRS at position i of
    the span list. Reasons in the order of the table. STALE_RUN needs
    the stale flag; NOT_ANALYSED is a coverage state that a region list
    cannot show, so it is never produced here."""
    if itype not in TYPES:
        raise VerificationError(f"bad interval type {itype!r}")
    qrs = span[i]
    if qrs["wave"] != "QRS":
        raise VerificationError("a value is always taken at a QRS region")
    prev_q = next((j for j in range(i - 1, -1, -1)
                   if span[j]["wave"] == "QRS"), None)
    next_q = next((j for j in range(i + 1, len(span))
                   if span[j]["wave"] == "QRS"), None)
    left = span[prev_q + 1:i] if prev_q is not None else span[:i]
    right = span[i + 1:next_q] if next_q is not None else span[i + 1:]
    gap = {"PR": left, "QT": right, "CENTRE": right}.get(itype, [])
    # Used regions: the QRS; for PR every P of the left gap; for QT every
    # T of the right gap; for centre to centre also the next QRS.
    used = [qrs]
    if itype == "PR":
        used += [r for r in left if r["wave"] == "P"]
    elif itype == "QT":
        used += [r for r in right if r["wave"] == "T"]
    if itype == "CENTRE" and next_q is not None:
        used.append(span[next_q])
    if stale:
        return None, "STALE_RUN"
    # OVERLAP: a used region or any region of the used gap shares an
    # instant with any other region of the span list.
    for a in used + gap:
        for b in span:
            if b is not a and _overlaps((a["onset_ns"], a["offset_ns"]),
                                        (b["onset_ns"], b["offset_ns"])):
                return None, "OVERLAP"
    # SPLIT_QRS: a used QRS has another QRS directly before or after it.
    for q in used:
        if q["wave"] != "QRS":
            continue
        pos = span.index(q)
        if (pos > 0 and span[pos - 1]["wave"] == "QRS") or \
                (pos + 1 < len(span) and span[pos + 1]["wave"] == "QRS"):
            return None, "SPLIT_QRS"
    # AMBIGUOUS: more than one P or T, or a P before a T in the used
    # gap; never given for the QRS duration.
    ps = [k for k, r in enumerate(gap) if r["wave"] == "P"]
    ts = [k for k, r in enumerate(gap) if r["wave"] == "T"]
    if gap and (len(ps) > 1 or len(ts) > 1 or (ps and ts and ps[0] < ts[0])):
        return None, "AMBIGUOUS"
    # CUT: a used region is cut by the edge of the owned span.
    if any(r["cut_start"] or r["cut_end"] for r in used):
        return None, "CUT"
    # SPAN_EDGE: a used region is first or last of the list, or centre
    # to centre has no next QRS.
    if itype == "CENTRE" and next_q is None:
        return None, "SPAN_EDGE"
    for r in used:
        pos = span.index(r)
        if pos == 0 or pos == len(span) - 1:
            return None, "SPAN_EDGE"
    # MISSING_P / MISSING_T; SPAN_EDGE comes before them.
    if itype == "PR" and not ps:
        return None, "MISSING_P"
    if itype == "QT" and not ts:
        return None, "MISSING_T"
    # DISAGREED.
    if any(r["check"] == "DISAGREED" for r in used):
        return None, "DISAGREED"
    # NO_LENGTH: a used region has only one sample.
    if any(r["offset_ns"] == r["onset_ns"] for r in used):
        return None, "NO_LENGTH"
    # The value.
    if itype == "PR":
        p = next(r for r in left if r["wave"] == "P")
        return qrs["onset_ns"] - p["onset_ns"], None
    if itype == "QRS":
        return qrs["offset_ns"] - qrs["onset_ns"], None
    if itype == "QT":
        t = next(r for r in right if r["wave"] == "T")
        return t["offset_ns"] - qrs["onset_ns"], None
    nxt = span[next_q]
    return ((nxt["onset_ns"] + nxt["offset_ns"]
             - qrs["onset_ns"] - qrs["offset_ns"]) // 2, None)


# --- Region grouping, matching, expected intervals file (part 2) ------------

def group_regions(rows: list) -> OrderedDict:
    """{id: {window: [region dicts]}}; records in file order (manifest
    order), window lists sorted by onset, offset, wave."""
    out = OrderedDict()
    for row in rows:
        out.setdefault(row["id"], {}).setdefault(
            row["window"], []).append(row)
    for rec in out.values():
        for wins in rec.values():
            wins.sort(key=lambda r: (r["onset_ns"], r["offset_ns"],
                                     WAVE_ORDER[r["wave"]]))
    return out


def match_one_to_one(model, reference) -> dict:
    """One to one overlap matching of two lists of (on, off): a pair is
    kept when neither side overlaps another one. Returns {mi: ri}."""
    pairs = [(mi, ri) for mi, m in enumerate(model)
             for ri, r in enumerate(reference) if _overlaps(m, r)]
    out = {}
    for mi, ri in pairs:
        if sum(1 for a, _b in pairs if a == mi) == 1 and \
                sum(1 for _a, b in pairs if b == ri) == 1:
            out[mi] = ri
    return out


def _ref_spans_for(ref_map) -> dict:
    """{id: {"span": sorted span list, "qrs": [(on, off)] of the QRS
    waves}}; for the reference the whole record is one span."""
    out = {}
    for rid, waves in ref_map.items():
        regions = [{"wave": w, "onset_ns": on, "offset_ns": off,
                    "cut_start": False, "cut_end": False, "check": "AGREED"}
                   for w, on, off in waves]
        span = sort_span(regions)
        out[rid] = {"span": span,
                    "qrs": [(r["onset_ns"], r["offset_ns"])
                            for r in span if r["wave"] == "QRS"]}
    return out


def ref_columns(model_qrs: list, ref_spans: dict, record_id: str) -> tuple:
    """One call per record. model_qrs is the full list of all model QRS
    regions of the record, from all windows, in time order, cut ones
    too. One to one overlap matching against the reference QRS waves:
    a pair survives only when neither side overlaps another one, so a
    reference QRS over two model QRS leaves both UNMATCHED. Returns
    ({(window, onset): ref span index or None}, reference span info),
    or (None, None) when the record has no reference."""
    info = ref_spans.get(record_id)
    if info is None:
        return None, None
    match = match_one_to_one([(r["onset_ns"], r["offset_ns"])
                              for _w, r in model_qrs], info["qrs"])
    qrs_index = [j for j, r in enumerate(info["span"]) if r["wave"] == "QRS"]
    out = {}
    for mi, (w, r) in enumerate(model_qrs):
        out[(w, r["onset_ns"])] = qrs_index[match[mi]] if mi in match else None
    return out, info


def expected_rows(region_groups: OrderedDict, reference) -> list:
    """The exact interval rows: records in manifest order, windows in
    time order, QRS by onset, four rows each in the order PR, QRS, QT,
    CENTRE. The reference columns only from reference.csv; without it
    every ref_reason is NO_REFERENCE."""
    ref_spans = _ref_spans_for(reference) if reference is not None else None
    rows = []
    for rid, windows in region_groups.items():
        # the matching uses all model QRS of the record, once per record
        model_qrs = [(w, r) for w in sorted(windows)
                     for r in sort_span(windows[w]) if r["wave"] == "QRS"]
        rec_ref = (ref_columns(model_qrs, ref_spans, rid)
                   if reference is not None else (None, None))
        for widx in sorted(windows):
            span = sort_span(windows[widx])
            for j, qrs in enumerate(span):
                if qrs["wave"] != "QRS":
                    continue
                for itype in TYPES:
                    value, reason = value_or_reason(span, itype, j)
                    if rec_ref[1] is None:
                        ref_ns, ref_reason = None, "NO_REFERENCE"
                    else:
                        rj = rec_ref[0].get((widx, qrs["onset_ns"]))
                        if rj is None:
                            ref_ns, ref_reason = None, "UNMATCHED"
                        else:
                            rv, rr = value_or_reason(rec_ref[1]["span"],
                                                     itype, rj)
                            ref_ns, ref_reason = ((rv, None)
                                                  if rv is not None
                                                  else (None, rr))
                    rows.append({
                        "id": rid, "window": widx,
                        "qrs_onset_ns": qrs["onset_ns"], "interval": itype,
                        "value_ns": value, "reason": reason,
                        "ref_ns": ref_ns, "ref_reason": ref_reason})
    return rows


def format_intervals(rows: list) -> str:
    """Exact text of an intervals file, lines end with a newline."""
    out = [",".join(INTERVAL_HEADER)]
    for r in rows:
        out.append(",".join([
            r["id"], str(r["window"]), str(r["qrs_onset_ns"]), r["interval"],
            "" if r["value_ns"] is None else str(r["value_ns"]),
            r["reason"] or "",
            "" if r["ref_ns"] is None else str(r["ref_ns"]),
            r["ref_reason"] or ""]))
    return "\n".join(out) + "\n"


# --- I1 and I2 (parts 3 and 4) ------------------------------------------------

def compare_rows(actual: list, expected: list) -> tuple:
    """Row by row in order: number of rows that differ (all columns),
    the difference in the number of rows, and the difference entries."""
    diffs = []
    for n in range(min(len(actual), len(expected))):
        bad = [k for k in INTERVAL_HEADER
               if actual[n][k] != expected[n][k]]
        if bad:
            diffs.append({"row": n, "columns": bad,
                          "actual": {k: actual[n][k] for k in bad},
                          "expected": {k: expected[n][k] for k in bad}})
    return len(diffs), len(actual) - len(expected), diffs


def i2_failures(intervals: list, region_rows: list) -> list:
    """Every row with a value: it must be the difference of two ends
    (centre to centre: of two middles) of fitting regions of the same
    record and window, with this row's QRS as one of them. Checked from
    the region file alone, without the rules of part 1."""
    by_span = {}
    for r in region_rows:
        by_span.setdefault((r["id"], r["window"]), []).append(r)
    failures = []
    for n, row in enumerate(intervals):
        v = row["value_ns"]
        if v is None:
            continue
        regs = by_span.get((row["id"], row["window"]), [])
        qrs_on, itype = row["qrs_onset_ns"], row["interval"]
        qrs = [r for r in regs if r["wave"] == "QRS" and r["onset_ns"] == qrs_on]
        ok = False
        if qrs:
            if itype == "PR":
                ok = any(r["wave"] == "P" and r["onset_ns"] == qrs_on - v
                         and r["onset_ns"] < qrs_on for r in regs)
            elif itype == "QRS":
                ok = any(r["offset_ns"] - r["onset_ns"] == v for r in qrs)
            elif itype == "QT":
                ok = any(r["wave"] == "T" and r["offset_ns"] == qrs_on + v
                         and r["offset_ns"] > qrs_on for r in regs)
            else:
                ok = any(r["wave"] == "QRS" and r["onset_ns"] > qrs_on and
                         (r["onset_ns"] + r["offset_ns"] - qrs_on
                          - qrs[0]["offset_ns"]) // 2 == v for r in regs)
        if not ok:
            failures.append({"row": n, "id": row["id"],
                             "window": row["window"],
                             "qrs_onset_ns": qrs_on, "interval": itype,
                             "value_ns": v,
                             "why": "no fitting region ends give this value"})
    return failures


# --- Reference waves from LUDB marks ------------------------------------------

def reference_waves_from_marks(marks: list) -> tuple:
    """One wave per peak mark (p, N, t) of LUDB lead ii: onset is the
    bracket directly before the peak, offset the one directly after;
    2 ms per sample. A missing end is set to the peak and the wave is
    cut; a peak without both marks gets both ends at the peak, cut.
    Returns (span list region dicts, number of peaks with exactly one
    mark missing, number of peaks with both marks missing). The bracket
    is read from the mark itself, never by zipping separate sorted
    lists, so a missing bracket shifts no later wave."""
    waves, one_missing, both_missing = [], 0, 0
    for i, (sample, code) in enumerate(marks):
        if code not in _PEAK_CODE:
            continue
        before = i > 0 and marks[i - 1][1] == _MARK_OPEN
        after = i + 1 < len(marks) and marks[i + 1][1] == _MARK_CLOSE
        if before or after:
            if not (before and after):
                one_missing += 1
        else:
            both_missing += 1
        on = marks[i - 1][0] * 2_000_000 if before else sample * 2_000_000
        off = marks[i + 1][0] * 2_000_000 if after else sample * 2_000_000
        waves.append({"wave": _PEAK_CODE[code], "onset_ns": on,
                      "offset_ns": off, "cut_start": not before,
                      "cut_end": not after, "check": "AGREED"})
    return waves, one_missing, both_missing


# --- Scoring (part 6) ------------------------------------------------------------

def _error_stats(errors_ms: list) -> dict:
    """count, mean, std (n - 1; null below 2), median, 5th and 95th
    percentile of the signed error, median, 95th percentile and maximum
    of the absolute error. Nulls when there is no measured beat."""
    if not errors_ms:
        return {"count": 0, "mean_ms": None, "std_ms": None,
                "median_ms": None, "p5_ms": None, "p95_ms": None,
                "median_abs_ms": None, "p95_abs_ms": None, "max_abs_ms": None}
    e = np.asarray(errors_ms, dtype=np.float64)
    a = np.abs(e)
    return {"count": int(e.size), "mean_ms": float(np.mean(e)),
            "std_ms": float(np.std(e, ddof=1)) if e.size >= 2 else None,
            "median_ms": float(np.median(e)),
            "p5_ms": float(np.percentile(e, 5)),
            "p95_ms": float(np.percentile(e, 95)),
            "median_abs_ms": float(np.median(a)),
            "p95_abs_ms": float(np.percentile(a, 95)),
            "max_abs_ms": float(np.max(a))}


def _bootstrap(records: list, resamples: int = 1000) -> dict:
    """95% bootstrap interval of the mean signed error and of the median
    absolute error over accepted records: 1000 resamples, seed 17, the
    SAME draws for all interval types; resamples without an error value
    are left out and counted."""
    n = len(records)
    if n == 0:
        raise VerificationError("bootstrap needs at least one record")
    rng = np.random.default_rng(17)
    draws = rng.integers(0, n, size=(resamples, n))
    out = {}
    for t in TYPES:
        means, abs_med, skipped = [], [], 0
        for row in draws:
            pooled = [e for i in row for e in records[i][t]["errors_ms"]]
            if not pooled:
                skipped += 1
                continue
            e = np.asarray(pooled, dtype=np.float64)
            means.append(float(np.mean(e)))
            abs_med.append(float(np.median(np.abs(e))))
        if means:
            lo, hi = np.percentile(means, [2.5, 97.5])
            alo, ahi = np.percentile(abs_med, [2.5, 97.5])
            out[t] = {"mean_signed_ms": {"low": float(lo), "high": float(hi)},
                      "median_abs_ms": {"low": float(alo), "high": float(ahi)},
                      "skipped": skipped}
        else:
            out[t] = {"mean_signed_ms": {"low": None, "high": None},
                      "median_abs_ms": {"low": None, "high": None},
                      "skipped": skipped}
    return out


def _ratio(a, b):
    return a / b if b else None


def _flat_qrs(by_win: dict) -> list:
    """Flat model QRS list: [(window, region)], windows in time order."""
    return [(widx, r) for widx in sorted(by_win) for r in by_win[widx]]


def _gap_wave(ref_span: list, j: int, wave: str, side: str) -> list:
    """The single P of the left gap or the single T of the right gap of
    the reference QRS at j (its value is available, so there is one)."""
    qrs_idx = [k for k, r in enumerate(ref_span) if r["wave"] == "QRS"]
    pos = qrs_idx.index(j)
    lo = qrs_idx[pos - 1] + 1 if side == "left" and pos > 0 else 0
    hi = qrs_idx[pos + 1] if side == "right" and pos + 1 < len(qrs_idx) \
        else len(ref_span)
    return [r for r in ref_span[lo:hi] if r["wave"] == wave]


def _score_record(eid: str, refused: bool, model_qrs_by_win: dict,
                  model_by_win: dict, rows: list, ref_span: list) -> dict:
    """Per-type counters of one record: reference set, measured, causes
    of the unmeasured beats, causes of the model values without an
    error, wave mismatches and the signed errors in ms. The model values
    come from the given intervals rows; the matching uses all model QRS
    regions of this record, cut ones too. model_by_win holds ALL regions
    of each window (the wave check needs the P and T)."""
    out = {}
    ref_span = sort_span(ref_span)
    ref_qrs = [j for j, r in enumerate(ref_span) if r["wave"] == "QRS"]
    in_range = {j: REF_LO_NS <= ref_span[j]["onset_ns"]
                and ref_span[j]["offset_ns"] < REF_HI_NS for j in ref_qrs}
    model_qrs = _flat_qrs(model_qrs_by_win)
    # One to one matching against the reference QRS waves of the record;
    # the reference side is kept in ref_span indices.
    match = {mi: ref_qrs[ri] for mi, ri in
             match_one_to_one([(r["onset_ns"], r["offset_ns"])
                               for _w, r in model_qrs],
                              [(ref_span[j]["onset_ns"],
                                ref_span[j]["offset_ns"]) for j in ref_qrs]).items()}
    matched_by_ri = {ri: mi for mi, ri in match.items()}
    # The interval rows of this record, by (window, QRS onset).
    lookup = {}
    for row in rows:
        lookup.setdefault((row["window"], row["qrs_onset_ns"]), {})[
            row["interval"]] = row
    for t in TYPES:
        ref_values = {j: value_or_reason(ref_span, t, j) for j in ref_qrs}
        ref_set = [j for j in ref_qrs
                   if in_range[j] and ref_values[j][0] is not None]
        errors_ms, errors_by_win, wave_mismatch = [], {}, 0
        model_causes = Counter()
        measured = 0
        for mi, (widx, r) in enumerate(model_qrs):
            row = lookup.get((widx, r["onset_ns"]), {}).get(t)
            if row is None or row["value_ns"] is None:
                continue  # not a model value
            v = row["value_ns"]
            ri = match.get(mi)
            if ri is None:
                model_causes["UNMATCHED"] += 1
                continue
            if ref_values[ri][0] is None:
                model_causes["REFERENCE_UNAVAILABLE"] += 1
                continue
            if not in_range[ri]:
                model_causes["OUTSIDE_REFERENCE_SET"] += 1
                continue
            measured += 1  # every model value lands in exactly one bucket
            err = (v - ref_values[ri][0]) / NS_MS
            errors_ms.append(err)
            errors_by_win.setdefault(str(widx), []).append(err)
            if _wave_differs(t, v, mi, model_qrs, model_by_win,
                             ref_span, ri, match):
                wave_mismatch += 1
        # Sum check of the model values: measured + UNMATCHED +
        # REFERENCE_UNAVAILABLE + OUTSIDE_REFERENCE_SET = the number of
        # model values of this record and type; refuse otherwise.
        n_values = sum(1 for row in rows
                       if row["interval"] == t and row["value_ns"] is not None)
        if measured + sum(model_causes.values()) != n_values:
            raise VerificationError(
                f"{eid} {t}: measured {measured} + model causes "
                f"{dict(model_causes)} != model values {n_values}")
        # Causes of the reference-set beats that are not measured.
        causes = Counter()
        if refused:
            causes["REFUSED_RECORD"] += len(ref_set)
        else:
            for j in ref_set:
                mi = matched_by_ri.get(j)
                if mi is None:
                    causes["UNMATCHED"] += 1
                    continue
                widx, r = model_qrs[mi]
                row = lookup.get((widx, r["onset_ns"]), {}).get(t)
                if row is None:
                    raise VerificationError(
                        f"{eid} {t}: no interval row for a model QRS")
                if row["value_ns"] is not None:
                    continue  # measured, counted above
                causes[row["reason"]] += 1
        if measured + sum(causes.values()) != len(ref_set):
            raise VerificationError(
                f"{eid} {t}: causes {dict(causes)} + measured {measured} "
                f"!= reference set {len(ref_set)}")
        out[t] = {"ref_set": len(ref_set), "measured": measured,
                  "causes": dict(causes), "model_causes": dict(model_causes),
                  "wave_mismatch": wave_mismatch,
                  "errors_ms": errors_ms, "errors_by_win": errors_by_win}
    return out


def _wave_differs(t: str, v: int, mi: int, model_qrs: list,
                  model_by_win: dict, ref_span: list, ref_j: int,
                  match: dict) -> bool:
    """A measured beat with another wave: PR or QT whose model P or T
    does not overlap the P or T of the reference value; centre to centre
    whose next model QRS is not the one to one match of the next
    reference QRS. mi is the flat index of this beat's model QRS.
    model_by_win holds all regions of each window."""
    if t == "QRS":
        return False  # the QRS duration uses no other wave
    widx, m = model_qrs[mi]
    regs = model_by_win[widx]
    if t == "PR":
        ref_ps = _gap_wave(ref_span, ref_j, "P", "left")
        # the model P this value uses: v ns before this model QRS onset.
        model_ps = [r for r in regs if r["wave"] == "P"
                    and r["onset_ns"] == m["onset_ns"] - v]
        return not any(_overlaps((r["onset_ns"], r["offset_ns"]),
                                 (p["onset_ns"], p["offset_ns"]))
                       for r in model_ps for p in ref_ps)
    if t == "QT":
        ref_ts = _gap_wave(ref_span, ref_j, "T", "right")
        model_ts = [r for r in regs if r["wave"] == "T"
                    and r["offset_ns"] == m["onset_ns"] + v]
        return not any(_overlaps((r["onset_ns"], r["offset_ns"]),
                                 (r_["onset_ns"], r_["offset_ns"]))
                       for r in model_ts for r_ in ref_ts)
    # CENTRE: the next QRS the value uses must be the one to one match
    # of the next reference QRS.
    ref_qrs_list = [j for j, r in enumerate(ref_span) if r["wave"] == "QRS"]
    pos = ref_qrs_list.index(ref_j)
    if pos + 1 >= len(ref_qrs_list):
        return False  # the value would be SPAN_EDGE, so unreachable
    model_next = next((k for k, rj in match.items()
                       if rj == ref_qrs_list[pos + 1]), None)
    cands = [k for k, (w2, r2) in enumerate(model_qrs)
             if w2 == widx and r2["onset_ns"] > m["onset_ns"] and
             (r2["onset_ns"] + r2["offset_ns"]
              - m["onset_ns"] - m["offset_ns"]) // 2 == v]
    return not cands or model_next is None or model_next not in cands


# --- Commands (part 5 and 6) ----------------------------------------------------

def cmd_check(args) -> int:
    regions_rows = read_regions(Path(args.regions))
    intervals = read_intervals(Path(args.intervals))
    reference = read_reference(args.reference if args.reference else None)
    out = _out_path(args.out)
    groups = group_regions(regions_rows)
    expected = expected_rows(groups, reference)
    i1_diff, i1_delta, diffs = compare_rows(intervals, expected)
    failures = i2_failures(intervals, regions_rows)
    per_type = {t: {"values": 0, "reasons": Counter()} for t in TYPES}
    for row in intervals:
        if row["value_ns"] is not None:
            per_type[row["interval"]]["values"] += 1
        else:
            per_type[row["interval"]]["reasons"][row["reason"]] += 1
    report = {"tool": "interval_score.py", "disclaimer": od.DISCLAIMER,
              "rows": len(intervals),
              "i1": {"differing_rows": i1_diff, "row_delta": i1_delta,
                     "differences": diffs},
              "i2": {"failures": len(failures), "details": failures},
              "per_type": {t: {"values": d["values"],
                               "reasons": dict(d["reasons"])}
                           for t, d in per_type.items()},
              "sha256": {"regions": od.sha256_file(args.regions),
                         "intervals": od.sha256_file(args.intervals)}}
    if reference is not None:
        report["sha256"]["reference"] = od.sha256_file(args.reference)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for d in diffs:
        print(f"I1 row {d['row']}: {d['columns']} "
              f"expected {d['expected']} actual {d['actual']}")
    for f in failures:
        print(f"I2 row {f['row']}: {f['id']} window {f['window']} "
              f"{f['interval']} {f['value_ns']} ns: {f['why']}")
    print(f"check rows={len(intervals)} i1_differences={i1_diff} "
          f"i1_row_delta={i1_delta} i2_failures={len(failures)}")
    return 1 if (i1_diff or i1_delta or failures) else 0


def _load_windows(prepared: Path) -> dict:
    """windows.csv of the prepared folder: exactly the 41 ids as ludbN,
    one window each with index 0 and start 0."""
    by_id = {}
    for rid, idx, start, result in _read_windows_csv(prepared / "windows.csv"):
        if idx != 0:
            raise VerificationError(f"windows.csv row {rid} has index {idx} != 0")
        if start != 0:
            raise VerificationError(
                f"windows.csv row {rid} has start_ns {start} != 0")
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
    return by_id


def cmd_score(args) -> int:
    ludb, prepared = Path(args.ludb), Path(args.prepared)
    regions_rows = read_regions(Path(args.regions))
    intervals = read_intervals(Path(args.intervals))
    out = _out_path(args.out)
    by_id = _load_windows(prepared)
    expected_ids = [f"ludb{r}" for r in VAL_IDS]
    groups = group_regions(regions_rows)
    for eid in groups:
        if eid not in by_id:
            raise VerificationError(
                f"regions file has id {eid} that is not in windows.csv")
        if by_id[eid] != "ACCEPTED":
            raise VerificationError(
                f"regions file has rows for the refused record {eid}")

    # I1 and I2 first, without a reference; a difference refuses the run.
    expected = expected_rows(groups, None)
    i1_diff, i1_delta, diffs = compare_rows(intervals, expected)
    failures = i2_failures(intervals, regions_rows)
    if i1_diff or i1_delta or failures:
        raise VerificationError(
            f"I1 differs in {i1_diff} rows (row delta {i1_delta}) and "
            f"I2 has {len(failures)} failures; no scores are written")

    # Reference waves of lead ii for ALL 41 records, from the marks.
    ref_spans, one_missing, both_missing = {}, {}, {}
    for eid in expected_ids:
        rid = eid[len("ludb"):]
        verify(ludb, [f"data/{rid}.ii"])
        marks = read_marks((ludb / "data" / f"{rid}.ii").read_bytes())
        waves, n1, n2 = reference_waves_from_marks(marks)
        one_missing[eid] = n1
        both_missing[eid] = n2
        ref_spans[eid] = waves

    # QRS-only lists for the matching; all regions for the wave check.
    model_qrs_by_win = {eid: {w: [r for r in regs if r["wave"] == "QRS"]
                              for w, regs in wins.items()}
                        for eid, wins in groups.items()}
    records = {}
    for eid in expected_ids:
        rows = [r for r in intervals if r["id"] == eid]
        records[eid] = _score_record(
            eid, by_id[eid] != "ACCEPTED",
            model_qrs_by_win.get(eid, {}), groups.get(eid, {}),
            rows, ref_spans[eid])

    accepted_ids = [eid for eid in expected_ids if by_id[eid] == "ACCEPTED"]
    refused = {eid: by_id[eid] for eid in expected_ids
               if by_id[eid] != "ACCEPTED"}
    boot = _bootstrap([records[e] for e in accepted_ids]) if accepted_ids else None
    per_type = {}
    for t in TYPES:
        def _pool(eids):
            ref_set = sum(records[e][t]["ref_set"] for e in eids)
            measured = sum(records[e][t]["measured"] for e in eids)
            causes, model_causes = Counter(), Counter()
            mismatch, errors = 0, []
            by_rec = OrderedDict()
            for e in eids:
                d = records[e][t]
                causes.update(d["causes"])
                model_causes.update(d["model_causes"])
                mismatch += d["wave_mismatch"]
                errors.extend(d["errors_ms"])
                if d["errors_ms"]:
                    by_rec[e] = d["errors_ms"]
            return {"reference_set": ref_set, "measured": measured,
                    "yield": _ratio(measured, ref_set),
                    "unmeasured_causes": dict(causes),
                    "model_value_causes": dict(model_causes),
                    "wave_mismatch": mismatch,
                    "error_ms": _error_stats(errors),
                    "errors_by_record": by_rec}
        row = {"accepted": _pool(accepted_ids)}
        if boot is not None:
            row["accepted"]["bootstrap"] = boot[t]
        all_set = sum(records[e][t]["ref_set"] for e in expected_ids)
        all_meas = sum(records[e][t]["measured"] for e in expected_ids)
        causes_all = Counter()
        for e in expected_ids:
            causes_all.update(records[e][t]["causes"])
        row["all41"] = {"reference_set": all_set, "measured": all_meas,
                        "yield": _ratio(all_meas, all_set),
                        "unmeasured_causes": dict(causes_all)}
        per_type[t] = row
    # the section "Scoring on LUDB", with the model values from the
    # given intervals file.
    report = {"tool": "interval_score.py", "disclaimer": od.DISCLAIMER,
              "i1": {"differing_rows": i1_diff, "row_delta": i1_delta},
              "i2": {"failures": len(failures)},
              "scoring_on_ludb": {"accepted": accepted_ids,
                                  "rejected": refused,
                                  "peaks_with_one_mark_missing": one_missing,
                                  "peaks_with_both_marks_missing": both_missing,
                                  "per_type": per_type},
              "sha256": {"regions": od.sha256_file(args.regions),
                         "intervals": od.sha256_file(args.intervals),
                         "windows_csv": od.sha256_file(
                             prepared / "windows.csv")}}
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    print(f"scored accepted={len(accepted_ids)} refused={len(refused)} "
          f"peaks_one_mark_missing={sum(one_missing.values())} "
          f"peaks_both_marks_missing={sum(both_missing.values())}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="ECG interval scorer (docs/ecg-interval-demo.md)")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("check")
    for o in ("--regions", "--intervals", "--out"):
        p.add_argument(o, required=True)
    p.add_argument("--reference", required=False)
    p = sub.add_parser("score")
    for o in ("--ludb", "--prepared", "--regions", "--intervals", "--out"):
        p.add_argument(o, required=True)
    args = parser.parse_args(argv)
    handlers = {"check": cmd_check, "score": cmd_score}
    try:
        return handlers[args.cmd](args)
    except (od.VerificationError, OSError, UnicodeDecodeError, ValueError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())