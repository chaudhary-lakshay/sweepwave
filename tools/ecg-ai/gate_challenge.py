#!/usr/bin/env python3
"""Synthetic challenges for the ECG window check, a Python copy of the
DisplayFilter and the distortion measurements of docs/ecg-quality-gate.md.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

An artifact is added to a copy of a window; the result is a test signal,
never ECG data. Positions come from a fixed seed (cell_rng), so a second
run gives identical files. Part 2 copies waveform-core .../signal/
DisplayFilter.kt sample for sample: the same biquad coefficients, Q
1/sqrt(2) or 30 for the notch, the first value of a segment primes the
state, a NaN input gives a NaN output and the filter restarts at the next
finite sample.

The distortion section needs gate_lab.py (resample(x, rate): 10*rate raw
samples of a 10 s window -> 5000 samples at 500 Hz), written by another
worker; it is imported inside distortion() only.

numpy and the standard library only, no scipy. Where the task brief for
this file and the document differ, the document decides. Offline research
only; nothing here touches a device, the app or any default.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
import zlib
from pathlib import Path

import numpy as np

from openecg_desktop import VerificationError

# ---------------------------------------------------------------------------
# Part 1: synthetic challenge cells, in the order of the table of
# docs/ecg-quality-gate.md, section "Synthetic challenges"
# ---------------------------------------------------------------------------

# gap levels are in s; 0 means 1 sample.
CELLS = (
    ("gap", 0.0), ("gap", 0.1), ("gap", 1.0), ("gap", 3.0),
    ("hold", 0.1), ("hold", 0.25), ("hold", 0.5),
    ("hold", 1.0), ("hold", 2.0), ("hold", 3.0),
    ("zero", 0.1), ("zero", 0.5), ("zero", 1.0), ("zero", 2.0), ("zero", 3.0),
    ("clip", 0.95), ("clip", 0.8), ("clip", 0.5),
    ("clip_dither", 0.5),
    ("wander", 1.0), ("wander", 3.0), ("wander", 5.0),
    ("step", 1.0), ("step", 3.0),
    ("mains50", 0.05), ("mains50", 0.1), ("mains50", 0.2), ("mains50", 0.5),
    ("mains60", 0.1), ("mains60", 0.5),
    ("pop", 1.0), ("pop", 3.0),
    ("burst", 0.5), ("burst", 1.0),
)

CELL_NAMES = ("gap", "hold", "zero", "clip", "clip_dither", "wander",
              "step", "mains50", "mains60", "pop", "burst")


def cell_rng(base_id, cell_index):
    """A generator fixed by the window and the cell, so every window and
    cell has its own fixed positions."""
    return np.random.default_rng(
        [17, cell_index, zlib.crc32(base_id.encode("utf-8"))])


def _check_cell(name, level):
    if name not in CELL_NAMES:
        raise VerificationError(f"unknown artifact {name!r}")
    if (name, level) not in CELLS:
        raise VerificationError(
            f"level {level!r} not in CELLS for {name!r}")


def apply(name, level, x, rate, rng):
    """The artifact (name, level) added to a copy of x. x is never changed.
    Returns a new float64 array of the same shape. N = x.size samples
    (10*rate for a window), t = i/rate."""
    _check_cell(name, level)
    x = np.asarray(x, dtype=np.float64)
    y = x.copy()
    N = int(x.size)
    if N == 0:
        raise VerificationError("empty window")
    t = np.arange(N) / float(rate)

    if name in ("gap", "hold", "zero"):
        n = max(1, int(round(level * rate)))
        lo = rate // 2
        hi = N - rate // 2 - n + 1
        if hi <= lo:
            raise VerificationError(
                f"window of {N} at {rate} Hz cannot hold the artifact")
        start = int(rng.integers(lo, hi))
        if name == "gap":
            y[start:start + n] = np.nan
        elif name == "hold":
            y[start:start + n] = x[start - 1]
        else:
            y[start:start + n] = 0.0
    elif name in ("clip", "clip_dither"):
        m = float(np.median(x))
        lim = level * float(np.max(np.abs(x - m)))
        clipped = np.clip(x, m - lim, m + lim)
        if name == "clip_dither":
            limited = (x < m - lim) | (x > m + lim)
            k = int(np.count_nonzero(limited))
            clipped[limited] += rng.integers(-1, 2, k) * 0.003
        y = clipped
    elif name == "wander":
        phase = float(rng.uniform(0.0, 2.0 * math.pi))
        y = x + (level / 2.0) * np.sin(2.0 * math.pi * 0.3 * t + phase)
    elif name == "step":
        start = int(rng.integers(2 * rate, 8 * rate))
        y[start:] = x[start:] + level
    elif name in ("mains50", "mains60"):
        f = 50.0 if name == "mains50" else 60.0
        phase = float(rng.uniform(0.0, 2.0 * math.pi))
        y = x + level * np.sin(2.0 * math.pi * f * t + phase)
    elif name == "pop":
        for _ in range(3):
            start = int(rng.integers(0, N))
            sign = int(rng.choice([-1, 1]))
            y[start:] += sign * level * np.exp(-(t[start:] - t[start]) / 0.2)
    elif name == "burst":
        m = 2 * rate
        start = int(rng.integers(0, N - m + 1))
        noise = rng.standard_normal(m)
        spec = np.fft.rfft(noise)
        freqs = np.fft.rfftfreq(m, d=1.0 / float(rate))
        spec[(freqs < 1.0) | (freqs > 5.0)] = 0.0
        seg = np.fft.irfft(spec, m)
        seg = seg * (level / float(np.sqrt(np.mean(seg * seg))))
        y[start:start + m] += seg
    else:  # unreachable; _check_cell passed
        raise VerificationError(f"unknown artifact {name!r}")
    return y


# ---------------------------------------------------------------------------
# Part 2: a sample-for-sample copy of DisplayFilter.kt
# ---------------------------------------------------------------------------

STAGES = {
    "HP": [("HP", 0.5)],
    "NOTCH": [("NOTCH", 50.0)],
    "LP": [("LP", 40.0)],
    "ALL": [("HP", 0.5), ("NOTCH", 50.0), ("LP", 40.0)],
}


def _biquad(kind, hz, rate):
    """(b0, b1, b2, a1, a2) exactly as the Biquad init of DisplayFilter.kt."""
    q = 30.0 if kind == "NOTCH" else 1.0 / math.sqrt(2.0)
    w = 2.0 * math.pi * hz / float(rate)
    c = math.cos(w)
    alpha = math.sin(w) / (2.0 * q)
    scale = 1.0 / (1.0 + alpha)
    a1 = -2.0 * c * scale
    a2 = (1.0 - alpha) * scale
    if kind == "NOTCH":
        b0 = scale
    elif kind == "HP":
        b0 = (1.0 + c) * scale / 2.0
    else:
        b0 = (1.0 - c) * scale / 2.0
    if kind == "NOTCH":
        b1 = a1
    elif kind == "HP":
        b1 = -2.0 * b0
    else:
        b1 = 2.0 * b0
    b2 = b0
    if not (abs(a2) < 1.0 and 1.0 + a2 > abs(a1)):
        raise VerificationError("Unstable coefficients")
    return b0, b1, b2, a1, a2


class _Biquad:
    """The private Biquad class of DisplayFilter.kt, one section."""

    __slots__ = ("high", "coefs", "primed", "x1", "x2", "y1", "y2")

    def __init__(self, kind, hz, rate):
        self.high = kind == "HP"
        self.coefs = _biquad(kind, hz, rate)
        self.primed = False
        self.x1 = 0.0
        self.x2 = 0.0
        self.y1 = 0.0
        self.y2 = 0.0

    def reset(self):
        self.primed = False
        self.x1 = 0.0
        self.x2 = 0.0
        self.y1 = 0.0
        self.y2 = 0.0

    def next(self, x):
        b0, b1, b2, a1, a2 = self.coefs
        if not self.primed:
            # Assume the first input was constant before this segment.
            self.x1 = x
            self.x2 = x
            # High-pass: y1 = 0; notch and low-pass: y1 = x.
            self.y1 = 0.0 if self.high else x
            self.y2 = self.y1
            self.primed = True
            return self.y1
        y = b0 * x + b1 * self.x1 + b2 * self.x2 - a1 * self.y1 - a2 * self.y2
        self.x2 = self.x1
        self.x1 = x
        self.y2 = self.y1
        self.y1 = y
        return y


class _DisplayFilter:
    """The DisplayFilter class: ordered, regular-rate, restart after a gap."""

    def __init__(self, rate, stages):
        for kind, hz in stages:
            if kind not in ("HP", "LP", "NOTCH"):
                raise VerificationError(f"unknown response {kind!r}")
            if not (math.isfinite(hz) and hz > 0.0 and hz < rate / 2.0):
                raise VerificationError(
                    f"frequency {hz} Hz not in (0, {rate / 2.0})")
        self.sections = [_Biquad(k, h, rate) for k, h in stages]

    def reset(self):
        for s in self.sections:
            s.reset()

    def process(self, value):
        if not math.isfinite(value):
            self.reset()
            return float("nan")
        if not self.sections:
            return value
        x = value
        for s in self.sections:
            x = s.next(x)
            if not math.isfinite(x):
                self.reset()
                return float("nan")
        return x


def display_filter(x, rate, stages):
    """The output of the display stages over x: one array, same shape.
    A NaN input gives a NaN output and the filter restarts at the next
    finite sample (the first value of a segment primes the state)."""
    x = np.asarray(x, dtype=np.float64)
    f = _DisplayFilter(rate, stages)
    out = np.empty(x.size, dtype=np.float64)
    for i in range(x.size):
        out[i] = f.process(x[i])
    return out


# ---------------------------------------------------------------------------
# Part 3: distortion of the display stages and of the resampler
# ---------------------------------------------------------------------------

KINDS = ("narrow", "wide", "st")

# Gaussians relative to the peak: (offset s, amplitude mV, sigma s).
_NARROW_GAUSSIANS = [(0.0, 1.0, 0.012), (0.035, -0.2, 0.010),
                     (0.28, 0.25, 0.045)]
_BEAT = {
    "narrow": _NARROW_GAUSSIANS,
    "wide": [(0.0, 1.2, 0.040), (0.33, -0.4, 0.060)],
    "st": _NARROW_GAUSSIANS,  # narrow Gaussians plus the ST plateau below
}


def _logistic(z):
    return 1.0 / (1.0 + np.exp(-z))


def beat_train(kind, rate, seconds):
    """A clean float64 signal, one beat per second, the peak exactly at
    k + 0.5 s. Sum of Gaussians times a relative amplitude."""
    if kind not in KINDS:
        raise VerificationError(f"unknown beat kind {kind!r}")
    rate = int(rate)
    N = int(round(seconds * rate))
    # One second template, peak at 0.5 s; the train is its tiling.
    tpl = np.zeros(rate, dtype=np.float64)
    tp = np.arange(rate) / float(rate)
    for off, a, s in _BEAT[kind]:
        tpl += a * np.exp(-(tp - (0.5 + off)) ** 2 / (2.0 * s * s))
    if kind == "st":
        tpl += 0.2 * (_logistic((tp - (0.5 + 0.06)) / 0.006)
                      - _logistic((tp - (0.5 + 0.20)) / 0.006))
    return np.tile(tpl, int(math.ceil(N / rate)))[:N]


def _interp(y, pos):
    """Linear interpolation of y at the fractional sample position pos."""
    i = int(math.floor(pos))
    frac = pos - i
    if i < 0:
        return float(y[0])
    if i >= y.size - 1:
        return float(y[-1])
    return float(y[i] * (1.0 - frac) + y[i + 1] * frac)


def shape(y, rate, centre_s):
    """peak_mv, peak_s, width_s, st_mv of the beat near centre_s.

    peak: the largest value within 0.06 s of centre, refined with a
    parabola through three samples (time and value). baseline: the linear
    interpolated value at centre - 0.15 s. width_s: the time between the
    two crossings of baseline + half of (peak - baseline) on each side of
    the peak, linear interpolation. st_mv: the mean of the samples from
    +0.10 to +0.16 s minus the baseline."""
    y = np.asarray(y, dtype=np.float64)
    rate = float(rate)
    i0 = int(round(centre_s * rate))
    half = int(round(0.06 * rate))
    lo = max(0, i0 - half)
    hi = min(y.size - 1, i0 + half)
    i = lo + int(np.argmax(y[lo:hi + 1]))
    # Parabolic refinement through the three samples (time and value).
    if 0 < i < y.size - 1:
        ym, y0, yp = float(y[i - 1]), float(y[i]), float(y[i + 1])
        den = ym - 2.0 * y0 + yp
        if den != 0.0:
            d = 0.5 * (ym - yp) / den
            d = max(-1.0, min(1.0, d))
            peak_mv = y0 - 0.25 * (ym - yp) * d
            peak_s = (i + d) / rate
        else:
            peak_mv, peak_s = y0, i / rate
    else:
        peak_mv, peak_s = float(y[i]), i / rate

    baseline = _interp(y, (centre_s - 0.15) * rate)

    thr = baseline + 0.5 * (peak_mv - baseline)
    # Left crossing, walking down from the peak.
    j = i - 1
    while j > 0 and y[j] >= thr:
        j -= 1
    if y[j] == thr:
        tl = j / rate
    else:
        tl = (j + (thr - y[j]) / (y[j + 1] - y[j])) / rate
    # Right crossing, walking up from the peak.
    k = i + 1
    while k < y.size - 1 and y[k] >= thr:
        k += 1
    if y[k] == thr:
        tr = k / rate
    else:
        tr = (k - 1 + (y[k - 1] - thr) / (y[k - 1] - y[k])) / rate
    width_s = tr - tl

    ia = int(round((centre_s + 0.10) * rate))
    ib = int(round((centre_s + 0.16) * rate))
    ia = max(0, min(ia, y.size - 1))
    ib = max(ia, min(ib, y.size - 1))
    st_mv = float(np.mean(y[ia:ib + 1])) - baseline
    return {"peak_mv": float(peak_mv), "peak_s": float(peak_s),
            "width_s": float(width_s), "st_mv": float(st_mv)}


def _diff_row(path, kind, rate, clean_y, filtered_y, centre_s, shape_rate):
    c = shape(clean_y, shape_rate, centre_s)
    f = shape(filtered_y, shape_rate, centre_s)
    return {
        "path": path,
        "kind": kind,
        "rate": int(rate),
        "peak_pct": 100.0 * (f["peak_mv"] - c["peak_mv"]) / c["peak_mv"],
        "peak_shift_ms": 1000.0 * (f["peak_s"] - c["peak_s"]),
        "width_ms": 1000.0 * (f["width_s"] - c["width_s"]),
        "st_mv": f["st_mv"] - c["st_mv"],
    }


def distortion(rate):
    """Rows for the display stages on a 30 s train (beat at 25.5 s) and
    for the resampler of the analysis path on the 10 s window from 0
    (beat at 5.5 s)."""
    import gate_lab  # written by another worker; used only here

    rate = int(rate)
    rows = []
    for path in ("HP", "NOTCH", "LP", "ALL"):
        stages = STAGES[path]
        for kind in KINDS:
            clean = beat_train(kind, rate, 30.0)
            filt = display_filter(clean, rate, stages)
            rows.append(_diff_row(path, kind, rate, clean, filt, 25.5, rate))
    for kind in KINDS:
        raw = beat_train(kind, rate, 10.0)
        out = np.asarray(gate_lab.resample(raw, rate), dtype=np.float64)
        ref = beat_train(kind, 500, 10.0)
        # Both signals are at 500 Hz; the "rate" field stays the input rate.
        rows.append(_diff_row("RESAMPLE", kind, rate, ref, out, 5.5, 500))
    return rows


def restart(rate):
    """Rows (stage, kind, end, rate, max_diff_mv, settle_s) for the four
    STAGES: a clean 30 s train plus a constant 1.0 mV, with a 1 s gap
    (NaN) against the same filter over the signal without the gap,
    compared only after the gap. Two gap ends per stage and kind, because
    the difference depends on the value where the gap ends: end "rest" is
    the first value after the gap at 15.0 s, end "peak" the first value
    after the gap at 15.5 s, on the QRS peak. With e = round(end_s * rate)
    the missing samples are e - rate .. e - 1 and the comparison starts at
    e, so there are 4 stages x 3 kinds x 2 ends = 24 rows per rate."""
    rate = int(rate)
    N = int(round(30.0 * rate))
    n = rate  # 1 s gap
    rows = []
    for stage in ("HP", "NOTCH", "LP", "ALL"):
        stages = STAGES[stage]
        for kind in KINDS:
            clean = beat_train(kind, rate, 30.0) + 1.0
            for end, end_s in (("rest", 15.0), ("peak", 15.5)):
                e = int(round(end_s * rate))
                gapped = clean.copy()
                gapped[e - n:e] = np.nan
                a = display_filter(gapped, rate, stages)
                b = display_filter(clean, rate, stages)
                d = np.abs(a[e:N] - b[e:N])
                max_diff = float(np.max(d))
                exceed = np.flatnonzero(d >= 0.05)
                # d[0] is already the first value after the gap, so the
                # settle time is the elapsed time of the last exceeding
                # sample.
                if exceed.size == 0:
                    settle_s = 0.0
                elif int(exceed[-1]) == d.size - 1:
                    # Still at or above 0.05 mV at the end of the record:
                    # the whole remaining tail is reported.
                    settle_s = d.size / float(rate)
                else:
                    settle_s = (int(exceed[-1]) + 1) / float(rate)
                rows.append({"stage": stage, "kind": kind, "end": end,
                             "rate": rate,
                             "max_diff_mv": max_diff,
                             "settle_s": float(settle_s)})
    return rows


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

RATES = (257, 360, 500)


def _cmd_distort(args) -> int:
    out = Path(args.out)
    if out.exists():
        print(f"FAIL: --out {args.out} already exists", file=sys.stderr)
        return 2
    try:
        payload = {
            "distortion": [row for r in RATES for row in distortion(r)],
            "restart": [row for r in RATES for row in restart(r)],
        }
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2
    text = json.dumps(payload, sort_keys=True, indent=1) + "\n"
    out.write_text(text, encoding="utf-8")
    print(f"rows: distortion={len(payload['distortion'])} "
          f"restart={len(payload['restart'])}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Synthetic challenges and display distortion, research only")
    sub = parser.add_subparsers(dest="cmd", required=True)
    d = sub.add_parser("distort", help="write the distortion and restart rows")
    d.add_argument("--out", required=True, help="output JSON path")
    d.set_defaults(func=_cmd_distort)
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())