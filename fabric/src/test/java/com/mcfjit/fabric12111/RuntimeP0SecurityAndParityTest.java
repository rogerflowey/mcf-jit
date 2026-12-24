package com.mcfjit.fabric12111;

import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
//? }
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
//? }
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.20.5 {
import net.minecraft.world.item.component.CustomData;
//? }
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.ValueOutput;
//? }
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for P0-03, P1-38, P1-42, P1-43, and P1-44 in {@code :fabric}
 * across MC 1.21.1–1.21.11.
 */
class RuntimeP0SecurityAndParityTest {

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

    private static CommandSourceStack makeSource(MinecraftServer server, ServerLevel level, int permLevel) {
        //? if >=1.21.11 {
        PermissionSet perms = switch (permLevel) {
            case 0 -> LevelBasedPermissionSet.ALL;
            case 1 -> LevelBasedPermissionSet.MODERATOR;
            case 2 -> LevelBasedPermissionSet.GAMEMASTER;
            case 3 -> LevelBasedPermissionSet.ADMIN;
            default -> LevelBasedPermissionSet.OWNER;
        };
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms,
                "test", Component.literal("test"), server, null);
        //? } else {
        //return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, permLevel,
        //        "test", Component.literal("test"), server, null);
        //? }
    }

    private static final class PermTestServer extends DedicatedServer {
        int functionPermLevel = 2;
        Commands testCommands;
        ServerFunctionManager testFunctions;

        PermTestServer() {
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
        RegistryAccess.Frozen regAccess;
        Map<BlockPos, BlockEntity> blockEntities;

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
        public RegistryAccess registryAccess() {
            return regAccess != null ? regAccess : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }

        @Override
        public boolean isOutsideBuildHeight(int y) {
            return y < -64 || y >= 320;
        }

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return true;
        }

        @Override
        public boolean isLoaded(BlockPos pos) {
            return blockEntities != null && blockEntities.containsKey(pos);
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return blockEntities.get(pos);
        }
    }

    private static final class StubBlockEntity extends BlockEntity {
        int scoreVal;
        String labelVal;

        StubBlockEntity(BlockPos pos, int scoreVal, String labelVal) {
            super(BlockEntityType.CHEST, pos, Blocks.CHEST.defaultBlockState());
            this.scoreVal = scoreVal;
            this.labelVal = labelVal;
        }

        //? if >=1.21.6 {
        @Override
        protected void saveAdditional(ValueOutput out) {
            ValueOutput payload = out.child("payload");
            payload.putInt("score", scoreVal);
            payload.putString("label", labelVal);
        }
        //? } else if >=1.20.5 {
        //@Override
        //protected void saveAdditional(CompoundTag tag, net.minecraft.core.HolderLookup.Provider registries) {
        //    CompoundTag payload = new CompoundTag();
        //    payload.putInt("score", scoreVal);
        //    payload.putString("label", labelVal);
        //    tag.put("payload", payload);
        //}
        //? } else {
        //@Override
        //protected void saveAdditional(CompoundTag tag) {
        //    CompoundTag payload = new CompoundTag();
        //    payload.putInt("score", scoreVal);
        //    payload.putString("label", labelVal);
        //    tag.put("payload", payload);
        //}
        //? }
    }

    private static final class StubItemEntity extends ItemEntity {
        ItemStack stack = ItemStack.EMPTY;

        StubItemEntity() {
            super(null, 0, 0, 0, ItemStack.EMPTY);
        }

        @Override
        public ItemStack getItem() {
            return stack;
        }
    }

    private static final class StubItemDisplay extends Display.ItemDisplay {
        ItemStack stack = ItemStack.EMPTY;

        StubItemDisplay() {
            super(EntityType.ITEM_DISPLAY, null);
        }

        @Override
        public SlotAccess getSlot(int slot) {
            if (slot != 0) return null;
            return new SlotAccess() {
                @Override public ItemStack get() { return stack; }
                @Override public boolean set(ItemStack s) { stack = s; return true; }
            };
        }
    }

    // =========================================================================
    // P0-03: function-permission-level enforcement & command cache isolation
    // =========================================================================

    @Test
    void p0_03_functionPermissionLevelRestrictsLevel0AndEnablesLevel4AndIsolatesCachedCommands() {
        PermTestServer server = alloc(PermTestServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.srv = server;

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        AtomicInteger lvl2Runs = new AtomicInteger();
        AtomicInteger lvl4Runs = new AtomicInteger();

        // Register direct-leaf-safe root ("say") with level 2, and another ("op_test") with level 4
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("say")
                //? if >=1.21.11 {
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                //? } else {
                //.requires(s -> s.hasPermission(2))
                //? }
                .executes(ctx -> {
                    lvl2Runs.incrementAndGet();
                    return 22;
                }));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("title")
                //? if >=1.21.11 {
                .requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
                //? } else {
                //.requires(s -> s.hasPermission(4))
                //? }
                .executes(ctx -> {
                    lvl4Runs.incrementAndGet();
                    return 44;
                }));

        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        server.testCommands = cmds;

        PermTestFunctions fns = alloc(PermTestFunctions.class);
        fns.loopSender = makeSource(server, level, 2); // Vanilla getGameLoopSender() is always hardcoded level 2!
        server.testFunctions = fns;

        // 1. function-permission-level=0: even an op (level 4) or #tick (level 2) MUST NOT run level-2 `say`!
        server.functionPermLevel = 0;
        JitExecState st0 = new JitExecState();
        st0.remainingQuota = 100;
        st0.baseSource = makeSource(server, level, 4);
        CommandDispatchRuntimeOps.executeCachedCommand(st0, level, "say", false);
        assertFalse(st0.lastSuccess, "function-permission-level=0 must block level-2 command even for op caller");
        assertEquals(0, lvl2Runs.get());

        // 2. function-permission-level=4: #tick (level 2 getGameLoopSender) MUST succeed on level-4 `title`!
        server.functionPermLevel = 4;
        JitExecState st4 = new JitExecState();
        st4.remainingQuota = 100;
        st4.baseSource = fns.loopSender; // level 2 game loop sender!
        CommandDispatchRuntimeOps.executeCachedCommand(st4, level, "title", false);
        assertTrue(st4.lastSuccess, "function-permission-level=4 must allow level-4 command from game loop sender");
        assertEquals(44, st4.lastResult);
        assertEquals(1, lvl4Runs.get());

        // 3. Cached level-4 command MUST NEVER execute for a level-0 baseSource!
        JitExecState stLow = new JitExecState();
        stLow.remainingQuota = 100;
        stLow.baseSource = makeSource(server, level, 0);
        CommandDispatchRuntimeOps.executeCachedCommand(stLow, level, "title", false);
        assertFalse(stLow.lastSuccess, "Level-0 baseSource must NEVER reuse cached level-4 command entry!");
        assertEquals(1, lvl4Runs.get(), "Level-4 command handler must not have been invoked for level-0 source");

        // 4. Lowering function-permission-level back to 0 must NOT reuse the cached level-4 entry either!
        server.functionPermLevel = 0;
        JitExecState st0After = new JitExecState();
        st0After.remainingQuota = 100;
        st0After.baseSource = fns.loopSender;
        CommandDispatchRuntimeOps.executeCachedCommand(st0After, level, "title", false);
        assertFalse(st0After.lastSuccess, "Lowering function-permission-level to 0 must not hit cached level-4 entry");
        assertEquals(1, lvl4Runs.get());
    }

    //? if >=1.21.11 {
    @Test
    void p0_03_mc121ArgUnpackerPermissionCacheKeyNormalizesUnionAndHandlesNull() {
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        PermissionSet customA = p -> p.equals(Permissions.COMMANDS_MODERATOR);
        PermissionSet customB = p -> p.equals(Permissions.COMMANDS_ADMIN);
        Object unionA1 = unpacker.permissionCacheKey(LevelBasedPermissionSet.ALL.union(customA));
        Object unionA2 = unpacker.permissionCacheKey(LevelBasedPermissionSet.ALL.union(customA));
        Object unionB = unpacker.permissionCacheKey(LevelBasedPermissionSet.ALL.union(customB));
        assertNotNull(unionA1);
        assertEquals(unionA1, unionA2, "Equivalent PermissionSetUnions must produce equal cache keys");
        assertNotEquals(unionA1, unionB, "Distinct PermissionSetUnions must produce distinct cache keys");
    }
    //? }

    // =========================================================================
    // P1-38: invokeItemEntityOp enforces checkOverstacked = true
    // =========================================================================

    @Test
    void p1_38_invokeItemEntityOpRejectsOverstackedItemOnFastPath() {
        PermTestServer server = alloc(PermTestServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.srv = server;
        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", new CommandDispatcher<CommandSourceStack>());
        server.testCommands = cmds;
        PermTestFunctions fns = alloc(PermTestFunctions.class);
        fns.loopSender = makeSource(server, level, 2);
        server.testFunctions = fns;

        StubItemDisplay target = alloc(StubItemDisplay.class);
        target.stack = ItemStack.EMPTY;

        JitExecState state = new JitExecState();
        state.remainingQuota = 100;
        state.baseSource = fns.loopSender;

        // minecraft:ender_pearl has maxStackSize=16; count=99 MUST NOT be placed via fast path!
        EntityRuntimeOps.invokeItemEntityOp(
                state, level, target, 0, 0, 0,
                EntityRef.SELF, false, 0, "contents", "minecraft:ender_pearl", 99,
                "item replace entity @s contents with minecraft:ender_pearl 99"
        );
        assertTrue(target.stack.isEmpty(),
                "Overstacked count=99 for ender_pearl MUST NOT be placed into entity slot via fast path!");
        assertFalse(state.lastSuccess);
    }

    // =========================================================================
    // P1-42: extractMacroArgs supports `function ... with block` (argBlockPos)
    // =========================================================================

    @Test
    void p1_42_extractMacroArgsReadsBlockEntityNbtForWithBlock() {
        PermTestServer server = alloc(PermTestServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.srv = server;
        level.blockEntities = new HashMap<>();

        BlockPos pos = new BlockPos(10, 64, -5);
        StubBlockEntity be = new StubBlockEntity(pos, 77, "chest_ok");
        level.blockEntities.put(pos, be);

        CoordExpr absPos = new CoordExpr(
                new CoordExpr.CoordComponent(10.0, CoordExpr.CoordKind.ABSOLUTE, null),
                new CoordExpr.CoordComponent(64.0, CoordExpr.CoordKind.ABSOLUTE, null),
                new CoordExpr.CoordComponent(-5.0, CoordExpr.CoordKind.ABSOLUTE, null)
        );
        SemanticToCfgLowerer.MacroCallDesc desc = new SemanticToCfgLowerer.MacroCallDesc(
                ResourceId.parse("test:callee"),
                List.of(),
                List.of(),
                null, null,
                null, null,
                List.of("score", "label"),
                false,
                absPos, CompiledPath.parse("payload")
        );

        Object[] extracted = CommandDispatchRuntimeOps.extractMacroArgs(
                level, null, 0, 0, 0, desc, null, null, List.of());
        assertEquals(2, extracted.length);
        assertEquals(77, extracted[0]);
        assertEquals("chest_ok", extracted[1]);
    }

    // =========================================================================
    // P1-43: countMcTagPath handles injected dynamic segments
    // =========================================================================

    @Test
    void p1_43_countMcTagPathHandlesInjectedDynamicSegment() {
        CompoundTag root = new CompoundTag();
        ListTag items = new ListTag();
        CompoundTag a = new CompoundTag();
        a.putInt("v", 1);
        CompoundTag b = new CompoundTag();
        b.putInt("v", 2);
        items.add(a);
        items.add(b);
        root.put("items", items);

        CompiledPath dynPath = CompiledPath.tryParseTemplate("items[$(idx)]");
        assertNotNull(dynPath);
        // Empty string macro arg turns "items[$(idx)]" into "items[]" which matches ALL 2 elements in Vanilla!
        int count = NbtRuntimeOps.countMcTagPath(null, root, dynPath, new Object[]{""}, List.of("idx"));
        assertEquals(2, count, "countMcTagPath must delegate injected dynamic segments to Vanilla NbtPath");
    }

    // =========================================================================
    // P1-44: ItemEntity uses "Item" (not "item") and rejects un-namespaced "custom_data"
    // =========================================================================

    @Test
    void p1_44_fastEntityNbtReadUsesCapitalItemForItemEntityAndRequiresNamespacedCustomData() {
        //? if >=1.20.5 {
        CompoundTag custom = new CompoundTag();
        custom.putInt("magic", 999);
        ItemStack stack = new ItemStack(Items.DIAMOND);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(custom));

        StubItemEntity itemEntity = alloc(StubItemEntity.class);
        itemEntity.stack = stack;

        StubItemDisplay itemDisplay = alloc(StubItemDisplay.class);
        itemDisplay.stack = stack;

        // ItemEntity: "Item.components.minecraft:custom_data.magic" MUST hit fast path!
        Tag hitItemEntity = NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, itemEntity, CompiledPath.parse("Item.components.\"minecraft:custom_data\".magic"));
        assertNotNull(hitItemEntity, "ItemEntity fast path must match capital 'Item'");
        assertEquals(999, NbtRuntimeOps.tagInt((NumericTag) hitItemEntity));

        // ItemEntity: lowercase "item..." MUST NOT hit fast path!
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, itemEntity, CompiledPath.parse("item.components.\"minecraft:custom_data\".magic")),
                "ItemEntity fast path MUST NOT match lowercase 'item'");

        // Un-namespaced "custom_data" MUST NOT hit fast path on either ItemEntity or ItemDisplay!
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, itemEntity, CompiledPath.parse("Item.components.custom_data.magic")),
                "ItemEntity fast path MUST reject un-namespaced 'custom_data'");
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, itemDisplay, CompiledPath.parse("item.components.custom_data.magic")),
                "ItemDisplay fast path MUST reject un-namespaced 'custom_data'");
        assertNull(NbtRuntimeOps.tryFastEntityDataExists(
                itemDisplay, CompiledPath.parse("item.components.custom_data.magic")),
                "ItemDisplay has-path fast path MUST reject un-namespaced 'custom_data'");

        // ItemDisplay with namespaced "minecraft:custom_data" STILL works!
        Tag hitDisplay = NbtRuntimeOps.tryFastReadEntityNbtPath(
                null, itemDisplay, CompiledPath.parse("item.components.\"minecraft:custom_data\".magic"));
        assertNotNull(hitDisplay);
        assertEquals(999, NbtRuntimeOps.tagInt((NumericTag) hitDisplay));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(
                itemDisplay, CompiledPath.parse("item.components.\"minecraft:custom_data\".magic")));
        //? }
    }
}
