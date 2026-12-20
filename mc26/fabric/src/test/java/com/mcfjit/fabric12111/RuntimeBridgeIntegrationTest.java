package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the runtime integration bridge between {@code :fabric} ({@code mcf_jit})
 * and {@code :datapack-turbo} ({@code datapack_turbo}), plus 100% multi-owner
 * {@link RuntimeBridgeContract} &amp; {@link OpRegistry} ABI compliance across all
 * 7 domain bridge classes in {@link ServerJitManager#DOMAIN_CLASSES} on MC 26.1.2 / 26.3 / 26.4.1.
 */
class RuntimeBridgeIntegrationTest {

    @Test
    void compiledPathTopLevelKeyExtractionMatchesTurboBridge() {
        assertEquals("Xp", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Xp")));
        assertEquals("VillagerData", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData.level")));
        assertEquals("VillagerData", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData{level:2}.profession")));
        assertEquals("Inventory", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Inventory[0].components.\"minecraft:custom_data\"")));
        assertEquals("Pos", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Pos[1]")));
        assertEquals("minecraft:custom", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("\"minecraft:custom\"")));
        assertEquals("quoted.key", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("\"quoted.key\".sub")));
        assertEquals("single.quoted", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("'single.quoted'.sub")));

        // Root compound filters & empty/null paths must never be filtered by single-key extractTopLevelKey (data get size parity)
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}")));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}.Xp")));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.ROOT));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey((CompiledPath) null));

        // Existence/matching key extraction MUST extract root compound filter keys
        assertEquals(Set.of("active_effects"), Mc12111RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{active_effects:[{id:\"minecraft:strength\"}]}")));
        assertEquals(Set.of("OnGround", "Health"), Mc12111RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{OnGround:1b,Health:20.0f}")));
        assertEquals(Set.of("Filter", "Xp"), Mc12111RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{Filter:1}.Xp")));
        assertEquals(Set.of(), Mc12111RuntimeOps.extractTopLevelKeysForMatch(CompiledPath.parse("{}")));

        // Same parity on Datapack Turbo EntityNbtFilterBridge.extractTopLevelKeysForMatch
        assertEquals(Set.of("active_effects"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{active_effects:[{id:\"minecraft:strength\"}]}"));
        assertEquals(Set.of("OnGround", "Health"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{OnGround:1b,Health:20.0f}"));
        assertEquals(Set.of("Filter", "Xp"), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{Filter:1}.Xp"));
        assertEquals(Set.of(), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{}"));
    }

    @Test
    void selectorPlanBoundedLruCacheAndExpandedFastPathClausesWorkCleanly() {
        String[] fastSelectors = {
                "@a[gamemode=survival]",
                "@a[gamemode=!spectator,gamemode=!creative]",
                "@e[team=red]",
                "@e[team=]",
                "@e[team=!]",
                "@e[team=!blue,team=!green]",
                "@a[x_rotation=-45..45,y_rotation=170..-170]",
                "@e[name=!\"Boss Mob\"]",
                "@e[x=10,y=64,z=-5,dx=3,dy=2,dz=-4]",
                "@e[type=#minecraft:undead,tag=!checked]"
        };
        SelectorRuntimeOps.ServerSelectorCaches serverCaches = SelectorRuntimeOps.createServerCaches();
        for (String raw : fastSelectors) {
            SelectorPlan plan = SelectorPlan.parse(raw);
            var cs1 = SelectorRuntimeOps.compileSelector(plan);
            assertTrue(cs1.fastPath, "Expected fastPath=true for selector: " + raw);
            assertSame(cs1, SelectorRuntimeOps.compileSelector(plan), "Expected bounded LRU cache hit for: " + raw);
            var linked = SelectorRuntimeOps.linkConstPoolEntry(serverCaches, plan);
            assertInstanceOf(SelectorRuntimeOps.CompiledSelector.class, linked);
            assertSame(linked, SelectorRuntimeOps.linkConstPoolEntry(serverCaches, plan),
                    "Server-scoped selector cache must deduplicate link-time compiled selectors");
        }
        SelectorPlan linkedPlan = SelectorPlan.parse("@n[type=!marker]");
        assertInstanceOf(SelectorRuntimeOps.LinkedSelectedScoreHolder.class,
                SelectorRuntimeOps.linkConstPoolEntry(serverCaches, new com.mcfjit.ir.model.ScoreHolder.Selected(linkedPlan)));
        assertInstanceOf(SelectorRuntimeOps.LinkedSingleSelectorRef.class,
                SelectorRuntimeOps.linkConstPoolEntry(serverCaches, new com.mcfjit.ir.model.EntityRef.SingleSelector(linkedPlan)));

        SelectorPlan plan = SelectorPlan.parse("@e[tag=foo]");
        var before = SelectorRuntimeOps.compileSelector(plan);
        Mc12111RuntimeOps.clearCaches();
        var after = SelectorRuntimeOps.compileSelector(plan);
        assertNotSame(before, after, "clearCaches() must evict bounded LRU selector cache");

        JitExecState st = new JitExecState();
        st.cachedCss = new Object();
        st.cachedCssLevel = new Object();
        st.cachedCssExec = new Object();
        st.cachedCssDim = "minecraft:the_nether";
        st.baseSource = new Object();
        st.executionContext = new Object();
        st.lootContext = new Object();
        st.scrub();
        assertNull(st.cachedCss);
        assertNull(st.cachedCssLevel);
        assertNull(st.cachedCssExec);
        assertNull(st.cachedCssDim);
        assertNull(st.baseSource);
        assertNull(st.executionContext);
        assertNull(st.lootContext);
    }

    @Test
    void runtimeBridgeDelegatesTelemetryAndEntityRegistryToDatapackTurbo() {
        assertNull(EntityIndexRegistry.get(null));

        TurboStats.reset();
        TurboStats.recordNbtFilteredRead();
        TurboStats.recordNbtFilteredPredicate();
        TurboStats.recordNbtUnfilteredFallback();

        assertEquals(1, Mc12111RuntimeOps.getFilteredEntityNbtReads());
        assertEquals(1, Mc12111RuntimeOps.getFilteredEntityNbtPredicates());
        assertEquals(1, Mc12111RuntimeOps.getUnfilteredEntityNbtFallbacks());
        assertEquals(EntityNbtFilterBridge.getFilteredEntityNbtReads(), Mc12111RuntimeOps.getFilteredEntityNbtReads());

        TurboStats.reset();
    }

    @Test
    void invokeAnnotatedCommandExistsWithForwardCompatibleAbiSignature() throws Exception {
        var method = CommandDispatchRuntimeOps.class.getMethod(
                "invokeAnnotatedCommand",
                JitExecState.class,
                net.minecraft.server.level.ServerLevel.class,
                String.class,
                boolean.class
        );
        assertEquals(void.class, method.getReturnType());
        assertTrue(Modifier.isStatic(method.getModifiers()));
    }

    @Test
    void multiOwnerRuntimeAbiContractPassesWithZeroErrorsAcrossAllSevenDomains() {
        FrontendOps.ensureRegistered();
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        assertEquals(BridgeDomain.values().length, ServerJitManager.DOMAIN_CLASSES.size());
        assertTrue(OpRegistry.all().size() >= 65, "Expected populated OpRegistry, got " + OpRegistry.all().size());

        List<String> errors = RuntimeBridgeContract.findVerificationErrors(
                abi, ServerJitManager.DOMAIN_CLASSES, List.of());
        assertTrue(errors.isEmpty(), () -> "ABI verification errors:\n" + String.join("\n", errors));

        assertDoesNotThrow(() -> abi.verifyImplementation(ServerJitManager.DOMAIN_CLASSES));
    }

    @Test
    void constPoolLinkerPreLinksSelectedScoreSlotAndExprLoadAndTransformation() {
        SelectorRuntimeOps.ServerSelectorCaches caches = new SelectorRuntimeOps.ServerSelectorCaches();
        SelectorPlan plan = SelectorPlan.parse("@e[type=minecraft:armor_stand,tag=bone]");
        com.mcfjit.ir.model.ScoreSlot selSlot = new com.mcfjit.ir.model.ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Selected(plan), "hp", true);
        Object linkedSlot = SelectorRuntimeOps.linkConstPoolEntry(caches, selSlot);
        SelectorRuntimeOps.LinkedScoreSlot lss = assertInstanceOf(SelectorRuntimeOps.LinkedScoreSlot.class, linkedSlot);
        assertEquals(selSlot, lss.slot());
        assertNotNull(lss.compiled());

        com.mcfjit.ir.model.Expr.Load scoreLoad = new com.mcfjit.ir.model.Expr.Load(
                new com.mcfjit.ir.model.StateLoc.Score(selSlot), com.mcfjit.ir.model.ValueType.INT);
        Object linkedLoad = SelectorRuntimeOps.linkConstPoolEntry(caches, scoreLoad);
        SelectorRuntimeOps.LinkedScoreLoad lsl = assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoad.class, linkedLoad);
        assertEquals(selSlot, lsl.slot());
        assertSame(lss.compiled(), lsl.compiled());

        com.mcfjit.ir.model.ScoreSlot namedSlot = new com.mcfjit.ir.model.ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Named("#x"), "hp", true);
        assertSame(namedSlot, SelectorRuntimeOps.linkConstPoolEntry(caches, namedSlot));

        List<com.mcfjit.ir.model.NbtValue> mat = List.of(
                new com.mcfjit.ir.model.NbtValue.NbtFloat(1f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(1f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(1f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(0f),
                new com.mcfjit.ir.model.NbtValue.NbtFloat(0f), new com.mcfjit.ir.model.NbtValue.NbtFloat(1f));
        com.mcfjit.ir.model.NbtValue.NbtList matVal = new com.mcfjit.ir.model.NbtValue.NbtList(mat);
        Object linkedMat = EntityRuntimeOps.linkConstPoolEntry(matVal);
        EntityRuntimeOps.LinkedTransformation lt = assertInstanceOf(EntityRuntimeOps.LinkedTransformation.class, linkedMat);
        assertEquals(matVal, lt.raw());
        assertNotNull(lt.transformation());
    }
}
