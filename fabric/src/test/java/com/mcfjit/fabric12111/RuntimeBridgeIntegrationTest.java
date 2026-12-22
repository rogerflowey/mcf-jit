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
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the multi-owner domain-partitioned runtime bridge (ADR-4), server-scoped bounded LRU
 * caches (ADR-7), and {@code :datapack-turbo-common} delegation across all MC 1.21.x Stonecutter targets.
 */
class RuntimeBridgeIntegrationTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void compiledPathTopLevelKeyExtractionMatchesTurboBridge() {
        assertEquals("Xp", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("Xp")));
        assertEquals("VillagerData", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData.level")));
        assertEquals("VillagerData", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData{level:2}.profession")));
        assertEquals("Inventory", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("Inventory[0].components.\"minecraft:custom_data\"")));
        assertEquals("Pos", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("Pos[1]")));
        assertEquals("minecraft:custom", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("\"minecraft:custom\"")));
        assertEquals("quoted.key", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("\"quoted.key\".sub")));
        assertEquals("single.quoted", NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("'single.quoted'.sub")));

        assertNull(NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}")));
        assertNull(NbtRuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}.Xp")));
        assertNull(NbtRuntimeOps.extractTopLevelKey(CompiledPath.ROOT));
        assertNull(NbtRuntimeOps.extractTopLevelKey(null));

        assertEquals(Set.of("active_effects"), NbtRuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{active_effects:[{id:\"minecraft:strength\"}]}")));
        assertEquals(Set.of("OnGround", "Health"), NbtRuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{OnGround:1b,Health:20.0f}")));
        assertEquals(Set.of("Filter", "Xp"), NbtRuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{Filter:1}.Xp")));
        assertEquals(Set.of(), NbtRuntimeOps.extractTopLevelKeysForMatch(CompiledPath.parse("{}")));

        assertEquals(Set.of("active_effects"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{active_effects:[{id:\"minecraft:strength\"}]}"));
        assertEquals(Set.of("OnGround", "Health"), EntityNbtFilterBridge.extractTopLevelKeysForMatch(
                "{OnGround:1b,Health:20.0f}"));
        assertEquals(Set.of("Filter", "Xp"), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{Filter:1}.Xp"));
        assertEquals(Set.of(), EntityNbtFilterBridge.extractTopLevelKeysForMatch("{}"));
    }

    @Test
    void selectorCompilationUsesBoundedServerCacheWithoutMutatingIrAst() {
        ServerRuntimeCaches caches = new ServerRuntimeCaches();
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
        for (String raw : fastSelectors) {
            SelectorPlan plan = SelectorPlan.parse(raw);
            var cs1 = SelectorRuntimeOps.compileSelector(caches, plan);
            assertTrue(cs1.fastPath, "Expected fastPath=true for selector: " + raw);
            assertSame(cs1, SelectorRuntimeOps.compileSelector(caches, plan),
                    "Expected bounded LRU cache hit for: " + raw);
            assertSame(cs1, SelectorRuntimeOps.linkConstPoolEntry(caches, plan),
                    "Link-time ConstPool mapper must pre-bind SelectorPlan to CompiledSelector");
        }
        // Verify link-time binding of ScoreHolder.Selected and EntityRef.SingleSelector
        SelectorPlan linkedPlan = SelectorPlan.parse("@n[type=!marker]");
        var linkedScoreHolder = SelectorRuntimeOps.linkConstPoolEntry(
                caches, new com.mcfjit.ir.model.ScoreHolder.Selected(linkedPlan));
        assertInstanceOf(SelectorRuntimeOps.LinkedSelectedScoreHolder.class, linkedScoreHolder);
        var linkedEntityRef = SelectorRuntimeOps.linkConstPoolEntry(
                caches, new com.mcfjit.ir.model.EntityRef.SingleSelector(linkedPlan));
        assertInstanceOf(SelectorRuntimeOps.LinkedSingleSelectorRef.class, linkedEntityRef);

        // Clearing caches on reload evicts compiled selectors cleanly
        SelectorPlan plan = SelectorPlan.parse("@e[tag=foo]");
        var before = SelectorRuntimeOps.compileSelector(caches, plan);
        long oldEpoch = caches.cacheEpoch.get();
        caches.clearOnReload();
        var after = SelectorRuntimeOps.compileSelector(caches, plan);
        assertNotSame(before, after, "clearOnReload() must invalidate bounded selector cache");
        assertTrue(caches.cacheEpoch.get() > oldEpoch);

        // JitExecState.scrub() nulls ALL object references (zero memory leak!)
        JitExecState st = new JitExecState();
        st.cachedCss = new Object();
        st.cachedCssLevel = new Object();
        st.cachedCssExec = new Object();
        st.baseSource = new Object();
        st.executionContext = new Object();
        st.lootContext = new Object();
        st.reusableResultCallback = new Object();
        st.runtimeHost = new Object();
        st.scrub();
        assertNull(st.cachedCss);
        assertNull(st.cachedCssLevel);
        assertNull(st.cachedCssExec);
        assertNull(st.baseSource);
        assertNull(st.executionContext);
        assertNull(st.lootContext);
        assertNull(st.reusableResultCallback);
        assertNull(st.runtimeHost);
    }

    @Test
    void runtimeBridgeDelegatesTelemetryAndEntityRegistryToDatapackTurbo() {
        assertNull(EntityIndexRegistry.get(null));

        TurboStats.reset();
        TurboStats.recordNbtFilteredRead();
        TurboStats.recordNbtFilteredPredicate();
        TurboStats.recordNbtUnfilteredFallback();

        assertEquals(1, EntityNbtFilterBridge.getFilteredEntityNbtReads());
        assertEquals(1, EntityNbtFilterBridge.getFilteredEntityNbtPredicates());
        assertEquals(1, EntityNbtFilterBridge.getUnfilteredEntityNbtFallbacks());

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
    void multiOwnerRuntimeBridgeContractVerifiesAllSevenDomains100Percent() {
        FrontendOps.ensureRegistered();
        RuntimeAbiSpec abi = ServerJitManager.ABI;

        // Every BridgeDomain maps to its dedicated domain bridge class
        assertEquals(BridgeDomain.values().length, ServerJitManager.DOMAIN_CLASSES.size());
        assertEquals(ScoreRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.SCORE));
        assertEquals(SelectorRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.SELECTOR));
        assertEquals(EntityRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.ENTITY));
        assertEquals(BlockRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.BLOCK));
        assertEquals(NbtRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.NBT));
        assertEquals(CommandDispatchRuntimeOps.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.COMMAND));
        assertEquals(PredicateRuntimeBridge.class, ServerJitManager.DOMAIN_CLASSES.get(BridgeDomain.PREDICATE));

        assertTrue(OpRegistry.all().size() >= 68, "Expected populated OpRegistry + FrontendOps");

        List<String> errors = RuntimeBridgeContract.findVerificationErrors(
                abi, ServerJitManager.DOMAIN_CLASSES, List.of());
        assertTrue(errors.isEmpty(), "RuntimeBridgeContract errors:\n" + String.join("\n", errors));

        assertDoesNotThrow(() -> abi.verifyImplementation(ServerJitManager.DOMAIN_CLASSES));
    }

    @Test
    void constPoolLinkerDoesNotPolluteScoreSlotOrExprLoadOrNbtValue() {
        ServerRuntimeCaches caches = ServerRuntimeCaches.HEADLESS_FALLBACK;
        SelectorPlan plan = SelectorPlan.parse("@e[type=minecraft:armor_stand,tag=bone]");

        // SelectorPlan -> CompiledSelector still links cleanly where ABI expects a selector
        assertInstanceOf(SelectorRuntimeOps.CompiledSelector.class,
                SelectorRuntimeOps.linkConstPoolEntry(caches, plan));

        // Selected ScoreSlot and Expr.Load(StateLoc.Score(Selected)) pre-link their CompiledSelector once at link time
        // so ScoreRuntimeOps.scoreOpComplex never re-hashes SelectorPlan through BoundedReadCache per tick.
        com.mcfjit.ir.model.ScoreSlot selSlot = new com.mcfjit.ir.model.ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Selected(plan), "hp", true);
        Object linkedSlot = SelectorRuntimeOps.linkConstPoolEntry(caches, selSlot);
        SelectorRuntimeOps.LinkedScoreSlot lss = assertInstanceOf(SelectorRuntimeOps.LinkedScoreSlot.class, linkedSlot);
        assertSame(selSlot, lss.raw());
        assertNotNull(lss.compiled());

        com.mcfjit.ir.model.Expr.Load scoreLoad = new com.mcfjit.ir.model.Expr.Load(
                new com.mcfjit.ir.model.StateLoc.Score(selSlot), com.mcfjit.ir.model.ValueType.INT);
        Object linkedLoad = SelectorRuntimeOps.linkConstPoolEntry(caches, scoreLoad);
        SelectorRuntimeOps.LinkedScoreLoadExpr lsl = assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedLoad);
        assertSame(scoreLoad, lsl.raw());
        assertSame(selSlot, lsl.slot().raw());
        assertSame(lss.compiled(), lsl.slot().compiled());

        // Named ScoreSlot must remain untouched (zero extra wrapping)
        com.mcfjit.ir.model.ScoreSlot namedSlot = new com.mcfjit.ir.model.ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Named("#x"), "hp", true);
        assertSame(namedSlot, SelectorRuntimeOps.linkConstPoolEntry(caches, namedSlot));

        // Cleanup #1: Transformation NbtValue is resolved via lock-free caches.transformations, never wrapped in ConstPool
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
        assertSame(matVal, SelectorRuntimeOps.linkConstPoolEntry(caches, matVal));
        assertSame(matVal, CommandDispatchRuntimeOps.linkConstPoolEntry(matVal));
    }
}
