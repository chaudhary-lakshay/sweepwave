#!/usr/bin/env python3
"""Independent Python program and scorer for the VPC-like candidates,
per docs/ecg-beat-demo.md part 2. This is the independent side of
limit V6: written from that document alone.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

A VPC-like candidate is model output, never a diagnosis; only the
annotation in the public record is called a label.

Subcommands: beats, check, u1, score, export-mix (see main). Every
refusal: reason on stderr, exit 2, no output file. Only numpy and the
standard library. The beat classes are read from ID.bcl and appear in
the beats.csv class column only; nothing else prints them.
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import beat_score as bs
import interval_score as iscore
import openecg_desktop as od
from ludb_score import (VerificationError, _out_path, _atomic_write,
                        _read_windows_csv)

# --- Constants (part 2) -------------------------------------------------------

PRIMARY = bs.PRIMARY
OVERLAP = bs.OVERLAP
ALL_NUMS = bs.ALL_NUMS
PRIMARY_IDS = bs.PRIMARY_IDS
OVERLAP_IDS = bs.OVERLAP_IDS
ALL_IDS = bs.ALL_IDS

RATE = 360                 # Hz of the MIT-BIH records
TARGET_RATE = 500          # Hz of the model input
WINDOW_SAMPLES = 5000      # samples per window
SAMPLE_NS = 2_000_000      # the model grid: one sample is 2 ms
SEC = 1_000_000_000
SPAN_LO_NS = 2_000_000_000  # owned span [start + 2 s, start + 8 s)
SPAN_HI_NS = 8_000_000_000
BCL_SAMPLES = 5000         # beat class bytes per accepted window
BCL_MAX = 5                # a byte above 5 is a refusal
U1_FLAT_STD = 1e-4         # U1 window standard deviation: skipped below
U1_HALF = 10               # U1 reads [p-10, p+10] samples
U1_F1_TARGET = 0.948
U1_F1_TOL = 0.02
BOOT_N = 1000
BOOT_SEED = 17
V1_PRECISION = 0.90
V2_RECALL = 0.80
V3_BOOT_LOW = 0.75
V4_MIN_BEATS = 20
V4_PRECISION = 0.70
V4_RECALL = 0.50
V5_MIN_BEATS = 10
V5_FALSE_PER_HOUR = 5.0

# The six classes, index 0..5.
CLASSES = ("none", "sinus", "vpc", "paced", "fusion", "unknown")
assert CLASSES == tuple(od.BEAT_CLASSES)

# The label groups of the table "Labels".
GROUPS = ("V", "N", "fusion", "paced", "unknown")

# Annotation code to MIT-BIH symbol.
CODE_SYMBOL = {1: "N", 2: "L", 3: "R", 4: "a", 5: "V", 6: "F", 7: "J",
               8: "A", 9: "S", 10: "E", 11: "j", 12: "/", 13: "Q",
               25: "B", 30: "?", 34: "e", 35: "n", 38: "f", 41: "r"}

# Symbol to label group (the table "Labels"; B and r are in other/N).
SYMBOL_GROUP = {}
for _sym in "VE":
    SYMBOL_GROUP[_sym] = "V"
for _sym in "NLRBejnAaJSr":
    SYMBOL_GROUP[_sym] = "N"
for _sym in "Ff":
    SYMBOL_GROUP[_sym] = "fusion"
SYMBOL_GROUP["/"] = "paced"
for _sym in "Q?":
    SYMBOL_GROUP[_sym] = "unknown"

# The upstream mapping of U1 to the model class names: the same table
# minus B and r, which are left out and counted.
U1_MAP = {"N": "sinus", "L": "sinus", "R": "sinus", "e": "sinus",
          "j": "sinus", "A": "sinus", "a": "sinus", "J": "sinus",
          "S": "sinus", "n": "sinus",
          "V": "vpc", "E": "vpc",
          "F": "fusion", "f": "fusion",
          "/": "paced",
          "Q": "unknown", "?": "unknown"}
U1_LEFT_OUT = ("B", "r")
U1_LABEL_GROUPS = ("sinus", "vpc", "fusion", "paced", "unknown")

# The label group of a model class; none and TIE have no group.
CLASS_GROUP = {"sinus": "N", "vpc": "V", "paced": "paced",
               "fusion": "fusion", "unknown": "unknown"}

BEATS_HEADER = ["id", "window", "qrs_onset_ns", "class", "reason"]


# --- The label decoder (own small decoder) -------------------------------------

def read_labels(atr_bytes: bytes) -> list:
    """[(sample, code)] of all beat codes of decode_annotations, in
    time order. The same decoding (16-bit words, code = word >> 10,
    value = word & 0x3FF, SKIP 59 adds a signed 32-bit sample interval,
    60/61/62 no time change, 63 AUX text skipped, word 0 ends) but the
    time stays an integer sample and every beat code is kept with its
    code. Truncated input is a refusal."""
    if len(atr_bytes) % 2 != 0:
        raise VerificationError(
            f"annotation file length {len(atr_bytes)} is not a whole "
            "number of 16-bit words")
    words = np.frombuffer(atr_bytes, dtype="<u2")
    n = len(words)
    t = 0
    out = []
    i = 0
    while True:
        if i >= n:
            raise VerificationError(
                "annotation file is truncated: no terminating end word")
        word = int(words[i])
        i += 1
        if word == 0:
            break
        code, value = word >> 10, word & 0x3FF
        if code == od.ANN_CODE_SKIP:
            if i + 2 > n:
                raise VerificationError(
                    "truncated SKIP data: 32-bit interval past end")
            hi, lo = int(words[i]), int(words[i + 1])
            i += 2
            delta = (hi << 16) | lo
            if delta >= (1 << 31):
                delta -= 1 << 32
            t += delta
        elif code in (od.ANN_CODE_NUM, od.ANN_CODE_SUB,
                      od.ANN_CODE_CHN):
            continue
        elif code == od.ANN_CODE_AUX:
            nwords = (value + 1) // 2
            if i + nwords > n:
                raise VerificationError(
                    "truncated AUX data: text past end of file")
            i += nwords
        else:
            t += value
            if code in od.BEAT_CODES:
                out.append((t, code))
    return out


def label_ns(sample: int) -> int:
    """The annotation time of a sample: floor(sample x 1,000,000,000 /
    360), integer ns (the span rule of part 1)."""
    return sample * SEC // RATE


# --- beats.csv --------------------------------------------------------------------

def accepted_index(win_rows: list) -> dict:
    """{(rid, window): position among the accepted windows of the
    record, in index order}."""
    acc = {}
    counts = Counter()
    for rid, idx, _start, result in win_rows:
        if result == "ACCEPTED":
            acc[(rid, idx)] = counts[rid]
            counts[rid] += 1
    return acc


def read_bcl(prepared: Path, rid: str, n_accepted: int) -> bytes:
    """ID.bcl: 5000 bytes per accepted window, values 0..5. A missing
    file, a wrong size or a byte above 5 is a refusal."""
    p = Path(prepared) / f"{rid}.bcl"
    if not p.is_file():
        raise VerificationError(f"missing {p}")
    raw = p.read_bytes()
    want = n_accepted * BCL_SAMPLES
    if len(raw) != want:
        raise VerificationError(
            f"{p.name} size {len(raw)} != {n_accepted} accepted windows "
            f"x {BCL_SAMPLES} bytes")
    arr = np.frombuffer(raw, dtype=np.uint8)
    if arr.size and int(arr.max()) > BCL_MAX:
        raise VerificationError(f"{p.name} has a class byte above {BCL_MAX}")
    return raw


def region_class(bcl: bytes, win_pos: int, start_ns: int,
                 onset_ns: int, offset_ns: int) -> str:
    """The class of one QRS region: the most frequent beat class among
    its samples that are not none (class 0); all none gives none; a tie
    for the most samples gives TIE (the lowest index is used only when
    it is the only maximum, otherwise TIE). The offset is the time of
    the LAST sample of the region, inclusive (docs/ecg-interval-demo.md,
    region rule 4): the region reads samples first..last inclusive.
    Sample index of a time = (t - window start) / 2,000,000 ns, which
    must be exact."""
    lo, hi = onset_ns - start_ns, offset_ns - start_ns
    if lo % SAMPLE_NS != 0 or hi % SAMPLE_NS != 0:
        raise VerificationError(
            f"region [{onset_ns}, {offset_ns}] is not on the "
            "2,000,000 ns grid of the window start")
    first, last = lo // SAMPLE_NS, hi // SAMPLE_NS
    if not (0 <= first <= last < BCL_SAMPLES):
        raise VerificationError(
            f"region samples [{first}, {last}] are outside the window")
    samples = np.frombuffer(bcl, dtype=np.uint8, count=last - first + 1,
                            offset=win_pos * BCL_SAMPLES + first)
    counts = Counter(int(s) for s in samples if s != 0)
    if not counts:
        return "none"
    top = max(counts.values())
    winners = [c for c, v in counts.items() if v == top]
    return CLASSES[min(winners)] if len(winners) == 1 else "TIE"


def analyse_rows(rid: str, win_rows: list, region_rows: list,
                 bcl: bytes) -> list:
    """The class computation of one record: the beats.csv rows of its
    QRS regions, in the order of the regions file. The beats command
    and the scorer both use this; the labels are not needed here."""
    win_of = {w: (s, res) for _r, w, s, res in win_rows}
    spans = {w: iscore.sort_span([r for r in region_rows if r["window"] == w])
             for _r, w, _s, _res in win_rows}
    acc = accepted_index(win_rows)
    rows = []
    for r in region_rows:
        if r["wave"] != "QRS":
            continue
        w = r["window"]
        if win_of[w][1] != "ACCEPTED":
            cls, reason, eligible = "", "NOT_ANALYSED", False
        else:
            span = spans[w]
            _value, reason = iscore.value_or_reason(span, "QRS",
                                                    span.index(r))
            if reason is not None:
                cls, eligible = "", False
            else:
                cls = region_class(bcl, acc[(r["id"], w)], win_of[w][0],
                                   r["onset_ns"], r["offset_ns"])
                eligible = True
        rows.append({"id": r["id"], "window": w,
                     "qrs_onset_ns": r["onset_ns"], "class": cls,
                     "reason": reason or "", "_eligible": eligible})
    return rows


def analyse_record(rid: str, win_rows: list, region_rows: list,
                   labels: list, bcl: bytes) -> dict:
    """One record. win_rows: [(rid, window, start_ns, result)];
    region_rows: this record's regions (interval_score dicts); labels:
    [(sample, code)] of read_labels on the record's own timeline; bcl:
    this record's ID.bcl bytes. Returns {"rows", "stats"}.

    Matching: beat_score.match_ns on all QRS regions of the record, cut
    ones too, and all annotated beats, before any class is looked at.
    Annotation time floor(sample x 1e9 / 360); owned spans
    [start + 2 s, start + 8 s) of every window, analysed ones counted.
    """
    rows = analyse_rows(rid, win_rows, region_rows, bcl)
    qrs_times = [(r["onset_ns"] + r["offset_ns"]) // 2
                 for r in region_rows if r["wave"] == "QRS"]
    labels_sorted = sorted(labels, key=lambda sc: (label_ns(sc[0]), sc[1]))
    beats = [label_ns(s) for s, _c in labels_sorted]
    match = bs.match_ns(qrs_times, beats)          # {row index: beat index}
    matched_region = {bi: ri for ri, bi in match.items()}

    win_result = {w: res for _r, w, _s, res in win_rows}
    owned_analysed = [(s + SPAN_LO_NS, s + SPAN_HI_NS)
                      for _r, w, s, res in win_rows if res == "ACCEPTED"]
    owned_all = [(s + SPAN_LO_NS, s + SPAN_HI_NS)
                 for _r, w, s, _res in win_rows]

    def in_owned(t, spans_list):
        return any(lo <= t < hi for lo, hi in spans_list)

    analysed_hours = 6.0 * sum(1 for _r, _w, _s, res in win_rows
                               if res == "ACCEPTED") / 3600.0

    beats_counted = {"V": 0, "E_alone": 0, "N": 0, "fusion": 0,
                     "paced": 0, "unknown": 0}
    # The table: each label group against the model class or reason,
    # plus the row "no beat" (regions of analysed windows without a
    # matched beat). A counted beat without a region: "no region".
    table = {g: Counter() for g in (*GROUPS, "no beat")}
    missed = Counter()
    found_by_group = Counter()
    false = Counter()
    per_class = {c: {"right": 0, "wrong": 0, "unknown": 0,
                     "fusion_wrong": 0, "candidates": 0}
                 for c in CLASSES}
    v_all = n_all = v_analysed = n_analysed = 0
    found_v = eligible_v = 0
    for bi, bt in enumerate(beats):
        grp = SYMBOL_GROUP[CODE_SYMBOL[labels_sorted[bi][1]]]
        if grp == "V" and in_owned(bt, owned_all):
            v_all += 1
        if grp == "N" and in_owned(bt, owned_all):
            n_all += 1
        if grp == "V" and in_owned(bt, owned_analysed):
            v_analysed += 1
        if grp == "N" and in_owned(bt, owned_analysed):
            n_analysed += 1
        if not in_owned(bt, owned_analysed):
            continue
        beats_counted[grp] += 1
        if labels_sorted[bi][1] == 10:      # E, also counted alone
            beats_counted["E_alone"] += 1
        ri = matched_region.get(bi)
        if ri is None:
            table[grp]["no region"] += 1
            if grp == "V":
                missed["no region"] += 1
            continue
        row = rows[ri]
        outcome = row["reason"] or row["class"] or "TIE"
        table[grp][outcome] += 1
        if grp == "V":
            if row["_eligible"]:
                eligible_v += 1
                if row["class"] == "vpc":
                    found_v += 1
            if row["class"] != "vpc":
                missed[outcome] += 1
    for k, row in enumerate(rows):
        if win_result[row["window"]] == "ACCEPTED" and match.get(k) is None:
            table["no beat"][row["reason"] or row["class"] or "TIE"] += 1

    # Candidates: eligible regions, none and TIE only in the table.
    for k, row in enumerate(rows):
        if not row["_eligible"]:
            continue
        cls = row["class"]
        if cls == "none":
            per_class["none"]["candidates"] += 1
            continue
        if cls not in CLASSES:              # TIE
            continue
        per_class[cls]["candidates"] += 1
        bi = match.get(k)
        grp = None if bi is None else \
            SYMBOL_GROUP[CODE_SYMBOL[labels_sorted[bi][1]]]
        # found_by_group: only a beat of the class's own group, counted.
        if (bi is not None and grp == CLASS_GROUP[cls]
                and in_owned(beats[bi], owned_analysed)):
            found_by_group[grp] += 1
        if cls == "vpc":
            if grp is None:
                per_class[cls]["wrong"] += 1
                false["unmatched"] += 1
            elif grp == "V":
                per_class[cls]["right"] += 1
            elif grp == "unknown":
                per_class[cls]["unknown"] += 1
            else:
                per_class[cls]["wrong"] += 1
                false[grp] += 1
                if grp == "fusion":
                    per_class[cls]["fusion_wrong"] += 1
        elif grp == CLASS_GROUP[cls]:
            per_class[cls]["right"] += 1
        elif grp == "unknown":
            per_class[cls]["unknown"] += 1
        else:
            per_class[cls]["wrong"] += 1

    cand_right = per_class["vpc"]["right"]
    cand_wrong = per_class["vpc"]["wrong"]
    cand_fusion = per_class["vpc"]["fusion_wrong"]
    cand_unknown = per_class["vpc"]["unknown"]
    stats = {
        "id": rid,
        "beats_counted": dict(beats_counted),
        "table": {g: dict(table[g]) for g in (*GROUPS, "no beat")},
        "candidates": {"right": cand_right, "wrong": cand_wrong,
                       "fusion_wrong": cand_fusion,
                       "unknown_counted": cand_unknown,
                       "total": cand_right + cand_wrong + cand_unknown},
        "precision": _ratio(cand_right, cand_right + cand_wrong),
        "precision_without_fusion": _ratio(
            cand_right, cand_right + cand_wrong - cand_fusion),
        "recall": {"found": found_v, "counted": beats_counted["V"],
                   "eligible_counted": eligible_v},
        "overall_recall": {"found": found_v, "all_owned_v": v_all},
        "missed_vpc": dict(missed),
        "per_class": {c: {"candidates": per_class[c]["candidates"],
                          "right": per_class[c]["right"],
                          "wrong": per_class[c]["wrong"],
                          "fusion_wrong": per_class[c]["fusion_wrong"],
                          "unknown_counted": per_class[c]["unknown"],
                          "precision": _ratio(per_class[c]["right"],
                                              per_class[c]["right"]
                                              + per_class[c]["wrong"]),
                          "recall": (_ratio(found_by_group[CLASS_GROUP[c]],
                                            beats_counted[CLASS_GROUP[c]])
                                     if beats_counted[CLASS_GROUP[c]]
                                     else None)}
                      for c in ("sinus", "vpc", "paced", "fusion", "unknown")},
        "found_by_group": dict(found_by_group),
        "false_candidates": dict(false),
        "analysed_hours": analysed_hours,
        "gate": {"V": {"all_owned": v_all, "analysed": v_analysed},
                 "N": {"all_owned": n_all, "analysed": n_analysed}},
    }
    return {"rows": rows, "stats": stats}


def _ratio(right, total):
    return right / total if total else None


def beats_text(rows: list) -> str:
    """The exact beats.csv text: one row per QRS region in the order
    of the regions file; exactly one of class and reason is filled."""
    out = [",".join(BEATS_HEADER)]
    for row in rows:
        out.append(",".join([row["id"], str(row["window"]),
                             str(row["qrs_onset_ns"]), row["class"],
                             row["reason"]]))
    return "\n".join(out) + "\n"


def atr_name(rid: str) -> str:
    """mitbih105 -> 105; a mixed id keeps its own name."""
    if rid.startswith("mitbih") and rid[6:].isdigit():
        return rid[6:]
    return rid


def _rec_num(rec: str) -> int:
    """The record number of a manifest record name: the noise_mix
    manifest stores the bare number ("105"), the tool ids carry the
    mitbih prefix. Compare numbers."""
    return int(rec[6:] if rec.startswith("mitbih") else rec)


def labels_for(win_rows: list, ecg_dir: Path, id_to_record: dict,
               offset_samples: dict) -> dict:
    """{record id in windows.csv: [(sample, code)]} on the record's own
    timeline; with --mix the samples are shifted so that 0 is the start
    of the mixed signal (the manifest offset)."""
    out = {}
    for rid in dict.fromkeys(r for r, _w, _s, _res in win_rows):
        src = id_to_record.get(rid, rid)
        atr = Path(ecg_dir) / f"{atr_name(src)}.atr"
        if not atr.is_file():
            raise VerificationError(f"missing {atr}")
        labels = read_labels(atr.read_bytes())
        shift = offset_samples.get(rid, 0)
        if shift:
            labels = [(s - shift, c) for s, c in labels]
        out[rid] = labels
    return out


def _record_bcls(win_rows: list, region_rows: list, labels_by_id: dict,
                 classes_dir: Path):
    """[(rid, win_rows, region_rows, labels, bcl)] per record."""
    out = []
    for rid in dict.fromkeys(r for r, _w, _s, _res in win_rows):
        n_acc = sum(1 for r, _w, _s, res in win_rows
                    if r == rid and res == "ACCEPTED")
        bcl = read_bcl(classes_dir, rid, n_acc)
        out.append((rid,
                    [t for t in win_rows if t[0] == rid],
                    [r for r in region_rows if r["id"] == rid],
                    labels_by_id.get(rid, []), bcl))
    return out


def compute_rows(win_rows: list, region_rows: list,
                 classes_dir: Path) -> list:
    """The class computation of every record: the beats.csv rows, in
    the order of windows.csv. No labels are needed."""
    rows = []
    for rid, wr, rr, _labels, bcl in _record_bcls(
            win_rows, region_rows, {}, classes_dir):
        rows.extend(analyse_rows(rid, wr, rr, bcl))
    return rows


def analyse_all(win_rows: list, region_rows: list, labels_by_id: dict,
                classes_dir: Path) -> list:
    """The per-record analyse_record results of every record."""
    out = []
    for rid, wr, rr, labels, bcl in _record_bcls(
            win_rows, region_rows, labels_by_id, classes_dir):
        out.append(analyse_record(rid, wr, rr, labels, bcl))
    return out


# --- beats, check --------------------------------------------------------------------

def cmd_beats(args) -> int:
    """--out is the beats.csv file itself; no --ecg-dir and no labels:
    the class computation reads only windows.csv, the regions and
    ID.bcl."""
    prepared = Path(args.prepared)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    region_rows = iscore.read_regions(Path(args.regions))
    rows = compute_rows(win_rows, region_rows, Path(args.classes))
    _atomic_write(_out_path(args.out), beats_text(rows).encode("utf-8"))
    print(f"beats rows={len(rows)}")
    return 0


def cmd_check(args) -> int:
    """The two beats.csv files line by line; the number of differing
    rows printed, exit 1 if any."""
    la = Path(args.a).read_text(encoding="utf-8").splitlines()
    lb = Path(args.b).read_text(encoding="utf-8").splitlines()
    n = sum(1 for a, b in zip(la, lb) if a != b)
    n += abs(len(la) - len(lb))
    print(f"beats.csv differing_rows={n}")
    return 1 if n else 0


# --- U1: the check of the decoding ---------------------------------------------------

def u1_class(window_classes: list, p: int) -> int:
    """The class of an annotated beat at window position p: the most
    frequent class in [p-10, p+10] inside the window, none included,
    the lowest index on a tie."""
    lo = max(0, p - U1_HALF)
    hi = min(len(window_classes) - 1, p + U1_HALF)
    counts = Counter(window_classes[lo:hi + 1])
    top = max(counts.values())
    return min(c for c, v in counts.items() if v == top)


def u1_pooled(confusion: dict) -> dict:
    """precision, recall and F1 of each of the six classes from the
    pooled confusion {label group: Counter of model class}."""
    out = {}
    for cls in CLASSES:
        tp = confusion.get(cls, Counter()).get(cls, 0)
        pred = sum(c.get(cls, 0) for c in confusion.values())
        true = sum(confusion.get(cls, Counter()).values())
        prec = tp / pred if pred else None
        rec = tp / true if true else None
        f1 = (2 * prec * rec / (prec + rec)
              if prec is not None and rec is not None and prec + rec else None)
        out[cls] = {"tp": tp, "predicted": pred, "true": true,
                    "precision": prec, "recall": rec, "f1": f1}
    return out


def run_u1(ecg_dir, model_fn) -> dict:
    """The section "Check of the decoding (U1)": the upstream method on
    all 22 records, pooled. Each record is resampled with
    resample_windowed_sinc as evaluate_mitbih does; windows of 5000
    samples without overlap, no gate, no QRS gating; a window with a
    standard deviation below 1e-4 is skipped and counted. Beat position
    int(sample * 500 / 360). Class = most frequent value in [p-10,
    p+10] inside the window, lowest index on a tie, none included.
    model_fn(payload bytes) returns the three logits byte strings."""
    ecg_dir = Path(ecg_dir)
    confusion = {g: Counter() for g in U1_LABEL_GROUPS}
    skipped_windows = beats_in_skipped = beats_no_label = 0
    left_out = Counter()
    for num in ALL_NUMS:
        rec = od.load_record(ecg_dir, str(num))
        phys, ref = rec["phys"], rec["ref"]
        resampled, _nonfinite = od.resample_windowed_sinc(
            phys, od.EXPECTED_INPUT_RATE, od.TARGET_RATE)
        n_win = len(resampled) // WINDOW_SAMPLES
        win_classes = [None] * n_win
        for wi in range(n_win):
            seg = resampled[wi * WINDOW_SAMPLES:(wi + 1) * WINDOW_SAMPLES]
            if float(np.std(seg)) < U1_FLAT_STD:
                skipped_windows += 1
                continue
            payload = np.ascontiguousarray(seg, dtype="<f8").tobytes()
            logits = model_fn(payload)
            od.decode_logits(*logits, WINDOW_SAMPLES)
            beat = np.frombuffer(logits[1], dtype="<f4").reshape(
                WINDOW_SAMPLES, 6).argmax(axis=1)
            win_classes[wi] = beat
        labels = read_labels(
            (ecg_dir / f"{num}.atr").read_bytes())
        code_at = {}
        for s, c in labels:
            code_at[label_ns(s)] = c
        for t in ref:
            sample = int(round(t * RATE))
            p = int(sample * TARGET_RATE / RATE)
            wi = p // WINDOW_SAMPLES
            if wi >= n_win or win_classes[wi] is None:
                beats_in_skipped += 1
                continue
            code = code_at.get(label_ns(sample))
            if code is None:
                beats_no_label += 1
                continue
            sym = CODE_SYMBOL[code]
            if sym in U1_LEFT_OUT:
                left_out[sym] += 1
                continue
            cls = CLASSES[u1_class(list(win_classes[wi]),
                                   p % WINDOW_SAMPLES)]
            confusion[U1_MAP[sym]][cls] += 1
    per_class = u1_pooled(confusion)
    f1_vpc = per_class["vpc"]["f1"]
    passed = (f1_vpc is not None
              and abs(f1_vpc - U1_F1_TARGET) <= U1_F1_TOL)
    return {"confusion": {g: dict(confusion[g]) for g in U1_LABEL_GROUPS},
            "per_class": per_class,
            "skipped_flat_windows": skipped_windows,
            "beats_in_skipped_windows": beats_in_skipped,
            "beats_without_label": beats_no_label,
            "left_out_counts": dict(left_out),
            "u1_pass": passed,
            "f1_vpc": f1_vpc, "target": U1_F1_TARGET, "tol": U1_F1_TOL}


def cmd_u1(args) -> int:
    model_path = Path(args.model)
    od.verify_model_file(model_path)
    od.verify_openecg_version()
    od.verify_model_embedded(model_path.read_bytes())
    report = run_u1(Path(args.ecg_dir), _real_model)
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    print(f"U1 f1_vpc={report['f1_vpc']} target={U1_F1_TARGET} "
          f"tol={U1_F1_TOL} "
          f"{'pass' if report['u1_pass'] else 'FAIL'}")
    return 0


def _real_model(payload: bytes):
    """The pinned model worker; openecg is imported inside this function
    only, so the tests run without it."""
    from openecg import _core
    return _core.codec_logits(payload)


# --- score -------------------------------------------------------------------------

def _pool_records(stats_list: list) -> dict:
    """Pooled counters over per-record stats."""
    beats = Counter()
    table = {g: Counter() for g in (*GROUPS, "no beat")}
    cand = Counter()
    false = Counter()
    missed = Counter()
    per_class = {c: Counter() for c in CLASSES}
    found_by_group = Counter()
    found = 0
    eligible_counted = 0
    hours = 0.0
    gate = {"V": [0, 0], "N": [0, 0]}
    all_owned_v = 0
    for d in stats_list:
        beats.update(d["beats_counted"])
        for g in (*GROUPS, "no beat"):
            table[g].update(d["table"][g])
        for k in ("right", "wrong", "fusion_wrong", "unknown_counted",
                  "total"):
            cand[k] += d["candidates"][k]
        false.update(d["false_candidates"])
        missed.update(d["missed_vpc"])
        found_by_group.update(d["found_by_group"])
        for c, e in d["per_class"].items():
            for k in ("candidates", "right", "wrong", "fusion_wrong",
                      "unknown_counted"):
                per_class[c][k] += e[k]
        found += d["recall"]["found"]
        eligible_counted += d["recall"]["eligible_counted"]
        hours += d["analysed_hours"]
        gate["V"][0] += d["gate"]["V"]["all_owned"]
        gate["V"][1] += d["gate"]["V"]["analysed"]
        gate["N"][0] += d["gate"]["N"]["all_owned"]
        gate["N"][1] += d["gate"]["N"]["analysed"]
        all_owned_v += d["overall_recall"]["all_owned_v"]
    return {
        "beats_counted": dict(beats),
        "table": {g: dict(table[g]) for g in (*GROUPS, "no beat")},
        "candidates": dict(cand),
        "precision": _ratio(cand["right"], cand["right"] + cand["wrong"]),
        "precision_without_fusion": _ratio(
            cand["right"], cand["right"] + cand["wrong"] - cand["fusion_wrong"]),
        "recall": {"found": found, "counted": beats["V"],
                   "eligible_counted": eligible_counted},
        "overall_recall": {"found": found, "all_owned_v": all_owned_v},
        "missed_vpc": dict(missed),
        "per_class": {c: {
            "candidates": per_class[c]["candidates"],
            "precision": _ratio(per_class[c]["right"],
                                per_class[c]["right"] + per_class[c]["wrong"]),
            "recall": (_ratio(found_by_group[CLASS_GROUP[c]],
                              beats[CLASS_GROUP[c]])
                       if beats[CLASS_GROUP[c]] else None)}
            for c in ("sinus", "vpc", "paced", "fusion", "unknown")},
        "false_candidates": dict(false),
        "analysed_hours": hours,
        "gate": {"V": {"all_owned": gate["V"][0], "analysed": gate["V"][1]},
                 "N": {"all_owned": gate["N"][0], "analysed": gate["N"][1]}},
    }


def bootstrap(stats_list: list, kind: str) -> dict:
    """1000 resamples of the records, numpy default_rng(17), percentiles
    2.5 and 97.5. A resample without a candidate (precision) or without
    a V beat (recall) is skipped and counted."""
    n = len(stats_list)
    if n == 0:
        return {"n": 0, "skipped": 0, "low": None, "high": None}
    rng = np.random.default_rng(BOOT_SEED)
    vals = []
    skipped = 0
    for _ in range(BOOT_N):
        pick = rng.integers(0, n, n)
        if kind == "precision":
            right = sum(stats_list[i]["candidates"]["right"] for i in pick)
            wrong = sum(stats_list[i]["candidates"]["wrong"] for i in pick)
            if right + wrong == 0:
                skipped += 1
                continue
            vals.append(right / (right + wrong))
        else:
            found = sum(stats_list[i]["recall"]["found"] for i in pick)
            counted = sum(stats_list[i]["recall"]["counted"] for i in pick)
            if counted == 0:
                skipped += 1
                continue
            vals.append(found / counted)
    if not vals:
        return {"n": n, "skipped": skipped, "low": None, "high": None}
    lo, hi = np.percentile(vals, [2.5, 97.5])
    return {"n": n, "skipped": skipped, "low": float(lo), "high": float(hi)}


def limits_from(pool_primary: dict, stats_list: list, boot_prec: dict) -> dict:
    """V1 to V5 on PRIMARY only, each with the values and pass or FAIL.
    stats_list may hold every record; only the 12 primary ones decide a
    limit (an overlap record must not decide one). V4 lists the primary
    records that fail; V5 pools the primary records with fewer than 10
    counted V beats."""
    primary = [d for d in stats_list if d["id"] in set(PRIMARY_IDS)]
    prec = pool_primary["precision"]
    counted = pool_primary["recall"]["counted"]
    recall = pool_primary["recall"]["found"] / counted if counted else None
    v1 = prec is not None and prec >= V1_PRECISION
    v2 = recall is not None and recall >= V2_RECALL
    v3 = boot_prec["low"] is not None and boot_prec["low"] >= V3_BOOT_LOW
    v4_fail = []
    for d in primary:
        n_v = d["recall"]["counted"]
        if n_v < V4_MIN_BEATS:
            continue
        p = _ratio(d["candidates"]["right"],
                   d["candidates"]["right"] + d["candidates"]["wrong"])
        r = d["recall"]["found"] / n_v
        if p is None or p < V4_PRECISION or r < V4_RECALL:
            v4_fail.append(d["id"])
    few = [d for d in primary if d["recall"]["counted"] < V5_MIN_BEATS]
    false_total = sum(sum(d["false_candidates"].values()) for d in few)
    hours = sum(d["analysed_hours"] for d in few)
    # With no record below 10 counted V beats there is nothing to pool,
    # and with 0 hours the rate is undefined: value null, pass false.
    if not few or hours == 0:
        rate, v5 = None, False
    else:
        rate = false_total / hours
        v5 = rate <= V5_FALSE_PER_HOUR
    return {
        "V1": {"limit": V1_PRECISION, "value": prec, "pass": v1},
        "V2": {"limit": V2_RECALL, "value": recall, "pass": v2},
        "V3": {"limit": V3_BOOT_LOW, "value": boot_prec["low"],
               "pass": v3},
        "V4": {"limit": [V4_PRECISION, V4_RECALL],
               "failing_records": v4_fail, "pass": not v4_fail},
        "V5": {"limit_per_hour": V5_FALSE_PER_HOUR, "value": rate,
               "false_candidates": false_total, "hours": hours,
               "pass": v5},
        "V6": "see check",
    }


def cmd_score(args) -> int:
    """The section "Scoring" of part 2. beats.csv must equal this
    program's own (needs --classes too), else refusal. With --mix the
    limits are not evaluated: the document sets no limit for noise."""
    prepared = Path(args.prepared)
    win_rows = _read_windows_csv(prepared / "windows.csv")
    region_rows = iscore.read_regions(Path(args.regions))
    if not args.classes:
        raise VerificationError("score needs --classes too")
    ecg_dir = Path(args.ecg_dir)
    id_to_record, offset_samples = {}, {}
    missing_records = []
    if args.mix:
        mix_dir = Path(args.mix)
        manifest_path = mix_dir / "manifest.json"
        if not manifest_path.is_file():
            raise VerificationError(f"missing {manifest_path}")
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        gain = manifest.get("constants", {}).get("out_gain")
        if gain != 1000:
            raise VerificationError(
                f"manifest gain {gain} != 1000 counts per mV")
        if not args.suffix:
            raise VerificationError("score with --mix needs --suffix")
        entries = [e for e in manifest["entries"]
                   if e["id"].endswith("_" + args.suffix)]
        # The manifest stores the bare record number ("105"): compare
        # numbers, not the mitbih ids.
        rec_nums = {_rec_num(e["record"]) for e in entries}
        if not rec_nums & set(PRIMARY):
            raise VerificationError(
                "no manifest entry of a primary record")
        missing_records = [n for n in PRIMARY if n not in rec_nums]
        if missing_records:
            print(f"missing mixed records, not scored: {missing_records}")
        for e in entries:
            id_to_record[e["id"]] = e["record"]
            offset_samples[e["id"]] = int(round(e["offset_s"] * RATE))
        ids = [e["id"] for e in entries]
        ids_in = {r for r, _w, _s, _res in win_rows}
        if ids_in != set(ids):
            raise VerificationError(
                "windows.csv ids are not the mixed ids of the suffix")
    else:
        ids_in = {r for r, _w, _s, _res in win_rows}
        extra = sorted(ids_in - set(ALL_IDS))
        if extra:
            raise VerificationError(
                f"windows.csv has ids that are not the 22: {extra}")
        missing = [rid for rid in ALL_IDS if rid not in ids_in]
        if missing:
            raise VerificationError(f"windows.csv is missing ids {missing}")
        ids = list(ALL_IDS)
    labels_by_id = labels_for(win_rows, ecg_dir, id_to_record,
                              offset_samples)
    analyses = analyse_all(win_rows, region_rows, labels_by_id,
                           Path(args.classes))
    own_text = beats_text([row for a in analyses for row in a["rows"]])
    beats_path = Path(args.beats)
    if not beats_path.is_file():
        raise VerificationError(f"missing {beats_path}")
    given = beats_path.read_text(encoding="utf-8")
    if given != own_text:
        raise VerificationError(
            f"{beats_path} differs from this program's own beats.csv")
    stats_list = [a["stats"] for a in analyses]
    by_id = {d["id"]: d for d in stats_list}
    prim_ids, ovl_ids = set(PRIMARY_IDS), set(OVERLAP_IDS)
    if args.mix:
        pools = {"PRIMARY": _pool_records(stats_list),
                 "OVERLAP": _pool_records([]),
                 "ALL": _pool_records(stats_list)}

        def _sub(name):
            return [] if name == "OVERLAP" else stats_list
    else:
        pools = {"PRIMARY": _pool_records(
                     [by_id[rid] for rid in PRIMARY_IDS if rid in by_id]),
                 "OVERLAP": _pool_records(
                     [by_id[rid] for rid in OVERLAP_IDS if rid in by_id]),
                 "ALL": _pool_records(stats_list)}

        def _sub(name):
            want = {"PRIMARY": prim_ids, "OVERLAP": ovl_ids}.get(name)
            return stats_list if want is None else \
                [d for d in stats_list if d["id"] in want]
    boot = {name: {"precision": bootstrap(_sub(name), "precision"),
                   "recall": bootstrap(_sub(name), "recall")}
            for name in ("PRIMARY", "OVERLAP", "ALL")}
    limits = None if args.mix else limits_from(
        pools["PRIMARY"], stats_list, boot["PRIMARY"]["precision"])
    allowed = None if args.mix else all(
        limits[k]["pass"] for k in ("V1", "V2", "V3", "V4", "V5"))
    report = {"tool": "vpc_score.py", "disclaimer": od.DISCLAIMER,
              "mixed": bool(args.mix),
              "missing_records": missing_records,
              "per_record": {d["id"]: d for d in stats_list},
              "pools": pools,
              "bootstrap": boot,
              "limits": limits, "allowed": allowed,
              "sha256": {"regions": od.sha256_file(args.regions),
                         "windows_csv": od.sha256_file(
                             prepared / "windows.csv")}}
    out = _out_path(args.out)
    _atomic_write(out, (json.dumps(report, indent=2) + "\n").encode("utf-8"))
    for name in ("PRIMARY", "OVERLAP", "ALL"):
        q = pools[name]
        print(f"{name} V={q['beats_counted'].get('V', 0)} "
              f"N={q['beats_counted'].get('N', 0)} "
              f"fusion={q['beats_counted'].get('fusion', 0)} "
              f"paced={q['beats_counted'].get('paced', 0)} "
              f"unknown={q['beats_counted'].get('unknown', 0)} "
              f"precision={q['precision']} "
              f"recall={q['recall']['found']}/{q['recall']['counted']}")
    if not args.mix:
        for k in ("V1", "V2", "V3", "V4", "V5"):
            e = limits[k]
            print(f"{k} {'pass' if e['pass'] else 'FAIL'} value={e.get('value')}")
        print(f"allowed={allowed} V6 see check")
    return 0


# --- export-mix ----------------------------------------------------------------------

def cmd_export_mix(args) -> int:
    """Read the noise_mix output (manifest.json, ID.dat of two
    interleaved int16, gain 1000) and write manifest.txt and ID.f64 in
    mV, as beat_score export does. Ids stay."""
    mix_dir = Path(args.mix)
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise VerificationError(f"missing {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    gain = manifest.get("constants", {}).get("out_gain")
    if gain != 1000:
        raise VerificationError(
            f"manifest gain {gain} != 1000 counts per mV")
    out = _out_path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    lines = []
    for e in manifest["entries"]:
        dat = mix_dir / f"{e['id']}.dat"
        if not dat.is_file():
            raise VerificationError(f"missing {dat}")
        raw = dat.read_bytes()
        if len(raw) % 4 != 0:
            raise VerificationError(
                f"{dat.name} size {len(raw)} is not two interleaved int16")
        counts = np.frombuffer(raw, dtype="<i2")
        mv = counts[0::2].astype(np.float64) / 1000.0
        _atomic_write(out / f"{e['id']}.f64",
                      np.ascontiguousarray(mv, dtype="<f8").tobytes())
        lines.append(f"{e['id']} {RATE} {mv.size}")
    _atomic_write(out / "manifest.txt", ("\n".join(lines) + "\n")
                  .encode("ascii"))
    print(f"exported mixed records={len(lines)}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="VPC-like candidate program and scorer "
                    "(docs/ecg-beat-demo.md part 2)")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("beats")
    for o in ("--prepared", "--classes", "--regions", "--out"):
        p.add_argument(o, required=True)
    p = sub.add_parser("check")
    for o in ("--a", "--b"):
        p.add_argument(o, required=True)
    p = sub.add_parser("u1")
    for o in ("--ecg-dir", "--model", "--out"):
        p.add_argument(o, required=True)
    p = sub.add_parser("score")
    for o in ("--ecg-dir", "--prepared", "--regions", "--beats", "--out"):
        p.add_argument(o, required=True)
    p.add_argument("--mix")
    p.add_argument("--suffix")
    p.add_argument("--classes")
    p = sub.add_parser("export-mix")
    for o in ("--mix", "--out"):
        p.add_argument(o, required=True)
    args = parser.parse_args(argv)
    handlers = {"beats": cmd_beats, "check": cmd_check, "u1": cmd_u1,
                "score": cmd_score, "export-mix": cmd_export_mix}
    try:
        return handlers[args.cmd](args)
    except (od.VerificationError, OSError, UnicodeDecodeError, ValueError) \
            as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())