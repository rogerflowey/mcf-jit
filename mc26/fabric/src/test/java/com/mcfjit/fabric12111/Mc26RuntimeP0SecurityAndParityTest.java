package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for P0-03, P1-40, P1-41, and P1-45 in {@code mc26/:fabric}
 * across MC 26.1.2, 26.3, and 26.4.1.
 */
class Mc26RuntimeP0SecurityAndParityTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(DataComponentMap.EMPTY);
            }
        });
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
        Mc12111RuntimeOps.clearCaches();
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> cls, String name, Object val) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static CommandSourceStack makeSource(MinecraftServer server, ServerLevel level, PermissionSet perms) {
        //? if >=26.3 {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms, server, null);
        //? } else {
        //return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms,
        //        "test", Component.literal("test"), server, null);
        //? }
    }

    private static final class PermTestServer extends DedicatedServer {
        PermissionSet fnPerms = LevelBasedPermissionSet.GAMEMASTER;
        Commands testCommands;
        ServerFunctionManager testFunctions;

        PermTestServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public Commands getCommands() {
            return testCommands;
        }

        @Override
        public ServerFunctionManager getFunctions() {
            return testFunctions;
        }

        @Override
        public PermissionSet getFunctionCompilationPermissions() {
            return fnPerms;
        }
    }

    private static final class PermTestFunctions extends ServerFunctionManager {
        CommandSourceStack loopSender;

        PermTestFunctions() {
            super(null, null);
        }

        @Override
        public CommandSourceStack getGameLoopSender() {
            return loopSender;
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer srv;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, null, false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, null, false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return srv;
        }

        @Override
        public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static Marker makeMarkerAt(double x, double y, double z, Entity vehicle) {
        Marker m = alloc(Marker.class);
        setField(m, Entity.class, "position", new Vec3(x, y, z));
        if (vehicle != null) {
            setField(m, Entity.class, "vehicle", vehicle);
        }
        return m;
    }

    // =========================================================================
    // P0-03: function-permission-level & permission-scoped command cache
    // =========================================================================

    @Test
    void p0_03_functionCompilationPermissionsAndResolveEffectiveParseSource() {
        PermTestServer server = alloc(PermTestServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.srv = server;

        PermTestFunctions fns = alloc(PermTestFunctions.class);
        fns.loopSender = makeSource(server, level, LevelBasedPermissionSet.GAMEMASTER);
        server.testFunctions = fns;

        // 1. function-permission-level=0 -> compile source has ALL (level 0), NOT GAMEMASTER!
        server.fnPerms = LevelBasedPermissionSet.ALL;
        CommandSourceStack comp0 = CommandDispatchRuntimeOps.createFunctionCompileSource(server);
        assertNotNull(comp0);
        assertFalse(comp0.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER),
                "function-permission-level=0 compile source must NOT have GAMEMASTER permission!");

        JitExecState opState = new JitExecState();
        opState.baseSource = makeSource(server, level, LevelBasedPermissionSet.OWNER);
        CommandSourceStack eff0 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(opState, server, null);
        assertNotNull(eff0);
        assertFalse(eff0.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER),
                "Effective parse source on function-permission-level=0 must not escalate for op caller");

        // 2. function-permission-level=4 -> compile source has OWNER (level 4) even from level-2 #tick!
        server.fnPerms = LevelBasedPermissionSet.OWNER;
        CommandSourceStack comp4 = CommandDispatchRuntimeOps.createFunctionCompileSource(server);
        assertNotNull(comp4);
        assertTrue(comp4.permissions().hasPermission(Permissions.COMMANDS_OWNER),
                "function-permission-level=4 compile source must have OWNER permission!");

        JitExecState tickState = new JitExecState();
        tickState.baseSource = fns.loopSender; // level 2!
        CommandSourceStack eff4 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(tickState, server, null);
        assertNotNull(eff4);
        assertTrue(eff4.permissions().hasPermission(Permissions.COMMANDS_OWNER),
                "Effective parse source on function-permission-level=4 must grant OWNER for game loop sender");

        // 3. Level-0 baseSource MUST NOT escalate to OWNER!
        JitExecState lowState = new JitExecState();
        lowState.baseSource = makeSource(server, level, LevelBasedPermissionSet.ALL);
        CommandSourceStack effLow = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(lowState, server, null);
        assertNotNull(effLow);
        assertFalse(effLow.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER),
                "Level-0 baseSource must NEVER escalate to function-permission-level=4");

        // 4. Mc26ArgUnpacker.permissionCacheKey fails closed to NO_PERMISSIONS when css.permissions() == null
        CommandSourceStack nullPermCss = makeSource(server, level, null);
        assertEquals(PermissionSet.NO_PERMISSIONS, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(nullPermCss),
                "Null PermissionSet on CommandSourceStack must fail closed to NO_PERMISSIONS");

        //? if <26.4 {
        //// 5. End-to-end executeCachedCommand isolation on 26.1.2/26.3 CommandDispatcher<CommandSourceStack>
        //CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        //AtomicInteger ownerRuns = new AtomicInteger();
        //disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("title")
        //        .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_OWNER)))
        //        .executes(c -> {
        //            ownerRuns.incrementAndGet();
        //            return 44;
        //        }));
        //Commands cmds = alloc(Commands.class);
        //setField(cmds, Commands.class, "dispatcher", disp);
        //server.testCommands = cmds;
        //
        //server.fnPerms = LevelBasedPermissionSet.OWNER;
        //tickState.remainingQuota = 100;
        //CommandDispatchRuntimeOps.executeCachedCommand(tickState, level, "title", false);
        //assertTrue(tickState.lastSuccess);
        //assertEquals(44, tickState.lastResult);
        //assertEquals(1, ownerRuns.get());
        //
        //lowState.remainingQuota = 100;
        //CommandDispatchRuntimeOps.executeCachedCommand(lowState, level, "title", false);
        //assertFalse(lowState.lastSuccess, "Level-0 source must NEVER reuse cached level-4 command");
        //assertEquals(1, ownerRuns.get());
        //? }
    }

    // =========================================================================
    // P1-40: ParseContextCache uses a single immutable volatile record (no torn reads)
    // =========================================================================

    @Test
    void p1_40_parseContextCacheUsesSingleVolatileRecordFieldWithoutTornReadTriples() throws Exception {
        Class<?> cacheCls = null;
        for (Class<?> c : ServerJitManager.class.getDeclaredClasses()) {
            if ("ParseContextCache".equals(c.getSimpleName())) {
                cacheCls = c;
                break;
            }
        }
        assertNotNull(cacheCls, "ServerJitManager.ParseContextCache must exist");
        int volatileCount = 0;
        for (Field f : cacheCls.getDeclaredFields()) {
            assertNotEquals("lastPerms", f.getName(), "Separate volatile lastPerms field must be removed");
            assertNotEquals("lastFeatures", f.getName(), "Separate volatile lastFeatures field must be removed");
            assertNotEquals("lastCtx", f.getName(), "Separate volatile lastCtx field must be removed");
            if (Modifier.isVolatile(f.getModifiers())) {
                volatileCount++;
                assertTrue(f.getType().isRecord(),
                        "ParseContextCache volatile fast-path field must be an immutable Java record");
            }
        }
        assertEquals(1, volatileCount, "ParseContextCache must publish exactly 1 volatile immutable snapshot record");
    }

    // =========================================================================
    // P1-41: Fast entity Pos read applies passenger vehicle-XZ rule
    // =========================================================================

    @Test
    void p1_41_fastEntityPosReadUsesVehicleXZForRidingPassenger() {
        Marker vehicle = makeMarkerAt(100.25, 64.0, -200.75, null);
        Marker passenger = makeMarkerAt(1.0, 65.5, 2.0, vehicle);

        Tag posList = NbtRuntimeOps.tryFastReadEntityNbtPath(null, passenger, CompiledPath.parse("Pos"));
        assertInstanceOf(ListTag.class, posList);
        ListTag lt = (ListTag) posList;
        assertEquals(3, lt.size());
        assertEquals(100.25, ((DoubleTag) lt.get(0)).doubleValue(), 1e-9, "Passenger Pos[0] must use vehicle X");
        assertEquals(65.5, ((DoubleTag) lt.get(1)).doubleValue(), 1e-9, "Passenger Pos[1] must use passenger Y");
        assertEquals(-200.75, ((DoubleTag) lt.get(2)).doubleValue(), 1e-9, "Passenger Pos[2] must use vehicle Z");

        assertEquals(100.25, ((DoubleTag) NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, passenger, CompiledPath.parse("Pos[0]"))).doubleValue(), 1e-9);
        assertEquals(65.5, ((DoubleTag) NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, passenger, CompiledPath.parse("Pos[1]"))).doubleValue(), 1e-9);
        assertEquals(-200.75, ((DoubleTag) NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, passenger, CompiledPath.parse("Pos[2]"))).doubleValue(), 1e-9);
    }

    // =========================================================================
    // P1-45: MacroHolder @-selector enforces strict Vanilla syntax & zero cache pollution
    // =========================================================================

    @Test
    void p1_45_macroHolderSelectorEnforcesStrictValidationAndDoesNotPolluteSelectorCache() {
        PermTestServer server = alloc(PermTestServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.srv = server;

        ServerRuntimeCaches caches = ServerRuntimeCaches.forServer(server);
        caches.selectors.clear();

        ScoreHolder.MacroHolder mh = new ScoreHolder.MacroHolder("target");

        // Trailing garbage, newline injection, and invalid selector syntax MUST return empty list
        // AND NEVER insert into ServerRuntimeCaches.selectors!
        assertTrue(ScoreRuntimeOps.resolveScoreHolders(
                mh, level, null, 0, 0, 0, new Object[]{"@e[tag=a] trailing"}, List.of("target")).isEmpty());
        assertTrue(ScoreRuntimeOps.resolveScoreHolders(
                mh, level, null, 0, 0, 0, new Object[]{"@e\nmalicious"}, List.of("target")).isEmpty());
        assertTrue(ScoreRuntimeOps.resolveScoreHolders(
                mh, level, null, 0, 0, 0, new Object[]{"@z[invalid=1]"}, List.of("target")).isEmpty());

        assertEquals(0, caches.selectors.size(),
                "Dynamic MacroHolder @-selectors MUST NOT pollute ServerRuntimeCaches.selectors!");
    }
}
