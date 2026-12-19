package com.mcfjit.fabric12111;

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

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Stage B {@link PredicateFastPathSpi} wiring, {@link McfJitPredicateFastPathProvider}
 * codec encoding + conservative fallback + reload clearing, and {@link PredicateRuntimeBridge}
 * selector predicate parsing in {@code :fabric-1.21.11}.
 */
class PredicateFastPathIntegrationTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void providerRegistersUnregistersAndClearsOnReload() {
        McfJitPredicateFastPathProvider provider = new McfJitPredicateFastPathProvider();
        provider.setHotThreshold(4);

        PredicateFastPathSpi.register(provider);
        try {
            assertTrue(PredicateFastPathSpi.hasEvaluators());
            // Null condition/context safely returns null (no NPE, falls back to Vanilla)
            assertNull(PredicateFastPathSpi.tryEvaluate(null, null));
            assertEquals(0, provider.cacheSize());

            long clearsBefore = provider.reloadClearCount();
            provider.clearCaches();
            assertEquals(clearsBefore + 1, provider.reloadClearCount());
            assertEquals(0, provider.cacheSize());
        } finally {
            PredicateFastPathSpi.unregister(provider);
        }

        // Also verify Mc12111RuntimeOps.clearCaches() clears the singleton SPI provider & PredicateRuntimeBridge!
        long singletonClearsBefore = McfJitPredicateFastPathProvider.INSTANCE.reloadClearCount();
        Mc12111RuntimeOps.clearCaches();
        assertEquals(singletonClearsBefore + 1, McfJitPredicateFastPathProvider.INSTANCE.reloadClearCount());
        assertEquals(0, PredicateRuntimeBridge.compiledSelectorPredicateCount());
    }

    @Test
    void encodesRealMc12111ConditionsLowersAndCompilesWithCheckClassAdapterClean() {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);

        // 1. Supported deterministic composite condition (WeatherCheck + TimeCheck + Inverted)
        LootItemCondition weatherRain = new WeatherCheck(Optional.of(true), Optional.of(false));
        LootItemCondition timeDay = new TimeCheck(Optional.of(24000L), IntRange.range(0, 12000));
        LootItemCondition composite = AllOfCondition.allOf(
                () -> weatherRain,
                () -> InvertedLootItemCondition.invert(() -> timeDay).build()
        ).build();

        String json = McfJitPredicateFastPathProvider.encodeConditionToJson(composite, JsonOps.INSTANCE);
        assertNotNull(json, "DIRECT_CODEC must encode WeatherCheck+TimeCheck composite to JSON");

        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(
                json, null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertTrue(lr.fullyNative(), "Expected WeatherCheck+TimeCheck composite to lower 100% natively");
        assertFalse(lr.usesRng());
        assertFalse(lr.usesNonThisEntity());

        PredicateBytecodeCompiler.CompiledPredicateArtifact art = compiler.compile("mc_composite", lr.expr());
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()),
                "Generated MC 1.21.11 predicate hidden class MUST pass ASM CheckClassAdapter!");
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.predicateMethodType());
        assertNotNull(loaded.entryHandle());

        // 2. Conservative rejection: RNG condition (`random_chance`) marks usesRng=true (rejected by SPI!)
        LootItemCondition rngCond = LootItemRandomChanceCondition.randomChance(0.25f).build();
        String rngJson = McfJitPredicateFastPathProvider.encodeConditionToJson(rngCond, JsonOps.INSTANCE);
        assertNotNull(rngJson);
        PredicateLowerer.LowerResult rngLr = PredicateLowerer.lowerInline(
                rngJson, null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertTrue(rngLr.usesRng(), "random_chance MUST set usesRng=true so SPI falls back conservatively");

        // 3. Conservative rejection: unsupported condition (`killed_by_player`) marks fullyNative=false!
        LootItemCondition killedCond = LootItemKilledByPlayerCondition.killedByPlayer().build();
        String killedJson = McfJitPredicateFastPathProvider.encodeConditionToJson(killedCond, JsonOps.INSTANCE);
        assertNotNull(killedJson);
        PredicateLowerer.LowerResult killedLr = PredicateLowerer.lowerInline(
                killedJson, null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertFalse(killedLr.fullyNative(), "killed_by_player MUST lower with fallbackLeafCount > 0");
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
