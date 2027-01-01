#!/usr/bin/env python3
"""Independent Python program and scorer for the QRS rate protocol, per
docs/ecg-beat-demo.md part 1. This is the independent side of limit B1:
written from that document alone.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: export, infer, rates, check, score (see main). Every
refusal: reason on stderr, exit 2, no output file. Only numpy and the
standard library. The beat classes of infer are written to ID.bcl and
never printed or summarised.
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import interval_score as iscore
import openecg_desktop as od
from ludb_score import (VerificationError, _out_path, _atomic_write,
                        _read_windows_csv)

# The records of part 2, in the order of the document: numbers ascending.
PRIMARY = (105, 111, 113, 121, 200, 210, 212, 214, 219, 222, 228, 234)
OVERLAP = (100, 103, 117, 123, 202, 213, 221, 231, 232, 233)
ALL_NUMS = tuple(sorted(PRIMARY + OVERLAP))
PRIMARY_IDS = tuple(f"mitbih{n}" for n in PRIMARY)
OVERLAP_IDS = tuple(f"mitbih{n}" for n in OVERLAP)
ALL_IDS = tuple(f"mitbih{n}" for n in ALL_NUMS)

RATE = 360                 # Hz of the MIT-BIH records
WINDOW_SAMPLES = 5000      # codec_v7 input samples per window
NS_MS = 1_000_000
RATE_SCALE = 60_000_000_000_000   # 60e12: thousandths per minute
COVERED_LO_NS = 3_000_000_000     # 3 s, half of the owned 6 s
SPAN_LO_NS = 2_000_000_000        # owned span [start + 2 s, start + 8 s)
SPAN_HI_NS = 8_000_000_000
MATCH_TOL_NS = 150_000_000        # one-to-one matching within 150 ms
MIN_PAIRS = 10
B2_LIMIT_PCT = 1.0
B3_LIMIT_MPM = 5.0

RATES_HEADER = ["id", "window", "state", "intervals", "covered_ns",
                "rate_mpm", "reason"]
SPREAD_HEADER = ["id", "intervals", "pairs", "mean_change_ns", "min_ns",
                 "median_ns", "max_ns", "reason"]


# --- The rules (part 1) -------------------------------------------------------

def window_rate(intervals_ns: list) -> tuple:
    """(rate in thousandths per minute, None) or (None, reason) for the
    measured centre intervals of one window. Python integers only. The
    reasons of the table, in order; NOT_ANALYSED and STALE_RUN are
    states a window list decides, so they are never produced here."""
    n = len(intervals_ns)
    if n < 3:
        return None, "TOO_FEW"
    covered = sum(intervals_ns)
    if covered < COVERED_LO_NS:
        return None, "LOW_COVERAGE"
    return (RATE_SCALE * n) // covered, None


def spread(chains: list) -> dict:
    """chains: the lists of consecutive measured intervals of one
    record, in time order. pairs, the floor mean change, and the
    median (for an even count the floor of the mean of the two middle
    values). Too few pairs: no mean and the reason."""
    intervals = [v for chain in chains for v in chain]
    pairs = sum(len(chain) - 1 for chain in chains if len(chain) >= 2)
    out = {"intervals": len(intervals), "pairs": pairs,
           "mean_change_ns": None, "min_ns": None, "median_ns": None,
           "max_ns": None, "reason": None}
    if not intervals:
        out["reason"] = "TOO_FEW_PAIRS"
        return out
    if pairs >= MIN_PAIRS:
        total = sum(abs(b - a)
                    for chain in chains
                    for a, b in zip(chain, chain[1:]))
        out["mean_change_ns"] = total // pairs
    else:
        out["reason"] = "TOO_FEW_PAIRS"
    ordered = sorted(intervals)
    k = len(ordered)
    out["min_ns"] = ordered[0]
    out["max_ns"] = ordered[-1]
    out["median_ns"] = (ordered[k // 2] if k % 2
                        else (ordered[k // 2 - 1] + ordered[k // 2]) // 2)
    return out


def chain_split(values: list) -> list:
    """The measured values of one window split into chains: a chain is
    consecutive measured intervals; a value that is not measured (None)
    breaks it. No pair ever crosses a window: this is called per
    window only."""
    out, cur = [], []
    for v in values:
        if v is None:
            if cur:
                out.append(cur)
            cur = []
        else:
            cur.append(v)
    if cur:
        out.append(cur)
    return out


def _per_min_stats(errors: list) -> dict:
    """iscore._error_stats of rate errors: a rate error is per minute,
    not ms, so every ..._ms key becomes ..._per_min."""
    return {(k[:-3] + "_per_min" if k.endswith("_ms") else k): v
            for k, v in iscore._error_stats(errors).items()}


def match_ns(regions: list, beats: list) -> dict:
    """One-to-one matching of region centre times to beat times, both
    integer ns; beats must be in ascending order (searchsorted), in the
    order of the document: all pairs within the
    limit (150 ms, inclusive) in the order distance, region time, beat
    time; a pair is taken when both are free. For speed only candidate
    pairs within the limit are built (numpy searchsorted). Returns
    {region index: beat index}."""
    r = np.asarray(regions, dtype=np.int64)
    b = np.asarray(beats, dtype=np.int64)
    out = {}
    if r.size == 0 or b.size == 0:
        return out
    lo = np.searchsorted(b, r - MATCH_TOL_NS)
    hi = np.searchsorted(b, r + MATCH_TOL_NS, side="right")
    pairs = []
    for i in range(r.size):
        rt = int(r[i])
        for j in range(int(lo[i]), int(hi[i])):
            pairs.append((abs(rt - int(b[j])), rt, int(b[j]), i, j))
    pairs.sort()
    used_r, used_b = set(), set()
    for _d, _rt, _bt, i, j in pairs:
        if i in used_r or j in used_b:
            continue
        used_r.add(i)
        used_b.add(j)
        out[i] = j
    return out


def beats_ns_of_record(rec: dict) -> list:
    """Annotation times as integer ns: decode_annotations returns
    seconds as float, the sample is round(t * 360), then the ns of the
    document: floor(sample x 1,000,000,000 / 360). All beat codes
    count (decode_annotations keeps exactly the beat codes)."""
    return sorted((int(round(t * RATE)) * 1_000_000_000) // RATE
                  for t in rec["ref"])


def reference_rate(beats_ns: list, start_ns: int) -> tuple:
    """(reference rate per minute, k) or (None, k) for the annotated
    beats in the owned span [start + 2 s, start + 8 s): 60 (k-1) /
    (last - first), k at least 3. Beats on the span start count, a
    beat on the span end does not."""
    lo, hi = start_ns + SPAN_LO_NS, start_ns + SPAN_HI_NS
    sel = [b for b in beats_ns if lo <= b < hi]
    k = len(sel)
    if k < 3 or sel[-1] <= sel[0]:
        return None, k
    return 60.0 * (k - 1) / ((sel[-1] - sel[0]) / 1e9), k


def window_centres(span: list) -> list:
    """[(span position, value or None)] for every QRS of the span, in
    span order; the value is the centre interval of interval_score,
    type CENTRE, unchanged, with its reasons dropped here."""
    out = []
    for j, r in enumerate(span):
        if r["wave"] != "QRS":
            continue
        value, _reason = iscore.value_or_reason(span, "CENTRE", j)
        out.append((j, value))
    return out


def window_chain(span: list) -> list:
    """The chains of one window: the centre value of every QRS of the
    span in span order, the unmeasured ones (None) keeping their place,
    so an unmeasured interval breaks the chains. Used by record_stats
    and by spread_text."""
    return chain_split([v for _j, v in window_centres(span)])


def record_stats(rid: str, win_rows: list, region_rows: list,
                 beats_ns: list) -> dict:
    """One record. win_rows: [{"index", "start_ns", "state"}] in time
    order; region_rows: this record's region dicts (interval_score
    form); beats_ns: the annotation beats, any order. Returns the
    counters and the error lists of one record."""
    beats = sorted(beats_ns)
    by_win = {}
    for r in region_rows:
        by_win.setdefault(r["window"], []).append(r)
    # The matching uses all QRS regions of the record, cut ones too.
    qrs_index = {}         # (window, span position) -> position in the
                           # lists below; a dict, .index in the loop
                           # below would be quadratic
    qrs_times = []         # centre floor((onset + offset) / 2)
    spans = {}
    for row in win_rows:
        w = row["index"]
        span = iscore.sort_span(by_win.get(w, []))
        spans[w] = span
        for j, r in enumerate(span):
            if r["wave"] == "QRS":
                qrs_index[(w, j)] = len(qrs_times)
                qrs_times.append((r["onset_ns"] + r["offset_ns"]) // 2)
    match = match_ns(qrs_times, beats)
    owned = [(row["start_ns"] + SPAN_LO_NS, row["start_ns"] + SPAN_HI_NS)
             for row in win_rows if row["state"] == "ANALYSED"]

    def in_owned(t):
        return any(lo <= t < hi for lo, hi in owned)

    intervals = {"measured": 0, "right": 0, "skipped_beat": 0,
                 "false_qrs": 0}
    interval_errors_ms = []
    windows = {"all": len(win_rows), "analysed": 0, "with_rate": 0,
               "states": Counter(), "reasons": Counter()}
    rate_errors = []
    same_errors = []
    timing_pairs = []
    chains_all = []
    matched_regions = regions_wo_beat = beats_wo_region = 0
    matched_beat_set = set()
    for i, t in enumerate(qrs_times):
        if i in match:
            matched_beat_set.add(match[i])
    for i, t in enumerate(qrs_times):
        if not in_owned(t):
            continue
        if i in match:
            matched_regions += 1
        else:
            regions_wo_beat += 1
    for bi, bt in enumerate(beats):
        if in_owned(bt) and bi not in matched_beat_set:
            beats_wo_region += 1
    for row in win_rows:
        w, state = row["index"], row["state"]
        windows["states"][state] += 1
        if state != "ANALYSED":
            windows["reasons"]["NOT_ANALYSED"] += 1
            continue
        windows["analysed"] += 1
        span = spans[w]
        centres = window_centres(span)
        measured = [v for _j, v in centres if v is not None]
        intervals["measured"] += len(measured)
        rate, reason = window_rate(measured)
        if rate is None:
            windows["reasons"][reason] += 1
        else:
            windows["with_rate"] += 1
        # The kinds of the measured intervals of this window.
        kinds = []          # per measured interval, in span order
        for pos, (j, v) in enumerate(centres):
            if v is None:
                continue
            j2 = centres[pos + 1][0] if pos + 1 < len(centres) else None
            i1 = qrs_index[(w, j)]
            i2 = qrs_index[(w, j2)] if j2 is not None else None
            b1 = match.get(i1)
            b2 = match.get(i2) if i2 is not None else None
            if b1 is None or b2 is None:
                kind = "false_qrs"
            elif b2 == b1 + 1:
                kind = "right"
            else:
                kind = "skipped_beat"
            ann = beats[b2] - beats[b1] if kind == "right" else None
            intervals[kind] += 1
            if kind == "right":
                interval_errors_ms.append((v - ann) / NS_MS)
            kinds.append({"value_ns": v, "kind": kind, "ann_ns": ann,
                          "region_i": i1, "next_region_i": i2})
        chains_all.extend(window_chain(span))
        # The reference rate over the owned span.
        if rate is not None:
            ref, _k = reference_rate(beats, row["start_ns"])
            if ref is None:
                rate_errors.append(None)
            else:
                err = rate / 1000.0 - ref
                rate_errors.append((rid, w, rate / 1000.0, ref, err))
        # The rate over the same beats: every measured interval right.
        # Only for a window WITH a rate: without one rate is None.
        if rate is not None and measured and \
                all(k["kind"] == "right" for k in kinds):
            total = sum(k["ann_ns"] for k in kinds)
            if total > 0:
                n = len(kinds)
                ref = 60.0 * n * 1e9 / total
                same_errors.append(rate / 1000.0 - ref)
        # Timing change pairs: two right intervals at neighbouring QRS
        # positions only (the next region of the first is the region of
        # the second); an interval across an unmeasured QRS is no pair.
        for a, b in zip(kinds, kinds[1:]):
            if a["kind"] == "right" and b["kind"] == "right" \
                    and b["region_i"] == a["next_region_i"]:
                timing_pairs.append((abs(a["value_ns"] - b["value_ns"]),
                                     abs(b["ann_ns"] - a["ann_ns"])))
    sp = spread(chains_all)
    ref_with = [e for e in rate_errors if e is not None]
    top = sorted(ref_with, key=lambda e: (-abs(e[4]), e[0], e[1]))[:3]
    measured_n = intervals["measured"]
    not_right = intervals["skipped_beat"] + intervals["false_qrs"]
    timing = None
    if len(timing_pairs) >= MIN_PAIRS:
        timing = {"pairs": len(timing_pairs),
                  "model_mean_abs_change_ms":
                      float(np.mean([p[0] for p in timing_pairs]) / NS_MS),
                  "annotation_mean_abs_change_ms":
                      float(np.mean([p[1] for p in timing_pairs]) / NS_MS)}
    else:
        timing = {"pairs": len(timing_pairs),
                  "model_mean_abs_change_ms": None,
                  "annotation_mean_abs_change_ms": None,
                  "reason": "TOO_FEW_PAIRS"}
    return {"id": rid,
            "intervals": dict(intervals),
            "share_not_right_pct": (100.0 * not_right / measured_n
                                    if measured_n else None),
            "interval_error_ms": iscore._error_stats(interval_errors_ms),
            "interval_errors_ms": interval_errors_ms,
            "windows": {"all": windows["all"],
                        "analysed": windows["analysed"],
                        "with_rate": windows["with_rate"],
                        "yield_analysed": (windows["with_rate"]
                                           / windows["analysed"]
                                           if windows["analysed"] else None),
                        "yield_all": (windows["with_rate"] / windows["all"]
                                      if windows["all"] else None),
                        "states": dict(windows["states"]),
                        "reasons": dict(windows["reasons"])},
            "rate_errors": ref_with,
            "rate_error": {"count": len(ref_with),
                           "stats": _per_min_stats([e[4] for e in ref_with]),
                           "worst_windows": [
                               {"id": e[0], "window": e[1],
                                "model_per_min": e[2],
                                "reference_per_min": e[3]}
                               for e in top]},
            "rate_no_reference_k_lt_3":
                windows["with_rate"] - len(ref_with),
            "same_beat_errors": same_errors,
            "same_beat_error": {"count": len(same_errors),
                                "stats": _per_min_stats(same_errors)},
            "timing": timing,
            "spread": sp,
            "matching": {"matched": matched_regions,
                         "regions_without_beat": regions_wo_beat,
                         "beats_without_region": beats_wo_region}}


# --- The two output files (part 1 "Files") ------------------------------------

def rates_text(win_rows: list, region_rows: list) -> str:
    """The exact rates.csv text from the window rows (id, index,
    start_ns, state) and the region dicts. One row per window row, in
    the given order."""
    by_win = {}
    for r in region_rows:
        by_win.setdefault((r["id"], r["window"]), []).append(r)
    out = [",".join(RATES_HEADER)]
    for rid, widx, _start, state in win_rows:
        if state == "ANALYSED":
            span = iscore.sort_span(by_win.get((rid, widx), []))
            measured = [v for _j, v in window_centres(span)
                        if v is not None]
            n = len(measured)
            covered = sum(measured)
            rate, reason = window_rate(measured)
            out.append(",".join([rid, str(widx), state, str(n),
                                 str(covered),
                                 "" if rate is None else str(rate),
                                 reason or ""]))
        else:
            out.append(",".join([rid, str(widx), state, "", "", "",
                                 "NOT_ANALYSED"]))
    return "\n".join(out) + "\n"


def spread_text(win_rows: list, region_rows: list) -> str:
    """The exact spread.csv text: one row per record, records in the
    order of win_rows' first appearance."""
    out = [",".join(SPREAD_HEADER)]
    seen = []
    for rid, _w, _s, _state in win_rows:
        if rid not in seen:
            seen.append(rid)
    for rid in seen:
        rows = [(rid, w, s, st) for rid2, w, s, st in win_rows
                if rid2 == rid]
        regs = [r for r in region_rows if r["id"] == rid]
        chains = []
        for _r, widx, _s, state in rows:
            if state != "ANALYSED":
                continue
            span = iscore.sort_span(
                [r for r in regs if r["window"] == widx])
            chains.extend(window_chain(span))
        d = spread(chains)
        out.append(",".join([
            rid, str(d["intervals"]), str(d["pairs"]),
            "" if d["mean_change_ns"] is None else str(d["mean_change_ns"]),
            "" if d["min_ns"] is None else str(d["min_ns"]),
            "" if d["median_ns"] is None else str(d["median_ns"]),
            "" if d["max_ns"] is None else str(d["max_ns"]),
            d["reason"] or ""]))
    return "\n".join(out) + "\n"


def compute_rates(win_rows: list, region_rows: list) -> tuple:
    """(rates.csv text, spread.csv text) from the windows.csv tuples
    (ACCEPTED is state ANALYSED, every other result is REJECTED) and
    the region dicts. Refusals: regions of a window that is not
    accepted, regions of a window that is not in windows.csv."""
    states = {(rid, w): (result == "ACCEPTED")
              for rid, w, _s, result in win_rows}
    for r in region_rows:
        key = (r["id"], r["window"])
        if key not in states:
            raise VerificationError(
                f"regions.csv has {r['id']} window {r['window']} which "
                "is not in windows.csv")
        if not states[key]:
            raise VerificationError(
                f"regions of {r['id']} window {r['window']} are not "
                "accepted")
    rows = [(rid, w, s, "ANALYSED" if ok else "REJECTED")
            for rid, w, s, ok in ((rid, w, s, result == "ACCEPTED")
                                  for rid, w, s, result in win_rows)]
    return rates_text(rows, region_rows), spread_text(rows, region_rows)


# --- Commands ------------------------------------------------------------------

def cmd_export(args) -> int:
    """manifest.txt (lines "ID 360 COUNT") and ID.f64 (float64 little
    endian mV, as od.load_record gives it) for the 22 records in
    ascending order. The checksums are verified by load_record."""
    out = _out_path(args.out)
    ecg_dir = Path(args.ecg_dir)
    out.mkdir(parents=True, exist_ok=True)
    lines = []
    for num in ALL_NUMS:
        rid = f"mitbih{num}"
        rec = od.load_record(ecg_dir, str(num))
        phys = rec["phys"]
        _atomic_write(out / f"{rid}.f64",
                      np.ascontiguousarray(phys, dtype="<f8").tobytes())
        lines.append(f"{rid} {RATE} {len(phys)}")
    _atomic_write(out / "manifest.txt", ("\n".join(lines) + "\n")
                  .encode("ascii"))
    print(f"exported records={len(lines)}")
    return 0


def infer(prepared, out, model_fn) -> int:
    """Like ludb_score.infer: one model call per accepted window. Reads
    ID.win.f64, requires the size to be accepted windows x WINDOW_SAMPLES
    x 8 bytes, and writes ID.cls (the frame argmax) and ID.bcl (the
    beat argmax, uint8 0..5, the lowest index on a tie), 5000 bytes per
    accepted window. decode_logits keeps its checks; the beat logits
    are read after it. The beat classes are written, never printed."""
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
                f"{win.name} size {size} != {n_acc} accepted windows "
                f"x {chunk} bytes")
        raw = win.read_bytes()
        cls_parts, bcl_parts = [], []
        for k in range(n_acc):
            logits = model_fn(raw[k * chunk:(k + 1) * chunk])
            frame = od.decode_logits(*logits, WINDOW_SAMPLES)
            beat_b = logits[1]
            beat = np.frombuffer(beat_b, dtype="<f4").reshape(
                WINDOW_SAMPLES, 6).argmax(axis=1)
            cls_parts.append(frame.argmax(axis=1).astype(np.uint8).tobytes())
            bcl_parts.append(beat.astype(np.uint8).tobytes())
        _atomic_write(out / f"{rid}.cls", b"".join(cls_parts))
        _atomic_write(out / f"{rid}.bcl", b"".join(bcl_parts))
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


def _real_model(payload: bytes):
    """The pinned model worker; openecg is imported inside this function
    only, so the tests run without it."""
    from openecg import _core
    return _core.codec_logits(payload)


def cmd_rates(args) -> int:
    prepared = Path(args.prepared)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    region_rows = iscore.read_regions(Path(args.regions))
    rates_csv, spread_csv = compute_rates(win_rows, region_rows)
    out = _out_path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    _atomic_write(out / "rates.csv", rates_csv.encode("utf-8"))
    _atomic_write(out / "spread.csv", spread_csv.encode("utf-8"))
    print(f"rates rows={rates_csv.count(chr(10)) - 1} "
          f"spread rows={spread_csv.count(chr(10)) - 1}")
    return 0


def cmd_check(args) -> int:
    """Compare the two files of the two directories line by line; the
    number of differing rows per file, exit 1 if any."""
    differing = 0
    for name in ("rates.csv", "spread.csv"):
        pa, pb = Path(args.a) / name, Path(args.b) / name
        la = pa.read_text(encoding="utf-8").splitlines()
        lb = pb.read_text(encoding="utf-8").splitlines()
        n = sum(1 for a, b in zip(la, lb) if a != b)
        n += abs(len(la) - len(lb))
        differing += n
        print(f"{name} differing_rows={n}")
    return 1 if differing else 0


def _pool(records: list) -> dict:
    """Pooled counters over the given record stats."""
    intervals = {"measured": 0, "right": 0, "skipped_beat": 0,
                 "false_qrs": 0}
    interval_errors = []
    windows = {"all": 0, "analysed": 0, "with_rate": 0}
    states, reasons = Counter(), Counter()
    rate_errors = []
    rate_no_ref = 0
    same_errors = []
    matching = {"matched": 0, "regions_without_beat": 0,
                "beats_without_region": 0}
    for d in records:
        for k in intervals:
            intervals[k] += d["intervals"][k]
        interval_errors.extend(d["interval_errors_ms"])
        for k in windows:
            windows[k] += d["windows"][k]
        states.update(d["windows"]["states"])
        reasons.update(d["windows"]["reasons"])
        rate_errors.extend(d["rate_errors"])
        rate_no_ref += d["rate_no_reference_k_lt_3"]
        same_errors.extend(d["same_beat_errors"])
        for k in matching:
            matching[k] += d["matching"][k]
    measured = intervals["measured"]
    not_right = intervals["skipped_beat"] + intervals["false_qrs"]
    rate_errs_mpm = [e[4] for e in rate_errors]
    return {"intervals": dict(intervals),
            "share_not_right_pct": (100.0 * not_right / measured
                                    if measured else None),
            "interval_error_ms": iscore._error_stats(interval_errors),
            "windows": dict(windows),
            "yield_analysed": (windows["with_rate"] / windows["analysed"]
                               if windows["analysed"] else None),
            "yield_all": (windows["with_rate"] / windows["all"]
                          if windows["all"] else None),
            "window_states": dict(states), "window_reasons": dict(reasons),
            "rate_error": {"count": len(rate_errs_mpm),
                           "windows_without_reference_k_lt_3": rate_no_ref,
                           "stats": _per_min_stats(rate_errs_mpm),
                           "worst_windows": [
                               {"id": e[0], "window": e[1],
                                "model_per_min": e[2],
                                "reference_per_min": e[3]}
                               for e in sorted(
                                   rate_errors,
                                   key=lambda e: (-abs(e[4]), e[0],
                                                  e[1]))[:3]]},
            "same_beat_error": {"count": len(same_errors),
                                "stats": _per_min_stats(same_errors)},
            "matching": dict(matching)}


def cmd_score(args) -> int:
    """The section "Scoring" of part 1. All records of windows.csv must
    be the 22; the rates in --rates must equal this program's own, else
    refusal. Prints the pooled numbers and B2 and B3; exit 0 in both
    cases."""
    prepared, rates_dir = Path(args.prepared), Path(args.rates)
    out = _out_path(args.out)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    ids = [rid for rid, _w, _s, _r in win_rows]
    extra = sorted(set(ids) - set(ALL_IDS))
    if extra:
        raise VerificationError(f"windows.csv has ids that are not the 22: {extra}")
    missing = [rid for rid in ALL_IDS if rid not in set(ids)]
    if missing:
        raise VerificationError(f"windows.csv is missing ids {missing}")
    region_rows = iscore.read_regions(Path(args.regions))
    rates_csv, spread_csv = compute_rates(win_rows, region_rows)
    for name, text in (("rates.csv", rates_csv), ("spread.csv", spread_csv)):
        p = rates_dir / name
        if not p.is_file():
            raise VerificationError(f"missing {p}")
        got = p.read_text(encoding="utf-8")
        if got != text:
            raise VerificationError(
                f"{name} in {rates_dir} differs from this program's own")
    ecg_dir = Path(args.ecg_dir)
    records = []
    for rid in ALL_IDS:
        num = int(rid[len("mitbih"):])
        rec = od.load_record(ecg_dir, str(num))
        beats = beats_ns_of_record(rec)
        rows = [(r, w, s, result) for r, w, s, result in win_rows if r == rid]
        records.append(record_stats(
            rid,
            [{"index": w, "start_ns": s,
              "state": "ANALYSED" if result == "ACCEPTED" else "REJECTED"}
             for _r, w, s, result in rows],
            [r for r in region_rows if r["id"] == rid],
            beats))
    by_id = {d["id"]: d for d in records}
    pools = {"PRIMARY": _pool([by_id[rid] for rid in PRIMARY_IDS]),
             "OVERLAP": _pool([by_id[rid] for rid in OVERLAP_IDS]),
             "ALL": _pool(records)}
    p = pools["PRIMARY"]
    b2_ok = (p["share_not_right_pct"] is not None
             and p["share_not_right_pct"] <= B2_LIMIT_PCT)
    p95 = p["rate_error"]["stats"]["p95_abs_per_min"]
    b3_ok = p95 is not None and p95 <= B3_LIMIT_MPM
    report = {"tool": "beat_score.py", "disclaimer": od.DISCLAIMER,
              "per_record": {d["id"]: {k: v for k, v in d.items()
                                       if k not in ("interval_errors_ms",
                                                    "rate_errors",
                                                    "same_beat_errors")}
                             for d in records},
              "pools": pools,
              "limits": {"B2": {"limit_pct": B2_LIMIT_PCT,
                                "primary_share_not_right_pct":
                                    p["share_not_right_pct"],
                                "pass": b2_ok},
                         "B3": {"limit_mpm": B3_LIMIT_MPM,
                                "primary_p95_abs_rate_error_mpm": p95,
                                "pass": b3_ok}},
              "sha256": {"regions": od.sha256_file(args.regions),
                         "windows_csv": od.sha256_file(
                             prepared / "windows.csv")}}
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for name in ("PRIMARY", "OVERLAP", "ALL"):
        q = pools[name]
        print(f"{name} intervals measured={q['intervals']['measured']} "
              f"right={q['intervals']['right']} "
              f"skipped_beat={q['intervals']['skipped_beat']} "
              f"false_qrs={q['intervals']['false_qrs']} "
              f"not_right_pct={q['share_not_right_pct']}")
        print(f"{name} windows all={q['windows']['all']} "
              f"analysed={q['windows']['analysed']} "
              f"with_rate={q['windows']['with_rate']} "
              f"yield_analysed={q['yield_analysed']} "
              f"yield_all={q['yield_all']}")
        print(f"{name} rate_error count={q['rate_error']['count']} "
              f"p95_abs_mpm={q['rate_error']['stats']['p95_abs_per_min']} "
              f"same_beat_count={q['same_beat_error']['count']} "
              f"matched={q['matching']['matched']}")
    print(f"B2 {'pass' if b2_ok else 'FAIL'} "
          f"(primary not-right {p['share_not_right_pct']} <= {B2_LIMIT_PCT})")
    print(f"B3 {'pass' if b3_ok else 'FAIL'} "
          f"(primary p95 abs rate error {p95} <= {B3_LIMIT_MPM})")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="QRS rate program and scorer (docs/ecg-beat-demo.md)")
    sub = parser.add_subparsers(dest="cmd", required=True)
    for name, opts in (("export", ("--ecg-dir", "--out")),
                       ("infer", ("--prepared", "--out", "--model")),
                       ("rates", ("--prepared", "--regions", "--out")),
                       ("check", ("--a", "--b")),
                       ("score", ("--ecg-dir", "--prepared", "--regions",
                                  "--rates", "--out"))):
        p = sub.add_parser(name)
        for o in opts:
            p.add_argument(o, required=True)
    args = parser.parse_args(argv)
    handlers = {"export": cmd_export, "infer": cmd_infer,
                "rates": cmd_rates, "check": cmd_check,
                "score": cmd_score}
    try:
        return handlers[args.cmd](args)
    except (od.VerificationError, OSError, UnicodeDecodeError, ValueError) \
            as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())