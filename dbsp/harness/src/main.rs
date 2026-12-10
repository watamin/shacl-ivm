//! Drives the Feldera-compiled SHACL circuit directly (no pipeline manager).
//!
//! shaclbench --dir WL --workers N --warmup W --max-batches M --label L [--out FILE] [--check 0,20,200]
//!
//! WL is a directory written by shivm.feldera.FelderaPrep (terms.tsv, data.bin, stream.tsv, meta.tsv,
//! oracle-bK.tsv). Per batch the timed region covers: term -> id mapping of the batch's triples, computation
//! of the effective change (set semantics: G' = (G \ Del) u Ins), pushing +-1 weights into the TRIPLE input,
//! transaction() (= one DBSP step), and folding the REPORT output delta into the maintained report (a hash map tuple -> multiplicity).

use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::{BufRead, BufReader, Read, Write};
use std::time::Instant;

use dbsp::algebra::F64;
use dbsp::circuit::CircuitConfig;
use dbsp::typed_batch::IndexedZSetReader;
use dbsp::utils::{Tup3, Tup4, Tup8};
use feldera_sqllib::SqlString;

type Triple = (i64, i64, i64);
type Row = (i64, i64, i32, i64);

fn unesc(s: &str) -> String {
    if !s.contains('\\') {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len());
    let mut it = s.chars();
    while let Some(c) = it.next() {
        if c == '\\' {
            match it.next() {
                Some('t') => out.push('\t'),
                Some('n') => out.push('\n'),
                Some('r') => out.push('\r'),
                Some('\\') => out.push('\\'),
                Some(o) => { out.push('\\'); out.push(o); }
                None => out.push('\\'),
            }
        } else {
            out.push(c);
        }
    }
    out
}

fn vm_hwm_mb() -> f64 {
    let s = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    for l in s.lines() {
        if l.starts_with("VmHWM") {
            let kb: f64 = l.split_whitespace().nth(1).unwrap_or("0").parse().unwrap_or(0.0);
            return kb / 1024.0;
        }
    }
    0.0
}

fn vm_rss_mb() -> f64 {
    let s = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    for l in s.lines() {
        if l.starts_with("VmRSS") {
            let kb: f64 = l.split_whitespace().nth(1).unwrap_or("0").parse().unwrap_or(0.0);
            return kb / 1024.0;
        }
    }
    0.0
}

struct Batch {
    del: Vec<[String; 3]>,
    ins: Vec<[String; 3]>,
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut a: HashMap<String, String> = HashMap::new();
    let mut i = 1;
    while i < args.len() {
        a.insert(args[i].trim_start_matches("--").to_string(), args.get(i + 1).cloned().unwrap_or_default());
        i += 2;
    }
    let dir = a.get("dir").expect("--dir").clone();
    let workers: usize = a.get("workers").map(|s| s.parse().unwrap()).unwrap_or(1);
    let warmup: usize = a.get("warmup").map(|s| s.parse().unwrap()).unwrap_or(5);
    let max_batches: usize = a.get("max-batches").map(|s| s.parse().unwrap()).unwrap_or(1_000_000);
    let label = a.get("label").cloned().unwrap_or_default();
    let checks: Vec<usize> = a.get("check").map(|s| s.split(',').filter(|x| !x.is_empty()).map(|x| x.parse().unwrap()).collect()).unwrap_or_default();

    // ---------------------------------------------------------------- load prepared files (not timed)
    let tl = Instant::now();
    let mut nt: Vec<String> = Vec::new();
    let mut ids: HashMap<String, i64> = HashMap::new();
    let mut term_rows: Vec<Tup8<i64, i32, i32, Option<F64>, Option<SqlString>, i32, Option<SqlString>, SqlString>> = Vec::new();
    {
        let f = BufReader::with_capacity(1 << 20, std::fs::File::open(format!("{dir}/terms.tsv")).unwrap());
        for line in f.lines() {
            let line = line.unwrap();
            let c: Vec<&str> = line.split('\t').collect();
            let id: i64 = c[0].parse().unwrap();
            let kind: i32 = c[2].parse().unwrap();
            let dtc: i32 = c[3].parse().unwrap();
            let num = if c[4].is_empty() { None } else { Some(F64::new(c[4].parse::<f64>().unwrap())) };
            let sstr = if c[5].is_empty() { None } else { Some(SqlString::from(unesc(c[5]))) };
            let len: i32 = c[6].parse().unwrap();
            let lex = if c[7].is_empty() { if kind == 2 { None } else { Some(SqlString::from(String::new())) } } else { Some(SqlString::from(unesc(c[7]))) };
            let lang = SqlString::from(unesc(c[8]));
            term_rows.push(Tup8::new(id, kind, dtc, num, sstr, len, lex, lang));
            debug_assert_eq!(id as usize, nt.len());
            ids.insert(c[1].to_string(), id);
            nt.push(unesc(c[1]));
        }
    }
    let mut data: Vec<Triple> = Vec::new();
    {
        let mut buf = Vec::new();
        std::fs::File::open(format!("{dir}/data.bin")).unwrap().read_to_end(&mut buf).unwrap();
        for ch in buf.chunks_exact(24) {
            let s = i64::from_le_bytes(ch[0..8].try_into().unwrap());
            let p = i64::from_le_bytes(ch[8..16].try_into().unwrap());
            let o = i64::from_le_bytes(ch[16..24].try_into().unwrap());
            data.push((s, p, o));
        }
    }
    let mut batches: Vec<Batch> = Vec::new();
    {
        let f = BufReader::with_capacity(1 << 20, std::fs::File::open(format!("{dir}/stream.tsv")).unwrap());
        let mut cur = Batch { del: vec![], ins: vec![] };
        for line in f.lines() {
            let line = line.unwrap();
            if line == "TX" {
                cur = Batch { del: vec![], ins: vec![] };
            } else if line == "TC" {
                batches.push(std::mem::replace(&mut cur, Batch { del: vec![], ins: vec![] }));
                if batches.len() >= warmup + max_batches {
                    break;
                }
            } else {
                let c: Vec<&str> = line.split('\t').collect();
                let t = [c[1].to_string(), c[2].to_string(), c[3].to_string()];
                if c[0] == "D" { cur.del.push(t) } else { cur.ins.push(t) }
            }
        }
    }
    let mut meta: Vec<(String, String, String)> = Vec::new();
    {
        let f = BufReader::new(std::fs::File::open(format!("{dir}/meta.tsv")).unwrap());
        for line in f.lines() {
            let line = line.unwrap();
            let c: Vec<&str> = line.split('\t').collect();
            meta.push((c[1].to_string(), c[2].to_string(), c[3].to_string()));
        }
    }
    let load_s = tl.elapsed().as_secs_f64();
    eprintln!("loaded {} terms, {} triples, {} batches in {:.1} s", nt.len(), data.len(), batches.len(), load_s);

    // ---------------------------------------------------------------- build circuit and initialize
    let tb = Instant::now();
    let (mut handle, (h_triple, h_term, h_report, _h_err)) =
        shaclcirc::circuit(CircuitConfig::with_workers(workers)).expect("circuit");
    let build_ms = tb.elapsed().as_secs_f64() * 1e3;

    let mut report: HashMap<Row, i64> = HashMap::new();
    let mut graph: HashSet<Triple> = HashSet::with_capacity(data.len() * 2);
    let fold = |report: &mut HashMap<Row, i64>, h: &dbsp::OutputHandle<_>| -> (usize, usize) {
        let mut added = 0usize;
        let mut removed = 0usize;
        let snap = h.concat();
        for (k, _v, w) in snap.iter() {
            let k: Tup4<i64, i64, i32, i64> = k;
            let key = (k.0, k.1, k.2, k.3);
            if w > 0 { added += w as usize } else { removed += (-w) as usize }
            let e = report.entry(key).or_insert(0);
            *e += w;
            if *e == 0 {
                report.remove(&key);
            }
        }
        (added, removed)
    };

    let t0 = Instant::now();
    {
        let mut tv: Vec<_> = term_rows.into_iter().map(|r| dbsp::utils::Tup2(r, 1i64)).collect();
        h_term.append(&mut tv);
        let mut dv: Vec<_> = data.iter().map(|&(s, p, o)| dbsp::utils::Tup2(Tup3::new(s, p, o), 1i64)).collect();
        h_triple.append(&mut dv);
        for &t in &data {
            graph.insert(t);
        }
        drop(data);
        handle.transaction().expect("transaction");
        fold(&mut report, &h_report);
    }
    let init_ms = t0.elapsed().as_secs_f64() * 1e3;
    let rss_after_init = vm_rss_mb();
    let initial_results: i64 = report.values().sum();
    eprintln!("init {:.1} ms, {} results, rss {:.0} MB", init_ms, initial_results, rss_after_init);

    let render = |report: &HashMap<Row, i64>| -> BTreeMap<String, i64> {
        let mut out: BTreeMap<String, i64> = BTreeMap::new();
        for (&(f, v, c, pr), &w) in report {
            let (shape, comp, path) = &meta[c as usize];
            let path = if path == "@pred" { nt[pr as usize].clone() } else { path.clone() };
            let vs = if v < 0 { "-".to_string() } else { nt[v as usize].clone() };
            let line = format!("{}\t{}\t{}\t{}\t{}", nt[f as usize], path, vs, shape, comp).replace('\n', "\\n");
            *out.entry(line).or_insert(0) += w;
        }
        out
    };
    let mut check_results: Vec<String> = Vec::new();
    let mut all_ok = true;
    let mut do_check = |k: usize, report: &HashMap<Row, i64>, all_ok: &mut bool, check_results: &mut Vec<String>| {
        let path = format!("{dir}/oracle-b{k}.tsv");
        let Ok(f) = std::fs::File::open(&path) else { eprintln!("no oracle {path}"); return; };
        let mut exp: BTreeMap<String, i64> = BTreeMap::new();
        for line in BufReader::new(f).lines() {
            let line = line.unwrap();
            let (cnt, rest) = line.split_once('\t').unwrap();
            exp.insert(rest.to_string(), cnt.parse().unwrap());
        }
        let got = render(report);
        let mut diffs: Vec<String> = Vec::new();
        for (kx, &e) in &exp {
            let g = got.get(kx).copied().unwrap_or(0);
            if g != e { diffs.push(format!("expected x{e} got x{g}  {kx}")); }
        }
        for (kx, &g) in &got {
            if !exp.contains_key(kx) { diffs.push(format!("unexpected x{g}  {kx}")); }
        }
        let n_exp: i64 = exp.values().sum();
        let n_got: i64 = got.values().sum();
        eprintln!("check b={k}: expected {n_exp} results, got {n_got}, {} differing tuples", diffs.len());
        for d in diffs.iter().take(10) { eprintln!("  {d}"); }
        if !diffs.is_empty() {
            *all_ok = false;
            let mut w = std::fs::File::create(format!("{dir}/diff-b{k}.txt")).unwrap();
            for d in &diffs { writeln!(w, "{d}").unwrap(); }
        }
        check_results.push(format!("{{\"batch\":{k},\"expected\":{n_exp},\"got\":{n_got},\"diffTuples\":{}}}", diffs.len()));
    };
    if checks.contains(&0) { do_check(0, &report, &mut all_ok, &mut check_results); }

    // ---------------------------------------------------------------- replay the stream
    let mut lat: Vec<f64> = Vec::new();
    let mut eff_total = 0usize;
    let mut added_total = 0usize;
    let mut removed_total = 0usize;
    let mut buf: Vec<dbsp::utils::Tup2<Tup3<i64, i64, i64>, i64>> = Vec::new();
    let lookup = |ids: &HashMap<String, i64>, t: &[String; 3]| -> Triple {
        (
            *ids.get(&t[0]).unwrap_or_else(|| panic!("unknown term {}", t[0])),
            *ids.get(&t[1]).unwrap_or_else(|| panic!("unknown term {}", t[1])),
            *ids.get(&t[2]).unwrap_or_else(|| panic!("unknown term {}", t[2])),
        )
    };
    for (b, batch) in batches.iter().enumerate() {
        let t1 = Instant::now();
        let mut removed: HashSet<Triple> = HashSet::new();
        for t in &batch.del {
            let x = lookup(&ids, t);
            if graph.remove(&x) { removed.insert(x); }
        }
        let mut inserted: HashSet<Triple> = HashSet::new();
        for t in &batch.ins {
            let x = lookup(&ids, t);
            if removed.remove(&x) { graph.insert(x); continue; } // deleted and re-inserted: no change
            if graph.insert(x) { inserted.insert(x); }
        }
        for &(s, p, o) in &removed { buf.push(dbsp::utils::Tup2(Tup3::new(s, p, o), -1)); }
        for &(s, p, o) in &inserted { buf.push(dbsp::utils::Tup2(Tup3::new(s, p, o), 1)); }
        let eff = buf.len();
        h_triple.append(&mut buf);
        handle.transaction().expect("transaction");
        let (ad, rm) = fold(&mut report, &h_report);
        let el = t1.elapsed().as_secs_f64() * 1e3;
        if b >= warmup {
            lat.push(el);
            eff_total += eff;
            added_total += ad;
            removed_total += rm;
        }
        if checks.contains(&(b + 1)) { do_check(b + 1, &report, &mut all_ok, &mut check_results); }
    }
    // fixed per-step cost of the circuit: transactions with no input change
    let empty_steps: usize = a.get("empty-steps").map(|s| s.parse().unwrap()).unwrap_or(0);
    let mut empty_lat: Vec<f64> = Vec::new();
    for _ in 0..empty_steps {
        let t1 = Instant::now();
        handle.transaction().expect("transaction");
        fold(&mut report, &h_report);
        empty_lat.push(t1.elapsed().as_secs_f64() * 1e3);
    }
    empty_lat.sort_by(|x, y| x.partial_cmp(y).unwrap());
    let final_results: i64 = report.values().sum();
    let peak = vm_hwm_mb();
    let rss_end = vm_rss_mb();

    // ---------------------------------------------------------------- statistics (same quantile rule as Bench)
    let mut sorted = lat.clone();
    sorted.sort_by(|x, y| x.partial_cmp(y).unwrap());
    let n = sorted.len();
    let q = |p: f64| -> f64 { if n == 0 { 0.0 } else { sorted[std::cmp::min(n - 1, (n as f64 * p).round() as usize)] } };
    let mean = if n == 0 { 0.0 } else { sorted.iter().sum::<f64>() / n as f64 };
    let mut js = format!(
        "{{\"system\":\"feldera-dbsp\",\"label\":\"{}\",\"workers\":{},\"load_s\":{:.4},\"build_ms\":{:.4},\"init_ms\":{:.4},\"initialResults\":{},\"triples\":{},\"measuredBatches\":{}",
        label, workers, load_s, build_ms, init_ms, initial_results, graph.len(), n
    );
    if n > 0 {
        js += &format!(
            ",\"p50_ms\":{:.4},\"p95_ms\":{:.4},\"p99_ms\":{:.4},\"mean_ms\":{:.4},\"max_ms\":{:.4},\"meanEffective\":{:.4},\"meanResultsAdded\":{:.4},\"meanResultsRemoved\":{:.4}",
            q(0.5), q(0.95), q(0.99), mean, sorted[n - 1], eff_total as f64 / n as f64, added_total as f64 / n as f64, removed_total as f64 / n as f64
        );
    }
    js += &format!(",\"finalResults\":{},\"peakRssMB\":{:.0},\"rssAfterInitMB\":{:.0},\"rssEndMB\":{:.0}", final_results, peak, rss_after_init, rss_end);
    if !empty_lat.is_empty() {
        js += &format!(",\"emptyStep_p50_ms\":{:.4}", empty_lat[empty_lat.len() / 2]);
    }
    if !check_results.is_empty() {
        js += &format!(",\"checkEqualsOurs\":{},\"checks\":[{}]", all_ok, check_results.join(","));
    }
    js += "}";
    println!("{js}");
    if let Some(out) = a.get("out") {
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(out).unwrap();
        writeln!(f, "{js}").unwrap();
    }
    handle.kill().ok();
}
