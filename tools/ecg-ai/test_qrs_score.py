#!/usr/bin/env python3
"""Unit tests for qrs_score.py. Temporary folders only, no real record.
Expected values are written by hand in the comments."""

from __future__ import annotations

import json
import struct
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import numpy as np

import beat_score as bs
import openecg_desktop as od
import qrs_score as qs
from ludb_score import VerificationError

QRS = od.QRS_CLASS_INDEX  # 2


def cls_row(runs=(), bad=None):
    """A 5000-byte .cls row with QRS runs at the (first, last) pairs;
    bad sets the first byte to a wrong class."""
    row = bytearray(5000)
    for a, b in runs:
        for i in range(a, b + 1):
            row[i] = QRS
    if bad is not None:
        row[0] = bad
    return bytes(row)


def det(sample_times_ns, start_ns=0):
    """Detector samples for event times on the record timeline."""
    return [(t - start_ns) // 2_000_000 for t in sample_times_ns]


def score_one(beats, events_ns, runs=(), rng_ns=None, start_ns=0):
    """score_record on one accepted window at start_ns, zero .cls row
    unless runs are given."""
    rows = [(0, start_ns, "ACCEPTED")]
    return qs.score_record(
        "mitbih106", rows, {0: det(events_ns, start_ns)},
        cls_row(runs), sorted(beats, key=lambda b: b[0]), rng_ns=rng_ns)


# --- match ------------------------------------------------------------------

class TestMatch(unittest.TestCase):
    def test_150ms_inclusive_and_one_ns_over(self):
        # 150 ms exactly is matched ...
        self.assertEqual(qs.match([0], [150_000_000], qs.TOL_NS), {0: 0})
        # ... 150 ms + 1 ns is not.
        self.assertEqual(qs.match([0], [150_000_001], qs.TOL_NS), {})

    def test_50ms_limit(self):
        # 60 ms is matched at 150 ms but not at the 50 ms limit.
        self.assertEqual(qs.match([0], [60_000_000], qs.TOL50_NS), {})
        self.assertEqual(qs.match([0], [60_000_000], qs.TOL_NS), {0: 0})
        self.assertEqual(qs.match([0], [50_000_000], qs.TOL50_NS), {0: 0})

    def test_two_events_one_beat(self):
        # Both events are within 150 ms of the beat; equal distance, so
        # the order rule (event time) gives the pair to the first event.
        m = qs.match([0, 10_000_000], [5_000_000], qs.TOL_NS)
        self.assertEqual(m, {0: 0})

    def test_same_as_match_ns_at_150ms(self):
        # Random input: qs.match at 150 ms equals beat_score.match_ns.
        rng = np.random.default_rng(5)
        for _ in range(30):
            beats = sorted(rng.integers(0, 10_000_000_000,
                                        size=int(rng.integers(0, 9))).tolist())
            events = rng.integers(0, 10_000_000_000,
                                  size=int(rng.integers(0, 9))).tolist()
            self.assertEqual(qs.match(events, beats, qs.TOL_NS),
                             bs.match_ns(events, beats))


# --- methods on one window ----------------------------------------------------

class TestMethods(unittest.TestCase):
    def test_split_qrs_raw_two_merged_one(self):
        # Runs (1000,1002) and (1095,1101): doubled 2002 and 2196, 194
        # apart < 200. The longer run (2196) is kept by keep_apart.
        # raw: both; merged: only 2196.
        runs = ((1000, 1002), (1095, 1101))
        self.assertEqual(qs.method_events("raw", [], cls_row(runs), 0),
                         [2_002_000_000, 2_196_000_000])
        self.assertEqual(qs.method_events("merged", [], cls_row(runs), 0),
                         [2_196_000_000])
        # A beat at the dropped event: one false event in raw, none in
        # merged (the kept event is right in both).
        beat = (2_196_000_000, "N")
        raw = score_one([beat], [2_002_000_000, 2_196_000_000], runs)
        self.assertEqual(raw["methods"]["raw"]["tol150"]["false"], 1)
        self.assertEqual(raw["methods"]["raw"]["tol150"]["right"], 1)
        mer = score_one([beat], [2_002_000_000, 2_196_000_000], runs)
        self.assertEqual(mer["methods"]["merged"]["tol150"]["false"], 0)
        self.assertEqual(mer["methods"]["merged"]["tol150"]["right"], 1)

    def test_merged_tie_first_run_wins(self):
        # Equal strength: keep_apart keeps the first in input order.
        runs = ((1000, 1002), (1096, 1098))  # doubled 2002, 2194: 192 apart
        self.assertEqual(qs.method_events("merged", [], cls_row(runs), 0),
                         [2_002_000_000])

    def test_cls_part_of_accepted_windows(self):
        # Window 1 is refused: the .cls has two blocks, the second one
        # belongs to window index 2 (start 12 s), not to window 1.
        rows = [(0, 0, "ACCEPTED"), (1, 6_000_000_000, "NOISY"),
                (2, 12_000_000_000, "ACCEPTED")]
        # Two accepted windows -> two .cls blocks; the run is in the
        # second block (the second accepted window, start 12 s), NOT in
        # the block of window index 1, which is refused.
        cls = cls_row() + cls_row(((100, 104),))
        rec = qs.score_record("mitbih106", rows, {}, cls, [])
        # No beats: nothing counted, but the windows are read right.
        self.assertEqual(
            rec["methods"]["raw"]["tol150"]["events"], 0)
        self.assertEqual(rec["windows"], {"accepted": 2, "refused": 1})
        # Direct check of the event time of that block.
        self.assertEqual(
            qs.method_events("raw", [], cls[5000:10000], 12_000_000_000),
            [12_000_000_000 + 204_000_000])

    def test_read_cls_sizes(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "mitbih106.cls").write_bytes(cls_row() * 2)
            self.assertEqual(len(qs.read_cls(d, "mitbih106", 2)), 10000)
            with self.assertRaises(VerificationError):
                qs.read_cls(d, "mitbih106", 1)  # wrong size
            with self.assertRaises(VerificationError):
                qs.read_cls(d, "mitbih999", 1)  # missing
            (Path(d) / "mitbih106.cls").write_bytes(cls_row(bad=4))
            with self.assertRaises(VerificationError):
                qs.read_cls(d, "mitbih106", 1)  # class byte above 3

    def test_record_without_accepted_window(self):
        # Its class file is empty: no events, no counted beats, not a crash.
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "ludb10.cls").write_bytes(b"")
            self.assertEqual(qs.read_cls(d, "ludb10", 0), b"")

    def test_qrs_runs_matches_qrs_event_times(self):
        # qrs_runs (used by both model methods) and od.qrs_event_times
        # (array input) describe the same runs: centre (first + last) /
        # 2 samples -> (first + last) * 1,000,000 ns.
        arr = np.zeros(400, dtype=int)
        arr[100:104] = QRS
        arr[250] = QRS
        self.assertEqual(qs.qrs_runs(arr.tolist()), [(100, 103), (250, 250)])
        self.assertEqual(od.qrs_event_times(arr, fs=500),
                         [101.5 / 500, 250.0 / 500])


# --- owned span ----------------------------------------------------------------

class TestOwnedSpan(unittest.TestCase):
    def test_span_boundaries(self):
        # Events at 1.999 s, 2.000 s, 7.999 s and 8.000 s: the 1 ms
        # grid of the raw baseline (odd ms are off the 2 ms detector
        # grid). Runs (999,1000) and (3999,4000) give 1.999 s and
        # 7.999 s; (1000,1000) and (3999,4000) give 2.000 s and 7.999 s;
        # (4000,4000) alone gives 8.000 s.
        self.assertEqual(
            qs.method_events("raw", [], cls_row(((999, 1000), (3999, 4000))),
                             0),
            [1_999_000_000, 7_999_000_000])
        self.assertEqual(
            qs.method_events("raw", [], cls_row(((1000, 1000),)), 0),
            [2_000_000_000])
        self.assertEqual(
            qs.method_events("raw", [], cls_row(((4000, 4000),)), 0),
            [8_000_000_000])
        # 1.999 s and 8.000 s are outside the owned span [2 s, 8 s):
        # the beat at 2 s is found (its only event, 1 ms away, is
        # outside the span), no event is counted.
        rec = score_one([(2_000_000_000, "N")], [], ((999, 1000),))
        c = rec["methods"]["raw"]["tol150"]
        self.assertEqual(sum(c["beats"].values()), 1)
        self.assertEqual(sum(c["found"].values()), 1)
        self.assertEqual((c["events"], c["right"], c["false"]),
                         (0, 0, 0))
        rec = score_one([(8_000_000_000, "N")], [], ((4000, 4000),))
        c = rec["methods"]["raw"]["tol150"]  # the 8 s beat is not owned
        self.assertEqual(sum(c["beats"].values()), 0)
        self.assertEqual((c["events"], c["right"], c["false"]),
                         (0, 0, 0))
        # 2.000 s and 7.999 s are owned and both matched: beats 1 (the
        # 8 s beat is not owned), found 1, events 2, right 2, false 0.
        rec = score_one([(2_000_000_000, "N"), (8_000_000_000, "N")],
                        [], ((1000, 1000), (3999, 4000)))
        c = rec["methods"]["raw"]["tol150"]
        self.assertEqual(sum(c["beats"].values()), 1)
        self.assertEqual(sum(c["found"].values()), 1)
        self.assertEqual(c["events"], 2)
        self.assertEqual(c["right"], 2)
        self.assertEqual(c["false"], 0)

    def test_owned_beat_event_outside_span(self):
        # Beat 2.05 s is owned; the event 1.95 s is not owned but within
        # 150 ms: the beat is found, the event is not counted.
        rec = score_one([(2_050_000_000, "N")], [1_950_000_000])
        c = rec["methods"]["detector"]["tol150"]
        self.assertEqual(sum(c["beats"].values()), 1)
        self.assertEqual(sum(c["found"].values()), 1)
        self.assertEqual(c["events"], 0)
        self.assertEqual(c["false"], 0)

    def test_event_owned_beat_outside_span(self):
        # The reverse: beat 1.9 s not owned; event 2.0 s owned and
        # matched: right 1, no beat counted.
        rec = score_one([(1_900_000_000, "N")], [2_000_000_000])
        c = rec["methods"]["detector"]["tol150"]
        self.assertEqual(sum(c["beats"].values()), 0)
        self.assertEqual(c["events"], 1)
        self.assertEqual(c["right"], 1)
        self.assertEqual(c["false"], 0)

    def test_coverage_with_refused_window(self):
        # Window 0 refused, window 1 accepted at 6 s. Beats: 5 s in the
        # refused owned span, 9 s in the accepted one. Coverage =
        # found 1 / owned all 2 = 0.5, same for V.
        rows = [(0, 0, "FLAT"), (1, 6_000_000_000, "ACCEPTED")]
        rec = qs.score_record("mitbih106", rows, {1: [1500]},
                              cls_row(), [(5_000_000_000, "V"),
                                          (9_000_000_000, "V")])
        self.assertEqual(rec["owned_beats_all_windows"],
                         {"all": 2, "V": 2})
        self.assertEqual(sum(rec["methods"]["detector"]["tol150"]
                             ["found"].values()), 1)
        p = qs.pool_stats([rec], "detector")
        self.assertEqual(p["coverage"], {"all": 0.5, "V": 0.5})

    def test_group_counts(self):
        # One beat of each group at 3, 4, 5, 5.5, 6 s; one event each at
        # the same times: all found, 5 events, 5 right.
        times = [3_000_000_000, 4_000_000_000, 5_000_000_000,
                 5_500_000_000, 6_000_000_000]
        beats = list(zip(times, ("V", "N", "fusion", "paced", "unknown")))
        rec = score_one(beats, times)
        c = rec["methods"]["detector"]["tol150"]
        self.assertEqual(c["beats"], {"V": 1, "N": 1, "fusion": 1,
                                      "paced": 1, "unknown": 1})
        self.assertEqual(c["found"], c["beats"])
        self.assertEqual((c["events"], c["right"], c["false"]),
                         (5, 5, 0))

    def test_two_events_one_beat_counted(self):
        # Beat 5 s; events 4.9 s and 5.1 s, both owned. The nearer one
        # (equal distance, first by event time is 4.9 s? both 100 ms:
        # the order is event time, so 4.9 s wins) is right, the other
        # false: found 1, events 2, right 1, false 1.
        rec = score_one([(5_000_000_000, "N")],
                        [4_900_000_000, 5_100_000_000])
        c = rec["methods"]["detector"]["tol150"]
        self.assertEqual(sum(c["found"].values()), 1)
        self.assertEqual((c["events"], c["right"], c["false"]),
                         (2, 1, 1))

    def test_50ms_reported(self):
        # Beat 5 s; event 5.06 s: found at 150 ms, not at 50 ms.
        rec = score_one([(5_000_000_000, "N")], [5_060_000_000])
        self.assertEqual(sum(rec["methods"]["detector"]["tol150"]
                             ["found"].values()), 1)
        self.assertEqual(sum(rec["methods"]["detector"]["tol50"]
                             ["found"].values()), 0)


# --- comparison table ------------------------------------------------------------

class TestComparison(unittest.TestCase):
    def test_table_and_false_far(self):
        # Beats: N 3 s, V 4 s, N 5 s, N 6 s (all owned).
        # Detector events: 3 s (right), 3.8 s (false, 100 ms from the
        # merged event at 3.65 s -> near), 4 s (right), 6.5 s (false,
        # >150 ms from every merged event -> far).
        # Merged events (cls runs, doubled 3000, 3650, 5000, 7100):
        # 3 s finds N 3 s, 5 s finds N 5 s only (3.65 s is 350 ms from
        # any beat).
        # Table: both: N 3 s; detector_only: V 4 s; model_only: N 5 s;
        # none: N 6 s. V: detector_only 1. false_far = 1.
        runs = ((1499, 1501), (1824, 1826), (2499, 2501), (3549, 3551))
        beats = [(3_000_000_000, "N"), (4_000_000_000, "V"),
                 (5_000_000_000, "N"), (6_000_000_000, "N")]
        rec = score_one(beats, [3_000_000_000, 3_800_000_000,
                                4_000_000_000, 6_500_000_000], runs)
        cmp = rec["comparison"]
        self.assertEqual(cmp["all"], {"both": 1, "detector_only": 1,
                                      "model_only": 1, "none": 1})
        self.assertEqual(cmp["V"], {"both": 0, "detector_only": 1,
                                    "model_only": 0, "none": 0})
        self.assertEqual(cmp["false_far"], 1)


# --- LUDB range and brackets ------------------------------------------------------

class TestLudb(unittest.TestCase):
    def test_neutral_outside_range(self):
        # Range [0, 2.45 s]. Beats 2.4 s (in) and 2.55 s (out); the
        # single event 2.5 s is 100 ms from the first and 50 ms from the
        # second, so it matches the neutral 2.55 s beat (nearest): the
        # in-range beat stays missed and the event is not counted.
        beats = [(2_400_000_000, "N"), (2_550_000_000, "N")]
        rec = score_one(beats, [2_500_000_000],
                        rng_ns=(0, 2_450_000_000))
        c = rec["methods"]["detector"]["tol150"]
        self.assertEqual(sum(c["beats"].values()), 1)
        self.assertEqual(sum(c["found"].values()), 0)
        self.assertEqual((c["events"], c["right"], c["false"]),
                         (0, 0, 0))

    def test_bracket_share(self):
        # Beat 2.1 s with brackets [2.05 s, 2.15 s]: event 2.1 s is
        # inside. Beat 2.5 s without brackets: left out and counted.
        beats = [(2_100_000_000, "N", 2_050_000_000, 2_150_000_000),
                 (2_500_000_000, "N", None, None)]
        rec = score_one(beats, [2_100_000_000, 2_500_000_000],
                        rng_ns=(2_000_000_000, 2_600_000_000))
        br = rec["methods"]["detector"]["_bracket"]
        self.assertEqual(br, {"in": 1, "total": 1, "no_brackets": 1})


# --- held-out offset -----------------------------------------------------------------

class TestHeldout(unittest.TestCase):
    def _manifest(self, d, records, suffix="em_p12"):
        entries = [{"id": f"{n}_{suffix}", "record": str(n),
                    "noise": "em", "snr_db": 12.0, "offset_s": 300.0}
                   for n in records]
        (Path(d) / "manifest.json").write_text(
            json.dumps({"entries": entries}), encoding="utf-8")

    def test_offset_300s(self):
        # Offset 300 s = 108000 samples. File beats at 109000 (kept,
        # record sample 1000 -> label_ns once -> 2_777_777_777 ns),
        # 111600 (record sample 3600 -> 10 s exactly, dropped: at or
        # after the end of the last window) and 500 (record sample
        # -107500, dropped).
        with tempfile.TemporaryDirectory() as d:
            self._manifest(d, qs.HELDOUT_ALL)
            fake = {109000: "N", 111600: "V", 500: "N"}
            with mock.patch.object(
                    qs, "mitbih_beats",
                    side_effect=lambda ecg_dir, n: [(s, fake[s])
                                                    for s in sorted(fake)]):
                beats, offsets, rec_by_id = qs.heldout_inputs(
                    None, d, "em_p12")
            self.assertEqual(offsets["106_em_p12"], 108000)
            self.assertEqual(rec_by_id["106_em_p12"], 106)
            out = qs.heldout_beats(beats["106_em_p12"],
                                   offsets["106_em_p12"], 10_000_000_000)
        self.assertEqual(out, [(2_777_777_777, "N")])

    def test_not_14_records_refused(self):
        with tempfile.TemporaryDirectory() as d:
            self._manifest(d, qs.HELDOUT_ALL[:-1])  # 13 records
            with self.assertRaises(VerificationError):
                qs.heldout_inputs(None, d, "em_p12")

    def test_duplicate_entry_refused(self):
        # The same record twice with the same suffix is a refusal even
        # though the set of records looks complete.
        with tempfile.TemporaryDirectory() as d:
            self._manifest(d, qs.HELDOUT_ALL)
            p = Path(d) / "manifest.json"
            man = json.loads(p.read_text())
            man["entries"].append(dict(man["entries"][0]))
            p.write_text(json.dumps(man))
            with self.assertRaises(VerificationError):
                qs.heldout_inputs(None, d, "em_p12")


# --- refusals ----------------------------------------------------------------------------

class TestRefusals(unittest.TestCase):
    def test_events_csv(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "events.csv"
            with self.assertRaises(VerificationError):
                qs.read_events_csv(p)  # missing file
            p.write_text("id,window,sample\nmitbih106,0,5000\n",
                         encoding="utf-8")
            with self.assertRaises(VerificationError):
                qs.read_events_csv(p)  # sample 5000
            p.write_text("id,window,sample\nmitbih106,0,100\n"
                         "mitbih106,0,50\n", encoding="utf-8")
            with self.assertRaises(VerificationError):
                qs.read_events_csv(p)  # not ascending
            p.write_text("id,window\n", encoding="utf-8")
            with self.assertRaises(VerificationError):
                qs.read_events_csv(p)  # wrong header
            p.write_text("id,window,sample\nmitbih106,0,100\n"
                         "mitbih106,0,300\n", encoding="utf-8")
            self.assertEqual(qs.read_events_csv(p),
                             {("mitbih106", 0): [100, 300]})

    def test_event_rows(self):
        rows = [("mitbih106", 0, 0, "ACCEPTED"),
                ("mitbih106", 1, 6_000_000_000, "NOISY")]
        qs.validate_event_rows(rows, {("mitbih106", 0): [1]})
        with self.assertRaises(VerificationError):
            qs.validate_event_rows(rows, {("mitbih999", 0): [1]})  # id
        with self.assertRaises(VerificationError):
            qs.validate_event_rows(rows, {("mitbih106", 7): [1]})  # window
        with self.assertRaises(VerificationError):
            qs.validate_event_rows(rows, {("mitbih106", 1): [1]})  # refused

    def test_check_ids(self):
        qs.check_ids(["a", "b"], ["b", "a"])
        with self.assertRaises(VerificationError):
            qs.check_ids(["a", "c"], ["a", "b"])

    def test_missing_events_refused_at_read(self):
        with self.assertRaises(VerificationError):
            qs.read_events_csv(Path("no/such/events.csv"))


# --- limits --------------------------------------------------------------------------------

def mk_pool(sens_all=0.999, sens_v=0.99, ppv=0.999, boot_s=0.99,
            boot_p=0.99, p95=10.0):
    return {"sensitivity": {"all": sens_all, "V": sens_v},
            "ppv": ppv,
            "bootstrap": {"sensitivity": {"low": boot_s},
                          "ppv": {"low": boot_p}},
            "localization": {"all": {"p95_abs_ms": p95}}}


def mk_rec(v_total=20, v_found=20, n_total=10, n_found=10,
           events=30, right=30, rid="mitbih106"):
    return {"id": rid, "record": 106,
            "methods": {"detector": {"tol150": {
                "beats": {"V": v_total, "N": n_total},
                "found": {"V": v_found, "N": n_found},
                "events": events, "right": right}}}}


def mk_inputs(held=None, noise=None, ludb=None, time_p95=5.0):
    h = {"pools": {"primary": {"detector": mk_pool(), "merged": mk_pool()}},
         "per_record": {"mitbih106": mk_rec()}}
    h.update(held or {})
    n = {"pools": {"primary": {"detector": mk_pool()}}}
    n.update(noise or {})
    l = {"pools": {"ludb": {"detector": mk_pool(sens_all=0.99, ppv=0.99,
                                                p95=10.0)}}}
    l.update(ludb or {})
    return qs.limits_report(h, n, l, time_p95)


class TestLimits(unittest.TestCase):
    def test_all_pass(self):
        r = mk_inputs()
        self.assertTrue(r["approved_so_far"])
        self.assertEqual(r["limits"]["Q10"], "see reviewer check")
        for i in range(1, 10):
            self.assertTrue(r["limits"][f"Q{i}"]["pass"], f"Q{i}")

    def test_q1_at_and_below(self):
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_all=0.99, ppv=0.99),
            "merged": mk_pool()}}})
        self.assertTrue(r["limits"]["Q1"]["pass"])       # exactly 0.990
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_all=0.989, ppv=0.999),
            "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q1"]["pass"])      # 0.989 < 0.990
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(ppv=None), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q1"]["pass"])      # null fails

    def test_q2_at_and_below(self):
        # Pooled V sensitivity exactly 0.950 passes; 0.9499 fails.
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_v=0.95), "merged": mk_pool()}}})
        self.assertTrue(r["limits"]["Q2"]["pass"])
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_v=0.9499), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q2"]["pass"])
        # Per record: 16 of 20 = 0.80 exactly passes.
        r = mk_inputs(held={"per_record": {"mitbih106": mk_rec(v_found=16)}})
        self.assertTrue(r["limits"]["Q2"]["pass"])
        r = mk_inputs(held={"per_record": {"mitbih106": mk_rec(v_found=15)}})
        self.assertFalse(r["limits"]["Q2"]["pass"])
        self.assertEqual(r["limits"]["Q2"]["failing_records"],
                         ["mitbih106"])
        # No record with 20 counted V beats: fails.
        r = mk_inputs(held={"per_record": {"mitbih106": mk_rec(v_total=19)}})
        self.assertFalse(r["limits"]["Q2"]["pass"])

    def test_q3_at_and_below(self):
        # 19 of 20 N beats: sens 0.95 exactly passes; 18 of 20 fails.
        r = mk_inputs(held={"per_record": {"mitbih106": mk_rec(n_found=10,
                          v_found=19, v_total=20)}})
        self.assertTrue(r["limits"]["Q3"]["pass"])
        r = mk_inputs(held={"per_record": {"mitbih106": mk_rec(v_found=18)}})
        self.assertFalse(r["limits"]["Q3"]["pass"])
        self.assertEqual(r["limits"]["Q3"]["failing_records"],
                         ["mitbih106"])

    def test_q4_at_and_below(self):
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(boot_s=0.975, boot_p=0.975),
            "merged": mk_pool()}}})
        self.assertTrue(r["limits"]["Q4"]["pass"])
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(boot_p=0.9749), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q4"]["pass"])
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(boot_s=None), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q4"]["pass"])

    def test_q5_gaps(self):
        # Sensitivity equal passes; lower fails.
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_all=0.99, ppv=0.99),
            "merged": mk_pool(sens_all=0.99, ppv=0.994)}}})
        self.assertTrue(r["limits"]["Q5"]["pass"])   # gap 0.004 <= 0.005
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(sens_all=0.9899, ppv=0.999),
            "merged": mk_pool(sens_all=0.99, ppv=0.999)}}})
        self.assertFalse(r["limits"]["Q5"]["pass"])  # sensitivity lower
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(ppv=0.988), "merged": mk_pool(ppv=0.994)}}})
        self.assertFalse(r["limits"]["Q5"]["pass"])  # gap 0.006 > 0.005

    def test_q6_at_and_below(self):
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(p95=50.0), "merged": mk_pool()}}})
        self.assertTrue(r["limits"]["Q6"]["pass"])
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(p95=50.1), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q6"]["pass"])
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(p95=None), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q6"]["pass"])

    def test_q7(self):
        r = mk_inputs(ludb={"pools": {"ludb": {
            "detector": mk_pool(sens_all=0.98, ppv=0.98, p95=40.0)}}})
        self.assertTrue(r["limits"]["Q7"]["pass"])
        r = mk_inputs(ludb={"pools": {"ludb": {
            "detector": mk_pool(sens_all=0.9799, p95=40.0)}}})
        self.assertFalse(r["limits"]["Q7"]["pass"])
        r = mk_inputs(ludb={"pools": {"ludb": {
            "detector": mk_pool(sens_all=0.99, ppv=0.99, p95=40.1)}}})
        self.assertFalse(r["limits"]["Q7"]["pass"])

    def test_q8(self):
        r = mk_inputs(noise={"pools": {"primary": {
            "detector": mk_pool(sens_all=0.95, ppv=0.95)}}})
        self.assertTrue(r["limits"]["Q8"]["pass"])
        r = mk_inputs(noise={"pools": {"primary": {
            "detector": mk_pool(ppv=0.9499)}}})
        self.assertFalse(r["limits"]["Q8"]["pass"])

    def test_q9(self):
        self.assertTrue(mk_inputs(time_p95=20.0)["limits"]["Q9"]["pass"])
        self.assertFalse(mk_inputs(time_p95=20.1)["limits"]["Q9"]["pass"])
        self.assertFalse(mk_inputs(time_p95=None)["limits"]["Q9"]["pass"])

    def test_approved_so_far(self):
        r = mk_inputs(held={"pools": {"primary": {
            "detector": mk_pool(p95=99.0), "merged": mk_pool()}}})
        self.assertFalse(r["limits"]["Q6"]["pass"])
        self.assertFalse(r["approved_so_far"])


# --- choose -------------------------------------------------------------------------------

class TestChoose(unittest.TestCase):
    def test_rule(self):
        # Largest 0.9004; 0.9000 is within 0.0005 -> the first is chosen.
        self.assertEqual(qs.choose_index([0.90, 0.9004]), 0)
        # 0.89 is below 0.9 - 0.0005 = 0.8995 -> the second.
        self.assertEqual(qs.choose_index([0.89, 0.90]), 1)
        # A tie inside 0.0005 keeps the first in the order.
        self.assertEqual(qs.choose_index([0.9000, 0.89995]), 0)
        # Nulls never win; the first known value inside the range wins.
        self.assertEqual(qs.choose_index([None, 0.90, 0.9001]), 1)
        self.assertIsNone(qs.choose_index([None, float("nan")]))


# --- end to end through main() -------------------------------------------------

def atr_bytes(beats):
    """beats: [(absolute sample, code)] -> a small .atr: a SKIP with the
    delta, then the beat word (value 0), terminated by 0."""
    words, prev = [], 0
    for s, code in beats:
        d = s - prev
        words += [59 << 10, (d >> 16) & 0xFFFF, d & 0xFFFF, code << 10]
        prev = s
    words.append(0)
    return b"".join(struct.pack("<H", w) for w in words)


class TestEndToEnd(unittest.TestCase):
    """Through main() in temporary folders. Every record has one
    ACCEPTED 10 s window at start 0; the values are counted by hand."""

    def _build(self, root, suffix, offset_s, beats, det_samples,
               cls_runs=()):
        root = Path(root)
        for sub in ("prepared", "classes", "ecg", "mix"):
            (root / sub).mkdir(parents=True)
        ids = [f"{n}_{suffix}" for n in qs.HELDOUT_ALL]
        lines = ["id,index,start_ns,result"]
        lines += [f"{rid},0,0,ACCEPTED" for rid in ids]
        (root / "prepared" / "windows.csv").write_text("\n".join(lines) + "\n")
        for rid in ids:
            (root / "classes" / f"{rid}.cls").write_bytes(
                cls_row(cls_runs))
        lines = ["id,window,sample"]
        lines += [f"{rid},0,{s}" for rid in ids for s in det_samples]
        (root / "events.csv").write_text("\n".join(lines) + "\n")
        entries = [{"id": f"{n}_{suffix}", "record": str(n),
                    "noise": "em", "snr_db": 12.0, "offset_s": offset_s}
                   for n in qs.HELDOUT_ALL]
        (root / "mix" / "manifest.json").write_text(
            json.dumps({"entries": entries}))
        for n in qs.HELDOUT_ALL:
            (root / "ecg" / f"{n}.atr").write_bytes(atr_bytes(beats))
        return root

    def _score(self, root, suffix, out):
        return qs.main(["score", "--set", "heldout",
                        "--prepared", str(root / "prepared"),
                        "--classes", str(root / "classes"),
                        "--events", str(root / "events.csv"),
                        "--ecg-dir", str(root / "ecg"),
                        "--mix", str(root / "mix"),
                        "--suffix", suffix, "--out", str(out)])

    def test_offset_300_counts(self):
        # Beats of every record: 500 (dropped, before the 300 s cut),
        # 108720 -> 2 s N, 109440 -> 4 s V, 111600 -> 10 s (dropped, at
        # the end of the last window). Detector events at 2 s and 4 s;
        # .cls QRS runs at the same doubled samples, so merged agrees.
        # Primary (10 records): beats N 10, V 10, found the same, 20
        # events all right; secondary (4): N 4, V 4, found 8.
        with tempfile.TemporaryDirectory() as d:
            root = self._build(d, "em_p12", 300.0,
                               [(500, 1), (108720, 1), (109440, 5),
                                (111600, 1)],
                               [1000, 2000],
                               cls_runs=((1000, 1000), (2000, 2000)))
            out = Path(d) / "held.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = self._score(root, "em_p12", out)
            self.assertEqual(rc, 0)
            rep = json.loads(out.read_text())
            self.assertEqual(rep["suffix"], "em_p12")
            det = rep["pools"]["primary"]["detector"]
            self.assertEqual(det["beats"], {"N": 10, "V": 10})
            self.assertEqual(det["found"], {"N": 10, "V": 10})
            self.assertEqual((det["events"], det["right"], det["false"]),
                             (20, 20, 0))
            self.assertEqual(det["comparison"]["all"],
                             {"both": 20, "detector_only": 0,
                              "model_only": 0, "none": 0})
            self.assertEqual(det["comparison"]["V"],
                             {"both": 10, "detector_only": 0,
                              "model_only": 0, "none": 0})
            self.assertEqual(det["comparison"]["false_far"], 0)
            sec = rep["pools"]["secondary"]["detector"]
            self.assertEqual(sec["beats"], {"N": 4, "V": 4})
            self.assertEqual(sum(sec["found"].values()), 8)
            self.assertEqual(rep["per_record"]["106_em_p12"]["record"], 106)

    def test_suffix_none_offset_0(self):
        # No offset: beats 1080 -> 3 s N and 1800 -> 5 s V, detector
        # events at the same times, all right in every pool.
        with tempfile.TemporaryDirectory() as d:
            root = self._build(d, "none", 0.0, [(1080, 1), (1800, 5)],
                               [1500, 2500],
                               cls_runs=((1500, 1500), (2500, 2500)))
            out = Path(d) / "held.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = self._score(root, "none", out)
            self.assertEqual(rc, 0)
            rep = json.loads(out.read_text())
            self.assertEqual(rep["suffix"], "none")
            det = rep["pools"]["primary"]["detector"]
            self.assertEqual(det["beats"], {"N": 10, "V": 10})
            self.assertEqual(sum(det["found"].values()), 20)
            self.assertEqual((det["events"], det["right"]), (20, 20))

    def test_limits_on_written_files(self):
        with tempfile.TemporaryDirectory() as d:
            held = Path(d) / "held.json"
            root = self._build(d, "none", 0.0, [(1080, 1), (1800, 5)],
                               [1500, 2500],
                               cls_runs=((1500, 1500), (2500, 2500)))
            noise = Path(d) / "noise.json"
            root2 = self._build(Path(d) / "mix2", "em_p12", 300.0,
                                [(108720, 1), (109440, 5)], [1000, 2000],
                                cls_runs=((1000, 1000), (2000, 2000)))
            ludb = Path(d) / "ludb.json"
            ludb.write_text(json.dumps({
                "set": "ludb", "suffix": None, "per_record": {},
                "pools": {"ludb": {"detector": {
                    "sensitivity": {"all": 0.99}, "ppv": 0.99,
                    "localization": {"all": {"p95_abs_ms": 10.0}}}}}}))
            with mock.patch.object(od, "verify_record_hashes"):
                self.assertEqual(self._score(root, "none", held), 0)
                self.assertEqual(self._score(root2, "em_p12", noise), 0)
            lim = Path(d) / "limits.json"
            rc = qs.main(["limits", "--heldout", str(held),
                          "--noise", str(noise), "--ludb", str(ludb),
                          "--time-p95-ms", "5", "--out", str(lim)])
            self.assertEqual(rc, 0)
            rep = json.loads(lim.read_text())
            self.assertTrue(rep["limits"]["Q1"]["pass"])
            self.assertTrue(rep["limits"]["Q5"]["pass"])
            self.assertTrue(rep["limits"]["Q8"]["pass"])
            # Q2 fails: no record has 20 counted V beats.
            self.assertFalse(rep["limits"]["Q2"]["pass"])
            # The wrong file (suffix em_p12 as --heldout) is refused
            # and writes nothing.
            bad = Path(d) / "bad.json"
            rc = qs.main(["limits", "--heldout", str(noise),
                          "--noise", str(noise), "--ludb", str(ludb),
                          "--time-p95-ms", "5", "--out", str(bad)])
            self.assertEqual(rc, 2)
            self.assertFalse(bad.exists())

    def test_missing_primary_record_refused(self):
        # The manifest without record 106: refusal, exit 2, no file.
        with tempfile.TemporaryDirectory() as d:
            root = self._build(d, "em_p12", 300.0,
                               [(108720, 1), (109440, 5)], [1000, 2000])
            man_path = root / "mix" / "manifest.json"
            man = json.loads(man_path.read_text())
            man["entries"] = [e for e in man["entries"]
                              if e["record"] != "106"]
            man_path.write_text(json.dumps(man))
            out = Path(d) / "held.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = self._score(root, "em_p12", out)
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()