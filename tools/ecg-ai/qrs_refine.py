"""Two stages after the QRS detector: rejection and event time.

Implements the Methods section of docs/ecg-qrs-timing-noise.md (frozen
protocol): stage 1 (rejection, rules N0..N6) only drops events, stage 2
(event time, rules T0..T4) only moves events that were kept. Both stages
see only the 5000-sample window; nothing else - no model, no annotation,
no class file, no record name - influences an event. No window is refused
more or less than before: the readers of qrs_detect.py are reused.

Where the task brief for this file and the document differ, the document
decides; the two agree everywhere that matters here (flank 60..125
inclusive without samples within 50 of any OTHER event, fewer than 30
flank samples keeps, ranges cut at mid(a, b) = (a + b) // 2 with the
middle sample to the earlier event, local maximum v[i] >= v[i-1] and
v[i] > v[i+1], first sample wins a tie).

Rules N7..N12 and T5..T7 are the candidate rules of docs/ecg-external-validation.md, section "One refined candidate", added beside N0..N6 and T0..T4, whose results do not change.

A refined event is an event time, not a verified R peak.

numpy and the standard library only. qrs_detect.py stays byte for byte as
it is; everything it owns is imported, nothing is copied.
"""
from __future__ import annotations

import argparse
import hashlib
import time
from pathlib import Path

import numpy as np

from ludb_score import _atomic_write, _out_path
from openecg_desktop import VerificationError
from qrs_detect import (CHOSEN, CONFIGS, WINDOW, _bandpass, _centred_mean,
                        _iter_windows, _read_prepared, detect)

N_RULES = ("N0", "N1", "N2", "N3", "N4", "N5", "N6", "N7", "N8", "N9",
           "N10", "N11", "N12")
T_RULES = ("T0", "T1", "T2", "T3", "T4", "T5", "T6", "T7")
CHOSEN_N = 0
CHOSEN_T = 0

FLANK_LO = 60   # samples from the event, inclusive
FLANK_HI = 125  # samples from the event, inclusive
FLANK_EXCLUDE = 50  # samples within this distance of any OTHER event
FLANK_MIN = 30  # fewer flank samples left: the event is kept

# N7..N12, one table of (a, k): an event is kept when its strength is
# at least a x median strength OR at least k x flank (flank and its
# "fewer than 30 samples" exception as in reject()).
NF_TABLE = {"N7": (0.3, 4.0), "N8": (0.3, 5.0), "N9": (0.3, 6.0),
            "N10": (0.4, 4.0), "N11": (0.4, 5.0), "N12": (0.4, 6.0)}


def band(x: np.ndarray) -> np.ndarray:
    """The band-passed window with the configuration CONFIGS[CHOSEN]."""
    _energy, low_hz, high_hz, _b = CONFIGS[CHOSEN]
    return _bandpass(np.asarray(x, dtype=np.float64), low_hz, high_hz)


def _strengths(y: np.ndarray, samples: list) -> list:
    return [abs(float(y[int(s)])) for s in samples]


def _flank_rms(y: np.ndarray, s: int, others: list):
    """RMS of y over the flank samples of event s, or None.

    Flank: samples 60..125 away from s on both sides, without samples
    within 50 of any OTHER event of the original list. None when fewer
    than 30 samples are left.
    """
    idx = np.concatenate((np.arange(s - FLANK_HI, s - FLANK_LO + 1),
                          np.arange(s + FLANK_LO, s + FLANK_HI + 1)))
    idx = idx[(idx >= 0) & (idx < WINDOW)]
    keep = np.ones(idx.size, dtype=bool)
    for t in others:
        keep &= np.abs(idx - int(t)) > FLANK_EXCLUDE
    idx = idx[keep]
    if idx.size < FLANK_MIN:
        return None
    seg = y[idx]
    return float(np.sqrt(np.mean(seg * seg)))


def reject(y: np.ndarray, samples: list, n_rule: str) -> list:
    """Stage 1: the samples of `samples` (ascending) that are kept.

    `samples` is the result of detect(). The strength of an event is |y|
    at its time; the median strength is over the events of the ORIGINAL
    list. N6 is N1 and N3; the "fewer than 30 flank samples" exception
    applies to its flank part only. N7..N12 keep an event when its
    strength is at least a x median OR the flank test with factor k
    passes (NF_TABLE).
    """
    if n_rule not in N_RULES:
        raise VerificationError(f"unknown rejection rule {n_rule}")
    y = np.asarray(y, dtype=np.float64)
    samples = [int(s) for s in samples]
    if n_rule == "N0":
        return samples
    strengths = _strengths(y, samples)
    med = float(np.median(strengths)) if strengths else 0.0

    def strength_ok(s: int, st: float) -> bool:
        if n_rule == "N1":
            return st >= 0.3 * med
        if n_rule == "N2":
            return st >= 0.4 * med
        return True

    def flank_ok(s: int, need: float) -> bool:
        others = [t for t in samples if t != s]
        rms = _flank_rms(y, s, others)
        if rms is None:
            return True  # fewer than 30 samples: the event is kept
        return abs(float(y[s])) >= need * rms

    kept = []
    for s, st in zip(samples, strengths):
        if n_rule in NF_TABLE:
            a, k = NF_TABLE[n_rule]
            if st >= a * med or flank_ok(s, k):
                kept.append(s)
        elif n_rule in ("N1", "N2"):
            if strength_ok(s, st):
                kept.append(s)
        elif n_rule == "N6":
            # N1 strength condition and the N3 flank condition; the flank
            # exception (fewer than 30 samples keeps) applies only to the
            # flank part.
            if st >= 0.3 * med and flank_ok(s, 3.0):
                kept.append(s)
        else:  # N3, N4, N5
            if flank_ok(s, {"N3": 3.0, "N4": 4.0, "N5": 5.0}[n_rule]):
                kept.append(s)
    return kept


def _mid(a: int, b: int) -> int:
    return (a + b) // 2


def _is_local_max(v, i: int, lo: int, hi: int) -> bool:
    """(i == lo or v[i] >= v[i-1]) and (i == hi or v[i] > v[i+1])."""
    if i > lo and v[i] < v[i - 1]:
        return False
    if i < hi and v[i] <= v[i + 1]:
        return False
    return True


def _first_local_max_at_least_half(v, lo: int, hi: int) -> int:
    """First local maximum of v in lo..hi with v[i] >= half of max v.

    The largest value of the range is always such a maximum - on a
    plateau its last sample - so a result always exists.
    """
    seg = v[lo:hi + 1]
    thr = 0.5 * float(np.max(seg))
    for i in range(lo, hi + 1):
        if v[i] >= thr and _is_local_max(v, i, lo, hi):
            return i
    raise AssertionError(f"no local maximum of the range {lo}..{hi}")


def move(x: np.ndarray, y: np.ndarray, samples: list, t_rule: str) -> list:
    """Stage 2: new times for the kept events, same number, ascending.

    `samples` must be ascending (the output of reject). Range of event k:
    lo = max(0, s - 60, mid(previous, s) + 1), hi = min(4999, s + 60,
    mid(s, next)), both ends inclusive, mid(a, b) = (a + b) // 2, so the
    middle sample belongs to the earlier event. T5..T7 use the same range
    with 75 instead of 60 and u = _centred_mean(y * y, 25): M is the
    middle between the first and the last sample in the range with
    u >= 0.2 x the largest u there.
    """
    if t_rule not in T_RULES:
        raise VerificationError(f"unknown time rule {t_rule}")
    x = np.asarray(x, dtype=np.float64)
    y = np.asarray(y, dtype=np.float64)
    samples = [int(s) for s in samples]
    if t_rule == "T0":
        return samples
    x5 = _centred_mean(x, 5)
    u = _centred_mean(y * y, 25) if t_rule in ("T5", "T6", "T7") else None
    out: list[int] = []
    n = len(samples)
    for k, s in enumerate(samples):
        if u is not None:  # T5, T6, T7
            lo = max(0, s - 75)
            hi = min(WINDOW - 1, s + 75)
            if k > 0:
                lo = max(lo, _mid(samples[k - 1], s) + 1)
            if k + 1 < n:
                hi = min(hi, _mid(s, samples[k + 1]))
            seg = u[lo:hi + 1]
            thr = 0.2 * float(np.max(seg))
            above = np.flatnonzero(seg >= thr)  # inclusive threshold
            M = (lo + int(above[0]) + lo + int(above[-1])) // 2
            if t_rule == "T5":
                new_s = M
            elif t_rule == "T6":
                new_s = M if abs(M - s) > 15 else s
            else:  # T7
                new_s = M if abs(M - s) > 10 else s
            out.append(new_s)
            continue
        lo = max(0, s - 60)
        hi = min(WINDOW - 1, s + 60)
        if k > 0:
            lo = max(lo, _mid(samples[k - 1], s) + 1)
        if k + 1 < n:
            hi = min(hi, _mid(s, samples[k + 1]))
        seg = x[max(0, s - 150):min(WINDOW - 1, s + 150) + 1]
        m = float(np.median(seg))
        d = x5 - m
        if t_rule == "T1":
            new_s = lo + int(np.argmax(np.abs(d[lo:hi + 1])))
        elif t_rule == "T2":
            new_s = _first_local_max_at_least_half(np.abs(y), lo, hi)
        elif t_rule == "T3":
            mx = float(np.max(np.abs(d[lo:hi + 1])))
            pos = (d[lo:hi + 1] > 0.0) & (d[lo:hi + 1] >= 0.5 * mx)
            if bool(np.any(pos)):
                new_s = lo + int(np.argmax(np.where(pos, d[lo:hi + 1],
                                                    -np.inf)))
            else:  # else as T1
                new_s = lo + int(np.argmax(np.abs(d[lo:hi + 1])))
        else:  # T4
            new_s = _first_local_max_at_least_half(np.abs(d), lo, hi)
        out.append(new_s)
    # Same number, strictly ascending: lo <= s <= hi and the ranges are
    # cut at the middle, so the result cannot cross or repeat.
    for a, b in zip(out, out[1:]):
        if not a < b:
            raise AssertionError(f"move produced {out} from {samples}")
    return out


def refine(x, n_rule=None, t_rule=None) -> list:
    """detect with CONFIGS[CHOSEN], then reject, then move.

    Without rules the chosen ones, CHOSEN_N and CHOSEN_T, are used. Rules
    0 and 0 return exactly the detect() list. An unknown rule is a
    VerificationError; a window of the wrong length or a non-finite value
    is a VerificationError from detect().
    """
    if n_rule is None:
        n_rule = N_RULES[CHOSEN_N]
    if t_rule is None:
        t_rule = T_RULES[CHOSEN_T]
    if n_rule not in N_RULES:
        raise VerificationError(f"unknown rejection rule {n_rule}")
    if t_rule not in T_RULES:
        raise VerificationError(f"unknown time rule {t_rule}")
    samples = detect(x, CONFIGS[CHOSEN])
    y = band(x)
    kept = reject(y, samples, n_rule)
    return move(x, y, kept, t_rule)


def _rule_choice(rules: tuple, chosen: int, value):
    if value is None:
        return rules[chosen]
    v = str(value)
    if v not in rules:
        raise VerificationError(f"unknown rule {v}")
    return v


def cmd_run(args) -> None:
    prepared = Path(args.prepared)
    out = _out_path(args.out)
    n_rule = _rule_choice(N_RULES, CHOSEN_N, args.n)
    t_rule = _rule_choice(T_RULES, CHOSEN_T, args.t)
    config = CONFIGS[CHOSEN]

    rows, accepted, counts = _read_prepared(prepared)
    lines = ["id,window,sample"]
    n_events = 0
    # Rows in the order of windows.csv; window is the index column, NOT the
    # position among the accepted windows (qrs_detect.py detect).
    for (rid, idx, _start, _result), win in _iter_windows(prepared, accepted):
        for s in refine(win, n_rule, t_rule):
            lines.append(f"{rid},{idx},{s}")
            n_events += 1
    payload = ("\n".join(lines) + "\n").encode("utf-8")
    _atomic_write(out, payload)

    digest = hashlib.sha256(payload).hexdigest()
    print(f"windows read: {len(accepted)}")
    print(f"windows refused: {len(rows) - len(accepted)}")
    print(f"events: {n_events}")
    print(f"config: {CHOSEN} energy={config[0]} band=({config[1]},{config[2]}) b={config[3]}")
    print(f"rules: n={n_rule} t={t_rule}")
    print(f"sha256: {digest}")


def cmd_time(args) -> None:
    prepared = Path(args.prepared)
    n_rule = _rule_choice(N_RULES, CHOSEN_N, args.n)
    t_rule = _rule_choice(T_RULES, CHOSEN_T, args.t)

    _rows, _accepted, counts = _read_prepared(prepared)
    total = sum(counts.values())
    if total <= 50:
        # Fewer than 50 accepted windows: nothing survives the warm-up, and
        # zeros would look like a pass. Refuse instead (qrs_detect.py time).
        raise VerificationError(
            f"{total} accepted windows: time needs more than 50 so that "
            "windows remain after the 50-window warm-up")
    times_ms: list[float] = []
    for _row, win in _iter_windows(prepared, _accepted):
        t0 = time.perf_counter_ns()
        refine(win, n_rule, t_rule)
        times_ms.append((time.perf_counter_ns() - t0) / 1e6)

    warm = 50  # 50 windows of warm-up, not counted
    counted = times_ms[warm:]
    arr = np.sort(np.asarray(counted))
    # Nearest-rank 95th percentile.
    p95 = arr[max(0, int(np.ceil(0.95 * arr.size)) - 1)]
    print(f"count: {arr.size}")
    print(f"median ms: {float(np.median(arr)):.3f}")
    print(f"p95 ms: {float(p95):.3f}")
    print(f"max ms: {float(arr[-1]):.3f}")


def main(argv=None) -> None:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("run", help="refine events in prepared windows")
    r.add_argument("--prepared", required=True, help="prepared directory")
    r.add_argument("--out", required=True, help="events.csv path, outside the checkout")
    r.add_argument("--n", default=None, help="rejection rule " + "/".join(N_RULES))
    r.add_argument("--t", default=None, help="time rule " + "/".join(T_RULES))
    r.set_defaults(func=cmd_run)

    t = sub.add_parser("time", help="time one refinement per window")
    t.add_argument("--prepared", required=True, help="prepared directory")
    t.add_argument("--n", default=None, help="rejection rule " + "/".join(N_RULES))
    t.add_argument("--t", default=None, help="time rule " + "/".join(T_RULES))
    t.set_defaults(func=cmd_time)

    args = p.parse_args(argv)
    args.func(args)


if __name__ == "__main__":
    main()