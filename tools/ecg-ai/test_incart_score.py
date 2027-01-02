#!/usr/bin/env python3
"""Unit tests for incart_score.py. Hand-made literals and temporary
folders only, no real INCART record. Expected values are written by
hand in the comments."""

from __future__ import annotations

import contextlib
import io
import json
import struct
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import numpy as np

import incart_score as inc
import openecg_desktop as od
from ludb_score import VerificationError

TINY = 300            # samples of a tiny fake record


# --- Helpers ----------------------------------------------------------------

def atr_bytes(beats):
    """beats: [(absolute sample, code)] -> a small .atr (as in
    test_qrs_score)."""
    words, prev = [], 0
    for s, code in beats:
        d = s - prev
        words += [59 << 10, (d >> 16) & 0xFFFF, d & 0xFFFF, code << 10]
        prev = s
    words.append(0)
    return b"".join(struct.pack("<H", w) for w in words)


def write_sums(folder, names):
    lines = [f"{od.sha256_file(Path(folder) / nm)}  {nm}" for nm in names]
    (Path(folder) / "SHA256SUMS.txt").write_text("\n".join(lines) + "\n",
                                                 encoding="utf-8")


def hea_text(gain_field="100(0)/mV", first=0, checksum=0, ii_index=2,
             nsig=12, len_=None, rate=None):
    """A 12-signal header with the II signal at ii_index."""
    n = TINY if len_ is None else len_
    r = 257 if rate is None else rate
    lines = [f"I01 {nsig} {r} {n}"]
    for i in range(nsig):
        label = "II" if i == ii_index else f"X{i}"
        gf = gain_field if i == ii_index else "100/mV"
        lines.append(f"I01.dat 16 {gf} 16 0 {first} {checksum} 0 {label}")
    return "\n".join(lines) + "\n"


def dat_bytes(counts_ii, first, len_=None, ii_index=2):
    """12 interleaved int16 signals; lead ii_index = counts_ii, the
    others constant 5. counts_ii has exactly `len_` samples."""
    n = TINY if len_ is None else len_
    data = np.full((n, 12), 5, dtype="<i2")
    data[:, ii_index] = np.asarray(counts_ii, dtype="<i2")
    return data.tobytes()


def pack212(s0, s1):
    """Two 12-bit signals -> MIT-BIH format 212 bytes (as in
    test_noise_mix)."""
    s0 = np.asarray(s0, dtype=np.int64)
    s1 = np.asarray(s1, dtype=np.int64)
    out = np.empty((s0.size, 3), dtype=np.uint8)
    out[:, 0] = s0 & 0xFF
    out[:, 1] = ((s0 >> 8) & 0x0F) | ((s1 >> 8) & 0x0F) << 4
    out[:, 2] = s1 & 0xFF
    return out.tobytes()


def mk_noise_dir(folder, counts):
    """A fake em noise folder: format 212, 2 signals, 360 Hz."""
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    counts = np.asarray(counts, dtype=np.int64)
    (folder / "em.dat").write_bytes(pack212(counts, counts))
    first = int(counts[0])
    total = int(counts.sum()) & 0xFFFF
    line = f"em.dat 212 0 12 0 {first} {total} 0 MLII"
    (folder / "em.hea").write_text(
        f"em 2 360 {counts.size}\n{line}\n{line}\n", encoding="utf-8")
    write_sums(folder, ["em.hea", "em.dat"])
    return folder


def mk_records(root, records, beats_by_n=None, gain_field="100(0)/mV",
               len_=None, checksum_ok=True):
    """A fake INCART folder: .hea/.dat (and .atr when beats given) of
    each record, verified by SHA256SUMS.txt. II counts = 10 + j (gain
    100, baseline 0, so mV = counts/100)."""
    root = Path(root)
    root.mkdir(parents=True, exist_ok=True)
    n_len = TINY if len_ is None else len_
    beats_by_n = beats_by_n or {}
    names = []
    for n in records:
        counts = [10 + j for j in range(n_len)]
        counts[0] = 1234
        total = sum(counts) & 0xFFFF
        if not checksum_ok:
            total = (total + 1) & 0xFFFF
        (root / f"I{n:02d}.hea").write_text(
            hea_text(gain_field, first=1234, checksum=total,
                     len_=n_len), encoding="utf-8")
        (root / f"I{n:02d}.dat").write_bytes(
            dat_bytes(counts, 1234, len_=n_len))
        names += [f"I{n:02d}.hea", f"I{n:02d}.dat"]
        if n in beats_by_n:
            (root / f"I{n:02d}.atr").write_bytes(
                atr_bytes(beats_by_n[n]))
            names.append(f"I{n:02d}.atr")
    write_sums(root, names)
    return root


def run_main(argv):
    """main() with stdout/stderr captured; returns (rc, stdout)."""
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        rc = inc.main(argv)
    return rc, out.getvalue()


# --- Header and .dat --------------------------------------------------------------

class TestHeader(unittest.TestCase):
    def test_gain_field_forms(self):
        # parse_header demands the real sample count of a record.
        # plain number: baseline is the ADC zero (field 4, here 7).
        ii = inc.parse_header(hea_text("100", first=0, checksum=0,
                                       len_=inc.LEN))["ii"]
        self.assertEqual((ii["gain"], ii["baseline"]), (100.0, 0))
        # (baseline): baseline is the one in brackets, not the ADC zero.
        ii = inc.parse_header(hea_text("100(321)/mV", len_=inc.LEN))["ii"]
        self.assertEqual((ii["gain"], ii["baseline"]), (100.0, 321))
        # /mV without brackets.
        ii = inc.parse_header(hea_text("200/mV", len_=inc.LEN))["ii"]
        self.assertEqual((ii["gain"], ii["baseline"]), (200.0, 0))

    def test_gain_units_and_zero(self):
        with self.assertRaises(VerificationError):
            inc.parse_header(hea_text("100/V"))
        with self.assertRaises(VerificationError):
            inc.parse_header(hea_text("0/mV"))

    def test_wrong_checksum(self):
        with mock.patch.object(inc, "LEN", TINY):
            data = dat_bytes([10 + j for j in range(TINY)], 10)
            # header says checksum 999, actual sum is something else.
            with self.assertRaises(VerificationError):
                inc.read_ii_mv(data, {"index": 2, "gain": 100.0,
                                      "baseline": 0, "first": 10,
                                      "checksum": 999999})

    def test_wrong_first_sample(self):
        with mock.patch.object(inc, "LEN", TINY):
            data = dat_bytes([10 + j for j in range(TINY)], 10)
            with self.assertRaises(VerificationError):
                inc.read_ii_mv(data, {"index": 2, "gain": 100.0,
                                      "baseline": 0, "first": 11,
                                      "checksum": sum(10 + j for j in
                                                      range(TINY))})

    def test_two_leads_ii(self):
        with self.assertRaises(VerificationError):
            inc.parse_header(hea_text(ii_index=2).replace(
                "X3", "II", 1))

    def test_nan_sample(self):
        with mock.patch.object(inc, "LEN", TINY):
            counts = [10 + j for j in range(TINY)]
            counts[5] = -32768
            total = sum(counts) & 0xFFFF
            data = dat_bytes(counts, counts[0])
            mv = inc.read_ii_mv(data, {"index": 2, "gain": 100.0,
                                       "baseline": 0,
                                       "first": counts[0],
                                       "checksum": total})
            self.assertTrue(np.isnan(mv[5]))
            self.assertEqual(mv[6], 16 / 100.0)   # count 16, baseline 0
            self.assertFalse(np.isnan(mv[4]))

    def test_label_ns_floor(self):
        # 257 samples at 257 Hz is exactly 1 s; the floor rounding is
        # visible on every other sample.
        self.assertEqual(inc.label_ns(257), 1_000_000_000)
        self.assertEqual(inc.label_ns(1), 3_891_050)     # 1e9//257
        self.assertEqual(inc.label_ns(2), 7_782_101)     # 2e9//257

    def test_groups(self):
        for sym in "AaJS":
            self.assertEqual(inc.GROUP_OF[sym], "S")
        for sym in "ejnB":
            self.assertEqual(inc.GROUP_OF[sym], "N")
        self.assertEqual(inc.GROUP_OF["E"], "V")
        self.assertEqual(inc.GROUP_OF["V"], "V")
        self.assertEqual(inc.GROUP_OF["F"], "fusion")
        self.assertEqual(inc.GROUP_OF["Q"], "unknown")


# --- Export ---------------------------------------------------------------------------

class TestExport(unittest.TestCase):
    def test_plain_export(self):
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9))
            out = Path(td) / "out"
            with mock.patch.object(inc, "LEN", TINY):
                rc, so = run_main(["export", "--data", str(data),
                                   "--set", "d", "--out", str(out)])
            self.assertEqual(rc, 0)
            man = (out / "manifest.txt").read_text().splitlines()
            self.assertEqual(len(man), 8)
            self.assertEqual(man[0], "incart01 257 300")
            mv = np.frombuffer((out / "incart01.f64").read_bytes(),
                               dtype="<f8")
            # counts 1234 then 11..299, gain 100, baseline 0.
            self.assertEqual(mv[0], 12.34)
            self.assertEqual(mv[1], 0.11)
            self.assertFalse((out / "mix.csv").exists())

    def test_refusals(self):
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9),
                              checksum_ok=False)
            with mock.patch.object(inc, "LEN", TINY):
                rc, _ = run_main(["export", "--data", str(data),
                                  "--set", "d", "--out",
                                  str(Path(td) / "out")])
            self.assertEqual(rc, 2)
            self.assertFalse((Path(td) / "out").exists())
            # noise and snr go together.
            data = mk_records(Path(td) / "in2", range(1, 9))
            rc, _ = run_main(["export", "--data", str(data), "--set", "d",
                              "--out", str(Path(td) / "o2"),
                              "--snr", "12"])
            self.assertEqual(rc, 2)
            # e2 refuses noise.
            rc, _ = run_main(["export", "--data", str(data), "--set", "e2",
                              "--out", str(Path(td) / "o3"),
                              "--noise-dir", str(Path(td) / "n"),
                              "--snr", "12"])
            self.assertEqual(rc, 2)

    def test_mixed_export_exact_gain(self):
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            # Tiny constants: one record of 3000 samples, 10 s of noise.
            data = mk_records(td / "in", (1,), beats_by_n={1: [(100, 1),
                                                               (200, 1)]},
                              len_=3000)
            noise_dir = mk_noise_dir(
                td / "noise", np.arange(3600) % 1000 - 500)
            out = td / "out"
            with mock.patch.object(inc, "LEN", 3000), \
                    mock.patch.object(inc, "NOISE_S", 10), \
                    mock.patch.dict(inc.SET_RECORDS, {"d": (1,)}):
                rc, _ = run_main(["export", "--data", str(data),
                                  "--set", "d", "--out", str(out),
                                  "--noise-dir", str(noise_dir),
                                  "--snr", "12"])
            self.assertEqual(rc, 0)
            man = (out / "manifest.txt").read_text().splitlines()
            self.assertEqual(man[0], "incart01_p12 257 2570")  # 10 s at 257
            rows = (out / "mix.csv").read_text().splitlines()
            self.assertEqual(rows[0], "id,amplitude_mv,gain")
            self.assertTrue(rows[1].startswith("incart01_p12,"))
            _, amplitude, gain = rows[1].split(",")
            gain = float(gain)
            self.assertGreater(gain, 0.0)
            # The output is ecg + gain * noise, sample by sample.
            mv = np.frombuffer((out / "incart01_p12.f64").read_bytes(),
                               dtype="<f8")
            seg, _ = od.decode_format212(
                (noise_dir / "em.dat").read_bytes())
            noise_rs, nonfinite = od.resample_windowed_sinc(seg, 360, 257)
            self.assertEqual(nonfinite, 0)
            counts_ii = np.frombuffer(
                (data / "I01.dat").read_bytes(), dtype="<i2"
            ).reshape(3000, 12)[:, 2].astype(np.float64) / 100.0
            want = counts_ii[:2570] + gain * noise_rs
            np.testing.assert_array_equal(mv, want)


# --- Score -----------------------------------------------------------------------------

def mk_score_inputs(root, beats_by_n):
    """windows.csv (8 accepted windows), events.csv and the classes
    folder for the tiny set d."""
    root = Path(root)
    root.mkdir(parents=True, exist_ok=True)
    (root / "windows.csv").write_text(
        "id,index,start_ns,result\n" + "\n".join(
            f"incart{n:02d},0,0,ACCEPTED" for n in range(1, 9)) + "\n",
        encoding="utf-8")
    ev = ["id,window,sample"]
    for n, beats in beats_by_n.items():
        for i, s in enumerate(beats):
            ev.append(f"incart{n:02d},0,{s}")
    (root / "events.csv").write_text("\n".join(ev) + "\n",
                                     encoding="utf-8")
    (root / "classes").mkdir()
    for n in range(1, 9):
        (root / "classes" / f"incart{n:02d}.cls").write_bytes(
            bytes(5000))
    return root


class TestScore(unittest.TestCase):
    def test_s_counts_and_errors_beside_v(self):
        # Beats on exact-second samples: 514 = 2 s (V), 771 = 3 s (A,
        # an S group), 1028 = 4 s and 1285 = 5 s (N). Events at the
        # doubled-sample grid: 2 ms per sample, so event 1001 = 2.002 s.
        beats = {n: [] for n in range(1, 9)}
        beats[1] = [(514, 5), (771, 8), (1028, 1), (1285, 1)]
        events = {1: [1001, 1501, 2001, 2503]}
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9), beats)
            inp = mk_score_inputs(Path(td) / "prep", events)
            rc, so = run_main(
                ["score", "--set", "d", "--data", str(data),
                 "--prepared", str(inp), "--classes",
                 str(inp / "classes"), "--events",
                 str(inp / "events.csv"),
                 "--out", str(Path(td) / "out.json")])
            self.assertEqual(rc, 0, so)
            rep = json.loads((Path(td) / "out.json").read_text())
        R = rep["per_record"]["incart01"]
        det = R["methods"]["detector"]
        self.assertEqual(R["record"], 1)
        self.assertEqual(R["patient"], 1)
        self.assertEqual(det["beats"]["V"], 1)
        self.assertEqual(det["beats"]["S"], 1)
        self.assertEqual(det["beats"]["N"], 2)
        self.assertEqual(det["found"]["V"], 1)
        self.assertEqual(det["found"]["S"], 1)
        self.assertEqual(det["found"]["N"], 2)
        self.assertEqual(det["sensitivity"]["V"], 1.0)
        self.assertEqual(det["sensitivity"]["S"], 1.0)
        # Errors: event 2.002 s - beat 2 s = +2 ms; 3.002 - 3 = +2 ms;
        # 4.002 - 4 = +2 ms; 5.006 - 5 = +6 ms.
        self.assertEqual(det["time"]["V"]["n"], 1)
        self.assertEqual(det["time"]["V"]["median_ms"], 2.0)
        self.assertEqual(det["time"]["S"]["n"], 1)
        self.assertEqual(det["time"]["S"]["median_ms"], 2.0)
        self.assertEqual(det["time"]["S"]["p95_ms"], 2.0)
        # Centring: N errors are +2 ms and +6 ms (event 2503 = 5.006 s
        # minus 5 s), median +4 ms; centred N = -2, +2 ms.
        self.assertEqual(det["time"]["N"]["median_ms"], 4.0)
        self.assertEqual(det["time"]["N"]["centred_median_ms"], 0.0)
        self.assertEqual(det["time"]["N"]["centred_p95_ms"], 2.0)
        self.assertEqual(det["time"]["V"]["centred_median_ms"], -2.0)
        self.assertEqual(det["time"]["S"]["centred_median_ms"], -2.0)
        self.assertEqual(det["events"], 4)
        self.assertEqual(det["right"], 4)
        self.assertEqual(det["false"], 0)
        # raw and merged see no QRS runs in the zero classes: nothing
        # found and no events.
        raw = R["methods"]["raw"]
        self.assertEqual(raw["found"]["V"], 0)
        self.assertEqual(raw["events"], 0)
        # Pools: patient pools exist for patients 1..4 of set d.
        self.assertEqual(rep["pools"]["patient1"]["records"], 2)
        self.assertEqual(rep["pools"]["patient1"]["patients"], [1])
        self.assertEqual(rep["pools"]["patient4"]["records"], 1)
        self.assertIn("ci95", rep["pools"]["all"])
        self.assertEqual(rep["snr"], None)

    def test_centred_errors_hand_shift(self):
        # Same as above but every event shifted by one more sample
        # (+2 ms): the centring must remove the common shift.
        beats = {n: [] for n in range(1, 9)}
        beats[1] = [(514, 5), (771, 8), (1028, 1), (1285, 1)]
        events = {1: [1002, 1502, 2002, 2502]}   # every event +4 ms
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9), beats)
            inp = mk_score_inputs(Path(td) / "prep", events)
            rc, _ = run_main(
                ["score", "--set", "d", "--data", str(data),
                 "--prepared", str(inp), "--classes",
                 str(inp / "classes"), "--events",
                 str(inp / "events.csv"),
                 "--out", str(Path(td) / "out.json")])
            self.assertEqual(rc, 0)
            rep = json.loads((Path(td) / "out.json").read_text())
        det = rep["per_record"]["incart01"]["methods"]["detector"]
        self.assertEqual(det["time"]["V"]["median_ms"], 4.0)
        self.assertEqual(det["time"]["V"]["centred_median_ms"], 0.0)
        self.assertEqual(det["time"]["S"]["centred_median_ms"], 0.0)

    def test_bad_ids_refused(self):
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9), {})
            inp = Path(td) / "prep"
            inp.mkdir()
            (inp / "windows.csv").write_text(
                "id,index,start_ns,result\nincart99,0,0,ACCEPTED\n",
                encoding="utf-8")
            (inp / "events.csv").write_text("id,window,sample\n",
                                            encoding="utf-8")
            (inp / "classes").mkdir()
            rc, _ = run_main(
                ["score", "--set", "d", "--data", str(data),
                 "--prepared", str(inp), "--classes",
                 str(inp / "classes"), "--events",
                 str(inp / "events.csv"),
                 "--out", str(Path(td) / "out.json")])
            self.assertEqual(rc, 2)
            self.assertFalse((Path(td) / "out.json").exists())

    def test_lim_rep_matches_cmd_score_keys(self):
        # The limits fixture mk_lim_rep must have the same key
        # structure as a real cmd_score output.
        beats = {n: [(514, 1)] for n in range(1, 9)}
        with tempfile.TemporaryDirectory() as td:
            data = mk_records(Path(td) / "in", range(1, 9), beats)
            inp = mk_score_inputs(Path(td) / "prep",
                                  {n: [514] for n in range(1, 9)})
            rc, so = run_main(
                ["score", "--set", "d", "--data", str(data),
                 "--prepared", str(inp), "--classes",
                 str(inp / "classes"), "--events",
                 str(inp / "events.csv"),
                 "--out", str(Path(td) / "out.json")])
            self.assertEqual(rc, 0, so)
            rep = json.loads((Path(td) / "out.json").read_text())
        fx = mk_lim_rep()
        self.assertEqual(set(rep["pools"]["all"]), set(fx["pools"]["all"]))
        self.assertEqual(
            set(rep["pools"]["all"]["methods"]["detector"]),
            set(fx["pools"]["all"]["methods"]["detector"]))
        self.assertEqual(set(rep["per_record"]["incart01"]),
                         set(fx["per_record"]["incart09"]))
        self.assertEqual(
            set(rep["per_record"]["incart01"]["methods"]["detector"]),
            set(fx["per_record"]["incart09"]["methods"]["detector"]))
        self.assertEqual(
            set(rep["per_record"]["incart01"]["methods"]["detector"]
                ["time"]["N"]),
            set(fx["per_record"]["incart09"]["methods"]["detector"]
                ["time"]["N"]))

    def test_pool_time_joins_raw_and_centred(self):
        # Two records whose N medians differ: record 1 has N errors at
        # 0 and +20 ms (median +10 ms, centred -10 and +10 ms), record
        # 2 at -20 and 0 ms (median -10 ms, centred -10 and +10 ms).
        # Joined raw 0, 20, -20, 0 ms: median 0, p95 20, max 20, n 4.
        # Joined centred -10, 10, -10, 10 ms: median 0, p95 10.
        def rec(raw, centred):
            beats = {"N": 10, "V": 0, "S": 0, "fusion": 0, "paced": 0,
                     "unknown": 0}
            m = {"beats": beats, "found": dict(beats), "events": 10,
                 "right": 10, "false": 0, "_raw_errors": raw,
                 "_centred_errors": centred}
            return {"patient": 5, "hours": 1.0,
                    "windows": {"accepted": 1, "refused": 0},
                    "owned_all": {"all": 10, "V": 0, "S": 0},
                    "comparison": {"false_far": 0,
                                   "all": {"both": 0, "detector_only": 0,
                                           "model_only": 0, "none": 0},
                                   "V": {"both": 0, "detector_only": 0,
                                         "model_only": 0, "none": 0}},
                    "methods": {mm: dict(m) for mm in
                                ("detector", "raw", "merged")}}

        r1 = rec({"N": [0, 20_000_000], "V": [], "S": []},
                 {"N": [-10_000_000, 10_000_000], "V": [], "S": []})
        r2 = rec({"N": [-20_000_000, 0], "V": [], "S": []},
                 {"N": [-10_000_000, 10_000_000], "V": [], "S": []})
        t = inc._pool_block([r1, r2])["methods"]["detector"]["time"]["N"]
        self.assertEqual(t["n"], 4)
        self.assertEqual(t["median_ms"], 0.0)
        self.assertEqual(t["p95_ms"], 20.0)
        self.assertEqual(t["max_ms"], 20.0)
        self.assertEqual(t["centred_median_ms"], 0.0)
        self.assertEqual(t["centred_p95_ms"], 10.0)

    def test_patient_interval_resamples_patients(self):
        # One patient with three records: patient-level resampling
        # always draws that patient, so the interval is the exact value
        # (a record-level bootstrap would vary).
        recs = [{"patient": 5, "hours": 1.0,
                 "methods": {"detector": {
                     "beats": {"N": 30, "V": 0, "S": 0, "fusion": 0,
                               "paced": 0, "unknown": 0},
                     "found": {"N": 30, "V": 0, "S": 0, "fusion": 0,
                               "paced": 0, "unknown": 0},
                     "events": 30, "right": 30}}}] * 3
        lo, hi = inc._patient_ci(recs, "detector", "sensitivity")
        self.assertEqual(lo, 1.0)
        self.assertEqual(hi, 1.0)
        # Two patients: draws take pairs of patients; the interval must
        # stay inside the two record values.
        r5 = {"patient": 5, "hours": 1.0,
              "methods": {"detector": {
                  "beats": {"N": 10}, "found": {"N": 10},
                  "events": 10, "right": 10}}}
        r6 = {"patient": 6, "hours": 1.0,
              "methods": {"detector": {
                  "beats": {"N": 10}, "found": {"N": 5},
                  "events": 10, "right": 5}}}
        lo, hi = inc._patient_ci([r5, r6], "detector", "sensitivity")
        self.assertGreaterEqual(lo, 0.5 - 1e-12)
        self.assertLessEqual(hi, 1.0 + 1e-12)


# --- choose -------------------------------------------------------------------------

def mk_choose_rep(sens, false=0, hours=1.0, recs=None, v_p95=None,
                  v_centred=None, beats_v=25):
    """An A file (the layout of qrs_refine_score.py) of the shape
    choose reads: pools.all.detector with its own hours plus
    per_record with localization and tol150."""
    rep = {"pools": {"all": {"detector": {
        "sensitivity": dict(sens), "false": false, "hours": hours}}},
        "per_record": {}}
    for i, (vp95, cv, bv) in enumerate(
            recs or [(v_p95, v_centred, beats_v)]):
        rep["per_record"][f"r{i}"] = {
            "record": i,
            "methods": {"detector": {
                "localization": {
                    "N": {"p95_abs_ns": 10_000_000},
                    "V": {"p95_abs_ns": None if vp95 is None
                          else vp95 * 1_000_000}},
                "tol150": {"beats": {"V": bv}},
                "time": {"V": {"centred_p95_ms": cv}}}}}
    return rep


def mk_choose_rep_d(sens, false=0, hours=1.0, n_p95=10.0,
                    v_centred=10.0, beats_v=25):
    """A D file in this program's own layout (no tol150, no
    localization): pools.all.hours and pools.all.methods.detector,
    per_record methods.detector with beats and time."""
    return {"pools": {"all": {"hours": hours,
                              "methods": {"detector": {
                                  "sensitivity": dict(sens),
                                  "false": false}}}},
            "per_record": {"r0": {"record": 0, "methods": {"detector": {
                "beats": {"V": beats_v},
                "time": {"N": {"p95_ms": n_p95},
                         "V": {"centred_p95_ms": v_centred}}}}}}}


class TestChoose(unittest.TestCase):
    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.a = Path(self.td.name) / "a"
        self.d = Path(self.td.name) / "d"
        self.a.mkdir()
        self.d.mkdir()
        self.addCleanup(self.td.cleanup)

    def write(self, folder, name, rep):
        (folder / name).write_text(json.dumps(rep), encoding="utf-8")

    def write_origins(self, a_sens=None, d_sens=None):
        a_sens = a_sens or {"all": 0.99, "V": 0.98}
        d_sens = d_sens or {"all": 0.99, "V": 0.98, "S": 0.97}
        self.write(self.a, "a_none_N0T0.json", mk_choose_rep(a_sens))
        self.write(self.a, "a_em_p12_N0T0.json", mk_choose_rep(a_sens))
        self.write(self.a, "a_em_p06_N0T0.json", mk_choose_rep(a_sens))
        self.write(self.d, "d_none_N0T0.json",
                   mk_choose_rep_d(d_sens, v_centred=10.0))
        self.write(self.d, "d_p12_N0T0.json",
                   mk_choose_rep_d(d_sens, v_centred=10.0))
        self.write(self.d, "d_p06_N0T0.json",
                   mk_choose_rep_d(d_sens, v_centred=10.0))

    def rule_files(self, k, a_sens=None, d_sens=None, a_fph=False,
                   d_fph=False):
        """Write the six files of rule k; false/hours give the value
        false/hours = a_fph (resp. d_fph) per hour over all four."""
        a_sens = a_sens or {"all": 0.99, "V": 0.98}
        d_sens = d_sens or {"all": 0.99, "V": 0.98, "S": 0.97}
        false = 12 if a_fph else 0
        self.write(self.a, f"a_none_N{k}T0.json", mk_choose_rep(a_sens))
        self.write(self.a, f"a_em_p12_N{k}T0.json",
                   mk_choose_rep(a_sens, false=false, hours=1.0))
        self.write(self.a, f"a_em_p06_N{k}T0.json",
                   mk_choose_rep(a_sens, false=0, hours=0))
        self.write(self.d, f"d_none_N{k}T0.json",
                   mk_choose_rep_d(d_sens, v_centred=10.0))
        self.write(self.d, f"d_p12_N{k}T0.json",
                   mk_choose_rep_d(d_sens, false=0 if d_fph else 0,
                                   hours=1.0, v_centred=10.0))
        self.write(self.d, f"d_p06_N{k}T0.json",
                   mk_choose_rep_d(d_sens, false=0, hours=0,
                                   v_centred=10.0))

    def test_nothing_allowed(self):
        # Every candidate drops the unmixed sensitivity by 0.01.
        bad = {"all": 0.98, "V": 0.98}
        self.write_origins()
        self.rule_files(7, a_sens=bad, d_sens={**bad, "S": 0.97})
        rows, chosen = inc.choose_rejection(self.a, self.d)
        self.assertEqual(chosen, "N0")
        row = dict((n, (v, b)) for n, v, b in rows)["N7"]
        self.assertTrue(row[1], "N7 must be broken")  # broken reasons

    def test_end_to_end_choose(self):
        self.write_origins()
        rc, so = run_main(["choose", "--a", str(self.a),
                           "--d", str(self.d)])
        self.assertEqual(rc, 0)
        self.assertIn("chosen rejection=N0", so)
        self.assertIn("chosen time=T0", so)

    def test_one_percent_tie(self):
        # value = false/hours over the four noise files: N7 = 12/1 = 12,
        # N8 = 13 <= 12 * 1.01? No: 13 > 12.12, so use 12.12 -> N8 is
        # within 1%; N0 = 100 (12 <= 80).
        self.write_origins()
        self.write(self.a, "a_none_N0T0.json",
                   mk_choose_rep({"all": 0.99, "V": 0.98}))
        self.write(self.a, "a_em_p12_N0T0.json",
                   mk_choose_rep({"all": 0.99, "V": 0.98}, false=100))
        self.write(self.d, "d_none_N0T0.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.97},
                                   v_centred=10.0))
        self.write(self.d, "d_p12_N0T0.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.97},
                                   false=0, hours=1.0, v_centred=10.0))
        for k, f in ((7, 12), (8, 12)):
            self.write(self.a, f"a_none_N{k}T0.json",
                       mk_choose_rep({"all": 0.99, "V": 0.98}))
            self.write(self.a, f"a_em_p12_N{k}T0.json",
                       mk_choose_rep({"all": 0.99, "V": 0.98}, false=f))
            self.write(self.a, f"a_em_p06_N{k}T0.json",
                       mk_choose_rep({"all": 0.99, "V": 0.98}))
            self.write(self.d, f"d_none_N{k}T0.json",
                       mk_choose_rep_d({"all": 0.99, "V": 0.98,
                                        "S": 0.97}, v_centred=10.0))
            self.write(self.d, f"d_p12_N{k}T0.json",
                       mk_choose_rep_d({"all": 0.99, "V": 0.98,
                                        "S": 0.97},
                                       false=0, hours=1.0,
                                       v_centred=10.0))
            self.write(self.d, f"d_p06_N{k}T0.json",
                       mk_choose_rep_d({"all": 0.99, "V": 0.98,
                                        "S": 0.97}, v_centred=10.0))
        rows, chosen = inc.choose_rejection(self.a, self.d)
        # N7 = 12, N8 = 12 (equal, within 1%), N0 = 100: first within
        # 1% is N7, and 12 <= 0.8 * 100 = 80 -> N7.
        self.assertEqual(chosen, "N7")

    def test_just_not_20_percent_better(self):
        self.write_origins()
        # N0 = 12 per hour; the only candidate = 10 > 0.8 * 12 = 9.6.
        self.write(self.a, "a_em_p12_N0T0.json",
                   mk_choose_rep({"all": 0.99, "V": 0.98}, false=12))
        self.rule_files(7, a_fph=True)   # value 10
        rows, chosen = inc.choose_rejection(self.a, self.d)
        self.assertEqual(chosen, "N0")

    def test_blocked_by_d_only(self):
        # A is fine; the D unmixed sensitivity drops by 0.01.
        self.write_origins()
        self.rule_files(7,
                        d_sens={"all": 0.98, "V": 0.98, "S": 0.97})
        rows, chosen = inc.choose_rejection(self.a, self.d)
        row = dict((n, b) for n, v, b in rows)["N7"]
        self.assertTrue(any("D" in t for t in row))
        self.assertFalse(any(" A" in t for t in row))
        self.assertEqual(chosen, "N0")

    def test_blocked_by_s_on_d(self):
        # The S sensitivity on D at 12 dB drops by 0.03 > 0.02.
        self.write_origins()
        self.write(self.d, "d_p12_N7T0.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.94},
                                   v_centred=10.0))
        self.rule_files(7)
        self.write(self.d, "d_p12_N7T0.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.94},
                                   v_centred=10.0))
        rows, chosen = inc.choose_rejection(self.a, self.d)
        row = dict((n, b) for n, v, b in rows)["N7"]
        self.assertTrue(any("S" in t or "2" in t for t in row))
        self.assertEqual(chosen, "N0")

    def time_files(self, t, v_p95):
        # Same N P95 everywhere (no growth), one record with 25 V beats.
        self.write(self.a, f"a_none_N0T{t}.json",
                   mk_choose_rep({"all": 0.99, "V": 0.98}, v_p95=v_p95))
        self.write(self.d, f"d_none_N0T{t}.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.97}))

    def test_d_n_p95_growth_blocks_time(self):
        # A stays equal; one D record's raw N P95 grows by 5.1 ms,
        # which blocks T5 on D as well as on A.
        for t in (0, 5):
            self.write(self.a, f"a_none_N0T{t}.json",
                       mk_choose_rep({"all": 0.99, "V": 0.98}))
        self.write(self.d, "d_none_N0T0.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.97}))
        self.write(self.d, "d_none_N0T5.json",
                   mk_choose_rep_d({"all": 0.99, "V": 0.98, "S": 0.97},
                                   n_p95=15.1))
        rows, chosen = inc.choose_time(self.a, self.d)
        row = dict((n, b) for n, v, b in rows)["T5"]
        self.assertTrue(any("grows" in t for t in row), row)
        self.assertEqual(chosen, "T0")

    def test_time_49_and_50_ms_better(self):
        # T0 worst V P95 = 30 ms. 25.1 is only 4.9 ms better -> T0;
        # 25.0 is exactly 5 ms better -> chosen.
        self.time_files(0, 30.0)
        self.time_files(5, 25.1)
        rows, chosen = inc.choose_time(self.a, self.d)
        self.assertEqual(chosen, "T0")
        self.time_files(5, 25.0)
        rows, chosen = inc.choose_time(self.a, self.d)
        self.assertEqual(chosen, "T5")

    def test_end_to_end(self):
        self.write_origins()
        rc, so = run_main(["choose", "--a", str(self.a),
                           "--d", str(self.d)])
        self.assertEqual(rc, 0)
        self.assertIn("chosen rejection=N0", so)
        self.assertIn("chosen time=T0", so)


# --- limits ------------------------------------------------------------------------------

def mk_lim_rep(sens_all=1.0, sens_v=1.0, sens_s=1.0, ppv=1.0,
               fph_det=0.0, fph_mer=0.0, cov_all=1.0, cov_v=1.0,
               beats=(60, 60, 60), found=(60, 60, 60), events=100,
               right=100, false=0, n_p95=5.0, v_med=0.0, v_p95=10.0,
               sha="h"):
    """One fake score file in the layout cmd_score writes: pools.all
    with hours and methods.<m>, per_record with the same method keys.
    One record with 60 N, 60 V and 60 S beats, all found, and centred
    time values. The same counts go into pool and record (pool and
    record share the method dicts), so a low count lowers both levels."""
    sens = {"all": sens_all, "N": sens_all, "V": sens_v, "S": sens_s}

    def method(fph, with_time):
        m = {"beats": {"N": beats[0], "V": beats[1], "S": beats[2],
                       "fusion": 0, "paced": 0, "unknown": 0},
             "found": {"N": found[0], "V": found[1], "S": found[2],
                       "fusion": 0, "paced": 0, "unknown": 0},
             "events": events, "right": right, "false": false,
             "sensitivity": dict(sens), "ppv": ppv,
             "false_per_hour": fph,
             "coverage": {"all": cov_all, "V": cov_v, "S": cov_all}}
        if with_time:
            m["time"] = {
                "N": {"n": 60, "median_ms": 0.0, "p95_ms": n_p95,
                      "max_ms": n_p95, "centred_median_ms": 0.0,
                      "centred_p95_ms": n_p95},
                "V": {"n": 60, "median_ms": v_med, "p95_ms": v_p95,
                      "max_ms": v_p95, "centred_median_ms": v_med,
                      "centred_p95_ms": v_p95},
                "S": {"n": 60, "median_ms": 0.0, "p95_ms": v_p95,
                      "max_ms": v_p95, "centred_median_ms": 0.0,
                      "centred_p95_ms": v_p95}}
        return m

    rec = {"windows": {"accepted": 1, "refused": 0, "reasons": {}},
           "hours": 1.0,
           "owned_all": {"all": sum(beats), "V": beats[1],
                         "S": beats[2]},
           "comparison": {},
           "methods": {"detector": method(fph_det, True),
                       "raw": method(fph_det, False),
                       "merged": method(fph_mer, False)},
           "record": 9, "patient": 5}
    return {"sha256": {"windows_csv": sha},
            "pools": {"all": {
                "records": 1, "patients": [5],
                "windows": {"accepted": 1, "refused": 0}, "hours": 1.0,
                "owned_all": {"all": sum(beats), "V": beats[1],
                              "S": beats[2]},
                "comparison": {},
                "methods": {"detector": method(fph_det, True),
                            "raw": method(fph_det, False),
                            "merged": method(fph_mer, False)},
                "ci95": {m: {"sensitivity": [0.0, 1.0],
                             "ppv": [0.0, 1.0]}
                         for m in ("detector", "raw", "merged")}}},
            "per_record": {"incart09": rec}}


class TestScoreIntoChooseAndLimits(unittest.TestCase):
    def test_score_files_go_into_choose_and_limits(self):
        # One end-to-end run: files written by main(["score", ...])
        # go straight into main(["choose", ...]) as D files and into
        # main(["limits", ...]) as the orig files.
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            # 514 = 2 s at 257 Hz = window sample 1000 at 500 Hz.
            beats = {n: [(514, 1)] for n in range(1, 9)}
            events = {n: [1000] for n in range(1, 9)}
            data = mk_records(td / "in", range(1, 9), beats)
            inp = mk_score_inputs(td / "prep", events)
            score_out = td / "scored" / "d_none_N0T0.json"
            score_out.parent.mkdir(parents=True, exist_ok=True)
            rc, so = run_main(
                ["score", "--set", "d", "--data", str(data),
                 "--prepared", str(inp), "--classes",
                 str(inp / "classes"), "--events",
                 str(inp / "events.csv"), "--out", str(score_out)])
            self.assertEqual(rc, 0, so)
            # Content of the written score file, by hand: 8 records
            # with one N beat each and one matching event each, so the
            # pooled sensitivity is 8/8 = 1.0 and the pooled events
            # are 8.
            scored = json.loads(score_out.read_text(encoding="utf-8"))
            det = scored["pools"]["all"]["methods"]["detector"]
            self.assertEqual(det["sensitivity"]["all"], 1.0)
            self.assertEqual(det["events"], 8)
            # choose: the score file as every D file; A files in the
            # layout of qrs_refine_score.py.
            d_dir, a_dir = td / "d", td / "a"
            d_dir.mkdir()
            a_dir.mkdir()
            d_names = [f"d_none_N{k}T0" for k in (0, 7, 8, 9, 10, 11, 12)]
            d_names += ["d_p12_N0T0", "d_p06_N0T0"]
            d_names += [f"d_none_N0T{t}" for t in (5, 6, 7)]
            for name in d_names:
                (d_dir / f"{name}.json").write_bytes(score_out.read_bytes())
            a_sens = {"all": 0.99, "V": 0.98}
            a_names = ["a_none_N0T0", "a_em_p12_N0T0", "a_em_p06_N0T0"]
            a_names += [f"a_none_N{k}T0" for k in (7, 8, 9, 10, 11, 12)]
            a_names += [f"a_none_N0T{t}" for t in (5, 6, 7)]
            for name in a_names:
                (a_dir / f"{name}.json").write_text(
                    json.dumps(mk_choose_rep(a_sens)), encoding="utf-8")
            rc, so = run_main(["choose", "--a", str(a_dir),
                               "--d", str(d_dir)])
            self.assertEqual(rc, 0, so)
            self.assertIn("chosen rejection=", so)
            self.assertIn("chosen time=", so)
            # limits: the same file as every orig file.
            lim_dir = td / "lim"
            lim_dir.mkdir()
            for name in ("e1_none", "e1_p12", "e1_p06", "e2_none"):
                (lim_dir / f"{name}_orig.json").write_bytes(
                    score_out.read_bytes())
            rc, so = run_main(["limits", "--dir", str(lim_dir),
                               "--rejection", "no", "--time", "no",
                               "--out", str(td / "lim.json")])
            self.assertEqual(rc, 0, so)
            self.assertIn("adopted=not_run", so)


class TestLimits(unittest.TestCase):
    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.dir = Path(self.td.name)
        self.n_limits = 0
        self.addCleanup(self.td.cleanup)

    def write_dir(self, orig=None, cand=None):
        orig = orig or {}
        cand = cand or {}
        for name in ("e1_none", "e1_p12", "e1_p06", "e2_none"):
            (self.dir / f"{name}_orig.json").write_text(
                json.dumps(orig.get(name, mk_lim_rep())), encoding="utf-8")
            if name in cand:
                (self.dir / f"{name}_cand.json").write_text(
                    json.dumps(cand[name]), encoding="utf-8")

    def run_limits(self, rejection="no", time="no"):
        # The program refuses to overwrite an existing output file, so
        # every call gets a new output name.
        self.n_limits += 1
        out = Path(self.td.name) / f"lim{self.n_limits}.json"
        rc, so = run_main(["limits", "--dir", str(self.dir),
                           "--rejection", rejection, "--time", time,
                           "--out", str(out)])
        self.assertEqual(rc, 0, so)
        rep = json.loads(out.read_text(encoding="utf-8"))
        return rep, so

    def rows_by(self, rep):
        return {(r["limit"], r["set"]): r for r in rep["limits"]}

    def test_base_all_pass(self):
        self.write_dir()
        rep, so = self.run_limits()
        rows = self.rows_by(rep)
        for key, r in rows.items():
            if key[0].startswith("B"):
                self.assertIs(r["pass"], True, key)
        self.assertEqual(rep["adopted"], "not_run")
        self.assertIn("adopted=not_run", so)

    def test_base_k_all_pass(self):
        # A candidate equal to the original: every K row passes and
        # adopted is "yes".
        base = mk_lim_rep()
        names = ("e1_none", "e1_p12", "e1_p06", "e2_none")
        self.write_dir(orig={n: base for n in names},
                       cand={n: base for n in names})
        rep, so = self.run_limits(rejection="yes", time="yes")
        rows = self.rows_by(rep)
        for key, r in rows.items():
            if key[0].startswith("K"):
                self.assertIs(r["pass"], True, key)
        self.assertEqual(rep["adopted"], "yes")
        self.assertIn("adopted=yes", so)

    def check_only(self, rep, broken_key):
        """All B rows pass except the one named by broken_key."""
        rows = self.rows_by(rep)
        bad = [k for k, r in rows.items() if r["pass"] is False]
        self.assertEqual(bad, [broken_key])

    def test_each_b_limit(self):
        cases = {
            ("B1", "e1_none"): mk_lim_rep(sens_all=0.98),
            ("B2", "e1_none"): mk_lim_rep(sens_v=0.94),
            ("B3", "e2_none"): mk_lim_rep(sens_s=0.94),
            ("B4", "e1_none"): mk_lim_rep(ppv=0.98),
            ("B5", "e2_none"): mk_lim_rep(cov_all=0.85),
            ("B6", "e1_none"): mk_lim_rep(n_p95=30.0),
            ("B7", "e1_p12"): mk_lim_rep(fph_det=1.0, fph_mer=0.5),
            # B8 only: no merged counts per record, so the gap check
            # has no value; pooled detector numbers stay passing.
            ("B8", "e1_p12"): None,
        }
        b8 = mk_lim_rep()
        del b8["per_record"]["incart09"]["methods"]["merged"]
        cases[("B8", "e1_p12")] = b8
        for key, rep in cases.items():
            with self.subTest(limit=key):
                name = {"e1_none": "e1_none", "e2_none": "e2_none",
                        "e1_p12": "e1_p12"}[key[1]]
                self.write_dir(orig={name: rep})
                rep2, _ = self.run_limits()
                self.check_only(rep2, key)

    def test_19_and_20_beats(self):
        # 19 V beats: pooled (< 50) and record (< 20) are both
        # insufficient, so nothing is judged and pass is null.
        rep19 = mk_lim_rep(beats=(60, 19, 60), found=(60, 5, 60),
                           sens_v=1.0)
        rep19["pools"]["all"]["methods"]["detector"]["beats"]["V"] = 19
        rep20 = mk_lim_rep(beats=(60, 20, 60), found=(60, 5, 60),
                           sens_v=1.0)
        self.write_dir(orig={"e1_none": rep19})
        rep, _ = self.run_limits()
        row = self.rows_by(rep)[("B2", "e1_none")]
        self.assertIs(row["pass"], None)
        self.assertEqual(len(row["insufficient"]), 2)
        self.assertEqual(row["failing"], [])
        # 20 V beats: the pooled count (20 < 50) is insufficient and
        # the record is judged and fails: one failing, one insufficient.
        self.write_dir(orig={"e1_none": rep20})
        rep, _ = self.run_limits()
        row = self.rows_by(rep)[("B2", "e1_none")]
        self.assertFalse(row["pass"])         # 20 beats: judged and low
        self.assertEqual(len(row["failing"]), 1)
        self.assertEqual(len(row["insufficient"]), 1)

    def test_null_when_all_insufficient(self):
        # Pooled V below 50 and the one record below 20: nothing judged.
        rep = mk_lim_rep(beats=(30, 10, 30), found=(30, 2, 30),
                         sens_v=0.5)
        rep["pools"]["all"]["methods"]["detector"]["beats"]["V"] = 10
        self.write_dir(orig={"e1_none": rep})
        rep2, _ = self.run_limits()
        row = self.rows_by(rep2)[("B2", "e1_none")]
        self.assertIs(row["pass"], None)

    def test_k_rows_and_missing_cand(self):
        base = mk_lim_rep()
        worse = mk_lim_rep(sens_all=0.98)     # drops 0.02 > 0.001
        self.write_dir(orig={n: base for n in
                             ("e1_none", "e1_p12", "e1_p06", "e2_none")})
        # Missing cand file: every K row fails, adopted=no.
        rep, _ = self.run_limits(rejection="yes", time="yes")
        rows = self.rows_by(rep)
        for key, r in rows.items():
            if key[0].startswith("K"):
                self.assertFalse(r["pass"], key)
        self.assertEqual(rep["adopted"], "no")
        # A passing candidate: adopted=yes.
        self.write_dir(orig={n: base for n in
                             ("e1_none", "e1_p12", "e1_p06", "e2_none")},
                       cand={n: worse for n in
                             ("e1_none", "e1_p12", "e1_p06", "e2_none")})
        rep, _ = self.run_limits(rejection="yes", time="yes")
        self.assertEqual(rep["adopted"], "no")   # K2 fails on e1/e2 none
        self.write_dir(orig={n: base for n in
                             ("e1_none", "e1_p12", "e1_p06", "e2_none")},
                       cand={n: base for n in
                             ("e1_none", "e1_p12", "e1_p06", "e2_none")})
        rep, _ = self.run_limits(rejection="yes", time="yes")
        self.assertEqual(rep["adopted"], "yes")

    def test_each_k_limit(self):
        base = mk_lim_rep()
        cand_cases = {
            "K2": {"e1_none": mk_lim_rep(sens_all=0.98)},
            "K3": {"e1_p12": mk_lim_rep(sens_all=0.98)},
            "K4": {"e1_none": mk_lim_rep(cov_all=0.98)},
            "K5": {"e1_none": mk_lim_rep(n_p95=20.0)},   # grows 15 ms
            "K1": {"e1_p12": mk_lim_rep(fph_det=1.0, fph_mer=0.5)},
        }
        for key, broken_cand in cand_cases.items():
            with self.subTest(limit=key):
                cand = {n: base for n in
                        ("e1_none", "e1_p12", "e1_p06", "e2_none")}
                cand.update(broken_cand)
                self.write_dir(orig={n: base for n in
                                     ("e1_none", "e1_p12", "e1_p06",
                                      "e2_none")},
                               cand=cand)
                rep, _ = self.run_limits(rejection="yes", time="yes")
                rows = self.rows_by(rep)
                bad = sorted(k for k, r in rows.items()
                             if r["pass"] is False)
                # Exactly the broken limit fails, nothing else.
                expected = {
                    "K1": [("K1", "e1_p12")],
                    "K2": [("K2", "e1_none")],
                    "K3": [("K3", "e1_p12")],
                    "K4": [("K4", "e1_none")],
                    "K5": [("K5", "e1_none")]}
                self.assertEqual(bad, expected[key])

    def test_not_run(self):
        self.write_dir()
        rep, so = self.run_limits("no", "no")
        self.assertEqual(rep["adopted"], "not_run")
        self.assertFalse(any(r["limit"].startswith("K")
                             for r in rep["limits"]))


if __name__ == "__main__":
    unittest.main()