#!/usr/bin/env python3
"""Unit tests for interval_score.py. Hand-written literals only; no LUDB
file and no network. Temporary folders only."""
from __future__ import annotations

import csv
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import interval_score as iscore
import ludb_score as ls
import openecg_desktop as od

MS = 1_000_000


def reg(wave, on, off, cs=False, ce=False, check="AGREED"):
    return {"wave": wave, "onset_ns": on, "offset_ns": off,
            "cut_start": cs, "cut_end": ce, "check": check}


def base_span():
    """T0 P QRS1 T1 QRS2 T2 on the 2 ms grid; QRS1 is index 2."""
    return [reg("T", 20 * MS, 40 * MS), reg("P", 100 * MS, 120 * MS),
            reg("QRS", 200 * MS, 240 * MS), reg("T", 400 * MS, 440 * MS),
            reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]


def marks_bytes(entries):
    """(sample, code) absolute times -> LUDB annotation bytes."""
    words, t = [], 0
    for s, code in entries:
        d = s - t
        if d < 1024:
            words.append((code << 10) | d)
        else:
            words.append(59 << 10)
            words.append((d >> 16) & 0xFFFF)
            words.append(d & 0xFFFF)
            words.append(code << 10)
        t = s
    words.append(0)
    return np.asarray(words, dtype="<u2").tobytes()


def write_csv(path, header, rows):
    with open(path, "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(header)
        w.writerows(rows)


# --- Part 1: the rules -------------------------------------------------------

class TestValues(unittest.TestCase):
    def test_all_four_values(self):
        span = base_span()
        self.assertEqual(iscore.value_or_reason(span, "PR", 2),
                         (100 * MS, None))
        self.assertEqual(iscore.value_or_reason(span, "QRS", 2),
                         (40 * MS, None))
        self.assertEqual(iscore.value_or_reason(span, "QT", 2),
                         (240 * MS, None))
        self.assertEqual(iscore.value_or_reason(span, "CENTRE", 2),
                         (600 * MS, None))

    def test_centre_odd_nanoseconds(self):
        span = base_span()
        span[4] = reg("QRS", 800 * MS + 1, 840 * MS + 1)
        # ((800000001 + 840000001) - 440000000) // 2 = 600000001
        self.assertEqual(iscore.value_or_reason(span, "CENTRE", 2),
                         (600000001, None))

    def test_stale_run_first(self):
        self.assertEqual(iscore.value_or_reason(base_span(), "PR", 2,
                                                stale=True),
                         (None, "STALE_RUN"))


class TestReasons(unittest.TestCase):
    def reason(self, span, t, i):
        return iscore.value_or_reason(span, t, i)[1]

    def test_overlap_shared_instant(self):
        span = base_span()
        # T0 ends at 40, P starts at 40: one shared sample.
        span[1] = reg("P", 40 * MS, 60 * MS)
        self.assertEqual(self.reason(span, "PR", 2), "OVERLAP")
        # The QRS duration uses no gap and is unaffected.
        self.assertEqual(iscore.value_or_reason(span, "QRS", 2),
                         (40 * MS, None))

    def test_split_qrs_both_sides(self):
        # nothing between them in the list, and no shared instant
        span = [reg("P", 100 * MS, 120 * MS),
                reg("QRS", 200 * MS, 240 * MS),
                reg("QRS", 242 * MS, 280 * MS),
                reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS),
                reg("T", 900 * MS, 920 * MS)]
        for t in ("PR", "QRS", "QT", "CENTRE"):
            self.assertEqual(self.reason(span, t, 1), "SPLIT_QRS")
        for t in ("PR", "QRS", "QT", "CENTRE"):
            self.assertEqual(self.reason(span, t, 2), "SPLIT_QRS")

    def test_ambiguous(self):
        # two P in the left gap
        span = base_span()
        span.insert(2, reg("P", 140 * MS, 160 * MS))
        self.assertEqual(self.reason(span, "PR", 3), "AMBIGUOUS")
        # a P before a T in the right gap
        span = base_span()
        span.insert(3, reg("P", 300 * MS, 320 * MS))
        self.assertEqual(self.reason(span, "QT", 2), "AMBIGUOUS")
        self.assertEqual(self.reason(span, "CENTRE", 2), "AMBIGUOUS")
        # a T before a P is clear
        span = base_span()
        span[3] = reg("T", 300 * MS, 320 * MS)
        span.insert(4, reg("P", 350 * MS, 370 * MS))
        self.assertEqual(iscore.value_or_reason(span, "QT", 2),
                         (120 * MS, None))
        # never for the QRS duration
        self.assertEqual(iscore.value_or_reason(span, "QRS", 2),
                         (40 * MS, None))

    def test_cut(self):
        span = base_span()
        span[2] = reg("QRS", 200 * MS, 240 * MS, ce=True)
        for t in ("PR", "QRS", "QT", "CENTRE"):
            self.assertEqual(self.reason(span, t, 2), "CUT")

    def test_span_edge(self):
        # the QRS is the first of the list
        span = [reg("QRS", 10 * MS, 18 * MS), reg("T", 20 * MS, 40 * MS),
                reg("P", 100 * MS, 120 * MS), reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "PR", 0), "SPAN_EDGE")
        self.assertEqual(self.reason(span, "QRS", 0), "SPAN_EDGE")
        # centre to centre has no next QRS
        span = [reg("T", 20 * MS, 40 * MS), reg("P", 100 * MS, 120 * MS),
                reg("QRS", 200 * MS, 240 * MS), reg("T", 400 * MS, 440 * MS)]
        self.assertEqual(self.reason(span, "CENTRE", 2), "SPAN_EDGE")

    def test_missing(self):
        # left gap has only a T
        span = [reg("T", 20 * MS, 40 * MS), reg("QRS", 200 * MS, 240 * MS),
                reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "PR", 1), "MISSING_P")
        # right gap has only a P
        span = [reg("T", 20 * MS, 40 * MS), reg("P", 100 * MS, 120 * MS),
                reg("QRS", 200 * MS, 240 * MS), reg("P", 300 * MS, 320 * MS),
                reg("QRS", 400 * MS, 440 * MS), reg("T", 500 * MS, 520 * MS)]
        self.assertEqual(self.reason(span, "QT", 2), "MISSING_T")

    def test_disagreed(self):
        span = base_span()
        span[1] = reg("P", 100 * MS, 120 * MS, check="DISAGREED")
        self.assertEqual(self.reason(span, "PR", 2), "DISAGREED")
        # "Not cross-checked" is allowed
        span[1] = reg("P", 100 * MS, 120 * MS, check="NOT_CROSS_CHECKED")
        self.assertEqual(iscore.value_or_reason(span, "PR", 2),
                         (100 * MS, None))

    def test_no_length(self):
        span = base_span()
        span[1] = reg("P", 100 * MS, 100 * MS)
        self.assertEqual(self.reason(span, "PR", 2), "NO_LENGTH")
        span = base_span()
        span[2] = reg("QRS", 200 * MS, 200 * MS)
        self.assertEqual(self.reason(span, "QRS", 2), "NO_LENGTH")

    def test_reason_order(self):
        # SPLIT_QRS before CUT
        span = [reg("P", 100 * MS, 120 * MS),
                reg("QRS", 200 * MS, 240 * MS, ce=True),
                reg("QRS", 242 * MS, 280 * MS),
                reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "QRS", 1), "SPLIT_QRS")
        # AMBIGUOUS before CUT
        span = base_span()
        span.insert(2, reg("P", 140 * MS, 160 * MS, ce=True))
        self.assertEqual(self.reason(span, "PR", 3), "AMBIGUOUS")
        # CUT before SPAN_EDGE
        span = [reg("QRS", 10 * MS, 30 * MS, ce=True),
                reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "QRS", 0), "CUT")
        # SPAN_EDGE before MISSING
        span = [reg("QRS", 10 * MS, 30 * MS), reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "PR", 0), "SPAN_EDGE")
        # MISSING before DISAGREED: the QRS is disagreed and no P lies
        # on that side, so MISSING_P holds
        span = [reg("T", 20 * MS, 40 * MS),
                reg("QRS", 200 * MS, 240 * MS, check="DISAGREED"),
                reg("T", 400 * MS, 440 * MS),
                reg("QRS", 800 * MS, 840 * MS), reg("T", 900 * MS, 920 * MS)]
        self.assertEqual(self.reason(span, "PR", 1), "MISSING_P")
        # DISAGREED before NO_LENGTH
        span = base_span()
        span[2] = reg("QRS", 200 * MS, 240 * MS, check="DISAGREED")
        span[3] = reg("T", 400 * MS, 400 * MS)
        self.assertEqual(self.reason(span, "QT", 2), "DISAGREED")
        # OVERLAP before everything but STALE_RUN/NOT_ANALYSED
        span = base_span()
        span[1] = reg("P", 40 * MS, 40 * MS, check="DISAGREED")
        self.assertEqual(self.reason(span, "PR", 2), "OVERLAP")


# --- Part 2: the expected intervals file --------------------------------------

R1_ROWS = [("R1", 0, "T", 20 * MS, 40 * MS),
           ("R1", 0, "P", 100 * MS, 120 * MS),
           ("R1", 0, "QRS", 200 * MS, 240 * MS),
           ("R1", 0, "T", 400 * MS, 440 * MS),
           ("R1", 0, "QRS", 800 * MS, 840 * MS),
           ("R1", 0, "T", 900 * MS, 920 * MS)]

NO_REF_TEXT = (
    "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason\n"
    "R1,0,200000000,PR,100000000,,,NO_REFERENCE\n"
    "R1,0,200000000,QRS,40000000,,,NO_REFERENCE\n"
    "R1,0,200000000,QT,240000000,,,NO_REFERENCE\n"
    "R1,0,200000000,CENTRE,600000000,,,NO_REFERENCE\n"
    "R1,0,800000000,PR,,MISSING_P,,NO_REFERENCE\n"
    "R1,0,800000000,QRS,40000000,,,NO_REFERENCE\n"
    "R1,0,800000000,QT,,SPAN_EDGE,,NO_REFERENCE\n"
    "R1,0,800000000,CENTRE,,SPAN_EDGE,,NO_REFERENCE\n")

WITH_REF_TEXT = (
    "id,window,qrs_onset_ns,interval,value_ns,reason,ref_ns,ref_reason\n"
    "R1,0,200000000,PR,100000000,,100000000,\n"
    "R1,0,200000000,QRS,40000000,,40000000,\n"
    "R1,0,200000000,QT,240000000,,240000000,\n"
    "R1,0,200000000,CENTRE,600000000,,600000000,\n"
    "R1,0,800000000,PR,,MISSING_P,,MISSING_P\n"
    "R1,0,800000000,QRS,40000000,,40000000,\n"
    "R1,0,800000000,QT,,SPAN_EDGE,,SPAN_EDGE\n"
    "R1,0,800000000,CENTRE,,SPAN_EDGE,,SPAN_EDGE\n")


class TestExpectedFile(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.regions = self.dir / "regions.csv"
        write_csv(self.regions, iscore.REGIONS_HEADER,
                  [(rid, w, wave, on, off, "false", "false", "AGREED")
                   for rid, w, wave, on, off in R1_ROWS])

    def tearDown(self):
        self.tmp.cleanup()

    def test_exact_text_without_reference(self):
        rows = iscore.read_regions(self.regions)
        text = iscore.format_intervals(
            iscore.expected_rows(iscore.group_regions(rows), None))
        self.assertEqual(text, NO_REF_TEXT)

    def test_exact_text_with_reference(self):
        ref = self.dir / "reference.csv"
        write_csv(ref, iscore.REFERENCE_HEADER,
                  [(rid, wave, on, off)
                   for rid, _w, wave, on, off in R1_ROWS])
        rows = iscore.read_regions(self.regions)
        text = iscore.format_intervals(
            iscore.expected_rows(iscore.group_regions(rows),
                                 iscore.read_reference(ref)))
        self.assertEqual(text, WITH_REF_TEXT)

    def test_unmatched_and_no_reference(self):
        ref = self.dir / "reference.csv"
        # the only reference QRS lies far from both model QRS
        write_csv(ref, iscore.REFERENCE_HEADER,
                  [("R1", "QRS", 5000 * MS, 5040 * MS)])
        rows = iscore.read_regions(self.regions)
        out = iscore.expected_rows(iscore.group_regions(rows),
                                   iscore.read_reference(ref))
        self.assertEqual({r["ref_reason"] for r in out}, {"UNMATCHED"})
        self.assertTrue(all(r["ref_ns"] is None for r in out))
        other = self.dir / "other.csv"
        write_csv(other, iscore.REFERENCE_HEADER,
                  [("R2", "QRS", 200 * MS, 240 * MS)])
        out = iscore.expected_rows(iscore.group_regions(rows),
                                   iscore.read_reference(other))
        self.assertEqual({r["ref_reason"] for r in out}, {"NO_REFERENCE"})

    def test_two_windows_never_combined(self):
        # a region behind the last T of window 1, so the QT of the last
        # beat has its T inside the list and gives a value
        rows = [r for r in R1_ROWS] + [("R1", 1, "T", 5 * MS, 10 * MS),
                                       ("R1", 1, "P", 50 * MS, 60 * MS),
                                       ("R1", 1, "QRS", 100 * MS, 140 * MS),
                                       ("R1", 1, "T", 300 * MS, 320 * MS),
                                       ("R1", 1, "P", 350 * MS, 370 * MS)]
        write_csv(self.regions, iscore.REGIONS_HEADER,
                  [(rid, w, wave, on, off, "false", "false", "AGREED")
                   for rid, w, wave, on, off in rows])
        out = iscore.expected_rows(
            iscore.group_regions(iscore.read_regions(self.regions)), None)
        w0 = {r["interval"]: r for r in out if r["window"] == 0}
        w1 = {r["interval"]: r for r in out if r["window"] == 1}
        # the QRS of window 0 sees nothing of window 1; its T is the
        # last region of the list, so SPAN_EDGE, not MISSING_T
        self.assertEqual(w0["QT"]["reason"], "SPAN_EDGE")
        self.assertEqual(w0["CENTRE"]["reason"], "SPAN_EDGE")
        # and the QRS of window 1 is SPAN_EDGE for centre to centre;
        # its QT has the T with a region behind it, so a value
        self.assertEqual(w1["CENTRE"]["reason"], "SPAN_EDGE")
        self.assertEqual(w1["PR"]["value_ns"], 50 * MS)
        self.assertEqual(w1["QT"]["value_ns"], 220 * MS)


# --- Matching -------------------------------------------------------------------

class TestMatching(unittest.TestCase):
    def test_one_to_one_both_directions(self):
        # one model QRS overlaps two reference QRS -> no match
        self.assertEqual(iscore.match_one_to_one([(100, 300)],
                                                 [(150, 200), (250, 300)]),
                         {})
        # one reference QRS overlaps two model QRS -> no match
        self.assertEqual(iscore.match_one_to_one([(100, 200), (150, 300)],
                                                 [(170, 180)]), {})
        # a clean single overlap matches in both directions
        self.assertEqual(iscore.match_one_to_one([(100, 200), (400, 500)],
                                                 [(150, 250)]), {0: 0})

    def test_ref_waves_pairing(self):
        marks = [(10, 39), (20, 24), (30, 40), (40, 39), (50, 1), (60, 40),
                 (70, 39), (80, 27), (90, 40)]
        waves, one_missing, both_missing = \
            iscore.reference_waves_from_marks(marks)
        self.assertEqual((one_missing, both_missing), (0, 0))
        self.assertEqual([(w["wave"], w["onset_ns"], w["offset_ns"])
                          for w in waves],
                         [("P", 20 * MS, 60 * MS),
                          ("QRS", 80 * MS, 120 * MS),
                          ("T", 140 * MS, 180 * MS)])
        # a missing first bracket: the end is set to the peak, cut,
        # and exactly one mark is missing
        waves, one_missing, _ = iscore.reference_waves_from_marks(marks[1:])
        self.assertEqual(one_missing, 1)
        self.assertEqual(waves[0], {"wave": "P", "onset_ns": 40 * MS,
                                    "offset_ns": 60 * MS, "cut_start": True,
                                    "cut_end": False, "check": "AGREED"})
        # zipped sorted lists would shift the later waves here
        self.assertEqual(waves[1]["onset_ns"], 80 * MS)
        # a missing last bracket
        waves, one_missing, _ = iscore.reference_waves_from_marks(marks[:-1])
        self.assertEqual(one_missing, 1)
        self.assertEqual(waves[2]["offset_ns"], 160 * MS)
        self.assertTrue(waves[2]["cut_end"])
        # a peak without both marks: both ends at the peak, cut
        waves, _, both_missing = iscore.reference_waves_from_marks([(50, 1)])
        self.assertEqual(both_missing, 1)
        self.assertEqual(waves, [{"wave": "QRS", "onset_ns": 100 * MS,
                                  "offset_ns": 100 * MS, "cut_start": True,
                                  "cut_end": True, "check": "AGREED"}])


# --- Parts 3 and 4: I1 and I2 ----------------------------------------------------

def small_intervals():
    groups = iscore.group_regions(
        [{"id": rid, "window": w, "wave": wave, "onset_ns": on,
          "offset_ns": off, "cut_start": False, "cut_end": False,
          "check": "AGREED"} for rid, w, wave, on, off in R1_ROWS])
    return iscore.expected_rows(groups, None)


class TestI1I2(unittest.TestCase):
    def test_i1_findings(self):
        exp = small_intervals()
        # a changed value
        act = [dict(r) for r in exp]
        act[0]["value_ns"] += 2 * MS
        d, delta, diffs = iscore.compare_rows(act, exp)
        self.assertEqual((d, delta), (1, 0))
        self.assertEqual(diffs[0]["columns"], ["value_ns"])
        # a changed reason
        act = [dict(r) for r in exp]
        act[4]["reason"] = "CUT"
        self.assertEqual(iscore.compare_rows(act, exp)[0], 1)
        # a missing row
        d, delta, _ = iscore.compare_rows(exp[:-1], exp)
        self.assertEqual((d, delta), (0, -1))
        # a changed reference column
        act = [dict(r) for r in exp]
        act[2]["ref_reason"] = "UNMATCHED"
        d, delta, diffs = iscore.compare_rows(act, exp)
        self.assertEqual((d, delta), (1, 0))
        self.assertEqual(diffs[0]["columns"], ["ref_reason"])

    def test_i2_finds_two_ms_wrong(self):
        exp = small_intervals()
        regions = [{"id": rid, "window": w, "wave": wave, "onset_ns": on,
                    "offset_ns": off, "cut_start": False, "cut_end": False,
                    "check": "AGREED"}
                   for rid, w, wave, on, off in R1_ROWS]
        self.assertEqual(iscore.i2_failures(exp, regions), [])
        # a QRS duration value that is 2 ms too long
        act = [dict(r) for r in exp]
        act[1]["value_ns"] += 2 * MS
        f = iscore.i2_failures(act, regions)
        self.assertEqual(len(f), 1)
        self.assertEqual(f[0]["interval"], "QRS")
        # a PR value that fits no P onset
        act = [dict(r) for r in exp]
        act[0]["value_ns"] -= 2 * MS
        self.assertEqual(len(iscore.i2_failures(act, regions)), 1)

    def test_readers_refuse(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "bad.csv"
            p.write_text("id,window\nR1,0\n", encoding="utf-8")
            with self.assertRaises(iscore.VerificationError):
                iscore.read_regions(p)
            with self.assertRaises(iscore.VerificationError):
                iscore.read_intervals(p)
            with self.assertRaises(iscore.VerificationError):
                iscore.read_reference(p)
        self.assertIsNone(iscore.read_reference(None))
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "ok.csv"
            write_csv(p, iscore.INTERVAL_HEADER,
                      [("R1", 0, 100, "PR", "", "MISSING_P", "",
                        "NO_REFERENCE")])
            rows = iscore.read_intervals(p)
            self.assertEqual(rows[0]["value_ns"], None)
            self.assertEqual(rows[0]["reason"], "MISSING_P")


# --- Statistics -------------------------------------------------------------------

class TestStats(unittest.TestCase):
    def test_empty_sets_give_null(self):
        s = iscore._error_stats([])
        self.assertEqual(s["count"], 0)
        self.assertIsNone(s["mean_ms"])
        self.assertIsNone(s["std_ms"])
        self.assertIsNone(s["max_abs_ms"])
        self.assertIsNone(iscore._ratio(3, 0))

    def test_std_needs_two(self):
        s = iscore._error_stats([2.0])
        self.assertEqual(s["count"], 1)
        self.assertIsNone(s["std_ms"])
        s = iscore._error_stats([0.0, 2.0])
        self.assertAlmostEqual(s["std_ms"], np.std([0.0, 2.0], ddof=1))


# --- Part 6: the scoring command on a synthetic set --------------------------------

# lead ii marks of the synthetic records, 2 ms per sample:
# P 955, QRS 1005, T 1395, QRS 1595, T 1795, each between ( and )
MARKS10 = [(950, 39), (955, 24), (960, 40), (1000, 39), (1005, 1),
           (1010, 40), (1390, 39), (1395, 27), (1400, 40), (1590, 39),
           (1595, 1), (1600, 40), (1790, 39), (1795, 27), (1800, 40)]
REGIONS10 = [("P", 1900 * MS, 1920 * MS), ("QRS", 2000 * MS, 2020 * MS),
             ("T", 2780 * MS, 2800 * MS), ("QRS", 3180 * MS, 3200 * MS),
             ("T", 3580 * MS, 3600 * MS)]

# The mixed record, hand worked by the reviewer from the document.
# Reference waves in ms (onset-offset), written as marks into ludb10 and
# ludb11 (2 ms per sample, the peak the middle of the wave):
# T 1000-1100, P 1300-1380, QRS 1500-1600, T 1800-1900, P 2200-2300,
# QRS 2400-2500, T 2700-2900, P 3200-3300, QRS 3400-3500, T 3700-3900,
# P 4200-4300, QRS 4400-4500, T 4700-4900, P 5200-5300, QRS 5400-5500,
# T 5700-5900, P 6200-6300, QRS 6400-6500, P 7000-7100, QRS 7200-7300,
# T 7500-7700, P 8500-8600.
MARKS_MIXED = [(500, 39), (525, 27), (550, 40),     # T 1000-1100
               (650, 39), (670, 24), (690, 40),     # P 1300-1380
               (750, 39), (775, 1), (800, 40),      # QRS 1500-1600
               (900, 39), (925, 27), (950, 40),     # T 1800-1900
               (1100, 39), (1125, 24), (1150, 40),  # P 2200-2300
               (1200, 39), (1225, 1), (1250, 40),   # QRS 2400-2500
               (1350, 39), (1400, 27), (1450, 40),  # T 2700-2900
               (1600, 39), (1625, 24), (1650, 40),  # P 3200-3300
               (1700, 39), (1725, 1), (1750, 40),   # QRS 3400-3500
               (1850, 39), (1900, 27), (1950, 40),  # T 3700-3900
               (2100, 39), (2125, 24), (2150, 40),  # P 4200-4300
               (2200, 39), (2225, 1), (2250, 40),   # QRS 4400-4500
               (2350, 39), (2400, 27), (2450, 40),  # T 4700-4900
               (2600, 39), (2625, 24), (2650, 40),  # P 5200-5300
               (2700, 39), (2725, 1), (2750, 40),   # QRS 5400-5500
               (2850, 39), (2900, 27), (2950, 40),  # T 5700-5900
               (3100, 39), (3125, 24), (3150, 40),  # P 6200-6300
               (3200, 39), (3225, 1), (3250, 40),   # QRS 6400-6500
               (3500, 39), (3525, 24), (3550, 40),  # P 7000-7100
               (3600, 39), (3625, 1), (3650, 40),   # QRS 7200-7300
               (3750, 39), (3800, 27), (3850, 40),  # T 7500-7700
               (4250, 39), (4275, 24), (4300, 40)]  # P 8500-8600
# Model regions of ludb10, window 0, ms, not cut, all AGREED.
REGIONS_MIXED = [("T", 1000 * MS, 1100 * MS), ("P", 1310 * MS, 1380 * MS),
                 ("QRS", 1510 * MS, 1600 * MS), ("T", 1800 * MS, 1900 * MS),
                 ("P", 2210 * MS, 2300 * MS), ("QRS", 2400 * MS, 2520 * MS),
                 ("T", 2700 * MS, 2930 * MS), ("P", 3050 * MS, 3100 * MS),
                 ("QRS", 3390 * MS, 3500 * MS), ("T", 3920 * MS, 4000 * MS),
                 ("QRS", 4100 * MS, 4150 * MS), ("P", 4220 * MS, 4300 * MS),
                 ("QRS", 4400 * MS, 4500 * MS), ("T", 4700 * MS, 4880 * MS),
                 ("P", 6210 * MS, 6300 * MS), ("QRS", 6410 * MS, 6510 * MS),
                 ("T", 6700 * MS, 6800 * MS), ("P", 7000 * MS, 7090 * MS),
                 ("QRS", 7200 * MS, 7290 * MS), ("T", 7500 * MS, 7700 * MS)]


class TestScoreCommand(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        ludb = self.dir / "ludb"
        (ludb / "data").mkdir(parents=True)
        sums = []
        data10 = marks_bytes(MARKS10)
        for rid in ls.VAL_IDS:
            p = ludb / "data" / f"{rid}.ii"
            p.write_bytes(data10 if rid in (10, 11) else marks_bytes([]))
            sums.append(f"{od.sha256_file(p)}  data/{rid}.ii")
        (ludb / "SHA256SUMS.published").write_text(
            "\n".join(sums) + "\n", encoding="utf-8")
        self.ludb = ludb
        prepared = self.dir / "prepared"
        prepared.mkdir()
        rows = [f"ludb{rid},0,0,{'NOISY' if rid == 11 else 'ACCEPTED'}"
                for rid in ls.VAL_IDS]
        (prepared / "windows.csv").write_text(
            "id,index,start_ns,result\n" + "\n".join(rows) + "\n",
            encoding="utf-8")
        self.prepared = prepared
        self.regions = self.dir / "regions.csv"
        write_csv(self.regions, iscore.REGIONS_HEADER,
                  [("ludb10", 0, wave, on, off, "false", "false", "AGREED")
                   for wave, on, off in REGIONS10])
        groups = iscore.group_regions(iscore.read_regions(self.regions))
        self.intervals = self.dir / "intervals.csv"
        self.intervals.write_text(
            iscore.format_intervals(iscore.expected_rows(groups, None)),
            encoding="utf-8")
        # the same model beats with an identical reference, and the
        # intervals file the check must accept through --reference
        self.ref_file = self.dir / "reference.csv"
        write_csv(self.ref_file, iscore.REFERENCE_HEADER,
                  [("ludb10", wave, on, off) for wave, on, off in REGIONS10])
        self.ref_intervals = self.dir / "ref_intervals.csv"
        self.ref_intervals.write_text(
            iscore.format_intervals(
                iscore.expected_rows(groups, iscore.read_reference(self.ref_file))),
            encoding="utf-8")
        self.out = self.dir / "out.json"

    def tearDown(self):
        self.tmp.cleanup()

    def _run(self):
        return iscore.main(["score", "--ludb", str(self.ludb),
                            "--prepared", str(self.prepared),
                            "--regions", str(self.regions),
                            "--intervals", str(self.intervals),
                            "--out", str(self.out)])

    def test_counters_and_sums(self):
        rc = self._run()
        self.assertEqual(rc, 0)
        rep = json.loads(self.out.read_text(encoding="utf-8"))
        pt = rep["scoring_on_ludb"]["per_type"]
        # MARKS10/REGIONS10: P is the first region of the list, so the
        # reference PR of beat 1 is SPAN_EDGE and beat 2 has no P in its
        # left gap: the PR reference set is empty. QT of beat 2 is
        # SPAN_EDGE (its T is last) and the centre of beat 2 has no next
        # QRS; the remaining beats are measured with zero errors.
        self.assertEqual([pt[t]["accepted"]["reference_set"]
                          for t in ("PR", "QRS", "QT", "CENTRE")],
                         [0, 2, 1, 1])
        self.assertEqual([pt[t]["accepted"]["measured"]
                          for t in ("PR", "QRS", "QT", "CENTRE")],
                         [0, 2, 1, 1])
        self.assertIsNone(pt["PR"]["accepted"]["yield"])
        self.assertEqual([pt[t]["accepted"]["yield"]
                          for t in ("QRS", "QT", "CENTRE")],
                         [1.0, 1.0, 1.0])
        # causes and model-value causes are empty here
        for t in ("PR", "QRS", "QT", "CENTRE"):
            self.assertEqual(pt[t]["accepted"]["unmeasured_causes"], {})
            self.assertEqual(pt[t]["accepted"]["model_value_causes"], {})
            self.assertEqual(pt[t]["accepted"]["wave_mismatch"], 0)
        # all 41: the refused record ludb11 adds its reference beats as
        # REFUSED_RECORD on top
        self.assertEqual(pt["PR"]["all41"]["reference_set"], 0)
        self.assertIsNone(pt["PR"]["all41"]["yield"])
        self.assertEqual(pt["QRS"]["all41"]["reference_set"], 4)
        self.assertEqual(pt["QRS"]["all41"]["measured"], 2)
        self.assertEqual(pt["QRS"]["all41"]["unmeasured_causes"],
                         {"REFUSED_RECORD": 2})
        self.assertEqual(pt["QT"]["all41"]["reference_set"], 2)
        self.assertEqual(pt["QT"]["all41"]["unmeasured_causes"],
                         {"REFUSED_RECORD": 1})
        self.assertEqual(pt["CENTRE"]["all41"]["reference_set"], 2)
        self.assertEqual(pt["CENTRE"]["all41"]["unmeasured_causes"],
                         {"REFUSED_RECORD": 1})
        # errors are all zero; the PR set is empty
        self.assertEqual(pt["PR"]["accepted"]["error_ms"]["count"], 0)
        self.assertIsNone(pt["PR"]["accepted"]["error_ms"]["mean_ms"])
        self.assertEqual(pt["PR"]["accepted"]["errors_by_record"], {})
        self.assertEqual(pt["QRS"]["accepted"]["error_ms"]["count"], 2)
        self.assertAlmostEqual(
            pt["QRS"]["accepted"]["error_ms"]["std_ms"], 0.0)
        self.assertEqual(pt["QT"]["accepted"]["errors_by_record"],
                         {"ludb10": [0.0]})
        # only 1 of the 40 accepted records has beats: a resample is empty
        # with probability (39/40)^40 = 0.363, so 363 +- 4 sigma of 1000
        boot = pt["QRS"]["accepted"]["bootstrap"]
        self.assertTrue(302 <= boot["skipped"] <= 424, boot["skipped"])
        self.assertEqual(boot["mean_signed_ms"]["low"], 0.0)
        self.assertEqual(rep["scoring_on_ludb"]["rejected"],
                         {"ludb11": "NOISY"})
        self.assertEqual(
            sum(rep["scoring_on_ludb"]
                ["peaks_with_one_mark_missing"].values()), 0)
        self.assertEqual(
            sum(rep["scoring_on_ludb"]
                ["peaks_with_both_marks_missing"].values()), 0)

    def test_score_refuses_on_i1_difference(self):
        text = self.intervals.read_text(encoding="utf-8")
        # change the QRS duration of the first beat by 2 ms
        text = text.replace("2000000000,QRS,20000000",
                            "2000000000,QRS,22000000")
        self.intervals.write_text(text, encoding="utf-8")
        self.assertEqual(self._run(), 2)
        self.assertFalse(self.out.exists())

    def test_score_refuses_missing_ids(self):
        p = self.prepared / "windows.csv"
        p.write_text("id,index,start_ns,result\nludb10,0,0,ACCEPTED\n",
                     encoding="utf-8")
        self.assertEqual(self._run(), 2)
        self.assertFalse(self.out.exists())

    def test_check_writes_and_exits(self):
        out = self.dir / "check.json"
        rc = iscore.main(["check", "--regions", str(self.regions),
                          "--intervals", str(self.intervals),
                          "--out", str(out)])
        self.assertEqual(rc, 0)
        rep = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(rep["i1"]["differing_rows"], 0)
        self.assertEqual(rep["i2"]["failures"], 0)
        # P is the first region of the list: PR of beat 1 is SPAN_EDGE,
        # of beat 2 MISSING_P
        self.assertEqual(rep["per_type"]["PR"]["values"], 0)
        self.assertEqual(rep["per_type"]["PR"]["reasons"],
                         {"SPAN_EDGE": 1, "MISSING_P": 1})
        self.assertEqual(rep["sha256"]["regions"],
                         od.sha256_file(self.regions))
        # a changed value: written, printed, exit 1
        bad = self.dir / "bad.csv"
        text = self.intervals.read_text(encoding="utf-8")
        text = text.replace("2000000000,QRS,20000000",
                            "2000000000,QRS,22000000")
        bad.write_text(text, encoding="utf-8")
        out2 = self.dir / "check2.json"
        rc = iscore.main(["check", "--regions", str(self.regions),
                          "--intervals", str(bad), "--out", str(out2)])
        self.assertEqual(rc, 1)
        rep = json.loads(out2.read_text(encoding="utf-8"))
        self.assertEqual(rep["i1"]["differing_rows"], 1)
        self.assertEqual(rep["i2"]["failures"], 1)

    def test_check_refuses_malformed(self):
        out = self.dir / "check.json"
        rc = iscore.main(["check", "--regions", str(self.dir / "none.csv"),
                          "--intervals", str(self.intervals),
                          "--out", str(out)])
        self.assertEqual(rc, 2)
        self.assertFalse(out.exists())

    def test_check_with_reference(self):
        # an intervals file with reference values: exit 0, 0 differences
        out = self.dir / "check_ref.json"
        rc = iscore.main(["check", "--regions", str(self.regions),
                          "--intervals", str(self.ref_intervals),
                          "--reference", str(self.ref_file),
                          "--out", str(out)])
        self.assertEqual(rc, 0)
        rep = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(rep["i1"]["differing_rows"], 0)
        self.assertEqual(rep["i1"]["row_delta"], 0)
        self.assertEqual(rep["i2"]["failures"], 0)
        self.assertEqual(rep["sha256"]["reference"],
                         od.sha256_file(self.ref_file))
        # one changed ref_ns: exit 1, one differing row
        text = self.ref_intervals.read_text(encoding="utf-8")
        text = text.replace("2000000000,QRS,20000000,,20000000",
                            "2000000000,QRS,20000000,,22000000")
        bad = self.dir / "bad_ref.csv"
        bad.write_text(text, encoding="utf-8")
        out2 = self.dir / "check_ref2.json"
        rc = iscore.main(["check", "--regions", str(self.regions),
                          "--intervals", str(bad),
                          "--reference", str(self.ref_file),
                          "--out", str(out2)])
        self.assertEqual(rc, 1)
        rep = json.loads(out2.read_text(encoding="utf-8"))
        self.assertEqual(rep["i1"]["differing_rows"], 1)
        self.assertEqual(rep["i1"]["differences"][0]["columns"], ["ref_ns"])

    def test_ref_qrs_over_two_model_qrs(self):
        # one reference QRS over two model QRS: both stay UNMATCHED
        ref = self.dir / "wide_ref.csv"
        write_csv(ref, iscore.REFERENCE_HEADER,
                  [("ludb10", "QRS", 1900 * MS, 3300 * MS)])
        groups = iscore.group_regions(iscore.read_regions(self.regions))
        out = iscore.expected_rows(groups, iscore.read_reference(ref))
        self.assertEqual({r["ref_reason"] for r in out}, {"UNMATCHED"})
        self.assertTrue(all(r["ref_ns"] is None for r in out))

    def test_score_mixed_record(self):
        # the reviewer worked this record out by hand from the document:
        # the same reference marks in ludb10 (accepted) and ludb11
        # (refused), and the model regions of REGIONS_MIXED; every
        # counter and statistic below is the hand-worked one.
        for rid in (10, 11):
            (self.dir / "ludb" / "data" / f"{rid}.ii").write_bytes(
                marks_bytes(MARKS_MIXED))
        sums = []
        for rid in ls.VAL_IDS:
            p = self.dir / "ludb" / "data" / f"{rid}.ii"
            sums.append(f"{od.sha256_file(p)}  data/{rid}.ii")
        (self.dir / "ludb" / "SHA256SUMS.published").write_text(
            "\n".join(sums) + "\n", encoding="utf-8")
        write_csv(self.regions, iscore.REGIONS_HEADER,
                  [("ludb10", 0, wave, on, off, "false", "false", "AGREED")
                   for wave, on, off in REGIONS_MIXED])
        groups = iscore.group_regions(iscore.read_regions(self.regions))
        self.intervals.write_text(
            iscore.format_intervals(iscore.expected_rows(groups, None)),
            encoding="utf-8")
        rc = self._run()
        self.assertEqual(rc, 0)
        rep = json.loads(self.out.read_text(encoding="utf-8"))
        pt = rep["scoring_on_ludb"]["per_type"]
        acc = {t: pt[t]["accepted"] for t in ("PR", "QRS", "QT", "CENTRE")}
        # the first reference QRS (1500-1600) is before 2 s: outside the
        # reference set; the model QRS at 4100 has no reference QRS
        self.assertEqual([acc[t]["reference_set"] for t in acc],
                         [6, 6, 5, 5])
        self.assertEqual([acc[t]["measured"] for t in acc], [5, 5, 3, 4])
        self.assertEqual(acc["PR"]["unmeasured_causes"], {"UNMATCHED": 1})
        self.assertEqual(acc["QRS"]["unmeasured_causes"], {"UNMATCHED": 1})
        self.assertEqual(acc["QT"]["unmeasured_causes"],
                         {"UNMATCHED": 1, "SPAN_EDGE": 1})
        self.assertEqual(acc["CENTRE"]["unmeasured_causes"], {"UNMATCHED": 1})
        self.assertEqual(acc["PR"]["model_value_causes"],
                         {"OUTSIDE_REFERENCE_SET": 1})
        self.assertEqual(acc["QRS"]["model_value_causes"],
                         {"OUTSIDE_REFERENCE_SET": 1, "UNMATCHED": 1})
        self.assertEqual(acc["QT"]["model_value_causes"],
                         {"OUTSIDE_REFERENCE_SET": 1,
                          "REFERENCE_UNAVAILABLE": 1})
        self.assertEqual(acc["CENTRE"]["model_value_causes"],
                         {"OUTSIDE_REFERENCE_SET": 1, "UNMATCHED": 1})
        # wave mismatches: the PR P 3050-3100 and the QT T 3920-4000 do
        # not overlap the reference ones; the centre of 3390 uses the
        # unmatched QRS at 4100 and the centre of 4400 has no match of
        # the next reference QRS; the QRS duration uses no other wave
        self.assertEqual([acc[t]["wave_mismatch"] for t in acc], [1, 0, 1, 2])
        self.assertEqual(acc["PR"]["errors_by_record"],
                         {"ludb10": [-10.0, 140.0, -20.0, 0.0, 0.0]})
        self.assertEqual(acc["QRS"]["errors_by_record"],
                         {"ludb10": [20.0, 10.0, 0.0, 0.0, -10.0]})
        self.assertEqual(acc["QT"]["errors_by_record"],
                         {"ludb10": [30.0, 110.0, -20.0]})
        self.assertEqual(acc["CENTRE"]["errors_by_record"],
                         {"ludb10": [-15.0, -320.0, 1010.0, -15.0]})
        self.assertEqual(acc["PR"]["error_ms"]["mean_ms"], 22.0)
        self.assertEqual(acc["QRS"]["error_ms"]["mean_ms"], 4.0)
        self.assertEqual(acc["QT"]["error_ms"]["mean_ms"], 40.0)
        self.assertEqual(acc["CENTRE"]["error_ms"]["mean_ms"], 165.0)
        self.assertEqual(acc["PR"]["error_ms"]["median_ms"], 0.0)
        self.assertEqual(acc["QRS"]["error_ms"]["median_ms"], 0.0)
        self.assertEqual(acc["QT"]["error_ms"]["median_ms"], 30.0)
        self.assertEqual(acc["CENTRE"]["error_ms"]["median_ms"], -15.0)
        pr = acc["PR"]["error_ms"]
        self.assertAlmostEqual(pr["std_ms"], 4420 ** 0.5)
        self.assertAlmostEqual(pr["p5_ms"], -18.0)
        self.assertAlmostEqual(pr["p95_ms"], 112.0)
        self.assertEqual(pr["median_abs_ms"], 10.0)
        self.assertAlmostEqual(pr["p95_abs_ms"], 116.0)
        self.assertEqual(pr["max_abs_ms"], 140.0)
        # all 41: the refused record ludb11 adds its reference beats as
        # REFUSED_RECORD on top of the accepted causes
        self.assertEqual([pt[t]["all41"]["reference_set"]
                          for t in ("PR", "QRS", "QT", "CENTRE")],
                         [12, 12, 10, 10])
        self.assertEqual([pt[t]["all41"]["measured"]
                          for t in ("PR", "QRS", "QT", "CENTRE")],
                         [5, 5, 3, 4])
        self.assertEqual(pt["PR"]["all41"]["unmeasured_causes"],
                         {"UNMATCHED": 1, "REFUSED_RECORD": 6})
        self.assertEqual(pt["QRS"]["all41"]["unmeasured_causes"],
                         {"UNMATCHED": 1, "REFUSED_RECORD": 6})
        self.assertEqual(pt["QT"]["all41"]["unmeasured_causes"],
                         {"UNMATCHED": 1, "SPAN_EDGE": 1, "REFUSED_RECORD": 5})
        self.assertEqual(pt["CENTRE"]["all41"]["unmeasured_causes"],
                         {"UNMATCHED": 1, "REFUSED_RECORD": 5})


if __name__ == "__main__":
    unittest.main()