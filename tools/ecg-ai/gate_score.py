#!/usr/bin/env python3
"""ECG motion artifact gate: score the stored 10 s windows of a noise mix
against the annotated beats and report the new gate beside the previous
one, per docs/ecg-signal-quality.md.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Usage:
    python gate_score.py --mix DIR --dump DIR --ecg-dir DIR \
        --model FILE --out result.json [--jobs N]

--mix holds manifest.json (from noise_mix.py). For every manifest entry
--dump holds ID.csv (columns start_ns, result, range, lowest_span,
extreme_run_ns, baseline_span, noise_ratio, possibly more) and ID.all.f64
(5000 little-endian doubles per csv row whose range field is not empty,
in csv order). On any refusal the reason goes to stderr, the exit code
is 2 and NO output file is written. No pass or fail verdict is printed.

Dependencies: numpy and the Python standard library only; the pinned
openecg package is imported inside the model worker only.
"""

from __future__ import annotations

import argparse
import csv
import json
import multiprocessing
import sys
from pathlib import Path

import numpy as np

import openecg_desktop as od

WINDOW_SAMPLES = 5000              # 10 s at the 500 Hz codec input rate
OWNED_LO_S = 2.0
OWNED_HI_S = 8.0
REQUIRED_COLUMNS = ("start_ns", "result", "range", "lowest_span",
                    "extreme_run_ns", "baseline_span", "noise_ratio")

# The new check runs last, so the previous gate would have accepted a
# window with one of these reasons.
NEW_REASONS = ("MOTION",)


def new_accepted(result: str) -> bool:
    return result == "ACCEPTED"


def old_accepted(result: str) -> bool:
    return result == "ACCEPTED" or result in NEW_REASONS


def _real_model(payload: bytes):
    """The pinned model worker. openecg is imported inside this function
    only, so the tests run without it."""
    from openecg import _core
    return _core.codec_logits(payload)


# ---------------------------------------------------------------------------
# Matching and per-window scoring
# ---------------------------------------------------------------------------

def match_pairs(events, refs, tol_s: float = od.MATCH_TOL_S):
    """One-to-one matching with the same rule as od.match_events (all
    pairs within the tolerance sorted by distance then by indices; a pair
    is accepted if both members are unused), returning index pairs."""
    pairs = []
    for ei, e in enumerate(events):
        for ri, r in enumerate(refs):
            dt = abs(float(e) - float(r))
            if dt <= tol_s:
                pairs.append((dt, ei, ri))
    pairs.sort()
    used_e, used_r = set(), set()
    out = []
    for _dt, ei, ri in pairs:
        if ei in used_e or ri in used_r:
            continue
        used_e.add(ei)
        used_r.add(ri)
        out.append((ei, ri))
    return out


def window_scores(events, refs):
    """(tp, fn, fp) over the FULL window with ownership [2 s, 8 s).

    tp = matched references that are owned; fn = unmatched owned
    references; fp = unmatched owned events. A matched event is never an
    fp even if its reference is not owned.
    """
    def owned(t: float) -> bool:
        return OWNED_LO_S <= float(t) < OWNED_HI_S

    pairs = match_pairs(events, refs)
    matched_e = {ei for ei, _ri in pairs}
    matched_r = {ri for _ei, ri in pairs}
    tp = sum(1 for _ei, ri in pairs if owned(refs[ri]))
    fn = sum(1 for ri, r in enumerate(refs)
             if owned(r) and ri not in matched_r)
    fp = sum(1 for ei, e in enumerate(events)
             if owned(e) and ei not in matched_e)
    return tp, fn, fp


# ---------------------------------------------------------------------------
# Reading one dumped entry
# ---------------------------------------------------------------------------

def read_rows(csv_path: Path):
    with open(csv_path, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        cols = tuple(reader.fieldnames or ())
        missing = [c for c in REQUIRED_COLUMNS if c not in cols]
        if missing:
            raise od.VerificationError(
                f"{csv_path.name} is missing columns {missing}")
        return list(reader)


def score_entry(entry: dict, dump_dir, ecg_dir, model_fn) -> list:
    """Score every csv row of one manifest entry. Rows with an empty
    range field have no stored samples: their counts are null."""
    dump_dir = Path(dump_dir)
    ecg_dir = Path(ecg_dir)
    eid = entry["id"]
    csv_path = dump_dir / f"{eid}.csv"
    f64_path = dump_dir / f"{eid}.all.f64"
    if not csv_path.is_file():
        raise od.VerificationError(f"missing {csv_path}")
    if not f64_path.is_file():
        raise od.VerificationError(f"missing {f64_path}")
    rows = read_rows(csv_path)
    starts = []
    for row in rows:
        try:
            starts.append(int(row["start_ns"]))
        except ValueError as exc:
            raise od.VerificationError(
                f"{csv_path.name} has a bad start_ns: {row['start_ns']!r}"
            ) from exc
    if any(b <= a for a, b in zip(starts, starts[1:])):
        raise od.VerificationError(
            f"{csv_path.name}: start_ns is not strictly increasing")
    stored_idx = [i for i, row in enumerate(rows) if row["range"].strip()]
    expected_bytes = len(stored_idx) * WINDOW_SAMPLES * 8
    size = f64_path.stat().st_size
    if size != expected_bytes:
        raise od.VerificationError(
            f"{f64_path.name} size {size} != stored rows * 40000 bytes "
            f"({expected_bytes})")
    data = np.fromfile(f64_path, dtype="<f8")
    atr_path = Path(ecg_dir) / f"{entry['record']}.atr"
    if not atr_path.is_file():
        raise od.VerificationError(f"missing {atr_path}")
    beats = od.decode_annotations(atr_path.read_bytes(), 360)
    offset_s = float(entry["offset_s"])

    windows = []
    si = 0
    for row in rows:
        start_ns = int(row["start_ns"])
        if not row["range"].strip():
            if old_accepted(row["result"]):
                raise od.VerificationError(
                    f"{eid}: window at start_ns {start_ns} is accepted "
                    "but has no stored values")
            windows.append({"id": eid, "start_ns": start_ns,
                            "result": row["result"],
                            "tp": None, "fn": None, "fp": None,
                            "events": None})
            continue
        x = data[si * WINDOW_SAMPLES:(si + 1) * WINDOW_SAMPLES]
        si += 1
        if x.size != WINDOW_SAMPLES or not np.isfinite(x).all():
            raise od.VerificationError(
                f"{eid}: window at start_ns {start_ns} has missing or "
                "non-finite samples")
        logits = model_fn(np.ascontiguousarray(x, dtype="<f8").tobytes())
        frame = od.decode_logits(*logits, WINDOW_SAMPLES)
        events = od.qrs_event_times(frame.argmax(axis=1))
        start_s = start_ns / 1e9
        refs = [t - offset_s - start_s for t in beats]
        tp, fn, fp = window_scores(events, refs)
        windows.append({"id": eid, "start_ns": start_ns,
                        "result": row["result"],
                        "tp": tp, "fn": fn, "fp": fp,
                        "events": [round(float(t), 3) for t in events]})
    return windows


def _score_entry_task(task):
    """Pool worker: uses the real pinned model."""
    entry, dump_dir, ecg_dir = task
    return score_entry(entry, dump_dir, ecg_dir, _real_model)


# ---------------------------------------------------------------------------
# Summaries
# ---------------------------------------------------------------------------

def summary_row(windows) -> dict:
    stored = [w for w in windows if w["tp"] is not None]
    harmful = sum(1 for w in stored if w["fn"] + w["fp"] >= 1)
    row = {
        "windows": len(windows),
        "stored": len(stored),
        "harmful": harmful,
        "harmless": len(stored) - harmful,
    }
    for name, accept in (("new", new_accepted), ("old", old_accepted)):
        accepted = [w for w in stored if accept(w["result"])]
        # rejected counts ALL windows (including those without stored
        # values) whose result is not accepted; the harmful and harmless
        # rejected counts cover stored windows only.
        rejected = [w for w in windows if not accept(w["result"])]
        stored_rejected = [w for w in rejected if w["tp"] is not None]
        row[name] = {
            "accepted": len(accepted),
            "rejected": len(rejected),
            "harmful_rejected": sum(
                1 for w in stored_rejected if w["fn"] + w["fp"] >= 1),
            "harmless_rejected": sum(
                1 for w in stored_rejected if w["fn"] + w["fp"] == 0),
            "tp": sum(w["tp"] for w in accepted),
            "fn": sum(w["fn"] for w in accepted),
            "fp": sum(w["fp"] for w in accepted),
        }
    row["ungated"] = {
        "tp": sum(w["tp"] for w in stored),
        "fn": sum(w["fn"] for w in stored),
        "fp": sum(w["fp"] for w in stored),
    }
    return row


def level_key(entry) -> str:
    return "none" if entry["snr_db"] is None else str(entry["snr_db"])


# ---------------------------------------------------------------------------
# Run
# ---------------------------------------------------------------------------

def score_all(mix_dir, dump_dir, ecg_dir, out_path, model_fn,
              jobs: int = 1, model_sha=None) -> dict:
    """Score every manifest entry and write result.json. Returns the
    report. Raises od.VerificationError on any refusal (no file written)."""
    out_path = Path(out_path)
    if out_path.exists():
        raise od.VerificationError(f"{out_path} already exists")
    mix_dir = Path(mix_dir)
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise od.VerificationError(f"missing {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = manifest.get("entries")
    if not entries:
        raise od.VerificationError("manifest has no entries")

    if jobs == 1:
        results = [score_entry(e, dump_dir, ecg_dir, model_fn)
                   for e in entries]
    else:
        tasks = [(e, str(dump_dir), str(ecg_dir)) for e in entries]
        with multiprocessing.Pool(jobs) as pool:
            results = pool.map(_score_entry_task, tasks)

    all_windows = []
    csv_shas = {}
    for entry, wins in zip(entries, results):
        all_windows.extend(wins)
        csv_shas[entry["id"]] = od.sha256_file(Path(dump_dir) /
                                               f"{entry['id']}.csv")

    records_summary = {}
    pooled_summary = {}
    for entry, wins in zip(entries, results):
        rec = str(entry["record"])
        level = level_key(entry)
        records_summary.setdefault(rec, {})[level] = summary_row(wins)
        pooled_summary.setdefault(level, []).extend(wins)
    pooled_summary = {lv: summary_row(ws)
                      for lv, ws in pooled_summary.items()}

    report = {
        "tool": "gate_score.py",
        "disclaimer": od.DISCLAIMER,
        "sha256": {
            "manifest": od.sha256_file(manifest_path),
            "model": model_sha,
            "csv": csv_shas,
        },
        "windows": all_windows,
        "summary": {"records": records_summary, "pooled": pooled_summary},
    }
    out_path.write_text(json.dumps(report, indent=2) + "\n",
                        encoding="utf-8")
    for level, row in pooled_summary.items():
        print(f"level {level}: windows={row['windows']} "
              f"stored={row['stored']} harmful={row['harmful']} "
              f"harmless={row['harmless']} "
              f"new accepted={row['new']['accepted']} "
              f"rejected={row['new']['rejected']} "
              f"old accepted={row['old']['accepted']} "
              f"rejected={row['old']['rejected']} "
              f"ungated tp={row['ungated']['tp']} "
              f"fn={row['ungated']['fn']} fp={row['ungated']['fp']}")
    return report


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="ECG gate scorer over a noise mix dump")
    parser.add_argument("--mix", required=True)
    parser.add_argument("--dump", required=True)
    parser.add_argument("--ecg-dir", required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--jobs", type=int, default=1)
    args = parser.parse_args(argv)

    if Path(args.out).exists():
        print(f"FAIL: --out {args.out} already exists", file=sys.stderr)
        return 2
    try:
        model_sha = od.verify_model_file(args.model)
        od.verify_openecg_version()
        score_all(Path(args.mix), Path(args.dump), Path(args.ecg_dir),
                  Path(args.out), _real_model, jobs=args.jobs,
                  model_sha=model_sha)
        return 0
    except od.VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())