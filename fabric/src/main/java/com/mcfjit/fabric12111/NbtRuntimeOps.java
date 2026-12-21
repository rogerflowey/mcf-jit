package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCustomData;
import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.*;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.item.ItemEntity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BlockEntity;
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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#NBT} static runtime bridge (ADR-4 &amp; ADR-7):
 * command storage, entity/block NBT path get/modify/remove, {@code execute store} sink commits,
 * and cross-version MC 1.21.1–1.21.11 NBT tag/path helpers backed by server-scoped bounded LRU caches.
 */
public final class NbtRuntimeOps {

    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    //? if >=1.21.5 {
    private static final TagParser<Tag> NBT_TAG_PARSER = TagParser.create(NbtOps.INSTANCE);
    //? }

    /** Link-time pre-converted {@link NbtValueExpr.Literal} stored directly in hidden-class {@code classData}. */
    record LinkedNbtLiteral(NbtValueExpr.Literal raw, Tag templateTag, boolean immutableTag) {}

    /** Link-time pre-built Mojang {@code NbtPathArgument.Node} for static path segments in {@link NbtPathChain}. */
    record LinkedNbtPathNode(NbtPathChain.StaticSegment segment, Object mcNode) {}

    private static final NumericType[] NUMERIC_TYPE_VALUES = NumericType.values();

    /**
     * Mapping-independent {@code MethodHandle} splicer for Mojang {@link NbtPathArgument.NbtPath}
     * {@code Node[]} construction (zero hardcoded obfuscated/intermediary class or field names).
     * Probes 6 canonical paths once on init and gracefully falls back to {@code NbtPath.of(raw)} if unavailable.
     */
    private static final class NbtPathSplicer {
        static final boolean READY;
        static final Class<?> NODE_CLASS;
        static final MethodHandle NEW_NBT_PATH;
        static final MethodHandle NEW_FIELD_KEY;
        static final MethodHandle NEW_INDEX;
        static final Object ALL_ELEMENTS_NODE;
        static final MethodHandle NEW_ROOT_FILTER;
        static final MethodHandle NEW_MATCH_OBJECT;
        static final MethodHandle NEW_MATCH_ELEMENT;

        static {
            boolean ready = false;
            Class<?> nodeClass = null;
            MethodHandle newPath = null;
            MethodHandle newFieldKey = null;
            MethodHandle newIndex = null;
            Object allElems = null;
            MethodHandle newRootFilter = null;
            MethodHandle newMatchObject = null;
            MethodHandle newMatchElement = null;
            try {
                Field nodesField = null;
                for (Field f : NbtPathArgument.NbtPath.class.getDeclaredFields()) {
                    if (f.getType().isArray()) {
                        nodesField = f;
                        break;
                    }
                }
                Constructor<?> pathCtor = null;
                for (Constructor<?> c : NbtPathArgument.NbtPath.class.getDeclaredConstructors()) {
                    Class<?>[] pts = c.getParameterTypes();
                    if (pts.length == 3
                            && pts[0] == String.class
                            && pts[1].isArray()
                            && Object2IntMap.class.isAssignableFrom(pts[2])) {
                        pathCtor = c;
                        break;
                    }
                }
                if (nodesField != null && pathCtor != null) {
                    nodesField.setAccessible(true);
                    pathCtor.setAccessible(true);
                    nodeClass = nodesField.getType().getComponentType();
                    MethodHandles.Lookup lookup = MethodHandles.lookup();
                    newPath = lookup.unreflectConstructor(pathCtor).asType(
                            MethodType.methodType(NbtPathArgument.NbtPath.class, String.class, Object.class, Object2IntMap.class));

                    Object fkProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("a")), 0);
                    Object idxProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("[0]")), 0);
                    Object allProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("[]")), 0);
                    Object rootProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("{}")), 0);
                    Object objProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("a{}")), 0);
                    Object elProbe = Array.get(nodesField.get(NbtPathArgument.NbtPath.of("[{}]")), 0);

                    newFieldKey = unreflectNodeCtor(lookup, fkProbe.getClass(), String.class);
                    newIndex = unreflectNodeCtor(lookup, idxProbe.getClass(), int.class);
                    allElems = allProbe;
                    newRootFilter = unreflectNodeCtor(lookup, rootProbe.getClass(), CompoundTag.class);
                    newMatchObject = unreflectNodeCtor(lookup, objProbe.getClass(), String.class, CompoundTag.class);
                    newMatchElement = unreflectNodeCtor(lookup, elProbe.getClass(), CompoundTag.class);

                    ready = newFieldKey != null && newIndex != null && allElems != null
                            && newRootFilter != null && newMatchObject != null && newMatchElement != null;
                }
            } catch (Throwable ignored) {
                ready = false;
            }
            READY = ready;
            NODE_CLASS = nodeClass;
            NEW_NBT_PATH = newPath;
            NEW_FIELD_KEY = newFieldKey;
            NEW_INDEX = newIndex;
            ALL_ELEMENTS_NODE = allElems;
            NEW_ROOT_FILTER = newRootFilter;
            NEW_MATCH_OBJECT = newMatchObject;
            NEW_MATCH_ELEMENT = newMatchElement;
        }

        private static MethodHandle unreflectNodeCtor(MethodHandles.Lookup lookup, Class<?> cls, Class<?>... params)
                throws ReflectiveOperationException {
            Constructor<?> c = cls.getDeclaredConstructor(params);
            c.setAccessible(true);
            return lookup.unreflectConstructor(c).asType(MethodType.methodType(Object.class, params));
        }

        static Object buildFieldKey(String key) throws Throwable {
            return NEW_FIELD_KEY.invokeExact(key);
        }

        static Object buildIndex(int index) throws Throwable {
            return NEW_INDEX.invokeExact(index);
        }

        static Object buildRootFilter(CompoundTag filter) throws Throwable {
            return NEW_ROOT_FILTER.invokeExact(filter);
        }

        static Object buildMatchObject(String key, CompoundTag filter) throws Throwable {
            return NEW_MATCH_OBJECT.invokeExact(key, filter);
        }

        static Object buildMatchElement(CompoundTag filter) throws Throwable {
            return NEW_MATCH_ELEMENT.invokeExact(filter);
        }

        static Object buildNodeForStatic(NbtPathChain.StaticSegment ss) {
            if (!READY || ss == null) return null;
            try {
                return switch (ss.segKind()) {
                    case NbtPathChain.SEG_FIELD_KEY -> buildFieldKey(ss.key());
                    case NbtPathChain.SEG_INDEX -> buildIndex(ss.index());
                    case NbtPathChain.SEG_ALL_ELEMENTS -> ALL_ELEMENTS_NODE;
                    case NbtPathChain.SEG_ROOT_FILTER -> buildRootFilter((CompoundTag) irNbtToMcTag(ss.filter()));
                    case NbtPathChain.SEG_MATCH_OBJECT -> buildMatchObject(ss.key(), (CompoundTag) irNbtToMcTag(ss.filter()));
                    case NbtPathChain.SEG_MATCH_ELEMENT -> buildMatchElement((CompoundTag) irNbtToMcTag(ss.filter()));
                    default -> null;
                };
            } catch (Throwable ignored) {
                return null;
            }
        }

        static NbtPathArgument.NbtPath buildPath(String original, Object nodeArray) throws Throwable {
            return (NbtPathArgument.NbtPath) NEW_NBT_PATH.invokeExact(
                    original, nodeArray, (Object2IntMap) Object2IntMaps.emptyMap());
        }
    }

    private NbtRuntimeOps() {}

    static void clearThreadLocals() {
        TL_DECIMAL_FORMAT.remove();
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
            return new LinkedNbtLiteral(lit, cached, isImmutableTag(cached));
        }
        if (entry instanceof NbtPathChain.StaticSegment ss) {
            Object mcNode = NbtPathSplicer.buildNodeForStatic(ss);
            return mcNode != null ? new LinkedNbtPathNode(ss, mcNode) : ss;
        }
        return entry;
    }

    private static Tag resolveCachedLiteralTag(ServerRuntimeCaches caches, NbtValue val) {
        Tag cached = caches.literalNbtTags.get(val);
        if (cached != null) return cached;
        return caches.literalNbtTags.computeIfAbsent(val, NbtRuntimeOps::irNbtToMcTag);
    }

    /**
     * Strictly read-only view of {@link CustomData}'s backing {@link CompoundTag} without paying a full
     * {@link CustomData#copyTag()} deep-copy. Callers MUST NEVER mutate the returned tag or expose any
     * mutable child without calling {@link Tag#copy()}.
     */
    static CompoundTag readCustomDataUnsafe(CustomData cd) {
        if (((Object) cd) instanceof AccessorCustomData acc) {
            return acc.mcfjit$getTag();
        }
        //? if <1.21.11 {
        //return cd.getUnsafe();
        //? } else {
        return cd.copyTag();
        //? }
    }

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
            List<Tag> matches = readAllMcTagPath(level, root, path, macroArgs, paramNames);
            if (matches.size() != 1) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            Tag found = matches.get(0);
            if (found == null || found instanceof EndTag) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (!Double.isNaN(scale) && scale != 1.0) {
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
            boolean ok;
            if (path == null || path.isEmpty()
                    || (!hasComplexSegment(path) && !hasInjectedDynamicSegment(path, macroArgs, paramNames))) {
                ok = removeMcTagPath(level, root, path, macroArgs, paramNames);
                if (ok) storage.set(storageId, root);
            } else {
                CompoundTag working = root.copy();
                ok = removeMcTagPath(level, working, path, macroArgs, paramNames);
                if (ok) storage.set(storageId, working);
            }
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        int insertIdx = op == StorageOpKind.INSERT ? (int) scale : 0;
        boolean simplePath = path == null || path.isEmpty()
                || (!hasComplexSegment(path) && !hasInjectedDynamicSegment(path, macroArgs, paramNames));
        if (valueExprObj instanceof LinkedNbtLiteral lit) {
            Tag template = lit.templateTag();
            boolean owned = lit.immutableTag();
            boolean ok;
            if (simplePath) {
                ok = modifyMcTagPath(level, root, path, op, template, insertIdx, owned, macroArgs, paramNames);
                if (ok) storage.set(storageId, root);
            } else {
                CompoundTag working = root.copy();
                ok = modifyMcTagPath(level, working, path, op, template, insertIdx, owned, macroArgs, paramNames);
                if (ok) storage.set(storageId, working);
            }
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }
        if (valueExprObj instanceof NbtValueExpr.Literal lit) {
            Tag template = resolveCachedLiteralTag(ServerRuntimeCaches.forState(state, level), lit.value());
            boolean owned = isImmutableTag(template);
            boolean ok;
            if (simplePath) {
                ok = modifyMcTagPath(level, root, path, op, template, insertIdx, owned, macroArgs, paramNames);
                if (ok) storage.set(storageId, root);
            } else {
                CompoundTag working = root.copy();
                ok = modifyMcTagPath(level, working, path, op, template, insertIdx, owned, macroArgs, paramNames);
                if (ok) storage.set(storageId, working);
            }
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        List<Tag> vals = evalMcNbtExprAll((NbtValueExpr) valueExprObj, level, exec, x, y, z, macroArgs, paramNames);
        if (vals.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag liveRoot = storage.get(storageId);
        boolean ok;
        if (simplePath) {
            ok = modifyMcTagPathAll(level, liveRoot, path, op, vals, insertIdx, true, macroArgs, paramNames);
            if (ok) storage.set(storageId, liveRoot);
        } else {
            CompoundTag working = liveRoot.copy();
            ok = modifyMcTagPathAll(level, working, path, op, vals, insertIdx, true, macroArgs, paramNames);
            if (ok) storage.set(storageId, working);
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
                CompiledPath p = st.path();
                boolean simplePath = p == null || p.isEmpty()
                        || (!hasComplexSegment(p) && !hasInjectedDynamicSegment(p, macroArgs, paramNames));
                if (simplePath) {
                    if (modifyMcTagPath(level, liveRoot, p, StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
                        storage.set(sid, liveRoot);
                    }
                } else {
                    CompoundTag working = liveRoot.copy();
                    if (modifyMcTagPath(level, working, p, StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
                        storage.set(sid, working);
                    }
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
                    UUID savedUuid = e.getUUID();
                    //? if >=1.21.6 {
                    TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
                    e.saveWithoutId(out);
                    CompoundTag full = out.buildResult();
                    Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    if (modifyMcTagPath(level, full, ep.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
                        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
                        e.load(in);
                        e.setUUID(savedUuid);
                    }
                    //? } else {
                    //CompoundTag full = e.saveWithoutId(new CompoundTag());
                    //Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    //if (modifyMcTagPath(level, full, ep.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
                    //    e.load(full);
                    //    e.setUUID(savedUuid);
                    //}
                    //? }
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
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
        if (modifyMcTagPath(level, full, bp.path(), StorageOpKind.SET, boxed, 0, true, macroArgs, paramNames)) {
            saveBlockEntityNbt(level, pos, be, full);
        }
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
        Tag found = (path == null || path.isEmpty() || path.hasDynamicSegments())
                ? null : tryFastReadEntityNbtPath(level, e, path, false);
        if (found == null) {
            CompoundTag partial = saveEntityForCompiledPath(e, path);
            if (path == null || path.isEmpty()) {
                found = partial;
            } else {
                List<Tag> matches = readAllMcTagPath(level, partial, path, macroArgs, params);
                if (matches.size() != 1) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                found = matches.get(0);
            }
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
            vals = evalMcNbtExprAll((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
            if (vals.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        UUID savedUuid = e.getUUID();

        String dstKey = (!path.hasDynamicSegments() && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(level)))
                ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = singleLiteral != null
                    ? modifyMcTagPath(level, partialDst, path, op, singleLiteral, insertIdx, singleOwned, macroArgs, params)
                    : modifyMcTagPathAll(level, partialDst, path, op, vals, insertIdx, true, macroArgs, params);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            //? if >=1.21.6 {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            //? } else {
            //CompoundTag full = e.saveWithoutId(new CompoundTag());
            //Tag updatedTop = partialDst.get(dstKey);
            //if (updatedTop != null) full.put(dstKey, updatedTop);
            //else full.remove(dstKey);
            //e.load(full);
            //? }
            e.setUUID(savedUuid);
            state.invalidateCssCache();
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }

        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = singleLiteral != null ?
                modifyMcTagPath(level, full, path, op, singleLiteral, insertIdx, singleOwned, macroArgs, params) :
                modifyMcTagPathAll(level, full, path, op, vals, insertIdx, true, macroArgs, params);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = singleLiteral != null ?
        //        modifyMcTagPath(level, full, path, op, singleLiteral, insertIdx, singleOwned, macroArgs, params) :
        //        modifyMcTagPathAll(level, full, path, op, vals, insertIdx, true, macroArgs, params);
        //if (ok) {
        //    e.load(full);
        //    e.setUUID(savedUuid);
        //    state.invalidateCssCache();
        //}
        //? }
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
        UUID savedUuid = e.getUUID();
        String dstKey = (!path.hasDynamicSegments() && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(level)))
                ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = removeMcTagPath(level, partialDst, path, macroArgs, params);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            //? if >=1.21.6 {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            //? } else {
            //CompoundTag full = e.saveWithoutId(new CompoundTag());
            //Tag updatedTop = partialDst.get(dstKey);
            //if (updatedTop != null) full.put(dstKey, updatedTop);
            //else full.remove(dstKey);
            //e.load(full);
            //? }
            e.setUUID(savedUuid);
            state.invalidateCssCache();
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = removeMcTagPath(level, full, path, macroArgs, params);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = removeMcTagPath(level, full, path, macroArgs, params);
        //if (ok) {
        //    e.load(full);
        //    e.setUUID(savedUuid);
        //    state.invalidateCssCache();
        //}
        //? }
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
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        Tag found;
        if (path == null || path.isEmpty()) {
            found = tag;
        } else {
            List<Tag> matches = readAllMcTagPath(level, tag, path);
            if (matches.size() != 1) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            found = matches.get(0);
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
            vals = evalMcNbtExprAll((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
            if (vals.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = singleLiteral != null
                ? modifyMcTagPath(level, full, (CompiledPath) pathObj, STORAGE_OP_VALUES[opOrd], singleLiteral, insertIdx, singleOwned, macroArgs, params)
                : modifyMcTagPathAll(level, full, (CompiledPath) pathObj, STORAGE_OP_VALUES[opOrd], vals, insertIdx, true, macroArgs, params);
        if (ok) {
            // Re-set pos in case evalMcNbtExprAll read another FromBlock using TL_MUTABLE_POS
            pos.set(ix, iy, iz);
            saveBlockEntityNbt(level, pos, be, full);
        }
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
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = removeMcTagPath(level, full, (CompiledPath) pathObj);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void saveBlockEntityNbt(ServerLevel level, BlockPos pos, BlockEntity be, CompoundTag full) {
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
        BlockState bs = level.getBlockState(pos);
        //? if >=1.21.6 {
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), full);
        be.loadWithComponents(in);
        //? } else {
        //be.loadWithComponents(full, level.registryAccess());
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
                //? if >=1.21.5 {
                case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "fall_distance" -> Boolean.TRUE;
                //? } else {
                //case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "FallDistance" -> Boolean.TRUE;
                //? }
                case "NoGravity" -> e.isNoGravity();
                case "Silent" -> e.isSilent();
                case "Glowing" -> e.hasGlowingTag();
                case "Tags" -> !e.getTags().isEmpty();
                default -> null;
            };
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc && fc.filter().isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        if (segs.size() >= 3 && e instanceof Display.ItemDisplay id
                && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0 && "item".equals(k0.key())
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2
                && "minecraft:custom_data".equals(k2.key())) {
            SlotAccess sa = id.getSlot(0);
            ItemStack stack = sa != null ? sa.get() : ItemStack.EMPTY;
            if (stack.isEmpty()) return Boolean.FALSE;
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return Boolean.FALSE;
            if (segs.size() == 3) return Boolean.TRUE;
            if (hasComplexSegmentsFrom(segs, 3)) return null;
            CompoundTag customTag = readCustomDataUnsafe(cd);
            return readMcTagPathSegments(customTag, segs, 3) != null;
        }
        return null;
    }

    static Tag tryFastReadEntityNbtPath(ServerLevel level, Entity e, CompiledPath path) {
        return tryFastReadEntityNbtPath(level, e, path, true);
    }

    static Tag tryFastReadEntityNbtPath(ServerLevel level, Entity e, CompiledPath path, boolean copyMutable) {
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
                case "Invulnerable" -> ByteTag.valueOf(e.isInvulnerable());
                case "NoGravity" -> e.isNoGravity() ? ByteTag.ONE : null;
                case "Silent" -> e.isSilent() ? ByteTag.ONE : null;
                case "Glowing" -> e.hasGlowingTag() ? ByteTag.ONE : null;
                case "Fire" -> ShortTag.valueOf((short) e.getRemainingFireTicks());
                case "Air" -> ShortTag.valueOf((short) e.getAirSupply());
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
        if (segs.size() >= 3
                && ("item".equals(k) || "Item".equals(k) || "SelectedItem".equals(k))
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "components".equals(fk1.key())
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey fk2
                && "minecraft:custom_data".equals(fk2.key())) {
            ItemStack stack = ItemStack.EMPTY;
            if ("SelectedItem".equals(k) && e instanceof Player p) {
                stack = p.getMainHandItem();
            } else if ("Item".equals(k) && e instanceof ItemEntity ie) {
                stack = ie.getItem();
            } else if ("item".equals(k) && e instanceof Display.ItemDisplay id) {
                SlotAccess sa = id.getSlot(0);
                if (sa != null) stack = sa.get();
            } else {
                return null;
            }
            if (stack == null || stack.isEmpty()) return null;
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return null;
            CompoundTag customTag = readCustomDataUnsafe(cd);
            if (segs.size() == 3) return copyMutable ? customTag.copy() : customTag;
            if (hasComplexSegmentsFrom(segs, 3)) return null;
            Tag found = readMcTagPathSegments(customTag, segs, 3);
            if (found == null) return null;
            return (copyMutable && !isImmutableTag(found)) ? found.copy() : found;
        }
        return null;
    }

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
        if (hasComplexSegment(path)) {
            return readViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!path.hasDynamicSegments()) {
            return readMcTagPathSegments(root, segs, 0);
        }
        Tag cur = root;
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (k == null) {
                    return readViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
                }
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(k);
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                cur = readIndexedTag(cur, idx.index());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                Integer resolvedIdx = di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg);
                if (resolvedIdx == null) {
                    return readViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
                }
                cur = readIndexedTag(cur, resolvedIdx);
                if (cur == null) return null;
            } else {
                return null;
            }
        }
        return cur;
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
        if (hasComplexSegment(path) || hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                return p == null ? List.of() : p.get(root);
            } catch (Exception e) {
                return List.of();
            }
        }
        Tag single = readMcTagPath(level, root, path, macroArgs, paramNames);
        return single == null ? List.of() : List.of(single);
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
        // Single-call Vanilla NbtPath parse (uncached so high-cardinality injected paths never pollute caches!)
        StringReader reader = new StringReader(expanded);
        NbtPathArgument.NbtPath parsed = new NbtPathArgument().parse(reader);
        return reader.canRead() ? null : parsed;
    }

    static int countMcTagPath(ServerLevel level, CompoundTag root, CompiledPath path) {
        return countMcTagPath(level, root, path, null, List.of());
    }

    static int countMcTagPath(
            ServerLevel level, CompoundTag root, CompiledPath path, Object[] macroArgs, List<String> paramNames
    ) {
        if (root == null) return 0;
        if (path == null || path.isEmpty()) return 1;
        if (hasComplexSegment(path) || hasInjectedDynamicSegment(path, macroArgs, paramNames)) {
            try {
                NbtPathArgument.NbtPath p = parseVanillaPathForEval(level, path, macroArgs, paramNames);
                return p == null ? 0 : p.countMatching(root);
            } catch (Exception e) {
                return 0;
            }
        }
        return readMcTagPath(level, root, path, macroArgs, paramNames) != null ? 1 : 0;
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
        if (hasComplexSegment(path)) {
            return removeViaVanillaNbtPath(level, root, path, macroArgs, paramNames);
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
        if (dst == null || src == null || dst == src || src.isEmpty()) {
            return false;
        }
        return mergeAndDetectChangeInternal(dst, src, src);
    }

    private static boolean mergeAndDetectChangeInternal(CompoundTag dst, CompoundTag src, CompoundTag rootSrc) {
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
                    } else if (mergeAndDetectChangeInternal(dstSub, srcSub, rootSrc)) {
                        changed = true;
                    }
                } else {
                    dst.put(key, srcSub.copy());
                    changed = true;
                }
            } else {
                Tag existing = dst.get(key);
                if (!srcVal.equals(existing)) {
                    dst.put(key, srcVal.copy());
                    changed = true;
                }
            }
        }
        if (deferredDst != null) {
            for (int i = 0; i < deferredDst.size(); i++) {
                if (mergeAndDetectChange(deferredDst.get(i), deferredSrc.get(i))) {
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
                return mergeAndDetectChange(root, cmp);
            }
            return false;
        }
        if (op == StorageOpKind.MERGE) {
            if (!(value instanceof CompoundTag srcCmp) || srcCmp.isEmpty()) {
                return false;
            }
        }
        if (hasComplexSegment(path)) {
            return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, macroArgs, paramNames);
        }

        // Pre-validate dynamic segments BEFORE mutating any intermediate compounds on root
        // so an injection fallback on a later segment never leaves half-created intermediate tags!
        List<CompiledPath.PathSegment> segs = path.segments();
        if (path.hasDynamicSegments()) {
            for (int i = 0; i < segs.size(); i++) {
                CompiledPath.PathSegment seg = segs.get(i);
                if (seg instanceof CompiledPath.PathSegment.DynamicFieldKey dfk) {
                    if (dfk.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) {
                        return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, macroArgs, paramNames);
                    }
                } else if (seg instanceof CompiledPath.PathSegment.DynamicIndex di) {
                    if (di.resolveStrict(macroArgs, paramNames, NbtRuntimeOps::stringifyMacroArg) == null) {
                        return modifyViaVanillaNbtPath(level, root, path, op, value, insertIdx, macroArgs, paramNames);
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
                    if (srcCmp == root) srcCmp = srcCmp.copy();
                    yield mergeAndDetectChange(ec, srcCmp);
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
                if (srcCmp == root) srcCmp = srcCmp.copy();
                return mergeAndDetectChange(dstCmp, srcCmp);
            }
            if (isListInsertOp) {
                if (!(collectionGet(col, pos) instanceof CollectionTag innerCol)) return false;
                return insertIntoCollectionTagExact(innerCol, effInsertIdx, value, ownedValue && value != root);
            }
        }
        return false;
    }

    private static boolean modifyViaVanillaNbtPath(
            ServerLevel level, CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx,
            Object[] macroArgs, List<String> paramNames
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
                    boolean changed = false;
                    for (Tag t : targets) {
                        if (mergeAndDetectChange((CompoundTag) t, cmp)) {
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
        NbtPathArgument.NbtPath parsed = NbtPathArgument.NbtPath.of(raw);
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

    static List<Tag> evalMcNbtExprAll(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (expr) {
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage()
                        .get(ServerRuntimeCaches.forLevel(level).toMcId(fs.ns()));
                yield copyTagList(readAllMcTagPath(level, root, fs.path(), macroArgs, paramNames));
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield List.of();
                Tag fast = (fe.path() != null && !fe.path().hasDynamicSegments())
                        ? tryFastReadEntityNbtPath(level, e, fe.path(), true) : null;
                if (fast != null) yield List.of(fast);
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path());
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
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                yield fb.path().isEmpty() ? List.of(tag) : readAllMcTagPath(level, tag, fb.path(), macroArgs, paramNames);
            }
            default -> {
                Tag single = evalMcNbtExpr(expr, level, exec, x, y, z, macroArgs, paramNames);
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
        return switch (expr) {
            case NbtValueExpr.Literal l -> {
                Tag cached = resolveCachedLiteralTag(ServerRuntimeCaches.forLevel(level), l.value());
                yield isImmutableTag(cached) ? cached : cached.copy();
            }
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage()
                        .get(ServerRuntimeCaches.forLevel(level).toMcId(fs.ns()));
                Tag t = readMcTagPath(level, root, fs.path(), macroArgs, paramNames);
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = SelectorRuntimeOps.resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield null;
                Tag fast = fe.path().hasDynamicSegments() ? null : tryFastReadEntityNbtPath(level, e, fe.path(), true);
                if (fast != null) yield fast;
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path());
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
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                yield fb.path().isEmpty() ? tag : readMcTagPath(level, tag, fb.path(), macroArgs, paramNames);
            }
            case NbtValueExpr.StringSlice ss -> {
                List<Tag> srcs = evalMcNbtExprAll(ss.source(), level, exec, x, y, z, macroArgs, paramNames);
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
                for (NbtValueExpr.DynamicEntry de : c.dynamicEntries()) {
                    int idx = paramNames.indexOf(de.keyParamName());
                    Object keyObj = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
                    if (keyObj == null) yield null;
                    String key = stringifyMacroArg(keyObj);
                    Tag v = evalMcNbtExpr(de.value(), level, exec, x, y, z, macroArgs, paramNames);
                    if (v == null) yield null;
                    cmp.put(key, v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                ListTag list = new ListTag();
                for (NbtValueExpr el : l.elements()) {
                    Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                    if (v == null) yield null;
                    listAddTag(list, v);
                }
                yield list;
            }
            case NbtValueExpr.MacroTemplateTypedArray ta -> {
                List<NbtValueExpr> elems = ta.elements();
                int sz = elems.size();
                if (ta.kind() == 'I') {
                    int[] arr = new int[sz];
                    for (int i = 0; i < sz; i++) {
                        Tag v = evalMcNbtExpr(elems.get(i), level, exec, x, y, z, macroArgs, paramNames);
                        if (!(v instanceof IntTag it)) yield null;
                        arr[i] = tagInt(it);
                    }
                    yield new IntArrayTag(arr);
                }
                if (ta.kind() == 'B') {
                    byte[] arr = new byte[sz];
                    for (int i = 0; i < sz; i++) {
                        Tag v = evalMcNbtExpr(elems.get(i), level, exec, x, y, z, macroArgs, paramNames);
                        if (v instanceof ByteTag bt) {
                            arr[i] = tagByte(bt);
                        } else if (v instanceof IntTag it) {
                            int iv = tagInt(it);
                            if (iv < Byte.MIN_VALUE || iv > Byte.MAX_VALUE) yield null;
                            arr[i] = (byte) iv;
                        } else {
                            yield null;
                        }
                    }
                    yield new ByteArrayTag(arr);
                }
                long[] arr = new long[sz];
                for (int i = 0; i < sz; i++) {
                    Tag v = evalMcNbtExpr(elems.get(i), level, exec, x, y, z, macroArgs, paramNames);
                    if (v instanceof LongTag lt) {
                        arr[i] = tagLong(lt);
                    } else if (v instanceof IntTag it) {
                        arr[i] = tagInt(it);
                    } else {
                        yield null;
                    }
                }
                yield new LongArrayTag(arr);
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
                    cmp.put(e.getKey(), irNbtToMcTag(e.getValue()));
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
                for (NbtValue el : l.elements()) {
                    listAddTag(lt, irNbtToMcTag(el));
                }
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

    private static String formatMacroDouble(double d) {
        if (d >= -9007199254740992.0 && d <= 9007199254740992.0) {
            long lv = (long) d;
            if ((double) lv == d) {
                if (lv == 0L) {
                    return Double.doubleToRawLongBits(d) < 0L ? "-0" : "0";
                }
                if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                    return Integer.toString((int) lv);
                }
                return Long.toString(lv);
            }
        }
        return TL_DECIMAL_FORMAT.get().format(d);
    }

    static String stringifyMacroArg(Object val) {
        if (val == null) return "";
        if (val instanceof String s) return s;
        if (val instanceof Integer i) return Integer.toString(i);
        if (val instanceof Long l) return Long.toString(l);
        if (val instanceof Byte b) return Byte.toString(b);
        if (val instanceof Short s) return Short.toString(s);
        if (val instanceof Double d) return formatMacroDouble(d);
        if (val instanceof Float f) return formatMacroDouble(f);
        if (val instanceof StringTag st) return tagString(st);
        if (val instanceof FloatTag ft) return formatMacroDouble(tagFloat(ft));
        if (val instanceof DoubleTag dt) return formatMacroDouble(tagDouble(dt));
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
        return NBT_TAG_PARSER.parseFully(snbt);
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
        return TagParser.parseCompoundFully(snbt);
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
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static double toDouble(Object v) {
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return tagDouble(nt);
        if (v instanceof NbtValue nv) return nv.asDouble();
        if (v == null) return 0.0;
        try {
            return Double.parseDouble(String.valueOf(v));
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
    // 5. PHASE 3 DOMAIN-2 MICRO-OPS & MOJANG NbtPath Node[] SPLICING
    // =========================================================================

    static NbtPathArgument.NbtPath parsedPathToMcNbtPath(
            NbtPathPackratGrammar.ParsedNbtPath parsed, String rawOriginal
    ) {
        if (parsed == null || parsed.segments().isEmpty()) {
            return null;
        }
        String orig = rawOriginal != null ? rawOriginal : parsed.format();
        if (NbtPathSplicer.READY) {
            try {
                List<NbtPathPackratGrammar.PathSegment> segs = parsed.segments();
                Object nodeArr = Array.newInstance(NbtPathSplicer.NODE_CLASS, segs.size());
                for (int i = 0; i < segs.size(); i++) {
                    NbtPathPackratGrammar.PathSegment seg = segs.get(i);
                    Object node = switch (seg) {
                        case NbtPathPackratGrammar.PathSegment.FieldKey fk ->
                                NbtPathSplicer.buildFieldKey(fk.key());
                        case NbtPathPackratGrammar.PathSegment.IndexedElement ie ->
                                NbtPathSplicer.buildIndex(ie.index());
                        case NbtPathPackratGrammar.PathSegment.AllElements ignored ->
                                NbtPathSplicer.ALL_ELEMENTS_NODE;
                        case NbtPathPackratGrammar.PathSegment.RootFilter rf ->
                                NbtPathSplicer.buildRootFilter((CompoundTag) irNbtToMcTag(rf.filter()));
                        case NbtPathPackratGrammar.PathSegment.MatchObject mo ->
                                NbtPathSplicer.buildMatchObject(mo.key(), (CompoundTag) irNbtToMcTag(mo.filter()));
                        case NbtPathPackratGrammar.PathSegment.MatchElement me ->
                                NbtPathSplicer.buildMatchElement((CompoundTag) irNbtToMcTag(me.filter()));
                    };
                    Array.set(nodeArr, i, node);
                }
                return NbtPathSplicer.buildPath(orig, nodeArr);
            } catch (Throwable ignored) {
                // Fall through to Vanilla parser below.
            }
        }
        try {
            return NbtPathArgument.NbtPath.of(orig);
        } catch (Exception ignored) {
            return null;
        }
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

    public static Object getBlockRoot(ServerLevel level, double bx, double by, double bz) {
        if (level == null) return null;
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return null;
        BlockEntity be = level.getBlockEntity(pos);
        return be == null ? null : be.saveWithFullMetadata(level.registryAccess());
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

    public static void nbtStoragePutKey(
            JitExecState state, ServerLevel level, Object storageIdObj, Object parentObj, String key, Object valObj
    ) {
        if (level == null || level.getServer() == null || !(parentObj instanceof CompoundTag parent) || key == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        var storageId = resolveDynamicStorageMcId(level, state, storageIdObj);
        Tag valTag = toMcTagOrNull(valObj);
        if (storageId == null || valTag == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (Objects.equals(parent.get(key), valTag)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(storageId);
        Tag toStore = (isImmutableTag(valTag) && valTag != root) ? valTag : valTag.copy();
        parent.put(key, toStore);
        storage.set(storageId, root);
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    public static void nbtStorageRemoveKey(
            JitExecState state, ServerLevel level, Object storageIdObj, Object parentObj, String key
    ) {
        if (level == null || level.getServer() == null || !(parentObj instanceof CompoundTag parent) || key == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        var storageId = resolveDynamicStorageMcId(level, state, storageIdObj);
        if (storageId == null || !parent.contains(key)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        parent.remove(key);
        CommandStorage storage = level.getServer().getCommandStorage();
        storage.set(storageId, storage.get(storageId));
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    public static Object nbtPathPush(Object prevNodeOrNull, int segKind, Object primary, Object secondary) {
        NbtPathChain.Node prev = prevNodeOrNull instanceof NbtPathChain.Node n ? n : null;
        return new NbtPathChain.Node(prev, segKind, primary, secondary);
    }

    public static Object buildDynamicNbtPath(Object pathChainTail) {
        if (pathChainTail == null) return null;
        if (pathChainTail instanceof NbtPathArgument.NbtPath p) return p;
        if (pathChainTail instanceof CompiledPath cp) {
            if (cp.isEmpty()) return null;
            try {
                return NbtPathArgument.NbtPath.of(cp.rawPath());
            } catch (Exception ignored) {
                return null;
            }
        }
        if (!(pathChainTail instanceof NbtPathChain.Node tail)) return null;
        List<NbtPathChain.Node> nodes = tail.toOrderedList();
        if (nodes.isEmpty()) return null;

        StringBuilder orig = new StringBuilder();
        Object nodeArr = NbtPathSplicer.READY
                ? Array.newInstance(NbtPathSplicer.NODE_CLASS, nodes.size())
                : null;
        boolean splicedOk = nodeArr != null;

        for (int i = 0; i < nodes.size(); i++) {
            NbtPathChain.Node n = nodes.get(i);
            int kind = n.segKind();
            Object primary = n.primary();
            Object secondary = n.secondary();
            boolean quoted = false;
            Object prebuiltNode = null;

            if (kind == NbtPathChain.SEG_STATIC) {
                NbtPathChain.StaticSegment ss;
                if (primary instanceof LinkedNbtPathNode linked) {
                    ss = linked.segment();
                    prebuiltNode = linked.mcNode();
                } else if (primary instanceof NbtPathChain.StaticSegment rawSs) {
                    ss = rawSs;
                } else {
                    return null;
                }
                kind = ss.segKind();
                quoted = ss.quoted();
                primary = switch (kind) {
                    case NbtPathChain.SEG_FIELD_KEY, NbtPathChain.SEG_MATCH_OBJECT -> ss.key();
                    case NbtPathChain.SEG_INDEX -> ss.index();
                    case NbtPathChain.SEG_ROOT_FILTER, NbtPathChain.SEG_MATCH_ELEMENT -> ss.filter();
                    default -> null;
                };
                secondary = (kind == NbtPathChain.SEG_MATCH_OBJECT) ? ss.filter() : null;
            } else if (kind == NbtPathChain.SEG_FIELD_KEY && secondary instanceof Boolean b) {
                quoted = b;
            }

            try {
                Object mcNode = prebuiltNode;
                switch (kind) {
                    case NbtPathChain.SEG_FIELD_KEY -> {
                        String key = toPathKeyString(primary);
                        if (key == null) return null;
                        if (i > 0) orig.append('.');
                        orig.append(NbtPathChain.formatKey(key, quoted));
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.buildFieldKey(key);
                        }
                    }
                    case NbtPathChain.SEG_INDEX -> {
                        Integer idx = toPathIndexInt(primary);
                        if (idx == null) return null;
                        orig.append('[').append(idx).append(']');
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.buildIndex(idx);
                        }
                    }
                    case NbtPathChain.SEG_ALL_ELEMENTS -> {
                        orig.append("[]");
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.ALL_ELEMENTS_NODE;
                        }
                    }
                    case NbtPathChain.SEG_ROOT_FILTER -> {
                        if (i > 0) return null;
                        CompoundTag filter = toCompoundTagCopy(primary);
                        if (filter == null) return null;
                        orig.append(filter);
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.buildRootFilter(filter);
                        }
                    }
                    case NbtPathChain.SEG_MATCH_OBJECT -> {
                        String key = toPathKeyString(primary);
                        CompoundTag filter = toCompoundTagCopy(secondary);
                        if (key == null || filter == null) return null;
                        if (i > 0) orig.append('.');
                        orig.append(NbtPathChain.formatKey(key, quoted)).append(filter);
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.buildMatchObject(key, filter);
                        }
                    }
                    case NbtPathChain.SEG_MATCH_ELEMENT -> {
                        CompoundTag filter = toCompoundTagCopy(primary);
                        if (filter == null) return null;
                        orig.append('[').append(filter).append(']');
                        if (splicedOk && mcNode == null) {
                            mcNode = NbtPathSplicer.buildMatchElement(filter);
                        }
                    }
                    default -> {
                        return null;
                    }
                }
                if (splicedOk) {
                    if (mcNode == null) {
                        splicedOk = false;
                    } else {
                        Array.set(nodeArr, i, mcNode);
                    }
                }
            } catch (Throwable ignored) {
                splicedOk = false;
            }
        }

        String originalStr = orig.toString();
        if (splicedOk) {
            try {
                return NbtPathSplicer.buildPath(originalStr, nodeArr);
            } catch (Throwable ignored) {
                // Fall through to Vanilla parse below.
            }
        }
        try {
            return NbtPathArgument.NbtPath.of(originalStr);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static int nbtApplyPathRead(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            int targetKind, Object targetObj, Object nbtPathObj, double scale, boolean hasScale
    ) {
        if (level == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        CompoundTag root = resolveDynamicRootForRead(state, level, exec, x, y, z, targetKind, targetObj);
        if (root == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        Tag found;
        if (isRootPathObj(nbtPathObj)) {
            found = root;
        } else {
            NbtPathArgument.NbtPath path = resolveDynamicNbtPath(level, nbtPathObj);
            if (path == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return 0;
            }
            try {
                List<Tag> matches = path.get(root);
                if (matches.size() != 1) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return 0;
                }
                found = matches.get(0);
            } catch (Exception ignored) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return 0;
            }
        }
        return nbtTagToScaledInt(state, found, scale, hasScale);
    }

    public static int nbtApplyPathExists(
            ServerLevel level, Entity exec, double x, double y, double z,
            int targetKind, Object targetObj, Object nbtPathObj
    ) {
        if (level == null) return targetKind == 0 ? 0 : -1;
        CompoundTag root = resolveDynamicRootForRead(null, level, exec, x, y, z, targetKind, targetObj);
        if (root == null) {
            return targetKind == 0 ? 0 : -1;
        }
        if (isRootPathObj(nbtPathObj)) {
            return 1;
        }
        NbtPathArgument.NbtPath path = resolveDynamicNbtPath(level, nbtPathObj);
        if (path == null) return 0;
        try {
            return path.countMatching(root);
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static void nbtApplyPathModify(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            int targetKind, Object targetObj, Object nbtPathObj, int opOrd, int insertIdx, Object srcValOrTag
    ) {
        if (level == null || opOrd < 0 || opOrd >= STORAGE_OP_VALUES.length) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        boolean isRoot = isRootPathObj(nbtPathObj);
        NbtPathArgument.NbtPath path = isRoot ? null : resolveDynamicNbtPath(level, nbtPathObj);
        if (!isRoot && path == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag valTag = (op == StorageOpKind.REMOVE) ? null : toMcTagOrNull(srcValOrTag);
        if (op != StorageOpKind.REMOVE && valTag == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (op == StorageOpKind.MERGE && !(valTag instanceof CompoundTag)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        boolean ok = false;
        if (targetKind == 0) {
            if (level.getServer() != null) {
                var storageId = resolveDynamicStorageMcId(level, state, targetObj);
                if (storageId != null) {
                    CommandStorage storage = level.getServer().getCommandStorage();
                    CompoundTag working = storage.get(storageId).copy();
                    ok = applyNbtPathOp(working, isRoot, path, op, insertIdx, valTag);
                    if (ok) {
                        storage.set(storageId, working);
                    }
                }
            }
        } else if (targetKind == 1) {
            Entity e = resolveDynamicSingleEntity(state, level, exec, x, y, z, targetObj);
            if (e != null && !(e instanceof Player)) {
                UUID savedUuid = e.getUUID();
                //? if >=1.21.6 {
                TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
                e.saveWithoutId(out);
                CompoundTag full = out.buildResult();
                ok = applyNbtPathOp(full, isRoot, path, op, insertIdx, valTag);
                if (ok) {
                    ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
                    e.load(in);
                    e.setUUID(savedUuid);
                    state.invalidateCssCache();
                }
                //? } else {
                //CompoundTag full = e.saveWithoutId(new CompoundTag());
                //ok = applyNbtPathOp(full, isRoot, path, op, insertIdx, valTag);
                //if (ok) {
                //    e.load(full);
                //    e.setUUID(savedUuid);
                //    state.invalidateCssCache();
                //}
                //? }
            }
        } else if (targetKind == 2) {
            double[] xyz = resolveDynamicBlockCoords(x, y, z, targetObj);
            if (xyz != null) {
                BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
                pos.set(Mth.floor(xyz[0]), Mth.floor(xyz[1]), Mth.floor(xyz[2]));
                if (BlockRuntimeOps.isPosLoaded(level, pos)) {
                    BlockEntity be = level.getBlockEntity(pos);
                    if (be != null) {
                        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
                        ok = applyNbtPathOp(full, isRoot, path, op, insertIdx, valTag);
                        if (ok) {
                            saveBlockEntityNbt(level, pos, be, full);
                        }
                    }
                }
            }
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void nbtStoreDyn(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            int targetKind, Object targetObj, Object nbtPathObj, int numTypeOrd, double scale, int intVal
    ) {
        if (level == null || numTypeOrd < 0 || numTypeOrd >= NUMERIC_TYPE_VALUES.length) return;
        if (isRootPathObj(nbtPathObj)) return;
        NbtPathArgument.NbtPath path = resolveDynamicNbtPath(level, nbtPathObj);
        if (path == null) return;
        NumericType numType = NUMERIC_TYPE_VALUES[numTypeOrd];
        Tag boxed = irNbtToMcTag(numType.boxScaled(intVal, scale));

        if (targetKind == 0) {
            if (level.getServer() == null) return;
            var storageId = resolveDynamicStorageMcId(level, state, targetObj);
            if (storageId == null) return;
            CommandStorage storage = level.getServer().getCommandStorage();
            CompoundTag working = storage.get(storageId).copy();
            if (applyNbtPathOp(working, false, path, StorageOpKind.SET, 0, boxed)) {
                storage.set(storageId, working);
            }
        } else if (targetKind == 1) {
            Entity e = resolveDynamicSingleEntity(state, level, exec, x, y, z, targetObj);
            if (e == null || e instanceof Player) return;
            UUID savedUuid = e.getUUID();
            //? if >=1.21.6 {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            if (applyNbtPathOp(full, false, path, StorageOpKind.SET, 0, boxed)) {
                ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
                e.load(in);
                e.setUUID(savedUuid);
                if (state != null) state.invalidateCssCache();
            }
            //? } else {
            //CompoundTag full = e.saveWithoutId(new CompoundTag());
            //if (applyNbtPathOp(full, false, path, StorageOpKind.SET, 0, boxed)) {
            //    e.load(full);
            //    e.setUUID(savedUuid);
            //    if (state != null) state.invalidateCssCache();
            //}
            //? }
        } else if (targetKind == 2) {
            double[] xyz = resolveDynamicBlockCoords(x, y, z, targetObj);
            if (xyz == null) return;
            BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
            pos.set(Mth.floor(xyz[0]), Mth.floor(xyz[1]), Mth.floor(xyz[2]));
            if (!BlockRuntimeOps.isPosLoaded(level, pos)) return;
            BlockEntity be = level.getBlockEntity(pos);
            if (be == null) return;
            CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
            if (applyNbtPathOp(full, false, path, StorageOpKind.SET, 0, boxed)) {
                saveBlockEntityNbt(level, pos, be, full);
            }
        }
    }

    private static boolean applyNbtPathOp(
            CompoundTag root, boolean isRoot, NbtPathArgument.NbtPath path,
            StorageOpKind op, int insertIdx, Tag valTag
    ) {
        if (isRoot) {
            return op == StorageOpKind.MERGE && valTag instanceof CompoundTag cmp
                    && mergeAndDetectChange(root, cmp);
        }
        try {
            return switch (op) {
                case REMOVE -> path.remove(root) > 0;
                case SET -> path.set(root, valTag) > 0;
                case MERGE -> {
                    CompoundTag cmp = (CompoundTag) valTag;
                    List<Tag> targets = path.getOrCreate(root, CompoundTag::new);
                    for (Tag t : targets) {
                        if (!(t instanceof CompoundTag)) yield false;
                    }
                    boolean changed = false;
                    for (Tag t : targets) {
                        if (mergeAndDetectChange((CompoundTag) t, cmp)) {
                            changed = true;
                        }
                    }
                    yield changed;
                }
                case APPEND -> path.insert(-1, root, List.of(valTag)) > 0;
                case PREPEND -> path.insert(0, root, List.of(valTag)) > 0;
                case INSERT -> path.insert(insertIdx, root, List.of(valTag)) > 0;
                default -> false;
            };
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isRootPathObj(Object pathObj) {
        return pathObj == null || (pathObj instanceof CompiledPath cp && cp.isEmpty());
    }

    private static NbtPathArgument.NbtPath resolveDynamicNbtPath(ServerLevel level, Object pathObj) {
        if (pathObj instanceof NbtPathArgument.NbtPath p) return p;
        if (pathObj instanceof CompiledPath cp) {
            if (cp.isEmpty()) return null;
            try {
                return getCachedNbtPath(level, cp.rawPath());
            } catch (Exception ignored) {
                return null;
            }
        }
        if (pathObj instanceof NbtPathChain.Node node) {
            Object built = buildDynamicNbtPath(node);
            return built instanceof NbtPathArgument.NbtPath p ? p : null;
        }
        if (pathObj instanceof String s && !s.isEmpty()) {
            try {
                StringReader reader = new StringReader(s);
                NbtPathArgument.NbtPath parsed = NbtPathArgument.nbtPath().parse(reader);
                return reader.canRead() ? null : parsed;
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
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

    private static CompoundTag resolveDynamicRootForRead(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            int targetKind, Object targetObj
    ) {
        if (targetKind == 0) {
            if (level.getServer() == null) return null;
            var id = resolveDynamicStorageMcId(level, state, targetObj);
            return id == null ? null : level.getServer().getCommandStorage().get(id);
        }
        if (targetKind == 1) {
            Entity e = resolveDynamicSingleEntity(state, level, exec, x, y, z, targetObj);
            return e == null ? null : EntityNbtFilterBridge.saveUnfiltered(e);
        }
        if (targetKind == 2) {
            double[] xyz = resolveDynamicBlockCoords(x, y, z, targetObj);
            if (xyz == null) return null;
            BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
            pos.set(Mth.floor(xyz[0]), Mth.floor(xyz[1]), Mth.floor(xyz[2]));
            if (!BlockRuntimeOps.isPosLoaded(level, pos)) return null;
            BlockEntity be = level.getBlockEntity(pos);
            return be == null ? null : be.saveWithFullMetadata(level.registryAccess());
        }
        return null;
    }

    private static Entity resolveDynamicSingleEntity(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, Object targetObj
    ) {
        if (targetObj == null) return null;
        if (targetObj instanceof Entity e) return e;
        if (targetObj instanceof EntityRef || targetObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef) {
            return SelectorRuntimeOps.resolveEntityRefObj(targetObj, level, exec, x, y, z, null, List.of());
        }
        if (targetObj instanceof SelectorPlan plan) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, true);
            return found.size() == 1 ? found.get(0) : null;
        }
        if (targetObj instanceof DynamicSelectorSpec) {
            return SelectorRuntimeOps.resolveSingleEntityDyn(level, exec, x, y, z, targetObj);
        }
        if (targetObj instanceof EntitySelector es) {
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                return es.findSingleEntity(css);
            } catch (Exception ignored) {
                return null;
            }
        }
        if (targetObj instanceof String s) {
            if ("@s".equals(s)) return exec;
            if (s.startsWith("@")) {
                try {
                    StringReader reader = new StringReader(s);
                    EntitySelector es = new EntitySelectorParser(reader, true).parse();
                    if (reader.canRead()) return null;
                    CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                            state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                    return es.findSingleEntity(css);
                } catch (Exception ignored) {
                    return null;
                }
            }
            if (level.getServer() != null) {
                ServerPlayer p = level.getServer().getPlayerList().getPlayerByName(s);
                if (p != null) return p;
                try {
                    return level.getEntity(UUID.fromString(s));
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static double[] resolveDynamicBlockCoords(double x, double y, double z, Object targetObj) {
        if (targetObj instanceof double[] arr && arr.length >= 3) {
            return arr;
        }
        if (targetObj instanceof CoordExpr bp) {
            double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
            double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
            double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
            return new double[]{bx, by, bz};
        }
        return null;
    }

    private static Tag toMcTagOrNull(Object valObj) {
        if (valObj == null) return null;
        if (valObj instanceof Tag t) return t;
        if (valObj instanceof LinkedNbtLiteral lit) return lit.templateTag();
        if (valObj instanceof NbtValue nv) return irNbtToMcTag(nv);
        if (valObj instanceof NbtValueExpr.Literal lit) return irNbtToMcTag(lit.value());
        return javaToMcTag(valObj);
    }

    private static CompoundTag toCompoundTagCopy(Object obj) {
        if (obj instanceof CompoundTag ct) return ct.copy();
        if (obj instanceof NbtValue.NbtCompound cmp) return (CompoundTag) irNbtToMcTag(cmp);
        if (obj instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            return (CompoundTag) irNbtToMcTag(cmp);
        }
        return null;
    }

    private static String toPathKeyString(Object obj) {
        if (obj instanceof String s) return s;
        if (obj instanceof StringTag st) return tagString(st);
        if (obj instanceof NbtValue.NbtString ns) return ns.value();
        return obj == null ? null : stringifyMacroArg(obj);
    }

    private static Integer toPathIndexInt(Object obj) {
        if (obj instanceof Number n) return n.intValue();
        if (obj instanceof NumericTag nt) return tagInt(nt);
        if (obj instanceof NbtValue nv) return nv.asInt();
        return null;
    }
}
