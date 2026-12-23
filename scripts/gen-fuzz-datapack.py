#!/usr/bin/env python3
"""
Deterministic randomized multi-function Minecraft datapack generator for end-to-end
real-Vanilla vs MCF-JIT+Turbo differential fuzzing.

Generates a valid cross-version (MC 1.21.1–1.21.11 & 26.1.2–26.4.1) datapack containing:
  - fuzz:setup    (creates objectives, teams, deterministic entities, blocks, bossbar, storage)
  - fuzz:tick     (invokes N randomized functions + multi-target #fuzz:multi + structured & dynamic macros)
  - fuzz:f_00..f_{N-1} (randomized mixes of scoreboard arithmetic/overflow/div/mod/swap,
    nested execute 5D/if/unless/store score|storage, return/return run, data modify/merge/remove,
    tag/team/tp, setblock, player-aware @a/@p queries, and macro calls)
"""
import argparse
import json
import os
import random
import sys


HOLDERS = ["#a", "#b", "#c", "#d", "#acc", "#tmp", "#cnt"]
OBJS = ["f_o1", "f_o2", "f_o3"]
ARITH_OPS = ["+=", "-=", "*=", "/=", "%=", "<", ">", "=", "><"]
CMP_OPS = ["<", "<=", "=", ">=", ">"]
TAGS = ["ft1", "ft2", "ft3"]
STORAGE_KEYS = ["k1", "k2", "k3", "nested.x", "nested.y"]
MACRO_OPS = ["add", "remove", "set"]


def pack_meta_for(mc_ver: str) -> dict:
    if mc_ver == "1.21.1":
        return {"pack": {"pack_format": 48, "description": "MCF-JIT E2E Fuzz Pack"}}
    if mc_ver == "1.21.4":
        return {"pack": {"pack_format": 61, "description": "MCF-JIT E2E Fuzz Pack"}}
    if mc_ver == "1.21.8":
        return {"pack": {"pack_format": 81, "description": "MCF-JIT E2E Fuzz Pack"}}
    if mc_ver == "1.21.11":
        return {"pack": {"pack_format": 94, "min_format": 94, "max_format": 94, "description": "MCF-JIT E2E Fuzz Pack"}}
    return {"pack": {"pack_format": 101, "min_format": 94, "max_format": 999, "description": "MCF-JIT E2E Fuzz Pack"}}


def rand_selector(rng: random.Random) -> str:
    return rng.choice([
        "@e[tag=fuzz_ent,tag=ft1,sort=nearest,limit=2]",
        "@e[tag=fuzz_ent,tag=!ft2,sort=furthest,limit=2]",
        "@e[tag=fuzz_ent,type=minecraft:marker,sort=nearest,limit=3]",
        "@e[tag=fuzz_ent,team=f_red,sort=nearest,limit=2]",
        "@e[tag=fuzz_ent,distance=..12,sort=nearest,limit=2]",
        "@e[tag=fuzz_ent,scores={f_o1=-20..50},sort=nearest,limit=2]",
        "@a[distance=..32,limit=1]",
    ])


def rand_score_range(rng: random.Random) -> str:
    mode = rng.randint(0, 3)
    if mode == 0:
        return str(rng.randint(-10, 25))
    if mode == 1:
        return f"{rng.randint(-15, 10)}.."
    if mode == 2:
        return f"..{rng.randint(-5, 30)}"
    lo = rng.randint(-15, 10)
    hi = lo + rng.randint(0, 25)
    return f"{lo}..{hi}"


def gen_execute_clause(rng: random.Random) -> str:
    roll = rng.randint(0, 13)
    if roll == 0:
        return f"as {rand_selector(rng)}"
    if roll == 1:
        return "at @s"
    if roll == 2:
        dx, dz = rng.randint(-2, 2), rng.randint(-2, 2)
        return f"positioned ~{dx} ~ ~{dz}"
    if roll == 3:
        return f"positioned ^ ^ ^{rng.randint(-2, 2)}"
    if roll == 4:
        return f"rotated ~{rng.choice([-30, -15, 0, 15, 30])} ~{rng.choice([-10, 0, 10])}"
    if roll == 5:
        return f"anchored {rng.choice(['eyes', 'feet'])}"
    if roll == 6:
        return f"align {rng.choice(['xyz', 'xz'])}"
    if roll == 7:
        kw = rng.choice(["if", "unless"])
        return f"{kw} score {rng.choice(HOLDERS)} {rng.choice(OBJS)} matches {rand_score_range(rng)}"
    if roll == 8:
        kw = rng.choice(["if", "unless"])
        return (f"{kw} score {rng.choice(HOLDERS)} {rng.choice(OBJS)} "
                f"{rng.choice(CMP_OPS)} {rng.choice(HOLDERS)} {rng.choice(OBJS)}")
    if roll == 9:
        kw = rng.choice(["if", "unless"])
        return f"{kw} entity {rand_selector(rng)}"
    if roll == 10:
        kw = rng.choice(["if", "unless"])
        return f"{kw} block ~ ~-1 ~ {rng.choice(['minecraft:stone', 'minecraft:gold_block', 'minecraft:air'])}"
    if roll == 11:
        kw = rng.choice(["if", "unless"])
        return f"{kw} data storage fuzz:st {rng.choice(STORAGE_KEYS)}"
    if roll == 12:
        return f"store {rng.choice(['result', 'success'])} score {rng.choice(HOLDERS)} {rng.choice(OBJS)}"
    return f"store {rng.choice(['result', 'success'])} storage fuzz:st {rng.choice(STORAGE_KEYS)} int 1"


def gen_leaf(rng: random.Random, fn_count: int, cur_idx: int) -> str:
    roll = rng.randint(0, 15)
    if roll == 0:
        val = rng.choice([-2147483648, 2147483647, -7, -1, 0, 1, 3, rng.randint(-50, 50)])
        return f"scoreboard players set {rng.choice(HOLDERS)} {rng.choice(OBJS)} {val}"
    if roll == 1:
        return f"scoreboard players add {rng.choice(HOLDERS)} {rng.choice(OBJS)} {rng.randint(1, 17)}"
    if roll == 2:
        return f"scoreboard players remove {rng.choice(HOLDERS)} {rng.choice(OBJS)} {rng.randint(1, 13)}"
    if roll == 3:
        return f"scoreboard players reset {rng.choice(HOLDERS)} {rng.choice(OBJS)}"
    if roll == 4:
        return (f"scoreboard players operation {rng.choice(HOLDERS)} {rng.choice(OBJS)} "
                f"{rng.choice(ARITH_OPS)} {rng.choice(HOLDERS)} {rng.choice(OBJS)}")
    if roll == 5:
        return f"scoreboard players get {rng.choice(HOLDERS)} {rng.choice(OBJS)}"
    if roll == 6:
        return f"tag {rand_selector(rng)} {rng.choice(['add', 'remove'])} {rng.choice(TAGS)}"
    if roll == 7:
        return f"data modify storage fuzz:st {rng.choice(STORAGE_KEYS)} set value {rng.randint(-30, 30)}"
    if roll == 8:
        return f"data modify storage fuzz:st arr {rng.choice(['append', 'prepend'])} value {rng.randint(-10, 10)}"
    if roll == 9:
        return f"data merge storage fuzz:st {{m_a:{rng.randint(-5, 5)},m_b:{rng.randint(0, 9)}d}}"
    if roll == 10:
        return f"data get storage fuzz:st {rng.choice(STORAGE_KEYS)}"
    if roll == 11:
        return f"data remove storage fuzz:st {rng.choice(STORAGE_KEYS)}"
    if roll == 12:
        return f"data modify entity @e[tag=fuzz_ent,type=minecraft:marker,sort=nearest,limit=1] data.v set value {rng.randint(-20, 20)}"
    if roll == 13:
        # Structured & dynamic macro call
        op = rng.choice(MACRO_OPS)
        val = rng.randint(1, 15)
        h = rng.choice(HOLDERS)
        return f'function fuzz:m_dyn {{op:"{op}",h:"{h}",obj:"{rng.choice(OBJS)}",v:{val}}}'
    if roll == 14:
        # Sub-function call (strictly higher index to prevent infinite recursion!)
        if cur_idx + 1 < fn_count:
            tgt = rng.randint(cur_idx + 1, fn_count - 1)
            return f"function fuzz:f_{tgt:02d}"
        return "function #fuzz:multi"
    # Multi-target function tag call
    return "function #fuzz:multi"


def gen_statement(rng: random.Random, fn_count: int, cur_idx: int) -> str:
    roll = rng.randint(0, 10)
    if roll == 0:
        return f"return {rng.randint(-5, 12)}"
    if roll == 1:
        return f"return run {gen_leaf(rng, fn_count, cur_idx)}"
    if roll <= 5:
        n_clauses = rng.randint(1, 3)
        clauses = [gen_execute_clause(rng) for _ in range(n_clauses)]
        if rng.random() < 0.22:
            # Terminal execute if/unless guard (tests store result/success capture!)
            cond = rng.choice([
                f"if score {rng.choice(HOLDERS)} {rng.choice(OBJS)} matches {rand_score_range(rng)}",
                f"unless entity {rand_selector(rng)}",
                f"if data storage fuzz:st {rng.choice(STORAGE_KEYS)}",
            ])
            return "execute " + " ".join(clauses) + " " + cond
        return "execute " + " ".join(clauses) + " run " + gen_leaf(rng, fn_count, cur_idx)
    return gen_leaf(rng, fn_count, cur_idx)


def write_file(path: str, content: str) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)


def main() -> int:
    ap = argparse.ArgumentParser(description="Generate randomized E2E fuzz datapack")
    ap.add_argument("out_dir", help="Output datapack directory")
    ap.add_argument("--mc-version", default="1.21.11")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--functions", type=int, default=32)
    ap.add_argument("--lines-per-fn", type=int, default=14)
    args = ap.parse_args()

    rng = random.Random(args.seed)
    fn_dir = os.path.join(args.out_dir, "data", "fuzz", "function")
    tag_dir = os.path.join(args.out_dir, "data", "fuzz", "tags", "function")

    write_file(os.path.join(args.out_dir, "pack.mcmeta"), json.dumps(pack_meta_for(args.mc_version), indent=2) + "\n")

    # Setup function: deterministic entities, objectives, teams, blocks, bossbar, storage
    setup_lines = [
        "scoreboard objectives add f_o1 dummy",
        "scoreboard objectives add f_o2 dummy",
        "scoreboard objectives add f_o3 dummy",
        "team add f_red",
        "team add f_blue",
        "setblock 0 63 0 minecraft:stone",
        "setblock 1 63 0 minecraft:gold_block",
        "setblock -1 63 0 minecraft:stone",
        "setblock 0 63 1 minecraft:stone",
        "summon minecraft:marker 1.5 64.0 0.5 {Tags:[\"fuzz_ent\",\"ft1\"],data:{v:10}}",
        "summon minecraft:marker -1.5 64.0 0.5 {Tags:[\"fuzz_ent\",\"ft2\"],data:{v:20}}",
        "summon minecraft:marker 0.5 64.0 2.5 {Tags:[\"fuzz_ent\",\"ft1\",\"ft3\"],data:{v:30}}",
        "summon minecraft:armor_stand 2.5 64.0 -1.5 {NoGravity:1b,Invulnerable:1b,Tags:[\"fuzz_ent\",\"ft1\"]}",
        "summon minecraft:armor_stand -2.5 64.0 -1.5 {NoGravity:1b,Invulnerable:1b,Tags:[\"fuzz_ent\",\"ft2\",\"ft3\"]}",
        "team join f_red @e[tag=fuzz_ent,tag=ft1]",
        "team join f_blue @e[tag=fuzz_ent,tag=ft2,tag=!ft1]",
        "bossbar add fuzz:bar \"FuzzBar\"",
        "bossbar set fuzz:bar max 1000",
        "data merge storage fuzz:st {k1:5,k2:-3,k3:12,nested:{x:7,y:-2},arr:[1,2,3]}",
        "scoreboard players set #a f_o1 10",
        "scoreboard players set #b f_o1 -7",
        "scoreboard players set #c f_o2 3",
        "scoreboard players set #acc f_o3 0",
        "scoreboard players set #cnt f_o1 0",
    ]
    write_file(os.path.join(fn_dir, "setup.mcfunction"), "\n".join(setup_lines) + "\n")

    # Multi-target tag helpers & dynamic macro helper
    write_file(os.path.join(fn_dir, "tag_1.mcfunction"),
               "scoreboard players add #acc f_o3 3\nreturn 7\n")
    write_file(os.path.join(fn_dir, "tag_2.mcfunction"),
               "scoreboard players add #acc f_o3 5\nreturn 11\n")
    write_file(os.path.join(tag_dir, "multi.json"),
               json.dumps({"values": ["fuzz:tag_1", "fuzz:tag_2"]}, indent=2) + "\n")
    write_file(os.path.join(fn_dir, "m_dyn.mcfunction"),
               "$scoreboard players $(op) $(h) $(obj) $(v)\n")

    # Generate N randomized functions
    for i in range(args.functions):
        lines = []
        for _ in range(args.lines_per_fn):
            lines.append(gen_statement(rng, args.functions, i))
        write_file(os.path.join(fn_dir, f"f_{i:02d}.mcfunction"), "\n".join(lines) + "\n")

    # Master tick entrypoint running all generated functions + updating bossbar & clamping array growth
    tick_lines = [
        "scoreboard players add #cnt f_o1 1",
    ]
    for i in range(args.functions):
        tick_lines.append(f"execute positioned 0.5 64.0 0.5 store result score #ret_{i:02d} f_o3 run function fuzz:f_{i:02d}")
    tick_lines.extend([
        "execute store result bossbar fuzz:bar value run scoreboard players get #cnt f_o1",
        "data modify storage fuzz:st arr set value [1,2,3]",
    ])
    write_file(os.path.join(fn_dir, "tick.mcfunction"), "\n".join(tick_lines) + "\n")
    print(f"Generated E2E fuzz datapack ({args.functions} randomized functions, seed={args.seed}) at {args.out_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
