package com.mcfjit.fabric12111;

//? if >=1.20.5 {
import com.mcfjit.fabric12111.mixin.AccessorCustomData;
//? }
import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.CompactBoundedCache;
import com.mcfjit.runtime.MacroFormatUtil;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
//? if >=1.20.5 {
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
//? }
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
//? if >=1.21.6 {
import net.minecraft.world.entity.EquipmentSlot;
//? }
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
//? if >=1.21.6 {
import net.minecraft.network.chat.ComponentSerialization;
//? }
import net.minecraft.world.LockCode;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.item.ItemStack;
//? if >=1.20.5 {
import net.minecraft.world.item.component.CustomData;
//? }
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.CommandStorage;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;

import java.util.*;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#NBT} static runtime bridge (ADR-4 &amp; ADR-7):
 * command storage, entity/block NBT path get/modify/remove, {@code execute store} sink commits,
 * and cross-version MC 1.21.1–1.21.11 NBT tag/path helpers backed by server-scoped bounded LRU caches.
 */
public final class NbtRuntimeOps {

    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();

    private static final CompoundTag EMPTY_COMPOUND = new CompoundTag();
    private static final Tag AMBIGUOUS_MATCH = EndTag.INSTANCE;

    private static final CompactBoundedCache<String, NbtPathArgument.NbtPath> PARSED_NBT_PATH_CACHE =
            new CompactBoundedCache<>(512);

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    //? if >=1.21.5 {
    private static final TagParser<Tag> NBT_TAG_PARSER = TagParser.create(NbtOps.INSTANCE);
    //? }

    //? if >=1.20.5 {
    record ResolvedComponentKey(DataComponentType<?> type, boolean removed, boolean valid) {
        static final ResolvedComponentKey INVALID = new ResolvedComponentKey(null, false, false);
    }
    //? }

    /** Link-time pre-converted {@link NbtValueExpr.Literal} stored directly in hidden-class {@code classData}. */
    record LinkedNbtLiteral(NbtValueExpr.Literal raw, Tag templateTag, boolean immutableTag) {}

    private NbtRuntimeOps() {}

    static void clearThreadLocals() {
        MacroFormatUtil.clearThreadLocals();
        TL_MUTABLE_POS.remove();
    }

    static boolean isImmutableTag(Tag t) {
        return t instanceof NumericTag || t instanceof StringTag || t instanceof EndTag;
    }

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-converting constant
     * {@link NbtValueExpr.Literal} payloads into cached MC {@link Tag} templates once at compile time.
     * Mutable templates are NEVER mutated and are copied only when actually inserted into a target.
     */
    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof NbtValueExpr.Literal lit) {
            Tag cached = resolveCachedLiteralTag(caches, lit.value());
            if (cached == null) return entry;
            return new LinkedNbtLiteral(lit, cached, isImmutableTag(cached));
        }
        return entry;
    }

    private static Tag resolveCachedLiteralTag(ServerRuntimeCaches caches, NbtValue val) {
        Tag cached = caches.literalNbtTags.get(val);
        if (cached != null) return cached;
        return caches.literalNbtTags.computeIfAbsent(val, NbtRuntimeOps::irNbtToMcTag);
    }

    static CompoundTag saveBlockEntityFullMetadata(ServerLevel level, BlockEntity be) {
        //? if >=1.20.5 {
        return be.saveWithFullMetadata(level.registryAccess());
        //? } else {
        //return be.saveWithFullMetadata();
        //? }
    }

    //? if >=1.20.5 {
    /**
     * Strictly read-only view of {@link CustomData}'s backing {@link CompoundTag} without paying a full
     * {@link CustomData#copyTag()} deep-copy. Callers MUST NEVER mutate the returned tag or expose any
     * mutable child without calling {@link Tag#copy()}.
     */
    static CompoundTag readCustomDataUnsafe(CustomData cd) {
        if (((Object) cd) instanceof AccessorCustomData acc) {
            return acc.mcfjit$getTag();
        }
        return cd.copyTag();
    }
    //? }

    // =========================================================================
    // 1. BRIDGE METHODS (RuntimeBridgeContract & OpRegistry NBT Domain)
    // =========================================================================

    public static boolean storageExists(ServerLevel level, Object nsObj, Object pathObj) {
        return storageExists(level, nsObj, pathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static boolean storageExists(
            ServerLevel level, Object nsObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        var id = resolveStorageMcId(level, null, nsObj, macroArgs, params);
        if (id == null) return false;
        CompoundTag root = level.getServer().getCommandStorage().get(id);
        return readMcTagPath(level, root, (CompiledPath) pathObj, macroArgs, params) != null;
    }

    public static int storageDataCount(ServerLevel level, Object storageIdObj, Object compiledPathObj) {
        return storageDataCount(level, storageIdObj, compiledPathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static int storageDataCount(
            ServerLevel level, Object storageIdObj, Object compiledPathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        if (level == null || level.getServer() == null || !(compiledPathObj instanceof CompiledPath path)) {
            return 0;
        }
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        var id = resolveStorageMcId(level, null, storageIdObj, macroArgs, params);
        if (id == null) return 0;
        CompoundTag root = level.getServer().getCommandStorage().get(id);
        return countMcTagPath(level, root, path, macroArgs, params);
    }

    @SuppressWarnings("unchecked")
    public static void storageAccess(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object nsObj,
            Object pathObj,
            int opOrdinal,
            Object valueExprObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        var storageId = resolveStorageMcId(level, state, nsObj, macroArgs, paramNames);
        if (storageId == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrdinal];
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(storageId);

        if (op == StorageOpKind.GET) {
            if (path == null || path.isEmpty()) {
                state.lastSuccess = true;
                state.lastResult = 1;
                return;
            }
            Tag found = readUniqueMcTagPath(level, root, path, macroArgs, paramNames);
            if (found == null || found instanceof EndTag) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (!Double.isNaN(scale)) {
                if (!(found instanceof NumericTag nt)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = Mth.floor(tagDouble(nt) * scale);
                return;
            }
            state.lastSuccess = true;
            state.lastResult = mcTagDataGetResult(found, 1.0);
            return;
        }
        if (op == StorageOpKind.REMOVE) {
            boolean ok = removeMcTagPath(level, root, path, macroArgs, paramNames);
            if (ok) storage.set(storageId, root);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        int insertIdx = op == StorageOpKind.INSERT ? (int) scale : 0;
        if (valueExprObj instanceof LinkedNbtLiteral lit) {
            Tag template = lit.templateTag();
            boolean owned = lit.immutableTag();
            boolean ok = modifyMcTagPath(level, root, path, op, template, insertIdx, owned, macroArgs, paramNames);
            if (ok) storage.set(storageId, root);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }
        if (valueExprObj instanceof NbtValueExpr.Literal lit) {
            Tag template = resolveCachedLiteralTag(ServerRuntimeCaches.forState(state, level), lit.value());
            boolean owned = isImmutableTag(template);
            boolean ok = modifyMcTagPath(level, root, path, op, template, insertIdx, owned, macroArgs, paramNames);
            if (ok) storage.set(storageId, root);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        NbtValueExpr valExpr = (NbtValueExpr) valueExprObj;
        List<Tag> vals = evalMcNbtExprAll(valExpr, level, exec, x, y, z, macroArgs, paramNames, false);
        if (vals.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ownedVals = isFreshOwnedNbtExpr(valExpr);
        if (!ownedVals && vals.size() > 1 && valExpr instanceof NbtValueExpr.FromStorage fs) {
            var srcId = ServerRuntimeCaches.forState(state, level).toMcId(fs.ns());
            if (storageId.equals(srcId)) {
                vals = copyTagList(vals);
                ownedVals = true;
            }
        }
        CompoundTag liveRoot = storage.get(storageId);
        boolean ok = modifyMcTagPathAll(level, liveRoot, path, op, vals, insertIdx, ownedVals, macroArgs, paramNames);
        if (ok) storage.set(storageId, liveRoot);
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void commitStoreSink(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val
    ) {
        commitStoreSink(level, exec, x, y, z, sinkLocObj, numTypeObj, scale, val, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static void commitStoreSink(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        StateLoc sink = (StateLoc) sinkLocObj;
        NumericType numType = (NumericType) numTypeObj;
        switch (sink) {
            case StateLoc.Score st -> {
                String objName = ScoreRuntimeOps.resolveSlotObjective(st.slot(), macroArgs, paramNames);
                if (objName == null) return;
                if (st.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n && !n.isWildcard()) {
                    ScoreRuntimeOps.setNamedScore(level, n.name(), objName, val);
                } else {
                    ServerScoreboard sb = level.getScoreboard();
                    Objective obj = ScoreRuntimeOps.getObjectiveCached(level, sb, objName);
                    if (obj == null || obj.getCriteria().isReadOnly()) return;
                    List<ScoreHolder> holders = ScoreRuntimeOps.resolveScoreHolders(
                            st.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                    for (int i = 0; i < holders.size(); i++) {
                        sb.getOrCreatePlayerScore(holders.get(i), obj).set(val);
                    }
                }
            }
            case StateLoc.Storage st -> {
                var sid = ServerRuntimeCaches.forLevel(level).toMcId(st.ns());
                CommandStorage storage = level.getServer().getCommandStorage();
                CompoundTag liveRoot = storage.get(sid);
                Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                if (modifyMcTagPath(level, liveRoot, st.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
                    storage.set(sid, liveRoot);
                }
            }
            case StateLoc.EntityField ef -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ef.entity(), level, exec, x, y, z, macroArgs, paramNames);
                if (e != null) {
                    EntityRuntimeOps.applyEntityFieldWrite(level, e, ef.field(), val * scale);
                }
            }
            case StateLoc.EntityPath ep -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ep.entity(), level, exec, x, y, z, macroArgs, paramNames);
                if (e != null && !(e instanceof Player)) {
                    Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    int fastWrite = tryFastWriteEntityNbtPath(
                            level, e, ep.path(), StorageOpKind.SET, boxed, null, 0, true, macroArgs, paramNames);
                    if (fastWrite >= 0) {
                        return;
                    }
                    String dstKey = ep.path().hasDynamicSegments()
                            ? resolveDynamicTopKey(ep.path(), macroArgs, paramNames) : extractTopLevelKey(ep.path());
                    EntityNbtFilterBridge.modifyEntitySelectiveSingle(e, dstKey, true,
                            working -> modifyMcTagPath(level, working, ep.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames));
                }
            }
            case StateLoc.BlockPath bp -> commitBlockPathStore(level, x, y, z, bp, numType, scale, val, macroArgs, paramNames);
            case StateLoc.Bossbar bb -> commitBossbarStore(level, bb, val);
            default -> {}
        }
    }

    static void commitBlockPathStore(
            ServerLevel level, double x, double y, double z,
            StateLoc.BlockPath bp, NumericType numType, double scale, int val
    ) {
        commitBlockPathStore(level, x, y, z, bp, numType, scale, val, null, List.of());
    }

    static void commitBlockPathStore(
            ServerLevel level, double x, double y, double z,
            StateLoc.BlockPath bp, NumericType numType, double scale, int val,
            Object[] macroArgs, List<String> paramNames
    ) {
        double bx = bp.pos().x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.pos().x().value() : bp.pos().x().value();
        double by = bp.pos().y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.pos().y().value() : bp.pos().y().value();
        double bz = bp.pos().z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.pos().z().value() : bp.pos().z().value();
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
        int fastWrite = tryFastWriteBlockEntityNbtPath(
                level, pos, be, bp.path(), StorageOpKind.SET, boxed, null, 0, true, macroArgs, paramNames);
        if (fastWrite >= 0) {
            return;
        }
        String topKey = bp.path().hasDynamicSegments()
                ? resolveDynamicTopKey(bp.path(), macroArgs, paramNames) : extractTopLevelKey(bp.path());
        EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(level, pos, be, topKey, true,
                working -> modifyMcTagPath(level, working, bp.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames));
    }

    static void commitBossbarStore(ServerLevel level, StateLoc.Bossbar bb, int val) {
        CustomBossEvent bar = level.getServer().getCustomBossEvents()
                .get(ServerRuntimeCaches.forLevel(level).toMcId(bb.id()));
        if (bar == null) return;
        if (bb.isMax()) {
            bar.setMax(val);
        } else {
            bar.setValue(val);
        }
    }

    @SuppressWarnings("unchecked")
    public static void entityDataGetPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, boolean hasScale, double scale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(
                refObj, level, exec, x, y, z, macroArgs, params);
        if (e == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        if (path == null || path.isEmpty()) {
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        if (!path.hasDynamicSegments() && tryFastReadEntityScalarResult(state, level, e, path, hasScale, scale)) {
            return;
        }
        Tag found = path.hasDynamicSegments()
                ? null : tryFastReadEntityNbtPath(level, e, path, false);
        if (found == null) {
            CompoundTag partial = saveEntityForCompiledPath(e, path, macroArgs, params);
            found = readUniqueMcTagPath(level, partial, path, macroArgs, params);
        }
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(tagDouble(nt) * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    public static void entityDataModifyPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, int opOrd, int insertIdx, Object valExprObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(refObj, level, exec, x, y, z, macroArgs, params);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag singleLiteral = null;
        boolean singleOwned = false;
        List<Tag> vals = null;
        if (valExprObj instanceof LinkedNbtLiteral lit) {
            singleLiteral = lit.templateTag();
            singleOwned = lit.immutableTag();
        } else if (valExprObj instanceof NbtValueExpr.Literal lit) {
            singleLiteral = resolveCachedLiteralTag(ServerRuntimeCaches.forState(state, level), lit.value());
            singleOwned = isImmutableTag(singleLiteral);
        } else {
            NbtValueExpr valExpr = (NbtValueExpr) valExprObj;
            vals = evalMcNbtExprAll(valExpr, level, exec, x, y, z, macroArgs, params, false);
            if (vals.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            singleOwned = isFreshOwnedNbtExpr(valExpr);
        }
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        int fastWrite = tryFastWriteEntityNbtPath(
                level, e, path, op, singleLiteral, vals, insertIdx, singleOwned, macroArgs, params);
        if (fastWrite >= 0) {
            if (fastWrite == 1) {
                state.invalidateCssCache();
            }
            state.lastSuccess = fastWrite == 1;
            state.lastResult = fastWrite;
            return;
        }
        final Tag fSingle = singleLiteral;
        final List<Tag> fVals = vals;
        final boolean fOwned = singleOwned;
        boolean ok;
        if ((path == null || path.isEmpty()) && op == StorageOpKind.MERGE) {
            Tag mergeSrc = fSingle != null ? fSingle : (fVals != null && fVals.size() == 1 ? fVals.get(0) : null);
            Set<String> mergeKeys = (mergeSrc instanceof CompoundTag mc) ? compoundKeys(mc) : null;
            ok = EntityNbtFilterBridge.modifyEntitySelective(e, mergeKeys, working ->
                    fSingle != null
                            ? modifyMcTagPath(level, working, path, op, fSingle, insertIdx, fOwned, macroArgs, params)
                            : modifyMcTagPathAll(level, working, path, op, fVals, insertIdx, fOwned, macroArgs, params));
        } else {
            String dstKey = (path != null && path.hasDynamicSegments())
                    ? resolveDynamicTopKey(path, macroArgs, params) : extractTopLevelKey(path);
            ok = EntityNbtFilterBridge.modifyEntitySelectiveSingle(e, dstKey, true, working ->
                    fSingle != null
                            ? modifyMcTagPath(level, working, path, op, fSingle, insertIdx, fOwned, macroArgs, params)
                            : modifyMcTagPathAll(level, working, path, op, fVals, insertIdx, fOwned, macroArgs, params));
        }
        if (ok) {
            state.invalidateCssCache();
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    @SuppressWarnings("unchecked")
    public static void entityDataRemovePath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(
                refObj, level, exec, x, y, z, macroArgs, params);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        int fastRemove = tryFastWriteEntityNbtPath(
                level, e, path, StorageOpKind.REMOVE, null, null, 0, false, macroArgs, params);
        if (fastRemove >= 0) {
            if (fastRemove == 1) {
                state.invalidateCssCache();
            }
            state.lastSuccess = fastRemove == 1;
            state.lastResult = fastRemove;
            return;
        }
        String dstKey = (path != null && path.hasDynamicSegments())
                ? resolveDynamicTopKey(path, macroArgs, params) : extractTopLevelKey(path);
        boolean ok = EntityNbtFilterBridge.modifyEntitySelectiveSingle(e, dstKey, true,
                working -> removeMcTagPath(level, working, path, macroArgs, params));
        if (ok) {
            state.invalidateCssCache();
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void blockDataGet(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        if (path == null || path.isEmpty()) {
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        if (tryFastReadBlockEntityScalarResult(state, level, be, path, hasScale, scale)) {
            return;
        }
        Tag found = tryFastReadBlockEntityNbtPath(level, be, path, false);
        if (found == null) {
            if (isDefinitivelyAbsentBlockEntityPath(be, path)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            String topKey = path.hasDynamicSegments() ? null : extractTopLevelKey(path);
            CompoundTag tag = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(be, level.registryAccess(), topKey);
            found = readUniqueMcTagPath(level, tag, path, null, List.of());
        }
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(tagDouble(nt) * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    public static void blockDataModify(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            double bx, double by, double bz, Object pathObj, int opOrd, int insertIdx,
            Object valExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        int ix = Mth.floor(bx);
        int iy = Mth.floor(by);
        int iz = Mth.floor(bz);
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(ix, iy, iz);
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag singleLiteral = null;
        boolean singleOwned = false;
        List<Tag> vals = null;
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        if (valExprObj instanceof LinkedNbtLiteral lit) {
            singleLiteral = lit.templateTag();
            singleOwned = lit.immutableTag();
        } else if (valExprObj instanceof NbtValueExpr.Literal lit) {
            singleLiteral = resolveCachedLiteralTag(ServerRuntimeCaches.forState(state, level), lit.value());
            singleOwned = isImmutableTag(singleLiteral);
        } else {
            NbtValueExpr valExpr = (NbtValueExpr) valExprObj;
            vals = evalMcNbtExprAll(valExpr, level, exec, x, y, z, macroArgs, params, false);
            if (vals.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            singleOwned = isFreshOwnedNbtExpr(valExpr);
        }
        // Re-set pos in case evalMcNbtExprAll read another FromBlock using TL_MUTABLE_POS
        pos.set(ix, iy, iz);
        int fastWrite = tryFastWriteBlockEntityNbtPath(
                level, pos, be, (CompiledPath) pathObj, STORAGE_OP_VALUES[opOrd],
                singleLiteral, vals, insertIdx, singleOwned, macroArgs, params);
        if (fastWrite >= 0) {
            state.lastSuccess = fastWrite == 1;
            state.lastResult = fastWrite;
            return;
        }
        final Tag fSingle = singleLiteral;
        final List<Tag> fVals = vals;
        final boolean fOwned = singleOwned;
        CompiledPath bPath = (CompiledPath) pathObj;
        StorageOpKind bOp = STORAGE_OP_VALUES[opOrd];
        String topKey = (bPath != null && bPath.hasDynamicSegments())
                ? resolveDynamicTopKey(bPath, macroArgs, params) : extractTopLevelKey(bPath);
        boolean ok = EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(level, pos, be, topKey, true, working ->
                fSingle != null
                        ? modifyMcTagPath(level, working, bPath, bOp, fSingle, insertIdx, fOwned, macroArgs, params)
                        : modifyMcTagPathAll(level, working, bPath, bOp, fVals, insertIdx, fOwned, macroArgs, params));
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void blockDataRemove(
            JitExecState state, ServerLevel level, double bx, double by, double bz, Object pathObj
    ) {
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath bPath = (CompiledPath) pathObj;
        int fastRemove = tryFastWriteBlockEntityNbtPath(
                level, pos, be, bPath, StorageOpKind.REMOVE, null, null, 0, false, null, List.of());
        if (fastRemove >= 0) {
            state.lastSuccess = fastRemove == 1;
            state.lastResult = fastRemove;
            return;
        }
        String topKey = bPath != null && !bPath.hasDynamicSegments() ? extractTopLevelKey(bPath) : null;
        boolean ok = EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(level, pos, be, topKey, true,
                working -> removeMcTagPath(level, working, bPath));
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void saveBlockEntityNbt(ServerLevel level, BlockPos pos, BlockEntity be, CompoundTag full) {
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
        BlockState bs = level.getBlockState(pos);
        //? if >=1.21.6 {
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), full);
        be.loadWithComponents(in);
        //? } else if >=1.20.5 {
        //be.loadWithComponents(full, level.registryAccess());
        //? } else {
        //be.load(full);
        //? }
        be.setChanged();
        level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
    }

    // =========================================================================
    // 2. ENTITY NBT FAST-PATHS & FILTERED SERIALIZATION
    // =========================================================================

    static String extractTopLevelKey(CompiledPath path) {
        if (path == null || path.isEmpty()) return null;
        String raw = path.rawPath();
        if (raw != null && !raw.isEmpty() && raw.charAt(0) == '\'') {
            return EntityNbtFilterBridge.extractTopLevelKey(raw);
        }
        if (path.segments().get(0) instanceof CompiledPath.PathSegment.FieldKey fk) {
            String key = fk.key();
            return (key == null || key.isEmpty()) ? null : key;
        }
        return null;
    }

    static Set<String> extractTopLevelKeysForMatch(CompiledPath path) {
        if (path == null) return null;
        if (path.isEmpty()) return Set.of();
        String single = extractTopLevelKey(path);
        if (single != null) return Set.of(single);
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            if (segs.size() == 1) {
                return fc.filter().keySet();
            }
            if (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk && fk.key() != null && !fk.key().isEmpty()) {
                LinkedHashSet<String> merged = new LinkedHashSet<>(fc.filter().keySet());
                merged.add(fk.key());
                return merged;
            }
        }
        return EntityNbtFilterBridge.extractTopLevelKeysForMatch(path.rawPath());
    }

    static CompoundTag saveEntityForDataExists(Entity entity, CompiledPath path) {
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return EntityNbtFilterBridge.saveUnfiltered(entity);
        }
        if (keys.isEmpty()) {
            if (entity instanceof AbstractVillager) {
                return EntityNbtFilterBridge.saveFilteredForRead(entity, Set.of());
            }
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return EntityNbtFilterBridge.saveForTopKey(entity, keys.iterator().next());
        }
        return EntityNbtFilterBridge.saveFilteredForRead(entity, keys);
    }

    static CompoundTag saveEntityForCompiledPath(Entity entity, CompiledPath path) {
        return saveEntityForCompiledPath(entity, path, null, List.of());
    }

    static CompoundTag saveEntityForCompiledPath(
            Entity entity, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        String single = extractTopLevelKey(path);
        if (single == null && path != null && path.hasDynamicSegments()) {
            single = resolveDynamicTopKey(path, macroArgs, paramNames);
        }
        if (single != null) {
            return EntityNbtFilterBridge.saveForTopKey(entity, single);
        }
        if (path != null && path.segments().size() >= 2
                && path.segments().get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc
                && path.segments().get(1) instanceof CompiledPath.PathSegment.FieldKey fk
                && fk.key() != null && !fk.key().isEmpty()) {
            if (fc.filter().isEmpty()) {
                return EntityNbtFilterBridge.saveForTopKey(entity, fk.key());
            }
            LinkedHashSet<String> merged = new LinkedHashSet<>(fc.filter().keySet());
            merged.add(fk.key());
            return merged.size() == 1
                    ? EntityNbtFilterBridge.saveForTopKey(entity, merged.iterator().next())
                    : EntityNbtFilterBridge.saveFilteredForRead(entity, merged);
        }
        return EntityNbtFilterBridge.saveUnfiltered(entity);
    }

    private static void preserveEntityFastReadSideEffects(Entity e) {
        if (e instanceof AbstractVillager v && v.level() != null && !v.level().isClientSide()) {
            v.getOffers();
        }
    }

    static boolean isDirectEntityDataPath(
            CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty()) return false;
        if (!(path.segments().get(0) instanceof CompiledPath.PathSegment.FieldKey fk) || !"data".equals(fk.key())) {
            return false;
        }
        return !hasInjectedDynamicSegment(path, macroArgs, paramNames);
    }

    /**
     * Strictly read-only navigation of an entity's {@code data} compound ({@code Entity.customData} /
     * {@code Marker.data}) starting from {@code path}, returning {@code null} on miss without
     * running {@code saveWithoutId} or deep-copying the backing compound.
     * Caller MUST already have verified {@link #isDirectEntityDataPath} and
     * {@link EntityNbtFilterBridge#hasDirectEntityDataKey(Entity)}.
     */
    static Tag readEntityCustomDataPathReadOnly(
            ServerLevel level, Entity e, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        preserveEntityFastReadSideEffects(e);
        CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
        if (customTag == null) {
            return null;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.size() == 1) {
            return customTag;
        }
        return findFirstComplexMatch(level, customTag, segs, 1, macroArgs, paramNames);
    }

    static List<Tag> readAllEntityCustomDataDirect(
            ServerLevel level, Entity e, CompiledPath path, boolean copyMutable,
            Object[] macroArgs, List<String> paramNames
    ) {
        preserveEntityFastReadSideEffects(e);
        CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
        if (customTag == null) {
            return List.of();
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.size() == 1) {
            return List.of(copyMutable ? customTag.copy() : customTag);
        }
        if (!hasMultiMatchSegmentFrom(segs, 1)) {
            Tag single = readDeterministicPathFrom(level, customTag, segs, 1, macroArgs, paramNames);
            if (single == null) return List.of();
            return List.of((copyMutable && !isImmutableTag(single)) ? single.copy() : single);
        }
        List<Tag> out = new ArrayList<>(4);
        collectAllComplexMatches(level, customTag, segs, 1, macroArgs, paramNames, out);
        return copyMutable ? copyTagList(out) : out;
    }

    static Boolean tryFastEntityDataExists(Entity e, CompiledPath path) {
        return tryFastEntityDataExists(null, e, path, null, List.of());
    }

    static Boolean tryFastEntityDataExists(
            ServerLevel level, Entity e, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (e == null || path == null) return null;
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        if (isDirectEntityDataPath(path, macroArgs, paramNames)) {
            if (!EntityNbtFilterBridge.hasDirectEntityDataKey(e) || !EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                return null;
            }
            preserveEntityFastReadSideEffects(e);
            CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
            if (customTag == null) {
                return Boolean.FALSE;
            }
            if (segs.size() == 1) {
                return Boolean.TRUE;
            }
            return findFirstComplexMatch(level, customTag, segs, 1, macroArgs, paramNames) != null;
        }
        if (segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            if (fc.filter().isEmpty()) {
                if (segs.size() == 1) {
                    return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
                }
            } else if (fc.filter().size() == 1 && fc.filter().containsKey("data")
                    && !hasInjectedDynamicSegment(path, macroArgs, paramNames)
                    && EntityNbtFilterBridge.hasDirectEntityDataKey(e)
                    && EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                if (segs.size() == 1
                        || (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "data".equals(fk1.key()))) {
                    preserveEntityFastReadSideEffects(e);
                    CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
                    if (customTag == null) {
                        return Boolean.FALSE;
                    }
                    CompoundTag rootFilter = resolveFilterTag(level, fc, fc.filter());
                    Tag expectedData = rootFilter.get("data");
                    if (expectedData == null || !NbtUtils.compareNbt(expectedData, customTag, true)) {
                        return Boolean.FALSE;
                    }
                    if (segs.size() <= 2) {
                        return Boolean.TRUE;
                    }
                    return findFirstComplexMatch(level, customTag, segs, 2, macroArgs, paramNames) != null;
                }
            }
        }
        if (path.hasDynamicSegments()) {
            return null;
        }
        if (segs.size() == 2
                && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0
                && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            return switch (k0.key()) {
                case "Pos", "Motion" -> idx.index() >= -3 && idx.index() <= 2;
                case "Rotation" -> idx.index() >= -2 && idx.index() <= 1;
                default -> null;
            };
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk) {
            if (!EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                return null;
            }
            Boolean res = switch (fk.key()) {
                //? if >=1.21.5 {
                case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air",
                     "PortalCooldown", "UUID", "fall_distance" -> Boolean.TRUE;
                //? } else {
                //case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air",
                //     "PortalCooldown", "UUID", "FallDistance" -> Boolean.TRUE;
                //? }
                case "NoGravity" -> e.isNoGravity();
                case "Silent" -> e.isSilent();
                case "Glowing" -> e.hasGlowingTag();
                case "CustomNameVisible" -> e.isCustomNameVisible();
                case "CustomName" -> e.getCustomName() != null;
                case "TicksFrozen" -> e.getTicksFrozen() > 0;
                case "Tags" -> !e.getTags().isEmpty();
                case "Health", "HurtTime", "DeathTime", "HurtByTimestamp", "AbsorptionAmount", "FallFlying" ->
                        (e instanceof LivingEntity) ? Boolean.TRUE : null;
                case "NoAI" -> (e instanceof Mob m) ? m.isNoAi() : null;
                case "LeftHanded", "CanPickUpLoot", "PersistenceRequired" ->
                        (e instanceof Mob) ? Boolean.TRUE : null;
                case "Age" -> (e instanceof AgeableMob || e instanceof ItemEntity) ? Boolean.TRUE : null;
                case "Sitting" -> (e instanceof TamableAnimal) ? Boolean.TRUE : null;
                case "Owner" -> {
                    if (e instanceof TamableAnimal ta) {
                        //? if >=1.21.5 {
                        yield ta.getOwnerReference() != null;
                        //? } else {
                        //yield ta.getOwnerUUID() != null;
                        //? }
                    }
                    yield null;
                }
                case "SelectedItemSlot" -> (e instanceof Player);
                case "SelectedItem" -> (e instanceof Player p) ? !p.getMainHandItem().isEmpty() : Boolean.FALSE;
                case "Item" -> (e instanceof ItemEntity ie) ? !ie.getItem().isEmpty() : null;
                case "playerGameType" -> (e instanceof ServerPlayer);
                case "interpolation_duration", "teleport_duration", "view_range",
                     "shadow_radius", "shadow_strength", "width", "height",
                     "glow_color_override", "billboard" -> (e instanceof Display) ? Boolean.TRUE : null;
                default -> null;
            };
            if (res != null) {
                preserveEntityFastReadSideEffects(e);
            }
            return res;
        }
        //? if >=1.20.5 {
        if (segs.size() >= 2 && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0) {
            String top = k0.key();
            if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
                ItemStack stack = resolveEntityItemStackFast(e, top);
                if (stack != null) {
                    if (stack.isEmpty()) return Boolean.FALSE;
                    if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1) {
                        if ("id".equals(k1.key()) || "count".equals(k1.key())) {
                            return Boolean.TRUE;
                        }
                    }
                    if (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                        int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of());
                        if (cnt >= 0) return cnt > 0;
                    }
                }
            }
            //? if >=1.21.6 {
            if ("equipment".equals(top) && e instanceof LivingEntity living
                    && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
                EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
                if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                    return Boolean.FALSE;
                }
                ItemStack stack = living.getItemBySlot(slot);
                if (stack == null || stack.isEmpty()) return Boolean.FALSE;
                if (segs.size() == 2) return Boolean.TRUE;
                if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2) {
                    if ("id".equals(k2.key()) || "count".equals(k2.key())) {
                        return Boolean.TRUE;
                    }
                }
                if (segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                    int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of());
                    if (cnt >= 0) return cnt > 0;
                }
            }
            //? }
        }
        //? }
        return null;
    }

    /**
     * Fast count path for {@link EntityRuntimeOps#entityDataCount} supporting complex
     * {@code data} paths, root {@code {data:{...}}} filters, and single-component item checks
     * without invoking {@code saveWithoutId} or deep-copying entity NBT.
     *
     * @return exact match count ({@code >= 0}), or {@code -1} to fall back.
     */
    static int tryFastEntityDataCount(
            ServerLevel level, Entity e, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (e == null || path == null) return -1;
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) {
            return (e instanceof AbstractVillager) ? -1 : 1;
        }
        if (isDirectEntityDataPath(path, macroArgs, paramNames)) {
            if (!EntityNbtFilterBridge.hasDirectEntityDataKey(e) || !EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                return -1;
            }
            preserveEntityFastReadSideEffects(e);
            CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
            if (customTag == null) {
                return 0;
            }
            if (segs.size() == 1) {
                return 1;
            }
            return countComplexMatches(level, customTag, segs, 1, macroArgs, paramNames);
        }
        if (segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc
                && fc.filter().size() == 1 && fc.filter().containsKey("data")
                && !hasInjectedDynamicSegment(path, macroArgs, paramNames)
                && EntityNbtFilterBridge.hasDirectEntityDataKey(e)
                && EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
            if (segs.size() == 1
                    || (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "data".equals(fk1.key()))) {
                preserveEntityFastReadSideEffects(e);
                CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
                if (customTag == null) {
                    return 0;
                }
                CompoundTag rootFilter = resolveFilterTag(level, fc, fc.filter());
                Tag expectedData = rootFilter.get("data");
                if (expectedData == null || !NbtUtils.compareNbt(expectedData, customTag, true)) {
                    return 0;
                }
                if (segs.size() <= 2) {
                    return 1;
                }
                return countComplexMatches(level, customTag, segs, 2, macroArgs, paramNames);
            }
        }
        if (path.hasDynamicSegments()) {
            return -1;
        }
        //? if >=1.20.5 {
        if (segs.size() >= 2 && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0) {
            String top = k0.key();
            if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
                ItemStack stack = resolveEntityItemStackFast(e, top);
                if (stack != null && !stack.isEmpty()
                        && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                    int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of());
                    if (cnt >= 0) return cnt;
                }
            }
            //? if >=1.21.6 {
            if ("equipment".equals(top) && e instanceof LivingEntity living
                    && segs.size() >= 3
                    && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey
                    && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
                if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                    return 0;
                }
                ItemStack stack = living.getItemBySlot(slot);
                if (stack == null || stack.isEmpty()) return 0;
                int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of());
                if (cnt >= 0) return cnt;
            }
            //? }
        }
        //? }
        if (!hasMultiMatchSegment(segs)) {
            Boolean exists = tryFastEntityDataExists(level, e, path, macroArgs, paramNames);
            if (exists != null) return exists ? 1 : 0;
        }
        return -1;
    }

    //? if >=1.20.5 {
    private static ResolvedComponentKey resolveComponentKey(ServerLevel level, String compKey) {
        if (compKey == null || compKey.isEmpty()) return ResolvedComponentKey.INVALID;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        ResolvedComponentKey cached = caches.dataComponentKeys.get(compKey);
        if (cached != null) return cached;
        boolean removed = compKey.charAt(0) == '!';
        String idStr = removed ? compKey.substring(1) : compKey;
        ResolvedComponentKey resolved = ResolvedComponentKey.INVALID;
        if (idStr.indexOf(':') >= 0) {
            net.minecraft.resources.Identifier id = McIds.tryParse(idStr);
            if (id != null && idStr.equals(id.toString())) {
                DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(id).orElse(null);
                if (type != null && !type.isTransient()) {
                    resolved = new ResolvedComponentKey(type, removed, true);
                }
            }
        }
        caches.dataComponentKeys.put(compKey, resolved);
        return resolved;
    }

    @SuppressWarnings("unchecked")
    private static Tag encodeSingleDataComponent(
            ServerLevel level, Entity owner, DataComponentType<?> type, Object value
    ) {
        Codec<Object> codec = (Codec<Object>) type.codec();
        if (codec == null) return null;
        HolderLookup.Provider registries = level != null ? level.registryAccess()
                : (owner != null ? owner.registryAccess() : null);
        if (registries == null) return null;
        DataResult<Tag> res = codec.encodeStart(EntityNbtFilterBridge.getOrCreateRegistryOps(registries), value);
        return res.result().orElse(null);
    }

    /**
     * Evaluates {@code components.<compKey>[.<subpath>]} match count directly from {@code stack}'s
     * {@link DataComponentPatch} without invoking {@code saveWithoutId} or encoding unrelated components.
     * For presence checks ending right at {@code components.<compKey>}, performs ZERO codec encoding.
     *
     * @return exact match count ({@code >= 0}), or {@code -1} to fall back.
     */
    private static int tryFastItemStackComponentCount(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (stack == null || stack.isEmpty()) return 0;
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return 0;
        if (segs.size() < baseIdx + 2) return -1;
        if (!(segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey compField)) return -1;
        String compKey = compField.key();
        if ("minecraft:custom_data".equals(compKey)) {
            Optional<? extends CustomData> patchOpt = patch.get(DataComponents.CUSTOM_DATA);
            CustomData cd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            if (cd == null) return 0;
            if (segs.size() == baseIdx + 2) return 1;
            return countComplexMatches(level, readCustomDataUnsafe(cd), segs, baseIdx + 2, macroArgs, paramNames);
        }
        if (compKey.indexOf(':') < 0) return -1;
        ResolvedComponentKey rk = resolveComponentKey(level, compKey);
        if (!rk.valid()) return 0;
        Optional<?> opt = patch.get(rk.type());
        if (opt == null) return 0;
        if (rk.removed()) {
            if (opt.isPresent()) return 0;
            if (segs.size() == baseIdx + 2) return 1;
            return countComplexMatches(level, EMPTY_COMPOUND, segs, baseIdx + 2, macroArgs, paramNames);
        }
        if (opt.isEmpty()) return 0;
        if (segs.size() == baseIdx + 2) {
            return 1;
        }
        Tag encoded = encodeSingleDataComponent(level, owner, rk.type(), opt.get());
        if (encoded == null) return -1;
        return countComplexMatches(level, encoded, segs, baseIdx + 2, macroArgs, paramNames);
    }

    /**
     * Reads a single {@code components.<compKey>[.<subpath>]} value directly from {@code stack}
     * without encoding sibling components. Returns {@link #AMBIGUOUS_MATCH} when the component/path
     * is definitively absent, {@code null} to fall back, or the matched {@link Tag}.
     */
    private static Tag tryFastReadItemStackComponentTag(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx, boolean copyMutable, boolean uniqueOnly
    ) {
        if (stack == null || stack.isEmpty()) return AMBIGUOUS_MATCH;
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return AMBIGUOUS_MATCH;
        if (segs.size() < baseIdx + 2) return null;
        if (!(segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey compField)) return null;
        String compKey = compField.key();
        Tag compTag;
        boolean freshOwned;
        if ("minecraft:custom_data".equals(compKey)) {
            Optional<? extends CustomData> patchOpt = patch.get(DataComponents.CUSTOM_DATA);
            CustomData cd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            if (cd == null) return AMBIGUOUS_MATCH;
            compTag = readCustomDataUnsafe(cd);
            freshOwned = false;
        } else {
            if (compKey.indexOf(':') < 0) return null;
            ResolvedComponentKey rk = resolveComponentKey(level, compKey);
            if (!rk.valid()) return AMBIGUOUS_MATCH;
            Optional<?> opt = patch.get(rk.type());
            if (opt == null) return AMBIGUOUS_MATCH;
            if (rk.removed()) {
                if (opt.isPresent()) return AMBIGUOUS_MATCH;
                compTag = new CompoundTag();
                freshOwned = true;
            } else {
                if (opt.isEmpty()) return AMBIGUOUS_MATCH;
                compTag = encodeSingleDataComponent(level, owner, rk.type(), opt.get());
                if (compTag == null) return null;
                freshOwned = true;
            }
        }
        if (segs.size() == baseIdx + 2) {
            return (!freshOwned && copyMutable && !isImmutableTag(compTag)) ? compTag.copy() : compTag;
        }
        Tag found;
        if (!hasMultiMatchSegmentFrom(segs, baseIdx + 2)) {
            found = readDeterministicPathFrom(level, compTag, segs, baseIdx + 2, null, List.of());
        } else if (uniqueOnly) {
            Tag[] holder = new Tag[1];
            collectUniqueComplexMatch(level, compTag, segs, baseIdx + 2, null, List.of(), holder);
            found = holder[0] == AMBIGUOUS_MATCH ? null : holder[0];
        } else {
            return null;
        }
        if (found == null) return AMBIGUOUS_MATCH;
        return (!freshOwned && copyMutable && !isImmutableTag(found)) ? found.copy() : found;
    }

    private static boolean isDefinitivelyAbsentEntityComponentPath(ServerLevel level, Entity e, CompiledPath path) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) return false;
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return false;
        String top = k0.key();
        if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
            ItemStack stack = resolveEntityItemStackFast(e, top);
            if (stack == null) return false;
            if (stack.isEmpty()) return true;
            if (segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                return tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of()) == 0;
            }
            return false;
        }
        //? if >=1.21.6 {
        if ("equipment".equals(top) && e instanceof LivingEntity living
                && segs.size() >= 4 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) return true;
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return true;
            return tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of()) == 0;
        }
        //? }
        return false;
    }
    //? }

    //? if >=1.20.5 {
    private static ItemStack resolveEntityItemStackFast(Entity e, String topKey) {
        if ("SelectedItem".equals(topKey) && e instanceof Player p) {
            return p.getMainHandItem();
        }
        if ("Item".equals(topKey) && e instanceof ItemEntity ie) {
            return ie.getItem();
        }
        if ("item".equals(topKey) && e instanceof Display.ItemDisplay id) {
            SlotAccess sa = id.getSlot(0);
            return sa != null ? sa.get() : ItemStack.EMPTY;
        }
        return null;
    }
    //? }

    static boolean isDefinitivelyAbsentBlockEntityPath(BlockEntity be, CompiledPath path) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return false;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return false;
        }
        String top = fk.key();
        if (be instanceof BaseContainerBlockEntity bcb) {
            if (LockCode.TAG_LOCK.equals(top) && EntityNbtFilterBridge.isContainerUnlocked(bcb)) {
                return true;
            }
            if ("CustomName".equals(top) && bcb.getCustomName() == null) {
                return true;
            }
            if ("Items".equals(top) && (containerSavesEmptyItems(be) || be instanceof ShulkerBoxBlockEntity)) {
                if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
                    return true;
                }
                if (bcb.isEmpty()) {
                    if (segs.size() >= 2) {
                        return true;
                    }
                    if (be instanceof ShulkerBoxBlockEntity) {
                        return true;
                    }
                }
            }
        }
        if (be instanceof RandomizableContainer rc) {
            var loot = rc.getLootTable();
            if ("LootTable".equals(top)) {
                return loot == null;
            }
            if ("LootTableSeed".equals(top)) {
                return loot == null || rc.getLootTableSeed() == 0L;
            }
            if ("Items".equals(top) && be instanceof RandomizableContainerBlockEntity) {
                if (loot != null) {
                    return true;
                }
                if (segs.size() >= 2 && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                        && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
                    int slot = sb.value() & 0xFF;
                    if (slot < 0 || slot >= rc.getContainerSize()) {
                        return true;
                    }
                    ItemStack stack = rc.getItem(slot);
                    if (stack.isEmpty()) {
                        return true;
                    }
                    //? if >=1.20.5 {
                    if (segs.size() >= 4
                            && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                        ServerLevel sl = be.getLevel() instanceof ServerLevel l ? l : null;
                        int cnt = tryFastItemStackComponentCount(sl, null, stack, segs, 2, null, List.of());
                        if (cnt >= 0) {
                            return cnt == 0;
                        }
                    }
                    //? }
                }
            }
        }
        return false;
    }

    static Tag tryFastReadBlockEntityNbtPath(ServerLevel level, BlockEntity be, CompiledPath path, boolean copyMutable) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return null;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return null;
        }
        String top = fk.key();
        if (be instanceof RandomizableContainer rc) {
            if ("LootTable".equals(top) && segs.size() == 1) {
                var loot = rc.getLootTable();
                if (loot == null) return null;
                //? if >=1.21.11 {
                return StringTag.valueOf(loot.identifier().toString());
                //? } else if >=1.20.5 {
                //return StringTag.valueOf(loot.location().toString());
                //? } else {
                //return StringTag.valueOf(loot.toString());
                //? }
            }
            if ("LootTableSeed".equals(top) && segs.size() == 1) {
                if (rc.getLootTable() == null) return null;
                long seed = rc.getLootTableSeed();
                return seed == 0L ? null : LongTag.valueOf(seed);
            }
            //? if >=1.20.5 {
            if ("Items".equals(top) && be instanceof RandomizableContainerBlockEntity && rc.getLootTable() == null
                    && segs.size() >= 3
                    && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                    && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
                int slot = sb.value() & 0xFF;
                if (slot < 0 || slot >= rc.getContainerSize()) return null;
                ItemStack stack = rc.getItem(slot);
                if (stack.isEmpty()) return null;
                if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2) {
                    if ("id".equals(k2.key())) {
                        return StringTag.valueOf(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                    }
                    if ("count".equals(k2.key())) {
                        return IntTag.valueOf(stack.getCount());
                    }
                    if ("Slot".equals(k2.key())) {
                        return ByteTag.valueOf((byte) slot);
                    }
                }
                if (segs.size() >= 4
                        && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                    Tag res = tryFastReadItemStackComponentTag(level, null, stack, segs, 2, copyMutable, false);
                    if (res != null && res != AMBIGUOUS_MATCH) return res;
                    return null;
                }
            }
            //? }
        }
        if (be instanceof CommandBlockEntity cbe && segs.size() == 1) {
            BaseCommandBlock cb = cbe.getCommandBlock();
            return switch (top) {
                case "Command" -> StringTag.valueOf(cb.getCommand());
                case "auto" -> ByteTag.valueOf(cbe.isAutomatic());
                case "powered" -> ByteTag.valueOf(cbe.isPowered());
                case "conditionMet" -> ByteTag.valueOf(cbe.wasConditionMet());
                case "SuccessCount" -> IntTag.valueOf(cb.getSuccessCount());
                case "TrackOutput" -> ByteTag.valueOf(cb.isTrackOutput());
                default -> null;
            };
        }
        if (be instanceof SignBlockEntity sbe && segs.size() == 1 && "is_waxed".equals(top)) {
            return ByteTag.valueOf(sbe.isWaxed());
        }
        return null;
    }

    private static boolean containerSavesEmptyItems(BlockEntity be) {
        return be instanceof ChestBlockEntity
                || be instanceof BarrelBlockEntity
                || be instanceof DispenserBlockEntity
                || be instanceof HopperBlockEntity
                || be instanceof AbstractFurnaceBlockEntity
                || be instanceof BrewingStandBlockEntity;
    }

    static Integer tryFastBlockDataExists(BlockEntity be, CompiledPath path) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return null;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            Map<String, NbtValue> filter = fc.filter();
            if (filter.isEmpty()) {
                return segs.size() == 1 ? 1 : null;
            }
            if (be instanceof BaseContainerBlockEntity bcb) {
                if (filter.containsKey(LockCode.TAG_LOCK) && EntityNbtFilterBridge.isContainerUnlocked(bcb)) {
                    return 0;
                }
                if (filter.containsKey("CustomName") && bcb.getCustomName() == null) {
                    return 0;
                }
                if (filter.containsKey("Items")) {
                    if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
                        return 0;
                    }
                    if (be instanceof ShulkerBoxBlockEntity && bcb.isEmpty()) {
                        return 0;
                    }
                }
            }
            if (be instanceof RandomizableContainer rc) {
                if (filter.containsKey("LootTable") && rc.getLootTable() == null) {
                    return 0;
                }
                if (filter.containsKey("LootTableSeed")
                        && (rc.getLootTable() == null || rc.getLootTableSeed() == 0L)) {
                    return 0;
                }
            }
            return null;
        }
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return null;
        }
        String top = fk.key();
        if (be instanceof CommandBlockEntity && segs.size() == 1) {
            return switch (top) {
                case "Command", "auto", "powered", "conditionMet", "SuccessCount", "TrackOutput" -> 1;
                default -> null;
            };
        }
        if (be instanceof SignBlockEntity && segs.size() == 1 && "is_waxed".equals(top)) {
            return 1;
        }
        if (be instanceof BaseContainerBlockEntity bcb) {
            if (LockCode.TAG_LOCK.equals(top)) {
                LockCode lock = EntityNbtFilterBridge.getContainerLockKey(bcb);
                if (lock != null) {
                    if (EntityNbtFilterBridge.isLockAbsent(lock)) {
                        return 0;
                    }
                    if (segs.size() == 1) {
                        return 1;
                    }
                }
            }
            if ("CustomName".equals(top)) {
                if (bcb.getCustomName() == null) {
                    return 0;
                }
                if (segs.size() == 1) {
                    return 1;
                }
            }
            if ("Items".equals(top) && (containerSavesEmptyItems(be) || be instanceof ShulkerBoxBlockEntity)) {
                if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
                    return 0;
                }
                if (bcb.isEmpty()) {
                    if (segs.size() == 1) {
                        return containerSavesEmptyItems(be) ? 1 : 0;
                    }
                    return 0;
                }
            }
        }
        if (be instanceof RandomizableContainer rc) {
            if ("LootTable".equals(top) && segs.size() == 1) {
                return rc.getLootTable() != null ? 1 : 0;
            }
            if ("LootTableSeed".equals(top) && segs.size() == 1) {
                return (rc.getLootTable() != null && rc.getLootTableSeed() != 0L) ? 1 : 0;
            }
            if ("Items".equals(top) && be instanceof RandomizableContainerBlockEntity) {
                if (rc.getLootTable() != null) {
                    return 0;
                }
                if (segs.size() == 1) {
                    if (containerSavesEmptyItems(be)) {
                        return 1;
                    }
                    if (be instanceof ShulkerBoxBlockEntity) {
                        for (int i = 0, n = rc.getContainerSize(); i < n; i++) {
                            if (!rc.getItem(i).isEmpty()) {
                                return 1;
                            }
                        }
                        return 0;
                    }
                    return null;
                }
                if (segs.size() >= 2 && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                        && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
                    int slot = sb.value() & 0xFF;
                    if (slot < 0 || slot >= rc.getContainerSize()) {
                        return 0;
                    }
                    ItemStack stack = rc.getItem(slot);
                    if (stack.isEmpty()) {
                        return 0;
                    }
                    if (segs.size() == 2) {
                        return 1;
                    }
                    //? if >=1.20.5 {
                    if (segs.size() >= 4
                            && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                        ServerLevel sl = be.getLevel() instanceof ServerLevel l ? l : null;
                        int cnt = tryFastItemStackComponentCount(sl, null, stack, segs, 2, null, List.of());
                        if (cnt >= 0) {
                            return cnt;
                        }
                    }
                    //? }
                }
            }
        }
        return null;
    }

    /**
     * Unified BlockEntity single-tag read entry (fast direct lens -> definitive absence ->
     * single-key {@code FilteringValueOutput} -> unfiltered fallback for empty/root paths).
     */
    static Tag readBlockEntityPathSingle(
            ServerLevel level, BlockEntity be, CompiledPath path, boolean copyMutable,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty()) {
            return saveBlockEntityFullMetadata(level, be);
        }
        if (!path.hasDynamicSegments()) {
            Tag fast = tryFastReadBlockEntityNbtPath(level, be, path, copyMutable);
            if (fast != null) return fast;
            if (isDefinitivelyAbsentBlockEntityPath(be, path)) return null;
            String topKey = extractTopLevelKey(path);
            CompoundTag tag = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(be, level.registryAccess(), topKey);
            return readMcTagPath(level, tag, path, macroArgs, paramNames);
        }
        String topKey = resolveDynamicTopKey(path, macroArgs, paramNames);
        CompoundTag tag = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(be, level.registryAccess(), topKey);
        return readMcTagPath(level, tag, path, macroArgs, paramNames);
    }

    /**
     * Unified BlockEntity multi-tag read entry ({@code data modify ... from block ...}).
     */
    static List<Tag> readBlockEntityPathAll(
            ServerLevel level, BlockEntity be, CompiledPath path, boolean copyMutable,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty()) {
            return List.of(saveBlockEntityFullMetadata(level, be));
        }
        if (!path.hasDynamicSegments()) {
            Tag fast = tryFastReadBlockEntityNbtPath(level, be, path, copyMutable);
            if (fast != null) return List.of(fast);
            if (isDefinitivelyAbsentBlockEntityPath(be, path)) return List.of();
            String topKey = extractTopLevelKey(path);
            CompoundTag tag = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(be, level.registryAccess(), topKey);
            return readAllMcTagPath(level, tag, path, macroArgs, paramNames);
        }
        String topKey = resolveDynamicTopKey(path, macroArgs, paramNames);
        CompoundTag tag = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(be, level.registryAccess(), topKey);
        return readAllMcTagPath(level, tag, path, macroArgs, paramNames);
    }

    private static String resolveDynamicTopKey(
            CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty()) return null;
        CompiledPath.PathSegment seg0 = path.segments().get(0);
        if (seg0 instanceof CompiledPath.PathSegment.FieldKey fk) {
            return (fk.key() == null || fk.key().isEmpty()) ? null : fk.key();
        }
        if (seg0 instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            return (k == null || k.isEmpty()) ? null : k;
        }
        return null;
    }

    /**
     * Zero-allocation scalar/length fast reader for {@code data get entity <target> <path> [scale]}.
     * Populates {@code state.lastSuccess}/{@code state.lastResult} directly without boxing
     * {@link ListTag}, {@link DoubleTag}, {@link FloatTag}, {@link IntTag}, or {@link StringTag},
     * and short-circuits definitive absences without falling back to {@code saveWithoutId}.
     *
     * @return {@code true} if handled definitively (hit or definitive miss), {@code false} to fall back.
     */
    private static boolean tryFastReadEntityScalarResult(
            JitExecState state, ServerLevel level, Entity e, CompiledPath path, boolean hasScale, double scale
    ) {
        if (!EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
            return false;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty() || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return false;
        }
        String k = fk.key();
        if ("data".equals(k)) {
            if (!EntityNbtFilterBridge.hasDirectEntityDataKey(e)) return false;
            CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
            if (customTag == null) {
                preserveEntityFastReadSideEffects(e);
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            if (segs.size() == 1) {
                preserveEntityFastReadSideEffects(e);
                return finishDataGetFromTag(state, customTag, hasScale, scale);
            }
            Tag found;
            if (!hasMultiMatchSegmentFrom(segs, 1)) {
                found = readDeterministicPathFrom(level, customTag, segs, 1, null, List.of());
            } else {
                Tag[] holder = new Tag[1];
                collectUniqueComplexMatch(level, customTag, segs, 1, null, List.of(), holder);
                found = holder[0] == AMBIGUOUS_MATCH ? null : holder[0];
            }
            preserveEntityFastReadSideEffects(e);
            return finishDataGetFromTag(state, found, hasScale, scale);
        }
        if (segs.size() == 1) {
            switch (k) {
                case "Pos", "Motion" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    state.lastSuccess = true; state.lastResult = 3; return true;
                }
                case "Rotation" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    state.lastSuccess = true; state.lastResult = 2; return true;
                }
                case "UUID" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    state.lastSuccess = true; state.lastResult = 4; return true;
                }
                case "Tags" -> {
                    preserveEntityFastReadSideEffects(e);
                    int sz = e.getTags().size();
                    if (sz == 0 || hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    state.lastSuccess = true; state.lastResult = sz; return true;
                }
                case "OnGround" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, e.onGround() ? 1.0 : 0.0, hasScale, scale);
                }
                case "Invulnerable" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, e.isInvulnerable() ? 1.0 : 0.0, hasScale, scale);
                }
                case "NoGravity" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (!e.isNoGravity()) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, 1.0, hasScale, scale);
                }
                case "Silent" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (!e.isSilent()) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, 1.0, hasScale, scale);
                }
                case "Glowing" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (!e.hasGlowingTag()) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, 1.0, hasScale, scale);
                }
                case "CustomNameVisible" -> {
                    preserveEntityFastReadSideEffects(e);
                    if (!e.isCustomNameVisible()) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, 1.0, hasScale, scale);
                }
                case "CustomName" -> {
                    if (e.getCustomName() == null) {
                        preserveEntityFastReadSideEffects(e);
                        state.lastSuccess = false; state.lastResult = 0; return true;
                    }
                    return false;
                }
                case "Fire" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, (short) e.getRemainingFireTicks(), hasScale, scale);
                }
                case "Air" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, (short) e.getAirSupply(), hasScale, scale);
                }
                case "PortalCooldown" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, e.getPortalCooldown(), hasScale, scale);
                }
                case "TicksFrozen" -> {
                    preserveEntityFastReadSideEffects(e);
                    int tf = e.getTicksFrozen();
                    if (tf <= 0) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, tf, hasScale, scale);
                }
                //? if >=1.21.5 {
                case "fall_distance" -> {
                    preserveEntityFastReadSideEffects(e);
                    return finishDataGetNumeric(state, e.fallDistance, hasScale, scale);
                }
                //? } else {
                //case "FallDistance" -> {
                //    preserveEntityFastReadSideEffects(e);
                //    return finishDataGetNumeric(state, e.fallDistance, hasScale, scale);
                //}
                //? }
                case "Health" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, le.getHealth(), hasScale, scale);
                    }
                    return false;
                }
                case "HurtTime" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, (short) le.hurtTime, hasScale, scale);
                    }
                    return false;
                }
                case "DeathTime" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, (short) le.deathTime, hasScale, scale);
                    }
                    return false;
                }
                case "HurtByTimestamp" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, le.getLastHurtByMobTimestamp(), hasScale, scale);
                    }
                    return false;
                }
                case "AbsorptionAmount" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, le.getAbsorptionAmount(), hasScale, scale);
                    }
                    return false;
                }
                case "FallFlying" -> {
                    if (e instanceof LivingEntity le) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, le.isFallFlying() ? 1.0 : 0.0, hasScale, scale);
                    }
                    return false;
                }
                case "NoAI" -> {
                    if (e instanceof Mob m) {
                        preserveEntityFastReadSideEffects(e);
                        if (!m.isNoAi()) { state.lastSuccess = false; state.lastResult = 0; return true; }
                        return finishDataGetNumeric(state, 1.0, hasScale, scale);
                    }
                    return false;
                }
                case "LeftHanded" -> {
                    if (e instanceof Mob m) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, m.isLeftHanded() ? 1.0 : 0.0, hasScale, scale);
                    }
                    return false;
                }
                case "CanPickUpLoot" -> {
                    if (e instanceof Mob m) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, m.canPickUpLoot() ? 1.0 : 0.0, hasScale, scale);
                    }
                    return false;
                }
                case "PersistenceRequired" -> {
                    if (e instanceof Mob m) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, m.isPersistenceRequired() ? 1.0 : 0.0, hasScale, scale);
                    }
                    return false;
                }
                case "Age" -> {
                    if (e instanceof AgeableMob am) {
                        preserveEntityFastReadSideEffects(e);
                        return finishDataGetNumeric(state, am.getAge(), hasScale, scale);
                    }
                    if (e instanceof ItemEntity ie) {
                        return finishDataGetNumeric(state, (short) ie.getAge(), hasScale, scale);
                    }
                    return false;
                }
                case "Sitting" -> {
                    if (e instanceof TamableAnimal ta) {
                        return finishDataGetNumeric(state, ta.isOrderedToSit() ? 1.0 : 0.0, hasScale, scale);
                    }
                    return false;
                }
                case "Owner" -> {
                    if (e instanceof TamableAnimal ta) {
                        //? if >=1.21.5 {
                        boolean hasOwner = ta.getOwnerReference() != null;
                        //? } else {
                        //boolean hasOwner = ta.getOwnerUUID() != null;
                        //? }
                        if (!hasOwner || hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                        state.lastSuccess = true; state.lastResult = 4; return true;
                    }
                    return false;
                }
                case "interpolation_duration" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration(), hasScale, scale);
                    }
                    return false;
                }
                case "teleport_duration" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getPosRotInterpolationDuration(), hasScale, scale);
                    }
                    return false;
                }
                case "view_range" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getViewRange(), hasScale, scale);
                    }
                    return false;
                }
                case "shadow_radius" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getShadowRadius(), hasScale, scale);
                    }
                    return false;
                }
                case "shadow_strength" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getShadowStrength(), hasScale, scale);
                    }
                    return false;
                }
                case "width" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getWidth(), hasScale, scale);
                    }
                    return false;
                }
                case "height" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getHeight(), hasScale, scale);
                    }
                    return false;
                }
                case "glow_color_override" -> {
                    if (e instanceof Display d) {
                        return finishDataGetNumeric(state, ((InvokerDisplay) d).mcfjit$getGlowColorOverride(), hasScale, scale);
                    }
                    return false;
                }
                case "billboard" -> {
                    if (e instanceof Display d) {
                        if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                        state.lastSuccess = true;
                        state.lastResult = ((InvokerDisplay) d).mcfjit$getBillboardConstraints().getSerializedName().length();
                        return true;
                    }
                    return false;
                }
                case "SelectedItemSlot" -> {
                    if (e instanceof Player p) {
                        //? if >=1.21.5 {
                        return finishDataGetNumeric(state, p.getInventory().getSelectedSlot(), hasScale, scale);
                        //? } else {
                        //return finishDataGetNumeric(state, p.getInventory().selected, hasScale, scale);
                        //? }
                    }
                    preserveEntityFastReadSideEffects(e);
                    state.lastSuccess = false; state.lastResult = 0; return true;
                }
                case "playerGameType" -> {
                    if (e instanceof ServerPlayer sp) {
                        //? if >=1.21.5 {
                        if (sp.gameMode() != null) return finishDataGetNumeric(state, sp.gameMode().getId(), hasScale, scale);
                        //? } else {
                        //if (sp.gameMode != null) return finishDataGetNumeric(state, sp.gameMode.getGameModeForPlayer().getId(), hasScale, scale);
                        //? }
                    }
                    preserveEntityFastReadSideEffects(e);
                    state.lastSuccess = false; state.lastResult = 0; return true;
                }
                default -> {}
            }
            return false;
        }
        if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            int i = idx.index();
            switch (k) {
                case "Pos" -> {
                    preserveEntityFastReadSideEffects(e);
                    int pos = i < 0 ? 3 + i : i;
                    if (pos < 0 || pos >= 3) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    Entity veh = e.getVehicle();
                    double v = pos == 0 ? (veh != null ? veh.getX() : e.getX())
                            : (pos == 1 ? e.getY() : (veh != null ? veh.getZ() : e.getZ()));
                    return finishDataGetNumeric(state, v, hasScale, scale);
                }
                case "Rotation" -> {
                    preserveEntityFastReadSideEffects(e);
                    int pos = i < 0 ? 2 + i : i;
                    if (pos < 0 || pos >= 2) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    return finishDataGetNumeric(state, pos == 0 ? e.getYRot() : e.getXRot(), hasScale, scale);
                }
                case "Motion" -> {
                    preserveEntityFastReadSideEffects(e);
                    int pos = i < 0 ? 3 + i : i;
                    if (pos < 0 || pos >= 3) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    Vec3 m = e.getDeltaMovement();
                    return finishDataGetNumeric(state, pos == 0 ? m.x : (pos == 1 ? m.y : m.z), hasScale, scale);
                }
                case "UUID" -> {
                    preserveEntityFastReadSideEffects(e);
                    int pos = i < 0 ? 4 + i : i;
                    if (pos < 0 || pos >= 4) { state.lastSuccess = false; state.lastResult = 0; return true; }
                    UUID uuid = e.getUUID();
                    long msb = uuid.getMostSignificantBits();
                    long lsb = uuid.getLeastSignificantBits();
                    int part = switch (pos) {
                        case 0 -> (int) (msb >> 32);
                        case 1 -> (int) msb;
                        case 2 -> (int) (lsb >> 32);
                        default -> (int) lsb;
                    };
                    return finishDataGetNumeric(state, part, hasScale, scale);
                }
                default -> {}
            }
            return false;
        }
        //? if >=1.20.5 {
        if ("item".equals(k) || "Item".equals(k) || "SelectedItem".equals(k)) {
            ItemStack stack = resolveEntityItemStackFast(e, k);
            if (stack != null) {
                return finishDataGetFromItemStackPath(state, level, e, stack, segs, 1, hasScale, scale);
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living
                && segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                preserveEntityFastReadSideEffects(e);
                state.lastSuccess = false; state.lastResult = 0; return true;
            }
            ItemStack stack = living.getItemBySlot(slot);
            preserveEntityFastReadSideEffects(e);
            return finishDataGetFromItemStackPath(state, level, e, stack, segs, 2, hasScale, scale);
        }
        //? }
        //? }
        return false;
    }

    private static boolean tryFastReadBlockEntityScalarResult(
            JitExecState state, ServerLevel level, BlockEntity be, CompiledPath path, boolean hasScale, double scale
    ) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return false;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return false;
        }
        String top = fk.key();
        if (be instanceof CommandBlockEntity cbe && segs.size() == 1) {
            BaseCommandBlock cb = cbe.getCommandBlock();
            return switch (top) {
                case "Command" -> {
                    if (hasScale) { state.lastSuccess = false; state.lastResult = 0; yield true; }
                    state.lastSuccess = true; state.lastResult = cb.getCommand().length(); yield true;
                }
                case "auto" -> finishDataGetNumeric(state, cbe.isAutomatic() ? 1.0 : 0.0, hasScale, scale);
                case "powered" -> finishDataGetNumeric(state, cbe.isPowered() ? 1.0 : 0.0, hasScale, scale);
                case "conditionMet" -> finishDataGetNumeric(state, cbe.wasConditionMet() ? 1.0 : 0.0, hasScale, scale);
                case "SuccessCount" -> finishDataGetNumeric(state, cb.getSuccessCount(), hasScale, scale);
                case "TrackOutput" -> finishDataGetNumeric(state, cb.isTrackOutput() ? 1.0 : 0.0, hasScale, scale);
                default -> false;
            };
        }
        if (be instanceof SignBlockEntity sbe && segs.size() == 1 && "is_waxed".equals(top)) {
            return finishDataGetNumeric(state, sbe.isWaxed() ? 1.0 : 0.0, hasScale, scale);
        }
        if (be instanceof RandomizableContainer rc) {
            if ("LootTable".equals(top) && segs.size() == 1) {
                var loot = rc.getLootTable();
                if (loot == null || hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                //? if >=1.21.11 {
                state.lastResult = loot.identifier().toString().length();
                //? } else if >=1.20.5 {
                //state.lastResult = loot.location().toString().length();
                //? } else {
                //state.lastResult = loot.toString().length();
                //? }
                state.lastSuccess = true;
                return true;
            }
            if ("LootTableSeed".equals(top) && segs.size() == 1) {
                if (rc.getLootTable() == null || rc.getLootTableSeed() == 0L) {
                    state.lastSuccess = false; state.lastResult = 0; return true;
                }
                return finishDataGetNumeric(state, rc.getLootTableSeed(), hasScale, scale);
            }
            //? if >=1.20.5 {
            if ("Items".equals(top) && be instanceof RandomizableContainerBlockEntity && rc.getLootTable() == null
                    && segs.size() >= 3
                    && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                    && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
                int slot = sb.value() & 0xFF;
                if (slot < 0 || slot >= rc.getContainerSize()) {
                    state.lastSuccess = false; state.lastResult = 0; return true;
                }
                ItemStack stack = rc.getItem(slot);
                if (stack.isEmpty()) {
                    state.lastSuccess = false; state.lastResult = 0; return true;
                }
                if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "Slot".equals(k2.key())) {
                    return finishDataGetNumeric(state, (byte) slot, hasScale, scale);
                }
                return finishDataGetFromItemStackPath(state, level, null, stack, segs, 2, hasScale, scale);
            }
            //? }
        }
        return false;
    }

    //? if >=1.20.5 {
    private static boolean finishDataGetFromItemStackPath(
            JitExecState state, ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx,
            boolean hasScale, double scale
    ) {
        if (stack == null || stack.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        if (segs.size() == baseIdx + 1 && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1) {
            if ("count".equals(k1.key())) {
                return finishDataGetNumeric(state, stack.getCount(), hasScale, scale);
            }
            if ("id".equals(k1.key())) {
                if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                state.lastSuccess = true;
                state.lastResult = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().length();
                return true;
            }
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
            Tag found = tryFastReadItemStackComponentTag(level, owner, stack, segs, baseIdx, false, true);
            if (found == AMBIGUOUS_MATCH) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            if (found != null) {
                return finishDataGetFromTag(state, found, hasScale, scale);
            }
        }
        return false;
    }
    //? }

    private static boolean finishDataGetNumeric(JitExecState state, double val, boolean hasScale, double scale) {
        state.lastSuccess = true;
        state.lastResult = Mth.floor(hasScale ? (val * scale) : val);
        return true;
    }

    private static boolean finishDataGetFromTag(JitExecState state, Tag found, boolean hasScale, double scale) {
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(tagDouble(nt) * scale);
            return true;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
        return true;
    }

    /**
     * Direct in-place entity NBT write/remove lens bypassing {@code saveWithoutId} and
     * {@code Entity.load} for native embedded NBT ({@code data}), {@code ItemStack} slots
     * ({@code Item}/{@code item}/{@code equipment.<slot>} {@code count} &amp; {@code custom_data}),
     * and verified Vanilla scalar fields.
     *
     * @return {@code 1} if mutated, {@code 0} if definitively unchanged / invalid, or {@code -1} to fall back.
     */
    private static int tryFastWriteEntityNbtPath(
            ServerLevel level, Entity e, CompiledPath path, StorageOpKind op,
            Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return -1;
        }
        if (!EntityNbtFilterBridge.usesVanillaSaveWithoutId(e) || !EntityNbtFilterBridge.usesVanillaLoad(e)) {
            return -1;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return -1;
        }
        String k = fk.key();

        // Carrier 1: Entity.customData ("data" on >=1.21.6) / Marker.data (<1.21.6)
        if ("data".equals(k) && EntityNbtFilterBridge.hasDirectEntityDataKey(e)) {
            CompoundTag cur = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
            if (op == StorageOpKind.REMOVE) {
                if (cur == null || cur.isEmpty()) return 0;
                if (segs.size() == 1) {
                    EntityNbtFilterBridge.writeEntityCustomDataDirect(e, null);
                    return 1;
                }
                CompoundTag working = cur.copy();
                CompoundTag wrap = new CompoundTag();
                wrap.put("data", working);
                if (!removeMcTagPath(level, wrap, path, macroArgs, paramNames)) {
                    return 0;
                }
                Tag updated = wrap.get("data");
                if (updated != null && !(updated instanceof CompoundTag)) return -1;
                EntityNbtFilterBridge.writeEntityCustomDataDirect(e, (CompoundTag) updated);
                return 1;
            }
            CompoundTag working = (cur == null || cur.isEmpty()) ? null : cur.copy();
            CompoundTag wrap = new CompoundTag();
            if (working != null) wrap.put("data", working);
            boolean changed = singleLiteral != null
                    ? modifyMcTagPath(level, wrap, path, op, singleLiteral, insertIdx, ownedValue, macroArgs, paramNames)
                    : modifyMcTagPathAll(level, wrap, path, op, vals, insertIdx, ownedValue, macroArgs, paramNames);
            if (!changed) {
                return 0;
            }
            Tag updated = wrap.get("data");
            if (updated != null && !(updated instanceof CompoundTag)) {
                // Malformed non-compound write to "data" -> let Vanilla Entity.load handle exact fallback
                return -1;
            }
            EntityNbtFilterBridge.writeEntityCustomDataDirect(e, (CompoundTag) updated);
            return 1;
        }

        // Carrier 2: ItemStack count & components."minecraft:custom_data" on Item / item / equipment.<slot>
        //? if >=1.20.5 {
        if (("Item".equals(k) || "item".equals(k)) && segs.size() >= 2) {
            ItemStack curStack = resolveEntityItemStackFast(e, k);
            if (curStack != null && !curStack.isEmpty()) {
                ItemStack updated = tryFastMutateItemStackPath(
                        level, curStack, segs, 1, op, singleLiteral, vals, insertIdx, ownedValue, macroArgs, paramNames);
                if (updated == ItemStack.EMPTY) return 0;
                if (updated != null) {
                    if ("Item".equals(k) && e instanceof ItemEntity ie) {
                        ie.setItem(updated);
                        return 1;
                    }
                    if ("item".equals(k) && e instanceof Display.ItemDisplay id) {
                        SlotAccess sa = id.getSlot(0);
                        if (sa != null && sa.set(updated)) return 1;
                    }
                }
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living && segs.size() >= 3
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot != null) {
                ItemStack curStack = living.getItemBySlot(slot);
                if (curStack != null && !curStack.isEmpty()) {
                    ItemStack updated = tryFastMutateItemStackPath(
                            level, curStack, segs, 2, op, singleLiteral, vals, insertIdx, ownedValue, macroArgs, paramNames);
                    if (updated == ItemStack.EMPTY) return 0;
                    if (updated != null) {
                        living.setItemSlot(slot, updated);
                        return 1;
                    }
                }
            }
        }
        //? }
        //? }

        // Carrier 3: Direct hot REMOVE & string SET fields (no saveWithoutId / Entity.load!)
        if (op == StorageOpKind.REMOVE && segs.size() == 1) {
            return switch (k) {
                case "CustomName" -> {
                    if (e.getCustomName() == null) yield 0;
                    e.setCustomName(null);
                    yield 1;
                }
                case "CustomNameVisible" -> {
                    if (!e.isCustomNameVisible()) yield 0;
                    e.setCustomNameVisible(false);
                    yield 1;
                }
                case "NoGravity" -> {
                    if (!e.isNoGravity()) yield 0;
                    e.setNoGravity(false);
                    yield 1;
                }
                case "Silent" -> {
                    if (!e.isSilent()) yield 0;
                    e.setSilent(false);
                    yield 1;
                }
                case "Glowing" -> {
                    if (!e.hasGlowingTag()) yield 0;
                    e.setGlowingTag(false);
                    yield 1;
                }
                case "NoAI" -> {
                    if (!(e instanceof Mob m)) yield -1;
                    if (!m.isNoAi()) yield 0;
                    m.setNoAi(false);
                    yield 1;
                }
                case "DeathLootTable" -> EntityNbtFilterBridge.writeEntityDeathLootTable(e, null);
                default -> -1;
            };
        }
        if (op != StorageOpKind.SET) {
            return -1;
        }
        Tag val = singleLiteral != null ? singleLiteral : (vals != null && !vals.isEmpty() ? vals.get(vals.size() - 1) : null);
        if (segs.size() == 1 && "DeathLootTable".equals(k)) {
            if (!(val instanceof StringTag st)) {
                return -1;
            }
            return EntityNbtFilterBridge.writeEntityDeathLootTable(e, tagString(st));
        }
        if (!(val instanceof NumericTag nt)) {
            return -1;
        }
        if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            int i = idx.index();
            switch (k) {
                case "Pos" -> {
                    int p = i < 0 ? 3 + i : i;
                    if (p < 0 || p >= 3 || e.getVehicle() != null) return -1;
                    double nv = tagDouble(nt);
                    if (!Double.isFinite(nv)) return -1;
                    double cx = e.getX(), cy = e.getY(), cz = e.getZ();
                    double nx = p == 0 ? nv : cx, ny = p == 1 ? nv : cy, nz = p == 2 ? nv : cz;
                    if (Double.compare(cx, nx) == 0 && Double.compare(cy, ny) == 0 && Double.compare(cz, nz) == 0) return 0;
                    e.setPos(nx, ny, nz);
                    return 1;
                }
                case "Motion" -> {
                    int p = i < 0 ? 3 + i : i;
                    if (p < 0 || p >= 3) return -1;
                    double nv = tagDouble(nt);
                    if (Math.abs(nv) > 10.0) return -1;
                    Vec3 m = e.getDeltaMovement();
                    double nx = p == 0 ? nv : m.x, ny = p == 1 ? nv : m.y, nz = p == 2 ? nv : m.z;
                    if (Double.compare(m.x, nx) == 0 && Double.compare(m.y, ny) == 0 && Double.compare(m.z, nz) == 0) return 0;
                    e.setDeltaMovement(nx, ny, nz);
                    return 1;
                }
                case "Rotation" -> {
                    int p = i < 0 ? 2 + i : i;
                    if (p < 0 || p >= 2) return -1;
                    float nv = tagFloat(nt);
                    if (!Float.isFinite(nv)) return -1;
                    if (p == 0) {
                        if (Float.compare(e.getYRot(), nv) == 0) return 0;
                        e.setYRot(nv);
                        e.setYHeadRot(nv);
                        e.setYBodyRot(nv);
                        return 1;
                    } else {
                        if (Float.compare(e.getXRot(), nv) == 0) return 0;
                        e.setXRot(nv);
                        return 1;
                    }
                }
                default -> { return -1; }
            }
        }
        if (segs.size() == 1) {
            return switch (k) {
                case "OnGround" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.onGround() == nv) yield 0;
                    e.setOnGround(nv);
                    yield 1;
                }
                case "Invulnerable" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.isInvulnerable() == nv) yield 0;
                    e.setInvulnerable(nv);
                    yield 1;
                }
                case "NoGravity" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.isNoGravity() == nv) yield 0;
                    e.setNoGravity(nv);
                    yield 1;
                }
                case "Silent" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.isSilent() == nv) yield 0;
                    e.setSilent(nv);
                    yield 1;
                }
                case "Glowing" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.hasGlowingTag() == nv) yield 0;
                    e.setGlowingTag(nv);
                    yield 1;
                }
                case "CustomNameVisible" -> {
                    boolean nv = tagByte(nt) != 0;
                    if (e.isCustomNameVisible() == nv) yield 0;
                    e.setCustomNameVisible(nv);
                    yield 1;
                }
                case "Fire" -> {
                    short nv = tagShort(nt);
                    if ((short) e.getRemainingFireTicks() == nv) yield 0;
                    e.setRemainingFireTicks(nv);
                    yield 1;
                }
                case "Air" -> {
                    int nv = tagInt(nt);
                    if (e.getAirSupply() == nv) yield 0;
                    e.setAirSupply(nv);
                    yield 1;
                }
                case "PortalCooldown" -> {
                    int nv = tagInt(nt);
                    if (e.getPortalCooldown() == nv) yield 0;
                    e.setPortalCooldown(nv);
                    yield 1;
                }
                case "TicksFrozen" -> {
                    int nv = tagInt(nt);
                    if (e.getTicksFrozen() == nv) yield 0;
                    e.setTicksFrozen(nv);
                    yield 1;
                }
                //? if >=1.21.5 {
                case "fall_distance" -> {
                    double nv = tagDouble(nt);
                    if (Double.compare(e.fallDistance, nv) == 0) yield 0;
                    e.fallDistance = nv;
                    yield 1;
                }
                //? } else {
                //case "FallDistance" -> {
                //    float nv = tagFloat(nt);
                //    if (Float.compare(e.fallDistance, nv) == 0) yield 0;
                //    e.fallDistance = nv;
                //    yield 1;
                //}
                //? }
                case "Health" -> {
                    if (!(e instanceof LivingEntity le)) yield -1;
                    float nv = tagFloat(nt);
                    if (Float.compare(le.getHealth(), nv) == 0) yield 0;
                    le.setHealth(nv);
                    yield 1;
                }
                case "HurtTime" -> {
                    if (!(e instanceof LivingEntity le)) yield -1;
                    int nv = tagShort(nt);
                    if (le.hurtTime == nv) yield 0;
                    le.hurtTime = nv;
                    yield 1;
                }
                case "DeathTime" -> {
                    if (!(e instanceof LivingEntity le)) yield -1;
                    int nv = tagShort(nt);
                    if (le.deathTime == nv) yield 0;
                    le.deathTime = nv;
                    yield 1;
                }
                case "NoAI" -> {
                    if (!(e instanceof Mob m)) yield -1;
                    boolean nv = tagByte(nt) != 0;
                    if (m.isNoAi() == nv) yield 0;
                    m.setNoAi(nv);
                    yield 1;
                }
                case "LeftHanded" -> {
                    if (!(e instanceof Mob m)) yield -1;
                    boolean nv = tagByte(nt) != 0;
                    if (m.isLeftHanded() == nv) yield 0;
                    m.setLeftHanded(nv);
                    yield 1;
                }
                case "CanPickUpLoot" -> {
                    if (!(e instanceof Mob m)) yield -1;
                    boolean nv = tagByte(nt) != 0;
                    if (m.canPickUpLoot() == nv) yield 0;
                    m.setCanPickUpLoot(nv);
                    yield 1;
                }
                case "Sitting" -> {
                    if (!(e instanceof TamableAnimal ta)) yield -1;
                    boolean nv = tagByte(nt) != 0;
                    if (ta.isOrderedToSit() == nv) yield 0;
                    ta.setOrderedToSit(nv);
                    yield 1;
                }
                case "interpolation_duration" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    int nv = tagInt(nt);
                    if (inv.mcfjit$getTransformationInterpolationDuration() == nv) yield 0;
                    inv.mcfjit$setTransformationInterpolationDuration(nv);
                    yield 1;
                }
                case "teleport_duration" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    int nv = tagInt(nt);
                    if (inv.mcfjit$getPosRotInterpolationDuration() == nv) yield 0;
                    inv.mcfjit$setPosRotInterpolationDuration(nv);
                    yield 1;
                }
                case "view_range" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    float nv = tagFloat(nt);
                    if (Float.compare(inv.mcfjit$getViewRange(), nv) == 0) yield 0;
                    inv.mcfjit$setViewRange(nv);
                    yield 1;
                }
                case "shadow_radius" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    float nv = tagFloat(nt);
                    if (Float.compare(inv.mcfjit$getShadowRadius(), nv) == 0) yield 0;
                    inv.mcfjit$setShadowRadius(nv);
                    yield 1;
                }
                case "shadow_strength" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    float nv = tagFloat(nt);
                    if (Float.compare(inv.mcfjit$getShadowStrength(), nv) == 0) yield 0;
                    inv.mcfjit$setShadowStrength(nv);
                    yield 1;
                }
                case "width" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    float nv = tagFloat(nt);
                    if (Float.compare(inv.mcfjit$getWidth(), nv) == 0) yield 0;
                    inv.mcfjit$setWidth(nv);
                    yield 1;
                }
                case "height" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    float nv = tagFloat(nt);
                    if (Float.compare(inv.mcfjit$getHeight(), nv) == 0) yield 0;
                    inv.mcfjit$setHeight(nv);
                    yield 1;
                }
                case "glow_color_override" -> {
                    if (!(e instanceof Display d)) yield -1;
                    InvokerDisplay inv = (InvokerDisplay) d;
                    int nv = tagInt(nt);
                    if (inv.mcfjit$getGlowColorOverride() == nv) yield 0;
                    inv.mcfjit$setGlowColorOverride(nv);
                    yield 1;
                }
                default -> -1;
            };
        }
        return -1;
    }

    /**
     * Direct in-place BlockEntity NBT write/remove lens for container slot updates
     * ({@code Items[{Slot:Nb}].count}, {@code Items[{Slot:Nb}].components."minecraft:custom_data".*},
     * slot removal), {@code CommandBlockEntity}, and {@code SignBlockEntity}.
     * Skips {@code setChanged()} and {@code sendBlockUpdated()} completely when the value is unchanged.
     *
     * @return {@code 1} if mutated, {@code 0} if definitively unchanged, or {@code -1} to fall back.
     */
    private static int tryFastWriteBlockEntityNbtPath(
            ServerLevel level, BlockPos pos, BlockEntity be, CompiledPath path, StorageOpKind op,
            Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) {
            return -1;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) {
            return -1;
        }
        String top = fk.key();

        // Carrier 0: BaseContainerBlockEntity direct lock, CustomName, and empty Items fast paths
        if (be instanceof BaseContainerBlockEntity bcb) {
            if (segs.size() == 1 && LockCode.TAG_LOCK.equals(top) && op == StorageOpKind.REMOVE) {
                LockCode curLock = EntityNbtFilterBridge.getContainerLockKey(bcb);
                if (curLock != null) {
                    if (EntityNbtFilterBridge.isLockAbsent(curLock)) {
                        return 0;
                    }
                    if (EntityNbtFilterBridge.setContainerLockKey(bcb, LockCode.NO_LOCK)) {
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                }
            }
            if (segs.size() == 1 && "CustomName".equals(top)) {
                if (op == StorageOpKind.REMOVE) {
                    if (bcb.getCustomName() == null) {
                        return 0;
                    }
                    if (EntityNbtFilterBridge.setContainerCustomName(bcb, null)) {
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                }
                //? if >=1.21.6 {
                if (op == StorageOpKind.SET) {
                    Tag val = singleLiteral != null
                            ? singleLiteral
                            : (vals != null && !vals.isEmpty() ? vals.get(vals.size() - 1) : null);
                    if (val != null) {
                        var ops = EntityNbtFilterBridge.getOrCreateRegistryOps(level.registryAccess());
                        Component parsed = ComponentSerialization.CODEC.parse(ops, val).result().orElse(null);
                        if (parsed != null) {
                            Component cur = bcb.getCustomName();
                            if (cur != null && cur.equals(parsed)) {
                                Tag curEncoded = ComponentSerialization.CODEC.encodeStart(ops, cur).result().orElse(null);
                                if (val.equals(curEncoded)) {
                                    return 0;
                                }
                            }
                            if (EntityNbtFilterBridge.setContainerCustomName(bcb, parsed)) {
                                notifyBlockEntityChanged(level, pos, be);
                                return 1;
                            }
                        }
                    }
                }
                //? }
            }
            if ("Items".equals(top) && (containerSavesEmptyItems(be) || be instanceof ShulkerBoxBlockEntity)) {
                boolean hasLootTable = be instanceof RandomizableContainer rc && rc.getLootTable() != null;
                if (hasLootTable) {
                    if (op == StorageOpKind.REMOVE) {
                        return 0;
                    }
                } else {
                    if (segs.size() == 1 && op == StorageOpKind.REMOVE) {
                        if (be instanceof ShulkerBoxBlockEntity) {
                            if (bcb.isEmpty()) {
                                return 0;
                            }
                            bcb.clearContent();
                            notifyBlockEntityChanged(level, pos, be);
                            return 1;
                        }
                        if (!bcb.isEmpty()) {
                            bcb.clearContent();
                            notifyBlockEntityChanged(level, pos, be);
                        }
                        return 1;
                    }
                    if (segs.size() >= 2 && op == StorageOpKind.REMOVE && bcb.isEmpty()) {
                        return 0;
                    }
                }
            }
        }

        // Carrier 1: RandomizableContainerBlockEntity whole-Items REMOVE & single-slot direct update
        if (be instanceof RandomizableContainer rc && be instanceof RandomizableContainerBlockEntity
                && "Items".equals(top) && rc.getLootTable() == null) {
            if (segs.size() == 1 && op == StorageOpKind.REMOVE) {
                if (be instanceof ShulkerBoxBlockEntity) {
                    if (rc.isEmpty()) {
                        return 0;
                    }
                    rc.clearContent();
                    notifyBlockEntityChanged(level, pos, be);
                    return 1;
                }
                if (containerSavesEmptyItems(be)) {
                    if (!rc.isEmpty()) {
                        rc.clearContent();
                        notifyBlockEntityChanged(level, pos, be);
                    }
                    return 1;
                }
                return -1;
            }
            if (segs.size() >= 2
                    && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                    && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
                int slot = sb.value() & 0xFF;
                if (slot < 0 || slot >= rc.getContainerSize()) {
                    return op == StorageOpKind.REMOVE ? 0 : -1;
                }
                ItemStack curStack = rc.getItem(slot);
                if (curStack.isEmpty()) {
                    return op == StorageOpKind.REMOVE ? 0 : -1;
                }
                if (segs.size() == 2 && op == StorageOpKind.REMOVE) {
                    rc.setItem(slot, ItemStack.EMPTY);
                    notifyBlockEntityChanged(level, pos, be);
                    return 1;
                }
                //? if >=1.20.5 {
                if (segs.size() >= 3) {
                    ItemStack updated = tryFastMutateItemStackPath(
                            level, curStack, segs, 2, op, singleLiteral, vals, insertIdx, ownedValue, macroArgs, paramNames);
                    if (updated == ItemStack.EMPTY) return 0;
                    if (updated != null) {
                        rc.setItem(slot, updated);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                }
                //? }
            }
        }

        // Carrier 2: CommandBlockEntity & SignBlockEntity direct scalar/string setters
        if (op == StorageOpKind.SET && segs.size() == 1) {
            Tag val = singleLiteral != null ? singleLiteral : (vals != null && !vals.isEmpty() ? vals.get(vals.size() - 1) : null);
            if (val == null) return -1;
            if (be instanceof CommandBlockEntity cbe) {
                BaseCommandBlock cb = cbe.getCommandBlock();
                switch (top) {
                    case "Command" -> {
                        if (!(val instanceof StringTag st)) return -1;
                        String nv = tagString(st);
                        if (nv.equals(cb.getCommand())) return 0;
                        cb.setCommand(nv);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                    case "auto" -> {
                        if (!(val instanceof NumericTag nt)) return -1;
                        boolean nv = tagByte(nt) != 0;
                        if (cbe.isAutomatic() == nv) return 0;
                        cbe.setAutomatic(nv);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                    case "powered" -> {
                        if (!(val instanceof NumericTag nt)) return -1;
                        boolean nv = tagByte(nt) != 0;
                        if (cbe.isPowered() == nv) return 0;
                        cbe.setPowered(nv);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                    case "SuccessCount" -> {
                        if (!(val instanceof NumericTag nt)) return -1;
                        int nv = tagInt(nt);
                        if (cb.getSuccessCount() == nv) return 0;
                        cb.setSuccessCount(nv);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                    case "TrackOutput" -> {
                        if (!(val instanceof NumericTag nt)) return -1;
                        boolean nv = tagByte(nt) != 0;
                        if (cb.isTrackOutput() == nv) return 0;
                        cb.setTrackOutput(nv);
                        notifyBlockEntityChanged(level, pos, be);
                        return 1;
                    }
                    default -> {}
                }
            }
            if (be instanceof SignBlockEntity sbe && "is_waxed".equals(top) && val instanceof NumericTag nt) {
                boolean nv = tagByte(nt) != 0;
                return sbe.setWaxed(nv) ? 1 : 0; // setWaxed already invokes markUpdated() (setChanged + sendBlockUpdated)
            }
        }
        return -1;
    }

    private static void notifyBlockEntityChanged(ServerLevel level, BlockPos pos, BlockEntity be) {
        be.setChanged();
        if (BlockRuntimeOps.isPosLoaded(level, pos)) {
            BlockState bs = level.getBlockState(pos);
            level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        }
    }

    //? if >=1.20.5 {
    /**
     * Mutates a copy of {@code stack} for {@code .count} (1..99) or {@code .components."minecraft:custom_data"[.<subpath>]}.
     * Returns the updated non-empty {@link ItemStack} copy, {@link ItemStack#EMPTY} if definitively unchanged,
     * or {@code null} to fall back to general serialization.
     */
    private static ItemStack tryFastMutateItemStackPath(
            ServerLevel level, ItemStack stack, List<CompiledPath.PathSegment> segs, int baseIdx,
            StorageOpKind op, Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (segs.size() == baseIdx + 1 && op == StorageOpKind.SET
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "count".equals(k1.key())) {
            Tag val = singleLiteral != null ? singleLiteral : (vals != null && !vals.isEmpty() ? vals.get(vals.size() - 1) : null);
            if (!(val instanceof NumericTag nt)) return null;
            int nv = tagInt(nt);
            if (nv < 1 || nv > 99) return null; // out of ItemStack.CODEC [1..99] range -> fallback
            if (stack.getCount() == nv) return ItemStack.EMPTY;
            ItemStack copy = stack.copy();
            copy.setCount(nv);
            return copy;
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())
                && segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey k2
                && "minecraft:custom_data".equals(k2.key())) {
            int subStart = baseIdx + 2;
            if (hasComplexSegmentsFrom(segs, subStart)) return null;
            Optional<? extends CustomData> patchOpt = stack.getComponentsPatch().get(DataComponents.CUSTOM_DATA);
            CustomData curCd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            CompoundTag curTag = curCd != null ? readCustomDataUnsafe(curCd) : null;

            CompiledPath subPath = subStart >= segs.size()
                    ? new CompiledPath(List.of(new CompiledPath.PathSegment.FieldKey("cd")), "cd")
                    : buildSubCompiledPath("cd", segs, subStart);

            if (op == StorageOpKind.REMOVE) {
                if (curTag == null) return ItemStack.EMPTY;
                if (subStart >= segs.size()) {
                    ItemStack copy = stack.copy();
                    copy.remove(DataComponents.CUSTOM_DATA);
                    return copy;
                }
                CompoundTag wrap = new CompoundTag();
                wrap.put("cd", curTag.copy());
                if (!removeMcTagPath(level, wrap, subPath, macroArgs, paramNames)) {
                    return ItemStack.EMPTY;
                }
                Tag updated = wrap.get("cd");
                if (updated != null && !(updated instanceof CompoundTag)) return null;
                ItemStack copy = stack.copy();
                CompoundTag updatedCmp = (CompoundTag) updated;
                if (updatedCmp == null) {
                    copy.remove(DataComponents.CUSTOM_DATA);
                } else {
                    copy.set(DataComponents.CUSTOM_DATA, CustomData.of(updatedCmp));
                }
                return copy;
            }
            CompoundTag wrap = new CompoundTag();
            if (curTag != null) wrap.put("cd", curTag.copy());
            boolean changed = singleLiteral != null
                    ? modifyMcTagPath(level, wrap, subPath, op, singleLiteral, insertIdx, ownedValue, macroArgs, paramNames)
                    : modifyMcTagPathAll(level, wrap, subPath, op, vals, insertIdx, ownedValue, macroArgs, paramNames);
            if (!changed) return ItemStack.EMPTY;
            Tag updated = wrap.get("cd");
            if (!(updated instanceof CompoundTag updatedCmp)) return null;
            ItemStack copy = stack.copy();
            copy.set(DataComponents.CUSTOM_DATA, CustomData.of(updatedCmp));
            return copy;
        }
        return null;
    }

    private static CompiledPath buildSubCompiledPath(
            String rootKey, List<CompiledPath.PathSegment> segs, int startIdx
    ) {
        List<CompiledPath.PathSegment> sub = new ArrayList<>(segs.size() - startIdx + 1);
        sub.add(new CompiledPath.PathSegment.FieldKey(rootKey));
        for (int i = startIdx, n = segs.size(); i < n; i++) {
            sub.add(segs.get(i));
        }
        return new CompiledPath(sub, rootKey);
    }
    //? }

    static Tag tryFastReadEntityNbtPath(ServerLevel level, Entity e, CompiledPath path) {
        return tryFastReadEntityNbtPath(level, e, path, true);
    }

    static Tag tryFastReadEntityNbtPath(ServerLevel level, Entity e, CompiledPath path, boolean copyMutable) {
        if (!EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) return null;
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) return null;
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) return null;
        String k = fk.key();
        if ("data".equals(k)) {
            CompoundTag customTag = EntityNbtFilterBridge.readEntityCustomDataReadOnly(e);
            if (customTag == null) {
                return null;
            }
            preserveEntityFastReadSideEffects(e);
            if (segs.size() == 1) {
                return copyMutable ? customTag.copy() : customTag;
            }
            if (hasMultiMatchSegmentFrom(segs, 1)) return null;
            Tag found = readDeterministicPathFrom(level, customTag, segs, 1, null, List.of());
            if (found == null) return null;
            return (copyMutable && !isImmutableTag(found)) ? found.copy() : found;
        }
        if (segs.size() == 1) {
            Tag direct = switch (k) {
                case "Pos" -> {
                    Entity veh = e.getVehicle();
                    ListTag lt = new ListTag();
                    lt.add(DoubleTag.valueOf(veh != null ? veh.getX() : e.getX()));
                    lt.add(DoubleTag.valueOf(e.getY()));
                    lt.add(DoubleTag.valueOf(veh != null ? veh.getZ() : e.getZ()));
                    yield lt;
                }
                case "Rotation" -> {
                    ListTag lt = new ListTag();
                    lt.add(FloatTag.valueOf(e.getYRot()));
                    lt.add(FloatTag.valueOf(e.getXRot()));
                    yield lt;
                }
                case "Motion" -> {
                    Vec3 m = e.getDeltaMovement();
                    ListTag lt = new ListTag();
                    lt.add(DoubleTag.valueOf(m.x));
                    lt.add(DoubleTag.valueOf(m.y));
                    lt.add(DoubleTag.valueOf(m.z));
                    yield lt;
                }
                case "OnGround" -> ByteTag.valueOf(e.onGround());
                case "Invulnerable" -> ByteTag.valueOf(e.isInvulnerable());
                case "NoGravity" -> e.isNoGravity() ? ByteTag.ONE : null;
                case "Silent" -> e.isSilent() ? ByteTag.ONE : null;
                case "Glowing" -> e.hasGlowingTag() ? ByteTag.ONE : null;
                case "CustomNameVisible" -> e.isCustomNameVisible() ? ByteTag.ONE : null;
                case "Fire" -> ShortTag.valueOf((short) e.getRemainingFireTicks());
                case "Air" -> ShortTag.valueOf((short) e.getAirSupply());
                case "PortalCooldown" -> IntTag.valueOf(e.getPortalCooldown());
                case "TicksFrozen" -> e.getTicksFrozen() > 0 ? IntTag.valueOf(e.getTicksFrozen()) : null;
                //? if >=1.21.5 {
                case "fall_distance" -> DoubleTag.valueOf(e.fallDistance);
                //? } else {
                //case "FallDistance" -> FloatTag.valueOf(e.fallDistance);
                //? }
                case "UUID" -> new IntArrayTag(UUIDUtil.uuidToIntArray(e.getUUID()));
                case "Tags" -> {
                    Set<String> tags = e.getTags();
                    if (tags.isEmpty()) yield null;
                    ListTag lt = new ListTag();
                    for (String t : tags) lt.add(StringTag.valueOf(t));
                    yield lt;
                }
                case "Health" -> (e instanceof LivingEntity le) ? FloatTag.valueOf(le.getHealth()) : null;
                case "HurtTime" -> (e instanceof LivingEntity le) ? ShortTag.valueOf((short) le.hurtTime) : null;
                case "DeathTime" -> (e instanceof LivingEntity le) ? ShortTag.valueOf((short) le.deathTime) : null;
                case "HurtByTimestamp" -> (e instanceof LivingEntity le) ? IntTag.valueOf(le.getLastHurtByMobTimestamp()) : null;
                case "AbsorptionAmount" -> (e instanceof LivingEntity le) ? FloatTag.valueOf(le.getAbsorptionAmount()) : null;
                case "FallFlying" -> (e instanceof LivingEntity le) ? ByteTag.valueOf(le.isFallFlying()) : null;
                case "NoAI" -> (e instanceof Mob m && m.isNoAi()) ? ByteTag.ONE : null;
                case "LeftHanded" -> (e instanceof Mob m) ? ByteTag.valueOf(m.isLeftHanded()) : null;
                case "CanPickUpLoot" -> (e instanceof Mob m) ? ByteTag.valueOf(m.canPickUpLoot()) : null;
                case "PersistenceRequired" -> (e instanceof Mob m) ? ByteTag.valueOf(m.isPersistenceRequired()) : null;
                case "Age" -> (e instanceof AgeableMob am) ? IntTag.valueOf(am.getAge())
                        : ((e instanceof ItemEntity ie) ? ShortTag.valueOf((short) ie.getAge()) : null);
                case "Sitting" -> (e instanceof TamableAnimal ta) ? ByteTag.valueOf(ta.isOrderedToSit()) : null;
                case "Owner" -> {
                    if (e instanceof TamableAnimal ta) {
                        //? if >=1.21.5 {
                        var ref = ta.getOwnerReference();
                        UUID ownerUuid = ref != null ? ref.getUUID() : null;
                        //? } else {
                        //UUID ownerUuid = ta.getOwnerUUID();
                        //? }
                        yield ownerUuid != null ? new IntArrayTag(UUIDUtil.uuidToIntArray(ownerUuid)) : null;
                    }
                    yield null;
                }
                case "interpolation_duration" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration()) : null;
                case "teleport_duration" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getPosRotInterpolationDuration()) : null;
                case "view_range" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getViewRange()) : null;
                case "shadow_radius" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getShadowRadius()) : null;
                case "shadow_strength" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getShadowStrength()) : null;
                case "width" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getWidth()) : null;
                case "height" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getHeight()) : null;
                case "glow_color_override" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getGlowColorOverride()) : null;
                case "billboard" -> (e instanceof Display d) ? StringTag.valueOf(((InvokerDisplay) d).mcfjit$getBillboardConstraints().getSerializedName()) : null;
                //? if >=1.21.5 {
                case "SelectedItemSlot" -> (e instanceof Player p) ? IntTag.valueOf(p.getInventory().getSelectedSlot()) : null;
                case "playerGameType" -> (e instanceof ServerPlayer sp && sp.gameMode() != null) ? IntTag.valueOf(sp.gameMode().getId()) : null;
                //? } else {
                //case "SelectedItemSlot" -> (e instanceof Player p) ? IntTag.valueOf(p.getInventory().selected) : null;
                //case "playerGameType" -> (e instanceof ServerPlayer sp && sp.gameMode != null) ? IntTag.valueOf(sp.gameMode.getGameModeForPlayer().getId()) : null;
                //? }
                default -> null;
            };
            if (direct != null) {
                preserveEntityFastReadSideEffects(e);
            }
            return direct;
        }
        if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            int i = idx.index();
            Tag direct = switch (k) {
                case "Pos" -> {
                    int pos = i < 0 ? 3 + i : i;
                    Entity veh = e.getVehicle();
                    yield pos == 0 ? DoubleTag.valueOf(veh != null ? veh.getX() : e.getX())
                            : (pos == 1 ? DoubleTag.valueOf(e.getY())
                            : (pos == 2 ? DoubleTag.valueOf(veh != null ? veh.getZ() : e.getZ()) : null));
                }
                case "Rotation" -> {
                    int pos = i < 0 ? 2 + i : i;
                    yield pos == 0 ? FloatTag.valueOf(e.getYRot())
                            : (pos == 1 ? FloatTag.valueOf(e.getXRot()) : null);
                }
                case "Motion" -> {
                    int pos = i < 0 ? 3 + i : i;
                    Vec3 m = e.getDeltaMovement();
                    yield pos == 0 ? DoubleTag.valueOf(m.x)
                            : (pos == 1 ? DoubleTag.valueOf(m.y)
                            : (pos == 2 ? DoubleTag.valueOf(m.z) : null));
                }
                case "UUID" -> {
                    int pos = i < 0 ? 4 + i : i;
                    if (pos < 0 || pos >= 4) yield null;
                    UUID uuid = e.getUUID();
                    long msb = uuid.getMostSignificantBits();
                    long lsb = uuid.getLeastSignificantBits();
                    yield IntTag.valueOf(switch (pos) {
                        case 0 -> (int) (msb >> 32);
                        case 1 -> (int) msb;
                        case 2 -> (int) (lsb >> 32);
                        default -> (int) lsb;
                    });
                }
                default -> null;
            };
            if (direct != null) {
                preserveEntityFastReadSideEffects(e);
            }
            return direct;
        }
        //? if >=1.20.5 {
        if ("item".equals(k) || "Item".equals(k) || "SelectedItem".equals(k)) {
            ItemStack stack = resolveEntityItemStackFast(e, k);
            if (stack != null && !stack.isEmpty()) {
                Tag res = readItemStackPathFast(level, e, stack, segs, 1, copyMutable);
                if (res != null) return res;
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living
                && segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) return null;
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return null;
            Tag res = readItemStackPathFast(level, e, stack, segs, 2, copyMutable);
            if (res != null) {
                preserveEntityFastReadSideEffects(e);
                return res;
            }
        }
        //? }
        //? }
        return null;
    }

    //? if >=1.20.5 {
    private static Tag readItemStackPathFast(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx, boolean copyMutable
    ) {
        if (segs.size() == baseIdx + 1 && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1) {
            if ("id".equals(k1.key())) {
                return StringTag.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            }
            if ("count".equals(k1.key())) {
                return IntTag.valueOf(stack.getCount());
            }
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
            Tag found = tryFastReadItemStackComponentTag(level, owner, stack, segs, baseIdx, copyMutable, false);
            return (found != null && found != AMBIGUOUS_MATCH) ? found : null;
        }
        return null;
    }
    //? }

    // =========================================================================
    // 3. NBT PATH TRAVERSAL & MUTATION (EXACT VANILLA PARITY)
    // =========================================================================

    static net.minecraft.resources.Identifier resolveStorageMcId(
            ServerLevel level, JitExecState state, Object nsObj, Object[] macroArgs, List<String> paramNames
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
        if (nsObj instanceof ResourceId rid) {
            return caches.toMcId(rid);
        }
        if (nsObj instanceof ResourceIdTemplate tpl) {
            String resolved = tpl.resolveStrictResourceId(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            return resolved == null ? null : caches.parseMcIdCached(resolved);
        }
        return null;
    }

    static Tag readMcTagPath(ServerLevel level, CompoundTag root, CompiledPath path) {
        return readMcTagPath(level, root, path, null, List.of());
    }

    static Tag readMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null) return null;
        if (path == null || path.isEmpty()) return root;
        if (hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            return readViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!hasMultiMatchSegment(segs)) {
            return readDeterministicPath(level, root, segs, macroArgs, paramNames);
        }
        return findFirstComplexMatch(level, root, segs, 0, macroArgs, paramNames);
    }

    /**
     * Reads a path expecting a unique match (Vanilla {@code data get} semantics): returns the sole
     * matching {@link Tag}, or {@code null} / {@link #AMBIGUOUS_MATCH} when 0 or &gt;1 tags match.
     * Avoids allocating any {@link List} on both deterministic and complex paths.
     */
    static Tag readUniqueMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null) return null;
        if (path == null || path.isEmpty()) return root;
        if (hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                if (p == null) return null;
                List<Tag> found = p.get(root);
                return found.size() == 1 ? found.get(0) : null;
            } catch (Exception e) {
                return null;
            }
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!hasMultiMatchSegment(segs)) {
            return readDeterministicPath(level, root, segs, macroArgs, paramNames);
        }
        Tag[] holder = new Tag[1];
        collectUniqueComplexMatch(level, root, segs, 0, macroArgs, paramNames, holder);
        return holder[0] == AMBIGUOUS_MATCH ? null : holder[0];
    }

    private static Tag readDeterministicPath(
            ServerLevel level, Tag start, List<CompiledPath.PathSegment> segs,
            Object[] macroArgs, List<String> paramNames
    ) {
        return readDeterministicPathFrom(level, start, segs, 0, macroArgs, paramNames);
    }

    private static Tag readDeterministicPathFrom(
            ServerLevel level, Tag start, List<CompiledPath.PathSegment> segs, int startIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        Tag cur = start;
        for (int i = startIdx, n = segs.size(); i < n; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(k);
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                cur = readIndexedTag(cur, idx.index());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer resolvedIdx = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (resolvedIdx == null) return null;
                cur = readIndexedTag(cur, resolvedIdx);
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof CompoundTag)) return null;
                CompoundTag pat = resolveFilterTag(level, fc, fc.filter());
                if (!NbtUtils.compareNbt(pat, cur, true)) return null;
            } else {
                return null;
            }
        }
        return cur;
    }

    private static CompoundTag resolveFilterTag(
            ServerLevel level, Object segObj, Map<String, NbtValue> filter
    ) {
        if (filter.isEmpty()) return EMPTY_COMPOUND;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        CompoundTag cached = caches.compiledPathFilters.get(segObj);
        if (cached != null) return cached;
        CompoundTag built = new CompoundTag();
        for (var e : filter.entrySet()) {
            Tag t = irNbtToMcTag(e.getValue());
            if (t != null) built.put(e.getKey(), t);
        }
        caches.compiledPathFilters.put(segObj, built);
        return built;
    }

    private static boolean hasMultiMatchSegment(List<CompiledPath.PathSegment> segs) {
        return hasMultiMatchSegmentFrom(segs, 0);
    }

    private static boolean hasMultiMatchSegmentFrom(List<CompiledPath.PathSegment> segs, int startIdx) {
        for (int i = startIdx, n = segs.size(); i < n; i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (s instanceof CompiledPath.PathSegment.AllElements
                    || s instanceof CompiledPath.PathSegment.FilteredList) {
                return true;
            }
        }
        return false;
    }

    private static Tag findFirstComplexMatch(
            ServerLevel level, Tag cur, List<CompiledPath.PathSegment> segs, int idx,
            Object[] macroArgs, List<String> paramNames
    ) {
        int n = segs.size();
        for (int i = idx; i < n; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(k);
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index ix) {
                cur = readIndexedTag(cur, ix.index());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return null;
                cur = readIndexedTag(cur, r);
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof CompoundTag) || !NbtUtils.compareNbt(resolveFilterTag(level, fc, fc.filter()), cur, true)) {
                    return null;
                }
            } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof CollectionTag col)) return null;
                for (int j = 0, sz = col.size(); j < sz; j++) {
                    Tag m = findFirstComplexMatch(level, collectionGet(col, j), segs, i + 1, macroArgs, paramNames);
                    if (m != null) return m;
                }
                return null;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                if (!(cur instanceof ListTag list)) return null;
                CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
                for (int j = 0, sz = list.size(); j < sz; j++) {
                    Tag el = list.get(j);
                    if (NbtUtils.compareNbt(pat, el, true)) {
                        Tag m = findFirstComplexMatch(level, el, segs, i + 1, macroArgs, paramNames);
                        if (m != null) return m;
                    }
                }
                return null;
            } else {
                return null;
            }
        }
        return cur;
    }

    private static void collectUniqueComplexMatch(
            ServerLevel level, Tag cur, List<CompiledPath.PathSegment> segs, int idx,
            Object[] macroArgs, List<String> paramNames, Tag[] holder
    ) {
        if (holder[0] == AMBIGUOUS_MATCH) return;
        int n = segs.size();
        for (int i = idx; i < n; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return;
                cur = cmp.get(fk.key());
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return;
                cur = cmp.get(k);
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.Index ix) {
                cur = readIndexedTag(cur, ix.index());
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return;
                cur = readIndexedTag(cur, r);
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof CompoundTag) || !NbtUtils.compareNbt(resolveFilterTag(level, fc, fc.filter()), cur, true)) {
                    return;
                }
            } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof CollectionTag col)) return;
                for (int j = 0, sz = col.size(); j < sz; j++) {
                    collectUniqueComplexMatch(level, collectionGet(col, j), segs, i + 1, macroArgs, paramNames, holder);
                    if (holder[0] == AMBIGUOUS_MATCH) return;
                }
                return;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                if (!(cur instanceof ListTag list)) return;
                CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
                for (int j = 0, sz = list.size(); j < sz; j++) {
                    Tag el = list.get(j);
                    if (NbtUtils.compareNbt(pat, el, true)) {
                        collectUniqueComplexMatch(level, el, segs, i + 1, macroArgs, paramNames, holder);
                        if (holder[0] == AMBIGUOUS_MATCH) return;
                    }
                }
                return;
            } else {
                return;
            }
        }
        if (holder[0] == null) {
            holder[0] = cur;
        } else {
            holder[0] = AMBIGUOUS_MATCH;
        }
    }

    private static void collectAllComplexMatches(
            ServerLevel level, Tag cur, List<CompiledPath.PathSegment> segs, int idx,
            Object[] macroArgs, List<String> paramNames, List<Tag> out
    ) {
        int n = segs.size();
        for (int i = idx; i < n; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return;
                cur = cmp.get(fk.key());
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return;
                cur = cmp.get(k);
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.Index ix) {
                cur = readIndexedTag(cur, ix.index());
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return;
                cur = readIndexedTag(cur, r);
                if (cur == null) return;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof CompoundTag) || !NbtUtils.compareNbt(resolveFilterTag(level, fc, fc.filter()), cur, true)) {
                    return;
                }
            } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof CollectionTag col)) return;
                for (int j = 0, sz = col.size(); j < sz; j++) {
                    collectAllComplexMatches(level, collectionGet(col, j), segs, i + 1, macroArgs, paramNames, out);
                }
                return;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                if (!(cur instanceof ListTag list)) return;
                CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
                for (int j = 0, sz = list.size(); j < sz; j++) {
                    Tag el = list.get(j);
                    if (NbtUtils.compareNbt(pat, el, true)) {
                        collectAllComplexMatches(level, el, segs, i + 1, macroArgs, paramNames, out);
                    }
                }
                return;
            } else {
                return;
            }
        }
        out.add(cur);
    }

    private static int countComplexMatches(
            ServerLevel level, Tag cur, List<CompiledPath.PathSegment> segs, int idx,
            Object[] macroArgs, List<String> paramNames
    ) {
        int n = segs.size();
        for (int i = idx; i < n; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return 0;
                cur = cmp.get(fk.key());
                if (cur == null) return 0;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return 0;
                cur = cmp.get(k);
                if (cur == null) return 0;
            } else if (seg instanceof CompiledPath.PathSegment.Index ix) {
                cur = readIndexedTag(cur, ix.index());
                if (cur == null) return 0;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return 0;
                cur = readIndexedTag(cur, r);
                if (cur == null) return 0;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof CompoundTag) || !NbtUtils.compareNbt(resolveFilterTag(level, fc, fc.filter()), cur, true)) {
                    return 0;
                }
            } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof CollectionTag col)) return 0;
                int total = 0;
                for (int j = 0, sz = col.size(); j < sz; j++) {
                    total += countComplexMatches(level, collectionGet(col, j), segs, i + 1, macroArgs, paramNames);
                }
                return total;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                if (!(cur instanceof ListTag list)) return 0;
                CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
                int total = 0;
                for (int j = 0, sz = list.size(); j < sz; j++) {
                    Tag el = list.get(j);
                    if (NbtUtils.compareNbt(pat, el, true)) {
                        total += countComplexMatches(level, el, segs, i + 1, macroArgs, paramNames);
                    }
                }
                return total;
            } else {
                return 0;
            }
        }
        return 1;
    }

    private static Tag readMcTagPathSegments(Tag start, List<CompiledPath.PathSegment> segs, int fromIdx) {
        Tag cur = start;
        for (int i = fromIdx; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                cur = readIndexedTag(cur, idx.index());
                if (cur == null) return null;
            } else {
                return null;
            }
        }
        return cur;
    }

    static List<Tag> readAllMcTagPath(ServerLevel level, CompoundTag root, CompiledPath path) {
        return readAllMcTagPath(level, root, path, null, List.of());
    }

    static List<Tag> readAllMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null) return List.of();
        if (path == null || path.isEmpty()) return List.of(root);
        if (hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                return p == null ? List.of() : p.get(root);
            } catch (Exception e) {
                return List.of();
            }
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!hasMultiMatchSegment(segs)) {
            Tag single = readDeterministicPath(level, root, segs, macroArgs, paramNames);
            return single == null ? List.of() : List.of(single);
        }
        List<Tag> out = new ArrayList<>(4);
        collectAllComplexMatches(level, root, segs, 0, macroArgs, paramNames, out);
        return out;
    }

    private static boolean hasInjectedDynamicSegment(
            CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (!path.hasDynamicSegments()) return false;
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                if (dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) return true;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                if (di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) return true;
            }
        }
        return false;
    }

    private static Tag readIndexedTag(Tag cur, int rawIndex) {
        if (cur instanceof ListTag list) {
            int pos = rawIndex < 0 ? list.size() + rawIndex : rawIndex;
            return (pos < 0 || pos >= list.size()) ? null : list.get(pos);
        }
        if (cur instanceof IntArrayTag arr) {
            int[] a = arr.getAsIntArray();
            int pos = rawIndex < 0 ? a.length + rawIndex : rawIndex;
            return (pos < 0 || pos >= a.length) ? null : IntTag.valueOf(a[pos]);
        }
        if (cur instanceof ByteArrayTag arr) {
            byte[] a = arr.getAsByteArray();
            int pos = rawIndex < 0 ? a.length + rawIndex : rawIndex;
            return (pos < 0 || pos >= a.length) ? null : ByteTag.valueOf(a[pos]);
        }
        if (cur instanceof LongArrayTag arr) {
            long[] a = arr.getAsLongArray();
            int pos = rawIndex < 0 ? a.length + rawIndex : rawIndex;
            return (pos < 0 || pos >= a.length) ? null : LongTag.valueOf(a[pos]);
        }
        return null;
    }

    private static Tag readViaVanillaNbtPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        try {
            NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
            if (p == null) return null;
            List<Tag> found = p.get(root);
            return found.isEmpty() ? null : found.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private static NbtPathArgument.NbtPath parseVanillaPathForEval(
            ServerLevel level, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) throws Exception {
        if (!path.hasDynamicSegments()) {
            return getCachedNbtPath(level, path.rawPath());
        }
        String expanded = path.expandRawPathForFallback(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
        if (expanded == null || expanded.isEmpty()) return null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        NbtPathArgument.NbtPath cached = caches.dynamicNbtPaths.get(expanded);
        if (cached != null) return cached;
        StringReader reader = new StringReader(expanded);
        NbtPathArgument.NbtPath parsed = new NbtPathArgument().parse(reader);
        if (reader.canRead()) return null;
        caches.dynamicNbtPaths.put(expanded, parsed);
        return parsed;
    }

    static int countMcTagPath(ServerLevel level, CompoundTag root, CompiledPath path) {
        return countMcTagPath(level, root, path, null, List.of());
    }

    static int countMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null) return 0;
        if (path == null || path.isEmpty()) return 1;
        if (hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                return p == null ? 0 : p.countMatching(root);
            } catch (Exception e) {
                return 0;
            }
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!hasMultiMatchSegment(segs)) {
            return readDeterministicPath(level, root, segs, macroArgs, paramNames) != null ? 1 : 0;
        }
        return countComplexMatches(level, root, segs, 0, macroArgs, paramNames);
    }

    @SuppressWarnings("rawtypes")
    private static Tag collectionGet(CollectionTag col, int pos) {
        return (Tag) col.get(pos);
    }

    @SuppressWarnings("rawtypes")
    static boolean removeMcTagPath(ServerLevel level, CompoundTag root, CompiledPath path) {
        return removeMcTagPath(level, root, path, null, List.of());
    }

    @SuppressWarnings("rawtypes")
    static boolean removeMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null || path == null || path.isEmpty()) return false;
        if (hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
        }
        if (hasComplexSegment(path)) {
            return removeComplexNative(level, root, path.segments(), 0, macroArgs, paramNames);
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                parent = cmp.get(fk.key());
                if (parent == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null) return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
                if (!(parent instanceof CompoundTag cmp)) return false;
                parent = cmp.get(k);
                if (parent == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (!(parent instanceof CollectionTag col)) return false;
                int pos = idx.index() < 0 ? col.size() + idx.index() : idx.index();
                if (pos < 0 || pos >= col.size()) return false;
                parent = collectionGet(col, pos);
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer resolvedIdx = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (resolvedIdx == null) return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
                if (!(parent instanceof CollectionTag col)) return false;
                int pos = resolvedIdx < 0 ? col.size() + resolvedIdx : resolvedIdx;
                if (pos < 0 || pos >= col.size()) return false;
                parent = collectionGet(col, pos);
            } else {
                return false;
            }
        }
        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk) {
            if (!(parent instanceof CompoundTag cmp) || !cmp.contains(fk.key())) return false;
            cmp.remove(fk.key());
            return true;
        }
        if (last instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (k == null) return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
            if (!(parent instanceof CompoundTag cmp) || !cmp.contains(k)) return false;
            cmp.remove(k);
            return true;
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && parent instanceof CollectionTag col) {
            int pos = idx.index() < 0 ? col.size() + idx.index() : idx.index();
            if (pos < 0 || pos >= col.size()) return false;
            col.remove(pos);
            return true;
        }
        if (last instanceof CompiledPath.PathSegment.DynamicIndex di) {
            Integer resolvedIdx = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (resolvedIdx == null) return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
            if (!(parent instanceof CollectionTag col)) return false;
            int pos = resolvedIdx < 0 ? col.size() + resolvedIdx : resolvedIdx;
            if (pos < 0 || pos >= col.size()) return false;
            col.remove(pos);
            return true;
        }
        return false;
    }

    @SuppressWarnings("rawtypes")
    private static boolean removeComplexNative(
            ServerLevel level, Tag cur, List<CompiledPath.PathSegment> segs, int idx,
            Object[] macroArgs, List<String> paramNames
    ) {
        int n = segs.size();
        if (idx >= n) return false;
        CompiledPath.PathSegment seg = segs.get(idx);

        // Special Vanilla parity: `key{filter}` is encoded as [FieldKey|DynamicFieldKey, FilteredCompound]
        // and maps to Vanilla MatchObjectNode.removeTag (removes `key` from parent CompoundTag if child matches filter).
        if (idx == n - 2 && segs.get(idx + 1) instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            String key = resolveFieldSegKey(seg, macroArgs, paramNames);
            if (key != null) {
                if (!(cur instanceof CompoundTag cmp)) return false;
                Tag child = cmp.get(key);
                if (child == null) return false;
                CompoundTag pat = resolveFilterTag(level, fc, fc.filter());
                if (NbtUtils.compareNbt(pat, child, true)) {
                    cmp.remove(key);
                    return true;
                }
                return false;
            }
        }

        if (idx == n - 1) {
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp) || !cmp.contains(fk.key())) return false;
                cmp.remove(fk.key());
                return true;
            }
            if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp) || !cmp.contains(k)) return false;
                cmp.remove(k);
                return true;
            }
            if (seg instanceof CompiledPath.PathSegment.Index ix) {
                if (!(cur instanceof CollectionTag col)) return false;
                int pos = ix.index() < 0 ? col.size() + ix.index() : ix.index();
                if (pos < 0 || pos >= col.size()) return false;
                col.remove(pos);
                return true;
            }
            if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null || !(cur instanceof CollectionTag col)) return false;
                int pos = r < 0 ? col.size() + r : r;
                if (pos < 0 || pos >= col.size()) return false;
                col.remove(pos);
                return true;
            }
            if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof CollectionTag col) || col.isEmpty()) return false;
                col.clear();
                return true;
            }
            if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                if (!(cur instanceof ListTag list) || list.isEmpty()) return false;
                CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
                boolean removed = false;
                for (int j = list.size() - 1; j >= 0; j--) {
                    if (NbtUtils.compareNbt(pat, list.get(j), true)) {
                        list.remove(j);
                        removed = true;
                    }
                }
                return removed;
            }
            // MatchRootObjectNode.removeTag always returns 0 in Vanilla
            return false;
        }

        if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
            if (!(cur instanceof CompoundTag cmp)) return false;
            Tag next = cmp.get(fk.key());
            return next != null && removeComplexNative(level, next, segs, idx + 1, macroArgs, paramNames);
        }
        if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (k == null || !(cur instanceof CompoundTag cmp)) return false;
            Tag next = cmp.get(k);
            return next != null && removeComplexNative(level, next, segs, idx + 1, macroArgs, paramNames);
        }
        if (seg instanceof CompiledPath.PathSegment.Index ix) {
            if (!(cur instanceof CollectionTag col)) return false;
            int pos = ix.index() < 0 ? col.size() + ix.index() : ix.index();
            if (pos < 0 || pos >= col.size()) return false;
            return removeComplexNative(level, collectionGet(col, pos), segs, idx + 1, macroArgs, paramNames);
        }
        if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
            Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (r == null || !(cur instanceof CollectionTag col)) return false;
            int pos = r < 0 ? col.size() + r : r;
            if (pos < 0 || pos >= col.size()) return false;
            return removeComplexNative(level, collectionGet(col, pos), segs, idx + 1, macroArgs, paramNames);
        }
        if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            if (!(cur instanceof CompoundTag)) return false;
            CompoundTag pat = resolveFilterTag(level, fc, fc.filter());
            return NbtUtils.compareNbt(pat, cur, true)
                    && removeComplexNative(level, cur, segs, idx + 1, macroArgs, paramNames);
        }
        if (seg instanceof CompiledPath.PathSegment.AllElements) {
            if (!(cur instanceof CollectionTag col)) return false;
            boolean removed = false;
            for (int j = 0, sz = col.size(); j < sz; j++) {
                if (removeComplexNative(level, collectionGet(col, j), segs, idx + 1, macroArgs, paramNames)) {
                    removed = true;
                }
            }
            return removed;
        }
        if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
            if (!(cur instanceof ListTag list)) return false;
            CompoundTag pat = resolveFilterTag(level, fl, fl.filter());
            boolean removed = false;
            for (int j = 0, sz = list.size(); j < sz; j++) {
                Tag el = list.get(j);
                if (NbtUtils.compareNbt(pat, el, true)
                        && removeComplexNative(level, el, segs, idx + 1, macroArgs, paramNames)) {
                    removed = true;
                }
            }
            return removed;
        }
        return false;
    }

    private static boolean removeViaVanillaNbtPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        try {
            NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
            return p != null && p.remove(root) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Exact {@code O(|src|)} recursive merge + change detection matching Vanilla
     * {@code CompoundTag before = dst.copy(); dst.merge(src); return !before.equals(dst);}
     * bit-for-bit across MC 1.21.1–1.21.11 without copying unrelated keys of {@code dst}.
     */
    static boolean mergeAndDetectChange(CompoundTag dst, CompoundTag src) {
        return mergeAndDetectChange(dst, src, false);
    }

    static boolean mergeAndDetectChange(CompoundTag dst, CompoundTag src, boolean ownedSrc) {
        if (dst == null || src == null || dst == src || src.isEmpty()) {
            return false;
        }
        return mergeAndDetectChangeInternal(dst, src, src, ownedSrc);
    }

    private static boolean mergeAndDetectChangeInternal(
            CompoundTag dst, CompoundTag src, CompoundTag rootSrc, boolean ownedSrc
    ) {
        boolean changed = false;
        List<CompoundTag> deferredDst = null;
        List<CompoundTag> deferredSrc = null;
        //? if >=1.21.5 {
        for (Map.Entry<String, Tag> entry : src.entrySet()) {
            String key = entry.getKey();
            Tag srcVal = entry.getValue();
        //? } else {
        //for (String key : src.getAllKeys()) {
        //    Tag srcVal = src.get(key);
        //? }
            if (srcVal == null) continue;
            if (srcVal instanceof CompoundTag srcSub) {
                Tag existing = dst.get(key);
                if (existing instanceof CompoundTag dstSub) {
                    if (dstSub == srcSub) {
                        continue;
                    }
                    if (dstSub == src || dstSub == rootSrc) {
                        if (deferredDst == null) {
                            deferredDst = new ArrayList<>(2);
                            deferredSrc = new ArrayList<>(2);
                        }
                        deferredDst.add(dstSub);
                        deferredSrc.add(srcSub.copy());
                    } else if (mergeAndDetectChangeInternal(dstSub, srcSub, rootSrc, ownedSrc)) {
                        changed = true;
                    }
                } else {
                    dst.put(key, ownedSrc ? srcSub : srcSub.copy());
                    changed = true;
                }
            } else {
                Tag existing = dst.get(key);
                if (!srcVal.equals(existing)) {
                    dst.put(key, (ownedSrc || isImmutableTag(srcVal)) ? srcVal : srcVal.copy());
                    changed = true;
                }
            }
        }
        if (deferredDst != null) {
            for (int i = 0; i < deferredDst.size(); i++) {
                if (mergeAndDetectChange(deferredDst.get(i), deferredSrc.get(i), true)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value) {
        return modifyMcTagPath(null, root, path, op, value, 0, false, null, List.of());
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx) {
        return modifyMcTagPath(null, root, path, op, value, insertIdx, false, null, List.of());
    }

    static boolean modifyMcTagPathAll(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, List<Tag> values, int insertIdx
    ) {
        return modifyMcTagPathAll(level, root, path, op, values, insertIdx, false, null, List.of());
    }

    static boolean modifyMcTagPathAll(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, List<Tag> values, int insertIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        return modifyMcTagPathAll(level, root, path, op, values, insertIdx, false, macroArgs, paramNames);
    }

    static boolean modifyMcTagPathAll(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, List<Tag> values, int insertIdx,
            boolean ownedValues
    ) {
        return modifyMcTagPathAll(level, root, path, op, values, insertIdx, ownedValues, null, List.of());
    }

    @SuppressWarnings("rawtypes")
    static boolean modifyMcTagPathAll(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, List<Tag> values, int insertIdx,
            boolean ownedValues, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null || values == null || values.isEmpty()) return false;
        if (values.size() == 1) {
            return modifyMcTagPath(level, root, path, op, values.get(0), insertIdx, ownedValues, macroArgs, paramNames);
        }
        if (op == StorageOpKind.SET) {
            // Vanilla DataCommands uses Iterables.getLast(sourceTags) for set
            return modifyMcTagPath(level, root, path, StorageOpKind.SET, values.get(values.size() - 1), 0, ownedValues, macroArgs, paramNames);
        }
        if (op == StorageOpKind.MERGE) {
            CompoundTag merged = new CompoundTag();
            for (int i = 0; i < values.size(); i++) {
                Tag t = values.get(i);
                if (!(t instanceof CompoundTag ct)) return false;
                merged.merge(ct);
            }
            return modifyMcTagPath(level, root, path, StorageOpKind.MERGE, merged, 0, true, macroArgs, paramNames);
        }
        boolean isListInsertOp = op == StorageOpKind.APPEND || op == StorageOpKind.PREPEND || op == StorageOpKind.INSERT;
        if (!isListInsertOp || path == null || path.isEmpty()) {
            return false;
        }
        int effInsertIdx = switch (op) {
            case APPEND -> -1;
            case PREPEND -> 0;
            case INSERT -> insertIdx;
            default -> 0;
        };
        if (hasComplexSegment(path) || hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                // Vanilla NbtPath.insert copies every element internally across MC 1.21.1-1.21.11
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                return p != null && p.insert(effInsertIdx, root, values) > 0;
            } catch (Exception e) {
                return false;
            }
        }

        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            String fieldKey = null;
            int listIdx = 0;
            boolean isIdx = false;
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                fieldKey = fk.key();
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                fieldKey = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (fieldKey == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                isIdx = true;
                listIdx = idx.index();
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return false;
                isIdx = true;
                listIdx = r;
            } else {
                return false;
            }
            if (!isIdx) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                Tag next = cmp.get(fieldKey);
                if (next == null) {
                    int emptyPos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                    if (emptyPos != 0 || !allFieldKeysFrom(segs, i + 1)) return false;
                    ListTag created = new ListTag();
                    if (!insertAllIntoCollectionTagExact(created, 0, values, ownedValues)) return false;
                    return attachMissingFieldChain(cmp, fieldKey, segs, i + 1, created, macroArgs, paramNames);
                }
                parent = next;
            } else {
                if (!(parent instanceof CollectionTag col)) return false;
                int pos = listIdx < 0 ? col.size() + listIdx : listIdx;
                if (pos < 0 || pos >= col.size()) return false;
                parent = collectionGet(col, pos);
            }
        }

        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        String lastKey = null;
        int lastIdx = 0;
        boolean lastIsIdx = false;
        if (last instanceof CompiledPath.PathSegment.FieldKey fk) {
            lastKey = fk.key();
        } else if (last instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            lastKey = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (lastKey == null) return false;
        } else if (last instanceof CompiledPath.PathSegment.Index idx) {
            lastIsIdx = true;
            lastIdx = idx.index();
        } else if (last instanceof CompiledPath.PathSegment.DynamicIndex di) {
            Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (r == null) return false;
            lastIsIdx = true;
            lastIdx = r;
        } else {
            return false;
        }
        if (!lastIsIdx && parent instanceof CompoundTag cmp) {
            Tag existing = cmp.get(lastKey);
            if (existing == null) {
                int pos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                if (pos != 0) return false;
                ListTag created = new ListTag();
                if (!insertAllIntoCollectionTagExact(created, 0, values, ownedValues)) return false;
                cmp.put(lastKey, created);
                return true;
            }
            if (!(existing instanceof CollectionTag col)) return false;
            return insertAllIntoCollectionTagExact(col, effInsertIdx, values, ownedValues);
        }
        if (lastIsIdx && parent instanceof CollectionTag col) {
            int pos = lastIdx < 0 ? col.size() + lastIdx : lastIdx;
            if (pos < 0 || pos >= col.size()) return false;
            if (!(collectionGet(col, pos) instanceof CollectionTag innerCol)) return false;
            return insertAllIntoCollectionTagExact(innerCol, effInsertIdx, values, ownedValues);
        }
        return false;
    }

    static boolean modifyMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx
    ) {
        return modifyMcTagPath(level, root, path, op, value, insertIdx, false, null, List.of());
    }

    static boolean modifyMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        return modifyMcTagPath(level, root, path, op, value, insertIdx, false, macroArgs, paramNames);
    }

    static boolean modifyMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx,
            boolean ownedValue
    ) {
        return modifyMcTagPath(level, root, path, op, value, insertIdx, ownedValue, null, List.of());
    }

    @SuppressWarnings("rawtypes")
    static boolean modifyMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx,
            boolean ownedValue, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null || value == null) return false;
        if (path == null || path.isEmpty()) {
            if (op == StorageOpKind.MERGE && value instanceof CompoundTag cmp) {
                return mergeAndDetectChange(root, cmp, ownedValue && cmp != root);
            }
            return false;
        }
        if (op == StorageOpKind.MERGE) {
            if (!(value instanceof CompoundTag srcCmp) || srcCmp.isEmpty()) {
                return false;
            }
        }
        if (hasComplexSegment(path)) {
            if (!hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
                int nativeRes = tryModifyComplexNative(level, root, path, op, value, ownedValue, macroArgs, paramNames);
                if (nativeRes >= 0) {
                    return nativeRes == 1;
                }
            }
            return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, ownedValue, macroArgs, paramNames);
        }

        // Pre-validate dynamic segments BEFORE mutating any intermediate compounds on root
        // so an injection fallback on a later segment never leaves half-created intermediate tags!
        List<CompiledPath.PathSegment> segs = path.segments();
        if (path.hasDynamicSegments()) {
            for (int i = 0; i < segs.size(); i++) {
                CompiledPath.PathSegment seg = segs.get(i);
                if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                    if (dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) {
                        return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, ownedValue, macroArgs, paramNames);
                    }
                } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                    if (di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) {
                        return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, ownedValue, macroArgs, paramNames);
                    }
                }
            }
        }

        boolean isListInsertOp = op == StorageOpKind.APPEND || op == StorageOpKind.PREPEND || op == StorageOpKind.INSERT;
        int effInsertIdx = switch (op) {
            case APPEND -> -1;
            case PREPEND -> 0;
            case INSERT -> insertIdx;
            default -> 0;
        };

        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            String fieldKey = null;
            int listIdx = 0;
            boolean isIdx = false;
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                fieldKey = fk.key();
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                fieldKey = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (fieldKey == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                isIdx = true;
                listIdx = idx.index();
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return false;
                isIdx = true;
                listIdx = r;
            } else {
                return false;
            }

            if (!isIdx) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                Tag next = cmp.get(fieldKey);
                if (next == null) {
                    if (!allFieldKeysFrom(segs, i + 1)) return false;
                    Tag leafTag;
                    if (op == StorageOpKind.SET) {
                        leafTag = (ownedValue && value != root) ? value : value.copy();
                    } else if (op == StorageOpKind.MERGE) {
                        CompoundTag srcCmp = (CompoundTag) value;
                        leafTag = (ownedValue && srcCmp != root) ? srcCmp : srcCmp.copy();
                    } else if (isListInsertOp) {
                        int emptyPos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (emptyPos != 0) return false;
                        ListTag created = new ListTag();
                        if (!created.addTag(0, (ownedValue && value != root) ? value : value.copy())) return false;
                        leafTag = created;
                    } else {
                        return false;
                    }
                    return attachMissingFieldChain(cmp, fieldKey, segs, i + 1, leafTag, macroArgs, paramNames);
                }
                parent = next;
            } else {
                if (!(parent instanceof CollectionTag col)) return false;
                int pos = listIdx < 0 ? col.size() + listIdx : listIdx;
                if (pos < 0 || pos >= col.size()) return false;
                parent = collectionGet(col, pos);
            }
        }

        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        String lastKey = null;
        int lastIdx = 0;
        boolean lastIsIdx = false;
        if (last instanceof CompiledPath.PathSegment.FieldKey fk) {
            lastKey = fk.key();
        } else if (last instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            lastKey = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (lastKey == null) return false;
        } else if (last instanceof CompiledPath.PathSegment.Index idx) {
            lastIsIdx = true;
            lastIdx = idx.index();
        } else if (last instanceof CompiledPath.PathSegment.DynamicIndex di) {
            Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
            if (r == null) return false;
            lastIsIdx = true;
            lastIdx = r;
        } else {
            return false;
        }

        if (!lastIsIdx && parent instanceof CompoundTag cmp) {
            return switch (op) {
                case SET -> {
                    Tag old = cmp.get(lastKey);
                    if (Objects.equals(old, value)) yield false;
                    cmp.put(lastKey, (ownedValue && value != root) ? value : value.copy());
                    yield true;
                }
                case MERGE -> {
                    CompoundTag srcCmp = (CompoundTag) value;
                    Tag existing = cmp.get(lastKey);
                    if (existing == null) {
                        cmp.put(lastKey, (ownedValue && srcCmp != root) ? srcCmp : srcCmp.copy());
                        yield true;
                    }
                    if (!(existing instanceof CompoundTag ec)) yield false;
                    boolean ownMerge = ownedValue && srcCmp != root;
                    if (srcCmp == root) {
                        srcCmp = srcCmp.copy();
                        ownMerge = true;
                    }
                    yield mergeAndDetectChange(ec, srcCmp, ownMerge);
                }
                case APPEND, PREPEND, INSERT -> {
                    Tag existing = cmp.get(lastKey);
                    if (existing == null) {
                        int pos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (pos != 0) yield false;
                        ListTag created = new ListTag();
                        if (!created.addTag(0, (ownedValue && value != root) ? value : value.copy())) yield false;
                        cmp.put(lastKey, created);
                        yield true;
                    }
                    if (!(existing instanceof CollectionTag col)) yield false;
                    yield insertIntoCollectionTagExact(col, effInsertIdx, value, ownedValue && value != root);
                }
                default -> false;
            };
        }
        if (lastIsIdx && parent instanceof CollectionTag col) {
            int pos = lastIdx < 0 ? col.size() + lastIdx : lastIdx;
            if (pos < 0 || pos >= col.size()) return false;
            if (op == StorageOpKind.SET) {
                if (Objects.equals(collectionGet(col, pos), value)) return false;
                return col.setTag(pos, (ownedValue && value != root) ? value : value.copy());
            }
            if (op == StorageOpKind.MERGE) {
                if (!(collectionGet(col, pos) instanceof CompoundTag dstCmp)) return false;
                CompoundTag srcCmp = (CompoundTag) value;
                boolean ownMerge = ownedValue && srcCmp != root;
                if (srcCmp == root) {
                    srcCmp = srcCmp.copy();
                    ownMerge = true;
                }
                return mergeAndDetectChange(dstCmp, srcCmp, ownMerge);
            }
            if (isListInsertOp) {
                if (!(collectionGet(col, pos) instanceof CollectionTag innerCol)) return false;
                return insertIntoCollectionTagExact(innerCol, effInsertIdx, value, ownedValue && value != root);
            }
        }
        return false;
    }

    /**
     * Native in-place fast path for the dominant complex-path write patterns:
     * {@code <prefix>[{filter}].<key>} ({@code SET}/{@code MERGE}),
     * {@code <prefix>[{filter}]} ({@code MERGE}), and
     * {@code <prefix>[].<key>} ({@code SET}/{@code MERGE}) when matching element(s) already exist.
     * Avoids Brigadier {@code NbtPathArgument} parsing, intermediate {@code ArrayList} churn, and
     * whole-root copies. Returns {@code 1} if modified, {@code 0} if definitively unchanged, or
     * {@code -1} to delegate to {@link #modifyViaVanillaNbtPath} (e.g. {@code getOrCreate} insertion).
     */
    private static int tryModifyComplexNative(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op,
            Tag value, boolean ownedValue, Object[] macroArgs, List<String> paramNames
    ) {
        if (op != StorageOpKind.SET && op != StorageOpKind.MERGE) {
            return -1;
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        int n = segs.size();
        if (n < 2) return -1;

        // Locate the single complex segment (either at n - 1 or n - 2)
        int complexIdx = -1;
        for (int i = 0; i < n; i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (!(s instanceof CompiledPath.PathSegment.FieldKey)
                    && !(s instanceof CompiledPath.PathSegment.DynamicFieldKey)
                    && !(s instanceof CompiledPath.PathSegment.Index)
                    && !(s instanceof CompiledPath.PathSegment.DynamicIndex)) {
                if (complexIdx >= 0) return -1; // >1 complex segment -> fallback
                complexIdx = i;
            }
        }
        if (complexIdx < 1 || (complexIdx != n - 1 && complexIdx != n - 2)) {
            return -1;
        }
        CompiledPath.PathSegment complexSeg = segs.get(complexIdx);
        boolean isFilteredList = complexSeg instanceof CompiledPath.PathSegment.FilteredList;
        boolean isAllElements = complexSeg instanceof CompiledPath.PathSegment.AllElements;
        if (!isFilteredList && !isAllElements) {
            return -1;
        }

        // Resolve optional trailing leaf field key
        String leafKey = null;
        if (complexIdx == n - 2) {
            leafKey = resolveFieldSegKey(segs.get(n - 1), macroArgs, paramNames);
            if (leafKey == null) return -1;
        } else if (op != StorageOpKind.MERGE) {
            // `prefix[{filter}] set value` replaces list element directly -> let Vanilla handle exact list type checks
            return -1;
        }

        // Walk deterministic prefix down to the ListTag
        Tag cur = root;
        for (int i = 0; i < complexIdx; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return -1;
                cur = cmp.get(fk.key());
                if (cur == null) return -1;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null || !(cur instanceof CompoundTag cmp)) return -1;
                cur = cmp.get(k);
                if (cur == null) return -1;
            } else if (seg instanceof CompiledPath.PathSegment.Index ix) {
                cur = readIndexedTag(cur, ix.index());
                if (cur == null) return -1;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer r = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (r == null) return -1;
                cur = readIndexedTag(cur, r);
                if (cur == null) return -1;
            } else {
                return -1;
            }
        }
        if (!(cur instanceof ListTag list) || list.isEmpty()) {
            return -1;
        }

        CompoundTag filterPat = isFilteredList
                ? resolveFilterTag(level, complexSeg, ((CompiledPath.PathSegment.FilteredList) complexSeg).filter())
                : null;

        // First pass: count matching elements (and pre-validate MERGE target compatibility)
        int matched = 0;
        for (int j = 0, sz = list.size(); j < sz; j++) {
            Tag el = list.get(j);
            if (filterPat != null && !NbtUtils.compareNbt(filterPat, el, true)) {
                continue;
            }
            if (!(el instanceof CompoundTag c)) {
                if (leafKey == null && op == StorageOpKind.MERGE) return 0; // non-compound target fails MERGE
                continue;
            }
            if (op == StorageOpKind.MERGE && leafKey != null) {
                Tag existing = c.get(leafKey);
                if (existing != null && !(existing instanceof CompoundTag)) {
                    return 0;
                }
            }
            matched++;
        }
        if (matched == 0) {
            // Zero matches on FilteredList: Vanilla getOrCreate may append a new element -> delegate!
            return isFilteredList ? -1 : 0;
        }

        // Second pass: apply in-place mutation directly on matched compounds
        boolean changed = false;
        boolean usedOwned = false;
        if (op == StorageOpKind.SET) {
            for (int j = 0, sz = list.size(); j < sz; j++) {
                Tag el = list.get(j);
                if (filterPat != null && !NbtUtils.compareNbt(filterPat, el, true)) continue;
                if (!(el instanceof CompoundTag c)) continue;
                Tag old = c.get(leafKey);
                if (!Objects.equals(old, value)) {
                    boolean canConsume = !usedOwned && ownedValue && value != root;
                    c.put(leafKey, (canConsume || isImmutableTag(value)) ? value : value.copy());
                    if (canConsume) usedOwned = true;
                    changed = true;
                }
            }
            return changed ? 1 : 0;
        }

        // op == StorageOpKind.MERGE
        CompoundTag srcCmp = (CompoundTag) value;
        boolean singleTargetOwn = matched == 1 && ownedValue && srcCmp != root;
        if (matched > 1 && !ownedValue) {
            srcCmp = srcCmp.copy();
        }
        for (int j = 0, sz = list.size(); j < sz; j++) {
            Tag el = list.get(j);
            if (filterPat != null && !NbtUtils.compareNbt(filterPat, el, true)) continue;
            if (!(el instanceof CompoundTag c)) continue;
            if (leafKey == null) {
                if (mergeAndDetectChange(c, srcCmp, singleTargetOwn)) {
                    changed = true;
                }
            } else {
                Tag existing = c.get(leafKey);
                if (existing == null) {
                    c.put(leafKey, singleTargetOwn ? srcCmp : srcCmp.copy());
                    changed = true;
                } else if (mergeAndDetectChange((CompoundTag) existing, srcCmp, singleTargetOwn)) {
                    changed = true;
                }
            }
        }
        return changed ? 1 : 0;
    }

    private static boolean modifyViaVanillaNbtPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx,
            boolean ownedValue, Object[] macroArgs, List<String> paramNames
    ) {
        try {
            NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
            if (p == null) return false;
            return switch (op) {
                case SET -> p.set(root, value) > 0;
                case MERGE -> {
                    CompoundTag cmp = (CompoundTag) value;
                    List<Tag> targets = p.getOrCreate(root, CompoundTag::new);
                    for (Tag t : targets) {
                        if (!(t instanceof CompoundTag)) yield false;
                    }
                    boolean singleOwn = targets.size() == 1 && ownedValue && cmp != root;
                    if (targets.size() > 1 && !ownedValue) {
                        cmp = cmp.copy();
                    }
                    boolean changed = false;
                    for (Tag t : targets) {
                        if (mergeAndDetectChange((CompoundTag) t, cmp, singleOwn)) {
                            changed = true;
                        }
                    }
                    yield changed;
                }
                case APPEND -> p.insert(-1, root, List.of(value)) > 0;
                case PREPEND -> p.insert(0, root, List.of(value)) > 0;
                case INSERT -> p.insert(insertIdx, root, List.of(value)) > 0;
                default -> false;
            };
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean allFieldKeysFrom(List<CompiledPath.PathSegment> segs, int startIdx) {
        for (int i = startIdx; i < segs.size(); i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (!(s instanceof CompiledPath.PathSegment.FieldKey)
                    && !(s instanceof CompiledPath.PathSegment.DynamicFieldKey)) {
                return false;
            }
        }
        return true;
    }

    private static String resolveFieldSegKey(
            CompiledPath.PathSegment seg, Object[] macroArgs, List<String> paramNames
    ) {
        if (seg instanceof CompiledPath.PathSegment.FieldKey fk) return fk.key();
        if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
            return dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
        }
        return null;
    }

    private static boolean attachMissingFieldChain(
            CompoundTag missingParent,
            String firstMissingKey,
            List<CompiledPath.PathSegment> segs,
            int nextIdx,
            Tag leafTag,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        CompoundTag chainRoot = new CompoundTag();
        CompoundTag cur = chainRoot;
        for (int j = nextIdx; j < segs.size() - 1; j++) {
            String k = resolveFieldSegKey(segs.get(j), macroArgs, paramNames);
            if (k == null) return false;
            CompoundTag next = new CompoundTag();
            cur.put(k, next);
            cur = next;
        }
        String lastK = resolveFieldSegKey(segs.get(segs.size() - 1), macroArgs, paramNames);
        if (lastK == null) return false;
        cur.put(lastK, leafTag);
        missingParent.put(firstMissingKey, chainRoot);
        return true;
    }

    @SuppressWarnings("rawtypes")
    private static boolean insertIntoCollectionTagExact(CollectionTag col, int rawIndex, Tag value, boolean ownedValue) {
        int pos = rawIndex < 0 ? col.size() + rawIndex + 1 : rawIndex;
        if (pos < 0 || pos > col.size()) return false;
        try {
            return col.addTag(pos, ownedValue ? value : value.copy());
        } catch (IndexOutOfBoundsException e) {
            return false;
        }
    }

    @SuppressWarnings("rawtypes")
    private static boolean insertAllIntoCollectionTagExact(CollectionTag col, int rawIndex, List<Tag> values, boolean ownedValues) {
        int pos = rawIndex < 0 ? col.size() + rawIndex + 1 : rawIndex;
        if (pos < 0 || pos > col.size()) return false;
        boolean modified = false;
        for (int i = 0; i < values.size(); i++) {
            try {
                Tag el = values.get(i);
                if (col.addTag(pos, ownedValues ? el : el.copy())) {
                    pos++;
                    modified = true;
                }
            } catch (IndexOutOfBoundsException e) {
                return false;
            }
        }
        return modified;
    }

    static boolean hasComplexSegment(CompiledPath path) {
        return hasComplexSegmentsFrom(path.segments(), 0);
    }

    private static boolean hasComplexSegmentsFrom(List<CompiledPath.PathSegment> segs, int startIdx) {
        for (int i = startIdx; i < segs.size(); i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (!(s instanceof CompiledPath.PathSegment.FieldKey)
                    && !(s instanceof CompiledPath.PathSegment.Index)
                    && !(s instanceof CompiledPath.PathSegment.DynamicFieldKey)
                    && !(s instanceof CompiledPath.PathSegment.DynamicIndex)) {
                return true;
            }
        }
        return false;
    }

    static NbtPathArgument.NbtPath getCachedNbtPath(ServerLevel level, String raw) throws Exception {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        NbtPathArgument.NbtPath cached = caches.nbtPaths.get(raw);
        if (cached != null) return cached;
        NbtPathArgument.NbtPath parsed = NbtPathArgument.nbtPath().parse(new StringReader(raw));
        caches.nbtPaths.put(raw, parsed);
        return parsed;
    }

    static CompiledPath parseCompiledPathCached(ServerLevel level, String raw) {
        if (raw == null || raw.isEmpty()) return CompiledPath.ROOT;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        CompiledPath cached = caches.compiledPaths.get(raw);
        if (cached != null) return cached;
        return caches.compiledPaths.computeIfAbsent(raw, CompiledPath::parse);
    }

    static int mcTagDataGetResult(Tag tag, double scale) {
        if (tag instanceof NumericTag nt) return Mth.floor(tagDouble(nt) * scale);
        if (tag instanceof StringTag st) return tagString(st).length();
        if (tag instanceof ListTag lt) return lt.size();
        if (tag instanceof CompoundTag ct) return ct.size();
        if (tag instanceof IntArrayTag ia) return ia.size();
        if (tag instanceof ByteArrayTag ba) return ba.size();
        if (tag instanceof LongArrayTag la) return la.size();
        return 0;
    }

    // =========================================================================
    // 4. IR EXPRESSION & NBT CONVERSION HELPERS
    // =========================================================================

    public static Object readStorageObject(ServerLevel level, Object nsObj, Object pathObj) {
        if (level == null || level.getServer() == null
                || !(nsObj instanceof ResourceId ns)
                || !(pathObj instanceof CompiledPath path)) {
            return null;
        }
        CompoundTag root = level.getServer().getCommandStorage()
                .get(ServerRuntimeCaches.forLevel(level).toMcId(ns));
        List<Tag> matches = readAllMcTagPath(level, root, path);
        if (matches.isEmpty()) return null;
        return matches.get(matches.size() - 1).copy();
    }

    @SuppressWarnings("unchecked")
    public static Object evalNbtTemplate(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object templateObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (level == null) return null;
        if (templateObj instanceof LinkedNbtLiteral lit) {
            return lit.immutableTag() ? lit.templateTag() : lit.templateTag().copy();
        }
        if (!(templateObj instanceof NbtValueExpr nbtExpr)) return null;
        List<Tag> matches = evalMcNbtExprAll(nbtExpr, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (matches.isEmpty()) return null;
        return matches.get(matches.size() - 1);
    }

    static Object evalExpr(
            Expr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (expr == null) return 0;
        return switch (expr) {
            case Expr.Const c -> c.value();
            case Expr.MacroArg ma -> {
                int idx = paramNames.indexOf(ma.paramName());
                yield (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
            }
            case Expr.Load ld -> switch (ld.loc()) {
                case StateLoc.Score sc -> {
                    String objName = ScoreRuntimeOps.resolveSlotObjective(sc.slot(), macroArgs, paramNames);
                    if (objName == null) yield 0;
                    if (sc.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n && !n.isWildcard()) {
                        yield ScoreRuntimeOps.getNamedScore(level, n.name(), objName);
                    }
                    Objective obj = ScoreRuntimeOps.getObjectiveCached(level, level.getScoreboard(), objName);
                    if (obj == null) yield 0;
                    List<ScoreHolder> hs = ScoreRuntimeOps.resolveScoreHolders(
                            sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                    if (hs.isEmpty()) yield 0;
                    ReadOnlyScoreInfo info = level.getScoreboard().getPlayerScoreInfo(hs.get(0), obj);
                    yield info == null ? 0 : info.value();
                }
                case StateLoc.Storage st -> {
                    CompoundTag root = level.getServer().getCommandStorage()
                            .get(ServerRuntimeCaches.forLevel(level).toMcId(st.ns()));
                    Tag t = readMcTagPath(level, root, st.path(), macroArgs, paramNames);
                    yield t == null ? null : mcTagToJava(t);
                }
                default -> 0;
            };
            case Expr.Unary u -> {
                Object v = evalExpr(u.operand(), level, exec, x, y, z, macroArgs, paramNames);
                yield switch (u.op()) {
                    case NEG -> {
                        if (u.type() == com.mcfjit.ir.model.ValueType.DOUBLE || v instanceof Double) {
                            yield Double.valueOf(-toDouble(v));
                        }
                        if (u.type() == com.mcfjit.ir.model.ValueType.FLOAT || v instanceof Float) {
                            yield Float.valueOf((float) -toDouble(v));
                        }
                        yield Integer.valueOf(-toInt(v));
                    }
                    case NOT -> !toBool(v);
                    default -> 0;
                };
            }
            case Expr.Vec3 v -> new double[]{
                    toDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
            case Expr.NbtTemplate nt -> evalMcNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
            default -> 0;
        };
    }

    private static List<Tag> copyTagList(List<Tag> found) {
        if (found == null || found.isEmpty()) return List.of();
        if (found.size() == 1) return List.of(found.get(0).copy());
        List<Tag> out = new ArrayList<>(found.size());
        for (int i = 0; i < found.size(); i++) {
            out.add(found.get(i).copy());
        }
        return out;
    }

    private static boolean isFreshOwnedNbtExpr(NbtValueExpr expr) {
        return expr instanceof NbtValueExpr.MacroTemplateCompound
                || expr instanceof NbtValueExpr.MacroTemplateList
                || expr instanceof NbtValueExpr.StringSlice
                || expr instanceof NbtValueExpr.MacroParam;
    }

    static List<Tag> evalMcNbtExprAll(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return evalMcNbtExprAll(expr, level, exec, x, y, z, macroArgs, paramNames, true);
    }

    static List<Tag> evalMcNbtExprAll(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames,
            boolean copyMutable
    ) {
        return switch (expr) {
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage()
                        .get(ServerRuntimeCaches.forLevel(level).toMcId(fs.ns()));
                List<Tag> found = readAllMcTagPath(level, root, fs.path(), macroArgs, paramNames);
                yield copyMutable ? copyTagList(found) : found;
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield List.of();
                if (isDirectEntityDataPath(fe.path(), macroArgs, paramNames)
                        && EntityNbtFilterBridge.hasDirectEntityDataKey(e)
                        && EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                    yield readAllEntityCustomDataDirect(level, e, fe.path(), copyMutable, macroArgs, paramNames);
                }
                Tag fast = (fe.path() != null && !fe.path().hasDynamicSegments())
                        ? tryFastReadEntityNbtPath(level, e, fe.path(), copyMutable) : null;
                if (fast != null) yield List.of(fast);
                //? if >=1.20.5 {
                if (isDefinitivelyAbsentEntityComponentPath(level, e, fe.path())) yield List.of();
                //? }
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path(), macroArgs, paramNames);
                yield readAllMcTagPath(level, partial, fe.path(), macroArgs, paramNames);
            }
            case NbtValueExpr.FromBlock fb -> {
                CoordExpr bp = fb.pos();
                double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
                double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
                double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
                BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
                pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
                if (!BlockRuntimeOps.isPosLoaded(level, pos)) yield List.of();
                BlockEntity be = level.getBlockEntity(pos);
                if (be == null) yield List.of();
                yield readBlockEntityPathAll(level, be, fb.path(), copyMutable, macroArgs, paramNames);
            }
            default -> {
                Tag single = evalMcNbtExpr(expr, level, exec, x, y, z, macroArgs, paramNames, copyMutable);
                yield single == null ? List.of() : List.of(single);
            }
        };
    }

    private static Tag evalMacroParamAsNbt(Object v) {
        if (v instanceof String s) {
            return parseMacroSnbt(s);
        }
        if (v instanceof StringTag st) {
            return parseMacroSnbt(tagString(st));
        }
        if (v instanceof Long l) {
            long lv = l;
            return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE)
                    ? IntTag.valueOf((int) lv)
                    : parseMacroSnbt(Long.toString(lv));
        }
        if (v instanceof LongTag lt) {
            long lv = tagLong(lt);
            return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE)
                    ? IntTag.valueOf((int) lv)
                    : parseMacroSnbt(Long.toString(lv));
        }
        if (v instanceof ByteTag bt) return IntTag.valueOf(tagByte(bt));
        if (v instanceof ShortTag st) return IntTag.valueOf(tagShort(st));
        return javaToMcTag(v);
    }

    private static Tag parseMacroSnbt(String snbt) {
        if (snbt == null || snbt.isEmpty()) return null;
        try {
            return parseAnyTag(snbt);
        } catch (Exception e) {
            return null;
        }
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return evalMcNbtExpr(expr, level, exec, x, y, z, macroArgs, paramNames, true);
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames,
            boolean copyMutable
    ) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> {
                Tag cached = resolveCachedLiteralTag(ServerRuntimeCaches.forLevel(level), l.value());
                if (cached == null) yield null;
                yield (!copyMutable || isImmutableTag(cached)) ? cached : cached.copy();
            }
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage()
                        .get(ServerRuntimeCaches.forLevel(level).toMcId(fs.ns()));
                Tag t = readMcTagPath(level, root, fs.path(), macroArgs, paramNames);
                yield (t == null || !copyMutable || isImmutableTag(t)) ? t : t.copy();
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield null;
                if (isDirectEntityDataPath(fe.path(), macroArgs, paramNames)
                        && EntityNbtFilterBridge.hasDirectEntityDataKey(e)
                        && EntityNbtFilterBridge.usesVanillaSaveWithoutId(e)) {
                    Tag t = readEntityCustomDataPathReadOnly(level, e, fe.path(), macroArgs, paramNames);
                    yield (t == null || !copyMutable || isImmutableTag(t)) ? t : t.copy();
                }
                Tag fast = fe.path().hasDynamicSegments() ? null : tryFastReadEntityNbtPath(level, e, fe.path(), copyMutable);
                if (fast != null) yield fast;
                //? if >=1.20.5 {
                if (isDefinitivelyAbsentEntityComponentPath(level, e, fe.path())) yield null;
                //? }
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path(), macroArgs, paramNames);
                yield readMcTagPath(level, partial, fe.path(), macroArgs, paramNames);
            }
            case NbtValueExpr.FromBlock fb -> {
                CoordExpr bp = fb.pos();
                double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
                double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
                double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
                BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
                pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
                if (!BlockRuntimeOps.isPosLoaded(level, pos)) yield null;
                BlockEntity be = level.getBlockEntity(pos);
                if (be == null) yield null;
                yield readBlockEntityPathSingle(level, be, fb.path(), copyMutable, macroArgs, paramNames);
            }
            case NbtValueExpr.StringSlice ss -> {
                List<Tag> srcs = evalMcNbtExprAll(ss.source(), level, exec, x, y, z, macroArgs, paramNames, false);
                if (srcs.size() != 1) yield null;
                Tag src = srcs.get(0);
                String str = (src instanceof StringTag st) ? tagString(st) : src.toString();
                int len = str.length();
                int start = ss.start() == null ? 0 : toInt(evalExpr(ss.start(), level, exec, x, y, z, macroArgs, paramNames));
                int end = ss.end() == null ? len : toInt(evalExpr(ss.end(), level, exec, x, y, z, macroArgs, paramNames));
                if (start < 0) start += len;
                if (end < 0) end += len;
                if (start < 0 || end > len || start > end) yield null;
                yield StringTag.valueOf(str.substring(start, end));
            }
            case NbtValueExpr.MacroParam mp -> {
                int idx = paramNames.indexOf(mp.paramName());
                Object v = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
                if (v == null) yield null;
                if (mp.numericHint() != null) {
                    try {
                        yield irNbtToMcTag(mp.numericHint().boxScaled(1, toDouble(v)));
                    } catch (NumberFormatException e) {
                        yield null;
                    }
                }
                yield evalMacroParamAsNbt(v);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    Tag v = evalMcNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                    if (v == null) yield null;
                    cmp.put(e.getKey(), v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                ListTag list = new ListTag();
                //? if <1.21.5 {
                //byte elemType = 0;
                //for (NbtValueExpr el : l.elements()) {
                //    Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                //    if (v == null) yield null;
                //    byte tid = v.getId();
                //    if (elemType == 0) {
                //        elemType = tid;
                //    } else if (elemType != tid) {
                //        yield null;
                //    }
                //    listAddTag(list, v);
                //}
                //? } else {
                for (NbtValueExpr el : l.elements()) {
                    Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                    if (v == null) yield null;
                    listAddTag(list, v);
                }
                //? }
                yield list;
            }
            case NbtValueExpr.None ignored -> null;
        };
    }

    public static Tag irNbtToMcTag(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtByte b -> ByteTag.valueOf(b.value());
            case NbtValue.NbtShort s -> ShortTag.valueOf(s.value());
            case NbtValue.NbtInt i -> IntTag.valueOf(i.value());
            case NbtValue.NbtLong l -> LongTag.valueOf(l.value());
            case NbtValue.NbtFloat f -> FloatTag.valueOf(f.value());
            case NbtValue.NbtDouble d -> DoubleTag.valueOf(d.value());
            case NbtValue.NbtString s -> StringTag.valueOf(s.value());
            case NbtValue.NbtIntArray a -> new IntArrayTag(a.values().clone());
            case NbtValue.NbtDoubleArray a -> {
                ListTag lt = new ListTag();
                for (double d : a.values()) lt.add(DoubleTag.valueOf(d));
                yield lt;
            }
            case NbtValue.NbtCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    Tag child = irNbtToMcTag(e.getValue());
                    if (child == null) yield null;
                    cmp.put(e.getKey(), child);
                }
                yield cmp;
            }
            case NbtValue.NbtList l -> {
                if (l.isByteArray()) {
                    List<NbtValue> elems = l.elements();
                    byte[] arr = new byte[elems.size()];
                    for (int i = 0; i < elems.size(); i++) {
                        arr[i] = (byte) elems.get(i).asLong();
                    }
                    yield new ByteArrayTag(arr);
                }
                if (l.isLongArray()) {
                    List<NbtValue> elems = l.elements();
                    long[] arr = new long[elems.size()];
                    for (int i = 0; i < elems.size(); i++) {
                        arr[i] = elems.get(i).asLong();
                    }
                    yield new LongArrayTag(arr);
                }
                ListTag lt = new ListTag();
                //? if <1.21.5 {
                //byte elemType = 0;
                //for (NbtValue el : l.elements()) {
                //    Tag converted = irNbtToMcTag(el);
                //    if (converted == null) yield null;
                //    byte tid = converted.getId();
                //    if (elemType == 0) {
                //        elemType = tid;
                //    } else if (elemType != tid) {
                //        yield null;
                //    }
                //    listAddTag(lt, converted);
                //}
                //? } else {
                for (NbtValue el : l.elements()) {
                    Tag converted = irNbtToMcTag(el);
                    if (converted == null) yield null;
                    listAddTag(lt, converted);
                }
                //? }
                yield lt;
            }
        };
    }

    public static Object mcTagToJava(Tag t) {
        if (t instanceof IntTag i) return tagInt(i);
        if (t instanceof ByteTag b) return (int) tagByte(b);
        if (t instanceof ShortTag s) return (int) tagShort(s);
        if (t instanceof LongTag l) return tagLong(l);
        if (t instanceof FloatTag f) return (double) tagFloat(f);
        if (t instanceof DoubleTag d) return tagDouble(d);
        if (t instanceof StringTag s) return tagString(s);
        return t.copy();
    }

    /**
     * Read-only variant of {@link #mcTagToJava(Tag)} that avoids deep-copying mutable tags
     * ({@link CompoundTag}/{@link ListTag}/arrays) when compile-time {@code EffectAnalyzer}
     * proves the callee cannot mutate the backing storage.
     */
    public static Object mcTagToJavaReadOnly(Tag t) {
        if (t instanceof IntTag i) return tagInt(i);
        if (t instanceof ByteTag b) return (int) tagByte(b);
        if (t instanceof ShortTag s) return (int) tagShort(s);
        if (t instanceof LongTag l) return tagLong(l);
        if (t instanceof FloatTag f) return (double) tagFloat(f);
        if (t instanceof DoubleTag d) return tagDouble(d);
        if (t instanceof StringTag s) return tagString(s);
        return t;
    }

    public static Tag javaToMcTag(Object v) {
        if (v == null) return StringTag.valueOf("");
        if (v instanceof Tag t) return t.copy();
        if (v instanceof NbtValue nv) return irNbtToMcTag(nv);
        if (v instanceof Integer i) return IntTag.valueOf(i);
        if (v instanceof Long l) return LongTag.valueOf(l);
        if (v instanceof Double d) return DoubleTag.valueOf(d);
        if (v instanceof Float f) return FloatTag.valueOf(f);
        if (v instanceof Boolean b) return ByteTag.valueOf(b);
        return StringTag.valueOf(String.valueOf(v));
    }

    static String stringifyMacroArg(Object val) {
        if (val == null) return "";
        if (val instanceof String s) return s;
        if (val instanceof Integer i) return Integer.toString(i);
        if (val instanceof Long l) return Long.toString(l);
        if (val instanceof Byte b) return Byte.toString(b);
        if (val instanceof Short s) return Short.toString(s);
        if (val instanceof Double d) return MacroFormatUtil.formatMacroDouble(d);
        if (val instanceof Float f) return MacroFormatUtil.formatMacroDouble(f);
        if (val instanceof StringTag st) return tagString(st);
        if (val instanceof FloatTag ft) return MacroFormatUtil.formatMacroDouble(tagFloat(ft));
        if (val instanceof DoubleTag dt) return MacroFormatUtil.formatMacroDouble(tagDouble(dt));
        if (val instanceof ByteTag bt) return Integer.toString(tagByte(bt));
        if (val instanceof ShortTag st) return Integer.toString(tagShort(st));
        if (val instanceof LongTag lt) return Long.toString(tagLong(lt));
        if (val instanceof IntTag it) return Integer.toString(tagInt(it));
        if (val instanceof NbtValue nv) return nv.asString();
        return String.valueOf(val);
    }

    // ---- Cross-version NBT Tag accessor helpers (MC 1.21.1/1.21.4 vs 1.21.5+) ----

    static byte tagByte(NumericTag t) {
        //? if >=1.21.5 {
        return t.byteValue();
        //? } else {
        //return t.getAsByte();
        //? }
    }

    static short tagShort(NumericTag t) {
        //? if >=1.21.5 {
        return t.shortValue();
        //? } else {
        //return t.getAsShort();
        //? }
    }

    static int tagInt(NumericTag t) {
        //? if >=1.21.5 {
        return t.intValue();
        //? } else {
        //return t.getAsInt();
        //? }
    }

    static long tagLong(NumericTag t) {
        //? if >=1.21.5 {
        return t.longValue();
        //? } else {
        //return t.getAsLong();
        //? }
    }

    static float tagFloat(NumericTag t) {
        //? if >=1.21.5 {
        return t.floatValue();
        //? } else {
        //return t.getAsFloat();
        //? }
    }

    static double tagDouble(NumericTag t) {
        //? if >=1.21.5 {
        return t.doubleValue();
        //? } else {
        //return t.getAsDouble();
        //? }
    }

    static String tagString(StringTag t) {
        //? if >=1.21.5 {
        return t.value();
        //? } else {
        //return t.getAsString();
        //? }
    }

    static Set<String> compoundKeys(CompoundTag cmp) {
        //? if >=1.21.5 {
        return cmp.keySet();
        //? } else {
        //return cmp.getAllKeys();
        //? }
    }

    static int compoundIntOrZero(CompoundTag cmp, String key) {
        //? if >=1.21.5 {
        return cmp.getIntOr(key, 0);
        //? } else {
        //return cmp.getInt(key);
        //? }
    }

    static Tag parseAnyTag(String snbt) throws Exception {
        //? if >=1.21.5 {
        return NBT_TAG_PARSER.parseFully(snbt).copy();
        //? } else {
        //StringReader reader = new StringReader(snbt);
        //Tag tag = new TagParser(reader).readValue();
        //reader.skipWhitespace();
        //if (reader.canRead()) {
        //    throw TagParser.ERROR_TRAILING_DATA.createWithContext(reader);
        //}
        //return tag;
        //? }
    }

    static CompoundTag parseCompoundTag(String snbt) throws Exception {
        //? if >=1.21.5 {
        return TagParser.parseCompoundFully(snbt).copy();
        //? } else {
        //return TagParser.parseTag(snbt);
        //? }
    }

    static void listAddTag(ListTag list, Tag v) {
        // M23: NEVER call ListTag.addAndUnwrap(v) on >=1.21.5 — it corrupts [{"": "hello"}] into ["hello"]!
        list.add(v);
    }

    static int toInt(Object v) {
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return tagInt(nt);
        if (v instanceof NbtValue nv) return nv.asInt();
        if (v == null) return 0;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return 0;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            try {
                double d = Double.parseDouble(s);
                return Double.isFinite(d) ? (int) d : 0;
            } catch (NumberFormatException ignored2) {
                return 0;
            }
        }
    }

    static double toDouble(Object v) {
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return tagDouble(nt);
        if (v instanceof NbtValue nv) return nv.asDouble();
        if (v == null) return 0.0;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return 0.0;
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : 0.0;
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof NumericTag nt) return tagInt(nt) != 0;
        if (v instanceof NbtValue nv) return nv.asBoolean();
        return Boolean.parseBoolean(String.valueOf(v));
    }

    // =========================================================================
    // 5. READ-ONLY NBT MICRO-OPS & PUBLIC NbtPath PARSING (ZERO REFLECTION)
    // =========================================================================

    static NbtPathArgument.NbtPath parsedPathToMcNbtPath(
            NbtPathPackratGrammar.ParsedNbtPath parsed, String rawOriginal
    ) {
        if (parsed == null || parsed.segments().isEmpty()) {
            return null;
        }
        String orig = rawOriginal != null ? rawOriginal : parsed.format();
        if (orig.length() <= 256) {
            NbtPathArgument.NbtPath cached = PARSED_NBT_PATH_CACHE.get(orig);
            if (cached != null) {
                return cached;
            }
        }
        try {
            StringReader reader = new StringReader(orig);
            NbtPathArgument.NbtPath result = NbtPathArgument.nbtPath().parse(reader);
            if (reader.canRead()) {
                return null;
            }
            if (result != null && orig.length() <= 256) {
                PARSED_NBT_PATH_CACHE.put(orig, result);
            }
            return result;
        } catch (Exception ignored) {
            return null;
        }
    }

    static CompiledPath resolveCompiledPathForMcNbtPath(
            ServerLevel level, NbtPathArgument.NbtPath mcPath
    ) {
        if (mcPath == null) return null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        Optional<CompiledPath> byId = caches.mcPathToCompiled.get(mcPath);
        if (byId != null) {
            return byId.orElse(null);
        }
        String raw = mcPath.asString();
        CompiledPath cp = null;
        if (raw != null && !raw.isEmpty() && raw.indexOf('\'') < 0 && !raw.contains("$(")) {
            cp = caches.compiledPaths.get(raw);
            if (cp == null) {
                try {
                    CompiledPath parsed = CompiledPath.parse(raw);
                    if (parsed != null && !parsed.isEmpty() && !parsed.hasDynamicSegments()) {
                        cp = parsed;
                        caches.compiledPaths.put(raw, cp);
                    }
                } catch (RuntimeException ignored) {
                    cp = null;
                }
            }
        }
        caches.mcPathToCompiled.put(mcPath, Optional.ofNullable(cp));
        return cp;
    }

    static boolean executeSilentStorageGet(
            JitExecState state,
            ServerLevel level,
            net.minecraft.resources.Identifier targetId,
            NbtPathArgument.NbtPath path,
            boolean hasScale,
            double scale
    ) {
        if (level == null || level.getServer() == null || targetId == null) {
            return false;
        }
        if (path == null) {
            level.getServer().getCommandStorage().get(targetId);
            state.lastSuccess = true;
            state.lastResult = 1;
            return true;
        }
        CompiledPath cp = resolveCompiledPathForMcNbtPath(level, path);
        if (cp == null) {
            return false;
        }
        CompoundTag root = level.getServer().getCommandStorage().get(targetId);
        Tag found = readUniqueMcTagPath(level, root, cp, null, List.of());
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(tagDouble(nt) * scale);
            return true;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
        return true;
    }

    static boolean executeSilentStorageRemove(
            JitExecState state,
            ServerLevel level,
            net.minecraft.resources.Identifier targetId,
            NbtPathArgument.NbtPath path
    ) {
        if (level == null || level.getServer() == null || targetId == null || path == null) {
            return false;
        }
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(targetId);
        CompiledPath cp = resolveCompiledPathForMcNbtPath(level, path);
        int removed;
        if (cp != null && !hasComplexSegment(cp)) {
            removed = removeMcTagPath(level, root, cp) ? 1 : 0;
        } else {
            removed = path.remove(root);
        }
        if (removed > 0) {
            storage.set(targetId, root);
            state.lastSuccess = true;
            state.lastResult = removed;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
        return true;
    }

    static boolean executeSilentStorageMerge(
            JitExecState state,
            ServerLevel level,
            net.minecraft.resources.Identifier targetId,
            CompoundTag patch
    ) {
        if (level == null || level.getServer() == null || targetId == null || patch == null) {
            return false;
        }
        if (NbtPathArgument.NbtPath.isTooDeep(patch, 0)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(targetId);
        boolean changed = mergeAndDetectChange(root, patch, false);
        if (changed) {
            storage.set(targetId, root);
            state.lastSuccess = true;
            state.lastResult = 1;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
        return true;
    }

    /**
     * Zero-exception silent execution for {@code data modify storage ... (set|merge|append|prepend|insert)}
     * from {@code value} or {@code from storage <source> [<sourcePath>]}, preserving exact Vanilla
     * {@code state.lastSuccess}, {@code state.lastResult} (exact modified/inserted count), depth limits,
     * and {@link CommandStorage#set} dirty marking without throwing {@code CommandSyntaxException}.
     *
     * @return {@code true} if handled completely, or {@code false} to delegate to Vanilla {@code DataCommands}.
     */
    static boolean executeSilentStorageModify(
            JitExecState state,
            ServerLevel level,
            net.minecraft.resources.Identifier targetId,
            NbtPathArgument.NbtPath targetPath,
            StorageOpKind op,
            int insertIdx,
            Tag valueTag,
            net.minecraft.resources.Identifier srcStorageId,
            NbtPathArgument.NbtPath srcPath
    ) {
        if (level == null || level.getServer() == null || targetId == null || targetPath == null) {
            return false;
        }
        CommandStorage storage = level.getServer().getCommandStorage();

        // 1. Resolve source tag(s) without throwing on missing source path!
        Tag singleSrc = null;
        List<Tag> multiSrc = null;
        if (valueTag != null) {
            singleSrc = valueTag;
        } else if (srcStorageId != null) {
            CompoundTag srcRoot = storage.get(srcStorageId);
            if (srcPath == null) {
                singleSrc = srcRoot;
            } else {
                CompiledPath srcCp = resolveCompiledPathForMcNbtPath(level, srcPath);
                if (srcCp == null) {
                    return false;
                }
                if (!hasMultiMatchSegment(srcCp.segments())) {
                    singleSrc = readDeterministicPath(level, srcRoot, srcCp.segments(), null, List.of());
                    if (singleSrc == null) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                } else {
                    multiSrc = readAllMcTagPath(level, srcRoot, srcCp);
                    if (multiSrc.isEmpty()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    if (multiSrc.size() == 1) {
                        singleSrc = multiSrc.get(0);
                        multiSrc = null;
                    }
                }
            }
        } else {
            return false;
        }

        // 2. Apply modification to target storage
        CompoundTag targetRoot = storage.get(targetId);
        CompiledPath dstCp = resolveCompiledPathForMcNbtPath(level, targetPath);
        boolean simpleDst = dstCp != null && !dstCp.isEmpty() && !hasComplexSegment(dstCp);
        int count;

        if (op == StorageOpKind.SET) {
            Tag val = singleSrc != null ? singleSrc : multiSrc.get(multiSrc.size() - 1);
            if (simpleDst) {
                int depth = dstCp.segments().size();
                if (depth >= 512 || (!isImmutableTag(val) && NbtPathArgument.NbtPath.isTooDeep(val, depth))) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                count = modifyMcTagPath(level, targetRoot, dstCp, StorageOpKind.SET, val, 0, false, null, List.of()) ? 1 : 0;
            } else {
                try {
                    count = targetPath.set(targetRoot, val);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
            }
        } else if (op == StorageOpKind.APPEND || op == StorageOpKind.PREPEND || op == StorageOpKind.INSERT) {
            int effIdx = op == StorageOpKind.APPEND ? -1 : (op == StorageOpKind.PREPEND ? 0 : insertIdx);
            if (simpleDst && singleSrc != null) {
                int depth = dstCp.segments().size();
                if (depth >= 512 || (!isImmutableTag(singleSrc) && NbtPathArgument.NbtPath.isTooDeep(singleSrc, depth))) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                count = modifyMcTagPath(level, targetRoot, dstCp, op, singleSrc, effIdx, false, null, List.of()) ? 1 : 0;
            } else {
                List<Tag> srcList = singleSrc != null ? List.of(singleSrc) : multiSrc;
                try {
                    count = targetPath.insert(effIdx, targetRoot, srcList);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
            }
        } else if (op == StorageOpKind.MERGE) {
            CompoundTag mergedSrc;
            boolean ownMerged;
            if (singleSrc != null) {
                if (!(singleSrc instanceof CompoundTag sc) || NbtPathArgument.NbtPath.isTooDeep(sc, 0)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                if (sc.isEmpty()) {
                    return false;
                }
                if (targetId.equals(srcStorageId)) {
                    mergedSrc = sc.copy();
                    ownMerged = true;
                } else {
                    mergedSrc = sc;
                    ownMerged = false;
                }
            } else {
                CompoundTag acc = new CompoundTag();
                for (int i = 0, sz = multiSrc.size(); i < sz; i++) {
                    Tag t = multiSrc.get(i);
                    if (!(t instanceof CompoundTag sc) || NbtPathArgument.NbtPath.isTooDeep(sc, 0)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    acc.merge(sc);
                }
                if (acc.isEmpty()) {
                    return false;
                }
                mergedSrc = acc;
                ownMerged = true;
            }
            if (simpleDst) {
                count = modifyMcTagPath(level, targetRoot, dstCp, StorageOpKind.MERGE, mergedSrc, 0, ownMerged, null, List.of()) ? 1 : 0;
            } else {
                List<Tag> targets;
                try {
                    targets = targetPath.getOrCreate(targetRoot, CompoundTag::new);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                count = 0;
                for (int i = 0, sz = targets.size(); i < sz; i++) {
                    Tag tgt = targets.get(i);
                    if (!(tgt instanceof CompoundTag tgtCmp)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    if (mergeAndDetectChange(tgtCmp, mergedSrc, false)) {
                        count++;
                    }
                }
            }
        } else {
            return false;
        }

        if (count > 0) {
            storage.set(targetId, targetRoot);
            state.lastSuccess = true;
            state.lastResult = count;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
        return true;
    }

    public static Object getStorageRoot(ServerLevel level, Object storageIdObj) {
        if (level == null || level.getServer() == null) return null;
        var id = resolveDynamicStorageMcId(level, null, storageIdObj);
        return id == null ? null : level.getServer().getCommandStorage().get(id);
    }

    public static Object getEntityRoot(ServerLevel level, Entity target) {
        if (target == null) return null;
        return EntityNbtFilterBridge.saveUnfiltered(target);
    }

    public static Object nbtGetKey(Object parentTag, String key) {
        if (!(parentTag instanceof CompoundTag cmp) || key == null) return null;
        return cmp.get(key);
    }

    public static Object nbtGetIndex(Object parentTag, int index) {
        if (!(parentTag instanceof Tag tag)) return null;
        return readIndexedTag(tag, index);
    }

    public static int nbtTagToScaledInt(JitExecState state, Object tagOrNull, double scale, boolean hasScale) {
        if (!(tagOrNull instanceof Tag found) || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return 0;
            }
            int res = Mth.floor(tagDouble(nt) * scale);
            state.lastSuccess = true;
            state.lastResult = res;
            return res;
        }
        int res = mcTagDataGetResult(found, 1.0);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    public static boolean nbtTagExists(Object tagOrNull) {
        return tagOrNull instanceof Tag t && !(t instanceof EndTag);
    }

    private static net.minecraft.resources.Identifier resolveDynamicStorageMcId(
            ServerLevel level, JitExecState state, Object idObj
    ) {
        if (idObj == null) return null;
        if (idObj instanceof net.minecraft.resources.Identifier mcId) return mcId;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
        if (idObj instanceof ResourceId rid) return caches.toMcId(rid);
        if (idObj instanceof McArgUnpacker.ResourceRef ref) {
            return ref.isTag() ? null : caches.toMcId(ref.id());
        }
        if (idObj instanceof String s) return caches.parseMcIdCached(s);
        return null;
    }
}
