package com.mcfjit.fabric12111;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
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
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Promoted-score barrier parity &amp; Mixin target signature verification suite for {@code :fabric}
 * (MC 1.20.4–1.21.11) exercising real Minecraft {@link ServerScoreboard}, {@link Objective},
 * {@link ScoreRuntimeOps}, and compiled HiddenClass bytecode targeting {@link ServerJitManager#ABI}.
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
            super(null, null, null, null, null, null,
                    //? if <1.21.9 {
                    //null,
                    //? }
                    false, 0L, List.of(), false, null);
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

    @Test
    void compiledPromotedScoreFlushAndReloadAcrossBarrierOnRealServerScoreboard() throws Throwable {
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

        ScoreSlot slotX = ScoreSlot.dummyNamed("#x", "pts");
        PromotedSlot psX = new PromotedSlot(0, slotX, "#x", "pts");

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

        JitExecState st = new JitExecState();
        mh.invoke(st, plainLvl, null, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0);
        assertEquals(80, plainSb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), plainPts).value());
    }

    @Test
    void allActiveScoreboardAndFunctionMixinTargetsExistOnRealMinecraftClasses() throws Exception {
        assertNotNull(Scoreboard.class.getDeclaredMethod("resetSinglePlayerScore", ScoreHolder.class, Objective.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("resetAllPlayerScores", ScoreHolder.class));
        assertNotNull(Scoreboard.class.getDeclaredMethod("removeObjective", Objective.class));
        assertNotNull(ServerScoreboard.class.getDeclaredMethod("onObjectiveAdded", Objective.class));
        assertNotNull(ServerScoreboard.class.getDeclaredMethod("onObjectiveRemoved", Objective.class));

        boolean foundFnExecute = false;
        for (Method m : ServerFunctionManager.class.getDeclaredMethods()) {
            if ("execute".equals(m.getName()) && m.getParameterCount() == 2) {
                foundFnExecute = true;
                break;
            }
        }
        assertTrue(foundFnExecute, "ServerFunctionManager.execute target must exist");

        boolean foundFnCmd = false;
        for (Method m : FunctionCommand.class.getDeclaredMethods()) {
            if ("instantiateAndQueueFunctions".equals(m.getName())) {
                foundFnCmd = true;
                break;
            }
        }
        assertTrue(foundFnCmd, "FunctionCommand.instantiateAndQueueFunctions target must exist");
    }
}
