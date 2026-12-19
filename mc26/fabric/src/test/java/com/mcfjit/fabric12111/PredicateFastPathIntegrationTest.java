package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.clock.WorldClocks;
//? if >=26.3 {
import net.minecraft.world.level.storage.loot.IntRangePredicate;
//? } else {
//import net.minecraft.world.level.storage.loot.IntRange;
//? }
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
 * selector predicate parsing across MC 26.1.2 / 26.3 / 26.4.1.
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
            assertNull(PredicateFastPathSpi.tryEvaluate(null, null));
            assertEquals(0, provider.cacheSize());

            long clearsBefore = provider.reloadClearCount();
            provider.clearCaches();
            assertEquals(clearsBefore + 1, provider.reloadClearCount());
            assertEquals(0, provider.cacheSize());
        } finally {
            PredicateFastPathSpi.unregister(provider);
        }

        long singletonClearsBefore = McfJitPredicateFastPathProvider.INSTANCE.reloadClearCount();
        Mc12111RuntimeOps.clearCaches();
        assertEquals(singletonClearsBefore + 1, McfJitPredicateFastPathProvider.INSTANCE.reloadClearCount());
        assertEquals(0, PredicateRuntimeBridge.compiledSelectorPredicateCount());
    }

    @Test
    void encodesRealMc26ConditionsLowersAndCompilesWithCheckClassAdapterClean() {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);

        // 1. Supported deterministic composite condition (WeatherCheck + Inverted WeatherCheck)
        // Note: on MC 26.x TimeCheck references a registry-backed WorldClock Holder; WeatherCheck+AllOf+Inverted
        // encodes cleanly with bare JsonOps AND tests composite condition lowering end-to-end.
        LootItemCondition weatherRain = new WeatherCheck(Optional.of(true), Optional.of(false));
        LootItemCondition weatherThunder = new WeatherCheck(Optional.empty(), Optional.of(true));
        LootItemCondition composite = AllOfCondition.allOf(
                () -> weatherRain,
                () -> InvertedLootItemCondition.invert(() -> weatherThunder).build()
        ).build();

        String json = McfJitPredicateFastPathProvider.encodeConditionToJson(composite, JsonOps.INSTANCE);
        assertNotNull(json, "DIRECT_CODEC must encode WeatherCheck+Inverted composite to JSON");

        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(
                json, null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertTrue(lr.fullyNative(), "Expected WeatherCheck+Inverted composite to lower 100% natively");
        assertFalse(lr.usesRng());
        assertFalse(lr.usesNonThisEntity());

        // Also verify MC 26.x TimeCheck with minecraft:overworld clock lowers natively while non-overworld falls back!
        PredicateLowerer.LowerResult tcOw = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:time_check\",\"clock\":\"minecraft:overworld\",\"period\":24000,\"value\":{\"min\":0,\"max\":12000}}",
                null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
        assertTrue(tcOw.fullyNative(), "time_check with minecraft:overworld clock must lower natively");
        PredicateLowerer.LowerResult tcEnd = PredicateLowerer.lowerInline(
                "{\"condition\":\"minecraft:time_check\",\"clock\":\"minecraft:the_end\",\"period\":24000,\"value\":{\"min\":0,\"max\":12000}}",
                null, java.util.Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT);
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
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("!"));
        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("{foo:1}"));
    }
}
