package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies ADR-8 {@link PredicateFastPathSpi} wiring, server-scoped {@link McfJitPredicateFastPathProvider}
 * Gson-native lowering + compile-time residual decoding + reload clearing, and
 * {@link PredicateRuntimeBridge} selector predicate parsing across all MC 1.21.x targets.
 */
class PredicateFastPathIntegrationTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FrontendOps.ensureRegistered();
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
    }

    @Test
    void encodesRealMcConditionsLowersViaJsonPredicateLowererAndCompilesCleanly() {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(JsonOps.INSTANCE);
        JsonPredicateLowerer.Options lootOpts = new JsonPredicateLowerer.Options(
                null, Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT, unpacker::decodeResidualPredicate);

        // 1. Fully native composite condition (WeatherCheck + TimeCheck + Inverted)
        LootItemCondition weatherRain = new WeatherCheck(Optional.of(true), Optional.of(false));
        LootItemCondition timeDay = new TimeCheck(Optional.of(24000L), IntRange.range(0, 12000));
        LootItemCondition composite = AllOfCondition.allOf(
                () -> weatherRain,
                () -> InvertedLootItemCondition.invert(() -> timeDay).build()
        ).build();

        JsonElement jsonEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(composite, JsonOps.INSTANCE);
        assertNotNull(jsonEl, "DIRECT_CODEC must encode WeatherCheck+TimeCheck composite to JsonElement");

        PredicateLowerer.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(jsonEl, composite, null, lootOpts);
        assertTrue(lr.fullyNative(), "Expected WeatherCheck+TimeCheck composite to lower 100% natively");
        assertFalse(lr.usesRng());
        assertFalse(lr.usesNonThisEntity());
        assertFalse(McfJitPredicateFastPathProvider.exprNeedsOriginNatively(lr.expr()));

        PredicateBytecodeCompiler.CompiledPredicateArtifact art = compiler.compile("mc_composite", lr.expr());
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()),
                "Generated MC 1.21.x predicate hidden class MUST pass ASM CheckClassAdapter!");
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.predicateMethodType());
        assertNotNull(loaded.entryHandle());

        // 2. Standalone RNG condition (`random_chance`) in LOOT_CONTEXT mode -> 0 native leaves, pre-decoded residual!
        LootItemCondition rngCond = LootItemRandomChanceCondition.randomChance(0.25f).build();
        JsonElement rngEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(rngCond, JsonOps.INSTANCE);
        assertNotNull(rngEl);
        PredicateLowerer.LowerResult rngLr = JsonPredicateLowerer.DEFAULT.lower(rngEl, rngCond, null, lootOpts);
        assertTrue(rngLr.usesRng(), "random_chance MUST mark usesRng=true");
        assertEquals(0, rngLr.nativeLeafCount(), "Standalone random_chance has 0 native leaves in LOOT_CONTEXT");
        assertFalse(rngLr.fullyNative());

        // 3. Mixed partial-native predicate: AllOf(WeatherCheck, RandomChance) -> native weather check +
        //    compile-time pre-decoded LootItemCondition residual leaf, needsOriginForNative=false!
        LootItemCondition mixed = AllOfCondition.allOf(() -> weatherRain, () -> rngCond).build();
        JsonElement mixedEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(mixed, JsonOps.INSTANCE);
        assertNotNull(mixedEl);
        PredicateLowerer.LowerResult mixedLr = JsonPredicateLowerer.DEFAULT.lower(mixedEl, mixed, null, lootOpts);
        assertFalse(mixedLr.fullyNative());
        assertEquals(1, mixedLr.nativeLeafCount(), "WeatherCheck must lower natively");
        assertEquals(1, mixedLr.fallbackLeafCount(), "RandomChance must lower to pre-decoded residual leaf");
        assertFalse(McfJitPredicateFastPathProvider.exprNeedsOriginNatively(mixedLr.expr()),
                "Residual leaf uses state.lootContext and must NOT force native ORIGIN requirement!");

        PredicateBytecodeCompiler.CompiledPredicateArtifact mixedArt = compiler.compile("mc_mixed", mixedLr.expr());
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(mixedArt.bytecode()),
                "Mixed partial-native predicate with EVAL_DECODED_PREDICATE MUST pass ASM CheckClassAdapter!");

        // 4. Pure residual unsupported condition (`killed_by_player`) -> 0 native leaves!
        LootItemCondition killedCond = LootItemKilledByPlayerCondition.killedByPlayer().build();
        JsonElement killedEl = McfJitPredicateFastPathProvider.encodeConditionToJsonElement(killedCond, JsonOps.INSTANCE);
        assertNotNull(killedEl);
        PredicateLowerer.LowerResult killedLr = JsonPredicateLowerer.DEFAULT.lower(killedEl, killedCond, null, lootOpts);
        assertFalse(killedLr.fullyNative());
        assertEquals(0, killedLr.nativeLeafCount());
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
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("{condition:\"minecraft:weather_check\"}"));
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("[{}]"));
    }
}
