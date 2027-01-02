#!/usr/bin/env python3
"""Stdlib unittest suite for gate_lab.py.

Hand-made signals only: one Gaussian beat per second (kind "N" narrow,
kind "V" wide) plus 0.002 mV seeded noise, and small artifacts on top.
Fixed seeds; no record data and no openecg package are needed. Where a
bound depends on rounding this file avoids it and uses bounds derived by
hand.

Run:  python -m unittest test_gate_lab -v   (from tools/ecg-ai)
"""

import unittest

import numpy as np

import gate_lab as gl
from openecg_desktop import VerificationError

SEED = 20250501


def beats(kinds, rate, seed=SEED):
    """A clean 10 s window, one Gaussian beat per second, plus 0.002 mV noise.

    kind "N": narrow, sd 12 ms, 1 mV. kind "V": wide, sd 40 ms, -1.5 mV.
    One character per second, beat centred at s + 0.5 s.
    """
    n = 10 * rate
    t = np.arange(n) / rate
    rng = np.random.default_rng(seed)
    x = rng.normal(0.0, 0.002, n)
    for s, kind in enumerate(kinds):
        if kind == "N":
            sd, amp = 0.012, 1.0
        elif kind == "V":
            sd, amp = 0.040, -1.5
        else:
            raise ValueError(f"unknown beat kind {kind}")
        x = x + amp * np.exp(-0.5 * ((t - (s + 0.5)) / sd) ** 2)
    return x


class TestCleanWindows(unittest.TestCase):
    def test_clean_n_accepted_original(self):
        for rate in (257, 360, 500):
            result, _m = gl.decide(beats("N" * 10, rate), rate)
            self.assertEqual(result, "ACCEPTED", f"rate {rate}")

    def test_clean_n_accepted_with_t(self):
        for rate in (257, 360, 500):
            result, _m = gl.decide(beats("N" * 10, rate), rate, t=0.16)
            self.assertEqual(result, "ACCEPTED", f"rate {rate}")

    def test_alternating_n_v(self):
        x = beats("NVNVNVNVNV", 500)
        m = gl.measure(x, 500)
        # The two kinds each find a partner of their own kind, so repeat is
        # small; the mixed median template makes template_mismatch larger.
        self.assertLess(m["repeat_mismatch"], 0.16)
        self.assertLess(m["repeat_mismatch"], m["template_mismatch"])

    def test_lowpass_noise_refused(self):
        # Moving average of seeded white noise, about 1 to 8 Hz, 1 mV.
        rate = 500
        rng = np.random.default_rng(SEED + 1)
        w = rng.normal(0.0, 1.0, 10 * rate)
        sw = np.lib.stride_tricks.sliding_window_view(w, rate // 4)
        noise = sw.mean(axis=1)  # 9876 samples, 0.25 s average
        noise = noise * (1.0 / noise.std())
        x = np.zeros(10 * rate)
        x[:noise.size] = noise
        # A lowpass Gaussian signal has near-Gaussian fast differences:
        # kurtosis about 3, inverse kurtosis about 0.33 > 0.1426, so MOTION
        # on the kurtosis part, which no candidate changes.
        for t in (None, 0.16):
            result, _m = gl.decide(x, rate, t=t)
            self.assertEqual(result, "MOTION", f"t={t}")


class TestResample(unittest.TestCase):
    def test_constant_stays_constant(self):
        for rate in (257, 500):
            out = gl.resample(np.full(10 * rate, 2.5), rate)
            self.assertLess(float(np.max(np.abs(out - 2.5))), 1e-12)

    def test_sine_5hz_at_257(self):
        rate = 257
        n = 10 * rate
        t = np.arange(n) / rate
        out = gl.resample(np.sin(2.0 * np.pi * 5.0 * t), rate)
        # The renormalised edges (about 65 ms at each end) are less
        # accurate; compare the interior 1 s to 9 s only.
        i = np.arange(500, 4500)
        exact = np.sin(2.0 * np.pi * 5.0 * i / 500.0)
        self.assertLess(float(np.max(np.abs(out[i] - exact))), 1e-3)

    def test_identity_at_500(self):
        x = beats("N" * 10, 500)
        out = gl.resample(x, 500)
        # p is exact, so only the sinc(d) at d = +/-1, +/-2, ... leak:
        # sinc(1) = 1.2246e-16, far below 1e-9.
        self.assertLess(float(np.max(np.abs(out - x))), 1e-9)

    def test_single_edge_sample_and_kernel_width(self):
        # x = zeros at 360 Hz with x[0] = 1: only samples inside the
        # window count, out[1] from a plain Python loop over j in 0..n-1
        # with |p - j| <= 32.5 for p = 1 * 360 / 500, divided by the sum.
        rate = 360
        n = 10 * rate
        x = np.zeros(n)
        x[0] = 1.0
        out = gl.resample(x, rate)
        p = 1 * rate / 500.0
        half = 32.5
        num = 0.0
        den = 0.0
        for j in range(n):
            if abs(p - j) <= half:
                d = p - j
                w = np.sinc(d) * 0.5 * (1.0 + np.cos(np.pi * d / half))
                num += w * x[j]
                den += w
        expected = num / den
        self.assertLess(abs(float(out[1]) - expected), 1e-12)
        # The widest per-output window is about 66 samples, not thousands.
        self.assertLessEqual(gl._kernel(rate)[1].shape[1], 70)

    def test_wrong_length(self):
        with self.assertRaises(VerificationError):
            gl.resample(np.zeros(10 * 257 - 1), 257)


class TestGates(unittest.TestCase):
    def test_flat_zeros(self):
        result, m = gl.decide(np.zeros(10 * 500), 500)
        self.assertEqual(result, "FLAT")
        self.assertEqual(m["lowest_span"], 0.0)

    def test_clipped(self):
        x = beats("N" * 10, 500)
        top = float(x.max())
        x[1200:1216] = top  # 16 equal samples at the maximum: 30 ms
        result, m = gl.decide(x, 500)
        self.assertAlmostEqual(m["extreme_run_ms"], 15.0 / 500.0 * 1000.0)
        self.assertEqual(result, "CLIPPED")

    def test_range_too_large(self):
        x = beats("N" * 10, 500)
        x[1234] += 12.0  # a single spike, no run
        result, m = gl.decide(x, 500)
        self.assertGreater(m["range"], gl.MAX_RANGE_MV)
        self.assertEqual(result, "RANGE_TOO_LARGE")

    def test_baseline_step(self):
        x = beats("N" * 10, 500)
        x[2500:] += 3.0  # a step of 3 mV in the middle
        result, m = gl.decide(x, 500)
        self.assertGreater(m["baseline_span"], gl.MAX_BASELINE_SPAN_MV)
        self.assertEqual(result, "BASELINE_UNSTABLE")

    def test_noisy_50hz(self):
        x = beats("N" * 10, 500)
        t = np.arange(x.size) / 500.0
        x = x + 0.3 * np.sin(2.0 * np.pi * 50.0 * t)
        result, m = gl.decide(x, 500)
        self.assertGreater(m["noise_ratio"], gl.MAX_NOISE_RATIO)
        self.assertEqual(result, "NOISY")

    def test_order_clipped_before_noisy(self):
        x = beats("N" * 10, 500)
        t = np.arange(x.size) / 500.0
        x = x + 0.3 * np.sin(2.0 * np.pi * 50.0 * t)
        top = float(x.max())
        x[1200:1216] = top  # clipped at the top of the noisy signal: 30 ms
        result, _m = gl.decide(x, 500)
        self.assertEqual(result, "CLIPPED")

    def test_held(self):
        x = beats("N" * 10, 500)
        i0, i1 = 1100, 1225  # between the beats at 1.5 s and 2.5 s
        x[i0:i1] = 0.07
        m = gl.measure(x, 500)
        # 125 equal samples: time of last minus first = 124/500 s = 248 ms.
        self.assertAlmostEqual(m["held_run_ms"], 124.0 / 500.0 * 1000.0)
        result, _m = gl.decide(x, 500)
        self.assertEqual(result, "ACCEPTED")
        result, _m = gl.decide(x, 500, h_ms=200)
        self.assertEqual(result, "HELD")
        result, _m = gl.decide(x, 500, h_ms=300)
        self.assertEqual(result, "ACCEPTED")

    def test_nan_before_inf(self):
        x = beats("N" * 10, 500)
        x[7] = np.nan
        x[99] = np.inf
        result, measures = gl.decide(x, 500)
        self.assertEqual(result, "MISSING_SAMPLE")
        self.assertIsNone(measures)
        x = beats("N" * 10, 500)
        x[99] = np.inf
        result, measures = gl.decide(x, 500)
        self.assertEqual(result, "NONFINITE_SAMPLE")
        self.assertIsNone(measures)

    def test_input_unchanged_and_out_identical(self):
        x = beats("N" * 10, 500)
        x_copy = x.copy()
        result, m1 = gl.decide(x, 500)
        self.assertEqual(result, "ACCEPTED")
        _r2, m2 = gl.decide(x, 500, t=0.16, h_ms=200)
        np.testing.assert_array_equal(x, x_copy)
        np.testing.assert_array_equal(m1["out"], m2["out"])


class TestNoiseLabel(unittest.TestCase):
    def test_constant_gives_zero(self):
        self.assertAlmostEqual(gl.added_noise(np.full(5000, 0.7), 500), 0.0,
                               places=12)

    def test_sine_in_one_span(self):
        # Span k=2 covers samples 500..1499 at 500 Hz (2 s on the 0.5 s
        # grid); 100 whole periods of 50 Hz have RMS a/sqrt(2) about their
        # mean.
        a = 0.5
        noise = np.zeros(5000)
        i = np.arange(500, 1500)
        noise[i] = a * np.sin(2.0 * np.pi * 50.0 * i / 500.0)
        self.assertAlmostEqual(gl.added_noise(noise, 500), a / np.sqrt(2.0),
                               places=2)

    def test_is_noisy_at_below_above(self):
        noise = np.zeros(5000)
        i = np.arange(500, 1500)
        noise[i] = 0.5 * np.sin(2.0 * np.pi * 50.0 * i / 500.0)
        added = gl.added_noise(noise, 500)
        limit = added / gl.NOISE_LABEL_SHARE
        # At the limit the spec is added >= 0.177 * amplitude; the product
        # can round either way, so compare against the same expression.
        self.assertEqual(gl.is_noisy(noise, 500, limit),
                         added >= gl.NOISE_LABEL_SHARE * limit)
        self.assertTrue(gl.is_noisy(noise, 500, limit * 0.99))   # below it
        self.assertFalse(gl.is_noisy(noise, 500, limit * 1.01))  # above it

    def test_is_noisy_bad_amplitude(self):
        with self.assertRaises(VerificationError):
            gl.is_noisy(np.zeros(5000), 500, 0.0)
        with self.assertRaises(VerificationError):
            gl.is_noisy(np.zeros(5000), 500, -1.0)


class TestChoices(unittest.TestCase):
    def test_chosen_are_none(self):
        self.assertIsNone(gl.CHOSEN_T)
        self.assertIsNone(gl.CHOSEN_H)


if __name__ == "__main__":
    unittest.main()