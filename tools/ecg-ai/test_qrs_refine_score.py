#!/usr/bin/env python3
"""Unit tests for qrs_refine_score.py. Hand-made literals and temporary
folders only, no real record. Expected values are written by hand in the
comments."""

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

import noise_mix
import openecg_desktop as od
import qrs_refine_score as qrs
import qrs_score as qs
import vpc_score as vs
from ludb_score import LEADS, VerificationError

QRS = od.QRS_CLASS_INDEX  # 2
DEFAULT_MARKS = [(1200, 39), (1250, 1), (1300, 40)]  # ( 2.4 s, N 2.5 s, ) 2.6 s


# --- Fake folders ----------------------------------------------------------------

def cls_row(runs=()):
    row = bytearray(5000)
    for a, b in runs:
        for i in range(a, b + 1):
            row[i] = QRS
    return bytes(row)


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


def marks_bytes(marks):
    """[(sample, code)] -> an annotation file for read_marks: each word
    is code << 10 with the time delta as value; a delta that does not
    fit in 10 bits goes after a SKIP word (code 59) as two 16-bit words
    (hi, lo); the file ends with 0."""
    words, prev = [], 0
    for s, code in marks:
        d = s - prev
        if 0 <= d <= 0x3FF:
            words.append((code << 10) | d)
        else:
            words.append((59 << 10) | 0)
            words += [(d >> 16) & 0xFFFF, d & 0xFFFF, code << 10]
        prev = s
    words.append(0)
    return struct.pack("<%dH" % len(words), *words)


def write_sums(folder, sums_name, names):
    lines = [f"{od.sha256_file(Path(folder) / nm)}  {nm}" for nm in names]
    (Path(folder) / sums_name).write_text("\n".join(lines) + "\n",
                                          encoding="utf-8")


def mk_ludb_record(root, n, marks=DEFAULT_MARKS):
    """One fake LUDB record: 12 leads of 5000 int16 samples, lead ii
    (index 1) counting 1000 + j % 100, all others constant 1000; the
    marks file has `marks`."""
    data = Path(root) / "data"
    data.mkdir(parents=True, exist_ok=True)
    arr = np.full((5000, 12), 1000, dtype=np.int64)
    arr[:, 1] = 1000 + np.arange(5000) % 100
    (data / f"{n}.dat").write_bytes(arr.astype("<i2").tobytes())
    lines = [f"{n} 12 500 5000"]
    for j, lead in enumerate(LEADS):
        init = int(arr[0, j])
        chk = int(arr[:, j].sum()) & 0xFFFF
        lines.append(f"{lead}.sig 16 1000(0)/mV 0 1024 {init} {chk} 0 "
                     f"{lead}")
    (data / f"{n}.hea").write_text("\n".join(lines) + "\n",
                                   encoding="utf-8")
    (data / f"{n}.ii").write_bytes(marks_bytes(marks))


def mk_ludb_folder(root, skip=(), marks_of=None):
    """The 159 LUDB_NEW records with hashes; `skip` records are not
    written (a refusal), `marks_of` overrides the marks per number."""
    root = Path(root)
    (root / "data").mkdir(parents=True, exist_ok=True)
    names = []
    for n in qrs.LUDB_NEW:
        if n in skip:
            continue
        mk_ludb_record(root, n,
                       marks=(marks_of or {}).get(n, DEFAULT_MARKS))
        names += [f"data/{n}.hea", f"data/{n}.dat", f"data/{n}.ii"]
    write_sums(root, "SHA256SUMS.published", names)
    return root


def mk_noise_folder(root, n_samples=905 * 360 + 900 * 360):
    """A fake em noise folder: signal 0 alternates 0/1000, signal 1 is
    constant 500, format 212, with SHA256SUMS.txt."""
    root = Path(root)
    root.mkdir(parents=True, exist_ok=True)
    idx = np.arange(n_samples)
    s0 = np.where(idx % 2 == 0, 0, 1000).astype(np.int64)
    s1 = np.full(n_samples, 500, dtype=np.int64)
    b0 = (s0 & 0xFF).astype(np.uint8)
    b1 = (((s0 >> 8) & 0x0F) | (((s1 >> 8) & 0x0F) << 4)).astype(np.uint8)
    b2 = (s1 & 0xFF).astype(np.uint8)
    dat = np.empty((n_samples, 3), dtype=np.uint8)
    dat[:, 0], dat[:, 1], dat[:, 2] = b0, b1, b2
    (root / "em.dat").write_bytes(dat.tobytes())
    chk0 = int(s0.sum()) & 0xFFFF
    chk1 = int(s1.sum()) & 0xFFFF
    hea = (f"em 2 360 {n_samples}\n"
           f"em.dat 212 0 12 0 0 {chk0} 0 MLII\n"
           f"em.dat 212 0 12 0 500 {chk1} 0 MLII\n")
    (root / "em.hea").write_text(hea, encoding="utf-8")
    write_sums(root, "SHA256SUMS.txt", ["em.hea", "em.dat"])
    return s0


def mk_mit_root(root, ids, beats=((1080, 1), (1800, 5)),
                runs=((1500, 1500), (2500, 2500)), samples=(1500, 2500)):
    """prepared/, classes/ and events.csv for `ids`, one ACCEPTED window
    each at start 0; ecg/ is left to the caller."""
    root = Path(root)
    for sub in ("prepared", "classes"):
        (root / sub).mkdir(parents=True, exist_ok=True)
    lines = ["id,index,start_ns,result"]
    lines += [f"{rid},0,0,ACCEPTED" for rid in ids]
    (root / "prepared" / "windows.csv").write_text("\n".join(lines) + "\n")
    for rid in ids:
        (root / "classes" / f"{rid}.cls").write_bytes(cls_row(runs))
    lines = ["id,window,sample"]
    lines += [f"{rid},0,{s}" for rid in ids for s in samples]
    (root / "events.csv").write_text("\n".join(lines) + "\n")
    return root


# --- export -------------------------------------------------------------------

class TestExport(unittest.TestCase):
    def test_noise_offsets(self):
        offs = qrs.noise_offsets(159)
        self.assertEqual(len(offs), 159)
        self.assertEqual(offs[0], 0)          # i = 0
        self.assertEqual(offs[158], 445000)   # i = 158
        self.assertTrue(all(b >= a for a, b in zip(offs, offs[1:])))
        self.assertEqual(offs[158] + 5000, 450000)

    def test_mark_range_at_the_edge(self):
        ecg = np.arange(5000, dtype=np.float64)
        # mark 24: range -1..49 is not inside 0..4999 -> refusal
        with self.assertRaises(VerificationError):
            qrs.mark_amplitude(ecg, [(24, 1)])
        # mark 25: range 0..50 is inside; max - min = 50
        self.assertEqual(qrs.mark_amplitude(ecg, [(25, 1)]), 50.0)
        with self.assertRaises(VerificationError):
            qrs.mark_amplitude(ecg, [(4975, 1)])   # 4975 + 25 = 5000
        self.assertEqual(qrs.mark_amplitude(ecg, [(4974, 1)]), 50.0)
        # other codes are not QRS marks
        with self.assertRaises(VerificationError):
            qrs.mark_amplitude(ecg, [(2500, 24)])

    def test_export_end_to_end_with_noise(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            mk_ludb_folder(d / "ludb")
            s0 = mk_noise_folder(d / "noise")
            resampled = (np.arange(450000) % 1001 - 500).astype(np.float64)
            out = d / "out"
            with mock.patch.object(od, "resample_windowed_sinc",
                                   return_value=(resampled, 0)):
                rc = qrs.main(["export", "--ludb", str(d / "ludb"),
                               "--noise-dir", str(d / "noise"),
                               "--out", str(out)])
            self.assertEqual(rc, 0)
            # manifest: the 159 ids, ascending, "ludbN 500 5000"
            man = (out / "manifest.txt").read_text().splitlines()
            self.assertEqual(len(man), 159)
            self.assertEqual(man[0], f"ludb{qrs.LUDB_NEW[0]} 500 5000")
            self.assertEqual(man[-1], f"ludb{qrs.LUDB_NEW[-1]} 500 5000")
            # gain and offset for i = 0 and i = 158, by hand:
            # rms of the alternating 0/1000 segment is 500 counts; the
            # amplitude is the trimmed mean over one mark window.
            seg = s0[905 * 360: 905 * 360 + 900 * 360].astype(np.float64)
            rms = noise_mix.noise_rms(seg)
            self.assertEqual(rms, 500.0)
            arr = np.full((5000, 12), 1000, dtype=np.int64)
            arr[:, 1] = 1000 + np.arange(5000) % 100
            ecg = arr[:, 1].astype(np.float64) / 1000.0
            amp = qrs.mark_amplitude(ecg, [(1250, 1)])
            gain = noise_mix.gain_for(amp, rms, 12.0)
            offs = qrs.noise_offsets(159)
            for i, n in ((0, qrs.LUDB_NEW[0]), (158, qrs.LUDB_NEW[-1])):
                a = offs[i]
                piece = resampled[a:a + 5000]
                piece = piece - piece.mean()
                want = ecg + gain * piece
                got = np.fromfile(out / f"ludb{n}.f64", dtype="<f8")
                self.assertEqual(got.size, 5000)
                self.assertTrue(np.array_equal(got, want))
            # mix.csv: header, 159 rows, offset column 0 and 445000
            rows = (out / "mix.csv").read_text().splitlines()
            self.assertEqual(rows[0], "id,i,offset,amplitude_mv,gain")
            self.assertEqual(len(rows), 160)
            self.assertEqual(rows[1].split(",")[:3],
                             [f"ludb{qrs.LUDB_NEW[0]}", "0", "0"])
            self.assertEqual(rows[159].split(",")[:3],
                             [f"ludb{qrs.LUDB_NEW[-1]}", "158", "445000"])
            self.assertIn(repr(amp), rows[1])
            self.assertIn(repr(gain), rows[1])

    def test_export_refusals(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            mk_ludb_folder(d / "ludb", skip=(8,))  # one record missing
            out = d / "out"
            rc = qrs.main(["export", "--ludb", str(d / "ludb"),
                           "--out", str(out)])
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())
            # a record whose only QRS mark lies at the edge: no output
            mk_ludb_folder(d / "ludb2")
            bad = d / "ludb2" / "data" / f"{qrs.LUDB_NEW[0]}.ii"
            bad.write_bytes(marks_bytes([(10, 39), (20, 1), (30, 40)]))
            write_sums(d / "ludb2", "SHA256SUMS.published",
                       sorted(f"data/{p.name}"
                              for p in (d / "ludb2" / "data").iterdir()))
            mk_noise_folder(d / "noise2")
            out2 = d / "out2"
            with mock.patch.object(
                    od, "resample_windowed_sinc",
                    return_value=((np.arange(450000) % 7 - 3)
                                  .astype(np.float64), 0)):
                rc = qrs.main(["export", "--ludb", str(d / "ludb2"),
                               "--noise-dir", str(d / "noise2"),
                               "--out", str(out2)])
            self.assertEqual(rc, 2)
            self.assertFalse(out2.exists())
            # a wrong resample size: refusal
            mk_ludb_folder(d / "ludb3")
            mk_noise_folder(d / "noise3")
            out3 = d / "out3"
            with mock.patch.object(
                    od, "resample_windowed_sinc",
                    return_value=(np.zeros(10, dtype=np.float64), 0)):
                rc = qrs.main(["export", "--ludb", str(d / "ludb3"),
                               "--noise-dir", str(d / "noise3"),
                               "--out", str(out3)])
            self.assertEqual(rc, 2)
            self.assertFalse(out3.exists())

    def test_export_plain(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            mk_ludb_folder(d / "ludb")
            out = d / "out"
            rc = qrs.main(["export", "--ludb", str(d / "ludb"),
                           "--out", str(out)])
            self.assertEqual(rc, 0)
            self.assertFalse((out / "mix.csv").exists())
            x = np.fromfile(out / f"ludb{qrs.LUDB_NEW[0]}.f64",
                            dtype="<f8")
            arr = np.full((5000, 12), 1000, dtype=np.int64)
            arr[:, 1] = 1000 + np.arange(5000) % 100
            self.assertTrue(np.array_equal(x, arr[:, 1] / 1000.0))


# --- score extras ----------------------------------------------------------------

def extras(beats, events_ns, rng):
    """record_extras on one accepted window at start 0, empty .cls."""
    rows = [(0, 0, "ACCEPTED")]
    det = {0: [t // 2_000_000 for t in events_ns]}
    cls = bytes(5000)
    beats = sorted(beats, key=lambda b: b[0])
    stats = qs.score_record("x", rows, det, cls, beats, rng_ns=rng)
    return qrs.record_extras(rows, det, cls, beats, rng, stats)


class TestExtras(unittest.TestCase):
    def test_over50_exactly_50ms(self):
        # Beat 3.0 s; event 50 ms away is matched at 150 ms but is NOT
        # over 50,000,000 ns (strict); 52 ms is over.
        e = extras([(3_000_000_000, "N")], [3_050_000_000], None)
        o50 = qrs.over50_dict(e["detector"]["over50_errors"])
        self.assertEqual(o50, {"n": 1, "over": 0, "share": 0.0})
        e = extras([(3_000_000_000, "N")], [3_052_000_000], None)
        o50 = qrs.over50_dict(e["detector"]["over50_errors"])
        self.assertEqual(o50, {"n": 1, "over": 1, "share": 1.0})

    def test_wide_exactly_120ms(self):
        # on 2.94 s, off 3.06 s: off - on = 120 ms exactly -> wide.
        e = extras([(3_000_000_000, "N", 2_940_000_000, 3_060_000_000)],
                   [3_000_000_000], (0, 10_000_000_000))
        self.assertEqual(e["detector"]["wide_beats"], 1)
        self.assertEqual(e["detector"]["wide_errors"], [0])

    def test_wide_118ms(self):
        # off - on = 118 ms -> not wide, counted nowhere.
        e = extras([(3_000_000_000, "N", 2_942_000_000, 3_060_000_000)],
                   [3_000_000_000], (0, 10_000_000_000))
        self.assertEqual(e["detector"]["wide_beats"], 0)
        self.assertEqual(e["detector"]["wide_errors"], [])

    def test_wide_beat_not_found(self):
        # The wide beat is owned and scored but no event near it: it is
        # counted in beats, not in the errors.
        e = extras([(3_000_000_000, "N", 2_940_000_000, 3_060_000_000)],
                   [4_000_000_000], (0, 10_000_000_000))
        self.assertEqual(e["detector"]["wide_beats"], 1)
        self.assertEqual(e["detector"]["wide_errors"], [])

    def test_wide_matched_beside_a_narrow_one(self):
        # Wide beat at 3.0 s and narrow beat at 3.3 s; both events.
        beats = [(3_000_000_000, "N", 2_940_000_000, 3_060_000_000),
                 (3_300_000_000, "N", None, None)]
        e = extras(beats, [3_000_000_000, 3_300_000_000],
                   (0, 10_000_000_000))
        self.assertEqual(e["detector"]["wide_beats"], 1)
        self.assertEqual(e["detector"]["wide_errors"], [0])
        # One bracket missing -> not wide.
        e = extras([(3_000_000_000, "N", 2_940_000_000, None)],
                   [3_000_000_000], (0, 10_000_000_000))
        self.assertEqual(e["detector"]["wide_beats"], 0)


# --- score inputs ----------------------------------------------------------------

class TestInputs(unittest.TestCase):
    def test_mixed_inputs_shift(self):
        # Offset 300 s = 108000 samples: file beat 109000 -> record
        # sample 1000 -> 2_777_777_777 ns; 111600 -> 10 s dropped; 500
        # dropped.
        with tempfile.TemporaryDirectory() as d:
            entries = [{"id": f"{n}_em_p12", "record": str(n),
                        "noise": "em", "snr_db": 12.0, "offset_s": 300.0}
                       for n in qrs.DEV]
            (Path(d) / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            fake = {109000: "N", 111600: "V", 500: "N"}
            with mock.patch.object(
                    qs, "mitbih_beats",
                    side_effect=lambda ecg_dir, n: [(s, fake[s])
                                                    for s in sorted(fake)]):
                beats, offsets, rec_by_id = qrs.mixed_inputs(
                    None, d, "em_p12", qrs.DEV)
            self.assertEqual(offsets[f"{qrs.DEV[0]}_em_p12"], 108000)
            out = qs.heldout_beats(beats[f"{qrs.DEV[0]}_em_p12"],
                                   108000, 10_000_000_000)
        self.assertEqual(out, [(2_777_777_777, "N")])

    def test_wrong_record_sets_refused(self):
        # 21 of the 22 development records in the manifest.
        with tempfile.TemporaryDirectory() as d:
            entries = [{"id": f"{n}_em_p12", "record": str(n),
                        "offset_s": 0.0} for n in qrs.DEV[:-1]]
            (Path(d) / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            with self.assertRaises(VerificationError):
                qrs.mixed_inputs(None, d, "em_p12", qrs.DEV)
        # One eval record missing.
        with tempfile.TemporaryDirectory() as d:
            entries = [{"id": f"{n}_em_p12", "record": str(n),
                        "offset_s": 0.0} for n in qrs.EVAL[:-1]]
            (Path(d) / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            with self.assertRaises(VerificationError):
                qrs.mixed_inputs(None, d, "em_p12", qrs.EVAL)


# --- score end to end -------------------------------------------------------------

class TestScoreEndToEnd(unittest.TestCase):
    def test_dev_unmixed(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ids = [f"mitbih{n}" for n in vs.ALL_NUMS]
            mk_mit_root(d, ids)
            (d / "ecg").mkdir()
            for n in vs.ALL_NUMS:
                (d / "ecg" / f"{n}.atr").write_bytes(
                    atr_bytes([(1080, 1), (1800, 5)]))
            out = d / "score.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = qrs.main(["score", "--set", "dev",
                               "--prepared", str(d / "prepared"),
                               "--classes", str(d / "classes"),
                               "--events", str(d / "events.csv"),
                               "--ecg-dir", str(d / "ecg"),
                               "--out", str(out)])
            self.assertEqual(rc, 0)
            rep = json.loads(out.read_text())
            det = rep["pools"]["all"]["detector"]
            # 22 records x (N at 3 s, V at 5 s), all found, no error.
            self.assertEqual(det["beats"], {"N": 22, "V": 22})
            self.assertEqual(sum(det["found"].values()), 44)
            self.assertEqual(det["over50"],
                             {"n": 44, "over": 0, "share": 0.0})
            self.assertNotIn("wide", det)
            self.assertEqual(rep["suffix"], None)
            self.assertEqual(len(rep["per_record"]), len(vs.ALL_NUMS))

    def test_dev_mixed_shift(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ids = [f"{n}_em_p12" for n in vs.ALL_NUMS]
            # Beats on the original record timeline: 109000 -> record
            # sample 1000 -> 2_777_777_777 ns after the 300 s shift;
            # 111600 -> 10 s, dropped. Event sample 1389 = 2_778_000_000
            # ns, 222223 ns away: matched, not over 50 ms.
            mk_mit_root(d, ids, runs=((1389, 1389),), samples=(1389,))
            entries = [{"id": rid, "record": rid.split("_")[0],
                        "noise": "em", "snr_db": 12.0, "offset_s": 300.0}
                       for rid in ids]
            (d / "mix").mkdir()
            (d / "mix" / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            out = d / "score.json"
            with mock.patch.object(
                    qs, "mitbih_beats",
                    side_effect=lambda ecg_dir, n: [(109000, "N"),
                                                    (111600, "V")]):
                rc = qrs.main(["score", "--set", "dev",
                               "--prepared", str(d / "prepared"),
                               "--classes", str(d / "classes"),
                               "--events", str(d / "events.csv"),
                               "--ecg-dir", str(d / "ecg"),
                               "--mix", str(d / "mix"),
                               "--suffix", "em_p12",
                               "--out", str(out)])
            self.assertEqual(rc, 0)
            rep = json.loads(out.read_text())
            det = rep["pools"]["all"]["detector"]
            self.assertEqual(det["beats"], {"N": 22})
            self.assertEqual(sum(det["found"].values()), 22)
            self.assertEqual(det["over50"]["over"], 0)
            self.assertEqual(rep["suffix"], "em_p12")

    def test_ludb(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            mk_ludb_folder(d / "ludb")
            ids = [f"ludb{n}" for n in qrs.LUDB_NEW]
            mk_mit_root(d, ids, runs=((2500, 2500),), samples=(1250,))
            out = d / "score.json"
            rc = qrs.main(["score", "--set", "ludb",
                           "--prepared", str(d / "prepared"),
                           "--classes", str(d / "classes"),
                           "--events", str(d / "events.csv"),
                           "--ludb", str(d / "ludb"),
                           "--out", str(out)])
            self.assertEqual(rc, 0)
            rep = json.loads(out.read_text())
            # The single beat of each record is 2.5 s, wide (2.4..2.6 s),
            # found exactly. main = 159 - 5 paced; paced = 5;
            # extrasystole = EXTRA without PACED = 6 records.
            main = rep["pools"]["main"]["detector"]
            self.assertEqual(main["beats"], {"N": 154})
            self.assertEqual(sum(main["found"].values()), 154)
            self.assertEqual(rep["pools"]["paced"]["detector"]["beats"],
                             {"N": 5})
            self.assertEqual(rep["pools"]["extrasystole"]["detector"]["beats"],
                             {"N": 6})
            wide = main["wide"]
            self.assertEqual(wide["beats"], 154)
            self.assertEqual(wide["n"], 154)
            self.assertEqual(wide["p95_abs_ms"], 0.0)
            self.assertEqual(main["over50"],
                             {"n": 154, "over": 0, "share": 0.0})

    def test_wrong_record_set_refused_per_set(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            # dev: windows.csv with 21 of the 22 ids.
            ids = [f"mitbih{n}" for n in vs.ALL_NUMS]
            mk_mit_root(d, ids[:-1])
            (d / "ecg").mkdir()
            for n in vs.ALL_NUMS:
                (d / "ecg" / f"{n}.atr").write_bytes(
                    atr_bytes([(1080, 1)]))
            out = d / "a.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = qrs.main(["score", "--set", "dev",
                               "--prepared", str(d / "prepared"),
                               "--classes", str(d / "classes"),
                               "--events", str(d / "events.csv"),
                               "--ecg-dir", str(d / "ecg"),
                               "--out", str(out)])
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())
            # dev with --mix: the manifest lacks one record.
            (d / "mix").mkdir()
            entries = [{"id": f"{n}_em_p12", "record": str(n),
                        "offset_s": 0.0} for n in vs.ALL_NUMS[:-1]]
            (d / "mix" / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            rc = qrs.main(["score", "--set", "dev",
                           "--prepared", str(d / "prepared"),
                           "--classes", str(d / "classes"),
                           "--events", str(d / "events.csv"),
                           "--ecg-dir", str(d / "ecg"),
                           "--mix", str(d / "mix"),
                           "--suffix", "em_p12",
                           "--out", str(d / "b.json")])
            self.assertEqual(rc, 2)
            self.assertFalse((d / "b.json").exists())
            # eval: the manifest lacks one held-out record.
            entries = [{"id": f"{n}_em_p12", "record": str(n),
                        "offset_s": 0.0} for n in qrs.EVAL[:-1]]
            (d / "mix2").mkdir()
            (d / "mix2" / "manifest.json").write_text(
                json.dumps({"entries": entries}))
            rc = qrs.main(["score", "--set", "eval",
                           "--prepared", str(d / "prepared"),
                           "--classes", str(d / "classes"),
                           "--events", str(d / "events.csv"),
                           "--ecg-dir", str(d / "ecg"),
                           "--mix", str(d / "mix2"),
                           "--suffix", "em_p12",
                           "--out", str(d / "c.json")])
            self.assertEqual(rc, 2)
            self.assertFalse((d / "c.json").exists())
            # ludb: one LUDB record file is missing.
            mk_ludb_folder(d / "ludb", skip=(8,))
            ids = [f"ludb{n}" for n in qrs.LUDB_NEW]
            mk_mit_root(d / "prep2", ids, runs=((2500, 2500),),
                        samples=(1250,))
            rc = qrs.main(["score", "--set", "ludb",
                           "--prepared", str(d / "prep2" / "prepared"),
                           "--classes", str(d / "prep2" / "classes"),
                           "--events", str(d / "prep2" / "events.csv"),
                           "--ludb", str(d / "ludb"),
                           "--out", str(d / "d.json")])
            self.assertEqual(rc, 2)
            self.assertFalse((d / "d.json").exists())


# --- choose -------------------------------------------------------------------------

def mk_choose_rep(sens=0.99, v=0.99, false=10, hours=2.0,
                  n_p95=None, v_p95=10.0, v_beats=25, nums=(101, 106)):
    n_p95 = {n: 5.0 for n in nums} if n_p95 is None else n_p95
    per = {}
    for n in nums:
        per[f"mitbih{n}"] = {
            "record": n,
            "methods": {"detector": {
                "tol150": {"beats": {"N": 30, "V": v_beats},
                           "found": {"N": 30, "V": v_beats},
                           "events": 60, "right": 60},
                "localization": {"all": {"p95_abs_ns": 6.0e6},
                                 "N": {"p95_abs_ns": n_p95[n] * 1e6},
                                 "V": {"p95_abs_ns": v_p95 * 1e6}}}}}
    return {"pools": {"all": {"detector": {
                "sensitivity": {"all": sens, "V": v},
                "false": false, "hours": hours}}},
        "per_record": per}


def write_json(d, name, rep):
    (Path(d) / name).write_text(json.dumps(rep))


def base_choose_dir(d, rej=False):
    """A full candidate table; the default values choose N1 and T0
    (T0 = 12.0 is the FIRST entry within 2 ms of the best 10.0)."""
    d = Path(d)
    for k in range(7):
        false = {0: 10, 1: 5.02, 2: 5.0}.get(k, 100)
        write_json(d, f"a_none_N{k}T0.json", mk_choose_rep(false=false))
        write_json(d, f"a_em_p12_N{k}T0.json", mk_choose_rep(false=false))
        write_json(d, f"a_em_p06_N{k}T0.json", mk_choose_rep(false=false))
    for k in range(5):
        v_p95 = {0: 12.0, 1: 10.0, 2: 12.0}.get(k, 11.0)
        write_json(d, f"a_none_N0T{k}.json", mk_choose_rep(v_p95=v_p95))
    return d


class TestChoose(unittest.TestCase):
    def test_rejection_1_percent_and_ties(self):
        with tempfile.TemporaryDirectory() as d:
            base_choose_dir(d)
            rows, chosen, best = qrs.choose_rejection(d)
            # N0 fph 5.0, N1 2.51, N2 2.5 (best), N3..N6 50.0.
            self.assertAlmostEqual(best, 2.5)
            # N1 (2.51) is within 1% of 2.5 and comes first in the table.
            self.assertEqual(chosen, 1)
            self.assertEqual(rows[0][1], 5.0)
            self.assertAlmostEqual(rows[1][1], 2.51)
            self.assertAlmostEqual(rows[2][1], 2.5)

    def test_time_2ms_tie(self):
        with tempfile.TemporaryDirectory() as d:
            base_choose_dir(d)
            rows, chosen, best = qrs.choose_time(d)
            # T0 12.0, T1 10.0 (best), T2 12.0, T3, T4 11.0. The FIRST
            # entry within 2 ms of the best wins: T0 12.0 is exactly
            # 2 ms above 10.0 and comes first, so T0 is chosen.
            self.assertEqual(best, 10.0)
            self.assertEqual(chosen, 0)
            self.assertEqual(rows[2][2], [])  # T2 allowed, within 2 ms
            # T0 = 12.1 is outside 2 ms of the best: T1 (10.0) wins.
            write_json(d, "a_none_N0T0.json", mk_choose_rep(v_p95=12.1))
            rows, chosen, best = qrs.choose_time(d)
            self.assertEqual(best, 10.0)
            self.assertEqual(chosen, 1)

    def test_candidate_broken_by_one_record_only(self):
        with tempfile.TemporaryDirectory() as d:
            base_choose_dir(d)
            # T1 grows the N P95 of record 106 by 7 ms: broken; T2 is
            # fine and is then chosen.
            write_json(d, "a_none_N0T1.json",
                       mk_choose_rep(n_p95={101: 5.0, 106: 12.0},
                                     v_p95=9.0))
            # T0 (the original) must stay outside 2 ms of the best so
            # that the broken candidate cannot hand it the win: T0 20.0,
            # best T3/T4 11.0, then T2 (12.0) is first within 2 ms.
            write_json(d, "a_none_N0T0.json",
                       mk_choose_rep(v_p95=20.0))
            rows, chosen, best = qrs.choose_time(d)
            self.assertIn("record 106", rows[1][2][0])  # by number
            self.assertEqual(best, 11.0)
            self.assertEqual(chosen, 2)

    def test_nothing_allowed_but_the_original(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            for k in range(7):
                write_json(d, f"a_none_N{k}T0.json",
                           mk_choose_rep(sens=0.99 if k == 0 else 0.90,
                                         false=10 if k == 0 else 1))
                write_json(d, f"a_em_p12_N{k}T0.json",
                           mk_choose_rep(sens=0.99 if k == 0 else 0.90,
                                         false=10 if k == 0 else 1))
                write_json(d, f"a_em_p06_N{k}T0.json",
                           mk_choose_rep(sens=0.99 if k == 0 else 0.90,
                                         false=10 if k == 0 else 1))
            for k in range(5):
                grow = {n: 5.0 for n in (101, 106)}
                if k:
                    grow[101] = 11.0  # grows by 6 ms > 5
                write_json(d, f"a_none_N0T{k}.json",
                           mk_choose_rep(n_p95=grow, v_p95=10.0))
            rows, chosen, _ = qrs.choose_rejection(d)
            self.assertEqual(chosen, 0)
            self.assertTrue(all(r[2] for r in rows[1:]))
            rows, chosen, _ = qrs.choose_time(d)
            self.assertEqual(chosen, 0)
            self.assertTrue(all(r[2] for r in rows[1:]))

    def test_end_to_end_through_main(self):
        with tempfile.TemporaryDirectory() as d:
            base_choose_dir(d)
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = qrs.main(["choose", "--dir", str(d)])
            self.assertEqual(rc, 0)
            text = buf.getvalue()
            self.assertIn("chosen rejection=N1", text)
            # The default table has T0 = 12.0, the FIRST entry within
            # 2 ms of the best 10.0, so T0 is chosen.
            self.assertIn("chosen time=T0", text)
            self.assertIn("a_none_N0T0.json: value=5.0 allowed", text)

    def test_score_json_feeds_choose(self):
        # A real score JSON (per-record localization keys in ns) fed
        # straight into choose. With the wrong key choose would see
        # None everywhere, so the value assertions below pin the key
        # names down.
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            ids = [f"mitbih{n}" for n in vs.ALL_NUMS]
            mk_mit_root(d, ids)
            (d / "ecg").mkdir()
            v_samples = list(range(2000, 2025))  # 25 V beats each
            for n in vs.ALL_NUMS:
                beats = [(1080, 1)] + [(s, 5) for s in v_samples]
                (d / "ecg" / f"{n}.atr").write_bytes(atr_bytes(beats))
            # Events on the 2 ms grid, the nearest sample of every beat.
            events = sorted({1500} | {
                int(round(vs.label_ns(s) / qs.SAMPLE_NS))
                for s in v_samples})
            (d / "events.csv").write_text(
                "id,window,sample\n"
                + "".join(f"{rid},0,{s}\n" for rid in ids for s in events))
            score = d / "score.json"
            with mock.patch.object(od, "verify_record_hashes"):
                rc = qrs.main(["score", "--set", "dev",
                               "--prepared", str(d / "prepared"),
                               "--classes", str(d / "classes"),
                               "--events", str(d / "events.csv"),
                               "--ecg-dir", str(d / "ecg"),
                               "--out", str(score)])
            self.assertEqual(rc, 0)
            rep = json.loads(score.read_text())
            loc = rep["per_record"][ids[0]]["methods"]["detector"] \
                ["localization"]
            self.assertIn("p95_abs_ns", loc["N"])
            self.assertIn("p95_abs_ns", loc["V"])
            cdir = d / "choose"
            cdir.mkdir()
            base = json.loads(score.read_text())
            grown = json.loads(score.read_text())
            for r in grown["per_record"].values():
                r["methods"]["detector"]["localization"]["N"] \
                    ["p95_abs_ns"] += 7_000_000.0  # grows by 7 ms
            for nm in ("a_none_N0T0.json", "a_em_p12_N0T0.json",
                       "a_em_p06_N0T0.json", "a_none_N1T0.json",
                       "a_em_p12_N1T0.json", "a_em_p06_N1T0.json"):
                write_json(cdir, nm, base)
            rows, chosen, _ = qrs.choose_rejection(cdir)
            # Every event matched: (0 + 0) / (hours + hours) = 0.0.
            self.assertEqual(rows[1][1], 0.0)
            self.assertEqual(rows[1][2], [])
            self.assertEqual(chosen, 0)  # same value: the first wins
            write_json(cdir, "a_none_N0T0.json", base)
            write_json(cdir, "a_none_N0T1.json", grown)
            for k in (2, 3, 4):
                write_json(cdir, f"a_none_N0T{k}.json", base)
            rows, chosen, best = qrs.choose_time(cdir)
            self.assertIsNotNone(rows[0][1])  # V p95 read from ns
            self.assertGreaterEqual(rows[0][1], 0.0)
            self.assertEqual(rows[2][2], [])
            self.assertEqual(rows[2][1], rows[0][1])
            self.assertTrue(any(str(vs.ALL_NUMS[0]) in b and "grows" in b
                                for b in rows[1][2]))


# --- limits ------------------------------------------------------------------------

def mk_lim_rec(num, v_beats=25, v_found=25, n_beats=30, n_found=30,
               events=100, right=99, med=0.0, v_p95=10.0, n_p95=5.0,
               all_p95=8.0, m_events=100, m_right=99):
    return {"record": num, "id": f"mitbih{num}",
            "methods": {
                "detector": {
                    "tol150": {"beats": {"N": n_beats, "V": v_beats},
                               "found": {"N": n_found, "V": v_found},
                               "events": events, "right": right},
                    "localization": {
                        "all": {"p95_abs_ns": all_p95 * 1e6},
                        "V": {"median_signed_ns": med * 1e6,
                              "p95_abs_ns": v_p95 * 1e6},
                        "N": {"p95_abs_ns": n_p95 * 1e6}}},
                "merged": {
                    "tol150": {"beats": {"N": n_beats, "V": v_beats},
                               "found": {"N": n_found, "V": v_found},
                               "events": m_events, "right": m_right},
                    "localization": {
                        "all": {"p95_abs_ns": 8.0e6},
                        "V": {"median_signed_ns": 0.0,
                              "p95_abs_ns": 10.0e6},
                        "N": {"p95_abs_ns": 5.0e6}}}}}


def mk_lim_pool(fph=1.0, mfph=2.0, sens=0.99, v=0.99, ppv=0.99,
                cov=0.99, covv=0.98, n_p95=5.0, v_p95=10.0, med=0.0,
                over_n=100, over=0, wide_beats=30, wide_p95=10.0):
    det = {"sensitivity": {"all": sens, "V": v}, "ppv": ppv,
           "false_per_hour": fph,
           "coverage": {"all": cov, "V": covv},
           "localization": {"all": {"p95_abs_ms": 8.0},
                            "V": {"median_signed_ms": med,
                                  "p95_abs_ms": v_p95},
                            "N": {"p95_abs_ms": n_p95}},
           "over50": {"n": over_n, "over": over,
                      "share": (over / over_n) if over_n else None},
           "wide": {"beats": wide_beats, "n": wide_beats,
                    "p95_abs_ms": wide_p95, "median_signed_ms": 0.0,
                    "max_abs_ms": 20.0}}
    mer = {"sensitivity": {"all": 0.99, "V": 0.99}, "ppv": 0.99,
           "false_per_hour": mfph}
    return det, mer


def base_limits_files(whash="h1"):
    """The 20 files where every limit passes: detector fph 1.0 against
    model 2.0, pooled sens 0.99, per-record V median 0 and P95 10 with
    25 counted V beats, N P95 5, C over50 share 0, wide 30 beats at
    P95 10."""
    files = {}
    for setname in qrs.SETS:
        pool_name = qrs.POOL_OF[setname]
        det, mer = mk_lim_pool()
        recs = {f"mitbih{n}": mk_lim_rec(n) for n in qrs.EVAL}
        for stage in qrs.STAGES:
            files[(setname, stage)] = {
                "set": "b" if setname.startswith("b") else "c",
                "suffix": None,
                "sha256": {"events": "e", "windows_csv": whash},
                "per_record": json.loads(json.dumps(recs)),
                "pools": {pool_name: {"detector": json.loads(
                    json.dumps(det)), "merged": json.loads(
                    json.dumps(mer))}}}
    return files


def run_limits(root, out, known="yes", repeat="yes", reviewer="yes",
               time_p95="5"):
    return qrs.main(["limits", "--dir", str(root),
                     "--time-p95-ms", time_p95,
                     "--known-hash-ok", known,
                     "--repeat-ok", repeat,
                     "--reviewer-ok", reviewer,
                     "--out", str(out)])


def failing_names(rep):
    return sorted(name for name, e in rep["limits"].items()
                  if not e["pass"])


class TestLimits(unittest.TestCase):
    def _run(self, d, files, **kw):
        for (setname, stage), rep in files.items():
            (Path(d) / f"{setname}_{stage}.json").write_text(
                json.dumps(rep))
        out = Path(d) / "limits.json"
        rc = run_limits(d, out, **kw)
        self.assertEqual(rc, 0)
        return json.loads(out.read_text())

    def test_base_all_pass(self):
        with tempfile.TemporaryDirectory() as d:
            rep = self._run(d, base_limits_files())
            self.assertEqual(failing_names(rep), [])
            self.assertTrue(rep["adopted_time"])
            self.assertTrue(rep["adopted_rejection"])

    def test_ta_record_208_at_11ms_over(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            f = files[("b_none", "time")]
            f["per_record"]["mitbih208"]["methods"]["detector"] \
                ["localization"]["V"]["p95_abs_ns"] = 61_000_000.0  # 11 over 50
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-a"])
            self.assertFalse(rep["adopted_time"])
            self.assertTrue(rep["adopted_rejection"])

    def test_ta_fewer_than_20_v_beats(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            f = files[("b_none", "time")]
            f["per_record"]["mitbih106"]["methods"]["detector"]["tol150"] \
                ["beats"]["V"] = 19
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-a"])

    def test_tb_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            f = files[("b_none", "time")]
            f["per_record"]["mitbih101"]["methods"]["detector"] \
                ["localization"]["N"]["p95_abs_ns"] = 26_000_000.0
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-b"])

    def test_tc_at_the_limit_passes_and_over_breaks(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("c", "time")]["pools"]["main"]["detector"]
            det["localization"]["all"]["p95_abs_ms"] = 25.0  # inclusive
            det["over50"] = {"n": 100, "over": 2, "share": 0.02}
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), [])
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("c", "time")]["pools"]["main"]["detector"]
            det["over50"] = {"n": 100, "over": 3, "share": 0.03}
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-c"])

    def test_td_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("c", "time")]["pools"]["main"]["detector"]
            det["wide"]["beats"] = 19
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-d"])

    def test_ma_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("b_em_p12", "rej")]["pools"]["all"]["detector"]
            det["false_per_hour"] = 3.0  # above the model's 2.0
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["M-a"])
            self.assertFalse(rep["adopted_rejection"])
            self.assertTrue(rep["adopted_time"])

    def test_mb_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            f = files[("b_em_p12", "rej")]
            f["per_record"]["mitbih101"]["methods"]["detector"] \
                ["tol150"]["right"] = 89  # PPV 0.89 < 0.90
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["M-b"])

    def test_mc_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("d", "rej")]["pools"]["main"]["detector"]
            det["false_per_hour"] = 3.0
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["M-c"])

    def test_ga_breaks_only_it_and_at_the_limit_passes(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("b_none", "rej")]["pools"]["all"]["detector"]
            det["sensitivity"]["all"] = 0.988  # falls 0.002 > 0.001
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["G-a rej"])
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("b_none", "time")]["pools"]["all"]["detector"]
            det["sensitivity"]["all"] = 0.989  # falls exactly 0.001
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), [])

    def test_gb_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("b_em_p12", "rej")]["pools"]["all"]["detector"]
            det["sensitivity"]["V"] = 0.969  # falls 0.021 > 0.02
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["G-b rej"])

    def test_gc_coverage_and_hash(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("b_none", "time")]["pools"]["all"]["detector"]
            det["coverage"]["all"] = 0.984  # falls 0.006 > 0.005
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["G-c time"])
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            files[("c", "both")]["sha256"]["windows_csv"] = "h2"
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["G-c rej", "G-c time"])

    def test_gd_breaks_only_it(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            det = files[("c", "time")]["pools"]["main"]["detector"]
            det["sensitivity"]["all"] = 0.979
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["G-d time"])

    def test_ge_flag(self):
        with tempfile.TemporaryDirectory() as d:
            rep = self._run(d, base_limits_files(), known="no")
            self.assertEqual(failing_names(rep), ["G-e rej", "G-e time"])
            self.assertFalse(rep["adopted_time"])
            self.assertFalse(rep["adopted_rejection"])

    def test_null_fails(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            f = files[("b_none", "time")]
            f["per_record"]["mitbih101"]["methods"]["detector"] \
                ["localization"]["N"]["p95_abs_ns"] = None
            rep = self._run(d, files)
            self.assertEqual(failing_names(rep), ["T-b"])

    def test_missing_file_refused(self):
        with tempfile.TemporaryDirectory() as d:
            files = base_limits_files()
            del files[("d", "orig")]
            for (setname, stage), rep in files.items():
                (Path(d) / f"{setname}_{stage}.json").write_text(
                    json.dumps(rep))
            out = Path(d) / "limits.json"
            rc = run_limits(d, out)
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()