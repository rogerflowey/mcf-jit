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
import net.minecraft.SharedConstants;
import net.minecraft.nbt.*;
import net.minecraft.server.Bootstrap;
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

    /** Compiler-inlined score intrinsics lowered directly by {@code McfBytecodeCompiler}. */
    private static final Set<String> COMPILER_INLINED_OPS = Set.of(
            "score.get", "score.reset", "score.enable", "score.div", "score.mod", "score.swap"
    );

    @Test
    void allRegisteredOpRegistryDescriptorsMatchMc1201RuntimeOpsExactAbi() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        Map<String, Set<String>> methodDescriptors = collectStaticMethodDescriptors(Mc1201RuntimeOps.class);
        Map<String, OpDesc> allOps = OpRegistry.all();
        assertTrue(allOps.size() >= 65, "Expected populated OpRegistry, got " + allOps.size());

        int checked = 0;
        for (OpDesc desc : allOps.values()) {
            if (COMPILER_INLINED_OPS.contains(desc.name())) continue;
            String expectedSig = buildExpectedDescriptor(desc, abi);
            Set<String> actualSigs = methodDescriptors.get(desc.abiMethodName());
            assertNotNull(actualSigs, "Missing public static method on Mc1201RuntimeOps for OpDesc " + desc.name()
                    + " (" + desc.abiMethodName() + expectedSig + ")");
            assertTrue(actualSigs.contains(expectedSig),
                    "Descriptor mismatch on Mc1201RuntimeOps." + desc.abiMethodName()
                            + " for " + desc.name() + ": expected " + expectedSig + " but found " + actualSigs);
            checked++;
        }
        assertTrue(checked >= 60, "Expected >= 60 runtime OpDesc ABI checks, checked " + checked);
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

    @Test
    void p0ToP4SelectorFastPathAndNbtMatchKeyExtractionWorkCleanly() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // P0: root compound filter key extraction for execute if/unless data entity
        assertEquals(Set.of("ActiveEffects"), Mc1201RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{ActiveEffects:[{Id:5b}]}")));
        assertEquals(Set.of("OnGround", "Health"), Mc1201RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{OnGround:1b,Health:20.0f}")));
        assertEquals(Set.of("Filter", "Xp"), Mc1201RuntimeOps.extractTopLevelKeysForMatch(
                CompiledPath.parse("{Filter:1}.Xp")));
        assertEquals(Set.of(), Mc1201RuntimeOps.extractTopLevelKeysForMatch(CompiledPath.parse("{}")));

        // P1: SelectorPlan inline epoch cache + expanded fastPath clauses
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
                "@e[type=#minecraft:skeletons,tag=!checked]"
        };
        for (String raw : fastSelectors) {
            var plan = SelectorPlan.parse(raw);
            var cs1 = Mc1201RuntimeOps.compileSelector(plan);
            assertTrue(cs1.fastPath, "Expected fastPath=true for selector: " + raw);
            assertSame(cs1, plan.runtimeCache, "Expected inline SelectorPlan cache populated for: " + raw);
            assertSame(cs1, Mc1201RuntimeOps.compileSelector(plan), "Expected inline epoch cache hit for: " + raw);
        }

        // Verify clearCaches() invalidates SelectorPlan inline epoch cache cleanly
        var plan = SelectorPlan.parse("@e[tag=foo]");
        var before = Mc1201RuntimeOps.compileSelector(plan);
        long oldEpoch = plan.runtimeCacheEpoch;
        Mc1201RuntimeOps.clearCaches();
        var after = Mc1201RuntimeOps.compileSelector(plan);
        assertNotSame(before, after, "clearCaches() must invalidate inline SelectorPlan cache via epoch bump");
        assertTrue(plan.runtimeCacheEpoch > oldEpoch);
    }

    private static class UnloadedGuardServerLevel1201 extends ServerLevel {
        final java.util.concurrent.atomic.AtomicInteger blockEntityCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger blockStateCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger getChunkCalls = new java.util.concurrent.atomic.AtomicInteger();
        net.minecraft.server.ServerScoreboard stubScoreboard;

        UnloadedGuardServerLevel1201() {
            super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
        }

        @Override public boolean hasChunk(int cx, int cz) { return false; }
        @Override public boolean isInWorldBounds(net.minecraft.core.BlockPos pos) { return true; }
        @Override public boolean isOutsideBuildHeight(int y) { return false; }
        @Override public boolean isLoaded(net.minecraft.core.BlockPos pos) { return false; }
        @Override public boolean canSeeSky(net.minecraft.core.BlockPos pos) { return true; }
        @Override public net.minecraft.server.level.ServerChunkCache getChunkSource() { return null; }
        @Override public net.minecraft.server.ServerScoreboard getScoreboard() { return stubScoreboard; }

        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(net.minecraft.core.BlockPos pos) {
            blockEntityCalls.incrementAndGet();
            throw new AssertionError("getBlockEntity must NEVER be called on unloaded pos " + pos);
        }

        @Override
        public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
            blockStateCalls.incrementAndGet();
            throw new AssertionError("getBlockState must NEVER be called on unloaded pos " + pos);
        }

        @Override
        public net.minecraft.world.level.chunk.LevelChunk getChunk(int cx, int cz) {
            getChunkCalls.incrementAndGet();
            throw new AssertionError("getChunk must NEVER be called on unloaded chunk");
        }
    }

    @Test
    void universalFixes_unloadedChunkGuard_readOnlyScoreboard_predicateEpochCache() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        java.lang.reflect.Field uf = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) uf.get(null);

        UnloadedGuardServerLevel1201 level = (UnloadedGuardServerLevel1201) unsafe.allocateInstance(UnloadedGuardServerLevel1201.class);
        for (String fn : new String[]{"blockEntityCalls", "blockStateCalls", "getChunkCalls"}) {
            java.lang.reflect.Field fld = UnloadedGuardServerLevel1201.class.getDeclaredField(fn);
            fld.setAccessible(true);
            fld.set(level, new java.util.concurrent.atomic.AtomicInteger());
        }

        // Fix #1: Unloaded chunk guard across all block / blockEntity paths (P0-6 tri-state -1 sentinel)
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        assertEquals(-1, Mc1201RuntimeOps.blockDataExists(level, 29965, 88, 30022, CompiledPath.ROOT));
        assertEquals(-1, Mc1201RuntimeOps.checkBlockItems(level, 29965, 88, 30022, "container.0", "minecraft:stone"));
        state.lastSuccess = true; state.lastResult = 55;
        Mc1201RuntimeOps.blockDataGet(state, level, 29965, 88, 30022, CompiledPath.ROOT, false, 1.0);
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        state.lastSuccess = true; state.lastResult = 55;
        Mc1201RuntimeOps.blockDataModify(state, level, null, 0, 0, 0, 29965, 88, 30022,
                CompiledPath.parse("x"), 0, 0, new NbtValueExpr.Literal(new NbtValue.NbtInt(1)), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        state.lastSuccess = true; state.lastResult = 55;
        Mc1201RuntimeOps.blockDataRemove(state, level, 29965, 88, 30022, CompiledPath.parse("x"));
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        assertFalse(Mc1201RuntimeOps.checkBlock(state, level, 29965, 88, 30022, BlockMatcher.parse("minecraft:stone")));
        // P1-5: predCanSeeSky delegates directly to level.canSeeSky(bp) without loading chunks
        assertTrue(PredicateRuntimeBridge.predCanSeeSky(level, 29965, 88, 30022));
        assertEquals(0, level.blockEntityCalls.get());
        assertEquals(0, level.blockStateCalls.get());
        assertEquals(0, level.getChunkCalls.get());

        // Fix #2: Read-only scoreboard guard + reset allowed
        net.minecraft.server.MinecraftServer dummyServer =
                (net.minecraft.server.MinecraftServer) unsafe.allocateInstance(net.minecraft.server.dedicated.DedicatedServer.class);
        net.minecraft.server.ServerScoreboard sb = new net.minecraft.server.ServerScoreboard(dummyServer);
        var roObj = sb.addObjective("ro_health", net.minecraft.world.scores.criteria.ObjectiveCriteria.HEALTH,
                net.minecraft.network.chat.Component.literal("Health"),
                net.minecraft.world.scores.criteria.ObjectiveCriteria.RenderType.HEARTS);
        sb.addObjective("rw_dummy", net.minecraft.world.scores.criteria.ObjectiveCriteria.DUMMY,
                net.minecraft.network.chat.Component.literal("Dummy"),
                net.minecraft.world.scores.criteria.ObjectiveCriteria.RenderType.INTEGER);
        level.stubScoreboard = sb;

        assertTrue(roObj.getCriteria().isReadOnly());
        assertFalse(Mc1201RuntimeOps.setNamedScoreChecked(level, "#p", "ro_health", 10));
        assertFalse(Mc1201RuntimeOps.hasNamedScore(level, "#p", "ro_health"));
        assertTrue(Mc1201RuntimeOps.setNamedScoreChecked(level, "#p", "rw_dummy", 42));
        assertEquals(42, Mc1201RuntimeOps.getNamedScore(level, "#p", "rw_dummy"));
        sb.getOrCreatePlayerScore("#p", roObj).setScore(7);
        assertEquals(1, Mc1201RuntimeOps.resetNamedScore(level, "#p", "ro_health"));
        assertFalse(Mc1201RuntimeOps.hasNamedScore(level, "#p", "ro_health"));

        // P0-4: MC 1.20.1 execute store score PERMITS writing to read-only criteria (matching Score.setScore)
        Mc1201RuntimeOps.commitStoreSink(level, null, 0, 64, 0,
                new StateLoc.Score(new ScoreSlot(ScoreHolder.parse("#probe"), "ro_health", false)),
                NumericType.INT, 1.0, 123);
        assertEquals(123, Mc1201RuntimeOps.getNamedScore(level, "#probe", "ro_health"),
                "P0-4: MC 1.20.1 execute store score must permit writing to read-only objective");
        assertFalse(Mc1201RuntimeOps.isObjectiveWritable(level, "ro_health"));
        assertTrue(Mc1201RuntimeOps.isObjectiveWritable(level, "rw_dummy"));

        // P0-1: releaseState() clears cachedCss
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        JitExecState pooled = mgr.borrowState(null);
        pooled.cachedCss = new Object();
        pooled.cachedCssLevel = level;
        pooled.cachedCssExec = new Object();
        pooled.cachedCssCustomName = net.minecraft.network.chat.Component.literal("X");
        mgr.releaseState(pooled);
        assertNull(pooled.cachedCss);
        assertNull(pooled.cachedCssLevel);
        assertNull(pooled.cachedCssExec);
        assertNull(pooled.cachedCssCustomName);
        ServerJitManager.shutdown(dummyServer);

        // P0-2: Direct leaf allowlist rejects reentrant / advancement / modded commands
        assertFalse(Mc1201RuntimeOps.isDirectLeafSafeRoot("advancement grant @s only demo:foo"));
        assertFalse(Mc1201RuntimeOps.isDirectLeafSafeRoot("give @s minecraft:stone"));
        assertTrue(Mc1201RuntimeOps.isDirectLeafSafeRoot("particle minecraft:flame ~ ~ ~ 0 0 0 0 1"));

        // P0-3 & P1-4: team= rejects non-living Marker on 1.20.1; @s matches dead executor
        net.minecraft.world.entity.Entity deadMarker =
                (net.minecraft.world.entity.Entity) unsafe.allocateInstance(net.minecraft.world.entity.Marker.class);
        java.lang.reflect.Field remField = net.minecraft.world.entity.Entity.class.getDeclaredField("removalReason");
        remField.setAccessible(true);
        remField.set(deadMarker, net.minecraft.world.entity.Entity.RemovalReason.KILLED);
        assertFalse(deadMarker.isAlive());
        assertTrue(Mc1201RuntimeOps.hasAnyEntity(level, deadMarker, 0, 64, 0, SelectorPlan.parse("@s")),
                "P1-4: @s must match dead executor on 1.20.1");
        assertFalse(Mc1201RuntimeOps.hasAnyEntity(level, deadMarker, 0, 64, 0, SelectorPlan.parse("@s[team=]")),
                "P0-3: team= selector must reject non-LivingEntity Marker on 1.20.1");

        // P1-6: MC 1.20.1 predPlayerInput ignores unknown input and matches any ServerPlayer
        net.minecraft.server.level.ServerPlayer dummyPlayer =
                (net.minecraft.server.level.ServerPlayer) unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer.class);
        assertTrue(PredicateRuntimeBridge.predPlayerInput(dummyPlayer,
                com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP));
        assertFalse(PredicateRuntimeBridge.predPlayerInput(deadMarker,
                com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP));

        // Fix #4: PredicateCacheSlot & SelectorPredicateFilter epoch inline cache + reload invalidation + NOT_FOUND
        PredicateRuntimeBridge.clearCaches();
        long epoch1 = PredicateRuntimeBridge.reloadEpoch();
        PredicateCacheSlot badSlot = new PredicateCacheSlot("{\"condition\":\"nonexistent:missing_pred\"}");
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) badSlot));
        assertEquals(epoch1, badSlot.runtimeCacheEpoch);
        assertSame(PredicateRuntimeBridge.NOT_FOUND, badSlot.runtimeCache);

        PredicateRuntimeBridge.clearCaches();
        long epoch2 = PredicateRuntimeBridge.reloadEpoch();
        assertTrue(epoch2 > epoch1);
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) badSlot));
        assertEquals(epoch2, badSlot.runtimeCacheEpoch);

        var sf1 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        var sf2 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        assertNotNull(sf1);
        assertEquals(sf1, sf2);
        sf1.cachedEpoch = epoch2;
        sf1.cachedEntry = new Object();
        assertEquals(sf1, sf2);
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
