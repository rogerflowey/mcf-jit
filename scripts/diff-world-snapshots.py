#!/usr/bin/env python3
"""
Structural World-State Diff Engine for arbitrary datapack verification.

Compares a Vanilla baseline snapshot against a candidate (MCF-JIT+Turbo or Turbo-only) snapshot,
with optional 2x-Vanilla determinism masking (--vanilla2) to automatically ignore keys that are
inherently non-deterministic in the datapack itself (e.g. random_chance, random UUIDs, mob AI).
"""
import argparse
import json
import sys
from collections import defaultdict


def domain_of(key: str) -> str:
    return key.split(":", 1)[0] if ":" in key else key


def main() -> int:
    ap = argparse.ArgumentParser(description="Diff canonical MC world state snapshots.")
    ap.add_argument("vanilla", help="Path to Vanilla baseline snapshot JSON")
    ap.add_argument("candidate", help="Path to Candidate (JIT/Turbo) snapshot JSON")
    ap.add_argument("--vanilla2", help="Optional second Vanilla snapshot JSON for automatic RNG masking")
    ap.add_argument("--max-diffs", type=int, default=30, help="Max mismatches to print")
    ap.add_argument("--require-jit-activity", action="store_true",
                    help="Fail if candidate JIT mode had 0 compiled functions or 0 JIT entries")
    args = ap.parse_args()

    with open(args.vanilla, "r", encoding="utf-8") as f:
        van = json.load(f)
    with open(args.candidate, "r", encoding="utf-8") as f:
        cand = json.load(f)

    van_state = van.get("state", {})
    cand_state = cand.get("state", {})
    cand_meta = cand.get("meta", {})

    masked_keys = set()
    if args.vanilla2:
        with open(args.vanilla2, "r", encoding="utf-8") as f:
            van2 = json.load(f)
        van2_state = van2.get("state", {})
        all_van_keys = set(van_state.keys()) | set(van2_state.keys())
        for k in all_van_keys:
            if van_state.get(k) != van2_state.get(k):
                masked_keys.add(k)

    all_keys = sorted((set(van_state.keys()) | set(cand_state.keys())) - masked_keys)
    diffs = []
    by_domain = defaultdict(int)
    for k in all_keys:
        v_val = van_state.get(k)
        c_val = cand_state.get(k)
        if v_val != c_val:
            diffs.append((k, v_val, c_val))
            by_domain[domain_of(k)] += 1

    hard_errors = []
    if cand_meta.get("verifyFailures", 0) != 0:
        hard_errors.append(f"verifyFailures={cand_meta.get('verifyFailures')}")
    if cand_meta.get("compileFailures", 0) != 0:
        hard_errors.append(f"compileFailures={cand_meta.get('compileFailures')}")
    if cand_meta.get("auditViolations"):
        hard_errors.append(f"auditViolations={cand_meta.get('auditViolations')}")
    if cand_meta.get("lockstepDivergences"):
        hard_errors.append(f"lockstepDivergences={cand_meta.get('lockstepDivergences')}")
    if args.require_jit_activity and cand_meta.get("mode") == "jit":
        if cand_meta.get("compiledCount", 0) <= 0 or cand_meta.get("jitEntries", 0) <= 0:
            hard_errors.append(
                f"no JIT activity observed (compiledCount={cand_meta.get('compiledCount')}, "
                f"jitEntries={cand_meta.get('jitEntries')})"
            )

    print("=== Arbitrary Datapack World-State Parity Report ===")
    print(f"  Candidate Mode    : {cand_meta.get('mode', '?')} (ticks={cand_meta.get('ticks', '?')}, verify={cand_meta.get('verifyEnabled', '?')})")
    print(f"  JIT Telemetry     : compiled={cand_meta.get('compiledCount', 0)}, jitEntries={cand_meta.get('jitEntries', 0)}, "
          f"tier4Hits={cand_meta.get('tier4Hits', 0)}, tier4Shapes={cand_meta.get('tier4Shapes', 0)}, "
          f"verifyFails={cand_meta.get('verifyFailures', 0)}, compileFails={cand_meta.get('compileFailures', 0)}")
    if cand_meta.get("turboAuditSummary"):
        print(f"  Turbo Audit       : {cand_meta['turboAuditSummary']}")
    if cand_meta.get("jitAuditSummary"):
        print(f"  MCF-JIT Audit     : {cand_meta['jitAuditSummary']}")
    print(f"  Deterministic Keys: {len(all_keys)} (auto-masked RNG keys: {len(masked_keys)})")
    print(f"  State Mismatches  : {len(diffs)}")

    if diffs:
        print(f"  Mismatch Domains  : {dict(by_domain)}")
        for k, vv, cv in diffs[: args.max_diffs]:
            print(f"  DIFF [{k}]:")
            print(f"    vanilla  : {vv}")
            print(f"    candidate: {cv}")
        if len(diffs) > args.max_diffs:
            print(f"  ... ({len(diffs) - args.max_diffs} more mismatches omitted)")

    if hard_errors:
        print("  HARD ERRORS:")
        for e in hard_errors:
            print(f"    - {e}")

    if not diffs and not hard_errors:
        print("RESULT: 100% BIT-EXACT PARITY PASS!")
        return 0

    print("RESULT: PARITY FAIL!")
    return 1


if __name__ == "__main__":
    sys.exit(main())
