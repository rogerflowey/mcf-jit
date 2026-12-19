# Architecture & Developer Guide

> Return to [README](../README.md) · [简体中文](../README_zh.md) · [Benchmarks](BENCHMARKS.md)

MCF-JIT & Datapack Turbo is designed around two strict engineering principles:

1. **Composable two-layer separation**: Pure data-structure & serialization optimizations live in **`datapack-turbo`** (zero JIT, standalone mod), while the IR compiler & JVM bytecode JIT live in **`mcf-jit`** (bundles `datapack-turbo` via Fabric Jar-in-Jar).
2. **Single version-independent core across 8 Minecraft versions**: `:mcf-ir` and `:mcf-jit-codegen` compile to Java 17 bytecode (`Opcodes.V17`, major 61) with **zero `net.minecraft.*` imports**, driving every target from MC `1.20.1` (JDK 17) through `1.21.x` (JDK 21) up to unobfuscated `26.x` (JDK 25).

---

## System Diagram

```
                         ┌───────────────────────────────────────────────────┐
                         │  Version-Independent Core (Java 17 / 0 MC imports)│
  .mcfunction /          │                                                   │
  Predicate JSON/SNBT ──▶│  :mcf-ir (Orthogonal IR v2 — 10 fixed IrOps)      │
                         │   • Table-driven OpRegistry + ANNOTATED_OPAQUE_CMD│
                         │   • Mem2Reg+DSE, LICM, RedundantFenceElim,        │
                         │     SwitchFormation, TailRecToLoop, Alias         │
                         │                        │                          │
                         │                        ▼                          │
                         │  :mcf-jit-codegen (OW2 ASM → Java 17 major 61)    │
                         │   • Unloadable HiddenClasses (no STRONG)          │
                         │   • INVOKEDYNAMIC + MutableCallSite + SwitchPoint │
                         │   • Automatic <5.5 KB hierarchical splitting      │
                         │   • Non-blocking async Tier-1 (>200 ops)          │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Static ABI Bridge (reflection-verified)
                         ┌────────────────────────▼──────────────────────────┐
                         │  MC-Version Fabric Adapters (0 @Overwrite Mixins) │
                         │   • :fabric-1.20.1 (Java 17)                      │
                         │   • :fabric via Stonecutter (1.21.1 / .4 / .8 /.11│
                         │   • mc26/:fabric (26.1.2 / 26.3 / 26.4.1, JDK 25) │
                         │   • ServerJitManager, ScoreSlotCache,             │
                         │     16³ ChunkSectionCache, Predicate SPI          │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Project dep + Fabric JiJ
                         ┌────────────────────────▼──────────────────────────┐
                         │  Standalone Zero-JIT Datapack Turbo (0 JIT deps)  │
                         │   • :datapack-turbo-1.20.1 (Java 17)              │
                         │   • :datapack-turbo via Stonecutter (1.21.1–.11)  │
                         │   • mc26/:datapack-turbo (26.1.2 / 26.3 / 26.4.1) │
                         │   • Live tag/type/type=#tag EntityIndex           │
                         │   • Advancement Trigger Inverted Indices          │
                         │   • FilteringCompoundTag (<1.21.6) &              │
                         │     FilteringValueOutput (>=1.21.6)               │
                         └───────────────────────────────────────────────────┘
```

---

## Key Design Decisions

### Orthogonal IR v2 & Zero-Drift `ANNOTATED_OPAQUE_CMD`
- The IR stays fixed at **10 orthogonal `IrOp` primitives**, decoupled from Minecraft version churn.
- **`OpRegistry.ANNOTATED_OPAQUE_CMD`** separates **compile-time effect annotation** (barrier removal, `callbackCapable` soundness, typed `spawnType` alias disambiguation, 16³ block-cache invalidation) from **hot-path native execution**.
- Proven hot primitives (`scoreboard`, `execute` queries & control flow, `data`, `tp`/`rotate`, `tag`, `function`/`return`/macros, `predicate`, `random`, `time query`, single-slot `item replace entity`, `VisualAudio`) execute natively; lower-frequency Vanilla commands dispatch directly through cached Brigadier `ParseResults` with **zero cross-version semantic drift**.

### Unloadable HiddenClasses & Safe `/reload`
- Compiled functions and predicates are defined as non-`STRONG` JVM `HiddenClass`es linked via `INVOKEDYNAMIC` + `MutableCallSite` + `SwitchPoint`.
- On `/reload`, invalidating the generation `SwitchPoint` cleanly detaches old classes so Metaspace is reclaimed by GC with zero memory leaks.
- Functions exceeding 200 IR ops compile asynchronously off the server tick thread (Tier-1) while serving requests via Vanilla fallback until ready, eliminating reload lag spikes.

### General Selective Entity NBT Serialization (All 8 Versions)
- Rather than hardcoding field hacks for specific mobs, `datapack-turbo` intercepts entity serialization generically using the exact top-level NBT keys needed by the query:
  - **`>= 1.21.6` (`1.21.8`, `1.21.11`, `26.x`)**: `FilteringValueOutput` skips unrequested top-level keys inside `Entity.saveWithoutId(ValueOutput)`.
  - **`< 1.21.6` (`1.20.1`, `1.21.1`, `1.21.4`)**: `FilteringCompoundTag` (with `toPlainCompoundTag()` unwrapping for exact-class `NbtUtils.compareNbt` parity + base-class eager-save Mixin guards).

### Live Entity & Advancement Indices (`datapack-turbo`)
- **Entity secondary index**: Maintains live `tag`, `type`, and `type=#tag` buckets per `ServerLevel` so selector queries (`@e[tag=...]`, `@e[type=...]`, `if entity`, `count`) avoid O(N) world entity scans.
- **Advancement inverted indices**: Indexes active listeners by trigger kind, item, recipe, biome/dimension/position predicates, and epoch-cached predicate slots — routinely achieving **96%–99.99% listener skip rates** with zero missing or extra grants.

---

## Supported Version Matrix & Module Breakdown

| Minecraft Version | Java Runtime | Build Architecture | Selective Entity NBT Engine | Standalone Zero-JIT JAR | Full JIT + Turbo JAR (JiJ) |
|---|:---:|---|---|---|---|
| **`1.20.1`** | **Java 17+** | Dedicated Java 17 modules (`:datapack-turbo-1.20.1`, `:fabric-1.20.1`) | `FilteringCompoundTag` | `datapack-turbo-1.20.1-*.jar` | `mcf-jit-fabric-1.20.1-*.jar` |
| **`1.21.1`** *(>=1.21 <=1.21.1)* | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringCompoundTag` | `datapack-turbo-1.21.1-*.jar` | `mcf-jit-fabric-1.21.1-*.jar` |
| **`1.21.4`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringCompoundTag` | `datapack-turbo-1.21.4-*.jar` | `mcf-jit-fabric-1.21.4-*.jar` |
| **`1.21.8`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringValueOutput` | `datapack-turbo-1.21.8-*.jar` | `mcf-jit-fabric-1.21.8-*.jar` |
| **`1.21.11`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringValueOutput` | `datapack-turbo-1.21.11-*.jar` | `mcf-jit-fabric-1.21.11-*.jar` |
| **`26.1.2`** *(>=26.1 <=26.1.2)* | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.1.2-*.jar` | `mcf-jit-fabric-26.1.2-*.jar` |
| **`26.3`** | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.3-*.jar` | `mcf-jit-fabric-26.3-*.jar` |
| **`26.4.1`** *(>=26.4 <=26.4.1)* | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.4.1-*.jar` | `mcf-jit-fabric-26.4.1-*.jar` |

| Module | Bytecode / MC Deps | Role |
|---|---|---|
| `:mcf-ir` | Java 17 (0 MC deps) | Parser (`.mcfunction`, `pack.mcmeta` overlays, Predicate JSON/SNBT), 10-op Orthogonal IR v2, declarative `OpRegistry`, effect/alias analyses, optimization passes, CFG lowering |
| `:mcf-jit-codegen` | Java 17 + ASM (0 MC deps) | Unloadable HiddenClass Java 17 bytecode emitter (`McfBytecodeCompiler`, `PredicateBytecodeCompiler`), hierarchical `<5.5 KB` method splitter, async `TieredJitEngine` |
| `:datapack-turbo-1.20.1` | Java 17 / MC `1.20.1` | Standalone zero-JIT mod (`datapack_turbo`) with `FilteringCompoundTag` |
| `:fabric-1.20.1` | Java 17 / MC `1.20.1` | MC `1.20.1` JIT runtime bridge, JiJ-bundles `:mcf-ir`, `:mcf-jit-codegen`, and `:datapack-turbo-1.20.1` |
| `:datapack-turbo` *(Stonecutter)* | Java 21 / MC `1.21.1`–`1.21.11` | Shared source tree producing 4 MC `1.21.x` standalone zero-JIT JARs |
| `:fabric` *(Stonecutter)* | Java 21 / MC `1.21.1`–`1.21.11` | Shared source tree producing 4 MC `1.21.x` JIT JARs (each JiJ-bundling its matching `datapack-turbo`) |
| `mc26/:datapack-turbo` *(Stonecutter)* | Java 25 / MC `26.1.2`–`26.4.1` | Unobfuscated Gradle 9 + Loom `1.20.2` shared source tree producing 3 MC `26.x` standalone zero-JIT JARs |
| `mc26/:fabric` *(Stonecutter)* | Java 25 / MC `26.1.2`–`26.4.1` | Unobfuscated MC `26.x` JIT JARs mounting `../mcf-ir` & `../mcf-jit-codegen` directly |

---

## Automated Verification & Building from Source

The repository ships **539 unique JUnit 5 tests** across **3 JDKs × 8 Minecraft versions** (JDK 21 `353/353` + JDK 17 native `127/127` + JDK 25 `295/295`), including reflection-based `OpRegistry` ABI completeness verification on every MC version and OW2 ASM `CheckClassAdapter` validation over **36,745 / 36,745** real Modrinth functions and **1,793 / 1,793** predicates.

### 1. MC `1.20.1` & `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Root Gradle `8.14.3` + JDK 21)

Gradle + Fabric Loom `1.13.6` runs on **JDK 21** (automatically compiling `:mcf-ir`, `:mcf-jit-codegen`, `:datapack-turbo-1.20.1`, and `:fabric-1.20.1` with `--release 17`):

```bash
# Run all JUnit 5 tests across MC 1.20.1 & 1.21.x
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test chiseledTest

# Optionally verify Java 17 runtime execution natively on a JDK 17 JVM
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test -PtestJavaVersion=17

# Build all 10 remapped production Fabric JARs
./gradlew :datapack-turbo-1.20.1:remapJar :fabric-1.20.1:remapJar chiseledRemapJar
```

### 2. MC `26.1.2` / `26.3` / `26.4.1` (`mc26/` Gradle `9.9.4` + Unobfuscated Loom `1.20.2` + JDK 25)

```bash
cd mc26
# Run all JUnit 5 tests on JDK 25 & build all 6 unobfuscated production Fabric JARs
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

### Output JAR Locations (16 total)
- **MC `1.20.1` (Java 17)**: `datapack-turbo-1.20.1/build/libs/*.jar`, `fabric-1.20.1/build/libs/*.jar`
- **MC `1.21.1` / `.4` / `.8` / `.11` (Java 21)**: `datapack-turbo/versions/<ver>/build/libs/*.jar`, `fabric/versions/<ver>/build/libs/*.jar`
- **MC `26.1.2` / `26.3` / `26.4.1` (Java 25)**: `mc26/datapack-turbo/versions/<ver>/build/libs/*.jar`, `mc26/fabric/versions/<ver>/build/libs/*.jar`
