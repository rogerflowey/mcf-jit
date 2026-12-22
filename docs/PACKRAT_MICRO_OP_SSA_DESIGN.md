# Incremental Packrat × Value-Oriented Micro-Op SSA Architecture & Implementation Roadmap

> **Branch**: `exp/incremental-packrat` (base backup: `backup/packrat-r4` @ `81a4e26`, converged onto `main` @ `626ce64` / `v0.4.0-alpha.5`)  
> **Scope**: `:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`, `:fabric` (MC 1.21.1–1.21.11), `mc26/:fabric` (MC 26.1.2–26.4.1)

---

## 1. Executive Summary & First Principles

Wave R1–R4 established a solid Incremental Packrat + Single-Class Tier-4 Parse+IR Fusion foundation (`BrigadierIncrementalMacroEngine`, `LocalSpanSpec`, `ParameterizedChainBlueprint`, `Tier4FusedMacroFunction`, `FusedMacroPrologueSpec`). However, the boundary between **Phase-1 (Packrat specialization)** and **Phase-2 (Orthogonal IR v2 + ASM codegen)** still carries legacy artifacts from pre-Packrat string-level macro design:

1. **Coarse-grained descriptors & boxed array cliff**: `McfBytecodeCompiler.requiresBoxedMacroArgsArray` degrades an *entire* Wave R4 multi-line function from Unboxed Register Mode into `Object[]` Boxed Mode as soon as *any* instruction touches `TEMPLATE_ACTION_CMD`, `MacroEntity`, `MacroHolder`, `NbtValueExpr.MacroParam`, or `Callee.ParamMacro` (with `macroDesc`).
2. **Closed `OpDesc.ArgKind`**: `OpDesc` only accepts compile-time `CONST_OBJ` for structured values, forcing dynamic objects to tunnel through hidden `macroArgs[]` side channels instead of ordinary SSA values.
3. **79 `unpackStatic*` sites in `BrigadierToIrLifter`**: Any dynamic `NbtPath`, `EntitySelector`, `ResourceId`, `ScoreHolder`, `objective`, `tag`, `scale`, `IntRange`, `DoubleRange`, or inline `$function foo:bar {x:$(x)}` argument forces fallback to `ParameterizedChainBlueprint`.
4. **Incomplete Packrat algebras**: Only `SNBT`, `Coords`, and monolithic `Scalar` rules are bound; `NbtPath` and `EntitySelector` remain opaque black boxes, preventing static-clause freezing (e.g. `@e[nbt={40 keys}, tag=$(t)]`), alias/effect precision, and prefix CSE.

### Core Architectural Paradigm: Staged Partial Evaluation + Value-Oriented Micro-Op SSA

Rather than wrapping old coarse descriptors with `IrOperand<T>(Const | Dynamic)` + `StaticSkeleton` patches, we adopt a clean first-principles model built directly inside `mcf-jit`'s existing **10 fixed `IrOp`s + declarative `OpRegistry` + Layer-2 CFG/SSA passes (`CfgSccpPass`, `CfgGvnCsePass`, `CfgLicmPass`, `CfgDsePass`)**:

1. **Erase "macro" concepts from Phase-2 IR**: Phase-2 IR only distinguishes `Expr.Const` (compile-time constant) vs SSA `Expr.Load(Local)` / `Expr.MacroArg` (runtime register value). Zero hidden `macroArgs[]` side channels on new micro-ops.
2. **Value-Oriented Micro-Op Decomposition**: Break value resolution, navigation, and construction into tiny first-class SSA micro-ops (`score.resolve_objective`, `nbt.storage_root`, `nbt.get_key`, `nbt.get_index`, `entity.resolve`, `fn.resolve`, `brigadier.exec`), keeping atomic terminal ops only where Vanilla semantics require whole-structure atomicity (complex `NbtPath` mutations with `[]`/`{filter}`/`getOrCreate`, multi-target `scoreboard operation`, `limit+sort` selectors).
3. **Automatic Cross-Line Optimization for Free**: Because micro-ops are ordinary `OpRegistry` entries with declarative `EffectSummary`, existing `CfgGvnCsePass` and `CfgLicmPass` automatically deduplicate dynamic prefixes across lines:
   - `data get storage ns:db players.$(uuid).hp` + `.mp` + `.atk` → **1** `nbt.storage_root` + **1** `nbt.get_key("players")` + **1** `nbt.get_key(%uuid)`, then 3 direct child key reads.
   - Repeated `scoreboard players ... $(obj)` → **1** `score.resolve_objective(%obj)` hoisted/shared across the function.
   - Static `Const` inputs continue to flow into existing `Mem2RegAndDsePass` dummy-score register promotion and `CompiledPath` fast paths with zero regression.
4. **Two-Tier Grammar Strategy (Level-0 Universal + 4 Foundational Algebras)**:
   - **Level-0 (Long tail & 100% Mod Compatibility)**: Keep `OpaqueArgumentRule` + `LocalSpanSpec` + 1-entry `LocalHoleCache` + `HoleValueAdapter` (with mutable-tag copy guard) so *any* Vanilla or modded `ArgumentType` feeds native IR or `brigadier.exec` with zero double-parsing.
   - **Level-1 (4 Foundational Algebras)**:
     1. **Coords & Composable Scalars** (existing `CoordsPackratGrammar`, refactored composable `ScalarPackratGrammars`: `resourceId`, `scoreRange`, `doubleRange`, `swizzle`).
     2. **SNBT** (existing `SnbtPackratGrammar` completed with dynamic compound keys, typed arrays `[I;]/[B;]/[L;]`, and quoted-string interpolation).
     3. **`NbtPathPackratGrammar`** (~150 lines, reusing `SnbtPackratGrammar` for `{filter}` predicates) + `Node[]` splicing onto Mojang's `NbtPathArgument.NbtPath`.
     4. **Hybrid `EntitySelectorPackratGrammar`** (~80-line shell + ~8 hot options in Packrat + `OpaqueSelectorOptionRule` delegating cold/modded options directly to Mojang's `EntitySelectorOptions`).

### Strict Invariants (Non-Negotiable)
- **Zero `net.minecraft.*` imports** in `:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`.
- **10 fixed `IrOp`s** in `IrOp.java` — all new semantics live in `OpRegistry` + `OpDesc`.
- **Zero `@Overwrite` / `@Redirect` Mixins** across `:fabric` (1.21.1–1.21.11) and `mc26/:fabric` (26.1.2–26.4.1).
- **100% Bit-Exact Vanilla Parity & Fail-Closed Soundness**: atomic whole-function macro failure semantics, exact permission checks, safe `/reload` via non-`STRONG` unloadable HiddenClasses, exact MC 1.21 ↔ MC 26 parity.

---

## 2. Detailed Layer Design

### Layer A — Phase-1 Packrat, Mode-1 Guards & `HoleValueAdapter`

#### A.1 `HoleValueAdapter` & Safe `LocalHoleCache`
Currently, `FusedMacroRuntimeHelper.extractLocalSpanHole` caches parsed Brigadier objects in `LocalSpanSpec.LocalHoleCache` (1-entry cache keyed on raw variable strings).
- Add an optional `HoleValueAdapter` (or `safeCachedArgValue` copy guard) on `LocalHoleCache` hits so mutable Brigadier/MC payloads (notably `CompoundTag`, `ListTag`, `ByteArrayTag`, `IntArrayTag`, `LongArrayTag` — any mutable `Tag`) are defensively copied on cache hit before handing to mutating ops, while immutable values (`Identifier`, `EntitySelector`, `NbtPath`, `MinMaxBounds`, `ScoreRange`, `String`, boxed primitives) return directly with zero allocation.
- Allow Level-0 `PARSED_VALUE` holes to flow directly into native IR micro-ops (retiring `ENTITY_TARGET_TEXT` / `SCORE_HOLDER_TEXT` double-parse glue wherever the already-parsed Brigadier object can be consumed directly).

#### A.2 Eliminating Mode-1 (`zeroStringifySafe = false`) Drops
- **`EarlierUsableArgGuard`**: When an earlier sibling argument fails to parse (e.g., `tp $(x) $(y) $(z)` where an entity argument precedes a coordinate argument), attach a `LocalSpanSpec` covering the minimal span instead of forcing whole-line expansion (`zeroStringifySafe = false`).
- **`DynamicIgnoredNodeGuard`**: Likewise scope to `LocalSpanSpec` when anchored.
- **Mid-variable cursor stabilization (Phase 4 optional stretch)**: Support `ExactStringGuard` when a split occurs inside a variable value (e.g. `$execute $(cond) run ...`), while staying strictly fail-closed on unanchored ambiguity.

#### A.3 Grammar Completeness (4 Foundational Algebras)
1. **Composable `ScalarPackratGrammars`**:
   - Refactor `resourceIdRule` into composable `WrappedTerm`s: `[#] [namespace ':'] path` so `myns:$(name)` freezes `myns:` and only extracts `$(name)`.
   - Refactor `scoreRangeRule` and add `doubleRangeRule` into composable `WrappedTerm`s: `[min] ['..' [max]]` so `$(lo)..100` or `0..$(hi)` freezes the static bound and extracts only the dynamic bound as an unboxed `INT`/`DOUBLE` hole.
   - Bind `FunctionArgument`, `DimensionArgument`, `ResourceArgument`, `ResourceOrTagArgument`, `RangeArgument.Floats` in `McPackratArgumentBindings` (both `:fabric` and `mc26/:fabric`).
2. **SNBT Completion (`SnbtPackratGrammar` + `SpineStageExtractor`)**:
   - Dynamic compound keys: `{$(k): 1, staticKey: 2}` → decompose into static skeleton + dynamic key/value patch pairs.
   - Typed arrays: `[I; $(a), 2, $(b)]`, `[B; ...]`, `[L; ...]` → first-class `SNBT_TYPED_ARRAY` Packrat rule with per-element memoization and partial lifting (removing `containsUnsupportedTypedArray` full-reparse fallback for standard cases).
   - Quoted-string interpolation: `{"msg": "hello $(name)!"}` → localized string concatenation hole without re-parsing sibling SNBT keys.
3. **`NbtPathPackratGrammar` (~150 lines)**:
   - Composable segments:
     - `RootFilter`: `{snbt_compound}` (reuses `SnbtPackratGrammar.compoundRule()`)
     - `FieldKey`: unquoted identifier OR quoted string (`"..."` / `'...'`)
     - `MatchObj`: `FieldKey {snbt_compound}` (reuses `SnbtPackratGrammar`)
     - `Index`: `[int]`
     - `AllElements`: `[]`
     - `MatchElem`: `[{snbt_compound}]` (reuses `SnbtPackratGrammar`)
   - Outputs a version-independent `ParsedNbtPath` AST (segment list).
   - In `:fabric` / `mc26/:fabric`, compiles static segments into Mojang `NbtPathArgument.Node` instances once, and for dynamic complex paths splices pre-built static `Node`s + dynamic `Node`s into `new NbtPath(original, nodes, nodeToOriginalPos)` (verified public constructor on MC 1.21.x & 26.x) or lowers simple key/index chains directly into Phase-2 NBT Micro-Ops!
4. **Hybrid `EntitySelectorPackratGrammar`**:
   - ~80-line shell: `@(p|r|a|e|s|n)` + optional `[` comma-separated `Option`s `]` (plus plain player name / UUID fallback).
   - ~8 hot options parsed natively in Packrat: `type`, `tag`, `distance`, `limit`, `sort`, `name`, `nbt` (reuses `SnbtPackratGrammar`), `scores` (reuses `ScalarPackratGrammars.scoreRange`), `x`/`y`/`z`/`dx`/`dy`/`dz`.
   - **Cold / Modded Options (`OpaqueSelectorOptionRule`)**: Any unrecognized or low-frequency option (`advancements`, `predicate`, `gamemode`, `team`, `level`, `x_rotation`, `y_rotation`, modded `EntitySelectorOptions`) delegates strictly to Mojang's `EntitySelectorOptions` via `ScopedBrigadierReader` tracking exact `examinedLength`.
   - Emits `StaticSelectorHints` (known positive `type`, static `tag`s, `isSelfOnly`, `hasLimit`, `sortKind`, `hasPureFilters`, `hasRngPredicate`) directly into `OperandEffectDeriver` and `EffectAnalyzer`.

---

### Layer B — Phase-2 Value-Oriented Micro-Op SSA (`:mcf-ir`)

#### B.1 General SSA `OpDesc.ArgKind.OBJECT`
In `OpDesc.java`:
- Add `ArgKind.OBJECT` alongside `CONST_OBJ`:
  - `CONST_OBJ`: compile-time constant embedded via `ConstantDynamic` (`Ljava/lang/Object;`).
  - `OBJECT`: ANY runtime SSA `Expr` of reference type (`Expr.Load(Local)`, `Expr.MacroArg`, `Expr.Query`, `Expr.Const`, etc.) emitted onto the operand stack as `Ljava/lang/Object;`.
  - Also add `ArgKind.NBT` (or map `ValueType.NBT` cleanly through `RuntimeAbiSpec.nbtDesc()` / `OBJECT` — using `OBJECT` keeps core ABI descriptor uniform and avoids cast mismatches when `Tag` / `CompoundTag` / `NbtValue` crosses bridges; we'll verify exact descriptor alignment in `RuntimeBridgeContract`).

#### B.2 Explicit-Arg `brigadier.exec` (Retiring Whole-Function Boxing Cliff)
Add `OpRegistry.BRIGADIER_EXEC` (or upgrade `TEMPLATE_ACTION_CMD` / add `BRIGADIER_EXEC_0..N` or `Object[]`-scoped call):
- Instead of requiring the *entire function* to allocate and maintain a `boxedHoleArray` because one line uses `ParameterizedChainBlueprint`, `McfBytecodeCompiler` can:
  - Keep ALL unboxed holes in JVM local registers (`I`/`D`/`F`/`Z`/`String`/`Object`), AND
  - At the *specific* `TEMPLATE_ACTION_CMD` / `NbtTemplate` / `Callee.ParamMacro` site, materialize ONLY the holes referenced by that specific site (or pass a tiny local `Object[]` built on-the-fly solely from the unboxed registers needed at that instruction!).
- **Immediate Impact**: Adding 1 fallback command line (e.g. `$particle ...` or a modded command) inside a 20-line Wave R4 macro function NO LONGER degrades the other 19 native lines out of Unboxed Register Mode!

#### B.3 Domain Micro-Op Catalog (All Inside Existing 10 `IrOp`s + `OpRegistry`)

| Domain | `OpDesc` Name | Category | Signature (`argKinds` → `returnType`) | Effect & Optimization Benefit |
|---|---|---|---|---|
| **Scoreboard** | `score.resolve_objective` | `QUERY` | `(STRING objName) → OBJECT` (cached `Objective` handle or null) | Reads scoreboard objective registry; `CfgGvnCsePass` + `CfgLicmPass` hoist & share across all lines using `$(obj)`! |
| **Scoreboard** | `score.resolve_holder` | `QUERY` | `(OBJECT rawHolderOrSelector) → OBJECT` (resolved `ScoreHolder` / `List`) | Resolves dynamic holder once; feeds `score.*_dyn` |
| **Scoreboard** | `score.get_dyn` | `ACTION` | `(OBJECT holder, OBJECT objective) → INT` | Captures exact Vanilla presence & value into `lastSuccess`/`lastResult` |
| **Scoreboard** | `score.set_dyn` | `ACTION` | `(OBJECT holder, OBJECT objective, INT val) → VOID` | Dynamic `set` without `ScoreSlot` string reparse |
| **Scoreboard** | `score.add_dyn` | `ACTION` | `(OBJECT holder, OBJECT objective, INT delta) → VOID` | Dynamic `add`/`remove` |
| **Scoreboard** | `score.reset_dyn` | `ACTION` | `(OBJECT holder, OBJECT objective) → VOID` | Dynamic `reset` |
| **Scoreboard** | `score.enable_dyn` | `ACTION` | `(OBJECT holder, OBJECT objective) → VOID` | Dynamic `enable` |
| **Scoreboard** | `score.op_dyn` | `ACTION` | `(OBJECT dstH, OBJECT dstObj, INT opOrd, OBJECT srcH, OBJECT srcObj) → VOID` | Atomic multi-target `scoreboard players operation` |
| **Scoreboard** | `query.score_matches_dyn` | `QUERY` | `(OBJECT holder, OBJECT objective, OBJECT rangeOrMinMax) → INT` | Dynamic `execute if/unless score ... matches ...` |
| **Scoreboard** | `query.score_compare_dyn` | `QUERY` | `(OBJECT lh, OBJECT lo, INT cmpOrd, OBJECT rh, OBJECT ro) → INT` | Dynamic `execute if/unless score ... < > = ...` |
| **Function** | `fn.resolve` | `QUERY` | `(OBJECT idOrTag) → OBJECT` (resolved `CommandFunction` / tag list) | Unbounded O(1) lookup via `ServerFunctionLibrary` + `ServerJitManager`; CSE-able across repeated calls |
| **Function** | `fn.invoke_resolved` | `ACTION` | `(OBJECT resolvedFn, OBJECT macroCompoundOrNull) → VOID` | Dispatches through `ServerJitManager.tryInvokeDynamicFunction` with JIT fast path |
| **NBT** | `nbt.storage_root` | `QUERY` | `(OBJECT storageId) → OBJECT` (`CompoundTag` root) | `StorageEffect.read(ns)` or wildcard; CSE-able across lines! |
| **NBT** | `nbt.entity_root` | `QUERY` | `(ENTITY target) → OBJECT` (entity NBT snapshot) | Reads entity NBT once for multi-field reads |
| **NBT** | `nbt.block_root` | `QUERY` | `(DOUBLE x, DOUBLE y, DOUBLE z) → OBJECT` (block entity NBT) | Reads block entity NBT |
| **NBT** | `nbt.get_key` | `QUERY` | `(OBJECT parentTag, STRING key) → OBJECT` (child `Tag` or null) | **Zero-alloc direct `CompoundTag.get(key)`**; CSE deduplicates `players.$(uuid)` across `.hp`/`.mp`/`.atk`! |
| **NBT** | `nbt.get_index` | `QUERY` | `(OBJECT parentTag, INT index) → OBJECT` (element `Tag` or null) | Direct `CollectionTag.get(normIdx)` with Vanilla negative index support |
| **NBT** | `nbt.tag_to_scaled_int` | `ACTION` | `(OBJECT tagOrNull, DOUBLE scale) → INT` | Exact Vanilla `data get` result/success & scale rounding |
| **NBT** | `nbt.put_key` | `ACTION` | `(OBJECT parentCompound, STRING key, OBJECT valTag) → VOID` | Direct simple compound key set (when safe; triggers storage dirty/callback semantics) |
| **NBT** | `nbt.remove_key` | `ACTION` | `(OBJECT parentCompound, STRING key) → VOID` | Direct simple key remove |
| **NBT** | `nbt.apply_path_read` | `ACTION` | `(OBJECT rootOrTarget, OBJECT nbtPath, DOUBLE scale) → INT` | Atomic complex `NbtPath` (`[]`, `{filter}`) read/exists |
| **NBT** | `nbt.apply_path_modify` | `ACTION` | `(OBJECT rootOrTarget, OBJECT nbtPath, INT modeOrd, INT insertIdx, OBJECT srcVal) → VOID` | Atomic complex `NbtPath` mutation (`set`/`merge`/`append`/`prepend`/`insert`/`remove`) |
| **Entity** | `entity.resolve_dyn` | `QUERY` | `(OBJECT parsedSelectorOrText) → ENTITY` | Resolves single entity from pre-parsed `EntitySelector` |
| **Entity** | `entity.teleport_local` | `ACTION` | `(ENTITY target, DOUBLE x, DOUBLE y, DOUBLE z, FLOAT yaw, FLOAT pitch, BOOL hasRot) → VOID` | Plain `Entity` SSA consumer — zero selector re-lookup |
| **Entity** | `entity.rotate_local` | `ACTION` | `(ENTITY target, FLOAT yaw, FLOAT pitch, BOOL relYaw, BOOL relPitch) → VOID` | Plain `Entity` SSA consumer |
| **Entity** | `entity.tag_local` | `ACTION` | `(ENTITY target, STRING tag, BOOL add) → VOID` | Plain `Entity` SSA consumer + dynamic `tag` string! |
| **Entity** | `entity.tag_dyn` | `ACTION` | `(OBJECT selector, STRING tag, BOOL add) → VOID` | Multi-target dynamic selector + dynamic `tag` |
| **Selector** | `selector.select_dyn` | `QUERY` | `(OBJECT dynamicSelectorSpec) → OBJECT` (`List<Entity>`) | Uses `EntityIndex` dynamic bucket intersection (`tag`, `type`, `distance`) |
| **Selector** | `selector.has_any_dyn` | `QUERY` | `(OBJECT dynamicSelectorSpec) → BOOL` | O(1) short-circuiting existence check via `EntityIndex` |
| **Selector** | `selector.count_dyn` | `QUERY` | `(OBJECT dynamicSelectorSpec) → INT` | Indexed entity count |
| **Scalar/Misc** | `range.make_int` / `range.make_double` | `PURE_FUNC` | `(INT/DOUBLE lo, BOOL hasLo, INT/DOUBLE hi, BOOL hasHi) → OBJECT` | Constructs `ScoreRange` / `DoubleRange` from dynamic bounds |
| **Scalar/Misc** | `id.compose` | `PURE_FUNC` | `(STRING ns, STRING path) → OBJECT` | Composes `ResourceId` from dynamic namespace/path with strict Vanilla validation |

> **Note on `Const` Preservation**: Whenever `BrigadierToIrLifter` sees a purely static `ScoreSlot` (dummy score), static `CompiledPath`, or static `SelectorPlan`, it **continues to emit the existing static `StateLoc` / `ForEachEntity` IR** so `Mem2RegAndDsePass`, `SwitchFormationPass`, `ForEachFusionPass`, and `CompiledPath` fast paths suffer **0% regression**! Micro-ops activate seamlessly whenever one or more operands are dynamic SSA values.

---

### Layer C — Codegen (`:mcf-jit-codegen`)

1. **`OpDesc.ArgKind.OBJECT` Support**:
   - `RuntimeBridgeContract.descriptorForOp(OpDesc, RuntimeAbiSpec)` maps `ArgKind.OBJECT` → `"Ljava/lang/Object;"` (same JVM ABI signature as `CONST_OBJ`, distinct only in emitter behavior).
   - `McfBytecodeCompiler` & `ExprBytecodeEmitter`: for `ArgKind.OBJECT`, emit via `ExprBytecodeEmitter.emitExprAsObject(c, argExpr)` instead of requiring `argExpr instanceof Expr.Const`.
   - `CfgInstEffects`, `EffectAnalyzer`, `CfgGvnCsePass`, `CfgLicmPass`, `CfgSccpPass`, `CfgDsePass`: already traverse `ii.args()` and `q.args()` generically via `mapInstExprs` and `analyzeExprStatic`! Verify `CfgGvnCsePass` handles `ValueType.OBJECT` locals cleanly (including `ASTORE`/`ALOAD` and `EffectSummary.conflictsWith`).
2. **Scoped Materialization Eliminating `requiresBoxedMacroArgsArray` Whole-Function Cliff**:
   - In `McfBytecodeCompiler.compileFusedSingleClass`:
     - Always emit Phase-1 holes into unboxed JVM locals (`holeTargetLocals[]`) whenever all holes have valid `holeStorageType`s (`INT`, `DOUBLE`, `FLOAT`, `BOOL`, `STRING`, `OBJECT`).
     - When an individual instruction still needs `Object[] macroArgs` (e.g. `TEMPLATE_ACTION_CMD` / `ParameterizedChainBlueprint`, legacy `MacroEntity`/`MacroHolder`/`NbtTemplate`, `Callee.ParamMacro` with `macroDesc`), synthesize a **lazy / site-local `Object[]`** (or only box the exact hole slots used by that site) from the unboxed JVM locals right at that call site, OR pass a lazily-initialized local slot populated only if that branch executes.
     - Result: `requiresBoxedMacroArgsArray` no longer forces boxing across the entire function; hot native lines stay 100% unboxed even in mixed native+blueprint functions!

---

### Layer D — Fabric Adapters (`:fabric` 1.21.1–1.21.11 & `mc26/:fabric` 26.1.2–26.4.1)

1. **`ParameterizedChainBlueprint` Phase-C Fast Dispatch**:
   - Pre-compute `isDirectLeaf`, `directLeafCmd`, `mayMutateCss`, and root allowlist (`DIRECT_LEAF_SAFE_ROOTS`) inside `ParameterizedChainBlueprint` (or a thin linked wrapper via `CommandDispatchRuntimeOps.linkConstPoolEntry`).
   - Route `invokeTemplateAction` for single-stage direct-leaf Blueprints through Phase-C's **CSS cache + direct `Command.run` bypass** (zero `ExecutionContext` queueing, zero `ContextChain` allocation on direct-leaf!).
2. **Uniform `BrigadierToIrLifter` Argument Abstraction**:
   - Introduce a small internal helper record in `BrigadierToIrLifter`: `LiftedArg(List<IrOp> prefixOps, Expr value, boolean isConst)` so lifting any argument uniformly returns either `Expr.Const(staticVal)` or `(prefix micro-ops, Expr.Load(local))` across all 79 former `unpackStatic*` sites.
3. **Hybrid `EntitySelector` & IR Filter Pushdown**:
   - Runtime `SelectorRuntimeOps.selectDynamic(level, exec, x, y, z, dynSpec)` constructs or intersects `EntityIndex` buckets (`tag`, `type`, `type=#tag`, spatial AABB from `distance`) before evaluating dynamic/residual predicates.
   - **IR Filter Pushdown**: When `EntitySelectorPackratGrammar` extracts a dynamic post-filter on an un-limited, non-`random`-sorted selector without RNG `predicate` crossing (`!hasLimit && sort != RANDOM && !hasRngPredicate`), lift the static base selector as `ForEachEntity(staticBasePlan)` and push the dynamic filter (e.g. dynamic `tag=$(t)`, dynamic `scores={...}`, dynamic `distance=..$(r)`) into an `IrOp.If` inside the loop body — enabling full IR optimization on the loop!
4. **Telemetry (`/mcfjit stats`)**:
   - Expose Tier-4 whole-function & per-line hit counts, deopt counts, zero-stringify ratio, unboxed-vs-boxed counts, and `LocalHoleCache` hit rate in `/mcfjit stats`.

---

## 3. Phased Implementation Roadmap & Acceptance Gates

All implementation proceeds on `exp/incremental-packrat` inside `/home/roger/project/mcf-jit-wt/incremental-packrat` (leaving `main` untouched). Every phase ends with a clean build, targeted new unit & integration tests, and green verification before advancing.

| Phase | Scope & Key Deliverables | Verification Gate |
|---|---|---|
| **Phase 0: Base Convergence** | Merge `main` (`v0.4.0-alpha.5` @ `626ce64`) into `exp/incremental-packrat` (`81a4e26`). Absorb Phase-C perf (`c1`, `c45`, `c23` CSS/watermark direct-leaf, IR inlining), `datapack-turbo`, `mcf-jit-runtime`, and Wave 2/3 P0/P1 fixes across 1.21.x & 26.x. Keep Packrat Tier-4 engine and retired `frontend/template/` (delete/migrate obsolete `TemplateCommandParser` tests only). | Root Gradle (`JDK 21`): `:mcf-ir:test :mcf-brigadier-frontend:test :mcf-jit-codegen:test :mcf-jit-runtime:test :datapack-turbo-common:test :fabric:1.21.11:test` green; `mc26/` (`JDK 25`): `:fabric:26.4.1:test` green. |
| **Phase 1: Infrastructure (Micro-Op SSA + Unboxed Foundation)** | 1. Add `OpDesc.ArgKind.OBJECT` across `mcf-ir` + `mcf-jit-codegen` + `RuntimeBridgeContract`.<br>2. Eliminate whole-function `requiresBoxedMacroArgsArray` degradation via site-local boxing / explicit-arg bridging.<br>3. Add `HoleValueAdapter` / mutable-tag copy guard on `LocalHoleCache` and direct `PARSED_VALUE` native feeding.<br>4. Wire `ParameterizedChainBlueprint` onto Phase-C CSS cache + direct-leaf bypass.<br>5. Move `EarlierUsableArgGuard` & `DynamicIgnoredNodeGuard` to `LocalSpanSpec` (stay in Mode-1).<br>6. Introduce uniform `LiftedArg` helper in `BrigadierToIrLifter`. | Unit + ASM verification tests proving mixed native+blueprint functions run unboxed, mutable-tag `LocalHoleCache` isolation, Mode-1 preservation on `tp $(x) $(y) $(z)`, and Blueprint direct-leaf dispatch. |
| **Phase 2: Domain 1 (Scoreboard + Function + Scalar/Range/ResourceId)** | 1. Register `score.resolve_objective`, `score.resolve_holder`, `score.*_dyn`, `query.score_*_dyn`, `fn.resolve`, `fn.invoke_resolved`, `range.make_*`, `id.compose` in `OpRegistry` + `RuntimeBridgeContract` + `MockRuntimeOps` + `:fabric`.<br>2. Refactor `ScalarPackratGrammars` (`resourceId`, `scoreRange`, add `doubleRange`) into composable `WrappedTerm`s; bind `FunctionArgument`, `DimensionArgument`, `ResourceArgument`, `ResourceOrTagArgument`, `RangeArgument.Floats` in `McPackratArgumentBindings`.<br>3. Lift dynamic scoreboard objectives/holders/ranges, dynamic `$function` targets & inline `$function foo:bar {x:$(x)}`, and remaining scalar `unpackStatic*` (`tag`, `scale`, `insert idx`, `count`). | Verify CSE deduplication of repeated `score.resolve_objective(%obj)`, static dummy-score Mem2Reg unchanged, dynamic `$function` + inline dynamic args native lifting, and full scoreboard/function Fabric integration tests. |
| **Phase 3: Domain 2 (NBT Micro-Ops + `NbtPathPackratGrammar` + SNBT Completion)** | 1. Register `nbt.storage_root`, `nbt.entity_root`, `nbt.block_root`, `nbt.get_key`, `nbt.get_index`, `nbt.tag_to_scaled_int`, `nbt.put_key`, `nbt.remove_key`, `nbt.apply_path_read`, `nbt.apply_path_modify`.<br>2. Implement ~150-line `NbtPathPackratGrammar` (reusing `SnbtPackratGrammar`) + `Node[]` splicing onto Mojang `NbtPath`.<br>3. Complete SNBT: dynamic compound keys, `SNBT_TYPED_ARRAY` (`[I;]/[B;]/[L;]`), quoted-string interpolation.<br>4. Lift `data get/modify/merge/remove`, `execute if/unless data`, `execute store` for dynamic storage IDs & dynamic NBT paths. | Verify cross-line `CfgGvnCsePass` deduplication on `players.$(uuid).hp/.mp/.atk`, typed array partial lifting, dynamic compound key lifting, complex `{filter}`/`[]` `Node[]` splicing parity with Vanilla. |
| **Phase 4: Domain 3 (Entity SSA + Hybrid `EntitySelectorPackratGrammar`)** | 1. Add plain-`Entity` SSA ops (`entity.resolve_dyn`, `entity.teleport_local`, `entity.rotate_local`, `entity.tag_local`, `entity.tag_dyn`, `selector.*_dyn`).<br>2. Implement hybrid `EntitySelectorPackratGrammar` (~80-line shell + ~8 hot options + `OpaqueSelectorOptionRule` delegating cold/mod options to Mojang's `EntitySelectorOptions`).<br>3. Wire `StaticSelectorHints` into `OperandEffectDeriver` / `EffectAnalyzer`, `EntityIndex` dynamic bucket intersection in `SelectorRuntimeOps`, and sound IR Filter Pushdown (`!hasLimit && sort != RANDOM && !hasRngPredicate`). | Verify `@e[nbt={40 keys}, tag=$(t)]` freezes `nbt` clause, cold/mod selector options delegate cleanly, `EntityIndex` bucket intersection hits on dynamic `tag`/`distance`, and Filter Pushdown preserves exact Vanilla parity. |
| **Phase 5: Productionization, MC 26 Parity & Full Verification** | 1. Mirror all `:fabric` adapter & binding changes to `mc26/:fabric` with exact 1.21 ↔ 26 parity.<br>2. Add `/mcfjit stats` Tier-4 telemetry.<br>3. Run full cross-version JUnit + reflection ABI verification across all 4 Stonecutter MC 1.21.x versions (`JDK 21`) and all 3 MC 26.x versions (`JDK 25`). | 100% green across `chiseledTest` (1.21.1, 1.21.4, 1.21.8, 1.21.11) + `mc26` `chiseledTest` (26.1.2, 26.3, 26.4.1) + core modules. Zero ABI mismatches, zero ASM verify errors. |

---

## 4. Orchestration & Subagent Strategy

To maximize throughput without creating merge conflicts between parallel writers:
- **Strict Phase Ordering**: Phases 0 → 1 → 2 → 3 → 4 → 5 execute sequentially because each layer builds on the previous layer's IR/Codegen/ABI contracts.
- **Intra-Phase Parallelism (Disjoint File Ownership)**: Within Phases 2, 3, and 4, independent workstreams with disjoint file ownership (e.g., Packrat grammar + core tests vs IR/Codegen micro-ops vs MC 26 parity mirror) can run via parallel subagents (`invoke_subagent` with `TypeName: "self"`), coordinated and integrated by the parent orchestrator.
- **Continuous Verification**: After every phase, the orchestrator runs Gradle compile + targeted JUnit tests + `RuntimeAbiSpec` reflection verification before committing a clean checkpoint on `exp/incremental-packrat`.

---

## 5. Implementation Status, Consolidation & Final Verification

All phases (Phases 0–5), 3-way deep audit consolidation/hardening (`645c19c`), and real-pack final performance polish (`0b95881`) are **COMPLETE** on branch `exp/incremental-packrat` with strict MC 1.21.x ↔ MC 26.x parity, **0 `net.minecraft.*` imports** across all 4 core modules (`:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`), and **10 fixed `IrOp`s**.

### Phase Commit Log (`backup/packrat-r4..HEAD`)

| Phase | Commit | Summary |
|---|---|---|
| **Design Doc** | `bb962ab` | Added `docs/PACKRAT_MICRO_OP_SSA_DESIGN.md` architecture & phased roadmap |
| **Phase 0: Base Convergence** | `0c9ffb3` | Converged `exp/incremental-packrat` onto `main` (`v0.4.0-alpha.5` @ `626ce64`), absorbing Phase-C perf (`c1`/`c23`/`c45`), `datapack-turbo`, `mcf-jit-runtime`, and Wave 2/3 P0/P1 fixes across MC 1.21.x & 26.x |
| **Phase 1: Infrastructure** | `c2681b2` | Added `OpDesc.ArgKind.OBJECT`, eliminated whole-function `requiresBoxedMacroArgsArray` boxing cliff via lazy `$boxMacroArgs`, added mutable-tag copy guard on `LocalHoleCache`, wired `ParameterizedChainBlueprint` onto Phase-C CSS/direct-leaf bypass, moved `EarlierUsableArgGuard`/`DynamicIgnoredNodeGuard` to `LocalSpanSpec`, and added `LiftedArg` |
| **Phase 2: Domain 1** | `6e5e1d0` | Added Scoreboard/Function/Scalar/Dimension SSA micro-ops, refactored composable `ScalarPackratGrammars`, bound `FunctionArgument`/`DimensionArgument`/`ResourceArgument`/`ResourceOrTagArgument`/`RangeArgument.Floats`, and lifted dynamic scoreboard, function & inline macro arguments |
| **Phase 3: Domain 2** | `f02e938` | Added NBT & `NbtPathPackratGrammar` SSA micro-ops and SNBT dialect completion |
| **Phase 4: Domain 3** | `82a1935` | Explored hybrid `EntitySelectorPackratGrammar` & IR Filter Pushdown *(subsequently rolled back cleanly in `645c19c` after audit + real-pack A/B)* |
| **Phase 5: Parity & Telemetry** | `b2b48a4` | Added `BoundedReadCache.snapshotValues()`, `ServerJitManager.Tier4TelemetrySnapshot` / `/mcfjit stats` Tier-4 telemetry across `:fabric` & `mc26/:fabric`, and MC `1.21.8` `allowSelectors(src)` parity |
| **Frontend Test Sync** | `085b4a0` | Updated 3 pre-Phase-4 frontend test expectations |
| **Tier-4 CSE Fix** | `f86117e` | Enabled Layer-2 CFG GVN/CSE (`new SemanticToCfgLowerer(true, true, true)`) in Tier-4 compilation across `:fabric` & `mc26/:fabric` |
| **Live Microbench** | `9c5ff39` | Added `PackratMicroOpSsaBenchmarkTest` (W1–W6 live MC 1.21.11 microbenchmarks: 15×–76× vs Vanilla) |
| **Hardening & Subtraction** | `645c19c` | **Net `-6,336` lines**: rolled back brittle `EntitySelectorPackratGrammar` / IR Filter Pushdown / `NbtPathSplicer` private reflection / dynamic `execute store` / NBT write over-reaches; added bimodal direct fallback (`!needsDiscovery` drops Tier-2 Packrat & releases `MemoTable`); fixed all 10 P0/P1 audit findings (`C1`–`C8`) and wired whole-function Tier-4 onto ALL JIT→JIT calls + single-parse zero-throwaway warmup (`B1`–`B4`) |
| **Real-Pack Perf Polish** | `0b95881` | Eliminated per-call `new CommandSourceStack` via `CachedFnComp` + `JitExecState` perm cache + `FunctionSlot` cached Tier-4 handle; completed `safeCachedArgValue` immutable allowlist (`BlockPredicateArgument.Result` etc.); lifted dynamic `if/unless block` via `PARSED_VALUE`, `execute as/at $(uuid)` & AJ bone `RESOLVE_ENTITY_NAME`, static-affix `RESOURCE_PATH`/`QUOTED_NBT_PATH_KEY` direct unbox (`...frames/$(frame)`, `"$(id)"`, `"k_$(idx)"`) |

### Final Hardened Micro-Op Inventory (`OpRegistry`: 116 total = 92 base + 24 Packrat SSA micro-ops)

- **Domain 1 — Scoreboard, Function, Scalar/Range/ResourceId & Dimension (17 ops)**:
  `score.resolve_objective`, `score.resolve_holder`, `score.get_dyn`, `score.mutate_dyn`, `score.op_dyn`, `query.score_matches_dyn`, `query.score_compare_dyn`, `range.make_int`, `range.make_double`, `id.compose`, `fn.resolve`, `fn.invoke_resolved`, `fn.invoke_resolved_with_data`, `query.call_function_dyn`, `entity.tag_modify_dyn`, `query.resolve_level_dyn`, `query.level_matches_dim_dyn`
- **Domain 2 — Read-Only NBT Navigation & Cross-Line Prefix CSE (6 ops)**:
  `nbt.storage_root`, `nbt.entity_root`, `nbt.get_key`, `nbt.get_index`, `nbt.tag_to_scaled_int`, `nbt.tag_exists`
- **Domain 3 — Unboxed Single-Entity Lookup (1 op)**:
  `entity.resolve_name`

*(Deliberate non-goals removed in `645c19c`: `EntitySelectorPackratGrammar`, IR Filter Pushdown, `NbtPathSplicer` private reflection, dynamic `execute store`, dynamic NBT write/complex ops, dynamic SNBT compound keys, and loose typed arrays.)*

### Final Packrat Grammar Inventory (`com.mcfjit.frontend.packrat.grammar`)

1. `CoordsPackratGrammar` — `Vec3`, `BlockPos`, `Vec2`, `Rotation`
2. `ScalarPackratGrammars` — composable `resourceId`, `scoreRange`, `doubleRange`, `swizzle`, typed scalar atoms
3. `SnbtPackratGrammar` — version-aware dialect (`LEGACY_1_21_1` vs `SNBT_2`), compounds, lists, typed arrays, quoted-string interpolation
4. `NbtPathPackratGrammar` — Brigadier-strict read-only & single-key dynamic `NbtPath` navigation reusing `SnbtPackratGrammar`
5. `GrammarSupport` — shared zero-alloc Packrat parsing primitives

### Final 7-Version Full Test Suite (`0b95881`)

| Target | Toolchain | Full Test Result |
|---|---|---|
| Core (`:mcf-ir`, `:mcf-brigadier-frontend`, `:mcf-jit-codegen`, `:mcf-jit-runtime`, `:datapack-turbo-common`) + `:datapack-turbo:chiseledTest` + `:fabric:chiseledTest` (`1.21.1`, `1.21.4`, `1.21.8`, `1.21.11`) | JDK 21 | **1,235 / 1,235 PASS** (0 fail, 0 skip; 0 `net.minecraft.*` in core 4 modules) |
| `mc26/` `:datapack-turbo:chiseledTest` + `:fabric:chiseledTest` (`26.1.2`, `26.3`, `26.4.1`) | JDK 25 | **593 / 593 PASS** (0 fail, 0 skip) |
| **Total 7-Version Matrix** | JDK 21 + 25 | **1,828 / 1,828 PASS** |

### Final 9 Real-Pack Paired A/B Benchmark (MC `1.21.11`, Sequential, 0% Contention)

- **Correctness**: **9 / 9 packs 100% Bit-Exact parity** vs both Vanilla & `main` (`626ce64`), **0 runtime errors**, **0 `mcf-jit` WARN/ERROR**.
- **Steady-State Speedup vs Vanilla (9-pack geomean)**: **8.59×**.

| Pack | Vanilla (mspt) | `main` (`626ce64`) med / last | Pre (`9c5ff39`) med | Mid (`645c19c`) med | **Final (`0b95881`) med / last** | Final vs `main` (last) | Parity & Errs |
|---|---:|---:|---:|---:|---:|---:|:---:|
| `stellarity_aj` | 11.13 | 0.33 / 0.30 | 0.80 | 0.76 | **0.48 / 0.41** (27.1× vs Van) | +0.11 mspt | 100% / 0 |
| `bookshelf_suite` | 6.49 | 1.03 / 0.88 | 1.27 | 1.64 | **1.24 / 1.22** (5.3× vs Van) | +0.34 mspt | 100% / 0 |
| `mcfjit_microbench` | 9.15 | 0.88 / 0.88 | 0.79 | 0.88 | **0.75 / 0.73** (12.5× vs Van) | **-17.0%** | 100% / 0 |
| `guns_plus_plus` | 10.28 | 0.79 / 0.78 | 0.89 | 0.84 | **0.77 / 0.74** (13.9× vs Van) | **-5.1%** | 100% / 0 |
| `pool_nn` | 9.96 | 0.41 / 0.37 | 0.43 | 0.42 | **0.47 / 0.39** (25.5× vs Van) | +0.02 mspt | 100% / 0 |
| `shingeki_titans` | 4.78 | 0.85 / 0.71 | 1.99 | 1.03 | **1.14 / 0.93** (5.1× vs Van) | +0.22 mspt | 100% / 0 |
| `dungeons_taverns` | 3.11 | 0.47 / 0.39 | 0.51 | 0.45 | **0.49 / 0.38** (8.2× vs Van) | **-2.6%** | 100% / 0 |
| `more_mobs` | 3.78 | 2.28 / 2.18 | 2.14 | 2.12 | **2.21 / 2.06** (1.8× vs Van) | **-5.5%** | 100% / 0 |
| `animated_doors` | 2.66 | 2.57 / 0.57 | 3.05 | 3.53 | **2.62 / 0.52** (5.1× vs Van) | **-8.8%** | 100% / 0 |

### Stage 1b Follow-ups (ALL COMPLETED on `main`)
1. **`f92fe45` — Async off-thread Tier-4 HiddenClass compilation + Phase-1 cross-line hole dedup + real-pack perf parity**:
   - Dedicated bounded daemon compiler (`"mcf-jit-tier4-compiler"`) with monotonic `tier4Generation` discard on `/reload` & `close()`;
   - Cross-line Phase-1 hole dedup in `FusedMacroGuardCompiler` (verified via ASM);
   - Slice-aware `McArgUnpacker` (`shingeki_titans` `macroFast` `230k → 36.7k`, `jitEntries` `10.5k → 4.4k`), 16³ section-cached `BlockRuntimeOps.matchesBlockPredicate`, zero `$boxMacroArgs` on static-path `Callee.ParamMacro`, zero `ThreadLocal.get()` when `!needsGuardState`, `LongAdder` hot counters.
2. **`e914730` — SNBT pure structural splitter + `SnbtHostOps` compile-time leaf freezing**:
   - Zero-MC `SnbtHostOps` SPI in `:mcf-brigadier-frontend`, live Mojang `TagParser` `McSnbtHostOps` in `:fabric` & `mc26/:fabric`, 55+ cases bit-exact on `1.21.1`/`1.21.11`/`26.4.1`, 49/50 incremental reuse & 0 steady-state host calls.
3. **`04baf2a` — `OpDesc.Builder` `QUERY` fail-closed default effect + dead `3e80dbf` legacy cleanup**:
   - `OpDesc.Builder` defaults unset effects to fail-closed `EffectSummary.OPAQUE_BARRIER`, audited & tightened 6 `OpRegistry` queries, retired net `-284` lines of dead legacy remnants.
4. **Stage 3 (`9287670`..`9805513`)**: See `docs/STAGE3_OBJECT_INFRA_DESIGN.md` (1,994/1,994 7-version tests PASS, 9/9 real packs 100% Bit-Exact, 0 errors, `1.006x` steady-state geomean vs `v0.4.0-alpha.5` & **8.43×** vs Vanilla).
