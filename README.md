<div align="center">

# MCF-JIT & Datapack Turbo

**Run heavy Minecraft datapacks at native JVM speed — without breaking a single tick of vanilla behavior.**

[![CI](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml/badge.svg)](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/rogerflowey/mcf-jit?include_prereleases&style=flat&color=2ea043)](https://github.com/rogerflowey/mcf-jit/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20%E2%80%93%2026.4.1-blue?style=flat)](docs/ARCHITECTURE.md#supported-version-matrix--module-breakdown)
[![Fabric](https://img.shields.io/badge/Loader-Fabric-dbd0b4?style=flat)](https://fabricmc.net/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=flat)](LICENSE)

[**Quick Start**](#quick-start) · [**Performance**](#performance-at-a-glance) · [**Which Mod?**](#two-mods-one-suite) · [**Compatibility**](#compatibility--safety) · [**Benchmarks**](docs/BENCHMARKS.md) · [**Architecture**](docs/ARCHITECTURE.md) · [**简体中文**](README_zh.md)

</div>

---

## Why MCF-JIT?

Large RPG/CTM adventure maps, Animated Java rigs, massive advancement packs (like BACAP), and mechanics-heavy datapacks can tank server TPS — and general performance mods like Lithium or Moonrise leave Minecraft's datapack execution layer untouched.

**MCF-JIT & Datapack Turbo** fills that gap for Fabric servers and singleplayer worlds:

- **Massive Real-World Speedups** — **5×–29× faster** on heavy `.mcfunction` workloads, **10×–250× faster** on advancement triggers, and **16%–32% lower whole-server MSPT** on real multiplayer CTM/RPG maps (*Apiary CTM*, *Across The Time II*, *Ascension: Aftertide*).
- **100% Bit-Exact Vanilla Parity** — Verified across 40,000+ real-world functions and live multiplayer sessions. Zero semantic drift, safe `/reload`, and an instant in-game toggle.
- **Server-Side Only** — Drop it on your Fabric server and vanilla clients can join with nothing to install (also works seamlessly in singleplayer).
- **Drop-In Modpack Compatibility** — **Zero `@Overwrite` and zero `@Redirect` Mixins** across all active Minecraft versions; tested conflict-free alongside **Lithium** and **Moonrise**.
- **Broad Version Coverage** — Active `v0.5.x` builds for **MC `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11`** (Java 21+) and **`26.1.2`, `26.3`, `26.4.1`** (Java 25+), with **MC `1.20.1`** (Java 17) maintained on [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) (`v0.3.0-alpha.1`).

---

## Two Mods, One Suite

Choose the level of optimization that fits your server:

| Mod | JAR to Install | What It Does | Best For |
|---|---|---|---|
| **MCF-JIT** *(Recommended)* | `mcf-jit-fabric-<mc>-*.jar` | Compiles hot `.mcfunction`s and predicates to native JVM bytecode at runtime **and** automatically bundles **Datapack Turbo** via Jar-in-Jar. | Most servers, RPG/CTM maps, Animated Java, heavy datapacks. |
| **Datapack Turbo** *(Standalone)* | `datapack-turbo-<mc>-*.jar` | **Zero-JIT** pure data-structure optimizations: live entity `tag`/`type` indices, advancement trigger inverted indices, and selective entity NBT serialization. | Minimalist setups or servers that only want zero-JIT vanilla data-structure speedups. |

> **Note:** Do not install both JARs together — `mcf-jit-fabric` already embeds the matching version of `datapack-turbo`.

---

## Performance at a Glance

Measured on real headless Fabric Dedicated Servers with bit-exact scoreboard, entity, and advancement verification:

| Scenario | Workload | Vanilla | **MCF-JIT + Turbo** | Improvement |
|---|---|---:|---:|---:|
| **Animated Java Rigs** | *Stellarity* — 36 live Empress of Light rigs (`1.21.11`) | 11.04 ms | **0.38 ms** | **29.1× faster** |
| **Heavy Scoreboard Logic** | *Pool & Billiards* — 6,108-cmd neural network (`1.21.11`) | 9.99 ms | **1.05 ms** | **9.6× faster** |
| **Raycasting & Macros** | Raycasts + dynamic macros + loops (`1.21.11`) | 9.13 ms | **1.03 ms** | **8.9× faster** |
| **Advancement Packs** | *BACAP* (1,288 advs) `LOCATION` trigger (`1.21.11`) | 563.3 ms | **7.04 ms** | **80.1× faster** |
| **Live CTM Map (1.21.8)** | *Ascension: Aftertide* — 1,580 fns, 215 macros (`async-profiler`) | 6.13 ms MSPT | **4.29 ms MSPT** | **-30.0% MSPT** *(Cmd CPU 1.63×)* |
| **Live Mega RPG Map** | *Across The Time II* — 40,205 functions, 3,502 advs (`1.21.11`) | 11.92 ms MSPT | **9.51 ms MSPT** | **-20.2% MSPT** *(Idle -48%)* |
| **Stacked w/ Performance Mods** | *Apiary CTM* on `Lithium + Moonrise + FerriteCore + Krypton` (`1.21.11`) | 7.33 ms *(Opt Stack)* | **6.04 ms** *(+ MCF-JIT)* | **-17.7% extra MSPT** *(Selectors -95.2%)* |

On **MC `26.3`** (OpenJDK 25), direct same-server benchmarks against **Bellows `1.1.3`** show an **8.97× geomean** over Vanilla (vs Bellows `1.18×`, standalone Turbo `1.05×` — and **8.67× faster than Bellows** on `stellarity_aj`). On **MC `1.20.1`** (JDK 17), `MCF-JIT + Turbo` delivers **7.69×** on compute suites and **-35% datapack+advancement CPU** on live 6-pack SMP (vs Radon `0.6.13` `1.02×`).

→ **See full multi-version benchmarks, head-to-head comparisons & profiling details in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).**

---

## Quick Start

### 1. Requirements

- **Fabric Loader** (`>=0.18.0` for `1.20.1`/`1.21.x`; `>=0.19.0` for `26.x`) + matching **Fabric API**
- **Supported Minecraft & Java versions:**
  - **Java 21+**: `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11`
  - **Java 25+**: `26.1.2`, `26.3`, `26.4.1`
  - **Java 17+** *(legacy)*: `1.20.1` on [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) (`v0.3.0-alpha.1`)

### 2. Install

1. Download the JAR matching your Minecraft version from [**GitHub Releases**](https://github.com/rogerflowey/mcf-jit/releases).
2. Drop **`mcf-jit-fabric-<mc>-*.jar`** (or standalone **`datapack-turbo-<mc>-*.jar`**) into your server's `mods/` folder.
3. Start the server — hot functions and predicates compile automatically in the background with no configuration required.

### 3. In-Game Commands

Both mods include live status reporting and instant kill-switches (require OP):

```mcfunction
# MCF-JIT
/mcfjit status              # Show compilation counts and engine state
/mcfjit stats               # Detailed runtime hit/fallback statistics
/mcfjit enable | disable    # Toggle JIT execution live without restarting

# Datapack Turbo
/dpturbo status             # Show active subsystems (entity index, advancements, NBT)
/dpturbo stats              # Show index skip rates and selective NBT savings
/dpturbo enable | disable   # Toggle all Turbo optimizations live
/dpturbo entity|advancement|nbt on|off   # Toggle individual subsystems
```

---

## Compatibility & Safety

- **Zero `@Overwrite` / `@Redirect` Mixins & Super-Additive Synergy**: Verified conflict-free alongside **Lithium `0.21.4` + Moonrise `0.9.0-beta.4` + FerriteCore `8.2.0` + Krypton `0.2.10`** with **23/23 exact entity-index parity** after active chunk-crossing gameplay — cutting MSPT an extra **-17.7%** on top of the full optimization stack (**1.81× super-additive** vs standalone gains).
- **Zero Metaspace Leaks on `/reload`**: Compiled functions use unloadable JVM `HiddenClass`es invalidated via `SwitchPoint`, so reloading datapacks cleanly frees old bytecode.
- **No Reload Lag Spikes**: Large functions compile asynchronously off the tick thread while Vanilla handles initial calls seamlessly.
- **Graceful Fallback**: Any unsupported command or modded command syntax transparently falls back to Vanilla Brigadier dispatch with exact semantics.

---

## How It Works

```
.mcfunction / Predicate JSON
        │
        ▼
  Orthogonal IR v2      ──  Unified Brigadier frontend + version-independent IR (0 MC imports) + Layer-2 SSA/CFG
        │
        ▼
  JVM Bytecode JIT      ──  Unloadable JVM HiddenClasses, async Tier-1, CFG chunk outliner, 7-domain runtime ABI
        │
        ▼
  Fabric + Turbo Layer  ──  Live entity & advancement indices + general selective NBT serialization
```

→ **Read the full technical deep dive, module breakdown & version matrix in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).**

<details>
<summary><strong>Building from Source</strong></summary>

#### MC `1.21.x` (Gradle 8 + JDK 21)

```bash
# Run all JUnit 5 tests across all 5 shared cores + MC 1.21.1 / .4 / .8 / .11
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# Build all 8 production Fabric JARs (1.21.1 / .4 / .8 / .11)
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

#### MC `26.1.2` / `26.3` / `26.4.1` (`mc26/` Gradle 9 + JDK 25)

```bash
cd mc26
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

For MC `1.20.1` (JDK 17), check out the [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) branch. See [docs/ARCHITECTURE.md#automated-verification--building-from-source](docs/ARCHITECTURE.md#automated-verification--building-from-source) for output JAR paths.

</details>

---

## License

Released under the [MIT License](LICENSE). Issues, bug reports with reproducible datapacks, and pull requests are welcome!
