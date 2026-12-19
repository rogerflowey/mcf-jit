package com.mcfjit.fabric1201;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies MC 1.20.1 (Java 17) ABI completeness, Java 17 bytecode generation,
 * ASM bytecode verification against {@link ServerJitManager#ABI}, NBT path operations,
 * and selector predicate parsing.
 */
class Mc1201RuntimeBridgeTest {

    private static final Set<OpDesc> ACTIVE_RUNTIME_OPS = Set.of(
            OpRegistry.ENTITY_SYNC,
            OpRegistry.ENTITY_LOCAL_SYNC,
            OpRegistry.RESOLVE_ENTITY,
            OpRegistry.ENTITY_TELEPORT,
            OpRegistry.ENTITY_TELEPORT_TO_ENTITY,
            OpRegistry.ENTITY_TELEPORT_FACING,
            OpRegistry.SUMMON_ENTITY,
            OpRegistry.ENTITY_ROTATE,
            OpRegistry.ENTITY_ROTATE_FACING,
            OpRegistry.ENTITY_KILL,
            OpRegistry.CALL_FUNCTION_PRED,
            OpRegistry.ENTITY_FIELD_READ,
            OpRegistry.SCORE_OP_COMPLEX,
            OpRegistry.SCORE_RESET_ALL,
            OpRegistry.STORAGE_ACCESS,
            OpRegistry.BLOCK_MATCHES,
            OpRegistry.BLOCK_MATCHES_DYNAMIC,
            OpRegistry.ENTITY_COUNT,
            OpRegistry.PREDICATE_EVAL,
            OpRegistry.PREDICATE_EVAL_INLINE,
            OpRegistry.ITEMS_MATCH_ENTITY,
            OpRegistry.ITEMS_MATCH_BLOCK,
            OpRegistry.CHUNK_LOADED,
            OpRegistry.PARTICLE,
            OpRegistry.PLAYSOUND,
            OpRegistry.TELLRAW,
            OpRegistry.TITLE,
            OpRegistry.MACRO_TEMPLATE_LINE,
            OpRegistry.OPAQUE_ACTION,
            OpRegistry.ANNOTATED_OPAQUE_CMD,
            OpRegistry.FACING_POS_YAW,
            OpRegistry.FACING_POS_PITCH,
            OpRegistry.FACING_ENTITY_YAW,
            OpRegistry.FACING_ENTITY_PITCH,
            OpRegistry.HAS_CHUNK,
            OpRegistry.HEIGHTMAP_Y,
            OpRegistry.BIOME_MATCHES,
            OpRegistry.BLOCKS_MATCH,
            OpRegistry.BLOCK_DATA_EXISTS,
            OpRegistry.ENTITY_DATA_GET,
            OpRegistry.ENTITY_DATA_MODIFY,
            OpRegistry.ENTITY_DATA_REMOVE,
            OpRegistry.BLOCK_DATA_GET,
            OpRegistry.BLOCK_DATA_MODIFY,
            OpRegistry.BLOCK_DATA_REMOVE,
            OpRegistry.ITEM_ENTITY_OP,
            OpRegistry.WORLD_RANDOM,
            OpRegistry.WORLD_TIME_QUERY,
            OpRegistry.PRED_DAY_TIME,
            OpRegistry.PRED_WEATHER_RAINING,
            OpRegistry.PRED_WEATHER_THUNDERING,
            OpRegistry.PRED_RANDOM_CHANCE,
            OpRegistry.PRED_ROUND_SCALED,
            OpRegistry.PRED_BIOME_MATCHES,
            OpRegistry.PRED_BLOCK_MATCHES,
            OpRegistry.PRED_LIGHT_LEVEL,
            OpRegistry.PRED_CAN_SEE_SKY,
            OpRegistry.PRED_IS_SMOKEY,
            OpRegistry.PRED_ENTITY_TYPE,
            OpRegistry.PRED_ENTITY_FLAGS,
            OpRegistry.PRED_ENTITY_NBT,
            OpRegistry.PRED_ENTITY_DISTANCE,
            OpRegistry.PRED_PLAYER_GAMEMODE,
            OpRegistry.PRED_ENTITY_EFFECTS,
            OpRegistry.DIM_COORD_SCALE,
            OpRegistry.ENTITY_DIMENSION_ID,
            OpRegistry.ANCHOR_EYE_OFFSET
    );

    @Test
    void allActiveOpRegistryDescriptorsMatchMc1201RuntimeOpsExactAbi() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        Map<String, Set<String>> methodDescriptors = collectStaticMethodDescriptors(Mc1201RuntimeOps.class);

        for (OpDesc desc : ACTIVE_RUNTIME_OPS) {
            String expectedSig = buildExpectedDescriptor(desc, abi);
            Set<String> actualSigs = methodDescriptors.get(desc.abiMethodName());
            assertNotNull(actualSigs, "Missing static method on Mc1201RuntimeOps for OpDesc " + desc.name()
                    + " (" + desc.abiMethodName() + expectedSig + ")");
            assertTrue(actualSigs.contains(expectedSig),
                    "Descriptor mismatch on Mc1201RuntimeOps." + desc.abiMethodName()
                            + " for " + desc.name() + ": expected " + expectedSig + " but found " + actualSigs);
        }
    }

    @Test
    void allDirectCompilerRuntimeHelpersExistWithExactDescriptor() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        Map<String, Set<String>> methods = collectStaticMethodDescriptors(Mc1201RuntimeOps.class);
        String S = abi.execStateDesc();
        String L = abi.levelDesc();
        String E = abi.entityDesc();

        Map<String, String> required = new LinkedHashMap<>();
        required.put("hasNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)Z");
        required.put("getNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("setNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;I)V");
        required.put("resetNamedScore", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("enableNamedTrigger", "(" + L + "Ljava/lang/String;Ljava/lang/String;)I");
        required.put("hasEntityScore", "(" + L + E + "Ljava/lang/String;)Z");
        required.put("getEntityScore", "(" + L + E + "Ljava/lang/String;)I");
        required.put("setEntityScore", "(" + L + E + "Ljava/lang/String;I)V");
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
            assertNotNull(actual, "Missing direct ABI helper Mc1201RuntimeOps." + entry.getKey());
            assertTrue(actual.contains(entry.getValue()),
                    "ABI mismatch on Mc1201RuntimeOps." + entry.getKey()
                            + ": expected " + entry.getValue() + ", found " + actual);
        }
    }

    @Test
    void compiledBytecodeTargetsJava17AndPassesAsmVerifier() {
        String fnSource = """
                scoreboard players set $acc math 0
                scoreboard players set $i math 10
                execute if score $i math matches 1.. run scoreboard players add $acc math 5
                execute positioned ^ ^ ^1 if block ~ ~ ~ minecraft:air run scoreboard players add $acc math 1
                execute as @e[tag=bench,nbt={OnGround:1b}] at @s run tp @s ~ ~1 ~
                give @p minecraft:stone 1
                effect give @s minecraft:speed 30 1 true
                setblock ~ ~ ~ minecraft:air
                schedule function test:delayed 5t
                data modify storage test:mem x set value 42
                return 7
                """;
        ResourceId fnId = ResourceId.parse("test:comprehensive");
        Map<String, ObjectiveKind> objs = Map.of("math", ObjectiveKind.DUMMY);
        IrFunction parsed = new McFunctionParser().parseFunction(fnId, fnSource, objs);
        IrPack pack = IrPassPipeline.allEnabled().run(
                IrPack.builder().objectiveKind("math", ObjectiveKind.DUMMY).addFunction(parsed).build());
        IrFunction optFn = pack.function(fnId);
        assertNotNull(optFn);

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis live = new ContextLivenessAnalysis(pack, ea);
        SelectorAliasAnalysis.SnapshotAnalysis snaps = SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, ea);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(ServerJitManager.ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

        CallSiteResolver stubResolver = new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId target) {
                return new MutableCallSite(ServerJitManager.ABI.plainMethodType());
            }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId target) {
                return new MutableCallSite(ServerJitManager.ABI.macroMethodType());
            }
            @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) {
                return new MutableCallSite(ServerJitManager.ABI.plainMethodType());
            }
        };

        McfBytecodeCompiler.CompiledArtifact artifact = compiler.compileFunction(
                optFn, pack, new SemanticToCfgLowerer(true), ea, live, snaps, stubResolver);
        byte[] bytes = artifact.bytecode();

        // Check classfile major version == 61 (Java 17)
        int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
        assertEquals(61, major, "Generated JIT hidden class must target Java 17 (classfile major 61)");

        // Run ASM CheckClassAdapter verification
        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(bytes), Mc1201RuntimeBridgeTest.class.getClassLoader(), false, new PrintWriter(sw));
        assertTrue(sw.toString().isEmpty(), "ASM CheckClassAdapter reported errors:\n" + sw);
    }

    @Test
    void compiledPredicateTargetsJava17AndPassesAsmVerifier() {
        String predJson = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    { "condition": "minecraft:weather_check", "raining": false },
                    { "condition": "minecraft:entity_properties", "entity": "this",
                      "predicate": { "flags": { "is_on_ground": true } } }
                  ]
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(
                predJson, null, Map.of(), PredicateLowerer.ContextMode.COMMAND);
        assertTrue(lr.fullyNative());

        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);
        PredicateBytecodeCompiler.CompiledPredicateArtifact compiled = predCompiler.compile("test_pred", lr.expr());
        byte[] bytes = compiled.bytecode();
        int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
        assertEquals(61, major, "Generated predicate hidden class must target Java 17 (classfile major 61)");

        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(bytes), Mc1201RuntimeBridgeTest.class.getClassLoader(), false, new PrintWriter(sw));
        assertTrue(sw.toString().isEmpty(), "ASM CheckClassAdapter reported predicate errors:\n" + sw);
    }

    @Test
    void compiledModulesHaveJava17ClassfileMajorVersion() throws Exception {
        for (Class<?> cls : List.of(IrOp.class, McfBytecodeCompiler.class, Mc1201RuntimeOps.class, ServerJitManager.class)) {
            String res = "/" + cls.getName().replace('.', '/') + ".class";
            try (InputStream is = cls.getResourceAsStream(res)) {
                assertNotNull(is, "Missing class resource " + res);
                byte[] header = is.readNBytes(8);
                int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
                assertEquals(61, major, cls.getName() + " should have Java 17 classfile major version 61");
            }
        }
    }

    @Test
    void nbtPathTraversalAndMutationParity() {
        CompoundTag root = new CompoundTag();
        assertTrue(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("a.b"), StorageOpKind.SET, IntTag.valueOf(42), 0));
        assertEquals(42, ((IntTag) Mc1201RuntimeOps.readMcTagPath(root, CompiledPath.parse("a.b"))).getAsInt());

        // Setting identical value returns false (Vanilla parity)
        assertFalse(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("a.b"), StorageOpKind.SET, IntTag.valueOf(42), 0));

        // Append / prepend / insert
        assertTrue(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"), StorageOpKind.APPEND, IntTag.valueOf(10), 0));
        assertTrue(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"), StorageOpKind.PREPEND, IntTag.valueOf(5), 0));
        assertTrue(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"), StorageOpKind.INSERT, IntTag.valueOf(7), 1));
        assertEquals(3, Mc1201RuntimeOps.mcTagDataGetResult(Mc1201RuntimeOps.readMcTagPath(root, CompiledPath.parse("items")), 1.0));
        assertEquals(7, ((IntTag) Mc1201RuntimeOps.readMcTagPath(root, CompiledPath.parse("items[1]"))).getAsInt());

        // Out-of-range insert rejected without clamping
        assertFalse(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"), StorageOpKind.INSERT, IntTag.valueOf(99), 10));

        // Merge into non-compound rejected
        CompoundTag patch = new CompoundTag();
        patch.putInt("k", 1);
        assertFalse(Mc1201RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("a.b"), StorageOpKind.MERGE, patch, 0));

        // Remove
        assertTrue(Mc1201RuntimeOps.removeMcTagPath(root, CompiledPath.parse("a.b")));
        assertNull(Mc1201RuntimeOps.readMcTagPath(root, CompiledPath.parse("a.b")));
    }

    @Test
    void selectorPredicateParsingWorks() {
        PredicateRuntimeBridge.SelectorPredicateFilter pos = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:check");
        assertNotNull(pos);
        assertFalse(pos.negated());
        assertEquals(ResourceId.parse("demo:check"), pos.predId());

        PredicateRuntimeBridge.SelectorPredicateFilter neg = PredicateRuntimeBridge.tryParseSelectorPredicate("!demo:check");
        assertNotNull(neg);
        assertTrue(neg.negated());
        assertEquals(ResourceId.parse("demo:check"), neg.predId());

        assertNull(PredicateRuntimeBridge.tryParseSelectorPredicate("{condition:\"minecraft:weather_check\"}"));
    }

    // ---- Helpers ----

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
