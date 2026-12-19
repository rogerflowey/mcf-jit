# MCF-JIT & Datapack Turbo

> **English** | [简体中文](README_zh.md)

High-performance, bit-exact runtime optimization suite for **Minecraft `1.21.11` (Fabric / Java 21)** datapacks — cleanly split into two composable layers:

1. **Datapack Turbo** (`datapack-turbo-1.21.11`, **zero-JIT**, standalone): Pure runtime data-structure & serialization optimizations — live `tag`/`type` entity secondary indices, advancement trigger inverted indices, and general `FilteringValueOutput` selective entity NBT serialization.
2. **MCF-JIT** (`mcf-jit-fabric-1.21.11`, bundles `datapack-turbo` via Jar-in-Jar): A version-independent **Orthogonal IR v2 → Java 21 JVM Bytecode JIT compiler** for `.mcfunction` datapacks and Minecraft predicates, using unloadable `HiddenClass`es, non-blocking async Tier-1 compilation, and zero `@Overwrite` Mixins.

---

## Key Highlights

- **9.98× geometric mean speedup** across 5 real-world active datapack workloads on a real headless Minecraft `1.21.11` server (**26.94×** on Stellarity's 36 Animated Java rigs, **10.06×** on raycast/macro/loop microbench, **9.55×** on Pool & Billiards' 6,108-command neural network) — **100% bit-exact checksum parity, 0 JIT errors**.
- **3.45× geometric mean speedup** on **6 completely unseen Modrinth Top-195 Holdout datapacks** (anti-overfitting blind test: **5.46×** on *Dungeons and Taverns* [#3 Modrinth], **5.42×** on *Shingeki no Craft* [10,975 functions, 6 live Attack Titans], **4.61×** on *Animated Doors* with **0 `Can't keep up!` stalls**).
- **11.5×–252× advancement trigger acceleration** on *BlazeandCave's Advancements Pack (BACAP)* (1,288 advancements: **80.07×** on `location`, **36.54×** on `inventory_changed`) and *Vanilla Refresh* (**252.03×** on `recipe_crafted`, **162.94×** on `inventory_changed`, **11.52×** on `tick`) — **100% bit-exact (`missing=0, extra=0`)**.
- **Zero Mixin conflicts** with **Lithium `0.21.4`** and **Moonrise `0.9.0-beta.4`** (**0 `@Overwrite`** across all 40 Mixins).
- **Verified at scale**: `36,745 / 36,745` non-dynamic functions and `1,793 / 1,793` predicates across 72 Modrinth datapacks pass OW2 ASM `CheckClassAdapter` with **0 errors**, plus **148 / 148 JUnit 5 tests** passing.

---

## Architecture

```
                         ┌──────────────────────────────────────────────┐
                         │    Version-Independent Core (0 MC imports)   │
  .mcfunction /          │                                              │
  Predicate JSON/SNBT ──▶│  :mcf-ir (Orthogonal IR v2 — 10 fixed IrOps) │
                         │   • Table-driven OpRegistry + EffectSummary  │
                         │   • Mem2Reg+DSE, LICM, RedundantFenceElim,   │
                         │     SwitchFormation, TailRecToLoop, Alias    │
                         │                      │                       │
                         │                      ▼                       │
                         │  :mcf-jit-codegen (OW2 ASM → Java 21)        │
                         │   • Unloadable HiddenClasses (no STRONG)     │
                         │   • INVOKEDYNAMIC + MutableCallSite +        │
                         │     SwitchPoint invalidation on /reload      │
                         │   • Automatic <5.5 KB hierarchical splitting │
                         │   • Non-blocking async Tier-1 (>200 ops)     │
                         └──────────────────────┬───────────────────────┘
                                                │ Static ABI Bridge
                         ┌──────────────────────▼───────────────────────┐
                         │  :fabric-1.21.11 (mcf_jit — 6 thin Mixins)   │
                         │   • ServerJitManager (lazy Tier-0 → Tier-1)  │
                         │   • ScoreSlotCache + 16³ ChunkSectionCache   │
                         │   • McfJitPredicateFastPathProvider (SPI)    │
                         └──────────────────────┬───────────────────────┘
                                                │ Project dep + Fabric JiJ
                         ┌──────────────────────▼───────────────────────┐
                         │  :datapack-turbo-1.21.11 (ZERO-JIT mod)      │
                         │   • Live tag/type EntityIndex + Vanilla      │
                         │     EntitySelector fast-path                 │
                         │   • Advancement Trigger Inverted Indices     │
                         │   • FilteringValueOutput selective entity    │
                         │     NBT serialization (all 1,101+ entities)  │
                         └──────────────────────────────────────────────┘
```

### Module Breakdown

| Module | Minecraft Deps? | Role |
|---|:---:|---|
| `:mcf-ir` | None (Pure Java 21) | Parser (`.mcfunction`, `pack.mcmeta` overlays, Predicate JSON/SNBT), 10-op Orthogonal IR v2, declarative `OpRegistry`, effect/alias analyses, generic optimization passes, CFG lowering |
| `:mcf-jit-codegen` | None (Pure Java 21 + ASM) | Unloadable HiddenClass bytecode emitter (`McfBytecodeCompiler`, `PredicateBytecodeCompiler`), hierarchical `<5.5 KB` method splitter, async `TieredJitEngine` |
| `:datapack-turbo-1.21.11` | MC `1.21.11` (Fabric) | **Standalone zero-JIT mod** (`datapack_turbo`): Entity secondary index, Advancement trigger inverted index, `FilteringValueOutput` selective entity NBT serialization |
| `:fabric-1.21.11` | MC `1.21.11` (Fabric) | **MCF-JIT mod** (`mcf_jit`): Thin MC 1.21.11 runtime bridge & lazy tiered compiler, bundles `:mcf-ir`, `:mcf-jit-codegen`, and `:datapack-turbo-1.21.11` via Fabric JiJ |

---

## Installation & Choosing a JAR

Both mods require **Minecraft `1.21.11`**, **Fabric Loader `>=0.18.0`** (tested on `0.20.1`), **Fabric API**, and **Java 21**.

- **Want full JIT + runtime optimizations (recommended):** Drop only **`mcf-jit-fabric-1.21.11-*.jar`** into `mods/`. It automatically embeds `datapack-turbo` via Fabric Jar-in-Jar.
- **Want zero-JIT pure data-structure & NBT optimizations only:** Drop only **`datapack-turbo-1.21.11-*.jar`** into `mods/`.

### Admin Commands

- **MCF-JIT**: `/mcfjit status`, `/mcfjit stats`, `/mcfjit enable`, `/mcfjit disable`
- **Datapack Turbo**: `/dpturbo status`, `/dpturbo stats`, `/dpturbo reset_stats`, `/dpturbo enable|disable`, `/dpturbo entity on|off`, `/dpturbo advancement on|off`, `/dpturbo nbt on|off`

---

## Real-Server Benchmarks (Minecraft `1.21.11`)

All benchmarks were executed on a real headless Minecraft `1.21.11` Dedicated Server (`fabric-loader 0.20.1`, `fabric-api 0.141.7+1.21.11`, Eclipse Adoptium JDK 21, `-Xms2G -Xmx2G -XX:+UseG1GC`) using deterministic `/tick freeze` + `/tick sprint` trials, with **bit-exact scoreboard, entity, float-quaternion, and advancement parity verification**.

### 1. Core Datapack Workloads (5 Trials, `mcf-jit` w/ JiJ `datapack-turbo`)

| Workload | Description | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **Speedup** | Warmup P99 | Parity |
|---|---|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** | 36 live Empress of Light Animated Java macro rigs (`#tick`) | 11.04 ms | **0.41 ms** | **26.94×** | 1.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** | 30× 200-step raycast + 180× dynamic macro + 12× 500-iter loop | 9.13 ms | **0.91 ms** | **10.06×** | 2.4 ms | BIT-EXACT |
| **`pool_nn`** | *Pool & Billiards* 6,108-cmd scoreboard neural network ×8/tick | 9.99 ms | **1.05 ms** | **9.55×** | 4.2 ms | BIT-EXACT |
| **`guns_plus_plus`** | 60× 256-way switch + 40× 30-step projectiles | 10.30 ms | **1.30 ms** | **7.92×** | 3.3 ms | BIT-EXACT |
| **`bookshelf_suite`** | 100× math/vector macros + 24× `bs.raycast:run` (45.9k macros) | 6.57 ms | **1.36 ms** | **4.84×** | 7.4 ms | BIT-EXACT |
| **`bacap_reload_idle`** | BACAP 5,234 cold functions idle overhead (lazy tiering) | 0.10 ms | **0.07 ms** | **1.40×** | 4.7 ms | BIT-EXACT |
| **5 Active Geomean** | — | `1.00×` | — | **9.98×** | — | **6/6** |

### 2. Anti-Overfitting Blind Test — 6 Unseen Modrinth Top-195 Holdout Packs (3 Trials × 300t)

These packs were strictly withheld from development benchmarks during tuning:

| Unseen Holdout Pack (Modrinth Rank) | Archetype | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **Speedup** | Warmup P99 | `Can't keep up!` | Parity |
|---|---|---:|---:|---:|---:|---:|:---:|
| **`dungeons_taverns`** (#3, 22.8M DL) | Villager `data get entity Xp` + 4×`@s[nbt=]` + `item replace` | 3.22 ms | **0.59 ms** | **5.46×** | 5.5 ms | 0 | BIT-EXACT |
| **`shingeki_titans`** (#132, 10,975 fns) | 6 live walking Attack Titans (174 bones), native `#tick` macros | 4.81 ms | **0.89 ms** | **5.42×** | 20.6 ms | 1 | BIT-EXACT |
| **`animated_doors`** (#121, 2,197L) | Unrolled 13³ 3D `if block` + `align xyz` scan | 2.86 ms | **0.62 ms** | **4.61×** | 8.6 ms | **0** | BIT-EXACT |
| **`sky_void_scan`** (#177, 2,662L) | Unrolled 3D `if block` + `return` early-exit scan | 3.46 ms | **0.98 ms** | **3.52×** | 16.3 ms | 0 | BIT-EXACT |
| **`tool_trims`** (#84, 2.04M DL) | 36-slot `if items` + `item modify` | 0.85 ms | **0.39 ms** | **2.15×** | 2.9 ms | 0 | BIT-EXACT |
| **`more_mobs`** (#143, 1.05M DL) | LCG + `ScoreSwitch` + `@e` + `if block` + `data` | 3.95 ms | **2.40 ms** | **1.64×** | 16.9 ms | 0 | BIT-EXACT |
| **6 Unseen Geomean** | — | `1.00×` | — | **3.45×** | — | — | **6/6** |

### 3. Advancement Trigger Stress (`datapack-turbo` + `mcf-jit`, ms per 1,000 triggers)

| Real Pack | Trigger (Active Listeners) | Vanilla | **Datapack Turbo + MCF-JIT** | **Speedup** | Skip Rate | Parity (`missing/extra`) |
|---|---|---:|---:|---:|---:|:---:|
| **BACAP** *(1,288 advs)* | `LOCATION` (2,763) | 563.30 ms | **7.04 ms** | **80.07×** | 96.42% | 504/504 (`0/0`) |
| | `INVENTORY_CHANGED` (6,502) | 278.48 ms | **7.62 ms** | **36.54×** | 99.96% | 504/504 (`0/0`) |
| | `RECIPE_CRAFTED` (121) | 0.76 ms | **0.07 ms** | **10.33×** | 100.00% | 504/504 (`0/0`) |
| **Vanilla Refresh** | `RECIPE_CRAFTED` (1,652) | 20.27 ms | **0.08 ms** | **252.03×** | 99.94% | 290/290 (`0/0`) |
| | `INVENTORY_CHANGED` (1,468) | 23.90 ms | **0.15 ms** | **162.94×** | 99.99% | 290/290 (`0/0`) |
| | `TICK` (136) | 52.96 ms | **4.60 ms** | **11.52×** | 98.53% | 290/290 (`0/0`) |

### 4. Head-to-Head Comparison vs Existing Mods (Normalized `Vanilla_same_MC / Mod`)

Because existing mods target different Minecraft versions, each mod was benchmarked against a paired Vanilla baseline on its own native Minecraft version (`1.21.11`, `1.21.4`, or `26.3`):

| Workload | **MCF-JIT IR v2** (`1.21.11`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---|
| `stellarity_aj` | **26.94×** | 2.40× | 0.78× | N/A | N/A |
| `mcfjit_microbench` | **10.06×** | 1.01× | 0.99× | 1.54× | 0.42× *(wrong cksum)* |
| `pool_nn` | **9.55×** | 1.01× | 1.03× | 0.60× | CRASH (`ClassFormatError`) |
| `guns_plus_plus` | **7.92×** | 1.31× | 0.97× | 0.92× | 0.98× *(2,052 errors)* |
| `bookshelf_suite` | **4.84×** | 0.93× | 0.97× | 0.58× | Invalid *(0 ray hits)* |
| **5 Active Geomean** | **9.98×** | 1.24× | 0.95× | — | Broken |

> **Compatibility verified**: `mcf-jit` (w/ JiJ `datapack-turbo`) + **Lithium `0.21.4`** + **Moonrise `0.9.0-beta.4`** boots cleanly on `stellarity` + `BACAP` (7,151 functions) with **0 errors, 0 warnings, 0 Mixin conflicts**, and **508/508** bit-exact advancement parity (`LOCATION` **80.19×**, `INVENTORY_CHANGED` **18.81×**).

---

## Building from Source

Requires **JDK 21** (e.g., Eclipse Temurin 21):

```bash
# Run all 148 JUnit 5 tests across all 4 modules
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.21.11:test :fabric-1.21.11:test

# Build remapped production Fabric JARs
./gradlew :datapack-turbo-1.21.11:remapJar :fabric-1.21.11:remapJar
```

Output JARs:
- `datapack-turbo-1.21.11/build/libs/datapack-turbo-1.21.11-*.jar` (standalone zero-JIT mod)
- `fabric-1.21.11/build/libs/mcf-jit-fabric-1.21.11-*.jar` (full JIT mod bundling `datapack-turbo`)

---

## License

[MIT License](LICENSE)
