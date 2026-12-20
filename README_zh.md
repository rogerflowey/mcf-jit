<div align="center">

# MCF-JIT & Datapack Turbo

**让重度 Minecraft 数据包以原生 JVM 速度运行——同时保持 100% 原版比特级行为一致。**

[![CI](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml/badge.svg)](https://github.com/rogerflowey/mcf-jit/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/rogerflowey/mcf-jit?include_prereleases&style=flat&color=2ea043)](https://github.com/rogerflowey/mcf-jit/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20%E2%80%93%2026.4.1-blue?style=flat)](docs/ARCHITECTURE.md#supported-version-matrix--module-breakdown)
[![Fabric](https://img.shields.io/badge/Loader-Fabric-dbd0b4?style=flat)](https://fabricmc.net/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=flat)](LICENSE)

[**快速开始**](#快速开始) · [**性能一览**](#性能一览) · [**版本选择**](#两个模组一套体系) · [**兼容性与安全性**](#兼容性与安全性) · [**完整实测数据**](docs/BENCHMARKS.md) · [**架构文档**](docs/ARCHITECTURE.md) · [**English**](README.md)

</div>

---

## 为什么需要 MCF-JIT？

大型 RPG/CTM 冒险地图、Animated Java 骨骼模型、海量成就包（如 BACAP）以及复杂机制数据包，常常会把服务端 MSPT 拖到惨不忍睹——而 Lithium、Moonrise 等常规性能优化模组并不会触及原版数据包与命令执行层。

**MCF-JIT & Datapack Turbo** 专门填补 Fabric 服务端与单人世界的这块空白：

- **显著的真实提速** — 重度 `.mcfunction` 负载提速 **5×–29×**，成就触发器提速 **10×–250×**；在真实多人 CTM/RPG 冒险地图（*Apiary CTM*、*Across The Time II*、*Ascension: Aftertide*）中整服 MSPT 降低 **16%–32%**。
- **100% 原版行为等价** — 经 40,000+ 真实数据包函数与实机游玩验证，零语义漂移，支持安全 `/reload` 与游戏内一键开关。
- **纯服务端生效** — 只需安装在 Fabric 服务端，原版客户端无需装任何模组即可直连（单人游戏同样适用）。
- **无缝融入现有整合包** — 全活跃 MC 版本 **零 `@Overwrite`、零 `@Redirect` Mixin**，实测与 **Lithium**、**Moonrise** 零冲突叠加。
- **全主流版本覆盖** — `v0.4.x` 主线支持 **MC `1.21.1`、`1.21.4`、`1.21.8`、`1.21.11`**（Java 21+）与 **`26.1.2`、`26.3`、`26.4.1`**（Java 25+）；**MC `1.20.1`**（Java 17）独立维护于 [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1)（`v0.3.0-alpha.1`）。

---

## 两个模组，一套体系

按你的服务器需求自由选择：

| 模组 | 安装 JAR | 核心作用 | 适用场景 |
|---|---|---|---|
| **MCF-JIT** *（推荐）* | `mcf-jit-fabric-<mc>-*.jar` | 运行时将热点 `.mcfunction` 与 Predicate 编译为原生 JVM 字节码，并**自动内嵌同版本 Datapack Turbo**（Jar-in-Jar）。 | 绝大多数服务器、RPG/CTM 地图、Animated Java、重度数据包整合。 |
| **Datapack Turbo** *（独立版）* | `datapack-turbo-<mc>-*.jar` | **零 JIT** 纯数据结构优化：实时实体 `tag`/`type` 二级索引、成就触发倒排索引、通用按需实体 NBT 序列化。 | 追求极简轻量，或仅需纯机制数据结构加速的服务器。 |

> **提示**：无需同时放入两个 JAR —— `mcf-jit-fabric` 已经自动打包了对应版本的 `datapack-turbo`。

---

## 性能一览

所有数据均基于真实无头 Fabric 专用服务端测得，并通过记分板、实体与成就的比特级一致性校验：

| 应用场景 | 测试负载 | 原版 | **MCF-JIT + Turbo** | 实测提升 |
|---|---|---:|---:|---:|
| **Animated Java 骨骼** | *Stellarity* — 36 套光之女皇实时动画骨骼（`1.21.11`） | 11.04 ms | **0.38 ms** | **29.1× 提速** |
| **重度记分板运算** | *Pool & Billiards* — 6,108 行神经网络每 Tick 8 次（`1.21.11`） | 9.99 ms | **1.05 ms** | **9.6× 提速** |
| **射线检测与动态宏** | 射线步进 + 动态宏 + 大循环综合负载（`1.21.11`） | 9.13 ms | **1.03 ms** | **8.9× 提速** |
| **巨型成就数据包** | *BACAP*（1,288 成就）`LOCATION` 触发器（`1.21.11`） | 563.3 ms | **7.04 ms** | **80.1× 提速** |
| **真实 CTM 地图（1.21.8）** | *Ascension: Aftertide* — 1,580 函数、215 宏（`async-profiler`） | 6.13 ms MSPT | **4.29 ms MSPT** | **MSPT -30.0%** *（命令 CPU 1.63×）* |
| **超大型 RPG 地图** | *Across The Time II* — 40,205 函数、3,502 成就（`1.21.11`） | 11.92 ms MSPT | **9.51 ms MSPT** | **MSPT -20.2%** *（空闲 -48%）* |
| **叠加常规优化全家桶** | *Apiary CTM* 叠加 `Lithium + Moonrise + FerriteCore + Krypton` | 7.33 ms *（全家桶）* | **6.04 ms** *（+ MCF-JIT）* | **再降 -17.7% MSPT** *（选择器 -95.2%）* |

在 **MC `26.3`**（OpenJDK 25）上与 **`Bellows 1.1.3`** 同服 4 组消融对比中，`MCF-JIT + Turbo` 5 大包几何均值达 **`8.97×`**（Bellows `1.18×`、独立 Turbo `1.05×`，`stellarity_aj` 上比 Bellows 快 **`8.67×`**）。在 **MC `1.20.1`**（JDK 17）上，综合套件达 **`7.69×`**，真实 6 包多人服数据包+成就 CPU 降 **`-35%`**（Radon `0.6.13` 仅 `1.02×`）。

→ **查看全版本完整跑分、同服竞品对比与 Profiler 细项：[docs/BENCHMARKS.md](docs/BENCHMARKS.md)**

---

## 快速开始

### 1. 运行环境

- **Fabric Loader**（`1.20.1`/`1.21.x` 需 `>=0.18.0`；`26.x` 需 `>=0.19.0`）+ 对应版本 **Fabric API**
- **支持的 Minecraft 与 Java 版本**：
  - **Java 21+**：`1.21.1`、`1.21.4`、`1.21.8`、`1.21.11`
  - **Java 25+**：`26.1.2`、`26.3`、`26.4.1`
  - **Java 17+** *（长期维护分支）*：`1.20.1`，见 [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1)（`v0.3.0-alpha.1`）

### 2. 安装步骤

1. 前往 [**GitHub Releases**](https://github.com/rogerflowey/mcf-jit/releases) 下载对应 MC 版本的 JAR。
2. 将 **`mcf-jit-fabric-<mc>-*.jar`**（或独立版 **`datapack-turbo-<mc>-*.jar`**）放入服务端 `mods/` 目录。
3. 启动服务器即可自动生效——热点函数与 Predicate 会在后台静默编译，零配置开箱即用。

### 3. 游戏内管理命令

两个模组均内置实时状态查看与热开关（需 OP 权限）：

```mcfunction
# MCF-JIT
/mcfjit status              # 查看编译数量与运行状态
/mcfjit stats               # 查看命中率与回退统计
/mcfjit enable | disable    # 无需重启即可实时开关 JIT

# Datapack Turbo
/dpturbo status             # 查看各子系统状态（实体索引、成就、按需 NBT）
/dpturbo stats              # 查看索引跳过率与 NBT 过滤节省统计
/dpturbo enable | disable   # 实时总开关
/dpturbo entity|advancement|nbt on|off   # 独立开关各子模块
```

---

## 兼容性与安全性

- **零 `@Overwrite` / `@Redirect` Mixin & 超线性协同**：实测与 **`Lithium 0.21.4` + `Moonrise 0.9.0-beta.4` + `FerriteCore 8.2.0` + `Krypton 0.2.10`** 零冲突叠加，高强度跨区块实机游玩后 **23/23 实体索引 0 漂移**，且在全家桶基础上再降 **-17.7% MSPT**（相对各自独立收益呈 **1.81× 超线性协同**）。
- **`/reload` 零内存泄漏**：编译产物采用可卸载 JVM `HiddenClass` 配合 `SwitchPoint`，重载数据包后旧字节码可被 GC 完整回收，不撑爆 Metaspace。
- **后台异步编译不卡服**：超长函数在独立后台线程完成编译，就绪前无缝由原版兜底执行，避免重载瞬时卡顿。
- **透明兜底兼容**：遇到非常规或第三方模组自定义命令时，自动透明回退至原版 Brigadier 分发，保证逻辑不出错。

---

## 工作原理

```
.mcfunction / Predicate JSON
        │
        ▼
  Orthogonal IR v2      ──  统一 Brigadier 前端 + 版本无关中间表示（零 MC 依赖）+ Layer-2 SSA/CFG
        │
        ▼
  JVM Bytecode JIT      ──  可卸载 JVM HiddenClass、后台异步分层编译、CFG 自动分块、7 域运行时 ABI
        │
        ▼
  Fabric + Turbo 适配层  ──  实体/成就二级索引 + 全版本通用按需实体 NBT 序列化
```

→ **查看详细架构图、模块划分与完整支持矩阵：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**

<details>
<summary><strong>从源码构建</strong></summary>

#### MC `1.21.x`（Gradle 8 + JDK 21）

```bash
# 运行全部 5 个共享核心 + MC 1.21.1 / .4 / .8 / .11 全套 JUnit 5 单测
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest

# 构建全部 8 个生产环境 Fabric JAR（1.21.1 / .4 / .8 / .11）
./gradlew :datapack-turbo:chiseledRemapJar :fabric:chiseledRemapJar
```

#### MC `26.1.2` / `26.3` / `26.4.1`（`mc26/` Gradle 9 + JDK 25）

```bash
cd mc26
./gradlew :mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :datapack-turbo:chiseledTest :fabric:chiseledTest :datapack-turbo:chiseledJar :fabric:chiseledJar
```

MC `1.20.1`（JDK 17）请检出 [`legacy/mc-1.20.1`](https://github.com/rogerflowey/mcf-jit/tree/legacy/mc-1.20.1) 分支。各版本产出 JAR 路径见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#automated-verification--building-from-source)。

</details>

---

## 开源协议

基于 [MIT License](LICENSE) 开源。欢迎提交 Issue（附带复现数据包更佳）与 Pull Request！
