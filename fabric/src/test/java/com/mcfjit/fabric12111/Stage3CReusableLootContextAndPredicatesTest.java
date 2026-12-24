package com.mcfjit.fabric12111;

import com.google.common.collect.ImmutableList;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
//? if >=1.20.5 {
import net.minecraft.server.ReloadableServerRegistries;
//? } else {
//import net.minecraft.world.level.storage.loot.LootDataManager;
//? }
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemConditionType;
import net.minecraft.world.level.storage.loot.predicates.LootItemConditions;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Stage 3C integration test suite for {@code :fabric} (MC 1.21.1–1.21.11):
 * <ol>
 *   <li>{@link ReusableCommandLootContext}: 0-allocation {@link LootContext}/{@link Vec3} reuse,
 *       immutable {@link Vec3} allocation on coordinate change, optional {@code THIS_ENTITY} presence
 *       and post-call clearing, cross-dimension &amp; reload invalidation, depth-pooled reentrancy
 *       (0..7 + 8+ fresh fallback), Vanilla cycle detection, exception invalidation, and
 *       {@link JitExecState#scrub()}/{@link JitExecState#releaseAll()} zero-retention invariant.</li>
 *   <li>Bucket-A lightweight native predicates ({@code team}, {@code fluid}, {@code stepping_on},
 *       {@code periodic_tick}, empty {@code vehicle}/{@code passenger}/{@code targeted_entity})
 *       compiled via {@link JsonPredicateLowerer} + {@link PredicateBytecodeCompiler} with exact
 *       Vanilla {@link LootItemCondition} parity, plus residual {@code vehicle} riding
 *       {@link ReusableCommandLootContext}.</li>
 *   <li>Dynamic {@code $execute positioned $(pos) run <native IR>} and
 *       {@code $execute rotated $(rot) run <native IR>} lifting to {@code fullyNative == true}
 *       with bytecode verification and exact {@link MutableCssView}-backed
 *       {@code evalParsedPos}/{@code evalParsedRot} parity (including local coordinates + {@code EYES}
 *       anchor application + reset to {@code FEET}).</li>
 * </ol>
 */
class Stage3CReusableLootContextAndPredicatesTest {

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
        ServerRuntimeCaches.clearHeadlessCaches();
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> cls, String name, Object val) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    //? if >=1.21.2 {
    private static final class StubReloadableHolder extends ReloadableServerRegistries.Holder {
        private final HolderLookup.Provider lookup;

        StubReloadableHolder(HolderLookup.Provider lookup) {
            super(null);
            this.lookup = lookup;
        }

        @Override
        public HolderLookup.Provider lookup() {
            return lookup;
        }
    }
    //? } else if >=1.20.5 {
    //private static final class StubReloadableHolder extends ReloadableServerRegistries.Holder {
    //    private final HolderLookup.Provider lookup;
    //
    //    StubReloadableHolder(HolderLookup.Provider lookup) {
    //        super(null);
    //        this.lookup = lookup;
    //    }
    //
    //    @Override
    //    public HolderGetter.Provider lookup() {
    //        return lookup.asGetterLookup();
    //    }
    //}
    //? }

    private static final class StubServer extends DedicatedServer {
        //? if >=1.20.5 {
        ReloadableServerRegistries.Holder reloadHolder;
        //? } else {
        //LootDataManager lootData;
        //? }

        StubServer() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        //? if >=1.20.5 {
        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadHolder;
        }
        //? } else {
        //@Override
        //public LootDataManager getLootData() {
        //    return lootData;
        //}
        //? }
    }

    private static final class StubServerLevel extends ServerLevel {
        MinecraftServer stubServer;
        ResourceKey<Level> dimKey;
        RandomSource rng;
        Map<Long, BlockState> blocks;
        Map<Long, FluidState> fluids;
        Set<Long> unloadedChunks;

        StubServerLevel() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ResourceKey<Level> dimension() { return dimKey != null ? dimKey : Level.OVERWORLD; }
        @Override public RandomSource getRandom() { return rng; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }

        @Override
        public boolean isLoaded(BlockPos pos) {
            long ck = (((long) (pos.getX() >> 4)) << 32) | ((pos.getZ() >> 4) & 0xFFFFFFFFL);
            return !unloadedChunks.contains(ck);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos.asLong(), Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            FluidState explicit = fluids.get(pos.asLong());
            if (explicit != null) return explicit;
            return getBlockState(pos).getFluidState();
        }
    }

    private static final class StubMob extends Mob {
        PlayerTeam stubTeam;
        boolean stubOnGround;
        BlockPos stubOnPos;
        Entity stubVehicle;
        LivingEntity stubTarget;

        StubMob() {
            super(null, null);
        }

        @Override public PlayerTeam getTeam() { return stubTeam; }
        @Override public boolean onGround() { return stubOnGround; }
        @Override public BlockPos getOnPos() { return stubOnPos != null ? stubOnPos : BlockPos.containing(getX(), getY() - 0.2, getZ()); }
        @Override public Entity getVehicle() { return stubVehicle; }
        @Override public LivingEntity getTarget() { return stubTarget; }
    }

    private StubServer newStubServer() {
        StubServer srv = alloc(StubServer.class);
        //? if >=1.20.5 {
        srv.reloadHolder = new StubReloadableHolder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        //? } else {
        //srv.lootData = new LootDataManager();
        //? }
        serversToClean.add(srv);
        return srv;
    }

    private static StubServerLevel newStubLevel(MinecraftServer srv, ResourceKey<Level> dim) {
        StubServerLevel lvl = alloc(StubServerLevel.class);
        lvl.stubServer = srv;
        lvl.dimKey = dim;
        lvl.rng = RandomSource.create(1234L);
        lvl.blocks = new HashMap<>();
        lvl.fluids = new HashMap<>();
        lvl.unloadedChunks = new HashSet<>();
        return lvl;
    }

    private static StubMob newStubMob(ServerLevel lvl, double x, double y, double z) {
        StubMob m = alloc(StubMob.class);
        setField(m, Entity.class, "level", lvl);
        setField(m, Entity.class, "position", new Vec3(x, y, z));
        setField(m, Entity.class, "passengers", ImmutableList.of());
        setField(m, Entity.class, "eyeHeight", 1.62f);
        m.stubOnGround = true;
        return m;
    }

    private static void setPassengers(Entity ent, Entity... passengers) {
        setField(ent, Entity.class, "passengers", ImmutableList.copyOf(passengers));
    }

    private static LootItemCondition customCondition(Predicate<LootContext> fn) {
        return new LootItemCondition() {
            @Override
            public LootItemConditionType getType() {
                return LootItemConditions.WEATHER_CHECK;
            }

            @Override
            public boolean test(LootContext ctx) {
                return fn.test(ctx);
            }
        };
    }

    private static boolean ctxHasThisEntity(LootContext ctx) {
        //? if >=1.21.2 {
        return ctx.hasParameter(LootContextParams.THIS_ENTITY);
        //? } else {
        //return ctx.hasParam(LootContextParams.THIS_ENTITY);
        //? }
    }

    private static Entity ctxGetThisEntity(LootContext ctx) {
        //? if >=1.21.2 {
        return ctx.getOptionalParameter(LootContextParams.THIS_ENTITY);
        //? } else {
        //return ctx.getParamOrNull(LootContextParams.THIS_ENTITY);
        //? }
    }

    private static Vec3 ctxGetOrigin(LootContext ctx) {
        //? if >=1.21.2 {
        return ctx.getParameter(LootContextParams.ORIGIN);
        //? } else {
        //return ctx.getParam(LootContextParams.ORIGIN);
        //? }
    }

    private static <S> SpineStageExtractor.ExtractedSpine<S> extractSampleSpine(
            BrigadierIncrementalMacroEngine<S> engine,
            String templateBody,
            Map<String, String> sampleValues,
            S sampleSource
    ) {
        StringTemplateParser.ParsedTemplate tpl = StringTemplateParser.parse(templateBody);
        TemplateEditBuilder.ExpansionResult exp = TemplateEditBuilder.expandInitial(tpl, sampleValues);
        assertNotNull(exp, "Sample expansion failed for: " + templateBody);
        ProjectedCommandGrammar<S> pg = engine.projectedGrammar();
        Object permKey = engine.unpacker().permissionCacheKey(sampleSource);
        CommandTrackedInput<S> input = new CommandTrackedInput<>(
                exp.expandedText(), sampleSource, permKey, engine.maxRedirectDepth());
        IncrementalParseState<CommandTrackedInput<S>> state = new IncrementalParseState<>(input, true);
        ParsedChainResult<S> parsed = pg.grammar().parse(state);
        assertNotNull(parsed, "Sample parse failed for: " + exp.expandedText());
        SpineIr.SpinePlan plan = SpineIrBuilder.build(
                pg.grammar(), state.trace(), state.memoTable(), exp, engine.config().maxSpineNodes());
        assertNotNull(plan, "SpineIrBuilder returned null for: " + templateBody);
        return SpineStageExtractor.extract(plan, tpl, exp, engine.unpacker(), sampleSource, 0);
    }

    // =========================================================================
    // 1. Deliverable 3C.1: ReusableCommandLootContext
    // =========================================================================

    @Test
    void reusableLootContextReusesZeroAllocAndPreservesVec3Immutability() {
        StubServer srv = newStubServer();
        StubServerLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        StubMob e1 = newStubMob(lvl, 1, 64, 1);
        StubMob e2 = newStubMob(lvl, 2, 64, 2);

        JitExecState st = new JitExecState();
        AtomicReference<LootContext> seenCtx = new AtomicReference<>();
        AtomicReference<Vec3> seenOrigin = new AtomicReference<>();
        AtomicReference<Entity> seenEntity = new AtomicReference<>();

        LootItemCondition probe = customCondition(ctx -> {
            seenCtx.set(ctx);
            seenOrigin.set(ctxGetOrigin(ctx));
            seenEntity.set(ctxGetThisEntity(ctx));
            return ctxHasThisEntity(ctx);
        });

        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, lvl, e1, 10.0, 64.0, 20.0, probe, false));
        LootContext firstCtx = seenCtx.get();
        Vec3 firstOrigin = seenOrigin.get();
        assertSame(e1, seenEntity.get());
        assertEquals(new Vec3(10.0, 64.0, 20.0), firstOrigin);

        for (int i = 0; i < 10; i++) {
            Entity cur = (i % 2 == 0) ? e2 : e1;
            assertTrue(PredicateRuntimeBridge.evalLootCondition(st, lvl, cur, 10.0, 64.0, 20.0, probe, false));
            assertSame(firstCtx, seenCtx.get(), "LootContext MUST be reused with 0 allocation on steady-state hit");
            assertSame(firstOrigin, seenOrigin.get(), "Cached Vec3 MUST be reused when coords are unchanged");
            assertSame(cur, seenEntity.get());
        }
        ReusableCommandLootContext pool = (ReusableCommandLootContext) st.reusableLootCtxPool;
        assertEquals(1L, pool.totalContextBuilds());
        assertEquals(10L, pool.totalContextHits());

        assertFalse(PredicateRuntimeBridge.evalLootCondition(st, lvl, null, 10.0, 64.0, 20.0, probe, false));
        assertNull(seenEntity.get());
        assertSame(firstCtx, seenCtx.get());

        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, lvl, e1, 99.5, 70.0, -5.25, probe, false));
        Vec3 secondOrigin = seenOrigin.get();
        assertSame(firstCtx, seenCtx.get(), "Coord change MUST still reuse the same LootContext");
        assertNotSame(firstOrigin, secondOrigin, "Coord change MUST allocate a fresh immutable Vec3");
        assertEquals(new Vec3(10.0, 64.0, 20.0), firstOrigin, "Prior Vec3 MUST NEVER be mutated!");
        assertEquals(new Vec3(99.5, 70.0, -5.25), secondOrigin);
        assertEquals(1L, pool.totalContextBuilds());

        st.scrub();
        assertFalse(pool.hasAnyRetainedRefs(), "scrub() MUST clear all retained refs");
        assertNotNull(st.reusableLootCtxPool);
        st.releaseAll();
        assertNull(st.reusableLootCtxPool, "releaseAll() MUST drop reusableLootCtxPool");
    }

    @Test
    void reusableLootContextHandlesCrossDimensionReloadReentrancyCyclesAndExceptions() {
        StubServer srv = newStubServer();
        StubServerLevel overworld = newStubLevel(srv, Level.OVERWORLD);
        StubServerLevel nether = newStubLevel(srv, Level.NETHER);
        StubMob mob = newStubMob(overworld, 0, 64, 0);
        JitExecState st = new JitExecState();

        AtomicReference<ServerLevel> seenLevel = new AtomicReference<>();
        AtomicReference<LootContext> seenCtx = new AtomicReference<>();
        LootItemCondition levelProbe = customCondition(ctx -> {
            seenLevel.set(ctx.getLevel());
            seenCtx.set(ctx);
            return true;
        });

        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 1, 2, 3, levelProbe, false));
        LootContext owCtx = seenCtx.get();
        assertSame(overworld, seenLevel.get());

        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, nether, mob, 1, 2, 3, levelProbe, false));
        LootContext netherCtx = seenCtx.get();
        assertSame(nether, seenLevel.get());
        assertNotSame(owCtx, netherCtx, "Dimension switch MUST rebuild LootContext");

        //? if >=1.20.5 {
        srv.reloadHolder = new StubReloadableHolder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        //? } else {
        //srv.lootData = new LootDataManager();
        //? }
        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, nether, mob, 1, 2, 3, levelProbe, false));
        assertNotSame(netherCtx, seenCtx.get(), "/reload lookup swap MUST rebuild LootContext");

        AtomicInteger maxDepthReached = new AtomicInteger();
        LootItemCondition[] recursiveHolder = new LootItemCondition[1];
        AtomicInteger remDepth = new AtomicInteger(10);
        recursiveHolder[0] = customCondition(ctx -> {
            int rem = remDepth.get();
            Vec3 beforeOrigin = ctxGetOrigin(ctx);
            Entity beforeEnt = ctxGetThisEntity(ctx);
            ServerLevel beforeLvl = ctx.getLevel();
            maxDepthReached.set(Math.max(maxDepthReached.get(), 11 - rem));
            if (rem > 1) {
                remDepth.decrementAndGet();
                StubMob nestedMob = newStubMob(overworld, rem, 64, rem);
                ServerLevel nextLvl = (rem % 2 == 0) ? overworld : nether;
                boolean inner = PredicateRuntimeBridge.evalLootCondition(
                        st, nextLvl, nestedMob, rem * 10.0, 64.0, rem * -10.0, recursiveHolder[0], true);
                assertTrue(inner);
                assertEquals(beforeOrigin, ctxGetOrigin(ctx), "Outer frame origin corrupted by reentrant call!");
                assertSame(beforeEnt, ctxGetThisEntity(ctx), "Outer frame entity corrupted by reentrant call!");
                assertSame(beforeLvl, ctx.getLevel(), "Outer frame level corrupted by reentrant call!");
            }
            return true;
        });
        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 0.0, 64.0, 0.0, recursiveHolder[0], true));
        assertEquals(10, maxDepthReached.get());
        ReusableCommandLootContext pool = (ReusableCommandLootContext) st.reusableLootCtxPool;
        assertEquals(0, pool.currentDepth());
        assertEquals(2L, pool.freshFallbacks(), "Depths 8 and 9 must hit fresh fallback cleanly");

        LootItemCondition[] cyclicHolder = new LootItemCondition[1];
        cyclicHolder[0] = customCondition(ctx -> {
            LootContext.VisitedEntry<?> selfEntry = LootContext.createVisitedEntry(cyclicHolder[0]);
            return ctx.pushVisitedElement(selfEntry);
        });
        assertFalse(PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 0, 64, 0, cyclicHolder[0], true));
        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 0, 64, 0, levelProbe, true));

        LootContext beforeThrow = pool.cachedContextAt(0);
        assertNotNull(beforeThrow);
        LootItemCondition throwingCond = customCondition(ctx -> {
            throw new IllegalStateException("boom");
        });
        assertThrows(IllegalStateException.class,
                () -> PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 0, 64, 0, throwingCond, true));
        assertEquals(0, pool.currentDepth());
        assertNull(pool.cachedContextAt(0), "Exception MUST invalidate cached LootContext");
        assertTrue(PredicateRuntimeBridge.evalLootCondition(st, overworld, mob, 0, 64, 0, levelProbe, true));
        assertNotSame(beforeThrow, pool.cachedContextAt(0));
    }

    // =========================================================================
    // 2. Deliverable 3C.2: Bucket-A Native Predicates Exact Vanilla Parity
    // =========================================================================

    @Test
    void bucketANativePredicatesMatchVanillaExactParityAndResidualsRideReusablePool() throws Throwable {
        StubServer srv = newStubServer();
        StubServerLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        Scoreboard sb = new Scoreboard();
        PlayerTeam redTeam = sb.addPlayerTeam("red");
        PlayerTeam blueTeam = sb.addPlayerTeam("blue");

        BlockPos below = new BlockPos(5, 63, 5);
        lvl.blocks.put(below.asLong(), Blocks.WATER.defaultBlockState());
        lvl.fluids.put(below.asLong(), Fluids.WATER.getSource(false));
        lvl.unloadedChunks.add((((long) 20) << 32) | (20 & 0xFFFFFFFFL));

        StubMob horse = newStubMob(lvl, 5.5, 64.0, 5.5);
        StubMob rider = newStubMob(lvl, 5.5, 64.0, 5.5);
        StubMob enemy = newStubMob(lvl, 12.0, 64.0, 12.0);

        StubMob subject = newStubMob(lvl, 5.5, 64.0, 5.5);
        subject.stubTeam = redTeam;
        subject.stubOnGround = true;
        subject.stubOnPos = below;
        subject.tickCount = 20;
        subject.stubVehicle = horse;
        setPassengers(subject, rider);
        subject.stubTarget = enemy;

        //? if >=1.20.5 {
        String bucketAJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "team": "red",
                    "periodic_tick": 10,
                    "vehicle": {},
                    "passenger": {},
                    "targeted_entity": {},
                    "stepping_on": {
                      "fluid": {
                        "fluids": "minecraft:water",
                        "state": { "falling": "false" }
                      }
                    }
                  }
                }
                """;
        int expectedLeafCount = 6;
        //? } else {
        //String bucketAJson = """
        //        {
        //          "condition": "minecraft:entity_properties",
        //          "entity": "this",
        //          "predicate": {
        //            "team": "red",
        //            "vehicle": {},
        //            "passenger": {},
        //            "targeted_entity": {},
        //            "stepping_on": {
        //              "fluid": {
        //                "fluid": "minecraft:water",
        //                "state": { "falling": "false" }
        //              }
        //            }
        //          }
        //        }
        //        """;
        //int expectedLeafCount = 5;
        //? }
        RegistryOps<JsonElement> regOps = RegistryOps.create(JsonOps.INSTANCE, lvl.registryAccess());
        JsonElement jsonEl = JsonParser.parseString(bucketAJson);
        LootItemCondition vanillaCond = PredicateRuntimeBridge.conditionCodec().parse(regOps, jsonEl).result().orElseThrow();

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(regOps);
        JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                null, Map.of(), PredicateSpecs.ContextMode.COMMAND, unpacker::decodeResidualPredicate);
        PredicateSpecs.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(jsonEl, vanillaCond, null, opts);
        assertTrue(lr.fullyNative(), "All Bucket-A predicates MUST lower 100% natively! Expr: " + lr.expr());
        assertEquals(expectedLeafCount, lr.nativeLeafCount());

        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);
        ServerRuntimeCaches caches = new ServerRuntimeCaches();
        HiddenClassLoader.LoadedClass loaded = compiler.compileAndLoad(
                "stage3c_bucket_a_mc", lr.expr(), null,
                entry -> PredicateRuntimeBridge.linkPredicateConstPoolEntry(caches, entry));
        MethodHandle jitPred = loaded.entryHandle().asType(PredicateRuntimeBridge.EXACT_PREDICATE_TYPE);

        JitExecState st = new JitExecState();
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, true);

        subject.stubTeam = blueTeam;
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        subject.stubTeam = redTeam;

        //? if >=1.20.5 {
        subject.tickCount = 23;
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        subject.tickCount = 20;
        //? }

        subject.stubVehicle = null;
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        subject.stubVehicle = horse;

        setPassengers(subject);
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        setPassengers(subject, rider);

        subject.stubTarget = null;
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        subject.stubTarget = enemy;

        subject.stubOnGround = false;
        //? if >=1.21.5 {
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        //? } else {
        //assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, true);
        //? }
        subject.stubOnGround = true;

        subject.stubOnPos = new BlockPos(325, 63, 325);
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        subject.stubOnPos = below;

        // Flip fluid state property (falling=true) and fluid type (lava) -> must match Vanilla false
        lvl.fluids.put(below.asLong(), Fluids.WATER.getSource(true));
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        lvl.fluids.put(below.asLong(), Fluids.LAVA.getSource(false));
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, false);
        lvl.fluids.put(below.asLong(), Fluids.WATER.getSource(false));
        assertVanillaParity(vanillaCond, jitPred, st, lvl, subject, 0, 64, 0, true);

        // Mixed predicate with non-empty vehicle residual -> native team + residual riding ReusableCommandLootContext!
        String mixedJson = """
                {
                  "condition": "minecraft:entity_properties",
                  "entity": "this",
                  "predicate": {
                    "team": "red",
                    "vehicle": { "team": "blue" }
                  }
                }
                """;
        JsonElement mixedEl = JsonParser.parseString(mixedJson);
        LootItemCondition mixedVanilla = PredicateRuntimeBridge.conditionCodec().parse(regOps, mixedEl).result().orElseThrow();
        PredicateSpecs.LowerResult mixedLr = JsonPredicateLowerer.DEFAULT.lower(mixedEl, mixedVanilla, null, opts);
        assertFalse(mixedLr.fullyNative());
        assertEquals(1, mixedLr.nativeLeafCount());
        assertEquals(1, mixedLr.fallbackLeafCount());

        HiddenClassLoader.LoadedClass mixedLoaded = compiler.compileAndLoad(
                "stage3c_mixed_residual", mixedLr.expr(), null,
                entry -> PredicateRuntimeBridge.linkPredicateConstPoolEntry(caches, entry));
        MethodHandle mixedJit = mixedLoaded.entryHandle().asType(PredicateRuntimeBridge.EXACT_PREDICATE_TYPE);

        horse.stubTeam = blueTeam;
        JitExecState mixedState = new JitExecState();
        for (int i = 0; i < 6; i++) {
            assertVanillaParity(mixedVanilla, mixedJit, mixedState, lvl, subject, 5.5, 64.0, 5.5, true);
        }
        ReusableCommandLootContext pool = assertInstanceOf(ReusableCommandLootContext.class, mixedState.reusableLootCtxPool);
        assertEquals(1L, pool.totalContextBuilds(), "Residual predicate leaf MUST reuse ReusableCommandLootContext!");
        assertEquals(5L, pool.totalContextHits());
    }

    private static void assertVanillaParity(
            LootItemCondition vanillaCond,
            MethodHandle jitPred,
            JitExecState st,
            ServerLevel lvl,
            Entity exec,
            double x, double y, double z,
            boolean expected
    ) throws Throwable {
        LootParams params = new LootParams.Builder(lvl)
                .withParameter(LootContextParams.ORIGIN, new Vec3(x, y, z))
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                .create(LootContextParamSets.COMMAND);
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        boolean vanillaRes = vanillaCond.test(ctx);
        boolean jitRes = (boolean) jitPred.invokeExact(st, lvl, exec, x, y, z);
        assertEquals(expected, vanillaRes, "Vanilla oracle result mismatch");
        assertEquals(vanillaRes, jitRes, "JIT predicate MUST match Vanilla 100%");
    }

    // =========================================================================
    // 3. Deliverable 3C.3: Dynamic `execute positioned $(pos)` / `rotated $(rot)`
    // =========================================================================

    @Test
    void dynamicExecutePositionedAndRotatedLiftNativelyAndEvaluateZeroAllocViaMutableCssView() throws Exception {
        StubServer srv = newStubServer();
        StubServerLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        StubMob exec = newStubMob(lvl, 10.0, 64.0, 20.0);

        CommandDispatcher<CommandSourceStack> d = new CommandDispatcher<>();
        d.register(Commands.literal("scoreboard")
                .then(Commands.literal("players")
                        .then(Commands.literal("add")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(c -> 1)))))));
        LiteralCommandNode<CommandSourceStack> execRoot = d.register(Commands.literal("execute"));
        d.register(Commands.literal("execute")
                .then(Commands.literal("run").redirect(d.getRoot()))
                .then(Commands.literal("anchored")
                        .then(Commands.argument("anchor", EntityAnchorArgument.anchor())
                                .redirect(execRoot, c -> c.getSource())))
                .then(Commands.literal("positioned")
                        .then(Commands.argument("pos", Vec3Argument.vec3())
                                .redirect(execRoot, c -> c.getSource())))
                .then(Commands.literal("rotated")
                        .then(Commands.argument("rot", RotationArgument.rotation())
                                .redirect(execRoot, c -> c.getSource()))));

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                d, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.PRODUCTION);
        CommandSourceStack compileSrc = new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, lvl,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.OWNER,
                //? } else {
                //4,
                //? }
                "Server", Component.literal("Server"), srv, null);

        BrigadierToIrLifter lifter = new BrigadierToIrLifter();
        McfBytecodeCompiler fnCompiler = new McfBytecodeCompiler(ServerJitManager.ABI);

        String posTpl = "execute anchored eyes positioned $(pos) run scoreboard players add @s hits 1";
        for (String samplePos : List.of("10 64 10", "~1 ~2 ~3", "^ ^ ^5")) {
            SpineStageExtractor.ExtractedSpine<CommandSourceStack> spine =
                    extractSampleSpine(engine, posTpl, Map.of("pos", samplePos), compileSrc);
            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.parse("stage3c:dyn_pos"), spine, 1, unpacker,
                    BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "Must lift $execute positioned $(pos) for samplePos=" + samplePos);
            assertTrue(lifted.fullyNative(),
                    "Dynamic execute positioned $(pos) MUST stay fullyNative=true for " + samplePos);
            assertTrue(lifted.irFunction().body().toString().contains("ctx.eval_parsed_pos"));
            IrPack pack = IrPack.builder().addFunction(lifted.irFunction()).build();
            EffectAnalyzer ea = new EffectAnalyzer(pack);
            var art = fnCompiler.compileFunction(lifted.irFunction(), pack, new SemanticToCfgLowerer(),
                    ea, new ContextLivenessAnalysis(pack, ea), null);
            assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()));
        }

        String rotTpl = "execute rotated $(rot) run scoreboard players add @s hits 1";
        for (String sampleRot : List.of("90 45", "~90 ~-15")) {
            SpineStageExtractor.ExtractedSpine<CommandSourceStack> spine =
                    extractSampleSpine(engine, rotTpl, Map.of("rot", sampleRot), compileSrc);
            BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                    ResourceId.parse("stage3c:dyn_rot"), spine, 1, unpacker,
                    BrigadierToIrLifter.LiftOptions.DEFAULT);
            assertNotNull(lifted, "Must lift $execute rotated $(rot) for sampleRot=" + sampleRot);
            assertTrue(lifted.fullyNative(),
                    "Dynamic execute rotated $(rot) MUST stay fullyNative=true for " + sampleRot);
            assertTrue(lifted.irFunction().body().toString().contains("ctx.eval_parsed_rot"));
            IrPack pack = IrPack.builder().addFunction(lifted.irFunction()).build();
            EffectAnalyzer ea = new EffectAnalyzer(pack);
            var art = fnCompiler.compileFunction(lifted.irFunction(), pack, new SemanticToCfgLowerer(),
                    ea, new ContextLivenessAnalysis(pack, ea), null);
            assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()));
        }

        // Direct runtime bridge parity: WorldCoordinates takes zero-MutableCssView fast path,
        // while LocalCoordinates borrows & reuses state.mutableCssView (scrubbed on st.scrub())!
        JitExecState st = new JitExecState();
        Coordinates absCoords = Vec3Argument.vec3().parse(new StringReader("10 64 10"));
        Coordinates relCoords = Vec3Argument.vec3().parse(new StringReader("~1 ~2 ~3"));
        Coordinates locCoords = Vec3Argument.vec3().parse(new StringReader("^ ^ ^5"));
        Coordinates absRot = RotationArgument.rotation().parse(new StringReader("180 30"));
        Coordinates relRot = RotationArgument.rotation().parse(new StringReader("~90 ~-15"));

        Object vAbs = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 1.0, 2.0, 3.0, 0f, 0f, 0, absCoords);
        assertEquals(10.5, CommandDispatchRuntimeOps.vec3X(vAbs), 1e-6);
        assertEquals(64.0, CommandDispatchRuntimeOps.vec3Y(vAbs), 1e-6);
        assertEquals(10.5, CommandDispatchRuntimeOps.vec3Z(vAbs), 1e-6);
        assertNull(st.mutableCssView, "WorldCoordinates fast path MUST NOT touch/allocate state.mutableCssView!");

        Object vRel = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 1.0, 2.0, 3.0, 0f, 0f, 0, relCoords);
        assertNull(st.mutableCssView, "Relative WorldCoordinates fast path MUST NOT touch/allocate state.mutableCssView!");
        assertEquals(2.0, CommandDispatchRuntimeOps.vec3X(vRel), 1e-6);
        assertEquals(4.0, CommandDispatchRuntimeOps.vec3Y(vRel), 1e-6);
        assertEquals(6.0, CommandDispatchRuntimeOps.vec3Z(vRel), 1e-6);

        Object vLocEyes = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 10.0, 64.0, 20.0, 0.0f, 0.0f, 1, locCoords);
        Object reusedView = st.mutableCssView;
        assertInstanceOf(MutableCssView.class, reusedView, "LocalCoordinates MUST borrow state.mutableCssView!");
        assertEquals(10.0, CommandDispatchRuntimeOps.vec3X(vLocEyes), 1e-6);
        assertEquals(65.62, CommandDispatchRuntimeOps.vec3Y(vLocEyes), 1e-5, "EYES anchor MUST add entity eyeHeight (+1.62)");
        assertEquals(25.0, CommandDispatchRuntimeOps.vec3Z(vLocEyes), 1e-6);

        Object vLocFeet = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 10.0, 64.0, 20.0, 0.0f, 0.0f, 0, locCoords);
        assertSame(reusedView, st.mutableCssView, "Subsequent LocalCoordinates calls MUST reuse the same MutableCssView");
        assertEquals(64.0, CommandDispatchRuntimeOps.vec3Y(vLocFeet), 1e-6, "FEET anchor MUST NOT add eyeHeight");

        Object rAbs = CommandDispatchRuntimeOps.evalParsedRot(st, lvl, 45.0f, 20.0f, absRot);
        assertSame(reusedView, st.mutableCssView);
        assertEquals(180.0f, CommandDispatchRuntimeOps.rotYaw(rAbs), 1e-5f);
        assertEquals(30.0f, CommandDispatchRuntimeOps.rotPitch(rAbs), 1e-5f);

        Object rRel = CommandDispatchRuntimeOps.evalParsedRot(st, lvl, 45.0f, 20.0f, relRot);
        assertSame(reusedView, st.mutableCssView);
        assertEquals(135.0f, CommandDispatchRuntimeOps.rotYaw(rRel), 1e-5f);
        assertEquals(5.0f, CommandDispatchRuntimeOps.rotPitch(rRel), 1e-5f);

        st.scrub();
        MutableCssView mv = (MutableCssView) reusedView;
        assertNull(mv.getLevel());
        assertNull(mv.getEntity());
    }
}
