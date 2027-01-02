"""Synthetic checks for qrs_refine.py, per docs/ecg-qrs-timing-noise.md.

Every expected value is worked out by hand in a comment or is obvious
from the construction. The pulse helper is imported from
test_qrs_detect.py; nothing is copied from qrs_detect.py.

No annotation, class file, record name or label is used anywhere here.
No shell was available when this file was written: it states what the
code must do, it does not claim to pass.
"""
from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import numpy as np

from openecg_desktop import VerificationError
import qrs_detect
import qrs_refine
from qrs_detect import CHOSEN, CONFIGS, detect
from qrs_refine import (CHOSEN_N, CHOSEN_T, N_RULES, T_RULES, band, move,
                        refine, reject)
from test_qrs_detect import SIGMA_NARROW, pulse_window

WINDOW = 5000
TOL_NARROW = 5


def assert_matches(testcase, found, centres, tol):
    """Same count, each found sample within tol of one centre, one per centre."""
    testcase.assertEqual(len(found), len(centres),
                         f"found {found}, expected one per {centres}")
    for c in centres:
        testcase.assertTrue(
            any(abs(f - c) <= tol for f in found),
            f"no event within {tol} samples of {c}; found {found}",
        )


class TestRules00(unittest.TestCase):
    def test_rules_0_0_equal_detect_several_seeds(self):
        # N0 and T0 are off: refine must return exactly the detect() list,
        # on random noise plus beats, for several seeds.
        centres = [500, 1300, 2100, 2900, 3700, 4500]
        beats = [(c, 1.0, SIGMA_NARROW) for c in centres]
        for seed in (1, 2, 3):
            x = pulse_window(beats, noise=0.01, seed=seed)
            with self.subTest(seed=seed):
                self.assertEqual(refine(x, "N0", "T0"), detect(x, CONFIGS[CHOSEN]))
        # The defaults are rules 0 and 0 as well.
        self.assertEqual(CHOSEN_N, 0)
        self.assertEqual(CHOSEN_T, 0)
        x = pulse_window(beats)
        self.assertEqual(refine(x), detect(x, CONFIGS[CHOSEN]))


class TestBand(unittest.TestCase):
    def test_band_uses_chosen_config(self):
        # band(x) is qrs_detect._bandpass with CONFIGS[CHOSEN].
        x = pulse_window([(2500, 1.0, SIGMA_NARROW)], noise=0.01, seed=7)
        y = band(x)
        expected = qrs_detect._bandpass(x, CONFIGS[CHOSEN][1], CONFIGS[CHOSEN][2])
        self.assertTrue(np.array_equal(y, expected))


class TestReject(unittest.TestCase):
    def _y(self, points):
        y = np.zeros(WINDOW)
        for s, v in points:
            y[s] = v
        return y

    def test_lone_spike_kept_by_all_rules(self):
        # One spike of 1 at 2500 in zeros: strength 1.0, median 1.0, flank
        # 0.0. Every rule keeps it.
        y = self._y([(2500, 1.0)])
        for rule in N_RULES:
            with self.subTest(rule=rule):
                self.assertEqual(reject(y, [2500], rule), [2500])

    def test_n1_exactly_03_median_kept_just_below_dropped(self):
        # Strengths 1.0, 1.0, 0.3: the median over the ORIGINAL events is
        # 1.0, so 0.3 >= 0.3 x 1.0 is kept by N1; 0.2999999999 is just
        # below and dropped.
        hi = self._y([(1000, 1.0), (2500, 1.0), (4000, 0.3)])
        self.assertEqual(reject(hi, [1000, 2500, 4000], "N1"), [1000, 2500, 4000])
        below = self._y([(1000, 1.0), (2500, 1.0), (4000, 0.2999999999)])
        self.assertEqual(reject(below, [1000, 2500, 4000], "N1"), [1000, 2500])

    def test_median_over_original_events(self):
        # Strengths 1.0, 1.0, 0.3, 0.15, 0.02: the median over the original
        # events is 0.3, so the N1 threshold is 0.09 and 0.15 is kept. A
        # median over the KEPT events would be 1.0, threshold 0.3, and 0.15
        # would drop - this test tells the two apart.
        y = self._y([(1000, 1.0), (2000, 1.0), (3000, 0.3),
                     (4000, 0.15), (4500, 0.02)])
        self.assertEqual(reject(y, [1000, 2000, 3000, 4000, 4500], "N1"),
                         [1000, 2000, 3000, 4000])

    def test_n3_flank_exactly_strength_over_3_kept_just_more_dropped(self):
        # Strength 3.0 at 2500, flank samples (2375..2440 and 2560..2625)
        # all 1.0: flank RMS exactly 1.0 = 3.0 / 3, so N3 keeps. With the
        # flank at 1.0 + 1e-9 the RMS is just more and the event drops.
        keep = np.zeros(WINDOW)
        keep[2375:2441] = 1.0
        keep[2560:2626] = 1.0
        keep[2500] = 3.0
        self.assertEqual(reject(keep, [2500], "N3"), [2500])
        drop = np.zeros(WINDOW)
        drop[2375:2441] = 1.0 + 1e-9
        drop[2560:2626] = 1.0 + 1e-9
        drop[2500] = 3.0
        self.assertEqual(reject(drop, [2500], "N3"), [])

    def test_samples_near_another_event_left_out_of_flank(self):
        # Event at 2500 with strength 3.0. Samples 2560..2625 of its flank
        # are within 50 of the other event at 2600 and must be left out.
        # They hold 10.0; the remaining flank 2375..2440 (66 samples, at
        # least 30) holds 0.0, so the flank RMS is 0 and the event is kept.
        # Without the exclusion the RMS would be sqrt(50) ~ 7.07 and the
        # event would drop.
        y = np.zeros(WINDOW)
        y[2560:2626] = 10.0
        y[2500] = 3.0
        y[2600] = 3.0
        self.assertEqual(reject(y, [2500, 2600], "N3"), [2500, 2600])

    def test_fewer_than_30_flank_samples_keeps(self):
        # The flank band of the event at 2500 is 2375..2440 and
        # 2560..2625. Other events at 2380, 2400, 2420, 2440 and 2580,
        # 2600, 2620 (each excluding +/-50 around itself) cover every
        # flank sample, so fewer than 30 samples are left and N3 keeps
        # the event even though y is huge (5.0) over the whole flank band:
        # without the exception the RMS would be 5.0 and 1.0 < 15 would
        # drop it.
        y = np.zeros(WINDOW)
        y[2375:2441] = 5.0
        y[2560:2626] = 5.0
        y[2500] = 1.0
        others = [2380, 2400, 2420, 2440, 2580, 2600, 2620]
        for t in others:
            y[t] = 1.0
        self.assertIn(2500, reject(y, [2500] + others, "N3"))

    def test_window_ends_only_existing_samples_count(self):
        # Event at 100: the left flank band -25..40 has only the existing
        # samples 0..40 (41 of them), the right band is 160..225.
        # All existing flank samples 0.0, strength 1.0: flank 0, kept.
        keep = np.zeros(WINDOW)
        keep[100] = 1.0
        self.assertEqual(reject(keep, [100], "N3"), [100])
        # The same event with the existing left samples 0..40 at 30.0:
        # RMS over the 107 existing flank samples is sqrt(41*900/107)
        # ~ 18.6 and 1.0 < 3 x 18.6, so it drops. Ignoring the (partial)
        # left band would give flank 0 and keep it - the two differ.
        drop = np.zeros(WINDOW)
        drop[0:41] = 30.0
        drop[100] = 1.0
        self.assertEqual(reject(drop, [100], "N3"), [])

    def test_small_narrow_beside_large_wide_n1_keeps_n2_drops(self):
        # A small event of strength 0.35 between two large events of
        # strength 1.0: the median is 1.0, so the strength is exactly
        # 0.35 x median. N1 (0.3) keeps it, N2 (0.4) drops it.
        y = self._y([(1500, 1.0), (2000, 0.35), (2500, 1.0)])
        samples = [1500, 2000, 2500]
        self.assertEqual(reject(y, samples, "N1"), samples)
        self.assertEqual(reject(y, samples, "N2"), [1500, 2500])

    def _flank_y(self, flank, event_value):
        """Events at 1000 and 4000 of 1.0, an event at 2500 of
        event_value, and the flank bands of 2500 (2375..2440 and
        2560..2625) at flank; the rest is zero."""
        y = np.zeros(WINDOW)
        y[2375:2441] = flank
        y[2560:2626] = flank
        y[1000] = 1.0
        y[2500] = event_value
        y[4000] = 1.0
        return y

    def test_small_event_quiet_flank_n7_n8_n9_keep_n1_drops(self):
        # Strengths 1.0, 0.2, 1.0: the median is 1.0, so the event at 2500
        # is 0.2 x median. N1 (0.3 x median) drops it. Its flank bands are
        # zeros, RMS 0, so the flank test keeps it for N7, N8 and N9.
        y = self._y([(1000, 1.0), (2500, 0.2), (4000, 1.0)])
        self.assertEqual(reject(y, [1000, 2500, 4000], "N1"), [1000, 4000])
        for rule in ("N7", "N8", "N9"):
            with self.subTest(rule=rule):
                self.assertEqual(reject(y, [1000, 2500, 4000], rule),
                                 [1000, 2500, 4000])

    def test_small_event_loud_flank_dropped_by_all_six(self):
        # The same 0.2 x median event, flank bands at 0.1: RMS 0.1 and
        # 0.2 < 4 x 0.1 = 0.4, so the flank test fails for k = 4, 5, 6;
        # the strength 0.2 < 0.3 x 1.0 fails too. All six drop it; the two
        # 1.0 events keep (their flanks are zeros).
        y = self._flank_y(0.1, 0.2)
        for rule in ("N7", "N8", "N9", "N10", "N11", "N12"):
            with self.subTest(rule=rule):
                self.assertEqual(reject(y, [1000, 2500, 4000], rule),
                                 [1000, 4000])

    def test_large_event_loud_flank_kept_by_all_six(self):
        # Event of 1.0 x median with flank bands at 0.1: 1.0 >= 6 x 0.1 =
        # 0.6, so the flank test passes for every k in 4..6 and the
        # strength passes for a = 0.3 and a = 0.4. All six keep it.
        y = self._flank_y(0.1, 1.0)
        for rule in ("N7", "N8", "N9", "N10", "N11", "N12"):
            with self.subTest(rule=rule):
                self.assertEqual(reject(y, [1000, 2500, 4000], rule),
                                 [1000, 2500, 4000])

    def test_n7_keeps_035_x_median_n10_drops(self):
        # Strengths 1.0, 1.0, 0.35, flank bands at 0.1. N7 keeps on
        # strength: 0.35 >= 0.3 x 1.0. N10 fails strength (0.35 < 0.4) and
        # the flank (0.35 < 4 x 0.1 = 0.4): it drops.
        y = self._flank_y(0.1, 0.35)
        self.assertEqual(reject(y, [1000, 2500, 4000], "N7"),
                         [1000, 2500, 4000])
        self.assertEqual(reject(y, [1000, 2500, 4000], "N10"),
                         [1000, 4000])

    def test_strength_exactly_a_times_median_kept(self):
        # Strengths 1.0, 1.0, 0.4, flank bands at 0.2: 0.4 >= 0.3 x 1.0 and
        # 0.4 >= 0.4 x 1.0 exactly, so the strength branch keeps for every
        # rule although the flank fails (0.4 < 4 x 0.2 = 0.8).
        y = self._flank_y(0.2, 0.4)
        for rule in ("N7", "N8", "N9", "N10", "N11", "N12"):
            with self.subTest(rule=rule):
                self.assertEqual(reject(y, [1000, 2500, 4000], rule),
                                 [1000, 2500, 4000])

    def test_flank_4_5_kept_by_n7_dropped_by_n8(self):
        # Strengths 1.0, 1.0, 0.1, flank bands at 0.0222222... = 0.1 / 4.5:
        # the event is 4.5 x flank but only 0.1 x median. N7 keeps on the
        # flank (0.1 >= 4 x 0.0222222 = 0.0888889); N8 drops (0.1 < 5 x
        # 0.0222222 = 0.1111111) and the strength 0.1 < 0.3 x 1.0 fails.
        y = self._flank_y(0.1 / 4.5, 0.1)
        self.assertEqual(reject(y, [1000, 2500, 4000], "N7"),
                         [1000, 2500, 4000])
        self.assertEqual(reject(y, [1000, 2500, 4000], "N8"),
                         [1000, 4000])

    def test_fewer_than_30_flank_samples_keeps_weak_event_n7_to_n12(self):
        # As test_fewer_than_30_flank_samples_keeps but the event at 2500
        # is weak: 0.1 x median, so both branches fail and only the
        # "fewer than 30 flank samples" exception keeps it, for all six.
        y = np.zeros(WINDOW)
        y[2375:2441] = 5.0
        y[2560:2626] = 5.0
        y[2500] = 0.1
        others = [2380, 2400, 2420, 2440, 2580, 2600, 2620]
        for t in others:
            y[t] = 1.0
        for rule in ("N7", "N8", "N9", "N10", "N11", "N12"):
            with self.subTest(rule=rule):
                self.assertIn(2500, reject(y, [2500] + others, rule))

    def test_burst_n0_and_n5(self):
        # 0.01 mV noise, five 1 mV narrow beats and 1.2 s (600 samples) of
        # 10 Hz sine with 0.5 mV between the beats at 1500 and 2600.
        # The sine (1700..2299) keeps at least 126 samples away from every
        # beat, so every flank is clean noise: N5 (strength >= 5 x flank)
        # keeps the five beats. N0 is exactly the detect() list.
        centres = [500, 1500, 2600, 3700, 4500]
        x = pulse_window([(c, 1.0, SIGMA_NARROW) for c in centres],
                         noise=0.01, seed=11)
        t = np.arange(1700, 2300)
        x[1700:2300] = x[1700:2300] + 0.5 * np.sin(2.0 * np.pi * 10.0 * t / 500.0)
        found_n0 = refine(x, "N0", "T0")
        self.assertEqual(found_n0, detect(x, CONFIGS[CHOSEN]))
        found_n5 = refine(x, "N5", "T0")
        # The five beats are kept by N5 (the sine is far enough that no
        # flank is contaminated; whether the sine itself yields events is
        # the detector's business, so only the beats are asserted).
        for c in centres:
            self.assertTrue(
                any(abs(f - c) <= TOL_NARROW for f in found_n5),
                f"N5 lost the beat at {c}; found {found_n5}")


class TestMoveBiphasic(unittest.TestCase):
    def _biphasic(self, negated=False):
        # Wide biphasic beat: positive pulse (1.0, sigma 12) at c = 2500
        # and negative pulse (-1.3, sigma 14) at c + 45 = 2545. The event
        # is given at 2545, the negative lobe, the larger one.
        c = 2500
        x = pulse_window([(c, 1.0, 12), (c + 45, -1.3, 14)])
        if negated:
            x = -x
        return x

    def test_t1_stays_at_the_given_event(self):
        # T1, largest |x5 - m|: m is the median of x over 2395..2695, all
        # zeros except the two pulses, so m = 0. |x5| ~ 1.3 at 2545 beats
        # ~1.0 at 2500: the event stays at 2545.
        x = self._biphasic()
        out = move(x, band(x), [2545], "T1")
        self.assertEqual(len(out), 1)
        self.assertLessEqual(abs(out[0] - 2545), 4)

    def test_t3_and_t4_go_to_the_positive_lobe(self):
        # T3, largest positive x5 - m: the positive lobe at 2500 (+1.0) is
        # the only positive one, so the event moves to 2500. T4, first
        # local maximum of |x5 - m| at least half of the largest (~0.65):
        # the lobe at 2500 (~1.0) qualifies first. Both within 4 of 2500.
        x = self._biphasic()
        y = band(x)
        out3 = move(x, y, [2545], "T3")
        self.assertEqual(len(out3), 1)
        self.assertLessEqual(abs(out3[0] - 2500), 4)
        out4 = move(x, y, [2545], "T4")
        self.assertEqual(len(out4), 1)
        self.assertLessEqual(abs(out4[0] - 2500), 4)

    def test_t2_handmade_y_two_lobes(self):
        # Hand-made y with two |y| lobes, 0.6 at 1000 and 1.0 at 1045,
        # event given at 1000 (the range is 940..1060, no neighbours).
        # Largest |y| = 1.0, half = 0.5. The first lobe, 0.6 >= 0.5, is
        # the first local maximum that qualifies: T2 stays at 1000.
        y = (0.6 * np.exp(-((np.arange(WINDOW) - 1000) ** 2) / (2.0 * 8 ** 2))
             + 1.0 * np.exp(-((np.arange(WINDOW) - 1045) ** 2) / (2.0 * 8 ** 2)))
        x = np.zeros(WINDOW)
        out = move(x, y, [1000], "T2")
        self.assertEqual(len(out), 1)
        self.assertLessEqual(abs(out[0] - 1000), 4)
        # With the first lobe at 0.4 < 0.5 it does not qualify and T2
        # moves to the second lobe at 1045.
        y2 = (0.4 * np.exp(-((np.arange(WINDOW) - 1000) ** 2) / (2.0 * 8 ** 2))
              + 1.0 * np.exp(-((np.arange(WINDOW) - 1045) ** 2) / (2.0 * 8 ** 2)))
        out2 = move(x, y2, [1000], "T2")
        self.assertEqual(len(out2), 1)
        self.assertLessEqual(abs(out2[0] - 1045), 4)

    def test_negated_beat_t3_large_lobe_t4_first(self):
        # The negated beat: the large lobe at 2545 is now positive, so T3
        # goes to it; T4 still goes to the first qualifying local maximum,
        # the lobe at 2500.
        x = self._biphasic(negated=True)
        y = band(x)
        out3 = move(x, y, [2545], "T3")
        self.assertEqual(len(out3), 1)
        self.assertLessEqual(abs(out3[0] - 2545), 4)
        out4 = move(x, y, [2545], "T4")
        self.assertEqual(len(out4), 1)
        self.assertLessEqual(abs(out4[0] - 2500), 4)

    def test_upright_beat_deep_s_below_half(self):
        # Upright beat: R pulse 1.0 at 2500 (sigma 8), S pulse -0.4 at
        # 2530 (sigma 8). Half of the largest |x5 - m| (~0.5) is above the
        # S lobe, so the rules on x stay at the R within 3 samples. T2 looks
        # at the band-passed signal, where the lobe before the R is more than
        # half as high: it goes there. That is the frozen rule, not a bug.
        x = pulse_window([(2500, 1.0, 8), (2530, -0.4, 8)])
        y = band(x)
        for rule in ("T1", "T3", "T4"):
            with self.subTest(rule=rule):
                out = move(x, y, [2500], rule)
                self.assertEqual(len(out), 1)
                self.assertLessEqual(abs(out[0] - 2500), 3)
        self.assertTrue(2470 <= move(x, y, [2500], "T2")[0] < 2490)


class TestMovePlateau(unittest.TestCase):
    def test_t1_and_t3_first_sample_of_tie(self):
        # x is 1.0 over 2495..2506, zero elsewhere; m = 0 over
        # 2350..2650. x5 = 1.0 exactly over 2497..2504, a tie for the
        # largest |x5 - m| and for the largest positive x5 - m. The first
        # sample wins: T1 and T3 both give 2497.
        x = np.zeros(WINDOW)
        x[2495:2507] = 1.0
        out1 = move(x, np.zeros(WINDOW), [2500], "T1")
        self.assertEqual(out1, [2497])
        out3 = move(x, np.zeros(WINDOW), [2500], "T3")
        self.assertEqual(out3, [2497])

    def test_t2_and_t4_local_maximum_definition(self):
        # v rises to 1.0 over 2440..2500, is flat at 1.0 over 2500..2504,
        # then falls. On the plateau v[i] >= v[i-1] holds with equality and
        # v[i] > v[i+1] fails until the LAST plateau sample: the local
        # maximum is 2504, the first sample that qualifies (1.0 >= 0.5).
        # T2 reads abs(y), T4 reads abs(x5 - m); both get 2504.
        v = np.zeros(WINDOW)
        v[2440:2501] = np.linspace(0.0, 1.0, 61)  # 2440..2500, ends at 1.0
        v[2501:2505] = 1.0  # plateau: 2500..2504 at 1.0
        v[2505:2560] = np.linspace(1.0 - 1.0 / 55.0, 0.0, 55)  # first < 1.0
        # T2 on the hand-made y = v: the last plateau sample 2504 is the
        # first local maximum (v[2504] >= v[2503] with equality, and
        # v[2504] > v[2505]), 1.0 >= half of 1.0.
        out2 = move(np.zeros(WINDOW), v, [2500], "T2")
        self.assertEqual(out2, [2504])
        # T4 on x = v: the median over 2350..2650 is 0 (120 of 310 samples
        # are nonzero) and x5 = 1.0 only at 2502 (neighbours 2501 and 2503
        # mix in ramp or descent samples and are below 1.0), so the single
        # maximum 2502 is the first local maximum at least half of it.
        out4 = move(v, np.zeros(WINDOW), [2500], "T4")
        self.assertEqual(out4, [2502])

    def test_largest_value_at_range_end_is_a_local_maximum(self):
        # T2 and T4 always have a result: the largest value of the range
        # is a local maximum, its last sample on a plateau. The event at
        # 2500 has the range 2440..2560. |y| is 1.0 over 2550..2560, a
        # plateau that ends at hi: no inner sample passes v[i] > v[i+1],
        # so 2560 is the local maximum T2 must return.
        y = np.zeros(WINDOW)
        y[2550:2561] = 1.0
        out = move(np.zeros(WINDOW), y, [2500], "T2")
        self.assertEqual(out, [2560])
        # The same for T4 with x 1.0 over 2550..2562: x5 = 1.0 over
        # 2552..2560 inside the range (x5[i] averages x[i-2..i+2]; past
        # 2560 the window still holds 1.0 up to i = 2562, but the range
        # ends at 2560), and 2560 = hi is the last sample of that plateau,
        # hence the local maximum. m = 0 (13 of 310 samples nonzero).
        x = np.zeros(WINDOW)
        x[2550:2563] = 1.0
        out4 = move(x, np.zeros(WINDOW), [2500], "T4")
        self.assertEqual(out4, [2560])


class TestMoveEnergy(unittest.TestCase):
    """T5..T7 on hand-made y. The lobes are blocks of 1.0 over 11 samples
    (c - 5 to c + 5), so y * y is the same block and u = _centred_mean of
    it over 25 samples is overlap / 25 with max 11/25 = 0.44. The
    threshold 0.2 x 0.44 = 0.088 keeps overlap >= 3 (3/25 = 0.12) and
    drops overlap 2 (2/25 = 0.08); both margins are far above any
    rounding. Every lobe then spans c - 15 to c + 15 in u, and M is the
    middle of first and last sample in the range."""

    def _blocks(self, centres):
        y = np.zeros(WINDOW)
        for c in centres:
            y[c - 5:c + 6] = 1.0
        return y

    def test_two_equal_lobes_40_apart_all_move_to_the_middle(self):
        # Lobes at 2500 and 2540, event on the second (2540). Range
        # 2465..2615; first = 2485, last = 2555, M = (2485 + 2555)//2 =
        # 2520, which is 20 samples from s: T5 gives M, T6 (20 > 15) and
        # T7 (20 > 10) move too.
        y = self._blocks([2500, 2540])
        x = np.zeros(WINDOW)
        self.assertEqual(move(x, y, [2540], "T5"), [2520])
        self.assertEqual(move(x, y, [2540], "T6"), [2520])
        self.assertEqual(move(x, y, [2540], "T7"), [2520])

    def test_lobes_24_apart_t5_t7_move_t6_stays(self):
        # Lobes at 2500 and 2524, event on the second (2524). first =
        # 2485, last = 2539, M = 2512, 12 samples from s: T5 and T7 move
        # (12 > 10), T6 stays (12 <= 15).
        y = self._blocks([2500, 2524])
        x = np.zeros(WINDOW)
        self.assertEqual(move(x, y, [2524], "T5"), [2512])
        self.assertEqual(move(x, y, [2524], "T6"), [2524])
        self.assertEqual(move(x, y, [2524], "T7"), [2512])

    def test_event_already_in_the_middle_stays(self):
        # A single lobe at 2500, event at 2500: first = 2485, last =
        # 2515, M = 2500 = s. All three rules keep the event.
        y = self._blocks([2500])
        x = np.zeros(WINDOW)
        for rule in ("T5", "T6", "T7"):
            with self.subTest(rule=rule):
                self.assertEqual(move(x, y, [2500], rule), [2500])

    def test_two_events_100_apart_ranges_cut_at_the_middle(self):
        # Events at 2450 and 2550. Ranges (T5..T7, +-75): earlier
        # 2375..mid(2450, 2550) = 2375..2500, later mid + 1 = 2501..2625.
        # Each lobe spans 2435..2465 and 2535..2565 in u, entirely inside
        # its own range, so M is each lobe's centre: [2450, 2550],
        # ascending, the middle sample 2500 belongs to the earlier event.
        y = self._blocks([2450, 2550])
        x = np.zeros(WINDOW)
        out = move(x, y, [2450, 2550], "T5")
        self.assertEqual(out, [2450, 2550])
        self.assertEqual(len(out), 2)
        self.assertLess(out[0], out[1])

    def test_events_near_the_window_ends(self):
        # Blocks 0..5 and 4994..4999, events at 3 and 4996. Ranges: 0..78
        # and 4921..4999 (clipped at the window ends). The mean is over the
        # samples that exist: at sample 0 these are 13, so the largest u is
        # 6/13 = 0.4615 and thr = 0.0923. From sample 12 on it is
        # overlap/25, and overlap >= 3 (0.12) keeps: first = 0, last = 15,
        # M = 7. On the right: first = 4984, last = 4999, M = 9983 // 2 =
        # 4991. Ascending, both inside the window.
        y = np.zeros(WINDOW)
        y[0:6] = 1.0
        y[4994:5000] = 1.0
        x = np.zeros(WINDOW)
        out = move(x, y, [3, 4996], "T5")
        self.assertEqual(out, [7, 4991])
        self.assertEqual(len(out), 2)
        self.assertLess(out[0], out[1])

    def test_threshold_inclusive_at_the_last_sample(self):
        # Block 2410..2561 at 1.0 (width 152, so the plateau u = 1.0
        # exists), event at 2510, range 2435..2585. thr = 0.2 x 1.0 = 0.2
        # exactly. On the right the overlap of the 25-sample window with
        # the block falls to 5 at 2569, where u = 5/25 = 0.2 = thr and the
        # threshold is inclusive, so last = 2569; at 2570 the overlap is 4
        # and u = 0.16 < thr. The left crossing 2402 is below lo, so
        # first = 2435 and M = (2435 + 2569)//2 = 2502; a strict threshold
        # would give last = 2568 and M = 2501.
        y = np.zeros(WINDOW)
        y[2410:2562] = 1.0
        out = move(np.zeros(WINDOW), y, [2510], "T5")
        self.assertEqual(out, [2502])


class TestMoveRanges(unittest.TestCase):
    def test_events_100_apart(self):
        # Events at 2450 and 2550. Ranges: earlier 2390..mid(2450, 2550)
        # = 2390..2500, later mid(2450, 2550) + 1 = 2501..2610. The middle
        # sample 2500 belongs to the earlier event; the ranges do not
        # overlap and the order stays strict. x has a single 10.0 at 2500,
        # m = 0, so x5 = 2.0 over the plateau 2498..2502 (x5[i] averages
        # x[i-2..i+2]). T1 gives the earlier event the first plateau sample
        # in its range, 2498, and the later event the first in its range,
        # 2501: strictly ascending, none past the middle.
        x = np.zeros(WINDOW)
        x[2500] = 10.0
        out = move(x, np.zeros(WINDOW), [2450, 2550], "T1")
        self.assertEqual(out, [2498, 2501])
        self.assertEqual(len(out), 2)
        self.assertLess(out[0], out[1])

    def test_events_at_window_ends(self):
        # Events at 3 and 4996: the ranges are 0..63 and 4936..4999. x is
        # 1.0 over 0..5 and over 4994..4999, m = 0 for both events (6 of
        # 154 samples nonzero). x5 = 1.0 over 0..3 on the left, so T1 on
        # the first event gives 0 (the first sample of the tie); on the
        # right x5 = 1.0 over 4996..4999 (x5[4999] averages the existing
        # 4997..4999) and T1 gives 4996.
        x = np.zeros(WINDOW)
        x[0:6] = 1.0
        x[4994:5000] = 1.0
        out = move(x, np.zeros(WINDOW), [3, 4996], "T1")
        self.assertEqual(out, [0, 4996])

    def test_move_t0_returns_the_list(self):
        x = pulse_window([(2500, 1.0, SIGMA_NARROW)])
        self.assertEqual(move(x, band(x), [2500], "T0"), [2500])


class TestRefine(unittest.TestCase):
    def test_unknown_rule(self):
        x = pulse_window([(2500, 1.0, SIGMA_NARROW)])
        with self.assertRaises(VerificationError):
            refine(x, "N13", "T0")
        with self.assertRaises(VerificationError):
            refine(x, "N0", "T8")
        with self.assertRaises(VerificationError):
            refine(x, "n1", "T0")
        with self.assertRaises(VerificationError):
            reject(np.zeros(WINDOW), [2500], "N13")
        with self.assertRaises(VerificationError):
            move(np.zeros(WINDOW), np.zeros(WINDOW), [2500], "T8")

    def test_wrong_length_nonfinite_from_detect(self):
        with self.assertRaises(VerificationError):
            refine(np.zeros(WINDOW - 1), "N0", "T0")
        with self.assertRaises(VerificationError):
            refine(np.zeros(WINDOW + 1), "N2", "T3")
        bad = np.zeros(WINDOW)
        bad[10] = np.nan
        with self.assertRaises(VerificationError):
            refine(bad, "N1", "T1")
        bad = np.zeros(WINDOW)
        bad[10] = np.inf
        with self.assertRaises(VerificationError):
            refine(bad, "N6", "T4")

    def test_all_rule_pairs_run(self):
        # Every pair of rules runs on a small window with beats and gives
        # an ascending list of at most the detect() length.
        x = pulse_window([(500, 1.0, SIGMA_NARROW), (2500, 1.0, SIGMA_NARROW),
                          (4500, 1.0, SIGMA_NARROW)], noise=0.01, seed=3)
        n0 = detect(x, CONFIGS[CHOSEN])
        for n in N_RULES:
            for t in T_RULES:
                with self.subTest(n=n, t=t):
                    out = refine(x, n, t)
                    self.assertLessEqual(len(out), len(n0))
                    self.assertEqual(out, sorted(out))
                    self.assertEqual(len(set(out)), len(out))


class TestCommands(unittest.TestCase):
    def _prepared_two_records(self, root: Path):
        """Two records, like test_qrs_detect: recA accepts windows 0 and 2,
        recB windows 1 and 3, one 1 mV narrow pulse each."""
        (root / "windows.csv").write_text(
            "id,index,start_ns,result\n"
            "recA,0,0,ACCEPTED\n"
            "recA,1,5000000000,FLAT\n"
            "recA,2,10000000000,ACCEPTED\n"
            "recB,1,5000000000,ACCEPTED\n"
            "recB,2,10000000000,FLAT\n"
            "recB,3,15000000000,ACCEPTED\n",
            encoding="utf-8", newline="")
        wA0 = pulse_window([(500, 1.0, SIGMA_NARROW)])
        wA2 = pulse_window([(1500, 1.0, SIGMA_NARROW)])
        wB1 = pulse_window([(2500, 1.0, SIGMA_NARROW)])
        wB3 = pulse_window([(4500, 1.0, SIGMA_NARROW)])
        (root / "recA.win.f64").write_bytes(
            np.concatenate([wA0, wA2]).astype("<f8").tobytes())
        (root / "recB.win.f64").write_bytes(
            np.concatenate([wB1, wB3]).astype("<f8").tobytes())

    def test_run_two_records_determinism_and_same_bytes_as_detect(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared_two_records(root)
            out1 = root / "refine1.csv"
            out2 = root / "refine2.csv"
            outdet = root / "detect.csv"
            qrs_refine.main(["run", "--prepared", str(root), "--out", str(out1)])
            qrs_refine.main(["run", "--prepared", str(root), "--out", str(out2)])
            qrs_detect.main(["detect", "--prepared", str(root),
                             "--out", str(outdet)])
            # Same bytes twice.
            self.assertEqual(out1.read_bytes(), out2.read_bytes())
            # Rules 0, 0 give the same bytes as qrs_detect.py detect.
            self.assertEqual(out1.read_bytes(), outdet.read_bytes())
            lines = out1.read_text(encoding="utf-8").splitlines()
            self.assertEqual(lines[0], "id,window,sample")
            rows = [line.split(",") for line in lines[1:]]
            self.assertEqual([(r[0], r[1]) for r in rows],
                             [("recA", "0"), ("recA", "2"),
                              ("recB", "1"), ("recB", "3")])
            expected = {"recA,0": 500, "recA,2": 1500,
                        "recB,1": 2500, "recB,3": 4500}
            for r in rows:
                self.assertLessEqual(
                    abs(int(r[2]) - expected[f"{r[0]},{r[1]}"]), TOL_NARROW)

    def test_run_with_rules(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared_two_records(root)
            out = root / "events.csv"
            qrs_refine.main(["run", "--prepared", str(root), "--out", str(out),
                             "--n", "N1", "--t", "T3"])
            lines = out.read_text(encoding="utf-8").splitlines()
            self.assertEqual(lines[0], "id,window,sample")
            self.assertTrue(lines[-1])

    def test_run_refused_window_file(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared_two_records(root)
            (root / "recB.win.f64").write_bytes(
                (root / "recB.win.f64").read_bytes()[:-8])
            out = root / "events.csv"
            with self.assertRaises(VerificationError):
                qrs_refine.main(["run", "--prepared", str(root),
                                 "--out", str(out)])
            self.assertFalse(out.exists())

    def test_time_refused_too_few_windows(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared_two_records(root)  # 4 accepted windows
            with self.assertRaises(VerificationError):
                qrs_refine.main(["time", "--prepared", str(root)])

    def test_time_runs(self):
        # The time command needs more than 50 accepted windows: build 51.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            rows = ["id,index,start_ns,result"]
            wins = []
            for i in range(51):
                rows.append(f"rec,{i},{i * 20000000000},ACCEPTED")
                wins.append(pulse_window([(100 + 90 * i, 1.0, SIGMA_NARROW)]))
            (root / "windows.csv").write_text("\n".join(rows) + "\n",
                                              encoding="utf-8", newline="")
            (root / "rec.win.f64").write_bytes(
                np.concatenate(wins).astype("<f8").tobytes())
            qrs_refine.main(["time", "--prepared", str(root),
                             "--n", "N3", "--t", "T2"])


if __name__ == "__main__":
    unittest.main()