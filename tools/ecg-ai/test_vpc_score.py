#!/usr/bin/env python3
"""Unit tests for vpc_score.py. Hand-written literals only; no record
folder and no network. Temporary folders only.

Times: the model grid is 2 ms (SAMPLE_NS = 2,000,000). Sample s of a
window is start + 2 s ms; 5000 samples are 10 s. A region reads the
samples from its onset sample to its offset sample, both inclusive.
"""
from __future__ import annotations

import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path

import numpy as np

import beat_score as bs
import openecg_desktop as od
import vpc_score as vs

MS = 1_000_000


def reg(on_ms, off_ms, wave="QRS", window=0, rid="mitbih105",
        cs=False, ce=False, check="AGREED"):
    return {"id": rid, "window": window, "wave": wave,
            "onset_ns": on_ms * MS, "offset_ns": off_ms * MS,
            "cut_start": cs, "cut_end": ce, "check": check}


def word(code, value):
    return (code << 10) | (value & 0x3FF)


def words_bytes(words):
    return b"".join(int(w).to_bytes(2, "little") for w in words)


# --- The hand-counted mixed record ------------------------------------------------
#
# One record, windows: 0 ACCEPTED at 0, 1 REJECTED (NOISY) at 6 s.
# Owned spans: window 0 [2 s, 8 s) analysed; window 1 [8 s, 14 s)
# refused. Counted beats are the annotations in the owned spans of
# ANALYSED windows: [2 s, 8 s).
#
# Regions (ms) in the regions-file order; every QRS is 40 ms long:
#   w0: P  860-890   Q9   900-940    T  950-980      (no beat near Q9)
#       P 2160-2190  Q1  2200-2240   T 2250-2280
#       P 3160-3190  Q2  3200-3240   T 3250-3280
#       P 4160-4190  Q3  4200-4240   T 4250-4280     (Q3 cut at the start)
#       P 5160-5190  Q4  5200-5240   T 5250-5280
#       P 6160-6190  Q5  6200-6240   T 6250-6280
#       P 7160-7190  Q6  7200-7240   T 7250-7280
#       P 7860-7890  Q7  7900-7940   T 7950-7980
#   w1: P 8060-8090  Q8  8100-8140   T 8150-8180     (NOT_ANALYSED)
#
# Eligibility (interval_score.value_or_reason, type QRS): every QRS is
# eligible except Q3 (CUT) and Q8 (window refused). Q9 is eligible
# (P before, T after, not at an edge).
#
# Model classes (ID.bcl, 2 ms per sample, onset and offset samples
# inclusive): Q1 vpc, Q2 vpc, Q3 vpc (unread, ineligible), Q4 vpc,
# Q5 vpc, Q6 sinus, Q7 vpc, Q9 vpc.
#
# Annotations (sample, code): b1 (796, N), b2 (1156, V), b3 (1516, E),
# b4 (1876, /), b5 (2236, F), b6 (2596, N), b7 (2898, V), b8 (2920, V).
# Matched one to one within 150 ms: Q1-b1, Q2-b2, Q3-b3, Q4-b4, Q5-b5,
# Q6-b6, Q7-b7 (130 ms), Q8-b8 (10 ms); Q9 unmatched.
#
# Hand counts:
#   Counted beats ([2 s, 8 s)): b1 N, b2 V, b3 V(E), b4 /, b5 F, b6 N.
#     V = 2, E alone = 1, N = 2, fusion = 1, paced = 1, unknown = 0.
#   Table (group -> model outcome):
#     N:      vpc 1 (Q1), sinus 1 (Q6)
#     V:      vpc 1 (Q2), CUT 1 (Q3)
#     fusion: vpc 1 (Q5)
#     paced:  vpc 1 (Q4)
#     unknown: (no beats)
#     no beat: vpc 1 (Q9: an analysed-window region without a beat)
#   Candidates (eligible and vpc): Q1, Q2, Q4, Q5, Q7, Q9.
#     right = Q2 (V), Q7 (V, b7 outside the analysed spans but "matched
#     to a V beat anywhere" counts for precision); wrong = Q1 (N),
#     Q4 (paced), Q5 (fusion), Q9 (unmatched).
#     precision = 2 / (2 + 4) = 1/3. Without fusion: 2 / 5.
#   Recall over counted V beats (b2, b3): found = b2 (Q2) -> 1/2.
#     Recall among eligible: b3 is matched to ineligible Q3, so
#     eligible counted = 1 (b2), found = 1.
#   Overall recall: V beats in ALL owned spans = b2, b3, b7, b8 = 4;
#     found = 1 -> 1/4.
#   Missed V by cause: b3 -> CUT.
#   False candidates: unmatched 1 (Q9), N 1 (Q1), paced 1 (Q4),
#     fusion 1 (Q5).
#   Per-class recall: only beats of the class's own group count.
#     sinus: Q6 on b6 (N) of 2 counted N -> 1/2. vpc: Q2 on b2 (V) of
#     2 counted V -> 1/2 (Q1 is on an N beat, Q7's beat is outside the
#     analysed spans). paced 0/1, fusion 0/1, unknown: no beats, null.
#   Gate: V in all owned 4, in analysed 2; N in all owned 2, analysed 2.
def hand_record():
    win_rows = [("mitbih105", 0, 0, "ACCEPTED"),
                ("mitbih105", 1, 6_000_000_000, "NOISY")]
    regions = [
        reg(860, 890, "P"), reg(900, 940), reg(950, 980, "T"),
        reg(2160, 2190, "P"), reg(2200, 2240), reg(2250, 2280, "T"),
        reg(3160, 3190, "P"), reg(3200, 3240), reg(3250, 3280, "T"),
        reg(4160, 4190, "P"), reg(4200, 4240, cs=True),
        reg(4250, 4280, "T"),
        reg(5160, 5190, "P"), reg(5200, 5240), reg(5250, 5280, "T"),
        reg(6160, 6190, "P"), reg(6200, 6240), reg(6250, 6280, "T"),
        reg(7160, 7190, "P"), reg(7200, 7240), reg(7250, 7280, "T"),
        reg(7860, 7890, "P"), reg(7900, 7940), reg(7950, 7980, "T"),
        reg(8060, 8090, "P", window=1), reg(8100, 8140, window=1),
        reg(8150, 8180, "T", window=1),
    ]
    labels = [(796, 1), (1156, 5), (1516, 10), (1876, 12), (2236, 6),
              (2596, 1), (2898, 5), (2920, 5)]
    bcl = bytearray(5000)          # one accepted window

    def fill(on_ms, off_ms, cls):
        # samples on_ms/2 .. off_ms/2, both inclusive
        bcl[on_ms // 2:off_ms // 2 + 1] = bytes([cls]) * (
            (off_ms - on_ms) // 2 + 1)

    fill(900, 940, 2)      # Q9 vpc
    fill(2200, 2240, 2)    # Q1 vpc
    fill(3200, 3240, 2)    # Q2 vpc
    fill(4200, 4240, 2)    # Q3 (ineligible, never read)
    fill(5200, 5240, 2)    # Q4 vpc
    fill(6200, 6240, 2)    # Q5 vpc
    fill(7200, 7240, 1)    # Q6 sinus
    fill(7900, 7940, 2)    # Q7 vpc
    return win_rows, regions, labels, bytes(bcl)


class TestHandRecord(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        wr, rr, labels, bcl = hand_record()
        cls.d = vs.analyse_record("mitbih105", wr, rr, labels, bcl)
        cls.s = cls.d["stats"]

    def test_beats_counted(self):
        self.assertEqual(self.s["beats_counted"],
                         {"V": 2, "E_alone": 1, "N": 2, "fusion": 1,
                          "paced": 1, "unknown": 0})

    def test_table(self):
        self.assertEqual(self.s["table"], {
            "V": {"vpc": 1, "CUT": 1},
            "N": {"vpc": 1, "sinus": 1},
            "fusion": {"vpc": 1},
            "paced": {"vpc": 1},
            "unknown": {},
            "no beat": {"vpc": 1},          # Q9
        })

    def test_precision(self):
        # 2 right of 6 candidates; without fusion 2 of 5.
        self.assertAlmostEqual(self.s["precision"], 2 / 6)
        self.assertAlmostEqual(self.s["precision_without_fusion"], 2 / 5)
        self.assertEqual(self.s["candidates"],
                         {"right": 2, "wrong": 4, "fusion_wrong": 1,
                          "unknown_counted": 0, "total": 6})

    def test_recall_overall_and_eligible(self):
        r = self.s["recall"]
        self.assertEqual(r["found"], 1)
        self.assertEqual(r["counted"], 2)
        self.assertEqual(r["eligible_counted"], 1)   # b3 is on CUT Q3
        o = self.s["overall_recall"]
        self.assertEqual(o, {"found": 1, "all_owned_v": 4})

    def test_candidate_outside_analysed_spans_is_right_not_found(self):
        # Q7 matched to b7 (8.05 s, outside the analysed owned spans):
        # right for precision (in the 2), not in the recall denominator.
        self.assertEqual(self.s["recall"]["counted"], 2)
        self.assertEqual(self.s["candidates"]["right"], 2)

    def test_missed_and_false(self):
        self.assertEqual(self.s["missed_vpc"], {"CUT": 1})
        self.assertEqual(self.s["false_candidates"],
                         {"unmatched": 1, "N": 1, "paced": 1, "fusion": 1})

    def test_gate(self):
        self.assertEqual(self.s["gate"],
                         {"V": {"all_owned": 4, "analysed": 2},
                          "N": {"all_owned": 2, "analysed": 2}})

    def test_per_class(self):
        pc = self.s["per_class"]
        # found_by_group counts only beats of the class's own group.
        self.assertAlmostEqual(pc["sinus"]["precision"], 1.0)
        self.assertAlmostEqual(pc["sinus"]["recall"], 1 / 2)
        self.assertAlmostEqual(pc["vpc"]["precision"], 2 / 6)
        self.assertAlmostEqual(pc["vpc"]["recall"], 1 / 2)
        self.assertIsNone(pc["paced"]["precision"])
        self.assertAlmostEqual(pc["paced"]["recall"], 0.0)
        self.assertIsNone(pc["fusion"]["precision"])
        self.assertAlmostEqual(pc["fusion"]["recall"], 0.0)
        self.assertIsNone(pc["unknown"]["precision"])
        self.assertIsNone(pc["unknown"]["recall"])   # no beats, null

    def test_none_class_is_only_counted(self):
        # An eligible region of class none: no KeyError, only the table
        # and the candidates count; never right or wrong.
        wr = [("mitbih105", 0, 0, "ACCEPTED")]
        rr = [reg(2160, 2190, "P"), reg(2200, 2240), reg(2250, 2280, "T")]
        d = vs.analyse_record("mitbih105", wr, rr, [(796, 1)], bytes(5000))
        s = d["stats"]
        self.assertEqual(d["rows"][0]["class"], "none")
        self.assertEqual(s["table"]["N"], {"none": 1})
        self.assertNotIn("none", s["per_class"])
        self.assertEqual(s["candidates"]["total"], 0)

    def test_unknown_beat_candidate_counted_only(self):
        # A vpc candidate on a Q beat is counted, never right or wrong.
        wr, rr, labels, bcl = hand_record()
        # replace b1's N code with Q (13): Q1 is then on an unknown beat
        labels[0] = (796, 13)
        d = vs.analyse_record("mitbih105", wr, rr, labels, bcl)
        s = d["stats"]
        self.assertEqual(s["candidates"]["unknown_counted"], 1)
        # precision now 2 of (2 + 2 wrong + 1 unmatched) = 2/5
        self.assertAlmostEqual(s["precision"], 2 / 5)
        # and the table counts the unknown group
        self.assertEqual(s["table"]["unknown"], {"vpc": 1})

    def test_unknown_beat_other_class_counted_only(self):
        # A sinus candidate on a Q beat: counted in neither right nor
        # wrong (same for paced and fusion).
        wr = [("mitbih105", 0, 0, "ACCEPTED")]
        rr = [reg(2160, 2190, "P"), reg(2200, 2240), reg(2250, 2280, "T")]
        bcl = bytearray(5000)
        bcl[1100:1121] = bytes([1]) * 21     # QRS samples 1100..1120
        d = vs.analyse_record("mitbih105", wr, rr, [(796, 13)],
                              bytes(bcl))
        pc = d["stats"]["per_class"]["sinus"]
        self.assertEqual(pc["candidates"], 1)
        self.assertEqual(pc["unknown_counted"], 1)
        self.assertEqual(pc["right"], 0)
        self.assertEqual(pc["wrong"], 0)
        self.assertIsNone(pc["precision"])

    def test_beats_text_rows_in_regions_file_order(self):
        rows = self.d["rows"]
        self.assertEqual([r["qrs_onset_ns"] // MS for r in rows],
                         [900, 2200, 3200, 4200, 5200, 6200, 7200, 7900,
                          8100])
        text = vs.beats_text(rows)
        lines = text.splitlines()
        self.assertEqual(lines[0], "id,window,qrs_onset_ns,class,reason")
        self.assertEqual(lines[1],
                         f"mitbih105,0,{900 * MS},vpc,")
        self.assertEqual(lines[-1],
                         f"mitbih105,1,{8100 * MS},,NOT_ANALYSED")


# --- region_class: none, TIE, grid, edges ------------------------------------------

class TestRegionClass(unittest.TestCase):
    def bcl_with(self, values):
        return bytes(values) + bytes(5000 - len(values))

    def test_none_edges_do_not_outvote(self):
        # 20 samples (40 ms of 2 ms grid): two vpc then 18 none; the
        # region 0..38 ms reads samples 0..19 inclusive: vpc wins.
        bcl = self.bcl_with([2, 2] + [0] * 18)
        self.assertEqual(vs.region_class(bcl, 0, 0, 0, 38 * MS), "vpc")

    def test_tie_is_tie(self):
        bcl = self.bcl_with([2] * 5 + [3] * 5)
        self.assertEqual(vs.region_class(bcl, 0, 0, 0, 18 * MS), "TIE")

    def test_tie_with_none_is_not_a_tie_of_none(self):
        # none excluded: 2 and 3 tie for the most -> TIE
        bcl = self.bcl_with([2] * 5 + [3] * 5 + [0] * 10)
        self.assertEqual(vs.region_class(bcl, 0, 0, 0, 38 * MS), "TIE")

    def test_all_none_is_none(self):
        self.assertEqual(vs.region_class(self.bcl_with([0] * 20), 0, 0,
                                         0, 38 * MS), "none")

    def test_offset_is_the_last_sample_inclusive(self):
        # sample 4 (at 8 ms) is the 2; offset 8 ms reads it.
        bcl = self.bcl_with([0, 0, 0, 0, 2])
        self.assertEqual(vs.region_class(bcl, 0, 0, 0, 8 * MS), "vpc")

    def test_one_sample_region(self):
        # onset == offset: one sample, class from it
        bcl = self.bcl_with([0] * 4 + [2])
        self.assertEqual(vs.region_class(bcl, 0, 0, 8 * MS, 8 * MS), "vpc")

    def test_off_grid_is_a_refusal(self):
        # 3 ms is on the old 1 ms grid but not on the 2 ms grid
        with self.assertRaises(od.VerificationError):
            vs.region_class(bytes(5000), 0, 0, 3 * MS, 10 * MS)

    def test_outside_window_is_a_refusal(self):
        with self.assertRaises(od.VerificationError):
            vs.region_class(bytes(5000), 0, 0, -MS, 10 * MS)
        # 10000 ms is sample 5000, outside the 5000-sample window
        with self.assertRaises(od.VerificationError):
            vs.region_class(bytes(5000), 0, 0, 0, 10000 * MS)


# --- accepted, rejected, accepted: the right part of ID.bcl --------------------------

class TestBclSlices(unittest.TestCase):
    def test_index_order_and_rejected(self):
        wr = [("mitbih105", 0, 0, "ACCEPTED"),
              ("mitbih105", 1, 6_000_000_000, "NOISY"),
              ("mitbih105", 2, 12_000_000_000, "ACCEPTED")]
        rr = [reg(2160, 2190, "P", 0), reg(2200, 2240, window=0),
              reg(2250, 2280, "T", 0),
              reg(2160, 2190, "P", 1), reg(2200, 2240, window=1),
              reg(2250, 2280, "T", 1),
              reg(14160, 14190, "P", 2), reg(14200, 14240, window=2),
              reg(14250, 14280, "T", 2)]
        # window 0 slice (bytes 0..4999): QRS 2200..2240 ms -> samples
        # 1100..1120 inclusive sinus; window 1 never read.
        # window 2 slice (bytes 5000..9999): QRS 14200..14240 ms at a
        # 12 s start -> samples 1100..1120 vpc.
        bcl = bytearray(10000)
        bcl[1100:1121] = bytes([1]) * 21
        bcl[5000 + 1100:5000 + 1121] = bytes([2]) * 21
        d = vs.analyse_record("mitbih105", wr, rr, [], bytes(bcl))
        classes = {(r["window"]): r["class"] for r in d["rows"]}
        self.assertEqual(classes, {0: "sinus", 1: "", 2: "vpc"})


# --- every reason appears in the file -------------------------------------------------

class TestEveryReason(unittest.TestCase):
    def test_reasons(self):
        wr = [("mitbih105", w, 0, "ACCEPTED") for w in range(7)]
        wr[6] = ("mitbih105", 6, 0, "NOISY")
        rr = [
            # window 0: OVERLAP (T over the QRS)
            reg(3000, 3040, window=0), reg(3020, 3060, "T", window=0),
            # window 1: SPLIT_QRS (two QRS with nothing between, no
            # closed overlap: the second onset is 1 ns after the first
            # offset)
            reg(2160, 2190, "P", window=1), reg(2200, 2240, window=1),
            dict(reg(2240, 2280, window=1), onset_ns=2_240_000_001),
            reg(2290, 2320, "T", window=1),
            # window 2: CUT
            reg(2160, 2190, "P", window=2),
            reg(2200, 2240, cs=True, window=2),
            reg(2250, 2280, "T", window=2),
            # window 3: SPAN_EDGE (the QRS is first)
            reg(3000, 3040, window=3), reg(3050, 3080, "T", window=3),
            # window 4: DISAGREED
            reg(2160, 2190, "P", window=4),
            reg(2200, 2240, check="DISAGREED", window=4),
            reg(2250, 2280, "T", window=4),
            # window 5: NO_LENGTH (one sample at most: onset == offset)
            reg(2160, 2190, "P", window=5), reg(2200, 2200, window=5),
            reg(2210, 2240, "T", window=5),
            # window 6: rejected -> NOT_ANALYSED
            reg(2160, 2190, "P", window=6), reg(2200, 2240, window=6),
            reg(2250, 2280, "T", window=6),
        ]
        d = vs.analyse_record("mitbih105", wr, rr, [], bytes(6 * 5000))
        reasons = {r["reason"] for r in d["rows"] if r["reason"]}
        self.assertEqual(reasons, {"OVERLAP", "SPLIT_QRS", "CUT",
                                   "SPAN_EDGE", "DISAGREED",
                                   "NO_LENGTH", "NOT_ANALYSED"})
        # every QRS row here carries exactly one of class and reason
        for r in d["rows"]:
            self.assertTrue(bool(r["class"]) != bool(r["reason"]))


# --- read_labels -------------------------------------------------------------------

class TestReadLabels(unittest.TestCase):
    def test_times_match_decode_annotations(self):
        data = words_bytes([
            word(60, 0),            # NUM: no time change
            word(1, 360),           # N at sample 360
            word(59, 0), 0, 720,    # SKIP +720
            word(10, 360),          # E at sample 1440
            word(14, 100),          # noise: not a beat
            word(63, 3), 0, 0,      # AUX: 3 text bytes padded to 2 words
            word(0, 0),             # end
        ])
        labels = vs.read_labels(data)
        self.assertEqual(labels, [(360, 1), (1440, 10)])
        decoded = od.decode_annotations(data, 360)
        self.assertEqual(decoded, [1.0, 4.0])
        # the same annotation times as part 1 gives
        self.assertEqual([vs.label_ns(s) for s, _c in labels],
                         bs.beats_ns_of_record({"ref": decoded}))

    def test_truncated_is_a_refusal(self):
        with self.assertRaises(od.VerificationError):
            vs.read_labels(words_bytes([word(1, 360)]))

    def test_odd_length_is_a_refusal(self):
        with self.assertRaises(od.VerificationError):
            vs.read_labels(b"\x00\x00\x00")


# --- read_bcl refusals ----------------------------------------------------------------

class TestReadBcl(unittest.TestCase):
    def test_missing(self):
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaises(od.VerificationError):
                vs.read_bcl(Path(d), "mitbih105", 1)

    def test_wrong_size(self):
        with tempfile.TemporaryDirectory() as d:
            Path(d, "mitbih105.bcl").write_bytes(bytes(4999))
            with self.assertRaises(od.VerificationError):
                vs.read_bcl(Path(d), "mitbih105", 1)

    def test_byte_above_5(self):
        with tempfile.TemporaryDirectory() as d:
            Path(d, "mitbih105.bcl").write_bytes(bytes(4999) + b"\x06")
            with self.assertRaises(od.VerificationError):
                vs.read_bcl(Path(d), "mitbih105", 1)

    def test_ok(self):
        with tempfile.TemporaryDirectory() as d:
            Path(d, "mitbih105.bcl").write_bytes(bytes(5000))
            self.assertEqual(len(vs.read_bcl(Path(d), "mitbih105", 1)), 5000)


# --- bootstrap: a record without any candidate is skipped ------------------------------

def stat_stub(rid, right=0, wrong=0, found=0, counted=0, false=None,
              hours=1.0):
    return {"id": rid, "candidates": {"right": right, "wrong": wrong},
            "recall": {"found": found, "counted": counted},
            "false_candidates": false or {}, "analysed_hours": hours}


class TestBootstrap(unittest.TestCase):
    def test_record_without_candidate_is_skipped_and_counted(self):
        stats = [stat_stub("a", right=2, wrong=0),
                 stat_stub("b", right=0, wrong=0)]
        r = vs.bootstrap(stats, "precision")
        self.assertEqual(r["n"], 2)
        self.assertGreater(r["skipped"], 0)     # resamples of b alone
        self.assertLessEqual(r["low"], r["high"])
        self.assertEqual(r["low"], 1.0)         # only a-bearing resamples
        self.assertEqual(r["high"], 1.0)

    def test_recall_skipped_without_v_beats(self):
        stats = [stat_stub("a", found=1, counted=2),
                 stat_stub("b", found=0, counted=0)]
        r = vs.bootstrap(stats, "recall")
        self.assertGreater(r["skipped"], 0)

    def test_empty_list(self):
        r = vs.bootstrap([], "precision")
        self.assertEqual(r, {"n": 0, "skipped": 0, "low": None,
                             "high": None})


# --- V4: 19 and 20 counted V beats ----------------------------------------------------

class TestV4(unittest.TestCase):
    def _limits(self, stats):
        pool = {"precision": 0.95,
                "recall": {"counted": 59, "found": 50}}
        return vs.limits_from(pool, stats, {"low": 0.9})

    def test_19_beats_is_not_judged(self):
        stats = [stat_stub("mitbih105", right=0, wrong=10, found=0,
                           counted=19)]
        lim = self._limits(stats)
        self.assertEqual(lim["V4"]["failing_records"], [])
        self.assertTrue(lim["V4"]["pass"])

    def test_20_beats_fails_and_is_listed(self):
        # precision 8/10 = 0.8 >= 0.7 but recall 12/20 = 0.6 >= 0.5: pass
        ok = [stat_stub("mitbih105", right=8, wrong=2, found=12,
                        counted=20)]
        bad = [stat_stub("mitbih111", right=5, wrong=5, found=12,
                         counted=20)]
        self.assertEqual(self._limits(ok)["V4"]["failing_records"], [])
        lim = self._limits(bad)
        self.assertEqual(lim["V4"]["failing_records"], ["mitbih111"])
        self.assertFalse(lim["V4"]["pass"])

    def test_20_beats_precision_below(self):
        bad = [stat_stub("mitbih113", right=13, wrong=7, found=10,
                         counted=20)]
        lim = self._limits(bad)
        self.assertEqual(lim["V4"]["failing_records"], ["mitbih113"])


# --- V5: 9 and 10 counted V beats ------------------------------------------------------

class TestV5(unittest.TestCase):
    def _limits(self, stats):
        pool = {"precision": 0.95,
                "recall": {"counted": 19, "found": 15}}
        return vs.limits_from(pool, stats, {"low": 0.9})

    def test_9_beats_pooled_over_6_per_hour_fails(self):
        # 6 false candidates over 1.0 h > 5
        stats = [stat_stub("mitbih105", false={"unmatched": 6}, hours=1.0)]
        lim = self._limits(stats)
        self.assertEqual(lim["V5"]["false_candidates"], 6)
        self.assertAlmostEqual(lim["V5"]["value"], 6.0)
        self.assertFalse(lim["V5"]["pass"])

    def test_no_few_beat_record_is_null_and_fails(self):
        # every record has at least 10 counted V beats: nothing to pool
        stats = [stat_stub("mitbih105", counted=10,
                           false={"unmatched": 100}, hours=1.0)]
        lim = self._limits(stats)
        self.assertIsNone(lim["V5"]["value"])
        self.assertFalse(lim["V5"]["pass"])

    def test_zero_hours_is_null_and_fails(self):
        stats = [stat_stub("mitbih105", false={"unmatched": 0}, hours=0.0)]
        lim = self._limits(stats)
        self.assertIsNone(lim["V5"]["value"])
        self.assertFalse(lim["V5"]["pass"])


# --- V3, V4, V5 use only the 12 primary records ---------------------------------------

class TestLimitsUseOnlyPrimary(unittest.TestCase):
    def test_overlap_record_does_not_change_the_limits(self):
        prim = [stat_stub("mitbih105", right=4, wrong=1, found=4,
                          counted=5, false={"unmatched": 1}, hours=1.0)]
        pool = {"precision": 0.8, "recall": {"counted": 5, "found": 4}}
        base = vs.limits_from(pool, prim, {"low": 0.8})
        # V5: 1 false candidate over 1.0 h -> 1.0 <= 5, passes
        self.assertAlmostEqual(base["V5"]["value"], 1.0)
        self.assertTrue(base["V5"]["pass"])
        # an overlap record with many false candidates and a failing
        # precision changes nothing: V3 comes from the PRIMARY bootstrap
        # argument, V4 and V5 filter to the primary ids.
        ovl = stat_stub("mitbih100", right=0, wrong=50, found=0,
                        counted=30, false={"unmatched": 200}, hours=1.0)
        w = vs.limits_from(pool, prim + [ovl], {"low": 0.8})
        self.assertEqual(w["V3"], base["V3"])
        self.assertEqual(w["V4"], base["V4"])
        self.assertEqual(w["V4"]["failing_records"], [])
        self.assertEqual(w["V5"], base["V5"])
        self.assertAlmostEqual(w["V5"]["value"], 1.0)


# --- U1 ----------------------------------------------------------------------------------

class TestU1(unittest.TestCase):
    def test_window_edges(self):
        # p near both ends: the range is clipped inside the window
        w = [3, 3, 2, 2, 2]
        self.assertEqual(vs.u1_class(w, 4), 2)   # [0, 4]: three 2s win
        w2 = [1] * 6 + [2] * 9
        # p = 0: [0, 10] -> six 1s vs five 2s: 1 wins
        self.assertEqual(vs.u1_class(w2, 0), 1)
        # p = 9: [0, 14] clipped to the window: nine 2s win
        self.assertEqual(vs.u1_class(w2, 9), 2)

    def test_tie_to_the_lowest_index(self):
        # 2 and 3 tie at two each: the lowest index (2) wins
        self.assertEqual(vs.u1_class([2, 2, 3, 3, 1], 2), 2)
        # all classes tie at one each: index 0 (none is included)
        self.assertEqual(vs.u1_class([0, 1, 2, 3, 4, 5], 2), 0)

    def test_upstream_mapping(self):
        # the model class names of the upstream mapping
        for sym in "NLRejAaJSn":
            self.assertEqual(vs.U1_MAP[sym], "sinus")
        self.assertEqual(vs.U1_MAP["V"], "vpc")
        self.assertEqual(vs.U1_MAP["E"], "vpc")
        self.assertEqual(vs.U1_MAP["F"], "fusion")
        self.assertEqual(vs.U1_MAP["f"], "fusion")
        self.assertEqual(vs.U1_MAP["/"], "paced")
        self.assertEqual(vs.U1_MAP["Q"], "unknown")
        self.assertEqual(vs.U1_MAP["?"], "unknown")
        self.assertEqual(set(vs.U1_MAP.values()), set(vs.U1_LABEL_GROUPS))
        # B and r are left out and counted
        self.assertNotIn("B", vs.U1_MAP)
        self.assertNotIn("r", vs.U1_MAP)
        self.assertEqual(vs.U1_LEFT_OUT, ("B", "r"))
        # and are in the label group N of the main table
        self.assertEqual(vs.SYMBOL_GROUP["B"], "N")
        self.assertEqual(vs.SYMBOL_GROUP["r"], "N")

    def test_pooled_f1(self):
        from collections import Counter
        conf = {"vpc": Counter({"vpc": 9, "sinus": 1}),
                "sinus": Counter({"sinus": 8, "vpc": 2})}
        pc = vs.u1_pooled(conf)
        # vpc: tp 9, predicted 11, true 10; f1 = 2*9/(2*9+1+2) = 18/21
        self.assertAlmostEqual(pc["vpc"]["precision"], 9 / 11)
        self.assertAlmostEqual(pc["vpc"]["recall"], 0.9)
        self.assertAlmostEqual(pc["vpc"]["f1"], 18 / 21)
        self.assertIsNone(pc["paced"]["precision"])
        self.assertIsNone(pc["paced"]["f1"])


# --- the beats command end to end ------------------------------------------------------

class TestBeatsCommand(unittest.TestCase):
    def _setup(self, root):
        prepared = Path(root) / "prepared"
        classes = Path(root) / "classes"
        for d in (prepared, classes):
            d.mkdir()
        Path(prepared, "windows.csv").write_text(
            "id,index,start_ns,result\nmitbih105,0,0,ACCEPTED\n",
            encoding="utf-8")
        regions = [reg(2160, 2190, "P"), reg(2200, 2240),
                   reg(2250, 2280, "T")]
        header = "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n"
        Path(prepared, "regions.csv").write_text(header + "".join(
            f"{r['id']},{r['window']},{r['wave']},{r['onset_ns']},"
            f"{r['offset_ns']},{str(r['cut_start']).lower()},"
            f"{str(r['cut_end']).lower()},{r['check']}\n" for r in regions),
            encoding="utf-8")
        # QRS 2200..2240 ms -> samples 1100..1120 inclusive
        bcl = bytearray(5000)
        bcl[1100:1121] = bytes([2]) * 21
        Path(classes, "mitbih105.bcl").write_bytes(bytes(bcl))
        return prepared, classes

    def test_beats_writes_the_file_without_ecg_dir(self):
        # --out is the file; no --ecg-dir and no labels
        with tempfile.TemporaryDirectory() as root:
            prepared, classes = self._setup(root)
            out = Path(root) / "beats.csv"
            rc = vs.main(["beats", "--prepared", str(prepared),
                          "--classes", str(classes),
                          "--regions", str(Path(prepared, "regions.csv")),
                          "--out", str(out)])
            self.assertEqual(rc, 0)
            text = out.read_text(encoding="utf-8")
            self.assertEqual(text.splitlines()[1],
                             f"mitbih105,0,{2200 * MS},vpc,")

    def test_check_exit_codes(self):
        with tempfile.TemporaryDirectory() as root:
            a, b = Path(root) / "a.csv", Path(root) / "b.csv"
            a.write_text("x\ny\n", encoding="utf-8")
            b.write_text("x\ny\n", encoding="utf-8")
            self.assertEqual(vs.main(["check", "--a", str(a), "--b",
                                      str(b)]), 0)
            b.write_text("x\nz\n", encoding="utf-8")
            self.assertEqual(vs.main(["check", "--a", str(a), "--b",
                                      str(b)]), 1)


# --- score refusals ----------------------------------------------------------------------

class TestScoreRefusals(unittest.TestCase):
    def _args(self, root, **over):
        d = dict(ecg_dir=str(Path(root) / "ecg"),
                 prepared=str(Path(root) / "prepared"),
                 regions=str(Path(root) / "prepared" / "regions.csv"),
                 beats=str(Path(root) / "beats.csv"),
                 out=str(Path(root) / "out.json"),
                 mix=None, suffix=None, classes=None)
        d.update(over)
        return Namespace(**d)

    def _setup(self, root):
        prepared = Path(root) / "prepared"
        classes = Path(root) / "classes"
        ecg = Path(root) / "ecg"
        for d in (prepared, classes, ecg):
            d.mkdir()
        Path(prepared, "windows.csv").write_text(
            "id,index,start_ns,result\nmitbih105,0,0,ACCEPTED\n",
            encoding="utf-8")
        header = ("id,window,wave,onset_ns,offset_ns,"
                  "cut_start,cut_end,check\n")
        Path(prepared, "regions.csv").write_text(header +
            f"mitbih105,0,P,{2160 * MS},{2190 * MS},false,false,AGREED\n"
            f"mitbih105,0,QRS,{2200 * MS},{2240 * MS},false,false,AGREED\n"
            f"mitbih105,0,T,{2250 * MS},{2280 * MS},false,false,AGREED\n",
            encoding="utf-8")
        Path(classes, "mitbih105.bcl").write_bytes(bytes(5000))
        Path(ecg, "mitbih105.atr").write_bytes(
            words_bytes([word(1, 796), word(0, 0)]))

    def test_without_classes_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root)
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(self._args(root))

    def test_missing_beats_file_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root)
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(self._args(root, classes=str(Path(root) / "c")))

    def test_differing_beats_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root)
            Path(root, "beats.csv").write_text("wrong\n", encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(self._args(root, classes=str(Path(root) / "c")))

    def test_missing_ids_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root)
            Path(root, "beats.csv").write_text("x\n", encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(self._args(root, classes=str(Path(root) / "c")))

    def test_mix_not_primary_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root)
            mix = Path(root) / "mix"
            mix.mkdir()
            Path(mix, "manifest.json").write_text(json.dumps({
                "constants": {"out_gain": 1000},
                "entries": [{"id": "mitbih100_em12db",
                             "record": "100", "offset_s": 300.0}]}),
                encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(self._args(root, mix=str(mix), suffix="em12db",
                                        classes=str(Path(root) / "classes")))


# --- score with --mix ----------------------------------------------------------------------

class TestMixScore(unittest.TestCase):
    """The noise_mix manifest stores the bare record number ("record":
    "105"): compare numbers. With --mix the limits are not evaluated:
    limits and allowed are null and no V lines are printed. A primary
    record missing in the manifest is reported by name; the other
    records are scored."""

    def _setup(self, root, present, missing):
        prepared = Path(root) / "prepared"
        classes = Path(root) / "classes"
        ecg = Path(root) / "ecg"
        for d in (prepared, classes, ecg):
            d.mkdir()
        lines = ["id,index,start_ns,result"]
        header = ("id,window,wave,onset_ns,offset_ns,"
                  "cut_start,cut_end,check\n")
        regions = header
        entries = []
        for n in present:
            mid = f"{n}_em12db"
            lines.append(f"{mid},0,0,ACCEPTED")
            regions += (f"{mid},0,P,{2160 * MS},{2190 * MS},false,false,"
                        f"AGREED\n"
                        f"{mid},0,QRS,{2200 * MS},{2240 * MS},false,false,"
                        f"AGREED\n"
                        f"{mid},0,T,{2250 * MS},{2280 * MS},false,false,"
                        f"AGREED\n")
            entries.append({"id": mid, "record": str(n),
                            "noise": "em", "snr_db": 12.0,
                            "offset_s": 300.0})
            Path(classes, f"{mid}.bcl").write_bytes(bytes(5000))
            # the clean record's annotation at mixed sample 796
            Path(ecg, f"{n}.atr").write_bytes(
                words_bytes([word(1, 108000 + 796), word(0, 0)]))
        Path(prepared, "windows.csv").write_text(
            "\n".join(lines) + "\n", encoding="utf-8")
        Path(prepared, "regions.csv").write_text(regions, encoding="utf-8")
        mix = Path(root) / "mix"
        mix.mkdir()
        Path(mix, "manifest.json").write_text(json.dumps({
            "constants": {"out_gain": 1000},
            "entries": entries,
            "missing": [{"id": f"{n}_em12db", "record": str(n),
                         "noise": "em", "snr_db": 12.0} for n in missing],
        }), encoding="utf-8")
        return mix

    def _score(self, root, present, missing):
        mix = self._setup(root, present, missing)
        beats_out = Path(root) / "beats.csv"
        rc = vs.main(["beats",
                      "--prepared", str(Path(root, "prepared")),
                      "--classes", str(Path(root, "classes")),
                      "--regions", str(Path(root, "prepared", "regions.csv")),
                      "--out", str(beats_out)])
        self.assertEqual(rc, 0)
        rc = vs.cmd_score(Namespace(
            ecg_dir=str(Path(root, "ecg")),
            prepared=str(Path(root, "prepared")),
            regions=str(Path(root, "prepared", "regions.csv")),
            beats=str(beats_out), out=str(Path(root, "out.json")),
            mix=str(mix), suffix="em12db",
            classes=str(Path(root, "classes"))))
        self.assertEqual(rc, 0)
        return json.loads(Path(root, "out.json").read_text(encoding="utf-8"))

    def test_limits_null_and_missing_reported(self):
        with tempfile.TemporaryDirectory() as root:
            report = self._score(root, [105, 111], [212])
            self.assertIsNone(report["limits"])
            self.assertIsNone(report["allowed"])
            self.assertEqual(report["missing_records"],
                             [n for n in vs.PRIMARY if n not in (105, 111)])
            self.assertEqual(sorted(report["per_record"]),
                             ["105_em12db", "111_em12db"])
            self.assertEqual(sorted(report["bootstrap"]),
                             ["ALL", "OVERLAP", "PRIMARY"])

    def test_one_present(self):
        with tempfile.TemporaryDirectory() as root:
            report = self._score(root, [105], [])
            self.assertEqual(report["missing_records"],
                             [n for n in vs.PRIMARY if n != 105])
            self.assertIsNone(report["limits"])
            self.assertIsNone(report["allowed"])

    def test_no_primary_entry_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            self._setup(root, [], [105, 111, 113, 121, 200, 210, 212, 214,
                                    219, 222, 228, 234])
            Path(root, "prepared", "windows.csv").write_text(
                "id,index,start_ns,result\n", encoding="utf-8")
            beats_out = Path(root, "beats.csv")
            beats_out.write_text("x\n", encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                vs.cmd_score(Namespace(
                    ecg_dir=str(Path(root, "ecg")),
                    prepared=str(Path(root, "prepared")),
                    regions=str(Path(root, "prepared", "regions.csv")),
                    beats=str(beats_out), out=str(Path(root, "out.json")),
                    mix=str(Path(root, "mix")), suffix="em12db",
                    classes=str(Path(root, "classes"))))


# --- export-mix ---------------------------------------------------------------------------

class TestExportMix(unittest.TestCase):
    def test_f64_in_mv_and_ids_stay(self):
        with tempfile.TemporaryDirectory() as root:
            mix, out = Path(root) / "mix", Path(root) / "out"
            mix.mkdir()
            Path(mix, "manifest.json").write_text(json.dumps({
                "constants": {"out_gain": 1000},
                "entries": [{"id": "mitbih105_em12db",
                             "record": "mitbih105", "offset_s": 300.0}]}),
                encoding="utf-8")
            data = np.array([1000, 7, -2000, 7], dtype="<i2")
            Path(mix, "mitbih105_em12db.dat").write_bytes(data.tobytes())
            rc = vs.main(["export-mix", "--mix", str(mix), "--out",
                          str(out)])
            self.assertEqual(rc, 0)
            self.assertEqual(
                Path(out, "manifest.txt").read_text(encoding="ascii"),
                "mitbih105_em12db 360 2\n")
            f64 = np.frombuffer(
                Path(out, "mitbih105_em12db.f64").read_bytes(), dtype="<f8")
            self.assertTrue(np.array_equal(f64, np.array([1.0, -2.0])))

    def test_bad_gain_is_a_refusal(self):
        with tempfile.TemporaryDirectory() as root:
            mix = Path(root) / "mix"
            mix.mkdir()
            Path(mix, "manifest.json").write_text(json.dumps({
                "constants": {"out_gain": 200},
                "entries": []}), encoding="utf-8")
            rc = vs.main(["export-mix", "--mix", str(mix),
                          "--out", str(Path(root) / "out")])
            self.assertEqual(rc, 2)


if __name__ == "__main__":
    unittest.main()