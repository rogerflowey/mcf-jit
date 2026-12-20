package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.clock.WorldClocks;
import net.minecraft.world.level.Level;
//? if >=26.3 {
import net.minecraft.world.level.storage.loot.IntRangePredicate;
//? } else {
//import net.minecraft.world.level.storage.loot.IntRange;
//? }
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies ADR-8 {@link PredicateFastPathSpi} wiring, {@link McfJitPredicateFastPathProvider}
 * Gson-native {@link JsonPredicateLowerer} lowering, mixed partial-native compilation with
 * {@link LootContext} passthrough + RNG safety, per-server cache isolation, and
 * {@link PredicateRuntimeBridge} selector predicate parsing across MC 26.1.2 / 26.3 / 26.4.1.
 */
class PredicateFastPathIntegrationTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void bootstrapMinecraftRegistries() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        ServerJitManager.shutdown(null);
        Mc12111RuntimeOps.clearCaches();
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

    private static final class WeatherStubLevel extends ServerLevel {
        boolean raining;
        boolean thundering;
        MinecraftServer stubServer;

        WeatherStubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public boolean isRaining() { return raining; }
        @Override public boolean isThundering() { return thundering; }
        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static LootContext makeStubLootContext(ServerLevel level, boolean hasLastDamagePlayer) {
        LootParams.Builder b = new LootParams.Builder(level);
        if (hasLastDamagePlayer) {
            b.withOptionalParameter(LootContextParams.LAST_DAMAGE_PLAYER, alloc(net.minecraft.server.level.ServerPlayer.class));
        }
        net.minecraft.util.context.ContextKeySet keySet = new net.minecraft.util.context.ContextKeySet.Builder()
                .optional(LootContextParams.LAST_DAMAGE_PLAYER)
                .build();
        LootParams params = b.create(keySet);
        LootContext ctx = alloc(LootContext.class);
        setField(ctx, LootContext.class, "params", params);
        return ctx;
    }

    @Test
    void providerRegistersUnregistersAndClearsOnReload() {
        McfJitPredicateFastPathProvider provider = new McfJitPredicateFastPathProvider();
        provider.setHotThreshold(4);

        PredicateFastPathSpi.register(provider);
        try {
            assertTrue(PredicateFastPathSpi.hasEvaluators());
            assertNull(PredicateFastPathSpi.tryEvaluate(null, null));
            assertEquals(0, provider.cacheSize());

            long clearsBefore = provider.reloadClearCount();
            provider.clearCaches();
            assertEquals(clearsBefore + 1, provider.reloadClearCount());
            assertEquals(0, provider.cacheSize());
        } finally {
            PredicateFastPathSpi.unregister(provider);
        }

        // Stateless SPI_DISPATCHER safely returns null for null args without touching any global state
        assertNull(McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(null, null));
        MinecraftServer srv = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        long clearsBefore = mgr.predicateFastPathProvider().reloadClearCount();
        mgr.onReload(null);
        assertEquals(clearsBefore + 1, mgr.predicateFastPathProvider().reloadClearCount());
        assertEquals(0, mgr.caches().selectorPredicates.size());
        ServerJitManager.shutdown(srv);
    }

    @Test
    void encodesRealMc26ConditionsLowersViaJsonPredicateLowererAndCompilesCleanly() {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);

        // 1. Supported deterministic composite condition (WeatherCheck + Inverted WeatherCheck)
        LootItemCondition weatherRain = new WeatherCheck(Optional.of(true), Optional.of(false));
        LootItemCondition weatherThunder = new WeatherCheck(Optional.empty(), Optional.of(true));
        LootItemCondition composite = AllOfCondition.allOf(
                () -> weatherRain,
                () -> InvertedLootItemCondition.invert(() -> weatherThunder).build()
        ).build();

        JsonElement encoded = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(composite, JsonOps.INSTANCE);
        assertNotNull(encoded, "DIRECT_CODEC must encode WeatherCheck+Inverted composite to Gson JsonElement");

        JsonPredicateLowerer.Options lootOpts = new JsonPredicateLowerer.Options(
                null, Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT,
                el -> McfJitPredicateFastPathProvider.decodeConditionFromJsonElement(el, JsonOps.INSTANCE));

        PredicateLowerer.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(encoded, composite, null, lootOpts);
        assertTrue(lr.fullyNative(), "Expected WeatherCheck+Inverted composite to lower 100% natively");
        assertFalse(lr.usesRng());
        assertFalse(lr.usesNonThisEntity());

        // Verify MC 26.x TimeCheck with minecraft:overworld clock lowers natively while non-overworld falls back
        PredicateLowerer.LowerResult tcOw = JsonPredicateLowerer.DEFAULT.lowerJsonString(
                "{\"condition\":\"minecraft:time_check\",\"clock\":\"minecraft:overworld\",\"period\":24000,\"value\":{\"min\":0,\"max\":12000}}",
                null, lootOpts);
        assertTrue(tcOw.fullyNative(), "time_check with minecraft:overworld clock must lower natively");
        PredicateLowerer.LowerResult tcEnd = JsonPredicateLowerer.DEFAULT.lowerJsonString(
                "{\"condition\":\"minecraft:time_check\",\"clock\":\"minecraft:the_end\",\"period\":24000,\"value\":{\"min\":0,\"max\":12000}}",
                null, lootOpts);
        assertFalse(tcEnd.fullyNative(), "time_check with non-overworld clock must fall back conservatively");

        // Ensure TimeCheck constructor stays API-verified across 26.1.2 / 26.3 / 26.4.1
        Holder<WorldClock> owClock = Holder.Reference.createStandAlone(null, WorldClocks.OVERWORLD);
        //? if >=26.3 {
        TimeCheck tcObj = new TimeCheck(owClock, Optional.of(24000L), IntRangePredicate.range(0, 12000));
        //? } else {
        //TimeCheck tcObj = new TimeCheck(owClock, Optional.of(24000L), IntRange.range(0, 12000));
        //? }
        assertNotNull(tcObj);

        PredicateBytecodeCompiler.CompiledPredicateArtifact art = compiler.compile("mc_composite", lr.expr());
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()),
                "Generated MC 26.x predicate hidden class MUST pass ASM CheckClassAdapter!");
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.predicateMethodType());
        assertNotNull(loaded.entryHandle());

        // 2. Standalone RNG condition (`random_chance`) marks usesRng=true & nativeLeafCount==0 (stays Vanilla)
        LootItemCondition rngCond = LootItemRandomChanceCondition.randomChance(0.25f).build();
        JsonElement rngEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(rngCond, JsonOps.INSTANCE);
        assertNotNull(rngEl);
        PredicateLowerer.LowerResult rngLr = JsonPredicateLowerer.DEFAULT.lower(rngEl, rngCond, null, lootOpts);
        assertTrue(rngLr.usesRng(), "random_chance MUST set usesRng=true");
        assertEquals(0, rngLr.nativeLeafCount(), "Standalone random_chance in LOOT_CONTEXT mode must have 0 native leaves");

        // 3. Standalone unsupported condition (`killed_by_player`) has 0 native leaves
        LootItemCondition killedCond = LootItemKilledByPlayerCondition.killedByPlayer().build();
        JsonElement killedEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(killedCond, JsonOps.INSTANCE);
        assertNotNull(killedEl);
        PredicateLowerer.LowerResult killedLr = JsonPredicateLowerer.DEFAULT.lower(killedEl, killedCond, null, lootOpts);
        assertFalse(killedLr.fullyNative());
        assertEquals(0, killedLr.nativeLeafCount());
    }

    @Test
    void mixedPartialNativePredicateCompilesWithLootContextPassthroughAndPerServerIsolation() {
        MinecraftServer serverA = alloc(DedicatedServer.class);
        MinecraftServer serverB = alloc(DedicatedServer.class);
        ServerJitManager mgrA = ServerJitManager.getOrCreate(serverA);
        ServerJitManager mgrB = ServerJitManager.getOrCreate(serverB);
        mgrA.predicateFastPathProvider().setHotThreshold(1);
        mgrB.predicateFastPathProvider().setHotThreshold(1);

        WeatherStubLevel levelA = alloc(WeatherStubLevel.class);
        levelA.stubServer = serverA;
        WeatherStubLevel levelB = alloc(WeatherStubLevel.class);
        levelB.stubServer = serverB;

        // Mixed partial-native predicate: native WeatherCheck(raining=true) AND residual LootItemKilledByPlayerCondition
        LootItemCondition mixed = AllOfCondition.allOf(
                () -> new WeatherCheck(Optional.of(true), Optional.empty()),
                LootItemKilledByPlayerCondition.killedByPlayer()
        ).build();

        // 1. Not raining + no player -> short-circuits false on native WeatherCheck (promoted on hit 1!)
        levelA.raining = false;
        LootContext ctxNoPlayer = makeStubLootContext(levelA, false);
        assertEquals(Boolean.FALSE, McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(mixed, ctxNoPlayer));
        assertEquals(1, mgrA.predicateFastPathProvider().compiledCount(),
                "Mixed partial-native predicate with pre-decoded residual leaf MUST compile cleanly");
        assertEquals(0, mgrB.predicateFastPathProvider().compiledCount(),
                "Server A predicate cache MUST NOT leak to Server B");

        // 2. Raining + no player -> native true, residual killed_by_player evaluates state.lootContext -> FALSE
        levelA.raining = true;
        assertEquals(Boolean.FALSE, McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(mixed, ctxNoPlayer));

        // 3. Raining + killed by player -> native true, residual killed_by_player sees LAST_DAMAGE_PLAYER -> TRUE!
        LootContext ctxWithPlayer = makeStubLootContext(levelA, true);
        assertEquals(Boolean.TRUE, McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(mixed, ctxWithPlayer));

        // 4. Standalone random_chance is NOT promoted (0 native leaves -> RNG safety + zero wrapper overhead)
        LootItemCondition standaloneRng = LootItemRandomChanceCondition.randomChance(0.5f).build();
        assertNull(McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(standaloneRng, ctxWithPlayer));
        assertEquals(1, mgrA.predicateFastPathProvider().unsupportedCount());

        // 5. Disabling Server A leaves Server B enabled and functional!
        mgrA.setEnabled(false);
        assertNull(McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(mixed, ctxWithPlayer));
        levelB.raining = true;
        LootContext ctxB = makeStubLootContext(levelB, true);
        assertEquals(Boolean.TRUE, McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(mixed, ctxB));
        assertEquals(1, mgrB.predicateFastPathProvider().compiledCount());
    }

    @Test
    void selectorPredicateParserHandlesPositiveNegatedAndRejectsInvalid() {
        var pos = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:is_sneaking");
        assertNotNull(pos);
        assertEquals(ResourceId.parse("demo:is_sneaking"), pos.predId());
        assertFalse(pos.negated());

        var neg = PredicateRuntimeBridge.tryParseSelectorPredicate("!armor_stand_arms:looking_at");
        assertNotNull(neg);
        assertEquals(ResourceId.parse("armor_stand_arms:looking_at"), neg.predId());
        assertTrue(neg.negated());

        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate(""));
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("!"));
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("{foo:1}"));
    }
}
