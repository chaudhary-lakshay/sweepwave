#!/usr/bin/env python3
"""Unit tests for ludb_score.py. Temporary folders only, no openecg and
no real record; the model and boundary_error are injected as function
arguments. Expected values are written by hand."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import ludb_score as ls
import openecg_desktop as od

LEADS = ls.LEADS

# A minimal upstream script: "import torch" at the top must NOT be
# executed, and only TOL_MS and boundaries_ms are taken.
FAKE_UPSTREAM = '''import torch
import numpy as np

TOL_MS = {"p_on": 50, "p_off": 50, "qrs_on": 40, "qrs_off": 40,
          "t_on": 50, "t_off": 100}


def boundaries_ms(arr, ms_per_sample=2.0):
    arr = ee.fold_paced_to_qrs(np.asarray(arr, dtype=np.uint8))
    out = {k: [] for k in TOL_MS}; name_for = {1: "p", 2: "qrs", 3: "t"}; prev = 0
    for i, c in enumerate(arr):
        c = int(c)
        if c != prev:
            if prev in name_for:
                out[f"{name_for[prev]}_off"].append(int(round((i - 1) * ms_per_sample)))
            if c in name_for:
                out[f"{name_for[c]}_on"].append(int(round(i * ms_per_sample)))
        prev = c
    if prev in name_for:
        out[f"{name_for[prev]}_off"].append(int(round((len(arr) - 1) * ms_per_sample)))
    return out
'''


class _StubEval:
    """Stand-in for openecg.eval; fold_paced_to_qrs is identity 0..3."""

    @staticmethod
    def fold_paced_to_qrs(a):
        return np.asarray(a, dtype=np.uint8).copy()


def make_atr(entries) -> bytes:
    """entries: list of (code, value) annotation words, word 0 ends."""
    words = [(code << 10) | value for code, value in entries]
    words.append(0)
    return np.asarray(words, dtype="<u2").tobytes()


def make_pair(lead_values, gain=500.0, baseline=0.0, record_id="10",
              gain_s=None, baseline_s=None, leads=None):
    """(header text, dat bytes) with correct INIT and checksum fields
    for `lead_values` (one array per lead, in file order)."""
    leads = list(leads) if leads else list(LEADS)
    counts = [np.rint(np.asarray(v) * gain + baseline).astype(np.int16)
              for v in lead_values]
    lines = [f"{record_id} 12 500 5000"]
    for i, lead in enumerate(leads):
        col = counts[i]
        init = int(col[0])
        checksum = int(np.sum(col.astype(np.int64)) & 0xFFFF)
        gs = gain_s if gain_s is not None else f"{gain:g}"
        bs = baseline_s if baseline_s is not None else f"{baseline:g}"
        lines.append(f"{record_id}.dat 16 {gs}({bs})/mV 16 0 "
                     f"{init} {checksum} 0 {lead}")
    inter = np.stack(counts, axis=1) if counts else np.zeros((0, 12), np.int16)
    return "\n".join(lines) + "\n", inter.tobytes()


def zeros(n=ls.WINDOW_SAMPLES):
    return np.zeros(n)


def sums_for(ludb: Path, names) -> None:
    lines = [f"{od.sha256_file(ludb / n)}  {n}" for n in names]
    (ludb / "SHA256SUMS.published").write_text("\n".join(lines) + "\n",
                                               encoding="utf-8")


class TestHeader(unittest.TestCase):
    def test_parse(self):
        text, _ = make_pair([zeros()] * 12)
        h = ls.read_header("# hello\n\n" + text)
        self.assertEqual(h["record_id"], "10")
        self.assertEqual(len(h["signals"]), 12)
        self.assertEqual(h["signals"][0]["gain"], 500.0)
        self.assertEqual(h["signals"][0]["baseline"], 0.0)
        self.assertEqual(h["signals"][0]["lead"], "i")

    def test_refusals(self):
        good, _ = make_pair([zeros()] * 12)
        lines = good.splitlines()
        rec_bad_rate = "\n".join(["10 12 360 5000"] + lines[1:]) + "\n"
        rec_bad_n = "\n".join(["10 12 500 4999"] + lines[1:]) + "\n"
        eleven = "\n".join(lines[:12]) + "\n"  # 11 signal lines
        dup = "\n".join(lines[:-1] + ["10.dat 16 500(0)/mV 16 0 0 0 0 ii"]) + "\n"
        unknown = "\n".join(lines[:-1] + ["10.dat 16 500(0)/mV 16 0 0 0 0 x"]) + "\n"
        bad_fmt = "\n".join(["10.dat 212 500(0)/mV 16 0 0 0 0 i"] + lines[2:]) + "\n"
        bad_gain = "\n".join(["10.dat 16 500/mV 16 0 0 0 0 i"] + lines[2:]) + "\n"
        short_rec = "10 12 500\n"
        for text in (rec_bad_rate, rec_bad_n, eleven, dup, unknown,
                     bad_fmt, bad_gain, short_rec, ""):
            with self.assertRaises(od.VerificationError, msg=text[:40]):
                ls.read_header(text)

    def test_lead_by_name_when_shuffled(self):
        leads = ["ii", "i", "iii"] + list(LEADS[3:])
        s_ii = np.full(5000, 0.0); s_ii[0] = 0.5
        values = [s_ii] + [np.full(5000, 0.1)] * 11
        text, data = make_pair(values, leads=leads)
        sigs = ls.read_signals(ls.read_header(text), data)
        self.assertAlmostEqual(sigs["ii"][0], 0.5)
        self.assertAlmostEqual(sigs["i"][0], 0.1)

    def test_gain_and_negative_baseline(self):
        # Integer counts written by hand: make_pair takes mV, so the
        # counts are built here. Count 0 with gain 250 and baseline -100
        # is (0 - (-100)) / 250 = 0.4 mV; count 150 is 250 / 250 = 1.0 mV.
        lines = ["10 12 500 5000"]
        cols = {lead: np.zeros(5000, np.int16) for lead in LEADS}
        cols["ii"] = np.full(5000, 150, np.int16)
        for lead in LEADS:
            col = cols[lead]
            init = int(col[0])
            checksum = int(np.sum(col.astype(np.int64)) & 0xFFFF)
            lines.append(f"10.dat 16 250(-100)/mV 16 0 {init} {checksum} 0 {lead}")
        inter = np.stack([cols[lead] for lead in LEADS], axis=1)
        sigs = ls.read_signals(ls.read_header("\n".join(lines) + "\n"),
                               inter.tobytes())
        self.assertAlmostEqual(sigs["i"][0], 0.4)
        self.assertAlmostEqual(sigs["ii"][0], 1.0)

    def test_minus_32768_is_nan(self):
        counts = np.zeros((5000, 12), np.int16)
        counts[7, 0] = -32768
        text, data = make_pair([counts[:, 0].astype(np.float64) / 500.0] +
                               [np.zeros(5000)] * 11)
        sigs = ls.read_signals(ls.read_header(text), data)
        self.assertTrue(np.isnan(sigs["i"][7]))
        self.assertEqual(int(np.isfinite(sigs["i"]).sum()), 4999)

    def test_wrong_checksum_and_init(self):
        text, data = make_pair([np.full(5000, 0.1)] * 12)
        lines = text.splitlines()
        tok = lines[1].split()
        tok[6] = str(int(tok[6]) + 1)  # checksum off by one
        lines[1] = " ".join(tok)
        with self.assertRaises(od.VerificationError):
            ls.read_signals(ls.read_header("\n".join(lines) + "\n"), data)
        tok = lines[1].split()
        tok[5] = str(int(tok[5]) + 1)  # INIT off by one
        lines[1] = " ".join(tok)
        with self.assertRaises(od.VerificationError):
            ls.read_signals(ls.read_header("\n".join(lines) + "\n"), data)

    def test_wrong_size(self):
        _text, data = make_pair([np.full(5000, 0.1)] * 12)
        with self.assertRaises(od.VerificationError):
            ls.read_signals(ls.read_header(_text), data[:-2])

    def test_verify_wrong_hash(self):
        with tempfile.TemporaryDirectory() as d:
            ludb = Path(d)
            (ludb / "data").mkdir()
            (ludb / "data" / "10.hea").write_text(make_pair([zeros()] * 12)[0])
            sums_for(ludb, ["data/10.hea"])
            ls.verify(ludb, ["data/10.hea"])  # ok
            (ludb / "data" / "10.hea").write_text("changed\n")
            with self.assertRaises(od.VerificationError):
                ls.verify(ludb, ["data/10.hea"])
            with self.assertRaises(od.VerificationError):
                ls.verify(ludb, ["data/99.hea"])  # no entry
            (ludb / "SHA256SUMS.published").unlink()
            with self.assertRaises(od.VerificationError):
                ls.verify(ludb, ["data/10.hea"])


class TestMarksAndEdges(unittest.TestCase):
    def test_marks_with_skip(self):
        # "(" at 100, p at +50 = 150, ")" at +50 = 200, then SKIP of 100
        # samples (interval in the two following words), then N at +300.
        words = [(39 << 10) | 100, (24 << 10) | 50, (40 << 10) | 50,
                 (59 << 10) | 0, 0, 100, (1 << 10) | 300, 0]
        atr = np.asarray(words, dtype="<u2").tobytes()
        marks = ls.read_marks(atr)
        self.assertEqual(marks, [(100, 39), (150, 24), (200, 40), (600, 1)])
        e = ls.edges(marks)
        self.assertEqual(e["p_on"], [100])
        self.assertEqual(e["p_off"], [200])
        self.assertEqual(e["qrs_on"], [])  # no "(" before the N
        self.assertEqual(e["qrs_off"], [])

    def test_peak_with_one_bracket(self):
        # "(" p with no closing bracket after it: only the onset
        e = ls.edges(ls.read_marks(make_atr([(39, 10), (24, 5)])))
        self.assertEqual(e["p_on"], [10])
        self.assertEqual(e["p_off"], [])

    def test_annotated_range(self):
        e = ls.edges(ls.read_marks(make_atr([(39, 10), (24, 5), (40, 90)])))
        # marks at samples 10, 15, 105 -> x2 inclusive
        self.assertEqual(ls.annotated_range_ms(e), (20, 210))
        self.assertIsNone(ls.annotated_range_ms(ls.edges([])))


class TestLabels(unittest.TestCase):
    def test_overlap_order_and_inclusive_offset(self):
        e = {t: [] for t in ls.TYPES}
        e["p_on"], e["p_off"] = [10], [20]
        e["qrs_on"], e["qrs_off"] = [18], [22]
        e["t_on"], e["t_off"] = [30], [30]
        a = ls.labels(e)
        self.assertEqual(a.dtype, np.uint8)
        self.assertEqual(a[9], 0)
        self.assertEqual(a[10], 1)   # P starts
        self.assertEqual(a[17], 1)
        self.assertEqual(a[18], 2)   # QRS overwrites P
        self.assertEqual(a[22], 2)   # offset is inclusive
        self.assertEqual(a[23], 0)
        self.assertEqual(a[30], 3)   # T, one sample, inclusive
        self.assertEqual(a[31], 0)


def _edges(**kw):
    e = {t: [] for t in ls.TYPES}
    for t, v in kw.items():
        e[t] = v
    return e


class TestScoring(unittest.TestCase):
    def test_tolerance_inclusive_and_2ms_more(self):
        # qrs_on tolerance is 40 ms; reference at 4000 ms. The annotated
        # range is widened by p references so 4042 stays inside it.
        e = _edges(qrs_on=[2000], p_on=[1000, 2100])
        r = ls.score_record(e, [("QRS", 4040, 0, False, False)])
        self.assertEqual((r["qrs_on"]["tp"], r["qrs_on"]["fn"],
                          r["qrs_on"]["fp"]), (1, 0, 0))
        r = ls.score_record(e, [("QRS", 4042, 0, False, False)])
        self.assertEqual((r["qrs_on"]["tp"], r["qrs_on"]["fn"],
                          r["qrs_on"]["fp"]), (0, 1, 1))

    def test_nearest_first_beats_reference_order(self):
        # Two references, one prediction nearer to the SECOND one.
        e = _edges(p_on=[1500, 1530])
        r = ls.score_record(e, [("P", 3050, 0, False, False)])
        # pair (10, ref 1530) is taken before (40, ref 1500)
        self.assertEqual(r["p_on"]["tp"], 1)
        self.assertEqual(r["p_on"]["fn"], 1)
        self.assertEqual(r["p_on"]["fp"], 0)
        self.assertEqual(r["p_on"]["errors"], [-10])  # pred - ref

    def test_two_predictions_one_reference(self):
        e = _edges(qrs_on=[2000], p_on=[1000, 2100])
        r = ls.score_record(e, [("QRS", 4010, 0, False, False),
                                ("QRS", 4020, 0, False, False)])
        self.assertEqual((r["qrs_on"]["tp"], r["qrs_on"]["fp"]), (1, 1))

    def test_match_to_reference_outside_span_is_neutral(self):
        # Reference at 1960 ms (outside the scored span), prediction at
        # 2000 (inside). They match: the prediction is not fp, the
        # reference match is neutral, not tp.
        e = _edges(p_on=[980], qrs_on=[1000])
        r = ls.score_record(e, [("P", 2000, 0, False, False)])
        self.assertEqual(r["p_on"]["tp"], 0)
        self.assertEqual(r["p_on"]["fp"], 0)
        self.assertEqual(r["p_on"]["neutral_ref_matches"], 1)

    def test_span_edges_2000_inside_8000_outside(self):
        # Annotated range covers 2000..8000 ms. t = 2000 is inside the
        # span, t = 8000 is outside.
        e = _edges(qrs_on=[1000, 4000])
        # unmatched references: 2000 inside -> fn; 8000 outside -> none
        r = ls.score_record(e, [("QRS", 3000, 0, False, False)])
        # prediction 3000 is 1000 ms from ref 2000: unmatched
        self.assertEqual(r["qrs_on"]["fn"], 1)
        self.assertEqual(r["qrs_on"]["fp"], 1)
        # a prediction at 8000 with no reference near is neutral
        e2 = _edges(qrs_on=[1000], t_on=[4000])
        r2 = ls.score_record(e2, [("QRS", 8000, 0, False, False)])
        self.assertEqual(r2["qrs_on"]["fp"], 0)
        self.assertEqual(r2["qrs_on"]["neutral_pred"], 1)
        # a reference at 8000 unmatched is not fn
        self.assertEqual(r2["t_on"]["fn"], 0)

    def test_unmatched_prediction_outside_annotated_range_is_neutral(self):
        # Range starts at 2500 ms; a prediction at 2100 (2.1 s) is outside
        # the scored span and unmatched: neutral.
        e = _edges(qrs_on=[1250])
        r = ls.score_record(e, [("QRS", 2100, 0, False, False)])
        self.assertEqual(r["qrs_on"]["fp"], 0)
        self.assertEqual(r["qrs_on"]["neutral_pred"], 1)

    def test_cut_ends_are_not_predictions(self):
        e = _edges(qrs_on=[2000], p_on=[1000, 2100])
        r = ls.score_record(e, [("QRS", 1000, 3000, True, False)])
        # cut start: the onset at 1000 is no prediction at all, so the
        # reference at 2000 is simply unmatched (fn) and there is no fp
        # on qrs_on; the offset at 3000 ms is a real, unmatched
        # prediction: fp on qrs_off.
        self.assertEqual(r["qrs_on"]["fn"], 1)
        self.assertEqual(r["qrs_on"]["fp"], 0)
        self.assertEqual(r["qrs_off"]["fp"], 1)

    def test_fn_cut(self):
        # Reference at 2100 ms unmatched. A QRS region with a cut end
        # overlapping [2060, 2140] makes it fn_cut. Its own onset at
        # 2050 is 50 ms away (> 40 tolerance), so no match.
        e = _edges(qrs_on=[1050], p_on=[1000, 2100])
        r = ls.score_record(e, [("QRS", 2050, 2090, False, True)])
        self.assertEqual(r["qrs_on"]["fn"], 1)
        self.assertEqual(r["qrs_on"]["fn_cut"], 1)
        # Without a cut end it is not fn_cut.
        r = ls.score_record(e, [("QRS", 2050, 2090, False, False)])
        self.assertEqual(r["qrs_on"]["fn_cut"], 0)

    def test_no_annotated_range_refuses(self):
        with self.assertRaises(od.VerificationError):
            ls.score_record(_edges(), [])

    def test_pool_zero_denominators_are_null(self):
        e = _edges(qrs_on=[2000])
        rec = ls.score_record(e, [("QRS", 4000, 0, False, False)])
        p = ls.pool([rec])
        row = p["qrs_on"]
        self.assertEqual(row["sensitivity"], 1.0)
        self.assertEqual(row["ppv"], 1.0)
        self.assertEqual(row["f1"], 1.0)
        empty = p["p_on"]
        self.assertIsNone(empty["sensitivity"])
        self.assertIsNone(empty["ppv"])
        self.assertIsNone(empty["f1"])
        self.assertIsNone(empty["median_signed_error_ms"])

    def test_signed_error_sign(self):
        e = _edges(p_on=[2000])
        r = ls.score_record(e, [("P", 4020, 0, False, False)])
        self.assertEqual(r["p_on"]["errors"], [20])   # pred - ref
        r = ls.score_record(e, [("P", 3980, 0, False, False)])
        self.assertEqual(r["p_on"]["errors"], [-20])

    def test_bootstrap_repeatable(self):
        e = _edges(qrs_on=[2000])
        recs = [ls.score_record(e, [("QRS", 4000, 0, False, False)]),
                ls.score_record(e, [("QRS", 4030, 0, False, False)])]
        b1 = ls.bootstrap(recs, resamples=50)
        b2 = ls.bootstrap(recs, resamples=50)
        self.assertEqual(b1, b2)
        for t in ls.TYPES:
            self.assertIn("low", b1[t])
            self.assertIn("high", b1[t])
            self.assertIn("skipped", b1[t])


class TestPythonRegions(unittest.TestCase):
    def _classes(self):
        return np.zeros(ls.WINDOW_SAMPLES, dtype=np.uint8)

    def test_clipping_at_both_edges(self):
        c = self._classes()
        c[0:1500] = 1        # P run crossing the left edge
        c[2000:2100] = 2     # fully inside
        c[3990:4300] = 3     # T run crossing the right edge
        regs = ls.python_regions(c)
        # offsets are inclusive: last sample x 2 ms
        self.assertEqual(regs, [
            ("P", 2000, 2998, True, False),
            ("QRS", 4000, 4198, False, False),
            ("T", 7980, 7998, False, True),
        ])

    def test_run_outside_owned_span_dropped_and_exact_edges(self):
        c = self._classes()
        c[0:1000] = 1        # entirely before the owned span: dropped
        c[1000] = 2          # exact left edge, no cut
        c[3999] = 3          # exact right edge, no cut
        regs = ls.python_regions(c)
        self.assertEqual(regs, [("QRS", 2000, 2000, False, False),
                                ("T", 7998, 7998, False, False)])

    def test_bad_input(self):
        with self.assertRaises(od.VerificationError):
            ls.python_regions(np.zeros(4999, np.uint8))
        c = self._classes(); c[0] = 4
        with self.assertRaises(od.VerificationError):
            ls.python_regions(c)

    def test_compare_regions(self):
        py = [("P", 2000, 3000, False, False),
              ("QRS", 4000, 4200, False, False),
              ("T", 6000, 6100, False, False)]
        # one changed, one missing, one extra
        kt = [("P", 2000, 3002, False, False),
              ("QRS", 4000, 4200, False, False),
              ("T", 6000, 6100, False, False),
              ("P", 7000, 7100, False, False)]
        self.assertEqual(ls.compare_regions(py, kt), 3)
        self.assertEqual(ls.compare_regions(py, py), 0)


class TestLoadUpstream(unittest.TestCase):
    def test_fake_script_with_torch_import(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "eval_boundary_sweep.py"
            p.write_text(FAKE_UPSTREAM, encoding="utf-8")
            up = ls.load_upstream(p, ee=_StubEval())
            self.assertEqual(up["tol_ms"], ls.TOL_MS)
            self.assertEqual(up["sha256"], od.sha256_file(p))
            b = up["boundaries_ms"](np.array([0, 0, 1, 1, 1, 0], np.uint8))
            self.assertEqual(b["p_on"], [4])
            self.assertEqual(b["p_off"], [8])

    def test_missing_parts(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "u.py"
            p.write_text("TOL_MS = {}\n", encoding="utf-8")  # no function
            with self.assertRaises(od.VerificationError):
                ls.load_upstream(p, ee=_StubEval())
            p.write_text('def boundaries_ms(arr):\n    return {}\n',
                         encoding="utf-8")  # no TOL_MS
            with self.assertRaises(od.VerificationError):
                ls.load_upstream(p, ee=_StubEval())
            p.write_text('TOL_MS = {"p_on": 1}\ndef boundaries_ms(arr):\n'
                         "    return {}\n", encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                ls.load_upstream(p, ee=_StubEval())


# The fake record annotation: "(" at sample 1000, N at +50, ")" at +100,
# so qrs_on = 1000 (2000 ms), qrs_off = 1150 (2300 ms) for every record.
FAKE_MARKS = [(39, 1000), (1, 50), (40, 100)]


def all_names(ids):
    """Every hashed file of a fake LUDB folder: header, signal and the
    12 per-lead annotation files (LUDB has no .atr)."""
    return [f"data/{r}.{e}" for r in ids for e in ("hea", "dat") + LEADS]


def build_fake_ludb(ludb: Path, ids=None, atr_entries=None, lead_value=0.1):
    """A fake LUDB folder with real SHA256SUMS.published entries. Each
    lead gets its own annotation file data/ID.LEAD, as in real LUDB."""
    ids = ls.VAL_IDS if ids is None else ids
    entries = FAKE_MARKS if atr_entries is None else atr_entries
    atr = make_atr(entries)
    (ludb / "data").mkdir(parents=True, exist_ok=True)
    for rid in ids:
        text, data = make_pair([np.full(ls.WINDOW_SAMPLES, lead_value)] * 12,
                               record_id=str(rid))
        (ludb / "data" / f"{rid}.hea").write_text(text)
        (ludb / "data" / f"{rid}.dat").write_bytes(data)
        for lead in LEADS:
            (ludb / "data" / f"{rid}.{lead}").write_bytes(atr)
    sums_for(ludb, all_names(ids))


def fake_logits(argmax_class):
    """(frame, beat, rhythm) logits with the frame argmax == argmax_class
    everywhere; valid sizes and finite values for od.decode_logits."""
    n = ls.WINDOW_SAMPLES
    frame = np.full((n, 4), 0.1, np.float32)
    frame[:, argmax_class] = 5.0
    beat = np.zeros((n, 6), np.float32)
    rhythm = np.zeros((n, 6), np.float32)
    return (frame.tobytes(), beat.tobytes(), rhythm.tobytes())


class TestR1(unittest.TestCase):
    def test_empty_window_counts_as_zero(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb = d / "ludb"
            # No annotations at all: every window has no reference.
            build_fake_ludb(ludb, atr_entries=[])
            up = d / "up.py"
            up.write_text(FAKE_UPSTREAM, encoding="utf-8")
            seen = []

            def model_fn(payload):
                seen.append(len(payload))
                return fake_logits(0)

            def boundary_error_fn(pred, gt, tolerance_ms, fs):
                self.assertIn(tolerance_ms, ls.TOL_MS.values())
                self.assertEqual(fs, 1000)
                return {"sensitivity": 0.0, "ppv": 0.0, "n_hits": 0}

            res = ls.r1(ludb, up, model_fn=model_fn,
                        boundary_error_fn=boundary_error_fn,
                        ee=_StubEval())
            self.assertEqual(res["windows"], 41 * 12)
            for t in ls.TYPES:
                self.assertEqual(res["windows_without_reference"][t], 41 * 12)
                self.assertEqual(res["per_type_f1"][t], 0.0)
            self.assertEqual(res["macro_f1"], 0.0)
            # raw mV of 5000 float64 samples went to the model
            self.assertTrue(all(s == 5000 * 8 for s in seen))

    def test_nan_refuses(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb = d / "ludb"
            build_fake_ludb(ludb)
            # corrupt the first sample of record 10 to -32768 (NaN) and
            # re-hash, so only the NaN check can refuse.
            rid = ls.VAL_IDS[0]
            counts = np.frombuffer(
                (ludb / "data" / f"{rid}.dat").read_bytes(),
                dtype="<i2").copy()
            counts[0] = -32768
            (ludb / "data" / f"{rid}.dat").write_bytes(counts.tobytes())
            sums_for(ludb, all_names(ls.VAL_IDS))
            up = d / "up.py"
            up.write_text(FAKE_UPSTREAM, encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                ls.r1(ludb, up, model_fn=lambda p: fake_logits(0),
                      boundary_error_fn=lambda a, b, tolerance_ms, fs: {},
                      ee=_StubEval())

    def test_r1_uses_each_leads_own_annotation(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb = d / "ludb"
            build_fake_ludb(ludb)
            # Record 10's lead v5 gets different marks: qrs_on at sample
            # 900 instead of 1000. The reference seen by
            # boundary_error_fn must come from each lead's own file.
            rid = ls.VAL_IDS[0]
            (ludb / "data" / f"{rid}.v5").write_bytes(
                make_atr([(39, 900), (1, 50), (40, 100)]))
            sums_for(ludb, all_names(ls.VAL_IDS))
            up = d / "up.py"
            up.write_text(FAKE_UPSTREAM, encoding="utf-8")
            seen = []

            def boundary_error_fn(pred, gt, tolerance_ms, fs):
                seen.append((tolerance_ms, tuple(gt)))
                return {"sensitivity": 0.0, "ppv": 0.0}

            res = ls.r1(ludb, up, model_fn=lambda p: fake_logits(0),
                        boundary_error_fn=boundary_error_fn, ee=_StubEval())
            self.assertEqual(res["windows"], 41 * 12)
            self.assertEqual(res["upstream_sha256"], od.sha256_file(up))
            # qrs_on tolerance 40: FAKE_MARKS gives the reference
            # 2000 ms in every window; record 10 lead v5 gives 1800 ms
            # (sample 900). qrs_off references (2300 ms) differ.
            self.assertEqual(seen.count((40, (1800,))), 1)
            self.assertEqual(seen.count((40, (2000,))), 41 * 12 - 1)


class TestInfer(unittest.TestCase):
    def test_multi_window_rejected_only_and_wrong_size(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            prepared = d / "prepared"
            prepared.mkdir()
            out = d / "out"
            out.mkdir()
            (prepared / "windows.csv").write_text(
                "id,index,start_ns,result\n"
                "a,0,0,ACCEPTED\n"
                "a,1,6000000000,ACCEPTED\n"
                "b,0,0,MISSING_SAMPLE\n"
                "c,0,0,ACCEPTED\n"
                "c,1,6000000000,ACCEPTED\n")
            (prepared / "a.win.f64").write_bytes(bytes(2 * 5000 * 8))
            (prepared / "b.win.f64").write_bytes(b"")
            (prepared / "c.win.f64").write_bytes(bytes(2 * 5000 * 8))
            calls = []

            def model_fn(payload):
                calls.append(len(payload))
                return fake_logits(0)

            n = ls.infer(prepared, out, model_fn)
            self.assertEqual(n, 4)
            # one model run per accepted window, 40000 bytes each
            self.assertEqual(calls, [40000] * 4)
            self.assertEqual((out / "a.cls").stat().st_size, 2 * 5000)
            # a rejected-only record still gets its ID.cls, empty
            self.assertEqual((out / "b.cls").stat().st_size, 0)
            self.assertEqual((out / "c.cls").stat().st_size, 2 * 5000)
            # wrong size: c claims two accepted windows but holds one
            (prepared / "c.win.f64").write_bytes(bytes(5000 * 8))
            with self.assertRaises(od.VerificationError):
                ls.infer(prepared, out, model_fn)


class TestScoreCommand(unittest.TestCase):
    def _setup(self, d: Path):
        ludb = d / "ludb"
        build_fake_ludb(ludb)
        prepared = d / "prepared"
        prepared.mkdir()
        classes = d / "classes"
        classes.mkdir()
        win_lines = ["id,index,start_ns,result"]
        for rid in ls.VAL_IDS:
            eid = f"ludb{rid}"
            win_lines.append(f"{eid},0,0,ACCEPTED")
            (classes / f"{eid}.cls").write_bytes(
                np.zeros(5000, np.uint8).tobytes())
        (prepared / "windows.csv").write_text("\n".join(win_lines) + "\n")
        regions = d / "regions.csv"
        regions.write_text("id,window,wave,onset_ns,offset_ns,cut_start,"
                           "cut_end,check\n")
        return ludb, prepared, classes, regions

    def test_r2_difference_refuses_and_writes_nothing(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb, prepared, classes, regions = self._setup(d)
            # a hand-written region that python_regions does not produce
            regions.write_text(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n"
                "ludb10,0,P,2000000000,3000000000,false,false,"
                "NOT_CROSS_CHECKED\n")
            out = d / "out.json"
            rc = ls.main(["score", "--ludb", str(ludb),
                          "--prepared", str(prepared),
                          "--classes", str(classes),
                          "--regions", str(regions), "--out", str(out)])
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())

    def test_score_accepts_matching_regions(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb, prepared, classes, regions = self._setup(d)
            # ludb10 gets a QRS run at samples 1500..1520 (ms 3000..3040);
            # every other record has an empty class array and no rows.
            cls = np.zeros(5000, np.uint8)
            cls[1500:1521] = 2
            (classes / "ludb10.cls").write_bytes(cls.tobytes())
            regions.write_text(
                "id,window,wave,onset_ns,offset_ns,cut_start,cut_end,check\n"
                "ludb10,0,QRS,3000000000,3040000000,false,false,"
                "NOT_CROSS_CHECKED\n")
            out = d / "out.json"
            rc = ls.main(["score", "--ludb", str(ludb),
                          "--prepared", str(prepared),
                          "--classes", str(classes),
                          "--regions", str(regions), "--out", str(out)])
            self.assertEqual(rc, 0)
            report = json.loads(out.read_text())
            self.assertEqual(report["r2_differences"], 0)
            self.assertEqual(len(report["accepted"]), 41)
            self.assertEqual(report["rejected"], {})
            self.assertIn("per_type", report)
            self.assertEqual(report["per_type"]["qrs_on"]["tolerance_ms"], 40)
            self.assertEqual(report["regions_sha256"],
                             od.sha256_file(regions))
            self.assertEqual(report["windows_csv_sha256"],
                             od.sha256_file(prepared / "windows.csv"))

    def _run_score(self, ludb, prepared, classes, regions, out):
        return ls.main(["score", "--ludb", str(ludb),
                        "--prepared", str(prepared), "--classes", str(classes),
                        "--regions", str(regions), "--out", str(out)])

    def test_score_uses_lead_ii_only(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ludb, prepared, classes, regions = self._setup(d)
            # Another lead (v3) gets different marks: the score must
            # ignore them and succeed with lead ii's references.
            for rid in ls.VAL_IDS:
                (ludb / "data" / f"{rid}.v3").write_bytes(
                    make_atr([(39, 900), (1, 50), (40, 100)]))
            sums_for(ludb, all_names(ls.VAL_IDS))
            out = d / "out.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out), 0)
            # An empty lead ii annotation must refuse (no references):
            # the score reads lead ii and nothing else.
            for rid in ls.VAL_IDS:
                (ludb / "data" / f"{rid}.ii").write_bytes(make_atr([]))
            sums_for(ludb, all_names(ls.VAL_IDS))
            out2 = d / "out2.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out2), 2)
            self.assertFalse(out2.exists())

    def test_score_refusals(self):
        hdr = ("id,window,wave,onset_ns,offset_ns,cut_start,"
               "cut_end,check\n")

        def case(tag):
            sub = Path(d) / tag
            sub.mkdir()
            return sub, self._setup(sub)

        with tempfile.TemporaryDirectory() as d:
            # A region row whose id is not in windows.csv.
            sub, (ludb, prepared, classes, regions) = case("a")
            regions.write_text(hdr + "ludb99,0,QRS,2000000000,3000000000,"
                               "false,false,NOT_CROSS_CHECKED\n")
            out = sub / "o.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out), 2)
            self.assertFalse(out.exists())

            # A region row for a rejected record.
            sub, (ludb, prepared, classes, regions) = case("b")
            lines = (sub / "prepared" / "windows.csv").read_text().splitlines()
            lines[1] = lines[1].replace("ACCEPTED", "MISSING_SAMPLE")  # ludb10
            (sub / "prepared" / "windows.csv").write_text("\n".join(lines) + "\n")
            regions.write_text(hdr + "ludb10,0,QRS,2000000000,3000000000,"
                               "false,false,NOT_CROSS_CHECKED\n")
            out = sub / "o.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out), 2)
            self.assertFalse(out.exists())

            # A region row with a window other than 0.
            sub, (ludb, prepared, classes, regions) = case("c")
            regions.write_text(hdr + "ludb10,1,QRS,2000000000,3000000000,"
                               "false,false,NOT_CROSS_CHECKED\n")
            out = sub / "o.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out), 2)
            self.assertFalse(out.exists())

            # A windows.csv row with index or start_ns other than 0.
            for tag, row in (("d", "ludb11,1,6000000000,ACCEPTED"),
                             ("e", "ludb11,0,6000000000,ACCEPTED")):
                sub, (ludb, prepared, classes, regions) = case(tag)
                lines = (sub / "prepared" / "windows.csv").read_text().splitlines()
                lines[1] = row  # the ludb10 row
                (sub / "prepared" / "windows.csv").write_text(
                    "\n".join(lines) + "\n")
                out = sub / "o.json"
                self.assertEqual(self._run_score(ludb, prepared, classes,
                                                 regions, out), 2)
                self.assertFalse(out.exists())

            # An id that is not in the 41; the message names the extra.
            sub, (ludb, prepared, classes, regions) = case("f")
            lines = (sub / "prepared" / "windows.csv").read_text().splitlines()
            lines.append("ludb999,0,0,ACCEPTED")
            (sub / "prepared" / "windows.csv").write_text(
                "\n".join(lines) + "\n")
            out = sub / "o.json"
            self.assertEqual(self._run_score(ludb, prepared, classes, regions,
                                             out), 2)
            self.assertFalse(out.exists())

    def test_out_inside_checkout_refused(self):
        rc = ls.main(["export", "--ludb", "x", "--out",
                      "tools/ecg-ai/out.json"])
        self.assertEqual(rc, 2)


if __name__ == "__main__":
    unittest.main()