# MCF-JIT & Datapack Turbo

> **English** | [简体中文](README_zh.md)

High-performance, bit-exact runtime optimization suite for **Minecraft `1.20.1`, `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11`, `26.1.2`, `26.3`, and `26.4.1` (Fabric / Java 17, Java 21 & Java 25)** datapacks — cleanly split into two composable layers:

1. **Datapack Turbo** (`datapack-turbo-<mc>`, **zero-JIT**, standalone): Pure runtime data-structure & serialization optimizations — live `tag`/`type` entity secondary indices, advancement trigger inverted indices, and general selective entity NBT serialization via **`FilteringCompoundTag`** (`< 1.21.6`: `1.20.1` / `1.21.1` / `1.21.4`) and **`FilteringValueOutput`** (`>= 1.21.6`: `1.21.8` / `1.21.11` / `26.x`).
2. **MCF-JIT** (`mcf-jit-fabric-<mc>`, bundles matching `datapack-turbo` via Jar-in-Jar): A version-independent **Orthogonal IR v2 → Java 17 JVM Bytecode (`Opcodes.V17`, major 61) JIT compiler** for `.mcfunction` datapacks and Minecraft predicates, using unloadable `HiddenClass`es, non-blocking async Tier-1 compilation, **`OpRegistry.ANNOTATED_OPAQUE_CMD`** zero-drift command dispatch, and **zero `@Overwrite` Mixins** across all 8 Minecraft versions.

---

## Supported Minecraft Versions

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

---

## Key Highlights

- **8 Minecraft Versions (`1.20.1` – `26.4.1`), Single Core & Zero-Drift Architecture**:
  - `:mcf-ir` and `:mcf-jit-codegen` compile to **Java 17 bytecode (`Opcodes.V17`, major 61)** with **zero `net.minecraft.*` dependencies**, powering every MC target from **`1.20.1` (JDK 17)** through **`1.21.11` (JDK 21)** up to unobfuscated **`26.4.1` (JDK 25)**.
  - **`Stonecutter 0.7.11`** (`1.21.1` / `1.21.4` / `1.21.8` / `1.21.11`) and **`mc26/` Stonecutter `0.10.1` + Unobfuscated Loom `1.20.2`** (`26.1.2` / `26.3` / `26.4.1`) share `>= 95%` of runtime source across each generation.
  - **`OpRegistry.ANNOTATED_OPAQUE_CMD`** separates **compile-time effect annotation** (barrier removal, `callbackCapable` soundness, typed `spawnType` disambiguation, block-cache invalidation) from **hot-path fast execution** — keeping proven hot primitives native (`scoreboard`, `execute` queries & control flow, `data`, `tp`/`rotate`, `tag`, `function`/`return`/macros, `predicate`, `random`, `time query`, single-slot `item replace entity`, `VisualAudio`) while routing ~18 low/mid-frequency Vanilla commands cleanly through cached Brigadier dispatch with **zero cross-version drift**.
  - **General Selective Entity NBT Serialization across all 8 versions**: `FilteringValueOutput` on `>= 1.21.6` (`1.21.8` / `1.21.11` / `26.x`) and `FilteringCompoundTag` (with `toPlainCompoundTag()` unwrapping for exact-class `NbtUtils.compareNbt` parity + base-class eager-save Mixin guards) on `< 1.21.6` (`1.20.1` / `1.21.1` / `1.21.4`).
- **Verified Multi-Version Real-Server Speedups (100% Bit-Exact)**:
  - **MC `26.3` (OpenJDK 25 — Direct Same-Server vs `Smithed-MC/Bellows 1.1.3`)**: **7.30× geomean** vs Vanilla (**5.90× faster than `Bellows 1.1.3`** overall — and **11.00× faster than Bellows** on Bellows's own flagship `stellarity_aj`: `0.41 ms` vs `4.51 ms` vs Vanilla `10.82 ms`!), plus **BACAP `LOCATION` `84.05×`**, **Vanilla `INVENTORY_CHANGED` `236.05×`** (`missing=0, extra=0`).
  - **MC `26.4.1` (OpenJDK 25, latest stable release)**: `mcfjit_microbench` **`2.88×`** bit-exact, `INVENTORY_CHANGED` **`229.47×`**, `RECIPE_CRAFTED` **`13.88×`** (`271/271`, `0/0`).
  - **MC `1.21.11` (JDK 21)**: **9.98× geomean** across 5 real-world active workloads (**26.94×** on Stellarity's 36 Animated Java rigs, **10.06×** on raycast/macro/loop microbench, **9.55×** on Pool & Billiards' 6,108-command NN), **3.45× geomean** on 6 unseen Modrinth Top-195 holdout packs, and **11.5×–252×** on advancement triggers (BACAP & Vanilla Refresh).
  - **MC `1.21.4` (JDK 21)**: Direct same-server **`pool_nn` `8.51×`** (`8.08 ms → 0.95 ms`) vs `mcfc 0.3.2-a2` (`0.60×`, `10.93 ms`) and `clang-mc/Mercury` (CRASH: `ClassFormatError`), **`mcfjit_microbench` `9.45×`**, and **BACAP 1.18.1** `LOCATION` **69.57×** / `INVENTORY_CHANGED` **16.45×** (`490/490`, `0/0`).
  - **MC `1.21.1` (JDK 21)**: **`mcfjit_microbench` `10.44×`** (`9.08 ms → 0.87 ms`), `INVENTORY_CHANGED` **75.86×**, `LOCATION` **11.66×**, and `12/12` live `FilteringCompoundTag` NBT parity.
  - **MC `1.20.1` (OpenJDK 17)**: Combined **`run_all` `7.55×`** (`58.91 ms → 7.80 ms`), `switch256` **18.38×**, `raycast` **10.71×**, `score_loop` **8.47×**, and `/dpturbo bench_adv 2000` **14.41×** (`skip=99.9%`, `missing=0, extra=0`), **13/13 bit-exact checksums** on JDK 17.
- **Zero Mixin Conflicts & Automated Verification**:
  - **0 `@Overwrite` Mixins** across all 16 production JARs; verified conflict-free with **Lithium `0.21.4`** and **Moonrise `0.9.0-beta.4`**.
  - **476 unique JUnit 5 test executions** across all 8 MC versions (**311/311** on JDK 21 + **111/111** natively on JDK 17 + **261/261** on JDK 25), including reflection-based **`OpRegistry` ABI Completeness** checks on every MC version and **36,745 / 36,745** real Modrinth functions + **1,793 / 1,793** predicates passing OW2 ASM `CheckClassAdapter`.

---

## Architecture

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
                         │   • Live tag/type EntityIndex + Selector fast-path│
                         │   • Advancement Trigger Inverted Indices          │
                         │   • FilteringCompoundTag (<1.21.6) &              │
                         │     FilteringValueOutput (>=1.21.6)               │
                         └───────────────────────────────────────────────────┘
```

### Module Breakdown

| Module | Bytecode / MC Deps | Role |
|---|---|---|
| `:mcf-ir` | Java 17 (0 MC deps) | Parser (`.mcfunction`, `pack.mcmeta` overlays, Predicate JSON/SNBT), 10-op Orthogonal IR v2, declarative `OpRegistry` (incl. `ANNOTATED_OPAQUE_CMD`), effect/alias analyses, generic optimization passes, CFG lowering |
| `:mcf-jit-codegen` | Java 17 + ASM (0 MC deps) | Unloadable HiddenClass Java 17 bytecode emitter (`McfBytecodeCompiler`, `PredicateBytecodeCompiler`), hierarchical `<5.5 KB` method splitter, async `TieredJitEngine` |
| `:datapack-turbo-1.20.1` | Java 17 / MC `1.20.1` | **Standalone zero-JIT mod** (`datapack_turbo`): Entity secondary index, Advancement trigger inverted indices, `FilteringCompoundTag` selective entity NBT |
| `:fabric-1.20.1` | Java 17 / MC `1.20.1` | **MCF-JIT mod** (`mcf_jit`): Thin MC `1.20.1` runtime bridge & lazy tiered compiler, JiJ-bundles `:mcf-ir`, `:mcf-jit-codegen`, and `:datapack-turbo-1.20.1` |
| `:datapack-turbo` *(Stonecutter)* | Java 21 / MC `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11` | **Standalone zero-JIT mod** (`datapack_turbo`): Single shared tree producing 4 MC `1.21.x` JARs (`FilteringCompoundTag` on `<1.21.6`, `FilteringValueOutput` on `>=1.21.6`) |
| `:fabric` *(Stonecutter)* | Java 21 / MC `1.21.1`, `1.21.4`, `1.21.8`, `1.21.11` | **MCF-JIT mod** (`mcf_jit`): Single shared tree producing 4 MC `1.21.x` JARs, each JiJ-bundling `:mcf-ir`, `:mcf-jit-codegen`, and its matching `:datapack-turbo` JAR |
| `mc26/:datapack-turbo` *(Stonecutter)* | Java 25 / MC `26.1.2`, `26.3`, `26.4.1` | **Standalone zero-JIT unobfuscated mod** (`datapack_turbo`): Gradle 9 + Unobfuscated Loom `1.20.2` shared tree producing 3 MC `26.x` JARs (`FilteringValueOutput`) |
| `mc26/:fabric` *(Stonecutter)* | Java 25 / MC `26.1.2`, `26.3`, `26.4.1` | **MCF-JIT unobfuscated mod** (`mcf_jit`): Mounts `../mcf-ir` & `../mcf-jit-codegen` directly and JiJ-bundles matching `datapack-turbo-26.x` |

---

## Installation & Choosing a JAR

Pick the JAR matching your Minecraft version (requires **Fabric Loader** [`>=0.18.0` for `1.20.1`/`1.21.x`; `>=0.19.0` for `26.x`, tested on `0.20.1`], **Fabric API**, and **Java 17** for `1.20.1`, **Java 21** for `1.21.x`, or **Java 25** for `26.x`):

- **Want full JIT + runtime optimizations (recommended):** Drop only **`mcf-jit-fabric-<mc>-*.jar`** into `mods/`. It automatically embeds the matching `datapack-turbo-<mc>` via Fabric Jar-in-Jar.
- **Want zero-JIT pure data-structure & NBT optimizations only:** Drop only **`datapack-turbo-<mc>-*.jar`** into `mods/`.

### Admin Commands

- **MCF-JIT**: `/mcfjit status`, `/mcfjit stats`, `/mcfjit enable`, `/mcfjit disable`
- **Datapack Turbo**: `/dpturbo status`, `/dpturbo stats`, `/dpturbo reset_stats`, `/dpturbo enable|disable`, `/dpturbo entity on|off`, `/dpturbo advancement on|off`, `/dpturbo nbt on|off`

---

## Real-Server Benchmarks

All benchmarks were executed on real headless Fabric Dedicated Servers (`fabric-loader 0.20.1`, `-Xms2G -Xmx2G -XX:+UseG1GC`) with **bit-exact scoreboard, entity, float-quaternion, and advancement parity verification**.

### 1. Multi-Version Highlights (`1.20.1` [JDK 17], `1.21.1`–`1.21.11` [JDK 21], `26.3`–`26.4.1` [JDK 25])

| MC Version (JDK) | Workload | Vanilla | **MCF-JIT + Turbo** | **Speedup** | Parity / Context |
|---|---|---:|---:|---:|---|
| **`1.20.1`** *(JDK 17)* | `bench120:run_all` *(5 combined workloads)* | 58.91 ms | **7.80 ms** | **7.55×** | BIT-EXACT (`13/13` checksums; `switch256` **18.38×**, `raycast` **10.71×**, `score_loop` **8.47×**) |
| **`1.20.1`** *(JDK 17)* | `/dpturbo bench_adv 2000` *(2,574 listeners)* | 129.25 ms | **8.97 ms** | **14.41×** | BIT-EXACT (`63/63`, `missing=0, extra=0`, `skip=99.9%`) |
| **`1.21.1`** *(JDK 21)* | `mcfjit_microbench` *(raycast + macro + loop)* | 9.08 ms | **0.87 ms** | **10.44×** | BIT-EXACT (`12/12` `FilteringCompoundTag` parity; `INVENTORY_CHANGED` **75.86×**) |
| **`1.21.4`** *(JDK 21)* | `mcfjit_microbench` *(raycast + macro + loop)* | 9.17 ms | **0.97 ms** | **9.45×** | BIT-EXACT (same MC `1.21.4`: `mcfc` 1.54×, `Mercury` 0.42× wrong checksum) |
| **`1.21.4`** *(JDK 21)* | **`pool_nn`** *(6,108-cmd NN × 8/tick)* | 8.08 ms | **0.95 ms** | **8.51×** | **Direct same-server vs `mcfc` `0.60×` (10.93 ms) & `Mercury` CRASH (`ClassFormatError`)** |
| **`1.21.4`** *(JDK 21)* | **BACAP 1.18.1** `LOCATION` / `INVENTORY_CHANGED` | 524.11 / 187.47 ms | **7.53 / 11.40 ms** | **69.57× / 16.45×** | BIT-EXACT (`490/490`, `missing=0, extra=0`) |
| **`1.21.11`** *(JDK 21)* | 5 Core Active Workloads *(geomean)* | `1.00×` | — | **9.98×** | BIT-EXACT (`stellarity_aj` **26.94×**, `mcfjit_microbench` **10.06×**, `pool_nn` **9.55×**) |
| **`26.3`** *(JDK 25)* | **Direct Same-Server 5 Active Geomean vs Bellows** | `1.00×` | — | **7.30×** | **5.90× faster than `Bellows 1.1.3` (`1.24×`)**; **`stellarity_aj` `26.39×` (`0.41 ms` vs Bellows `4.51 ms` = `11.00×`)** |
| **`26.3`** *(JDK 25)* | Vanilla `26.3` / BACAP `26.3` `/dpturbo bench_adv` | — | — | **236.05× / 84.05×** | BIT-EXACT (`271/271` & `502/502`, `missing=0, extra=0`) |
| **`26.4.1`** *(JDK 25)* | `mcfjit_microbench` + `/dpturbo bench_adv` | 10.17 ms | **3.53 ms** | **2.88× / 229.47×** | BIT-EXACT (`271/271`, `missing=0, extra=0`, 0 errors on latest MC) |

### 2. Direct Same-Server MC `26.3` Head-to-Head vs `Smithed-MC/Bellows 1.1.3` (OpenJDK 25, 5 Trials)

| Workload | Vanilla `26.3` (med) | `Bellows 1.1.3` (`26.3`) | **`MCF-JIT` (`26.3` w/ JiJ Turbo)** | **vs Vanilla** | **vs Bellows (Same-Server)** | Parity |
|---|---:|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** *(36 AJ rigs)* | 10.82 ms | 4.51 ms *(2.40×)* | **0.41 ms** *(min 0.38 ms)* | **26.39×** | **11.00×** | BIT-EXACT |
| **`pool_nn`** *(6,108-cmd NN ×8/t)* | 8.71 ms | 8.65 ms *(1.01×)* | **1.20 ms** *(min 0.74 ms)* | **7.26×** | **7.21×** | BIT-EXACT |
| **`mcfjit_microbench`** | 8.83 ms | 8.70 ms *(1.01×)* | **1.46 ms** *(min 0.91 ms)* | **6.05×** | **5.96×** | BIT-EXACT |
| **`guns_plus_plus`** | 9.07 ms | 6.92 ms *(1.31×)* | **1.95 ms** *(min 1.75 ms)* | **4.65×** | **3.55×** | BIT-EXACT |
| **`bookshelf_suite`** | 5.22 ms | 5.64 ms *(0.93×)* | **1.36 ms** *(min 1.14 ms)* | **3.84×** | **4.15×** | BIT-EXACT |
| **`bacap_reload_idle`** | 0.09 ms | 0.07 ms *(1.29×)* | **0.07 ms** *(min 0.05 ms)* | **1.29×** | **1.00×** | BIT-EXACT |
| **5 Active Geomean** | `1.00×` | `1.24×` | — | **7.30×** | **5.90×** | **6/6** |

### 3. Core Datapack Workloads (`1.21.11`, 5 Trials, `mcf-jit` w/ JiJ `datapack-turbo`)

| Workload | Description | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **Speedup** | Warmup P99 | Parity |
|---|---|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** | 36 live Empress of Light Animated Java macro rigs (`#tick`) | 11.04 ms | **0.41 ms** | **26.94×** | 1.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** | 30× 200-step raycast + 180× dynamic macro + 12× 500-iter loop | 9.13 ms | **0.91 ms** | **10.06×** | 2.4 ms | BIT-EXACT |
| **`pool_nn`** | *Pool & Billiards* 6,108-command scoreboard neural network ×8/tick | 9.99 ms | **1.05 ms** | **9.55×** | 4.2 ms | BIT-EXACT |
| **`guns_plus_plus`** | 60× 256-way switch + 40× 30-step projectiles | 10.30 ms | **1.30 ms** | **7.92×** | 3.3 ms | BIT-EXACT |
| **`bookshelf_suite`** | 100× math/vector macros + 24× `bs.raycast:run` (45.9k macros) | 6.57 ms | **1.36 ms** | **4.84×** | 7.4 ms | BIT-EXACT |
| **`bacap_reload_idle`** | BACAP 5,234 cold functions idle overhead (lazy tiering) | 0.10 ms | **0.07 ms** | **1.40×** | 4.7 ms | BIT-EXACT |
| **5 Active Geomean** | — | `1.00×` | — | **9.98×** | — | **6/6** |

### 4. Anti-Overfitting Blind Test — 6 Unseen Modrinth Top-195 Holdout Packs (`1.21.11`, 3 Trials × 300t)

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

### 5. Advancement Trigger Stress (`1.21.11`, ms per 1,000 triggers)

| Real Pack | Trigger (Active Listeners) | Vanilla | **Datapack Turbo + MCF-JIT** | **Speedup** | Skip Rate | Parity (`missing/extra`) |
|---|---|---:|---:|---:|---:|:---:|
| **BACAP** *(1,288 advs)* | `LOCATION` (2,763) | 563.30 ms | **7.04 ms** | **80.07×** | 96.42% | 504/504 (`0/0`) |
| | `INVENTORY_CHANGED` (6,502) | 278.48 ms | **7.62 ms** | **36.54×** | 99.96% | 504/504 (`0/0`) |
| | `RECIPE_CRAFTED` (121) | 0.76 ms | **0.07 ms** | **10.33×** | 100.00% | 504/504 (`0/0`) |
| **Vanilla Refresh** | `RECIPE_CRAFTED` (1,652) | 20.27 ms | **0.08 ms** | **252.03×** | 99.94% | 290/290 (`0/0`) |
| | `INVENTORY_CHANGED` (1,468) | 23.90 ms | **0.15 ms** | **162.94×** | 99.99% | 290/290 (`0/0`) |
| | `TICK` (136) | 52.96 ms | **4.60 ms** | **11.52×** | 98.53% | 290/290 (`0/0`) |

### 6. Cross-Version Comparison vs Existing Mods (Normalized `Vanilla_same_MC / Mod`)

| Workload | **MCF-JIT** (`1.21.11`) | **MCF-JIT** (`26.3`) | **MCF-JIT** (`1.21.4`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---:|---:|---|
| `stellarity_aj` | **26.94×** | **26.39×** | — | 2.40× | 0.78× | N/A | N/A |
| `mcfjit_microbench` | **10.06×** | **6.05×** | **9.45×** | 1.01× | 0.99× | 1.54× | 0.42× *(wrong cksum)* |
| `pool_nn` | **9.55×** | **7.26×** | **8.51×** | 1.01× | 1.03× | 0.60× | CRASH (`ClassFormatError`) |
| `guns_plus_plus` | **7.92×** | **4.65×** | — | 1.31× | 0.97× | 0.92× | 0.98× *(2,052 errors)* |
| `bookshelf_suite` | **4.84×** | **3.84×** | — | 0.93× | 0.97× | 0.58× | Invalid *(0 ray hits)* |
| **5 Active Geomean** | **9.98×** | **7.30×** | — | 1.24× | 0.95× | — | Broken |

> **Compatibility verified**: `mcf-jit` (w/ JiJ `datapack-turbo`) + **Lithium `0.21.4`** + **Moonrise `0.9.0-beta.4`** boots cleanly on `stellarity` + `BACAP` (7,151 functions) with **0 errors, 0 warnings, 0 Mixin conflicts**, and **508/508** bit-exact advancement parity (`LOCATION` **80.19×**, `INVENTORY_CHANGED` **18.81×**).

---

## Building from Source

### 1. MC `1.20.1` & `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Root Gradle `8.14.3` + JDK 21)

Gradle + Fabric Loom `1.13.6` runs on **JDK 21** (automatically compiling `:mcf-ir`, `:mcf-jit-codegen`, `:datapack-turbo-1.20.1`, and `:fabric-1.20.1` with `--release 17`):

```bash
# Run all 311 JUnit 5 tests across MC 1.20.1 & 1.21.x
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test chiseledTest

# Optionally verify Java 17 runtime execution natively on a JDK 17 JVM (111 tests)
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test -PtestJavaVersion=17

# Build all 10 remapped production Fabric JARs
./gradlew :datapack-turbo-1.20.1:remapJar :fabric-1.20.1:remapJar chiseledRemapJar
```

### 2. MC `26.1.2` / `26.3` / `26.4.1` (`mc26/` Gradle `9.9.4` + Unobfuscated Loom `1.20.2` + JDK 25)

```bash
cd mc26
# Run all 261 JUnit 5 tests on JDK 25 & build all 6 unobfuscated production Fabric JARs
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

Output JARs (16 total):
- **MC `1.20.1` (Java 17)**: `datapack-turbo-1.20.1/build/libs/*.jar`, `fabric-1.20.1/build/libs/*.jar`
- **MC `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` (Java 21, Stonecutter)**: `datapack-turbo/versions/<ver>/build/libs/*.jar`, `fabric/versions/<ver>/build/libs/*.jar`
- **MC `26.1.2` / `26.3` / `26.4.1` (Java 25, Unobfuscated Stonecutter)**: `mc26/datapack-turbo/versions/<ver>/build/libs/*.jar`, `mc26/fabric/versions/<ver>/build/libs/*.jar`

---

## License

[MIT License](LICENSE)
