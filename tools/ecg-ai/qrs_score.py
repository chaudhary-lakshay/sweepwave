#!/usr/bin/env python3
"""Scorer for the independent QRS detector comparator, per
docs/ecg-qrs-comparator.md ("Data", "Baseline", "Scoring", "Limits").

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: score, limits, choose (see main). Every refusal: reason on
stderr, exit 2, no output file. Only numpy and the standard library.

Units: integer ns on the record timeline of windows.csv. Detector sample
i = window start + i * 2,000,000. Model event = window start +
(first + last) * 1,000,000 for a QRS run first..last (inclusive), so
half samples stay exact.

Methods, each a list of event times per accepted window: "detector"
(events.csv), "raw" (all QRS runs of the .cls row), "merged" (raw events
kept apart by 200 ms with qrs_detect.keep_apart, doubled samples
first + last, strength = run length, gap 200). ID.cls holds 5000 bytes
per ACCEPTED window in index order: position among the accepted windows,
not the window index.
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import openecg_desktop as od
import vpc_score as vs
from qrs_detect import keep_apart
from ludb_score import (VerificationError, _out_path, _atomic_write,
                        _read_windows_csv, verify, read_marks, edges,
                        annotated_range_ms, VAL_IDS,
                        _MARK_N, _MARK_OPEN, _MARK_CLOSE)

WINDOW = 5000                    # samples per prepared window
SAMPLE_NS = 2_000_000            # detector sample = 2 ms on the grid
SPAN_LO_NS = 2_000_000_000       # owned span [start + 2 s, start + 8 s)
SPAN_HI_NS = 8_000_000_000
WINDOW_NS = 10_000_000_000
TOL_NS = 150_000_000             # the fixed matching limit
TOL50_NS = 50_000_000            # reported-only matching limit
MERGED_GAP = 200                 # keep_apart gap in doubled samples = 200 ms

METHODS = ("detector", "raw", "merged")
GROUPS = ("V", "N", "fusion", "paced", "unknown")

# Held-out record numbers (document, Data).
HELDOUT_PRIMARY = (106, 109, 114, 119, 203, 205, 209, 215, 220, 223)
HELDOUT_SECONDARY = (101, 116, 118, 208)
HELDOUT_ALL = HELDOUT_PRIMARY + HELDOUT_SECONDARY

BOOT_N = 1000
BOOT_SEED = 17

# Limits (document, Limits); inclusive.
Q1_LEVEL = 0.990
Q2_POOLED = 0.950
Q2_PER_RECORD = 0.80
Q2_MIN_V = 20
Q3_LEVEL = 0.95
Q4_BOOT_LOW = 0.975
Q5_PPV_GAP = 0.005
Q6_P95_MS = 50.0
Q7_LEVEL = 0.980
Q7_P95_MS = 40.0
Q8_LEVEL = 0.950
Q9_P95_MS = 20.0


# --- The rules ------------------------------------------------------------------

def match(events, beats, tol_ns):
    """One-to-one matching of event times to beat times, both integer ns;
    beats must be in ascending order. The same rule as beat_score.match_ns
    with the limit as a parameter: all pairs within tol_ns (inclusive) in
    the order distance, event time, beat time; a pair is taken when both
    are free. Returns {event index: beat index}."""
    events = [int(e) for e in events]
    beats = sorted(int(b) for b in beats)
    pairs = []
    for i, e in enumerate(events):
        for j, b in enumerate(beats):
            if abs(e - b) <= tol_ns:
                pairs.append((abs(e - b), e, b, i, j))
    pairs.sort()
    used_e, used_b, out = set(), set(), {}
    for _d, _e, _b, i, j in pairs:
        if i in used_e or j in used_b:
            continue
        used_e.add(i)
        used_b.add(j)
        out[i] = j
    return out


def read_cls(classes_dir, rid, n_accepted):
    """ID.cls in the classes directory: 5000 bytes per ACCEPTED window,
    in index order (position among the accepted windows). A missing file
    or a wrong size is a refusal."""
    p = Path(classes_dir) / f"{rid}.cls"
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    raw = p.read_bytes()
    want = n_accepted * WINDOW
    if len(raw) != want:
        raise VerificationError(
            f"{p.name} size {len(raw)} != {n_accepted} accepted windows "
            f"x {WINDOW} bytes")
    if raw and max(raw) > len(od.FRAME_CLASSES) - 1:
        raise VerificationError(f"{p.name} has a class byte above 3")
    return raw


def qrs_runs(cls_row):
    """[(first, last)] inclusive of every run of the QRS class byte,
    ascending."""
    qi = od.QRS_CLASS_INDEX
    row = bytes(cls_row)
    out, i, n = [], 0, len(row)
    while i < n:
        if row[i] == qi:
            j = i
            while j < n and row[j] == qi:
                j += 1
            out.append((i, j - 1))
            i = j
        else:
            i += 1
    return out


def method_events(method, det_samples, cls_row, start_ns):
    """The event times (integer ns) of one accepted window for one
    method."""
    if method == "detector":
        return [start_ns + int(s) * SAMPLE_NS for s in det_samples]
    # Both model methods go over qrs_runs: time = start +
    # (first + last) * 1,000,000 (od.qrs_event_times needs an array, not
    # bytes).
    runs = qrs_runs(cls_row)
    if method == "raw":
        return [start_ns + (f + l) * 1_000_000 for f, l in runs]
    # merged: keep_apart on the doubled samples first + last, strength =
    # run length (first on a tie), gap 200 doubled samples = 200 ms.
    kept = keep_apart([f + l for f, l in runs],
                      [l - f + 1 for f, l in runs], gap=MERGED_GAP)
    return [start_ns + int(d) * 1_000_000 for d in kept]


def _ratio(a, b):
    return a / b if b else None


def choose_index(values):
    """The first index whose value is at least the largest value minus
    0.0005; None when every value is null."""
    known = [v for v in values if v is not None
             and not (isinstance(v, float) and math.isnan(v))]
    if not known:
        return None
    best = max(known)
    return next((i for i, v in enumerate(values)
                 if v is not None and not (isinstance(v, float)
                                           and math.isnan(v))
                 and v >= best - 0.0005), None)


def _p95_nearest_rank(values):
    """Nearest-rank 95th percentile: sorted, index ceil(0.95 n) - 1."""
    v = sorted(values)
    return v[max(0, math.ceil(0.95 * len(v)) - 1)]


def _loc(errors):
    """{"n", "median_signed_ns", "p95_abs_ns", "max_abs_ns"} of a list
    of signed errors in ns; nulls when empty."""
    if not errors:
        return {"n": 0, "median_signed_ns": None,
                "p95_abs_ns": None, "max_abs_ns": None}
    return {"n": len(errors),
            "median_signed_ns": float(np.median(np.asarray(errors))),
            "p95_abs_ns": float(_p95_nearest_rank([abs(e) for e in errors])),
            "max_abs_ns": float(max(abs(e) for e in errors))}


# --- One record -------------------------------------------------------------------

def score_record(rid, rows, det_by_idx, cls_bytes, beats, rng_ns=None):
    """One record. rows: [(idx, start_ns, result)] in windows.csv order;
    det_by_idx: {idx: samples} of the accepted windows; cls_bytes: the
    ID.cls bytes; beats: [(ns, group)] ascending; rng_ns: LUDB annotated
    range in ns (None on MIT-BIH), both ends inclusive. Returns the
    per-record dict; "_errors" is stripped before writing."""
    accepted = [(idx, start) for idx, start, res in rows
                if res == "ACCEPTED"]
    hours = 6.0 * len(accepted) / 3600.0

    def scored(t):
        return rng_ns is None or (rng_ns[0] <= t <= rng_ns[1])

    # beats: [(ns, group)] or, for LUDB, [(ns, group, on, off)].
    # Owned beats over ALL windows, refused ones too (coverage).
    owned_all = [(s + SPAN_LO_NS, s + SPAN_HI_NS) for _i, s, _r in rows]
    owned_all_counts = Counter()
    for b in beats:
        if any(lo <= b[0] < hi for lo, hi in owned_all):
            owned_all_counts[b[1]] += 1

    ev_by_method = {
        m: {idx: method_events(m, det_by_idx.get(idx, []),
                               cls_bytes[pos * WINDOW:(pos + 1) * WINDOW],
                               start)
            for pos, (idx, start) in enumerate(accepted)}
        for m in METHODS}

    def comparison():
        """Detector against merged for owned beats: both, detector only,
        model only, none, for all and V; false owned detector events more
        than 150 ms from every merged event of that window."""
        def cats():
            return {"both": 0, "detector_only": 0,
                    "model_only": 0, "none": 0}
        out = {"all": cats(), "V": cats(), "false_far": 0}
        for idx, start in accepted:
            win_beats = [b for b in beats if start <= b[0] < start + WINDOW_NS]
            bts = [b[0] for b in win_beats]
            det_m = match(ev_by_method["detector"][idx], bts, TOL_NS)
            mer_m = match(ev_by_method["merged"][idx], bts, TOL_NS)
            det_found, mer_found = set(det_m.values()), set(mer_m.values())
            for j, b in enumerate(win_beats):
                bt, grp = b[0], b[1]
                if not (start + SPAN_LO_NS <= bt < start + SPAN_HI_NS):
                    continue
                if not scored(bt):
                    continue
                d, m_ = j in det_found, j in mer_found
                key = ("both" if d and m_ else "detector_only" if d
                       else "model_only" if m_ else "none")
                out["all"][key] += 1
                if grp == "V":
                    out["V"][key] += 1
            mer_evs = ev_by_method["merged"][idx]
            for i, et in enumerate(ev_by_method["detector"][idx]):
                if not (start + SPAN_LO_NS <= et < start + SPAN_HI_NS):
                    continue
                if not scored(et) or i in det_m:
                    continue
                if not any(abs(et - me) <= TOL_NS for me in mer_evs):
                    out["false_far"] += 1
        return out

    def count_method(m, tol):
        found = Counter()
        beats_c = Counter()
        n_events = n_right = n_false = 0
        errors = {"all": [], "V": [], "N": []}
        bracket_in = bracket_total = bracket_none = 0
        for idx, start in accepted:
            evs = ev_by_method[m][idx]
            win_beats = [b for b in beats if start <= b[0] < start + WINDOW_NS]
            mpair = match(evs, [b[0] for b in win_beats], tol)
            matched_beats = set(mpair.values())
            beat_of_event = {i: j for i, j in mpair.items()}
            # Beats: owned [start + 2 s, start + 8 s) and scored.
            for j, b in enumerate(win_beats):
                bt, grp = b[0], b[1]
                if not (start + SPAN_LO_NS <= bt < start + SPAN_HI_NS):
                    continue
                if not scored(bt):
                    continue
                beats_c[grp] += 1
                if j in matched_beats:
                    found[grp] += 1
            # Events: owned and scored.
            for i, et in enumerate(evs):
                if not (start + SPAN_LO_NS <= et < start + SPAN_HI_NS):
                    continue
                if not scored(et):
                    continue
                n_events += 1
                if i in beat_of_event:
                    n_right += 1
                else:
                    n_false += 1
            # Localization: matched owned beats, event minus annotation.
            if tol == TOL_NS:
                for i, j in mpair.items():
                    b = win_beats[j]
                    bt, grp = b[0], b[1]
                    if not (start + SPAN_LO_NS <= bt < start + SPAN_HI_NS):
                        continue
                    if not scored(bt):
                        continue
                    err = evs[i] - bt
                    errors["all"].append(err)
                    if grp in ("V", "N"):
                        errors[grp].append(err)
                    # LUDB bracket share of matched owned detector events.
                    if rng_ns is not None and m == "detector":
                        on = b[2] if len(b) > 2 else None
                        off = b[3] if len(b) > 3 else None
                        if on is None or off is None:
                            bracket_none += 1
                        elif on <= evs[i] <= off:
                            bracket_in += 1
                            bracket_total += 1
                        else:
                            bracket_total += 1
        return {"beats": dict(beats_c), "found": dict(found),
                "events": n_events, "right": n_right, "false": n_false,
                "_errors": errors,
                "bracket": {"in": bracket_in, "total": bracket_total,
                            "no_brackets": bracket_none}}

    per_method = {}
    for m in METHODS:
        # match() depends on the tolerance, so the pass runs once per
        # limit; the 50 ms pass is reported only.
        stats = {}
        for tol, key in ((TOL_NS, "tol150"), (TOL50_NS, "tol50")):
            c = count_method(m, tol)
            errors = c.pop("_errors")
            bracket = c.pop("bracket")
            stats[key] = c
            if key == "tol150":
                stats["_errors"] = errors
                stats["_bracket"] = bracket
        stats["localization"] = {
            g: _loc(stats["_errors"][g]) for g in ("all", "V", "N")}
        b150 = stats["tol150"]
        total_b = sum(b150["beats"].values())
        found_all = sum(b150["found"].values())
        stats["metrics"] = {
            "sensitivity": {"all": _ratio(found_all, total_b),
                            **{g: _ratio(b150["found"].get(g, 0),
                                         b150["beats"].get(g, 0))
                               for g in GROUPS}},
            "ppv": _ratio(b150["right"], b150["events"]),
            "false_per_hour": _ratio(b150["false"], hours),
            "coverage": {"all": _ratio(found_all, sum(
                              owned_all_counts.values())),
                         "V": _ratio(b150["found"].get("V", 0),
                                     owned_all_counts["V"])}}
        per_method[m] = stats

    out = {"id": rid,
           "windows": {"accepted": len(accepted),
                       "refused": len(rows) - len(accepted)},
           "hours": hours,
           "owned_beats_all_windows": {"all": sum(owned_all_counts.values()),
                                       "V": owned_all_counts["V"]},
           "methods": per_method}
    out["comparison"] = comparison()
    return out


# --- Pools and bootstrap -------------------------------------------------------------

def _pool_counts(recs, m, key):
    beats, found = Counter(), Counter()
    n_events = n_right = n_false = 0
    hours = 0.0
    owned_all = owned_all_v = 0
    for r in recs:
        c = r["methods"][m][key]
        beats.update(c["beats"])
        found.update(c["found"])
        n_events += c["events"]
        n_right += c["right"]
        n_false += c["false"]
        hours += r["hours"]
        owned_all += r["owned_beats_all_windows"]["all"]
        owned_all_v += r["owned_beats_all_windows"]["V"]
    return beats, found, n_events, n_right, n_false, hours, owned_all, owned_all_v


def _pool_localization(recs, m):
    errs = {"all": [], "V": [], "N": []}
    for r in recs:
        for g in errs:
            errs[g].extend(r["methods"][m]["_errors"][g])
    out = {}
    for g in ("all", "V", "N"):
        loc = _loc(errs[g])
        out[g] = {"median_signed_ms": None if loc["median_signed_ns"] is None
                  else loc["median_signed_ns"] / 1e6,
                  "p95_abs_ms": None if loc["p95_abs_ns"] is None
                  else loc["p95_abs_ns"] / 1e6,
                  "max_abs_ms": None if loc["max_abs_ns"] is None
                  else loc["max_abs_ns"] / 1e6,
                  "n": loc["n"]}
    return out


def bootstrap(recs, m, kind):
    """95% interval of sensitivity or ppv over the records: resampled,
    numpy default_rng(17), 1000 draws, percentiles 2.5 and 97.5. A
    resample with denominator 0 is skipped and counted."""
    n = len(recs)
    if n == 0:
        return {"n": 0, "skipped": 0, "low": None, "high": None}
    rng = np.random.default_rng(BOOT_SEED)
    vals, skipped = [], 0
    for _ in range(BOOT_N):
        pick = rng.integers(0, n, n)
        beats, found, n_events, n_right = 0, 0, 0, 0
        for i in pick:
            c = recs[i]["methods"][m]["tol150"]
            beats += sum(c["beats"].values())
            found += sum(c["found"].values())
            n_events += c["events"]
            n_right += c["right"]
        den, num = (beats, found) if kind == "sensitivity" \
            else (n_events, n_right)
        if den == 0:
            skipped += 1
            continue
        vals.append(num / den)
    if not vals:
        return {"n": n, "skipped": skipped, "low": None, "high": None}
    lo, hi = np.percentile(vals, [2.5, 97.5])
    return {"n": n, "skipped": skipped, "low": float(lo), "high": float(hi)}


def _pool_comparison(recs):
    """Sum of the per-record comparison over the pool."""
    out = {"false_far": 0}
    for scope in ("all", "V"):
        out[scope] = {k: 0 for k in ("both", "detector_only",
                                     "model_only", "none")}
    for r in recs:
        c = r["comparison"]
        out["false_far"] += c["false_far"]
        for scope in ("all", "V"):
            for k, v in c[scope].items():
                out[scope][k] += v
    return out


def pool_stats(recs, m):
    beats, found, n_events, n_right, n_false, hours, \
        owned_all, owned_all_v = _pool_counts(recs, m, "tol150")
    b50, f50, e50, r50 = _pool_counts(recs, m, "tol50")[:4]
    total = sum(beats.values())
    return {
        "beats": dict(beats), "found": dict(found),
        "events": n_events, "right": n_right, "false": n_false,
        "hours": hours,
        "sensitivity": {"all": _ratio(sum(found.values()), total),
                        **{g: _ratio(found[g], beats[g]) for g in GROUPS}},
        "ppv": _ratio(n_right, n_events),
        "false_per_hour": _ratio(n_false, hours),
        "coverage": {"all": _ratio(sum(found.values()), owned_all),
                     "V": _ratio(found["V"], owned_all_v)},
        "sensitivity_50ms": {"all": _ratio(sum(f50.values()),
                                           sum(b50.values()))},
        "ppv_50ms": _ratio(r50, e50),
        "comparison": _pool_comparison(recs),
        "localization": _pool_localization(recs, m),
        "bootstrap": {"sensitivity": bootstrap(recs, m, "sensitivity"),
                      "ppv": bootstrap(recs, m, "ppv")},
    }


# --- Inputs ----------------------------------------------------------------------------

def validate_event_rows(win_rows, events_by):
    """An event row of an unknown id, unknown window, window that is not
    ACCEPTED is a refusal."""
    ids = {r for r, _w, _s, _res in win_rows}
    win_result = {(r, w): res for r, w, _s, res in win_rows}
    for (rid, w) in sorted(events_by):
        if rid not in ids:
            raise VerificationError(f"events.csv has unknown id {rid}")
        res = win_result.get((rid, int(w)))
        if res is None:
            raise VerificationError(
                f"events.csv has unknown window {w} of {rid}")
        if res != "ACCEPTED":
            raise VerificationError(
                f"events.csv has an event of the refused window "
                f"{rid} {w}")


def check_ids(ids_in, expected):
    """windows.csv must have exactly the ids of the set."""
    if set(ids_in) != set(expected):
        raise VerificationError(
            f"windows.csv ids {sorted(ids_in)} are not exactly the ids "
            f"of the set {sorted(expected)}")


def read_events_csv(path):
    """{(id, window): [samples]} ascending, 0..4999; anything else is a
    refusal."""
    p = Path(path)
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    out = {}
    with open(p, newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration as exc:
            raise VerificationError(f"{p} is empty") from exc
        if header != ["id", "window", "sample"]:
            raise VerificationError(f"{p} has the wrong header {header}")
        for row in reader:
            if not row:
                continue
            if len(row) != 3:
                raise VerificationError(f"bad events.csv row {row}")
            try:
                rid, w, s = row[0], int(row[1]), int(row[2])
            except ValueError as exc:
                raise VerificationError(f"bad events.csv row {row}") from exc
            if not 0 <= s <= WINDOW - 1:
                raise VerificationError(
                    f"event sample {s} outside 0..{WINDOW - 1}")
            prev = out.setdefault((rid, w), [])
            if prev and s <= prev[-1]:
                raise VerificationError(
                    f"event samples of {rid} window {w} not ascending")
            prev.append(s)
    return out


def _rec_num(rec):
    """The record number of an id: mitbih105 or "105" -> 105."""
    return int(rec[6:] if rec.startswith("mitbih") else rec)


def mitbih_beats(ecg_dir, rec_num):
    """[(sample, group)] of one MIT-BIH record, verified against
    SHA256SUMS.txt first. Samples are converted to ns once, by the
    caller (vs.label_ns)."""
    od.verify_record_hashes(ecg_dir, str(rec_num))
    atr = Path(ecg_dir) / f"{rec_num}.atr"
    labels = vs.read_labels(atr.read_bytes())
    return [(s, vs.SYMBOL_GROUP[vs.CODE_SYMBOL[c]]) for s, c in labels]


def heldout_beats(beats, shift, end_ns):
    """beats: [(sample, group)] on the original record timeline. New
    sample = sample - shift; drop those below 0; convert to ns once;
    drop those at or after the end of the last window."""
    out = []
    for b in beats:
        s = b[0] - shift
        if s < 0:
            continue
        ns = vs.label_ns(s)
        if ns < end_ns:
            out.append((ns,) + tuple(b[1:]))
    return sorted(out, key=lambda b: b[0])


def heldout_inputs(ecg_dir, mix_dir, suffix):
    """({id: beats samples}, {id: shift}, {id: record number}): the
    manifest entries ending "_" + suffix. Two entries of the same
    record with the same suffix, or anything but exactly the 14 held-out
    records, is a refusal. The beats are on the original record
    timeline; the shift is offset_s * 360 (see heldout_beats for the
    drop rule)."""
    mix_dir = Path(mix_dir)
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise VerificationError(f"missing {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = [e for e in manifest["entries"]
               if e["id"].endswith("_" + suffix)]
    rec_nums = [_rec_num(e["record"]) for e in entries]
    if (len(set(rec_nums)) != len(rec_nums)
            or set(rec_nums) != set(HELDOUT_ALL)):
        raise VerificationError(
            f"manifest suffix {suffix} has records {sorted(rec_nums)}, "
            f"expected the 14 held-out records once each")
    beats_by_id, offsets, rec_by_id = {}, {}, {}
    for e in entries:
        n = _rec_num(e["record"])
        beats_by_id[e["id"]] = mitbih_beats(ecg_dir, n)
        offsets[e["id"]] = int(round(e["offset_s"] * 360))
        rec_by_id[e["id"]] = n
    return beats_by_id, offsets, rec_by_id


def ludb_inputs(ludb_dir):
    """({ludbN: beats}, {ludbN: rng_ns}): beats are [(ns, "N", on, off)]
    of the marks of code 1, time sample x 2 ms; rng_ns is
    annotated_range_ms of edges(marks) in ns."""
    ludb_dir = Path(ludb_dir)
    names = [f"data/{n}.ii" for n in VAL_IDS]
    verify(ludb_dir, names)
    out = {}
    for n in VAL_IDS:
        marks = read_marks((ludb_dir / "data" / f"{n}.ii").read_bytes())
        rng_ms = annotated_range_ms(edges(marks))
        if rng_ms is None:
            raise VerificationError(f"LUDB record {n} has no annotated range")
        beats = []
        for i, (s, code) in enumerate(marks):
            if code != _MARK_N:
                continue
            on = off = None
            if i > 0 and marks[i - 1][1] == _MARK_OPEN:
                on = marks[i - 1][0] * 2_000_000
            if i + 1 < len(marks) and marks[i + 1][1] == _MARK_CLOSE:
                off = marks[i + 1][0] * 2_000_000
            beats.append((s * 2_000_000, "N", on, off))
        out[f"ludb{n}"] = (
            beats, (int(rng_ms[0]) * 1_000_000, int(rng_ms[1]) * 1_000_000))
    beats_by_id = {rid: beats for rid, (beats, _rng) in out.items()}
    ranges = {rid: rng for rid, (_b, rng) in out.items()}
    return beats_by_id, ranges


def _strip(rec):
    r = json.loads(json.dumps(rec))
    for m in METHODS:
        r["methods"][m].pop("_errors", None)
        r["methods"][m].pop("_bracket", None)
    return r


# --- score ------------------------------------------------------------------------------

def cmd_score(args):
    prepared = Path(args.prepared)
    events_path = Path(args.events)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    events_by = read_events_csv(events_path)

    if args.set == "dev":
        if not args.ecg_dir:
            raise VerificationError("dev needs --ecg-dir")
        beats_by_id = {}
        for n in vs.ALL_NUMS:
            beats_by_id[f"mitbih{n}"] = \
                [(vs.label_ns(s), g) for s, g in
                 mitbih_beats(Path(args.ecg_dir), n)]
        record_of = {f"mitbih{n}": n for n in vs.ALL_NUMS}
        expected = tuple(record_of)
    elif args.set == "heldout":
        if not args.ecg_dir or not args.mix or not args.suffix:
            raise VerificationError("heldout needs --ecg-dir, --mix, --suffix")
        beats_by_id, offsets, record_of = heldout_inputs(
            Path(args.ecg_dir), Path(args.mix), args.suffix)
        expected = tuple(beats_by_id)
    elif args.set == "ludb":
        if not args.ludb:
            raise VerificationError("ludb needs --ludb")
        beats_by_id, ranges = ludb_inputs(Path(args.ludb))
        record_of = {f"ludb{n}": n for n in VAL_IDS}
        expected = tuple(record_of)
    else:
        raise VerificationError(f"unknown set {args.set!r}")

    ids_in = list(dict.fromkeys(r for r, _w, _s, _res in win_rows))
    check_ids(ids_in, expected)
    if set(ids_in) != set(beats_by_id):
        raise VerificationError("beats and windows.csv ids differ")

    # Event rows: unknown id, unknown window, window not ACCEPTED are
    # refusals (sample range and ascending order were refused on read).
    validate_event_rows(win_rows, events_by)

    ranges = {} if args.set != "ludb" else ranges
    stats_by_id = {}
    for rid in ids_in:
        rows = [(w, s, res) for r, w, s, res in win_rows if r == rid]
        rows.sort(key=lambda t: t[0])
        n_acc = sum(1 for _w, _s, res in rows if res == "ACCEPTED")
        cls_bytes = read_cls(Path(args.classes), rid, n_acc)
        beats = sorted(beats_by_id[rid], key=lambda b: b[0])
        if args.set == "heldout":
            end_ns = max(s for _w, s, _r in rows) + WINDOW_NS
            beats = heldout_beats(beats, offsets[rid], end_ns)
        det_by_idx = {w: events_by.get((rid, w), [])
                      for w, _s, res in rows if res == "ACCEPTED"}
        stats = score_record(
            rid, rows, det_by_idx, cls_bytes, beats,
            rng_ns=ranges.get(rid))
        stats["record"] = record_of[rid]
        stats_by_id[rid] = stats

    if args.set == "heldout":
        # Pools go by the record number of the manifest, not the id.
        by_rec = {record_of[rid]: rid for rid in ids_in}
        pool_ids = {}
        for name, nums in (("primary", HELDOUT_PRIMARY),
                           ("secondary", HELDOUT_SECONDARY)):
            missing = [n for n in nums if n not in by_rec]
            if missing:
                raise VerificationError(
                    f"{name} pool lacks record(s) {missing}")
            pool_ids[name] = [by_rec[n] for n in nums]
    elif args.set == "dev":
        pool_ids = {"dev": ids_in}
    else:
        pool_ids = {"ludb": ids_in}
    pools = {}
    for name, rids in pool_ids.items():
        recs = [stats_by_id[rid] for rid in rids]
        pools[name] = {m: pool_stats(recs, m) for m in METHODS}
        if args.set == "ludb":
            for m in METHODS:
                b_in = b_tot = b_none = 0
                for r in recs:
                    br = r["methods"][m]["_bracket"]
                    b_in += br["in"]
                    b_tot += br["total"]
                    b_none += br["no_brackets"]
                pools[name][m]["bracket_share"] = {
                    "in": b_in, "total": b_tot, "no_brackets": b_none,
                    "share": _ratio(b_in, b_tot)}

    report = {"tool": "qrs_score.py", "set": args.set,
              "suffix": args.suffix if args.set == "heldout" else None,
              "sha256": {"events": od.sha256_file(events_path),
                         "windows_csv": od.sha256_file(prepared / "windows.csv")},
              "per_record": {rid: _strip(r)
                             for rid, r in stats_by_id.items()},
              "pools": pools}
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for name in pool_ids:
        for m in METHODS:
            q = pools[name][m]
            print(f"{name} {m}: sens={q['sensitivity']['all']} "
                  f"ppv={q['ppv']} false_per_hour={q['false_per_hour']} "
                  f"beats={sum(q['beats'].values())} "
                  f"found={sum(q['found'].values())} "
                  f"events={q['events']} right={q['right']}")
    return 0


# --- limits --------------------------------------------------------------------------------

def _ok_at_least(value, limit):
    return (value is not None and not (isinstance(value, float)
                                       and math.isnan(value))
            and value >= limit)


def _ok_at_most(value, limit):
    return (value is not None and not (isinstance(value, float)
                                       and math.isnan(value))
            and value <= limit)


def limits_report(held, noise, ludb, time_p95):
    """Q1 to Q9 of the document on the detector and the pool
    "primary" (Q5 against merged of the same file, Q7 on ludb, Q8 on
    the primary pool of noise, 12 dB). A value that is null, NaN or
    missing fails. Limits are inclusive."""
    det = held["pools"]["primary"]["detector"]
    merged = held["pools"]["primary"]["merged"]
    prim_recs = [r for r in held["per_record"].values()
                 if r.get("record") in set(HELDOUT_PRIMARY)]
    L = {}

    sens, ppv = det["sensitivity"]["all"], det["ppv"]
    p = _ok_at_least(sens, Q1_LEVEL) and _ok_at_least(ppv, Q1_LEVEL)
    L["Q1"] = {"name": "sensitivity and PPV at least 0.990, pooled",
               "limit": [Q1_LEVEL, Q1_LEVEL],
               "value": {"sensitivity": sens, "ppv": ppv}, "pass": p}

    vsens = det["sensitivity"]["V"]
    failing_v = []
    has = False
    for r in prim_recs:
        c = r["methods"]["detector"]["tol150"]
        n_v = c["beats"].get("V", 0)
        if n_v < Q2_MIN_V:
            continue
        has = True
        s = _ratio(c["found"].get("V", 0), n_v)
        if not _ok_at_least(s, Q2_PER_RECORD):
            failing_v.append(r["id"])
    p2 = _ok_at_least(vsens, Q2_POOLED) and has and not failing_v
    L["Q2"] = {"name": "V sensitivity at least 0.950 pooled and at least "
                       "0.80 in every record with 20+ counted V beats",
               "limit": {"pooled": Q2_POOLED, "per_record": Q2_PER_RECORD,
                         "min_counted_v": Q2_MIN_V},
               "value": {"pooled_v_sensitivity": vsens},
               "failing_records": failing_v,
               "records_without_20_v": not has, "pass": p2}

    failing_q3 = []
    for r in prim_recs:
        c = r["methods"]["detector"]["tol150"]
        b = sum(c["beats"].values())
        f = sum(c["found"].values())
        s = _ok_at_least(_ratio(f, b), Q3_LEVEL)
        v = _ok_at_least(_ratio(c["right"], c["events"]), Q3_LEVEL)
        if not (s and v):
            failing_q3.append(r["id"])
    L["Q3"] = {"name": "in every record sensitivity and PPV at least 0.95",
               "limit": Q3_LEVEL, "value": None,
               "failing_records": failing_q3, "pass": not failing_q3}

    boot_s = det["bootstrap"]["sensitivity"]
    boot_p = det["bootstrap"]["ppv"]
    p4 = (_ok_at_least(boot_s["low"], Q4_BOOT_LOW)
          and _ok_at_least(boot_p["low"], Q4_BOOT_LOW))
    L["Q4"] = {"name": "lower ends of both bootstrap intervals at least "
                       "0.975",
               "limit": Q4_BOOT_LOW,
               "value": {"sensitivity_low": boot_s["low"],
                         "ppv_low": boot_p["low"]}, "pass": p4}

    msens, mppv = merged["sensitivity"]["all"], merged["ppv"]
    ok_s = (sens is not None and msens is not None
            and not math.isnan(sens) and not math.isnan(msens)
            and sens >= msens)
    ok_p = (ppv is not None and mppv is not None
            and not math.isnan(ppv) and not math.isnan(mppv)
            and ppv >= mppv - Q5_PPV_GAP)
    L["Q5"] = {"name": "against merged: sensitivity not lower, PPV at most "
                       "0.005 lower",
               "limit": {"sensitivity_gap": 0.0, "ppv_gap": Q5_PPV_GAP},
               "value": {"detector_sensitivity": sens,
                         "merged_sensitivity": msens,
                         "detector_ppv": ppv, "merged_ppv": mppv},
               "pass": bool(ok_s and ok_p)}

    q6v = det["localization"]["all"]["p95_abs_ms"]
    L["Q6"] = {"name": "95th percentile of the absolute time error at most "
                       "50 ms",
               "limit": Q6_P95_MS, "value": {"p95_abs_ms": q6v},
               "pass": _ok_at_most(q6v, Q6_P95_MS)}

    ldet = ludb["pools"]["ludb"]["detector"]
    q7s, q7p = ldet["sensitivity"]["all"], ldet["ppv"]
    q7t = ldet["localization"]["all"]["p95_abs_ms"]
    p7 = (_ok_at_least(q7s, Q7_LEVEL) and _ok_at_least(q7p, Q7_LEVEL)
          and _ok_at_most(q7t, Q7_P95_MS))
    L["Q7"] = {"name": "LUDB sensitivity and PPV at least 0.980, p95 time "
                       "error at most 40 ms",
               "limit": {"levels": Q7_LEVEL, "p95_ms": Q7_P95_MS},
               "value": {"sensitivity": q7s, "ppv": q7p,
                         "p95_abs_ms": q7t}, "pass": p7}

    ndet = noise["pools"]["primary"]["detector"]
    q8s, q8p = ndet["sensitivity"]["all"], ndet["ppv"]
    p8 = (_ok_at_least(q8s, Q8_LEVEL) and _ok_at_least(q8p, Q8_LEVEL))
    L["Q8"] = {"name": "em 12 dB, accepted windows: sensitivity and PPV at "
                       "least 0.950",
               "limit": Q8_LEVEL,
               "value": {"sensitivity": q8s, "ppv": q8p}, "pass": p8}

    L["Q9"] = {"name": "95th percentile of the time per window at most "
                       "20 ms",
               "limit": Q9_P95_MS, "value": {"p95_ms": time_p95},
               "pass": _ok_at_most(time_p95, Q9_P95_MS)}
    L["Q10"] = "see reviewer check"
    approved = all(L[f"Q{i}"]["pass"] for i in range(1, 10))
    return {"limits": L, "approved_so_far": approved}


def cmd_limits(args):
    held = json.loads(Path(args.heldout).read_text(encoding="utf-8"))
    noise = json.loads(Path(args.noise).read_text(encoding="utf-8"))
    ludb = json.loads(Path(args.ludb).read_text(encoding="utf-8"))
    for rep, what, suffix in ((held, "--heldout", "none"),
                              (noise, "--noise", "em_p12")):
        if rep.get("set") != "heldout" or rep.get("suffix") != suffix:
            raise VerificationError(
                f"{what} must be a heldout score with suffix {suffix!r}")
        nums = sorted(r.get("record") for r in rep["per_record"].values()
                      if r.get("record") in set(HELDOUT_PRIMARY))
        if nums != sorted(HELDOUT_PRIMARY):
            raise VerificationError(
                f"{what}: the primary records are not exactly the 10 "
                "held-out primary records")
    if ludb.get("set") != "ludb":
        raise VerificationError("--ludb must be a ludb score")
    report = limits_report(held, noise, ludb, args.time_p95_ms)
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for i in range(1, 11):
        e = report["limits"][f"Q{i}"]
        if e == "see reviewer check":
            print(f"Q{i} {e}")
        else:
            print(f"Q{i} {'pass' if e['pass'] else 'FAIL'} value={e['value']}")
    print(f"approved_so_far={report['approved_so_far']}")
    return 0


# --- choose ---------------------------------------------------------------------------------

def cmd_choose(args):
    values = []
    for i, path in enumerate(args.scores):
        rep = json.loads(Path(path).read_text(encoding="utf-8"))
        d = rep["pools"]["dev"]["detector"]
        s, p = d["sensitivity"]["all"], d["ppv"]
        sv = d["sensitivity"]["V"]
        vals = [s, p, sv]
        if any(v is None or (isinstance(v, float) and math.isnan(v))
               for v in vals):
            values.append(None)
            print(f"{i} value=None (a component is null)")
        else:
            v = min(vals)
            values.append(v)
            print(f"{i} min(sensitivity, ppv, V sensitivity)={v}")
    chosen = choose_index(values)
    print(f"chosen={chosen}")
    return 0


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("score", help="score events.csv against the "
                                     "annotations and the baseline")
    s.add_argument("--set", required=True, choices=("dev", "heldout", "ludb"))
    s.add_argument("--prepared", required=True)
    s.add_argument("--classes", required=True)
    s.add_argument("--events", required=True)
    s.add_argument("--out", required=True)
    s.add_argument("--ecg-dir")
    s.add_argument("--mix")
    s.add_argument("--suffix")
    s.add_argument("--ludb")
    s.set_defaults(func=cmd_score)

    lm = sub.add_parser("limits", help="evaluate Q1 to Q9")
    for o in ("--heldout", "--noise", "--ludb", "--out"):
        lm.add_argument(o, required=True)
    lm.add_argument("--time-p95-ms", type=float, required=True)
    lm.set_defaults(func=cmd_limits)

    ch = sub.add_parser("choose", help="choose the configuration on "
                                       "development scores")
    ch.add_argument("--scores", nargs="+", required=True)
    ch.set_defaults(func=cmd_choose)

    args = p.parse_args(argv)
    try:
        return args.func(args)
    except (od.VerificationError, OSError, ValueError, UnicodeDecodeError,
            KeyError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())