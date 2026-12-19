# MCF-JIT & Datapack Turbo

> [English](README.md) | **简体中文**

面向 **Minecraft `1.21.11`（Fabric / Java 21）** 的高性能、比特级语义等价数据包运行时优化套件，采用清晰解耦的双层架构：

1. **Datapack Turbo**（`datapack-turbo-1.21.11`，**纯机制、零 JIT、可独立安装**）：`tag`/`type` 实体二级索引 + 原版 `EntitySelector` 加速、Advancement Trigger 倒排索引与缓存、以及基于 MC `1.21.6+` `ValueOutput` 的通用 **`FilteringValueOutput`** 按需实体 NBT 序列化（无需针对特定生物特化）。
2. **MCF-JIT**（`mcf-jit-fabric-1.21.11`，通过 Fabric JiJ 内嵌 `datapack-turbo`）：版本无关的 **Orthogonal IR v2（10 正交原语）→ Java 21 JVM 字节码 JIT 编译器**，同时覆盖 `.mcfunction` 与 Predicate（JSON + 内联 SNBT），支持可卸载 `HiddenClass`、超大函数后台异步 Tier-1 编译，且全项目 **零 `@Overwrite` Mixin**。

---

## 核心亮点

- **真实 MC `1.21.11` 服务端 5 活跃负载几何均值加速 `9.98×`**（`stellarity_aj` 36 套 Animated Java 模型 **`26.94×` / 0.41 ms**、`mcfjit_microbench` **`10.06×`**、`pool_nn` 6,108 行记分板神经网络 **`9.55×`**）——**6/6 比特级校验和一致，0 JIT 报错**。
- **防刷榜盲测（6 个开发期从未调优的 Modrinth Top-195 未见包）几何均值 `3.45×`**：*Dungeons and Taverns*（Modrinth #3，2,280 万下载）**`5.46×`**、*Shingeki no Craft*（10,975 函数 / 6 只活体巨人）**`5.42×`**、*Animated Doors*（2,197 行 3D 扫描）**`4.61×` 且 0 次 `Can't keep up!` 卡顿**。
- **成就系统事件触发加速 `11.5×–252×`**：*BlazeandCave's Advancements Pack (BACAP)*（1,288 成就）`LOCATION` **`80.07×`**、`INVENTORY_CHANGED` **`36.54×`**；*Vanilla Refresh* `RECIPE_CRAFTED` **`252.03×`**、`INVENTORY_CHANGED` **`162.94×`**、`TICK` **`11.52×`**——**100% 解锁完全一致（`missing=0, extra=0`）**。
- **与 `Lithium 0.21.4` + `Moonrise 0.9.0-beta.4` 零冲突叠加**（全部 40 个 Mixin 均无 `@Overwrite`，0 报错 / 0 警告）。
- **大规模语料与自动化验证**：72 个真实 Modrinth 数据包共 **36,745 / 36,745** 非动态函数与 **1,793 / 1,793** Predicate 100% 通过 OW2 ASM `CheckClassAdapter`（0 报错），**148 / 148 JUnit 5 单测全绿**。

---

## 模块划分

| 模块 | MC 依赖 | 职责 |
|---|:---:|---|
| `:mcf-ir` | 无（纯 Java 21） | `.mcfunction` / `pack.mcmeta` Overlays / Predicate（JSON & SNBT）解析，10 原语正交 IR v2，声明式 `OpRegistry`，效应/别名分析，通用优化 Pass（`Mem2Reg+DSE`/`LICM`/`RedundantFenceElim`/`SwitchFormation`/`TailRecToLoop`） |
| `:mcf-jit-codegen` | 无（纯 Java 21 + ASM） | 可卸载 `HiddenClass` 字节码生成、`INVOKEDYNAMIC` + `MutableCallSite` + `SwitchPoint` `/reload` 失效、`<5.5 KB` 自动分层方法分块、大函数后台异步 Tier-1 编译 |
| `:datapack-turbo-1.21.11` | MC `1.21.11` (Fabric) | **独立零 JIT 纯机制 Mod**（`datapack_turbo`）：实体二级索引、成就触发倒排索引、`FilteringValueOutput` 通用按需 NBT 序列化 |
| `:fabric-1.21.11` | MC `1.21.11` (Fabric) | **MCF-JIT 主 Mod**（`mcf_jit`）：薄运行时桥接、懒加载分层编译、`ScoreSlotCache`、16³ 区块段缓存、Predicate SPI，通过 JiJ 打包 `:datapack-turbo-1.21.11` |

---

## 安装方式与管理命令

运行环境：**Minecraft `1.21.11`**、**Fabric Loader `>=0.18.0`**（实测 `0.20.1`）、**Fabric API**、**Java 21**。

- **完整体验（推荐）**：只需放 **`mcf-jit-fabric-1.21.11-*.jar`** 到 `mods/`（已通过 JiJ 自动内嵌 `datapack-turbo`）。
- **只需要零 JIT 纯机制优化**：只放 **`datapack-turbo-1.21.11-*.jar`** 到 `mods/`。

内置命令：
- **MCF-JIT**：`/mcfjit status`、`/mcfjit stats`、`/mcfjit enable`、`/mcfjit disable`
- **Datapack Turbo**：`/dpturbo status`、`/dpturbo stats`、`/dpturbo reset_stats`、`/dpturbo enable|disable`、`/dpturbo entity on|off`、`/dpturbo advancement on|off`、`/dpturbo nbt on|off`

---

## 真实服务端性能实测（MC `1.21.11`）

### 1. 6 核心负载（5 Trials，确定性 `/tick freeze` + `/tick sprint`）

| Workload | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **加速比** | 预热 P99 | 校验 |
|---|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** *(36 套 AJ 宏骨骼模型)* | 11.04 ms | **0.41 ms** | **26.94×** | 1.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** *(射线+宏+循环)* | 9.13 ms | **0.91 ms** | **10.06×** | 2.4 ms | BIT-EXACT |
| **`pool_nn`** *(6,108 行记分板 NN ×8/t)* | 9.99 ms | **1.05 ms** | **9.55×** | 4.2 ms | BIT-EXACT |
| **`guns_plus_plus`** *(256 路分支 + 弹道)* | 10.30 ms | **1.30 ms** | **7.92×** | 3.3 ms | BIT-EXACT |
| **`bookshelf_suite`** *(45.9k 宏调用 + 射线)* | 6.57 ms | **1.36 ms** | **4.84×** | 7.4 ms | BIT-EXACT |
| **`bacap_reload_idle`** *(5,234 冷函数空载)* | 0.10 ms | **0.07 ms** | **1.40×** | 4.7 ms | BIT-EXACT |
| **5 活跃负载几何均值** | `1.00×` | — | **9.98×** | — | **6/6** |

### 2. 6 个未见 Holdout 盲测包（3 Trials × 300t）

| 未见数据包 | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **加速比** | 预热 P99 | `Can't keep up!` | 校验 |
|---|---:|---:|---:|---:|---:|:---:|
| **`dungeons_taverns`** (#3, 2,280 万下载) | 3.22 ms | **0.59 ms** | **5.46×** | 5.5 ms | 0 | BIT-EXACT |
| **`shingeki_titans`** (#132, 10,975 函数) | 4.81 ms | **0.89 ms** | **5.42×** | 20.6 ms | 1 | BIT-EXACT |
| **`animated_doors`** (#121, 2,197 行 3D 扫描) | 2.86 ms | **0.62 ms** | **4.61×** | 8.6 ms | **0** | BIT-EXACT |
| **`sky_void_scan`** (#177, 2,662 行 3D 扫描) | 3.46 ms | **0.98 ms** | **3.52×** | 16.3 ms | 0 | BIT-EXACT |
| **`tool_trims`** (#84, 36 槽 `if items`) | 0.85 ms | **0.39 ms** | **2.15×** | 2.9 ms | 0 | BIT-EXACT |
| **`more_mobs`** (#143, 混合逻辑) | 3.95 ms | **2.40 ms** | **1.64×** | 16.9 ms | 0 | BIT-EXACT |
| **6 未见包几何均值** | `1.00×` | — | **3.45×** | — | — | **6/6** |

### 3. 竞品三赛场归一化对比（按 `同版本 Vanilla / Mod` 归一化）

| Workload | **MCF-JIT IR v2** (`1.21.11`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---|
| `stellarity_aj` | **26.94×** | 2.40× | 0.78× | N/A | N/A |
| `mcfjit_microbench` | **10.06×** | 1.01× | 0.99× | 1.54× | 0.42× *(算错)* |
| `pool_nn` | **9.55×** | 1.01× | 1.03× | 0.60× | 崩溃 (`ClassFormatError`) |
| `guns_plus_plus` | **7.92×** | 1.31× | 0.97× | 0.92× | 0.98× *(2,052 错)* |
| `bookshelf_suite` | **4.84×** | 0.93× | 0.97× | 0.58× | 无效 *(0 命中)* |
| **5 活跃均值** | **9.98×** | 1.24× | 0.95× | — | 不可用 |

---

## 从源码构建

需要 **JDK 21**：

```bash
# 运行全部 4 个模块共 148 个 JUnit 5 单测
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.21.11:test :fabric-1.21.11:test

# 构建重映射后的 Fabric 生产 JAR
./gradlew :datapack-turbo-1.21.11:remapJar :fabric-1.21.11:remapJar
```

---

## 开源协议

[MIT License](LICENSE)
