# MCF-JIT & Datapack Turbo — Stage 3 Object-Level Infrastructure (Completed)

## Overview

Stage 3 delivers **three orthogonal, mod-safe, cross-version object-level runtime primitives** on top of the fixed 10-`IrOp` core (zero `net.minecraft.*` in `:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`; zero `@Overwrite` / `@Redirect` Mixins; full MC `1.21.1`/`1.21.4`/`1.21.8`/`1.21.11` ↔ `26.1.2`/`26.3`/`26.4.1` parity).

Deliberate subtractions kept out of Stage 3 (deferred to Stage 4 flamegraph-driven reserve):
- **Dropped 3B.2** (static callback channel closure / `armedFnRewardCount` / `SwitchPoint`): Shadow Spill Frame (3B.1) already reduces barrier tax from ~170 ns to ~3 ns while staying 100% mod-safe and immune to cross-version advancement/enchantment drift.
- **Dropped 3A.2 5-bit permission bitmask**: replaced with 15-line `CachedFnComp` (`ServerFunctionManager`-keyed) + 1-slot `lastAllowedPermSrc` pointer cache (~0.3 ns, native MC `1.21.11+`/`26.x` `PermissionSet` and modded predicate support).
- **Dropped 3C.1 predicate AST unboxing & `ItemPredicate` native rewrites**: replaced with depth-pooled `ReusableCommandLootContext` accelerating 100% of residual Vanilla + modded `LootItemCondition`s + Bucket-A lightweight native predicates only.
- **Dropped 3C.3 selector spatial-ring rewrites & bespoke leaf command bridges**: all 70+ Vanilla and modded leaf commands ride `LinkedVanillaAction` / `LinkedBlueprintAction` + `MutableCssView` + `Shadow Spill Frame` with zero per-command hand-writing.

---

## Implemented Commits on `main`

| Component | Commit | Summary |
|---|---|---|
| **Stage 3A** | `9287670` | `MutableCssView` zero-alloc execution view with Copy-on-Escape, async/modded command snapshot guard & depth-pooled `LEAF_WATERMARK` isolation; 1-slot `CommandContext` & `lastAllowedPermSrc` reuse + `ServerFunctionManager`-keyed `CachedFnComp`; black-box `EntitySelector` `MutableCssView` wiring; `3A.4` chunk section cache decoupling from `setblock`/`fill`/`clone` *(Note: `MixinCommandSourceStack` / `LazyCommandSourceNames` was removed in `33e8977` for strict Vanilla eager name snapshotting and async chat JMM safety)* |
| **Stage 3B** | `ed2fd33` | Generalized `Shadow Spill Frame` + `callbackSeq` optimistic reload guard across all `callbackCapable` + opaque/modded command barriers (`ShadowSpillPolicy`, `CfgDsePass` `mayDirty`/liveness preservation, deferred dirty `reset` (`present=0, dirty=1`), `nonDummyActiveCount` soundness guard, `MixinScoreboard` criterion-filtered drain incl. `addObjective`/`packPlayerScores`, `MixinServerFunctionManager`/`MixinFunctionCommand` drain, `finally` exception unwind safety) |
| **Stage 3C** | `a05761e` | Depth-pooled 2-slot `ReusableCommandLootContext` (zero-alloc universal `LootContext` for 100% Vanilla + modded residual `LootItemCondition`s); Bucket-A lightweight native predicates (`fluid`, `team`, `stepping_on`, `periodic_tick`, empty `vehicle`/`passenger`/`targeted_entity`); dynamic `$execute positioned $(pos)` / `rotated $(rot)` `PARSED_VALUE` bridge via `MutableCssView` |
| **MC 1.21.1 Fix** | `17740f5` | Keyed `ReusableCommandLootContext` reload invalidation directly on immutable `ReloadableServerRegistries.Holder` (fixing MC `1.21.1` `Holder.lookup()` wrapper allocation) |
| **Prod Mixin Fix** | `9805513` | Gated `InvokerContextMap` in `McfJitMixinPlugin` via Stonecutter compile-time flag + unobfuscated `.class` check (fixing Intermediary production JAR loading caught by live `dungeons_taverns` server audit) |
| **P0 Index & Cache** | `dabe646` | `[scores]`/`[team]` reverse-index candidate driving (`HolderBucketIndex`), `Entity` `teamGeneration`-validated `cachedTeam`, `TagBucket` lazy sort split, implicit `playersOnly` narrowing (`gamemode=`/`level=`/`type=player`), and `ScoreSlotTable` 2048-slot 4-way Murmur3 objective cache + mob-churn-immune fake-player negative cache |
| **v0.5.0 Stabilization** | `33e8977` | Resolved all 12 P0, 19 P1, and high-value P2 audit findings across all 7 MC versions (Packrat AB-BA deadlock & `MemoTable` race, delimiter guards, `DecimalFormat` IEEE-754 fast path, Shadow Spill unwind/hooks, `MID_EXEC_FAILED` trampoline isolation, `DISPLAY_START_INTERPOLATION`, `HolderBucketIndex` lowercase UUID & dedup, `ORDER_NEAREST`/`FURTHEST` tie-breaking, `mc26` root-filtered NBT fix, and bidirectional 1.21.x ↔ 26.x parity) |

---

## Final Verification Gate (`v0.5.0` / `33e8977`)

### Architecture Invariants
- **Core `net.minecraft.*` imports** (`:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`): **0**
- **Sealed `IrOp` variants**: **10** (fixed)
- **`@Overwrite` / `@Redirect` Mixins** (`:datapack-turbo`, `:fabric`, `mc26/:datapack-turbo`, `mc26/:fabric`): **0**

### 7-Version Full Test Suite (`2,165 / 2,165 PASS`)
- **JDK 21** (core 5 modules + 4× `:datapack-turbo` + 4× `:fabric` across `1.21.1`/`1.21.4`/`1.21.8`/`1.21.11`): **1,464 / 1,464 PASS**
- **JDK 25** (`mc26/` 3× `:datapack-turbo` + 3× `:fabric` across `26.1.2`/`26.3`/`26.4.1`): **701 / 701 PASS**

### Live Server Verification (MC `1.21.11` Production Remapped JAR, Sequential Paired A/B vs `v0.4.0-alpha.5` @ `626ce64`)
- **9 Real Modrinth Packs**: **9 / 9 100% Bit-Exact** vs Vanilla & `v0.4.0-alpha.5`, **0 runtime / Mixin errors** (`bookshelf_suite` last trial `1.55 → 1.26 ms`, `mcfjit_microbench` `1.12 → 0.96 ms`, `guns_plus_plus` `0.91 → 0.86 ms`).
- **Across The Time II v1.3.0 (75s 2-bot live `async-profiler` paired A/B)**: **0 runtime / Mixin errors**, whole-server average MSPT **`9.697 → 8.221 ms` (`-15.2%`)**, P50 **`8.932 → 7.516 ms` (`-15.9%`)**, P95 **`15.121 → 12.466 ms` (`-17.6%`)**, P99 **`26.476 → 21.374 ms` (`-19.3%`)**.
