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
| **Stage 3A** | `9287670` | `datapack-turbo` lazy `CommandSourceStack` `displayName`/`textName` (`MixinCommandSourceStack`); `MutableCssView` zero-alloc execution view with Copy-on-Escape, async/modded command snapshot guard & depth-pooled `LEAF_WATERMARK` isolation; 1-slot `CommandContext` & `lastAllowedPermSrc` reuse + `ServerFunctionManager`-keyed `CachedFnComp`; black-box `EntitySelector` `MutableCssView` wiring; `3A.4` chunk section cache decoupling from `setblock`/`fill`/`clone` |
| **Stage 3B** | `ed2fd33` | Generalized `Shadow Spill Frame` + `callbackSeq` optimistic reload guard across all `callbackCapable` + opaque/modded command barriers (`ShadowSpillPolicy`, `CfgDsePass` `mayDirty`/liveness preservation, deferred dirty `reset` (`present=0, dirty=1`), `nonDummyActiveCount` soundness guard, `MixinScoreboard` 9-hook criterion-filtered drain, `MixinServerFunctionManager`/`MixinFunctionCommand` drain, `finally` exception unwind safety) |
| **Stage 3C** | `a05761e` | Depth-pooled 2-slot `ReusableCommandLootContext` (zero-alloc universal `LootContext` for 100% Vanilla + modded residual `LootItemCondition`s); Bucket-A lightweight native predicates (`fluid`, `team`, `stepping_on`, `periodic_tick`, empty `vehicle`/`passenger`/`targeted_entity`); dynamic `$execute positioned $(pos)` / `rotated $(rot)` `PARSED_VALUE` bridge via `MutableCssView` |
| **MC 1.21.1 Fix** | `17740f5` | Keyed `ReusableCommandLootContext` reload invalidation directly on immutable `ReloadableServerRegistries.Holder` (fixing MC `1.21.1` `Holder.lookup()` wrapper allocation) |
| **Prod Mixin Fix** | `9805513` | Gated `InvokerContextMap` in `McfJitMixinPlugin` via Stonecutter compile-time flag + unobfuscated `.class` check (fixing Intermediary production JAR loading caught by live `dungeons_taverns` server audit) |

---

## Final Verification Gate (`9805513`)

### Architecture Invariants
- **Core `net.minecraft.*` imports** (`:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`): **0**
- **Sealed `IrOp` variants**: **10** (fixed)
- **`@Overwrite` / `@Redirect` Mixins** (`:datapack-turbo`, `:fabric`, `mc26/:datapack-turbo`, `mc26/:fabric`): **0**
- **`OpRegistry` registered ops**: **133** (all with explicit fail-closed audited effects)

### 7-Version Full Test Suite (`1,994 / 1,994 PASS`)
- **JDK 21** (core 5 modules + 4× `:datapack-turbo` + 4× `:fabric` across `1.21.1`/`1.21.4`/`1.21.8`/`1.21.11`): **1,350 / 1,350 PASS**
- **JDK 25** (`mc26/` 3× `:datapack-turbo` + 3× `:fabric` across `26.1.2`/`26.3`/`26.4.1`): **644 / 644 PASS**

### 9 Real-Pack Paired A/B Benchmark (MC `1.21.11`, Sequential, vs `v0.4.0-alpha.5` @ `626ce64` & Vanilla)
- **Correctness**: **9 / 9 packs 100% Bit-Exact**, **0 runtime errors**, **0 `mcf-jit` WARN/ERROR**, **0 Mixin errors** (verified on `dungeons_taverns` post-`9805513`).
- **Geomean vs `v0.4.0-alpha.5`**: median **`1.007×` (+0.7%)**, steady-state **`1.006×` (+0.6%)** — full real-pack parity alongside **15×–76×** dynamic macro compilation (`mcfjit_microbench` **-15.4%**, `guns_plus_plus` **-6.8%**, `more_mobs` **-5.0%**, `animated_doors` **-7.1%**, `dungeons_taverns` **-10.6%**, `stellarity_aj` **0.57 == 0.57** med / **25.3×** Vanilla).
- **9-Pack Steady-State Speedup vs Vanilla**: **8.43× geomean**.
