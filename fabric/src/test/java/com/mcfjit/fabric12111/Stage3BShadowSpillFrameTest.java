package com.mcfjit.fabric12111;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.commands.FunctionCommand;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Stage 3B.1 integration test suite for {@code :fabric} (MC 1.21.1–1.21.11)
 * exercising real Minecraft {@link ServerScoreboard}, {@link Objective}, {@link ObjectiveCriteria},
 * {@link ScoreRuntimeOps}, compiled HiddenClass bytecode targeting {@link ServerJitManager#ABI},
 * and Mixin target signature verification across all 8 required scenarios.
 */
class Stage3BShadowSpillFrameTest {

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

    private static final class StubServer extends DedicatedServer {
        ServerScoreboard sb;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return sb;
        }
    }

    private static final class StubLevel extends ServerLevel {
        StubServer stubServer;
        ServerScoreboard stubScoreboard;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return stubScoreboard;
        }
    }

    /**
     * Real {@link ServerScoreboard} subclass mirroring every {@code MixinScoreboard} Stage 3B
     * interceptor hook so Gradle JUnit tests (without Mixin runtime transformation) exercise
     * the exact production {@link ScoreRuntimeOps} drain &amp; criterion-filter logic.
     */
    private static final class ShadowSpillTestScoreboard extends ServerScoreboard implements ShadowSpillScoreboardAccess {
        @Nullable
        private JitExecState activeSpillState;
        int getOrCreateCalls;
        int getInfoCalls;
        int resetSingleCalls;

        ShadowSpillTestScoreboard(MinecraftServer server) {
            super(server);
        }

        @Override
        @Nullable
        public JitExecState mcfjit$getActiveSpillState() {
            return activeSpillState;
        }

        @Override
        public void mcfjit$setActiveSpillState(@Nullable JitExecState state) {
            this.activeSpillState = state;
        }

        @Override
        protected void setDirty() {
            // Headless unit test stub (no SavedData listener)
        }

        @Override
        protected void onScoreChanged(ScoreHolder holder, Objective objective, net.minecraft.world.scores.Score score) {}

        @Override
        protected void onScoreLockChanged(ScoreHolder holder, Objective objective) {}

        @Override
        public void onPlayerRemoved(ScoreHolder holder) {}

        @Override
        public void onPlayerScoreRemoved(ScoreHolder holder, Objective objective) {}

        @Override
        public ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            ScoreRuntimeOps.onScoreboardObjectiveAccess(this, objective);
            getInfoCalls++;
            return super.getPlayerScoreInfo(holder, objective);
        }

        @Override
        public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
            ScoreRuntimeOps.onScoreboardObjectiveAccess(this, objective);
            getOrCreateCalls++;
            return super.getOrCreatePlayerScore(holder, objective, forceWritable);
        }

        @Override
        public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
            ScoreRuntimeOps.onScoreboardObjectiveAccess(this, objective);
            resetSingleCalls++;
            super.resetSinglePlayerScore(holder, objective);
        }

        @Override
        public void resetAllPlayerScores(ScoreHolder holder) {
            ScoreRuntimeOps.drainIfActive(this);
            super.resetAllPlayerScores(holder);
        }

        @Override
        public Collection<PlayerScoreEntry> listPlayerScores(Objective objective) {
            ScoreRuntimeOps.onScoreboardObjectiveAccess(this, objective);
            return super.listPlayerScores(objective);
        }

        @Override
        public Object2IntMap<Objective> listPlayerScores(ScoreHolder holder) {
            ScoreRuntimeOps.drainIfActive(this);
            return super.listPlayerScores(holder);
        }

        @Override
        public void removeObjective(Objective objective) {
            ScoreRuntimeOps.drainIfActive(this);
            super.removeObjective(objective);
        }

        @Override
        public Collection<ScoreHolder> getTrackedPlayers() {
            ScoreRuntimeOps.drainIfActive(this);
            return super.getTrackedPlayers();
        }

        /** Mirrors {@code MixinScoreboard.mcfjit$beforeForAllObjectives} (super method is {@code final}). */
        void forAllObjectivesWithHook(ObjectiveCriteria criteria, ScoreHolder holder, Consumer<ScoreAccess> action) {
            ScoreRuntimeOps.onScoreboardCriteriaAccess(this, criteria);
            super.forAllObjectives(criteria, holder, action);
        }

        void resetCounters() {
            getOrCreateCalls = 0;
            getInfoCalls = 0;
            resetSingleCalls = 0;
        }
    }

    private record Env(StubServer server, ShadowSpillTestScoreboard sb, StubLevel level) {}

    private Env newEnv() {
        StubServer srv = alloc(StubServer.class);
        ShadowSpillTestScoreboard sb = new ShadowSpillTestScoreboard(srv);
        srv.sb = sb;
        serversToClean.add(srv);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        lvl.stubScoreboard = sb;
        return new Env(srv, sb, lvl);
    }

    // ---- 1-7. Full Stage 3B Runtime Scenarios on Real Minecraft ServerScoreboard ----

    @Test
    void noCallbackCoalescingCallbackReadWriteDirtyResetCleanRegAndCriterionFilter() {
        Env env = newEnv();
        ShadowSpillTestScoreboard sb = env.sb;
        StubLevel level = env.level;

        Objective dummy = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective deaths = sb.addObjective("deaths", ObjectiveCriteria.DEATH_COUNT, Component.literal("deaths"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective trig = sb.addObjective("trig", ObjectiveCriteria.TRIGGER, Component.literal("trig"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        ScoreSlot slotX = ScoreSlot.dummyNamed("#x", "pts");
        PromotedSlot psX = new PromotedSlot(0, slotX, "#x", "pts");
        ShadowSpillMeta meta = (ShadowSpillMeta) ScoreRuntimeOps.linkConstPoolEntry(
                ShadowSpillMeta.create(List.of(psX), 1L, 1L));
        ScoreHolder holderX = ScoreHolder.forNameOnly("#x");

        // Scenario 1: No-callback fast path -> 0 Scoreboard writes, callbackSeq unchanged, clean pop
        JitExecState st = new JitExecState();
        sb.resetCounters();
        int seq0 = st.callbackSeq;
        int base0 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        assertTrue(base0 >= 0);
        st.spillVals[base0] = 42;
        assertEquals(0, st.nonDummyActiveCount, "DUMMY objective must keep nonDummyActiveCount==0");
        assertSame(st, sb.mcfjit$getActiveSpillState());
        assertFalse(ScoreRuntimeOps.endShadowSpill(st, level, seq0, base0),
                "No callback -> endShadowSpill MUST return false");
        assertEquals(0, sb.getOrCreateCalls, "0 Scoreboard writes on no-callback barrier!");
        assertNull(sb.mcfjit$getActiveSpillState());
        assertEquals(0, st.spillDepth);

        // Scenario 2: Callback READ triggers drain via Scoreboard.getPlayerScoreInfo -> sees 42!
        int seq1 = st.callbackSeq;
        int base1 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[base1] = 42;
        ReadOnlyScoreInfo readInfo = sb.getPlayerScoreInfo(holderX, dummy);
        assertNotNull(readInfo);
        assertEquals(42, readInfo.value(), "Callback read MUST drain pending #x=42 first!");
        assertTrue(st.callbackSeq > seq1);
        assertNull(sb.mcfjit$getActiveSpillState());
        assertTrue(ScoreRuntimeOps.endShadowSpill(st, level, seq1, base1));

        // Scenario 3: Callback WRITE triggers drain + exact WAW ordering (#x=10 drained before mod sets 99)
        int seq2 = st.callbackSeq;
        int base2 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[base2] = 10;
        ScoreAccess modWrite = sb.getOrCreatePlayerScore(holderX, dummy);
        assertEquals(10, modWrite.get(), "Drain MUST flush 10 BEFORE mod reads/writes ScoreAccess!");
        modWrite.set(99);
        assertTrue(ScoreRuntimeOps.endShadowSpill(st, level, seq2, base2));
        assertEquals(99, sb.getPlayerScoreInfo(holderX, dummy).value());

        // Scenario 4: Dirty RESET (presentMask=0, dirtyMask=1) -> flushes as resetNamedScore, callback sees NULL!
        int seq3 = st.callbackSeq;
        int base3 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 0L);
        assertTrue(base3 >= 0);
        st.spillVals[base3] = 0;
        assertNull(sb.getPlayerScoreInfo(holderX, dummy),
                "Dirty reset (present=0, dirty=1) MUST drain via resetNamedScore so callback sees null!");
        assertTrue(ScoreRuntimeOps.endShadowSpill(st, level, seq3, base3));

        // Scenario 5: Clean register (dirtyMask=0, presentMask=1) mutated by callback -> bumps callbackSeq!
        sb.getOrCreatePlayerScore(holderX, dummy).set(10);
        int seq4 = st.callbackSeq;
        int base4 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 0L, 1L);
        assertEquals(-1, base4, "Clean register with reloadMask!=0 must attach sentinel and return -1");
        assertSame(st, sb.mcfjit$getActiveSpillState());
        sb.getOrCreatePlayerScore(holderX, dummy).set(77);
        assertTrue(ScoreRuntimeOps.endShadowSpill(st, level, seq4, base4),
                "Callback mutating clean register MUST bump callbackSeq and trigger reload!");
        assertEquals(77, sb.getPlayerScoreInfo(holderX, dummy).value());

        // Scenario 6: damage/kill non-DUMMY criterion (DEATH_COUNT) does NOT trigger drain for DUMMY-only frame!
        int seq5 = st.callbackSeq;
        int base5 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[base5] = 555;
        ScoreHolder victim = ScoreHolder.forNameOnly("Victim");
        sb.forAllObjectivesWithHook(ObjectiveCriteria.DEATH_COUNT, victim, ScoreAccess::increment);
        sb.getOrCreatePlayerScore(victim, deaths, true).increment();
        assertSame(st, sb.mcfjit$getActiveSpillState(), "DEATH_COUNT update MUST NOT drain DUMMY-only shadow frame!");
        assertEquals(seq5, st.callbackSeq, "callbackSeq MUST NOT bump on DEATH_COUNT update!");
        assertFalse(ScoreRuntimeOps.endShadowSpill(st, level, seq5, base5));
        assertEquals(77, sb.getPlayerScoreInfo(holderX, dummy).value(), "#x was never flushed mid-barrier!");
        assertEquals(2, sb.getPlayerScoreInfo(victim, deaths).value());

        // Scenario 7: Promoted non-DUMMY objective (TRIGGER) sets nonDummyActiveCount > 0 and DOES drain!
        ScoreSlot trigSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#t"), "trig", false);
        PromotedSlot psTrig = new PromotedSlot(0, trigSlot, "#t", "trig");
        ShadowSpillMeta trigMeta = ShadowSpillMeta.create(List.of(psTrig), 1L, 1L);
        int seq6 = st.callbackSeq;
        int base6 = ScoreRuntimeOps.beginShadowSpill(st, level, trigMeta, 1L, 1L);
        st.spillVals[base6] = 123;
        assertEquals(1, st.nonDummyActiveCount, "Promoted TRIGGER objective MUST increment nonDummyActiveCount!");
        ScoreAccess trigAcc = sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#t"), trig);
        assertEquals(123, trigAcc.get(), "nonDummyActiveCount>0 MUST drain on TRIGGER objective access!");
        assertTrue(ScoreRuntimeOps.endShadowSpill(st, level, seq6, base6));
        assertEquals(0, st.nonDummyActiveCount);
        assertNull(sb.mcfjit$getActiveSpillState());
    }

    // ---- 8. Nested Frames, ServerFunctionManager Drain, Unwind Scrub, & Non-Mixin Fallback ----

    @Test
    void nestedFramesServerFunctionDrainExceptionUnwindAndCompiledBytecodeFallback() throws Throwable {
        Env env = newEnv();
        ShadowSpillTestScoreboard sb = env.sb;
        StubLevel level = env.level;
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        ScoreSlot slotX = ScoreSlot.dummyNamed("#x", "pts");
        PromotedSlot psX = new PromotedSlot(0, slotX, "#x", "pts");
        ShadowSpillMeta meta = ShadowSpillMeta.create(List.of(psX), 1L, 1L);

        // Nested outer -> inner WAW + ServerFunctionManager-style drainIfActive
        JitExecState st = new JitExecState();
        int b0 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[b0] = 10;
        int b1 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[b1] = 25;
        assertEquals(2, st.spillDepth);

        ScoreRuntimeOps.drainIfActive(sb); // Mirrors MixinServerFunctionManager.execute HEAD
        assertEquals(25, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), pts).value());
        assertEquals(0, st.spillDepth);
        assertNull(sb.mcfjit$getActiveSpillState());

        // Exception unwind via JitExecState.scrub() drains & detaches with zero dangling refs
        int b2 = ScoreRuntimeOps.beginShadowSpill(st, level, meta, 1L, 1L);
        st.spillVals[b2] = 333;
        assertSame(st, sb.mcfjit$getActiveSpillState());
        st.scrub();
        assertNull(sb.mcfjit$getActiveSpillState(), "scrub() MUST detach activeSpillState on unwind!");
        assertEquals(0, st.spillDepth);
        assertNull(st.spillLevel);
        assertNull(st.spillDrainHook);
        assertEquals(333, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), pts).value(),
                "scrub() unwind MUST drain pending dirty values!");

        // Compiled HiddenClass targeting real ServerJitManager.ABI with non-mixin ServerScoreboard (-4 spill$eager fallback!)
        StubServer plainSrv = alloc(StubServer.class);
        ServerScoreboard plainSb = new ServerScoreboard(plainSrv) {
            @Override
            protected void setDirty() {}
        };
        plainSrv.sb = plainSb;
        serversToClean.add(plainSrv);
        StubLevel plainLvl = alloc(StubLevel.class);
        plainLvl.stubServer = plainSrv;
        plainLvl.stubScoreboard = plainSb;
        Objective plainPts = plainSb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        // Build a lowered function with a shadow-spill barrier (ENTITY_KILL with null target -> safe no-op!)
        List<LoweredInst> blk0 = List.of(
                new LoweredInst.WriteStateInst(new StateLoc.Score(slotX), Expr.Const.ofInt(77), 0, false, 1),
                new LoweredInst.SlotFlush(0, slotX, 2),
                new LoweredInst.IntrinsicInst(OpRegistry.ENTITY_KILL, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, false, 2),
                new LoweredInst.SlotLoad(0, slotX, 2),
                new LoweredInst.WriteStateInst(new StateLoc.Score(slotX),
                        Expr.add(new Expr.Load(new StateLoc.Score(slotX), ValueType.INT), Expr.Const.ofInt(3), ValueType.INT),
                        0, false, 3),
                new LoweredInst.Jump(1, 3)
        );
        List<LoweredInst> blk1 = List.of(
                new LoweredInst.SlotFlush(0, slotX, 4),
                new LoweredInst.ExitInst(4)
        );
        LoweredFunction lf = new LoweredFunction(
                ResourceId.of("s3b", "fabric_abi_barriers"),
                FunctionKind.PLAIN, List.of(), "fabric_abi.mcfunction",
                List.of(psX), Map.of(), 0, 0, 0, 0, 1,
                List.of(new BasicBlock(0, blk0), new BasicBlock(1, blk1)), List.of(), false
        );
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(ServerJitManager.ABI);
        CallSiteResolver noopResolver = new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return null; }
            @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return null; }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return null; }
        };
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lf, noopResolver);
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool().map(ScoreRuntimeOps::linkConstPoolEntry),
                art.entryMethodName(),
                MethodType.methodType(void.class, JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class, float.class, float.class, int.class));
        MethodHandle mh = loaded.entryHandle();

        // Run against ShadowSpillTestScoreboard (fast path: 0 mid-fn writes, 0 reloads!)
        JitExecState stFast = new JitExecState();
        sb.resetCounters();
        mh.invoke(stFast, level, null, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0);
        assertEquals(0, stFast.callbackSeq);
        assertEquals(80, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), pts).value());

        // Run against plain non-mixin ServerScoreboard (automatic -4 spill$eager fallback!)
        JitExecState stFallback = new JitExecState();
        mh.invoke(stFallback, plainLvl, null, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0);
        assertEquals(80, plainSb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), plainPts).value());
    }

    // ---- Mixin Target Signature Verification Across MC 1.21.1–1.21.11 ----

    @Test
    void allStage3BMixinTargetsExistOnRealMinecraftClasses() throws Exception {
        // Verify every Scoreboard method targeted by MixinScoreboard exists with exact signature
        assertNotNull(Scoreboard.class.getDeclaredMethod("getPlayerScoreInfo", ScoreHolder.class, Objective.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("getOrCreatePlayerScore", ScoreHolder.class, Objective.class, boolean.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("resetSinglePlayerScore", ScoreHolder.class, Objective.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("resetAllPlayerScores", ScoreHolder.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("listPlayerScores", Objective.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("listPlayerScores", ScoreHolder.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("forAllObjectives", ObjectiveCriteria.class, ScoreHolder.class, Consumer.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("removeObjective", Objective.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("getTrackedPlayers"));

        // Verify ServerFunctionManager.execute and FunctionCommand.instantiateAndQueueFunctions exist
        boolean foundExecute = false;
        for (Method m : ServerFunctionManager.class.getDeclaredMethods()) {
            if ("execute".equals(m.getName()) && m.getParameterCount() == 2) {
                foundExecute = true;
                break;
            }
        }
        assertTrue(foundExecute, "ServerFunctionManager.execute(CommandFunction, CommandSourceStack) must exist");

        boolean foundQueue = false;
        for (Method m : FunctionCommand.class.getDeclaredMethods()) {
            if ("instantiateAndQueueFunctions".equals(m.getName())) {
                foundQueue = true;
                break;
            }
        }
        assertTrue(foundQueue, "FunctionCommand.instantiateAndQueueFunctions must exist");
    }
}
