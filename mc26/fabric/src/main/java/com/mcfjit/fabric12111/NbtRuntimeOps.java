package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#NBT} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns command storage, entity/block NBT path access, {@code execute store} sink commits,
 * MC {@link Tag} &harr; {@link NbtValue} conversions, and strictly bounded LRU path caches.
 */
public final class NbtRuntimeOps {

    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();
    private static final TagParser<Tag> NBT_TAG_PARSER = TagParser.create(NbtOps.INSTANCE);

    // Strictly bounded LRU caches (ADR-7)
    private static final BoundedReadCache<String, NbtPathArgument.NbtPath> NBT_PATH_CACHE = new BoundedReadCache<>(2048);
    private static final BoundedReadCache<String, CompiledPath> COMPILED_PATH_CACHE = new BoundedReadCache<>(4096);

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    private NbtRuntimeOps() {}

    public static void clearCaches() {
        NBT_PATH_CACHE.clear();
        COMPILED_PATH_CACHE.clear();
        TL_DECIMAL_FORMAT.remove();
    }

    // ---- BridgeDomain.NBT Public Static ABI Methods ----

    public static boolean storageExists(ServerLevel level, Object nsObj, Object pathObj) {
        if (level == null || level.getServer() == null
                || !(nsObj instanceof ResourceId ns)
                || !(pathObj instanceof CompiledPath path)) {
            return false;
        }
        Identifier id = BlockRuntimeOps.toIdentifier(ns);
        CompoundTag root = level.getServer().getCommandStorage().get(id);
        return readMcTagPath(root, path) != null;
    }

    public static int storageDataCount(ServerLevel level, Object storageIdObj, Object compiledPathObj) {
        if (level == null || level.getServer() == null
                || !(storageIdObj instanceof ResourceId ns)
                || !(compiledPathObj instanceof CompiledPath path)) {
            return 0;
        }
        Identifier id = BlockRuntimeOps.toIdentifier(ns);
        CompoundTag root = level.getServer().getCommandStorage().get(id);
        return countMcTagPath(root, path);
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
        ResourceId ns = (ResourceId) nsObj;
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrdinal];
        Identifier storageId = BlockRuntimeOps.toIdentifier(ns);
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(storageId);

        if (op == StorageOpKind.GET) {
            Tag found = readMcTagPath(root, path);
            if (found != null) {
                state.lastSuccess = true;
                state.lastResult = mcTagDataGetResult(found, scale);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }
        if (op == StorageOpKind.REMOVE) {
            boolean ok = removeMcTagPath(root, path);
            if (ok) storage.set(storageId, root);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        List<String> paramNames = (List<String>) paramNamesObj;
        Tag val = evalMcNbtExpr((NbtValueExpr) valueExprObj, level, exec, x, y, z, macroArgs, paramNames);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ok = modifyMcTagPath(root, path, op, val, op == StorageOpKind.INSERT ? (int) scale : 0);
        if (ok) {
            storage.set(storageId, root);
        }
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
        StateLoc sink = (StateLoc) sinkLocObj;
        NumericType numType = (NumericType) numTypeObj;
        switch (sink) {
            case StateLoc.Score st -> {
                if (st.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                    ScoreRuntimeOps.setNamedScore(level, n.name(), st.slot().objective(), val);
                } else {
                    ServerScoreboard sb = level.getScoreboard();
                    Objective obj = ScoreRuntimeOps.getObjectiveCached(sb, st.slot().objective());
                    if (obj == null || obj.getCriteria().isReadOnly()) return;
                    List<ScoreHolder> holders = ScoreRuntimeOps.resolveScoreHolders(
                            st.slot().holder(), level, exec, x, y, z, null, List.of());
                    for (int i = 0; i < holders.size(); i++) {
                        sb.getOrCreatePlayerScore(holders.get(i), obj).set(val);
                    }
                }
            }
            case StateLoc.Storage st -> {
                Identifier sid = BlockRuntimeOps.toIdentifier(st.ns());
                CommandStorage storage = level.getServer().getCommandStorage();
                CompoundTag root = storage.get(sid);
                Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                if (modifyMcTagPath(root, st.path(), StorageOpKind.SET, boxed)) {
                    storage.set(sid, root);
                }
            }
            case StateLoc.EntityField ef -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ef.entity(), level, exec, x, y, z, null, List.of());
                if (e != null) {
                    EntityRuntimeOps.applyEntityFieldWrite(e, ef.field(), val * scale);
                }
            }
            case StateLoc.EntityPath ep -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ep.entity(), level, exec, x, y, z, null, List.of());
                if (e != null && !(e instanceof Player)) {
                    UUID savedUuid = e.getUUID();
                    TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
                    e.saveWithoutId(out);
                    CompoundTag full = out.buildResult();
                    Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    if (modifyMcTagPath(full, ep.path(), StorageOpKind.SET, boxed)) {
                        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
                        e.load(in);
                        e.setUUID(savedUuid);
                    }
                }
            }
            case StateLoc.BlockPath bp -> commitBlockPathStore(level, x, y, z, bp, numType, scale, val);
            case StateLoc.Bossbar bb -> commitBossbarStore(level, bb, val);
            default -> {}
        }
    }

    static void commitBlockPathStore(
            ServerLevel level, double x, double y, double z,
            StateLoc.BlockPath bp, NumericType numType, double scale, int val
    ) {
        double bx = bp.pos().x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.pos().x().value() : bp.pos().x().value();
        double by = bp.pos().y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.pos().y().value() : bp.pos().y().value();
        double bz = bp.pos().z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.pos().z().value() : bp.pos().z().value();
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
        if (modifyMcTagPath(full, bp.path(), StorageOpKind.SET, boxed, 0)) {
            saveBlockEntityNbt(level, pos, be, full);
        }
    }

    static void commitBossbarStore(ServerLevel level, StateLoc.Bossbar bb, int val) {
        CustomBossEvent bar = level.getServer().getCustomBossEvents().get(BlockRuntimeOps.toIdentifier(bb.id()));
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
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(
                refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? null : tryFastReadEntityNbtPath(e, path);
        if (found == null) {
            CompoundTag partial = saveEntityForCompiledPath(e, path);
            found = (path == null || path.isEmpty()) ? partial : readMcTagPath(partial, path);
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
            state.lastResult = Mth.floor(nt.doubleValue() * scale);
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
            state.invalidateCssCache();
            return;
        }
        Tag val = evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            state.invalidateCssCache();
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        UUID savedUuid = e.getUUID();

        String dstKey = TurboConfig.isNbtFilterEnabled(level != null ? level.getServer() : null)
                ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = modifyMcTagPath(partialDst, path, op, val, insertIdx);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                state.invalidateCssCache();
                return;
            }
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
            state.lastSuccess = true;
            state.lastResult = 1;
            state.invalidateCssCache();
            return;
        }

        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = modifyMcTagPath(full, path, op, val, insertIdx);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
        state.invalidateCssCache();
    }

    @SuppressWarnings("unchecked")
    public static void entityDataRemovePath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(
                refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            state.invalidateCssCache();
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        UUID savedUuid = e.getUUID();
        String dstKey = TurboConfig.isNbtFilterEnabled(level != null ? level.getServer() : null)
                ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = removeMcTagPath(partialDst, path);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                state.invalidateCssCache();
                return;
            }
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
            state.lastSuccess = true;
            state.lastResult = 1;
            state.invalidateCssCache();
            return;
        }
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = removeMcTagPath(full, path);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
        state.invalidateCssCache();
    }

    public static void blockDataGet(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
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
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? tag : readMcTagPath(tag, path);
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
            state.lastResult = Mth.floor(nt.doubleValue() * scale);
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
        BlockPos pos = BlockPos.containing(bx, by, bz);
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
        Tag val = evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = modifyMcTagPath(full, (CompiledPath) pathObj, STORAGE_OP_VALUES[opOrd], val, insertIdx);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void blockDataRemove(
            JitExecState state, ServerLevel level, double bx, double by, double bz, Object pathObj
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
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
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = removeMcTagPath(full, (CompiledPath) pathObj);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void saveBlockEntityNbt(ServerLevel level, BlockPos pos, BlockEntity be, CompoundTag full) {
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
        BlockState bs = level.getBlockState(pos);
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), full);
        be.loadWithComponents(in);
        be.setChanged();
        level.sendBlockUpdated(pos, bs, bs, 3);
    }

    // ---- Entity NBT Filtered Read & Path Extraction Helpers ----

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
        String single = extractTopLevelKey(path);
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

    static Boolean tryFastEntityDataExists(Entity e, CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk) {
            return switch (fk.key()) {
                case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "fall_distance" -> Boolean.TRUE;
                case "NoGravity" -> e.isNoGravity();
                case "Silent" -> e.isSilent();
                case "Glowing" -> e.hasGlowingTag();
                case "Tags" -> !e.entityTags().isEmpty();
                default -> null;
            };
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc && fc.filter().isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        return null;
    }

    static Tag tryFastReadEntityNbtPath(Entity e, CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) return null;
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) return null;
        String k = fk.key();
        if (segs.size() == 1) {
            return switch (k) {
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
                //? if >=26.3 {
                case "Invulnerable" -> ByteTag.valueOf(e.isPermanentlyInvulnerable());
                //? } else {
                //case "Invulnerable" -> ByteTag.valueOf(e.isInvulnerable());
                //? }
                case "NoGravity" -> e.isNoGravity() ? ByteTag.ONE : null;
                case "Silent" -> e.isSilent() ? ByteTag.ONE : null;
                case "Glowing" -> e.hasGlowingTag() ? ByteTag.ONE : null;
                case "Fire" -> ShortTag.valueOf((short) e.getRemainingFireTicks());
                case "Air" -> ShortTag.valueOf((short) e.getAirSupply());
                case "fall_distance" -> DoubleTag.valueOf(e.fallDistance);
                case "UUID" -> new IntArrayTag(UUIDUtil.uuidToIntArray(e.getUUID()));
                case "Tags" -> {
                    Set<String> tags = e.entityTags();
                    if (tags.isEmpty()) yield null;
                    ListTag lt = new ListTag();
                    for (String t : tags) lt.add(StringTag.valueOf(t));
                    yield lt;
                }
                case "interpolation_duration" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration()) : null;
                case "start_interpolation" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getTransformationInterpolationDelay()) : null;
                case "view_range" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getViewRange()) : null;
                default -> null;
            };
        }
        if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            int i = idx.index();
            return switch (k) {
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
                    yield IntTag.valueOf(UUIDUtil.uuidToIntArray(e.getUUID())[pos]);
                }
                default -> null;
            };
        }
        if (segs.size() >= 3 && "item".equals(k)
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "components".equals(fk1.key())
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey fk2
                && ("minecraft:custom_data".equals(fk2.key()) || "custom_data".equals(fk2.key()))) {
            ItemStack stack = null;
            if (e instanceof Display.ItemDisplay id) {
                SlotAccess sa = id.getSlot(0);
                if (sa != null) stack = sa.get();
            } else if (e instanceof ItemEntity ie) {
                stack = ie.getItem();
            }
            if (stack == null || stack.isEmpty()) return null;
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return null;
            CompoundTag customTag = cd.copyTag();
            if (segs.size() == 3) return customTag;
            CompiledPath tail = new CompiledPath(segs.subList(3, segs.size()), path.rawPath());
            return readMcTagPath(customTag, tail);
        }
        return null;
    }

    // ---- MC NBT Path Traversal ----

    static int countMcTagPath(CompoundTag root, CompiledPath path) {
        if (root == null) return 0;
        if (path == null || path.isEmpty()) return 1;
        if (hasComplexSegment(path)) {
            try {
                NbtPathArgument.NbtPath p = getCachedNbtPath(path.rawPath());
                return p.get(root).size();
            } catch (Exception e) {
                return 0;
            }
        }
        return readMcTagPath(root, path) != null ? 1 : 0;
    }

    static Tag readMcTagPath(CompoundTag root, CompiledPath path) {
        if (root == null) return null;
        if (path == null || path.isEmpty()) return root;
        if (hasComplexSegment(path)) {
            try {
                NbtPathArgument.NbtPath p = getCachedNbtPath(path.rawPath());
                List<Tag> found = p.get(root);
                return found.isEmpty() ? null : found.get(0);
            } catch (Exception e) {
                return null;
            }
        }
        Tag cur = root;
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (cur instanceof ListTag list) {
                    int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                    if (pos < 0 || pos >= list.size()) return null;
                    cur = list.get(pos);
                } else if (cur instanceof IntArrayTag arr) {
                    int[] a = arr.getAsIntArray();
                    int pos = idx.index() < 0 ? a.length + idx.index() : idx.index();
                    if (pos < 0 || pos >= a.length) return null;
                    cur = IntTag.valueOf(a[pos]);
                } else if (cur instanceof ByteArrayTag arr) {
                    byte[] a = arr.getAsByteArray();
                    int pos = idx.index() < 0 ? a.length + idx.index() : idx.index();
                    if (pos < 0 || pos >= a.length) return null;
                    cur = ByteTag.valueOf(a[pos]);
                } else if (cur instanceof LongArrayTag arr) {
                    long[] a = arr.getAsLongArray();
                    int pos = idx.index() < 0 ? a.length + idx.index() : idx.index();
                    if (pos < 0 || pos >= a.length) return null;
                    cur = LongTag.valueOf(a[pos]);
                } else {
                    return null;
                }
            } else {
                return null;
            }
        }
        return cur;
    }

    static boolean removeMcTagPath(CompoundTag root, CompiledPath path) {
        if (root == null || path == null || path.isEmpty()) return false;
        if (hasComplexSegment(path)) {
            try {
                return getCachedNbtPath(path.rawPath()).remove(root) > 0;
            } catch (Exception e) {
                return false;
            }
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                parent = cmp.get(fk.key());
                if (parent == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (!(parent instanceof ListTag list)) return false;
                int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                if (pos < 0 || pos >= list.size()) return false;
                parent = list.get(pos);
            } else {
                return false;
            }
        }
        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && parent instanceof CompoundTag cmp) {
            if (!cmp.contains(fk.key())) return false;
            cmp.remove(fk.key());
            return true;
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && parent instanceof ListTag list) {
            int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
            if (pos < 0 || pos >= list.size()) return false;
            list.remove(pos);
            return true;
        }
        return false;
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value) {
        return modifyMcTagPath(root, path, op, value, 0);
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx) {
        if (root == null || value == null) return false;
        if (path == null || path.isEmpty()) {
            if (op == StorageOpKind.MERGE && value instanceof CompoundTag cmp) {
                if (cmp.isEmpty()) return false;
                CompoundTag before = root.copy();
                root.merge(cmp);
                return !before.equals(root);
            }
            return false;
        }
        if (op == StorageOpKind.MERGE && !(value instanceof CompoundTag)) {
            return false;
        }
        if (hasComplexSegment(path)) {
            try {
                NbtPathArgument.NbtPath p = getCachedNbtPath(path.rawPath());
                return switch (op) {
                    case SET -> p.set(root, value.copy()) > 0;
                    case MERGE -> {
                        CompoundTag cmp = (CompoundTag) value;
                        List<Tag> targets = p.getOrCreate(root, CompoundTag::new);
                        for (Tag t : targets) {
                            if (!(t instanceof CompoundTag)) yield false;
                        }
                        boolean changed = false;
                        for (Tag t : targets) {
                            CompoundTag tc = (CompoundTag) t;
                            CompoundTag before = tc.copy();
                            tc.merge(cmp);
                            if (!before.equals(tc)) {
                                changed = true;
                            }
                        }
                        yield changed;
                    }
                    case APPEND -> p.insert(-1, root, List.of(value.copy())) > 0;
                    case PREPEND -> p.insert(0, root, List.of(value.copy())) > 0;
                    case INSERT -> p.insert(insertIdx, root, List.of(value.copy())) > 0;
                    default -> false;
                };
            } catch (Exception e) {
                return false;
            }
        }

        boolean isListInsertOp = op == StorageOpKind.APPEND || op == StorageOpKind.PREPEND || op == StorageOpKind.INSERT;
        int effInsertIdx = switch (op) {
            case APPEND -> -1;
            case PREPEND -> 0;
            case INSERT -> insertIdx;
            default -> 0;
        };

        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                Tag next = cmp.get(fk.key());
                if (next == null) {
                    if (isListInsertOp) {
                        int emptyPos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (emptyPos != 0) return false;
                    } else if (op == StorageOpKind.MERGE && ((CompoundTag) value).isEmpty()) {
                        return false;
                    }
                    boolean nextIsIndex = segs.get(i + 1) instanceof CompiledPath.PathSegment.Index;
                    if (nextIsIndex) return false;
                    next = new CompoundTag();
                    cmp.put(fk.key(), next);
                }
                parent = next;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (!(parent instanceof ListTag list)) return false;
                int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                if (pos < 0 || pos >= list.size()) return false;
                parent = list.get(pos);
            } else {
                return false;
            }
        }

        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && parent instanceof CompoundTag cmp) {
            return switch (op) {
                case SET -> {
                    Tag old = cmp.get(fk.key());
                    Tag copy = value.copy();
                    if (Objects.equals(old, copy)) yield false;
                    cmp.put(fk.key(), copy);
                    yield true;
                }
                case MERGE -> {
                    CompoundTag srcCmp = (CompoundTag) value;
                    Tag existing = cmp.get(fk.key());
                    if (existing == null) {
                        if (srcCmp.isEmpty()) yield false;
                        cmp.put(fk.key(), srcCmp.copy());
                        yield true;
                    }
                    if (!(existing instanceof CompoundTag ec)) yield false;
                    CompoundTag before = ec.copy();
                    ec.merge(srcCmp);
                    yield !before.equals(ec);
                }
                case APPEND, PREPEND, INSERT -> {
                    Tag existing = cmp.get(fk.key());
                    if (existing == null) {
                        int pos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (pos != 0) yield false;
                        ListTag created = new ListTag();
                        if (!created.addTag(0, value.copy())) yield false;
                        cmp.put(fk.key(), created);
                        yield true;
                    }
                    if (!(existing instanceof CollectionTag col)) yield false;
                    yield insertIntoCollectionTagExact(col, effInsertIdx, value);
                }
                default -> false;
            };
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && parent instanceof ListTag list) {
            int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
            if (pos < 0 || pos >= list.size()) return false;
            if (op == StorageOpKind.SET) {
                Tag copy = value.copy();
                if (Objects.equals(list.get(pos), copy)) return false;
                list.set(pos, copy);
                return true;
            }
            if (op == StorageOpKind.MERGE) {
                if (!(list.get(pos) instanceof CompoundTag dstCmp)) return false;
                CompoundTag before = dstCmp.copy();
                dstCmp.merge((CompoundTag) value);
                return !before.equals(dstCmp);
            }
            if (isListInsertOp) {
                if (!(list.get(pos) instanceof CollectionTag innerCol)) return false;
                return insertIntoCollectionTagExact(innerCol, effInsertIdx, value);
            }
        }
        return false;
    }

    @SuppressWarnings("rawtypes")
    private static boolean insertIntoCollectionTagExact(CollectionTag col, int rawIndex, Tag value) {
        int pos = rawIndex < 0 ? col.size() + rawIndex + 1 : rawIndex;
        if (pos < 0 || pos > col.size()) return false;
        try {
            return col.addTag(pos, value.copy());
        } catch (IndexOutOfBoundsException e) {
            return false;
        }
    }

    static boolean hasComplexSegment(CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (!(s instanceof CompiledPath.PathSegment.FieldKey) && !(s instanceof CompiledPath.PathSegment.Index)) {
                return true;
            }
        }
        return false;
    }

    static NbtPathArgument.NbtPath getCachedNbtPath(String raw) throws Exception {
        NbtPathArgument.NbtPath cached = NBT_PATH_CACHE.get(raw);
        if (cached != null) return cached;
        NbtPathArgument.NbtPath parsed = NbtPathArgument.NbtPath.of(raw);
        NBT_PATH_CACHE.put(raw, parsed);
        return parsed;
    }

    static CompiledPath parseCompiledPathCached(String raw) {
        if (raw == null || raw.isEmpty()) return CompiledPath.ROOT;
        return COMPILED_PATH_CACHE.computeIfAbsent(raw, CompiledPath::parse);
    }

    static int mcTagDataGetResult(Tag tag, double scale) {
        if (tag instanceof NumericTag nt) return Mth.floor(nt.doubleValue() * scale);
        if (tag instanceof StringTag st) return st.value().length();
        if (tag instanceof ListTag lt) return lt.size();
        if (tag instanceof CompoundTag ct) return ct.size();
        if (tag instanceof IntArrayTag ia) return ia.size();
        if (tag instanceof ByteArrayTag ba) return ba.size();
        if (tag instanceof LongArrayTag la) return la.size();
        return 0;
    }

    // ---- Expr & NbtValueExpr Evaluation + Tag <-> IR NbtValue Conversions ----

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
                    if (sc.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                        yield ScoreRuntimeOps.getNamedScore(level, n.name(), sc.slot().objective());
                    }
                    Objective obj = ScoreRuntimeOps.getObjectiveCached(level.getScoreboard(), sc.slot().objective());
                    if (obj == null) yield 0;
                    List<ScoreHolder> hs = ScoreRuntimeOps.resolveScoreHolders(
                            sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                    if (hs.isEmpty()) yield 0;
                    ReadOnlyScoreInfo info = level.getScoreboard().getPlayerScoreInfo(hs.get(0), obj);
                    yield info == null ? 0 : info.value();
                }
                case StateLoc.Storage st -> {
                    CompoundTag root = level.getServer().getCommandStorage().get(BlockRuntimeOps.toIdentifier(st.ns()));
                    Tag t = readMcTagPath(root, st.path());
                    yield t == null ? null : mcTagToJava(t);
                }
                default -> 0;
            };
            case Expr.Vec3 v -> new double[]{
                    toDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
            case Expr.NbtTemplate nt -> evalMcNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
            default -> 0;
        };
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> irNbtToMcTag(l.value());
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage().get(BlockRuntimeOps.toIdentifier(fs.ns()));
                Tag t = readMcTagPath(root, fs.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield null;
                Tag fast = tryFastReadEntityNbtPath(e, fe.path());
                if (fast != null) yield fast;
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path());
                Tag t = readMcTagPath(partial, fe.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.FromBlock fb -> {
                CoordExpr bp = fb.pos();
                double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
                double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
                double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
                BlockPos pos = BlockPos.containing(bx, by, bz);
                if (!BlockRuntimeOps.isPosLoaded(level, pos)) yield null;
                BlockEntity be = level.getBlockEntity(pos);
                if (be == null) yield null;
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                Tag t = fb.path().isEmpty() ? tag : readMcTagPath(tag, fb.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.StringSlice ss -> {
                Tag src = evalMcNbtExpr(ss.source(), level, exec, x, y, z, macroArgs, paramNames);
                if (src == null) yield null;
                String str = (src instanceof StringTag st) ? st.value() : src.toString();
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
                    yield irNbtToMcTag(mp.numericHint().boxScaled(1, toDouble(v)));
                }
                yield javaToMcTag(v);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    Tag v = evalMcNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) cmp.put(e.getKey(), v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                ListTag list = new ListTag();
                for (NbtValueExpr el : l.elements()) {
                    Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) list.addAndUnwrap(v);
                }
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
            case NbtValue.NbtIntArray a -> new IntArrayTag(a.values());
            case NbtValue.NbtDoubleArray a -> {
                ListTag lt = new ListTag();
                for (double d : a.values()) lt.add(DoubleTag.valueOf(d));
                yield lt;
            }
            case NbtValue.NbtCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    cmp.put(e.getKey(), irNbtToMcTag(e.getValue()));
                }
                yield cmp;
            }
            case NbtValue.NbtList l -> {
                ListTag lt = new ListTag();
                for (NbtValue el : l.elements()) {
                    lt.addAndUnwrap(irNbtToMcTag(el));
                }
                yield lt;
            }
        };
    }

    /**
     * Converts a Vanilla MC {@link Tag} into an IR {@link NbtValue}, returning {@code null}
     * (fail-closed) for tag kinds not representable losslessly in {@link NbtValue}
     * (e.g. {@link ByteArrayTag} / {@link LongArrayTag}).
     */
    public static NbtValue mcTagToIrNbt(Tag tag) {
        if (tag == null) return null;
        if (tag instanceof ByteTag b) return new NbtValue.NbtByte(b.byteValue());
        if (tag instanceof ShortTag s) return new NbtValue.NbtShort(s.shortValue());
        if (tag instanceof IntTag i) return new NbtValue.NbtInt(i.intValue());
        if (tag instanceof LongTag l) return new NbtValue.NbtLong(l.longValue());
        if (tag instanceof FloatTag f) return new NbtValue.NbtFloat(f.floatValue());
        if (tag instanceof DoubleTag d) return new NbtValue.NbtDouble(d.doubleValue());
        if (tag instanceof StringTag s) return new NbtValue.NbtString(s.value());
        if (tag instanceof IntArrayTag a) return new NbtValue.NbtIntArray(a.getAsIntArray());
        if (tag instanceof CompoundTag c) {
            Map<String, NbtValue> map = new LinkedHashMap<>(c.size());
            for (String k : c.keySet()) {
                NbtValue child = mcTagToIrNbt(c.get(k));
                if (child == null) return null;
                map.put(k, child);
            }
            return new NbtValue.NbtCompound(map);
        }
        if (tag instanceof ListTag l) {
            List<NbtValue> elems = new ArrayList<>(l.size());
            for (Tag el : l) {
                NbtValue child = mcTagToIrNbt(el);
                if (child == null) return null;
                elems.add(child);
            }
            return new NbtValue.NbtList(elems);
        }
        return null;
    }

    public static Object mcTagToJava(Tag t) {
        if (t instanceof IntTag i) return i.intValue();
        if (t instanceof ByteTag b) return (int) b.byteValue();
        if (t instanceof ShortTag s) return (int) s.shortValue();
        if (t instanceof LongTag l) return l.longValue();
        if (t instanceof FloatTag f) return (double) f.floatValue();
        if (t instanceof DoubleTag d) return d.doubleValue();
        if (t instanceof StringTag s) return s.value();
        return t.copy();
    }

    public static Tag javaToMcTag(Object v) {
        if (v == null) return StringTag.valueOf("");
        if (v instanceof Tag t) return t.copy();
        if (v instanceof EntityRuntimeOps.LinkedTransformation lt) return irNbtToMcTag(lt.raw());
        if (v instanceof NbtValue nv) return irNbtToMcTag(nv);
        if (v instanceof Integer i) return IntTag.valueOf(i);
        if (v instanceof Long l) return LongTag.valueOf(l);
        if (v instanceof Double d) return DoubleTag.valueOf(d);
        if (v instanceof Float f) return FloatTag.valueOf(f);
        if (v instanceof Byte b) return ByteTag.valueOf(b);
        if (v instanceof Short s) return ShortTag.valueOf(s);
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
        if (val instanceof Double d) return TL_DECIMAL_FORMAT.get().format(d);
        if (val instanceof Float f) return TL_DECIMAL_FORMAT.get().format(f);
        if (val instanceof StringTag st) return st.value();
        if (val instanceof FloatTag ft) return TL_DECIMAL_FORMAT.get().format(ft.floatValue());
        if (val instanceof DoubleTag dt) return TL_DECIMAL_FORMAT.get().format(dt.doubleValue());
        if (val instanceof ByteTag bt) return Integer.toString(bt.byteValue());
        if (val instanceof ShortTag st) return Integer.toString(st.shortValue());
        if (val instanceof LongTag lt) return Long.toString(lt.longValue());
        if (val instanceof IntTag it) return Integer.toString(it.intValue());
        if (val instanceof EntityRuntimeOps.LinkedTransformation lt) return lt.raw().asString();
        if (val instanceof NbtValue nv) return nv.asString();
        return String.valueOf(val);
    }

    static Tag parseAnyTag(String snbt) throws Exception {
        return NBT_TAG_PARSER.parseFully(snbt);
    }

    static CompoundTag parseCompoundTag(String snbt) throws Exception {
        return TagParser.parseCompoundFully(snbt);
    }

    static int toInt(Object v) {
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return nt.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        return v == null ? 0 : Integer.parseInt(String.valueOf(v));
    }

    static double toDouble(Object v) {
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return nt.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return v == null ? 0.0 : Double.parseDouble(String.valueOf(v));
    }

    static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof NumericTag nt) return nt.intValue() != 0;
        if (v instanceof NbtValue nv) return nv.asBoolean();
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
