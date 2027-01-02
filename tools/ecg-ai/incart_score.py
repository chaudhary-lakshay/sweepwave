#!/usr/bin/env python3
"""Exporter and scorer for the external validation on INCART, per
docs/ecg-external-validation.md (frozen protocol).

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: export, score, choose, limits (see main). Every refusal:
reason on stderr, exit 2, no output file. Output paths go through
ludb_score._out_path. Only numpy and the standard library.

Constants: RATE = 257, LEN = 462600. Sets d (I01..I08), e1 (I09..I22),
e2 (18 records, first of each patient 12..29). Lead II only. Beat
groups: V = V, E; S = A, a, J, S; the rest as vpc_score.SYMBOL_GROUP.
"""
from __future__ import annotations

import argparse
import json
import math
import re
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import noise_mix
import openecg_desktop as od
import qrs_score as qs
import qrs_refine_score as qr
import vpc_score as vs
from ludb_score import (VerificationError, _out_path, _atomic_write,
                        _read_windows_csv)

RATE = 257
LEN = 462600                    # samples per record, 30 minutes

SET_RECORDS = {
    "d": tuple(range(1, 9)),
    "e1": tuple(range(9, 23)),
    "e2": (25, 27, 29, 33, 35, 38, 40, 42, 44, 47, 49, 51, 54, 57,
           59, 62, 65, 68),
}

PATIENT = {}
for _a, _b, _p in ((1, 2, 1), (3, 5, 2), (6, 7, 3), (8, 8, 4),
                   (9, 11, 5), (12, 14, 6), (15, 15, 7), (16, 17, 8),
                   (18, 19, 9), (20, 22, 10)):
    for _n in range(_a, _b + 1):
        PATIENT[_n] = _p
for _i, _n in enumerate(SET_RECORDS["e2"]):
    PATIENT[_n] = 12 + _i       # 12..29

GROUPS = ("N", "V", "S", "fusion", "paced", "unknown")

# Groups: V = V, E; S = A, a, J, S; the rest as vpc_score.SYMBOL_GROUP.
GROUP_OF = dict(vs.SYMBOL_GROUP)
for _s in "AaJS":
    GROUP_OF[_s] = "S"

NOISE_S = 900                   # seconds of em noise per mixed record
NOISE_PART_OF = {"d": "dev", "e1": "eval"}
MARK_HALF = 13                  # samples around each mark

# choose (document, "One refined candidate"); inclusive, tolerance as
# in qrs_refine_score.
CH_UNMIX_SENS, CH_UNMIX_V_SENS = 0.001, 0.002
CH_NOISE_SENS, CH_NOISE_V_SENS = 0.005, 0.02
CH_REJ_WITHIN = 0.01            # value <= best * 1.01
CH_REJ_BETTER = 0.8             # value <= 0.8 * value(N0)
CH_TIME_N_GROW_MS = 5.0
CH_TIME_WITHIN_MS = 2.0
CH_TIME_BETTER_MS = 5.0
CH_MIN_V = 20
FLOAT_TOL = qr.FLOAT_TOL

REJ_RULES = (0, 7, 8, 9, 10, 11, 12)
TIME_RULES = (0, 5, 6, 7)

# limits (document, Evaluation); inclusive.
B1_LEVEL = 0.990
B2_POOL, B2_REC = 0.950, 0.80
B3_POOL, B3_REC = 0.950, 0.80
B4_POOL, B4_REC = 0.990, 0.950
B5_ALL, B5_V = 0.90, 0.80
B6_N_P95_MS = 25.0
B6_V_MED_MS, B6_V_P95_MS = 20.0, 50.0
MB_PPV_LEVEL, MB_PPV_GAP = 0.90, 0.02
K2_POOL = (0.001, 0.005, 0.005, 0.0005)    # sens, V, S, ppv
K2_REC = (0.005, 0.02, 0.02)               # sens, V, S
K3_POOL = (0.005, 0.02, 0.02)
K4_COVERAGE = 0.005
MIN_GROUP = 20                  # per-record group
MIN_POOLED_GROUP = 50


def rec_file(n):
    return f"I{n:02d}"


def rec_id(n, suffix=None):
    return f"incart{n:02d}" + (f"_{suffix}" if suffix else "")


def label_ns(sample):
    """Time ns = sample * 1_000_000_000 // 257 (floor)."""
    return int(sample) * 1_000_000_000 // RATE


def _ratio(a, b):
    return a / b if b else None


def _null(v):
    return v is None or (isinstance(v, float) and math.isnan(v))


# --- The header and the .dat -----------------------------------------------------

_GAIN_RE = re.compile(r"^([0-9]+(?:\.[0-9]+)?)"
                      r"(?:\((-?[0-9]+)\))?"
                      r"(?:/([A-Za-z]+))?$")


def parse_header(text):
    """First line "NAME 12 257 462600" (more fields may follow), then
    12 signal lines "FILE FORMAT GAIN(BASELINE)/UNITS ADCBITS ADCZERO
    INIT CHECKSUM BLOCK NAME"; # lines ignored. Gain > 0; units, when
    given, mV; exactly one signal named "II". Returns
    {"name", "ii": {...}}."""
    lines = [ln for ln in text.splitlines()
             if ln.strip() and not ln.lstrip().startswith("#")]
    if len(lines) != 13:
        raise VerificationError(f"header has {len(lines)} lines, "
                                "expected 13")
    rec = lines[0].split()
    if len(rec) < 4:
        raise VerificationError(f"bad record line: {lines[0]!r}")
    try:
        name, nsig = rec[0], int(rec[1])
        rate, nsamp = int(rec[2]), int(rec[3])
    except ValueError as exc:
        raise VerificationError(
            f"bad record line fields: {lines[0]!r}") from exc
    if nsig != 12:
        raise VerificationError(f"signal count {nsig} != 12")
    if rate != RATE:
        raise VerificationError(f"rate {rate} != {RATE}")
    if nsamp != LEN:
        raise VerificationError(f"sample count {nsamp} != {LEN}")
    iis = []
    for i, line in enumerate(lines[1:]):
        tokens = line.split()
        if len(tokens) < 9:
            raise VerificationError(f"bad signal line: {line!r}")
        m = _GAIN_RE.match(tokens[2])
        if not m:
            raise VerificationError(f"bad gain field {tokens[2]!r}")
        gain = float(m.group(1))
        baseline = int(m.group(2)) if m.group(2) is not None \
            else int(tokens[4])
        units = m.group(3)
        if units is not None and units != "mV":
            raise VerificationError(
                f"units {units!r} of {tokens[8]} != mV")
        if gain <= 0:
            raise VerificationError(f"gain {gain} of {tokens[8]} "
                                    "is not > 0")
        try:
            int(tokens[1]); int(tokens[3]); int(tokens[4])
            int(tokens[5]); int(tokens[6]); int(tokens[7])
        except ValueError as exc:
            raise VerificationError(
                f"bad signal line fields: {line!r}") from exc
        if tokens[8] == "II":
            iis.append({"index": i, "gain": gain, "baseline": baseline,
                        "first": int(tokens[5]),
                        "checksum": int(tokens[6])})
    if len(iis) != 1:
        raise VerificationError(
            f"expected exactly one signal named II, found {len(iis)}")
    return {"name": name, "ii": iis[0]}


def read_ii_mv(data, ii):
    """The II signal of the .dat bytes in mV; -32768 becomes NaN. The
    byte length is exactly LEN * 24; the first sample equals the
    initial value and the sum of the II samples modulo 65536 equals
    the checksum modulo 65536."""
    if len(data) != LEN * 24:
        raise VerificationError(
            f".dat has {len(data)} bytes, expected {LEN * 24}")
    sig = np.frombuffer(data, dtype="<i2").reshape(LEN, 12)
    counts = np.asarray(sig[:, ii["index"]], dtype=np.int64)
    if int(counts[0]) != ii["first"]:
        raise VerificationError(
            f"first sample {int(counts[0])} != initial value "
            f"{ii['first']}")
    total = int(counts.sum())
    if total % 65536 != ii["checksum"] % 65536:
        raise VerificationError(
            f"checksum: sum modulo 65536 is {total % 65536}, header "
            f"says {ii['checksum'] % 65536}")
    mv = counts.astype(np.float64)
    mv[counts == -32768] = np.nan
    return (mv - ii["baseline"]) / ii["gain"]


# --- export --------------------------------------------------------------------------

def cmd_export(args):
    setname = args.set
    records = SET_RECORDS[setname]
    mixed = args.noise_dir is not None or args.snr is not None
    if (args.noise_dir is None) != (args.snr is None):
        raise VerificationError(
            "--noise-dir and --snr go together or not at all")
    if mixed and setname == "e2":
        raise VerificationError("noise mixing is refused for e2")

    data_dir = Path(args.data)
    names = [f"{rec_file(n)}.{ext}" for n in records
             for ext in (("hea", "dat", "atr") if mixed else
                         ("hea", "dat"))]
    noise_mix.verify_folder_sums(data_dir, names)

    noise = None
    if mixed:
        counts = noise_mix.load_noise(args.noise_dir, "em")["counts"]
        lo = noise_mix.NOISE_FROM_S[NOISE_PART_OF[setname]] * 360
        segment = counts[lo:lo + NOISE_S * 360]
        if segment.size != NOISE_S * 360:
            raise VerificationError("noise segment is shorter than "
                                    "900 s")
        rms = noise_mix.noise_rms(segment)
        noise_rs, nonfinite = od.resample_windowed_sinc(segment, 360,
                                                        RATE)
        want = NOISE_S * RATE
        if noise_rs.size != want or nonfinite or \
                not np.isfinite(noise_rs).all():
            raise VerificationError(
                f"resampled noise has {noise_rs.size} samples "
                f"({nonfinite} non-finite), expected {want} finite")
        noise = noise_rs

    # Everything is computed before anything is written.
    out_blobs, lines, mix_rows = [], [], []
    for n in records:
        rid = rec_id(n, {12: "p12", 6: "p06"}.get(args.snr))
        ii = parse_header((data_dir / f"{rec_file(n)}.hea").read_text(
            encoding="utf-8", errors="replace"))["ii"]
        mv = read_ii_mv((data_dir / f"{rec_file(n)}.dat").read_bytes(),
                        ii)
        if noise is None:
            data = mv
        else:
            values = []
            marks = [s for s, _c in vs.read_labels(
                (data_dir / f"{rec_file(n)}.atr").read_bytes())]
            for s in marks:
                lo_i, hi_i = int(s) - MARK_HALF, int(s) + MARK_HALF
                if lo_i < 0 or hi_i > NOISE_S * RATE - 1:
                    continue
                w = mv[lo_i:hi_i + 1]
                if not np.isfinite(w).all():
                    continue
                values.append(float(w.max() - w.min()))
            if not values:
                raise VerificationError(
                    f"{rid}: no beat mark has mark - 13 .. mark + 13 "
                    "fully inside the resampled range and finite")
            amplitude = noise_mix.trimmed_mean(values)
            gain = noise_mix.gain_for(amplitude, rms, float(args.snr))
            data = mv[:NOISE_S * RATE] + gain * noise
            mix_rows.append(f"{rid},{amplitude!r},{gain!r}")
        out_blobs.append((rid, np.asarray(data, dtype="<f8").tobytes()))
        lines.append(f"{rid} {RATE} {len(data)}")

    out = _out_path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    for rid, blob in out_blobs:
        _atomic_write(out / f"{rid}.f64", blob)
    _atomic_write(out / "manifest.txt",
                  ("\n".join(lines) + "\n").encode("utf-8"))
    if mixed:
        _atomic_write(out / "mix.csv",
                      ("id,amplitude_mv,gain\n"
                       + "\n".join(mix_rows) + "\n").encode("utf-8"))
    print(f"exported records={len(lines)}")
    return 0


# --- score -----------------------------------------------------------------------------

def set_beats(data_dir, setname, snr=None):
    """({id: [(ns, group)]}) of the .atr files, hashes verified; the id
    carries the mix suffix when --snr is given."""
    data_dir = Path(data_dir)
    names = [f"{rec_file(n)}.atr" for n in SET_RECORDS[setname]]
    noise_mix.verify_folder_sums(data_dir, names)
    suffix = {12: "p12", 6: "p06"}.get(snr)
    out = {}
    for n in SET_RECORDS[setname]:
        labels = vs.read_labels(
            (data_dir / f"{rec_file(n)}.atr").read_bytes())
        out[rec_id(n, suffix)] = sorted(
            (label_ns(s), GROUP_OF[vs.CODE_SYMBOL[c]])
            for s, c in labels)
    return out


def set_ids(setname, snr=None):
    suffix = {12: "p12", 6: "p06"}.get(snr)
    return [rec_id(n, suffix) for n in SET_RECORDS[setname]]


def _time_block(errs_ns, centre_ns=None, centred_ns=None):
    """{"n","median_ms","p95_ms","max_ms","centred_median_ms",
    "centred_p95_ms"} of one group's signed errors in ns. Raw values
    come from errs_ns; centred values from errs_ns minus centre_ns or
    from the already-centred centred_ns."""
    out = {"n": len(errs_ns), "median_ms": None, "p95_ms": None,
           "max_ms": None, "centred_median_ms": None,
           "centred_p95_ms": None}
    if errs_ns:
        a = np.asarray(errs_ns, dtype=np.float64)
        out["median_ms"] = float(np.median(a)) / 1e6
        out["p95_ms"] = (qs._p95_nearest_rank([abs(e) for e in errs_ns])
                         / 1e6)
        out["max_ms"] = float(max(abs(e) for e in errs_ns)) / 1e6
        if centre_ns is not None:
            c = a - centre_ns
        elif centred_ns is not None:
            c = np.asarray(centred_ns, dtype=np.float64)
        else:
            c = None
        if c is not None:
            out["centred_median_ms"] = float(np.median(c)) / 1e6
            out["centred_p95_ms"] = (
                qs._p95_nearest_rank([abs(x) for x in c]) / 1e6)
    return out


def _centre_of(errs_ns):
    return float(np.median(np.asarray(errs_ns, dtype=np.float64))) \
        if errs_ns else None


def record_block(rows, stats_s, stats_sv):
    """One per-record dict R. stats_s: score_record with the real
    groups; stats_sv: score_record with S renamed "V" and V renamed
    "other" (only its localization, errors and the owned count of S
    are taken)."""
    accepted = sum(1 for _w, _s, res in rows if res == "ACCEPTED")
    reasons = Counter(res for _w, _s, res in rows if res != "ACCEPTED")
    owned_all = {"all": stats_s["owned_beats_all_windows"]["all"],
                 "V": stats_s["owned_beats_all_windows"]["V"],
                 "S": stats_sv["owned_beats_all_windows"]["V"]}
    methods = {}
    for m in qs.METHODS:
        c = stats_s["methods"][m]["tol150"]
        errs = stats_s["methods"][m]["_errors"]
        errs_s = stats_sv["methods"][m]["_errors"]
        centre = _centre_of(errs["N"])
        beats = {g: c["beats"].get(g, 0) for g in GROUPS}
        found = {g: c["found"].get(g, 0) for g in GROUPS}
        total_b = sum(beats.values())
        total_f = sum(found.values())
        methods[m] = {
            "beats": beats, "found": found,
            "events": c["events"], "right": c["right"],
            "false": c["false"],
            "sensitivity": {"all": _ratio(total_f, total_b),
                            "N": _ratio(found["N"], beats["N"]),
                            "V": _ratio(found["V"], beats["V"]),
                            "S": _ratio(found["S"], beats["S"])},
            "ppv": _ratio(c["right"], c["events"]),
            "false_per_hour": _ratio(c["false"], stats_s["hours"]),
            "coverage": {"all": _ratio(total_f, owned_all["all"]),
                         "V": _ratio(found["V"], owned_all["V"]),
                         "S": _ratio(found["S"], owned_all["S"])},
            "time": {"N": _time_block(errs["N"], centre),
                     "V": _time_block(errs["V"], centre),
                     "S": _time_block(errs_s["V"], centre)},
            "_raw_errors": {"N": errs["N"], "V": errs["V"],
                            "S": errs_s["V"]},
            "_centred_errors": {g: ([] if centre is None else
                                    [x - centre for x in e])
                                for g, e in (("N", errs["N"]),
                                             ("V", errs["V"]),
                                             ("S", errs_s["V"]))}}
    return {
        "windows": {"accepted": accepted,
                    "refused": len(rows) - accepted,
                    "reasons": dict(reasons)},
        "hours": stats_s["hours"],
        "owned_all": owned_all,
        "comparison": stats_s["comparison"],
        "methods": methods,
    }


def _pool_block(recs):
    """One pool P from the per-record dicts (all counts from the stored
    per-record blocks; raw and centred errors are joined per record:
    centred errors were centred per record before joining)."""
    hours = sum(r["hours"] for r in recs)
    owned_all = {g: sum(r["owned_all"][g] for r in recs)
                 for g in ("all", "V", "S")}
    windows = {"accepted": sum(r["windows"]["accepted"] for r in recs),
               "refused": sum(r["windows"]["refused"] for r in recs)}
    pool = {"records": len(recs),
            "patients": sorted({r["patient"] for r in recs}),
            "windows": windows, "hours": hours, "owned_all": owned_all,
            "comparison": qs._pool_comparison(recs), "methods": {}}
    for m in qs.METHODS:
        beats, found = Counter(), Counter()
        n_events = n_right = n_false = 0
        errs_raw = {"N": [], "V": [], "S": []}
        errs_cent = {"N": [], "V": [], "S": []}
        for r in recs:
            b = r["methods"][m]
            beats.update(b["beats"])
            found.update(b["found"])
            n_events += b["events"]
            n_right += b["right"]
            n_false += b["false"]
            for g in errs_raw:
                errs_raw[g].extend(b["_raw_errors"][g])
                errs_cent[g].extend(b["_centred_errors"][g])
        total_b = sum(beats.values())
        pool["methods"][m] = {
            "beats": {g: beats.get(g, 0) for g in GROUPS},
            "found": {g: found.get(g, 0) for g in GROUPS},
            "events": n_events, "right": n_right, "false": n_false,
            "sensitivity": {"all": _ratio(sum(found.values()), total_b),
                            "N": _ratio(found["N"], beats["N"]),
                            "V": _ratio(found["V"], beats["V"]),
                            "S": _ratio(found["S"], beats["S"])},
            "ppv": _ratio(n_right, n_events),
            "false_per_hour": _ratio(n_false, hours),
            "coverage": {"all": _ratio(sum(found.values()),
                                       owned_all["all"]),
                         "V": _ratio(found["V"], owned_all["V"]),
                         "S": _ratio(found["S"], owned_all["S"])},
            "time": {g: _time_block(errs_raw[g],
                                    centred_ns=errs_cent[g])
                     for g in ("N", "V", "S")}}
    return pool


def _patient_ci(recs, m, kind):
    """95% interval of sensitivity or ppv resampling PATIENTS: numpy
    default_rng(17), 1000 draws of len(patients) patients with
    replacement from the ascending patient list, all records of a drawn
    patient; percentiles 2.5 and 97.5. Draws with denominator 0 are
    skipped."""
    patients = sorted({r["patient"] for r in recs})
    by_patient = {p: [r for r in recs if r["patient"] == p]
                  for p in patients}
    rng = np.random.default_rng(17)
    vals = []
    for _ in range(1000):
        pick = rng.integers(0, len(patients), len(patients))
        beats = found = n_events = n_right = 0
        for i in pick:
            for r in by_patient[patients[i]]:
                b = r["methods"][m]
                beats += sum(b["beats"].values())
                found += sum(b["found"].values())
                n_events += b["events"]
                n_right += b["right"]
        den, num = (beats, found) if kind == "sensitivity" \
            else (n_events, n_right)
        if den == 0:
            continue
        vals.append(num / den)
    if not vals:
        return [None, None]
    lo, hi = np.percentile(vals, [2.5, 97.5])
    return [float(lo), float(hi)]


def cmd_score(args):
    setname = args.set
    prepared = Path(args.prepared)
    events_path = Path(args.events)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    events_by = qs.read_events_csv(events_path)
    beats_by_id = set_beats(args.data, setname, args.snr)
    ids_in = list(dict.fromkeys(r for r, _w, _s, _res in win_rows))
    qs.check_ids(ids_in, set_ids(setname, args.snr))
    if set(ids_in) != set(beats_by_id):
        raise VerificationError("beats and windows.csv ids differ")
    qs.validate_event_rows(win_rows, events_by)

    blocks = {}
    for rid in ids_in:
        n = int(rid[6:8])
        rows = sorted([(w, s, res) for r, w, s, res in win_rows
                       if r == rid])
        n_acc = sum(1 for _w, _s, res in rows if res == "ACCEPTED")
        cls_bytes = qs.read_cls(Path(args.classes), rid, n_acc)
        beats = beats_by_id[rid]
        det_by_idx = {w: events_by.get((rid, w), [])
                      for w, _s, res in rows if res == "ACCEPTED"}
        stats_s = qs.score_record(rid, rows, det_by_idx, cls_bytes, beats)
        beats_sv = [(ns, "V" if g == "S" else "other" if g == "V"
                     else g) for ns, g in beats]
        stats_sv = qs.score_record(rid, rows, det_by_idx, cls_bytes,
                                   beats_sv)
        R = record_block(rows, stats_s, stats_sv)
        R["record"] = n
        R["patient"] = PATIENT[n]
        blocks[rid] = R

    recs = [blocks[r] for r in ids_in]
    pools = {"all": _pool_block(recs)}
    for p in sorted({r["patient"] for r in recs}):
        pools[f"patient{p}"] = _pool_block(
            [r for r in recs if r["patient"] == p])
    pools["all"]["ci95"] = {
        m: {"sensitivity": _patient_ci(recs, m, "sensitivity"),
            "ppv": _patient_ci(recs, m, "ppv")}
        for m in qs.METHODS}

    for rid in ids_in:                    # error lists are internal
        for m in qs.METHODS:
            blocks[rid]["methods"][m].pop("_raw_errors", None)
            blocks[rid]["methods"][m].pop("_centred_errors", None)
    report = {"tool": "incart_score.py", "set": setname, "snr": args.snr,
              "sha256": {"events": od.sha256_file(events_path),
                         "windows_csv": od.sha256_file(
                             prepared / "windows.csv")},
              "per_record": blocks, "pools": pools}
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for m in qs.METHODS:
        q = pools["all"]["methods"][m]
        print(f"all {m}: sens={q['sensitivity']['all']} ppv={q['ppv']} "
              f"false_per_hour={q['false_per_hour']} "
              f"beats={sum(q['beats'].values())} "
              f"found={sum(q['found'].values())}")
    return 0


# --- choose ------------------------------------------------------------------------------

def _load_json(path):
    p = Path(path)
    if not p.is_file():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def _a_metrics(rep, groups):
    """[sens per group..., false, hours] of an A file (the output of
    qrs_refine_score.py, pools.all.detector with its own hours), or
    None when not readable."""
    if rep is None:
        return None
    try:
        d = rep["pools"]["all"]["detector"]
        return [d["sensitivity"].get(g) for g in groups] + \
            [d["false"], d["hours"]]
    except (KeyError, TypeError):
        return None


def _d_metrics(rep, groups):
    """The same tuple of a D file of this program (pools.all.methods.
    detector and pools.all.hours), or None when not readable."""
    if rep is None:
        return None
    try:
        d = rep["pools"]["all"]["methods"]["detector"]
        return [d["sensitivity"].get(g) for g in groups] + \
            [d["false"], rep["pools"]["all"]["hours"]]
    except (KeyError, TypeError):
        return None


def _sens_drops(orig, cand, groups, limits, tag=""):
    """Broken-condition texts for pooled sensitivity drops. orig and
    cand: the sensitivity of each group in the order of groups. A
    group null in original and candidate alike does not block."""
    broken = []
    if orig is None or cand is None:
        return ["missing file" + tag]
    for g, lim, a, b in zip(groups, limits, orig, cand):
        if _null(a) and _null(b):
            continue
        if _null(a) or _null(b):
            broken.append(f"group {g} sensitivity missing{tag}")
            continue
        if a - b > lim + FLOAT_TOL:
            broken.append(f"group {g} sensitivity falls {a - b:.6f} "
                          f"> {lim}{tag}")
    return broken


def choose_rejection(d_a, d_d):
    """(rows, chosen). A checks the groups all and V, D all, V and S."""
    A_G, D_G = ("all", "V"), ("all", "V", "S")
    orig = {("a", "none"): _a_metrics(
                _load_json(d_a / "a_none_N0T0.json"), A_G),
            ("a", "p12"): _a_metrics(
                _load_json(d_a / "a_em_p12_N0T0.json"), A_G),
            ("a", "p06"): _a_metrics(
                _load_json(d_a / "a_em_p06_N0T0.json"), A_G),
            ("d", "none"): _d_metrics(
                _load_json(d_d / "d_none_N0T0.json"), D_G),
            ("d", "p12"): _d_metrics(
                _load_json(d_d / "d_p12_N0T0.json"), D_G),
            ("d", "p06"): _d_metrics(
                _load_json(d_d / "d_p06_N0T0.json"), D_G)}
    rows, values, allowed = [], [], []
    for k in REJ_RULES:
        cur = {
            ("a", "none"): _a_metrics(
                _load_json(d_a / f"a_none_N{k}T0.json"), A_G),
            ("a", "p12"): _a_metrics(
                _load_json(d_a / f"a_em_p12_N{k}T0.json"), A_G),
            ("a", "p06"): _a_metrics(
                _load_json(d_a / f"a_em_p06_N{k}T0.json"), A_G),
            ("d", "none"): _d_metrics(
                _load_json(d_d / f"d_none_N{k}T0.json"), D_G),
            ("d", "p12"): _d_metrics(
                _load_json(d_d / f"d_p12_N{k}T0.json"), D_G),
            ("d", "p06"): _d_metrics(
                _load_json(d_d / f"d_p06_N{k}T0.json"), D_G),
        }
        broken = []
        if any(v is None for v in cur.values()):
            broken.append("missing file")
        value = None
        num = den = 0.0
        for key in (("a", "p12"), ("a", "p06"), ("d", "p12"), ("d", "p06")):
            m = cur[key]
            if m is None or _null(m[-2]) or _null(m[-1]):
                broken.append(f"missing value {key[0]}_{key[1]}")
                continue
            num += m[-2]
            den += m[-1]
        if not broken:
            value = (num / den) if den else None
            if value is None:
                broken.append("missing value")
        if k != 0 and not broken:
            broken += _sens_drops(orig[("a", "none")],
                                  cur[("a", "none")], A_G,
                                  (CH_UNMIX_SENS, CH_UNMIX_V_SENS), " A")
            broken += _sens_drops(orig[("d", "none")],
                                  cur[("d", "none")], D_G,
                                  (CH_UNMIX_SENS, CH_UNMIX_V_SENS,
                                   CH_UNMIX_V_SENS), " D")
            for tag in ("p12", "p06"):
                broken += _sens_drops(orig[("a", tag)], cur[("a", tag)],
                                      A_G,
                                      (CH_NOISE_SENS, CH_NOISE_V_SENS),
                                      f" A {tag}")
                broken += _sens_drops(orig[("d", tag)], cur[("d", tag)],
                                      D_G,
                                      (CH_NOISE_SENS, CH_NOISE_V_SENS,
                                       CH_NOISE_V_SENS), f" D {tag}")
        rows.append((f"N{k}", value, broken))
        values.append(value)
        allowed.append(k == 0 or not broken)

    names = [r[0] for r in rows]
    base0 = values[0]
    chosen = "N0"
    best = min((v for v, ok in zip(values, allowed)
                if ok and v is not None), default=None)
    if best is not None:
        for name, v, ok in zip(names, values, allowed):
            if ok and v is not None and name != "N0" \
                    and v <= best * (1 + CH_REJ_WITHIN):
                if base0 is not None and v <= base0 * CH_REJ_BETTER \
                        + FLOAT_TOL:
                    chosen = name
                break
    return rows, chosen


def _n_p95_per_record(rep, side):
    """{record: raw N P95 in ms, None when the record has no N error}
    or None when the file is not readable. A: localization.N
    .p95_abs_ns; D: time.N.p95_ms."""
    if rep is None:
        return None
    out = {}
    try:
        for rid, r in rep["per_record"].items():
            det = r["methods"]["detector"]
            if side == "a":
                ns = det["localization"]["N"]["p95_abs_ns"]
                out[r.get("record", rid)] = \
                    None if ns is None else ns / 1e6
            else:
                out[r.get("record", rid)] = \
                    det["time"]["N"]["p95_ms"]
    except (KeyError, TypeError):
        return None
    return out


def _worst_v(rep, side):
    """Worst-record V P95 in ms over records with at least 20 counted
    V beats. A: raw p95_abs_ns of the A layout; D: centred_p95_ms of
    the own layout. None when no record qualifies or a qualifying
    record has no value."""
    if rep is None:
        return None
    try:
        vals = []
        for r in rep["per_record"].values():
            det = r["methods"]["detector"]
            beats = det["tol150"]["beats"] if side == "a" \
                else det["beats"]
            if beats.get("V", 0) < CH_MIN_V:
                continue
            if side == "a":
                v = det["localization"]["V"]["p95_abs_ns"]
                v = None if v is None else v / 1e6
            else:
                v = det["time"]["V"]["centred_p95_ms"]
            if v is None:
                return None
            vals.append(float(v))
    except (KeyError, TypeError):
        return None
    if not vals:
        return None
    return max(vals)


def choose_time(d_a, d_d):
    """(rows, chosen). Conditions on A (all, V) and D (all, V, S)."""
    A_G, D_G = ("all", "V"), ("all", "V", "S")
    orig_a = _load_json(d_a / "a_none_N0T0.json")
    orig_d = _load_json(d_d / "d_none_N0T0.json")
    s_a0, s_d0 = _a_metrics(orig_a, A_G), _d_metrics(orig_d, D_G)
    o_na, o_nd = _n_p95_per_record(orig_a, "a"), \
        _n_p95_per_record(orig_d, "d")
    o_vd = _worst_v(orig_d, "d")
    rows, values, allowed = [], [], []
    for t in TIME_RULES:
        broken = []
        rep_a = _load_json(d_a / f"a_none_N0T{t}.json")
        rep_d = _load_json(d_d / f"d_none_N0T{t}.json")
        if rep_a is None or rep_d is None:
            broken.append("missing file")
        s_a, s_d = _a_metrics(rep_a, A_G), _d_metrics(rep_d, D_G)
        if t != 0:
            if s_a0 is not None and s_a is not None:
                broken += _sens_drops(s_a0, s_a, A_G,
                                      (CH_UNMIX_SENS, CH_UNMIX_V_SENS),
                                      " A")
            else:
                broken.append("missing A pool")
            if s_d0 is not None and s_d is not None:
                broken += _sens_drops(s_d0, s_d, D_G,
                                      (CH_UNMIX_SENS, CH_UNMIX_V_SENS,
                                       CH_UNMIX_V_SENS), " D")
            elif rep_d is None or s_d is None:
                broken.append("missing D pool")
            # The raw N P95 grows by at most 5 ms in no record, on A
            # and on D alike; a record without N errors in both files
            # does not block.
            for side, o_n, c_rep, tag in (("a", o_na, rep_a, " A"),
                                          ("d", o_nd, rep_d, " D")):
                if o_n is None:
                    broken.append(f"missing original{tag}")
                    continue
                c_n = _n_p95_per_record(c_rep, side)
                if c_n is None:
                    broken.append(f"missing N P95{tag}")
                    continue
                for rid in sorted(o_n):
                    a, b = c_n.get(rid), o_n[rid]
                    if _null(a) and _null(b):
                        continue
                    if _null(a) or _null(b):
                        broken.append(f"record {rid}: N P95 missing{tag}")
                    elif a - b > CH_TIME_N_GROW_MS + FLOAT_TOL:
                        broken.append(f"record {rid}: N P95 grows "
                                      f"{a - b:.3f} ms > "
                                      f"{CH_TIME_N_GROW_MS}{tag}")
            # On D the worst-record V P95, centred, grows by at most
            # 5 ms; when no D record has 20 V beats this does not block.
            if o_vd is not None:
                c_vd = _worst_v(rep_d, "d")
                if c_vd is None:
                    broken.append("missing worst V P95 on D")
                elif c_vd - o_vd > CH_TIME_N_GROW_MS + FLOAT_TOL:
                    broken.append(f"worst V P95 on D grows "
                                  f"{c_vd - o_vd:.3f} ms > "
                                  f"{CH_TIME_N_GROW_MS}")
        value = _worst_v(rep_a, "a")
        if rep_a is not None and value is None and t != 0:
            broken.append("missing value")
        rows.append((f"T{t}", value, broken))
        values.append(value)
        allowed.append(t == 0 or not broken)

    names = [r[0] for r in rows]
    base0 = values[0]
    chosen = "T0"
    best = min((v for v, ok in zip(values, allowed)
                if ok and v is not None), default=None)
    if best is not None:
        for name, v, ok in zip(names, values, allowed):
            if ok and v is not None and name != "T0" \
                    and v <= best + CH_TIME_WITHIN_MS:
                if base0 is not None and v <= base0 - CH_TIME_BETTER_MS \
                        + FLOAT_TOL:
                    chosen = name
                break
    return rows, chosen


def cmd_choose(args):
    d_a, d_d = Path(args.a), Path(args.d)
    rows, chosen = choose_rejection(d_a, d_d)
    for name, value, broken in rows:
        if broken:
            print(f"{name}: value={value!r} broken: {'; '.join(broken)}")
        else:
            print(f"{name}: value={value!r} allowed")
    print(f"chosen rejection={chosen}")
    rows, chosen = choose_time(d_a, d_d)
    for name, value, broken in rows:
        if broken:
            print(f"{name}: value={value!r} broken: {'; '.join(broken)}")
        else:
            print(f"{name}: value={value!r} allowed")
    print(f"chosen time={chosen}")
    return 0


# --- limits --------------------------------------------------------------------------------

LIM_SETS = ("e1_none", "e1_p12", "e1_p06", "e2_none")


def _lim_pool(rep, method="detector"):
    """The pool of this program's own layout: pools.all.methods.<m>."""
    if rep is None:
        return None
    try:
        return rep["pools"]["all"]["methods"][method]
    except (KeyError, TypeError):
        return None


def _lim_recs(rep):
    if rep is None:
        return {}
    return rep.get("per_record") or {}


class _Row:
    """Accumulates one limit row: failing, insufficient and the judged
    verdict. pass is null only when nothing could be judged."""

    def __init__(self, limit, setname, value=None):
        self.limit, self.set, self.value = limit, setname, value
        self.failing, self.insufficient = [], []
        self.ok = None

    def judge(self, cond):
        self.ok = bool(cond) if self.ok is None else self.ok and bool(cond)

    def check(self, cond, record, what, value, **extra):
        """One judged comparison; when cond is false the entry goes to
        failing."""
        self.judge(cond)
        if not cond:
            self.failing.append({"record": record, "what": what,
                                 "value": value, **extra})

    def miss(self, record, what, value=None):
        """A missing value that is not "insufficient": fail."""
        self.failing.append({"record": record, "what": what,
                             "value": value})
        self.judge(False)

    def short(self, record, what, value=None):
        self.insufficient.append({"record": record, "what": what,
                                  "value": value})

    def row(self):
        return {"limit": self.limit, "set": self.set,
                "pass": False if self.failing else
                (self.ok if self.ok is not None else None),
                "value": self.value, "failing": self.failing,
                "insufficient": self.insufficient}


def _rec_counts(rec, m="detector"):
    """The own layout keeps beats, found, events, right and false
    directly under methods.<m>."""
    try:
        return rec["methods"][m]
    except (KeyError, TypeError):
        return None


def _rec_beats(rec, g=None, m="detector"):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    return sum(c["beats"].values()) if g is None \
        else c["beats"].get(g, 0)


def _rec_sens(rec, g=None, m="detector"):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    b = sum(c["beats"].values()) if g is None else c["beats"].get(g, 0)
    f = sum(c["found"].values()) if g is None else c["found"].get(g, 0)
    return _ratio(f, b)


def _rec_ppv(rec, m="detector"):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    return _ratio(c["right"], c["events"])


def _rec_time(rec, g, key, m="detector"):
    try:
        return rec["methods"][m]["time"][g][key]
    except (KeyError, TypeError):
        return None


def _get(pool, top, g=None):
    if pool is None:
        return None
    if top == "ppv":
        return pool.get("ppv")
    return (pool.get("sensitivity") or {}).get(g)


def _sha(rep, key):
    return (rep.get("sha256") or {}).get(key) if rep else None


def _b1_rows(files, method):
    rows = []
    for setname in ("e1_none", "e2_none"):
        rep = files.get(setname)
        pool = _lim_pool(rep, method)
        value = {"sensitivity": _get(pool, "sensitivity", "all"),
                 "ppv": _get(pool, "ppv")}
        row = _Row("B1", setname, value)
        if rep is None:
            row.miss(None, "missing file")
        else:
            s = value["sensitivity"]
            if _null(s):
                row.miss(None, "pooled sensitivity")
            else:
                row.check(qr._at_least(s, B1_LEVEL), None,
                          "pooled sensitivity", s)
        rows.append(row.row())
    return rows


def _b23_rows(files, method):
    """B2 (V) and B3 (S): sensitivity at least the pooled level and at
    least the record level in every record; pooled V or S below 50 is
    insufficient, a record V or S below 20 is insufficient."""
    rows = []
    for limit, g, pool_level, rec_level in (("B2", "V", B2_POOL, B2_REC),
                                            ("B3", "S", B3_POOL, B3_REC)):
        for setname in ("e1_none", "e2_none"):
            rep = files.get(setname)
            pool = _lim_pool(rep, method)
            pv = _get(pool, "sensitivity", g)
            pb = (pool or {}).get("beats", {}).get(g, 0)
            value = {"pooled": pv}
            row = _Row(limit, setname, value)
            if rep is None:
                row.miss(None, "missing file")
                rows.append(row.row())
                continue
            if _null(pv):
                row.miss(None, f"pooled {g} sensitivity")
            elif pb < MIN_POOLED_GROUP:
                row.short(None, f"pooled {g} beats", pb)
            else:
                row.check(qr._at_least(pv, pool_level), None,
                          f"pooled {g} sensitivity", pv)
            for rid, rec in sorted(_lim_recs(rep).items()):
                nb, s = _rec_beats(rec, g, method), \
                    _rec_sens(rec, g, method)
                if nb is None:
                    row.miss(rid, f"{g} beats")
                elif nb < MIN_GROUP:
                    row.short(rid, f"{g} beats", nb)
                elif _null(s):
                    row.miss(rid, "sensitivity")
                else:
                    row.check(qr._at_least(s, rec_level), rid,
                              "sensitivity", s)
            rows.append(row.row())
    return rows


def _b4_rows(files, method):
    rows = []
    for setname in ("e1_none", "e2_none"):
        rep = files.get(setname)
        pool = _lim_pool(rep, method)
        pv = _get(pool, "ppv")
        row = _Row("B4", setname, {"pooled_ppv": pv})
        if rep is None:
            row.miss(None, "missing file")
            rows.append(row.row())
            continue
        if _null(pv):
            row.miss(None, "pooled ppv")
        else:
            row.check(qr._at_least(pv, B4_POOL), None, "pooled ppv", pv)
        for rid, rec in sorted(_lim_recs(rep).items()):
            p = _rec_ppv(rec, method)
            if _null(p):
                row.miss(rid, "ppv")
            else:
                row.check(qr._at_least(p, B4_REC), rid, "ppv", p)
        rows.append(row.row())
    return rows


def _b5_rows(files, method):
    rows = []
    for setname in ("e1_none", "e2_none"):
        rep = files.get(setname)
        pool = _lim_pool(rep, method)
        cov = (pool or {}).get("coverage") or {}
        row = _Row("B5", setname, {"all": cov.get("all"),
                                   "V": cov.get("V")})
        if rep is None:
            row.miss(None, "missing file")
            rows.append(row.row())
            continue
        for g, level in (("all", B5_ALL), ("V", B5_V)):
            v = row.value[g]
            if _null(v):
                row.miss(None, f"coverage {g}")
            else:
                row.check(qr._at_least(v, level), None, f"coverage {g}", v)
        rows.append(row.row())
    return rows


def _b6_one(rep, method):
    """B6 on one report: centred time, every record: N P95 at most
    25 ms; V median within 20 ms and V P95 at most 50 ms. A record
    N or V below 20 counted beats is insufficient."""
    row = _Row("B6", None, None)
    if rep is None:
        row.miss(None, "missing file")
        return row
    for rid, rec in sorted(_lim_recs(rep).items()):
        nb, vb = _rec_beats(rec, "N", method), _rec_beats(rec, "V", method)
        np95 = _rec_time(rec, "N", "centred_p95_ms", method)
        vmed = _rec_time(rec, "V", "centred_median_ms", method)
        vp95 = _rec_time(rec, "V", "centred_p95_ms", method)
        if nb is None:
            row.miss(rid, "N beats")
        elif nb < MIN_GROUP:
            row.short(rid, "N beats", nb)
        elif _null(np95):
            row.miss(rid, "N P95 ms")
        else:
            row.check(qr._at_most(np95, B6_N_P95_MS), rid, "N P95 ms",
                      np95)
        if vb is None:
            row.miss(rid, "V beats")
        elif vb < MIN_GROUP:
            row.short(rid, "V beats", vb)
        else:
            row.check(not _null(vmed)
                      and abs(vmed) <= B6_V_MED_MS + FLOAT_TOL,
                      rid, "V centred median ms", vmed)
            if _null(vp95):
                row.miss(rid, "V P95 ms")
            else:
                row.check(qr._at_most(vp95, B6_V_P95_MS), rid,
                          "V P95 ms", vp95)
    return row


def _b6_rows(files, method):
    rows = []
    for setname in ("e1_none", "e2_none"):
        row = _b6_one(files.get(setname), method)
        row.set = setname
        rows.append(row.row())
    return rows


def _b78_one(setname, rep, method):
    """B7 (false per hour not above the model) and B8 (PPV in every
    record at least 0.90 and at most 0.02 below the model)."""
    rows = []
    pool = _lim_pool(rep, method)
    mpool = _lim_pool(rep, "merged")
    dfph = pool.get("false_per_hour") if pool else None
    mfph = mpool.get("false_per_hour") if mpool else None
    row = _Row("B7", setname, {"detector": dfph, "merged": mfph})
    if rep is None:
        row.miss(None, "missing file")
    elif _null(dfph) or _null(mfph):
        row.miss(None, "false per hour")
    else:
        row.check(dfph <= mfph + FLOAT_TOL, None, "false per hour", dfph,
                  model=mfph)
    rows.append(row.row())

    if setname == "e1_p12":
        row = _Row("B8", setname, None)
        if rep is None:
            row.miss(None, "missing file")
        for rid, rec in sorted(_lim_recs(rep or {}).items()):
            pd, pm = _rec_ppv(rec, method), _rec_ppv(rec, "merged")
            if _null(pd) or _null(pm):
                row.miss(rid, "ppv", pd)
            else:
                row.check(qr._at_least(pd, MB_PPV_LEVEL)
                          and pd >= pm - MB_PPV_GAP - FLOAT_TOL,
                          rid, "ppv", pd, model_ppv=pm)
        rows.append(row.row())
    return rows


def b_rows(files, method="detector"):
    """B1..B8 on the "orig" files; B7 and B8 compare against "merged"
    of the same file."""
    rows = _b1_rows(files, method)
    rows += _b23_rows(files, method)
    rows += _b4_rows(files, method)
    rows += _b5_rows(files, method)
    rows += _b6_rows(files, method)
    for setname in ("e1_p12", "e1_p06"):
        rows += _b78_one(setname, files.get(setname), method)
    return rows


def _diff_pool_row(limit, setname, entry, method, pooled_checks,
                   missing_ok=False):
    """K2/K3 shape: pooled drops of a list of (getter, limit) pairs."""
    po = _lim_pool(entry.get("orig"), method)
    pc = _lim_pool(entry.get("cand"), method)
    row = _Row(limit, setname,
               [{"top": t, "group": g, "orig": _get(po, t, g),
                 "cand": _get(pc, t, g)} for t, g, _ in pooled_checks])
    if entry.get("cand") is None:
        row.miss(None, "missing cand file")
    elif po is None or pc is None:
        row.miss(None, "missing pool")
    else:
        for top, g, lim in pooled_checks:
            a, b = _get(po, top, g), _get(pc, top, g)
            if g in ("V", "S") and (po.get("beats") or {}).get(g, 0) \
                    < MIN_POOLED_GROUP:
                row.short(None, f"pooled {g} beats",
                          (po.get("beats") or {}).get(g))
                continue
            if g is not None and _null(a) and _null(b):
                continue
            row.check(qr._diff_ok(a, b, lim), None,
                      f"{top} {g or ''} drop".strip(),
                      None if _null(a) or _null(b) else a - b)
    return row


def k_rows(files, method, rejection, time):
    """K1..K5. files: {setname: {"orig": rep, "cand": rep or None}}."""
    rows = []
    if rejection:
        for setname in ("e1_p12", "e1_p06"):
            entry = files[setname]
            sub = _b78_one(setname, entry.get("cand"), method)
            row = _Row("K1", setname,
                       {"B7": sub[0]["value"] if sub else None,
                        "B8": (sub[1]["value"] if len(sub) > 1 else "n/a")})
            if entry.get("cand") is None:
                row.miss(None, "missing cand file")
            else:
                for r in sub:
                    row.failing += r["failing"]
                    row.insufficient += r["insufficient"]
                    if r["pass"] is False:
                        row.judge(False)
                    elif r["pass"] is True:
                        row.judge(True)
            rows.append(row.row())

    for setname in ("e1_none", "e2_none"):
        row = _diff_pool_row(
            "K2", setname, files[setname], method,
            [("sensitivity", "all", K2_POOL[0]),
             ("sensitivity", "V", K2_POOL[1]),
             ("sensitivity", "S", K2_POOL[2]), ("ppv", None, K2_POOL[3])])
        entry = files[setname]
        ro, rc = _lim_recs(entry.get("orig")), \
            _lim_recs(entry.get("cand"))
        for rid in sorted(ro):
            rec_o, rec_c = ro[rid], rc.get(rid)
            for g, lim in ((None, K2_REC[0]), ("V", K2_REC[1]),
                           ("S", K2_REC[2])):
                nb = _rec_beats(rec_o, g, method)
                if g is not None and (nb is None or nb < MIN_GROUP):
                    if not (nb is None and rec_c is None):
                        row.short(rid, f"{g} beats", nb)
                    continue
                a = _rec_sens(rec_o, g, method)
                b = _rec_sens(rec_c, g, method) if rec_c is not None \
                    else None
                if rec_c is None:
                    row.miss(rid, "missing cand record")
                    continue
                row.check(qr._diff_ok(a, b, lim), rid,
                          f"{g or 'all'} sensitivity drop",
                          None if _null(a) or _null(b) else a - b)
        rows.append(row.row())

    for setname in ("e1_p12", "e1_p06"):
        rows.append(_diff_pool_row(
            "K3", setname, files[setname], method,
            [("sensitivity", "all", K3_POOL[0]),
             ("sensitivity", "V", K3_POOL[1]),
             ("sensitivity", "S", K3_POOL[2])]).row())

    for setname in ("e1_none", "e2_none"):
        entry = files[setname]
        ro, rc = entry.get("orig"), entry.get("cand")
        po, pc = _lim_pool(ro, method), _lim_pool(rc, method)
        row = _Row("K4", setname,
                   {"orig": (po or {}).get("coverage"),
                    "cand": (pc or {}).get("coverage")})
        if rc is None:
            row.miss(None, "missing cand file")
        elif po is None or pc is None:
            row.miss(None, "missing pool")
        else:
            row.check(_sha(ro, "windows_csv") == _sha(rc, "windows_csv"),
                      None, "windows_csv hash", None)
            for g in ("all", "V"):
                a = (po.get("coverage") or {}).get(g)
                b = (pc.get("coverage") or {}).get(g)
                row.check(qr._diff_ok(a, b, K4_COVERAGE), None,
                          f"coverage {g} drop",
                          None if _null(a) or _null(b) else a - b)
        rows.append(row.row())

    if time:
        for setname in ("e1_none", "e2_none"):
            entry = files[setname]
            rc = entry.get("cand")
            row = _b6_one(rc, method)
            row.limit, row.set = "K5", setname
            if rc is None:
                row.miss(None, "missing cand file")
            ro_recs, rc_recs = _lim_recs(entry.get("orig")), \
                _lim_recs(rc)
            for rid in sorted(ro_recs):
                a = _rec_time(ro_recs[rid], "N", "centred_p95_ms", method)
                rec_c = rc_recs.get(rid)
                b = _rec_time(rec_c, "N", "centred_p95_ms", method) \
                    if rec_c is not None else None
                if _null(a):
                    continue
                if b is None:
                    row.miss(rid, "N P95 missing in cand")
                else:
                    row.check(b - a <= 5.0 + FLOAT_TOL, rid,
                              "N P95 grows ms", b - a)
            rows.append(row.row())
    return rows


def cmd_limits(args):
    d = Path(args.dir)
    rejection = args.rejection == "yes"
    time = args.time == "yes"
    files = {}
    for name in LIM_SETS:
        po = d / f"{name}_orig.json"
        if not po.is_file():
            raise VerificationError(f"missing {po}")
        entry = {"orig": json.loads(po.read_text(encoding="utf-8"))}
        if rejection or time:
            pc = d / f"{name}_cand.json"
            entry["cand"] = (json.loads(pc.read_text(encoding="utf-8"))
                             if pc.is_file() else None)
        files[name] = entry

    rows = b_rows({name: files[name]["orig"] for name in LIM_SETS})
    kr = k_rows(files, "detector", rejection, time) \
        if (rejection or time) else []
    if rejection or time:
        adopted = "yes" if all(
            r["pass"] is not False
            and (r["pass"] is not None or r["insufficient"])
            for r in kr) else "no"
    else:
        adopted = "not_run"
    report = {"limits": rows + kr, "adopted": adopted}
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for r in report["limits"]:
        print(f"{r['limit']} {r['set']}: pass={r['pass']} "
              f"value={r['value']}")
    print(f"adopted={adopted}")
    return 0


# --- main ---------------------------------------------------------------------------------

def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    ex = sub.add_parser("export", help="export lead II of a set as f64, "
                                      "optionally mixed with em")
    ex.add_argument("--data", required=True)
    ex.add_argument("--set", required=True, choices=("d", "e1", "e2"))
    ex.add_argument("--out", required=True)
    ex.add_argument("--noise-dir")
    ex.add_argument("--snr", type=int, choices=(12, 6))
    ex.set_defaults(func=cmd_export)

    sc = sub.add_parser("score", help="score one rule on a set")
    sc.add_argument("--set", required=True, choices=("d", "e1", "e2"))
    sc.add_argument("--data", required=True)
    sc.add_argument("--prepared", required=True)
    sc.add_argument("--classes", required=True)
    sc.add_argument("--events", required=True)
    sc.add_argument("--out", required=True)
    sc.add_argument("--snr", type=int, choices=(12, 6))
    sc.set_defaults(func=cmd_score)

    ch = sub.add_parser("choose", help="choose rejection and time on "
                                       "the development scores")
    ch.add_argument("--a", required=True)
    ch.add_argument("--d", required=True)
    ch.set_defaults(func=cmd_choose)

    lm = sub.add_parser("limits", help="evaluate B and K of the "
                                       "evaluation")
    lm.add_argument("--dir", required=True)
    lm.add_argument("--rejection", required=True, choices=("yes", "no"))
    lm.add_argument("--time", required=True, choices=("yes", "no"))
    lm.add_argument("--out", required=True)
    lm.set_defaults(func=cmd_limits)

    args = p.parse_args(argv)
    try:
        return args.func(args)
    except (od.VerificationError, OSError, ValueError, UnicodeDecodeError,
            KeyError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())