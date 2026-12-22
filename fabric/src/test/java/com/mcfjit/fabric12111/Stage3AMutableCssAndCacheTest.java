package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.command.LazyCommandSourceNames;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Stage 3A test suite for {@code :fabric} (MC 1.21.1–1.21.11):
 * <ol>
 *   <li>{@code MixinCommandSourceStack} lazy names + chaining + {@code withEntity(null)} parity.</li>
 *   <li>{@link MutableCssView} getter parity, {@link Vec3}/{@link Vec2} immutability, Copy-on-Escape
 *       {@code with*()}/{@code facing()}, chat/modded command snapshot protection,
 *       {@code LEAF_WATERMARK} reentrant depth pool isolation &amp; overflow fallback, and
 *       {@link JitExecState#scrub()} reference clearing.</li>
 *   <li>1-slot {@link CommandContext} reuse on {@code LinkedVanillaAction} + 1-slot
 *       {@code lastAllowedPermSrc} reuse + dynamic {@code function-permission-level} invalidation (p0_03).</li>
 *   <li>Stage 3A.4 {@code setblock} -&gt; {@code if block} reads updated {@code BlockState} with zero
 *       chunk-section cache miss.</li>
 *   <li>Black-box {@link EntitySelector} ({@code !cs.fastPath}) executing via {@link MutableCssView}
 *       with exact Vanilla parity and post-call scrubbing.</li>
 * </ol>
 */
class Stage3AMutableCssAndCacheTest {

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

    private static CommandSourceStack makeSource(MinecraftServer server, ServerLevel level, int permLevel, boolean silent) {
        //? if >=1.21.11 {
        PermissionSet perms = switch (permLevel) {
            case 0 -> LevelBasedPermissionSet.ALL;
            case 1 -> LevelBasedPermissionSet.MODERATOR;
            case 2 -> LevelBasedPermissionSet.GAMEMASTER;
            case 3 -> LevelBasedPermissionSet.ADMIN;
            default -> LevelBasedPermissionSet.OWNER;
        };
        CommandSourceStack css = new CommandSourceStack(CommandSource.NULL, new Vec3(1, 2, 3), new Vec2(10f, 20f),
                level, perms, "Server", Component.literal("Server"), server, null);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(CommandSource.NULL, new Vec3(1, 2, 3), new Vec2(10f, 20f),
        //        level, permLevel, "Server", Component.literal("Server"), server, null);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static final class StubEntity extends Marker {
        String plain;
        Component display;
        AtomicInteger displayCalls;

        StubEntity() {
            super(null, null);
        }

        //? if >=1.21.11 {
        @Override
        public String getPlainTextName() {
            return plain;
        }
        //? }

        @Override
        public Component getName() {
            return Component.literal(plain);
        }

        @Override
        public Component getDisplayName() {
            if (displayCalls != null) displayCalls.incrementAndGet();
            return display;
        }

        @Override
        public Component getCustomName() {
            return null;
        }
    }

    private static StubEntity newEntity(String name) {
        StubEntity e = alloc(StubEntity.class);
        e.plain = name;
        e.display = Component.literal("[" + name + "]");
        e.displayCalls = new AtomicInteger();
        return e;
    }

    private static final class TestServer extends DedicatedServer {
        int functionPermLevel = 2;
        Commands testCommands;
        ServerFunctionManager testFunctions;
        ServerScoreboard testScoreboard;
        RegistryAccess.Frozen testRegAccess;

        TestServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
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
        public Set<ResourceKey<Level>> levelKeys() {
            return Set.of(Level.OVERWORLD);
        }

        @Override
        public String[] getPlayerNames() {
            return new String[]{"Alice", "Bob"};
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return testScoreboard;
        }

        @Override
        public RegistryAccess.Frozen registryAccess() {
            return testRegAccess != null ? testRegAccess : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }

        //? if >=1.21.11 {
        @Override
        public PermissionSet getFunctionCompilationPermissions() {
            return switch (functionPermLevel) {
                case 0 -> LevelBasedPermissionSet.ALL;
                case 1 -> LevelBasedPermissionSet.MODERATOR;
                case 2 -> LevelBasedPermissionSet.GAMEMASTER;
                case 3 -> LevelBasedPermissionSet.ADMIN;
                default -> LevelBasedPermissionSet.OWNER;
            };
        }
        //? } else {
        //@Override
        //public int getFunctionCompilationLevel() {
        //    return functionPermLevel;
        //}
        //? }
    }

    private static final class TestFunctions extends ServerFunctionManager {
        CommandSourceStack loopSender;
        AtomicInteger loopSenderCalls;
        boolean allocateFresh;

        TestFunctions() {
            super(null, null);
        }

        @Override
        public CommandSourceStack getGameLoopSender() {
            if (loopSenderCalls != null) loopSenderCalls.incrementAndGet();
            if (allocateFresh && loopSender != null) {
                // Emulate real Vanilla getGameLoopSender() allocating a new CommandSourceStack every call!
                return loopSender.withPosition(new Vec3(0, 0, loopSenderCalls != null ? loopSenderCalls.get() : 1));
            }
            return loopSender;
        }
    }

    private static final class StubChunkCache extends ServerChunkCache {
        LevelChunk singleChunk;
        int chunkX;
        int chunkZ;
        AtomicInteger getChunkNowCalls;

        StubChunkCache() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null, null);
            //? }
        }

        @Override
        public LevelChunk getChunkNow(int cx, int cz) {
            if (getChunkNowCalls != null) getChunkNowCalls.incrementAndGet();
            if (cx == chunkX && cz == chunkZ) {
                return singleChunk;
            }
            return null;
        }
    }

    private static final class StubChunk extends LevelChunk {
        LevelChunkSection[] sectionsArr;
        int minSectionY;
        FullChunkStatus status = FullChunkStatus.ENTITY_TICKING;

        StubChunk() {
            super(null, null);
        }

        @Override
        public FullChunkStatus getFullStatus() {
            return status;
        }

        @Override
        public int getSectionIndex(int y) {
            return (y >> 4) - minSectionY;
        }

        @Override
        public LevelChunkSection[] getSections() {
            return sectionsArr;
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer srv;
        ServerChunkCache chunkCache;

        StubLevel() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, false, 0L, null, false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, null, false, null);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return srv;
        }

        @Override
        public FeatureFlagSet enabledFeatures() {
            return FeatureFlags.VANILLA_SET;
        }

        @Override
        public boolean isOutsideBuildHeight(int y) {
            return y < -64 || y >= 320;
        }

        @Override
        public ServerChunkCache getChunkSource() {
            return chunkCache;
        }
    }

    private static CommandDispatchRuntimeOps.LinkedVanillaAction linkCommand(
            CommandDispatcher<CommandSourceStack> disp, CommandSourceStack parseSrc, String rawCmd
    ) {
        ParseResults<CommandSourceStack> parsed = disp.parse(rawCmd, parseSrc);
        ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(rawCmd)).orElseThrow();
        VanillaCommandPayload payload = VanillaCommandPayload.forPlain(null, chain, rawCmd);
        return new CommandDispatchRuntimeOps.LinkedVanillaAction(payload);
    }

    // =========================================================================
    // 1. Lazy names helper parity check
    // =========================================================================

    @Test
    void test1_lazyCommandSourceNamesSentinelAndNullParity() {
        StubEntity e = newEntity("Scout");
        assertNotSame("", LazyCommandSourceNames.LAZY_TEXT_SENTINEL);
        assertEquals("Scout", LazyCommandSourceNames.computeTextName(e));
        assertEquals(Component.literal("[Scout]"), LazyCommandSourceNames.computeDisplayName(e));
        assertEquals(1, e.displayCalls.get());
        assertEquals("", LazyCommandSourceNames.computeTextName(null));
        assertEquals(Component.empty(), LazyCommandSourceNames.computeDisplayName(null));
    }

    // =========================================================================
    // 2. MutableCssView getter parity, Vec3/Vec2 immutability, Copy-on-Escape,
    //    chat/modded protection, reentrant watermark pool & scrub()
    // =========================================================================

    @Test
    void test2_mutableCssViewParityImmutabilityCopyOnEscapeAndScrub() throws Exception {
        TestServer srv = alloc(TestServer.class);
        srv.functionPermLevel = 2;
        serversToClean.add(srv);
        StubLevel level = alloc(StubLevel.class);
        level.srv = srv;
        ServerScoreboard sb = alloc(ServerScoreboard.class);
        setField(sb, net.minecraft.world.scores.Scoreboard.class, "teamsByName",
                new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>());
        srv.testScoreboard = sb;

        CommandSourceStack base = makeSource(srv, level, 3, true);
        StubEntity e1 = newEntity("Alpha");
        StubEntity e2 = newEntity("Beta");

        MutableCssView view = new MutableCssView();
        CommandResultCallback cb = (ok, v) -> {};
        view.update(base, level, e1, 10.5, 64.0, -22.25, 45.0f, -15.0f, 1, cb);

        // Lazy displayName/textName NOT invoked during update()!
        assertEquals(0, e1.displayCalls.get(), "MutableCssView.update() must not eagerly compute displayName");

        // Compare EVERY getter against materialized Vanilla snapshot
        CommandSourceStack snap = view.materializeImmutableSnapshot();
        assertFalse(snap instanceof MutableCssView, "Snapshot must be a clean immutable Vanilla CommandSourceStack");
        assertEquals(snap.getPosition(), view.getPosition());
        assertEquals(snap.getRotation().x, view.getRotation().x);
        assertEquals(snap.getRotation().y, view.getRotation().y);
        assertSame(level, view.getLevel());
        assertSame(e1, view.getEntity());
        assertSame(e1, view.getEntityOrException());
        assertNull(view.getPlayer());
        assertFalse(view.isPlayer());
        assertThrows(com.mojang.brigadier.exceptions.CommandSyntaxException.class, view::getPlayerOrException);
        assertEquals(EntityAnchorArgument.Anchor.EYES, view.getAnchor());
        assertSame(srv, view.getServer());
        assertEquals(snap.isSilent(), view.isSilent());
        assertSame(cb, view.callback());
        assertEquals(snap.getSigningContext(), view.getSigningContext());
        assertEquals(snap.levels(), view.levels());
        assertEquals(snap.enabledFeatures(), view.enabledFeatures());
        assertEquals(snap.getOnlinePlayerNames(), view.getOnlinePlayerNames());
        assertEquals(snap.getAllTeams(), view.getAllTeams());
        assertNotNull(view.registryAccess());
        //? if >=1.21.11 {
        assertEquals(snap.permissions(), view.permissions());
        //? } else {
        //assertEquals(snap.hasPermission(3), view.hasPermission(3));
        //assertEquals(snap.hasPermission(4), view.hasPermission(4));
        //? }

        // Display name computes lazily once and caches
        e1.displayCalls.set(0);
        Component d1 = view.getDisplayName();
        Component d2 = view.getDisplayName();
        assertEquals(Component.literal("[Alpha]"), d1);
        assertSame(d1, d2);
        assertEquals(1, e1.displayCalls.get());
        assertEquals("Alpha", view.getTextName());

        // Vec3 / Vec2 caching and STRICT immutability when view mutates!
        Vec3 pos1 = view.getPosition();
        assertSame(pos1, view.getPosition(), "Unchanged coords must reuse cached Vec3");
        Vec2 rot1 = view.getRotation();
        assertSame(rot1, view.getRotation(), "Unchanged rotation must reuse cached Vec2");

        view.update(base, level, e2, 99.0, 70.0, 123.5, 180.0f, 30.0f, 0, CommandResultCallback.EMPTY);
        // Previously returned Vec3 / Vec2 MUST NEVER be mutated!
        assertEquals(10.5, pos1.x);
        assertEquals(64.0, pos1.y);
        assertEquals(-22.25, pos1.z);
        assertEquals(-15.0f, rot1.x);
        assertEquals(45.0f, rot1.y);

        Vec3 pos2 = view.getPosition();
        Vec2 rot2 = view.getRotation();
        assertNotSame(pos1, pos2);
        assertNotSame(rot1, rot2);
        assertEquals(new Vec3(99.0, 70.0, 123.5), pos2);
        assertEquals(30.0f, rot2.x);
        assertEquals(180.0f, rot2.y);
        assertEquals(Component.literal("[Beta]"), view.getDisplayName());
        assertEquals("Beta", view.getTextName());

        // Copy-on-Escape: EVERY with*() and facing() MUST return clean immutable Vanilla CommandSourceStack!
        assertFalse(view.withPosition(pos2) instanceof MutableCssView, "Even no-op withPosition must return immutable snapshot");
        assertFalse(view.withPosition(new Vec3(1, 2, 3)) instanceof MutableCssView);
        assertFalse(view.withRotation(new Vec2(0f, 0f)) instanceof MutableCssView);
        assertFalse(view.withEntity(e1) instanceof MutableCssView);
        assertFalse(view.withAnchor(EntityAnchorArgument.Anchor.EYES) instanceof MutableCssView);
        assertFalse(view.withCallback(cb) instanceof MutableCssView);
        assertFalse(view.withSuppressedOutput() instanceof MutableCssView);
        assertFalse(view.withSource(CommandSource.NULL) instanceof MutableCssView);
        assertFalse(view.facing(new Vec3(100, 70, 123.5)) instanceof MutableCssView);
        assertFalse(view.withLevel(level) instanceof MutableCssView);

        // Freeze guard prevents in-place mutation while active
        view.freeze();
        assertThrows(IllegalStateException.class,
                () -> view.update(base, level, e1, 0, 0, 0, 0f, 0f, 0, CommandResultCallback.EMPTY));
        view.unfreeze();

        // JitExecState.scrub() clears all retained references in mutableCssView and mutableCssPool!
        JitExecState st = new JitExecState();
        st.mutableCssView = view;
        MutableCssView pooled0 = new MutableCssView();
        pooled0.update(base, level, e1, 1, 2, 3, 0f, 0f, 0, CommandResultCallback.EMPTY);
        st.mutableCssPool = new Object[]{pooled0};
        st.mutableCssDepth = 1;
        st.scrub();
        assertNull(view.getEntity());
        assertNull(view.getLevel());
        assertNull(pooled0.getEntity());
        assertNull(pooled0.getLevel());
        assertEquals(0, st.mutableCssDepth);
        assertFalse(view.isFrozen());
        assertFalse(pooled0.isFrozen());
    }

    @Test
    void test2b_chatAndModdedCommandsGetImmutableSnapshotAndWatermarkPoolIsolatesReentrancy() {
        TestServer srv = alloc(TestServer.class);
        srv.functionPermLevel = 2;
        serversToClean.add(srv);
        StubLevel level = alloc(StubLevel.class);
        level.srv = srv;

        AtomicReference<CommandSourceStack> particleSrc = new AtomicReference<>();
        AtomicReference<CommandSourceStack> saySrc = new AtomicReference<>();
        AtomicReference<CommandSourceStack> tellrawSrc = new AtomicReference<>();
        AtomicReference<CommandSourceStack> moddedSrc = new AtomicReference<>();

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("particle").executes(ctx -> {
            particleSrc.set(ctx.getSource());
            return 1;
        }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("say").executes(ctx -> {
            saySrc.set(ctx.getSource());
            return 1;
        }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("tellraw").executes(ctx -> {
            tellrawSrc.set(ctx.getSource());
            return 1;
        }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("mymod_cmd").executes(ctx -> {
            moddedSrc.set(ctx.getSource());
            return 1;
        }));

        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        srv.testCommands = cmds;
        TestFunctions fns = alloc(TestFunctions.class);
        fns.loopSender = makeSource(srv, level, 2, true);
        fns.loopSenderCalls = new AtomicInteger();
        srv.testFunctions = fns;
        ServerJitManager.getOrCreate(srv);

        // Mount an ExecutionContext so LEAF_WATERMARK commands execute through executeWatermarkDirectLeaf!
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.forkLimit = 1000;
        st.baseSource = fns.loopSender;
        ExecutionContext<CommandSourceStack> execCtx = CommandDispatchRuntimeOps.createExecutionContext(level, st);
        st.executionContext = execCtx;
        st.matLevel = level;
        st.matX = 11; st.matY = 65; st.matZ = 22;

        CommandDispatchRuntimeOps.LinkedVanillaAction particleAct = linkCommand(disp, fns.loopSender, "particle");
        CommandDispatchRuntimeOps.LinkedVanillaAction sayAct = linkCommand(disp, fns.loopSender, "say");
        CommandDispatchRuntimeOps.LinkedVanillaAction tellrawAct = linkCommand(disp, fns.loopSender, "tellraw");
        CommandDispatchRuntimeOps.LinkedVanillaAction moddedAct = linkCommand(disp, fns.loopSender, "mymod_cmd");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, particleAct, false);
        assertInstanceOf(MutableCssView.class, particleSrc.get(), "Allowlisted Vanilla LEAF_SAFE command must receive MutableCssView");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, sayAct, false);
        assertFalse(saySrc.get() instanceof MutableCssView, "Async/chat 'say' MUST receive immutable Vanilla snapshot");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, tellrawAct, false);
        assertFalse(tellrawSrc.get() instanceof MutableCssView, "Async/chat 'tellraw' MUST receive immutable Vanilla snapshot");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, moddedAct, false);
        assertFalse(moddedSrc.get() instanceof MutableCssView, "Unknown/modded root MUST receive immutable Vanilla snapshot");

        // Reentrant LEAF_WATERMARK depth pool isolation test (give -> nested effect on SAME JitExecState!)
        StubEntity outerEnt = newEntity("Outer");
        StubEntity innerEnt = newEntity("Inner");
        AtomicReference<CommandSourceStack> outerCaptured = new AtomicReference<>();
        AtomicReference<CommandSourceStack> innerCaptured = new AtomicReference<>();
        AtomicReference<Vec3> outerPosAfterInner = new AtomicReference<>();
        AtomicReference<Entity> outerEntAfterInner = new AtomicReference<>();
        AtomicReference<CommandDispatchRuntimeOps.LinkedVanillaAction> innerActRef = new AtomicReference<>();

        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("effect").executes(ctx -> {
            innerCaptured.set(ctx.getSource());
            assertEquals(new Vec3(200, 80, 300), ctx.getSource().getPosition());
            assertSame(innerEnt, ctx.getSource().getEntity());
            return 2;
        }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("give").executes(ctx -> {
            CommandSourceStack src = ctx.getSource();
            outerCaptured.set(src);
            assertEquals(new Vec3(10, 64, 20), src.getPosition());
            assertSame(outerEnt, src.getEntity());
            // Reentrant nested watermark call on SAME JitExecState with different entity & position!
            st.matExecutor = innerEnt;
            st.matX = 200; st.matY = 80; st.matZ = 300;
            CommandDispatchRuntimeOps.invokeVanillaAction(st, level, innerActRef.get(), false);
            // Outer view MUST remain completely untouched after inner call!
            outerPosAfterInner.set(src.getPosition());
            outerEntAfterInner.set(src.getEntity());
            return 1;
        }));

        CommandDispatchRuntimeOps.LinkedVanillaAction innerAct = linkCommand(disp, fns.loopSender, "effect");
        CommandDispatchRuntimeOps.LinkedVanillaAction outerAct = linkCommand(disp, fns.loopSender, "give");
        innerActRef.set(innerAct);

        st.matExecutor = outerEnt;
        st.matX = 10; st.matY = 64; st.matZ = 20;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, outerAct, false);

        assertInstanceOf(MutableCssView.class, outerCaptured.get());
        assertInstanceOf(MutableCssView.class, innerCaptured.get());
        assertNotSame(outerCaptured.get(), innerCaptured.get(), "Reentrant watermark calls must use distinct pool slots");
        assertEquals(new Vec3(10, 64, 20), outerPosAfterInner.get(), "Outer MutableCssView pos must not be clobbered by inner call");
        assertSame(outerEnt, outerEntAfterInner.get(), "Outer MutableCssView entity must not be clobbered by inner call");
        assertEquals(0, st.mutableCssDepth, "Pool depth must return to 0 after nested calls unwind");
        assertNull(((MutableCssView) outerCaptured.get()).getEntity(), "Pool slot 0 must be scrubbed in finally");
        assertNull(((MutableCssView) innerCaptured.get()).getEntity(), "Pool slot 1 must be scrubbed in finally");

        // Pool overflow fallback (depth >= MUTABLE_CSS_POOL_SIZE -> immutable Vanilla snapshot!)
        st.mutableCssDepth = CommandDispatchRuntimeOps.MUTABLE_CSS_POOL_SIZE;
        st.matExecutor = innerEnt;
        st.matX = 200; st.matY = 80; st.matZ = 300;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, innerAct, false);
        assertFalse(innerCaptured.get() instanceof MutableCssView, "Pool overflow must fall back to immutable snapshot");
        st.mutableCssDepth = 0;
        execCtx.close();
    }

    // =========================================================================
    // 3. 1-Slot CommandContext Reuse & 1-Slot lastAllowedPermSrc + p0_03
    // =========================================================================

    @Test
    void test3_commandContextReuseAndPermSrcCacheWithDynamicInvalidation() {
        TestServer srv = alloc(TestServer.class);
        srv.functionPermLevel = 2;
        serversToClean.add(srv);
        StubLevel level = alloc(StubLevel.class);
        level.srv = srv;

        AtomicInteger permEvalCount = new AtomicInteger();
        List<CommandContext<CommandSourceStack>> seenContexts = new ArrayList<>();
        List<Vec3> seenPositions = new ArrayList<>();

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("particle")
                .requires(src -> {
                    permEvalCount.incrementAndGet();
                    //? if >=1.21.11 {
                    return Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(src);
                    //? } else {
                    //return src.hasPermission(2);
                    //? }
                })
                .executes(ctx -> {
                    seenContexts.add(ctx);
                    seenPositions.add(ctx.getSource().getPosition());
                    return 7;
                }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("team").executes(ctx -> 1));

        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        srv.testCommands = cmds;
        TestFunctions fns = alloc(TestFunctions.class);
        fns.loopSender = makeSource(srv, level, 2, true);
        fns.loopSenderCalls = new AtomicInteger();
        fns.allocateFresh = true; // Verify CachedFnComp hits even when getGameLoopSender() allocates fresh!
        srv.testFunctions = fns;
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        CommandDispatchRuntimeOps.LinkedVanillaAction particleAct = linkCommand(disp, fns.loopSender, "particle");
        CommandDispatchRuntimeOps.LinkedVanillaAction teamAct = linkCommand(disp, fns.loopSender, "team");
        permEvalCount.set(0); // reset parse-time requires count

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.baseSource = fns.loopSender;
        st.matLevel = level;

        // 5 consecutive calls with changing coordinates:
        for (int i = 0; i < 5; i++) {
            st.matX = i * 10.0; st.matY = 64.0; st.matZ = -i;
            CommandDispatchRuntimeOps.invokeVanillaAction(st, level, particleAct, false);
            assertTrue(st.lastSuccess);
            assertEquals(7, st.lastResult);
        }

        // 1-slot CommandContext reuse: ALL 5 calls reused the EXACT SAME CommandContext reference!
        assertEquals(5, seenContexts.size());
        for (int i = 1; i < 5; i++) {
            assertSame(seenContexts.get(0), seenContexts.get(i),
                    "Repeat LEAF_SAFE calls on same JitExecState MUST reuse cachedBoundCtx (0 CommandContext alloc!)");
            assertEquals(new Vec3(i * 10.0, 64.0, -i), seenPositions.get(i));
        }
        // 1-slot lastAllowedPermSrc reuse: requires() evaluated ONCE across all 5 calls!
        assertEquals(1, permEvalCount.get(), "1-slot lastAllowedPermSrc must skip redundant canUseAllNodes walks");
        assertSame(mgr.caches().cachedFnComp.compileSource(), particleAct.lastAllowedPermSrc);
        assertEquals(1, fns.loopSenderCalls.get(), "CachedFnComp must avoid repeated getGameLoopSender() calls");

        // mayMutateCss command ('team') must NOT populate cachedBoundCtx!
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, teamAct, false);
        assertNull(teamAct.cachedBoundCtx, "mayMutateCss commands must not populate cachedBoundCtx");

        // p0_03: Restricted level-0 player source MUST NOT hit cached lastAllowedPermSrc or overwrite it!
        CommandSourceStack cachedSingleton = particleAct.lastAllowedPermSrc;
        JitExecState stLow = new JitExecState();
        stLow.remainingQuota = 100;
        stLow.baseSource = makeSource(srv, level, 0, true);
        stLow.matLevel = level;
        CommandDispatchRuntimeOps.invokeVanillaAction(stLow, level, particleAct, false);
        assertFalse(stLow.lastSuccess, "Level-0 player source MUST be denied even when lastAllowedPermSrc is cached");
        assertEquals(2, permEvalCount.get(), "Level-0 player source must evaluate requires()");
        assertSame(cachedSingleton, particleAct.lastAllowedPermSrc, "Transient player source must never overwrite lastAllowedPermSrc");

        // p0_03: Dynamically lowering function-permission-level (2 -> 0) MUST immediately invalidate!
        srv.functionPermLevel = 0;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, particleAct, false);
        assertFalse(st.lastSuccess, "Lowering function-permission-level to 0 MUST immediately deny cached LinkedVanillaAction!");
        assertEquals(3, permEvalCount.get(), "Dynamic permission-level drop must re-evaluate requires()");
    }

    // =========================================================================
    // 4. Stage 3A.4: setblock -> if block reads updated BlockState with 0 section cache miss
    // =========================================================================

    @Test
    void test4_setblockPreservesLevelChunkSectionCacheAndReadsUpdatedBlockState() {
        TestServer srv = alloc(TestServer.class);
        srv.functionPermLevel = 2;
        serversToClean.add(srv);

        // Build a real LevelChunkSection with a real PalettedContainer<BlockState>
        //? if >=1.21.11 {
        PalettedContainer<net.minecraft.world.level.block.state.BlockState> states =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                        net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY));
        //? } else {
        //PalettedContainer<net.minecraft.world.level.block.state.BlockState> states =
        //        new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
        //                Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        //? }
        LevelChunkSection section = alloc(LevelChunkSection.class);
        setField(section, LevelChunkSection.class, "states", states);
        section.setBlockState(5, 0, 7, Blocks.STONE.defaultBlockState(), false);

        StubChunk chunk = alloc(StubChunk.class);
        chunk.minSectionY = -4;
        chunk.sectionsArr = new LevelChunkSection[24];
        chunk.sectionsArr[chunk.getSectionIndex(64)] = section;
        chunk.status = FullChunkStatus.ENTITY_TICKING;

        StubChunkCache chunkCache = alloc(StubChunkCache.class);
        chunkCache.chunkX = 0;
        chunkCache.chunkZ = 0;
        chunkCache.singleChunk = chunk;
        chunkCache.getChunkNowCalls = new AtomicInteger();

        StubLevel level = alloc(StubLevel.class);
        level.srv = srv;
        level.chunkCache = chunkCache;

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        // Register setblock handler mutating the SAME LevelChunkSection in place (exact Vanilla behavior!)
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("setblock").executes(ctx -> {
            section.setBlockState(5, 0, 7, Blocks.DIAMOND_BLOCK.defaultBlockState(), false);
            return 1;
        }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("forceload").executes(ctx -> 1));

        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        srv.testCommands = cmds;
        TestFunctions fns = alloc(TestFunctions.class);
        fns.loopSender = makeSource(srv, level, 2, true);
        srv.testFunctions = fns;
        ServerJitManager.getOrCreate(srv);

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.baseSource = fns.loopSender;
        st.matLevel = level;

        BlockMatcher stoneMatcher = BlockMatcher.parse("minecraft:stone");
        BlockMatcher diamondMatcher = BlockMatcher.parse("minecraft:diamond_block");

        // 1. Initial `if block`: caches CachedSectionEntry (1 getChunkNow call)
        assertTrue(BlockRuntimeOps.checkBlock(st, level, 5, 64, 7, stoneMatcher));
        assertEquals(1, chunkCache.getChunkNowCalls.get());
        Object cachedEntryBefore = st.cachedChunkSection;
        assertNotNull(cachedEntryBefore);

        // 2. Execute `setblock` with invalidatesBlockCache=true -> MUST NOT invalidate CachedSectionEntry!
        CommandDispatchRuntimeOps.LinkedVanillaAction setblockAct = linkCommand(disp, fns.loopSender, "setblock");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, setblockAct, true);
        assertTrue(st.lastSuccess);
        assertSame(cachedEntryBefore, st.cachedChunkSection,
                "setblock MUST preserve live LevelChunkSection cache entry (0 invalidation / 0 reallocation)!");

        // 3. Immediate `if block` MUST observe the newly written DIAMOND_BLOCK with ZERO getChunkNow calls!
        assertFalse(BlockRuntimeOps.checkBlock(st, level, 5, 64, 7, stoneMatcher));
        assertTrue(BlockRuntimeOps.checkBlock(st, level, 5, 64, 7, diamondMatcher));
        assertEquals(1, chunkCache.getChunkNowCalls.get(),
                "if block after setblock MUST hit cached LevelChunkSection with 0 chunk re-fetches!");
        assertSame(cachedEntryBefore, st.cachedChunkSection);

        // 4. Non-block-mutator barrier with invalidatesBlockCache=true (e.g. forceload) STILL invalidates!
        CommandDispatchRuntimeOps.LinkedVanillaAction forceloadAct = linkCommand(disp, fns.loopSender, "forceload");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, level, forceloadAct, true);
        assertNull(st.cachedChunkSection, "forceload / opaque barrier with invalidatesBlockCache=true must still invalidate");

        // 5. Re-populate and verify CHUNK_UNLOAD_EPOCH still invalidates mid-tick chunk unloads!
        assertTrue(BlockRuntimeOps.checkBlock(st, level, 5, 64, 7, diamondMatcher));
        assertEquals(2, chunkCache.getChunkNowCalls.get());
        BlockRuntimeOps.onChunkUnload();
        assertTrue(BlockRuntimeOps.checkBlock(st, level, 5, 64, 7, diamondMatcher));
        assertEquals(3, chunkCache.getChunkNowCalls.get(), "CHUNK_UNLOAD_EPOCH bump must force re-fetch");
    }

    // =========================================================================
    // 5. Black-box EntitySelector (!cs.fastPath) wired through MutableCssView
    // =========================================================================

    @Test
    void test5_blackBoxEntitySelectorUsesMutableCssViewAndScrubsInFinally() throws Exception {
        TestServer srv = alloc(TestServer.class);
        srv.functionPermLevel = 2;
        serversToClean.add(srv);
        StubLevel level = alloc(StubLevel.class);
        level.srv = srv;

        StubEntity exec = newEntity("SelectorOrigin");
        StubEntity matched = newEntity("TargetMob");

        AtomicReference<CommandSourceStack> receivedCss = new AtomicReference<>();
        AtomicReference<Vec3> receivedPos = new AtomicReference<>();
        AtomicReference<ServerLevel> receivedLevel = new AtomicReference<>();
        AtomicReference<Entity> receivedExec = new AtomicReference<>();

        EntitySelector spySelector = new EntitySelector(
                10, true, false, List.of(),
                net.minecraft.advancements.criterion.MinMaxBounds.Doubles.ANY,
                pos -> pos, null, EntitySelector.ORDER_ARBITRARY, false, null, null, null, true
        ) {
            @Override
            public List<? extends Entity> findEntities(CommandSourceStack css) {
                receivedCss.set(css);
                receivedPos.set(css.getPosition());
                receivedLevel.set(css.getLevel());
                receivedExec.set(css.getEntity());
                assertTrue(css.isSilent());
                //? if >=1.21.11 {
                assertSame(LevelBasedPermissionSet.GAMEMASTER, css.permissions());
                //? } else {
                //assertTrue(css.hasPermission(2));
                //? }
                return List.of(matched);
            }
        };

        // Compile a black-box selector plan (`advancements=...` forces !cs.fastPath) and inject spySelector
        SelectorPlan plan = SelectorPlan.parse("@e[advancements={minecraft:story/root=true}]");
        SelectorRuntimeOps.CompiledSelector cs = SelectorRuntimeOps.compileSelector(level, plan);
        assertFalse(cs.fastPath, "@e[advancements=...] must compile to black-box !fastPath selector");
        setField(cs, SelectorRuntimeOps.CompiledSelector.class, "vanillaSelector", spySelector);

        List<Entity> result = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, 42.5, 71.0, -9.25, cs, true);
        assertEquals(List.of(matched), result);
        assertInstanceOf(MutableCssView.class, receivedCss.get(),
                "Black-box EntitySelector (!cs.fastPath) MUST execute via MutableCssView!");
        assertEquals(new Vec3(42.5, 71.0, -9.25), receivedPos.get());
        assertSame(level, receivedLevel.get());
        assertSame(exec, receivedExec.get());

        // ThreadLocal MutableCssView MUST be scrubbed immediately in finally!
        MutableCssView tlView = (MutableCssView) receivedCss.get();
        assertNull(tlView.getEntity(), "Selector MutableCssView must scrub entity in finally");
        assertNull(tlView.getLevel(), "Selector MutableCssView must scrub level in finally");
        assertFalse(tlView.isFrozen(), "Selector MutableCssView must unfreeze in finally");
    }
}
