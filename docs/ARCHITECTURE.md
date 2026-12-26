# Architecture & Developer Guide

> Return to [README](../README.md) · [简体中文](../README_zh.md) · [Benchmarks](BENCHMARKS.md)

MCF-JIT & Datapack Turbo is designed around two strict engineering principles:

1. **Composable two-layer separation**: Pure data-structure & serialization optimizations live in **`datapack-turbo`** (zero JIT, standalone mod), while the IR compiler & JVM bytecode JIT live in **`mcf-jit`** (bundles `datapack-turbo` via Fabric Jar-in-Jar).
2. **Single version-independent core across all active Minecraft versions**: `:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`, and `:datapack-turbo-common` compile to Java 21 bytecode (`--release 21`) with **zero `net.minecraft.*` imports**, driving all **5 active trunk targets** (`1.20.4` & `1.21.1`–`1.21.11`, JDK 21, **10 active JARs**). Unobfuscated MC `26.1.2`–`26.4.1` (JDK 25) is frozen on branch [`freeze/mc-26`](https://github.com/rogerflowey/mcf-jit/tree/freeze/mc-26), and legacy MC `1.20.1` (Java 17) is maintained separately on [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1).

---

## System Diagram

```
                         ┌───────────────────────────────────────────────────┐
                         │  Version-Independent Core (Java 21 / 0 MC imports)│
  .mcfunction /          │                                                   │
  Predicate JSON/SNBT ──▶│  :mcf-ir (Orthogonal IR v2 — 10 fixed IrOps)      │
                         │   • Table-driven OpRegistry + ANNOTATED_OPAQUE_CMD│
                         │   • Unified IrRewriter, PredicateTreeLowerer      │
                         │   • Layer-1 structural passes & ClusterPlanner    │
                         │   • Layer-2 CFG/SSA (SCCP, GVN-CSE, LICM,         │
                         │     FenceElim, DSE) & CFG inlining                │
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
                         │   • FusedMacroBytecodeCompiler (Tier-4 Parse+IR)  │
                         │   • PlainCallSlot + Tier-2 Call-Cluster           │
                         │   • TopLevelOutliner + CfgMethodOutliner +        │
                         │     MethodEmitCtx                                 │
                         │   • Lock-free TieredCallSiteRuntime,              │
                         │     ClusterPromotionCoordinator, ScoreSlotTable   │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Static ABI Bridge (reflection-verified)
                         ┌────────────────────────▼──────────────────────────┐
                         │  MC-Version Fabric Adapters (0 @Overwrite Mixins) │
                         │   • :fabric via Stonecutter (1.20.4 / 1.21.1–.11) │
                         │   • src/mc1204/ + src/mc121plus/ compat adapters  │
                         │   • ServerJitManager, ScoreSlotTable,             │
                         │     SelectorCompiler/Collectors/RuntimeOps,       │
                         │     16³ ChunkSectionCache, Predicate SPI          │
                         └────────────────────────┬──────────────────────────┘
                                                  │ Project dep + Fabric JiJ
                         ┌────────────────────────▼──────────────────────────┐
                         │  Standalone Zero-JIT Datapack Turbo (0 JIT deps)  │
                         │   • :datapack-turbo via Stonecutter (1.20.4–.11)  │
                         │   • src/mc1204/ + src/mc121plus/ + src/pre1216/   │
                         │   • Live tag/type/type=#tag EntityIndex           │
                         │   • SharedBitSetTriggerIndex Advancement Indices  │
                         │   • FilteringCompoundTag (<1.21.6) &              │
                         │     FilteringValueOutput (>=1.21.6)               │
                         └───────────────────────────────────────────────────┘
```

---

## Key Design Decisions

### Orthogonal IR v2 & Zero-Drift `ANNOTATED_OPAQUE_CMD`
- The IR stays fixed at **10 orthogonal `IrOp` primitives**, decoupled from Minecraft version churn, with uniform recursive rewrites via `IrRewriter`.
- **`OpRegistry.ANNOTATED_OPAQUE_CMD`** separates **compile-time effect annotation** (barrier removal, `callbackCapable` soundness, typed `spawnType` alias disambiguation, 16³ block-cache invalidation) from **hot-path native execution**.
- Layer-1 runs high-level structural passes (`TagDevirtualize`, `SelectorCanonicalize`, `ConditionCostReorder`, `SwitchFormation`, `TailRecToLoop`, `ForEachFusion`) and `ClusterPlanner`; all dataflow/SSA optimizations (`CfgSccp`, `CfgGvnCse`, `CfgLicm`, `CfgFenceElim`, `CfgDse`) and hot-callee inlining operate uniformly at Layer-2 on the lowered CFG/SSA representation (`SemanticToCfgLowerer` + `CfgSsaOptimizer`).
- Proven hot primitives (`scoreboard`, `execute` queries & control flow, `data`, `tp`/`rotate`, `tag`, `function`/`return`/macros, `predicate`, `random`, `time query`, `VisualAudio`) execute natively; lower-frequency Vanilla commands dispatch directly through cached Brigadier `ParseResults` with **zero cross-version semantic drift**.

### Unloadable HiddenClasses, `PlainCallSlot`, & Safe `/reload`
- Compiled functions and predicates are defined as non-`STRONG` JVM `HiddenClass`es. Static plain inter-function calls dispatch directly through `ConstantDynamic`-bound `PlainCallSlot` monomorphic targets (and hot call-graphs promote into fused Tier-2 Call-Clusters via `ClusterBytecodeCompiler` + `ClusterPromotionCoordinator`), while macro dispatch uses `MutableCallSite` + `FusedMacroBytecodeCompiler` (with Phase-1 entry bytecode capped below HotSpot C2's `HugeMethodLimit`).
- Oversized straight-line/unrolled functions (>160 top-level ops) and giant top-level switches are outlined in O(N) time with zero-spill chunking and balanced binary-range bucket dispatch by `TopLevelOutliner`, falling back automatically to Layer-2 CFG splitting via `CfgMethodOutliner` below C2's inline/compilation budget.
- On `/reload` or runtime assumption invalidation, `TieredCallSiteRuntime` advances the generation counter, drains queued compilations, and clears `PlainCallSlot` / macro call-site targets — cleanly detaching old hidden classes so Metaspace is reclaimed by GC with zero memory leaks.
- Functions exceeding 200 IR ops compile asynchronously off the server tick thread (Tier-1) while serving requests via Vanilla fallback until ready, eliminating reload lag spikes.

### General Selective Entity NBT Serialization
- Rather than hardcoding field hacks for specific mobs, `datapack-turbo` intercepts entity serialization generically using the exact top-level NBT keys needed by the query (modularized across `EntityNbtFilterBridge`, `EntityNbtDirectSerializer`, `BlockEntityNbtFilter`, `SelectiveNbtPatcher`, `NbtPathKeyExtractor`, and `RegistryOpsCache`):
  - **`>= 1.21.6` (`1.21.8`, `1.21.11`, and frozen `26.x`)**: `FilteringValueOutput` skips unrequested top-level keys inside `Entity.saveWithoutId(ValueOutput)`.
  - **`< 1.21.6` (`1.20.4`, `1.21.1`, `1.21.4`, and legacy `1.20.1`)**: `FilteringCompoundTag` (with `toPlainCompoundTag()` unwrapping for exact-class `NbtUtils.compareNbt` parity + base-class eager-save Mixin guards).

### Live Entity & Advancement Indices (`datapack-turbo`)
- **Entity secondary index**: Maintains live `tag`, `type`, and `type=#tag` buckets per `ServerLevel` so selector queries (`@e[tag=...]`, `@e[type=...]`, `if entity`, `count`) avoid O(N) world entity scans.
- **Advancement inverted indices**: Unified around `SharedBitSetTriggerIndex`, indexing active listeners by trigger kind, item, recipe, entity type, biome/dimension/position predicates, and epoch-cached predicate slots — routinely achieving **96%–99.99% listener skip rates** with zero missing or extra grants.

---

## Supported Version Matrix & Module Breakdown

| Minecraft Version | Java Runtime | Build Architecture / Branch | Selective Entity NBT Engine | Standalone Zero-JIT JAR | Full JIT + Turbo JAR (JiJ) |
|---|:---:|---|---|---|---|
| **`1.20.1`** *(legacy branch)* | **Java 17+** | Maintained on [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) | `FilteringCompoundTag` | `datapack-turbo-1.20.1-*.jar` | `mcf-jit-fabric-1.20.1-*.jar` |
| **`1.20.4`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`, `src/mc1204/`) | `FilteringCompoundTag` | `datapack-turbo-1.20.4-*.jar` | `mcf-jit-fabric-1.20.4-*.jar` |
| **`1.21.1`** *(>=1.21 <=1.21.1)* | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`, `src/mc121plus/`) | `FilteringCompoundTag` | `datapack-turbo-1.21.1-*.jar` | `mcf-jit-fabric-1.21.1-*.jar` |
| **`1.21.4`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`, `src/mc121plus/`) | `FilteringCompoundTag` | `datapack-turbo-1.21.4-*.jar` | `mcf-jit-fabric-1.21.4-*.jar` |
| **`1.21.8`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`, `src/mc121plus/`) | `FilteringValueOutput` | `datapack-turbo-1.21.8-*.jar` | `mcf-jit-fabric-1.21.8-*.jar` |
| **`1.21.11`** | **Java 21+** | Stonecutter `0.7.11` shared tree (`:datapack-turbo`, `:fabric`, `src/mc121plus/`) | `FilteringValueOutput` | `datapack-turbo-1.21.11-*.jar` | `mcf-jit-fabric-1.21.11-*.jar` |
| **`26.1.2`** *(frozen branch)* | **Java 25+** | Frozen on [`freeze/mc-26`](https://github.com/rogerflowey/mcf-jit/tree/freeze/mc-26) (`mc26/` Gradle 9 + Unobfuscated Loom) | `FilteringValueOutput` | `datapack-turbo-26.1.2-*.jar` | `mcf-jit-fabric-26.1.2-*.jar` |
| **`26.3`** *(frozen branch)* | **Java 25+** | Frozen on [`freeze/mc-26`](https://github.com/rogerflowey/mcf-jit/tree/freeze/mc-26) (`mc26/` Gradle 9 + Unobfuscated Loom) | `FilteringValueOutput` | `datapack-turbo-26.3-*.jar` | `mcf-jit-fabric-26.3-*.jar` |
| **`26.4.1`** *(frozen branch)* | **Java 25+** | Frozen on [`freeze/mc-26`](https://github.com/rogerflowey/mcf-jit/tree/freeze/mc-26) (`mc26/` Gradle 9 + Unobfuscated Loom) | `FilteringValueOutput` | `datapack-turbo-26.4.1-*.jar` | `mcf-jit-fabric-26.4.1-*.jar` |

| Module | Bytecode / MC Deps | Role |
|---|---|---|
| `:mcf-ir` | Java 21 (0 MC deps) | 10-op Orthogonal IR v2, `IrRewriter`, declarative `OpRegistry`, unified `PredicateTreeLowerer` & `PredicateSpecs`, effect/alias/flow analyses (`ExprFolder`, `RegionFlowUtils`, `PromotedSlotAnalyzer`, `NonPropLoopAnalyzer`), Layer-1 structural passes & `ClusterPlanner`, Layer-2 CFG/SSA passes (`CfgSccp`, `CfgGvnCse`, `CfgLicm`, `CfgFenceElim`, `CfgDse`) & CFG inlining, and `IrVerifier` (`McFunctionParser` & `PredicateLowerer` isolated in `testFixtures`) |
| `:mcf-brigadier-frontend` | Java 21 (0 MC, 0 ASM deps) | Universal Incremental Packrat spine extractor, SNBT structural splitter (`SnbtHostOps`; `StandaloneSnbtHostOps` in `testFixtures`), Brigadier-to-IR lifter (`BrigadierToIrLifter`), and Gson-backed `JsonPredicateLowerer` adapter |
| `:mcf-jit-codegen` | Java 21 + ASM (0 MC deps) | Unloadable HiddenClass bytecode emitter (`McfBytecodeCompiler`, `MethodEmitCtx`, `ExprBytecodeEmitter`, `PredicateBytecodeCompiler`, `TopLevelOutliner`, `CfgMethodOutliner`), `PlainCallSlot` + Tier-2 Call-Cluster emitter (`ClusterBytecodeCompiler`), and Tier-4 Parse+IR fused macro compiler (`FusedMacroBytecodeCompiler`, `AbstractTier4MacroController`, `Tier4FusedMacroLine`/`Function`, `FusedMacroGuardCompiler`) |
| `:mcf-jit-runtime` | Java 21 (0 MC deps) | Lock-free `TieredCallSiteRuntime`, `ClusterPromotionCoordinator`, `TagDispatchTable`, `ScoreSlotTable` (2048-slot 4-way Murmur3 objective cache + 16K score slot table), `HolderBucketIndex`, `DirectLeafCommandPolicy`, `MacroFormatUtil`, and `BoundedReadCache` |
| `:datapack-turbo-common` | Java 21 (0 MC deps) | Shared zero-MC `datapack-turbo` core data structures (`AbstractTriggerIndex`, `DenseIdList`, `SharedHolderSetIndex`) and telemetry |
| `:datapack-turbo` *(Stonecutter)* | Java 21 / MC `1.20.4` & `1.21.1`–`1.21.11` | Shared source tree (`src/main/`, `src/mc1204/`, `src/mc121plus/`, `src/pre1216/`) producing 5 MC `1.20.4`/`1.21.x` standalone zero-JIT JARs (`SharedBitSetTriggerIndex`, split selective NBT bridge, live entity index; harnesses isolated in `test`) |
| `:fabric` *(Stonecutter)* | Java 21 / MC `1.20.4` & `1.21.1`–`1.21.11` | Shared source tree (`src/main/`, `src/mc1204/`, `src/mc121plus/`) producing 5 MC `1.20.4`/`1.21.x` JIT JARs (each JiJ-bundling all 4 core JARs + matching `datapack-turbo`; harnesses isolated in `test`) |

---

## Automated Verification & Building from Source

The active trunk ships full JUnit 5 test coverage across **5 active Minecraft versions on JDK 21** (`1.20.4`, `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11`), including reflection-based `OpRegistry` ABI completeness verification on every MC version, OW2 ASM `CheckClassAdapter` validation, compiler differential fuzzing, concurrency/unload stress tests, real-Mixin headless conformance (`1.20.4`, `1.21.1`, `1.21.11` with `-Dmcfjit.verify=true -Dmcfjit.verify.failFast=true`), and automated JAR hygiene gates (zero MC deps in core JARs, zero ASM in frontend, zero JIT classes in standalone Turbo, zero `@Overwrite`/`@Redirect` annotations, and zero test fixtures or harnesses in production JARs).

### MC `1.20.4` / `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Root Gradle `8.14.3` + JDK 21)

```bash
# Run all JUnit 5 tests across core modules & MC 1.20.4/1.21.x
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# Build all 10 remapped production Fabric JARs
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

### Output JAR Locations (10 active trunk JARs)
- **MC `1.20.4` / `1.21.1` / `.4` / `.8` / `.11` (Java 21)**: `datapack-turbo/versions/<ver>/build/libs/*.jar`, `fabric/versions/<ver>/build/libs/*.jar`

### Frozen & Legacy Branches
- **MC `26.1.2` / `26.3` / `26.4.1` (JDK 25)**: Check out [`freeze/mc-26`](https://github.com/rogerflowey/mcf-jit/tree/freeze/mc-26) and build inside `mc26/` (Gradle `9.9.4` + Unobfuscated Loom `1.20.2`).
- **MC `1.20.1` (JDK 17)**: Check out [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1).
