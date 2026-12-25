package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.FunctionInstantiationException;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? } else {
//import net.minecraft.world.entity.EntityType;
//? }
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 3 MC 26.x regression tests covering P1-30..37, P1-39, and M23.
 */
final class Wave3Mc26P1FixesTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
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

    // ---- M23: ListTag.add preserves [{"": "hello"}] without unwrapping ----

    @Test
    void m23_irNbtToMcTagDoesNotUnwrapEmptyKeyCompoundInList() {
        CompoundTag expectedInner = new CompoundTag();
        expectedInner.put("", StringTag.valueOf("hello"));

        NbtValue.NbtList irList = new NbtValue.NbtList(List.of(
                new NbtValue.NbtCompound(Map.of("", new NbtValue.NbtString("hello")))
        ));
        ListTag converted = assertInstanceOf(ListTag.class, NbtRuntimeOps.irNbtToMcTag(irList));
        assertEquals(1, converted.size());
        assertInstanceOf(CompoundTag.class, converted.get(0),
                "irNbtToMcTag MUST NOT call ListTag.addAndUnwrap and corrupt [{\"\": \"hello\"}] into [\"hello\"]!");
        assertEquals(expectedInner, converted.get(0));
    }

    // ---- P1-35: checkBlocksRegion all 4 Vanilla parity fixes ----

    @Test
    void p1_35_checkBlocksRegionVolumeLimitErrorMismatchAllAirMaskedComponentsAndCaveAir() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        level.chunkCache = makeStubChunkCache(blocks);

        // (a) Volume > 32768 MUST return -2
        assertEquals(-2, BlockRuntimeOps.checkBlocksRegion(level, 0, 0, 0, 32, 31, 31, 0, 0, 0, false));

        // (b) Unloaded chunk MUST return -2
        level.allLoaded = false;
        assertEquals(-2, BlockRuntimeOps.checkBlocksRegion(level, 0, 0, 0, 0, 0, 0, 10, 0, 10, true));
        level.allLoaded = true;

        // (b2) All-air masked match MUST return 0
        blocks.clear();
        blocks.put(new BlockPos(10, 10, 10), Blocks.STONE.defaultBlockState());
        assertEquals(0, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 1, 10, 1, 10, 10, 10, true));

        // (b3) Mismatch MUST return -1
        blocks.put(new BlockPos(0, 10, 0), Blocks.DIRT.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, false));

        // (d) cave_air / void_air MUST NOT be skipped in masked mode!
        blocks.clear();
        blocks.put(new BlockPos(0, 10, 0), Blocks.CAVE_AIR.defaultBlockState());
        blocks.put(new BlockPos(10, 10, 10), Blocks.AIR.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true));
        blocks.put(new BlockPos(10, 10, 10), Blocks.CAVE_AIR.defaultBlockState());
        assertEquals(1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true));

        blocks.put(new BlockPos(0, 10, 0), Blocks.VOID_AIR.defaultBlockState());
        blocks.put(new BlockPos(10, 10, 10), Blocks.STONE.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true));

        // (c) BlockEntity.components() differences MUST return -1
        blocks.clear();
        BlockPos srcChest = new BlockPos(2, 10, 2);
        BlockPos dstChest = new BlockPos(12, 10, 12);
        blocks.put(srcChest, Blocks.CHEST.defaultBlockState());
        blocks.put(dstChest, Blocks.CHEST.defaultBlockState());
        StubBlockEntity be1 = alloc(StubBlockEntity.class);
        be1.compMap = DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, Component.literal("BoxA")).build();
        StubBlockEntity be2 = alloc(StubBlockEntity.class);
        be2.compMap = DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, Component.literal("BoxB")).build();
        level.blockEntities.put(srcChest, be1);
        level.blockEntities.put(dstChest, be2);

        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 2, 10, 2, 2, 10, 2, 12, 10, 12, false));
        be2.compMap = DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, Component.literal("BoxA")).build();
        assertEquals(1, BlockRuntimeOps.checkBlocksRegion(level, 2, 10, 2, 2, 10, 2, 12, 10, 12, false));
    }

    // ---- P1-36: Teleport parity ----

    @Test
    void p1_36_teleportSkipsRemovedEntitiesRoutesPassengersAndAppliesCrossDimFacingToNewEntity() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel overworld = newStubLevel(srv, Level.OVERWORLD);
        StubLevel nether = newStubLevel(srv, Level.NETHER);

        StubMob removedMob = makeMob(overworld);
        setField(removedMob, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        JitExecState st = new JitExecState();
        EntityRuntimeOps.teleportEntity(st, overworld, removedMob, 0, 64, 0,
                new EntityRef.Self(), 50.0, 70.0, 50.0, 0f, 0f, false, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        StubMob vehicle = makeMob(overworld);
        StubMob passenger = makeMob(overworld);
        setField(vehicle, Entity.class, "passengers", com.google.common.collect.ImmutableList.of(passenger));
        EntityRuntimeOps.teleportEntity(st, overworld, vehicle, 0, 64, 0,
                new EntityRef.Self(), 100.0, 80.0, 200.0, 0f, 0f, false, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(vehicle.vanillaTeleportCalled.get());
        assertTrue(vehicle.lastRelatives.contains(Relative.Y_ROT));

        StubMob oldEntity = makeMob(overworld);
        StubMob clonedEntity = makeMob(nether);
        oldEntity.crossDimClone = clonedEntity;

        EntityRuntimeOps.teleportEntityFacing(st, nether, oldEntity, 0, 64, 0,
                new EntityRef.Self(), 10.0, 64.0, 10.0,
                false, null, 0, 20.0, 64.0, 10.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(oldEntity.lookAtCalled.get());
        assertTrue(clonedEntity.lookAtCalled.get());
    }

    // ---- P1-37: readEntityField parity ----

    @Test
    void p1_37_readEntityFieldOptionalNbtBrightnessRidingPosAndDoubleFallDistance() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);

        StubMob mob = makeMob(level);
        JitExecState st = new JitExecState();

        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_GRAVITY, 1.0, null, List.of());
        assertFalse(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.SILENT, 1.0, null, List.of());
        assertFalse(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_AI, 1.0, null, List.of());
        assertFalse(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.TAGS, 1.0, null, List.of());
        assertFalse(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.PASSENGERS, 1.0, null, List.of());
        assertFalse(st.lastSuccess);

        mob.stubNoGravity = true;
        assertEquals(1, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_GRAVITY, 1.0, null, List.of()));
        assertTrue(st.lastSuccess);

        StubMob vehicle = makeMob(level);
        setField(vehicle, Entity.class, "position", new Vec3(123.0, 40.0, -456.0));
        setField(mob, Entity.class, "position", new Vec3(1.0, 41.5, 2.0));
        setField(mob, Entity.class, "vehicle", vehicle);
        assertEquals(123, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_X, 1.0, null, List.of()));
        assertEquals(415, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_Y, 10.0, null, List.of()));
        assertEquals(-456, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_Z, 1.0, null, List.of()));

        StubDisplay disp = alloc(StubDisplay.class);
        setField(disp, Entity.class, "level", level);
        EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_BRIGHTNESS, 1.0, null, List.of());
        assertFalse(st.lastSuccess);
        disp.brightnessOverride = new Brightness(12, 15);
        assertEquals(2, EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_BRIGHTNESS, 1.0, null, List.of()));
        assertTrue(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_START_INTERPOLATION, 1.0, null, List.of());
        assertFalse(st.lastSuccess);

        mob.fallDistance = 16_777_217.0;
        assertEquals(16_777_217, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.FALL_DISTANCE, 1.0, null, List.of()));
    }

    // ---- P1-39: Mid-tick chunk unload invalidation & non-server thread TL_STATE no-leak ----

    @Test
    void p1_39_chunkSectionCacheInvalidatesOnMidTickUnloadAndNonServerThreadNeverLeaks() throws Exception {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        srv.stubRunningThread = Thread.currentThread();
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        blocks.put(new BlockPos(4, 10, 4), Blocks.DIAMOND_BLOCK.defaultBlockState());
        level.chunkCache = makeStubChunkCache(blocks);

        JitExecState st = new JitExecState();
        assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4));

        StubChunk ch = (StubChunk) level.chunkCache.chunks.get(ChunkPos.pack(0, 0));
        ch.status = FullChunkStatus.INACCESSIBLE;
        level.chunkCache.chunks.remove(ChunkPos.pack(0, 0));
        level.chunkCache.allowAutoCreate = false;
        assertNull(BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4));

        level.chunkCache.allowAutoCreate = true;
        blocks.put(new BlockPos(4, 10, 4), Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(Blocks.GOLD_BLOCK.defaultBlockState(), BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4));
        level.chunkCache.chunks.remove(ChunkPos.pack(0, 0));
        level.chunkCache.allowAutoCreate = false;
        BlockRuntimeOps.onChunkUnload();
        assertNull(BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4));

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            WeakReference<Object> levelRef = worker.submit(() -> {
                StubServer tempSrv = alloc(StubServer.class);
                tempSrv.stubRunningThread = new Thread();
                StubLevel tempLevel = newStubLevel(tempSrv, Level.OVERWORLD);
                McfJitPredicateFastPathProvider prov = new McfJitPredicateFastPathProvider();
                MethodHandle mh = MethodHandles.lookup().findStatic(
                        Wave3Mc26P1FixesTest.class, "populatingPred",
                        MethodType.methodType(boolean.class, JitExecState.class, ServerLevel.class, Entity.class,
                                double.class, double.class, double.class));
                LootItemCondition cond = new WeatherCheck(Optional.of(true), Optional.empty());
                prov.installCompiledForTest(cond, new HiddenClassLoader.LoadedClass(Wave3Mc26P1FixesTest.class, mh, 8, 0));
                LootParams lp = alloc(LootParams.class);
                setField(lp, LootParams.class, "level", tempLevel);
                LootContext lc = alloc(LootContext.class);
                setField(lc, LootContext.class, "params", lp);
                assertEquals(Boolean.TRUE, prov.tryEvaluate(cond, lc));
                return new WeakReference<Object>(tempLevel);
            }).get(5, TimeUnit.SECONDS);

            for (int i = 0; i < 12 && levelRef.get() != null; i++) {
                System.gc();
                Thread.sleep(15);
            }
            assertNull(levelRef.get());
        } finally {
            worker.shutdownNow();
        }
    }

    @SuppressWarnings("unused")
    private static boolean populatingPred(
            JitExecState state, ServerLevel level, Entity entity, double x, double y, double z
    ) {
        state.cachedChunkLevel = level;
        state.cachedBlockChunkSection = new Object();
        return true;
    }

    // ---- P1-30 & P1-32 & P1-33 ----

    @Test
    void p1_30_and_p1_32_and_p1_33_guards() throws Exception {
        // P1-30: hasExecutionContextAvailable
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        assertNotNull(tl);
        ExecutionContext<CommandSourceStack> prev = tl.get();
        tl.remove();
        try {
            Method hasCtx = CommandDispatchRuntimeOps.class
                    .getDeclaredMethod("hasExecutionContextAvailable", JitExecState.class);
            hasCtx.setAccessible(true);
            JitExecState st = new JitExecState();
            assertFalse((boolean) hasCtx.invoke(null, st));
            st.executionContext = alloc(ExecutionContext.class);
            assertTrue((boolean) hasCtx.invoke(null, st));
        } finally {
            if (prev != null) tl.set(prev);
            else tl.remove();
        }

        // P1-32: upfront macro validation & safeStackDepth
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId macroId = ResourceId.parse("p132:m");
        @SuppressWarnings("unchecked")
        MacroFunction<CommandSourceStack> macroFn = alloc(MacroFunction.class);
        setField(macroFn, MacroFunction.class, "id", ServerJitManager.toIdentifier(macroId));
        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        setField(lib, ServerFunctionLibrary.class, "functions", Map.of(ServerJitManager.toIdentifier(macroId), macroFn));
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of(ServerJitManager.toIdentifier(ResourceId.parse("p132:t")), List.of(macroFn)));
        mgr.onReload(lib);

        JitExecState st = new JitExecState();
        st.remainingQuota = 100;
        assertFalse(mgr.evalFunctionPredicate(new Callee.Direct(macroId), st, level, null, 0, 64, 0, 0, 0, 0));
        assertFalse(mgr.evalFunctionPredicate(new Callee.Tag(ResourceId.parse("p132:t")), st, level, null, 0, 64, 0, 0, 0, 0));

        // P1-33: fallbackVanillaCall feedback & no double onFailure under isReturn
        StubFailingMacroFn failingFn = alloc(StubFailingMacroFn.class);
        failingFn.fnId = ServerJitManager.toIdentifier(ResourceId.parse("p133:bad_macro"));
        AtomicReference<Component> failureMsg = new AtomicReference<>();
        StubCss css = alloc(StubCss.class);
        css.failureRef = failureMsg;
        ExecutionContext<CommandSourceStack> execCtx = alloc(ExecutionContext.class);
        AtomicInteger failureCalls = new AtomicInteger();
        CommandResultCallback cb = (success, val) -> { if (!success) failureCalls.incrementAndGet(); };

        //? if >=26.4 {
        Method m = Class.forName("com.mcfjit.fabric12111.mixin.MixinFunctionCommand")
                .getDeclaredMethod("fallbackVanillaCall",
                        CommandFunction.class, CompoundTag.class, CommandSourceStack.class,
                        ExecutionContext.class, Frame.class, CommandResultCallback.class, boolean.class);
        m.setAccessible(true);
        m.invoke(null, failingFn, new CompoundTag(), css, execCtx, null, cb, false);
        assertNotNull(failureMsg.get());
        assertEquals(1, failureCalls.get());
        failureMsg.set(null);
        failureCalls.set(0);
        m.invoke(null, failingFn, new CompoundTag(), css, execCtx, null, cb, true);
        assertNotNull(failureMsg.get());
        assertEquals(0, failureCalls.get());
        //? } else {
        //Method m = Class.forName("com.mcfjit.fabric12111.mixin.MixinFunctionCommand")
        //        .getDeclaredMethod("fallbackVanillaCall",
        //                CommandFunction.class, CompoundTag.class, CommandSourceStack.class,
        //                com.mojang.brigadier.CommandDispatcher.class,
        //                ExecutionContext.class, Frame.class, CommandResultCallback.class, boolean.class);
        //m.setAccessible(true);
        //m.invoke(null, failingFn, new CompoundTag(), css, new com.mojang.brigadier.CommandDispatcher<>(), execCtx, null, cb, false);
        //assertNotNull(failureMsg.get());
        //assertEquals(1, failureCalls.get());
        //failureMsg.set(null);
        //failureCalls.set(0);
        //m.invoke(null, failingFn, new CompoundTag(), css, new com.mojang.brigadier.CommandDispatcher<>(), execCtx, null, cb, true);
        //assertNotNull(failureMsg.get());
        //assertEquals(0, failureCalls.get());
        //? }
    }

    // ---- P1-31 & P1-34 ----

    @Test
    void p1_31_and_p1_34_tagSummationAndCleanClose() throws Exception {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        net.minecraft.server.ServerScoreboard sb = new net.minecraft.server.ServerScoreboard(srv);
        level.stubScoreboard = sb;
        net.minecraft.world.scores.Objective resObj = sb.addObjective("res",
                net.minecraft.world.scores.criteria.ObjectiveCriteria.DUMMY,
                Component.literal("res"), net.minecraft.world.scores.criteria.ObjectiveCriteria.RenderType.INTEGER,
                false, null);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId idA = ResourceId.parse("p131:a");
        ResourceId idB = ResourceId.parse("p131:b");
        ResourceId idFail = ResourceId.parse("p131:fail");
        ResourceId tagId = ResourceId.parse("p131:all");

        StubDummyFn fnA = new StubDummyFn(ServerJitManager.toIdentifier(idA));
        StubDummyFn fnB = new StubDummyFn(ServerJitManager.toIdentifier(idB));
        StubDummyFn fnFail = new StubDummyFn(ServerJitManager.toIdentifier(idFail));

        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        setField(lib, ServerFunctionLibrary.class, "functions", Map.of(fnA.id(), fnA, fnB.id(), fnB, fnFail.id(), fnFail));
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of(ServerJitManager.toIdentifier(tagId), List.of(fnA, fnB, fnFail)));
        mgr.onReload(lib);

        MethodType fnMt = MethodType.methodType(void.class, JitExecState.class, ServerLevel.class, Entity.class,
                double.class, double.class, double.class, float.class, float.class, int.class);
        MethodHandle mhA = MethodHandles.lookup().findStatic(Wave3Mc26P1FixesTest.class, "tagMemberRet10", fnMt);
        MethodHandle mhB = MethodHandles.lookup().findStatic(Wave3Mc26P1FixesTest.class, "tagMemberRet25", fnMt);
        MethodHandle mhFail = MethodHandles.lookup().findStatic(Wave3Mc26P1FixesTest.class, "tagMemberRetFail", fnMt);

        mgr.runtime().installCompiledSlotForTest(idA, false, new HiddenClassLoader.LoadedClass(Wave3Mc26P1FixesTest.class, mhA, 8, 0), List.of());
        mgr.runtime().installCompiledSlotForTest(idB, false, new HiddenClassLoader.LoadedClass(Wave3Mc26P1FixesTest.class, mhB, 8, 0), List.of());
        mgr.runtime().installCompiledSlotForTest(idFail, false, new HiddenClassLoader.LoadedClass(Wave3Mc26P1FixesTest.class, mhFail, 8, 0), List.of());

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        assertTrue(mgr.tryInvokeTagFromRuntime(tagId, st, level, null, 0, 64, 0, 0, 0, 0, "$out", "res", false));
        assertTrue(st.lastSuccess);
        assertEquals(35, st.lastResult);
        var scoreInfo = sb.getPlayerScoreInfo(net.minecraft.world.scores.ScoreHolder.forNameOnly("$out"), resObj);
        assertNotNull(scoreInfo);
        assertEquals(35, scoreInfo.value());

        // P1-34: close() awaits executor termination and blocks post-close work
        mgr.close();
        assertTrue(mgr.isClosed());
        assertTrue(mgr.runtime().isClosed());
        assertFalse(mgr.tryInvokeTagFromRuntime(tagId, st, level, null, 0, 64, 0, 0, 0, 0, null, null, false));
    }

    @SuppressWarnings("unused")
    private static void tagMemberRet10(JitExecState s, ServerLevel l, Entity e, double x, double y, double z, float yaw, float p, int f) {
        s.hasReturned = true; s.returnSuccess = true; s.returnValue = 10;
    }

    @SuppressWarnings("unused")
    private static void tagMemberRet25(JitExecState s, ServerLevel l, Entity e, double x, double y, double z, float yaw, float p, int f) {
        s.hasReturned = true; s.returnSuccess = true; s.returnValue = 25;
    }

    @SuppressWarnings("unused")
    private static void tagMemberRetFail(JitExecState s, ServerLevel l, Entity e, double x, double y, double z, float yaw, float p, int f) {
        s.hasReturned = true; s.returnSuccess = false; s.returnValue = 0;
    }

    // ---- Headless Stubs ----

    static final class StubDummyFn implements CommandFunction<CommandSourceStack> {
        final Identifier fnId;
        StubDummyFn(Identifier id) { this.fnId = id; }
        @Override public Identifier id() { return fnId; }
        //? if >=26.4 {
        @Override public InstantiatedFunction<CommandSourceStack> instantiate(CompoundTag args) { return null; }
        //? } else {
        //@Override public InstantiatedFunction<CommandSourceStack> instantiate(
        //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> disp) { return null; }
        //? }
    }

    static class StubServer extends DedicatedServer {
        Thread stubRunningThread;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Thread getRunningThread() { return stubRunningThread; }
    }

    static class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        net.minecraft.server.ServerScoreboard stubScoreboard;
        ResourceKey<Level> dim;
        StubChunkCache chunkCache;
        Map<BlockPos, BlockEntity> blockEntities;
        boolean allLoaded = true;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public net.minecraft.server.ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public ResourceKey<Level> dimension() { return dim; }
        @Override public ServerChunkCache getChunkSource() { return chunkCache; }
        @Override public int getMinY() { return -64; }
        @Override public int getHeight() { return 384; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean hasChunk(int cx, int cz) { return allLoaded; }
        @Override public boolean isLoaded(BlockPos pos) { return allLoaded; }
        @Override public boolean hasChunksAt(BlockPos min, BlockPos max) { return allLoaded; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos); }
        @Override public net.minecraft.core.RegistryAccess registryAccess() { return net.minecraft.core.RegistryAccess.EMPTY; }
    }

    private static StubLevel newStubLevel(MinecraftServer srv, ResourceKey<Level> dim) {
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        lvl.dim = dim;
        lvl.blockEntities = new HashMap<>();
        lvl.allLoaded = true;
        return lvl;
    }

    static final class StubChunkCache extends ServerChunkCache {
        Map<BlockPos, BlockState> blocks;
        Map<Long, LevelChunk> chunks;
        boolean allowAutoCreate = true;

        StubChunkCache() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, 0, 0, false, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? }
        }

        @Override
        public LevelChunk getChunkNow(int chunkX, int chunkZ) {
            long key = ChunkPos.pack(chunkX, chunkZ);
            if (!allowAutoCreate) return chunks.get(key);
            return chunks.computeIfAbsent(key, k -> {
                StubChunk ch = alloc(StubChunk.class);
                ch.status = FullChunkStatus.FULL;
                ch.sections = new LevelChunkSection[8];
                for (int sy = 0; sy < 8; sy++) {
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

    private static StubChunkCache makeStubChunkCache(Map<BlockPos, BlockState> blocks) {
        StubChunkCache cc = alloc(StubChunkCache.class);
        cc.blocks = blocks;
        cc.chunks = new HashMap<>();
        cc.allowAutoCreate = true;
        return cc;
    }

    static final class StubChunk extends LevelChunk {
        LevelChunkSection[] sections;
        FullChunkStatus status;

        StubChunk() { super(null, null); }
        @Override public int getSectionIndex(int y) { return y >> 4; }
        @Override public LevelChunkSection[] getSections() { return sections; }
        @Override public FullChunkStatus getFullStatus() { return status != null ? status : FullChunkStatus.FULL; }
    }

    static final class StubSection extends LevelChunkSection {
        int baseX, baseY, baseZ;
        Map<BlockPos, BlockState> blocks;

        StubSection() { super(null, null); }
        @Override public boolean hasOnlyAir() { return true; }
        @Override public BlockState getBlockState(int lx, int ly, int lz) {
            return blocks.getOrDefault(new BlockPos(baseX + lx, baseY + ly, baseZ + lz), Blocks.AIR.defaultBlockState());
        }
    }

    static final class StubBlockEntity extends BlockEntity {
        DataComponentMap compMap;

        StubBlockEntity() { super(null, null, null); }
        @Override public DataComponentMap components() { return compMap; }
    }

    static class StubMob extends Mob {
        boolean stubNoGravity;
        boolean stubSilent;
        boolean stubNoAi;
        AtomicBoolean vanillaTeleportCalled;
        AtomicBoolean lookAtCalled;
        Entity crossDimClone;
        Set<Relative> lastRelatives;

        StubMob() { super(null, null); }
        @Override public boolean isNoGravity() { return stubNoGravity; }
        @Override public boolean isSilent() { return stubSilent; }
        @Override public boolean isNoAi() { return stubNoAi; }
        @Override public boolean isCustomNameVisible() { return false; }
        @Override public boolean isFallFlying() { return false; }
        @Override public void setOnGround(boolean v) {}
        @Override public void stopRiding() {}
        @Override public void setPos(double x, double y, double z) {
            setField(this, Entity.class, "position", new Vec3(x, y, z));
        }
        @Override public void lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor anchor, Vec3 target) {
            if (lookAtCalled != null) lookAtCalled.set(true);
        }
        @Override
        public Entity teleport(TeleportTransition transition) {
            if (vanillaTeleportCalled != null) vanillaTeleportCalled.set(true);
            this.lastRelatives = transition.relatives();
            if (crossDimClone != null) {
                setField(this, Entity.class, "removalReason", Entity.RemovalReason.CHANGED_DIMENSION);
                return crossDimClone;
            }
            return this;
        }
    }

    private StubMob makeMob(ServerLevel level) {
        StubMob m = alloc(StubMob.class);
        setField(m, Entity.class, "level", level);
        setField(m, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/);
        setField(m, Entity.class, "position", new Vec3(0, 64, 0));
        setField(m, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(m, Entity.class, "uuid", UUID.randomUUID());
        setField(m, Entity.class, "tags", new LinkedHashSet<>());
        setField(m, Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
        m.vanillaTeleportCalled = new AtomicBoolean(false);
        m.lookAtCalled = new AtomicBoolean(false);
        return m;
    }

    static final class StubDisplay extends Display implements InvokerDisplay {
        Brightness brightnessOverride;

        StubDisplay() { super(null, null); }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override protected void updateRenderSubState(boolean b, float f) {}
        @Override public Brightness mcfjit$getBrightnessOverride() { return brightnessOverride; }
        @Override public void mcfjit$setBrightnessOverride(Brightness b) { brightnessOverride = b; }
        @Override public int mcfjit$getTransformationInterpolationDuration() { return 5; }
        @Override public void mcfjit$setTransformationInterpolationDuration(int v) {}
        @Override public int mcfjit$getTransformationInterpolationDelay() { return 3; }
        @Override public void mcfjit$setTransformationInterpolationDelay(int v) {}
        @Override public float mcfjit$getViewRange() { return 1.0f; }
        @Override public void mcfjit$setViewRange(float v) {}
        @Override public void mcfjit$setTransformation(com.mojang.math.Transformation t) {}
        @Override public int mcfjit$getPosRotInterpolationDuration() { return 0; }
        @Override public void mcfjit$setPosRotInterpolationDuration(int v) {}
        @Override public float mcfjit$getShadowRadius() { return 0.0f; }
        @Override public void mcfjit$setShadowRadius(float v) {}
        @Override public float mcfjit$getShadowStrength() { return 1.0f; }
        @Override public void mcfjit$setShadowStrength(float v) {}
        @Override public float mcfjit$getWidth() { return 0.0f; }
        @Override public void mcfjit$setWidth(float v) {}
        @Override public float mcfjit$getHeight() { return 0.0f; }
        @Override public void mcfjit$setHeight(float v) {}
        @Override public int mcfjit$getGlowColorOverride() { return -1; }
        @Override public void mcfjit$setGlowColorOverride(int v) {}
        @Override public Display.BillboardConstraints mcfjit$getBillboardConstraints() { return Display.BillboardConstraints.FIXED; }
        @Override public void mcfjit$setBillboardConstraints(Display.BillboardConstraints c) {}
    }

    static final class StubFailingMacroFn implements CommandFunction<CommandSourceStack> {
        Identifier fnId;
        @Override public Identifier id() { return fnId; }
        //? if >=26.4 {
        @Override
        public InstantiatedFunction<CommandSourceStack> instantiate(CompoundTag args) throws FunctionInstantiationException {
            throw new FunctionInstantiationException(Component.literal("missing arg x"));
        }
        //? } else {
        //@Override
        //public InstantiatedFunction<CommandSourceStack> instantiate(
        //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> disp
        //) throws FunctionInstantiationException {
        //    throw new FunctionInstantiationException(Component.literal("missing arg x"));
        //}
        //? }
    }

    static final class StubCss extends CommandSourceStack {
        AtomicReference<Component> failureRef;

        StubCss() {
            //? if >=26.3 {
            super(null, Vec3.ZERO, Vec2.ZERO, null, null, (MinecraftServer) null, (Entity) null);
            //? } else {
            //super(null, Vec3.ZERO, Vec2.ZERO, null, null, "", Component.empty(), null, null);
            //? }
        }

        @Override public boolean isSilent() { return false; }
        @Override public void sendFailure(Component message) { failureRef.set(message); }
    }
}
