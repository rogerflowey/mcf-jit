# Benchmarks & Real-World Profiling

> Return to [README](../README.md) · [简体中文](../README_zh.md) · [Architecture](ARCHITECTURE.md)

All benchmarks below were executed on real headless Fabric Dedicated Servers (`fabric-loader 0.20.1`, `-Xms2G -Xmx2G -XX:+UseG1GC`) with **bit-exact scoreboard, entity, float-quaternion, and advancement parity verification**.

---

## 1. Live Multiplayer CTM / RPG Map Profiling (`1.21.11`, `async-profiler 4.6`)

Real multi-player gameplay sessions driven by autonomous Mineflayer agents (`1000 Hz` wall-runnable + `250 Hz` `ctimer` CPU profiling) on unmodified, production adventure/CTM maps and unseen popular Modrinth datapacks:

| Workload | Scale | Vanilla Active MSPT | **MCF-JIT + Turbo** | **MSPT Delta** | **Command / Adv CPU Speedup** | Parity & Errors |
|---|---|---:|---:|---:|---:|:---:|
| **Apiary CTM** *(v1.3, 4-player party, 75s, `1.21.11`)* | 24 datapacks, 662 `.mcfunction`s, 114 advs, 149 loot tables | 8.02 ms | **6.70 ms** | **-16.5%** | **1.61×** (`3,284 → 2,036 ms`) | 100% parity, 0 errors |
| **Across The Time II: Time For Regrets** *(v1.3.0, 2-player party, 75s, `1.21.11`)* | 809 MB RPG, 40,205 `.mcfunction`s, 3,502 advs, 827 predicates | 11.92 ms *(P99 25.76)* | **9.51 ms** *(P99 22.77)* | **-20.2%** *(Idle -48.1%)* | **1.48×** (`12,350 → 8,343 ms`; NBT/Pred/Block **2.28×**) | 100% parity, 0 errors |
| **Ascension: Aftertide** *(v1.3, active solo, 75s, native **`1.21.8`**)* | 12 datapacks, 1,580 `.mcfunction`s, **215 macros (13.6%)**, 43 advs, 54 predicates | 6.13 ms *(P99 9.14)* | **4.29 ms** *(P99 5.66; pre-P0-2 4.18)* | **-30.0%** *(P99 -38.1%)* | **1.63×** (`7,307 → 4,494 ms`; Ctrl **4.27×**, NBT **3.19×**) | 100% parity, 0 errors |
| **10 Unseen Popular Modrinth Packs** *(2-player party, 45s, `1.21.11`)* | 154.2M combined DL, 1,497 `.mcfunction`s (`veinminer`, `dynamic-lights`, `spawn-animations`, `true-ending`, `from-the-fog`, `edf-remastered`, `armor-stand-arms`, `gardeners-dream`, `vanilla-backpacks`, `tree-vein-miner`) | 1,581 ms *(Cmd+Adv)* | **1,015 ms** *(Cmd+Adv)* | — | **1.56×** *(Adv **66×**, NBT **5.56×**, Fn queue **9.23×**, Brigadier **2.57×**)* | 0 mod errors, 0 unfiltered NBT fallbacks |
| **`from-the-fog`** *(standalone live session, `1.21.11`)* | Heavy macro + entity tick pack | 2.16 ms *(P99 10.53)* | **1.76 ms** *(P99 7.14)* | **-18.5%** *(P99 -32.2%)* | — | 0 errors |

### 1b. 4-Quadrant Stacking with Server Optimization Mods (`Apiary CTM`, `MC 1.21.11`, 4-player 75s)

Optimization stack = **`Lithium 0.21.4` + `Moonrise 0.9.0-beta.4` (embeds Starlight) + `FerriteCore 8.2.0` + `Krypton 0.2.10`**, strictly sequential zero-contention runs:

| Quadrant | Avg MSPT | Δ vs Vanilla | **Δ vs Opt Stack** | Tick P50 / P95 / P99 | `Server thread` On-CPU | Parity & Log Audit |
|---|---:|---:|---:|---:|---:|:---:|
| **Q1 — Vanilla** | 7.457 ms | baseline | +1.70% | 7.11 / 9.83 / 17.52 ms | 13,280 (`ctimer` 3,047) | 0 errors |
| **Q2 — MCF-JIT + Turbo** | 6.797 ms | **-8.85%** (-0.660 ms) | -7.30% | 6.40 / 9.35 / 20.36 ms | 12,234 (`ctimer` 2,931) | 0 errors |
| **Q3 — Opt Stack** | 7.332 ms | -1.68% (-0.125 ms) | baseline | 6.81 / 10.97 / 21.34 ms | 11,851 (`ctimer` 2,706) | 0 errors |
| **Q4 — Opt Stack + MCF-JIT** | **6.035 ms** | **-19.07%** (-1.422 ms) | **-17.69%** (-1.297 ms) | **5.62 / 8.75 / 18.33 ms** | **9,672** (`ctimer` **2,136**, **-29.9%**) | **23/23 exact entity parity under Moonrise**, 0 errors |

*Why 1.81× super-additive?* The optimization stack cuts Networking/Chunk Send by **-49.4%** and Chunks by **-21.8%**, but Moonrise's concurrent `ChunkEntitySlices` makes unindexed full-world `@e` scans **+52.9% heavier** (`921 → 1,408` samples). Adding `MCF-JIT + Datapack Turbo` bypasses those scans via `ServerLevelEntityIndex`, collapsing entity-selector samples by **-95.2% (`1,408 → 67`, 21.0×)** and unlocking the full gains of both stacks.

---

## 2. 4-Way Ablation: `Vanilla` vs `Bellows / Radon` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`

### 2a. MC `26.3` (OpenJDK 25 — `Bellows 1.1.3` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`, 100% Bit-Exact)

| Workload | Vanilla `26.3` | `Bellows 1.1.3` | `Turbo 26.3` *(Zero-JIT)* | **`MCF-JIT + Turbo 26.3`** | Share (`Turbo% / JIT%`) |
|---|---:|---:|---:|---:|---:|
| **`stellarity_aj`** *(36 Animated Java rigs)* | 10.30 ms/t | 4.51 ms/t *(2.28×)* | 10.33 ms/t *(1.00×)* | **0.52 ms/t (19.81×)** | 0% / 100% |
| **`guns_plus_plus`** *(256-way switch + projectiles)* | 8.55 ms/t | 8.37 ms/t *(1.02×)* | **6.81 ms/t (1.26×)** | **1.24 ms/t (6.90×)** | 24% / 76% |
| **`pool_nn`** *(6,108-cmd NN ×8/t)* | 8.75 ms/t | 8.73 ms/t *(1.00×)* | 8.97 ms/t *(0.98×)* | **1.02 ms/t (8.58×)** | 0% / 100% |
| **`bookshelf_suite`** *(math + macro + raycast)* | 5.59 ms/t | 5.54 ms/t *(1.01×)* | 5.40 ms/t *(1.04×)* | **0.90 ms/t (6.21×)** | 4% / 96% |
| **`mcfjit_microbench`** *(ray + macro + score)* | 8.84 ms/t | 9.05 ms/t *(0.98×)* | 8.92 ms/t *(0.99×)* | **1.11 ms/t (7.96×)** | 0% / 100% |
| **5-Pack Geomean** | `1.00×` | `1.18×` | `1.05×` | **`8.97×`** | — |
| **Heavy Stack (`DnT v6.2 + BACAP + Stellarity`)** | 3.83 ms/t | 2.08 ms/t *(1.84×)* | 3.83 ms/t *(1.00×)* | **0.56 ms/t (6.84×)** | 0% / 100% |
| **Pillar: Entity Selectors** *(500 ents)* | 2.69 ms/t | 1.90 ms/t *(1.42×)* | 2.21 ms/t *(1.22×)* | **0.74 ms/t (3.64×)** | 25% / 75% |
| **Pillar: Entity NBT Reads** *(Villagers + Displays)* | 7.56 ms/t | 1.57 ms/t *(4.82×)* | **1.41 ms/t (5.36×)** | **0.51 ms/t (14.82×)** | **87% / 13%** |
| **Pillar: Entity NBT Writes** *(Villager `data modify`)* | 14.53 ms/t | **0.38 ms/t (38.24×)** | 14.35 ms/t *(1.01×)* | 15.03 ms/t *(0.97×)* | *(Bellows selective deser)* |
| **Pillar: Advancements** *(25k listeners)* | `1.00×` | `1.00×` | **7.15× inv / 96.96× loc / 52.07× rec** | **6.71× / 82.17× / 51.64×** | **~100% / 0%** |

### 2b. MC `1.20.1` (OpenJDK 17 — `Radon 0.6.13` vs Standalone `Datapack Turbo` vs `MCF-JIT + Turbo`, 100% Bit-Exact)

| Workload | Vanilla `1.20.1` | `Radon 0.6.13` | `Turbo 1.20.1` *(Zero-JIT)* | **`MCF-JIT + Turbo 1.20.1`** | Share (`Turbo% / JIT%`) |
|---|---:|---:|---:|---:|---:|
| **Live 6-Pack SMP (45s, 2 players)** | 4.98 ms *(adv 56)* | 4.88 ms *(1.02×, adv 54)* | 5.08 ms *(adv 16, **-71%**)* | **3.74 ms (1.33×, dp+adv -35%)** | Adv: Turbo / Cmd: JIT |
| **`bench120:run_all`** *(compute suite)* | 47.24 ms | 47.13 ms *(1.00×)* | 48.84 ms *(0.97×)* | **6.14 ms (7.69×)** | ~0% / 100% |
| **Entity Selectors** *(500 ents)* | 8.61 ms | 6.34 ms *(1.36×)* | 6.59 ms *(1.31×)* | **2.11 ms (4.07×)** | 31% / 69% |
| **Entity NBT Reads** *(Villagers + Displays)* | 15.74 ms | 4.28 ms *(3.67×)* | 10.69 ms *(1.47×)* | **3.89 ms (4.04×)** | 43% / 57% |
| **Advancements** *(live 1,170 BACAP advs)* | 60.42 ms | 56.96 ms *(1.06×)* | **16.69 ms (3.62×)** | **16.55 ms (3.65×)** | **99.7% / 0.3%** |

*Honest takeaway:* Standalone `Datapack Turbo` beats Bellows/Radon on advancements (up to 97× vs 1.00×) and `26.3` entity NBT reads (`5.36×` vs `4.82×`), while Bellows/Radon currently leads standalone Turbo on selective NBT **writes/deserialization** (`data modify` on complex Villagers/Displays — an identified future improvement for Turbo). With the JIT layer enabled, `MCF-JIT + Turbo` leads by **6.8×–8.97×** across real-world datapack suites.

---

## 3. Core Datapack Workloads (`MC 1.21.11`, JDK 21, 5 Trials)

| Workload | Description | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **Speedup** | Warmup P99 | Parity |
|---|---|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** | 36 live Empress of Light Animated Java macro rigs (`#tick`) | 11.04 ms | **0.41 ms** | **26.94×** | 1.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** | 30× 200-step raycast + 180× dynamic macro + 12× 500-iter loop | 9.13 ms | **0.84 ms** *(0.91 ms pre-P0–P4)* | **10.83×** *(10.06×)* | 2.4 ms | BIT-EXACT |
| **`pool_nn`** | *Pool & Billiards* 6,108-command scoreboard neural network ×8/tick | 9.99 ms | **1.05 ms** | **9.55×** | 4.2 ms | BIT-EXACT |
| **`guns_plus_plus`** | 60× 256-way switch + 40× 30-step projectiles | 10.30 ms | **1.30 ms** | **7.92×** | 3.3 ms | BIT-EXACT |
| **`bookshelf_suite`** | 100× math/vector macros + 24× `bs.raycast:run` (45.9k macros) | 6.57 ms | **1.36 ms** | **4.84×** | 7.4 ms | BIT-EXACT |
| **`bacap_reload_idle`** | BACAP 5,234 cold functions idle overhead (lazy tiering) | 0.10 ms | **0.07 ms** | **1.40×** | 4.7 ms | BIT-EXACT |
| **5 Active Geomean** | — | `1.00×` | — | **9.98×+** | — | **6/6** |

---

## 4. Anti-Overfitting Blind Test — 6 Unseen Modrinth Top-195 Holdout Packs (`MC 1.21.11`, 3 Trials × 300t)

These packs were strictly withheld from development benchmarks during tuning:

| Unseen Holdout Pack (Modrinth Rank) | Archetype | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **Speedup** | Warmup P99 | `Can't keep up!` | Parity |
|---|---|---:|---:|---:|---:|---:|:---:|
| **`dungeons_taverns`** (#3, 22.8M DL) | Villager `data get entity` + 4× `@s[nbt=]` + `item replace` | 3.22 ms | **0.59 ms** | **5.46×** | 5.5 ms | 0 | BIT-EXACT |
| **`shingeki_titans`** (#132, 10,975 fns) | 6 live walking Attack Titans (174 bones), native `#tick` macros | 4.81 ms | **0.89 ms** | **5.42×** | 20.6 ms | 1 | BIT-EXACT |
| **`animated_doors`** (#121, 2,197L) | Unrolled 13³ 3D `if block` + `align xyz` scan | 2.86 ms | **0.62 ms** | **4.61×** | 8.6 ms | **0** | BIT-EXACT |
| **`sky_void_scan`** (#177, 2,662L) | Unrolled 3D `if block` + `return` early-exit scan | 3.46 ms | **0.98 ms** | **3.52×** | 16.3 ms | 0 | BIT-EXACT |
| **`tool_trims`** (#84, 2.04M DL) | 36-slot `if items` + `item modify` | 0.85 ms | **0.39 ms** | **2.15×** | 2.9 ms | 0 | BIT-EXACT |
| **`more_mobs`** (#143, 1.05M DL) | LCG + `ScoreSwitch` + `@e` + `if block` + `data` | 3.95 ms | **2.40 ms** | **1.64×** | 16.9 ms | 0 | BIT-EXACT |
| **6 Unseen Geomean** | — | `1.00×` | — | **3.45×** | — | — | **6/6** |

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
| **`1.21.11`** *(JDK 21)* | 5 Core Active Workloads *(geomean)* | `1.00×` | — | **9.98×+** | BIT-EXACT (`stellarity_aj` **26.94×**, `mcfjit_microbench` **10.83×**, `pool_nn` **9.55×**) |
| **`26.3`** *(JDK 25)* | **Direct Same-Server 5 Active Geomean vs Bellows** | `1.00×` | — | **7.30×** | **5.90× faster than `Bellows 1.1.3` (`1.24×`)**; `stellarity_aj` **26.39×** (**11.00×** vs Bellows) |
| **`26.3`** *(JDK 25)* | Vanilla `26.3` / BACAP `26.3` `/dpturbo bench_adv` | — | — | **236.05× / 84.05×** | BIT-EXACT (`271/271` & `502/502`, `missing=0, extra=0`) |
| **`26.4.1`** *(JDK 25)* | `mcfjit_microbench` + `/dpturbo bench_adv` | 10.17 ms | **3.53 ms** | **2.88× / 229.47×** | BIT-EXACT (`271/271`, `missing=0, extra=0`, 0 errors on latest MC) |

---

## 6. Advancement Trigger Stress (`MC 1.21.11`, ms per 1,000 triggers)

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

| Workload | **MCF-JIT** (`1.21.11`) | **MCF-JIT** (`26.3`) | **MCF-JIT** (`1.21.4`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---:|---:|---|
| `stellarity_aj` | **26.94×** | **26.39×** | — | 2.40× | 0.78× | N/A | N/A |
| `mcfjit_microbench` | **10.83×** | **6.05×** | **9.45×** | 1.01× | 0.99× | 1.54× | 0.42× *(wrong cksum)* |
| `pool_nn` | **9.55×** | **7.26×** | **8.51×** | 1.01× | 1.03× | 0.60× | CRASH (`ClassFormatError`) |
| `guns_plus_plus` | **7.92×** | **4.65×** | — | 1.31× | 0.97× | 0.92× | 0.98× *(2,052 errors)* |
| `bookshelf_suite` | **4.84×** | **3.84×** | — | 0.93× | 0.97× | 0.58× | Invalid *(0 ray hits)* |
| **5 Active Geomean** | **9.98×+** | **7.30×** | — | 1.24× | 0.95× | — | Broken |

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

### Checked-In Phase 3 Reproducible Baselines (`evaluation/datapack/`, Direct `#minecraft:tick`, 10/10 Bit-Exact)

Full tables (including 95% CI, P95/P99, Warmup P99, Entity Scaling `N=50→200→500`, and Advancement Trigger numbers) are stored in [`evaluation/baselines/1.21.11.md`](../evaluation/baselines/1.21.11.md) and [`evaluation/baselines/26.4.1.md`](../evaluation/baselines/26.4.1.md):

| Workload | `1.21.11` Speedup (Turbo / **JIT+Turbo**) | `1.21.11` Alloc/t (V → **JIT**) | `26.4.1` Speedup (Turbo / **JIT+Turbo**) | `26.4.1` Alloc/t (V → **JIT**) | Parity |
|---|---:|---:|---:|---:|:---:|
| `compute_loop` | 1.01× / **23.67×** | 11,136 KB → **0.9 KB (-100.0%)** | 1.00× / **19.29×** | 11,089 KB → **0.9 KB (-100.0%)** | BIT-EXACT |
| `raycast_5d` | 1.04× / **8.66×** | 3,480 KB → **0.8 KB (-100.0%)** | 1.03× / **9.37×** | 3,518 KB → **0.8 KB (-100.0%)** | BIT-EXACT |
| `entity_nbt_read` | 5.40× / **8.14×** | 3,196 KB → **48.9 KB (-98.5%)** | 4.39× / **6.29×** | 2,535 KB → **42.2 KB (-98.3%)** | BIT-EXACT |
| `switch_128` | 0.95× / **7.84×** | 2,184 KB → **0.8 KB (-100.0%)** | 0.85× / **5.37×** | 2,170 KB → **0.8 KB (-100.0%)** | BIT-EXACT |
| `storage_nbt_pred` | 1.14× / **2.68×** | 165.1 KB → **2.3 KB (-98.6%)** | 1.11× / **2.23×** | 165.2 KB → **2.9 KB (-98.3%)** | BIT-EXACT |
| `selector_50 / 200 / 500` | 1.36–1.68× / **1.77–2.05×** | 158–194 KB → **13.6–22.0 KB** | 1.44–1.64× / **1.76–1.95×** | 138–175 KB → **12.0–20.6 KB** | BIT-EXACT |
| `macro_tier4` *(120×/t)* | 1.20× / **0.93×** | 582.6 KB → **152.6 KB (-73.8%)** | 1.26× / **1.10×** | 620.5 KB → **150.8 KB (-75.7%)** | BIT-EXACT |
| **Active Geomean (9)** | **1.42× / 3.95×** | **111.80× less alloc** | **1.39× / 3.58×** | **107.72× less alloc** | **10/10 PASS** |
| **Adv `INVENTORY_CHANGED`** | **176.84×** *(100.0% skip)* | — | **168.71×** *(100.0% skip)* | — | **PASS** |

