#!/usr/bin/env python3
"""ECG event stitching at window boundaries: reference stitcher and
scorer, per the frozen protocol in docs/ecg-event-stitching.md.

EXPERIMENTAL, RESEARCH ONLY. NOT A MEDICAL DEVICE. NO CLINICAL CLAIM.

Usage:
    python stitch_score.py cut     --mix DIR --out DIR --levels none,12,6
    python stitch_score.py export  --scored JSON --out TXT
    python stitch_score.py score   --mix CUT --scored JSON --ecg-dir DIR \
        --m 20,40,60 --out JSON
    python stitch_score.py compare --scored JSON --m 20 --kotlin TXT

All event times, boundaries, M and distances are INTEGER milliseconds.
Refusals raise od.VerificationError; main prints FAIL to stderr and
returns 2. Every output must not exist yet.

Dependencies: numpy and the Python standard library only.
"""

from __future__ import annotations

import argparse
import bisect
import json
import sys
from collections import Counter
from pathlib import Path

import numpy as np

import noise_mix as nm
import openecg_desktop as od

RATE = 360                    # Hz, mix sample rate
STRIDE_MS = 6000              # window stride
WIN_MS = 10000                # window length
OWNED_LO_MS = 2000            # owned span [start+2 s, start+8 s)
OWNED_HI_MS = 8000
CAND_HALF_MS = 2000           # pairing candidates live in [B-2 s, B+2 s)
MATCH_TOL_MS = 150            # one-to-one matching tolerance
PHASE_SAMPLES = 360           # 1 s of samples at RATE
PHASES = 6
EXPORT_STEP_NS = 6_000_000_000
MS_TOL = 1e-6                 # whole-ms tolerance for exported events

# late-mode settle offsets per k % 6, in ms, for answered ACCEPTED
# windows; k % 7 == 3 never answers, becomes unobserved and settles at
# end + 12000.
LATE_OFFSETS_MS = [0, 3000, 11000, 1000, 12000, 7000]
NEVER_ANSWER_SETTLE_MS = 12000
PROMPT_DELAY_MS = 8000        # S5 prompt bound is 8000 + M
ALWAYS_DELAY_MS = 20000       # S5 always bound is 20000 + M
EXPOSURE_NEAR_MS = 300        # exposure counted closer than 300 ms


def boundary_ms(k: int) -> int:
    """Boundary B between window k and k+1: start(k) + 8 s."""
    return k * STRIDE_MS + OWNED_HI_MS


def owned_span(k: int):
    return (k * STRIDE_MS + OWNED_LO_MS, k * STRIDE_MS + OWNED_HI_MS)


def owner_of(t: int):
    """Window index whose owned span [2 s, 8 s) holds t, or None."""
    k = (t - OWNED_LO_MS) // STRIDE_MS
    if k < 0:
        return None
    lo, hi = owned_span(k)
    return k if lo <= t < hi else None


# ---------------------------------------------------------------------------
# cut: phase-shifted copies of a mix
# ---------------------------------------------------------------------------

def cut(mix_dir, out_dir, levels) -> dict:
    """Cut every entry whose snr_db is in levels at every phase 0..5.

    Verifies SHA256SUMS.txt of MIX for the .dat and .hea of every entry
    to be cut first. Writes ID_sP.dat/.hea via nm.write_output,
    SHA256SUMS.txt and manifest.json. A missing level is refused unless
    it is listed in the manifest key "missing" (then copied over).
    """
    mix_dir = Path(mix_dir)
    out_dir = Path(out_dir)
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise od.VerificationError(f"missing {manifest_path}")
    if out_dir.exists():
        raise od.VerificationError(f"{out_dir} already exists")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = manifest.get("entries")
    if not entries:
        raise od.VerificationError("manifest has no entries")
    missing_src = manifest.get("missing") or []

    wanted = set(levels)
    out_entries = []
    out_missing = []
    for level in levels:
        have = [e for e in entries
                if (e["snr_db"] is None and level is None)
                or (e["snr_db"] is not None and level is not None
                    and float(e["snr_db"]) == float(level))]
        if not have:
            listed = [m for m in missing_src
                      if (m.get("snr_db") is None and level is None)
                      or (m.get("snr_db") is not None and level is not None
                          and float(m["snr_db"]) == float(level))]
            if not listed:
                raise od.VerificationError(
                    f"level {level!r} has no manifest entry and is not "
                    "listed in the manifest key 'missing'")
            out_missing.extend(listed)

    # Verify the source files before writing anything.
    to_cut = []
    for entry in entries:
        snr = entry["snr_db"]
        if not any((snr is None and lv is None)
                   or (snr is not None and lv is not None
                       and float(snr) == float(lv)) for lv in levels):
            continue
        eid = entry["id"]
        hashes = nm.verify_folder_sums(mix_dir, [f"{eid}.dat", f"{eid}.hea"])
        to_cut.append((entry, hashes))

    out_dir.mkdir(parents=True, exist_ok=True)
    written = []
    for entry, _hashes in to_cut:
        eid = entry["id"]
        data = np.fromfile(mix_dir / f"{eid}.dat", dtype="<i2")
        if data.size % 2 != 0:
            raise od.VerificationError(f"{eid}.dat has an odd byte count "
                                       "of int16 samples")
        sig0 = data[0::2]
        sig1 = data[1::2]
        if not np.array_equal(sig0, sig1):
            raise od.VerificationError(
                f"{eid}.dat signals are not two equal interleaved signals")
        for p in range(PHASES):
            drop = p * PHASE_SAMPLES
            counts = sig0[drop:]
            out_id = f"{eid}_s{p}"
            nm.write_output(out_dir, out_id, counts)
            written.append(out_id)
            out_entries.append({
                "id": out_id,
                "record": entry["record"],
                "noise": entry["noise"],
                "snr_db": entry["snr_db"],
                "phase": p,
                "offset_s": entry["offset_s"] + p,
            })

    if not written:
        raise od.VerificationError("no output could be written")

    sums = []
    for out_id in written:
        for ext in ("dat", "hea"):
            name = f"{out_id}.{ext}"
            sums.append(f"{od.sha256_file(out_dir / name)}  {name}")
    (out_dir / "SHA256SUMS.txt").write_text("\n".join(sums) + "\n",
                                            encoding="utf-8")

    out_manifest = {
        "tool": "stitch_score.py",
        "disclaimer": od.DISCLAIMER,
        "sha256_source_manifest": od.sha256_file(manifest_path),
        "entries": out_entries,
        "missing": out_missing,
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(out_manifest, indent=2) + "\n", encoding="utf-8")
    return out_manifest


# ---------------------------------------------------------------------------
# one loader for sessions: export, score and compare all use it
# ---------------------------------------------------------------------------

def load_sessions(scored_path):
    """Load the "windows" of a gate_score report into sessions, one per
    id in file order. Refusals: a start_ns that is not index * 6e9 and
    an event time that is not a whole ms (tolerance 1e-6). The events of
    a window that is not ACCEPTED become an empty list here, so stored
    events of a rejected window can never be used anywhere. Returns a
    list of (sid, windows); a window is {"index", "result", "observed",
    "events"} with events in absolute session ms."""
    scored_path = Path(scored_path)
    if not scored_path.is_file():
        raise od.VerificationError(f"missing {scored_path}")
    report = json.loads(scored_path.read_text(encoding="utf-8"))
    raw = report.get("windows")
    if not raw:
        raise od.VerificationError("scored JSON has no windows")
    groups = []
    for w in raw:
        if groups and groups[-1][0] == w["id"]:
            groups[-1][1].append(w)
        else:
            groups.append((w["id"], [w]))
    out = []
    for sid, ws in groups:
        windows = []
        for index, w in enumerate(ws):
            start_ns = w["start_ns"]
            if not isinstance(start_ns, int) \
                    or start_ns != index * EXPORT_STEP_NS:
                raise od.VerificationError(
                    f"{sid}: window {index} start_ns {start_ns!r} != "
                    f"{index * EXPORT_STEP_NS}")
            events = []
            if w["result"] == "ACCEPTED":
                start_ms_ = start_ns // 1_000_000
                for ev in w["events"] or []:
                    ms = float(ev) * 1000.0
                    if abs(ms - round(ms)) > MS_TOL:
                        raise od.VerificationError(
                            f"{sid}: event {ev!r} s of window {index} is "
                            "not a whole ms")
                    events.append(start_ms_ + int(round(ms)))
            windows.append({"index": index, "result": w["result"],
                            "observed": w["result"] == "ACCEPTED",
                            "events": events})
        out.append((sid, windows))
    return out


def export(scored_path, out_txt) -> str:
    """Write the replay exchange format. The refusals of load_sessions
    (start_ns, whole ms) apply here too."""
    out_txt = Path(out_txt)
    if out_txt.exists():
        raise od.VerificationError(f"{out_txt} already exists")
    lines = []
    for sid, ws in load_sessions(scored_path):
        lines.append(f"F {sid} {len(ws)}")
        for w in ws:
            if w["result"] != "ACCEPTED":
                lines.append(f"W {w['index']} U")
                continue
            joined = ",".join(str(t) for t in w["events"])
            lines.append(f"W {w['index']} A {joined}" if joined
                         else f"W {w['index']} A")
    text = "\n".join(lines) + "\n"
    out_txt.write_text(text, encoding="utf-8")
    return text


# ---------------------------------------------------------------------------
# Reference rule: settling and stitching
# ---------------------------------------------------------------------------

def settle_and_observed(windows, mode: str):
    """Return (settle, observed) for one mode; the only place where the
    two are derived, so every caller sees the same windows.

    mode prompt: every window settles at its end 6000k + 10000 and every
    ACCEPTED window is observed.
    mode late: U settles at end; an ACCEPTED window with k % 7 == 3 never
    answers, becomes unobserved and settles at end + 12000; other
    ACCEPTED windows settle at end +
    [0, 3000, 11000, 1000, 12000, 7000][k % 6].
    """
    settle = []
    observed = []
    for k, w in enumerate(windows):
        end = k * STRIDE_MS + WIN_MS
        accepted = w["result"] == "ACCEPTED"
        if mode == "prompt":
            settle.append(end)
            observed.append(accepted)
        elif mode == "late":
            if not accepted:
                settle.append(end)
                observed.append(False)
            elif k % 7 == 3:
                settle.append(end + NEVER_ANSWER_SETTLE_MS)
                observed.append(False)
            else:
                settle.append(end + LATE_OFFSETS_MS[k % 6])
                observed.append(True)
        else:
            raise od.VerificationError(f"unknown mode {mode!r}")
    return settle, observed


def stitch(windows, settle, observed, M: int) -> dict:
    """Stitch per protocol rules 2 to 7. windows: list of dicts with
    index, result, observed and events (all event times of the window,
    session ms, integer; an unobserved window may still store events,
    they are never used). settle and observed come from
    settle_and_observed for the same mode. Returns
    {"events", "suppressed", "recovered", "unpaired_outside"}; a
    released event is {"time", "source", "owner", "basis",
    "uncertainty", "release"}, sorted by time over the whole session.

    Pairing at a boundary B between observed k and k+1: candidates are
    ALL events of k and of k+1 in [B-2000, B+2000), distance <= M,
    ordered by (distance, event order in k, event order in k+1), taken
    greedily one to one. Pair a (k), b (k+1): a < B <= b releases a and
    suppresses b; b < B <= a releases a only, recovered with owner k+1;
    both on the left releases a (owner k); both on the right releases b
    (owner k+1). An unpaired event is released only when its source owns
    it; every other event that is not released is counted in
    unpaired_outside.
    """
    n = len(windows)
    if any(w["index"] != k for k, w in enumerate(windows)):
        raise od.VerificationError("windows must carry index 0..n-1")

    # prefix maxima of settle: max over 0..k
    pre = []
    run = None
    for s in settle:
        run = s if run is None else max(run, s)
        pre.append(run)

    def release_of(k: int, held: bool) -> int:
        # held: a of source k that is recovered, or an owned event of k
        # in [B-M, B) of its right boundary: max settle over 0..min(k+1,
        # n-1); every other event: max settle over 0..k.
        if held:
            return pre[min(k + 1, n - 1)]
        return pre[k]

    # Pair at every boundary whose two windows are both observed.
    pair_release = {}   # (source, time) -> (owner, boundary, distance)
    suppressed = []     # owned events removed by pairing
    recovered = []      # released foreign events, owner is the pair side
    for k in range(n - 1):
        if not (observed[k] and observed[k + 1]):
            continue
        B = boundary_ms(k)
        lo, hi = B - CAND_HALF_MS, B + CAND_HALF_MS
        a_list = [(i, t) for i, t in enumerate(windows[k]["events"])
                  if lo <= t < hi]
        b_list = [(i, t) for i, t in enumerate(windows[k + 1]["events"])
                  if lo <= t < hi]
        cand = []
        for ai, (_ai_i, a) in enumerate(a_list):
            for bi, (_bi_i, b) in enumerate(b_list):
                d = abs(a - b)
                if d <= M:
                    cand.append((d, ai, bi))
        cand.sort()
        used_a, used_b = set(), set()
        for d, ai, bi in cand:
            if ai in used_a or bi in used_b:
                continue
            used_a.add(ai)
            used_b.add(bi)
            a = a_list[ai][1]
            b = b_list[bi][1]
            if a < B <= b:
                # duplicate: a is released by k, b is suppressed.
                pair_release[(k, a)] = (k, B, d)
                suppressed.append({"time": b, "source": k + 1,
                                   "owner": owner_of(b)})
            elif b < B <= a:
                # a is released once, recovered with owner k+1; b is not
                # released.
                pair_release[(k, a)] = (k + 1, B, d)
                recovered.append({"time": a, "source": k, "owner": k + 1})
            elif a < B and b < B:
                # both on the left: a (owner k) is released; b is not.
                pair_release[(k, a)] = (k, B, d)
            else:
                # both on the right: b (owner k+1) is released; a is not.
                pair_release[(k + 1, b)] = (k + 1, B, d)

    suppressed_set = {(s["source"], s["time"]) for s in suppressed}

    def basis_of(source: int, owner: int, t: int):
        """Basis of a released event, looking at the zones [B-M, B+M) of
        the two boundaries of its OWNER's span."""
        for B, other in ((boundary_ms(owner - 1), owner - 1),
                         (boundary_ms(owner), owner + 1)):
            if not (B - M <= t < B + M):
                continue
            pr = pair_release.get((source, t))
            if pr is not None and pr[1] == B:
                return "AGREED", pr[2]
            if 0 <= other < n and observed[other]:
                return "NOT_AGREED", None
            return "NEIGHBOUR_UNOBSERVED", None
        return "INTERIOR", None

    events_out = []
    unpaired_outside = 0
    for k, w in enumerate(windows):
        if not observed[k]:
            continue    # an unobserved window releases nothing
        for t in w["events"]:
            if (k, t) in suppressed_set:
                continue
            pr = pair_release.get((k, t))
            if pr is not None:
                owner, B, _d = pr
                basis, unc = basis_of(k, owner, t)
                held = owner != k or (B - M <= t < B)
                events_out.append({"time": t, "source": k, "owner": owner,
                                   "basis": basis, "uncertainty": unc,
                                   "release": release_of(k, held)})
                continue
            lo, hi = owned_span(k)
            if lo <= t < hi:
                # unpaired, owned by its source: released.
                basis, unc = basis_of(k, k, t)
                held = (k < n - 1
                        and boundary_ms(k) - M <= t < boundary_ms(k))
                events_out.append({"time": t, "source": k, "owner": k,
                                   "basis": basis, "uncertainty": unc,
                                   "release": release_of(k, held)})
            else:
                # not released: outside, in a zone, or next to an
                # unobserved window; only counted.
                unpaired_outside += 1

    # order: by time over the whole session
    events_out.sort(key=lambda e: e["time"])
    return {"events": events_out, "suppressed": suppressed,
            "recovered": recovered, "unpaired_outside": unpaired_outside}


def event_line(eid: str, mode: str, e: dict) -> str:
    """E id mode time source owner basis uncertainty release."""
    unc = "-" if e["uncertainty"] is None else str(e["uncertainty"])
    return (f"E {eid} {mode} {e['time']} {e['source']} {e['owner']} "
            f"{e['basis']} {unc} {e['release']}")


# ---------------------------------------------------------------------------
# Matching against annotated beats (bisect candidate search)
# ---------------------------------------------------------------------------

def match_bisect(events_ms, beats_ms_sorted, tol_ms=MATCH_TOL_MS):
    """One-to-one matching within tol_ms, order (distance, event index,
    beat index). Candidates come from bisect, not a full double loop.
    Beat indices are indices into the full sorted beat list. Returns
    (matched_events set, matched_beats set)."""
    pairs = []
    for ei, e in enumerate(events_ms):
        lo = bisect.bisect_left(beats_ms_sorted, e - tol_ms)
        hi = bisect.bisect_right(beats_ms_sorted, e + tol_ms)
        for ri in range(lo, hi):
            pairs.append((abs(e - beats_ms_sorted[ri]), ei, ri))
    pairs.sort()
    used_e, used_r = set(), set()
    for _d, ei, ri in pairs:
        if ei in used_e or ri in used_r:
            continue
        used_e.add(ei)
        used_r.add(ri)
    return used_e, used_r


def nearest_beat_index(e: int, beats_ms_sorted):
    """Index of the nearest annotated beat, or None."""
    if not beats_ms_sorted:
        return None
    pos = bisect.bisect_left(beats_ms_sorted, e)
    best = None
    for ri in (pos - 1, pos):
        if 0 <= ri < len(beats_ms_sorted):
            d = abs(e - beats_ms_sorted[ri])
            if best is None or d < best[0]:
                best = (d, ri)
    return best[1]


def s1_violations(stitched, plain, observed, M: int) -> int:
    """S1 invariant violations of one stitched stream, computed from the
    streams and not from stitch internals. plain: list of (source, time)
    owned events of the observed windows; observed: the observation list
    of the mode the stream was stitched in."""
    n = len(observed)
    evs = stitched["events"]
    v = 0
    # times ascend over the whole session
    if any(evs[i]["time"] < evs[i - 1]["time"]
           for i in range(1, len(evs))):
        v += 1
    # release times never decrease along that order
    if any(evs[i]["release"] < evs[i - 1]["release"]
           for i in range(1, len(evs))):
        v += 1
    # no event in the owned span of an unobserved window or outside all
    # spans
    for e in evs:
        o = e["owner"]
        if o is None or not (0 <= o < n) or not observed[o]:
            v += 1
        elif not (owned_span(o)[0] <= e["time"] < owned_span(o)[1]):
            v += 1
    # len(released) = len(plain) - suppressed + recovered
    if (len(evs) != len(plain) - len(stitched["suppressed"])
            + len(stitched["recovered"])):
        v += 1
    # the multiset released - plain and plain - released lie within M of
    # a boundary between two observed windows
    bounds_obs = [boundary_ms(k) for k in range(n - 1)
                  if observed[k] and observed[k + 1]]
    rel_c = Counter(e["time"] for e in evs)
    plain_c = Counter(t for _k, t in plain)
    for t in list((rel_c - plain_c).elements()) \
            + list((plain_c - rel_c).elements()):
        if not any(abs(t - B) <= M for B in bounds_obs):
            v += 1
    # no plain event of k before its right boundary is missing, except
    # one that is owned by k and was suppressed as b at its LEFT
    # boundary (t >= left boundary and t <= left boundary + M)
    for k, t in plain:
        if t < boundary_ms(k) and rel_c[t] == 0:
            left = boundary_ms(k - 1) if k >= 1 else None
            if not (left is not None and left <= t <= left + M):
                v += 1
    return v


def session_metrics(windows, beats_ms, M: int) -> dict:
    """All counts for one session at one M. beats_ms: all annotated beats
    of the record in session ms (also negative). Reference beats are
    kept as indices into the full sorted beat list everywhere, never as
    times, so an index mix-up cannot pass unnoticed."""
    beats_sorted = sorted(beats_ms)
    n = len(windows)
    observed = [w["observed"] for w in windows]

    def owned_events_of(w_list, obs):
        out = []
        for k, w in enumerate(w_list):
            if not obs[k]:
                continue
            lo, hi = owned_span(k)
            for t in w["events"]:
                if lo <= t < hi:
                    out.append((k, t))
        return out

    plain = owned_events_of(windows, observed)
    plain_times = [t for _k, t in plain]

    # Reference beats: annotated beats in the owned spans of observed
    # windows, as indices into the full sorted beat list. Both streams
    # use the same set; matching runs against ALL annotated beats, so an
    # event matched to a beat of an unobserved span is not false.
    ref_idx = [i for i, t in enumerate(beats_sorted)
               if any(lo <= t < hi for lo, hi in
                      (owned_span(k) for k in range(n)
                       if observed[k]))]

    boundaries_obs = [k for k in range(n - 1)
                      if observed[k] and observed[k + 1]]

    def near_boundary(t, bound=300):
        return any(abs(t - boundary_ms(k)) <= bound for k in boundaries_obs)

    def stream_counts(events):
        m_e, m_r = match_bisect(events, beats_sorted)
        missed = [i for i in ref_idx if i not in m_r]
        false = [i for i, _e in enumerate(events) if i not in m_e]
        false_times = [events[i] for i in false]
        missed_times = [beats_sorted[i] for i in missed]
        return {"false": len(false), "missed": len(missed),
                "false_within_300": sum(1 for t in false_times
                                        if near_boundary(t)),
                "missed_within_300": sum(1 for t in missed_times
                                         if near_boundary(t)),
                "matched_refs": m_r, "matched_events": m_e}

    plain_stats = stream_counts(plain_times)

    # Stitched stream, prompt mode for scoring; both modes for S1 and S5.
    prompt_settle, prompt_obs = settle_and_observed(windows, "prompt")
    stitched = stitch(windows, prompt_settle, prompt_obs, M)
    st_times = [e["time"] for e in stitched["events"]]
    stitched_stats = stream_counts(st_times)

    rel_counter = Counter(st_times)
    plain_counter = Counter(plain_times)

    # sorted owned times per source, for the bisect scans below
    plain_by_src = {}
    for k, t in plain:
        plain_by_src.setdefault(k, []).append(t)
    for v in plain_by_src.values():
        v.sort()

    # Duplicates: an event of k and one of k+1, each owned by its window,
    # with the same nearest annotated beat, both within 150 ms of it.
    # Fixed when one of the two is not released. Only beats and events
    # near B are looked at, by bisect.
    dup_total = dup_fixed = 0
    for k in boundaries_obs:
        B = boundary_ms(k)
        left = plain_by_src.get(k, [])
        right = plain_by_src.get(k + 1, [])
        left_near = left[bisect.bisect_left(left, B - 2 * MATCH_TOL_MS):
                         bisect.bisect_left(left, B)]
        right_near = right[bisect.bisect_left(right, B):
                           bisect.bisect_right(right, B + 2 * MATCH_TOL_MS)]
        for t in left_near:
            ri = nearest_beat_index(t, beats_sorted)
            if ri is None or abs(t - beats_sorted[ri]) > MATCH_TOL_MS:
                continue
            for u in right_near:
                rj = nearest_beat_index(u, beats_sorted)
                if rj != ri or abs(u - beats_sorted[ri]) > MATCH_TOL_MS:
                    continue
                dup_total += 1
                if (plain_counter[t] > rel_counter[t]
                        or plain_counter[u] > rel_counter[u]):
                    dup_fixed += 1

    # Lost beat: a beat within 150 ms of an event a >= B of k and of an
    # event b < B of k+1, unmatched in the plain stream. Fixed when it is
    # matched in the stitched stream. Each beat counts at most once per
    # boundary; beats and events near B come from bisect.
    lost_total = lost_fixed = 0
    for k in boundaries_obs:
        B = boundary_ms(k)
        a_all = sorted(windows[k]["events"])
        b_all = sorted(windows[k + 1]["events"])
        a_near = a_all[bisect.bisect_left(a_all, B):
                       bisect.bisect_right(a_all, B + 2 * MATCH_TOL_MS)]
        b_hi = bisect.bisect_left(b_all, B)
        b_near = b_all[bisect.bisect_left(b_all,
                                          B - 2 * MATCH_TOL_MS):b_hi]
        bl = bisect.bisect_left(beats_sorted, B - MATCH_TOL_MS)
        bh = bisect.bisect_right(beats_sorted, B + MATCH_TOL_MS)
        for i in range(bl, bh):
            bt = beats_sorted[i]
            if i in plain_stats["matched_refs"]:
                continue
            if not any(abs(bt - a) <= MATCH_TOL_MS for a in a_near):
                continue
            if not any(abs(bt - b) <= MATCH_TOL_MS for b in b_near):
                continue
            lost_total += 1
            if i in stitched_stats["matched_refs"]:
                lost_fixed += 1

    # Harmed beat: a reference index matched in plain, unmatched in
    # stitched.
    harmed = sum(1 for i in ref_idx
                 if i in plain_stats["matched_refs"]
                 and i not in stitched_stats["matched_refs"])

    # Exposure: two counters over neighbouring annotated beat pairs on
    # two sides of a boundary between two observed windows: q - p < M and
    # q - p < 300 ms. Only beats near B, by bisect.
    exposure_lt_m = exposure_lt_300 = 0
    for k in boundaries_obs:
        B = boundary_ms(k)
        ps = beats_sorted[bisect.bisect_left(beats_sorted,
                                             B - EXPOSURE_NEAR_MS + 1):
                          bisect.bisect_left(beats_sorted, B)]
        qs = beats_sorted[bisect.bisect_left(beats_sorted, B):
                          bisect.bisect_left(beats_sorted,
                                             B + EXPOSURE_NEAR_MS)]
        for p in ps:
            for q in qs:
                if q - p < M:
                    exposure_lt_m += 1
                if q - p < EXPOSURE_NEAR_MS:
                    exposure_lt_300 += 1

    # S1 invariants in both modes, computed here from the streams.
    s1_prompt = s1_violations(stitched, plain, prompt_obs, M)
    late_settle, late_obs = settle_and_observed(windows, "late")
    stitched_late = stitch(windows, late_settle, late_obs, M)
    s1_late = s1_violations(stitched_late, owned_events_of(windows, late_obs),
                            late_obs, M)

    # S5 delay bounds from the release field only: prompt with 8000 + M,
    # late with 20000 + M. The late plain stream uses the windows as
    # observed in mode late.
    s5_prompt = sum(1 for e in stitched["events"]
                    if e["release"] - e["time"] > PROMPT_DELAY_MS + M)
    s5_late = sum(1 for e in stitched_late["events"]
                  if e["release"] - e["time"] > ALWAYS_DELAY_MS + M)

    # |a - b| of AGREED events as a histogram by ms.
    hist = Counter(e["uncertainty"] for e in stitched["events"]
                   if e["basis"] == "AGREED")
    agreed_ms = {str(d): hist[d] for d in sorted(hist)}

    return {
        "duplicates": {"total": dup_total, "fixed": dup_fixed},
        "lost": {"total": lost_total, "fixed": lost_fixed},
        "harmed": harmed,
        "exposure": {"lt_m": exposure_lt_m,
                     "lt_300": exposure_lt_300},
        "plain": {k: plain_stats[k] for k in
                  ("false", "missed", "false_within_300",
                   "missed_within_300")},
        "stitched": {k: stitched_stats[k] for k in
                     ("false", "missed", "false_within_300",
                      "missed_within_300")},
        "s1_prompt": s1_prompt,
        "s1_late": s1_late,
        "s5_prompt": s5_prompt,
        "s5_late": s5_late,
        "agreed_ms": agreed_ms,
    }


def level_key(entry) -> str:
    return "none" if entry["snr_db"] is None else str(entry["snr_db"])


def score(mix_dir, scored_path, ecg_dir, ms, out_json) -> dict:
    """Score every entry of the cut manifest at every M, pooled per level
    and per record and level. No verdict is printed."""
    mix_dir = Path(mix_dir)
    scored_path = Path(scored_path)
    ecg_dir = Path(ecg_dir)
    out_json = Path(out_json)
    if out_json.exists():
        raise od.VerificationError(f"{out_json} already exists")
    manifest_path = mix_dir / "manifest.json"
    if not manifest_path.is_file():
        raise od.VerificationError(f"missing {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = manifest.get("entries")
    if not entries:
        raise od.VerificationError("manifest has no entries")

    sessions = dict(load_sessions(scored_path))
    entries_out = []
    records_pool = {}
    level_pool = {}
    for entry in entries:
        eid = entry["id"]
        if eid not in sessions:
            raise od.VerificationError(f"scored JSON has no windows for {eid}")
        windows = sessions[eid]
        atr_path = Path(ecg_dir) / f"{entry['record']}.atr"
        if not atr_path.is_file():
            raise od.VerificationError(f"missing {atr_path}")
        beats_ms = [int(round(1000.0 * (t - float(entry["offset_s"]))))
                    for t in od.decode_annotations(atr_path.read_bytes(), RATE)]
        per_m = {}
        for M in ms:
            per_m[str(M)] = session_metrics(windows, beats_ms, M)
        entries_out.append({"id": eid, "record": entry["record"],
                            "snr_db": entry["snr_db"],
                            "phase": entry.get("phase"), "per_m": per_m})
        rec = records_pool.setdefault(str(entry["record"]), {})
        lv = level_key(entry)
        bucket = rec.setdefault(lv, {str(M): [] for M in ms})
        for M in ms:
            bucket[str(M)].append(per_m[str(M)])
        lp = level_pool.setdefault(lv, {str(M): [] for M in ms})
        for M in ms:
            lp[str(M)].append(per_m[str(M)])

    def pool_bucket(buckets):
        out = {}
        for lv, per_m in buckets.items():
            out[lv] = {}
            for mk, metrics_list in per_m.items():
                merged = {}
                for key in ("duplicates", "lost"):
                    merged[key] = {
                        "total": sum(m[key]["total"] for m in metrics_list),
                        "fixed": sum(m[key]["fixed"] for m in metrics_list)}
                for key in ("harmed", "s1_prompt", "s1_late",
                            "s5_prompt", "s5_late"):
                    merged[key] = sum(m[key] for m in metrics_list)
                merged["exposure"] = {
                    "lt_m": sum(m["exposure"]["lt_m"]
                                for m in metrics_list),
                    "lt_300": sum(m["exposure"]["lt_300"]
                                  for m in metrics_list)}
                for stream in ("plain", "stitched"):
                    merged[stream] = {
                        kk: sum(m[stream][kk] for m in metrics_list)
                        for kk in ("false", "missed", "false_within_300",
                                   "missed_within_300")}
                hist = Counter()
                for m in metrics_list:
                    for d, c in m["agreed_ms"].items():
                        hist[int(d)] += c
                merged["agreed_ms"] = {str(d): hist[d]
                                       for d in sorted(hist)}
                out[lv][mk] = merged
        return out

    report = {
        "tool": "stitch_score.py",
        "disclaimer": od.DISCLAIMER,
        "sha256": {"manifest": od.sha256_file(manifest_path),
                   "scored": od.sha256_file(scored_path)},
        "entries": entries_out,
        "records": {rec: pool_bucket(levels)
                    for rec, levels in records_pool.items()},
        "pooled": pool_bucket(level_pool),
    }
    out_json.write_text(json.dumps(report, indent=2) + "\n",
                        encoding="utf-8")
    return report


# ---------------------------------------------------------------------------
# compare: reference lines against the Kotlin output
# ---------------------------------------------------------------------------

def reference_lines(scored_path, M: int):
    """Reference E lines: per session in file order, all lines of mode
    prompt, then all lines of mode late, each ascending in time."""
    lines = []
    for sid, windows in load_sessions(scored_path):
        for mode in ("prompt", "late"):
            settle, observed = settle_and_observed(windows, mode)
            st = stitch(windows, settle, observed, M)
            for e in st["events"]:
                lines.append(event_line(sid, mode, e))
    return lines


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Reference stitcher and scorer for ECG window "
                    "boundaries")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_cut = sub.add_parser("cut")
    p_cut.add_argument("--mix", required=True)
    p_cut.add_argument("--out", required=True)
    p_cut.add_argument("--levels", required=True)

    p_exp = sub.add_parser("export")
    p_exp.add_argument("--scored", required=True)
    p_exp.add_argument("--out", required=True)

    p_sc = sub.add_parser("score")
    p_sc.add_argument("--mix", required=True)
    p_sc.add_argument("--scored", required=True)
    p_sc.add_argument("--ecg-dir", required=True)
    p_sc.add_argument("--m", required=True)
    p_sc.add_argument("--out", required=True)

    p_cmp = sub.add_parser("compare")
    p_cmp.add_argument("--scored", required=True)
    p_cmp.add_argument("--m", required=True, type=int)
    p_cmp.add_argument("--kotlin", required=True)

    args = parser.parse_args(argv)
    try:
        if args.cmd == "cut":
            levels = nm.parse_levels(args.levels)
            cut(Path(args.mix), Path(args.out), levels)
        elif args.cmd == "export":
            export(args.scored, args.out)
        elif args.cmd == "score":
            try:
                ms = [int(t) for t in args.m.split(",") if t.strip()]
            except ValueError as exc:
                raise od.VerificationError(f"bad --m {args.m!r}") from exc
            if not ms:
                raise od.VerificationError("no M given")
            score(args.mix, args.scored, args.ecg_dir, ms, args.out)
        elif args.cmd == "compare":
            ref = reference_lines(args.scored, args.m)
            kotlin = Path(args.kotlin)
            if not kotlin.is_file():
                raise od.VerificationError(f"missing {kotlin}")
            got = [ln for ln in
                   kotlin.read_text(encoding="utf-8").splitlines() if ln]
            diffs = [i for i in range(max(len(ref), len(got)))
                     if (ref[i] if i < len(ref) else None)
                     != (got[i] if i < len(got) else None)]
            print(f"reference lines: {len(ref)}")
            print(f"kotlin lines: {len(got)}")
            print(f"different positions: {len(diffs)}")
            if diffs:
                i = diffs[0]
                print(f"first difference at {i}: "
                      f"reference {ref[i] if i < len(ref) else '<none>'!r} "
                      f"kotlin {got[i] if i < len(got) else '<none>'!r}")
                return 2
        return 0
    except od.VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())