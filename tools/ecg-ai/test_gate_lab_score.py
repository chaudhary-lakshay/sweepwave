#!/usr/bin/env python3
"""Tests for gate_lab_score.py: synthetic rows, tiny temp folders and
hand-built choice and limit set-ups. No real data, no device. numpy and
the standard library only."""
from __future__ import annotations

import tempfile
import unittest
from unittest import mock
from pathlib import Path

import numpy as np

import gate_challenge as gc
import gate_lab_score as g


def good_measures(**changes):
    """All measures of an accepted window; changes override."""
    m = {"range": 1.0, "lowest_span": 1.0, "extreme_run_ms": 0.0,
         "baseline_span": 0.5, "noise_ratio": 0.01,
         "inverse_kurtosis": 0.05, "template_mismatch": 0.30,
         "repeat_mismatch": 0.02, "held_run_ms": 0.0}
    m.update(changes)
    return m


def mkrow(i, result="ACCEPTED", m=None, noisy=False, owned=(0, 0, 0),
          missed=(0, 0, 0), false=0, rid="r0"):
    return {"id": rid, "index": i, "result": result,
            "m": good_measures() if m is None else m,
            "noisy": noisy,
            "owned": {"all": owned[0], "V": owned[1], "S": owned[2]},
            "missed": {"all": missed[0], "V": missed[1], "S": missed[2]},
            "false": false}


def payload(rows, setname="d", snr="none"):
    return {"set": setname, "snr": snr, "rows": rows}


def choose_setup():
    """Rows where R passes only for T in 0.16 and 0.18, in both sets."""
    def set_rows():
        return [
            mkrow(0, owned=(60, 0, 0), rid="rec0"),
            mkrow(1, m=good_measures(repeat_mismatch=0.15),
                  owned=(40, 10, 5), rid="rec0"),
            mkrow(2, result="NOISY", m=good_measures(repeat_mismatch=0.20),
                  noisy=True, rid="rec0"),
        ]
    none = [payload(set_rows())]
    mixed = [payload(set_rows(), snr="12"),
             payload(set_rows(), snr="6")]
    return (none + mixed, none + mixed)


def limits_setup():
    """One consistent passing set-up for limits; break one thing per test.
    e1/e2 rows: 40 kept (20 noisy), 32 (e1) or 10 (e2) newly kept by R at
    T=0.16, 240 refused; ch: every cell 40 windows, orig keeps 20, gap
    cells keep 0 with R, h keeps 0."""
    def clean(n):
        return [mkrow(i, owned=(10, 2, 2), missed=(2, 0, 0),
                      noisy=(i % 2 == 0), rid=f"r{i // 10 + 1:02d}")
                for i in range(n)]

    def newly(n):
        return [mkrow(100 + i, result="MOTION",
                      m=good_measures(template_mismatch=0.8,
                                      repeat_mismatch=0.02),
                      owned=(20, 5, 3), rid=f"r{i // 8 + 1:02d}")
                for i in range(n)]

    def refused(n):
        return [mkrow(200 + i, result="NOISY",
                      m=good_measures(noise_ratio=0.5),
                      owned=(5, 1, 1), rid=f"r{i // 60 + 1:02d}")
                for i in range(n)]

    def block(n_new):
        return clean(40) + newly(n_new) + refused(240)

    e1 = {"none": block(32), "12": block(32), "6": block(32)}
    e2 = {"none": block(10)}
    cells = []
    for ci, (name, level) in enumerate(gc.CELLS):
        cells.append({"cell": [name, level], "windows": 40,
                      "orig": {"kept": 20, "false": 0, "missed": 0,
                               "owned": 200},
                      "r": {"kept": 0 if name == "gap" else 20,
                            "false": 0, "missed": 0, "owned": 200},
                      "h": {"kept": 0, "false": 0, "missed": 0,
                            "owned": 200}})
    # base "new": the newly kept windows, same cell layout; orig and h
    # keep 0 there, R keeps 20 of 40 (0 in the gap cells).
    new_cells = [{"cell": list(cell["cell"]), "windows": 40,
                  "orig": {"kept": 0, "false": 0, "missed": 0,
                           "owned": 200},
                  "r": {"kept": 0 if cell["cell"][0] == "gap" else 20,
                        "false": 0, "missed": 0, "owned": 200},
                  "h": {"kept": 0, "false": 0, "missed": 0,
                        "owned": 200}}
                 for cell in cells]
    ch = {"t": 0.16, "h": 200.0,
          "bases": {"orig": {"cells": cells, "by_set": {}},
                    "new": {"cells": new_cells, "by_set": {}}}}
    return e1, e2, ch


class TestStats(unittest.TestCase):
    def rows(self):
        return [mkrow(0, noisy=True, owned=(10, 4, 3), missed=(1, 1, 0),
                      false=2),
                mkrow(1, owned=(8, 2, 2), false=1),
                mkrow(2, result="NOISY", owned=(5, 1, 1))]

    def test_hand_made_values(self):
        s = g.stats(self.rows(), [True, True, False])
        self.assertEqual(s["windows"], 3)
        self.assertEqual(s["kept"], 2)
        self.assertEqual(s["noisy_kept"], 1)
        self.assertEqual(s["noisy_share"], 0.5)
        self.assertAlmostEqual(s["false_per_hour"], 3.0 / (2 * 6.0 / 3600.0))
        self.assertAlmostEqual(s["sens"], 17.0 / 18.0)
        self.assertAlmostEqual(s["sens_V"], 5.0 / 6.0)
        self.assertEqual(s["sens_S"], 1.0)
        self.assertAlmostEqual(s["ppv"], 0.85)
        self.assertAlmostEqual(s["found_share"], 17.0 / 23.0)
        self.assertAlmostEqual(s["found_V"], 5.0 / 7.0)
        self.assertAlmostEqual(s["found_S"], 5.0 / 6.0)

    def test_zero_kept_and_noisy_share(self):
        s = g.stats(self.rows(), [False, False, False])
        self.assertEqual(s["kept"], 0)
        self.assertEqual(s["noisy_kept"], 0)
        for key in ("noisy_share", "false_per_hour", "sens", "sens_V",
                    "sens_S", "ppv"):
            self.assertIsNone(s[key], key)
        # found 0 over 18 owned beats: 0, not null
        self.assertEqual(s["found_share"], 0.0)
        rows = [mkrow(0, noisy=True), mkrow(1), mkrow(2, noisy=True)]
        # keep flags [True, True, False]: 1 of the 2 kept is noisy
        self.assertAlmostEqual(
            g.stats(rows, [True, True, False])["noisy_share"], 0.5)
        self.assertIsNone(g.stats(rows, [False, False, False])["noisy_share"])


class TestChoose(unittest.TestCase):
    def test_largest_passing_t(self):
        d, a = choose_setup()
        r = g._choose_R(d, a)
        self.assertEqual(r["chosen_T"], 0.18)

    def test_null_when_noisy_kept_grows(self):
        rows = [mkrow(0, owned=(60, 0, 0)),
                mkrow(1, result="NOISY", m=good_measures(repeat_mismatch=0.02),
                      noisy=True, owned=(0, 0, 0))]
        both = [payload(rows)] + [payload(rows, snr=s) for s in ("12", "6")]
        self.assertIsNone(g._choose_R(both, both)["chosen_T"])

    def test_few_v_beats_insufficient(self):
        rows = [mkrow(0, owned=(60, 30, 20))]
        both = [payload(rows)] + [payload(rows, snr=s) for s in ("12", "6")]
        r = g._choose_R(both, both)
        v_checks = [c for c in r["checks"] if c["what"] == "sens_V"]
        self.assertTrue(v_checks)
        for c in v_checks:
            self.assertEqual(c["pass"], "insufficient")
        self.assertEqual(r["chosen_T"], 0.25)

    def test_h_smallest_allowed(self):
        rows = [mkrow(i, m=good_measures(held_run_ms=120.0 if i < 2 else 0.0),
                      owned=(5, 0, 0)) for i in range(100)]
        both = [payload(rows)]
        self.assertEqual(g._choose_H(both, both)["chosen_H"], 200)

    def test_insufficient_alone_is_not_pass(self):
        self.assertFalse(g._verdict([{"pass": "insufficient"},
                                     {"pass": "insufficient"}]))
        self.assertTrue(g._verdict([{"pass": "insufficient"},
                                     {"pass": True}]))
        self.assertFalse(g._verdict([{"pass": False}, {"pass": True}]))


def _limits(e1, e2, ch):
    return g._limits_payload(e1, e2, ch, 0.16, 200.0)


class TestLimits(unittest.TestCase):
    def test_all_pass(self):
        out = _limits(*limits_setup())
        for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)
        self.assertEqual(out["R"]["status"], "recommended")
        self.assertEqual(out["H"]["status"], "recommended")

    def test_break_q1(self):
        e1, e2, ch = limits_setup()
        e1["12"][0]["result"] = "NOISY"   # a kept noisy row now refused
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q1"], False)
        for q in ("Q2", "Q3", "Q4", "Q5", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q2(self):
        e1, e2, ch = limits_setup()
        for r in e1["6"][-100:]:          # too few refused at 6 dB
            r["result"] = "ACCEPTED"
            r["m"] = good_measures()
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q2"], False)
        for q in ("Q1", "Q3", "Q4", "Q5", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q3(self):
        e1, e2, ch = limits_setup()
        # 5 false detections among the newly kept: ppv drops by about
        # 0.008 (> 0.0005, Q3 fails) while Q4's false_pct stays 0.025.
        for r in [r for r in e2["none"] if r["result"] == "MOTION"][:5]:
            r["false"] = 1
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q3"], False)
        for q in ("Q1", "Q2", "Q4", "Q5", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q4(self):
        e1, e2, ch = limits_setup()
        # newly kept lose 15% of beats: Q4 fails. Q3 sens necessarily
        # drops with the same missed beats, so only Q4 is asserted False;
        # the limits that cannot move are asserted to stay True.
        for r in e1["none"]:
            if r["result"] == "MOTION":
                r["missed"] = {"all": 3, "V": 0, "S": 0}
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q4"], False)
        for q in ("Q1", "Q2", "Q5", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q5(self):
        e1, e2, ch = limits_setup()
        ch["bases"]["orig"]["cells"][3]["r"]["kept"] = 21  # more than orig
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q5"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q5_share_new(self):
        # base "new": a kept share above the base "orig" share + 0.05
        e1, e2, ch = limits_setup()
        for entry in ch["bases"]["new"]["cells"]:
            if entry["cell"][0] != "gap":
                entry["r"]["kept"] = 40   # 1.0 > 0.5 + 0.05
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q5"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q5_gap_kept_new(self):
        # a kept gap window in base "new" fails Q5
        e1, e2, ch = limits_setup()
        cell = next(e for e in ch["bases"]["new"]["cells"]
                    if e["cell"][0] == "gap")
        cell["r"]["kept"] = 5
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q5"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q6", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_q3_insufficient_few_kept(self):
        e1, e2, ch = limits_setup()
        for rows in (e1["none"], e2["none"]):
            for r in rows:
                if r["result"] == "ACCEPTED":
                    r["result"] = "NOISY"   # orig keeps 0 < 30 windows
        out = _limits(e1, e2, ch)
        q3 = [c for c in out["checks"] if c["limit"] == "Q3"]
        self.assertTrue(q3)
        for c in q3:
            self.assertEqual(c["pass"], "insufficient")
        self.assertIs(out["limits"]["Q3"], False)

    def test_q6_uses_found_v(self):
        # found_share rises by more than 0.02, but found_V stays equal:
        # the V check must still fail Q6
        e1, e2, ch = limits_setup()
        for rows in (e1["none"], e2["none"]):
            for r in rows:
                if r["result"] == "MOTION":
                    r["owned"] = {"all": 20, "V": 0, "S": 0}
        out = _limits(e1, e2, ch)
        q6 = [c for c in out["checks"] if c["limit"] == "Q6"]
        v_checks = [c for c in q6 if c["what"] == "found_V"]
        self.assertTrue(v_checks)
        for c in v_checks:
            self.assertIs(c["pass"], False)
        for c in q6:
            if c["what"] == "found_share":
                self.assertIs(c["pass"], True)
        self.assertIs(out["limits"]["Q6"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_q6(self):
        e1, e2, ch = limits_setup()
        # no newly kept windows: the found share cannot be higher
        e1["none"] = [r for r in e1["none"] if r["result"] != "MOTION"]
        e2["none"] = [r for r in e2["none"] if r["result"] != "MOTION"]
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["Q6"], False)
        for q in ("Q1", "Q2", "Q3", "Q5", "H1", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_q6_per_record_loss(self):
        e1, e2, ch = limits_setup()
        # one record with all 312 windows (>= 30), R refuses its 40 kept
        for r in e1["none"]:
            r["id"] = "r01"
            if r["result"] == "ACCEPTED":
                r["m"] = good_measures(repeat_mismatch=0.20)  # R refuses it
            elif r["result"] == "MOTION":
                r["m"] = good_measures(template_mismatch=0.8,
                                       repeat_mismatch=0.20)
                # R keeps nothing in this record either
        out = _limits(e1, e2, ch)
        q6 = [c for c in out["checks"] if c["limit"] == "Q6"]
        self.assertIs(out["limits"]["Q6"], False)
        self.assertTrue(any(c["set"] == "r01" and c["pass"] is False
                            for c in q6))

    def test_break_h1(self):
        e1, e2, ch = limits_setup()
        for r in e1["none"][:3]:
            r["m"] = good_measures(held_run_ms=250.0)
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["H1"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "H2"):
            self.assertIs(out["limits"][q], True, q)

    def test_break_h2(self):
        e1, e2, ch = limits_setup()
        for entry in ch["bases"]["orig"]["cells"]:
            name, level = entry["cell"]
            if name == "hold" and level * 1000.0 > 250.0:
                entry["h"]["kept"] = 40   # nothing refused by h
        out = _limits(e1, e2, ch)
        self.assertIs(out["limits"]["H2"], False)
        for q in ("Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "H1"):
            self.assertIs(out["limits"][q], True, q)

    def test_not_chosen_when_candidate_off(self):
        out = g._limits_payload(*limits_setup(), t=None, h=None)
        self.assertEqual(out["R"]["status"], "not chosen")
        self.assertEqual(out["H"]["status"], "not chosen")


class TestChallenge(unittest.TestCase):
    def test_gap_cells_and_counts(self):
        x = gc.beat_train("narrow", 257, 40.0)
        beats = [(k + 0.5, "V" if k % 5 == 0 else "N") for k in range(40)]
        with tempfile.TemporaryDirectory() as tmp:
            raw = Path(tmp) / "rec.f64"
            raw.write_bytes(np.asarray(x, dtype="<f8").tobytes())
            _set, out = g.challenge_record(
                ("d", "rec0", None, raw, beats, 0.16, 200.0))
        self.assertEqual(set(out), {"orig", "new"})
        for base in out.values():
            for ci, acc in base.items():
                key = gc.CELLS[ci]
                for tag in ("orig", "r", "h"):
                    if acc.get(tag) is not None:
                        self.assertLessEqual(acc[tag]["kept"],
                                             acc["windows"])
                if key[0] == "gap":
                    for tag in ("r", "h"):
                        self.assertEqual(acc[tag]["kept"], 0)


class TestRowsRecord(unittest.TestCase):
    def test_noisy_owned_missed(self):
        x = gc.beat_train("narrow", 257, 30.0)
        rng = np.random.default_rng(3)
        noise = np.zeros(x.size)
        noise[12 * 257:18 * 257] = 0.5 * rng.standard_normal(6 * 257)
        beats = [(1.5, "N"), (2.5, "N"), (3.5, "V"), (4.5, "S"),
                 (5.5, "N"), (6.5, "V"), (7.5, "S"), (8.5, "N")]
        rows = g.score_record_rows("rec0", x, 257, beats, noise=noise,
                                   amplitude=1.0)
        self.assertEqual([r["index"] for r in rows], [0, 1, 2, 3])
        self.assertEqual([r["noisy"] for r in rows],
                         [False, True, True, False])
        self.assertEqual(rows[0]["owned"], {"all": 6, "V": 2, "S": 2})
        for r in rows:
            self.assertLessEqual(r["missed"]["all"], r["owned"]["all"])
            self.assertLessEqual(r["missed"]["V"], r["owned"]["V"])
            self.assertLessEqual(r["missed"]["S"], r["owned"]["S"])
            if r["m"] is not None:
                for key in g.M_COLS:
                    self.assertIn(key, r["m"])


class TestIncartBeats(unittest.TestCase):
    def test_nanoseconds_become_seconds(self):
        with mock.patch.object(g.ic, "set_beats",
                               return_value={"incart09": [
                                   (1_500_000_000, "N"),
                                   (2_500_000_000, "V")]}) as m:
            out = g._incart_beats("data", "d")
        m.assert_called_once_with("data", "d", None)
        self.assertEqual(out["incart09"], [(1.5, "N"), (2.5, "V")])


class TestCli(unittest.TestCase):
    def test_existing_out_is_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "rows.json"
            out.write_text("{}", encoding="utf-8")
            code = g.main(["rows", "--set", "e1", "--snr", "none",
                           "--out", str(out), "--data", tmp, "--raw", tmp])
            self.assertEqual(code, 2)

    def test_e2_with_snr12_is_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "rows.json"
            code = g.main(["rows", "--set", "e2", "--snr", "12",
                           "--out", str(out), "--data", tmp, "--raw", tmp])
            self.assertEqual(code, 2)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()