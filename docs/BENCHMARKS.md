# Benchmarks & Real-World Profiling

> Return to [README](../README.md) · [简体中文](../README_zh.md) · [Architecture](ARCHITECTURE.md)

All benchmarks below were executed on real headless Fabric Dedicated Servers (`fabric-loader 0.20.1`, `-Xms2G -Xmx2G -XX:+UseG1GC`) with **bit-exact scoreboard, entity, float-quaternion, and advancement parity verification**.

---

## 1. Live Multiplayer CTM / RPG Map Profiling (`v0.5.1`, `async-profiler 4.6`)

Real multi-player gameplay sessions driven by autonomous Mineflayer agents (`1000 Hz` wall-runnable + `250 Hz` `ctimer` CPU profiling, strictly sequential on AC power) on unmodified, production adventure/CTM maps:

| Workload | Scale | Vanilla Active MSPT | **MCF-JIT + Turbo (`v0.5.1`)** | **Whole-Server MSPT Δ** | **Vanilla Datapack Share** | **Pure Datapack CPU Speedup** *(wall / ctimer)* | Parity & Errors |
|---|---|---:|---:|---:|---:|---:|:---:|
| **Across The Time II: Time For Regrets** *(v1.3.0, 2-player party, 75s, `1.21.11`)* | 809 MB RPG, 40,205 `.mcfunction`s, 3,502 advs, 827 preds | 11.81 ms *(P50 11.36, P95 15.29, P99 21.15)* | **7.85 ms** *(P50 7.37, P95 10.98, P99 19.20)* | **-33.5%** *(P50 -35.1%, P95 -28.2%)* | **64.0%** (`11,780 ms`) | **2.10×** (`11,780 → 5,610 ms`, **-52.4%**) / **2.20×** *(Selectors **4.01×**, Ctrl **2.24×**, NBT **1.63×**, Score **1.62×**)* | 100% parity, 0 errors, `opaque=0`, `unfilteredNBT=0` |
| **Ascension: Aftertide** *(v1.3, active solo, 75s, native **`1.21.8`**)* | 12 datapacks, 1,580 `.mcfunction`s, **215 macros (13.6%)**, 43 advs, 54 preds | 6.68 ms *(P50 6.26, P99 15.12)* | **4.37 ms** *(P50 4.15, P99 9.11)* | **-34.7%** *(P99 -39.8%, maxP99 56.8 → 16.1 ms)* | **78.6%** (`7,437 ms`) | **1.58×** (`7,437 → 4,711 ms`, **-36.7%**) / **1.83×** *(Ctrl **2.71×**, NBT **1.94×**, Score **1.84×**, Sel **1.38×**)* | 100% parity, 0 errors, `deopts=0`, `opaque=0` |
| **Apiary CTM** *(v1.3, 4-player party, 75s, `1.21.11`, Q1 vs Q2)* | 24 datapacks, 662 `.mcfunction`s, 114 advs, 149 loot tables | 7.70 ms *(Idle 4.77, P50 7.39)* | **7.47 ms** *(Idle 4.23, P50 6.93)* | **-2.9%** *(P50 -6.2%, Idle -11.2%)* | **22.1%** (`2,921 ms`) | **1.28×** (`2,921 → 2,279 ms`, **-22.0%**) / **1.63×** *(Ctrl **1.75×**, full-world `@e` **-92.2%**)* | 100% parity, 0 errors, `deopts=0`, `opaque=0` |
| **10 Unseen Popular Modrinth Packs** *(2-player party, 45s, `1.21.11`, `v0.3` ref)* | 154.2M combined DL, 1,497 `.mcfunction`s (`veinminer`, `dynamic-lights`, `spawn-animations`, `true-ending`, `from-the-fog`, `edf-remastered`, `armor-stand-arms`, `gardeners-dream`, `vanilla-backpacks`, `tree-vein-miner`) | 1,581 ms *(Cmd+Adv)* | **1,015 ms** *(Cmd+Adv)* | — | — | **1.56×** *(Adv **66×**, NBT **5.56×**, Fn queue **9.23×**, Brigadier **2.57×**)* | 0 mod errors, 0 unfiltered NBT fallbacks |

*Methodological note on Pure Datapack CPU:* All `Server thread` stacks are remapped from Fabric Intermediary to Mojang names and partitioned into 6 mutually exclusive buckets (100% accounted for; `0` leaked `com/mcfjit/` frames in Other). Bucket 1 (*Pure Datapack / Commands / Functions*) still includes irreducible vanilla world side-effects triggered by leaf commands (`/setblock`, `/summon`, `/clear`, `/particle`, entity/inventory sync), which bounds real-map datapack CPU speedups compared to pure-compute/rig microbenchmarks.

### 1b. 4-Quadrant Stacking with Server Optimization Mods (`Apiary CTM`, `MC 1.21.11`, `v0.5.1`, 4-player 75s)

Optimization stack = **`Lithium 0.21.4` + `Moonrise 0.9.0-beta.4` (embeds Starlight) + `FerriteCore 8.2.0` + `Krypton 0.2.10`**, strictly sequential zero-contention runs:

| Quadrant | Idle Pre | Avg MSPT | Δ vs Vanilla | **Δ vs Opt Stack** | Tick P50 / P95 / P99 | `Server thread` Wall-Run (Pure DP / Share) | Parity & Log Audit |
|---|---:|---:|---:|---:|---:|---:|:---:|
| **Q1 — Vanilla** | 4.77 ms | 7.695 ms | baseline | +8.43% | 7.39 / 10.07 / 17.90 ms | 13,209 ms (`2,921 ms` / 22.1%) | 0 errors |
| **Q2 — MCF-JIT + Turbo** | 4.23 ms | 7.468 ms | **-2.95%** (-0.227 ms) | +5.23% | 6.93 / 10.19 / 32.26 ms | 12,866 ms (`2,279 ms` / 17.7%, **1.28×** DP) | 0 errors *(bots explored +31% dist)* |
| **Q3 — Opt Stack** | 4.53 ms | 7.097 ms | -7.77% (-0.598 ms) | baseline | 6.69 / 10.45 / 17.28 ms | 11,431 ms (`3,495 ms` / 30.6%) | 0 errors |
| **Q4 — Opt Stack + MCF-JIT** | **3.67 ms** | **6.249 ms** | **-18.79%** (-1.446 ms) | **-11.95%** (-0.848 ms) | **5.64 / 8.95** / 35.40 ms | **10,084 ms** (**`2,377 ms`** / 23.6%, **1.47×** DP) | **23/23 exact entity parity under Moonrise**, 0 errors |

*Why **1.75× super-additive**?* The optimization stack cuts Non-Datapack work (Entity/AI + Chunks + Networking) by **-22.9%** (`10,236 → 7,891 ms`, with Networking `-47.4%` and Chunks `-22.8%`), but Moonrise's concurrent `ChunkEntitySlices` makes unindexed full-world `@e` scans **+50.4% heavier** (`796 → 1,197` samples), raising Pure Datapack share from **22.1% → 30.6%** (`2,921 → 3,495 ms`). Adding `MCF-JIT + Datapack Turbo` (`Q4`) collapses Moonrise full-world selector scans by **-92.6% (`1,197 → 89`)**, cutting Pure Datapack CPU by **-32.0% (`1.47×`)** and unlocking **-18.8%** total MSPT reduction (**-23.7%** Tick P50, **-23.1%** Idle). *(Note: Q2/Q4 Tick P99 spikes to ~32–35 ms come from `death_tax:storage/forloop`'s polymorphic `run $(command)` macro on player death triggering ~244 ms of synchronous Tier-4 trace fallback — an identified optimization target for future releases.)*

---

## 2. 4-Way Ablation: `Vanilla` vs `Bellows / Radon` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`

### 2a. MC `26.3` (OpenJDK 25, `v0.5.1` — `Bellows 1.1.3` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`, 100% Bit-Exact)

| Workload | Vanilla `26.3` | `Bellows 1.1.3` | `Turbo 26.3` *(Zero-JIT)* | **`MCF-JIT + Turbo 26.3`** *(Mean / Steady)* | Share (`Turbo% / JIT%`) |
|---|---:|---:|---:|---:|---:|
| **`pool_nn`** *(6,108-cmd NN ×8/t)* | 10.89 ms/t | 10.22 ms/t *(1.07×)* | **9.52 ms/t (1.14×)** | **0.59 ms/t (18.56×)** *(steady **21.27×**)* | 13% / 87% |
| **`stellarity_aj`** *(36 Animated Java rigs)* | 11.01 ms/t | 5.06 ms/t *(2.17×)* | 11.14 ms/t *(0.99×)* | **0.67 ms/t (16.43×)** *(steady **24.72×**)* | 0% / 100% |
| **`guns_plus_plus`** *(256-way switch + projectiles)* | 9.40 ms/t | 7.30 ms/t *(1.29×)* | **8.37 ms/t (1.12×)** | **0.86 ms/t (10.89×)** *(steady **12.43×**)* | 12% / 88% |
| **`mcfjit_microbench`** *(ray + macro + score)* | 8.94 ms/t | 9.11 ms/t *(0.98×)* | 9.32 ms/t *(0.96×)* | **1.25 ms/t (7.17×)** *(steady **7.65×**)* | 0% / 100% |
| **`bookshelf_suite`** *(math + macro + raycast)* | 6.15 ms/t | 6.13 ms/t *(1.00×)* | 6.26 ms/t *(0.98×)* | **1.48 ms/t (4.17×)** *(steady **5.03×**)* | 0% / 100% |
| **5-Pack Geomean** | `1.00×` | `1.24×` | `1.04×` | **`9.98×`** *(steady **`12.02×`**)* | — |
| **Heavy Stack (`DnT v6.2 + BACAP + Stellarity`)** *(v0.3 ref)* | 3.83 ms/t | 2.08 ms/t *(1.84×)* | 3.83 ms/t *(1.00×)* | **0.56 ms/t (6.84×)** | 0% / 100% |
| **Pillar: Entity Selectors** *(500 ents, v0.3 ref)* | 2.69 ms/t | 1.90 ms/t *(1.42×)* | 2.21 ms/t *(1.22×)* | **0.74 ms/t (3.64×)** | 25% / 75% |
| **Pillar: Entity NBT Reads** *(Villagers + Displays, v0.3 ref)* | 7.56 ms/t | 1.57 ms/t *(4.82×)* | **1.41 ms/t (5.36×)** | **0.51 ms/t (14.82×)** | **87% / 13%** |
| **Pillar: Entity NBT Writes** *(Villager `data modify`, v0.3 ref)* | 14.53 ms/t | **0.38 ms/t (38.24×)** | 14.35 ms/t *(1.01×)* | 15.03 ms/t *(0.97×)* | *(Bellows selective deser)* |
| **Pillar: Advancements** *(25k listeners, v0.3 ref)* | `1.00×` | `1.00×` | **7.15× inv / 96.96× loc / 52.07× rec** | **6.71× / 82.17× / 51.64×** | **~100% / 0%** |

### 2b. MC `1.20.1` (OpenJDK 17, `legacy/mc-1.20.1` `v0.3.0-alpha.1` — `Radon 0.6.13` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`, 100% Bit-Exact)

| Workload | Vanilla `1.20.1` | `Radon 0.6.13` | `Turbo 1.20.1` *(Zero-JIT)* | **`MCF-JIT + Turbo 1.20.1`** | Share (`Turbo% / JIT%`) |
|---|---:|---:|---:|---:|---:|
| **Live 6-Pack SMP (45s, 2 players)** | 4.98 ms *(adv 56)* | 4.88 ms *(1.02×, adv 54)* | 5.08 ms *(adv 16, **-71%**)* | **3.74 ms (1.33×, dp+adv -35%)** | Adv: Turbo / Cmd: JIT |
| **`bench120:run_all`** *(compute suite)* | 47.24 ms | 47.13 ms *(1.00×)* | 48.84 ms *(0.97×)* | **6.14 ms (7.69×)** | ~0% / 100% |
| **Entity Selectors** *(500 ents)* | 8.61 ms | 6.34 ms *(1.36×)* | 6.59 ms *(1.31×)* | **2.11 ms (4.07×)** | 31% / 69% |
| **Entity NBT Reads** *(Villagers + Displays)* | 15.74 ms | 4.28 ms *(3.67×)* | 10.69 ms *(1.47×)* | **3.89 ms (4.04×)** | 43% / 57% |
| **Advancements** *(live 1,170 BACAP advs)* | 60.42 ms | 56.96 ms *(1.06×)* | **16.69 ms (3.62×)** | **16.55 ms (3.65×)** | **99.7% / 0.3%** |

*Honest takeaway:* Standalone `Datapack Turbo` beats Bellows/Radon on advancements (up to 97× vs 1.00×) and `26.3` entity NBT reads (`5.36×` vs `4.82×`), while Bellows/Radon currently leads standalone Turbo on selective NBT **writes/deserialization** (`data modify` on complex Villagers/Displays — an identified future improvement for Turbo). With the JIT layer enabled, `MCF-JIT + Turbo` leads by **9.98×–12.02×** across real-world `26.3` datapack suites.

---

## 3. Core Datapack Workloads (`MC 1.21.11`, `v0.5.1`, JDK 21, 5 Trials, Median)

| Workload | Description | Vanilla 1.21.11 | **MCF-JIT (`v0.5.1`)** | **Speedup** *(Steady Last)* | Warmup P99 | Parity |
|---|---|---:|---:|---:|---:|:---:|
| **`pool_nn`** | *Pool & Billiards* 6,108-command scoreboard neural network ×8/tick | 12.05 ms | **0.53 ms** *(last 0.50)* | **22.74×** *(23.18×)* | 12.9 ms | BIT-EXACT |
| **`stellarity_aj`** | 36 live Empress of Light Animated Java macro rigs (`#tick`) | 11.42 ms | **0.58 ms** *(last 0.55)* | **19.69×** *(20.73×)* | 5.2 ms | BIT-EXACT |
| **`guns_plus_plus`** | 60× 256-way switch + 40× 30-step projectiles | 11.06 ms | **0.78 ms** *(last 0.77)* | **14.18×** *(14.03×)* | 3.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** | 30× 200-step raycast + 180× dynamic macro + 12× 500-iter loop | 10.20 ms | **1.23 ms** *(last 1.22)* | **8.29×** *(8.39×)* | 2.3 ms | BIT-EXACT |
| **`bookshelf_suite`** | 100× math/vector macros + 24× `bs.raycast:run` (45.9k macros) | 6.66 ms | **1.34 ms** *(last 1.28)* | **4.97×** *(4.97×)* | 8.3 ms | BIT-EXACT |
| **`bacap_reload_idle`** | BACAP 5,234 cold functions idle overhead (lazy tiering) | 0.07 ms | **0.05 ms** *(last 0.03)* | **1.40×** *(2.33×)* | 1.3 ms | BIT-EXACT |
| **5 Active Geomean** | — | `1.00×` | — | **12.12×** *(12.29×)* | — | **6/6** |

---

## 4. Anti-Overfitting Blind Test — 6 Unseen Modrinth Top-195 Holdout Packs (`MC 1.21.11`, `v0.5.1`, 3 Trials × 300t, Median)

These packs were strictly withheld from development benchmarks during tuning:

| Unseen Holdout Pack (Modrinth Rank) | Archetype | Vanilla 1.21.11 | **MCF-JIT (`v0.5.1`)** | **Speedup** *(Steady Last)* | Warmup P99 | `Can't keep up!` | Parity |
|---|---|---:|---:|---:|---:|---:|:---:|
| **`dungeons_taverns`** (#3, 22.8M DL) | Villager `data get entity` + 4× `@s[nbt=]` + `item replace` | 3.42 ms | **0.55 ms** *(last 0.40)* | **6.22×** *(8.55×)* | 5.5 ms | 0 | BIT-EXACT |
| **`animated_doors`** (#121, 2,197L) | Unrolled 13³ 3D `if block` + `align xyz` scan | 2.92 ms | **0.48 ms** *(last 0.39)* | **6.08×** *(7.08×)* | 23.2 ms | **0** | BIT-EXACT |
| **`sky_void_scan`** (#177, 2,662L) | Unrolled 3D `if block` + `return` early-exit scan | 3.86 ms | **0.69 ms** *(last 0.69)* | **5.59×** *(5.22×)* | 26.2 ms | 0 | BIT-EXACT |
| **`shingeki_titans`** (#132, 10,975 fns) | 6 live walking Attack Titans (174 bones), native `#tick` macros | 4.83 ms | **0.88 ms** *(last 0.75)* | **5.49×** *(6.23×)* | 29.3 ms | 1 | BIT-EXACT |
| **`tool_trims`** (#84, 2.04M DL) | 36-slot `if items` + `item modify` | 0.81 ms | **0.25 ms** *(last 0.22)* | **3.24×** *(3.36×)* | 2.8 ms | 1 | BIT-EXACT |
| **`more_mobs`** (#143, 1.05M DL) | LCG + `ScoreSwitch` + `@e` + `if block` + `data` | 3.76 ms | **2.26 ms** *(last 2.26)* | **1.66×** *(1.58×)* | 25.7 ms | 0 | BIT-EXACT |
| **6 Unseen Geomean** | — | `1.00×` | — | **4.29×** *(4.68×)* | — | — | **6/6** |

---

## 5. Multi-Version Highlights (`1.20.1` [JDK 17], `1.21.1`–`1.21.11` [JDK 21], `26.3`–`26.4.1` [JDK 25])

| MC Version (JDK) | Workload | Vanilla | **MCF-JIT + Turbo** | **Speedup** | Parity / Context |
|---|---|---:|---:|---:|---|
| **`1.20.1`** *(JDK 17)* | `bench120:run_all` *(5 combined workloads)* | 58.91 ms | **7.80 ms** | **7.55×** | BIT-EXACT (`13/13` checksums; `switch256` **18.38×**, `raycast` **10.71×**, `score_loop` **8.47×**) |
| **`1.20.1`** *(JDK 17)* | `/dpturbo bench_adv 2000` *(2,574 listeners)* | 129.25 ms | **8.97 ms** | **14.41×** | BIT-EXACT (`63/63`, `missing=0, extra=0`, `skip=99.9%`) |
| **`1.21.1`** *(JDK 21)* | `mcfjit_microbench` *(raycast + macro + loop)* | 9.08 ms | **0.87 ms** | **10.44×** | BIT-EXACT (`12/12` `FilteringCompoundTag` parity; `INVENTORY_CHANGED` **75.86×**) |
| **`1.21.4`** *(JDK 21)* | `mcfjit_microbench` *(raycast + macro + loop)* | 9.17 ms | **0.97 ms** | **9.45×** | BIT-EXACT (same MC `1.21.4`: `mcfc` 1.54×, `Mercury` 0.42× wrong checksum) |
| **`1.21.4`** *(JDK 21)* | **`pool_nn`** *(6,108-cmd NN × 8/tick)* | 8.08 ms | **0.95 ms** | **8.51×** | **Direct same-server vs `mcfc` `0.60×` (10.93 ms) & `Mercury` CRASH (`ClassFormatError`)** |
| **`1.21.4`** *(JDK 21)* | **BACAP 1.18.1** `LOCATION` / `INVENTORY_CHANGED` | 524.11 / 187.47 ms | **7.53 / 11.40 ms** | **69.57× / 16.45×** | BIT-EXACT (`490/490`, `missing=0, extra=0`) |
| **`1.21.11`** *(JDK 21, `v0.5.1`)* | 5 Core Active Workloads *(geomean, median)* | `1.00×` | — | **12.12×** | BIT-EXACT (`pool_nn` **22.74×**, `stellarity_aj` **19.69×**, `guns_plus_plus` **14.18×**) |
| **`26.3`** *(JDK 25, `v0.5.1`)* | **Direct Same-Server 5 Active Geomean vs Bellows** | `1.00×` | — | **9.98×** *(steady **12.02×**)* | **8.05× faster than `Bellows 1.1.3` (`1.24×`)**; `pool_nn` **18.56×**, `stellarity_aj` **16.43×** *(24.72× steady)* |
| **`26.3`** *(JDK 25, `v0.3` ref)* | Vanilla `26.3` / BACAP `26.3` `/dpturbo bench_adv` | — | — | **236.05× / 84.05×** | BIT-EXACT (`271/271` & `502/502`, `missing=0, extra=0`) |
| **`26.4.1`** *(JDK 25, `v0.5.1`)* | Phase 3 Eval Suite (9 Active Geomean / `INVENTORY_CHANGED`) | `1.00×` | — | **3.60× / 175.53×** | BIT-EXACT (10/10 PASS, **133.1× less alloc**, `compute_loop` **17.08×**, `macro_tier4` **2.15×**) |

---

## 6. Advancement Trigger Stress (`MC 1.21.11`, `v0.3` ref, ms per 1,000 triggers)

| Real Pack | Trigger (Active Listeners) | Vanilla | **Datapack Turbo + MCF-JIT** | **Speedup** | Skip Rate | Parity (`missing/extra`) |
|---|---|---:|---:|---:|---:|:---:|
| **BACAP** *(1,288 advs)* | `LOCATION` (2,763) | 563.30 ms | **7.04 ms** | **80.07×** | 96.42% | 504/504 (`0/0`) |
| | `INVENTORY_CHANGED` (6,502) | 278.48 ms | **7.62 ms** | **36.54×** | 99.96% | 504/504 (`0/0`) |
| | `RECIPE_CRAFTED` (121) | 0.76 ms | **0.07 ms** | **10.33×** | 100.00% | 504/504 (`0/0`) |
| **Vanilla Refresh** | `RECIPE_CRAFTED` (1,652) | 20.27 ms | **0.08 ms** | **252.03×** | 99.94% | 290/290 (`0/0`) |
| | `INVENTORY_CHANGED` (1,468) | 23.90 ms | **0.15 ms** | **162.94×** | 99.99% | 290/290 (`0/0`) |
| | `TICK` (136) | 52.96 ms | **4.60 ms** | **11.52×** | 98.53% | 290/290 (`0/0`) |

---

## 7. Cross-Version Comparison vs Existing Mods (Normalized `Vanilla_same_MC / Mod`)

| Workload | **MCF-JIT `v0.5.1`** (`1.21.11`, med) | **MCF-JIT `v0.5.1`** (`26.3`, mean / steady) | **MCF-JIT** (`1.21.4`, `v0.3`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---:|---:|---|
| `pool_nn` | **22.74×** | **18.56× / 21.27×** | **8.51×** | 1.07× | 1.03× | 0.60× | CRASH (`ClassFormatError`) |
| `stellarity_aj` | **19.69×** | **16.43× / 24.72×** | — | 2.17× | 0.78× | N/A | N/A |
| `guns_plus_plus` | **14.18×** | **10.89× / 12.43×** | — | 1.29× | 0.97× | 0.92× | 0.98× *(2,052 errors)* |
| `mcfjit_microbench` | **8.29×** | **7.17× / 7.65×** | **9.45×** | 0.98× | 0.99× | 1.54× | 0.42× *(wrong cksum)* |
| `bookshelf_suite` | **4.97×** | **4.17× / 5.03×** | — | 1.00× | 0.97× | 0.58× | Invalid *(0 ray hits)* |
| **5 Active Geomean** | **12.12×** | **9.98× / 12.02×** | — | 1.24× | 0.95× | — | Broken |

> **Modpack Compatibility Verified**: `mcf-jit` (w/ JiJ `datapack-turbo`) + **Lithium `0.21.4`** + **Moonrise `0.9.0-beta.4`** boots cleanly on `stellarity` + `BACAP` (7,151 functions) with **0 errors, 0 warnings, 0 Mixin conflicts**, and **508/508** bit-exact advancement parity (`LOCATION` **80.19×**, `INVENTORY_CHANGED` **18.81×**).

---

## 8. Reproducible Evaluation, Conformance & Arbitrary Datapack Parity Verification

All correctness suites, arbitrary-datapack differential checks, and Phase 3 3-way ablation benchmarks are self-contained in this repository and runnable with one command on real-Mixin headless Fabric Dedicated Servers (with zero production overhead when harness JVM flags are unset):

```bash
# 1. Cross-version real-Mixin conformance E2E + /reload + full EntityType NBT audit
./scripts/run-conformance.sh 1.21.11
./scripts/run-conformance.sh 26.4.1

# 2. Verify ANY arbitrary datapack (.zip or directory) against pure Vanilla (with optional tick-buffered player replay & 2x-Vanilla RNG masking)
./scripts/verify-datapack.sh 1.21.11 /path/to/datapack.zip --ticks 100 --auto-mask-rng --require-jit
./scripts/verify-datapack.sh 1.21.11 /path/to/datapack.zip --replay /path/to/player-trace.jsonl --ticks 200

# 3. Generate & E2E-fuzz randomized .mcfunction datapacks + fake-player input traces against real Vanilla MC
python3 scripts/gen-fuzz-datapack.py /tmp/fuzz42 --seed 42 --mc-version 1.21.11
./scripts/verify-datapack.sh 1.21.11 /tmp/fuzz42 --setup-cmd "function fuzz:setup" --fn fuzz:tick --ticks 25 --fuzz-player-seed 42 --require-jit

# 4. Reproducible Phase 3 3-way ablation (Vanilla vs Turbo vs MCF-JIT+Turbo), tail latency, heap allocation & regression gate
./scripts/run-eval.sh 1.21.11 --compare-baseline evaluation/baselines/1.21.11.json
./scripts/run-eval.sh 26.4.1 --compare-baseline evaluation/baselines/26.4.1.json
```

### Checked-In Phase 3 Reproducible Baselines (`evaluation/datapack/`, `v0.5.1`, Direct `#minecraft:tick`, 10/10 Bit-Exact)

Full tables (including 95% CI, P95/P99, Warmup P99, Entity Scaling `N=50→200→500`, and Advancement Trigger numbers) are stored in [`evaluation/baselines/1.21.11.md`](../evaluation/baselines/1.21.11.md) and [`evaluation/baselines/26.4.1.md`](../evaluation/baselines/26.4.1.md):

| Workload | `1.21.11` Speedup (Turbo / **JIT+Turbo**) | `1.21.11` Alloc/t (V → **JIT**) | `26.4.1` Speedup (Turbo / **JIT+Turbo**) | `26.4.1` Alloc/t (V → **JIT**) | Parity |
|---|---:|---:|---:|---:|:---:|
| `compute_loop` | 1.01× / **17.84×** | 11,138 KB → **0.9 KB (-100.0%)** | 1.03× / **17.08×** | 11,041 KB → **0.9 KB (-100.0%)** | BIT-EXACT |
| `raycast_5d` | 0.95× / **7.95×** | 3,456 KB → **0.9 KB (-100.0%)** | 1.05× / **7.86×** | 3,517 KB → **0.9 KB (-100.0%)** | BIT-EXACT |
| `entity_nbt_read` | 4.20× / **6.32×** | 3,190 KB → **48.9 KB (-98.5%)** | 3.55× / **6.13×** | 2,464 KB → **45.0 KB (-98.2%)** | BIT-EXACT |
| `switch_128` | 1.00× / **5.57×** | 2,182 KB → **0.9 KB (-100.0%)** | 1.10× / **5.10×** | 2,170 KB → **0.9 KB (-100.0%)** | BIT-EXACT |
| `storage_nbt_pred` | 1.17× / **2.39×** | 162.6 KB → **3.0 KB (-98.1%)** | 1.03× / **2.32×** | 165.2 KB → **2.9 KB (-98.2%)** | BIT-EXACT |
| `macro_tier4` *(120×/t)* | 1.05× / **1.74×** | 581.9 KB → **17.9 KB (-96.9%)** | 1.21× / **2.15×** | 625.6 KB → **17.9 KB (-97.1%)** | BIT-EXACT |
| `selector_50 / 200 / 500` | 1.43–1.64× / **1.60–2.25×** | 158–193 KB → **13.6–22.1 KB** | 1.40–1.80× / **1.51–1.85×** | 138–175 KB → **12.0–20.7 KB** | BIT-EXACT |
| **Active Geomean (9)** | **1.38× / 3.71×** | **134.51× less alloc** | **1.39× / 3.60×** | **133.09× less alloc** | **10/10 PASS** |
| **Adv `INVENTORY_CHANGED`** | **172.94×** *(100.0% skip)* | — | **175.53×** *(100.0% skip)* | — | **PASS** |

