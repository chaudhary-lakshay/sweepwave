"""Lab copy of the 10 s window check, with the two experiment candidates.

Implements docs/ecg-quality-gate.md, section "Experiment", task g1: the
window check of EcgWindow.kt (EcgWindowPreparer, EcgMotionMetrics) copied
in meaning sample for sample, plus two opt-in candidates that only change
a decision, never a sample:

- R (repeat): a candidate threshold t replaces the template mismatch in
  the MOTION check. With t given, MOTION fires when inverse kurtosis >
  MAX_INVERSE_KURTOSIS or repeat_mismatch > t; the kurtosis part is always
  the same. repeat_mismatch asks if each beat has a similar partner in the
  same window: per beat the largest Pearson correlation with any OTHER
  beat (the 31-point beats and the 100 Hz signal of EcgMotionMetrics, each
  mean removed, 0 when a beat has no variance), then 1 minus the 25th
  percentile (linear interpolation) of these; fewer than 3 beats gives 2.0.
  Without t the original template mismatch is used.
- H (held): a candidate h_ms adds one refusal, checked after FLAT: HELD
  when a run of at least h_ms of consecutive exactly equal raw samples
  exists (time of the last sample minus the time of the first).

CHOSEN_T and CHOSEN_H are None: the candidates are off, the original check
is the default. Input arrays are never changed and never repaired; an
incomplete or bad window is rejected instead. Offline research only, a
waveform engineering proof of concept; no clinical, diagnostic or
physiological claim, nothing here is called by the app, and no value is
ever synthesized across a gap.

numpy and the standard library only, no scipy. Library only, no command
line.
"""
from __future__ import annotations

import functools

import numpy as np

from openecg_desktop import VerificationError

NS_PER_SECOND = 10 ** 9
OUTPUT_SAMPLES = 5000

# Candidate grids of docs/ecg-quality-gate.md, section "Experiment".
REPEAT_T = (0.04, 0.06, 0.08, 0.10, 0.12, 0.14, 0.16, 0.18, 0.20, 0.25)
HELD_MS = (100, 200, 300, 500)
CHOSEN_T = None  # None = candidate off, the original check
CHOSEN_H = None  # None = candidate off, the original check

# Thresholds of EcgGateThresholds (EcgWindow.kt) under the same names.
MIN_RATE_HZ = 250
MAX_RATE_HZ = 1000
FLAT_SPAN_NS = 2 * NS_PER_SECOND
FLAT_STEP_NS = NS_PER_SECOND // 2
FLAT_RANGE_MV = 0.05
CLIP_RUN_NS = 20_000_000
MAX_RANGE_MV = 10.0
MAX_BASELINE_SPAN_MV = 2.0
MAX_NOISE_RATIO = 0.05
# Chosen on development records only, see docs/ecg-signal-quality.md.
MAX_INVERSE_KURTOSIS = 0.1426
MAX_TEMPLATE_MISMATCH = 0.6740

# Label of a noisy window: the worst 2 s span RMS is at least this share of
# the record's QRS amplitude (docs/ecg-quality-gate.md, "Label of a noisy
# window", a local 6 dB).
NOISE_LABEL_SHARE = 0.177


# ---------------------------------------------------------------------------
# Resampling: windowed sinc onto the exact 500 Hz grid (EcgWindow.kt)
# ---------------------------------------------------------------------------

@functools.lru_cache(maxsize=None)
def _kernel(rate: int):
    """Cached (Jc, W) of the 500 Hz grid for one rate, read-only.

    p = i * rate / 500.0 (the window starts exactly at a sample, so this
    equals i * 0.002 * rate without rounding). widen, half and fc2 as in
    the Kotlin resample(). Only samples INSIDE the window count: the mask
    requires 0 <= J <= n - 1 before the division by the row sum, as in the
    Kotlin loop j from max(0, ceil(p-half)) to min(n-1, floor(p+half)).
    Jc is the index matrix clipped to 0 .. n - 1 (clipped entries are
    multiplied by a zero weight); W holds the already normalised weights.
    """
    n = 10 * rate
    p = np.arange(OUTPUT_SAMPLES) * rate / 500.0
    widen = max(1.0, rate / 500.0)
    half = 32.5 * widen
    fc2 = min(1.0, 500.0 / rate)
    lo = np.ceil(p - half).astype(np.int64)
    hi = np.floor(p + half).astype(np.int64)
    width = int((hi - lo).max()) + 1
    J = lo[:, None] + np.arange(width)[None, :]
    mask = ((np.arange(width)[None, :] <= (hi - lo)[:, None])
            & (J >= 0) & (J <= n - 1))
    d = p[:, None] - J
    w = np.sinc(fc2 * d) * 0.5 * (1.0 + np.cos(np.pi * d / half))
    w = np.where(mask, w, 0.0)
    w = w / w.sum(axis=1)[:, None]
    Jc = np.clip(J, 0, n - 1)
    Jc.setflags(write=False)
    w.setflags(write=False)
    return Jc, w


def resample(x, rate) -> np.ndarray:
    """One 10 s window of raw samples at `rate` Hz as 5000 samples at 500 Hz.

    x holds the raw samples of the window; the window starts exactly at a
    sample, so len(x) must be 10 * rate, else VerificationError. Same
    weights as the Kotlin resample(): windowed sinc, p = i * 0.002 * rate,
    only samples inside the window, divided by the sum of the weights; the
    cached kernel of _kernel(rate) holds the clipped index matrix and the
    already normalised weights. x is never changed.
    """
    x = np.asarray(x, dtype=np.float64)
    rate = int(rate)
    n = x.size
    if n != 10 * rate:
        raise VerificationError(
            f"window holds {n} samples, expected 10 * {rate} = {10 * rate}")
    Jc, W = _kernel(rate)
    return (W * x[Jc]).sum(axis=1)


# ---------------------------------------------------------------------------
# The 100 Hz helpers of EcgMotionMetrics, edge behaviour included
# ---------------------------------------------------------------------------

def _edge_pad(y, h: int) -> np.ndarray:
    """y with h copies of each edge value (the Kotlin edge())."""
    return np.concatenate((np.full(h, y[0]), y, np.full(h, y[-1])))


def _ma(y, n: int) -> np.ndarray:
    """Moving mean, edge values repeated; n odd; direct sum per output."""
    y = np.asarray(y, dtype=np.float64)
    n = int(n)
    h = n // 2
    padded = _edge_pad(y, h)
    sw = np.lib.stride_tricks.sliding_window_view(padded, n)
    return sw.sum(axis=1) / n


def _ma_sq(y, n: int) -> np.ndarray:
    """Moving mean of the squares, edge values repeated; n odd.

    The sums are direct, so the result is never negative (the Kotlin maSq).
    """
    y = np.asarray(y, dtype=np.float64)
    n = int(n)
    h = n // 2
    padded = _edge_pad(y, h)
    sw = np.lib.stride_tricks.sliding_window_view(padded, n)
    return (sw * sw).sum(axis=1) / n


def _rmed(y, n: int) -> np.ndarray:
    """Running median with edge padding; n odd; sorted window per output.

    Output i is the middle of the sorted window edge(y, i-h) .. edge(y, i+h),
    exactly the Kotlin rmed().
    """
    y = np.asarray(y, dtype=np.float64)
    n = int(n)
    h = n // 2
    padded = _edge_pad(y, h)
    sw = np.lib.stride_tricks.sliding_window_view(padded, n)
    return np.sort(sw, axis=1)[..., h]


def _median(scratch) -> float:
    """Median; for an even count, the mean of the two middle values."""
    s = np.sort(np.asarray(scratch, dtype=np.float64))
    if s.size % 2 == 1:
        return float(s[s.size // 2])
    return float((s[s.size // 2 - 1] + s[s.size // 2]) / 2.0)


# ---------------------------------------------------------------------------
# Motion measures on the 5000-sample 500 Hz output (EcgMotionMetrics)
# ---------------------------------------------------------------------------

def _motion(out: np.ndarray):
    """(inverse_kurtosis, template_mismatch, repeat_mismatch) of one window.

    As EcgMotionMetrics.compute() plus candidate R. When the scale of d is
    <= 0 the Kotlin code returns (9.0, 9.0) and repeat_mismatch is 9.0 too.
    """
    out = np.asarray(out, dtype=np.float64)
    # 1000 samples at 100 Hz: sum of each five output samples over 5.
    y = out.reshape(1000, 5).sum(axis=1) / 5.0
    b = _rmed(_rmed(y, 21), 61)
    d = y - b
    # scale = median of the five 2 s block ranges of d.
    scales = np.sort(np.array([
        float(d[blk * 200:(blk + 1) * 200].max()
              - d[blk * 200:(blk + 1) * 200].min())
        for blk in range(5)]))
    if scales[2] <= 0.0:
        return 9.0, 9.0, 9.0
    ma3 = _ma(y, 3)
    ma13 = _ma(y, 13)
    q = ma3 - ma13
    # inverseKurtosis from the seven 4 s spans, start every 1 s.
    min_k = float("inf")
    for start in range(0, 601, 100):
        seg = q[start:start + 400]
        s = seg - seg.mean()
        m2 = float((s * s).mean())
        m4 = float((s * s * s * s).mean())
        k = m4 / (m2 * m2) if m2 > 0.0 else 0.0
        if k < min_k:
            min_k = k
    inverse_kurtosis = 1.0 / max(min_k, 1e-3)
    # Envelope e = sqrt(ma(q*q, 11)); q*q >= 0 and the sums are direct, so
    # the argument of sqrt is never negative.
    e = np.sqrt(_ma_sq(q, 11))
    tops = np.sort(np.array([
        float(e[blk * 200:(blk + 1) * 200].max()) for blk in range(5)]))
    top = tops[2]
    # Greedy peak picking on e, 50 samples excluded around each peak.
    ee = e.copy()
    peaks = []
    while True:
        idx = int(np.argmax(ee))  # the first maximum wins, as the Kotlin scan
        v = float(ee[idx])
        if v < 0.4 * top or v <= 0.0:
            break
        peaks.append(idx)
        ee[max(0, idx - 25):min(ee.size, idx + 26)] = 0.0
    # 31-sample beats fully inside the 1000 samples.
    beat_idx = [p for p in peaks if p >= 15 and p + 16 <= 1000]
    beats = (np.array([d[p - 15:p + 16] for p in beat_idx])
             if beat_idx else np.empty((0, 31)))
    if beats.shape[0] < 3:
        return inverse_kurtosis, 2.0, 2.0
    n_beats = beats.shape[0]
    # Per-column median over the beats (even count: mean of the middle two).
    t = np.median(beats, axis=0)
    t = t - t.mean()
    t_energy = float((t * t).sum())
    # Mean-removed beats and their energies.
    zm = beats - beats.mean(axis=1, keepdims=True)
    energy = (zm * zm).sum(axis=1)
    # Correlation of each mean-removed beat with the template.
    dot = zm @ t
    den = np.sqrt(energy * t_energy)
    r = np.sort(dot / np.where(den > 0.0, den, 1.0))
    # 25th percentile, linear interpolation at position 0.25 * (n - 1).
    pos = 0.25 * (n_beats - 1)
    lo = int(pos)
    p25 = r[lo] + (r[min(lo + 1, n_beats - 1)] - r[lo]) * (pos - lo)
    template_mismatch = 1.0 - p25
    # Candidate R: per beat the largest correlation with any OTHER beat,
    # 0 when a beat has no variance; 1 - the 25th percentile.
    gram = zm @ zm.T
    prod = np.sqrt(energy[:, None] * energy[None, :])
    corr = np.where(prod > 0.0, gram / np.where(prod > 0.0, prod, 1.0), 0.0)
    np.fill_diagonal(corr, -np.inf)
    best = corr.max(axis=1)
    repeat_mismatch = 1.0 - float(np.percentile(best, 25))
    return inverse_kurtosis, float(template_mismatch), float(repeat_mismatch)


def measure(x, rate) -> dict:
    """All engineering measures of one candidate window, mV unless named.

    Keys: "out" (the 5000 samples at 500 Hz), "range", "lowest_span",
    "extreme_run_ms", "baseline_span", "noise_ratio", "inverse_kurtosis",
    "template_mismatch", "repeat_mismatch", "held_run_ms". Same definitions
    as the Kotlin for the first seven after "out". Time of raw sample i is
    i / rate seconds; the 2 s spans are half open on the 0.5 s grid and are
    compared as integers (2 * i against k * rate and (k + 4) * rate). A run
    length is the time of the last sample of the run minus the time of the
    first. x is never changed.
    """
    x = np.asarray(x, dtype=np.float64)
    rate = int(rate)
    n = x.size
    out = resample(x, rate)
    idx = np.arange(n)
    # range: window max minus min.
    hi_v = float(x.max())
    lo_v = float(x.min())
    rng = hi_v - lo_v
    # lowest_span: smallest max-min of the raw 2 s spans on the 0.5 s grid.
    lowest = float("inf")
    for k in range(17):
        lo = k * rate
        hi = (k + 4) * rate
        m = (2 * idx >= lo) & (2 * idx < hi)
        if m.any():
            lowest = min(lowest, float(x[m].max() - x[m].min()))
    # extreme_run_ms: longest run of consecutive samples equal to the window
    # maximum or the window minimum; a run has one value only.
    best_run = 0.0
    i = 0
    while i < n:
        if not (x[i] == hi_v or x[i] == lo_v):
            i += 1
            continue
        v = x[i]
        j = i
        while j + 1 < n and x[j + 1] == v:
            j += 1
        best_run = max(best_run, (j - i) * 1000.0 / rate)
        i = j + 1
    # baseline_span: largest minus smallest median of the ten 500-sample blocks.
    block_medians = np.median(out.reshape(10, 500), axis=1)
    baseline_span = float(block_medians.max() - block_medians.min())
    # noise_ratio: noise / scale on the output. r[idx] = out[idx] - mean of
    # the 11 samples around it, for idx 5 .. 4994; noise = the LARGEST
    # median |r| over the seventeen 2 s spans sliding by 0.5 s; scale =
    # median of the five 2 s block ranges; the ratio is 0 when scale is 0.
    residuals = np.abs(out - _ma(out, 11))  # element idx is output sample idx
    noise = 0.0
    for k in range(17):
        # The Kotlin residuals array starts at idx 5, so lo/hi there map to
        # lo + 5 / hi + 5 here.
        lo = max(5, k * 250)
        hi = min(4995, k * 250 + 1000)
        noise = max(noise, _median(residuals[lo:hi]))
    ranges = np.array([float(out[b * 1000:(b + 1) * 1000].max()
                             - out[b * 1000:(b + 1) * 1000].min())
                       for b in range(5)])
    scale = _median(ranges)
    noise_ratio = 0.0 if scale == 0.0 else noise / scale
    inv, tmpl, repeat = _motion(out)
    # held_run_ms: longest run of consecutive exactly equal raw samples,
    # any value.
    if n == 1:
        held = 0.0
    else:
        eq = x[1:] == x[:-1]
        if bool(eq.any()):
            edge = np.diff(np.concatenate(([False], eq, [False])).astype(np.int8))
            starts = np.flatnonzero(edge == 1)
            ends = np.flatnonzero(edge == -1)
            held = float((ends - starts).max()) * 1000.0 / rate
        else:
            held = 0.0
    return {
        "out": out,
        "range": rng,
        "lowest_span": lowest,
        "extreme_run_ms": best_run,
        "baseline_span": baseline_span,
        "noise_ratio": noise_ratio,
        "inverse_kurtosis": inv,
        "template_mismatch": tmpl,
        "repeat_mismatch": repeat,
        "held_run_ms": held,
    }


# ---------------------------------------------------------------------------
# The decision
# ---------------------------------------------------------------------------

def decide_from(measures: dict, t=None, h_ms=None):
    """The decision from stored measures; decide() calls this.

    Returns ("ACCEPTED", measures) or (name of the first failing check,
    measures). The order is the Kotlin one, with the candidate HELD after
    FLAT: FLAT, HELD, CLIPPED, RANGE_TOO_LARGE, BASELINE_UNSTABLE, NOISY,
    MOTION. A value exactly at a limit behaves as in the Kotlin: FLAT is
    lowest_span < FLAT_RANGE_MV, CLIPPED is extreme_run >= CLIP_RUN_NS, the
    rest are strict "greater than" comparisons. With t None MOTION uses
    template_mismatch > MAX_TEMPLATE_MISMATCH; with t given it uses
    repeat_mismatch > t. The kurtosis part is always the same.
    """
    if measures["lowest_span"] < FLAT_RANGE_MV:
        return "FLAT", measures
    if h_ms is not None and measures["held_run_ms"] >= h_ms:
        return "HELD", measures
    if measures["extreme_run_ms"] * 1e6 >= CLIP_RUN_NS:
        return "CLIPPED", measures
    if measures["range"] > MAX_RANGE_MV:
        return "RANGE_TOO_LARGE", measures
    if measures["baseline_span"] > MAX_BASELINE_SPAN_MV:
        return "BASELINE_UNSTABLE", measures
    if measures["noise_ratio"] > MAX_NOISE_RATIO:
        return "NOISY", measures
    if measures["inverse_kurtosis"] > MAX_INVERSE_KURTOSIS:
        return "MOTION", measures
    if t is None:
        if measures["template_mismatch"] > MAX_TEMPLATE_MISMATCH:
            return "MOTION", measures
    else:
        if measures["repeat_mismatch"] > t:
            return "MOTION", measures
    return "ACCEPTED", measures


def decide(x, rate, t=None, h_ms=None):
    """(result, measures) for one candidate window; measures None when the
    window has a NaN or an infinite sample.

    result is "ACCEPTED" or the name of the first failing check. The whole
    window is checked for NaN before finiteness, as in the Kotlin
    EcgWindowPreparer. x is never changed and never repaired.
    """
    x = np.asarray(x, dtype=np.float64)
    if bool(np.isnan(x).any()):
        return "MISSING_SAMPLE", None
    if bool(np.isinf(x).any()):
        return "NONFINITE_SAMPLE", None
    return decide_from(measure(x, rate), t=t, h_ms=h_ms)


# ---------------------------------------------------------------------------
# The label of a noisy window (docs/ecg-quality-gate.md)
# ---------------------------------------------------------------------------

def added_noise(noise, rate) -> float:
    """Largest over the seventeen 2 s spans (0.5 s grid) of the RMS of the
    span about its own mean; same units as the input. Raw samples at rate."""
    noise = np.asarray(noise, dtype=np.float64)
    rate = int(rate)
    idx = np.arange(noise.size)
    worst = 0.0
    for k in range(17):
        m = (2 * idx >= k * rate) & (2 * idx < (k + 4) * rate)
        if m.any():
            seg = noise[m]
            rms = float(np.sqrt(np.mean((seg - seg.mean()) ** 2)))
            worst = max(worst, rms)
    return worst


def is_noisy(noise, rate, amplitude) -> bool:
    """True when added_noise >= 0.177 * amplitude; amplitude <= 0 is an error."""
    amplitude = float(amplitude)
    if amplitude <= 0.0:
        raise VerificationError(
            f"QRS amplitude must be positive, got {amplitude}")
    return added_noise(noise, rate) >= NOISE_LABEL_SHARE * amplitude