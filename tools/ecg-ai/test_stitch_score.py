#!/usr/bin/env python3
"""Stdlib unittest suite for stitch_score.py.

Every expected value is computed by hand from docs/ecg-event-stitching.md
and the review, never by calling the code under test.

Run:  python -m unittest test_stitch_score -v   (from tools/ecg-ai)
"""

import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import stitch_score as ss
import openecg_desktop as od


def W(k, events, result="ACCEPTED"):
    """One window as load_sessions would hand it over."""
    return {"index": k, "result": result,
            "observed": result == "ACCEPTED", "events": list(events)}


def run_stitch(windows, M, mode="prompt"):
    settle, observed = ss.settle_and_observed(windows, mode)
    return ss.stitch(windows, settle, observed, M)


# ---------------------------------------------------------------------------
# Stitch rules
# ---------------------------------------------------------------------------

class TestStitchRules(unittest.TestCase):
    def test_duplicate_releases_a_suppresses_b(self):
        # B = 8000, M = 50. a = 7960 < B <= b = 8010, d = 50 <= M.
        # a is released (owner 0, AGREED 50, held in [B-M, B) so it waits
        # for window 1: max settle 0..1 = 16000). b is suppressed.
        st = run_stitch([W(0, [7960]), W(1, [8010])], 50)
        self.assertEqual(st["events"], [
            {"time": 7960, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 50, "release": 16000}])
        self.assertEqual(st["suppressed"],
                         [{"time": 8010, "source": 1, "owner": 1}])
        self.assertEqual(st["recovered"], [])
        self.assertEqual(st["unpaired_outside"], 0)

    def test_lost_beat_recovered_once(self):
        # b = 7980 < B = 8000 <= a = 8020, d = 40. a is released once,
        # recovered with owner 1; b is not released and not suppressed.
        # a is held (recovered): max settle 0..1 = 16000. In the zone of
        # boundary 8000 of owner 1 and paired there: AGREED 40.
        st = run_stitch([W(0, [8020]), W(1, [7980])], 150)
        self.assertEqual(st["events"], [
            {"time": 8020, "source": 0, "owner": 1, "basis": "AGREED",
             "uncertainty": 40, "release": 16000}])
        self.assertEqual(st["recovered"],
                         [{"time": 8020, "source": 0, "owner": 1}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_both_on_the_left(self):
        # a = 7900, b = 7910, both < B = 8000: a (owner 0) is released,
        # b is not. a is held in [B-M, B): release 16000.
        st = run_stitch([W(0, [7900]), W(1, [7910])], 150)
        self.assertEqual(st["events"], [
            {"time": 7900, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 10, "release": 16000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["recovered"], [])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_both_on_the_right(self):
        # a = 8060, b = 8020, both >= B = 8000: b (owner 1) is released,
        # a is not. b is not held: max settle 0..1 = 16000.
        st = run_stitch([W(0, [8060]), W(1, [8020])], 150)
        self.assertEqual(st["events"], [
            {"time": 8020, "source": 1, "owner": 1, "basis": "AGREED",
             "uncertainty": 40, "release": 16000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["recovered"], [])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_unpaired_owned_and_unpaired_outside(self):
        # 3000 and 7000 are owned by window 0 and in no zone: INTERIOR,
        # release max settle 0..0 = 10000. 20000 of source 1 is outside
        # every span: not released, only counted.
        st = run_stitch([W(0, [3000, 7000]), W(1, [20000])], 50)
        self.assertEqual([e["time"] for e in st["events"]], [3000, 7000])
        for e in st["events"]:
            self.assertEqual(e["basis"], "INTERIOR")
            self.assertIsNone(e["uncertainty"])
            self.assertEqual(e["release"], 10000)
            self.assertEqual(e["owner"], 0)
        self.assertEqual(st["unpaired_outside"], 1)

    def test_distance_exactly_M_and_M_plus_1(self):
        # d = 50 = M: paired, AGREED with uncertainty 50.
        st = run_stitch([W(0, [7960]), W(1, [8010])], 50)
        self.assertEqual(st["events"][0]["basis"], "AGREED")
        self.assertEqual(st["events"][0]["uncertainty"], 50)
        self.assertEqual(len(st["suppressed"]), 1)
        # d = 51 = M + 1: not paired. Both are owned, in the zone of
        # boundary 8000, both windows observed: NOT_AGREED, uncertainty
        # None. 7955 is held in [B-M, B): release 16000; 8006 is not:
        # max settle 0..1 = 16000 as well (window 1 settles later).
        st = run_stitch([W(0, [7955]), W(1, [8006])], 50)
        self.assertEqual(st["events"], [
            {"time": 7955, "source": 0, "owner": 0, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000},
            {"time": 8006, "source": 1, "owner": 1, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000}])
        self.assertEqual(st["suppressed"], [])

    def test_pair_outside_all_zones_is_interior_even_when_paired(self):
        # M = 10: B - M - 5 = 7985 and B - M + 3 = 7993, d = 8 <= M,
        # both < B = 8000: a is released. 7985 is below B - M = 7990, so
        # it is in no zone of owner 0: INTERIOR with uncertainty None,
        # even though it was paired. Not held: release max settle 0..0
        # = 10000.
        st = run_stitch([W(0, [7985]), W(1, [7993])], 10)
        self.assertEqual(st["events"], [
            {"time": 7985, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000}])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_close_beats_below_at_above_M_stay_two(self):
        # M = 10, spacing s = 9, 10 and 11 ms; both windows see both
        # beats (events 1 ms apart), the greedy order keeps them two.
        # s = 9: pairs (7990, 7991) and (7999, 8000).
        st = run_stitch([W(0, [7990, 7999]), W(1, [7991, 8000])], 10)
        self.assertEqual(st["events"], [
            {"time": 7990, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000},
            {"time": 7999, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000}])
        self.assertEqual(st["suppressed"],
                         [{"time": 8000, "source": 1, "owner": 1}])
        self.assertEqual(st["unpaired_outside"], 1)   # b = 7991
        # s = 10: pairs (7990, 7991) both left and (8000, 8001) both
        # right; the cross candidate (8000, 7991) d = 9 loses the
        # distance order.
        st = run_stitch([W(0, [7990, 8000]), W(1, [7991, 8001])], 10)
        self.assertEqual(st["events"], [
            {"time": 7990, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000},
            {"time": 8001, "source": 1, "owner": 1, "basis": "AGREED",
             "uncertainty": 1, "release": 16000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["unpaired_outside"], 2)   # 7991 and 8000
        # s = 11: the cross candidate (8001, 7991) d = 10 = M loses to
        # the two d = 1 pairs; both beats stay two events.
        st = run_stitch([W(0, [7990, 8001]), W(1, [7991, 8002])], 10)
        self.assertEqual(st["events"], [
            {"time": 7990, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000},
            {"time": 8002, "source": 1, "owner": 1, "basis": "AGREED",
             "uncertainty": 1, "release": 16000}])
        self.assertEqual(st["unpaired_outside"], 2)   # 7991 and 8001

    def test_close_beats_seen_by_one_window_only(self):
        # d = 12 > M = 10: not paired. Both owned, both in the zone of
        # boundary 8000, both observed: NOT_AGREED. 7990 = B - M is
        # held: release 16000; 8002: release 16000.
        st = run_stitch([W(0, [7990]), W(1, [8002])], 10)
        self.assertEqual(st["events"], [
            {"time": 7990, "source": 0, "owner": 0, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000},
            {"time": 8002, "source": 1, "owner": 1, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000}])

    def test_partial_duplicate_of_two_close_beats(self):
        # M = 50. Window 0 sees 7960 and 7990, window 1 only 7992. Pairs
        # with d <= M: (7990, 7992) d = 2 and (7960, 7992) d = 32; the
        # greedy takes (7990, 7992) first, both < B = 8000: 7990 is
        # released, 7992 stays unpaired. 7960 is unpaired, owned by
        # window 0 and in the zone of boundary 8000 with observed
        # neighbour: NOT_AGREED, held in [B-M, B) = [7950, 8000): release
        # 16000. 7990 is AGREED 2, held in the same zone: release 16000.
        # 7992 is outside the owned span of window 1: only counted.
        st = run_stitch([W(0, [7960, 7990]), W(1, [7992])], 50)
        self.assertEqual(st["events"], [
            {"time": 7960, "source": 0, "owner": 0, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000},
            {"time": 7990, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 2, "release": 16000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_greedy_tie_order(self):
        # M = 10. Candidates with d = 1: (7994, 7995), (7996, 7995),
        # (7996, 7997), (7998, 7997); ordered by (distance, order in k,
        # order in k+1) the greedy takes (7994, 7995) and (7996, 7997),
        # both on the left: 7994 and 7996 (owner 0) are released, both
        # held in [B-M, B): release 16000. 7998 stays unpaired, is owned
        # by window 0 and lies in the zone of boundary 8000 whose other
        # window is observed: NOT_AGREED, held in [B-M, B): release
        # 16000. Only 7995 and 7997 are not released.
        st = run_stitch([W(0, [7994, 7996, 7998]), W(1, [7995, 7997])], 10)
        self.assertEqual(st["events"], [
            {"time": 7994, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000},
            {"time": 7996, "source": 0, "owner": 0, "basis": "AGREED",
             "uncertainty": 1, "release": 16000},
            {"time": 7998, "source": 0, "owner": 0, "basis": "NOT_AGREED",
             "uncertainty": None, "release": 16000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["recovered"], [])
        self.assertEqual(st["unpaired_outside"], 2)

    def test_neighbour_unobserved_on_either_side(self):
        # Window 1 unobserved: no pairing at either boundary. 7995 of
        # source 0 is owned and in the zone of boundary 8000 whose other
        # window is unobserved: NEIGHBOUR_UNOBSERVED, held: max settle
        # 0..1 = 16000. 14000 of source 2 is owned and in the zone of
        # boundary 14000 whose other window is unobserved:
        # NEIGHBOUR_UNOBSERVED, not held (last window): max settle 0..2
        # = 22000. 13995 of source 2 is not owned by its source: not
        # released, only counted.
        st = run_stitch([W(0, [3000, 7995]), W(1, [], "MOTION"),
                         W(2, [13995, 14000])], 50)
        self.assertEqual(st["events"], [
            {"time": 3000, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000},
            {"time": 7995, "source": 0, "owner": 0,
             "basis": "NEIGHBOUR_UNOBSERVED", "uncertainty": None,
             "release": 16000},
            {"time": 14000, "source": 2, "owner": 2,
             "basis": "NEIGHBOUR_UNOBSERVED", "uncertainty": None,
             "release": 22000}])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_outside_event_in_a_zone_is_not_released(self):
        # 7995 of source 1 lies in the zone [7950, 8050) of boundary
        # 8000 but window 1 does not own it (its span starts at 8000):
        # not released, only counted, also with an observed neighbour.
        st = run_stitch([W(0, [3000]), W(1, [7995])], 50)
        self.assertEqual([e["time"] for e in st["events"]], [3000])
        self.assertEqual(st["unpaired_outside"], 1)
        # With an unobserved neighbour it is still not released: 13995
        # of source 2 is in the zone [13950, 14050) of boundary 14000
        # and window 1 is unobserved, but window 2 does not own 13995.
        st = run_stitch([W(0, [3000]), W(1, [], "MOTION"),
                         W(2, [13995])], 50)
        self.assertEqual([e["time"] for e in st["events"]], [3000])
        self.assertEqual(st["unpaired_outside"], 1)

    def test_first_and_last_window_outer_zones(self):
        # Single window: the zone [1950, 2050) of the left boundary has
        # no neighbour at all: NEIGHBOUR_UNOBSERVED. 2010 is owned:
        # release max settle 0..0 = 10000, not held (no right boundary).
        st = run_stitch([W(0, [2010, 3000])], 50)
        self.assertEqual(st["events"], [
            {"time": 2010, "source": 0, "owner": 0,
             "basis": "NEIGHBOUR_UNOBSERVED", "uncertainty": None,
             "release": 10000},
            {"time": 3000, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000}])
        # Last window: the zone [13950, 14050) of boundary 14000 has no
        # neighbour: NEIGHBOUR_UNOBSERVED, release max settle 0..1 =
        # 16000.
        st = run_stitch([W(0, [3000]), W(1, [13990])], 50)
        self.assertEqual(st["events"], [
            {"time": 3000, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000},
            {"time": 13990, "source": 1, "owner": 1,
             "basis": "NEIGHBOUR_UNOBSERVED", "uncertainty": None,
             "release": 16000}])

    def test_rejected_window_stored_events_never_used(self):
        # Window 1 is rejected and stores events; they change nothing.
        st = run_stitch([W(0, [3000]), W(1, [8500, 3000], "REJECTED")], 50)
        self.assertEqual(st["events"], [
            {"time": 3000, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000}])
        self.assertEqual(st["suppressed"], [])
        self.assertEqual(st["recovered"], [])
        self.assertEqual(st["unpaired_outside"], 0)

    def test_release_times_do_not_decrease(self):
        # 3000 INTERIOR (not held, 10000); 7990 in the zone [7950, 8050)
        # of boundary 8000 with observed neighbour: NOT_AGREED, held,
        # 16000; 8100 is outside [7950, 8050): INTERIOR, not held, 16000;
        # 14010 is in the zone of boundary 14000 whose other window 1 is
        # observed: NOT_AGREED, last window, not held, 22000. Along the
        # time order the release times never decrease, and the S1 checks
        # pass.
        windows = [W(0, [3000, 7990]), W(1, [8100]), W(2, [14010])]
        st = run_stitch(windows, 50)
        self.assertEqual([e["time"] for e in st["events"]],
                         [3000, 7990, 8100, 14010])
        self.assertEqual([e["release"] for e in st["events"]],
                         [10000, 16000, 16000, 22000])
        self.assertEqual([e["basis"] for e in st["events"]],
                         ["INTERIOR", "NOT_AGREED", "INTERIOR",
                          "NOT_AGREED"])
        plain = [(0, 3000), (0, 7990), (1, 8100), (2, 14010)]
        observed = [True, True, True]
        self.assertEqual(ss.s1_violations(st, plain, observed, 50), 0)


# ---------------------------------------------------------------------------
# late mode
# ---------------------------------------------------------------------------

class TestLateMode(unittest.TestCase):
    def test_settle_and_observed(self):
        windows = [W(k, []) for k in range(8)]
        settle, observed = ss.settle_and_observed(windows, "prompt")
        self.assertEqual(settle, [10000, 16000, 22000, 28000, 34000,
                                  40000, 46000, 52000])
        self.assertEqual(observed, [True] * 8)
        # late: k = 3 is ACCEPTED but k % 7 == 3: never answers, becomes
        # unobserved and settles at 28000 + 12000 = 40000. Others use
        # [0, 3000, 11000, 1000, 12000, 7000][k % 6].
        settle, observed = ss.settle_and_observed(windows, "late")
        self.assertEqual(settle, [10000, 19000, 33000, 40000, 46000,
                                  47000, 46000, 55000])
        self.assertEqual(observed, [True, True, True, False, True, True,
                                    True, True])

    def test_never_answering_window(self):
        # 19990 of source 2 is in the zone [19950, 20050) of boundary
        # 20000; in late mode window 3 never answers: NEIGHBOUR_UNOBSERVED.
        # Held in [B-M, B): max settle 0..3 = 40000. Window 3 stores
        # 22000 but is unobserved in late mode and releases nothing.
        # 27000 of source 4: in no zone: INTERIOR, max settle 0..4 =
        # 46000.
        windows = [W(0, [3000]), W(1, []), W(2, [19990]), W(3, [22000]),
                   W(4, [27000]), W(5, []), W(6, []), W(7, [])]
        st = run_stitch(windows, 50, mode="late")
        self.assertEqual(st["events"], [
            {"time": 3000, "source": 0, "owner": 0, "basis": "INTERIOR",
             "uncertainty": None, "release": 10000},
            {"time": 19990, "source": 2, "owner": 2,
             "basis": "NEIGHBOUR_UNOBSERVED", "uncertainty": None,
             "release": 40000},
            {"time": 27000, "source": 4, "owner": 4, "basis": "INTERIOR",
             "uncertainty": None, "release": 46000}])
        # In prompt mode the same event is NOT_AGREED and window 3 owns
        # 22000 and releases it as INTERIOR.
        st = run_stitch(windows, 50, mode="prompt")
        self.assertEqual([e["time"] for e in st["events"]],
                         [3000, 19990, 22000, 27000])
        self.assertEqual(st["events"][1]["basis"], "NOT_AGREED")
        self.assertEqual(st["events"][1]["release"], 28000)
        self.assertEqual(st["events"][2],
                         {"time": 22000, "source": 3, "owner": 3,
                          "basis": "INTERIOR", "uncertainty": None,
                          "release": 28000})


# ---------------------------------------------------------------------------
# loader, export
# ---------------------------------------------------------------------------

SCORED_TWO = {"windows": [
    {"id": "S", "start_ns": 0, "result": "ACCEPTED", "events": [3.0, 4.002]},
    {"id": "S", "start_ns": 6000000000, "result": "REJECTED",
     "events": [2.5]},
]}


def write_scored(root, report, name="scored.json"):
    p = Path(root) / name
    p.write_text(json.dumps(report), encoding="utf-8")
    return p


class TestLoaderExport(unittest.TestCase):
    def test_loader_and_export(self):
        with tempfile.TemporaryDirectory() as tmp:
            scored = write_scored(tmp, SCORED_TWO)
            sessions = ss.load_sessions(scored)
            self.assertEqual(len(sessions), 1)
            sid, windows = sessions[0]
            self.assertEqual(sid, "S")
            # Events of the rejected window become an empty list.
            self.assertEqual(windows[1]["events"], [])
            self.assertFalse(windows[1]["observed"])
            self.assertEqual(windows[0]["events"], [3000, 4002])
            out = Path(tmp) / "out.txt"
            text = ss.export(scored, out)
            self.assertEqual(text, "F S 2\nW 0 A 3000,4002\nW 1 U\n")
            self.assertEqual(out.read_text(encoding="utf-8"), text)

    def test_export_refusals(self):
        with tempfile.TemporaryDirectory() as tmp:
            # start_ns not equal to index * 6e9
            bad = {"windows": [
                {"id": "S", "start_ns": 6000000000, "result": "ACCEPTED",
                 "events": []}]}
            scored = write_scored(tmp, bad)
            with self.assertRaises(od.VerificationError):
                ss.load_sessions(scored)
            with self.assertRaises(od.VerificationError):
                ss.export(scored, Path(tmp) / "o1.txt")
            # event not a whole ms
            bad = {"windows": [
                {"id": "S", "start_ns": 0, "result": "ACCEPTED",
                 "events": [2.5005]}]}
            scored = write_scored(tmp, bad, "bad2.json")
            with self.assertRaises(od.VerificationError):
                ss.export(scored, Path(tmp) / "o2.txt")
            self.assertFalse((Path(tmp) / "o1.txt").exists())
            self.assertFalse((Path(tmp) / "o2.txt").exists())

    def test_stored_events_of_rejected_window_change_no_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            scored = write_scored(tmp, SCORED_TWO)
            _, windows = ss.load_sessions(scored)[0]
            null_events = {"windows": [
                {"id": "S", "start_ns": 0, "result": "ACCEPTED",
                 "events": [3.0, 4.002]},
                {"id": "S", "start_ns": 6000000000, "result": "REJECTED",
                 "events": None}]}
            scored2 = write_scored(tmp, null_events, "scored2.json")
            _, windows2 = ss.load_sessions(scored2)[0]
            m1 = ss.session_metrics(windows, [3000, 4002], 50)
            m2 = ss.session_metrics(windows2, [3000, 4002], 50)
            self.assertEqual(m1, m2)
            self.assertEqual(m1["plain"]["false"], 0)
            self.assertEqual(m1["plain"]["missed"], 0)


# ---------------------------------------------------------------------------
# cut
# ---------------------------------------------------------------------------

class TestCut(unittest.TestCase):
    def build_mix(self, root):
        mix = Path(root) / "mix"
        mix.mkdir()
        counts = np.arange(3000, dtype=np.int16)
        data = np.empty(2 * counts.size, dtype="<i2")
        data[0::2] = counts
        data[1::2] = counts
        (mix / "E.dat").write_bytes(data.tobytes())
        (mix / "E.hea").write_text(
            "E 2 360 3000\n"
            "E.dat 16 1000 16 0 0 0 0 MLII\n"
            "E.dat 16 1000 16 0 0 0 0 MLII\n", encoding="utf-8")
        sums = []
        for name in ("E.dat", "E.hea"):
            sums.append(f"{od.sha256_file(mix / name)}  {name}")
        (mix / "SHA256SUMS.txt").write_text("\n".join(sums) + "\n",
                                            encoding="utf-8")
        (mix / "manifest.json").write_text(json.dumps({"entries": [{
            "id": "E", "record": "100", "noise": "em", "snr_db": 12.0,
            "offset_s": 300.0}]}), encoding="utf-8")
        return mix

    def test_cut_phase_2(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix = self.build_mix(tmp)
            out = Path(tmp) / "cut"
            manifest = ss.cut(mix, out, [12.0])
            entries = manifest["entries"]
            # phase 0..5 of one entry
            self.assertEqual([e["id"] for e in entries],
                             ["E_s0", "E_s1", "E_s2", "E_s3", "E_s4",
                              "E_s5"])
            e2 = entries[2]
            self.assertEqual(e2["phase"], 2)
            self.assertEqual(e2["offset_s"], 302.0)
            self.assertEqual(e2["snr_db"], 12.0)
            self.assertEqual(e2["record"], "100")
            self.assertEqual(e2["noise"], "em")
            # phase 2 drops the first 2 * 360 = 720 samples of signal 0
            data = np.fromfile(out / "E_s2.dat", dtype="<i2")
            self.assertEqual(data.size, 2 * (3000 - 720))
            sig0 = data[0::2]
            self.assertEqual(int(sig0[0]), 720)
            self.assertEqual(int(sig0[-1]), 2999)
            hea_lines = [ln for ln in
                         (out / "E_s2.hea").read_text().splitlines()
                         if ln.strip()]
            self.assertEqual(len(hea_lines), 3)
            sums = (out / "SHA256SUMS.txt").read_text().splitlines()
            self.assertEqual(len(sums), 12)   # 6 outputs x (dat, hea)
            # a missing level is refused unless listed in "missing"
            with self.assertRaises(od.VerificationError):
                ss.cut(mix, Path(tmp) / "cut2", [6.0])


# ---------------------------------------------------------------------------
# scoring
# ---------------------------------------------------------------------------

class TestScoring(unittest.TestCase):
    def test_fixed_duplicate(self):
        # M = 50. W(0, [7990]) and W(1, [8010]) share the nearest beat
        # 8000 (d = 10 and 10, both within 150): one duplicate. Pairing
        # gives 7990 < B = 8000 <= 8010 with d = 20: 8010 is suppressed
        # and 7990 released AGREED 20. 7990 matches the beat: fixed. In
        # the plain stream 8010 loses the greedy to 7990: one false.
        windows = [W(0, [7990]), W(1, [8010])]
        m = ss.session_metrics(windows, [8000], 50)
        self.assertEqual(m["duplicates"], {"total": 1, "fixed": 1})
        self.assertEqual(m["plain"]["false"], 1)
        self.assertEqual(m["plain"]["missed"], 0)
        self.assertEqual(m["stitched"]["false"], 0)
        self.assertEqual(m["stitched"]["missed"], 0)
        self.assertEqual(m["harmed"], 0)
        self.assertEqual(m["agreed_ms"], {"20": 1})
        # M = 10: d = 20 > M, no pairing; both events are released, so
        # the duplicate is not fixed and 8010 stays false in the stitched
        # stream (it loses the greedy match to 7990).
        m = ss.session_metrics(windows, [8000], 10)
        self.assertEqual(m["duplicates"], {"total": 1, "fixed": 0})
        self.assertEqual(m["stitched"]["false"], 1)

    def test_harmed_beat(self):
        # M = 150. Plain owns 7995 (window 0) and 8140 (window 1); the
        # beat 8150 is matched by 8140 (d = 10) in the plain stream.
        # Stitching pairs (7995, 8140) with d = 145 <= M: 7995 < B =
        # 8000 <= 8140, so 8140 is suppressed and 7995 is released;
        # |7995 - 8150| = 155 > 150, so the beat is unmatched in the
        # stitched stream: one harmed beat.
        windows = [W(0, [7995]), W(1, [8140])]
        m = ss.session_metrics(windows, [8150], 150)
        self.assertEqual(m["harmed"], 1)
        self.assertEqual(m["plain"]["false"], 1)   # 7995 unmatched
        self.assertEqual(m["plain"]["missed"], 0)
        self.assertEqual(m["stitched"]["false"], 1)
        self.assertEqual(m["stitched"]["missed"], 1)
        self.assertEqual(m["duplicates"], {"total": 0, "fixed": 0})
        self.assertEqual(m["lost"], {"total": 0, "fixed": 0})
        self.assertEqual(m["exposure"], {"lt_m": 0, "lt_300": 0})
        # the suppressed 8140 lies within M of boundary 8000: S1 holds
        self.assertEqual(m["s1_prompt"], 0)
        self.assertEqual(m["s1_late"], 0)
        self.assertEqual(m["s5_prompt"], 0)
        self.assertEqual(m["s5_late"], 0)

    def test_exposure_two_counters(self):
        # Beats 7960 and 8040 straddle boundary 8000 with spacing 80:
        # closer than M = 100 and closer than 300. Beat 4000 is far.
        windows = [W(0, [4000]), W(1, [10000])]
        m = ss.session_metrics(windows, [7960, 8040, 4000], 100)
        self.assertEqual(m["exposure"], {"lt_m": 1, "lt_300": 1})
        # spacing 80 is not closer than M = 50, but still closer than
        # 300: the two counters differ.
        m = ss.session_metrics(windows, [7960, 8040, 4000], 50)
        self.assertEqual(m["exposure"], {"lt_m": 0, "lt_300": 1})

    def test_lost_beat_with_beats_in_unobserved_spans(self):
        # M = 100. Window 2 (span [14000, 20000)) is unobserved; the
        # beat 16500 lies in it and must not count as a reference.
        # Lost beat: 8000 is within 150 of a = 8050 >= B = 8000 of
        # window 0 and of b = 7950 < B of window 1, and unmatched in
        # the plain stream (7000 and 9000 are far). Stitching recovers
        # 8050 (b < B <= a, d = 100) and matches it to 8000: fixed.
        windows = [W(0, [7000, 8050]), W(1, [7950, 9000]),
                   W(2, [], "MOTION")]
        m = ss.session_metrics(windows, [8000, 16500], 100)
        self.assertEqual(m["lost"], {"total": 1, "fixed": 1})
        self.assertEqual(m["harmed"], 0)
        self.assertEqual(m["plain"]["missed"], 1)        # 8000
        self.assertEqual(m["plain"]["missed_within_300"], 1)
        self.assertEqual(m["stitched"]["missed"], 0)
        self.assertEqual(m["stitched"]["missed_within_300"], 0)
        self.assertEqual(m["s1_prompt"], 0)
        self.assertEqual(m["s1_late"], 0)

    def test_missed_and_harmed_indices_with_unobserved_spans(self):
        # Window 1 (span [8000, 14000)) is unobserved; the beat 10500
        # lies in it with no event near it: it is not a reference beat,
        # so nothing is missed. A mix-up between times and indices into
        # the full sorted beat list would count it.
        windows = [W(0, [2500]), W(1, [], "MOTION"), W(2, [16500])]
        m = ss.session_metrics(windows, [2500, 10500, 16500], 50)
        self.assertEqual(m["plain"]["missed"], 0)
        self.assertEqual(m["plain"]["false"], 0)
        self.assertEqual(m["stitched"]["missed"], 0)
        self.assertEqual(m["stitched"]["false"], 0)
        self.assertEqual(m["harmed"], 0)
        self.assertEqual(m["lost"], {"total": 0, "fixed": 0})
        self.assertEqual(m["s1_prompt"], 0)
        self.assertEqual(m["s1_late"], 0)


# ---------------------------------------------------------------------------
# score: end to end over a small temporary folder
# ---------------------------------------------------------------------------

def atr_bytes(samples):
    """SKIP to the first sample, then beat words with SKIP jumps (as in
    the gate_score test builder)."""
    words = []
    prev = None
    for s in samples:
        if prev is None:
            words.append(59 << 10)
            words.append((s >> 16) & 0xFFFF)
            words.append(s & 0xFFFF)
        else:
            d = s - prev
            words.append(59 << 10)
            words.append((d >> 16) & 0xFFFF)
            words.append(d & 0xFFFF)
        words.append(1 << 10)  # beat at the current time (value 0)
        prev = s
    words.append(0)
    return b"".join(w.to_bytes(2, "little") for w in words)


class TestScoreEndToEnd(unittest.TestCase):
    def test_score_end_to_end(self):
        # Two records ("100", "101"), two levels (12.0, 6.0), two M
        # (50 and 15). Every entry has the same session: windows
        # [7990] and [8010] at boundary B = 8000 and one annotated beat
        # at 8000 ms (2880 samples at 360 Hz, offset_s 0). By hand, per
        # entry: M = 50 pairs (7990, 8010) with d = 20: one duplicate,
        # fixed (8010 suppressed, 7990 released AGREED 20 and matched);
        # plain has false 1 (8010, within 300 of B), missed 0; stitched
        # all zero; agreed_ms {"20": 1}. M = 15: d = 20 > M, no pairing,
        # the duplicate is counted but not fixed; both events are
        # released NOT_AGREED, 7990 wins the greedy match, so stitched
        # has false 1 (8010, within 300) and agreed_ms is empty.
        # s1 and s5 are zero everywhere and exposure 0 (a single beat).
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mix = root / "mix"
            mix.mkdir()
            ecg = root / "ecg"
            ecg.mkdir()
            beat = atr_bytes([2880])
            (ecg / "100.atr").write_bytes(beat)
            (ecg / "101.atr").write_bytes(beat)
            entries = [
                {"id": "A", "record": "100", "snr_db": 12.0,
                 "offset_s": 0.0},
                {"id": "A2", "record": "100", "snr_db": 12.0,
                 "offset_s": 0.0},
                {"id": "B", "record": "100", "snr_db": 6.0,
                 "offset_s": 0.0},
                {"id": "C", "record": "101", "snr_db": 12.0,
                 "offset_s": 0.0},
                {"id": "D", "record": "101", "snr_db": 6.0,
                 "offset_s": 0.0},
            ]
            (mix / "manifest.json").write_text(
                json.dumps({"entries": entries}), encoding="utf-8")
            # Event times in the scored JSON are seconds RELATIVE TO THE
            # WINDOW START (load_sessions adds the window start), so the
            # second window (start 6 s) holds its 8010 ms event as 2.01.
            windows = {"windows": []}
            for e in entries:
                windows["windows"].append(
                    {"id": e["id"], "start_ns": 0, "result": "ACCEPTED",
                     "events": [7.99]})
                windows["windows"].append(
                    {"id": e["id"], "start_ns": 6000000000,
                     "result": "ACCEPTED", "events": [2.01]})
            scored = write_scored(tmp, windows, "scored.json")
            report = ss.score(mix, scored, ecg, [50, 15],
                              root / "report.json")
            recs = report["records"]
            pooled = report["pooled"]
            self.assertEqual(sorted(recs), ["100", "101"])
            self.assertEqual(sorted(recs["100"]), ["12.0", "6.0"])
            self.assertEqual(sorted(pooled), ["12.0", "6.0"])

            # records["100"]["12.0"] pools A and A2 at every M.
            for mkey, per_entry in (("50", {"duplicates": {"total": 2,
                                                            "fixed": 2},
                                            "agreed_ms": {"20": 2},
                                            "plain_false": 2,
                                            "stitched_false": 0}),
                                    ("15", {"duplicates": {"total": 2,
                                                           "fixed": 0},
                                            "agreed_ms": {},
                                            "plain_false": 2,
                                            "stitched_false": 2})):
                b = recs["100"]["12.0"][mkey]
                self.assertEqual(b["duplicates"], per_entry["duplicates"])
                self.assertEqual(b["agreed_ms"], per_entry["agreed_ms"])
                self.assertEqual(b["plain"]["false"], per_entry["plain_false"])
                self.assertEqual(
                    b["plain"]["false_within_300"], per_entry["plain_false"])
                self.assertEqual(b["plain"]["missed"], 0)
                self.assertEqual(b["plain"]["missed_within_300"], 0)
                self.assertEqual(b["stitched"]["false"],
                                 per_entry["stitched_false"])
                self.assertEqual(b["stitched"]["missed"], 0)
                self.assertEqual(b["harmed"], 0)
                self.assertEqual(b["exposure"], {"lt_m": 0, "lt_300": 0})
                self.assertEqual(b["s1_prompt"], 0)
                self.assertEqual(b["s1_late"], 0)
                self.assertEqual(b["s5_prompt"], 0)
                self.assertEqual(b["s5_late"], 0)

            # One entry per remaining record/level bucket at M = 50.
            for rec in ("100", "101"):
                for lv in ("12.0", "6.0"):
                    if rec == "100" and lv == "12.0":
                        continue
                    b = recs[rec][lv]["50"]
                    self.assertEqual(b["duplicates"],
                                     {"total": 1, "fixed": 1})
                    self.assertEqual(b["agreed_ms"], {"20": 1})
                    self.assertEqual(b["plain"]["false"], 1)
                    self.assertEqual(b["stitched"]["false"], 0)

            # pooled["12.0"] pools A, A2 and C; pooled["6.0"] pools B
            # and D.
            b = pooled["12.0"]["50"]
            self.assertEqual(b["duplicates"], {"total": 3, "fixed": 3})
            self.assertEqual(b["agreed_ms"], {"20": 3})
            self.assertEqual(b["plain"]["false"], 3)
            self.assertEqual(b["stitched"]["false"], 0)
            b = pooled["6.0"]["50"]
            self.assertEqual(b["duplicates"], {"total": 2, "fixed": 2})
            self.assertEqual(b["agreed_ms"], {"20": 2})
            self.assertEqual(b["plain"]["false"], 2)
            self.assertEqual(b["stitched"]["false"], 0)
            b = pooled["12.0"]["15"]
            self.assertEqual(b["duplicates"], {"total": 3, "fixed": 0})
            self.assertEqual(b["agreed_ms"], {})
            self.assertEqual(b["plain"]["false"], 3)
            self.assertEqual(b["stitched"]["false"], 3)
            b = pooled["6.0"]["15"]
            self.assertEqual(b["duplicates"], {"total": 2, "fixed": 0})
            self.assertEqual(b["agreed_ms"], {})
            self.assertEqual(b["plain"]["false"], 2)
            self.assertEqual(b["stitched"]["false"], 2)


# ---------------------------------------------------------------------------
# compare
# ---------------------------------------------------------------------------

class TestCompare(unittest.TestCase):
    def test_compare_detects_one_changed_line(self):
        # One session, one window, event 3.0 s = 3000 ms, M = 50:
        # INTERIOR, uncertainty -, release max settle 0..0 = 10000 in
        # both modes (k = 0 answers at 10000 + 0 in late mode too).
        ref = ["E S prompt 3000 0 0 INTERIOR - 10000",
               "E S late 3000 0 0 INTERIOR - 10000"]
        with tempfile.TemporaryDirectory() as tmp:
            scored = write_scored(tmp, {"windows": [
                {"id": "S", "start_ns": 0, "result": "ACCEPTED",
                 "events": [3.0]}]})
            # the reference lines of the tool match the hand computation
            self.assertEqual(ss.reference_lines(scored, 50), ref)
            kotlin = Path(tmp) / "kotlin.txt"
            kotlin.write_text("\n".join(ref) + "\n", encoding="utf-8")
            rc = ss.main(["compare", "--scored", str(scored), "--m", "50",
                          "--kotlin", str(kotlin)])
            self.assertEqual(rc, 0)
            # one changed line: position 0 differs, return 2
            bad = list(ref)
            bad[0] = "E S prompt 3000 0 0 INTERNAL - 10000"
            kotlin.write_text("\n".join(bad) + "\n", encoding="utf-8")
            rc = ss.main(["compare", "--scored", str(scored), "--m", "50",
                          "--kotlin", str(kotlin)])
            self.assertEqual(rc, 2)


if __name__ == "__main__":
    unittest.main()