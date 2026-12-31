#!/usr/bin/env python3
"""Stdlib unittest suite for gate_score.py.

Runs WITHOUT the pinned model and WITHOUT the openecg package: a fake
model function marks QRS frames from the window samples. All expected
values are computed by hand, never by calling the code under test.

Run:  python -m unittest test_gate_score -v   (from tools/ecg-ai)
"""

import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import gate_score as gs
import openecg_desktop as od


# ---------------------------------------------------------------------------
# Fake model: window sample 0 encodes the stored-block index k; a 3-sample
# QRS run at [1249+2k, 1252+2k) has centre sample 1250+2k, i.e. the event
# time (1250+2k)/500 s. Block 2 gets one extra owned event: the run
# [2000, 2003) has centre sample 2001, i.e. 4.002 s.
# ---------------------------------------------------------------------------

def fake_model(payload):
    v = np.frombuffer(payload, dtype="<f8")
    n = v.size
    k = int(v[0])
    frame = np.zeros((n, 4), dtype="<f4")
    frame[1249 + 2 * k:1252 + 2 * k, 2] = 1.0
    if k == 2:
        frame[2000:2003, 2] = 1.0
    beat = np.zeros((n, 6), dtype="<f4")
    beat[:, 0] = 1.0
    rhythm = np.zeros((n, 6), dtype="<f4")
    rhythm[:, 0] = 1.0
    return frame.tobytes(), beat.tobytes(), rhythm.tobytes()


# ---------------------------------------------------------------------------
# Case builder
# ---------------------------------------------------------------------------

def atr_bytes(samples):
    """SKIP to the first sample, then beat words with SKIP jumps."""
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


HEADER = ("start_ns,result,range,lowest_span,extreme_run_ns,"
          "baseline_span,noise_ratio\n")

# Five rows; row 3 (18 s) is unstored. Stored blocks j=0..3 belong to
# rows 0, 1, 2 and 4. Reference beats are chosen so each stored window
# has exactly one reference within tolerance of its fake event:
#   j=0: start 0 s,   event 2.5   -> beat 302.5 s      = sample 108900
#   j=1: start 6 s,   event 2.504 -> beat 308.5027...  = sample 111061
#   j=2: start 12 s,  event 2.508 -> beat 314.5083...  = sample 113223
#   j=3: start 24 s,  event 2.512 -> beat 326.5111...  = sample 117544
BEAT_SAMPLES = [108900, 111061, 113223, 117544]
ROWS = [(0, "ACCEPTED", "a"),
        (6000000000, "MOTION", "b"),
        (12000000000, "NOISY", "c"),
        (18000000000, "REJECTED", ""),
        (24000000000, "ACCEPTED", "d")]

MANIFEST = {"tool": "noise_mix.py", "entries": [{
    "id": "W", "record": "100", "noise": "em", "snr_db": 24.0,
    "offset_s": 300.0, "amplitude_mv": 6.0, "noise_rms_counts": 10.0,
    "gain_mv_per_count": 0.1}]}


def build_case(root, *, write_csv=True, short_f64=False, nan_value=False,
               swap_starts=False, manifest=None):
    """Create mix/, dump/ and ecg/ folders under root; return their paths
    and the output path."""
    root = Path(root)
    mix = root / "mix"
    dump = root / "dump"
    ecg = root / "ecg"
    for d in (mix, dump, ecg):
        d.mkdir(parents=True, exist_ok=True)
    (mix / "manifest.json").write_text(
        json.dumps(manifest if manifest is not None else MANIFEST),
        encoding="utf-8")
    (ecg / "100.atr").write_bytes(atr_bytes(BEAT_SAMPLES))

    rows = list(ROWS)
    if swap_starts:
        rows[0] = (6000000000, rows[0][1], rows[0][2])
    if write_csv:
        text = HEADER + "".join(
            f"{start},{result},{rng},1,2,3,0.0\n"
            for start, result, rng in rows)
        (dump / "W.csv").write_text(text, encoding="utf-8")

    blocks = []
    for j in range(4):
        x = np.zeros(5000)
        x[0] = float(j)
        blocks.append(x)
    if nan_value:
        blocks[0][10] = np.nan
    data = np.concatenate(blocks)
    (dump / "W.all.f64").write_bytes(
        np.ascontiguousarray(data, dtype="<f8").tobytes())
    if short_f64:
        blob = (dump / "W.all.f64").read_bytes()
        (dump / "W.all.f64").write_bytes(blob[:-8])
    return mix, dump, ecg, root / "result.json"


def run_case(root, **kwargs):
    mix, dump, ecg, out = build_case(root, **kwargs)
    report = gs.score_all(mix, dump, ecg, out, fake_model,
                          jobs=1, model_sha="fakesha")
    return report, out


# ---------------------------------------------------------------------------
# Matching and ownership
# ---------------------------------------------------------------------------

class TestMatchPairs(unittest.TestCase):
    def test_two_events_near_one_reference(self):
        # Sorted by distance: (0.02, event 0, ref 0) is accepted first;
        # event 1 is then blocked by the used reference.
        pairs = gs.match_pairs([1.00, 1.05], [1.02])
        self.assertEqual(pairs, [(0, 0)])

    def test_one_event_two_references(self):
        # (0.02, 0, 1) first, then (0.10, 0, 0): the event is used after
        # the first pair, so only the first pair is accepted.
        pairs = gs.match_pairs([1.00], [0.90, 1.02])
        self.assertEqual(pairs, [(0, 1)])

    def test_outside_tolerance_never_matches(self):
        self.assertEqual(gs.match_pairs([1.0], [1.16]), [])


class TestWindowScores(unittest.TestCase):
    def test_beat_near_edge_no_error(self):
        # Reference at 1.95 s (not owned), event at 2.05 s (owned) and
        # within 0.15 s of it: matched, so neither FN nor FP.
        self.assertEqual(gs.window_scores([2.05], [1.95]), (0, 0, 0))

    def test_owned_edges(self):
        # [2 s, 8 s): 2.0 owned, 8.0 not, 1.999 not, 7.999 owned.
        self.assertEqual(gs.window_scores([2.0], [2.0]), (1, 0, 0))
        self.assertEqual(gs.window_scores([8.0], []), (0, 0, 0))
        self.assertEqual(gs.window_scores([1.999], []), (0, 0, 0))
        self.assertEqual(gs.window_scores([7.999], []), (0, 0, 1))
        self.assertEqual(gs.window_scores([], [2.0]), (0, 1, 0))
        self.assertEqual(gs.window_scores([], [8.0]), (0, 0, 0))

    def test_matched_event_never_fp_even_if_ref_not_owned(self):
        # Event 2.0 is owned, reference 1.9 is not; the event matched, so
        # it is not an FP and the reference is not an FN.
        self.assertEqual(gs.window_scores([2.0], [1.9]), (0, 0, 0))

    def test_harmful_rule(self):
        tp, fn, fp = gs.window_scores([4.0], [6.0])
        self.assertEqual((tp, fn, fp), (0, 1, 1))
        self.assertGreaterEqual(fn + fp, 1)


class TestSummaryRow(unittest.TestCase):
    def test_counts_by_hand(self):
        wins = [
            {"result": "ACCEPTED", "tp": 1, "fn": 0, "fp": 0},
            {"result": "MOTION", "tp": 1, "fn": 0, "fp": 1},
            {"result": "NOISY", "tp": 0, "fn": 1, "fp": 0},
            {"result": "REJECTED", "tp": None, "fn": None, "fp": None},
            {"result": "ACCEPTED", "tp": 1, "fn": 0, "fp": 0},
        ]
        row = gs.summary_row(wins)
        self.assertEqual(row["windows"], 5)
        self.assertEqual(row["stored"], 4)
        self.assertEqual(row["harmful"], 2)   # MOTION and NOISY
        self.assertEqual(row["harmless"], 2)
        # New gate: only ACCEPTED is accepted. rejected counts the
        # unstored REJECTED row too; harmful/harmless_rejected count
        # stored windows only.
        self.assertEqual(row["new"], {"accepted": 2, "rejected": 3,
                                      "harmful_rejected": 2,
                                      "harmless_rejected": 0,
                                      "tp": 2, "fn": 0, "fp": 0})
        # Old gate: MOTION was accepted before (and it has fp 1).
        self.assertEqual(row["old"], {"accepted": 3, "rejected": 2,
                                      "harmful_rejected": 1,
                                      "harmless_rejected": 0,
                                      "tp": 3, "fn": 0, "fp": 1})
        self.assertEqual(row["ungated"], {"tp": 3, "fn": 1, "fp": 1})

    def test_gate_definitions(self):
        self.assertTrue(gs.old_accepted("MOTION"))
        self.assertFalse(gs.new_accepted("MOTION"))
        self.assertTrue(gs.new_accepted("ACCEPTED"))
        self.assertTrue(gs.old_accepted("ACCEPTED"))
        self.assertFalse(gs.new_accepted("NOISY"))


# ---------------------------------------------------------------------------
# End-to-end over one entry with a fake model
# ---------------------------------------------------------------------------

class TestScoreAll(unittest.TestCase):
    def test_alignment_and_counts(self):
        with tempfile.TemporaryDirectory() as tmp:
            report, out = run_case(tmp)
            wins = report["windows"]
            self.assertEqual(len(wins), 5)
            # An accepted, a MOTION, a NOISY and an unstored row between
            # stored ones keep the alignment: block j belongs to row j
            # except that the unstored row (index 3) has null counts.
            expected = [
                (0, "ACCEPTED", 1, 0, 0, [2.5]),
                (6000000000, "MOTION", 1, 0, 0, [2.504]),
                (12000000000, "NOISY", 1, 0, 1, [2.508, 4.002]),
                (18000000000, "REJECTED", None, None, None, None),
                (24000000000, "ACCEPTED", 1, 0, 0, [2.512]),
            ]
            for w, (start, result, tp, fn, fp, events) in zip(wins,
                                                              expected):
                self.assertEqual(w["start_ns"], start)
                self.assertEqual(w["result"], result)
                self.assertEqual(w["tp"], tp)
                self.assertEqual(w["fn"], fn)
                self.assertEqual(w["fp"], fp)
                self.assertEqual(w["events"], events)
            # Summary by hand: 5 windows, 4 stored, one harmful (NOISY,
            # fp=1), three harmless.
            row = report["summary"]["records"]["100"]["24.0"]
            self.assertEqual(row["windows"], 5)
            self.assertEqual(row["stored"], 4)
            self.assertEqual(row["harmful"], 1)
            self.assertEqual(row["harmless"], 3)
            # rejected includes the unstored REJECTED row.
            self.assertEqual(row["new"], {"accepted": 2, "rejected": 3,
                                          "harmful_rejected": 1,
                                          "harmless_rejected": 1,
                                          "tp": 2, "fn": 0, "fp": 0})
            self.assertEqual(row["old"], {"accepted": 3, "rejected": 2,
                                          "harmful_rejected": 1,
                                          "harmless_rejected": 0,
                                          "tp": 3, "fn": 0, "fp": 0})
            self.assertEqual(row["ungated"], {"tp": 4, "fn": 0, "fp": 1})
            pooled = report["summary"]["pooled"]["24.0"]
            self.assertEqual(pooled["stored"], 4)
            # Hashes: manifest and every csv.
            self.assertEqual(report["sha256"]["model"], "fakesha")
            import hashlib
            self.assertEqual(report["sha256"]["manifest"],
                             hashlib.sha256(Path(tmp, "mix",
                                              "manifest.json")
                                            .read_bytes()).hexdigest())
            self.assertIn("W", report["sha256"]["csv"])
            self.assertTrue(out.is_file())

    def test_existing_out_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp)
            out.write_text("x")
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)

    def test_wrong_f64_size_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp, short_f64=True)
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)
            self.assertFalse(out.exists())

    def test_missing_files_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp, write_csv=False)
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)
            self.assertFalse(out.exists())
            with tempfile.TemporaryDirectory() as tmp2:
                mix, dump, ecg, out = build_case(tmp2)
                (ecg / "100.atr").unlink()
                with self.assertRaises(od.VerificationError):
                    gs.score_all(mix, dump, ecg, out, fake_model)

    def test_missing_column_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp)
            text = "start_ns,result,range\n" + "".join(
                f"{s},{r},{g}\n" for s, r, g in ROWS)
            (dump / "W.csv").write_text(text, encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)
            self.assertFalse(out.exists())

    def test_start_ns_not_increasing_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp, swap_starts=True)
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)
            self.assertFalse(out.exists())

    def test_nonfinite_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            mix, dump, ecg, out = build_case(tmp, nan_value=True)
            with self.assertRaises(od.VerificationError):
                gs.score_all(mix, dump, ecg, out, fake_model)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()