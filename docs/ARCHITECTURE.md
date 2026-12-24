# Architecture & Developer Guide

> Return to [README](../README.md) · [简体中文](../README_zh.md) · [Benchmarks](BENCHMARKS.md)

MCF-JIT & Datapack Turbo is designed around two strict engineering principles:

1. **Composable two-layer separation**: Pure data-structure & serialization optimizations live in **`datapack-turbo`** (zero JIT, standalone mod), while the IR compiler & JVM bytecode JIT live in **`mcf-jit`** (bundles `datapack-turbo` via Fabric Jar-in-Jar).
2. **Single version-independent core across 8 active Minecraft versions**: `:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`, and `:datapack-turbo-common` compile to Java 21 bytecode (`--release 21`) with **zero `net.minecraft.*` imports**, driving every active target from MC `1.20.4` & `1.21.1`–`1.21.11` (JDK 21) through unobfuscated `26.1.2`–`26.4.1` (JDK 25). Legacy MC `1.20.1` (Java 17) is maintained separately on `legacy/mc-1.20.1`.

---

## System Diagram

```
                         ┌───────────────────────────────────────────────────┐
                         │  Version-Independent Core (Java 21 / 0 MC imports)│
  .mcfunction /          │                                                   │
  Predicate JSON/SNBT ──▶│  :mcf-ir (Orthogonal IR v2 — 10 fixed IrOps)      │
                         │   • Table-driven OpRegistry + ANNOTATED_OPAQUE_CMD│
                         │   • Unified PredicateTreeLowerer + PredicateSpecs │
                         │   • Mem2Reg+DSE, LICM, RedundantFenceElim,        │
                         │     CfgGvnCse, CfgDse, ShadowSpillPolicy          │
                         │                        │                          │
                         │                        ▼                          │
                         │  :mcf-brigadier-frontend (0 MC, 0 ASM)            │
                         │   • Incremental Packrat spine extractor           │
                         │   • SNBT structural splitter (SnbtHostOps)        │
                         │   • Brigadier-to-IR lifter & JSON pred adapter    │
                         │                        │                          │
                         │                        ▼                          │
                         │  :mcf-jit-codegen + :mcf-jit-runtime (Java 21)    │
                         │   • Unloadable HiddenClasses (no STRONG)          │
                         │   • Tier-4 fused macro compiler (Parse+IR ASM)    │
                         │   • INVOKEDYNAMIC + MutableCallSite + SwitchPoint │
                         │   • CfgMethodOutliner + LegacyIrSplitter + Spill  │
                         │   • Lock-free TieredCallSiteRuntime + ScoreSlot   │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Static ABI Bridge (reflection-verified)
                         ┌────────────────────────▼──────────────────────────┐
                         │  MC-Version Fabric Adapters (0 @Overwrite Mixins) │
                         │   • :fabric via Stonecutter (1.20.4 / 1.21.1–.11) │
                         │   • mc26/:fabric (26.1.2 / 26.3 / 26.4.1, JDK 25) │
                         │   • ServerJitManager, ScoreSlotCache,             │
                         │     16³ ChunkSectionCache, Predicate SPI          │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Project dep + Fabric JiJ
                         ┌────────────────────────▼──────────────────────────┐
                         │  Standalone Zero-JIT Datapack Turbo (0 JIT deps)  │
                         │   • :datapack-turbo via Stonecutter (1.20.4–.11)  │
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

### General Selective Entity NBT Serialization (All 9 Versions)
- Rather than hardcoding field hacks for specific mobs, `datapack-turbo` intercepts entity serialization generically using the exact top-level NBT keys needed by the query:
  - **`>= 1.21.6` (`1.21.8`, `1.21.11`, `26.x`)**: `FilteringValueOutput` skips unrequested top-level keys inside `Entity.saveWithoutId(ValueOutput)`.
  - **`< 1.21.6` (`1.20.1`, `1.20.4`, `1.21.1`, `1.21.4`)**: `FilteringCompoundTag` (with `toPlainCompoundTag()` unwrapping for exact-class `NbtUtils.compareNbt` parity + base-class eager-save Mixin guards).

### Live Entity & Advancement Indices (`datapack-turbo`)
- **Entity secondary index**: Maintains live `tag`, `type`, and `type=#tag` buckets per `ServerLevel` so selector queries (`@e[tag=...]`, `@e[type=...]`, `if entity`, `count`) avoid O(N) world entity scans.
- **Advancement inverted indices**: Indexes active listeners by trigger kind, item, recipe, biome/dimension/position predicates, and epoch-cached predicate slots — routinely achieving **96%–99.99% listener skip rates** with zero missing or extra grants.

---

## Supported Version Matrix & Module Breakdown

| Minecraft Version | Java Runtime | Build Architecture | Selective Entity NBT Engine | Standalone Zero-JIT JAR | Full JIT + Turbo JAR (JiJ) |
|---|:---:|---|---|---|---|
| **`1.20.1`** *(legacy branch)* | **Java 17+** | Maintained on [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) | `FilteringCompoundTag` | `datapack-turbo-1.20.1-*.jar` | `mcf-jit-fabric-1.20.1-*.jar` |
| **`1.20.4`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringCompoundTag` | `datapack-turbo-1.20.4-*.jar` | `mcf-jit-fabric-1.20.4-*.jar` |
| **`1.21.1`** *(>=1.21 <=1.21.1)* | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringCompoundTag` | `datapack-turbo-1.21.1-*.jar` | `mcf-jit-fabric-1.21.1-*.jar` |
| **`1.21.4`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringCompoundTag` | `datapack-turbo-1.21.4-*.jar` | `mcf-jit-fabric-1.21.4-*.jar` |
| **`1.21.8`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringValueOutput` | `datapack-turbo-1.21.8-*.jar` | `mcf-jit-fabric-1.21.8-*.jar` |
| **`1.21.11`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`) | `FilteringValueOutput` | `datapack-turbo-1.21.11-*.jar` | `mcf-jit-fabric-1.21.11-*.jar` |
| **`26.1.2`** *(>=26.1 <=26.1.2)* | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.1.2-*.jar` | `mcf-jit-fabric-26.1.2-*.jar` |
| **`26.3`** | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.3-*.jar` | `mcf-jit-fabric-26.3-*.jar` |
| **`26.4.1`** *(>=26.4 <=26.4.1)* | **Java 25+** | `mc26/` Gradle 9 + Unobfuscated Loom `1.20.2` + Stonecutter `0.10.1` | `FilteringValueOutput` | `datapack-turbo-26.4.1-*.jar` | `mcf-jit-fabric-26.4.1-*.jar` |

| Module | Bytecode / MC Deps | Role |
|---|---|---|
| `:mcf-ir` | Java 21 (0 MC deps) | Parser (`.mcfunction`, `pack.mcmeta` overlays, Predicate JSON/SNBT), unified `PredicateTreeLowerer` & `PredicateSpecs`, 10-op Orthogonal IR v2, declarative `OpRegistry`, effect/alias/flow analyses (`ExprFolder`, `RegionFlowUtils`, `PromotedSlotAnalyzer`), Layer-1 & Layer-2 CFG passes (`Mem2Reg`, `LICM`, `CfgGvnCse`, `CfgDse`, `ShadowSpillPolicy`), and `IrVerifier` |
| `:mcf-brigadier-frontend` | Java 21 (0 MC, 0 ASM deps) | Universal Incremental Packrat spine extractor, SNBT structural splitter (`SnbtHostOps`), Brigadier-to-IR lifter, and Gson-backed `JsonPredicateLowerer` adapter |
| `:mcf-jit-codegen` | Java 21 + ASM (0 MC deps) | Unloadable HiddenClass bytecode emitter (`McfBytecodeCompiler`, `LegacyIrSplitter`, `PredicateBytecodeCompiler`, `CfgMethodOutliner`), Tier-4 Parse+IR fused macro compiler (`AbstractTier4MacroController`, `Tier4FusedMacroLine`/`Function`, `FusedMacroGuardCompiler`), and Shadow Spill Frame lowering |
| `:mcf-jit-runtime` | Java 21 (0 MC deps) | Lock-free `TieredCallSiteRuntime`, `ScoreSlotTable` (2048-slot 4-way Murmur3 objective cache + 16K score slot table), `HolderBucketIndex`, `DirectLeafCommandPolicy`, `MacroFormatUtil`, and `BoundedReadCache` |
| `:datapack-turbo-common` | Java 21 (0 MC deps) | Shared zero-MC `datapack-turbo` core data structures (`AbstractTriggerIndex`, `DenseIdList`, `SharedHolderSetIndex`) and telemetry |
| `:datapack-turbo` *(Stonecutter)* | Java 21 / MC `1.20.4` & `1.21.1`–`1.21.11` | Shared source tree producing 5 MC `1.20.4`/`1.21.x` standalone zero-JIT JARs (harnesses isolated in `test`) |
| `:fabric` *(Stonecutter)* | Java 21 / MC `1.20.4` & `1.21.1`–`1.21.11` | Shared source tree producing 5 MC `1.20.4`/`1.21.x` JIT JARs (each JiJ-bundling all 4 core JARs + matching `datapack-turbo`; harnesses isolated in `test`) |
| `mc26/:datapack-turbo` *(Stonecutter)* | Java 25 / MC `26.1.2`–`26.4.1` | Unobfuscated Gradle 9 + Loom `1.20.2` shared source tree producing 3 MC `26.x` standalone zero-JIT JARs |
| `mc26/:fabric` *(Stonecutter)* | Java 25 / MC `26.1.2`–`26.4.1` | Unobfuscated MC `26.x` JIT JARs mounting shared core modules directly |

---

## Automated Verification & Building from Source

The repository ships full JUnit 5 test coverage across **2 JDKs × 8 active Minecraft versions** (JDK 21 `1.20.4` & `1.21.1`–`1.21.11` + JDK 25 `26.1.2`–`26.4.1`), including reflection-based `OpRegistry` ABI completeness verification on every MC version, OW2 ASM `CheckClassAdapter` validation, compiler differential fuzzing, concurrency/unload stress tests, real-Mixin headless conformance (`1.20.4`, `1.21.1`, `1.21.11`, `26.4.1` with `-Dmcfjit.verify=true -Dmcfjit.verify.failFast=true`), and automated JAR hygiene gates (zero MC deps in core JARs, zero ASM in frontend, zero JIT classes in standalone Turbo, zero test fixtures or harnesses in production JARs).

### 1. MC `1.20.4` / `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Root Gradle `8.14.3` + JDK 21)

```bash
# Run all JUnit 5 tests across core modules & MC 1.20.4/1.21.x
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# Build all 10 remapped production Fabric JARs
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

### 2. MC `26.1.2` / `26.3` / `26.4.1` (`mc26/` Gradle `9.9.4` + Unobfuscated Loom `1.20.2` + JDK 25)

```bash
cd mc26
# Run all JUnit 5 tests on JDK 25 & build all 6 unobfuscated production Fabric JARs
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

### Output JAR Locations (16 active `v0.5.1` JARs)
- **MC `1.20.4` / `1.21.1` / `.4` / `.8` / `.11` (Java 21)**: `datapack-turbo/versions/<ver>/build/libs/*.jar`, `fabric/versions/<ver>/build/libs/*.jar`
- **MC `26.1.2` / `26.3` / `26.4.1` (Java 25)**: `mc26/datapack-turbo/versions/<ver>/build/libs/*.jar`, `mc26/fabric/versions/<ver>/build/libs/*.jar`
