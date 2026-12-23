#!/usr/bin/env python3
"""
Phase 3 Evaluation Report Generator & Automated Performance/Allocation Regression Gate.

Reads an eval-result.json produced by BenchmarkServerHarness (-Dmcfjit.bench.run=true),
computes rigorous statistics (Mean, P50, P95, P99, Max, StdDev, 95% CI, Warmup P99,
Server-thread Heap Allocation KB/tick & reduction %, Geomean speedup, Entity Scaling curve,
and Advancement Trigger speedup), checks 100% bit-exact parity, and optionally gates
against a saved baseline JSON.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
from typing import Any, Dict, List, Optional, Tuple


def percentile(sorted_vals: List[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    idx = (p / 100.0) * (len(sorted_vals) - 1)
    lo = int(math.floor(idx))
    hi = min(len(sorted_vals) - 1, lo + 1)
    frac = idx - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def summarize_ns(ns_list: List[int]) -> Dict[str, float]:
    if not ns_list:
        return {
            "n": 0, "mean_ms": 0.0, "p50_ms": 0.0, "p95_ms": 0.0,
            "p99_ms": 0.0, "max_ms": 0.0, "stddev_ms": 0.0, "ci95_ms": 0.0,
        }
    ms = [x / 1_000_000.0 for x in ns_list]
    n = len(ms)
    mean = sum(ms) / n
    var = sum((x - mean) ** 2 for x in ms) / max(1, n - 1)
    sd = math.sqrt(var)
    ci95 = 1.96 * sd / math.sqrt(n) if n > 1 else 0.0
    s = sorted(ms)
    return {
        "n": n,
        "mean_ms": mean,
        "p50_ms": percentile(s, 50.0),
        "p95_ms": percentile(s, 95.0),
        "p99_ms": percentile(s, 99.0),
        "max_ms": s[-1],
        "stddev_ms": sd,
        "ci95_ms": ci95,
    }


def summarize_alloc_kb(byte_list: List[int]) -> Optional[float]:
    valid = [x for x in byte_list if x is not None and x >= 0]
    if not valid:
        return None
    return (sum(valid) / len(valid)) / 1024.0


def fmt_ms(v: Optional[float]) -> str:
    if v is None:
        return "—"
    return f"{v:.3f}"


def fmt_x(v: Optional[float]) -> str:
    if v is None or v <= 0:
        return "—"
    return f"{v:.2f}×"


def fmt_kb(v: Optional[float]) -> str:
    if v is None:
        return "—"
    if v >= 1024.0:
        return f"{v:,.0f} KB"
    return f"{v:.1f} KB"


def analyze_result(data: Dict[str, Any]) -> Dict[str, Any]:
    workloads_out = []
    active_speedups_jit: List[float] = []
    active_speedups_turbo: List[float] = []
    active_alloc_ratios: List[float] = []

    for wl in data.get("workloads", []):
        modes_raw = wl.get("modes", {})
        modes_stats: Dict[str, Dict[str, Any]] = {}
        for mname, mdata in modes_raw.items():
            ts = summarize_ns(mdata.get("tickNs", []))
            ws = summarize_ns(mdata.get("warmupTickNs", []))
            alloc_kb = summarize_alloc_kb(mdata.get("allocBytes", []))
            modes_stats[mname] = {
                "timing": ts,
                "warmup": ws,
                "alloc_kb": alloc_kb,
                "checksum": mdata.get("checksum"),
                "checksumPresent": mdata.get("checksumPresent", False),
                "gcCountDelta": mdata.get("gcCountDelta", 0),
                "gcTimeMsDelta": mdata.get("gcTimeMsDelta", 0),
                "compiledCount": mdata.get("compiledCount", 0),
                "jitEntriesDelta": mdata.get("jitEntriesDelta", 0),
                "tier4HitsDelta": mdata.get("tier4HitsDelta", 0),
                "tier4Shapes": mdata.get("tier4Shapes", 0),
                "verifyFailures": mdata.get("verifyFailures", 0),
                "compileFailures": mdata.get("compileFailures", 0),
            }

        v = modes_stats.get("vanilla")
        t = modes_stats.get("turbo")
        j = modes_stats.get("jit")

        sp_turbo = (v["timing"]["mean_ms"] / t["timing"]["mean_ms"]) if (v and t and t["timing"]["mean_ms"] > 0) else None
        sp_jit = (v["timing"]["mean_ms"] / j["timing"]["mean_ms"]) if (v and j and j["timing"]["mean_ms"] > 0) else None
        sp_jit_p50 = (v["timing"]["p50_ms"] / j["timing"]["p50_ms"]) if (v and j and j["timing"]["p50_ms"] > 0) else None

        alloc_red_pct = None
        if v and j and v["alloc_kb"] is not None and j["alloc_kb"] is not None and v["alloc_kb"] > 0:
            alloc_red_pct = (1.0 - (j["alloc_kb"] / v["alloc_kb"])) * 100.0

        turbo_share_pct = None
        jit_share_pct = None
        if v and t and j:
            total_saved = v["timing"]["mean_ms"] - j["timing"]["mean_ms"]
            if total_saved > 0.01:
                turbo_saved = max(0.0, v["timing"]["mean_ms"] - t["timing"]["mean_ms"])
                turbo_share_pct = min(100.0, max(0.0, (turbo_saved / total_saved) * 100.0))
                jit_share_pct = 100.0 - turbo_share_pct

        is_active = wl.get("category") != "lazy_tiering"
        if is_active:
            if sp_jit and sp_jit > 0:
                active_speedups_jit.append(sp_jit)
            if sp_turbo and sp_turbo > 0:
                active_speedups_turbo.append(sp_turbo)
            if v and j and v["alloc_kb"] is not None and j["alloc_kb"] is not None and v["alloc_kb"] > 0:
                active_alloc_ratios.append(v["alloc_kb"] / max(0.01, j["alloc_kb"]))

        workloads_out.append({
            "id": wl["id"],
            "category": wl.get("category", ""),
            "description": wl.get("description", ""),
            "parityOk": wl.get("parityOk", False),
            "modes": modes_stats,
            "speedup_turbo": sp_turbo,
            "speedup_jit": sp_jit,
            "speedup_jit_p50": sp_jit_p50,
            "alloc_reduction_pct": alloc_red_pct,
            "turbo_share_pct": turbo_share_pct,
            "jit_share_pct": jit_share_pct,
        })

    geomean_jit = math.exp(sum(math.log(x) for x in active_speedups_jit) / len(active_speedups_jit)) if active_speedups_jit else None
    geomean_turbo = math.exp(sum(math.log(x) for x in active_speedups_turbo) / len(active_speedups_turbo)) if active_speedups_turbo else None
    geomean_alloc_x = math.exp(sum(math.log(x) for x in active_alloc_ratios) / len(active_alloc_ratios)) if active_alloc_ratios else None

    return {
        "meta": {
            "mcVersion": data.get("mcVersion", "unknown"),
            "javaVersion": data.get("javaVersion", "unknown"),
            "jvmName": data.get("jvmName", "unknown"),
            "os": data.get("os", "unknown"),
            "cpuCores": data.get("cpuCores", 0),
            "maxHeapMb": data.get("maxHeapMb", 0),
            "warmupTicks": data.get("warmupTicks", 0),
            "measureTicks": data.get("measureTicks", 0),
            "verifyEnabled": data.get("verifyEnabled", False),
            "status": data.get("status", "UNKNOWN"),
            "parityFailures": data.get("parityFailures", []),
            "errors": data.get("errors", []),
        },
        "workloads": workloads_out,
        "geomean_jit": geomean_jit,
        "geomean_turbo": geomean_turbo,
        "geomean_alloc_x": geomean_alloc_x,
        "advancementBench": data.get("advancementBench", {}),
    }


def compare_against_baseline(
    cur: Dict[str, Any],
    base: Dict[str, Any],
    max_slowdown_pct: float,
    max_alloc_reg_pct: float,
) -> Tuple[List[Dict[str, Any]], List[str]]:
    base_by_id = {w["id"]: w for w in base["workloads"]}
    rows: List[Dict[str, Any]] = []
    regressions: List[str] = []

    for w in cur["workloads"]:
        wid = w["id"]
        bw = base_by_id.get(wid)
        if not bw:
            continue
        cj = w["modes"].get("jit")
        bj = bw["modes"].get("jit")
        if not cj or not bj:
            continue

        c_ms = cj["timing"]["mean_ms"]
        b_ms = bj["timing"]["mean_ms"]
        ms_delta_pct = ((c_ms - b_ms) / b_ms * 100.0) if b_ms > 0 else 0.0

        c_sp = w["speedup_jit"] or 0.0
        b_sp = bw["speedup_jit"] or 0.0
        sp_delta_pct = ((c_sp - b_sp) / b_sp * 100.0) if b_sp > 0 else 0.0

        c_alloc = cj["alloc_kb"]
        b_alloc = bj["alloc_kb"]
        alloc_delta_pct = None
        if c_alloc is not None and b_alloc is not None and b_alloc > 0:
            alloc_delta_pct = (c_alloc - b_alloc) / b_alloc * 100.0

        status = "OK"
        is_active = w["category"] != "lazy_tiering"
        if is_active:
            if ms_delta_pct > max_slowdown_pct and (c_ms - b_ms) > 0.05:
                status = "REGRESSION(time)"
                regressions.append(
                    f"{wid}: JIT mean regressed {b_ms:.3f} -> {c_ms:.3f} ms/t (+{ms_delta_pct:.1f}% > {max_slowdown_pct:.1f}%)"
                )
            elif alloc_delta_pct is not None and alloc_delta_pct > max_alloc_reg_pct and (c_alloc - b_alloc) > 4.0:
                status = "REGRESSION(alloc)"
                regressions.append(
                    f"{wid}: JIT alloc regressed {b_alloc:.1f} -> {c_alloc:.1f} KB/t (+{alloc_delta_pct:.1f}% > {max_alloc_reg_pct:.1f}%)"
                )
            elif ms_delta_pct < -10.0 and (b_ms - c_ms) > 0.05:
                status = "FASTER"

        rows.append({
            "id": wid,
            "base_ms": b_ms,
            "cur_ms": c_ms,
            "ms_delta_pct": ms_delta_pct,
            "base_sp": b_sp,
            "cur_sp": c_sp,
            "sp_delta_pct": sp_delta_pct,
            "base_alloc": b_alloc,
            "cur_alloc": c_alloc,
            "alloc_delta_pct": alloc_delta_pct,
            "status": status,
        })
    return rows, regressions


def render_markdown(
    analysis: Dict[str, Any],
    reg_rows: Optional[List[Dict[str, Any]]] = None,
    regressions: Optional[List[str]] = None,
) -> str:
    m = analysis["meta"]
    lines: List[str] = []
    lines.append(f"# MCF-JIT + Datapack Turbo — Reproducible Phase 3 Evaluation (`MC {m['mcVersion']}`)")
    lines.append("")
    lines.append(
        f"- **Environment**: MC `{m['mcVersion']}` | JDK `{m['javaVersion']}` (`{m['jvmName']}`) | "
        f"`{m['os']}` ({m['cpuCores']} cores) | Heap `{m['maxHeapMb']} MB`"
    )
    lines.append(
        f"- **Protocol**: Real-Mixin headless Fabric Dedicated Server (`evaluation/datapack/`), "
        f"`warmup={m['warmupTicks']}t`, `measure={m['measureTicks']}t`, `verify={m['verifyEnabled']}`"
    )
    lines.append(
        f"- **Parity & Status**: **`{m['status']}`** | "
        f"Active Geomean Speedup: **Turbo `{fmt_x(analysis['geomean_turbo'])}`** / "
        f"**MCF-JIT + Turbo `{fmt_x(analysis['geomean_jit'])}`** | "
        f"Heap Alloc Reduction Geomean: **`{fmt_x(analysis['geomean_alloc_x'])}`**"
    )
    lines.append("")

    # Table 1: 3-Way Ablation & Latency
    lines.append("## 1. 3-Way Ablation & Tail Latency (ms/tick, 100% Bit-Exact Gate)")
    lines.append("")
    lines.append(
        "| Workload | Vanilla Mean (±CI95) | Turbo Mean | **MCF-JIT+Turbo Mean (±CI95)** | "
        "JIT P95 / P99 | Warmup P99 | Turbo Speedup | **JIT+Turbo Speedup** | Share (T/J) | Parity |"
    )
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|:---:|:---:|")

    for w in analysis["workloads"]:
        v = w["modes"].get("vanilla")
        t = w["modes"].get("turbo")
        j = w["modes"].get("jit")

        v_str = f"{v['timing']['mean_ms']:.3f} ±{v['timing']['ci95_ms']:.3f}" if v else "—"
        t_str = f"{t['timing']['mean_ms']:.3f}" if t else "—"
        j_str = f"**{j['timing']['mean_ms']:.3f}** ±{j['timing']['ci95_ms']:.3f}" if j else "—"
        p95_99 = f"{j['timing']['p95_ms']:.3f} / {j['timing']['p99_ms']:.3f}" if j else "—"
        wp99 = f"{j['warmup']['p99_ms']:.2f}" if j else "—"
        share = (
            f"{w['turbo_share_pct']:.0f}% / {w['jit_share_pct']:.0f}%"
            if w["turbo_share_pct"] is not None
            else "—"
        )
        parity = "BIT-EXACT" if w["parityOk"] else "**FAIL**"
        lines.append(
            f"| `{w['id']}` | {v_str} | {t_str} | {j_str} | {p95_99} | {wp99} | "
            f"{fmt_x(w['speedup_turbo'])} | **{fmt_x(w['speedup_jit'])}** | {share} | {parity} |"
        )

    lines.append(
        f"| **Active Geomean (9 workloads)** | `1.00×` | — | — | — | — | "
        f"**{fmt_x(analysis['geomean_turbo'])}** | **{fmt_x(analysis['geomean_jit'])}** | — | "
        f"**{'PASS' if m['status'] == 'PASS' else 'FAIL'}** |"
    )
    lines.append("")

    # Table 2: Server-Thread Heap Allocation & Telemetry
    lines.append("## 2. Server-Thread Heap Allocation, GC & JIT Telemetry")
    lines.append("")
    lines.append(
        "| Workload | Vanilla Alloc/t | Turbo Alloc/t | **JIT+Turbo Alloc/t** | "
        "**Alloc Reduction** | GC (V / J) | Compiled | JIT Entries | Tier-4 Hits (Shapes) |"
    )
    lines.append("|---|---:|---:|---:|---:|:---:|---:|---:|---:|")
    for w in analysis["workloads"]:
        v = w["modes"].get("vanilla")
        t = w["modes"].get("turbo")
        j = w["modes"].get("jit")
        red = f"**-{w['alloc_reduction_pct']:.1f}%**" if w["alloc_reduction_pct"] is not None else "—"
        gc_s = f"{v['gcCountDelta'] if v else 0} / {j['gcCountDelta'] if j else 0}"
        comp = j["compiledCount"] if j else 0
        entries = j["jitEntriesDelta"] if j else 0
        t4 = f"{j['tier4HitsDelta']} ({j['tier4Shapes']})" if j else "0 (0)"
        lines.append(
            f"| `{w['id']}` | {fmt_kb(v['alloc_kb'] if v else None)} | "
            f"{fmt_kb(t['alloc_kb'] if t else None)} | **{fmt_kb(j['alloc_kb'] if j else None)}** | "
            f"{red} | {gc_s} | {comp} | {entries:,} | {t4} |"
        )
    lines.append("")

    # Table 3: Entity Scaling Curve (N = 50 -> 200 -> 500)
    by_id = {w["id"]: w for w in analysis["workloads"]}
    scaling_ids = ["selector_50", "selector_200", "selector_500"]
    if all(sid in by_id for sid in scaling_ids):
        lines.append("## 3. Entity Selector Scaling Sweep (`N = 50 -> 200 -> 500`)")
        lines.append("")
        lines.append("| Entity Count `N` | Vanilla (ms/t) | Turbo (ms/t) | **JIT+Turbo (ms/t)** | Turbo Speedup | **JIT+Turbo Speedup** | Vanilla Alloc/t | **JIT Alloc/t** |")
        lines.append("|---:|---:|---:|---:|---:|---:|---:|---:|")
        for n_lbl, sid in [("50", "selector_50"), ("200", "selector_200"), ("500", "selector_500")]:
            w = by_id[sid]
            v, t, j = w["modes"].get("vanilla"), w["modes"].get("turbo"), w["modes"].get("jit")
            lines.append(
                f"| **{n_lbl}** | {fmt_ms(v['timing']['mean_ms'] if v else None)} | "
                f"{fmt_ms(t['timing']['mean_ms'] if t else None)} | **{fmt_ms(j['timing']['mean_ms'] if j else None)}** | "
                f"{fmt_x(w['speedup_turbo'])} | **{fmt_x(w['speedup_jit'])}** | "
                f"{fmt_kb(v['alloc_kb'] if v else None)} | **{fmt_kb(j['alloc_kb'] if j else None)}** |"
            )
        w50, w500 = by_id["selector_50"], by_id["selector_500"]
        def fmt_scale(mode_key: str) -> str:
            m50 = w50["modes"].get(mode_key)
            m500 = w500["modes"].get(mode_key)
            if not m50 or not m500:
                return "—"
            ratio = m500["timing"]["mean_ms"] / max(1e-6, m50["timing"]["mean_ms"])
            return f"`{ratio:.2f}×`"
        lines.append(
            f"| **`T(500)/T(50)` (10× entities)** | {fmt_scale('vanilla')} | {fmt_scale('turbo')} | **{fmt_scale('jit')}** | — | — | — | — |"
        )
        lines.append("")

    # Table 4: Advancement Trigger Benchmark
    adv = analysis.get("advancementBench", {})
    triggers = adv.get("triggers", {})
    if triggers:
        lines.append(
            f"## 4. Advancement Trigger Index (`{adv.get('iterations', 0)}` iters × 5 trials, "
            f"Parity: **{'PASS' if adv.get('parityOk') else 'FAIL'}**)"
        )
        lines.append("")
        lines.append("| Trigger | Vanilla (ms/1k) | **Indexed (ms/1k)** | **Speedup** | Listeners Skipped |")
        lines.append("|---|---:|---:|---:|---:|")
        for tname, tm in triggers.items():
            lines.append(
                f"| `{tname}` | {tm['vanillaMsPer1k']:.3f} | **{tm['indexedMsPer1k']:.3f}** | "
                f"**{tm['speedup']:.2f}×** | {tm['skipPct']:.1f}% |"
            )
        lines.append("")

    # Table 5: Baseline Regression Comparison
    if reg_rows is not None:
        lines.append("## 5. Baseline Regression Check")
        lines.append("")
        lines.append("| Workload | Base JIT (ms/t) | Cur JIT (ms/t) | Time Δ | Base Speedup | Cur Speedup | Alloc Δ | Verdict |")
        lines.append("|---|---:|---:|---:|---:|---:|---:|:---:|")
        for r in reg_rows:
            a_delta = f"{r['alloc_delta_pct']:+.1f}%" if r["alloc_delta_pct"] is not None else "—"
            lines.append(
                f"| `{r['id']}` | {r['base_ms']:.3f} | {r['cur_ms']:.3f} | {r['ms_delta_pct']:+.1f}% | "
                f"{r['base_sp']:.2f}× | {r['cur_sp']:.2f}× | {a_delta} | **{r['status']}** |"
            )
        lines.append("")
        if regressions:
            lines.append("### Regressions Detected")
            for msg in regressions:
                lines.append(f"- {msg}")
            lines.append("")

    if m["parityFailures"] or m["errors"]:
        lines.append("## Failures / Errors")
        for msg in m["parityFailures"] + m["errors"]:
            lines.append(f"- {msg}")
        lines.append("")

    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser(description="Analyze Phase 3 eval-result.json and check regressions.")
    ap.add_argument("result_json", help="Path to eval-result.json")
    ap.add_argument("--baseline", "--compare-baseline", dest="baseline",
                    help="Optional baseline JSON to compare against")
    ap.add_argument("--out-md", help="Optional path to write Markdown report")
    ap.add_argument("--max-slowdown-pct", type=float, default=15.0)
    ap.add_argument("--max-alloc-regression-pct", type=float, default=25.0)
    ap.add_argument("--no-fail-on-regression", action="store_true")
    args = ap.parse_args()

    with open(args.result_json, "r", encoding="utf-8") as f:
        cur_raw = json.load(f)
    cur = analyze_result(cur_raw)

    reg_rows = None
    regressions: List[str] = []
    if args.baseline:
        with open(args.baseline, "r", encoding="utf-8") as f:
            base_raw = json.load(f)
        base = analyze_result(base_raw)
        reg_rows, regressions = compare_against_baseline(
            cur, base, args.max_slowdown_pct, args.max_alloc_regression_pct
        )

    md = render_markdown(cur, reg_rows, regressions)
    print(md)
    if args.out_md:
        os.makedirs(os.path.dirname(os.path.abspath(args.out_md)), exist_ok=True)
        with open(args.out_md, "w", encoding="utf-8") as f:
            f.write(md + "\n")

    if cur["meta"]["status"] != "PASS":
        print("EVAL FAILED: parity or runtime error detected!", file=sys.stderr)
        return 1
    if not all(w["parityOk"] for w in cur["workloads"]):
        print("EVAL FAILED: one or more workloads failed bit-exact parity!", file=sys.stderr)
        return 1
    if cur.get("advancementBench", {}).get("iterations", 0) > 0 and not cur["advancementBench"].get("parityOk", False):
        print("EVAL FAILED: advancement benchmark parity failed!", file=sys.stderr)
        return 1
    if regressions and not args.no_fail_on_regression:
        print(f"EVAL FAILED: {len(regressions)} regression(s) detected against baseline!", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
