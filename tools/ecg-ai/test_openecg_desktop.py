#!/usr/bin/env python3
"""Stdlib unittest suite for openecg_desktop.py core logic.

These tests run WITHOUT the pinned model and WITHOUT the openecg package:
they cover the real header format, format 212 decoding, .atr decoding
(SKIP / AUX / rhythm / truncation), the resampler, window ownership with
absolute event times (fake core), the evaluated region, one-to-one
matching and fail-closed hash refusal.

Run:  python -m unittest test_openecg_desktop -v   (from tools/ecg-ai)
"""

import hashlib
import tempfile
import unittest
from pathlib import Path

import numpy as np

import openecg_desktop as od


# ---------------------------------------------------------------------------
# Format 212 helpers: bytes b0 b1 b2, signal 0 = b0 | (b1 & 0x0F) << 8,
# signal 1 = b2 | (b1 & 0xF0) << 4, both 12-bit two's complement.
# ---------------------------------------------------------------------------

def pack212(s0, s1):
    assert -2048 <= s0 <= 2047 and -2048 <= s1 <= 2047
    b0 = s0 & 0xFF
    b1 = ((s0 >> 8) & 0x0F) | (((s1 >> 8) & 0x0F) << 4)
    b2 = s1 & 0xFF
    return bytes((b0, b1, b2))


def atr_word(code, value=0):
    return (code << 10) | (value & 0x3FF)


def word_bytes(*words):
    return b"".join(w.to_bytes(2, "little") for w in words)


class TestFormat212(unittest.TestCase):
    def test_hand_written_bytes(self):
        # b0=0xAB b1=0xC9 b2=0x37:
        # signal 0 = 0xAB | (0x09 << 8) = 0x9AB = -1621 (12-bit signed)
        # signal 1 = 0x37 | (0xC0 << 4) = 0xC37 = -969  (12-bit signed)
        s0, s1 = od.decode_format212(b"\xAB\xC9\x37")
        self.assertEqual(s0[0], -1621.0)
        self.assertEqual(s1[0], -969.0)

    def test_decode_with_negative_values(self):
        pairs = [(0, 0), (-1, 2047), (2047, -2048), (-100, 100),
                 (-2048, -1), (123, -456)]
        data = b"".join(pack212(a, b) for a, b in pairs)
        s0, s1 = od.decode_format212(data)
        self.assertEqual(len(s0), len(pairs))
        for i, (a, b) in enumerate(pairs):
            self.assertEqual(s0[i], float(a))
            self.assertEqual(s1[i], float(b))

    def test_decode_rejects_bad_length(self):
        with self.assertRaises(od.VerificationError):
            od.decode_format212(b"\x00\x00\x00\x00")


class TestAnnotations(unittest.TestCase):
    def test_beat_and_rhythm_and_aux(self):
        # A beat (code 25) at sample 100; a rhythm mark (code 28, not a
        # beat) at 150 adds its value to the time; AUX with an odd byte
        # count (3, padded to 4 = 2 words) is skipped without time change;
        # NUM (60) and CHN (62) do not change the time.
        body = word_bytes(
            atr_word(25, 100),          # beat at 100
            atr_word(28, 50),           # rhythm mark at 150: NOT a beat
            atr_word(63, 3),            # AUX, 3 text bytes (padded: 2 words)
            0x0041, 0x0042,             # the AUX text
            atr_word(60, 7),            # NUM: no time change
            atr_word(62, 1),            # CHN: no time change
            atr_word(25, 100),          # beat at 250
            0,                          # end word
        )
        times = od.decode_annotations(body, 100)
        self.assertEqual(times, [100.0 / 100.0, 250.0 / 100.0])

    def test_skip_over_65535_samples(self):
        # SKIP (59): the next 4 bytes are a signed 32-bit interval,
        # high 16-bit word first: 1, 0xFFFF = (1 << 16) | 0xFFFF = 131071.
        body = word_bytes(
            atr_word(59, 5),            # value field is not used
            1, 0xFFFF,                  # +131071 samples
            atr_word(1, 0),             # beat at 131071
            0,
        )
        times = od.decode_annotations(body, 360)
        self.assertEqual(len(times), 1)
        self.assertAlmostEqual(times[0], 131071.0 / 360.0)

    def test_negative_skip(self):
        # -100 samples as signed 32-bit: 0xFFFF, 0xFF9C.
        body = word_bytes(
            atr_word(25, 1000),
            atr_word(59, 0),
            0xFFFF, 0xFF9C,             # -100
            atr_word(25, 0),            # beat at 900
            0,
        )
        times = od.decode_annotations(body, 100)
        self.assertEqual(len(times), 2)
        self.assertAlmostEqual(times[1], 900.0 / 100.0)

    def test_truncated_file_refused(self):
        # Missing end word.
        with self.assertRaises(od.VerificationError):
            od.decode_annotations(word_bytes(atr_word(25, 10)), 360)
        # SKIP data past the end.
        with self.assertRaises(od.VerificationError):
            od.decode_annotations(word_bytes(atr_word(59, 0), 1), 360)
        # AUX data past the end (value 3 needs 2 text words, only 1 here).
        with self.assertRaises(od.VerificationError):
            od.decode_annotations(word_bytes(atr_word(63, 3), 0x0041), 360)

    def test_all_beat_codes_and_non_beats(self):
        # 1..13, 25, 30, 34, 35, 38, 41 are beats; 14, 16, 28 are not.
        body = []
        t = 0
        for code in sorted(od.BEAT_CODES):
            body.append(atr_word(code, 10))
            t += 10
        for code in (14, 16, 28):
            body.append(atr_word(code, 10))
            t += 10
        body.append(0)
        times = od.decode_annotations(word_bytes(*body), 100)
        self.assertEqual(len(times), len(od.BEAT_CODES))


class TestResampler(unittest.TestCase):
    def test_output_length(self):
        x = np.zeros(3600)  # 10 s at 360 Hz
        out, _ = od.resample_windowed_sinc(x, 360, 500)
        self.assertEqual(len(out), 5000)  # round(3600 * 500/360)

    def test_dc_gain_exact_everywhere(self):
        # Unit DC gain: dividing by the weight sum gives DC error 0
        # EVERYWHERE, including the record edges.
        x = np.ones(3600)
        out, skipped = od.resample_windowed_sinc(x, 360, 500)
        self.assertEqual(skipped, 0)
        self.assertTrue(np.isfinite(out).all())
        self.assertLess(float(np.max(np.abs(out - 1.0))), 1e-9)

    def test_sine_timing_and_amplitude(self):
        fs_in, fs_out = 360, 500
        n_in = fs_in * 4
        n_out = int(round(n_in * fs_out / fs_in))
        start = 4 * fs_out // 10            # positive indices only
        stop = n_out - 4 * fs_out // 10
        grid = np.arange(start, stop)
        for f, amp in ((5.0, 0.7), (40.0, 0.5)):
            t = np.arange(n_in) / fs_in
            x = amp * np.sin(2.0 * np.pi * f * t)
            out, skipped = od.resample_windowed_sinc(x, fs_in, fs_out)
            self.assertEqual(skipped, 0)
            ref = amp * np.sin(2.0 * np.pi * f * grid / fs_out)
            err = float(np.max(np.abs(out[start:stop] - ref)))
            self.assertLess(err, 0.01 * amp,
                            f"sine {f} Hz max error {err} >= 1% of {amp}")

    def test_non_finite_input_only(self):
        x = np.ones(3600)
        x[1800] = np.nan
        out, skipped = od.resample_windowed_sinc(x, 360, 500)
        self.assertGreater(skipped, 0)
        # Exactly the outputs whose support contains the NaN sample are
        # NaN; everything else (including both record edges) is finite.
        nan_out = ~np.isfinite(out)
        self.assertEqual(int(nan_out.sum()), skipped)
        self.assertTrue(np.isfinite(out[0]))   # edge window is valid
        self.assertTrue(np.isfinite(out[-1]))
        self.assertTrue(np.all(np.abs(out[~nan_out] - 1.0) < 1e-9))


class FakeCore:
    """Fake codec_logits: marks rows whose input sample value is in
    self.beats with argmax == QRS, with valid logits sizes."""

    def __init__(self, beats):
        self.beats = set(beats)
        self.calls = 0

    def codec_logits(self, payload):
        self.calls += 1
        n = len(payload) // 8
        v = np.frombuffer(payload, dtype="<f8")
        frame = np.zeros((n, 4), dtype="<f4")
        for i in range(n):
            if int(v[i]) in self.beats:
                frame[i, 2] = 1.0
        beat = np.zeros((n, 6), dtype="<f4")
        beat[:, 0] = 1.0
        rhythm = np.zeros((n, 6), dtype="<f4")
        rhythm[:, 0] = 1.0
        return frame.tobytes(), beat.tobytes(), rhythm.tobytes()


class TestRunWindows(unittest.TestCase):
    N = 15000  # samples at 500 Hz -> windows at 0, 3000, 6000, 9000

    def test_absolute_times_across_windows_and_joins(self):
        # Sample values encode absolute indices, so the fake core can
        # mark beats at known ABSOLUTE sample positions. Beats sit in
        # different windows, one exactly on a 6 s join (5000 is in the
        # [4000, 7000) band of window 1; 7000 in [7000, 10000) of
        # window 2), and each must appear exactly once.
        resampled = np.arange(self.N, dtype=np.float64)
        core = FakeCore([3500, 5000, 7000, 10500])
        starts = od.window_starts(self.N)
        self.assertEqual(starts, [0, 3000, 6000, 9000])
        events, bands, latencies, _hash, skipped = od.run_windows(
            core, resampled, starts)
        self.assertEqual(skipped, 0)
        self.assertEqual(events, [7.0, 10.0, 14.0, 21.0])
        self.assertEqual(bands, [(1000, 4000), (4000, 7000),
                                 (7000, 10000), (10000, 13000)])
        # Warm-up excluded from timing; every evaluated window timed.
        self.assertEqual(len(latencies), 4)
        self.assertEqual(core.calls, 5)  # 1 warm-up + 4 timed

    def test_nan_window_has_no_band_and_cannot_cause_fn(self):
        # A NaN sample at 3500 is in window 0 (0 to 5000) AND in window 1
        # (3000 to 8000): both windows are skipped and produce no band,
        # and beats inside them are outside the evaluated region.
        resampled = np.arange(self.N, dtype=np.float64)
        resampled[3500] = np.nan
        core = FakeCore([3500, 5000, 7000, 10500])
        starts = od.window_starts(self.N)
        events, bands, latencies, _hash, skipped = od.run_windows(
            core, resampled, starts)
        self.assertEqual(skipped, 2)
        self.assertEqual(bands, [(7000, 10000), (10000, 13000)])
        # Neither 3500 nor 5000 is in an evaluated band; 7000 is.
        self.assertFalse(od.in_bands(3500 / 500.0, bands))
        self.assertFalse(od.in_bands(5000 / 500.0, bands))
        self.assertTrue(od.in_bands(7000 / 500.0, bands))
        self.assertEqual(events, [14.0, 21.0])

    def test_logits_size_and_finiteness_refused(self):
        # One full window: 5000 input samples -> 5000*16 / *24 / *24 bytes.
        signal = np.zeros(od.WIN_SAMPLES, dtype=np.float64)

        class BadSize:
            def codec_logits(self, p):
                n = len(p) // 8
                return (np.zeros(n * 4, "<f4").tobytes(),
                        np.zeros(n * 6, "<f4").tobytes(),
                        np.zeros(n * 6 - 4, "<f4").tobytes())

        with self.assertRaises(od.VerificationError):
            od.run_windows(BadSize(), signal, [0])

        class BadValue:
            def codec_logits(self, p):
                n = len(p) // 8
                f = np.zeros(n * 4, "<f4")
                f[0] = np.nan
                return (f.tobytes(),
                        np.zeros(n * 6, "<f4").tobytes(),
                        np.zeros(n * 6, "<f4").tobytes())

        with self.assertRaises(od.VerificationError):
            od.run_windows(BadValue(), signal, [0])


class TestWindowOwnership(unittest.TestCase):
    def test_bands_tile_without_gap_or_duplicate(self):
        # 60 s record at 500 Hz: 30000 samples.
        starts = od.window_starts(30000)
        self.assertEqual(starts[0], 0)
        self.assertEqual(starts[-1], 24000)
        self.assertEqual(len(starts), len(range(0, 25001, 3000)))
        bands = [od.detection_band(s) for s in starts]
        # No overlap and no gap between consecutive ownership bands.
        for (lo0, hi0), (lo1, hi1) in zip(bands, bands[1:]):
            self.assertEqual(hi0, lo1)
        # Coverage: bands start at 2 s and are contiguous.
        self.assertEqual(bands[0][0], int(od.KEEP_LO_S * 500))
        for lo, hi in bands:
            self.assertEqual(hi - lo,
                             int((od.KEEP_HI_S - od.KEEP_LO_S) * 500))
        # Every sample index in the covered range is owned exactly once.
        covered = np.zeros(30000, dtype=int)
        for lo, hi in bands:
            covered[max(lo, 0):min(hi, 30000)] += 1
        lo, hi = bands[0][0], bands[-1][1]
        self.assertTrue(np.all(covered[lo:hi] == 1))
        self.assertEqual(lo, 1000)
        self.assertEqual(hi, starts[-1] + 4000)

    def test_qrs_runs_to_centres(self):
        # The QRS class index is 2 (FRAME_CLASSES = other, P, QRS, T).
        self.assertEqual(od.QRS_CLASS_INDEX, 2)
        argmax = np.array([0, 2, 2, 0, 2, 0, 0, 2])
        times = od.qrs_event_times(argmax, fs=1000)
        # run [1,2] centre 1.5 -> 0.0015 s; run [4] centre 4 -> 0.004 s;
        # run [7] centre 7 -> 0.007 s.
        self.assertEqual(times, [1.5 / 1000, 4.0 / 1000, 7.0 / 1000])


class TestMatching(unittest.TestCase):
    def test_one_to_one_within_tolerance(self):
        det = [1.00, 1.05, 2.00]
        ref = [1.02, 2.20]
        tp, offsets = od.match_events(det, ref)
        # 1.00 or 1.05 matches 1.02 (one-to-one); 2.00 is 0.18 s from 2.20
        # -> outside the 150 ms tolerance.
        self.assertEqual(tp, 1)
        self.assertEqual(len(offsets), 1)
        self.assertLessEqual(abs(offsets[0]), 0.15)

    def test_counts_and_metrics(self):
        det = [1.00, 1.05, 3.00]
        ref = [1.02, 2.00]
        tp, offsets = od.match_events(det, ref)
        self.assertEqual(tp, 1)
        summary = od.summarise(tp, len(ref) - tp, len(det) - tp, offsets)
        self.assertEqual(summary["tp"], 1)
        self.assertEqual(summary["fn"], 1)
        self.assertEqual(summary["fp"], 2)
        self.assertAlmostEqual(summary["sensitivity"], 0.5)
        self.assertAlmostEqual(summary["ppv"], 1.0 / 3.0)

    def test_nearest_reference_wins(self):
        det = [1.00]
        ref = [0.90, 1.01]
        tp, offsets = od.match_events(det, ref)
        self.assertEqual(tp, 1)
        self.assertAlmostEqual(offsets[0], -0.01)

    def test_global_sort_beats_greedy_order(self):
        # Greedy nearest-in-detection-order pairs 1.00 with 1.02 first
        # (offset -0.02) and is then forced onto 0.90 for 1.03 (offset
        # +0.13). Global sorting accepts 1.03-1.02 (0.01) and 1.00-0.90
        # (0.10) instead, so the absolute offsets differ.
        det = [1.00, 1.03]
        ref = [0.90, 1.02]
        tp, offsets = od.match_events(det, ref)
        self.assertEqual(tp, 2)
        sorted_abs = sorted(abs(o) for o in offsets)
        self.assertAlmostEqual(sorted_abs[0], 0.01, places=9)
        self.assertAlmostEqual(sorted_abs[1], 0.10, places=9)


class TestHashRefusal(unittest.TestCase):
    def test_model_size_and_hash_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "model.oecq"
            bad.write_bytes(b"\x00" * 100)  # wrong size
            with self.assertRaises(od.VerificationError):
                od.verify_model_file(bad)

    def test_record_hash_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / "100.hea").write_bytes(b"x")
            (d / "100.dat").write_bytes(b"y" * 30)
            (d / "100.atr").write_bytes(b"z" * 2048 + b"\x00" * 10)
            wrong = "0" * 64
            sums = "\n".join(
                f"{hashlib.sha256((d / n).read_bytes()).hexdigest()}  {n}"
                for n in ("100.hea", "100.atr")
            )
            sums += f"\n{wrong}  100.dat"
            (d / "SHA256SUMS.txt").write_text(sums + "\n")
            with self.assertRaises(od.VerificationError):
                od.verify_record_hashes(d, "100")

    def test_missing_atr_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / "100.hea").write_bytes(b"x")
            (d / "100.dat").write_bytes(b"y")
            # No 100.atr on disk.
            sums = "\n".join(
                f"{hashlib.sha256((d / n).read_bytes()).hexdigest()}  {n}"
                for n in ("100.hea", "100.dat")
            )
            (d / "SHA256SUMS.txt").write_text(sums + "\n")
            with self.assertRaises(od.VerificationError):
                od.verify_record_hashes(d, "100")

    def test_missing_entry_in_sums_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / "100.hea").write_bytes(b"x")
            (d / "100.dat").write_bytes(b"y")
            (d / "100.atr").write_bytes(b"z")
            (d / "SHA256SUMS.txt").write_text("")
            with self.assertRaises(od.VerificationError):
                od.verify_record_hashes(d, "100")


class TestHeader(unittest.TestCase):
    # Real (reviewer-verified) format:
    # record line: name, signal count, rate, sample count.
    # signal line: file, format, gain, adc bits, adc zero, first value,
    #              checksum, block size, description.
    GOOD = (
        "100 2 360 650000\n"
        "100.dat 212 200 11 1024 995 -22131 0 MLII\n"
        "100.dat 212 200 11 1024 1059 48129 0 VCLK\n"
        "# two comment lines that must be ignored\n"
        "# second comment line\n"
    )

    def test_good_header(self):
        h = od.parse_mit_header(self.GOOD)
        self.assertEqual(h["rate"], 360)
        self.assertEqual(h["nsamples"], 650000)
        self.assertEqual(len(h["signals"]), 2)
        self.assertEqual(h["lead"]["label"], "MLII")
        self.assertEqual(h["lead"]["gain"], 200.0)
        self.assertEqual(h["lead"]["adc_zero"], 1024)
        self.assertEqual(h["lead"]["format"], 212)
        self.assertEqual(h["signals"][0]["format"], 212)
        self.assertEqual(h["signals"][1]["format"], 212)

    def test_bad_headers_refused(self):
        # Wrong signal count.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("100 2 360", "100 1 360", 1))
        # Wrong rate (record line).
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("2 360 650000",
                                                  "2 250 650000"))
        # Non-positive sample count.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("360 650000",
                                                  "360 0"))
        # Wrong format.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("212", "16", 1))
        # Wrong gain.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("212 200", "212 100", 1))
        # Wrong ADC zero.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(self.GOOD.replace("212 200 11 1024",
                                                  "212 200 11 0", 1))
        # MLII is not signal 0.
        with self.assertRaises(od.VerificationError):
            od.parse_mit_header(
                "100 2 360 650000\n"
                "100.dat 212 200 11 1024 995 -22131 0 VCLK\n"
                "100.dat 212 200 11 1024 1059 48129 0 MLII\n"
            )

    def test_decoded_signals_verified(self):
        small = (
            "100 2 360 6\n"
            "100.dat 212 200 11 1024 1 21 0 MLII\n"
            "100.dat 212 200 11 1024 3 4 0 VCLK\n"
        )
        header = od.parse_mit_header(small)
        sig0 = np.array([1, 2, 3, 4, 5, 6], dtype=np.float64)   # sum 21
        sig1 = np.array([3, 1, 0, 0, 0, 0], dtype=np.float64)   # sum 4
        od.verify_decoded_signals(sig0, sig1, header)  # must not raise
        # Wrong sample count.
        with self.assertRaises(od.VerificationError):
            od.verify_decoded_signals(sig0[:4], sig1, header)
        # Wrong first value.
        with self.assertRaises(od.VerificationError):
            od.verify_decoded_signals(sig0 + 1.0, sig1, header)
        # Wrong checksum (same first value, different sum: 5 != 4).
        with self.assertRaises(od.VerificationError):
            od.verify_decoded_signals(sig0, np.array(
                [3, 2, 0, 0, 0, 0], dtype=np.float64), header)


if __name__ == "__main__":
    unittest.main()