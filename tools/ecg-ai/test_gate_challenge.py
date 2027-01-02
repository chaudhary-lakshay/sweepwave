#!/usr/bin/env python3
"""Stdlib unittest suite for gate_challenge.py.

All inputs are short synthetic signals; no record data is read. The
distortion tests need gate_lab.py (resample), written by another worker;
they fail until that file exists.

Run:  python -m unittest test_gate_challenge -v   (from tools/ecg-ai)
"""

import math
import tempfile
import unittest
from pathlib import Path

import numpy as np

import gate_challenge as gc
from openecg_desktop import VerificationError

RATE = 500
N = 10 * RATE


def window():
    """A 10 s synthetic window in mV, no two neighbours equal."""
    t = np.arange(N) / RATE
    rng = np.random.default_rng(3)
    return (0.8 * np.sin(2.0 * math.pi * 1.1 * t)
            + 0.3 * np.sin(2.0 * math.pi * 7.0 * t + 0.7)
            + 0.01 * rng.standard_normal(N))


def longest_run(y):
    best = cur = 1
    for a, b in zip(y[:-1], y[1:]):
        cur = cur + 1 if b == a else 1
        best = max(best, cur)
    return best


class Cells(unittest.TestCase):
    def test_shape_dtype_and_input_unchanged(self):
        x = window()
        before = x.copy()
        for name, level in gc.CELLS:
            y = gc.apply(name, level, x, RATE, gc.cell_rng("w1", 0))
            self.assertEqual(y.shape, x.shape)
            self.assertEqual(y.dtype, np.float64)
        np.testing.assert_array_equal(x, before)

    def test_same_rng_key_same_result(self):
        x = window()
        for name, level in gc.CELLS:
            a = gc.apply(name, level, x, RATE, gc.cell_rng("w1", 2))
            b = gc.apply(name, level, x, RATE, gc.cell_rng("w1", 2))
            np.testing.assert_array_equal(a, b)

    def test_other_base_id_other_gap_positions(self):
        x = window()
        a = gc.apply("gap", 0.1, x, RATE, gc.cell_rng("winA", 0))
        b = gc.apply("gap", 0.1, x, RATE, gc.cell_rng("winB", 0))
        self.assertNotEqual(
            np.flatnonzero(np.isnan(a))[0], np.flatnonzero(np.isnan(b))[0])

    def test_gap_nan_count(self):
        x = window()
        for level in (0.0, 0.1, 1.0, 3.0):
            y = gc.apply("gap", level, x, RATE, gc.cell_rng("w1", 0))
            self.assertEqual(int(np.count_nonzero(np.isnan(y))),
                             max(1, int(round(level * RATE))))

    def test_hold_run(self):
        x = window()
        self.assertTrue(np.all(np.diff(x) != 0.0))  # no equal neighbours
        level = 0.5
        n = int(round(level * RATE))
        y = gc.apply("hold", level, x, RATE, gc.cell_rng("w1", 1))
        self.assertGreaterEqual(longest_run(y), n + 1)
        # The run of n + 1 equal samples holds the value before the gap.
        runs = np.flatnonzero(np.diff(y) != 0.0)  # run ends
        starts = np.concatenate(([0], runs + 1))
        ends = np.concatenate((runs, [y.size - 1]))
        found = False
        for s0, e0 in zip(starts, ends):
            # The run INCLUDES the sample before the hold, so its first
            # sample keeps the value of x at that same index.
            if e0 - s0 + 1 == n + 1 and y[s0] == x[s0]:
                found = True
        self.assertTrue(found)

    def test_zero_count(self):
        x = window()
        level = 1.0
        n = int(round(level * RATE))
        y = gc.apply("zero", level, x, RATE, gc.cell_rng("w1", 2))
        self.assertEqual(int(np.count_nonzero(y == 0.0)), n)

    def test_clip_bounds_reached_and_monotone_levels(self):
        x = window()
        changed = {}
        for level in (0.95, 0.8, 0.5):
            m = float(np.median(x))
            lim = level * float(np.max(np.abs(x - m)))
            y = gc.apply("clip", level, x, RATE, gc.cell_rng("w1", 3))
            self.assertTrue(np.all(y >= m - lim - 1e-12))
            self.assertTrue(np.all(y <= m + lim + 1e-12))
            self.assertTrue(np.any(np.abs(y - m) >= lim - 1e-12))
            changed[level] = int(np.count_nonzero(y != x))
        self.assertLess(changed[0.95], changed[0.5])

    def test_clip_dither_within_lim_plus_dither(self):
        x = window()
        level = 0.5
        m = float(np.median(x))
        lim = level * float(np.max(np.abs(x - m)))
        y = gc.apply("clip_dither", level, x, RATE, gc.cell_rng("w1", 4))
        self.assertTrue(np.all(y <= m + lim + 0.003 + 1e-12))
        self.assertTrue(np.all(y >= m - lim - 0.003 - 1e-12))

    def test_wander_peak(self):
        x = window()
        level = 3.0
        y = gc.apply("wander", level, x, RATE, gc.cell_rng("w1", 5))
        d = y - x
        self.assertAlmostEqual(float(np.max(np.abs(d))), level / 2.0,
                               delta=0.02 * level / 2.0)

    def test_mains_peak(self):
        x = window()
        for name, level in (("mains50", 0.2), ("mains60", 0.5)):
            y = gc.apply(name, level, x, RATE, gc.cell_rng("w1", 6))
            d = y - x
            self.assertAlmostEqual(float(np.max(np.abs(d))), level,
                                   delta=0.02 * level)

    def test_step(self):
        x = window()
        level = 1.0
        start = int(np.random.default_rng(11).integers(2 * RATE, 8 * RATE))
        y = gc.apply("step", level, x, RATE, np.random.default_rng(11))
        d = y - x
        np.testing.assert_array_equal(d[:start], np.zeros(start))
        np.testing.assert_allclose(d[start:], level, rtol=0, atol=1e-12)

    def test_burst_rms_and_support(self):
        x = window()
        level = 1.0
        start = int(np.random.default_rng(13).integers(0, N - 2 * RATE + 1))
        y = gc.apply("burst", level, x, RATE, np.random.default_rng(13))
        d = y - x
        m = 2 * RATE
        rms = float(np.sqrt(np.mean(d[start:start + m] ** 2)))
        self.assertAlmostEqual(rms, level, places=6)
        outside = np.concatenate((d[:start], d[start + m:]))
        np.testing.assert_array_equal(outside, np.zeros(outside.size))

    def test_pop_bound(self):
        x = window()
        level = 3.0
        y = gc.apply("pop", level, x, RATE, gc.cell_rng("w1", 8))
        self.assertLessEqual(float(np.max(np.abs(y - x))), 3.0 * level + 1e-9)

    def test_pop_zero_before_first_start_and_bounded_peak(self):
        x = np.zeros(5000)
        y = gc.apply("pop", 1.0, x, 500, gc.cell_rng("w1", 9))
        first = int(np.flatnonzero(y != 0.0)[0])  # first pop start
        np.testing.assert_array_equal(y[:first], np.zeros(first))
        peak = float(np.max(np.abs(y)))
        self.assertGreaterEqual(peak, 0.5)
        self.assertLessEqual(peak, 3.0)

    def test_unknown_cell_is_error(self):
        x = window()
        rng = gc.cell_rng("w1", 0)
        with self.assertRaises(VerificationError):
            gc.apply("nope", 1.0, x, RATE, rng)
        with self.assertRaises(VerificationError):
            gc.apply("gap", 0.2, x, RATE, rng)  # not in CELLS


class DisplayFilter(unittest.TestCase):
    def test_constant_input(self):
        c = 0.7
        x = np.full(2 * RATE, c)
        out_hp = gc.display_filter(x, RATE, gc.STAGES["HP"])
        self.assertEqual(float(np.max(np.abs(out_hp))), 0.0)
        for name in ("LP", "NOTCH"):
            out = gc.display_filter(x, RATE, gc.STAGES[name])
            self.assertAlmostEqual(float(out[-1]), c, places=9)

    def test_nan_restarts(self):
        x = np.concatenate((np.full(RATE, 0.3), [np.nan],
                            np.full(RATE, 0.4)))
        out_hp = gc.display_filter(x, RATE, gc.STAGES["HP"])
        self.assertTrue(math.isnan(out_hp[RATE]))
        self.assertEqual(out_hp[RATE + 1], 0.0)  # HP primes at 0
        out_lp = gc.display_filter(x, RATE, gc.STAGES["LP"])
        self.assertTrue(math.isnan(out_lp[RATE]))
        self.assertEqual(out_lp[RATE + 1], 0.4)  # LP primes at the input

    def test_notch_kills_50hz(self):
        t = np.arange(8 * RATE) / RATE
        x = np.sin(2.0 * math.pi * 50.0 * t)
        out = gc.display_filter(x, RATE, gc.STAGES["NOTCH"])
        tail = out[5 * RATE:]
        self.assertLess(float(np.max(np.abs(tail))), 0.05)

    def test_bad_frequency_is_error(self):
        x = np.zeros(100)
        for stages in ([("HP", 0.0)], [("LP", 250.0)], [("NOTCH", 300.0)]):
            with self.assertRaises(VerificationError):
                gc.display_filter(x, RATE, stages)


class ShapeAndDistortion(unittest.TestCase):
    def test_shape_narrow(self):
        y = gc.beat_train("narrow", RATE, 10.0)
        d = gc.shape(y, RATE, 5.5)
        self.assertAlmostEqual(d["peak_mv"], 1.0, delta=0.01)
        self.assertAlmostEqual(d["peak_s"], 5.5, delta=0.001)
        self.assertAlmostEqual(d["width_s"], 2.355 * 0.012, delta=0.002)

    def test_shape_st_level(self):
        y_st = gc.beat_train("st", RATE, 10.0)
        y_narrow = gc.beat_train("narrow", RATE, 10.0)
        self.assertAlmostEqual(gc.shape(y_st, RATE, 5.5)["st_mv"], 0.2,
                               delta=0.03)
        self.assertAlmostEqual(gc.shape(y_narrow, RATE, 5.5)["st_mv"], 0.0,
                               delta=0.05)

    def test_distortion_rows(self):
        rows = gc.distortion(360)
        self.assertEqual(len(rows), 5 * 3)
        paths = {(r["path"], r["kind"]) for r in rows}
        self.assertEqual(len(paths), 15)
        for r in rows:
            self.assertEqual(set(r), {"path", "kind", "rate", "peak_pct",
                                      "peak_shift_ms", "width_ms", "st_mv"})
        hp_st = [r for r in rows if r["path"] == "HP" and r["kind"] == "st"]
        self.assertEqual(len(hp_st), 1)
        self.assertNotEqual(hp_st[0]["st_mv"], 0.0)  # lowered or changed
        res = [r for r in rows if r["path"] == "RESAMPLE"
               and r["kind"] == "wide"]
        self.assertEqual(len(res), 1)
        self.assertLess(abs(res[0]["peak_pct"]), 0.5)

    def test_restart_rows(self):
        rows = gc.restart(360)
        self.assertEqual({r["stage"] for r in rows},
                         {"HP", "NOTCH", "LP", "ALL"})
        self.assertEqual({r["end"] for r in rows}, {"rest", "peak"})
        self.assertEqual(len(rows), 4 * 3 * 2)
        for r in rows:
            self.assertEqual(r["rate"], 360)
            if r["stage"] == "LP":
                self.assertLess(r["settle_s"], 0.1)
            if r["stage"] == "HP" and r["end"] == "peak":
                self.assertGreater(r["max_diff_mv"], 0.3)
                self.assertGreater(r["settle_s"], 0.3)
        # For every kind, the HP restart at the QRS peak differs more than
        # the one at rest.
        for kind in ("narrow", "wide", "st"):
            peak = next(r for r in rows
                        if r["stage"] == "HP" and r["kind"] == kind
                        and r["end"] == "peak")
            rest = next(r for r in rows
                        if r["stage"] == "HP" and r["kind"] == kind
                        and r["end"] == "rest")
            self.assertGreater(peak["max_diff_mv"], rest["max_diff_mv"])

    def test_restart_settle_bounds_lp_hp(self):
        rows = gc.restart(360)
        for r in rows:
            if r["stage"] in ("LP", "HP"):
                self.assertGreaterEqual(r["settle_s"], 0.0)
                self.assertLessEqual(r["settle_s"], 15.0)
        for r in rows:
            if r["stage"] == "HP" and r["end"] == "peak":
                self.assertGreaterEqual(r["settle_s"], 0.3)
                self.assertLessEqual(r["settle_s"], 5.0)


class Main(unittest.TestCase):
    def test_existing_out_is_error(self):
        with tempfile.TemporaryDirectory() as d:
            out = Path(d) / "out.json"
            out.write_text("{}\n", encoding="utf-8")
            self.assertEqual(gc.main(["distort", "--out", str(out)]), 2)


if __name__ == "__main__":
    unittest.main()