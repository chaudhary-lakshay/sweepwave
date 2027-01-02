#!/usr/bin/env python3
"""Scoring, choice, challenge and limits for the two window-check
candidates (R and H), per docs/ecg-quality-gate.md, section "Experiment",
task g3. EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL
CLAIM.

Subcommands: rows (per-window rows of one INCART or set-A set at one SNR),
choose (the choice round on D and A), challenge (the synthetic challenge
bases over D, E1 and E2), limits (the limit tables for R and H). Every
refusal: reason on stderr with "FAIL: ...", exit code 2, no output file.
All JSON: sort_keys=True, indent=1, atomic write. numpy and the standard
library only.
"""
from __future__ import annotations

import argparse
import csv
import json
import multiprocessing
import sys
from pathlib import Path

import numpy as np

import gate_challenge as gc
import gate_lab as gl
import gate_score as gs
import incart_score as ic
import noise_mix as nm
import openecg_desktop as od
import qrs_detect as qd
import vpc_score as vs
from ludb_score import _atomic_write, _out_path
from openecg_desktop import VerificationError

RATE = 257                    # INCART export rate, Hz
A_RATE = 360                  # MIT-BIH rate for set a
TOL = 1e-12
M_COLS = ("range", "lowest_span", "extreme_run_ms", "baseline_span",
          "noise_ratio", "inverse_kurtosis", "template_mismatch",
          "repeat_mismatch", "held_run_ms")
A_RECORDS = (100, 103, 105, 111, 113, 117, 121, 123, 200, 202, 210, 212,
             213, 214, 219, 221, 222, 228, 231, 232, 233, 234)
SNR_TOKEN = {"none": None, "12": 12, "6": 6}
SUFFIX = {12: "p12", 6: "p06"}


def _ratio(a, b):
    return a / b if b else None


def _incart_beats(data, setname, snr=None):
    """{id: [(seconds from sample 0, group)]} from ic.set_beats, which
    returns nanoseconds."""
    return {rid: [(ns / 1e9, group) for ns, group in beats]
            for rid, beats in ic.set_beats(data, setname, snr).items()}


def _ge(cand, orig, margin):
    """cand not lower than orig - margin, with tolerance TOL."""
    return cand >= orig - margin - TOL


def _le(cand, orig, margin):
    """cand not higher than orig + margin, with tolerance TOL."""
    return cand <= orig + margin + TOL


# ---------------------------------------------------------------------------
# rows: the per-window scoring of one record
# ---------------------------------------------------------------------------

def score_record_rows(rid, x, rate, beats, noise=None, amplitude=None):
    """All rows of one record, in index order. x: raw samples at rate;
    beats: [(t, group)] seconds from sample 0; noise: added noise, same
    shape as x (mixed sets); amplitude: QRS amplitude mV for the noisy
    label. Returns list of row dicts."""
    x = np.asarray(x, dtype=np.float64)
    n_win = int((x.size // rate - 10) // 6) + 1 if x.size >= 10 * rate else 0
    rows = []
    for k in range(n_win):
        start = 6 * k
        lo_s, hi_s = start * rate, (start + 10) * rate
        seg = x[lo_s:hi_s]
        result, meas = gl.decide(seg, rate)
        refs = [(t, g) for t, g in beats if float(start) <= t < start + 10.0]
        owned = [(t, g) for t, g in beats if start + 2.0 <= t < start + 8.0]
        owned = {"all": len(owned),
                 "V": sum(1 for _t, g in owned if g == "V"),
                 "S": sum(1 for _t, g in owned if g == "S")}
        if meas is None:
            # Without measures the window is refused (no decision possible)
            # and nothing was found: missed = owned, false = 0.
            rows.append({"id": rid, "index": k, "result": result, "m": None,
                         "noisy": False, "owned": owned,
                         "missed": dict(owned), "false": 0})
            continue
        noisy = False
        if noise is not None:
            noisy = bool(gl.is_noisy(np.asarray(noise)[lo_s:hi_s], rate,
                                     amplitude))
        events = [start + s / 500.0
                  for s in qd.detect(meas["out"], qd.CONFIGS[qd.CHOSEN])]
        missed, false = _match_counts(events, refs, start)
        rows.append({"id": rid, "index": k, "result": result,
                     "m": {key: float(meas[key]) for key in M_COLS},
                     "noisy": noisy, "owned": owned,
                     "missed": missed, "false": false})
    return rows


def _read_f64(path):
    p = Path(path)
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    return np.fromfile(p, dtype="<f8")


def _mix_amplitudes(raw_dir):
    p = Path(raw_dir) / "mix.csv"
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    out = {}
    with open(p, newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            out[row["id"]] = float(row["amplitude_mv"])
    return out


def _incart_task(task):
    setname, n, snr, raw_dir, clean_dir, beats = task
    rid = ic.rec_id(n)
    x = _read_f64(Path(raw_dir) / f"{ic.rec_id(n, SUFFIX.get(snr))}.f64")
    noise = amplitude = None
    if snr is not None:
        clean = _read_f64(Path(clean_dir) / f"{rid}.f64")
        if clean.size < x.size:
            raise VerificationError(
                f"{rid}: clean export is shorter than the mixed one")
        noise = x - clean[:x.size]
        amplitude = _mix_amplitudes(raw_dir)[ic.rec_id(n, SUFFIX[snr])]
    return score_record_rows(rid, x, RATE, beats, noise, amplitude)


def _a_labels(ecg_dir, rec, mixed):
    """[(s, group)] from sample 0 of the scored signal. Only a mixed set
    scores the part; then times shift by the part start."""
    p = Path(ecg_dir) / f"{rec}.atr"
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    out = []
    for s, c in vs.read_labels(p.read_bytes()):
        ts = s / A_RATE
        if mixed:
            if nm.ECG_FROM_S <= ts < nm.ECG_FROM_S + nm.SEGMENT_S:
                out.append((ts - nm.ECG_FROM_S,
                            ic.GROUP_OF[vs.CODE_SYMBOL[c]]))
        else:
            out.append((ts, ic.GROUP_OF[vs.CODE_SYMBOL[c]]))
    return sorted(out)


def _a_task(task):
    rec, snr, ecg_dir, noise_dir = task
    info = nm.load_record(ecg_dir, str(rec))
    labels = _a_labels(ecg_dir, rec, snr is not None)
    if snr is None:
        # UNMIXED (snr none): the whole record, not the part.
        return score_record_rows(str(rec), info["mv"], A_RATE, labels)
    lo = nm.ECG_FROM_S * A_RATE
    hi = (nm.ECG_FROM_S + nm.SEGMENT_S) * A_RATE
    seg = info["mv"][lo:hi]
    counts = nm.load_noise(noise_dir, "em")["counts"]
    nlo = nm.NOISE_FROM_S["dev"] * A_RATE
    segment = counts[nlo:nlo + nm.SEGMENT_S * A_RATE]
    if segment.size < nm.SEGMENT_S * A_RATE:
        raise VerificationError("noise segment is shorter than 900 s")
    rms = nm.noise_rms(segment)
    marks = [int(round(b * A_RATE)) - lo for b in info["beats"]
             if lo <= b * A_RATE < hi]
    amplitude = nm.qrs_amplitude(seg, marks)
    gain = nm.gain_for(amplitude, rms, float(snr))
    noise = gain * (segment - segment.mean())
    seg = seg + noise
    return score_record_rows(str(rec), seg, A_RATE, labels, noise, amplitude)


def _run_tasks(tasks, fn, jobs):
    if jobs == 1:
        return [fn(t) for t in tasks]
    with multiprocessing.Pool(jobs) as pool:
        return pool.map(fn, tasks)


def cmd_rows(args):
    snr = SNR_TOKEN[args.snr]
    try:
        out = _out_path(args.out)
        if args.set == "e2" and snr is not None:
            raise VerificationError("noise mixing is refused for e2")
        if args.set == "a":
            if not args.ecg_dir:
                raise VerificationError("--ecg-dir is required for set a")
            if snr is not None and not args.noise_dir:
                raise VerificationError(
                    "--noise-dir is required for a mixed set")
            tasks = [(r, snr, args.ecg_dir, args.noise_dir)
                     for r in A_RECORDS]
            results = _run_tasks(tasks, _a_task, args.jobs)
        else:
            if not args.data or not args.raw:
                raise VerificationError(
                    "--data and --raw are required for the INCART sets")
            if snr is not None and not args.clean:
                raise VerificationError("--clean is required for a mix")
            if snr is None and args.clean:
                raise VerificationError("--clean is only for a mixed set")
            labels = _incart_beats(args.data, args.set, snr)
            tasks = [(args.set, n, snr, args.raw, args.clean,
                      labels[ic.rec_id(n, SUFFIX.get(snr))])
                     for n in ic.SET_RECORDS[args.set]]
            results = _run_tasks(tasks, _incart_task, args.jobs)
        rows = [row for rec_rows in results for row in rec_rows]
        payload = {"set": args.set, "snr": args.snr, "rows": rows}
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2
    _atomic_write(out, (json.dumps(payload, sort_keys=True, indent=1)
                        + "\n").encode("utf-8"))
    print(f"rows: {len(rows)}")
    return 0


# ---------------------------------------------------------------------------
# choose
# ---------------------------------------------------------------------------

def stats(rows, keep):
    """Summary of one rows payload under the keep decisions (one bool per
    row). "windows" counts ALL rows; sens/sens_V/sens_S/ppv: over the KEPT
    windows; found_share, found_V and found_S: found in the kept windows
    over the owned beats of ALL windows."""
    kept = [r for r, k in zip(rows, keep) if k]
    g = ("all", "V", "S")
    nk = sum(1 for r in kept if r["noisy"])
    false = sum(r["false"] for r in kept)
    ko = {x: sum(r["owned"][x] for r in kept) for x in g}
    mo = {x: sum(r["missed"][x] for r in kept) for x in g}
    ao = {x: sum(r["owned"][x] for r in rows) for x in g}
    found = {x: ko[x] - mo[x] for x in g}
    hours = len(kept) * 6.0 / 3600.0
    return {
        "windows": len(rows), "kept": len(kept), "noisy_kept": nk,
        "noisy_share": _ratio(nk, len(kept)),
        "false_per_hour": _ratio(false, hours),
        "sens": _ratio(found["all"], ko["all"]),
        "sens_V": _ratio(found["V"], ko["V"]),
        "sens_S": _ratio(found["S"], ko["S"]),
        "ppv": _ratio(found["all"], found["all"] + false),
        "found_share": _ratio(found["all"], ao["all"]),
        "found_V": _ratio(found["V"], ao["V"]),
        "found_S": _ratio(found["S"], ao["S"]),
        "owned_kept": ko, "owned_all": ao,
    }


def keep_orig(r):
    return r["result"] == "ACCEPTED"


def keep_cand(r, t=None, h=None):
    if r["m"] is None:
        return False
    return gl.decide_from(r["m"], t=t, h_ms=h)[0] == "ACCEPTED"


def _cmp(cand, orig, margin, mode, insufficient=False):
    """One choice/limits comparison: "insufficient" never blocks a pass."""
    if insufficient:
        return "insufficient"
    if cand is None or orig is None:
        return False
    return _le(cand, orig, margin) if mode == "le" else _ge(cand, orig, margin)


def _choose_R(d, a):
    checks = []
    for name, payloads in (("d", d), ("a", a)):
        none_rows = payloads[0]["rows"]
        unm_orig = stats(none_rows, [keep_orig(r) for r in none_rows])
        for t in gl.REPEAT_T:
            unm_c = stats(none_rows, [keep_cand(r, t=t) for r in none_rows])
            v_own = unm_orig["owned_kept"]["V"]
            s_own = unm_orig["owned_kept"]["S"]
            for what, margin in (("sens", 0.001), ("sens_V", 0.005),
                                 ("sens_S", 0.005), ("ppv", 0.0005)):
                ins = ((what == "sens_V" and v_own < 50)
                       or (what == "sens_S" and s_own < 50))
                checks.append({
                    "T": t, "set": name, "cond": 2, "what": what,
                    "orig": unm_orig[what], "cand": unm_c[what],
                    "bound": margin, "mode": "ge",
                    "pass": _cmp(unm_c[what], unm_orig[what], margin, "ge",
                                 ins)})
            checks.append({"T": t, "set": name, "cond": 3,
                           "what": "found_share", "orig": unm_orig["found_share"],
                           "cand": unm_c["found_share"], "bound": 0.0,
                           "mode": "ge", "pass": _cmp(unm_c["found_share"],
                                                      unm_orig["found_share"],
                                                      0.0, "ge")})
            for snr_name, idx in (("12", 1), ("6", 2)):
                rows = payloads[idx]["rows"]
                o = stats(rows, [keep_orig(r) for r in rows])
                c = stats(rows, [keep_cand(r, t=t) for r in rows])
                for what in ("noisy_kept", "noisy_share", "false_per_hour"):
                    checks.append({"T": t, "set": name, "snr": snr_name,
                                   "cond": 1, "what": what, "orig": o[what],
                                   "cand": c[what], "bound": 0.0,
                                   "mode": "le",
                                   "pass": _cmp(c[what], o[what], 0.0, "le")})
    by_t = {}
    for t in gl.REPEAT_T:
        by_t[t] = all(ck["pass"] in (True, "insufficient")
                      for ck in checks if ck["T"] == t)
    chosen = max((t for t in gl.REPEAT_T if by_t[t]), default=None)
    return {"checks": checks, "chosen_T": chosen}


def _choose_H(d, a):
    checks = []
    ok_by_h = {}
    for h in gl.HELD_MS:
        ok = True
        for name, payloads in (("d", d), ("a", a)):
            rows = payloads[0]["rows"]
            refused = sum(1 for r in rows
                          if keep_orig(r) and not keep_cand(r, h=h))
            v = _ratio(refused, len(rows))
            good = v is not None and v <= 0.005 + TOL
            checks.append({"h": h, "set": name,
                           "what": "newly_refused_share", "value": v,
                           "bound": 0.005, "pass": good})
            ok = ok and good
        ok_by_h[h] = ok
    chosen = min((h for h in gl.HELD_MS if ok_by_h[h]), default=None)
    return {"checks": checks, "chosen_H": chosen}


def cmd_choose(args):
    try:
        out = _out_path(args.out)
        d = [json.loads(Path(p).read_text(encoding="utf-8"))
             for p in args.d]
        a = [json.loads(Path(p).read_text(encoding="utf-8"))
             for p in args.a]
        r = _choose_R(d, a)
        h = _choose_H(d, a)
        payload = {"R": r, "H": h}
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2
    _atomic_write(out, (json.dumps(payload, sort_keys=True, indent=1)
                        + "\n").encode("utf-8"))
    print(f"chosen T: {r['chosen_T']} chosen H: {h['chosen_H']}")
    return 0


# ---------------------------------------------------------------------------
# challenge
# ---------------------------------------------------------------------------

def _match_counts(events, refs, start):
    """(missed by group, false) of one challenged window; refs and events
    are absolute seconds, ownership [start+2, start+8)."""
    matched_e, matched_r = set(), set()
    for ei, ri in gs.match_pairs(events, [t for t, _g in refs],
                                 od.MATCH_TOL_S):
        matched_e.add(ei)
        matched_r.add(ri)
    missed = {"all": 0, "V": 0, "S": 0}
    for ri, (t, g) in enumerate(refs):
        if start + 2.0 <= t < start + 8.0 and ri not in matched_r:
            missed["all"] += 1
            if g == "V":
                missed["V"] += 1
            elif g == "S":
                missed["S"] += 1
    false = sum(1 for ei, e in enumerate(events)
                if start + 2.0 <= e < start + 8.0 and ei not in matched_e)
    return missed, false


def challenge_record(task):
    """One record: scans every window, forms the two bases and evaluates
    every cell. Returns {base: {cell index: accumulators}}."""
    setname, rid, snr, raw_path, beats, t, h = task
    x = _read_f64(raw_path)
    n = x.size
    out = {base: {} for base in ("orig", "new")}
    for k in range((n // RATE - 10) // 6 + 1 if n >= 10 * RATE else 0):
        start = 6 * k
        seg = x[start * RATE:(start + 10) * RATE]
        result, meas = gl.decide(seg, RATE)
        if meas is None:
            continue
        refs = [(tt, g) for tt, g in beats if float(start) <= tt < start + 10.0]
        owned_all = sum(1 for tt, _g in refs
                        if start + 2.0 <= tt < start + 8.0)
        if result == "ACCEPTED":
            if k % 12 == 5:
                bases = [("orig",)]
            else:
                bases = []
        else:
            bases = ([("new",)] if t is not None
                     and gl.decide_from(meas, t=t)[0] == "ACCEPTED" else [])
        if not bases:
            continue
        for _base, in bases:
            for ci, (name, level) in enumerate(gc.CELLS):
                y = gc.apply(name, level, seg, RATE,
                             gc.cell_rng(f"{rid}:{k}", ci))
                acc = out[_base].setdefault(ci, {"windows": 0})
                acc["windows"] += 1
                res0, m0 = gl.decide(y, RATE)
                counts = None
                for tag, vt, vh in (("orig", None, None), ("r", t, None),
                                    ("h", None, h)):
                    if tag == "r" and t is None:
                        continue
                    if tag == "h" and h is None:
                        continue
                    if tag == "orig":
                        res, m2 = res0, m0
                    elif m0 is None:
                        continue
                    else:
                        res, m2 = gl.decide_from(m0, t=vt, h_ms=vh)
                    slot = acc.setdefault(tag, {"kept": 0, "false": 0,
                                                "missed": 0, "owned": 0})
                    if res == "ACCEPTED" and m2 is not None:
                        # One detector run per y, shared by the tags.
                        if counts is None:
                            events = [start + s / 500.0 for s in
                                      qd.detect(m2["out"],
                                                qd.CONFIGS[qd.CHOSEN])]
                            counts = _match_counts(events, refs, start)
                        slot["kept"] += 1
                        slot["false"] += counts[1]
                        slot["missed"] += counts[0]["all"]
                        slot["owned"] += owned_all
    return setname, out


def _merge_cell(store, ci, acc):
    """Add one record's cell accumulator into a per-cell store."""
    slot = store.setdefault(ci, {"windows": 0, "orig": None, "r": None,
                                 "h": None})
    slot["windows"] += acc["windows"]
    for tag in ("orig", "r", "h"):
        if tag in acc:
            cur = slot[tag] or {"kept": 0, "false": 0, "missed": 0,
                                "owned": 0}
            for key, v in acc[tag].items():
                cur[key] += v
            slot[tag] = cur


def _cell_list(store):
    return [{"cell": list(gc.CELLS[ci]), "windows": c["windows"],
             "orig": c["orig"], "r": c["r"], "h": c["h"]}
            for ci, c in sorted(store.items())]


def cmd_challenge(args):
    t = None if args.t == "none" else float(args.t)
    h = None if args.h == "none" else float(args.h)
    try:
        out = _out_path(args.out)
        for s in args.sets:
            if s not in ("d", "e1", "e2"):
                raise VerificationError(f"unknown set {s!r}")
        labels = {}
        for s in args.sets:
            labels.update(_incart_beats(args.data, s))
        raw_of = {"d": args.raw_d, "e1": args.raw_e1, "e2": args.raw_e2}
        tasks = []
        for s in args.sets:
            for n_rec in ic.SET_RECORDS[s]:
                tasks.append((s, ic.rec_id(n_rec), None,
                              Path(raw_of[s]) / f"{ic.rec_id(n_rec)}.f64",
                              labels[ic.rec_id(n_rec)], t, h))
        results = _run_tasks(tasks, challenge_record, args.jobs)
        # cells: all sets summed; per_set: the same split by set.
        cells = {"orig": {}, "new": {}}
        per_set = {s: {"orig": {}, "new": {}} for s in args.sets}
        for s, per in results:
            for base, per_cell in per.items():
                for ci, acc in per_cell.items():
                    _merge_cell(cells[base], ci, acc)
                    _merge_cell(per_set[s][base], ci, acc)
        payload = {"t": t, "h": h, "bases": {
            b: {"cells": _cell_list(cells[b]),
                "by_set": {s: {"cells": _cell_list(per_set[s][b])}
                           for s in args.sets}}
            for b in ("orig", "new")}}
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2
    _atomic_write(out, (json.dumps(payload, sort_keys=True, indent=1)
                        + "\n").encode("utf-8"))
    print(f"bases: {sorted(cells)}")
    return 0


# ---------------------------------------------------------------------------
# limits
# ---------------------------------------------------------------------------

def _load_rows(paths):
    return [json.loads(Path(p).read_text(encoding="utf-8")) for p in paths]


def _newly_kept(rows, t):
    return [r for r in rows if not keep_orig(r) and keep_cand(r, t=t)]


def _newly_refused(rows, h):
    return [r for r in rows if keep_orig(r) and not keep_cand(r, h=h)]


def _owned_sum(rows, key="all"):
    return sum(r["owned"][key] for r in rows)


def _limits_R(e1, e2, ch, t):
    """checks for Q1..Q6. e1/e2: dict snr token -> rows."""
    checks = []

    def add(limit, setname, what, orig, cand, bound, mode, insufficient=False):
        checks.append({"limit": limit, "set": setname, "what": what,
                       "orig": orig, "cand": cand, "bound": bound,
                       "pass": _cmp(cand, orig, bound, mode, insufficient)})

    for snr in ("12", "6"):
        rows = e1[snr]
        o = stats(rows, [keep_orig(r) for r in rows])
        c = stats(rows, [keep_cand(r, t=t) for r in rows])
        few = o["kept"] < 30 or c["kept"] < 30
        for what in ("noisy_kept", "noisy_share"):
            add("Q1", "e1_" + snr, what, o[what], c[what], 0.0, "le",
                insufficient=few)
        add("Q2", "e1_" + snr, "false_per_hour", o["false_per_hour"],
            c["false_per_hour"], 0.0, "le", insufficient=few)
    rows6 = e1["6"]
    refused = sum(1 for r in rows6 if not keep_cand(r, t=t))
    share = _ratio(refused, len(rows6))
    add("Q2", "e1_6", "refused_share", 0.7, share, 0.0, "ge")
    for name, rows in (("e1", e1["none"]), ("e2", e2["none"])):
        o = stats(rows, [keep_orig(r) for r in rows])
        c = stats(rows, [keep_cand(r, t=t) for r in rows])
        few = o["kept"] < 30 or c["kept"] < 30
        ins_v = o["owned_kept"]["V"] < 50
        ins_s = o["owned_kept"]["S"] < 50
        add("Q3", name, "sens", o["sens"], c["sens"], 0.001, "ge",
            insufficient=few)
        add("Q3", name, "sens_V", o["sens_V"], c["sens_V"], 0.005, "ge",
            insufficient=few or ins_v)
        add("Q3", name, "sens_S", o["sens_S"], c["sens_S"], 0.005, "ge",
            insufficient=few or ins_s)
        add("Q3", name, "ppv", o["ppv"], c["ppv"], 0.0005, "ge",
            insufficient=few)
        nk = _newly_kept(rows, t)
        nk_own = _owned_sum(nk)
        nk_miss = sum(r["missed"]["all"] for r in nk)
        nk_false = sum(r["false"] for r in nk)
        add("Q4", name, "missed_pct", 0.05, _ratio(nk_miss, nk_own), 0.0,
            "le", insufficient=len(nk) < 30)
        add("Q4", name, "false_pct", 0.05, _ratio(nk_false, nk_own), 0.0,
            "le", insufficient=len(nk) < 30)
        if name == "e1":
            for snr in ("12", "6"):
                om = stats(e1[snr], [keep_orig(r) for r in e1[snr]])
                nkr = _newly_kept(e1[snr], t)
                fph = _ratio(sum(r["false"] for r in nkr),
                             len(nkr) * 6.0 / 3600.0) if nkr else None
                add("Q4", "e1_" + snr, "newly_kept_false_per_hour",
                    om["false_per_hour"], fph, 0.0, "le",
                    insufficient=len(nkr) < 30)
        add("Q6", name, "found_share", o["found_share"], c["found_share"],
            -0.02, "ge", insufficient=o["kept"] < 30)
        add("Q6", name, "found_V", o["found_V"], c["found_V"],
            -0.03, "ge", insufficient=o["owned_all"]["V"] < 50)
        by_rec = {}
        for r in rows:
            by_rec.setdefault(r["id"], []).append(r)
        for rid in sorted(by_rec):
            rr = by_rec[rid]
            if _owned_sum(rr) < 1:
                continue
            fo = stats(rr, [keep_orig(r) for r in rr])
            fc = stats(rr, [keep_cand(r, t=t) for r in rr])
            add("Q6", rid, "found_share", fo["found_share"], fc["found_share"],
                0.02, "ge", insufficient=len(rr) < 30)
    by_cell = {}
    for entry in ch["bases"]["orig"]["cells"]:
        by_cell[tuple(entry["cell"])] = entry
    new_cell = {tuple(e["cell"]): e for e in ch["bases"]["new"]["cells"]}
    for key, entry in sorted(by_cell.items()):
        # a. base "orig": R keeps no more than the original per cell.
        add("Q5", "challenge", "kept_not_more:" + key[0] + ":" + str(key[1]),
            entry["orig"]["kept"],
            None if entry["r"] is None else entry["r"]["kept"], 0.0, "le")
        # b. base "new": the kept share may grow by at most 0.05.
        ne = new_cell.get(key)
        if ne is None or ne["windows"] < 30:
            sh_c, ins = None, True
        else:
            sh_c = (None if ne["r"] is None else
                    _ratio(ne["r"]["kept"], ne["windows"]))
            ins = False
        sh_o = _ratio(entry["orig"]["kept"], entry["windows"])
        add("Q5", "challenge", "share:" + key[0] + ":" + str(key[1]),
            sh_o, sh_c, 0.05, "le", insufficient=ins)
        # c. gap cells keep nothing, in both bases.
        if key[0] == "gap":
            for bname, be in (("orig", entry), ("new", ne)):
                k = 0 if be is None or be["r"] is None else be["r"]["kept"]
                add("Q5", "challenge",
                    "gap_none_kept:" + bname + ":" + str(key[1]), 0, k, 0.0,
                    "le")
    return checks


def _limits_H(e1, e2, ch, h):
    checks = []

    def add(setname, what, orig, cand, bound, mode, insufficient=False):
        checks.append({"limit": "H1", "set": setname, "what": what,
                       "orig": orig, "cand": cand, "bound": bound,
                       "pass": _cmp(cand, orig, bound, mode, insufficient)})

    for name, rows in (("e1", e1["none"]), ("e2", e2["none"])):
        nr = _newly_refused(rows, h)
        # Over ALL windows of the set, not the kept ones.
        share = _ratio(len(nr), len(rows))
        add(name, "newly_refused_share", 0.005, share, 0.0, "le",
            insufficient=len(rows) < 30)
        add(name, "newly_kept", 0, len([r for r in rows
                                        if not keep_orig(r)
                                        and keep_cand(r, h=h)]), 0.0, "le")
        by_rec = {}
        for r in rows:
            by_rec.setdefault(r["id"], []).append(r)
        for rid in sorted(by_rec):
            rr = by_rec[rid]
            if not any(keep_orig(r) for r in rr):
                continue
            share_r = _ratio(len(_newly_refused(rr, h)), len(rr))
            add(rid, "newly_refused_share", 0.02, share_r, 0.0, "le",
                insufficient=len(rr) < 30)
    for entry in ch["bases"]["orig"]["cells"]:
        key = tuple(entry["cell"])
        if key[0] != "hold" or key[1] * 1000.0 <= h + 50.0:
            continue
        refused = (None if entry["h"] is None else
                   1.0 - _ratio(entry["h"]["kept"], entry["windows"]))
        if entry["windows"] < 30:
            ok = "insufficient"
        else:
            ok = bool(refused is not None and refused >= 0.95 - TOL)
        checks.append({"limit": "H2", "set": "challenge",
                       "what": "hold_refused:" + str(key[1]),
                       "orig": 0.95, "cand": refused, "bound": 0.0,
                       "pass": ok})
    return checks


def _verdict(checks):
    if not checks:
        return False
    vals = [ck["pass"] for ck in checks]
    return any(v is True for v in vals) and all(
        v is True or v == "insufficient" for v in vals)


def _limits_payload(e1, e2, ch, t, h):
    r_checks = _limits_R(e1, e2, ch, t) if t is not None else []
    h_checks = _limits_H(e1, e2, ch, h) if h is not None else []
    limits = {}
    for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6"):
        ck = [c for c in r_checks if c["limit"] == q]
        limits[q] = _verdict(ck) if t is not None else None
    limits["H1"] = _verdict([c for c in h_checks if c["limit"] == "H1"]) \
        if h is not None else None
    limits["H2"] = _verdict([c for c in h_checks if c["limit"] == "H2"]) \
        if h is not None else None
    r_rec = (all(limits[q] is True
                 for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6"))
             if t is not None else False)
    h_rec = (bool(limits["H1"]) and bool(limits["H2"])) \
        if h is not None else False
    return {
        "checks": r_checks + h_checks,
        "limits": limits,
        "R": {"status": ("not chosen" if t is None else
                         "recommended" if r_rec else "not recommended")},
        "H": {"status": ("not chosen" if h is None else
                         "recommended" if h_rec else "not recommended")},
    }


def cmd_limits(args):
    t = None if args.t == "none" else float(args.t)
    h = None if args.h == "none" else float(args.h)
    try:
        out = _out_path(args.out)
        e1 = {snr: _load_rows([p])[0]["rows"]
              for snr, p in zip(("none", "12", "6"), args.e1)}
        e2 = {"none": _load_rows([args.e2])[0]["rows"]}
        ch = json.loads(Path(args.challenge).read_text(encoding="utf-8"))
        payload = _limits_payload(e1, e2, ch, t, h)
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2
    _atomic_write(out, (json.dumps(payload, sort_keys=True, indent=1)
                        + "\n").encode("utf-8"))
    for name in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "H1", "H2"):
        print(f"{name}: {payload['limits'][name]}")
    print(f"R: {payload['R']['status']} H: {payload['H']['status']}")
    return 0


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Window-check candidate scoring, research only")
    sub = parser.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("rows", help="per-window rows of one set at one SNR")
    r.add_argument("--set", required=True, choices=("d", "e1", "e2", "a"))
    r.add_argument("--snr", required=True, choices=("none", "12", "6"))
    r.add_argument("--out", required=True)
    r.add_argument("--jobs", type=int, default=1)
    r.add_argument("--data", default=None, help="INCART .atr folder")
    r.add_argument("--raw", default=None, help="incart_score.py export")
    r.add_argument("--clean", default=None, help="unmixed export (mixes)")
    r.add_argument("--ecg-dir", default=None, help="set a records")
    r.add_argument("--noise-dir", default=None, help="set a noise folder")
    r.set_defaults(func=cmd_rows)

    c = sub.add_parser("choose", help="the choice round on D and A")
    c.add_argument("--d", required=True, nargs=3,
                   metavar=("NONE", "12", "6"))
    c.add_argument("--a", required=True, nargs=3)
    c.add_argument("--out", required=True)
    c.set_defaults(func=cmd_choose)

    ch = sub.add_parser("challenge", help="synthetic challenge bases")
    ch.add_argument("--sets", required=True, nargs="+",
                    choices=("d", "e1", "e2"))
    ch.add_argument("--raw-d", required=True)
    ch.add_argument("--raw-e1", required=True)
    ch.add_argument("--raw-e2", required=True)
    ch.add_argument("--data", required=True)
    ch.add_argument("--t", required=True)
    ch.add_argument("--h", required=True)
    ch.add_argument("--out", required=True)
    ch.add_argument("--jobs", type=int, default=1)
    ch.set_defaults(func=cmd_challenge)

    lm = sub.add_parser("limits", help="the limit tables")
    lm.add_argument("--e1", required=True, nargs=3,
                    metavar=("NONE", "12", "6"))
    lm.add_argument("--e2", required=True)
    lm.add_argument("--challenge", required=True)
    lm.add_argument("--t", required=True)
    lm.add_argument("--h", required=True)
    lm.add_argument("--out", required=True)
    lm.set_defaults(func=cmd_limits)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())