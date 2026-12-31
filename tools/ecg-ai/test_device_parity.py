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
import struct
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


# ---------------------------------------------------------------------------
# Helpers: hand-made MIT annotation bytes and CSV files for score
# ---------------------------------------------------------------------------

def atr_word(code, value):
    if not 0 <= value <= 1023:
        raise ValueError(f"atr word value out of 10-bit range: {value}")
    return struct.pack("<H", (code << 10) | value)


def atr_end():
    return struct.pack("<H", 0)


def atr_skip(interval):
    v = interval & 0xFFFFFFFF
    return (atr_word(59, 0) + struct.pack("<H", (v >> 16) & 0xFFFF)
            + struct.pack("<H", v & 0xFFFF))


def atr_beats(samples):
    """Absolute ascending beat sample numbers as annotation words: per
    beat a SKIP of the difference to the previous beat (first from 0),
    then a beat word with value 0."""
    out = []
    prev = 0
    for s in samples:
        out.append(atr_skip(s - prev))
        prev = s
        out.append(atr_word(8, 0))
    return b"".join(out)


def atr_aux(nbytes):
    pad = b"\x00" if nbytes % 2 else b""
    return atr_word(63, nbytes) + bytes(range(nbytes)) + pad


def csv_bytes(rows):
    lines = ["start_ns,result"]
    lines += [f"{s},{r}" for s, r in rows]
    return ("\n".join(lines) + "\n").encode("utf-8")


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


# ---------------------------------------------------------------------------
# score: read_atr
# ---------------------------------------------------------------------------

class TestReadAtr(unittest.TestCase):
    def test_normal_beats(self):
        # the value is the time difference to the previous annotation:
        # beats at 500 and 500 + 900 = 1400
        data = atr_word(8, 500) + atr_word(1, 900) + atr_end()
        self.assertEqual(dp.read_atr(data), [500, 1400])

    def test_non_beat_code_ignored_but_time_counted(self):
        # code 20 is not a beat code: no sample recorded, but its value
        # advances the time, so the next beat is at 100 + 300 + 100 = 500
        data = (atr_word(8, 100) + atr_word(20, 300)
                + atr_word(8, 100) + atr_end())
        self.assertEqual(dp.read_atr(data), [100, 500])

    def test_skip_positive_and_negative(self):
        # +1000: beats at 100 and 100 + 1000 + 400 = 1500
        data = (atr_word(8, 100) + atr_skip(1000)
                + atr_word(8, 400) + atr_end())
        self.assertEqual(dp.read_atr(data), [100, 1500])
        # -300 after +1000: beats at 100 and 100 + 1000 - 300 + 0 = 800
        data = (atr_word(8, 100) + atr_skip(1000)
                + atr_skip(-300) + atr_word(8, 0) + atr_end())
        self.assertEqual(dp.read_atr(data), [100, 800])

    def test_aux_odd_and_even_length(self):
        # AUX does not change the time; 100, 200, 300 are differences:
        # beats at 100, 100 + 200, 300 + 300 = 600
        data = (atr_word(8, 100) + atr_aux(5) + atr_word(8, 200)
                + atr_aux(4) + atr_word(8, 300) + atr_end())
        self.assertEqual(dp.read_atr(data), [100, 300, 600])

    def test_num_sub_chn_no_time_change(self):
        data = (atr_word(8, 100) + atr_word(60, 3) + atr_word(61, 0)
                + atr_word(62, 5) + atr_word(8, 300) + atr_end())
        # no time change from codes 60..62: second beat at 100 + 300 = 400
        self.assertEqual(dp.read_atr(data), [100, 400])

    def test_missing_end_word_refused(self):
        with self.assertRaises(dp.Refusal):
            dp.read_atr(atr_word(8, 500))
        with self.assertRaises(dp.Refusal):
            dp.read_atr(b"")

    def test_truncated_aux_refused(self):
        # AUX of 5 bytes but only 3 payload bytes present, no pad
        data = atr_word(8, 100) + atr_word(63, 5) + b"\x01\x02\x03"
        with self.assertRaises(dp.Refusal):
            dp.read_atr(data)

    def test_negative_skip_below_previous_beat_refused(self):
        # a negative SKIP that would put the next beat at 200, before
        # the previous beat at 500, is refused
        data = atr_word(8, 500) + atr_skip(-300) + atr_word(8, 0) + atr_end()
        with self.assertRaises(dp.Refusal):
            dp.read_atr(data)


# ---------------------------------------------------------------------------
# score: match_events
# ---------------------------------------------------------------------------

class TestMatchEvents(unittest.TestCase):
    def test_match_at_0p1_s(self):
        # |1.0 - 1.1| = 0.1 <= 0.15: a true positive
        self.assertEqual(dp.match_events([1.0], [1.1]), 1)

    def test_miss_at_0p2_s(self):
        # |1.0 - 1.2| = 0.2 > 0.15: no match, both counts stay 1
        self.assertEqual(dp.match_events([1.0], [1.2]), 0)

    def test_two_events_near_one_reference(self):
        # the first event matches, the second has no reference left
        self.assertEqual(dp.match_events([1.0, 1.05], [1.0]), 1)


# ---------------------------------------------------------------------------
# score: score_record and cmd_score (synthetic bytes only)
# ---------------------------------------------------------------------------

class TestScore(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def write_inputs(self, stem, rows, blocks, beats):
        csv_path = self.d / f"{stem}.csv"
        logits_path = self.d / f"{stem}.logits.f32le"
        atr_path = self.d / f"{stem}.atr"
        csv_path.write_bytes(csv_bytes(rows))
        logits_path.write_bytes(b"".join(blocks))
        atr_path.write_bytes(atr_beats(beats) + atr_end())
        return csv_path, logits_path, atr_path

    def test_rejected_row_keeps_logits_aligned(self):
        # Window A (start 0): runs at 1500..1510 -> centre 1505, time
        # 3.01 s. Window C (start 3.5 s): centres 2005 and 3005 -> times
        # 7.51 s and 9.51 s. The rejected row B in between has no block.
        # ATR beats at samples 1080 (3.0 s), 2700 (7.5 s), 3424
        # (9.5111 s). Different runs in the two windows, so a shifted
        # block would change the counts.
        rows = [(0, "ACCEPTED"), (1_000_000_000, "REJECTED"),
                (3_500_000_000, "ACCEPTED")]
        blocks = [heads_bytes(make_heads(runs=((1500, 1510),))),
                  heads_bytes(make_heads(runs=((2000, 2010),
                                               (3000, 3010))))]
        paths = self.write_inputs("r1", rows, blocks, [1080, 2700, 3424])
        rec = dp.score_record("r1", *paths)
        # window A: refs 3.0 and 7.5 s, event 3.01 -> 1 TP, 1 FN
        # window C: refs 7.5 and 9.5111 s, events 7.51 and 9.51 -> 2 TP
        self.assertEqual(rec["windows"], 3)
        self.assertEqual(rec["accepted"], 2)
        self.assertEqual((rec["tp"], rec["fn"], rec["fp"]), (3, 1, 0))
        a, c = rec["per_window"]
        self.assertEqual(a["start_ns"], 0)
        self.assertEqual((a["tp"], a["fn"], a["fp"]), (1, 1, 0))
        self.assertEqual(a["events"], [1505.0])
        self.assertEqual(c["start_ns"], 3_500_000_000)
        self.assertEqual((c["tp"], c["fn"], c["fp"]), (2, 0, 0))
        self.assertEqual(c["events"], [2005.0, 3005.0])
        for key, path in zip(("csv", "logits", "atr"), paths):
            self.assertEqual(rec["sha256"][key],
                             hashlib.sha256(path.read_bytes()).hexdigest())

    def test_centre_boundaries(self):
        # Window 1: centre 1000 kept, centre 3999.5 kept.
        # Window 2: centre 999.5 dropped, centre 4000 dropped.
        rows = [(0, "ACCEPTED"), (2_000_000_000, "ACCEPTED")]
        blocks = [heads_bytes(make_heads(runs=((999, 1001),
                                               (3998, 4001)))),
                  heads_bytes(make_heads(runs=((998, 1001),
                                               (4000, 4000))))]
        paths = self.write_inputs("r2", rows, blocks, [1080])
        rec = dp.score_record("r2", *paths)
        w1, w2 = rec["per_window"]
        self.assertEqual(w1["events"], [1000.0, 3999.5])
        self.assertEqual(w2["events"], [])
        # window 1: events at 2.0 s (centre 1000 / 500) and 7.999 s;
        # the single ref 3.0 s matches neither within 0.15 s, so
        # hand-computed: tp 0, fn 1, fp 2
        self.assertEqual((w1["tp"], w1["fn"], w1["fp"]), (0, 1, 2))
        # window 2 (start 2 s): refs would be in [4, 10) s, 3.0 s is not;
        # no events kept either
        self.assertEqual((w2["tp"], w2["fn"], w2["fp"]), (0, 0, 0))
        self.assertEqual((rec["tp"], rec["fn"], rec["fp"]), (0, 1, 2))

    def test_wrong_logits_size_refused(self):
        rows = [(0, "ACCEPTED"), (1_000_000_000, "ACCEPTED")]
        blocks = [heads_bytes(make_heads())]  # only one of two blocks
        paths = self.write_inputs("r3", rows, blocks, [1080])
        with self.assertRaises(dp.Refusal):
            dp.score_record("r3", *paths)

    def test_non_increasing_start_ns_refused(self):
        rows = [(1_000_000_000, "ACCEPTED"), (500_000_000, "ACCEPTED")]
        blocks = [heads_bytes(make_heads()), heads_bytes(make_heads())]
        paths = self.write_inputs("r4", rows, blocks, [1080])
        with self.assertRaises(dp.Refusal):
            dp.score_record("r4", *paths)

    def test_nonfinite_logits_refused(self):
        heads = make_heads()
        heads["frame"][7, 3] = np.nan
        rows = [(0, "ACCEPTED")]
        paths = self.write_inputs("r5", rows, [heads_bytes(heads)], [1080])
        with self.assertRaises(dp.Refusal):
            dp.score_record("r5", *paths)

    def test_duplicate_record_id_refused(self):
        rows = [(0, "ACCEPTED")]
        paths = self.write_inputs("r6", rows, [heads_bytes(make_heads())],
                                  [1080])
        out = self.d / "result.json"
        code = dp.main([
            "score", "--out", str(out),
            "--record", "dup", *[str(p) for p in paths],
            "--record", "dup", *[str(p) for p in paths],
        ])
        self.assertEqual(code, 2)
        self.assertFalse(out.exists())

    def test_existing_out_refused_and_unchanged(self):
        rows = [(0, "ACCEPTED")]
        paths = self.write_inputs("r7", rows, [heads_bytes(make_heads())],
                                  [1080])
        out = self.d / "result.json"
        out.write_text("stale", encoding="utf-8")
        code = dp.main([
            "score", "--out", str(out),
            "--record", "r7", *[str(p) for p in paths],
        ])
        self.assertEqual(code, 2)
        self.assertEqual(out.read_text(encoding="utf-8"), "stale")

    def test_main_writes_pooled_sums_for_two_records(self):
        rows_a = [(0, "ACCEPTED")]
        blocks_a = [heads_bytes(make_heads(runs=((1500, 1510),)))]
        pa = self.write_inputs("ra", rows_a, blocks_a, [1080])
        # record B (start 2 s): centre 1505 -> event at 5.01 s; beat at
        # sample 1800 -> ref 5.0 s, within [4, 10): 1 TP
        rows_b = [(2_000_000_000, "ACCEPTED")]
        blocks_b = [heads_bytes(make_heads(runs=((1500, 1510),)))]
        pb = self.write_inputs("rb", rows_b, blocks_b, [1800])
        out = self.d / "result.json"
        code = dp.main([
            "score", "--out", str(out),
            "--record", "ra", *[str(p) for p in pa],
            "--record", "rb", *[str(p) for p in pb],
        ])
        self.assertEqual(code, 0)
        result = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(result["tool"], "device_parity.py score")
        self.assertEqual(result["disclaimer"], dp.od.DISCLAIMER)
        self.assertEqual([r["record"] for r in result["records"]],
                         ["ra", "rb"])
        self.assertEqual(result["pooled"], {"windows": 2, "accepted": 2,
                                            "tp": 2, "fn": 0, "fp": 0})


if __name__ == "__main__":
    unittest.main()