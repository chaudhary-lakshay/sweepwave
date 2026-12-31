#!/usr/bin/env python3
"""Stdlib unittest suite for device_parity.py.

These tests run WITHOUT the pinned model, WITHOUT the openecg package
and WITHOUT any network: they cover the pack selection and every
refusal, the pure numeric comparison criterion (tolerances, argmax
margins, QRS runs) and the fail-closed checks on the report and the
device files. Logits are small hand-made arrays, always 5000 rows per
window.

Run:  python -m unittest test_device_parity -v   (from tools/ecg-ai)
"""

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import device_parity as dp


# ---------------------------------------------------------------------------
# Helpers: hand-made logits, always 5000 rows per window
# ---------------------------------------------------------------------------

def make_heads(runs=((100, 120),)):
    """Finite logits dict: frame with the given QRS runs, beat and
    rhythm with class 0 on top everywhere."""
    frame = np.zeros((5000, 4))
    frame[:, 0] = 1.0
    for first, last in runs:
        frame[first:last + 1, 2] = 2.0
    beat = np.zeros((5000, 6))
    beat[:, 0] = 1.0
    rhythm = np.zeros((5000, 6))
    rhythm[:, 0] = 1.0
    return {"frame": frame, "beat": beat, "rhythm": rhythm}


def copy_heads(heads):
    return {name: arr.copy() for name, arr in heads.items()}


def heads_bytes(heads):
    """One 320000-byte block: frame, beat, rhythm, little-endian f32."""
    return (heads["frame"].astype("<f4").tobytes()
            + heads["beat"].astype("<f4").tobytes()
            + heads["rhythm"].astype("<f4").tobytes())


def window_file_bytes(n=1):
    return np.linspace(0.0, 1.0, 5000 * n).astype("<f8").tobytes()


def make_report(win_bytes, logits_bytes, run="r1", status="OK",
                model=dp.EXPECTED_MODEL_SHA256,
                fmt=dp.REPORT_FORMAT):
    return {
        "format": fmt,
        "status": status,
        "run": run,
        "model_sha256": model,
        "windows": 1,
        "open_ns": 500_000_000,
        "first_call_ns": 30_000_000,
        "missing_library": "LIBRARY_MISSING",
        "first_equals_repeat": True,
        "threads": {"bit_equal": True, "wall_ns": 1},
        "errors": list(dp.EXPECTED_ERRORS),
        "memory": {},
        "results": [{
            "index": 0,
            "input_sha256": hashlib.sha256(win_bytes).hexdigest(),
            "output_sha256": hashlib.sha256(logits_bytes).hexdigest(),
            "infer_ns": 25_000_000,
            "cpu_ns": 24_000_000,
            "qrs_runs": [[100, 120]],
        }],
    }


# ---------------------------------------------------------------------------
# pack
# ---------------------------------------------------------------------------

class TestPack(unittest.TestCase):
    def test_even_selection_and_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            a = np.arange(10 * 5000, dtype=np.float64).reshape(10, 5000)
            b = np.arange(4 * 5000, dtype=np.float64).reshape(4, 5000)
            a.astype("<f8").tofile(d / "a.f64")
            b.astype("<f8").tofile(d / "b.f64")
            out = d / "out.f64"
            manifest = dp.pack(out, 3, [d / "a.f64", d / "b.f64"])
            # indices floor(i*n/K): [0, 3, 6] over 10, [0, 1, 2] over 4
            self.assertEqual([s["index"] for s in manifest["sources"]
                              if s["file"].endswith("a.f64")], [0, 3, 6])
            self.assertEqual([s["index"] for s in manifest["sources"]
                              if s["file"].endswith("b.f64")], [0, 1, 2])
            self.assertEqual(manifest["windows"], 6)
            written = np.fromfile(out, dtype="<f8").reshape(-1, 5000)
            expected = np.concatenate([a[[0, 3, 6]], b[[0, 1, 2]]])
            np.testing.assert_array_equal(written, expected)
            self.assertEqual(manifest["sha256"],
                             hashlib.sha256(out.read_bytes()).hexdigest())

    def test_refusals(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            a = np.zeros(2 * 5000, dtype=np.float64)
            a.astype("<f8").tofile(d / "a.f64")
            out = d / "out.f64"

            def refused(**kw):
                args = dict(out=out, k=1, inputs=[d / "a.f64"])
                args.update(kw)
                with self.assertRaises(dp.Refusal):
                    dp.pack(args["out"], args["k"], args["inputs"])

            refused(k=0)                    # K < 1
            refused(k=3)                    # K > n (n = 2)
            refused(out=d / "a.f64")        # input as output (exists)
            # bad length: not a whole number of windows
            (d / "bad.f64").write_bytes(b"\x00" * (5000 * 8 + 4))
            refused(inputs=[d / "bad.f64"])
            # non-finite values
            nan = np.full(2 * 5000, np.nan)
            nan.astype("<f8").tofile(d / "nan.f64")
            refused(inputs=[d / "nan.f64"])
            # more than 400 windows in total (check happens before reads)
            with self.assertRaises(dp.Refusal):
                dp.pack(out, 201, [d / "a.f64", d / "a.f64", d / "a.f64"])
            # an existing output file is refused
            out.write_bytes(b"")
            with self.assertRaises(dp.Refusal):
                dp.pack(out, 1, [d / "a.f64"])


# ---------------------------------------------------------------------------
# The pure comparison
# ---------------------------------------------------------------------------

class TestComparison(unittest.TestCase):
    def test_equal_arrays_pass(self):
        heads = make_heads()
        result = dp.compare_window(heads, copy_heads(heads), [[100, 120]])
        self.assertTrue(result["passed"])
        for name, _ in dp.HEADS:
            self.assertEqual(result["heads"][name]["max_abs"], 0.0)
            self.assertTrue(result["heads"][name]["passed"])

    def test_difference_just_under_and_just_over_each_head(self):
        base = make_heads()
        for name, _ in dp.HEADS:
            under = copy_heads(base)
            under[name][10, 1] += 0.009
            self.assertTrue(
                dp.compare_window(under, base, [[100, 120]])["passed"],
                f"{name}: 0.009 must pass")
            over = copy_heads(base)
            over[name][10, 1] += 0.011
            result = dp.compare_window(over, base, [[100, 120]])
            self.assertFalse(
                result["passed"], f"{name}: 0.011 must fail")
            self.assertGreater(result["heads"][name]["max_abs"],
                               dp.LOGIT_ABS_TOL)

    def test_argmax_flip_allowed_within_margin(self):
        # Desktop row margin 0.015 (<= 0.02 tol): a flip with both
        # differences under 0.01 is allowed.
        base = make_heads()
        desk = copy_heads(base)
        desk["frame"][50] = [0.5, 0.485, 0.0, 0.0]
        dev = copy_heads(base)
        dev["frame"][50] = [0.4925, 0.4935, 0.0, 0.0]
        result = dp.compare_window(dev, desk, [[100, 120]])
        head = result["heads"]["frame"]
        self.assertEqual(head["argmax_diffs"], 1)
        self.assertEqual(head["argmax_allowed"], 1)
        self.assertEqual(head["argmax_not_allowed"], 0)
        self.assertTrue(head["passed"])

    def test_argmax_flip_not_allowed_beyond_margin(self):
        # Desktop row margin 0.1 (> 0.02 tol): the flip is not allowed.
        # A flip at a margin above 0.02 necessarily needs a difference
        # above 0.01 as well, so the head also fails the |diff| limit.
        base = make_heads()
        desk = copy_heads(base)
        desk["frame"][50] = [0.5, 0.4, 0.0, 0.0]
        dev = copy_heads(base)
        dev["frame"][50] = [0.495, 0.4955, 0.0, 0.0]
        result = dp.compare_window(dev, desk, [[100, 120]])
        head = result["heads"]["frame"]
        self.assertEqual(head["argmax_diffs"], 1)
        self.assertEqual(head["argmax_allowed"], 0)
        self.assertEqual(head["argmax_not_allowed"], 1)
        self.assertFalse(head["passed"])
        self.assertFalse(result["passed"])

    def test_one_run_more_and_one_run_less(self):
        base = make_heads()
        extra = dp.compare_window(
            base, make_heads(runs=((100, 120), (300, 310))), [[100, 120]])
        self.assertFalse(extra["passed"])
        self.assertFalse(extra["qrs"]["count_match"])
        fewer = dp.compare_window(
            base, make_heads(runs=()), [[100, 120]])
        # desktop has no runs, device has one: count mismatch
        self.assertFalse(fewer["passed"])
        self.assertFalse(fewer["qrs"]["count_match"])

    def test_centre_shifted_by_one_and_by_two(self):
        base = make_heads()
        by_one = dp.compare_window(
            base, make_heads(runs=((101, 121),)), [[100, 120]])
        # the shifted run also changes the frame logits by 2 samples at
        # the run edges, so the whole window fails for that correct
        # reason while the QRS match itself is within tolerance
        self.assertFalse(by_one["passed"])
        self.assertTrue(by_one["qrs"]["centres_within_tol"])
        self.assertTrue(by_one["qrs"]["passed"])
        by_two = dp.compare_window(
            base, make_heads(runs=((102, 122),)), [[100, 120]])
        self.assertFalse(by_two["passed"])
        self.assertFalse(by_two["qrs"]["centres_within_tol"])
        self.assertFalse(by_two["qrs"]["passed"])

    def test_runs_touching_both_ends(self):
        runs = ((0, 5), (4990, 4999))
        heads = make_heads(runs=runs)
        argmax = np.argmax(heads["frame"], axis=1)
        self.assertEqual(dp.qrs_runs_of(argmax), [(0, 5), (4990, 4999)])
        result = dp.compare_window(heads, copy_heads(heads),
                                   [[0, 5], [4990, 4999]])
        self.assertTrue(result["passed"])

    def test_wrong_run_list_in_report(self):
        base = make_heads()
        result = dp.compare_window(base, copy_heads(base), [[100, 121]])
        self.assertFalse(result["passed"])
        self.assertFalse(result["qrs"]["report_matches_device"])

    def test_latency_summary(self):
        summary = dp.latency_summary([10e6, 20e6, 30e6, 40e6])
        self.assertAlmostEqual(summary["min_ms"], 10.0)
        self.assertAlmostEqual(summary["median_ms"], 25.0)
        self.assertAlmostEqual(summary["max_ms"], 40.0)


# ---------------------------------------------------------------------------
# The fail-closed checks on files and report (no model involved)
# ---------------------------------------------------------------------------

class TestFileChecks(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = Path(self.tmp.name)
        self.win = np.linspace(0.0, 1.0, 5000).astype("<f8").tobytes()
        self.logits = heads_bytes(make_heads())
        (self.d / "windows.f64le").write_bytes(self.win)
        (self.d / "logits.f32le").write_bytes(self.logits)
        self.report = make_report(self.win, self.logits)

    def tearDown(self):
        self.tmp.cleanup()

    def write_report(self, report=None):
        path = self.d / "report.json"
        path.write_text(json.dumps(report or self.report), encoding="utf-8")
        return path

    def compare_cli(self, report_path, out=None):
        out = out or (self.d / "result.json")
        code = dp.main([
            "compare",
            "--model", str(self.d / "missing.oecq"),
            "--windows", str(self.d / "windows.f64le"),
            "--report", str(report_path),
            "--logits", str(self.d / "logits.f32le"),
            "--out", str(out),
        ])
        return code, out

    def test_wrong_run_id_refused(self):
        report = make_report(self.win, self.logits, run="stale")
        path = self.write_report(report)
        # The run-id refusal itself, checked directly:
        with self.assertRaises(dp.Refusal):
            dp.verify_report(report, "r1")
        # Without --run the CLI still refuses before any model runs,
        # here at the missing model file, and writes no result:
        code, out = self.compare_cli(path)
        self.assertEqual(code, 2)
        self.assertFalse(out.exists())

    def test_wrong_model_hash_refused(self):
        report = make_report(self.win, self.logits, model="0" * 64)
        with self.assertRaises(dp.Refusal):
            dp.verify_report(report)

    def test_status_not_ok_refused(self):
        report = make_report(self.win, self.logits, status="UNAVAILABLE")
        path = self.write_report(report)
        code, out = self.compare_cli(path)
        self.assertEqual(code, 2)
        self.assertFalse(out.exists())

    def test_other_format_refused(self):
        report = make_report(self.win, self.logits, fmt="something-else")
        with self.assertRaises(dp.Refusal):
            dp.verify_report(report)

    def test_flipped_byte_in_windows_refused(self):
        data = bytearray(self.win)
        data[1234] ^= 0xFF
        (self.d / "windows.f64le").write_bytes(bytes(data))
        with self.assertRaises(dp.Refusal):
            dp.verify_window_hashes(self.report, self.d / "windows.f64le",
                                    self.d / "logits.f32le")

    def test_flipped_byte_in_logits_refused(self):
        data = bytearray(self.logits)
        data[4242] ^= 0xFF
        (self.d / "logits.f32le").write_bytes(bytes(data))
        with self.assertRaises(dp.Refusal):
            dp.verify_window_hashes(self.report, self.d / "windows.f64le",
                                    self.d / "logits.f32le")

    def test_short_logits_file_refused(self):
        (self.d / "logits.f32le").write_bytes(self.logits[:-4])
        dp.verify_report(self.report)
        with self.assertRaises(dp.Refusal):
            dp.verify_window_lengths(self.report, self.d / "windows.f64le",
                                     self.d / "logits.f32le")

    def test_run_flag_matches(self):
        # With the right run id the report checks pass.
        dp.verify_report(self.report, "r1")
        n = dp.verify_window_lengths(self.report, self.d / "windows.f64le",
                                     self.d / "logits.f32le")
        self.assertEqual(n, 1)
        dp.verify_window_hashes(self.report, self.d / "windows.f64le",
                                self.d / "logits.f32le")

    def test_nonfinite_logits_refused(self):
        heads = make_heads()
        heads["frame"][7, 3] = np.nan
        blob = heads_bytes(heads)
        report = make_report(self.win, blob)
        with self.assertRaises(dp.Refusal):
            dp.split_logits(blob, 0)

    def test_existing_out_refused(self):
        out = self.d / "result.json"
        out.write_text("stale", encoding="utf-8")
        path = self.write_report(self.report)
        code, _ = self.compare_cli(path, out=out)
        self.assertEqual(code, 2)
        # the old result is left untouched, never mistaken for a new one
        self.assertEqual(out.read_text(encoding="utf-8"), "stale")

    def test_bad_timing_fields_refused(self):
        def refused(mutate):
            report = json.loads(json.dumps(self.report))
            mutate(report)
            with self.assertRaises(dp.Refusal):
                dp.verify_timings(report)

        refused(lambda r: r.pop("open_ns"))
        refused(lambda r: r.pop("first_call_ns"))
        refused(lambda r: r.update(open_ns=0))
        refused(lambda r: r.update(first_call_ns=True))
        refused(lambda r: r["results"][0].pop("infer_ns"))
        refused(lambda r: r["results"][0].update(infer_ns=0))
        refused(lambda r: r["results"][0].update(infer_ns=-1))
        refused(lambda r: r["results"][0].update(infer_ns=2.5))
        refused(lambda r: r["results"][0].update(cpu_ns=True))
        refused(lambda r: r["results"][0].update(cpu_ns="x"))
        refused(lambda r: r["results"][0].update(index=1))
        refused(lambda r: r["results"][0].pop("qrs_runs"))
        dp.verify_timings(self.report)

    def test_split_logits_round_trip(self):
        heads = make_heads(runs=((100, 120), (4000, 4001)))
        heads["beat"] += np.linspace(0.0, 1.0, 5000 * 6).reshape(5000, 6)
        heads["rhythm"] -= np.linspace(0.0, 1.0, 5000 * 6).reshape(5000, 6)
        arrays = dp.split_logits(heads_bytes(heads), 0)
        for name, _cols in dp.HEADS:
            np.testing.assert_array_equal(
                arrays[name], heads[name].astype("<f4").astype(np.float64))


if __name__ == "__main__":
    unittest.main()