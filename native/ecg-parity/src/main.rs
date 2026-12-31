//! ecg-parity: command-line ECG parity diagnostic (experimental, research only; the binary
//! embeds the research-only codec_v7 model, is never packaged in an APK and never
//! distributed). Runs `Codec::v7()` logits on fixed 40000-byte windows of f64le samples with
//! selectable kernels (`openecg_core::codec::KERNELS`) and records a hash per computation
//! stage, so that two runs (e.g. desktop vs phone) can be compared stage by stage.
//!
//! Usage:
//!   ecg-parity run  <windows.f64le> <kernel bits> <stages.tsv> <logits.f32le> [first count]
//!   ecg-parity dump <windows.f64le> <kernel bits> <window> <sequence number> <out file>
//!   ecg-parity diff <a.tsv> <b.tsv>
//!
//! `run` writes one TSV line per trace event (window, sequence number, name, byte length,
//! FNV-1a 64 hash in hex; the first line per window is the input bytes, name "input") and the
//! logits as frame, beat, rhythm little-endian f32. `diff` exits 0 if all windows are equal,
//! 1 if not, 2 on a refusal. Bad user input prints a message and exits 2, never unwraps.

use openecg_core::codec::{self, Codec};
use std::fmt::Write as _;
use std::fs;
use std::path::Path;
use std::process::exit;
use std::sync::atomic::Ordering;

/// Each window is 40000 bytes: 5000 samples of f64, little-endian.
const WINDOW_BYTES: usize = 40000;

fn die(msg: &str) -> ! {
    eprintln!("ecg-parity: {msg}");
    exit(2);
}

fn read_file(path: &str) -> Vec<u8> {
    match fs::read(path) {
        Ok(v) => v,
        Err(e) => die(&format!("cannot read {path}: {e}")),
    }
}

/// FNV-1a, 64-bit.
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        h ^= b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

fn to_hex(h: u64) -> String {
    format!("{h:016x}")
}

/// Split a windows.f64le file into windows; refuses a partial window.
fn split_windows(data: &[u8]) -> Result<Vec<&[u8]>, String> {
    if data.is_empty() {
        return Err("input file is empty".into());
    }
    if data.len() % WINDOW_BYTES != 0 {
        return Err(format!(
            "input file is {} bytes, not a whole number of {WINDOW_BYTES}-byte windows",
            data.len()
        ));
    }
    Ok(data.chunks_exact(WINDOW_BYTES).collect())
}

fn window_samples(w: &[u8]) -> Vec<f64> {
    w.chunks_exact(8).map(|c| f64::from_le_bytes(c.try_into().unwrap_or([0; 8]))).collect()
}

/// Refuse a window with non-finite values.
fn check_finite(x: &[f64]) -> Result<(), String> {
    if let Some(i) = x.iter().position(|v| !v.is_finite()) {
        return Err(format!("window has a non-finite value at sample {i}"));
    }
    Ok(())
}

/// Run one window with the sink installed; returns (events, logits).
fn run_window(
    model: &Codec,
    bits: u8,
    x: &[f64],
) -> Result<(Vec<(&'static str, Vec<u8>)>, codec::Logits), String> {
    let events: std::rc::Rc<std::cell::RefCell<Vec<(&'static str, Vec<u8>)>>> =
        std::rc::Rc::new(std::cell::RefCell::new(Vec::new()));
    let sink_events = std::rc::Rc::clone(&events);
    codec::set_trace_sink(move |name, bytes| sink_events.borrow_mut().push((name, bytes.to_vec())));
    let out = (|| {
        codec::KERNELS.store(bits, Ordering::Relaxed);
        model.logits(x).map_err(|e| e.to_string())
    })();
    codec::clear_trace_sink();
    let events = events.take();
    Ok((events, out?))
}

fn parse_u8(s: &str, what: &str) -> u8 {
    match s.parse::<u8>() {
        Ok(v) => v,
        Err(_) => die(&format!("{what} '{s}' is not a number in 0..=255")),
    }
}

fn parse_usize(s: &str, what: &str) -> usize {
    match s.parse::<usize>() {
        Ok(v) => v,
        Err(_) => die(&format!("{what} '{s}' is not a number")),
    }
}

fn cmd_run(args: &[String]) {
    if args.len() < 4 || args.len() > 6 {
        die("usage: run <windows.f64le> <kernel bits> <stages.tsv> <logits.f32le> [first count]");
    }
    let (windows, bits_s, tsv_path, logits_path) = (args[0].as_str(), args[1].as_str(), args[2].as_str(), args[3].as_str());
    let first = args.get(4).map_or(0, |s| parse_usize(s, "first"));
    let count = args.get(5).map(|s| parse_usize(s, "count"));
    let bits = parse_u8(bits_s, "kernel bits");
    for p in [tsv_path, logits_path] {
        if Path::new(p).exists() {
            die(&format!("refusing to overwrite existing file {p}"));
        }
    }
    let data = read_file(windows);
    let windows = match split_windows(&data) {
        Ok(w) => w,
        Err(e) => die(&e),
    };
    let range = match select_range(windows.len(), first, count) {
        Ok(r) => r,
        Err(e) => die(&e),
    };
    let model = match Codec::v7() {
        Ok(m) => m,
        Err(e) => die(&e),
    };
    let mut tsv = String::new();
    let mut logits_out: Vec<u8> = Vec::new();
    for (i, w) in windows[range].iter().enumerate() {
        let wi = first + i;
        let x = window_samples(w);
        if let Err(e) = check_finite(&x) {
            die(&format!("window {wi}: {e}"));
        }
        let (events, logits) = match run_window(&model, bits, &x) {
            Ok(r) => r,
            Err(e) => die(&format!("window {wi}: {e}")),
        };
        for (name, v) in [("frame", &logits.frame), ("beat", &logits.beat), ("rhythm", &logits.rhythm)] {
            if !v.iter().all(|x| x.is_finite()) {
                die(&format!("window {wi}: non-finite value in the {name} logits"));
            }
        }
        let _ = writeln!(tsv, "{wi}\t0\tinput\t{}\t{}", w.len(), to_hex(fnv1a64(w)));
        for (seq, (name, bytes)) in events.iter().enumerate() {
            let _ = writeln!(tsv, "{wi}\t{}\t{}\t{}\t{}", seq + 1, name, bytes.len(), to_hex(fnv1a64(bytes)));
        }
        for v in logits.frame.iter().chain(&logits.beat).chain(&logits.rhythm) {
            logits_out.extend_from_slice(&v.to_le_bytes());
        }
    }
    if let Err(e) = fs::write(tsv_path, tsv) {
        die(&format!("cannot write {tsv_path}: {e}"));
    }
    if let Err(e) = fs::write(logits_path, logits_out) {
        die(&format!("cannot write {logits_path}: {e}"));
    }
}

/// Range of windows to run: all from `first` when count is None, otherwise exactly count
/// windows. Refuses first >= total, count 0 and first + count > total, without overflow.
fn select_range(total: usize, first: usize, count: Option<usize>) -> Result<std::ops::Range<usize>, String> {
    if first >= total {
        return Err(format!("first {first} exceeds the {total} windows"));
    }
    match count {
        None => Ok(first..total),
        Some(c) => {
            if c == 0 {
                return Err("count 0".into());
            }
            match first.checked_add(c) {
                Some(end) if end <= total => Ok(first..end),
                _ => Err(format!("first {first} + count {c} exceeds the {total} windows")),
            }
        }
    }
}

fn cmd_dump(args: &[String]) {
    if args.len() != 5 {
        die("usage: dump <windows.f64le> <kernel bits> <window> <sequence number> <out file>");
    }
    let (windows, bits_s, wi_s, seq_s, out_path) = (args[0].as_str(), args[1].as_str(), args[2].as_str(), args[3].as_str(), args[4].as_str());
    let (wi, seq) = (parse_usize(wi_s, "window"), parse_usize(seq_s, "sequence number"));
    let bits = parse_u8(bits_s, "kernel bits");
    if Path::new(out_path).exists() {
        die(&format!("refusing to overwrite existing file {out_path}"));
    }
    let data = read_file(windows);
    let windows = match split_windows(&data) {
        Ok(w) => w,
        Err(e) => die(&e),
    };
    let w = match windows.get(wi) {
        Some(w) => w,
        None => die(&format!("window {wi} does not exist ({} windows)", windows.len())),
    };
    let x = window_samples(w);
    if let Err(e) = check_finite(&x) {
        die(&format!("window {wi}: {e}"));
    }
    let model = match Codec::v7() {
        Ok(m) => m,
        Err(e) => die(&e),
    };
    let (events, _) = match run_window(&model, bits, &x) {
        Ok(r) => r,
        Err(e) => die(&format!("window {wi}: {e}")),
    };
    // Sequence numbers as in stages.tsv: 0 is the input, then the trace events.
    let bytes: &[u8] = if seq == 0 {
        w
    } else {
        match events.get(seq - 1) {
            Some((_, bytes)) => bytes,
            None => die(&format!("sequence number {seq} does not exist ({} events)", events.len())),
        }
    };
    if let Err(e) = fs::write(out_path, bytes) {
        die(&format!("cannot write {out_path}: {e}"));
    }
}

// --- diff ---------------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
struct Line {
    seq: u64,
    name: String,
    len: u64,
    hash: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Tsv {
    /// Window number per group, in file order.
    windows: Vec<u64>,
    /// Lines per window group, parallel to `windows`.
    groups: Vec<Vec<Line>>,
}

fn parse_tsv(text: &str) -> Result<Tsv, String> {
    let mut tsv = Tsv { windows: Vec::new(), groups: Vec::new() };
    for (i, line) in text.lines().enumerate() {
        if line.is_empty() {
            continue;
        }
        let f: Vec<&str> = line.split('\t').collect();
        if f.len() != 5 {
            return Err(format!("line {}: expected 5 tab-separated fields, got {}", i + 1, f.len()));
        }
        let num = |s: &str, what: &str| -> Result<u64, String> {
            s.parse().map_err(|_| format!("line {}: bad {what} '{s}'", i + 1))
        };
        let line = Line {
            seq: num(f[1], "sequence number")?,
            name: f[2].to_string(),
            len: num(f[3], "byte length")?,
            hash: f[4].to_string(),
        };
        let window = num(f[0], "window")?;
        if tsv.windows.last() == Some(&window) {
            match tsv.groups.last_mut() {
                Some(g) => g.push(line),
                None => return Err("internal: windows and groups are not parallel".into()),
            }
        } else {
            tsv.windows.push(window);
            tsv.groups.push(vec![line]);
        }
    }
    if tsv.windows.is_empty() {
        return Err("no lines".into());
    }
    Ok(tsv)
}

/// Per-window verdicts: first differing line (sequence number, name) and the number of
/// differing lines, or equality. Refuses different windows, names or counts.
fn compare(a: &Tsv, b: &Tsv) -> Result<Vec<String>, String> {
    if a.windows != b.windows {
        return Err(format!("different windows: {} vs {}", a.windows.len(), b.windows.len()));
    }
    let mut out = Vec::with_capacity(a.groups.len());
    for (i, (la, lb)) in a.groups.iter().zip(&b.groups).enumerate() {
        let w = a.windows[i];
        if la.len() != lb.len() {
            return Err(format!("window {w}: {} lines vs {}", la.len(), lb.len()));
        }
        if la.iter().map(|l| &l.name).ne(lb.iter().map(|l| &l.name)) {
            return Err(format!("window {w}: different event names"));
        }
        let first = (0..la.len()).position(|k| la[k] != lb[k]);
        match first {
            None => out.push(format!("window {w}: equal ({} lines)", la.len())),
            Some(k) => {
                let diff = la.iter().zip(lb).filter(|(x, y)| x != y).count();
                out.push(format!(
                    "window {w}: first difference at line {} '{}', {} of {} lines differ",
                    la[k].seq, la[k].name, diff, la.len()
                ));
            }
        }
    }
    Ok(out)
}

fn cmd_diff(args: &[String]) {
    if args.len() != 2 {
        die("usage: diff <a.tsv> <b.tsv>");
    }
    let a = parse_tsv(&String::from_utf8_lossy(&read_file(&args[0]))).unwrap_or_else(|e| die(&format!("{}: {e}", args[0])));
    let b = parse_tsv(&String::from_utf8_lossy(&read_file(&args[1]))).unwrap_or_else(|e| die(&format!("{}: {e}", args[1])));
    let out = match compare(&a, &b) {
        Ok(v) => v,
        Err(e) => die(&e),
    };
    let diff = out.iter().filter(|l| !l.contains(": equal (")).count();
    for l in &out {
        println!("{l}");
    }
    let equal = out.len() - diff;
    println!("summary: {} window(s), {equal} equal, {diff} differing", out.len());
    if diff == 0 {
        exit(0);
    }
    exit(1);
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        Some("run") => cmd_run(&args[1..]),
        Some("dump") => cmd_dump(&args[1..]),
        Some("diff") => cmd_diff(&args[1..]),
        _ => {
            eprintln!("ecg-parity (research only; not packaged, not distributed)");
            eprintln!("usage: ecg-parity run <windows.f64le> <kernel bits> <stages.tsv> <logits.f32le> [first count]");
            eprintln!("       ecg-parity dump <windows.f64le> <kernel bits> <window> <sequence number> <out file>");
            eprintln!("       ecg-parity diff <a.tsv> <b.tsv>");
            exit(2);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fnv_vectors() {
        assert_eq!(to_hex(fnv1a64(b"")), "cbf29ce484222325");
        assert_eq!(to_hex(fnv1a64(b"a")), "af63dc4c8601ec8c");
    }

    fn tsv(pairs: &[(&str, &str, &str)]) -> Tsv {
        Tsv {
            windows: vec![0],
            groups: vec![pairs
                .iter()
                .enumerate()
                .map(|(i, (name, len, hash))| Line {
                    seq: i as u64,
                    name: (*name).into(),
                    len: len.parse().unwrap(),
                    hash: (*hash).into(),
                })
                .collect()],
        }
    }

    #[test]
    fn diff_finds_first_difference() {
        let a = tsv(&[("input", "40000", "aa"), ("rank", "16", "bb"), ("tokens", "8", "cc")]);
        let b = tsv(&[("input", "40000", "aa"), ("rank", "16", "bb"), ("tokens", "8", "ff")]);
        let out = compare(&a, &b).unwrap();
        assert_eq!(out.len(), 1);
        assert!(out[0].contains("line 2 'tokens'"), "{}", out[0]);
        assert!(out[0].contains("1 of 3 lines differ"), "{}", out[0]);
        let same = compare(&a, &tsv(&[("input", "40000", "aa"), ("rank", "16", "bb"), ("tokens", "8", "cc")])).unwrap();
        assert!(same[0].starts_with("window 0: equal"), "{}", same[0]);
    }

    #[test]
    fn diff_refuses_unequal_shapes() {
        let a = tsv(&[("input", "40000", "aa"), ("rank", "16", "bb")]);
        let short = tsv(&[("input", "40000", "aa")]);
        assert!(compare(&a, &short).is_err());
        let renamed = tsv(&[("input", "40000", "aa"), ("other", "16", "bb")]);
        assert!(compare(&a, &renamed).is_err());
        let other_window = Tsv { windows: vec![1], groups: a.groups.clone() };
        assert!(compare(&a, &other_window).is_err());
    }

    #[test]
    fn select_range_checks() {
        assert_eq!(select_range(150, 0, None).unwrap(), 0..150);
        assert_eq!(select_range(150, 34, Some(1)).unwrap(), 34..35);
        assert_eq!(select_range(150, 34, None).unwrap(), 34..150);
        assert!(select_range(150, 150, None).is_err());
        assert!(select_range(150, 0, Some(0)).is_err());
        assert!(select_range(150, 149, Some(2)).is_err());
        assert!(select_range(150, 1, Some(usize::MAX)).is_err());
    }

    #[test]
    fn round_exact_rule() {
        assert_eq!(codec::round_exact(0.49999997), 0.0);
        assert_eq!(codec::round_exact(0.5), 1.0);
        assert_eq!(codec::round_exact(-0.5), -1.0);
        assert_eq!(codec::round_exact(-0.49999997), 0.0);
        assert_eq!(codec::round_exact(2.5), 3.0);
        assert_eq!(codec::round_exact(-127.0), -127.0);
    }
}