"""Independent QRS detector, offline comparator.

Implements docs/ecg-qrs-comparator.md (frozen protocol), Detector steps 1-8
and the Input and Files sections. Offline research tool only: it reads the
prerecorded, prepared 10 s windows (5000 samples, mV, 500 Hz) that the model
saw, and writes events.csv. It takes no annotation, no class file, no record
name and no label; nothing here is shown in the app or switched on.

A detected event is a QRS event time, not a verified R peak.

numpy and the standard library only.
"""
from __future__ import annotations

import argparse
import hashlib
import time
from pathlib import Path

import numpy as np

from ludb_score import _atomic_write, _out_path, _read_windows_csv
from openecg_desktop import VerificationError

WINDOW = 5000  # samples per prepared window
FS = 500.0     # Hz
TAP_HALF = 125  # 251-tap symmetric FIR

# Configurations, in the order of docs/ecg-qrs-comparator.md: energy
# "square" then "abs"; inside it band (8, 20) then (5, 15); inside it
# b = 0.08, 0.04, 0.12.
CONFIGS = [
    ("square", 8, 20, 0.08),
    ("square", 8, 20, 0.04),
    ("square", 8, 20, 0.12),
    ("square", 5, 15, 0.08),
    ("square", 5, 15, 0.04),
    ("square", 5, 15, 0.12),
    ("abs", 8, 20, 0.08),
    ("abs", 8, 20, 0.04),
    ("abs", 8, 20, 0.12),
    ("abs", 5, 15, 0.08),
    ("abs", 5, 15, 0.04),
    ("abs", 5, 15, 0.12),
]
CHOSEN = 1  # by the rule of the protocol, development records only


def taps(low_hz: int, high_hz: int) -> np.ndarray:
    """251-tap band-pass: difference of two low-passes.

    low-pass(f)[k] for k = -125..125 is the ideal sinc 2f/500 * sinc(2 f k/500)
    times np.hamming(251), divided by its sum. Result = low-pass(high) -
    low-pass(low). Symmetric, so linear phase and no group delay.
    """
    k = np.arange(-TAP_HALF, TAP_HALF + 1, dtype=np.float64)
    w = np.hamming(2 * TAP_HALF + 1)

    def low_pass(f: float) -> np.ndarray:
        h = (2.0 * f / FS) * np.sinc(2.0 * f * k / FS) * w
        return h / h.sum()

    return low_pass(float(high_hz)) - low_pass(float(low_hz))


def _bandpass(x: np.ndarray, low_hz: int, high_hz: int) -> np.ndarray:
    """Detector step 1: ends extended with the first and last value."""
    h = taps(low_hz, high_hz)
    xp = np.pad(x, TAP_HALF, mode="edge")
    return np.convolve(xp, h, mode="valid")


def _centred_mean(e: np.ndarray, n: int) -> np.ndarray:
    """Centred mean of odd length n through one cumulative sum.

    Sample i averages max(0, i-h)..min(4999, i+h) with h = n // 2, so near
    the ends the mean is over the samples that exist (document step 3).
    """
    h = n // 2
    c = np.concatenate(([0.0], np.cumsum(e)))
    i = np.arange(e.size)
    lo = np.maximum(0, i - h)
    hi = np.minimum(e.size - 1, i + h)
    return (c[hi + 1] - c[lo]) / (hi - lo + 1)


def keep_apart(samples, strengths, gap=100):
    """Detector step 7, public for the scorer baseline.

    Events are taken in the order of falling |y| (the first one on a tie) and
    kept when at least `gap` samples from every kept event. `strengths` is
    |y| per sample; `samples` are sample indices. Returns the kept samples
    in ascending order.
    """
    samples = [int(s) for s in samples]
    strengths = [float(t) for t in strengths]
    if len(samples) != len(strengths):
        raise VerificationError("keep_apart: samples and strengths differ")
    # Stable sort by falling strength: on equal strength the first one in the
    # input order (ascending sample, the order events are found) stays first.
    order = sorted(range(len(samples)), key=lambda i: -strengths[i])
    kept: list[int] = []
    for i in order:
        if all(abs(samples[i] - k) >= gap for k in kept):
            kept.append(samples[i])
    return sorted(kept)


def detect(x, config) -> list:
    """Detector steps 1 to 8 on one window; ascending int sample indices.

    config is one CONFIGS entry (energy, low_hz, high_hz, b). A window with
    a shape other than (5000,) or a value that is not finite is a
    VerificationError, never an empty result (document, Detector).
    """
    x = np.asarray(x, dtype=np.float64)
    if x.shape != (WINDOW,):
        raise VerificationError(f"window has shape {x.shape}, expected ({WINDOW},)")
    if not bool(np.all(np.isfinite(x))):
        raise VerificationError("window contains a non-finite value")
    energy, low_hz, high_hz, b = config

    # Step 1: band-pass.
    y = _bandpass(x, low_hz, high_hz)
    ay = np.abs(y)

    # Step 2: energy.
    e = y * y if energy == "square" else ay

    # Step 3: short (49) and long (305) centred averages.
    short = _centred_mean(e, 49)
    long = _centred_mean(e, 305)

    # Step 4: maximal runs where short > long + b * mean(e); drop runs
    # shorter than 49 samples.
    mask = short > long + b * float(e.mean())
    padded = np.empty(mask.size + 2, dtype=np.int8)
    padded[0] = 0
    padded[-1] = 0
    padded[1:-1] = mask
    d = np.diff(padded)
    starts = np.flatnonzero(d == 1)
    ends = np.flatnonzero(d == -1)

    events: list[tuple[int, float]] = []
    for a, z in zip(starts, ends):
        if z - a < 49:
            continue
        # Step 5: largest |y| in the block, the first one on a tie
        # (np.argmax returns the first maximum).
        j = int(a) + int(np.argmax(ay[int(a):int(z)]))
        events.append((j, float(ay[j])))

    # Step 6: drop events with |y| below 0.05 mV.
    events = [(s, t) for s, t in events if t >= 0.05]

    # Step 7: falling strength, at least 100 samples apart.
    kept_samples = set(keep_apart([s for s, _ in events], [t for _, t in events], gap=100))
    events = [(s, t) for s, t in events if s in kept_samples]

    # Step 8: drop kept events with |y| below 0.2 x the median |y| of the
    # kept events; the median is taken once, after step 7.
    if events:
        med = float(np.median([t for _, t in events]))
        events = [(s, t) for s, t in events if t >= 0.2 * med]

    return sorted(int(s) for s, _ in events)


def _read_prepared(prepared: Path):
    """Read windows.csv; return rows, the accepted rows and {id: count}.

    The count per record is its number of accepted windows, keyed by record
    id in the order of the first row of each record.
    """
    rows = _read_windows_csv(prepared / "windows.csv")
    accepted = [r for r in rows if r[3] == "ACCEPTED"]
    counts: dict = {}
    for rid, _idx, _start, result in rows:
        counts[rid] = counts.get(rid, 0) + (result == "ACCEPTED")
    return rows, accepted, counts


def _iter_windows(prepared: Path, accepted: list):
    """Yield (row, window) for each accepted window, in windows.csv order.

    One record at a time: ID.win.f64 is little-endian float64, the accepted
    windows of record ID in index order; its size must be the accepted count
    of that record x 40000 bytes. A record without accepted windows has an
    empty file; a missing file is a refusal. Records are processed in the
    order of their first row.
    """
    # Accepted rows grouped by id, records in the order of their first row.
    by_id: dict = {}
    for row in accepted:
        by_id.setdefault(row[0], []).append(row)
    for rid, rec_rows in by_id.items():
        blob = prepared / f"{rid}.win.f64"
        if not blob.is_file():
            raise VerificationError(f"missing {blob}")
        want = len(rec_rows) * WINDOW * 8
        have = blob.stat().st_size
        if have != want:
            raise VerificationError(
                f"{blob} has {have} bytes, expected {len(rec_rows)} accepted "
                f"windows x {WINDOW * 8}")
        data = np.frombuffer(blob.read_bytes(), dtype="<f8")
        if want:
            data = data.reshape(len(rec_rows), WINDOW)
        for row, win in zip(rec_rows, data):
            yield row, win


def _config_index(k) -> int:
    i = int(k)
    if not 0 <= i < len(CONFIGS):
        raise VerificationError(f"config {i} not in 0..{len(CONFIGS) - 1}")
    return i


def cmd_detect(args) -> None:
    prepared = Path(args.prepared)
    out = _out_path(args.out)
    k = _config_index(args.config if args.config is not None else CHOSEN)
    config = CONFIGS[k]

    rows, accepted, counts = _read_prepared(prepared)
    lines = ["id,window,sample"]
    n_events = 0
    # Rows in the order of windows.csv; window is the index column, NOT the
    # position among the accepted windows.
    for (rid, idx, _start, _result), win in _iter_windows(prepared, accepted):
        for s in detect(win, config):
            lines.append(f"{rid},{idx},{s}")
            n_events += 1
    payload = ("\n".join(lines) + "\n").encode("utf-8")
    _atomic_write(out, payload)

    digest = hashlib.sha256(payload).hexdigest()
    print(f"windows read: {len(accepted)}")
    print(f"windows refused: {len(rows) - len(accepted)}")
    print(f"events: {n_events}")
    print(f"config: {k} energy={config[0]} band=({config[1]},{config[2]}) b={config[3]}")
    print(f"sha256: {digest}")


def cmd_time(args) -> None:
    prepared = Path(args.prepared)
    k = _config_index(args.config if args.config is not None else CHOSEN)
    config = CONFIGS[k]

    _rows, _accepted, counts = _read_prepared(prepared)
    total = sum(counts.values())
    if total <= 50:
        # Fewer than 50 accepted windows: nothing survives the warm-up, and
        # zeros would look like a pass. Refuse instead.
        raise VerificationError(
            f"{total} accepted windows: time needs more than 50 so that "
            "windows remain after the 50-window warm-up")
    times_ms: list[float] = []
    for _row, win in _iter_windows(prepared, _accepted):
        t0 = time.perf_counter_ns()
        detect(win, config)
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

    d = sub.add_parser("detect", help="detect events in prepared windows")
    d.add_argument("--prepared", required=True, help="prepared directory")
    d.add_argument("--out", required=True, help="events.csv path, outside the checkout")
    d.add_argument("--config", default=None, help="configuration index 0..11")
    d.set_defaults(func=cmd_detect)

    t = sub.add_parser("time", help="time one detection per window")
    t.add_argument("--prepared", required=True, help="prepared directory")
    t.add_argument("--config", default=None, help="configuration index 0..11")
    t.set_defaults(func=cmd_time)

    args = p.parse_args(argv)
    args.func(args)


if __name__ == "__main__":
    main()