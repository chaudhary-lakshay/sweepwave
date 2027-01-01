#!/usr/bin/env python3
"""Scorer and LUDB exporter for the timing and noise protocol, per
docs/ecg-qrs-timing-noise.md ("Data and what it can show", "Choice",
"Final run").

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Subcommands: export, score, choose, limits (see main). Every refusal:
reason on stderr, exit 2, no output file. Output paths go through
ludb_score._out_path. Only numpy and the standard library.

Constants: EVAL = the 14 former held-out records (qrs_score.HELDOUT_ALL,
set B); DEV = the 22 development records (vpc_score.ALL_NUMS, set A);
LUDB_NEW = the 159 LUDB records 1..200 outside ludb_score.VAL_IDS (set
C); PACED and EXTRA are LUDB record numbers; V_RECORDS are the 10
MIT-BIH records with 20 or more V beats used by T-a.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

import numpy as np

import noise_mix
import openecg_desktop as od
import qrs_score as qs
import vpc_score as vs
from ludb_score import (VerificationError, _out_path, _atomic_write,
                        _read_windows_csv, verify, read_marks, edges,
                        annotated_range_ms, read_header, read_signals,
                        VAL_IDS, _MARK_N, _MARK_OPEN, _MARK_CLOSE)

EVAL = qs.HELDOUT_ALL                      # set B, 14 records
DEV = vs.ALL_NUMS                          # set A, 22 records
LUDB_NEW = tuple(n for n in range(1, 201) if n not in set(VAL_IDS))  # 159
PACED = (8, 45, 90, 104, 111)
EXTRA = (38, 45, 83, 105, 106, 110, 125)
V_RECORDS = (106, 109, 114, 116, 119, 203, 205, 208, 215, 223)

WINDOW = qs.WINDOW                         # 5000 samples
RATE_IN, RATE_OUT = 360, 500
NOISE_NAME = "em"
NOISE_SEG_FROM_S = 905                     # part eval
NOISE_SEG_S = 900
RESAMPLE_N = 450_000                       # 900 s at 500 Hz
OFFSET_STEP = 445_000                      # (i * 445000) // 158
OFFSET_DIV = 158
SNR_DB = 12.0
MARK_HALF = 25                             # samples, mark -/+ 25 = 50 ms
WIDE_MIN_NS = 120_000_000                  # off - on >= 120 ms
FLOAT_TOL = 1e-12

# limits (document, Final run); inclusive.
TA_V_MED_MS, TA_V_P95_MS, TA_MIN_V = 20.0, 50.0, 20
TB_N_P95_MS = 25.0
TC_P95_MS, TC_OVER50_SHARE = 25.0, 0.02
TD_MIN_WIDE, TD_WIDE_P95_MS = 20, 50.0
MB_PPV_LEVEL, MB_PPV_GAP = 0.90, 0.02
GA_SENS, GA_V_SENS, GA_PPV = 0.001, 0.005, 0.0005
GA_REC_SENS, GA_REC_V_SENS, GA_REC_MIN_V = 0.005, 0.02, 20
GB_SENS, GB_V_SENS = 0.005, 0.02
GC_COVERAGE = 0.005
GD_LEVEL = 0.980
GE_TIME_P95_MS = 20.0

# choose (document, Choice); inclusive.
CH_UNMIX_SENS, CH_UNMIX_V_SENS = 0.001, 0.002
CH_NOISE_SENS, CH_NOISE_V_SENS = 0.005, 0.02
CH_REJ_WITHIN = 0.01                       # value <= best * 1.01
CH_TIME_N_GROW_MS = 5.0
CH_TIME_WITHIN_MS = 2.0
CH_MIN_V = 20


def _null(v):
    return v is None or (isinstance(v, float) and math.isnan(v))


def _diff_ok(orig, stage, limit):
    """orig - stage <= limit with a 1e-12 tolerance; equal values pass;
    a null value fails."""
    if _null(orig) or _null(stage):
        return False
    return (orig - stage) <= limit + FLOAT_TOL


def _at_least(v, limit):
    return not _null(v) and v >= limit - FLOAT_TOL


def _at_most(v, limit):
    return not _null(v) and v <= limit + FLOAT_TOL


# --- export -------------------------------------------------------------------

def noise_offsets(n_records):
    """The start sample of each record's noise piece: (i * 445000) // 158."""
    return [(i * OFFSET_STEP) // OFFSET_DIV for i in range(n_records)]


def mark_amplitude(ecg_mv, marks):
    """noise_mix.trimmed_mean of max - min over mark - 25 .. mark + 25
    for every QRS mark (_MARK_N) with this range fully inside 0..4999.
    No such mark: refusal."""
    values = []
    for s, code in marks:
        if code != _MARK_N:
            continue
        lo, hi = int(s) - MARK_HALF, int(s) + MARK_HALF
        if lo < 0 or hi > WINDOW - 1:
            continue
        w = np.asarray(ecg_mv, dtype=np.float64)[lo:hi + 1]
        values.append(float(w.max() - w.min()))
    if not values:
        raise VerificationError(
            "no QRS mark has mark - 25 .. mark + 25 fully inside 0..4999")
    return noise_mix.trimmed_mean(values)


def load_noise_segment(noise_dir):
    """The 900 s part-eval em segment at 360 Hz, its RMS, and the whole
    segment resampled once to 500 Hz (450,000 finite samples)."""
    counts = noise_mix.load_noise(noise_dir, NOISE_NAME)["counts"]
    lo = NOISE_SEG_FROM_S * RATE_IN
    segment = counts[lo:lo + NOISE_SEG_S * RATE_IN]
    rms = noise_mix.noise_rms(segment)
    resampled, nonfinite = od.resample_windowed_sinc(
        segment, RATE_IN, RATE_OUT)
    if resampled.size != RESAMPLE_N:
        raise VerificationError(
            f"resampled noise has {resampled.size} samples, "
            f"expected {RESAMPLE_N}")
    if nonfinite or not np.isfinite(resampled).all():
        raise VerificationError("resampled noise is not finite")
    return resampled, rms


def cmd_export(args):
    ludb, out = Path(args.ludb), _out_path(args.out)
    ids = list(LUDB_NEW)
    names = [f"data/{n}.{e}" for n in ids for e in ("hea", "dat")]
    if args.noise_dir:
        names += [f"data/{n}.ii" for n in ids]
    verify(ludb, names)
    noise = None
    if args.noise_dir:
        noise, rms = load_noise_segment(args.noise_dir)
    # Everything is computed before anything is written: a refusal
    # leaves no output file.
    prepared_out, lines, mix_rows = [], [], []
    for i, n in enumerate(ids):
        header = read_header(
            (ludb / "data" / f"{n}.hea").read_text(encoding="utf-8"))
        signals = read_signals(
            header, (ludb / "data" / f"{n}.dat").read_bytes())
        x = signals["ii"]
        if x.size != WINDOW:
            raise VerificationError(f"record {n} lead ii has {x.size} samples")
        ecg = np.asarray(x, dtype=np.float64)
        rid = f"ludb{n}"
        if noise is None:
            data = ecg
        else:
            a = (i * OFFSET_STEP) // OFFSET_DIV
            marks = read_marks((ludb / "data" / f"{n}.ii").read_bytes())
            amplitude = mark_amplitude(ecg, marks)
            gain = noise_mix.gain_for(amplitude, rms, SNR_DB)
            piece = noise[a:a + WINDOW]
            piece = piece - piece.mean()
            data = ecg + gain * piece
            mix_rows.append(f"{rid},{i},{a},{amplitude!r},{gain!r}")
        prepared_out.append((rid, np.asarray(data, dtype="<f8").tobytes()))
        lines.append(f"{rid} {RATE_OUT} {WINDOW}")
    out.mkdir(parents=True, exist_ok=True)
    for rid, blob in prepared_out:
        _atomic_write(out / f"{rid}.f64", blob)
    _atomic_write(out / "manifest.txt", ("\n".join(lines) + "\n").encode())
    if args.noise_dir:
        _atomic_write(out / "mix.csv",
                      ("id,i,offset,amplitude_mv,gain\n"
                       + "\n".join(mix_rows) + "\n").encode())
    print(f"exported records={len(lines)}")
    return 0


# --- score ----------------------------------------------------------------------

def mixed_inputs(ecg_dir, mix_dir, suffix, expected_nums):
    """Like qrs_score.heldout_inputs but for any fixed record list: the
    manifest entries ending "_" + suffix, exactly expected_nums once
    each. Returns ({id: beats samples}, {id: shift}, {id: record number})."""
    mix_dir = Path(mix_dir)
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise VerificationError(f"missing {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = [e for e in manifest["entries"]
               if e["id"].endswith("_" + suffix)]
    rec_nums = [qs._rec_num(e["record"]) for e in entries]
    if (len(set(rec_nums)) != len(rec_nums)
            or set(rec_nums) != set(expected_nums)):
        raise VerificationError(
            f"manifest suffix {suffix} has records {sorted(rec_nums)}, "
            f"expected the {len(expected_nums)} records of the set once "
            "each")
    beats_by_id, offsets, rec_by_id = {}, {}, {}
    for e in entries:
        n = qs._rec_num(e["record"])
        beats_by_id[e["id"]] = qs.mitbih_beats(ecg_dir, n)
        offsets[e["id"]] = int(round(e["offset_s"] * 360))
        rec_by_id[e["id"]] = n
    return beats_by_id, offsets, rec_by_id


def ludb_new_inputs(ludb_dir):
    """Like qrs_score.ludb_inputs but for LUDB_NEW: ({ludbN: beats},
    {ludbN: rng_ns}); beats are [(ns, "N", on, off)] of the marks of
    code _MARK_N, time sample x 2 ms."""
    ludb_dir = Path(ludb_dir)
    names = [f"data/{n}.ii" for n in LUDB_NEW]
    verify(ludb_dir, names)
    beats_by_id, ranges = {}, {}
    for n in LUDB_NEW:
        marks = read_marks((ludb_dir / "data" / f"{n}.ii").read_bytes())
        rng_ms = annotated_range_ms(edges(marks))
        if rng_ms is None:
            raise VerificationError(f"LUDB record {n} has no annotated range")
        beats = []
        for i, (s, code) in enumerate(marks):
            if code != _MARK_N:
                continue
            on = (marks[i - 1][0] * 2_000_000
                  if i > 0 and marks[i - 1][1] == _MARK_OPEN else None)
            off = (marks[i + 1][0] * 2_000_000
                   if i + 1 < len(marks) and marks[i + 1][1] == _MARK_CLOSE
                   else None)
            beats.append((s * 2_000_000, "N", on, off))
        beats_by_id[f"ludb{n}"] = beats
        ranges[f"ludb{n}"] = (int(rng_ms[0]) * 1_000_000,
                              int(rng_ms[1]) * 1_000_000)
    return beats_by_id, ranges


def record_extras(rows, det_by_idx, cls_bytes, beats, rng_ns, stats):
    """Per method: the matched owned errors at 150 ms (list, for the
    pooled over50) and, for LUDB (rng_ns is not None), the owned,
    scored wide beats of accepted windows (found or not) and the
    matched wide errors. The wide part matches ALL beats of each window
    with qrs_score.match, then selects."""
    accepted = [(idx, start) for idx, start, res in rows
                if res == "ACCEPTED"]
    out = {}
    for m in qs.METHODS:
        errs = list(stats["methods"][m]["_errors"]["all"])
        entry = {"over50_errors": errs}
        if rng_ns is not None:
            wide_beats = 0
            wide_errs = []
            for pos, (idx, start) in enumerate(accepted):
                win_beats = [b for b in beats
                             if start <= b[0] < start + qs.WINDOW_NS]
                for b in win_beats:
                    bt = b[0]
                    on = b[2] if len(b) > 2 else None
                    off = b[3] if len(b) > 3 else None
                    if not (start + qs.SPAN_LO_NS <= bt < start + qs.SPAN_HI_NS):
                        continue
                    if not (rng_ns[0] <= bt <= rng_ns[1]):
                        continue
                    if on is not None and off is not None \
                            and off - on >= WIDE_MIN_NS:
                        wide_beats += 1
                evs = qs.method_events(
                    m, det_by_idx.get(idx, []),
                    cls_bytes[pos * WINDOW:(pos + 1) * WINDOW], start)
                mpair = qs.match(evs, [b[0] for b in win_beats], qs.TOL_NS)
                for i, j in mpair.items():
                    b = win_beats[j]
                    bt = b[0]
                    on = b[2] if len(b) > 2 else None
                    off = b[3] if len(b) > 3 else None
                    if not (start + qs.SPAN_LO_NS <= bt < start + qs.SPAN_HI_NS):
                        continue
                    if not (rng_ns[0] <= bt <= rng_ns[1]):
                        continue
                    if on is not None and off is not None \
                            and off - on >= WIDE_MIN_NS:
                        wide_errs.append(evs[i] - bt)
            entry["wide_beats"] = wide_beats
            entry["wide_errors"] = wide_errs
        out[m] = entry
    return out


def over50_dict(errs):
    n = len(errs)
    over = sum(1 for e in errs if abs(e) > qs.TOL50_NS)
    return {"n": n, "over": over, "share": (over / n) if n else None}


def wide_dict(beats, errs):
    d = {"beats": beats, "n": len(errs), "p95_abs_ms": None,
         "median_signed_ms": None, "max_abs_ms": None}
    if errs:
        d["p95_abs_ms"] = (qs._p95_nearest_rank([abs(e) for e in errs])
                           / 1e6)
        d["median_signed_ms"] = (float(np.median(
            np.asarray(errs, dtype=np.float64))) / 1e6)
        d["max_abs_ms"] = float(max(abs(e) for e in errs)) / 1e6
    return d


def cmd_score(args):
    prepared = Path(args.prepared)
    events_path = Path(args.events)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    events_by = qs.read_events_csv(events_path)
    mixed = args.mix is not None
    if args.set in ("dev", "eval") and not args.ecg_dir:
        raise VerificationError(f"{args.set} needs --ecg-dir")
    if args.set == "eval" and not (args.ecg_dir and args.mix
                                   and args.suffix):
        raise VerificationError("eval needs --ecg-dir, --mix, --suffix")
    if args.set == "dev" and bool(args.mix) != bool(args.suffix):
        raise VerificationError(
            "dev takes --mix and --suffix together or not at all")
    if args.set == "ludb":
        if not args.ludb:
            raise VerificationError("ludb needs --ludb")
        beats_by_id, ranges = ludb_new_inputs(Path(args.ludb))
        record_of = {f"ludb{n}": n for n in LUDB_NEW}
        offsets = {}
        expected = tuple(record_of)
    else:
        offsets = {}
        nums = DEV if args.set == "dev" else EVAL
        if mixed:
            beats_by_id, offsets, record_of = mixed_inputs(
                Path(args.ecg_dir), Path(args.mix), args.suffix, nums)
            expected = tuple(beats_by_id)
        else:
            beats_by_id = {
                f"mitbih{n}": [(vs.label_ns(s), g)
                               for s, g in qs.mitbih_beats(
                                   Path(args.ecg_dir), n)]
                for n in nums}
            record_of = {f"mitbih{n}": n for n in nums}
            expected = tuple(record_of)
    ids_in = list(dict.fromkeys(r for r, _w, _s, _res in win_rows))
    qs.check_ids(ids_in, expected)
    if set(ids_in) != set(beats_by_id):
        raise VerificationError("beats and windows.csv ids differ")
    qs.validate_event_rows(win_rows, events_by)

    stats_by_id, extras_by_id = {}, {}
    for rid in ids_in:
        rows = sorted([(w, s, res) for r, w, s, res in win_rows
                       if r == rid])
        n_acc = sum(1 for _w, _s, res in rows if res == "ACCEPTED")
        cls_bytes = qs.read_cls(Path(args.classes), rid, n_acc)
        beats = sorted(beats_by_id[rid], key=lambda b: b[0])
        if mixed:
            end_ns = max(s for _w, s, _r in rows) + qs.WINDOW_NS
            beats = qs.heldout_beats(beats, offsets[rid], end_ns)
        det_by_idx = {w: events_by.get((rid, w), [])
                      for w, _s, res in rows if res == "ACCEPTED"}
        rng_ns = ranges.get(rid) if args.set == "ludb" else None
        stats = qs.score_record(rid, rows, det_by_idx, cls_bytes, beats,
                                rng_ns=rng_ns)
        stats["record"] = record_of[rid]
        stats_by_id[rid] = stats
        extras_by_id[rid] = record_extras(rows, det_by_idx, cls_bytes,
                                          beats, rng_ns, stats)

    if args.set == "ludb":
        pool_ids = {
            "main": [r for r in ids_in if record_of[r] not in PACED],
            "paced": [r for r in ids_in if record_of[r] in PACED],
            "extrasystole": [r for r in ids_in
                             if record_of[r] in EXTRA
                             and record_of[r] not in PACED],
        }
    else:
        pool_ids = {"all": ids_in}
    pools = {}
    for name, rids in pool_ids.items():
        recs = [stats_by_id[r] for r in rids]
        pools[name] = {}
        for m in qs.METHODS:
            p = qs.pool_stats(recs, m)
            over_errs, wide_beats, wide_errs = [], 0, []
            for r in rids:
                x = extras_by_id[r][m]
                over_errs += x["over50_errors"]
                if "wide_beats" in x:
                    wide_beats += x["wide_beats"]
                    wide_errs += x["wide_errors"]
            p["over50"] = over50_dict(over_errs)
            if args.set == "ludb":
                p["wide"] = wide_dict(wide_beats, wide_errs)
            pools[name][m] = p

    report = {"tool": "qrs_refine_score.py", "set": args.set,
              "suffix": args.suffix if mixed else None,
              "sha256": {"events": od.sha256_file(events_path),
                         "windows_csv": od.sha256_file(
                             prepared / "windows.csv")},
              "per_record": {rid: qs._strip(r)
                             for rid, r in stats_by_id.items()},
              "pools": pools}
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for name in pool_ids:
        for m in qs.METHODS:
            q = pools[name][m]
            print(f"{name} {m}: sens={q['sensitivity']['all']} "
                  f"ppv={q['ppv']} false_per_hour={q['false_per_hour']} "
                  f"beats={sum(q['beats'].values())} "
                  f"found={sum(q['found'].values())} "
                  f"over50={q['over50']['over']}/{q['over50']['n']}")
    return 0


# --- choose ----------------------------------------------------------------------

def _load_json(path):
    p = Path(path)
    if not p.is_file():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def _det_pool(rep):
    if rep is None:
        return None
    try:
        return rep["pools"]["all"]["detector"]
    except (KeyError, TypeError):
        return None


def _rej_metrics(rep):
    """(sens, V sens, false, hours) of one score file, or None when the
    file or the pool is missing."""
    if rep is None:
        return None
    try:
        det = rep["pools"]["all"]["detector"]
        return (det["sensitivity"]["all"], det["sensitivity"]["V"],
                det["false"], det["hours"])
    except (KeyError, TypeError):
        return None


def choose_rejection(d):
    """Returns (rows, chosen_k). rows: [(name, value, broken list)]."""
    d = Path(d)
    orig = (_rej_metrics(_load_json(d / "a_none_N0T0.json")),
            _rej_metrics(_load_json(d / "a_em_p12_N0T0.json")),
            _rej_metrics(_load_json(d / "a_em_p06_N0T0.json")))
    rows, values, allowed = [], [], []
    for k in range(7):
        name = f"a_none_N{k}T0.json"
        rep = _load_json(d / name)
        m_none = _rej_metrics(rep)
        m12 = _rej_metrics(_load_json(d / f"a_em_p12_N{k}T0.json"))
        m06 = _rej_metrics(_load_json(d / f"a_em_p06_N{k}T0.json"))
        broken = []
        value = None
        if rep is None or m12 is None or m06 is None:
            broken.append("missing file")
        vals = []
        for m in (m_none, m12, m06):
            vals.append(list(m) if m else [None] * 4)
        if any(_null(v) for v in vals[0] + vals[1][:2] + vals[2][:2]
               + [vals[1][3], vals[2][3]]):
            broken.append("missing value")
        else:
            den = vals[1][3] + vals[2][3]
            value = ((vals[1][2] + vals[2][2]) / den) if den > 0 else None
            if value is None:
                broken.append("missing value")
            elif k != 0:
                if orig[0] is None or any(o is None for o in orig[0]):
                    broken.append("missing original")
                else:
                    if orig[0][0] - vals[0][0] > CH_UNMIX_SENS + FLOAT_TOL:
                        broken.append(f"unmixed sensitivity falls "
                                      f"{orig[0][0] - vals[0][0]:.6f} "
                                      f"> {CH_UNMIX_SENS}")
                    if orig[0][1] - vals[0][1] > CH_UNMIX_V_SENS + FLOAT_TOL:
                        broken.append(f"unmixed V sensitivity falls "
                                      f"{orig[0][1] - vals[0][1]:.6f} "
                                      f"> {CH_UNMIX_V_SENS}")
                    for tag, m, mm in (("12 dB", vals[1], orig[1]),
                                        ("6 dB", vals[2], orig[2])):
                        if mm is None or any(o is None for o in mm):
                            broken.append("missing original")
                            continue
                        if mm[0] - m[0] > CH_NOISE_SENS + FLOAT_TOL:
                            broken.append(f"sensitivity at {tag} falls "
                                          f"{mm[0] - m[0]:.6f} "
                                          f"> {CH_NOISE_SENS}")
                        if mm[1] - m[1] > CH_NOISE_V_SENS + FLOAT_TOL:
                            broken.append(f"V sensitivity at {tag} falls "
                                          f"{mm[1] - m[1]:.6f} "
                                          f"> {CH_NOISE_V_SENS}")
        ok = (k == 0) or not broken
        rows.append((name, value, broken))
        values.append(value)
        allowed.append(ok)
    best = min((v for v, ok in zip(values, allowed)
                if ok and v is not None), default=None)
    chosen = None
    if best is not None:
        chosen = next((k for k, (v, ok) in enumerate(zip(values, allowed))
                       if ok and v is not None and v <= best * (1 + CH_REJ_WITHIN)),
                      None)
    if chosen is None:
        # The original is always allowed; without any known value no
        # candidate can be within 1% of a best, so the stage stays off.
        chosen = 0 if values[0] is None else chosen
    return rows, chosen, best


def choose_time(d):
    """Returns (rows, chosen_k, best). rows: [(name, value, broken)]."""
    d = Path(d)
    orig = _load_json(d / "a_none_N0T0.json")

    def n_p95(rep):
        """{record number: N p95 in ms} of one file; the per-record
        localization keys are in ns. None when the file is missing or a
        value cannot be read."""
        if rep is None:
            return None
        out = {}
        try:
            for rid, r in rep["per_record"].items():
                ns = (r["methods"]["detector"]["localization"]["N"]
                      ["p95_abs_ns"])
                out[r.get("record", rid)] = (None if ns is None
                                             else ns / 1e6)
        except (KeyError, TypeError):
            return None
        return out

    def worst_v(rep):
        """Largest V P95 over records with at least 20 counted V beats
        in accepted windows; None when a qualifying record has no value
        or none qualifies."""
        if rep is None:
            return None
        try:
            vals = []
            for r in rep["per_record"].values():
                c = r["methods"]["detector"]["tol150"]
                if c["beats"].get("V", 0) < CH_MIN_V:
                    continue
                ns = (r["methods"]["detector"]["localization"]["V"]
                      ["p95_abs_ns"])
                vals.append(None if ns is None else ns / 1e6)
        except (KeyError, TypeError):
            return None
        if not vals or any(v is None for v in vals):
            return None
        return max(vals)

    o_pool = _det_pool(orig)
    o_n = n_p95(orig)
    rows, values, allowed = [], [], []
    for k in range(5):
        name = f"a_none_N0T{k}.json"
        rep = _load_json(d / name)
        pool = _det_pool(rep)
        broken = []
        if rep is None or pool is None:
            broken.append("missing file")
        elif k != 0:
            if _null(o_pool) or (o_pool is not None and (
                    _null(o_pool["sensitivity"]["all"])
                    or _null(o_pool["sensitivity"]["V"]))):
                broken.append("missing original")
            else:
                if (o_pool["sensitivity"]["all"]
                        - pool["sensitivity"]["all"]
                        > CH_UNMIX_SENS + FLOAT_TOL):
                    broken.append("unmixed sensitivity falls more than "
                                  f"{CH_UNMIX_SENS}")
                if (o_pool["sensitivity"]["V"] - pool["sensitivity"]["V"]
                        > CH_UNMIX_V_SENS + FLOAT_TOL):
                    broken.append("unmixed V sensitivity falls more than "
                                  f"{CH_UNMIX_V_SENS}")
            if o_n is None:
                broken.append("missing original")
            else:
                c_n = n_p95(rep)
                for rid in sorted(o_n):
                    a, b = (c_n or {}).get(rid), o_n[rid]
                    if a is None or b is None:
                        broken.append(f"record {rid}: N p95 missing")
                    elif a - b > CH_TIME_N_GROW_MS + FLOAT_TOL:
                        broken.append(f"record {rid}: N p95 grows "
                                      f"{a - b:.3f} ms > "
                                      f"{CH_TIME_N_GROW_MS}")
        value = worst_v(rep)
        if rep is not None and value is None and k != 0:
            broken.append("missing value")
        ok = (k == 0) or not broken
        rows.append((name, value, broken))
        values.append(value)
        allowed.append(ok)
    best = min((v for v, ok in zip(values, allowed)
                if ok and v is not None), default=None)
    chosen = None
    if best is not None:
        chosen = next((k for k, (v, ok) in enumerate(zip(values, allowed))
                       if ok and v is not None
                       and v <= best + CH_TIME_WITHIN_MS), None)
    if chosen is None:
        chosen = 0 if values[0] is None else chosen
    return rows, chosen, best


def cmd_choose(args):
    rows, chosen, best = choose_rejection(args.dir)
    for name, value, broken in rows:
        if broken:
            print(f"{name}: value={value!r} broken: {'; '.join(broken)}")
        else:
            print(f"{name}: value={value!r} allowed")
    print(f"chosen rejection=N{chosen}")
    rows, chosen, best = choose_time(args.dir)
    for name, value, broken in rows:
        if broken:
            print(f"{name}: value={value!r} broken: {'; '.join(broken)}")
        else:
            print(f"{name}: value={value!r} allowed")
    print(f"chosen time=T{chosen}")
    return 0


# --- limits ------------------------------------------------------------------------

SETS = ("b_none", "b_em_p12", "b_em_p06", "c", "d")
STAGES = ("orig", "rej", "time", "both")
POOL_OF = {"b_none": "all", "b_em_p12": "all", "b_em_p06": "all",
           "c": "main", "d": "main"}


def _pool(rep, setname, method="detector"):
    if rep is None:
        return None
    try:
        return rep["pools"][POOL_OF[setname]][method]
    except (KeyError, TypeError):
        return None


def _recs(rep):
    if rep is None:
        return {}
    return rep.get("per_record") or {}


def _rec_by_num(rep):
    return {r.get("record"): r for r in _recs(rep).values()}


def _rec_counts(rec, m="detector"):
    try:
        return rec["methods"][m]["tol150"]
    except (KeyError, TypeError):
        return None


def _rec_sens(rec, m="detector"):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    b = sum(c["beats"].values())
    return (sum(c["found"].values()) / b) if b else None


def _rec_v_sens(rec, m="detector"):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    b = c["beats"].get("V", 0)
    return (c["found"].get("V", 0) / b) if b else None


def _rec_ppv(rec, m):
    c = _rec_counts(rec, m)
    if c is None:
        return None
    return (c["right"] / c["events"]) if c["events"] else None


def _loc(rec, group, key, m="detector"):
    try:
        return rec["methods"][m]["localization"][group][key]
    except (KeyError, TypeError):
        return None


def _limit(name, limit, value, failing, ok):
    return {"name": name, "limit": limit, "value": value,
            "failing_records": failing, "pass": bool(ok)}


def limits_report(files, flags, time_p95_ms):
    """T-a..T-d on the "time" files, M-a..M-c on the "rej" files,
    G-a..G-e for "rej" and for "time" (each against "orig"). Limits are
    inclusive; a missing value fails; differences use a 1e-12
    tolerance."""
    L = {}

    def F(setname, stage):
        return files[(setname, stage)]

    # --- Time limits, on the "time" files ------------------------------------
    b_time = F("b_none", "time")
    c_time = F("c", "time")
    b_recs = _rec_by_num(b_time)
    failing, ok_all = [], True
    for n in V_RECORDS:
        rec = b_recs.get(n)
        entry = {"record": n}
        good = True
        if rec is None:
            good = False
            entry["error"] = "record missing"
        else:
            c = _rec_counts(rec)
            n_v = (c or {}).get("beats", {}).get("V", 0)
            entry["v_beats"] = n_v
            med_ns = _loc(rec, "V", "median_signed_ns")
            p95_ns = _loc(rec, "V", "p95_abs_ns")
            med = None if med_ns is None else med_ns / 1e6
            p95 = None if p95_ns is None else p95_ns / 1e6
            entry["v_median_signed_ms"] = med
            entry["v_p95_abs_ms"] = p95
            if n_v < TA_MIN_V:
                good = False
            if _null(med) or abs(med) > TA_V_MED_MS + FLOAT_TOL:
                good = False
            if not _at_most(p95, TA_V_P95_MS):
                good = False
        if not good:
            failing.append(entry)
            ok_all = False
    L["T-a"] = _limit("T-a: in each of the 10 V records V median within "
                      "20 ms and V P95 at most 50 ms, each with 20+ "
                      "counted V beats",
                      {"median_ms": TA_V_MED_MS, "p95_ms": TA_V_P95_MS,
                       "min_v": TA_MIN_V},
                      None, failing, ok_all)

    failing, ok_all = [], True
    for rid, rec in sorted(_recs(b_time).items()):
        p95_ns = _loc(rec, "N", "p95_abs_ns")
        p95 = None if p95_ns is None else p95_ns / 1e6
        if not _at_most(p95, TB_N_P95_MS):
            failing.append({"record": rec.get("record"),
                            "n_p95_abs_ms": p95})
            ok_all = False
    L["T-b"] = _limit("T-b: in every B record N P95 at most 25 ms",
                      TB_N_P95_MS, None, failing, ok_all)

    det = _pool(c_time, "c")
    p95 = (det or {}).get("localization", {}).get("all", {}).get(
        "p95_abs_ms")
    share = ((det or {}).get("over50") or {}).get("share")
    ok = _at_most(p95, TC_P95_MS) and _at_most(share, TC_OVER50_SHARE)
    L["T-c"] = _limit("T-c: on C all beats P95 at most 25 ms and at most "
                      "2% of the matched events more than 50 ms off",
                      {"p95_ms": TC_P95_MS, "over50_share": TC_OVER50_SHARE},
                      {"p95_abs_ms": p95, "over50_share": share}, [], ok)

    wide = (det or {}).get("wide") or {}
    wb, wp95 = wide.get("beats"), wide.get("p95_abs_ms")
    ok = (_at_least(wb, TD_MIN_WIDE)
          and _at_most(wp95, TD_WIDE_P95_MS))
    L["T-d"] = _limit("T-d: on C wide QRS at least 20 beats, P95 at most "
                      "50 ms",
                      {"min_wide": TD_MIN_WIDE, "p95_ms": TD_WIDE_P95_MS},
                      {"wide_beats": wb, "p95_abs_ms": wp95}, [], ok)

    # --- Motion limits, on the "rej" files ------------------------------------
    failing, ok_all = [], True
    value = {}
    for setname in ("b_em_p12", "b_em_p06"):
        rep = F(setname, "rej")
        d, m = _pool(rep, setname), _pool(rep, setname, "merged")
        dfph = (d or {}).get("false_per_hour")
        mfph = (m or {}).get("false_per_hour")
        value[setname] = {"detector": dfph, "merged": mfph}
        if _null(dfph) or _null(mfph) or dfph > mfph + FLOAT_TOL:
            failing.append(setname)
            ok_all = False
    L["M-a"] = _limit("M-a: on B false events per hour not above the "
                      "model at 12 and 6 dB, pooled", None, value,
                      failing, ok_all)

    rep = F("b_em_p12", "rej")
    failing, ok_all = [], True
    for rid, rec in sorted(_recs(rep).items()):
        pd, pm = _rec_ppv(rec, "detector"), _rec_ppv(rec, "merged")
        good = _at_least(pd, MB_PPV_LEVEL) and not _null(pm) \
            and pd >= pm - MB_PPV_GAP - FLOAT_TOL
        if not good:
            failing.append({"record": rec.get("record"),
                            "ppv": pd, "model_ppv": pm})
            ok_all = False
    L["M-b"] = _limit("M-b: on B at 12 dB in every record PPV at least "
                      "0.90 and at most 0.02 below the model",
                      {"level": MB_PPV_LEVEL, "gap": MB_PPV_GAP},
                      None, failing, ok_all)

    rep = F("d", "rej")
    d, m = _pool(rep, "d"), _pool(rep, "d", "merged")
    dfph = (d or {}).get("false_per_hour")
    mfph = (m or {}).get("false_per_hour")
    ok = not _null(dfph) and not _null(mfph) and dfph <= mfph + FLOAT_TOL
    L["M-c"] = _limit("M-c: on D false events per hour not above the "
                      "model", None,
                      {"detector": dfph, "merged": mfph}, [], ok)

    # --- Guardrails, each stage against the original ---------------------------
    for stage in ("rej", "time"):
        # G-a, B unmixed.
        orig, st = F("b_none", "orig"), F("b_none", stage)
        od_, os_ = _pool(orig, "b_none"), _pool(st, "b_none")
        checks = {
            "sensitivity": _diff_ok((od_ or {}).get("sensitivity", {})
                                    .get("all"),
                                    (os_ or {}).get("sensitivity", {})
                                    .get("all"), GA_SENS),
            "v_sensitivity": _diff_ok((od_ or {}).get("sensitivity", {})
                                      .get("V"),
                                      (os_ or {}).get("sensitivity", {})
                                      .get("V"), GA_V_SENS),
            "ppv": _diff_ok((od_ or {}).get("ppv"),
                            (os_ or {}).get("ppv"), GA_PPV),
        }
        failing, ok_recs = [], True
        o_by, s_by = _rec_by_num(orig), _rec_by_num(st)
        for n, ro in sorted(o_by.items()):
            rs = s_by.get(n)
            so, ss = _rec_sens(ro), _rec_sens(rs)
            vbeats = ((_rec_counts(ro) or {}).get("beats", {})
                      .get("V", 0))
            vso, vss = _rec_v_sens(ro), _rec_v_sens(rs)
            bad = []
            if not _diff_ok(so, ss, GA_REC_SENS):
                bad.append(f"sensitivity {so} -> {ss}")
            if vbeats >= GA_REC_MIN_V and not _diff_ok(vso, vss,
                                                       GA_REC_V_SENS):
                bad.append(f"V sensitivity {vso} -> {vss}")
            if bad:
                failing.append({"record": n, "why": bad})
                ok_recs = False
        ok = all(checks.values()) and ok_recs
        L[f"G-a {stage}"] = _limit(
            "G-a: B unmixed pooled sensitivity, V sensitivity and PPV "
            "not lower, and per record in every record",
            {"pooled": [GA_SENS, GA_V_SENS, GA_PPV],
             "per_record": [GA_REC_SENS, GA_REC_V_SENS]},
            checks, failing, ok)

        # G-b, B at 12 and 6 dB.
        failing, ok_all = [], True
        for setname in ("b_em_p12", "b_em_p06"):
            od_, os_ = _pool(F(setname, "orig"), setname), \
                _pool(F(setname, stage), setname)
            ds = _diff_ok((od_ or {}).get("sensitivity", {}).get("all"),
                          (os_ or {}).get("sensitivity", {}).get("all"),
                          GB_SENS)
            dv = _diff_ok((od_ or {}).get("sensitivity", {}).get("V"),
                          (os_ or {}).get("sensitivity", {}).get("V"),
                          GB_V_SENS)
            if not (ds and dv):
                failing.append({"set": setname,
                                "sensitivity_ok": ds, "v_ok": dv})
                ok_all = False
        L[f"G-b {stage}"] = _limit(
            "G-b: B at 12 and 6 dB pooled sensitivity and V sensitivity "
            "not lower",
            {"sensitivity": GB_SENS, "v_sensitivity": GB_V_SENS},
            None, failing, ok_all)

        # G-c, coverage over all owned spans + same windows.csv hashes.
        od_, os_ = _pool(F("b_none", "orig"), "b_none"), \
            _pool(F("b_none", stage), "b_none")
        cov = {}
        for scope in ("all", "V"):
            cov[scope] = _diff_ok(
                (od_ or {}).get("coverage", {}).get(scope),
                (os_ or {}).get("coverage", {}).get(scope), GC_COVERAGE)
        mismatched = []
        for setname in SETS:
            hashes = {(files[(setname, s)].get("sha256") or {}).get(
                "windows_csv") for s in STAGES}
            if len(hashes) != 1:
                mismatched.append(setname)
        ok = all(cov.values()) and not mismatched
        L[f"G-c {stage}"] = _limit(
            "G-c: coverage over all owned spans not lower, and the same "
            "windows.csv hash in the four files of every set",
            GC_COVERAGE, cov, mismatched, ok)

        # G-d, C absolute level.
        cd = _pool(F("c", stage), "c")
        s_ = (cd or {}).get("sensitivity", {}).get("all")
        p_ = (cd or {}).get("ppv")
        ok = _at_least(s_, GD_LEVEL) and _at_least(p_, GD_LEVEL)
        L[f"G-d {stage}"] = _limit(
            "G-d: on C sensitivity and PPV at least 0.980", GD_LEVEL,
            {"sensitivity": s_, "ppv": p_}, [], ok)

        # G-e, the external checks.
        ok = (flags["known_hash_ok"] and flags["repeat_ok"]
              and flags["reviewer_ok"]
              and _at_most(time_p95_ms, GE_TIME_P95_MS))
        L[f"G-e {stage}"] = _limit(
            "G-e: known hash, same files on a second run, reviewer "
            "agreement, detector with both stages at most 20 ms per "
            "window (P95)",
            {"time_p95_ms": GE_TIME_P95_MS},
            {"known_hash_ok": flags["known_hash_ok"],
             "repeat_ok": flags["repeat_ok"],
             "reviewer_ok": flags["reviewer_ok"],
             "time_p95_ms": time_p95_ms}, [], ok)

    def stage_ok(stage, names):
        return all(L[n][ "pass"] for n in names)

    adopted_time = (stage_ok("time", ["T-a", "T-b", "T-c", "T-d"])
                    and all(L[f"G-{g} time"]["pass"]
                            for g in "abcde"))
    adopted_rejection = (stage_ok("rej", ["M-a", "M-b", "M-c"])
                         and all(L[f"G-{g} rej"]["pass"]
                                 for g in "abcde"))
    return {"limits": L, "adopted_time": bool(adopted_time),
            "adopted_rejection": bool(adopted_rejection)}


def cmd_limits(args):
    d = Path(args.dir)
    files = {}
    for setname in SETS:
        for stage in STAGES:
            p = d / f"{setname}_{stage}.json"
            if not p.is_file():
                raise VerificationError(f"missing {p}")
            files[(setname, stage)] = json.loads(
                p.read_text(encoding="utf-8"))
    flags = {"known_hash_ok": args.known_hash_ok == "yes",
             "repeat_ok": args.repeat_ok == "yes",
             "reviewer_ok": args.reviewer_ok == "yes"}
    report = limits_report(files, flags, args.time_p95_ms)
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for name in ("T-a", "T-b", "T-c", "T-d"):
        e = report["limits"][name]
        print(f"{name} {'pass' if e['pass'] else 'FAIL'} "
              f"value={e['value']} failing={e['failing_records']}")
    for name in ("M-a", "M-b", "M-c"):
        e = report["limits"][name]
        print(f"{name} {'pass' if e['pass'] else 'FAIL'} "
              f"value={e['value']} failing={e['failing_records']}")
    for stage in ("rej", "time"):
        for g in "abcde":
            e = report["limits"][f"G-{g} {stage}"]
            print(f"G-{g} {stage} {'pass' if e['pass'] else 'FAIL'} "
                  f"value={e['value']} failing={e['failing_records']}")
    print(f"adopted_time={report['adopted_time']}")
    print(f"adopted_rejection={report['adopted_rejection']}")
    return 0


# --- main -------------------------------------------------------------------------

def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    ex = sub.add_parser("export", help="export the 159 LUDB records, "
                                      "optionally with em at 12 dB")
    ex.add_argument("--ludb", required=True)
    ex.add_argument("--out", required=True)
    ex.add_argument("--noise-dir")
    ex.set_defaults(func=cmd_export)

    sc = sub.add_parser("score", help="score events against the protocol "
                                      "pools with over50 and wide")
    sc.add_argument("--set", required=True, choices=("dev", "eval", "ludb"))
    sc.add_argument("--prepared", required=True)
    sc.add_argument("--classes", required=True)
    sc.add_argument("--events", required=True)
    sc.add_argument("--out", required=True)
    sc.add_argument("--ecg-dir")
    sc.add_argument("--mix")
    sc.add_argument("--suffix")
    sc.add_argument("--ludb")
    sc.set_defaults(func=cmd_score)

    ch = sub.add_parser("choose", help="choose the two stages on the "
                                       "development scores")
    ch.add_argument("--dir", required=True)
    ch.set_defaults(func=cmd_choose)

    lm = sub.add_parser("limits", help="evaluate T, M and G of the final "
                                       "run")
    lm.add_argument("--dir", required=True)
    lm.add_argument("--time-p95-ms", type=float, required=True)
    for o in ("--known-hash-ok", "--repeat-ok", "--reviewer-ok"):
        lm.add_argument(o, required=True, choices=("yes", "no"))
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