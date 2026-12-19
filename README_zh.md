# MCF-JIT & Datapack Turbo

> [English](README.md) | **简体中文**

面向 **Minecraft `1.20.1`、`1.21.1`、`1.21.4`、`1.21.8`、`1.21.11`（Fabric / Java 17 & Java 21）** 的高性能、比特级语义等价数据包运行时优化套件，采用清晰解耦的双层架构：

1. **Datapack Turbo**（`datapack-turbo-<mc>`，**纯机制、零 JIT、可独立安装**）：`tag`/`type` 实体二级索引 + 原版 `EntitySelector` 加速、Advancement Trigger 倒排索引与缓存、以及全版本通用按需实体 NBT 序列化——**`< 1.21.6`（`1.20.1` / `1.21.1` / `1.21.4`）采用 `FilteringCompoundTag`**，**`>= 1.21.6`（`1.21.8` / `1.21.11`）采用 `FilteringValueOutput`**（均无需针对特定生物硬编码）。
2. **MCF-JIT**（`mcf-jit-fabric-<mc>`，通过 Fabric JiJ 内嵌同版本 `datapack-turbo`）：版本无关的 **Orthogonal IR v2（10 正交原语）→ Java 17 JVM 字节码（`Opcodes.V17`，major 61）JIT 编译器**，同时覆盖 `.mcfunction` 与 Predicate（JSON + 内联 SNBT），支持可卸载 `HiddenClass`、超大函数后台异步 Tier-1 编译、**`OpRegistry.ANNOTATED_OPAQUE_CMD`** 零漂移命令分发，且全 5 个 MC 版本 **零 `@Overwrite` Mixin**。

---

## 支持的 Minecraft 版本

| Minecraft 版本 | Java 运行环境 | 构建架构 | 按需实体 NBT 引擎 | 独立零 JIT JAR | 完整 JIT + Turbo JAR (JiJ) |
|---|:---:|---|---|---|---|
| **`1.20.1`** | **Java 17+** | 独立 Java 17 模块（`:datapack-turbo-1.20.1`, `:fabric-1.20.1`） | `FilteringCompoundTag` | `datapack-turbo-1.20.1-*.jar` | `mcf-jit-fabric-1.20.1-*.jar` |
| **`1.21.1`** *(>=1.21 <=1.21.1)* | **Java 21+** | Stonecutter `0.7.11` 共享源码树（`:datapack-turbo`, `:fabric`） | `FilteringCompoundTag` | `datapack-turbo-1.21.1-*.jar` | `mcf-jit-fabric-1.21.1-*.jar` |
| **`1.21.4`** | **Java 21+** | Stonecutter `0.7.11` 共享源码树（`:datapack-turbo`, `:fabric`） | `FilteringCompoundTag` | `datapack-turbo-1.21.4-*.jar` | `mcf-jit-fabric-1.21.4-*.jar` |
| **`1.21.8`** | **Java 21+** | Stonecutter `0.7.11` 共享源码树（`:datapack-turbo`, `:fabric`） | `FilteringValueOutput` | `datapack-turbo-1.21.8-*.jar` | `mcf-jit-fabric-1.21.8-*.jar` |
| **`1.21.11`** | **Java 21+** | Stonecutter `0.7.11` 共享源码树（`:datapack-turbo`, `:fabric`） | `FilteringValueOutput` | `datapack-turbo-1.21.11-*.jar` | `mcf-jit-fabric-1.21.11-*.jar` |

---

## 核心亮点

- **5 大 MC 版本统一核心与零漂移架构**：
  - `:mcf-ir` 与 `:mcf-jit-codegen` 编译为 **Java 17 字节码（`Opcodes.V17`, major 61）** 且 **零 `net.minecraft.*` 依赖**，同一套编译器核心无缝驱动 `1.20.1`（JDK 17）至 `1.21.11`（JDK 21）。
  - **`Stonecutter 0.7.11`** 让 `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11` 四个目标共享 **`>= 95%`** 代码。
  - **`OpRegistry.ANNOTATED_OPAQUE_CMD` 零漂移设计**：将**编译期精确效应标注**（消除伪屏障、`callbackCapable` 回调安全性、`spawnType` 实体类型别名消歧、16³ 区块段缓存精确失效）与**热路径直连执行**解耦——高频热原语（`scoreboard`、`execute` 查询与控制流、`data`、`tp`/`rotate`、`tag`、`function`/`return`/宏、`predicate`、`random`、`time query`、单槽 `item replace entity`、`VisualAudio`）保持原生高速直连，其余 ~18 个中低频原版命令通过缓存的 Brigadier 分发器执行，彻底杜绝跨版本手写语义漂移。
  - **全版本通用按需实体 NBT 序列化**：`>= 1.21.6` 使用 `FilteringValueOutput`，`< 1.21.6` 使用 `FilteringCompoundTag`（含 `toPlainCompoundTag()` 还原真 `CompoundTag.class` 以满足 `NbtUtils.compareNbt` 严格类型匹配，并辅以基类惰性序列化守卫 Mixin）。
- **多版本真实服务端实测加速（100% 比特级一致）**：
  - **MC `1.21.11`（JDK 21）**：5 活跃真实负载几何均值 **`9.98×`**（`stellarity_aj` 36 套 Animated Java 模型 **`26.94×`**、`mcfjit_microbench` **`10.06×`**、`pool_nn` 6,108 行记分板神经网络 **`9.55×`**）；6 个防刷榜未见 Holdout 包几何均值 **`3.45×`**；BACAP 成就 `LOCATION` **`80.07×`**、Vanilla Refresh `RECIPE_CRAFTED` **`252.03×`**。
  - **MC `1.21.4`（JDK 21）**：同服正面对比 **`pool_nn` `8.51×`**（`8.08 ms → 0.95 ms`），同版本竞品 `mcfc 0.3.2-a2` 为 **`0.60×`**（`10.93 ms`）、`clang-mc/Mercury` 直接崩溃（`ClassFormatError`）；`mcfjit_microbench` **`9.45×`**；**BACAP 1.18.1** `LOCATION` **`69.57×`**、`INVENTORY_CHANGED` **`16.45×`**（`490/490`, `0/0`）。
  - **MC `1.21.1`（JDK 21）**：`mcfjit_microbench` **`10.44×`**（`9.08 ms → 0.87 ms`）、`INVENTORY_CHANGED` **`75.86×`**、`LOCATION` **`11.66×`**，`FilteringCompoundTag` 12/12 活体实体 NBT 零误差。
  - **MC `1.20.1`（OpenJDK 17）**：综合套件 `run_all` **`7.55×`**（`58.91 ms → 7.80 ms`，其中 `switch256` **`18.38×`**、`raycast` **`10.71×`**、`score_loop` **`8.47×`**），`/dpturbo bench_adv 2000` **`14.41×`**（`skip=99.9%`, `missing=0, extra=0`），**13/13 校验和比特级一致**。
- **零冲突兼容与自动化验证**：
  - 全部 10 个生产 JAR **零 `@Overwrite` Mixin**，实测与 **`Lithium 0.21.4` + `Moonrise 0.9.0-beta.4`** 零冲突叠加。
  - **311 / 311 JUnit 5 单测全绿**（涵盖全 12 模块 / 5 个 MC 版本；含 **JDK 17 原生运行 111 / 111 全绿**、全版本 `OpRegistry` 反射 ABI 完备性校验），以及 72 个真实 Modrinth 数据包 **36,745 / 36,745** 非动态函数与 **1,793 / 1,793** Predicate 通过 OW2 ASM `CheckClassAdapter`。

---

## 模块划分

| 模块 | 字节码 / MC 依赖 | 职责 |
|---|---|---|
| `:mcf-ir` | Java 17（零 MC 依赖） | `.mcfunction` / `pack.mcmeta` Overlays / Predicate（JSON & SNBT）解析，10 原语正交 IR v2，声明式 `OpRegistry`（含 `ANNOTATED_OPAQUE_CMD`），效应/别名分析，通用优化 Pass（`Mem2Reg+DSE`/`LICM`/`RedundantFenceElim`/`SwitchFormation`/`TailRecToLoop`） |
| `:mcf-jit-codegen` | Java 17 + ASM（零 MC 依赖） | 可卸载 `HiddenClass` Java 17 字节码生成、`INVOKEDYNAMIC` + `MutableCallSite` + `SwitchPoint` `/reload` 失效、`<5.5 KB` 自动分层方法分块、大函数后台异步 Tier-1 编译 |
| `:datapack-turbo-1.20.1` | Java 17 / MC `1.20.1` | **独立零 JIT 纯机制 Mod**（`datapack_turbo`）：实体二级索引、成就触发倒排索引、`FilteringCompoundTag` 通用按需 NBT 序列化 |
| `:fabric-1.20.1` | Java 17 / MC `1.20.1` | **MCF-JIT 主 Mod**（`mcf_jit`）：MC `1.20.1` 薄运行时桥接与懒加载分层编译，通过 JiJ 内嵌 `:mcf-ir`、`:mcf-jit-codegen` 与 `:datapack-turbo-1.20.1` |
| `:datapack-turbo` *(Stonecutter)* | Java 21 / MC `1.21.1` / `.4` / `.8` / `.11` | **独立零 JIT 纯机制 Mod**（`datapack_turbo`）：单一共享源码树构建 4 个 `1.21.x` JAR（`<1.21.6` 用 `FilteringCompoundTag`，`>=1.21.6` 用 `FilteringValueOutput`） |
| `:fabric` *(Stonecutter)* | Java 21 / MC `1.21.1` / `.4` / `.8` / `.11` | **MCF-JIT 主 Mod**（`mcf_jit`）：单一共享源码树构建 4 个 `1.21.x` JAR，各自通过 JiJ 内嵌对应版本 `datapack-turbo` |

---

## 安装方式与管理命令

按服务端 Minecraft 版本选择对应 JAR（需要 **Fabric Loader `>=0.18.0`** [实测 `0.20.1`]、**Fabric API**，以及 `1.20.1` 用 **Java 17+** / `1.21.x` 用 **Java 21+**）：

- **完整体验（推荐）**：只需放 **`mcf-jit-fabric-<mc>-*.jar`** 到 `mods/`（已通过 JiJ 自动内嵌同版本 `datapack-turbo`）。
- **只需要零 JIT 纯机制优化**：只放 **`datapack-turbo-<mc>-*.jar`** 到 `mods/`。

内置命令：
- **MCF-JIT**：`/mcfjit status`、`/mcfjit stats`、`/mcfjit enable`、`/mcfjit disable`
- **Datapack Turbo**：`/dpturbo status`、`/dpturbo stats`、`/dpturbo reset_stats`、`/dpturbo enable|disable`、`/dpturbo entity on|off`、`/dpturbo advancement on|off`、`/dpturbo nbt on|off`

---

## 真实服务端性能实测

### 1. 多版本实测总览（`1.20.1` [JDK 17]、`1.21.1`、`1.21.4`、`1.21.11` [JDK 21]）

| MC 版本 (JDK) | 测试负载 | Vanilla | **MCF-JIT + Turbo** | **加速比** | 校验 / 对比 |
|---|---|---:|---:|---:|---|
| **`1.20.1`** *(JDK 17)* | `bench120:run_all` *(5 综合负载)* | 58.91 ms | **7.80 ms** | **7.55×** | BIT-EXACT（`13/13` 校验一致；`switch256` **18.38×**、`raycast` **10.71×**、`score_loop` **8.47×**） |
| **`1.20.1`** *(JDK 17)* | `/dpturbo bench_adv 2000` *(2,574 监听器)* | 129.25 ms | **8.97 ms** | **14.41×** | BIT-EXACT（`63/63`，`missing=0, extra=0`，跳过率 `99.9%`） |
| **`1.21.1`** *(JDK 21)* | `mcfjit_microbench` *(射线+宏+循环)* | 9.08 ms | **0.87 ms** | **10.44×** | BIT-EXACT（`FilteringCompoundTag` 12/12 一致；`INVENTORY_CHANGED` **75.86×**） |
| **`1.21.4`** *(JDK 21)* | `mcfjit_microbench` *(射线+宏+循环)* | 9.17 ms | **0.97 ms** | **9.45×** | BIT-EXACT（同版 `mcfc` 1.54×、`Mercury` 0.42× 算错） |
| **`1.21.4`** *(JDK 21)* | **`pool_nn`** *(6,108 行记分板 NN ×8/t)* | 8.08 ms | **0.95 ms** | **8.51×** | **同服直接对比：`mcfc` 仅 `0.60×`（10.93 ms），`Mercury` 崩溃（`ClassFormatError`）** |
| **`1.21.4`** *(JDK 21)* | **BACAP 1.18.1** `LOCATION` / `INVENTORY_CHANGED` | 524.11 / 187.47 ms | **7.53 / 11.40 ms** | **69.57× / 16.45×** | BIT-EXACT（`490/490`，`missing=0, extra=0`） |
| **`1.21.11`** *(JDK 21)* | 5 核心活跃负载几何均值 | `1.00×` | — | **9.98×** | BIT-EXACT（`stellarity_aj` **26.94×**、`mcfjit_microbench` **10.06×**、`pool_nn` **9.55×**） |

### 2. MC `1.21.11` 6 核心负载（5 Trials，确定性 `/tick freeze` + `/tick sprint`）

| Workload | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **加速比** | 预热 P99 | 校验 |
|---|---:|---:|---:|---:|:---:|
| **`stellarity_aj`** *(36 套 AJ 宏骨骼模型)* | 11.04 ms | **0.41 ms** | **26.94×** | 1.5 ms | BIT-EXACT |
| **`mcfjit_microbench`** *(射线+宏+循环)* | 9.13 ms | **0.91 ms** | **10.06×** | 2.4 ms | BIT-EXACT |
| **`pool_nn`** *(6,108 行记分板 NN ×8/t)* | 9.99 ms | **1.05 ms** | **9.55×** | 4.2 ms | BIT-EXACT |
| **`guns_plus_plus`** *(256 路分支 + 弹道)* | 10.30 ms | **1.30 ms** | **7.92×** | 3.3 ms | BIT-EXACT |
| **`bookshelf_suite`** *(45.9k 宏调用 + 射线)* | 6.57 ms | **1.36 ms** | **4.84×** | 7.4 ms | BIT-EXACT |
| **`bacap_reload_idle`** *(5,234 冷函数空载)* | 0.10 ms | **0.07 ms** | **1.40×** | 4.7 ms | BIT-EXACT |
| **5 活跃负载几何均值** | `1.00×` | — | **9.98×** | — | **6/6** |

### 3. MC `1.21.11` 6 个未见 Holdout 盲测包（3 Trials × 300t）

| 未见数据包 | Vanilla 1.21.11 | **MCF-JIT (IR v2)** | **加速比** | 预热 P99 | `Can't keep up!` | 校验 |
|---|---:|---:|---:|---:|---:|:---:|
| **`dungeons_taverns`** (#3, 2,280 万下载) | 3.22 ms | **0.59 ms** | **5.46×** | 5.5 ms | 0 | BIT-EXACT |
| **`shingeki_titans`** (#132, 10,975 函数) | 4.81 ms | **0.89 ms** | **5.42×** | 20.6 ms | 1 | BIT-EXACT |
| **`animated_doors`** (#121, 2,197 行 3D 扫描) | 2.86 ms | **0.62 ms** | **4.61×** | 8.6 ms | **0** | BIT-EXACT |
| **`sky_void_scan`** (#177, 2,662 行 3D 扫描) | 3.46 ms | **0.98 ms** | **3.52×** | 16.3 ms | 0 | BIT-EXACT |
| **`tool_trims`** (#84, 36 槽 `if items`) | 0.85 ms | **0.39 ms** | **2.15×** | 2.9 ms | 0 | BIT-EXACT |
| **`more_mobs`** (#143, 混合逻辑) | 3.95 ms | **2.40 ms** | **1.64×** | 16.9 ms | 0 | BIT-EXACT |
| **6 未见包几何均值** | `1.00×` | — | **3.45×** | — | — | **6/6** |

### 4. 竞品归一化对比（按 `同版本 Vanilla / Mod` 归一化）

| Workload | **MCF-JIT IR v2** (`1.21.11`) | **MCF-JIT IR v2** (`1.21.4`) | **Bellows 1.1.3** (`26.3`) | **Lithium + Moonrise** (`1.21.11`) | **mcfc 0.3.2-a2** (`1.21.4`) | **clang-mc/Mercury** (`1.21.4`) |
|---|---:|---:|---:|---:|---:|---|
| `stellarity_aj` | **26.94×** | — | 2.40× | 0.78× | N/A | N/A |
| `mcfjit_microbench` | **10.06×** | **9.45×** | 1.01× | 0.99× | 1.54× | 0.42× *(算错)* |
| `pool_nn` | **9.55×** | **8.51×** | 1.01× | 1.03× | 0.60× | 崩溃 (`ClassFormatError`) |
| `guns_plus_plus` | **7.92×** | — | 1.31× | 0.97× | 0.92× | 0.98× *(2,052 错)* |
| `bookshelf_suite` | **4.84×** | — | 0.93× | 0.97× | 0.58× | 无效 *(0 命中)* |
| **5 活跃均值** | **9.98×** | — | 1.24× | 0.95× | — | 不可用 |

---

## 从源码构建

Gradle + Fabric Loom `1.13.6` 需要 **JDK 21** 运行（核心模块与 MC `1.20.1` 模块自动以 `--release 17` 输出 Java 17 字节码）；如需在原生 **JDK 17** 运行时验证核心与 `1.20.1` 单测，可同时安装 JDK 17 并传入 `-PtestJavaVersion=17`：

```bash
# 运行全部 5 个 MC 版本（12 模块）共 311 个 JUnit 5 单测
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test chiseledTest

# 可选：在原生 JDK 17 JVM 上运行核心与 MC 1.20.1 单测（111 个测试）
./gradlew :mcf-ir:test :mcf-jit-codegen:test :datapack-turbo-1.20.1:test :fabric-1.20.1:test -PtestJavaVersion=17

# 构建全部 10 个重映射后的 Fabric 生产 JAR（5 独立 Datapack Turbo + 5 完整 MCF-JIT）
./gradlew :datapack-turbo-1.20.1:remapJar :fabric-1.20.1:remapJar chiseledRemapJar
```

产出 JAR（共 10 个）：
- **MC `1.20.1`（Java 17）**：`datapack-turbo-1.20.1/build/libs/datapack-turbo-1.20.1-*.jar`、`fabric-1.20.1/build/libs/mcf-jit-fabric-1.20.1-*.jar`
- **MC `1.21.1` / `1.21.4` / `1.21.8` / `1.21.11`（Java 21，Stonecutter）**：`datapack-turbo/versions/<ver>/build/libs/datapack-turbo-<ver>-*.jar`、`fabric/versions/<ver>/build/libs/mcf-jit-fabric-<ver>-*.jar`

---

## 开源协议

[MIT License](LICENSE)
