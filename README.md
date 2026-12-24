<div align="center">

# MCF-JIT & Datapack Turbo

**A native JVM bytecode JIT compiler and data-structure accelerator for Minecraft datapacks — with 100% bit-exact vanilla parity.**

[![CI](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml/badge.svg)](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/rogerflowey/mcf-jit?include_prereleases&style=flat&color=2ea043)](https://github.com/rogerflowey/mcf-jit/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.4%20%7C%201.21.1%E2%80%931.21.11%20%7C%2026.1.2%E2%80%9326.4.1-blue?style=flat)](docs/ARCHITECTURE.md#supported-version-matrix--module-breakdown)
[![Fabric](https://img.shields.io/badge/Loader-Fabric-dbd0b4?style=flat)](https://fabricmc.net/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=flat)](LICENSE)

[**Quick Start**](#quick-start) · [**Benchmarks**](#performance-highlights) · [**Safety & Compatibility**](#compatibility--safety) · [**Commands**](#in-game-commands) · [**Verify Your Pack**](#verify-your-datapack--build-from-source) · [**Architecture**](docs/ARCHITECTURE.md) · [**简体中文**](README_zh.md)

</div>

---

## Why MCF-JIT?

Heavy datapacks — large RPG/CTM adventure maps, Animated Java rigs, massive advancement suites (like BACAP), and command-driven mechanics — spend substantial tick time inside Minecraft's interpreted `.mcfunction` execution, unindexed `@e` selector scans, advancement listener sweeps, and full-entity NBT serialization. General server performance mods like Lithium, Moonrise, FerriteCore, and Krypton do not optimize this layer.

**MCF-JIT & Datapack Turbo** targets that exact bottleneck for Fabric servers and singleplayer worlds:

- **Real Speedups, Dramatically Less GC** — **5×–23× faster** on heavy `.mcfunction` workloads (**12.1×** geomean across 5 real packs), **36×–250× faster** on advancement triggers, **~134× less server-thread heap allocation**, and **1.3×–2.1× faster pure datapack CPU** (up to **-35% whole-server MSPT**) on live multiplayer RPG/CTM maps.
- **100% Bit-Exact Vanilla Parity** — Verified across 40,000+ real-world functions, differential fuzzing, and live multiplayer sessions, with safe `/reload` and transparent Vanilla fallback for modded commands.
- **Server-Side Only & Drop-In Safe** — Vanilla clients connect with zero client mods required. **Zero `@Overwrite` and zero `@Redirect` Mixins** across all active versions; stacks super-additively with **Lithium + Moonrise + FerriteCore + Krypton**.
- **Self-Verifiable** — Ships built-in `/mcfjit audit` and `/dpturbo audit` commands, plus a one-command harness to diff-test **any** datapack against pure Vanilla.

---

## Quick Start

### 1. Choose Your Mod

| Mod | File to Download | What It Does | Best For |
|---|---|---|---|
| **MCF-JIT** *(Recommended)* | `mcf-jit-fabric-<mc>-<ver>.jar` | Compiles hot `.mcfunction`s, macros, and predicates to native JVM bytecode at runtime **and** bundles **Datapack Turbo** via Jar-in-Jar. | Most servers, RPG/CTM maps, Animated Java rigs, heavy datapacks. |
| **Datapack Turbo** *(Standalone)* | `datapack-turbo-<mc>-<ver>.jar` | **Zero-JIT** data-structure & serialization speedups: live entity `tag`/`type` indices, advancement trigger inverted indices, and selective entity NBT serialization. | Minimalist setups that only want pure vanilla data-structure optimizations without JIT compilation. |

> **Important:** Install **only one** of the two JARs. `mcf-jit-fabric` already embeds the matching version of `datapack-turbo`.

### 2. Supported Versions & Requirements

| Minecraft Versions | Java | Loader & Dependencies | Branch / Release Line |
|---|:---:|---|---|
| **`1.20.4`**, **`1.21.1`**, **`1.21.4`**, **`1.21.8`**, **`1.21.11`** | **Java 21+** | Fabric Loader `>=0.18.0` + Fabric API | `main` (`v0.5.x`) |
| **`26.1.2`**, **`26.3`**, **`26.4.1`** | **Java 25+** | Fabric Loader `>=0.19.0` + Fabric API | `main` (`v0.5.x`) |
| **`1.20.1`** *(legacy)* | **Java 17+** | Fabric Loader `>=0.18.0` + Fabric API | [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) (`v0.3.0-alpha.1`) |

### 3. Install

1. Download the JAR matching your Minecraft version from [**GitHub Releases**](https://github.com/rogerflowey/mcf-jit/releases).
2. Drop it into your server's (or singleplayer instance's) `mods/` directory.
3. Start the server — hot functions, macros, and predicates compile automatically in the background with zero configuration.

---

## Performance Highlights

All `v0.5.1` measurements come from real headless Fabric Dedicated Servers (`AC` power, strictly sequential) with bit-exact scoreboard, entity, and advancement verification.

### Live Multiplayer RPG / CTM Maps & Modpack Stacking (`v0.5.1`, `async-profiler`)

| Workload | Scale | Whole-Server MSPT *(Base → JIT)* | **Pure Datapack CPU** *(Share → Speedup)* |
|---|---|---:|---:|
| **Across The Time II** (`1.21.11`, 2p) | 40,205 fns, 3,502 advs, 827 preds | 11.81 → **7.85 ms** (**-33.5%**, P50 -35.1%) | 64.0% share → **2.10×** *(-52.4%; Selectors 4.01×)* |
| **Ascension: Aftertide** (`1.21.8`, solo) | 1,580 fns, 215 macros, 54 preds | 6.68 → **4.37 ms** (**-34.7%**, P99 -39.8%) | 78.6% share → **1.58×** *(-36.7%; `ctimer` 1.83×)* |
| **Apiary CTM** (`1.21.11`, 4p) | 24 packs, 662 fns, 114 advs | 7.70 → **7.47 ms** *(-2.9%, Idle -11.2%)* | 22.1% share → **1.28×** *(-22.0%; `ctimer` 1.63×)* |
| **Apiary CTM + Opt Stack** (`1.21.11`, 4p) | Stacked on `Lithium + Moonrise + FerriteCore + Krypton` | 7.10 → **6.25 ms** (**-11.9%** extra / **-18.8%** vs Van) | 30.6% share → **1.47×** *(-32.0%; Moonrise `@e` -92.6%)* |

> **Why show Pure Datapack CPU alongside Whole-Server MSPT?** In real RPG/CTM maps, 21%–78% of server tick time is spent in non-datapack entity AI, chunks, and networking (Amdahl's Law). *Pure Datapack CPU* isolates the datapack/command call tree via `async-profiler` `1000 Hz` `Server thread` wall-runnable sampling; it still includes irreducible vanilla world side-effects inside leaf commands (`/setblock`, `/summon`, `/clear`, `/particle`).

### Datapack & Advancement Workloads (`MC 1.21.11`, `v0.5.1`, 100% Bit-Exact)

| Workload | Description | Vanilla | **MCF-JIT + Turbo** | Speedup |
|---|---|---:|---:|---:|
| **Pool & Billiards** | 6,108-command scoreboard neural network ×8/tick *(median)* | 12.05 ms | **0.53 ms** | **22.7×** |
| **Stellarity** | 36 live Empress of Light Animated Java macro rigs *(median)* | 11.42 ms | **0.58 ms** | **19.7×** |
| **Guns++** | 60× 256-way score switch + 40× 30-step projectiles *(median)* | 11.06 ms | **0.78 ms** | **14.2×** |
| **Microbench** | 30× 200-step raycast + 180× dynamic macros + loops *(median)* | 10.20 ms | **1.23 ms** | **8.3×** |
| **Bookshelf Suite** | 100× math/vector macros + 24× `bs.raycast:run` *(median)* | 6.66 ms | **1.34 ms** | **5.0×** |
| **6 Unseen Modrinth Packs** | Blind anti-overfitting holdout (*DnT*, *Doors*, *SkyVoid*, *Titans*, etc.) | `1.00×` | — | **4.29× geomean** *(6/6 exact)* |
| **BACAP Advancements** *(v0.3 ref)* | 1,288 advs — `LOCATION` / `INVENTORY_CHANGED` (per 1k) | 563.3 / 278.5 ms | **7.04 / 7.62 ms** | **80.1× / 36.5×** |

- **Cross-version & head-to-head**: On **MC `26.3`** (JDK 25, `v0.5.1`), `MCF-JIT + Turbo` achieves a **9.98× mean / 12.02× steady geomean** across 5 real packs vs **Bellows `1.1.3`** (`1.24×`) and standalone Turbo (`1.04×`). On **MC `1.20.1`** (JDK 17, legacy `v0.3.0-alpha.1`), it hits **7.69×** on compute suites and cuts live 6-pack SMP datapack+advancement CPU by **-35%** (vs **Radon `0.6.13`** `1.02×`).
- **Allocation reduction**: On the checked-in reproducible evaluation suite (`evaluation/datapack/`, `v0.5.1`), `MCF-JIT + Turbo` cuts server-thread heap allocations by **134.5×** on `1.21.11` and **133.1×** on `26.4.1` (10/10 bit-exact; `INVENTORY_CHANGED` **172.9× / 175.5×**).

→ **Full multi-version benchmarks, head-to-head tables & profiler breakdowns: [docs/BENCHMARKS.md](docs/BENCHMARKS.md)**

---

## Compatibility & Safety

- **Zero `@Overwrite` / `@Redirect` Mixins**: Tested conflict-free alongside **Lithium `0.21.4` + Moonrise `0.9.0-beta.4` + FerriteCore `8.2.0` + Krypton `0.2.10`**, with **23/23 exact entity-index parity** under Moonrise and **1.75× super-additive** MSPT gains (collapsing Moonrise's heavier unindexed `@e` scans by **-92.6%**).
- **Zero Memory or Metaspace Leaks**: Compiled code uses non-`STRONG` unloadable JVM `HiddenClass`es linked via `SwitchPoint`. `/reload`, world close, and server shutdown deterministically detach old bytecode and clear entity indices, NBT filter caches, and execution state pools.
- **No Reload Lag Spikes**: Large functions and Tier-4 macros compile asynchronously off the tick thread while Vanilla handles initial calls seamlessly.
- **Graceful Modded Command Fallback**: Any unsupported or third-party modded command transparently falls back to cached Vanilla Brigadier dispatch with exact semantics.
- **Clean Production Artifacts**: CI verifies on every push that all 5 core modules have zero `net.minecraft.*` imports, standalone `datapack-turbo` JARs contain zero JIT classes, and no test fixtures or dev harnesses leak into release JARs.

---

## In-Game Commands

Both mods expose live telemetry, built-in runtime self-audits, and instant kill-switches (OP level 2+):

```mcfunction
# MCF-JIT
/mcfjit status                          # Engine state, compiled/pending counts, hit & fallback totals
/mcfjit stats                           # Top hot compiled functions & Tier-4 macro statistics
/mcfjit enable | disable                # Toggle JIT execution live without restarting
/mcfjit audit                           # Run an in-game JIT runtime integrity & parity audit

# Datapack Turbo
/dpturbo status                         # Active subsystems, tracked entities & advancement index coverage
/dpturbo stats                          # Selector hit rates, advancement skip % & NBT filter savings
/dpturbo reset_stats                    # Reset telemetry counters
/dpturbo enable | disable               # Toggle all Turbo optimizations live
/dpturbo entity|advancement|nbt on|off  # Toggle individual Turbo subsystems
/dpturbo audit [quick]                  # Verify live entity index & selective NBT parity against Vanilla
```

---

## How It Works

```
.mcfunction / Macro / Predicate JSON
        │
        ▼
  Orthogonal IR v2 + Frontend   ──  Zero-MC, zero-ASM Brigadier/Packrat frontend + 10-op IR + Layer-2 CFG/SSA
        │
        ▼
  JVM Bytecode JIT + Runtime    ──  Unloadable HiddenClasses, Tier-4 Parse+IR macro fusion, Shadow Spill, ScoreSlotTable
        │
        ▼
  Fabric + Datapack Turbo       ──  Zero-@Overwrite Mixins, live entity & advancement indices, selective entity NBT
```

All 8 active Minecraft targets (`1.20.4`, `1.21.1`–`1.21.11` on JDK 21 and `26.1.2`–`26.4.1` on JDK 25) share one version-independent Java 21 core with zero `net.minecraft.*` imports.

→ **Deep dive into modules, IR passes & version matrix: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**

---

## Verify Your Datapack & Build from Source

<details>
<summary><strong>Verify Any Datapack Against Pure Vanilla (One Command)</strong></summary>

You can differentially test **any** `.zip` or directory datapack (plus optional world saves or recorded/fuzzed player input traces) on real-Mixin headless Vanilla vs. MCF-JIT servers:

```bash
# Diff-test any datapack against pure Vanilla (with 2x-Vanilla RNG auto-masking)
./scripts/verify-datapack.sh 1.21.11 /path/to/datapack.zip --ticks 100 --auto-mask-rng --require-jit

# Run the built-in real-Mixin conformance suite (-Dmcfjit.verify=true + failFast)
./scripts/run-conformance.sh 1.21.11
./scripts/run-conformance.sh 26.4.1

# Run the reproducible 3-way ablation benchmark (Vanilla vs Turbo vs MCF-JIT+Turbo)
./scripts/run-eval.sh 1.21.11 --compare-baseline evaluation/baselines/1.21.11.json
./scripts/run-eval.sh 26.4.1 --compare-baseline evaluation/baselines/26.4.1.json
```

</details>

<details>
<summary><strong>Building from Source</strong></summary>

#### MC `1.20.4` / `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Gradle 8 + JDK 21)

```bash
# Run full JUnit 5 suite across all 5 shared cores + all 5 MC 1.20.4/1.21.x versions
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# Build all 10 remapped production Fabric JARs
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

#### MC `26.1.2` / `26.3` / `26.4.1` (`mc26/` Gradle 9 + JDK 25)

```bash
cd mc26
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

For MC `1.20.1` (JDK 17), check out [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1). See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#automated-verification--building-from-source) for output JAR paths.

</details>

---

## License

Released under the [MIT License](LICENSE). Bug reports (especially with a minimal reproducing datapack) and pull requests are welcome!
