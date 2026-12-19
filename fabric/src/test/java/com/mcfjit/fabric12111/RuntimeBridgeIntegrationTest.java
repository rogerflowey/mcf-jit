package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the runtime integration bridge between {@code :fabric} ({@code mcf_jit})
 * and {@code :datapack-turbo} ({@code datapack_turbo}), plus full {@link OpRegistry}
 * ABI completeness against {@link Mc12111RuntimeOps} across all Stonecutter MC 1.21.x targets.
 */
class RuntimeBridgeIntegrationTest {

    /** Compiler-inlined score intrinsics lowered directly by {@code McfBytecodeCompiler}. */
    private static final Set<String> COMPILER_INLINED_OPS = Set.of(
            "score.get", "score.reset", "score.enable", "score.div", "score.mod", "score.swap"
    );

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

        // Existence/matching key extraction MUST extract root compound filter keys (eliminating saveUnfiltered on dev:loop/tick!)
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
    void selectorPlanInlineCacheAndExpandedFastPathClausesWorkCleanly() {
        // Verify fastPath support for gamemode, team, rotation, quoted/negated name, x/y/z/dx/dy/dz, type=#tag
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
            var plan = com.mcfjit.ir.model.SelectorPlan.parse(raw);
            var cs1 = Mc12111RuntimeOps.compileSelector(plan);
            assertTrue(cs1.fastPath, "Expected fastPath=true for selector: " + raw);
            assertSame(cs1, plan.runtimeCache, "Expected inline SelectorPlan cache populated for: " + raw);
            assertSame(cs1, Mc12111RuntimeOps.compileSelector(plan), "Expected inline epoch cache hit for: " + raw);
        }

        // Verify clearCaches() invalidates SelectorPlan inline epoch cache cleanly
        var plan = com.mcfjit.ir.model.SelectorPlan.parse("@e[tag=foo]");
        var before = Mc12111RuntimeOps.compileSelector(plan);
        long oldEpoch = plan.runtimeCacheEpoch;
        Mc12111RuntimeOps.clearCaches();
        var after = Mc12111RuntimeOps.compileSelector(plan);
        assertNotSame(before, after, "clearCaches() must invalidate inline SelectorPlan cache via epoch bump");
        assertTrue(plan.runtimeCacheEpoch > oldEpoch);

        // Verify JitExecState.reset() clears cachedCss references (zero memory leak!)
        var st = new com.mcfjit.jit.abi.JitExecState();
        st.cachedCss = new Object();
        st.cachedCssLevel = new Object();
        st.cachedCssExec = new Object();
        st.cachedCssDim = "minecraft:the_nether";
        st.reset(65536, 65536, false);
        assertNull(st.cachedCss);
        assertNull(st.cachedCssLevel);
        assertNull(st.cachedCssExec);
        assertNull(st.cachedCssDim);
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
        var method = Mc12111RuntimeOps.class.getMethod(
                "invokeAnnotatedCommand",
                com.mcfjit.jit.abi.JitExecState.class,
                net.minecraft.server.level.ServerLevel.class,
                String.class,
                boolean.class
        );
        assertEquals(void.class, method.getReturnType());
        assertTrue(Modifier.isStatic(method.getModifiers()));
    }

    @Test
    void allRegisteredOpRegistryDescriptorsMatchMc12111RuntimeOpsExactAbi() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        Map<String, Set<String>> methodDescriptors = collectStaticMethodDescriptors(Mc12111RuntimeOps.class);
        Map<String, OpDesc> allOps = OpRegistry.all();
        assertTrue(allOps.size() >= 65, "Expected populated OpRegistry, got " + allOps.size());

        int checked = 0;
        for (OpDesc desc : allOps.values()) {
            if (COMPILER_INLINED_OPS.contains(desc.name())) continue;
            String expectedSig = buildExpectedDescriptor(desc, abi);
            Set<String> actualSigs = methodDescriptors.get(desc.abiMethodName());
            assertNotNull(actualSigs, "Missing public static method on Mc12111RuntimeOps for OpDesc " + desc.name()
                    + " (" + desc.abiMethodName() + expectedSig + ")");
            assertTrue(actualSigs.contains(expectedSig),
                    "Descriptor mismatch on Mc12111RuntimeOps." + desc.abiMethodName()
                            + " for " + desc.name() + ": expected " + expectedSig + " but found " + actualSigs);
            checked++;
        }
        assertTrue(checked >= 60, "Expected >= 60 runtime OpDesc ABI checks, checked " + checked);
    }

    @Test
    void allDirectCompilerRuntimeHelpersExistWithExactDescriptor() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        Map<String, Set<String>> methods = collectStaticMethodDescriptors(Mc12111RuntimeOps.class);
        String S = abi.execStateDesc();
        String L = abi.levelDesc();
        String E = abi.entityDesc();

        Map<String, String> required = new LinkedHashMap<>();
        required.put("hasNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)Z");
        required.put("getNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("setNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;I)V");
        required.put("setNamedScoreChecked", "(" + L + "Ljava/lang/String;Ljava/lang/String;I)Z");
        required.put("resetNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("enableNamedTrigger", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("hasEntityScore", "(" + L + E + "Ljava/lang/String;)Z");
        required.put("getEntityScore", "(" + L + E + "Ljava/lang/String;)I");
        required.put("setEntityScore", "(" + L + E + "Ljava/lang/String;I)V");
        required.put("setEntityScoreChecked", "(" + L + E + "Ljava/lang/String;I)Z");
        required.put("evalPredicateInline", "(" + S + L + E + "DDDLjava/lang/Object;)Z");
        required.put("resetEntityScore", "(" + L + E + "Ljava/lang/String;)I");
        required.put("enableEntityTrigger", "(" + L + E + "Ljava/lang/String;)I");
        required.put("writeEntityLocalConstFieldNoSync", "(" + E + "Ljava/lang/Object;Ljava/lang/Object;)V");
        required.put("writeEntityLocalFieldNoSync", "(" + L + E + E + "DDDLjava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
        required.put("writeEntityFieldNoSync", "(" + L + E + "DDDLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
        required.put("modifyTag", "(" + S + L + E + "DDDLjava/lang/Object;Ljava/lang/String;Z)V");
        required.put("syncEntityLocal", "(" + E + ")V");
        required.put("commitStoreSink", "(" + L + E + "DDDLjava/lang/Object;Ljava/lang/Object;DI)V");
        required.put("resolveEntityRelation", "(" + L + E + "Ljava/lang/Object;Z)Ljava/util/List;");
        required.put("selectEntities", "(" + L + E + "DDDLjava/lang/Object;Z)Ljava/util/List;");
        required.put("selectSingleEntity", "(" + L + E + "DDDLjava/lang/Object;)" + E);
        required.put("hasAnyEntity", "(" + L + E + "DDDLjava/lang/Object;)Z");
        required.put("invokeAnnotatedCommand", "(" + S + L + "Ljava/lang/Object;Z)V");
        required.put("extractMacroArgs", "(" + L + E + "DDDLjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)[Ljava/lang/Object;");
        required.put("invokeDynamicMacro", "(" + S + L + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
        required.put("invokeTagMacro", "(" + S + L + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V");
        required.put("macroArgAsInt", "([Ljava/lang/Object;I)I");
        required.put("macroArgAsDouble", "([Ljava/lang/Object;I)D");
        required.put("macroArgAsFloat", "([Ljava/lang/Object;I)F");
        required.put("macroArgAsString", "([Ljava/lang/Object;I)Ljava/lang/String;");
        required.put("getEntityX", "(" + E + ")D");
        required.put("getEntityY", "(" + E + ")D");
        required.put("getEntityZ", "(" + E + ")D");
        required.put("getEntityYaw", "(" + E + ")F");
        required.put("getEntityPitch", "(" + E + ")F");
        required.put("storageExists", "(" + L + "Ljava/lang/Object;Ljava/lang/Object;)Z");
        required.put("entityDataExists", "(" + L + E + "DDDLjava/lang/Object;Ljava/lang/Object;)Z");

        for (Map.Entry<String, String> entry : required.entrySet()) {
            Set<String> actual = methods.get(entry.getKey());
            assertNotNull(actual, "Missing direct ABI helper Mc12111RuntimeOps." + entry.getKey());
            assertTrue(actual.contains(entry.getValue()),
                    "ABI mismatch on Mc12111RuntimeOps." + entry.getKey()
                            + ": expected " + entry.getValue() + ", found " + actual);
        }
    }

    private static Map<String, Set<String>> collectStaticMethodDescriptors(Class<?> cls) {
        Map<String, Set<String>> map = new HashMap<>();
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || !Modifier.isPublic(m.getModifiers())) continue;
            map.computeIfAbsent(m.getName(), k -> new HashSet<>()).add(Type.getMethodDescriptor(m));
        }
        return map;
    }

    private static String buildExpectedDescriptor(OpDesc desc, RuntimeAbiSpec abi) {
        StringBuilder sig = new StringBuilder("(");
        if (desc.needsState()) sig.append(abi.execStateDesc());
        if (desc.needsLevel()) sig.append(abi.levelDesc());
        if (desc.needsExecutor()) sig.append(abi.entityDesc());
        if (desc.needsPos()) sig.append("DDD");
        for (OpDesc.ArgKind ak : desc.argKinds()) {
            sig.append(switch (ak) {
                case INT -> "I";
                case DOUBLE -> "D";
                case FLOAT -> "F";
                case BOOL -> "Z";
                case STRING -> "Ljava/lang/String;";
                case ENTITY -> abi.entityDesc();
                case CONST_OBJ -> "Ljava/lang/Object;";
            });
        }
        if (desc.needsMacroContext()) {
            sig.append("[Ljava/lang/Object;Ljava/lang/Object;");
        }
        sig.append(')');
        sig.append(switch (desc.returnType()) {
            case VOID -> "V";
            case INT -> "I";
            case DOUBLE -> "D";
            case FLOAT -> "F";
            case BOOL -> "Z";
            case STRING -> "Ljava/lang/String;";
            case ENTITY -> abi.entityDesc();
            case NBT -> abi.nbtDesc();
            case VEC3, VEC2, OBJECT -> "Ljava/lang/Object;";
        });
        return sig.toString();
    }
}
