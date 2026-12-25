package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.FunctionInstantiationException;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
//? }
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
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
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 3 Fabric 1.21.x regression tests covering P1-30..37, P1-39, and M23.
 */
final class Wave3FabricP1FixesTest {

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
    void m23_listAddTagDoesNotUnwrapEmptyKeyCompoundOnPost1215() {
        CompoundTag inner = new CompoundTag();
        inner.put("", StringTag.valueOf("hello"));

        ListTag list = new ListTag();
        NbtRuntimeOps.listAddTag(list, inner);

        assertEquals(1, list.size());
        assertInstanceOf(CompoundTag.class, list.get(0),
                "listAddTag MUST preserve CompoundTag {\"\":\"hello\"} without unwrapping to StringTag!");
        assertEquals(inner, list.get(0));

        // Also test NbtValue.NbtList -> irNbtToMcTag round-trip!
        NbtValue.NbtList irList = new NbtValue.NbtList(List.of(
                new NbtValue.NbtCompound(Map.of("", new NbtValue.NbtString("hello")))
        ));
        ListTag converted = assertInstanceOf(ListTag.class, NbtRuntimeOps.irNbtToMcTag(irList));
        assertEquals(1, converted.size());
        assertInstanceOf(CompoundTag.class, converted.get(0));
        assertEquals(inner, converted.get(0));
    }

    // ---- P1-35: checkBlocksRegion all 4 Vanilla parity fixes ----

    @Test
    void p1_35_checkBlocksRegionVolumeLimitErrorMismatchAllAirMaskedComponentsAndCaveAir() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        level.chunkCache = makeStubChunkCache(blocks);

        // (a) Volume > 32768 MUST return -2 (hardcoded Vanilla limit, NOT gameRule!)
        assertEquals(-2, BlockRuntimeOps.checkBlocksRegion(level, 0, 0, 0, 32, 31, 31, 0, 0, 0, false),
                "33*32*32 = 33792 > 32768 MUST return -2 (error)");

        // (b) Unloaded chunk MUST return -2
        level.allLoaded = false;
        assertEquals(-2, BlockRuntimeOps.checkBlocksRegion(level, 0, 0, 0, 0, 0, 0, 10, 0, 10, true),
                "Unloaded region MUST return -2 (error)");
        level.allLoaded = true;

        // (b2) All-air masked match MUST return 0 (distinguishable from -1 mismatch!)
        blocks.clear();
        blocks.put(new BlockPos(10, 10, 10), Blocks.STONE.defaultBlockState()); // dst has stone, src has minecraft:air
        assertEquals(0, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 1, 10, 1, 10, 10, 10, true),
                "All-minecraft:air masked region MUST return 0 (match with 0 non-air blocks)");

        // (b3) Mismatch MUST return -1
        blocks.put(new BlockPos(0, 10, 0), Blocks.DIRT.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, false),
                "Mismatched blocks MUST return -1");

        // (d) cave_air / void_air MUST NOT be skipped in masked mode!
        blocks.clear();
        blocks.put(new BlockPos(0, 10, 0), Blocks.CAVE_AIR.defaultBlockState());
        blocks.put(new BlockPos(10, 10, 10), Blocks.AIR.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true),
                "cave_air in source MUST NOT be skipped in masked mode (must mismatch against minecraft:air)");
        blocks.put(new BlockPos(10, 10, 10), Blocks.CAVE_AIR.defaultBlockState());
        assertEquals(1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true),
                "cave_air matching cave_air in masked mode MUST count as 1 matched block");

        blocks.put(new BlockPos(0, 10, 0), Blocks.VOID_AIR.defaultBlockState());
        blocks.put(new BlockPos(10, 10, 10), Blocks.STONE.defaultBlockState());
        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 0, 10, 0, 0, 10, 0, 10, 10, 10, true),
                "void_air in source MUST NOT be skipped in masked mode");

        //? if >=1.20.5 {
        // (c) BlockEntity.components() differences MUST return -1 even when saveCustomOnly() is equal!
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

        assertEquals(-1, BlockRuntimeOps.checkBlocksRegion(level, 2, 10, 2, 2, 10, 2, 12, 10, 12, false),
                "BlockEntities with identical custom NBT but differing components() MUST return -1");
        be2.compMap = DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, Component.literal("BoxA")).build();
        assertEquals(1, BlockRuntimeOps.checkBlocksRegion(level, 2, 10, 2, 2, 10, 2, 12, 10, 12, false),
                "BlockEntities with matching components() and custom NBT MUST return 1");
        //? }
    }

    // ---- P1-36: Teleport parity (removed entities, passengers, cross-dim facing) ----

    @Test
    void p1_36_teleportSkipsRemovedEntitiesRoutesPassengersAndAppliesCrossDimFacingToNewEntity() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel overworld = newStubLevel(srv, Level.OVERWORLD);
        StubLevel nether = newStubLevel(srv, Level.NETHER);

        // 1. Removed entity MUST be skipped and NOT counted in lastResult!
        StubMob removedMob = makeMob(overworld);
        setField(removedMob, Entity.class, "removalReason", Entity.RemovalReason.DISCARDED);
        JitExecState st = new JitExecState();
        EntityRuntimeOps.teleportEntity(st, overworld, removedMob, 0, 64, 0,
                new EntityRef.Self(), 50.0, 70.0, 50.0, 0f, 0f, false, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(0.0, removedMob.getX(), 1e-9);

        // 2. Entity with passengers MUST delegate to Vanilla teleport instead of bare setPos!
        StubMob vehicle = makeMob(overworld);
        StubMob passenger = makeMob(overworld);
        setField(vehicle, Entity.class, "passengers", com.google.common.collect.ImmutableList.of(passenger));
        EntityRuntimeOps.teleportEntity(st, overworld, vehicle, 0, 64, 0,
                new EntityRef.Self(), 100.0, 80.0, 200.0, 0f, 0f, false, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(vehicle.vanillaTeleportCalled.get(),
                "Vehicle with passengers MUST route through Vanilla teleport (never bare setPos)");
        //? if >=1.21.2 {
        assertTrue(vehicle.lastRelatives.contains(net.minecraft.world.entity.Relative.Y_ROT),
                "Teleport without explicit rotation on >=1.21.2 MUST pass Relative.ROTATION");
        //? }

        // 3. Cross-dimension facing MUST call lookAt on the NEW moved entity in destination dim, NOT old discarded entity!
        StubMob oldEntity = makeMob(overworld);
        StubMob clonedEntity = makeMob(nether);
        oldEntity.crossDimClone = clonedEntity;
        nether.byUuid.put(oldEntity.getUUID(), clonedEntity);

        EntityRuntimeOps.teleportEntityFacing(st, nether, oldEntity, 0, 64, 0,
                new EntityRef.Self(), 10.0, 64.0, 10.0,
                false, null, 0, 20.0, 64.0, 10.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(oldEntity.lookAtCalled.get(), "Cross-dim facing MUST NOT call lookAt on discarded old entity!");
        assertTrue(clonedEntity.lookAtCalled.get(), "Cross-dim facing MUST call lookAt on the NEW entity in target level!");
    }

    // ---- P1-37: readEntityField parity (optional NBT, brightness, riding Pos, >=1.21.5 double fall_distance) ----

    @Test
    void p1_37_readEntityFieldOptionalNbtBrightnessRidingPosAndFallDistance() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);

        StubMob mob = makeMob(level);
        JitExecState st = new JitExecState();

        // Optional boolean/list fields MUST set lastSuccess = false when absent (false / empty)
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_GRAVITY, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "NoGravity=false is absent in Vanilla NBT -> lastSuccess=false");
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.SILENT, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "Silent=false is absent in Vanilla NBT -> lastSuccess=false");
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_AI, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "NoAI=false is absent in Vanilla NBT -> lastSuccess=false");
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.TAGS, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "Empty Tags is absent in Vanilla NBT -> lastSuccess=false");
        EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.PASSENGERS, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "Empty Passengers is absent in Vanilla NBT -> lastSuccess=false");

        // When present (true / non-empty), lastSuccess = true!
        mob.stubNoGravity = true;
        mob.stubNoAi = true;
        assertEquals(1, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_GRAVITY, 1.0, null, List.of()));
        assertTrue(st.lastSuccess);
        assertEquals(1, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.NO_AI, 1.0, null, List.of()));
        assertTrue(st.lastSuccess);

        // Riding Pos: X & Z come from vehicle, Y comes from rider!
        StubMob vehicle = makeMob(level);
        setField(vehicle, Entity.class, "position", new Vec3(123.0, 40.0, -456.0));
        setField(mob, Entity.class, "position", new Vec3(1.0, 41.5, 2.0));
        setField(mob, Entity.class, "vehicle", vehicle);
        assertEquals(123, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_X, 1.0, null, List.of()));
        assertEquals(415, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_Y, 10.0, null, List.of()));
        assertEquals(-456, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.POS_Z, 1.0, null, List.of()));

        // Display brightness: absent when null, returns 2 ({block, sky} compound size) when non-null!
        StubDisplay disp = alloc(StubDisplay.class);
        setField(disp, Entity.class, "level", level);
        EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_BRIGHTNESS, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "Null brightness override is absent in Vanilla NBT -> lastSuccess=false");
        disp.brightnessOverride = new Brightness(12, 15);
        assertEquals(2, EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_BRIGHTNESS, 1.0, null, List.of()));
        assertTrue(st.lastSuccess);
        EntityRuntimeOps.readEntityField(st, level, disp, 0, 0, 0, new EntityRef.Self(), EntityFieldId.DISPLAY_START_INTERPOLATION, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "start_interpolation is write-only in Vanilla Display -> lastSuccess=false");

        //? if >=1.21.5 {
        // >=1.21.5 fall_distance is double (not truncated to float!)
        mob.fallDistance = 16_777_217.0; // 2^24 + 1: float rounds to 16777216!
        assertEquals(16_777_217, EntityRuntimeOps.readEntityField(st, level, mob, 0, 0, 0, new EntityRef.Self(), EntityFieldId.FALL_DISTANCE, 1.0, null, List.of()),
                ">=1.21.5 fall_distance MUST NOT truncate double to float!");
        //? }
    }

    // ---- P1-39: Mid-tick chunk unload invalidation & non-server thread TL_STATE no-leak ----

    @Test
    void p1_39_chunkSectionCacheInvalidatesOnMidTickUnloadAndNonServerThreadNeverLeaks() throws Exception {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        // Set runningThread to THIS thread so background worker thread is treated as a non-server thread
        srv.stubRunningThread = Thread.currentThread();
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        blocks.put(new BlockPos(4, 10, 4), Blocks.DIAMOND_BLOCK.defaultBlockState());
        level.chunkCache = makeStubChunkCache(blocks);

        JitExecState st = new JitExecState();
        BlockState first = BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4);
        assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), first);
        assertNotNull(st.cachedBlockChunkSection);
        assertNotNull(st.cachedBlockChunk);

        // Simulate mid-tick chunk unload (forceload remove): mark chunk INACCESSIBLE and remove from chunkCache!
        StubChunk ch = (StubChunk) level.chunkCache.chunks.get(ChunkPos.asLong(0, 0));
        ch.status = FullChunkStatus.INACCESSIBLE;
        level.chunkCache.chunks.remove(ChunkPos.asLong(0, 0));
        level.chunkCache.allowAutoCreate = false;

        BlockState afterUnload = BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4);
        assertNull(afterUnload, "16^3 ChunkSectionCache MUST invalidate immediately when chunk becomes INACCESSIBLE mid-tick");

        // Also verify onChunkUnload() epoch invalidation even if chunk status wasn't flipped yet!
        level.chunkCache.allowAutoCreate = true;
        blocks.put(new BlockPos(4, 10, 4), Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(Blocks.GOLD_BLOCK.defaultBlockState(), BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4));
        level.chunkCache.chunks.remove(ChunkPos.asLong(0, 0));
        level.chunkCache.allowAutoCreate = false;
        BlockRuntimeOps.onChunkUnload();
        assertNull(BlockRuntimeOps.getBlockStateCached(st, level, 4, 10, 4),
                "BlockRuntimeOps.onChunkUnload() MUST invalidate 16^3 ChunkSectionCache mid-tick");

        // Verify McfJitPredicateFastPathProvider.TL_STATE does NOT retain provider/level on a non-server thread!
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            WeakReference<Object> levelRef = worker.submit(() -> {
                StubServer tempSrv = alloc(StubServer.class);
                // Running thread is NOT the worker thread!
                tempSrv.stubRunningThread = new Thread();
                StubLevel tempLevel = newStubLevel(tempSrv, Level.OVERWORLD);
                McfJitPredicateFastPathProvider prov = new McfJitPredicateFastPathProvider(null);
                MethodHandle mh = MethodHandles.lookup().findStatic(
                        Wave3FabricP1FixesTest.class, "populatingPred",
                        MethodType.methodType(boolean.class, JitExecState.class, ServerLevel.class, Entity.class,
                                double.class, double.class, double.class));
                LootItemCondition cond = new WeatherCheck(Optional.of(true), Optional.empty());
                prov.installCompiledForTest(cond, new HiddenClassLoader.LoadedClass(Wave3FabricP1FixesTest.class, mh, 8, 0));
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
            assertNull(levelRef.get(),
                    "Non-server thread TL_STATE MUST scrub & remove in finally so stopped ServerLevel/MinecraftServer GCs");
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

    // ---- P1-32: evalFunctionPredicate upfront macro rejection & safeStackDepth guard ----

    @Test
    void p1_32_evalFunctionPredicateRejectsMacroUpfrontAndRespectsSafeStackDepth() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel level = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId macroId = ResourceId.parse("p132:m");
        StubMacroFunction macroFn = alloc(StubMacroFunction.class);
        setField(macroFn, MacroFunction.class, "id", McIds.toMcId(macroId));

        StubFunctionLibrary lib = alloc(StubFunctionLibrary.class);
        lib.functions = Map.of(McIds.toMcId(macroId), macroFn);
        lib.tags = Map.of(McIds.toMcId(ResourceId.parse("p132:t")), List.of(macroFn));
        mgr.onReload(lib);

        JitExecState st = new JitExecState();
        st.remainingQuota = 100;
        assertFalse(mgr.evalFunctionPredicate(new Callee.Direct(macroId), st, level, null, 0, 64, 0, 0, 0, 0),
                "evalFunctionPredicate MUST reject MacroFunction upfront");
        assertFalse(mgr.evalFunctionPredicate(new Callee.Tag(ResourceId.parse("p132:t")), st, level, null, 0, 64, 0, 0, 0, 0),
                "evalFunctionPredicate MUST reject tag containing MacroFunction upfront");

        // At safeStackDepth, evalFunctionPredicate MUST NOT throw StackOverflowError
        st.callDepth = st.safeStackDepth;
        assertFalse(mgr.evalFunctionPredicate(new Callee.Direct(ResourceId.parse("p132:missing")), st, level, null, 0, 64, 0, 0, 0, 0));
    }

    // ---- P1-33: MixinFunctionCommand.fallbackVanillaCall preserves feedback & never double-fires onFailure ----

    @Test
    void p1_33_fallbackVanillaCallDeliversInstantiationFeedbackAndAvoidsDoubleFailureOnReturnRun() throws Exception {
        Method m = Class.forName("com.mcfjit.fabric12111.mixin.MixinFunctionCommand")
                .getDeclaredMethod("fallbackVanillaCall",
                        CommandFunction.class, CompoundTag.class, CommandSourceStack.class,
                        CommandDispatcher.class, ExecutionContext.class, Frame.class,
                        CommandResultCallback.class, boolean.class);
        m.setAccessible(true);

        StubFailingMacroFn failingFn = alloc(StubFailingMacroFn.class);
        failingFn.fnId = McIds.toMcId(ResourceId.parse("p133:bad_macro"));

        AtomicReference<Component> failureMsg = new AtomicReference<>();
        StubCss css = alloc(StubCss.class);
        css.failureRef = failureMsg;

        ExecutionContext<CommandSourceStack> execCtx = alloc(ExecutionContext.class);
        AtomicInteger failureCalls = new AtomicInteger();
        CommandResultCallback cb = (success, val) -> {
            if (!success) failureCalls.incrementAndGet();
        };

        // Case 1: isReturn == false -> delivers feedback AND fires onFailure() once!
        m.invoke(null, failingFn, new CompoundTag(), css, new CommandDispatcher<>(), execCtx, null, cb, false);
        assertNotNull(failureMsg.get(), "FunctionInstantiationException feedback MUST NOT be swallowed!");
        assertEquals(1, failureCalls.get(), "isReturn=false must fire onFailure() once");

        // Case 2: isReturn == true (`return run function`) -> delivers feedback, does NOT double-fire onFailure()!
        failureMsg.set(null);
        failureCalls.set(0);
        m.invoke(null, failingFn, new CompoundTag(), css, new CommandDispatcher<>(), execCtx, null, cb, true);
        assertNotNull(failureMsg.get(), "FunctionInstantiationException feedback MUST be sent under return run too");
        assertEquals(0, failureCalls.get(),
                "isReturn=true MUST NOT call returnValueConsumer.onFailure() directly (FallthroughTask handles it)");
    }

    // ---- P1-30: executeWatermarkDirectLeaf mounts ExecutionContext when CURRENT_EXECUTION_CONTEXT == null ----

    @Test
    void p1_30_executeWatermarkDirectLeafDoesNotRunRawWithoutMountedExecutionContext() throws Exception {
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
            assertFalse((boolean) hasCtx.invoke(null, st),
                    "When CURRENT_EXECUTION_CONTEXT and state.executionContext are both null, direct watermark fast path MUST NOT run raw");

            ExecutionContext<CommandSourceStack> ec = alloc(ExecutionContext.class);
            st.executionContext = ec;
            assertTrue((boolean) hasCtx.invoke(null, st),
                    "Once owned shared ExecutionContext is attached, watermark direct leaf fast path is safe");
        } finally {
            if (prev != null) tl.set(prev);
            else tl.remove();
        }
    }

    // ---- P1-31: Tag return-value summation, non-clobbering anySuccess, and single post-loop store commit ----

    @Test
    void p1_31_tryInvokeTagFromRuntimeSumsValuesPreservesSuccessAndCommitsStoreOnce() throws Exception {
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

        StubDummyFn fnA = new StubDummyFn(McIds.toMcId(idA));
        StubDummyFn fnB = new StubDummyFn(McIds.toMcId(idB));
        StubDummyFn fnFail = new StubDummyFn(McIds.toMcId(idFail));

        StubFunctionLibrary lib = alloc(StubFunctionLibrary.class);
        lib.functions = Map.of(fnA.id(), fnA, fnB.id(), fnB, fnFail.id(), fnFail);
        lib.tags = Map.of(McIds.toMcId(tagId), List.of(fnA, fnB, fnFail));
        mgr.onReload(lib);

        MethodType fnMt = MethodType.methodType(void.class, JitExecState.class, ServerLevel.class, Entity.class,
                double.class, double.class, double.class, float.class, float.class, int.class);
        MethodHandle mhA = MethodHandles.lookup().findStatic(Wave3FabricP1FixesTest.class, "tagMemberRet10", fnMt);
        MethodHandle mhB = MethodHandles.lookup().findStatic(Wave3FabricP1FixesTest.class, "tagMemberRet25", fnMt);
        MethodHandle mhFail = MethodHandles.lookup().findStatic(Wave3FabricP1FixesTest.class, "tagMemberRetFail", fnMt);

        mgr.runtime().installCompiledSlotForTest(idA, false, new HiddenClassLoader.LoadedClass(Wave3FabricP1FixesTest.class, mhA, 8, 0), List.of());
        mgr.runtime().installCompiledSlotForTest(idB, false, new HiddenClassLoader.LoadedClass(Wave3FabricP1FixesTest.class, mhB, 8, 0), List.of());
        mgr.runtime().installCompiledSlotForTest(idFail, false, new HiddenClassLoader.LoadedClass(Wave3FabricP1FixesTest.class, mhFail, 8, 0), List.of());

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        assertTrue(mgr.tryInvokeTagFromRuntime(tagId, st, level, null, 0, 64, 0, 0, 0, 0, "$out", "res", false));
        assertTrue(st.lastSuccess, "Later return fail in #tag MUST NOT clobber prior success");
        assertEquals(35, st.lastResult, "Vanilla #tag MUST sum return values across entries (10 + 25 + 0 = 35)");
        var scoreInfo = sb.getPlayerScoreInfo(net.minecraft.world.scores.ScoreHolder.forNameOnly("$out"), resObj);
        assertNotNull(scoreInfo);
        assertEquals(35, scoreInfo.value(),
                "storeHolder MUST be committed ONCE after loop with summed 35 (not overwritten with 0 by later fail)");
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

    // ---- P1-34: close() awaits executor termination before clearing caches ----

    @Test
    void p1_34_closeAwaitsExecutorTerminationAndPreventsPostCloseWork() {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        assertFalse(mgr.isClosed());
        mgr.close();
        assertTrue(mgr.isClosed());
        assertTrue(mgr.runtime().isClosed());
        assertFalse(mgr.tryInvokeTagFromRuntime(ResourceId.parse("p134:t"), new JitExecState(), null, null, 0, 0, 0, 0, 0, 0, null, null, false));
    }

    // ---- Headless Stubs ----

    static final class StubDummyFn implements CommandFunction<CommandSourceStack> {
        //? if >=1.21.11 {
        final net.minecraft.resources.Identifier fnId;
        StubDummyFn(net.minecraft.resources.Identifier id) { this.fnId = id; }
        @Override public net.minecraft.resources.Identifier id() { return fnId; }
        //? } else {
        //final net.minecraft.resources.ResourceLocation fnId;
        //StubDummyFn(net.minecraft.resources.ResourceLocation id) { this.fnId = id; }
        //@Override public net.minecraft.resources.ResourceLocation id() { return fnId; }
        //? }
        //? if >=1.20.5 {
        @Override
        public InstantiatedFunction<CommandSourceStack> instantiate(
                CompoundTag args, CommandDispatcher<CommandSourceStack> disp
        ) {
            return null;
        }
        //? } else {
        //@Override
        //public InstantiatedFunction<CommandSourceStack> instantiate(
        //        CompoundTag args, CommandDispatcher<CommandSourceStack> disp, CommandSourceStack source
        //) {
        //    return null;
        //}
        //? }
    }

    static class StubServer extends DedicatedServer {
        Thread stubRunningThread;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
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
        Map<UUID, Entity> byUuid;
        boolean allLoaded = true;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, null, false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, null, false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public net.minecraft.server.ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public ResourceKey<Level> dimension() { return dim; }
        @Override public ServerChunkCache getChunkSource() { return chunkCache; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean hasChunk(int cx, int cz) { return allLoaded; }
        @Override public boolean isLoaded(BlockPos pos) { return allLoaded; }
        @Override public boolean hasChunksAt(BlockPos min, BlockPos max) { return allLoaded; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos); }
        @Override public Entity getEntity(UUID uuid) { return byUuid.get(uuid); }
        @Override public net.minecraft.core.RegistryAccess registryAccess() { return net.minecraft.core.RegistryAccess.EMPTY; }
    }

    private static StubLevel newStubLevel(MinecraftServer srv, ResourceKey<Level> dim) {
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        lvl.dim = dim;
        lvl.blockEntities = new HashMap<>();
        lvl.byUuid = new HashMap<>();
        lvl.allLoaded = true;
        return lvl;
    }

    static final class StubChunkCache extends ServerChunkCache {
        Map<BlockPos, BlockState> blocks;
        Map<Long, LevelChunk> chunks;
        boolean allowAutoCreate = true;

        StubChunkCache() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null, null);
            //? }
        }

        @Override
        public LevelChunk getChunkNow(int chunkX, int chunkZ) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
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
        @Override public boolean hasOnlyAir() { return true; } // Intentionally true to catch buggy hasOnlyAir() shortcuts!
        @Override public BlockState getBlockState(int lx, int ly, int lz) {
            return blocks.getOrDefault(new BlockPos(baseX + lx, baseY + ly, baseZ + lz), Blocks.AIR.defaultBlockState());
        }
    }

    static final class StubBlockEntity extends BlockEntity {
        //? if >=1.20.5 {
        DataComponentMap compMap;

        StubBlockEntity() { super(null, null, null); }
        @Override public DataComponentMap components() { return compMap; }
        //? } else {
        //StubBlockEntity() { super(null, null, null); }
        //? }
    }

    static class StubMob extends Mob {
        boolean stubNoGravity;
        boolean stubSilent;
        boolean stubNoAi;
        AtomicBoolean vanillaTeleportCalled;
        AtomicBoolean lookAtCalled;
        Entity crossDimClone;
        //? if >=1.21.2 {
        Set<net.minecraft.world.entity.Relative> lastRelatives;
        //? }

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
        //? if >=1.21.2 {
        @Override
        public Entity teleport(net.minecraft.world.level.portal.TeleportTransition transition) {
            if (vanillaTeleportCalled != null) vanillaTeleportCalled.set(true);
            this.lastRelatives = transition.relatives();
            if (crossDimClone != null) {
                setField(this, Entity.class, "removalReason", Entity.RemovalReason.CHANGED_DIMENSION);
                return crossDimClone;
            }
            return this;
        }
        //? } else {
        //@Override
        //public boolean teleportTo(ServerLevel level, double x, double y, double z,
        //                          Set<net.minecraft.world.entity.RelativeMovement> rel, float yaw, float pitch) {
        //    if (vanillaTeleportCalled != null) vanillaTeleportCalled.set(true);
        //    if (crossDimClone != null) {
        //        setField(this, Entity.class, "removalReason", Entity.RemovalReason.CHANGED_DIMENSION);
        //    }
        //    return true;
        //}
        //? }
    }

    private StubMob makeMob(ServerLevel level) {
        StubMob m = alloc(StubMob.class);
        setField(m, Entity.class, "level", level);
        setField(m, Entity.class, "type", EntityType.ZOMBIE);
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
        //? if >=1.20.5 {
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        //? } else {
        //@Override protected void defineSynchedData() {}
        //? }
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
        @Override public void mcfjit$setPosRotInterpolationDuration(int d) {}
        @Override public float mcfjit$getShadowRadius() { return 0.0f; }
        @Override public void mcfjit$setShadowRadius(float r) {}
        @Override public float mcfjit$getShadowStrength() { return 1.0f; }
        @Override public void mcfjit$setShadowStrength(float s) {}
        @Override public float mcfjit$getWidth() { return 0.0f; }
        @Override public void mcfjit$setWidth(float w) {}
        @Override public float mcfjit$getHeight() { return 0.0f; }
        @Override public void mcfjit$setHeight(float h) {}
        @Override public int mcfjit$getGlowColorOverride() { return -1; }
        @Override public void mcfjit$setGlowColorOverride(int c) {}
        @Override public Display.BillboardConstraints mcfjit$getBillboardConstraints() { return Display.BillboardConstraints.FIXED; }
        @Override public void mcfjit$setBillboardConstraints(Display.BillboardConstraints c) {}
    }

    static final class StubMacroFunction extends MacroFunction<CommandSourceStack> {
        StubMacroFunction() { super(null, null, null); }
    }

    static final class StubFunctionLibrary extends ServerFunctionLibrary {
        //? if >=1.21.11 {
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> functions;
        Map<net.minecraft.resources.Identifier, List<CommandFunction<CommandSourceStack>>> tags;
        StubFunctionLibrary() { super(null, null); }
        @Override public Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> getFunctions() { return functions; }
        @Override public Optional<CommandFunction<CommandSourceStack>> getFunction(net.minecraft.resources.Identifier id) { return Optional.ofNullable(functions.get(id)); }
        @Override public List<CommandFunction<CommandSourceStack>> getTag(net.minecraft.resources.Identifier id) { return tags.getOrDefault(id, List.of()); }
        //? } else {
        //Map<net.minecraft.resources.ResourceLocation, CommandFunction<CommandSourceStack>> functions;
        //Map<net.minecraft.resources.ResourceLocation, List<CommandFunction<CommandSourceStack>>> tags;
        //StubFunctionLibrary() { super(0, null); }
        //@Override public Map<net.minecraft.resources.ResourceLocation, CommandFunction<CommandSourceStack>> getFunctions() { return functions; }
        //@Override public Optional<CommandFunction<CommandSourceStack>> getFunction(net.minecraft.resources.ResourceLocation id) { return Optional.ofNullable(functions.get(id)); }
        //@Override public List<CommandFunction<CommandSourceStack>> getTag(net.minecraft.resources.ResourceLocation id) { return tags.getOrDefault(id, List.of()); }
        //? }
    }

    static final class StubFailingMacroFn implements CommandFunction<CommandSourceStack> {
        //? if >=1.21.11 {
        net.minecraft.resources.Identifier fnId;
        @Override public net.minecraft.resources.Identifier id() { return fnId; }
        //? } else {
        //net.minecraft.resources.ResourceLocation fnId;
        //@Override public net.minecraft.resources.ResourceLocation id() { return fnId; }
        //? }
        //? if >=1.20.5 {
        @Override
        public InstantiatedFunction<CommandSourceStack> instantiate(
                CompoundTag args, CommandDispatcher<CommandSourceStack> disp
        ) throws FunctionInstantiationException {
            throw new FunctionInstantiationException(Component.literal("missing arg x"));
        }
        //? } else {
        //@Override
        //public InstantiatedFunction<CommandSourceStack> instantiate(
        //        CompoundTag args, CommandDispatcher<CommandSourceStack> disp, CommandSourceStack source
        //) throws FunctionInstantiationException {
        //    throw new FunctionInstantiationException(Component.literal("missing arg x"));
        //}
        //? }
    }

    static final class StubCss extends CommandSourceStack {
        AtomicReference<Component> failureRef;

        StubCss() {
            //? if >=1.21.11 {
            super(null, Vec3.ZERO, Vec2.ZERO, null, null, "", Component.empty(), null, null);
            //? } else {
            //super(null, Vec3.ZERO, Vec2.ZERO, null, 0, "", Component.empty(), null, null);
            //? }
        }

        @Override public boolean isSilent() { return false; }
        @Override public void sendFailure(Component message) { failureRef.set(message); }
    }
}
