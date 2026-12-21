package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.runtime.BoundedIdentityCache;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
//? if >=1.21.11 {
import net.minecraft.world.level.gamerules.GameRules;
//? } else {
//import net.minecraft.world.level.GameRules;
//? }
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle C4 ({@link NbtRuntimeOps} O(|src|) merge, atomic simple-path storage mutation,
 * zero double-copy, {@code LinkedNbtLiteral}, {@code DecimalFormat} integer fast-path)
 * &amp; Battle C5 ({@link BoundedIdentityCache}, cold admission filter, {@code invokeExact},
 * persistent 16&sup3; block cache across entities with cross-tick invalidation,
 * {@code reloadEpoch}-keyed selector predicates, pre-linked {@link BlockMatcher} /
 * {@link PredicateLowerer.BlockSetSpec} / {@link PredicateLowerer.EntityTypeSpec}, and
 * section-cached {@link BlockRuntimeOps#checkBlocksRegion} skipping {@code getBlockEntity}).
 */
class NbtAndPredicatePerfC45Test {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FrontendOps.ensureRegistered();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        ServerJitManager.shutdown(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    // =========================================================================
    // 1. Battle C4 — O(|src|) mergeAndDetectChange bit-for-bit parity
    // =========================================================================

    private static void assertMergeMatchesVanilla(CompoundTag baseDst, CompoundTag src) {
        CompoundTag expectedDst = baseDst.copy();
        CompoundTag before = expectedDst.copy();
        expectedDst.merge(src);
        boolean expectedChanged = !before.equals(expectedDst);

        CompoundTag actualDst = baseDst.copy();
        boolean actualChanged = NbtRuntimeOps.mergeAndDetectChange(actualDst, src);

        assertEquals(expectedChanged, actualChanged,
                "mergeAndDetectChange change-flag mismatch for dst=" + baseDst + " src=" + src);
        assertEquals(expectedDst, actualDst,
                "mergeAndDetectChange resulting CompoundTag mismatch for dst=" + baseDst + " src=" + src);
    }

    @Test
    void mergeAndDetectChangeMatchesVanillaBitForBitAcrossNestedTypesAndAliasing() {
        // Empty src into non-empty dst -> false
        CompoundTag base = new CompoundTag();
        base.putInt("a", 1);
        CompoundTag nested = new CompoundTag();
        nested.putString("k", "v");
        nested.putByte("b", (byte) 1);
        base.put("nested", nested);
        assertMergeMatchesVanilla(base, new CompoundTag());

        // Identical nested values -> false
        CompoundTag same = new CompoundTag();
        same.putInt("a", 1);
        CompoundTag sameNested = new CompoundTag();
        sameNested.putString("k", "v");
        sameNested.putByte("b", (byte) 1);
        same.put("nested", sameNested);
        assertMergeMatchesVanilla(base, same);

        // Numeric type mismatch: ByteTag(1) vs IntTag(1), ShortTag(1) vs IntTag(1), FloatTag vs DoubleTag
        CompoundTag byteVsInt = new CompoundTag();
        byteVsInt.putByte("a", (byte) 1);
        assertMergeMatchesVanilla(base, byteVsInt);

        CompoundTag intVsByte = new CompoundTag();
        CompoundTag innerInt = new CompoundTag();
        innerInt.putInt("b", 1);
        intVsByte.put("nested", innerInt);
        assertMergeMatchesVanilla(base, intVsByte);

        CompoundTag floatBase = new CompoundTag();
        floatBase.putFloat("f", 1.0f);
        floatBase.putDouble("d", 0.0);
        floatBase.putDouble("nan", Double.NaN);
        CompoundTag floatPatch1 = new CompoundTag();
        floatPatch1.putDouble("f", 1.0); // FloatTag(1f) -> DoubleTag(1.0) MUST report changed!
        assertMergeMatchesVanilla(floatBase, floatPatch1);

        CompoundTag negZeroPatch = new CompoundTag();
        negZeroPatch.putDouble("d", -0.0);
        assertMergeMatchesVanilla(floatBase, negZeroPatch);

        CompoundTag nanPatch = new CompoundTag();
        nanPatch.putDouble("nan", Double.NaN);
        assertMergeMatchesVanilla(floatBase, nanPatch);

        // Replacing missing key with empty compound {} -> MUST return true (matches Vanilla)
        CompoundTag emptySub = new CompoundTag();
        emptySub.put("brand_new_empty", new CompoundTag());
        assertMergeMatchesVanilla(base, emptySub);

        // Merging empty compound {} into existing compound -> MUST return false
        CompoundTag emptyExistingSub = new CompoundTag();
        emptyExistingSub.put("nested", new CompoundTag());
        assertMergeMatchesVanilla(base, emptyExistingSub);

        // Replacing compound with scalar and scalar with compound
        CompoundTag replaceCompoundWithScalar = new CompoundTag();
        replaceCompoundWithScalar.putInt("nested", 42);
        assertMergeMatchesVanilla(base, replaceCompoundWithScalar);

        CompoundTag replaceScalarWithCompound = new CompoundTag();
        CompoundTag sub = new CompoundTag();
        sub.putInt("x", 9);
        replaceScalarWithCompound.put("a", sub);
        assertMergeMatchesVanilla(base, replaceScalarWithCompound);

        // Deep new key inside existing nested compound
        CompoundTag deepAdd = new CompoundTag();
        CompoundTag deepSub = new CompoundTag();
        deepSub.putInt("extra", 77);
        deepAdd.put("nested", deepSub);
        assertMergeMatchesVanilla(base, deepAdd);

        // ListTag identical vs changed
        CompoundTag listBase = new CompoundTag();
        ListTag lt1 = new ListTag();
        lt1.add(IntTag.valueOf(1));
        lt1.add(IntTag.valueOf(2));
        listBase.put("list", lt1);
        CompoundTag listSame = new CompoundTag();
        listSame.put("list", lt1.copy());
        assertMergeMatchesVanilla(listBase, listSame);
        CompoundTag listDiff = new CompoundTag();
        ListTag lt2 = new ListTag();
        lt2.add(IntTag.valueOf(1));
        lt2.add(IntTag.valueOf(3));
        listDiff.put("list", lt2);
        assertMergeMatchesVanilla(listBase, listDiff);

        // Self-merge safety (dst == src): 0 changes, no CME
        CompoundTag self = base.copy();
        assertFalse(NbtRuntimeOps.mergeAndDetectChange(self, self));
        assertEquals(base, self);

        // Shared sub-compound alias safety (dstSub == srcSub): 0 changes, no CME
        CompoundTag sharedSub = new CompoundTag();
        sharedSub.putInt("x", 10);
        CompoundTag aliasDst = new CompoundTag();
        aliasDst.put("s", sharedSub);
        CompoundTag aliasSrc = new CompoundTag();
        aliasSrc.put("s", sharedSub);
        assertFalse(NbtRuntimeOps.mergeAndDetectChange(aliasDst, aliasSrc));

        // Nested ancestor/child aliasing (dst.get("c") == src): must not throw ConcurrentModificationException!
        CompoundTag childSrc = new CompoundTag();
        CompoundTag patchForChild = new CompoundTag();
        patchForChild.putInt("k", 99);
        childSrc.put("c", patchForChild);
        childSrc.putInt("other", 5);
        CompoundTag parentDst = new CompoundTag();
        parentDst.put("c", childSrc);
        assertTrue(NbtRuntimeOps.mergeAndDetectChange(parentDst, childSrc));
        assertEquals(IntTag.valueOf(5), parentDst.get("other"));
        assertEquals(IntTag.valueOf(99), ((CompoundTag) parentDst.get("c")).get("k"));
    }

    @Test
    void mergeAndDetectChangeHandlesLargeTargetTreeInOrderSrcSize() {
        CompoundTag large = new CompoundTag();
        for (int i = 0; i < 10_000; i++) {
            large.putInt("k" + i, i);
        }
        CompoundTag unchanged = new CompoundTag();
        unchanged.putInt("k42", 42);
        assertFalse(NbtRuntimeOps.mergeAndDetectChange(large, unchanged));

        CompoundTag patch = new CompoundTag();
        patch.putInt("k42", 999);
        patch.putString("added", "ok");
        assertTrue(NbtRuntimeOps.mergeAndDetectChange(large, patch));
        assertEquals(IntTag.valueOf(999), large.get("k42"));
        assertEquals(StringTag.valueOf("ok"), large.get("added"));
        assertEquals(IntTag.valueOf(9999), large.get("k9999"));
        assertEquals(10_001, large.size());
    }

    // =========================================================================
    // 2. Battle C4 — P0-8 Atomic Storage Safety, LinkedNbtLiteral & stringifyMacroArg
    // =========================================================================

    @Test
    void storageAccessPreservesP08AtomicitySelfMergeAndLinkedLiteralImmutability() {
        InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
        storage.data = new HashMap<>();
        MinecraftServer srv = newStubServer(storage);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId sid = ResourceId.parse("c45:store");
        var mcSid = mgr.caches().toMcId(sid);
        CompoundTag initial = new CompoundTag();
        initial.putInt("keep", 1);
        storage.set(mcSid, initial);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);

        // Failed deep simple-path INSERT with bad index -> MUST leave live storage 100% untouched (no "missing" key!)
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("missing.sub.list"), StorageOpKind.INSERT.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(7)), 5.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertFalse(storage.get(mcSid).contains("missing"),
                "P0-8: failed simple-path INSERT MUST NOT leave partial intermediate compounds in live storage");

        // Failed deep simple-path SET ending in Index on missing parent -> MUST leave live storage untouched!
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("missing.arr[0]"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(7)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertFalse(storage.get(mcSid).contains("missing"),
                "P0-8: failed simple-path SET ending in Index MUST NOT pollute live storage");

        // Failed MERGE of non-compound IntTag -> MUST fail cleanly without mutating live storage
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("keep"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(99)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(IntTag.valueOf(1), storage.get(mcSid).get("keep"));

        // Self-referencing storage merge: `data modify storage c45:store sub merge from storage c45:store`
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("sub"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.FromStorage(sid, CompiledPath.ROOT), 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        CompoundTag subTag = assertInstanceOf(CompoundTag.class, storage.get(mcSid).get("sub"));
        assertEquals(IntTag.valueOf(1), subTag.get("keep"));
        assertNotSame(storage.get(mcSid), subTag, "Self-referencing storage merge MUST copy src to avoid cyclic tag");

        // LinkedNbtLiteral immutability: mutating storage after SET MUST NEVER corrupt the cached templateTag!
        NbtValueExpr.Literal rawLit = new NbtValueExpr.Literal(
                new NbtValue.NbtCompound(Map.of("x", new NbtValue.NbtInt(10))));
        Object linked = NbtRuntimeOps.linkConstPoolEntry(mgr.caches(), rawLit);
        NbtRuntimeOps.LinkedNbtLiteral linkedLit = assertInstanceOf(NbtRuntimeOps.LinkedNbtLiteral.class, linked);
        assertFalse(linkedLit.immutableTag());

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("obj"), StorageOpKind.SET.ordinal(),
                linkedLit, 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        // Repeat identical SET -> no-op returns false
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("obj"), StorageOpKind.SET.ordinal(),
                linkedLit, 0.0, null, List.of());
        assertFalse(st.lastSuccess);

        // Now mutate `obj.x` in storage and verify linkedLit.templateTag() is still {x:10}
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("obj.x"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(777)), 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(IntTag.valueOf(10), ((CompoundTag) linkedLit.templateTag()).get("x"),
                "Cached LinkedNbtLiteral templateTag MUST remain immutable after target mutation");
    }

    @Test
    void simplePathInPlaceWritesPreserveSiblingIdentityAndRollbackOnFailedDeepPaths() {
        InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
        storage.data = new HashMap<>();
        MinecraftServer srv = newStubServer(storage);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId sid = ResourceId.parse("c45:inplace");
        var mcSid = mgr.caches().toMcId(sid);
        CompoundTag liveRoot = new CompoundTag();
        CompoundTag sibling = new CompoundTag();
        sibling.putString("payload", "do_not_copy");
        liveRoot.put("sibling", sibling);
        liveRoot.putInt("scalar", 5);
        ListTag multiSrc = new ListTag();
        multiSrc.add(IntTag.valueOf(1));
        multiSrc.add(IntTag.valueOf(2));
        liveRoot.put("src_list", multiSrc);
        storage.set(mcSid, liveRoot);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);

        // 1. Simple-path SET, MERGE, APPEND, REMOVE, and commitStoreSink MUST mutate in-place
        // without copying unrelated sibling CompoundTag entries (pointer identity preserved!)
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("hot.a.b"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(11)), 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(liveRoot, storage.get(mcSid));
        assertSame(sibling, storage.get(mcSid).get("sibling"), "Simple-path SET must not copy sibling");

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("hot.a"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtCompound(Map.of("c", new NbtValue.NbtInt(22)))),
                0.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(sibling, storage.get(mcSid).get("sibling"), "Simple-path MERGE must not copy sibling");

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("hot.items"), StorageOpKind.APPEND.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(33)), 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(sibling, storage.get(mcSid).get("sibling"), "Simple-path APPEND must not copy sibling");

        NbtRuntimeOps.commitStoreSink(level, null, 0, 0, 0,
                new StateLoc.Storage(sid, CompiledPath.parse("hot.stored")),
                NumericType.INT, 1.0, 44);
        assertEquals(IntTag.valueOf(44), ((CompoundTag) liveRoot.get("hot")).get("stored"));
        assertSame(sibling, storage.get(mcSid).get("sibling"), "commitStoreSink must not copy sibling");

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("hot.stored"), StorageOpKind.REMOVE.ordinal(),
                null, 0.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(sibling, storage.get(mcSid).get("sibling"), "Simple-path REMOVE must not copy sibling");

        // 2. Failing multi-segment writes through missing intermediate keys MUST leave liveRoot 100% untouched!
        CompoundTag snapshotBeforeFailures = liveRoot.copy();

        // a.b.c[5] SET
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("a.b.c[5]"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(1)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertFalse(liveRoot.contains("a"));

        // a.b.x INSERT at invalid index 2 (single literal)
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("a.b.x"), StorageOpKind.INSERT.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(1)), 2.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertFalse(liveRoot.contains("a"));

        // a.b.x INSERT at invalid index 2 (multi-value FromStorage via modifyMcTagPathAll)
        assertFalse(NbtRuntimeOps.modifyMcTagPathAll(level, liveRoot, CompiledPath.parse("a.b.x"),
                StorageOpKind.INSERT, List.of(IntTag.valueOf(1), IntTag.valueOf(2)), 2, true));
        assertFalse(liveRoot.contains("a"));

        // a.b.c MERGE with invalid leaf type (IntTag) and empty compound
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("a.b.c"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(7)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("a.b.c"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtCompound(Map.of())), 0.0, null, List.of());
        assertFalse(st.lastSuccess);

        // Failing leaf type through existing scalar & commitStoreSink on missing index path
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                sid, CompiledPath.parse("scalar.sub.leaf"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(9)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.commitStoreSink(level, null, 0, 0, 0,
                new StateLoc.Storage(sid, CompiledPath.parse("a.b.c[5]")),
                NumericType.INT, 1.0, 99);

        assertEquals(snapshotBeforeFailures, liveRoot,
                "All failing multi-segment writes MUST leave liveRoot 100% unmodified");
        assertSame(sibling, liveRoot.get("sibling"));
    }

    @Test
    void stringifyMacroArgFastPathMatchesDecimalFormatBitForBit() {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);

        double[] doubles = {
                0.0, -0.0, 1.0, -1.0, 42.0, -42.0, 0.5, -0.25, 1.125, 0.1,
                Integer.MAX_VALUE, Integer.MIN_VALUE,
                (double) Integer.MAX_VALUE + 1.0, (double) Integer.MIN_VALUE - 1.0,
                9007199254740991.0, 9007199254740992.0, -9007199254740992.0,
                1e20, -1e20, 1e-15, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
        };
        for (double d : doubles) {
            String expected = df.format(d);
            assertEquals(expected, NbtRuntimeOps.stringifyMacroArg(d), "Double mismatch for " + d);
            DoubleTag dt = DoubleTag.valueOf(d);
            assertEquals(df.format(NbtRuntimeOps.tagDouble(dt)), NbtRuntimeOps.stringifyMacroArg(dt),
                    "DoubleTag mismatch for " + d);
        }
        assertEquals("-0", NbtRuntimeOps.stringifyMacroArg(-0.0));
        assertEquals("-0", NbtRuntimeOps.stringifyMacroArg(-0.0f));

        float[] floats = {0.0f, -0.0f, 7.0f, -7.0f, 0.5f, 16777216.0f, Float.NaN, Float.POSITIVE_INFINITY};
        for (float f : floats) {
            String expected = df.format((double) f);
            assertEquals(expected, NbtRuntimeOps.stringifyMacroArg(f), "Float mismatch for " + f);
            FloatTag ft = FloatTag.valueOf(f);
            assertEquals(df.format((double) NbtRuntimeOps.tagFloat(ft)), NbtRuntimeOps.stringifyMacroArg(ft),
                    "FloatTag mismatch for " + f);
        }
    }

    // =========================================================================
    // 3. Battle C5 — Zero-Alloc BoundedIdentityCache, Admission Filter, invokeExact & Block Cache
    // =========================================================================

    @Test
    void boundedIdentityCacheUsesPointerIdentityAndPreservesHotKeysAcrossRotations() {
        BoundedIdentityCache<Object, String> cache = new BoundedIdentityCache<>(8); // genCap = 4

        // Two structurally-equal WeatherCheck instances must map independently by pointer identity (==)
        LootItemCondition w1 = new WeatherCheck(Optional.of(true), Optional.empty());
        LootItemCondition w2 = new WeatherCheck(Optional.of(true), Optional.empty());
        assertEquals(w1, w2);
        assertNotSame(w1, w2);

        cache.put(w1, "first");
        assertEquals("first", cache.get(w1));
        assertNull(cache.get(w2), "BoundedIdentityCache MUST use pointer identity (==), not .equals()");

        // Fill generation 1 with w1 + 3 more keys, then push 4 cold keys to trigger rotation
        Object hot = new Object();
        cache.put(hot, "hotVal");
        cache.put(new Object(), "c1");
        cache.put(new Object(), "c2");
        assertEquals(4, cache.size());

        // Trigger rotation 1 -> hot moves to `previous`
        cache.put(new Object(), "c3");
        assertEquals(1L, cache.rotations());

        // Access `hot` while in `previous` via getPromoting -> lazily promotes into `current`!
        assertEquals("hotVal", cache.getPromoting(hot));

        // Fill rest of generation 2 and trigger rotation 2 -> old `previous` evicted, `hot` survives!
        cache.put(new Object(), "c4");
        cache.put(new Object(), "c5");
        cache.put(new Object(), "c6");
        assertEquals("hotVal", cache.getPromoting(hot), "Lazily-promoted hot key MUST survive subsequent rotation");
        assertTrue(cache.size() <= 8, "Cache size must remain strictly bounded at maxCapacity");

        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(hot));
    }

    @Test
    void predicateFastPathColdAdmissionFilterProtectsHotPredicatesFromOneShotFlood() {
        MinecraftServer srv = newStubServer(null);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        level.raining = true;
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        // Tight cache (16 slots) + hotThreshold = 8 to stress-test Cliff 3 admission filter
        McfJitPredicateFastPathProvider provider = new McfJitPredicateFastPathProvider(
                mgr, new PredicateBytecodeCompiler(ServerJitManager.ABI), 16);
        provider.setHotThreshold(8);

        LootContext ctx = makeLootContext(level);

        // Warm up 4 hot conditions until compiled
        List<LootItemCondition> hotConditions = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            LootItemCondition c = new WeatherCheck(Optional.of(i % 2 == 0), Optional.empty());
            hotConditions.add(c);
            for (int hit = 0; hit < 8; hit++) {
                provider.tryEvaluate(c, ctx);
            }
        }
        assertEquals(4L, provider.compiledCount(), "All 4 hot conditions must compile at threshold");
        assertEquals(4, provider.cacheSize());
        long hitsBeforeFlood = provider.fastPathHits();

        // Flood 5,000 distinct 1-shot conditions (each tested ONCE)
        for (int i = 0; i < 5_000; i++) {
            LootItemCondition oneShot = new WeatherCheck(Optional.of(true), Optional.of(false));
            assertNull(provider.tryEvaluate(oneShot, ctx),
                    "1-shot cold condition MUST NOT be admitted/compiled on first hit");
        }
        assertEquals(4L, provider.compiledCount(), "1-shot flood MUST NOT compile any cold predicates");
        assertEquals(4, provider.cacheSize(), "1-shot flood MUST NOT insert cold entries or evict hot predicates");

        // All 4 hot predicates STILL hit compiled fast-path immediately without recompilation!
        for (int i = 0; i < 4; i++) {
            Boolean res = provider.tryEvaluate(hotConditions.get(i), ctx);
            assertEquals(i % 2 == 0, res);
        }
        assertEquals(hitsBeforeFlood + 4L, provider.fastPathHits());
        assertEquals(4L, provider.compiledCount());
    }

    @Test
    void predicateFastPathInvokeExactKeepsBlockCacheWithinSameTickAndInvalidatesAcrossTicks() throws Throwable {
        MinecraftServer srv = newStubServer(null);
        setField(srv, MinecraftServer.class, "tickCount", 10);
        StubLevel levelA = newStubLevel(srv, Level.OVERWORLD);
        StubLevel levelB = newStubLevel(srv, Level.NETHER);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        McfJitPredicateFastPathProvider provider = mgr.predicateFastPath();

        Object sentinelSection = new Object();
        AtomicReference<Object> observedBefore = new AtomicReference<>();
        AtomicReference<JitExecState> observedState = new AtomicReference<>();

        MethodHandle mh = MethodHandles.lookup().findStatic(
                NbtAndPredicatePerfC45Test.class, "blockCacheSpyPred",
                MethodType.methodType(boolean.class,
                        Object.class, AtomicReference.class, AtomicReference.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class)
        ).bindTo(sentinelSection).bindTo(observedBefore).bindTo(observedState);

        LootItemCondition cond = new WeatherCheck(Optional.of(true), Optional.empty());
        provider.installCompiledForTest(cond, new HiddenClassLoader.LoadedClass(
                NbtAndPredicatePerfC45Test.class, mh, 16, 0));

        LootContext ctxA = makeLootContext(levelA);
        LootContext ctxB = makeLootContext(levelB);

        // Call 1 (tick 10, levelA): cache starts empty, predicate populates cachedChunkSection
        assertEquals(Boolean.TRUE, provider.tryEvaluate(cond, ctxA));
        assertNull(observedBefore.get(), "First call must see empty block cache");
        assertNotNull(observedState.get());
        assertNull(observedState.get().lootContext, "scrubPredicateKeepingBlockCache MUST null lootContext");
        assertNull(observedState.get().runtimeHost, "scrubPredicateKeepingBlockCache MUST null runtimeHost");
        assertSame(sentinelSection, observedState.get().cachedChunkSection,
                "16^3 cachedChunkSection MUST be preserved after outermost exit within same tick");

        // Call 2 (tick 10, levelA): consecutive entity in same tick MUST observe preserved 16^3 section cache!
        assertEquals(Boolean.TRUE, provider.tryEvaluate(cond, ctxA));
        assertSame(sentinelSection, observedBefore.get(),
                "Second entity in same tick & level MUST reuse persistent 16^3 chunk section cache");

        // Call 3 (tick 11, levelA): crossing tick boundary MUST invalidate block cache before execution!
        setField(srv, MinecraftServer.class, "tickCount", 11);
        assertEquals(Boolean.TRUE, provider.tryEvaluate(cond, ctxA));
        assertNull(observedBefore.get(), "Cross-tick transition MUST invalidate persistent 16^3 block cache");

        // Call 4 (tick 11, levelB): switching ServerLevel MUST invalidate block cache!
        assertEquals(Boolean.TRUE, provider.tryEvaluate(cond, ctxB));
        assertNull(observedBefore.get(), "Cross-level transition MUST invalidate persistent 16^3 block cache");

        // clearCaches() MUST scrub retained block cache refs cleanly
        provider.clearCaches();
        assertNull(observedState.get().cachedChunkSection, "clearCaches() MUST scrub cachedChunkSection");
        assertNull(observedState.get().cachedChunkLevel, "clearCaches() MUST scrub cachedChunkLevel");
    }

    @SuppressWarnings("unused")
    private static boolean blockCacheSpyPred(
            Object sentinel,
            AtomicReference<Object> observedBefore,
            AtomicReference<JitExecState> observedState,
            JitExecState state, ServerLevel level, Entity entity,
            double x, double y, double z
    ) {
        observedBefore.set(state.cachedChunkSection);
        observedState.set(state);
        state.cachedChunkLevel = level;
        state.cachedSecX = 0;
        state.cachedSecY = 4;
        state.cachedSecZ = 0;
        state.cachedChunkSection = sentinel;
        return true;
    }

    @Test
    void selectorPredicateCachesKeyedOnReloadEpochSurviveScoreboardCacheEpochBumps() {
        MinecraftServer srv = newStubServer(null);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ServerRuntimeCaches caches = mgr.caches();

        long reloadBefore = caches.reloadEpoch.get();
        long scoreBefore = caches.cacheEpoch.get();
        caches.clearScoreCache();
        assertEquals(scoreBefore + 1, caches.cacheEpoch.get(), "clearScoreCache bumps cacheEpoch");
        assertEquals(reloadBefore, caches.reloadEpoch.get(),
                "clearScoreCache MUST NOT bump reloadEpoch (prevents evicting compiled selector predicates)");

        caches.clearPredicateCaches();
        assertEquals(reloadBefore + 1, caches.reloadEpoch.get(),
                "clearPredicateCaches MUST bump reloadEpoch to invalidate SelectorPredicateFilter inline cache");
    }

    // =========================================================================
    // 4. Battle C5 — Pre-Linked BlockMatcher / Predicate Descriptors & Fast checkBlocksRegion
    // =========================================================================

    @Test
    void preLinkedBlockMatcherAndPredicateDescriptorsMatchWithoutStringParsing() {
        MinecraftServer srv = newStubServer(null);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ServerRuntimeCaches caches = mgr.caches();

        // 1. Concrete BlockMatcher with 2 state properties -> pre-parsed Property<?>[] array!
        BlockMatcher stairsNorthTop = BlockMatcher.parse("minecraft:oak_stairs[facing=north,half=top]");
        Object linkedObj = BlockRuntimeOps.linkConstPoolEntry(caches, stairsNorthTop);
        BlockRuntimeOps.ResolvedBlockMatcher rbm =
                assertInstanceOf(BlockRuntimeOps.ResolvedBlockMatcher.class, linkedObj);
        assertSame(Blocks.OAK_STAIRS, rbm.block);
        assertFalse(rbm.impossibleProps);
        assertNotNull(rbm.preParsedProps);
        assertEquals(2, rbm.preParsedProps.length);

        BlockState matchState = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH)
                .setValue(BlockStateProperties.HALF, Half.TOP);
        BlockState wrongFacing = matchState.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH);
        BlockState wrongHalf = matchState.setValue(BlockStateProperties.HALF, Half.BOTTOM);

        assertTrue(BlockRuntimeOps.matchesResolvedBlock(matchState, rbm));
        assertFalse(BlockRuntimeOps.matchesResolvedBlock(wrongFacing, rbm));
        assertFalse(BlockRuntimeOps.matchesResolvedBlock(wrongHalf, rbm));
        assertFalse(BlockRuntimeOps.matchesResolvedBlock(Blocks.STONE.defaultBlockState(), rbm));

        // 2. Invalid property name or invalid value -> impossibleProps == true, fast-rejects!
        BlockRuntimeOps.ResolvedBlockMatcher badProp = assertInstanceOf(
                BlockRuntimeOps.ResolvedBlockMatcher.class,
                BlockRuntimeOps.linkConstPoolEntry(caches, BlockMatcher.parse("minecraft:stone[facing=north]")));
        assertTrue(badProp.impossibleProps);
        assertFalse(BlockRuntimeOps.matchesResolvedBlock(Blocks.STONE.defaultBlockState(), badProp));

        BlockRuntimeOps.ResolvedBlockMatcher badVal = assertInstanceOf(
                BlockRuntimeOps.ResolvedBlockMatcher.class,
                BlockRuntimeOps.linkConstPoolEntry(caches, BlockMatcher.parse("minecraft:oak_stairs[facing=diagonal]")));
        assertTrue(badVal.impossibleProps);
        assertFalse(BlockRuntimeOps.matchesResolvedBlock(matchState, badVal));

        // 3. Pre-linked Predicate BlockSetSpec & EntityTypeSpec
        PredicateLowerer.BlockSetSpec blockSpec = new PredicateLowerer.BlockSetSpec(
                List.of("minecraft:oak_stairs"), List.of(), Map.of("facing", "north", "half", "top"));
        PredicateRuntimeBridge.ResolvedBlockSet rbs = assertInstanceOf(
                PredicateRuntimeBridge.ResolvedBlockSet.class,
                PredicateRuntimeBridge.linkConstPoolEntry(caches, blockSpec));
        assertSame(Blocks.OAK_STAIRS, rbs.singleBlock);
        assertNotNull(rbs.preParsedProps);
        assertTrue(PredicateRuntimeBridge.matchesResolvedBlockSet(matchState, rbs));
        assertFalse(PredicateRuntimeBridge.matchesResolvedBlockSet(wrongFacing, rbs));

        PredicateLowerer.EntityTypeSpec entSpec = new PredicateLowerer.EntityTypeSpec(
                List.of("minecraft:zombie"), List.of());
        PredicateRuntimeBridge.ResolvedEntityTypeSet rets = assertInstanceOf(
                PredicateRuntimeBridge.ResolvedEntityTypeSet.class,
                PredicateRuntimeBridge.linkConstPoolEntry(caches, entSpec));
        assertSame(EntityType.ZOMBIE, rets.singleType());
    }

    @Test
    void checkBlocksRegionSkipsGetBlockEntityForNonBeBlocksAndUsesSectionCacheAcrossBoundaries() {
        MinecraftServer srv = newStubServer(null);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);

        // Populate a 4x4x4 source region spanning chunk/section boundary (14..17, 14..17, 0..3)
        // and identical destination region at (30..33, 14..17, 0..3)
        Map<BlockPos, BlockState> worldBlocks = new HashMap<>();
        int nonAirCount = 0;
        for (int z = 0; z < 4; z++) {
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    BlockState bs = ((x + y + z) % 3 == 0)
                            ? Blocks.AIR.defaultBlockState()
                            : Blocks.STONE.defaultBlockState();
                    if (!bs.isAir()) nonAirCount++;
                    worldBlocks.put(new BlockPos(14 + x, 14 + y, z), bs);
                    worldBlocks.put(new BlockPos(30 + x, 14 + y, z), bs);
                }
            }
        }
        level.chunkCache = makeStubChunkCache(worldBlocks);

        // Unmasked: all 64 blocks match, ZERO getBlockEntity() calls, ZERO level.getBlockState() fallbacks!
        int matchedAll = BlockRuntimeOps.checkBlocksRegion(level, 14, 14, 0, 17, 17, 3, 30, 14, 0, false);
        assertEquals(64, matchedAll);
        assertEquals(0, level.getBlockEntityCalls.get(),
                "checkBlocksRegion MUST skip getBlockEntity() when !sState.hasBlockEntity()");
        assertEquals(0, level.getBlockStateCalls.get(),
                "checkBlocksRegion MUST read directly from cached LevelChunkSection when chunkSource is present");
        assertTrue(level.chunkCache.getChunkNowCalls.get() <= 16,
                "Section cache must avoid per-block getChunkNow lookups (got " + level.chunkCache.getChunkNowCalls.get() + ")");

        // Masked: skips air blocks, returns exact non-air count, still 0 getBlockEntity() calls!
        int matchedMasked = BlockRuntimeOps.checkBlocksRegion(level, 14, 14, 0, 17, 17, 3, 30, 14, 0, true);
        assertEquals(nonAirCount, matchedMasked);
        assertEquals(0, level.getBlockEntityCalls.get());

        // Mismatch in destination across chunk boundary -> returns -1 (P1-35 contract)!
        worldBlocks.put(new BlockPos(33, 17, 3), Blocks.DIRT.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 14, 14, 0, 17, 17, 3, 30, 14, 0, false));
        worldBlocks.put(new BlockPos(33, 17, 3), worldBlocks.get(new BlockPos(17, 17, 3)));

        // BlockEntity block (CHEST -> hasBlockEntity() == true): MUST invoke getBlockEntity()!
        BlockPos srcChest = new BlockPos(15, 15, 1);
        BlockPos dstChest = new BlockPos(31, 15, 1);
        worldBlocks.put(srcChest, Blocks.CHEST.defaultBlockState());
        worldBlocks.put(dstChest, Blocks.CHEST.defaultBlockState());
        // Source has a BE, destination has null BE -> MUST detect mismatch and return -1!
        level.blockEntities.put(srcChest, alloc(ChestBlockEntity.class));
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 14, 14, 0, 17, 17, 3, 30, 14, 0, false));
        assertTrue(level.getBlockEntityCalls.get() >= 2,
                "checkBlocksRegion MUST call getBlockEntity() when sState.hasBlockEntity() is true");
    }

    // =========================================================================
    // Lightweight Headless Stubs
    // =========================================================================

    private static LootContext makeLootContext(ServerLevel level) {
        LootParams params = alloc(LootParams.class);
        setField(params, LootParams.class, "level", level);
        LootContext ctx = alloc(LootContext.class);
        setField(ctx, LootContext.class, "params", params);
        return ctx;
    }

    private static MinecraftServer newStubServer(InMemoryCommandStorage storage) {
        MinecraftServer srv = alloc(DedicatedServer.class);
        setField(srv, MinecraftServer.class, "commandStorage", storage);
        return srv;
    }

    private static StubLevel newStubLevel(MinecraftServer srv, ResourceKey<Level> dim) {
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        lvl.dim = dim;
        lvl.getBlockEntityCalls = new AtomicInteger(0);
        lvl.getBlockStateCalls = new AtomicInteger(0);
        lvl.blockEntities = new HashMap<>();
        return lvl;
    }

    private static StubChunkCache makeStubChunkCache(Map<BlockPos, BlockState> blocks) {
        StubChunkCache cc = alloc(StubChunkCache.class);
        cc.blocks = blocks;
        cc.chunks = new HashMap<>();
        cc.getChunkNowCalls = new AtomicInteger(0);
        return cc;
    }

    static final class InMemoryCommandStorage extends CommandStorage {
        //? if >=1.21.11 {
        Map<net.minecraft.resources.Identifier, CompoundTag> data;
        //? } else {
        //Map<net.minecraft.resources.ResourceLocation, CompoundTag> data;
        //? }

        InMemoryCommandStorage() {
            super(null);
        }

        //? if >=1.21.11 {
        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            return data.getOrDefault(id, new CompoundTag());
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag nbt) {
            if (nbt.isEmpty()) {
                data.remove(id);
            } else {
                data.put(id, nbt);
            }
        }
        //? } else {
        //@Override
        //public CompoundTag get(net.minecraft.resources.ResourceLocation id) {
        //    return data.getOrDefault(id, new CompoundTag());
        //}
        //
        //@Override
        //public void set(net.minecraft.resources.ResourceLocation id, CompoundTag nbt) {
        //    if (nbt.isEmpty()) {
        //        data.remove(id);
        //    } else {
        //        data.put(id, nbt);
        //    }
        //}
        //? }
    }

    static final class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        ResourceKey<Level> dim;
        boolean raining;
        StubChunkCache chunkCache;
        AtomicInteger getBlockEntityCalls;
        AtomicInteger getBlockStateCalls;
        Map<BlockPos, BlockEntity> blockEntities;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ResourceKey<Level> dimension() { return dim; }
        @Override public boolean isRaining() { return raining; }
        @Override public boolean isThundering() { return false; }
        @Override public ServerChunkCache getChunkSource() { return chunkCache; }
        @Override public boolean isInWorldBounds(BlockPos pos) { return pos.getY() >= -64 && pos.getY() < 320; }
        @Override public boolean hasChunkAt(BlockPos pos) { return true; }
        @Override public boolean hasChunksAt(BlockPos from, BlockPos to) { return true; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public GameRules getGameRules() {
            //? if >=1.21.4 {
            return new GameRules(FeatureFlags.VANILLA_SET);
            //? } else {
            //return new GameRules();
            //? }
        }
        @Override public BlockState getBlockState(BlockPos pos) {
            getBlockStateCalls.incrementAndGet();
            return chunkCache != null
                    ? chunkCache.blocks.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState())
                    : Blocks.AIR.defaultBlockState();
        }
        @Override public BlockEntity getBlockEntity(BlockPos pos) {
            getBlockEntityCalls.incrementAndGet();
            return blockEntities.get(pos.immutable());
        }
    }

    static final class StubChunkCache extends ServerChunkCache {
        Map<BlockPos, BlockState> blocks;
        Map<Long, LevelChunk> chunks;
        AtomicInteger getChunkNowCalls;

        StubChunkCache() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null, null);
            //? }
        }

        @Override
        public LevelChunk getChunkNow(int chunkX, int chunkZ) {
            getChunkNowCalls.incrementAndGet();
            long key = ChunkPos.asLong(chunkX, chunkZ);
            return chunks.computeIfAbsent(key, k -> {
                StubChunk ch = alloc(StubChunk.class);
                ch.chunkX = chunkX;
                ch.chunkZ = chunkZ;
                ch.sections = new LevelChunkSection[4];
                for (int sy = 0; sy < 4; sy++) {
                    StubSection sec = alloc(StubSection.class);
                    sec.baseX = chunkX << 4;
                    sec.baseY = sy << 4;
                    sec.baseZ = chunkZ << 4;
                    sec.blocks = blocks;
                    ch.sections[sy] = sec;
                }
                return ch;
            });
        }
    }

    static final class StubChunk extends LevelChunk {
        int chunkX;
        int chunkZ;
        LevelChunkSection[] sections;

        StubChunk() {
            super(null, null);
        }

        @Override public int getSectionIndex(int y) { return y >> 4; }
        @Override public LevelChunkSection[] getSections() { return sections; }
    }

    static final class StubSection extends LevelChunkSection {
        int baseX;
        int baseY;
        int baseZ;
        Map<BlockPos, BlockState> blocks;

        StubSection() {
            super(null, null);
        }

        @Override public boolean hasOnlyAir() { return false; }

        @Override
        public BlockState getBlockState(int lx, int ly, int lz) {
            return blocks.getOrDefault(new BlockPos(baseX + lx, baseY + ly, baseZ + lz), Blocks.AIR.defaultBlockState());
        }
    }
}
