#!/usr/bin/env python3
"""Stdlib unittest suite for noise_mix.py.

Everything runs on small synthetic folders in a temp dir: format 212
bytes, own headers and .atr bytes, 1210 s record / 1805 s noise. No record
data and no openecg package are needed.

Run:  python -m unittest test_noise_mix -v   (from tools/ecg-ai)
"""

import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

import noise_mix as nm
import openecg_desktop as od

REC_S = 1210
NOISE_S = 1805
REC_N = REC_S * nm.RATE            # 435600
NOISE_N = NOISE_S * nm.RATE        # 649800
BEATS_S = [305.0, 307.0, 309.0, 311.0, 313.0]
AMPLITUDE_MV = (1900 - 700) / 200.0  # 6.0 mV peak-to-peak


# ---------------------------------------------------------------------------
# Synthetic folder builders
# ---------------------------------------------------------------------------

def pack212_array(s0, s1):
    s0 = np.asarray(s0, dtype=np.int64)
    s1 = np.asarray(s1, dtype=np.int64)
    out = np.empty((s0.size, 3), dtype=np.uint8)
    out[:, 0] = s0 & 0xFF
    out[:, 1] = ((s0 >> 8) & 0x0F) | ((s1 >> 8) & 0x0F) << 4
    out[:, 2] = s1 & 0xFF
    return out.tobytes()


def atr_bytes(beats_s, rate=nm.RATE):
    """SKIP to the first beat, then beat words (code 1) with SKIP jumps."""
    words = []
    prev = None
    for b in beats_s:
        s = int(round(b * rate))
        if prev is None:
            words.append(59 << 10)
            words.append((s >> 16) & 0xFFFF)
            words.append(s & 0xFFFF)
        else:
            d = s - prev
            if d > 0:
                words.append(59 << 10)
                words.append((d >> 16) & 0xFFFF)
                words.append(d & 0xFFFF)
        words.append(1 << 10)  # beat at the current time (value 0)
        prev = s
    words.append(0)
    return b"".join(w.to_bytes(2, "little") for w in words)


def hea_text(name, sigs, gains, zero, bits, labels):
    lines = [f"{name} 2 360 {len(sigs[0])}"]
    for sig, gain, label in zip(sigs, gains, labels):
        first = int(sig[0])
        checksum = nm.wrapped_checksum(sig)
        lines.append(f"{name}.dat 212 {gain} {bits} {zero} "
                     f"{first} {checksum} 0 {label}")
    return "\n".join(lines) + "\n"


def write_sums(folder, names):
    import hashlib
    lines = []
    for name in names:
        digest = hashlib.sha256((folder / name).read_bytes()).hexdigest()
        lines.append(f"{digest}  {name}")
    (folder / "SHA256SUMS.txt").write_text("\n".join(lines) + "\n",
                                           encoding="utf-8")


def record_signals(mlii_index):
    """(sig0, sig1) counts: MLII carries spikes at BEATS_S."""
    mlii = np.full(REC_N, 1024, dtype=np.int64)
    for b in BEATS_S:
        i = int(b * nm.RATE)
        mlii[i] = 1900
        mlii[i + 5] = 700
    other = np.full(REC_N, 1024, dtype=np.int64)
    if mlii_index == 0:
        return mlii, other
    return other, mlii


def make_ecg_dir(folder, mlii_index=0):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    sig0, sig1 = record_signals(mlii_index)
    labels = ["MLII", "VCLK"] if mlii_index == 0 else ["VCLK", "MLII"]
    (folder / "100.dat").write_bytes(pack212_array(sig0, sig1))
    (folder / "100.hea").write_text(
        hea_text("100", (sig0, sig1), (200, 200), 1024, 11, labels),
        encoding="utf-8")
    (folder / "100.atr").write_bytes(atr_bytes(BEATS_S))
    write_sums(folder, ["100.dat", "100.hea", "100.atr"])
    return folder


def noise_signals():
    sig0 = ((np.arange(NOISE_N) * 137) % 2048).astype(np.int64)
    sig1 = np.full(NOISE_N, 1000, dtype=np.int64)
    return sig0, sig1


def make_noise_dir(folder):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    sig0, sig1 = noise_signals()
    (folder / "em.dat").write_bytes(pack212_array(sig0, sig1))
    (folder / "em.hea").write_text(
        hea_text("em", (sig0, sig1), (0, 0), 0, 12, ["RAW", "RAW"]),
        encoding="utf-8")
    write_sums(folder, ["em.dat", "em.hea"])
    return folder


def read_out_counts(path):
    data = np.fromfile(path, dtype="<i2")
    assert data.size % 2 == 0
    return data[0::2], data[1::2]


# ---------------------------------------------------------------------------
# Shared fixture folders
# ---------------------------------------------------------------------------

_TMP = tempfile.TemporaryDirectory()
_ECG = make_ecg_dir(Path(_TMP.name) / "ecg")
_NOISE = make_noise_dir(Path(_TMP.name) / "noise")
OUT_ROOT = Path(_TMP.name) / "out"


def tearDownModule():
    _TMP.cleanup()


# ---------------------------------------------------------------------------
# Pure functions
# ---------------------------------------------------------------------------

class TestPureFunctions(unittest.TestCase):
    def test_trimmed_mean_by_hand(self):
        # n = 20, floor(0.05 * 20) = 1 dropped at each end: mean of 2..19.
        self.assertAlmostEqual(nm.trimmed_mean(list(range(1, 21))), 10.5)
        # n = 5: floor(0.25) = 0 dropped, plain mean.
        self.assertAlmostEqual(nm.trimmed_mean([1.0, 2.0, 3.0, 4.0, 100.0]),
                               22.0)
        # n = 1.
        self.assertAlmostEqual(nm.trimmed_mean([3.5]), 3.5)

    def test_noise_rms_square_wave_with_offset(self):
        # Two full 1 s blocks of +/-1 with an offset of +5: each block has
        # mean 0 after removing its own mean, so RMS is exactly 1.
        block = np.array([1.0] * 180 + [-1.0] * 180) + 5.0
        noise = np.concatenate([block, block])
        self.assertAlmostEqual(nm.noise_rms(noise), 1.0)
        # A constant noise has zero RMS and is refused.
        with self.assertRaises(od.VerificationError):
            nm.noise_rms(np.full(2 * nm.RATE, 3.0))
        # Fewer than one full block is refused.
        with self.assertRaises(od.VerificationError):
            nm.noise_rms(np.ones(100))

    def test_gain_for_snr(self):
        g0 = nm.gain_for(4.0, 2.0, 0)
        # sqrt(16 / 8 / (4 * 1)) = sqrt(0.5).
        self.assertAlmostEqual(g0, 0.5 ** 0.5)
        # 6 dB less signal gives a gain 10^0.3 times larger.
        g6 = nm.gain_for(4.0, 2.0, -6)
        self.assertAlmostEqual(g6, g0 * 10.0 ** 0.3)

    def test_qrs_amplitude(self):
        seg = np.zeros(900 * nm.RATE)
        # One beat at relative sample 1800: peak 6 mV, dip -1 mV.
        seg[1800] = 6.0
        seg[1805] = -1.0
        amp = nm.qrs_amplitude(seg, [1800])
        self.assertAlmostEqual(amp, 7.0)
        # Beats whose [b-18, b+18] window is not fully inside are ignored;
        # the usable beat at 1800 still gives the amplitude.
        self.assertAlmostEqual(nm.qrs_amplitude(seg, [5, 1800]), 7.0)
        # No usable beat at all: refused.
        with self.assertRaises(od.VerificationError):
            nm.qrs_amplitude(seg, [5])
        with self.assertRaises(od.VerificationError):
            nm.qrs_amplitude(seg, [])

    def test_overflow_refused_never_clipped(self):
        with self.assertRaises(od.VerificationError):
            nm.mixed_counts(np.array([40.0]))
        with self.assertRaises(od.VerificationError):
            nm.mixed_counts(np.array([-40.0]))
        counts = nm.mixed_counts(np.array([32.767, -32.767]))
        self.assertEqual(counts.tolist(), [32767, -32767])


# ---------------------------------------------------------------------------
# Loading
# ---------------------------------------------------------------------------

class TestLoading(unittest.TestCase):
    def test_record_and_noise_load(self):
        rec = nm.load_record(_ECG, "100")
        sig0, sig1 = record_signals(0)
        np.testing.assert_array_equal(rec["mv"], (sig0 - 1024) / 200.0)
        self.assertEqual(rec["beats"], BEATS_S)
        noise = nm.load_noise(_NOISE, "em")
        sig0n, _ = noise_signals()
        np.testing.assert_array_equal(noise["counts"], sig0n)

    def test_mlii_as_signal_1_picks_the_right_signal(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = make_ecg_dir(Path(tmp) / "ecg", mlii_index=1)
            rec = nm.load_record(folder, "100")
            sig0, sig1 = record_signals(1)
            # The MLII signal is signal 1 here; its millivolts must be
            # used, not the other signal.
            np.testing.assert_array_equal(rec["mv"], (sig1 - 1024) / 200.0)

    def test_wrong_hash_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = make_ecg_dir(Path(tmp) / "ecg")
            sums = folder / "SHA256SUMS.txt"
            first_line = sums.read_text(encoding="utf-8").splitlines()[0]
            name = first_line.split("  ")[1]
            sums.write_text("0" * 64 + "  " + name + "\n", encoding="utf-8")
            with self.assertRaises(od.VerificationError):
                nm.load_record(folder, "100")

    def test_missing_mlii_refused(self):
        hea = ("100 2 360 6\n"
               "100.dat 212 200 11 1024 0 0 0 VCLK\n"
               "100.dat 212 200 11 1024 0 0 0 VCLK\n")
        with self.assertRaises(od.VerificationError):
            nm.parse_record_header(hea)
        # Two MLII signals are also refused.
        hea2 = ("100 2 360 6\n"
                "100.dat 212 200 11 1024 0 0 0 MLII\n"
                "100.dat 212 200 11 1024 0 0 0 MLII\n")
        with self.assertRaises(od.VerificationError):
            nm.parse_record_header(hea2)

    def test_level_tokens(self):
        self.assertEqual(nm.level_token(None), "none")
        self.assertEqual([nm.level_token(s) for s in
                          (24, 18, 12, 6, 0, -6)],
                         ["p24", "p18", "p12", "p06", "p00", "m06"])


# ---------------------------------------------------------------------------
# End-to-end mixing
# ---------------------------------------------------------------------------

class TestMixRun(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.out = OUT_ROOT / "dev"
        rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                      "--out", str(cls.out), "--records", "100",
                      "--noise", "em", "--part", "dev",
                      "--levels", "none,24"])
        assert rc == 0, "mix run failed"

    def test_none_counts_equal_5_times_count_minus_1024(self):
        first, second = read_out_counts(self.out / "100_none.dat")
        sig0, _ = record_signals(0)
        expected = 5 * (sig0 - 1024)
        np.testing.assert_array_equal(first, expected)
        # The second interleaved signal is a copy of the first.
        np.testing.assert_array_equal(second, first)

    def test_mixed_output_matches_gain_times_centered_noise(self):
        manifest = json.loads((self.out / "manifest.json").read_text())
        entry = next(e for e in manifest["entries"] if e["snr_db"] == 24.0)
        gain = entry["gain_mv_per_count"]
        seg_lo, seg_hi = nm.ECG_FROM_S * nm.RATE, \
            (nm.ECG_FROM_S + nm.SEGMENT_S) * nm.RATE
        noise0, _ = noise_signals()
        noise_seg = noise0[nm.NOISE_FROM_S["dev"] * nm.RATE:
                           nm.NOISE_FROM_S["dev"] * nm.RATE
                           + nm.SEGMENT_S * nm.RATE]
        centered = noise_seg - noise_seg.mean()
        sig0, _ = record_signals(0)
        ecg_mv = (sig0[seg_lo:seg_hi] - 1024) / 200.0
        first, _ = read_out_counts(self.out / "100_em_p24.dat")
        out_mv = first.astype(np.float64) / 1000.0
        diff = np.abs((out_mv - ecg_mv) - gain * centered)
        self.assertLessEqual(float(diff.max()), 0.001)
        # Amplitude and gain from the manifest are the expected values.
        self.assertAlmostEqual(entry["amplitude_mv"], AMPLITUDE_MV)
        rms = nm.noise_rms(noise_seg.astype(np.float64))
        self.assertAlmostEqual(entry["noise_rms_counts"], rms)
        self.assertAlmostEqual(gain, nm.gain_for(AMPLITUDE_MV, rms, 24))

    def test_header_first_value_and_checksum(self):
        hea = (self.out / "100_em_p24.hea").read_text(encoding="utf-8")
        lines = [ln for ln in hea.splitlines() if ln.strip()]
        first, second = read_out_counts(self.out / "100_em_p24.dat")
        n = first.size
        self.assertEqual(lines[0], f"100_em_p24 2 360 {n}")
        line = f"100_em_p24.dat 16 1000 16 0 {int(first[0])} " \
               f"{nm.wrapped_checksum(first)} 0 MLII"
        self.assertEqual(lines[1], line)
        self.assertEqual(lines[2], line)

    def test_manifest_and_sums(self):
        manifest = json.loads((self.out / "manifest.json").read_text())
        self.assertEqual(manifest["tool"], "noise_mix.py")
        self.assertEqual(manifest["disclaimer"], od.DISCLAIMER)
        self.assertEqual(manifest["part"], "dev")
        self.assertEqual(manifest["noise"], "em")
        self.assertEqual(manifest["constants"]["noise_from_s"], 0)
        self.assertEqual([e["id"] for e in manifest["entries"]],
                         ["100_none", "100_em_p24"])
        none_entry = manifest["entries"][0]
        self.assertIsNone(none_entry["snr_db"])
        self.assertEqual(none_entry["offset_s"], 0)
        self.assertIsNone(none_entry["gain_mv_per_count"])
        self.assertIn("100/100.dat", manifest["sha256_inputs"])
        self.assertIn("em/em.dat", manifest["sha256_inputs"])
        sums = od.parse_sha256sums(self.out / "SHA256SUMS.txt")
        for name in ("100_none.dat", "100_none.hea",
                     "100_em_p24.dat", "100_em_p24.hea"):
            self.assertIn(name, sums)
            self.assertEqual(sums[name], od.sha256_file(self.out / name))

    def test_dev_and_eval_take_different_noise(self):
        with tempfile.TemporaryDirectory() as tmp:
            out_eval = Path(tmp) / "eval"
            rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                          "--out", str(out_eval), "--records", "100",
                          "--noise", "em", "--part", "eval",
                          "--levels", "24"])
            self.assertEqual(rc, 0)
            dev_counts, _ = read_out_counts(self.out / "100_em_p24.dat")
            eval_counts, _ = read_out_counts(out_eval / "100_em_p24.dat")
            self.assertFalse(np.array_equal(dev_counts, eval_counts))
            manifest = json.loads((out_eval / "manifest.json").read_text())
            self.assertEqual(manifest["constants"]["noise_from_s"], 905)


class TestOverflowSkip(unittest.TestCase):
    # -60 dB gives a gain of about 3.6 mV per count, so the mixed output
    # is far beyond int16; the "none" level always fits.
    def test_one_level_overflow_is_skipped(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                              "--out", str(out), "--records", "100",
                              "--noise", "em", "--part", "dev",
                              "--levels", "none,-60"])
            self.assertEqual(rc, 0)
            manifest = json.loads((out / "manifest.json").read_text())
            self.assertEqual([e["id"] for e in manifest["entries"]], ["100_none"])
            self.assertEqual(manifest["missing"],
                             [{"id": "100_em_m60", "record": "100",
                               "noise": "em", "snr_db": -60.0}])
            self.assertTrue((out / "100_none.dat").is_file())
            self.assertTrue((out / "100_none.hea").is_file())
            self.assertFalse((out / "100_em_m60.dat").exists())
            self.assertFalse((out / "100_em_m60.hea").exists())
            sums = od.parse_sha256sums(out / "SHA256SUMS.txt")
            self.assertEqual(sorted(sums), ["100_none.dat", "100_none.hea"])
            # One line per missing id goes to stderr.
            self.assertIn("100_em_m60", err.getvalue())

    def test_every_cell_overflow_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                              "--out", str(out), "--records", "100",
                              "--noise", "em", "--part", "dev",
                              "--levels", "-60"])
            self.assertEqual(rc, 2)
            self.assertIn("100_em_m60", err.getvalue())
            self.assertFalse((out / "SHA256SUMS.txt").exists())
            self.assertFalse((out / "manifest.json").exists())
            self.assertEqual(list(out.glob("*.dat")), [])


class TestRefusals(unittest.TestCase):
    def test_existing_out_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            out.mkdir()
            rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                          "--out", str(out), "--records", "100",
                          "--noise", "em", "--part", "dev",
                          "--levels", "none"])
            self.assertEqual(rc, 2)
            # Nothing was written into the existing folder.
            self.assertEqual(list(out.iterdir()), [])

    def test_wrong_record_hash_refused_via_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = make_ecg_dir(Path(tmp) / "ecg")
            sums = folder / "SHA256SUMS.txt"
            text = sums.read_text(encoding="utf-8")
            head, _, tail = text.partition("  ")
            sums.write_text("0" * 64 + "  " + tail, encoding="utf-8")
            out = Path(tmp) / "out"
            rc = nm.main(["--ecg-dir", str(folder),
                          "--noise-dir", str(_NOISE), "--out", str(out),
                          "--records", "100", "--noise", "em",
                          "--part", "dev", "--levels", "none"])
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())

    def test_repeated_level_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            rc = nm.main(["--ecg-dir", str(_ECG), "--noise-dir", str(_NOISE),
                          "--out", str(out), "--records", "100",
                          "--noise", "em", "--part", "dev",
                          "--levels", "24,24"])
            self.assertEqual(rc, 2)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()