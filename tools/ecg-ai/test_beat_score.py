#!/usr/bin/env python3
"""Unit tests for beat_score.py. Hand-written literals only; no record
folder and no network. Temporary folders only."""
from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import numpy as np

import beat_score as bs
import openecg_desktop as od

MS = 1_000_000
SEC = 1_000_000_000


def reg(on_ms, off_ms, wave="QRS", window=0, rid="mitbih100",
        cs=False, ce=False, check="AGREED"):
    return {"id": rid, "window": window, "wave": wave,
            "onset_ns": on_ms * MS, "offset_ns": off_ms * MS,
            "cut_start": cs, "cut_end": ce, "check": check}


def qrs_row(on_ms, off_ms, window=0, rid="mitbih100"):
    return reg(on_ms, off_ms, "QRS", window, rid)


def beat_chain_reg_rows(n_qrs: int, on0_ms=100, step_ms=1000, window=0,
                        rid="mitbih100"):
    """A P, then n_qrs QRS regions every step_ms, each QRS followed by
    a T, without overlap: a P before the first QRS and a T after every
    QRS, so no two QRS are adjacent (they would be SPLIT_QRS) and no
    gap of a measured centre holds more than one T. The QRS centres are
    on0 + step*i + (off-on)/2."""
    rows = [reg(on0_ms - 40, on0_ms - 10, "P", window, rid)]
    for i in range(n_qrs):
        on = on0_ms + i * step_ms
        rows.append(qrs_row(on, on + 40, window, rid))
        rows.append(reg(on + 50, on + 80, "T", window, rid))
    return rows


def beat_centres_ms(n_qrs: int, on0_ms=100, step_ms=1000):
    return [on0_ms + i * step_ms + 20 for i in range(n_qrs)]


def beats_ns(centre_ms_list):
    return [round(t * 360 / 1000) * SEC // 360 for t in centre_ms_list]


def write_windows_csv(path, rows):
    path.write_text("id,index,start_ns,result\n" + "".join(
        f"{rid},{idx},{start},{result}\n" for rid, idx, start, result
        in rows), encoding="utf-8")


# --- window_rate: n = 2, 3; covered 3 s and 1 ns less ------------------------

class TestWindowRate(unittest.TestCase):
    def test_two_intervals_too_few(self):
        self.assertEqual(bs.window_rate([10 * SEC, 10 * SEC]),
                         (None, "TOO_FEW"))

    def test_three_intervals_covered_exactly_3s(self):
        self.assertEqual(bs.window_rate([SEC, SEC, SEC]), (60000, None))

    def test_covered_one_ns_less(self):
        # covered 2_999_999_999 < 3_000_000_000
        self.assertEqual(
            bs.window_rate([SEC - 1, SEC, SEC]), (None, "LOW_COVERAGE"))

    def test_rate_is_floor(self):
        # covered 3_000_000_001 ns: 60e12*3 = 180e12 over
        # 3_000_000_001 is 59999.99999..., the floor is 59999
        self.assertEqual(bs.window_rate([SEC, SEC, 1_000_000_001]),
                         (59999, None))


# --- spread: 9 and 10 pairs; even and odd median; broken chain ---------------

class TestSpread(unittest.TestCase):
    def test_odd_median(self):
        d = bs.spread([[1 * SEC, 2 * SEC, 3 * SEC]])
        self.assertEqual(d["median_ns"], 2 * SEC)
        self.assertEqual(d["pairs"], 2)
        # 2 pairs are too few: no mean
        self.assertIsNone(d["mean_change_ns"])
        self.assertEqual(d["reason"], "TOO_FEW_PAIRS")

    def test_even_median_floors_the_mean(self):
        d = bs.spread([[1 * SEC, 4 * SEC]])
        # (1e9 + 4e9) / 2 = 2_500_000_000 exactly
        self.assertEqual(d["median_ns"], 2_500_000_000)

    def test_even_median_odd_sum(self):
        # 1 ns and 4 ns: (1 + 4) / 2 = 2.5, floored is 2
        self.assertEqual(bs.spread([[1, 4]])["median_ns"], 2)

    def test_nine_pairs_is_too_few(self):
        d = bs.spread([[1 * SEC] * 10])   # 9 pairs
        self.assertEqual(d["pairs"], 9)
        self.assertIsNone(d["mean_change_ns"])
        self.assertEqual(d["reason"], "TOO_FEW_PAIRS")

    def test_ten_pairs_has_a_mean(self):
        d = bs.spread([[1 * SEC] * 11 + [3 * SEC]])   # 11 pairs
        self.assertEqual(d["pairs"], 11)
        self.assertEqual(d["reason"], None)
        # |differences|: ten of 0 and one of 2e9 over 11 pairs, floored
        self.assertEqual(d["mean_change_ns"], 2 * SEC // 11)

    def test_no_intervals(self):
        d = bs.spread([])
        self.assertEqual(d["intervals"], 0)
        self.assertEqual(d["pairs"], 0)
        self.assertIsNone(d["min_ns"])
        self.assertIsNone(d["median_ns"])
        self.assertIsNone(d["max_ns"])
        self.assertEqual(d["reason"], "TOO_FEW_PAIRS")

    def test_broken_chain(self):
        self.assertEqual(bs.chain_split([1, None, 2, 3, None, 4]),
                         [[1], [2, 3], [4]])

    def test_no_pair_across_windows(self):
        # The chains of two windows are never joined: spread_text builds
        # them per window; two single intervals give 0 pairs.
        chains = bs.chain_split([SEC]) + bs.chain_split([SEC])
        self.assertEqual(bs.spread(chains)["pairs"], 0)


# --- match_ns: order, exactly 150 ms, 1 ns more -------------------------------

class TestMatch(unittest.TestCase):
    def test_two_candidates_same_distance(self):
        # Region at 100 ms, beats at 50 and 150 ms: equal distance, the
        # earlier beat time is taken first.
        out = bs.match_ns([100 * MS], [50 * MS, 150 * MS])
        self.assertEqual(out, {0: 0})

    def test_order_by_distance_then_region_then_beat(self):
        # The beats are ascending, as match_ns requires (searchsorted).
        # Region 1 at 1000 ms has two beats 100 ms away: the earlier
        # beat time is taken, so region 1 keeps the 900 ms beat.
        regions = [0, 1000 * MS]
        beats = [10 * MS, 900 * MS, 1100 * MS]
        out = bs.match_ns(regions, beats)
        self.assertEqual(out, {0: 0, 1: 1})

    def test_exactly_150_ms_matches(self):
        self.assertEqual(bs.match_ns([0], [150 * MS]), {0: 0})

    def test_one_ns_more_does_not(self):
        self.assertEqual(bs.match_ns([0], [150 * MS + 1]), {})

    def test_one_to_one(self):
        # Two regions near one beat: only the closest keeps it.
        out = bs.match_ns([0, 10 * MS], [5 * MS])
        self.assertEqual(len(out), 1)
        self.assertEqual(out[0], 0)


# --- reference_rate: k = 2 and 3; beat on the span start and end --------------

class TestReferenceRate(unittest.TestCase):
    def test_k2_has_no_reference(self):
        self.assertEqual(bs.reference_rate([2 * SEC, 4 * SEC], 0),
                         (None, 2))

    def test_k3_reference(self):
        # 60 * 2 / 4 s = 30 per minute
        ref, k = bs.reference_rate([2 * SEC, 4 * SEC, 6 * SEC], 0)
        self.assertEqual(k, 3)
        self.assertEqual(ref, 30.0)

    def test_span_start_counts_span_end_does_not(self):
        # owned span [2 s, 8 s): 2 s counts, 8 s does not, so k = 3
        ref, k = bs.reference_rate(
            [2 * SEC, 3 * SEC, 5 * SEC, 8 * SEC], 0)
        self.assertEqual(k, 3)
        self.assertEqual(ref, 60.0 * 2 / 3)


# --- beats_ns_of_record: round(t * 360) then floor(sample * 1e9 / 360) --------

class TestBeatsNs(unittest.TestCase):
    def test_round_and_floor(self):
        rec = {"ref": [0.5, 1.0]}
        self.assertEqual(bs.beats_ns_of_record(rec),
                         [round(0.5 * 360) * SEC // 360,
                          round(1.0 * 360) * SEC // 360])
        self.assertEqual(bs.beats_ns_of_record({"ref": []}), [])


# --- record_stats: right, skipped beat, false QRS; timing; rate error ---------

class TestRecordStats(unittest.TestCase):
    def _stats(self, n_qrs, beats, win_rows=None, step_ms=1000,
               on0_ms=100):
        rows = beat_chain_reg_rows(n_qrs, step_ms=step_ms, on0_ms=on0_ms)
        win_rows = win_rows if win_rows is not None else [
            {"index": 0, "start_ns": 0, "state": "ANALYSED"}]
        return bs.record_stats("mitbih100", win_rows, rows, beats)

    def test_all_right_and_rate(self):
        # QRS onsets 2100..5100 ms: all four centres inside [2 s, 8 s)
        centres = beat_centres_ms(4, on0_ms=2100)
        d = self._stats(4, beats_ns(centres), on0_ms=2100)
        self.assertEqual(d["intervals"],
                         {"measured": 3, "right": 3, "skipped_beat": 0,
                          "false_qrs": 0})
        self.assertEqual(d["windows"]["with_rate"], 1)
        self.assertEqual(d["windows"]["states"], {"ANALYSED": 1})
        # rate 60000 thousandths = 60 per minute; reference over the
        # owned span of the four beats 2.12..5.12 s: k = 4,
        # 60*3/3 = 60; error 0.
        self.assertEqual(d["rate_error"]["count"], 1)
        self.assertEqual(d["rate_error"]["stats"]["median_per_min"], 0.0)
        self.assertEqual(d["rate_error"]["worst_windows"],
                         [{"id": "mitbih100", "window": 0,
                           "model_per_min": 60.0,
                           "reference_per_min": 60.0}])
        # same beats: 60 * 3 / 3 s = 60, error 0
        self.assertEqual(d["same_beat_error"]["count"], 1)
        self.assertEqual(d["same_beat_error"]["stats"]["median_per_min"],
                         0.0)

    def test_skipped_beat(self):
        centres = beat_centres_ms(4)
        beats = beats_ns([centres[0], centres[1], centres[1] + 500,
                          centres[2], centres[3]])
        d = self._stats(4, beats)
        # Q1-Q2 and Q3-Q4 are right; Q2-Q3 has the extra beat between
        self.assertEqual(d["intervals"]["right"], 2)
        self.assertEqual(d["intervals"]["skipped_beat"], 1)
        self.assertEqual(d["intervals"]["false_qrs"], 0)

    def test_false_qrs(self):
        centres = beat_centres_ms(4)
        beats = beats_ns(centres[:3])   # no beat at the last centre
        d = self._stats(4, beats)
        self.assertEqual(d["intervals"]["right"], 2)
        self.assertEqual(d["intervals"]["false_qrs"], 1)

    def test_k_lt_3_windows_with_a_rate(self):
        centres = beat_centres_ms(4)
        # beats far outside the owned span: the window has a rate but
        # the reference has k = 0 < 3
        beats = beats_ns([centres[0] + 9000, centres[1] + 9000,
                          centres[2] + 9000, centres[3] + 9000])
        d = self._stats(4, beats)
        self.assertEqual(d["windows"]["with_rate"], 1)
        self.assertEqual(d["rate_error"]["count"], 0)
        self.assertEqual(d["rate_no_reference_k_lt_3"], 1)

    def test_timing_needs_ten_pairs(self):
        # 10 measured intervals: 9 pairs -> TOO_FEW_PAIRS
        d = self._stats(11, beats_ns(beat_centres_ms(11)))
        self.assertEqual(d["intervals"]["measured"], 10)
        self.assertEqual(d["timing"]["pairs"], 9)
        self.assertEqual(d["timing"]["reason"], "TOO_FEW_PAIRS")
        # 11 measured intervals: 10 pairs -> values in ms
        d = self._stats(12, beats_ns(beat_centres_ms(12)))
        self.assertEqual(d["intervals"]["measured"], 11)
        self.assertEqual(d["timing"]["pairs"], 10)
        self.assertEqual(d["timing"]["model_mean_abs_change_ms"], 0.0)
        self.assertEqual(d["timing"]["annotation_mean_abs_change_ms"], 0.0)

    def test_two_right_intervals_no_rate(self):
        # Three QRS: two right intervals, but only two measured
        # intervals, so the window has no rate (TOO_FEW) and the
        # same-beat error is never computed.
        d = self._stats(3, beats_ns(beat_centres_ms(3)))
        self.assertEqual(d["intervals"]["measured"], 2)
        self.assertEqual(d["intervals"]["right"], 2)
        self.assertEqual(d["windows"]["with_rate"], 0)
        self.assertEqual(d["same_beat_error"]["count"], 0)

    def test_matching_counts_in_owned_spans(self):
        centres = beat_centres_ms(4, on0_ms=2100)
        d = self._stats(4, beats_ns(centres), on0_ms=2100)
        # owned span [2 s, 8 s) holds all four QRS and the four beats
        self.assertEqual(d["matching"],
                         {"matched": 4, "regions_without_beat": 0,
                          "beats_without_region": 0})

    def test_rejected_window(self):
        rows = beat_chain_reg_rows(4)
        d = bs.record_stats("mitbih100",
                            [{"index": 0, "start_ns": 0,
                              "state": "REJECTED"}],
                            rows, beats_ns(beat_centres_ms(4)))
        self.assertEqual(d["intervals"]["measured"], 0)
        self.assertEqual(d["windows"]["states"], {"REJECTED": 1})
        self.assertEqual(d["windows"]["reasons"], {"NOT_ANALYSED": 1})
        self.assertEqual(d["matching"]["matched"], 0)


# --- a broken chain: two T in one gap, through all three ----------------------

class TestBrokenChain(unittest.TestCase):
    """The gap between QRS 1 and QRS 2 holds two T regions: the centre
    interval there is AMBIGUOUS (None). The full list with the None is
    what breaks the chains, so the two 1 s intervals on either side are
    never a chain pair and never a timing pair."""

    def _rows(self):
        rows = beat_chain_reg_rows(4)
        rows.append(reg(1900, 1930, "T"))
        return rows

    def test_rates_text(self):
        win_rows = [("mitbih100", 0, 0, "ANALYSED")]
        self.assertEqual(
            bs.rates_text(win_rows, self._rows()),
            "id,window,state,intervals,covered_ns,rate_mpm,reason\n"
            "mitbih100,0,ANALYSED,2,2000000000,,TOO_FEW\n")

    def test_spread_text(self):
        win_rows = [("mitbih100", 0, 0, "ANALYSED")]
        self.assertEqual(
            bs.spread_text(win_rows, self._rows()),
            "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,"
            "reason\n"
            "mitbih100,2,0,,1000000000,1000000000,1000000000,"
            "TOO_FEW_PAIRS\n")

    def test_record_stats(self):
        d = bs.record_stats(
            "mitbih100",
            [{"index": 0, "start_ns": 0, "state": "ANALYSED"}],
            self._rows(), beats_ns(beat_centres_ms(4)))
        self.assertEqual(d["intervals"]["measured"], 2)
        self.assertEqual(d["intervals"]["right"], 2)
        self.assertEqual(d["spread"]["intervals"], 2)
        self.assertEqual(d["spread"]["pairs"], 0)
        self.assertEqual(d["timing"]["pairs"], 0)


# --- the two files: every row kind, hand-written literals ---------------------

class TestFiles(unittest.TestCase):
    def test_rates_and_spread_rows(self):
        rows = []
        # window 0: three 1 s intervals -> a rate
        rows += beat_chain_reg_rows(4, on0_ms=100, step_ms=1000)
        # window 1 is REJECTED (no regions)
        # window 2: one measured interval -> TOO_FEW
        rows += beat_chain_reg_rows(2, on0_ms=100, step_ms=1000, window=2)
        # window 3: three 800 ms intervals -> covered 2.4 s < 3 s,
        # LOW_COVERAGE
        rows += beat_chain_reg_rows(4, on0_ms=100, step_ms=800, window=3)
        win_rows = [("mitbih100", 0, 0, "ACCEPTED"),
                    ("mitbih100", 1, SEC, "MOTION"),
                    ("mitbih100", 2, 2 * SEC, "ACCEPTED"),
                    ("mitbih100", 3, 3 * SEC, "ACCEPTED"),
                    ("mitbih101", 0, 0, "REJECTED")]
        rates, spread = bs.compute_rates(win_rows, rows)
        self.assertEqual(rates,
            "id,window,state,intervals,covered_ns,rate_mpm,reason\n"
            "mitbih100,0,ANALYSED,3,3000000000,60000,\n"
            "mitbih100,1,REJECTED,,,,NOT_ANALYSED\n"
            "mitbih100,2,ANALYSED,1,1000000000,,TOO_FEW\n"
            "mitbih100,3,ANALYSED,3,2400000000,,LOW_COVERAGE\n"
            "mitbih101,0,REJECTED,,,,NOT_ANALYSED\n")
        self.assertEqual(spread,
            "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason\n"
            # 7 intervals (3 of 1 s, 1 of 1 s, 3 of 800 ms), 4 pairs:
            # mean empty (< 10 pairs), min 800 ms, median 1 s
            "mitbih100,7,4,,800000000,1000000000,1000000000,"
            "TOO_FEW_PAIRS\n"
            "mitbih101,0,0,,,,,TOO_FEW_PAIRS\n")

    def test_spread_mean_row(self):
        # 12 QRS every second: 11 intervals, 10 pairs, mean 0
        rows = beat_chain_reg_rows(12, on0_ms=100, step_ms=1000)
        win_rows = [("mitbih100", 0, 0, "ACCEPTED")]
        rates, spread = bs.compute_rates(win_rows, rows)
        self.assertIn("mitbih100,0,ANALYSED,11,11000000000,60000,\n",
                      rates)
        self.assertEqual(spread,
            "id,intervals,pairs,mean_change_ns,min_ns,median_ns,max_ns,reason\n"
            "mitbih100,11,10,0,1000000000,1000000000,1000000000,\n")

    def test_regions_of_rejected_window_refused(self):
        rows = beat_chain_reg_rows(4)
        with self.assertRaises(od.VerificationError):
            bs.compute_rates([("mitbih100", 0, 0, "REJECTED")], rows)

    def test_regions_unknown_window_refused(self):
        with self.assertRaises(od.VerificationError):
            bs.compute_rates([("mitbih100", 0, 0, "ACCEPTED")],
                             beat_chain_reg_rows(4, window=7))


# --- infer: fake model, both files, once per window, tie in beat logits -------

def fake_logits_tie():
    n = bs.WINDOW_SAMPLES
    frame = np.full((n, 4), 0.1, np.float32)
    frame[:, 2] = 5.0
    beat = np.zeros((n, 6), np.float32)
    # a tie between class 1 and class 3: the lowest index must win
    beat[:, 1] = 5.0
    beat[:, 3] = 5.0
    rhythm = np.zeros((n, 6), np.float32)
    return (frame.tobytes(), beat.tobytes(), rhythm.tobytes())


class TestInfer(unittest.TestCase):
    def test_both_files_once_per_window_and_tie(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared, out = d / "prepared", d / "out"
            prepared.mkdir()
            out.mkdir()
            write_windows_csv(prepared / "windows.csv", [
                ("mitbih100", 0, 0, "ACCEPTED"),
                ("mitbih100", 1, 6 * SEC, "ACCEPTED"),
                ("mitbih101", 0, 0, "MOTION")])
            chunk = bs.WINDOW_SAMPLES * 8
            (prepared / "mitbih100.win.f64").write_bytes(bytes(2 * chunk))
            (prepared / "mitbih101.win.f64").write_bytes(b"")
            calls = []

            def model_fn(payload):
                calls.append(len(payload))
                return fake_logits_tie()

            n = bs.infer(prepared, out, model_fn)
            self.assertEqual(n, 2)
            self.assertEqual(calls, [chunk, chunk])
            self.assertEqual((out / "mitbih100.cls").stat().st_size,
                             2 * bs.WINDOW_SAMPLES)
            self.assertEqual((out / "mitbih100.bcl").stat().st_size,
                             2 * bs.WINDOW_SAMPLES)
            bcl = np.fromfile(out / "mitbih100.bcl", dtype=np.uint8)
            self.assertTrue((bcl == 1).all())   # tie: lowest index 1
            # a record with only rejected windows gets empty files
            self.assertEqual((out / "mitbih101.cls").stat().st_size, 0)
            self.assertEqual((out / "mitbih101.bcl").stat().st_size, 0)

    def test_wrong_size_refused(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared, out = d / "prepared", d / "out"
            prepared.mkdir()
            out.mkdir()
            write_windows_csv(prepared / "windows.csv",
                              [("mitbih100", 0, 0, "ACCEPTED")])
            # two windows of bytes for one accepted window: wrong size
            (prepared / "mitbih100.win.f64").write_bytes(
                bytes(2 * bs.WINDOW_SAMPLES * 8))
            with self.assertRaises(od.VerificationError):
                bs.infer(prepared, out, fake_logits_tie)

    def test_missing_window_file_refused(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared, out = d / "prepared", d / "out"
            prepared.mkdir()
            out.mkdir()
            write_windows_csv(prepared / "windows.csv",
                              [("mitbih100", 0, 0, "ACCEPTED")])
            with self.assertRaises(od.VerificationError):
                bs.infer(prepared, out, fake_logits_tie)


# --- commands: refusals and check ----------------------------------------------

class TestCommands(unittest.TestCase):
    def test_rates_command_and_refusals(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared, regions_csv = d / "prepared", d / "regions.csv"
            prepared.mkdir()
            write_windows_csv(prepared / "windows.csv", [
                ("mitbih100", 0, 0, "ACCEPTED"),
                ("mitbih100", 1, SEC, "MOTION")])
            rows = beat_chain_reg_rows(4)
            regions_csv.write_text(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n"
                + "".join(f"{r['id']},{r['window']},{r['wave']},"
                          f"{r['onset_ns']},{r['offset_ns']},"
                          f"{'true' if r['cut_start'] else 'false'},"
                          f"{'true' if r['cut_end'] else 'false'},"
                          f"{r['check']}\n" for r in rows),
                encoding="utf-8")
            out = d / "rates"
            rc = bs.main(["rates", "--prepared", str(prepared),
                          "--regions", str(regions_csv), "--out", str(out)])
            self.assertEqual(rc, 0)
            self.assertTrue((out / "rates.csv").is_file())
            self.assertTrue((out / "spread.csv").is_file())
            # a second run on the same --out is refused (it exists)
            rc = bs.main(["rates", "--prepared", str(prepared),
                          "--regions", str(regions_csv), "--out", str(out)])
            self.assertEqual(rc, 2)
            # regions of the rejected window: refusal
            bad = d / "bad.csv"
            bad.write_text(regions_csv.read_text(encoding="utf-8")
                           + "mitbih100,1,QRS,100000000,140000000,"
                             "false,false,AGREED\n", encoding="utf-8")
            rc = bs.main(["rates", "--prepared", str(prepared),
                          "--regions", str(bad), "--out", str(d / "rates2")])
            self.assertEqual(rc, 2)
            self.assertFalse((d / "rates2").exists())
            # a missing regions file: refusal
            rc = bs.main(["rates", "--prepared", str(prepared),
                          "--regions", str(d / "none.csv"),
                          "--out", str(d / "rates3")])
            self.assertEqual(rc, 2)

    def test_check_command(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            a, b = d / "a", d / "b"
            a.mkdir()
            b.mkdir()
            for name in ("rates.csv", "spread.csv"):
                (a / name).write_text("x\ny\n", encoding="utf-8")
                (b / name).write_text("x\ny\n", encoding="utf-8")
            self.assertEqual(bs.main(["check", "--a", str(a), "--b", str(b)]),
                             0)
            (b / "rates.csv").write_text("x\nz\n", encoding="utf-8")
            self.assertEqual(
                bs.main(["check", "--a", str(a), "--b", str(b)]), 1)

    def test_score_refusals(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared = d / "prepared"
            prepared.mkdir()
            # not the 22 records: refusal before anything else
            write_windows_csv(prepared / "windows.csv",
                              [("mitbih100", 0, 0, "ACCEPTED")])
            regions_csv = d / "regions.csv"
            regions_csv.write_text(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n"
                "mitbih100,0,QRS,100000000,140000000,false,false,AGREED\n",
                encoding="utf-8")
            rc = bs.main(["score", "--ecg-dir", str(d / "ecg"),
                          "--prepared", str(prepared),
                          "--regions", str(regions_csv),
                          "--rates", str(d / "rates"),
                          "--out", str(d / "score.json")])
            self.assertEqual(rc, 2)
            self.assertFalse((d / "score.json").exists())


if __name__ == "__main__":
    unittest.main()