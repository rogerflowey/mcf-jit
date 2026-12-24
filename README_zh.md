<div align="center">

# MCF-JIT & Datapack Turbo

**面向 Minecraft 数据包的原生 JVM 字节码 JIT 编译器与数据结构加速引擎——100% 原版比特级行为等价。**

[![CI](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml/badge.svg)](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/rogerflowey/mcf-jit?include_prereleases&style=flat&color=2ea043)](https://github.com/rogerflowey/mcf-jit/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.4%20%7C%201.21.1%E2%80%931.21.11%20%7C%2026.1.2%E2%80%9326.4.1-blue?style=flat)](docs/ARCHITECTURE.md#supported-version-matrix--module-breakdown)
[![Fabric](https://img.shields.io/badge/Loader-Fabric-dbd0b4?style=flat)](https://fabricmc.net/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=flat)](LICENSE)

[**快速开始**](#快速开始) · [**性能亮点**](#性能亮点) · [**兼容性与安全性**](#兼容性与安全性) · [**游戏内命令**](#游戏内命令) · [**验证与构建**](#验证你的数据包与从源码构建) · [**架构文档**](docs/ARCHITECTURE.md) · [**English**](README.md)

</div>

---

## 为什么需要 MCF-JIT？

大型 RPG/CTM 冒险地图、Animated Java 骨骼动画、海量成就包（如 BACAP）以及复杂命令机制数据包，会把大量服务端 Tick 时间消耗在原版 `.mcfunction` 解释执行、无索引 `@e` 全世界扫描、成就监听器遍历和全量实体 NBT 序列化上——而 Lithium、Moonrise、FerriteCore、Krypton 等常规优化模组并不会触及这一层。

**MCF-JIT & Datapack Turbo** 专门解决 Fabric 服务端与单人世界的这块核心瓶颈：

- **显著提速，大幅降低 GC 压力** — 重度 `.mcfunction` 负载提速 **5×–23×**（5 大真实包几何均值 **12.1×**），成就触发器提速 **36×–250×**，主线程堆分配降低 **~134×**，真实多人 RPG/CTM 地图**纯数据包 CPU 提速 1.3×–2.1×**（整服 MSPT 最高降 **-35%**）。
- **100% 原版比特级一致** — 经 40,000+ 真实函数、差分模糊测试与多人实机游玩验证，支持安全 `/reload`，第三方模组命令自动透明回退原版。
- **纯服务端生效，零侵入叠加** — 原版客户端无需装任何模组即可直连（单人游戏同样适用）。全活跃 MC 版本 **零 `@Overwrite`、零 `@Redirect` Mixin**，实测与 **Lithium + Moonrise + FerriteCore + Krypton** 超线性协同。
- **可审计、可自行复现验证** — 内置游戏内 `/mcfjit audit` 与 `/dpturbo audit` 自检命令，并提供一条命令将**任意数据包**与纯原版做比特级差分校验的脚本。

---

## 快速开始

### 1. 选择适合的模组

| 模组 | 下载文件 | 核心能力 | 适用场景 |
|---|---|---|---|
| **MCF-JIT** *（推荐）* | `mcf-jit-fabric-<mc>-<ver>.jar` | 运行时将热点 `.mcfunction`、宏与 Predicate 编译为原生 JVM 字节码，并**自动通过 Jar-in-Jar 内嵌 Datapack Turbo**。 | 绝大多数服务器、RPG/CTM 地图、Animated Java 骨骼、重度数据包整合。 |
| **Datapack Turbo** *（独立版）* | `datapack-turbo-<mc>-<ver>.jar` | **零 JIT** 纯数据结构与序列化优化：实时实体 `tag`/`type` 二级索引、成就触发倒排索引、按需实体 NBT 序列化。 | 追求极简轻量，或只需要纯数据结构优化而不启用 JIT 编译的服务器。 |

> **注意**：两个 JAR **只需二选一**，不要同时放入 `mods/` —— `mcf-jit-fabric` 已内置同版本 `datapack-turbo`。

### 2. 支持版本与环境要求

| Minecraft 版本 | Java 版本 | 加载器与前置 | 维护分支 |
|---|:---:|---|---|
| **`1.20.4`**、**`1.21.1`**、**`1.21.4`**、**`1.21.8`**、**`1.21.11`** | **Java 21+** | Fabric Loader `>=0.18.0` + Fabric API | `main`（`v0.5.x`） |
| **`26.1.2`**、**`26.3`**、**`26.4.1`** | **Java 25+** | Fabric Loader `>=0.19.0` + Fabric API | `main`（`v0.5.x`） |
| **`1.20.1`** *（长期维护）* | **Java 17+** | Fabric Loader `>=0.18.0` + Fabric API | [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1)（`v0.3.0-alpha.1`） |

### 3. 安装步骤

1. 前往 [**GitHub Releases**](https://github.com/rogerflowey/mcf-jit/releases) 下载对应 MC 版本的 JAR。
2. 放入服务端（或单人游戏实例）的 `mods/` 目录。
3. 启动即生效——热点函数、宏与 Predicate 会在后台静默编译，零配置开箱即用。

---

## 性能亮点

以下 `v0.5.1` 数据均在真实无头 Fabric 专用服务端（插电满频、严格串行无干扰）测得，并通过记分板、实体与成就的比特级一致性校验。

### 真实多人 RPG / CTM 地图与优化全家桶叠加实测（`v0.5.1`，`async-profiler`）

| 场景 | 地图规模 | 整服 MSPT *（基线 → MCF-JIT）* | **纯数据包部分 CPU** *（占比 → 加速）* |
|---|---|---:|---:|
| **Across The Time II**（`1.21.11`，2 人） | 40,205 函数、3,502 成就、827 谓词 | 11.81 → **7.85 ms**（**-33.5%**，P50 -35.1%） | 占 64.0% → **2.10×** *（-52.4%，选择器 4.01×）* |
| **Ascension: Aftertide**（`1.21.8`，单人） | 1,580 函数、215 宏、54 谓词 | 6.68 → **4.37 ms**（**-34.7%**，P99 -39.8%） | 占 78.6% → **1.58×** *（-36.7%，`ctimer` 1.83×）* |
| **Apiary CTM**（`1.21.11`，4 人） | 24 个数据包、662 函数、114 成就 | 7.70 → **7.47 ms** *（-2.9%，空闲 -11.2%）* | 占 22.1% → **1.28×** *（-22.0%，`ctimer` 1.63×）* |
| **Apiary CTM + 全家桶**（`1.21.11`，4 人） | 叠加 `Lithium + Moonrise + FerriteCore + Krypton` | 7.10 → **6.25 ms**（再降 **-11.9%** / 较原版 **-18.8%**） | 占 30.6% → **1.47×** *（-32.0%，Moonrise `@e` -92.6%）* |

> **为什么同时展示“整服 MSPT”和“纯数据包部分 CPU”？** 真实 RPG/CTM 地图中 21%–78% 的主线程时间花在实体 AI、区块与网络发包等非数据包逻辑上（阿姆达尔定律）。“纯数据包部分”通过 `async-profiler` `1000 Hz` `Server thread` wall-runnable 调用栈互斥归因得出；需注意其内部仍包含 `/setblock`、`/summon`、`/clear`、`/particle` 等叶命令触发的不可消除原版世界副作用。

### 核心数据包与成就负载（`MC 1.21.11`，`v0.5.1`，100% 比特级一致）

| 测试负载 | 负载特征 | 原版 | **MCF-JIT + Turbo** | 实测提速 |
|---|---|---:|---:|---:|
| **Pool & Billiards** | 6,108 行记分板神经网络每 Tick 执行 8 次 *（中位数）* | 12.05 ms | **0.53 ms** | **22.7×** |
| **Stellarity** | 36 套光之女皇 Animated Java 实时骨骼宏 *（中位数）* | 11.42 ms | **0.58 ms** | **19.7×** |
| **Guns++** | 60× 256 路分数分发 + 40× 30 步弹道模拟 *（中位数）* | 11.06 ms | **0.78 ms** | **14.2×** |
| **Microbench** | 30× 200 步射线 + 180× 动态宏 + 计分板循环 *（中位数）* | 10.20 ms | **1.23 ms** | **8.3×** |
| **Bookshelf Suite** | 100× 数学/向量宏 + 24× `bs.raycast:run` *（中位数）* | 6.66 ms | **1.34 ms** | **5.0×** |
| **6 个未见热门盲测包** | 严格防过拟合盲测（*DnT*、*Doors*、*SkyVoid*、*Titans* 等） | `1.00×` | — | **4.29× 几何均值** *（6/6 精确）* |
| **BACAP 成就包** *（v0.3 参考）* | 1,288 成就 — `LOCATION` / `INVENTORY_CHANGED`（每千次） | 563.3 / 278.5 ms | **7.04 / 7.62 ms** | **80.1× / 36.5×** |

- **跨版本与同服竞品对比**：在 **MC `26.3`**（JDK 25，`v0.5.1`）上，5 大真实包均值达 **`9.98×`** / 稳态 **`12.02×`**（同服 **Bellows `1.1.3`** `1.24×`、独立 Turbo `1.04×`）；在 **MC `1.20.1`**（JDK 17，`legacy` 分支 `v0.3.0-alpha.1`）上，综合套件达 **`7.69×`**，真实 6 包多人服数据包+成就 CPU 降 **`-35%`**（**Radon `0.6.13`** 仅 `1.02×`）。
- **堆分配骤降**：在仓库自带的可复现评测套件（`evaluation/datapack/`，`v0.5.1`）中，服务端主线程每 Tick 堆分配在 `1.21.11` 上降低 **134.5×**、在 `26.4.1` 上降低 **133.1×**（10/10 比特级一致；`INVENTORY_CHANGED` **172.9× / 175.5×**）。

→ **查看全版本完整跑分、同服竞品对比与 Profiler 细项：[docs/BENCHMARKS.md](docs/BENCHMARKS.md)**

---

## 兼容性与安全性

- **零 `@Overwrite` / `@Redirect` Mixin**：实测与 **`Lithium 0.21.4` + `Moonrise 0.9.0-beta.4` + `FerriteCore 8.2.0` + `Krypton 0.2.10`** 零冲突共存，高强度跨区块实机游玩后 **23/23 实体索引 0 漂移**，且在全家桶基础上再降 **-11.9% MSPT**（较原版 **-18.8%**，呈 **1.75× 超线性协同**，将 Moonrise 下无索引 `@e` 扫描压低 **-92.6%**）。
- **`/reload` 与关服零泄漏**：编译产物采用可卸载 JVM `HiddenClass` + `SwitchPoint`；在 `/reload`、世界卸载和关服时，旧字节码、实体索引、NBT 过滤缓存与执行态对象池均会确定性释放，不撑爆 Metaspace。
- **后台异步编译不卡服**：超长函数与 Tier-4 宏在独立后台线程编译，就绪前无缝走原版执行，避免重载瞬时掉帧。
- **模组命令透明兜底**：遇到暂未原生编译或第三方模组自定义命令时，自动回退至缓存的 Brigadier 分发路径，确保语义完全一致。
- **生产产物纯净门禁**：每次 CI 均自动校验 5 个共享核心零 `net.minecraft.*` 依赖、独立 `datapack-turbo` JAR 零 JIT 类、且任何测试夹具与压测 Harness 均不会打入生产 JAR。

---

## 游戏内命令

两个模组均提供实时统计、运行期自检与热开关（需 OP 权限）：

```mcfunction
# MCF-JIT
/mcfjit status                          # 查看引擎状态、已编译/排队数量及命中回退统计
/mcfjit stats                           # 查看热点编译函数排行与 Tier-4 宏统计
/mcfjit enable | disable                # 无需重启即可实时开关 JIT
/mcfjit audit                           # 在游戏内执行 JIT 运行时一致性与完整性自检

# Datapack Turbo
/dpturbo status                         # 查看各子系统状态、追踪实体数与成就索引覆盖率
/dpturbo stats                          # 查看选择器命中率、成就跳过率与 NBT 过滤节省统计
/dpturbo reset_stats                    # 清零统计计数器
/dpturbo enable | disable               # 实时总开关
/dpturbo entity|advancement|nbt on|off  # 独立开关实体索引 / 成就索引 / 按需 NBT
/dpturbo audit [quick]                  # 在游戏内校验实时实体索引与按需 NBT 与原版的一致性
```

---

## 工作原理

```
.mcfunction / 宏 / Predicate JSON
        │
        ▼
  Orthogonal IR v2 与统一前端   ──  零 MC / 零 ASM 的 Brigadier/Packrat 前端 + 10 原语 IR + Layer-2 CFG/SSA
        │
        ▼
  JVM 字节码 JIT 与运行时       ──  可卸载 HiddenClass、Tier-4 解析+IR 单类融合、Shadow Spill、ScoreSlotTable
        │
        ▼
  Fabric 与 Datapack Turbo 适配 ──  零 @Overwrite Mixin、实体/成就二级索引、全版本通用按需实体 NBT 序列化
```

全部 8 个活跃目标版本（JDK 21 `1.20.4`、`1.21.1`–`1.21.11` 与 JDK 25 `26.1.2`–`26.4.1`）共享同一套零 `net.minecraft.*` 依赖的 Java 21 核心。

→ **查看完整系统架构图、模块划分与版本矩阵：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**

---

## 验证你的数据包与从源码构建

<details>
<summary><strong>一条命令将任意数据包与纯原版做比特级对比</strong></summary>

你可以直接对**任意** `.zip` 或目录数据包（支持加载现有存档及录制的/随机生成的玩家操作轨迹）跑真实 Mixin 无头服务端差分校验：

```bash
# 对任意数据包执行原版 vs MCF-JIT 比特级一致性验证（支持双原版 RNG 自动屏蔽）
./scripts/verify-datapack.sh 1.21.11 /path/to/datapack.zip --ticks 100 --auto-mask-rng --require-jit

# 运行仓库自带的真 Mixin 端到端一致性套件（开启 -Dmcfjit.verify=true 严格校验）
./scripts/run-conformance.sh 1.21.11
./scripts/run-conformance.sh 26.4.1

# 运行可复现三组消融评测（Vanilla vs Turbo vs MCF-JIT+Turbo）并对比基线
./scripts/run-eval.sh 1.21.11 --compare-baseline evaluation/baselines/1.21.11.json
./scripts/run-eval.sh 26.4.1 --compare-baseline evaluation/baselines/26.4.1.json
```

</details>

<details>
<summary><strong>从源码构建</strong></summary>

#### MC `1.20.4` / `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11`（Gradle 8 + JDK 21）

```bash
# 运行全部 5 个共享核心 + 5 个 MC 1.20.4/1.21.x 版本的全量 JUnit 5 单测
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# 构建全部 10 个生产环境 Fabric JAR
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

#### MC `26.1.2` / `26.3` / `26.4.1`（`mc26/` Gradle 9 + JDK 25）

```bash
cd mc26
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

MC `1.20.1`（JDK 17）请检出 [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) 分支。产物 JAR 路径见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#automated-verification--building-from-source)。

</details>

---

## 开源协议

基于 [MIT License](LICENSE) 开源。欢迎提交 Issue（附带最小复现数据包更佳）与 Pull Request！
