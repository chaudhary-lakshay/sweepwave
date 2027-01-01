"""Synthetic checks for qrs_detect.py, per docs/ecg-qrs-comparator.md.

Every expected value is worked out by hand in a comment or is obvious from
the construction. Signal tests run for all 12 configurations via subTest;
where a check holds only for some configurations by design, the check is
kept and this is said in the module docstring of the summary, not weakened.

No annotation, class file, record name or label is used anywhere here.
"""
from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import numpy as np

from openecg_desktop import VerificationError
import qrs_detect
from qrs_detect import CHOSEN, CONFIGS, detect, keep_apart, taps

WINDOW = 5000

# Tolerances per the brief: 5 samples for narrow pulses, 15 for wide.
TOL_NARROW = 5
TOL_WIDE = 15

# All 12 configurations, as ordered in the document.
ALL_CONFIGS = list(range(len(CONFIGS)))  # 0..11

SIGMA_NARROW = 8
SIGMA_WIDE = 20


def pulse_window(beats, noise=0.0, seed=None):
    """A window of zeros plus QRS-like pulses.

    beats: list of (centre, amplitude_mV, sigma_samples).
    Pulse at sample c with amplitude A and sigma s:
        A * exp(-(t - c)^2 / (2 s^2))
    Noise, if any: normal with the given standard deviation, drawn from
    np.random.default_rng(seed) before the pulses are added.
    """
    x = np.zeros(WINDOW)
    if noise:
        rng = np.random.default_rng(seed)
        x = x + rng.normal(0.0, noise, WINDOW)
    t = np.arange(WINDOW)
    for c, a, s in beats:
        x = x + a * np.exp(-((t - c) ** 2) / (2.0 * s * s))
    return x


def assert_matches(testcase, found, centres, tol):
    """Same count, each found sample within tol of one centre, one per centre."""
    testcase.assertEqual(len(found), len(centres), f"found {found}, expected one per {centres}")
    for c in centres:
        testcase.assertTrue(
            any(abs(f - c) <= tol for f in found),
            f"no event within {tol} samples of {c}; found {found}",
        )


class TestRegularBeats(unittest.TestCase):
    def test_regular_and_negated(self):
        # Beats every 400 samples: 400, 800, ..., 4800 -> 12 beats, all well
        # inside the window and beyond the 125-sample edge pad. 1 mV, narrow.
        centres = [400 + 400 * k for k in range(12)]  # 400 .. 4800
        x = pulse_window([(c, 1.0, SIGMA_NARROW) for c in centres])
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                found = detect(x, CONFIGS[k])
                assert_matches(self, found, centres, TOL_NARROW)
                # The same negated gives exactly the same samples: the energy
                # is |y| or y^2, both unchanged in sign.
                found_neg = detect(-x, CONFIGS[k])
                self.assertEqual(found, found_neg)


class TestMixedAmplitudes(unittest.TestCase):
    def test_narrow_1mv_with_one_wide_2_5mv(self):
        # Narrow 1 mV beats at 400 and 1000, one wide 2.5 mV beat at 700
        # between them. Spacing 300 samples, above the 100-sample step 7 gap.
        narrow = [400, 1000]
        wide = 700
        x = pulse_window([(c, 1.0, SIGMA_NARROW) for c in narrow]
                         + [(wide, 2.5, SIGMA_WIDE)])
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                found = detect(x, CONFIGS[k])
                for c in narrow:
                    self.assertTrue(
                        any(abs(f - c) <= TOL_NARROW for f in found),
                        f"narrow beat {c} missed; found {found}")
                self.assertTrue(
                    any(abs(f - wide) <= TOL_WIDE for f in found),
                    f"wide beat {wide} missed; found {found}")


class TestTWave(unittest.TestCase):
    def test_t_wave_no_extra_event(self):
        # 1 mV narrow beats at 500, 1500, 2500, 3500, 4500 and a 0.3 mV T
        # wave of sigma 40 samples 150 samples after each. The detector must
        # find the beats and nothing else.
        beat_centres = [500, 1500, 2500, 3500, 4500]
        beats = [(c, 1.0, SIGMA_NARROW) for c in beat_centres]
        beats += [(c + 150, 0.3, 40) for c in beat_centres]
        x = pulse_window(beats)
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                found = detect(x, CONFIGS[k])
                assert_matches(self, found, beat_centres, TOL_NARROW)


class TestLongPause(unittest.TestCase):
    def test_pause_with_noise(self):
        # Beats at 500, 900, 1300, then none until 3700, 4100, 4500, with
        # 0.01 mV standard deviation noise from np.random.default_rng(1).
        centres = [500, 900, 1300, 3700, 4100, 4500]
        x = pulse_window([(c, 1.0, SIGMA_NARROW) for c in centres],
                         noise=0.01, seed=1)
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                found = detect(x, CONFIGS[k])
                assert_matches(self, found, centres, TOL_NARROW)


class TestDegenerateWindows(unittest.TestCase):
    def test_flat_zero(self):
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                self.assertEqual(detect(np.zeros(WINDOW), CONFIGS[k]), [])

    def test_constant_1mv(self):
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                # A constant is a DC input; the band-pass sums to zero.
                self.assertEqual(detect(np.full(WINDOW, 1.0), CONFIGS[k]), [])

    def test_noise_only(self):
        rng_noise = pulse_window([], noise=0.01, seed=1)
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                self.assertEqual(detect(rng_noise, CONFIGS[k]), [])


class TestStep(unittest.TestCase):
    def test_step_at_2500(self):
        # A step of 1 mV at sample 2500 in a flat window must not raise.
        # The band-pass rings around the step; at most one event, within
        # 150 samples of the step.
        x = np.zeros(WINDOW)
        x[2500:] = 1.0
        for k in ALL_CONFIGS:
            with self.subTest(config=k):
                found = detect(x, CONFIGS[k])
                self.assertLessEqual(len(found), 1)
                for f in found:
                    self.assertLessEqual(abs(f - 2500), 150)


class TestVerificationErrors(unittest.TestCase):
    def test_wrong_length_nan_infinity(self):
        cfg = CONFIGS[CHOSEN]
        with self.assertRaises(VerificationError):
            detect(np.zeros(WINDOW - 1), cfg)  # 4999 samples
        with self.assertRaises(VerificationError):
            detect(np.zeros(WINDOW + 1), cfg)  # 5001 samples
        bad = np.zeros(WINDOW)
        bad[10] = np.nan
        with self.assertRaises(VerificationError):
            detect(bad, cfg)
        bad = np.zeros(WINDOW)
        bad[10] = np.inf
        with self.assertRaises(VerificationError):
            detect(bad, cfg)


class TestKeepApart(unittest.TestCase):
    # Step 7 alone: larger first, first on a tie, distance exactly 100 kept,
    # 99 not.
    def test_larger_first(self):
        # strengths: 500 is larger; 100 is 90 away from 190, below 100, so
        # only the larger survives.
        self.assertEqual(keep_apart([100, 190], [0.5, 2.0], gap=100), [190])

    def test_first_on_tie(self):
        # Equal strength: the first in input order (100) is kept, 190 is 90
        # away and dropped.
        self.assertEqual(keep_apart([100, 190], [1.0, 1.0], gap=100), [100])

    def test_gap_exactly_100_kept_99_not(self):
        self.assertEqual(keep_apart([0, 100], [1.0, 1.0], gap=100), [0, 100])
        self.assertEqual(keep_apart([0, 99], [1.0, 1.0], gap=100), [0])

    def test_result_ascending(self):
        # All three are at least 100 apart (300-100 = 200, 900-300 = 600),
        # so all are kept despite the strength order; returned ascending.
        self.assertEqual(keep_apart([300, 100, 900], [3.0, 1.0, 2.0], gap=100),
                         [100, 300, 900])


class TestTaps(unittest.TestCase):
    def test_band(self):
        for low, high in ((8, 20), (5, 15)):
            with self.subTest(band=(low, high)):
                h = taps(low, high)
                self.assertEqual(h.shape, (251,))
                # Each low-pass sums to 1 after division by its sum, so the
                # difference sums to zero.
                self.assertLess(abs(float(h.sum())), 1e-12)
                # Symmetric: k and -k use the same sinc and Hamming value.
                self.assertTrue(np.allclose(h, h[::-1], rtol=0.0, atol=1e-15))
                # A constant input gives |y| below 1e-9.
                y = qrs_detect._bandpass(np.ones(WINDOW), low, high)
                self.assertLess(float(np.max(np.abs(y))), 1e-9)


class TestCommands(unittest.TestCase):
    def _prepared(self, root: Path):
        """A prepared directory: one record rec, three windows, the middle
        one refused.

        windows.csv rows: window 0 ACCEPTED, window 1 refused (FLAT is a
        rejection name), window 2 ACCEPTED. rec.win.f64 holds the two
        accepted windows in index order: a 1 mV narrow pulse at 500 in
        window 0 and at 1500 in window 2.
        """
        (root / "windows.csv").write_text(
            "id,index,start_ns,result\n"
            "rec,0,0,ACCEPTED\n"
            "rec,1,5000000000,FLAT\n"
            "rec,2,10000000000,ACCEPTED\n",
            encoding="utf-8", newline="")
        w0 = pulse_window([(500, 1.0, SIGMA_NARROW)])
        w2 = pulse_window([(1500, 1.0, SIGMA_NARROW)])
        blob = np.concatenate([w0, w2]).astype("<f8").tobytes()
        (root / "rec.win.f64").write_bytes(blob)
        return blob

    def _prepared_two_records(self, root: Path):
        """Two records: recA accepts windows 0 and 2, recB windows 1 and 3.

        Each file holds only its own record's accepted windows, in index
        order. recA: 1 mV narrow pulses at 500 (window 0) and 1500
        (window 2). recB: 1 mV narrow pulses at 2500 (window 1) and 4500
        (window 3) - other beats, so mixing the files up would show.
        """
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

    def test_detect_rows_and_determinism(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            blob = self._prepared(root)
            out1 = root / "events1.csv"
            out2 = root / "events2.csv"
            qrs_detect.main(["detect", "--prepared", str(root),
                             "--out", str(out1)])
            qrs_detect.main(["detect", "--prepared", str(root),
                             "--out", str(out2)])
            text = out1.read_text(encoding="utf-8")
            lines = text.splitlines()
            self.assertEqual(lines[0], "id,window,sample")
            # Two accepted windows, one pulse each: two event rows. The
            # window column is the index column: 0 and 2, not 0 and 1.
            rows = [line.split(",") for line in lines[1:]]
            windows = [r[1] for r in rows]
            self.assertEqual(sorted(windows), ["0", "2"])
            for r in rows:
                sample = int(r[2])
                if r[1] == "0":
                    self.assertLessEqual(abs(sample - 500), TOL_NARROW)
                else:
                    self.assertLessEqual(abs(sample - 1500), TOL_NARROW)
            # Text ends with a newline.
            self.assertTrue(text.endswith("\n"))
            # Two runs give the same bytes.
            self.assertEqual(out1.read_bytes(), out2.read_bytes())
            # The blob really holds 2 accepted windows x 40000 bytes.
            self.assertEqual(len(blob), 2 * 40000)

    def test_detect_two_records(self):
        # Each record has its own ID.win.f64; the rows carry the right id,
        # window (the index column) and sample for each file.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared_two_records(root)
            out = root / "events.csv"
            qrs_detect.main(["detect", "--prepared", str(root),
                             "--out", str(out)])
            lines = out.read_text(encoding="utf-8").splitlines()
            self.assertEqual(lines[0], "id,window,sample")
            # windows.csv order: recA 0, recA 2, recB 1, recB 3, one pulse
            # each.
            rows = [line.split(",") for line in lines[1:]]
            self.assertEqual([(r[0], r[1]) for r in rows],
                             [("recA", "0"), ("recA", "2"),
                              ("recB", "1"), ("recB", "3")])
            expected = {"recA,0": 500, "recA,2": 1500,
                        "recB,1": 2500, "recB,3": 4500}
            for r in rows:
                sample = int(r[2])
                centre = expected[f"{r[0]},{r[1]}"]
                self.assertLessEqual(abs(sample - centre), TOL_NARROW)

    def test_detect_wrong_file_size_refused(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared(root)
            blob_path = root / "rec.win.f64"
            data = blob_path.read_bytes()
            blob_path.write_bytes(data[:-8])  # one byte short of 2 x 40000
            out = root / "events.csv"
            with self.assertRaises(VerificationError):
                qrs_detect.main(["detect", "--prepared", str(root),
                                 "--out", str(out)])
            self.assertFalse(out.exists())

    def test_time_too_few_windows_refused(self):
        # 50 or fewer accepted windows: cmd_time must refuse, not print
        # zeros that would look like a pass.
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self._prepared(root)  # 2 accepted windows
            with self.assertRaises(VerificationError):
                qrs_detect.main(["time", "--prepared", str(root)])


if __name__ == "__main__":
    unittest.main()