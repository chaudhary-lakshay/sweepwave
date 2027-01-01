#!/usr/bin/env python3
"""Tests for demo_assets.py: temporary folders, made-up data, no real
record; every expected value is written by hand."""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))

import demo_assets as da
import ludb_score as ls
import openecg_desktop as od


class StripATest(unittest.TestCase):
    def test_values_and_boundaries(self):
        x = np.arange(22000, dtype=np.float64)
        out = da.strip_a(x, 360)
        self.assertEqual(out.shape, (21600,))
        self.assertEqual(out[10799], 10799.0)
        self.assertTrue(np.isnan(out[10800]))
        self.assertTrue(np.isnan(out[10979]))
        self.assertEqual(out[10980], 10980.0)
        self.assertEqual(out[16199], 16199.0)
        self.assertEqual(out[16200], 16200.0)
        self.assertEqual(out[17279], 16200.0)  # held
        self.assertEqual(out[17280], 17280.0)

    def test_input_unchanged(self):
        x = np.arange(21600, dtype=np.float64)
        da.strip_a(x, 360)
        self.assertTrue(np.isfinite(x).all())
        self.assertEqual(x[10800], 10800.0)
        self.assertEqual(x[17000], 17000.0)

    def test_refusals(self):
        x = np.arange(21600, dtype=np.float64)
        with self.assertRaises(od.VerificationError):
            da.strip_a(x, 500)
        with self.assertRaises(od.VerificationError):
            da.strip_a(x[:21599], 360)
        bad = x.copy()
        bad[5] = np.nan
        with self.assertRaises(od.VerificationError):
            da.strip_a(bad, 360)


class ReferenceRowsTest(unittest.TestCase):
    def test_two_beats_exact_ns(self):
        marks = [(100, 39), (150, 24), (200, 40), (400, 39), (450, 1), (500, 40)]
        self.assertEqual(
            da.reference_rows(marks),
            [("P", 200_000_000, 400_000_000),
             ("QRS", 800_000_000, 1_000_000_000)])

    def test_missing_bracket_each_side(self):
        with self.assertRaises(od.VerificationError):  # no "(" before
            da.reference_rows([(150, 24), (200, 40)])
        with self.assertRaises(od.VerificationError):  # no ")" after
            da.reference_rows([(100, 39), (150, 24)])

    def test_other_codes_between_waves_skipped(self):
        marks = [(100, 39), (150, 24), (200, 40), (250, 14), (270, 16),
                 (300, 39), (350, 27), (400, 40)]
        self.assertEqual(
            da.reference_rows(marks),
            [("P", 200_000_000, 400_000_000),
             ("T", 600_000_000, 800_000_000)])

    def test_order_ascending_by_onset(self):
        marks = [(400, 39), (450, 27), (500, 40),
                 (100, 39), (150, 24), (200, 40)]
        self.assertEqual(
            da.reference_rows(marks),
            [("P", 200_000_000, 400_000_000),
             ("T", 800_000_000, 1_000_000_000)])

    def test_no_peak(self):
        with self.assertRaises(od.VerificationError):
            da.reference_rows([(100, 39), (200, 40)])
        with self.assertRaises(od.VerificationError):
            da.reference_rows([])

    def test_offset_at_10_s_refused(self):
        with self.assertRaises(od.VerificationError):
            da.reference_rows([(0, 39), (100, 24), (5000, 40)])


def _fake_ludb(root: Path) -> Path:
    """A LUDB folder whose files are junk; the readers are patched."""
    data = root / "ludb" / "data"
    data.mkdir(parents=True)
    (data / "10.hea").write_text("junk\n", encoding="ascii")
    (data / "10.dat").write_bytes(b"junkjunk")
    (data / "10.ii").write_bytes(b"junk")
    return root / "ludb"


class BuildTest(unittest.TestCase):
    def test_build(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            ludb = _fake_ludb(root)
            phys = np.arange(21600, dtype=np.float64)
            rec = {"phys": phys, "header": {"rate": 360}}
            sig = np.arange(5000, dtype=np.float64)
            sig[2500] = np.nan
            marks = [(100, 39), (150, 24), (200, 40),
                     (1000, 39), (1050, 1), (1100, 40)]
            out = root / "out"
            with mock.patch.object(od, "load_record", return_value=rec), \
                    mock.patch.object(ls, "verify", return_value=None), \
                    mock.patch.object(ls, "read_header",
                                      return_value={"nsamples": 5000}), \
                    mock.patch.object(ls, "read_signals",
                                      return_value={"ii": sig}), \
                    mock.patch.object(ls, "read_marks", return_value=marks):
                da.build(root / "mitbih", ludb, out)
            self.assertEqual(
                (out / "manifest.txt").read_bytes(),
                b"mitbih105 360 21600\nludb10 500 5000\n")
            self.assertEqual(
                (out / "reference.csv").read_bytes(),
                b"id,wave,onset_ns,offset_ns\n"
                b"ludb10,P,200000000,400000000\n"
                b"ludb10,QRS,2000000000,2200000000\n")
            sources = (out / "sources.txt").read_bytes().decode("ascii")
            self.assertEqual(sources.splitlines(), [
                "mitbih105|MIT-BIH Arrhythmia Database 1.0.0 (PhysioNet), "
                "record 105, lead MLII, 0 to 60 s, 360 Hz|Changed by us: "
                "samples from 30.0 to 30.5 s removed; samples from 45 to "
                "48 s held at the value at 45 s|Open Data Commons "
                "Attribution License v1.0",
                "ludb10|Lobachevsky University Electrocardiography "
                "Database 1.0.1 (PhysioNet), record 10, lead II, 10 s, "
                "500 Hz|Not changed|Open Data Commons Attribution "
                "License v1.0"])
            a = np.frombuffer((out / "mitbih105.f64").read_bytes(),
                              dtype="<f8")
            self.assertEqual(a.size, 21600)
            self.assertEqual(a[10799], 10799.0)
            self.assertTrue(np.isnan(a[10800]))
            self.assertTrue(np.isnan(a[10979]))
            self.assertEqual(a[10980], 10980.0)
            self.assertEqual(a[16200], 16200.0)
            self.assertEqual(a[17279], 16200.0)  # held
            self.assertEqual(a[17280], 17280.0)
            b = np.frombuffer((out / "ludb10.f64").read_bytes(),
                              dtype="<f8")
            self.assertEqual(b.size, 5000)
            self.assertEqual(b[2499], 2499.0)
            self.assertTrue(np.isnan(b[2500]))
            self.assertEqual(b[4999], 4999.0)


class MainTest(unittest.TestCase):
    def _run(self, out, td, load=None):
        args = ["--mitbih", td, "--ludb", td, "--out", str(out)]
        if load is None:
            return da.main(args)
        with mock.patch.object(od, "load_record", **load):
            return da.main(args)

    def test_existing_out_folder_gives_2(self):
        with tempfile.TemporaryDirectory() as td:
            existing = Path(td) / "out"
            existing.mkdir()
            self.assertEqual(self._run(existing, td), 2)

    def test_out_inside_checkout_gives_2(self):
        inner = Path(da.__file__).resolve().parent / "no-such-out-folder"
        self.assertFalse(inner.exists())
        with tempfile.TemporaryDirectory() as td:
            self.assertEqual(self._run(inner, td), 2)
        self.assertFalse(inner.exists())

    def test_load_record_error_gives_2_and_no_folder(self):
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "out"
            rc = self._run(out, td,
                           load={"side_effect": od.VerificationError("boom")})
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()