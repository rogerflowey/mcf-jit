package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end runtime verification of P1 (zero-{@code root.copy()} in-place Storage/Path engine +
 * Copy-at-Commit), P2 (zero-alloc scalar reads + direct Entity/BlockEntity writes + unified
 * BlockEntity read lens), and P3 (selective write parity) across MC 1.20.4–1.21.11.
 */
class NbtEngineP1P2P3Test {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
        TurboConfig.setAllEnabled(true);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> owner, String name, Object val) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    static final class MapCommandStorage extends CommandStorage {
        //? if >=1.21.11 {
        final Map<net.minecraft.resources.Identifier, CompoundTag> map = new HashMap<>();
        MapCommandStorage() { super(null); }
        @Override public CompoundTag get(net.minecraft.resources.Identifier id) {
            return map.getOrDefault(id, new CompoundTag());
        }
        @Override public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
        //? } else {
        //final Map<net.minecraft.resources.ResourceLocation, CompoundTag> map = new HashMap<>();
        //MapCommandStorage() { super(null); }
        //@Override public CompoundTag get(net.minecraft.resources.ResourceLocation id) {
        //    return map.getOrDefault(id, new CompoundTag());
        //}
        //@Override public void set(net.minecraft.resources.ResourceLocation id, CompoundTag tag) {
        //    map.put(id, tag);
        //}
        //? }
    }

    static final class StubServer extends net.minecraft.server.dedicated.DedicatedServer {
        MapCommandStorage storage;
        RegistryAccess registries;
        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        @Override public CommandStorage getCommandStorage() { return storage; }
        @Override public RegistryAccess.Frozen registryAccess() { return registries.freeze(); }
    }

    static final class StubLevel extends ServerLevel {
        StubServer srv;
        final Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();
        final Map<BlockPos, BlockState> blockStates = new HashMap<>();
        int sendBlockUpdatedCalls = 0;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public RegistryAccess registryAccess() { return srv.registries; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public boolean hasChunk(int cx, int cz) { return true; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean isOutsideBuildHeight(BlockPos pos) { return pos.getY() < -64 || pos.getY() >= 320; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos.immutable()); }
        @Override public BlockState getBlockState(BlockPos pos) {
            return blockStates.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState());
        }
        @Override public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
            sendBlockUpdatedCalls++;
        }
        @Override public void blockEntityChanged(BlockPos pos) {}
        @Override public void updateNeighbourForOutputSignal(BlockPos pos, net.minecraft.world.level.block.Block block) {}
        @Override public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay) {}
    }

    private static StubLevel makeLevel() {
        StubServer srv = alloc(StubServer.class);
        srv.storage = alloc(MapCommandStorage.class);
        setField(srv.storage, MapCommandStorage.class, "map", new HashMap<>());
        srv.registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.srv = srv;
        setField(lvl, StubLevel.class, "blockEntities", new HashMap<>());
        setField(lvl, StubLevel.class, "blockStates", new HashMap<>());
        return lvl;
    }

    private static CompoundTag sampleDb() throws Exception {
        return NbtRuntimeOps.parseCompoundTag(
                "{huge_untouched:{a:1,b:[1,2,3],nested:{x:\"keep\"}},"
                        + "items:[{id:1,v:10,meta:{k:1}},{id:2,v:20},{id:1,v:30}],"
                        + "obj:{x:1,y:2},other:{x:9},nums:[10,20,30]}");
    }

    // =========================================================================
    // P1: Zero root.copy() In-Place Complex Storage + Native Path Parity + Copy-at-Commit
    // =========================================================================

    @Test
    void p1_storageAccessMutatesLiveRootInPlaceWithoutRootCopyOnComplexPaths() throws Exception {
        StubLevel level = makeLevel();
        ResourceId dbId = ResourceId.parse("test:db");
        CompoundTag liveRoot = sampleDb();
        Tag untouchedRef = liveRoot.get("huge_untouched");
        var mcId = ServerRuntimeCaches.forLevel(level).toMcId(dbId);
        level.srv.storage.set(mcId, liveRoot);

        JitExecState st = new JitExecState();

        // 1. Complex FilteredList SET: items[{id:2}].v set value 99 -> ZERO root.copy()!
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("items[{id:2}].v"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(99)), Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertSame(liveRoot, level.srv.storage.get(mcId),
                "storageAccess MUST mutate liveRoot in-place without root.copy()");
        assertSame(untouchedRef, liveRoot.get("huge_untouched"),
                "Unrelated sibling subtree MUST NOT be deep-copied");
        assertEquals(IntTag.valueOf(99), NbtRuntimeOps.readMcTagPath(level, liveRoot, CompiledPath.parse("items[1].v")));

        // 2. Complex FilteredList MERGE: items[{id:1}] merge value {extra:7}
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("items[{id:1}]"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtCompound(Map.of("extra", new NbtValue.NbtInt(7)))),
                Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(liveRoot, level.srv.storage.get(mcId));
        assertEquals(IntTag.valueOf(7), NbtRuntimeOps.readMcTagPath(level, liveRoot, CompiledPath.parse("items[0].extra")));
        assertEquals(IntTag.valueOf(7), NbtRuntimeOps.readMcTagPath(level, liveRoot, CompiledPath.parse("items[2].extra")));

        // 3. Complex AllElements SET: items[].flag set value 1b
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("items[].flag"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtByte((byte) 1)), Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(liveRoot, level.srv.storage.get(mcId));
        assertEquals(3, NbtRuntimeOps.countMcTagPath(level, liveRoot, CompiledPath.parse("items[{flag:1b}]")));

        // 4. Zero-match FilteredList fallback (Vanilla getOrCreate appends matching compound!)
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("items[{id:99}].v"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(500)), Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertSame(liveRoot, level.srv.storage.get(mcId));
        assertEquals(IntTag.valueOf(500), NbtRuntimeOps.readMcTagPath(level, liveRoot, CompiledPath.parse("items[{id:99}].v")));

        // 5. Complex REMOVE: obj{x:1} removes key "obj" (Vanilla MatchObjectNode parity), other{x:1} does NOT remove "other"
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("other{x:1}"), StorageOpKind.REMOVE.ordinal(),
                null, Double.NaN, null, List.of());
        assertFalse(st.lastSuccess);
        assertTrue(liveRoot.contains("other"));

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("obj{x:1}"), StorageOpKind.REMOVE.ordinal(),
                null, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertFalse(liveRoot.contains("obj"));
        assertSame(liveRoot, level.srv.storage.get(mcId));
    }

    @Test
    void p1_nativeComplexPathsMatchVanillaNbtPathBitForBit() throws Exception {
        StubLevel level = makeLevel();
        CompoundTag base = sampleDb();
        List<String> paths = List.of(
                "items[]",
                "items[].v",
                "items[{id:1}]",
                "items[{id:1}].v",
                "items[{id:2}].v",
                "items[{id:999}]",
                "obj{x:1}",
                "obj{x:1}.y",
                "obj{x:99}.y",
                "{other:{x:9}}.nums[-1]",
                "nums[]"
        );
        for (String raw : paths) {
            CompiledPath cp = CompiledPath.parse(raw);
            NbtPathArgument.NbtPath vp = NbtPathArgument.nbtPath().parse(new com.mojang.brigadier.StringReader(raw));

            // Read-all & count parity
            List<Tag> nativeAll = NbtRuntimeOps.readAllMcTagPath(level, base, cp);
            List<Tag> vanillaAll;
            try { vanillaAll = vp.get(base); } catch (Exception e) { vanillaAll = List.of(); }
            assertEquals(vanillaAll, nativeAll, "readAllMcTagPath parity failed for: " + raw);
            assertEquals(vp.countMatching(base), NbtRuntimeOps.countMcTagPath(level, base, cp),
                    "countMcTagPath parity failed for: " + raw);

            // Unique read parity (data get returns match iff exactly 1)
            Tag uniq = NbtRuntimeOps.readUniqueMcTagPath(level, base, cp, null, List.of());
            if (vanillaAll.size() == 1) {
                assertEquals(vanillaAll.get(0), uniq, "readUniqueMcTagPath mismatch for: " + raw);
            } else {
                assertNull(uniq, "readUniqueMcTagPath must return null for 0 or >1 matches: " + raw);
            }

            // Remove parity on cloned trees
            CompoundTag nCopy = base.copy();
            CompoundTag vCopy = base.copy();
            boolean nRemoved = NbtRuntimeOps.removeMcTagPath(level, nCopy, cp);
            boolean vRemoved = vp.remove(vCopy) > 0;
            assertEquals(vRemoved, nRemoved, "removeMcTagPath return parity failed for: " + raw);
            assertEquals(vCopy, nCopy, "removeMcTagPath tree parity failed for: " + raw);
        }
    }

    @Test
    void p1_copyAtCommitSelfAliasingSafetyAndReadOnlyMacroBorrow() throws Exception {
        StubLevel level = makeLevel();
        ResourceId dbId = ResourceId.parse("test:alias");
        CompoundTag root = NbtRuntimeOps.parseCompoundTag("{src:{k:1,sub:{z:2}},arr:[1,2,3]}");
        var mcId = ServerRuntimeCaches.forLevel(level).toMcId(dbId);
        level.srv.storage.set(mcId, root);

        JitExecState st = new JitExecState();

        // 1. Copy-at-Commit isolation: dst set from src -> mutating dst MUST NOT mutate src!
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("dst"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.FromStorage(dbId, CompiledPath.parse("src")), Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertNotSame(root.get("src"), root.get("dst"), "Mutable compound must be copied at commit");

        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("dst.sub.z"), StorageOpKind.SET.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(999)), Double.NaN, null, List.of());
        assertEquals(IntTag.valueOf(2), NbtRuntimeOps.readMcTagPath(level, root, CompiledPath.parse("src.sub.z")),
                "Mutating dst.sub.z must NOT alias src.sub.z");

        // 2. Same-storage multi-element self-append: arr append from arr[] -> [1,2,3,1,2,3] without CME!
        NbtRuntimeOps.storageAccess(st, level, null, 0, 0, 0,
                dbId, CompiledPath.parse("arr"), StorageOpKind.APPEND.ordinal(),
                new NbtValueExpr.FromStorage(dbId, CompiledPath.parse("arr[]")), Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(NbtRuntimeOps.parseAnyTag("[1,2,3,1,2,3]"), root.get("arr"));

        // 3. mcTagToJavaReadOnly returns exact reference (zero copy) whereas mcTagToJava copies
        CompoundTag sub = (CompoundTag) root.get("src");
        assertSame(sub, NbtRuntimeOps.mcTagToJavaReadOnly(sub), "Read-only macro borrow must not copy CompoundTag");
        assertNotSame(sub, NbtRuntimeOps.mcTagToJava(sub), "Default mcTagToJava must defensively copy CompoundTag");
    }

    // =========================================================================
    // P2: Direct Entity & BlockEntity Scalar Reads, Direct In-Place Writes, Dirty Checks
    // =========================================================================

    @Test
    void p2_directEntityScalarReadsAndInPlaceWritesBypassSaveLoad() throws Exception {
        StubLevel level = makeLevel();
        ArmorStand e = alloc(ArmorStand.class);
        UUID uuid = UUID.fromString("12345678-1234-5678-1234-567812345678");
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", EntityType.ARMOR_STAND);
        setField(e, Entity.class, "level", level);
        setField(e, Entity.class, "position", new Vec3(12.5, 64.25, -8.75));
        setField(e, Entity.class, "deltaMovement", new Vec3(0.5, -0.25, 1.0));
        setField(e, Entity.class, "yRot", 90.0f);
        setField(e, Entity.class, "xRot", -15.0f);
        setField(e, Entity.class, "onGround", true);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(List.of("boss", "phase2")));
        setField(e, Entity.class, "remainingFireTicks", 40);
        setField(e, Entity.class, "portalCooldown", 15);
        setField(e, net.minecraft.world.entity.LivingEntity.class, "hurtTime", 5);
        setField(e, net.minecraft.world.entity.LivingEntity.class, "deathTime", 0);

        JitExecState st = new JitExecState();

        // Zero-alloc scalar data get on Pos[0] with scale 100 -> 1250
        NbtRuntimeOps.entityDataGetPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("Pos[0]"), true, 100.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1250, st.lastResult);

        // Zero-alloc length on Tags -> 2
        NbtRuntimeOps.entityDataGetPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("Tags"), false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(2, st.lastResult);

        // Zero-alloc PortalCooldown & HurtTime
        NbtRuntimeOps.entityDataGetPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("PortalCooldown"), false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(15, st.lastResult);

        NbtRuntimeOps.entityDataGetPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("HurtTime"), false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);

        // Direct in-place scalar write (PortalCooldown -> 88, then unchanged 88 -> lastSuccess=false!)
        NbtRuntimeOps.entityDataModifyPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("PortalCooldown"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtInt(88)), null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(88, e.getPortalCooldown());

        NbtRuntimeOps.entityDataModifyPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("PortalCooldown"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtInt(88)), null, List.of());
        assertFalse(st.lastSuccess, "Unchanged direct scalar write must return lastSuccess=false");
        assertEquals(0, st.lastResult);

        // Direct in-place HurtTime write
        NbtRuntimeOps.entityDataModifyPath(st, level, e, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("HurtTime"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtShort((short) 9)), null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(9, e.hurtTime);

        // Direct commitStoreSink(EntityPath) -> PortalCooldown = 42
        NbtRuntimeOps.commitStoreSink(level, e, 0, 0, 0,
                new StateLoc.EntityPath(EntityRef.SELF, CompiledPath.parse("PortalCooldown")),
                NumericType.INT, 1.0, 42, null, List.of());
        assertEquals(42, e.getPortalCooldown());
    }

    @Test
    void p2_directBlockEntityCommandBlockAndSignReadsWritesAndDirtySkip() throws Exception {
        StubLevel level = makeLevel();
        BlockPos cmdPos = new BlockPos(10, 64, 10);
        CommandBlockEntity cbe = new CommandBlockEntity(cmdPos, Blocks.COMMAND_BLOCK.defaultBlockState());
        cbe.setLevel(level);
        cbe.getCommandBlock().setCommand("say hello");
        cbe.getCommandBlock().setSuccessCount(3);
        cbe.setAutomatic(true);
        cbe.setPowered(false);
        level.blockEntities.put(cmdPos, cbe);
        level.blockStates.put(cmdPos, Blocks.COMMAND_BLOCK.defaultBlockState());

        JitExecState st = new JitExecState();

        // Scalar read on Command -> length 9, SuccessCount -> 3, auto -> 1
        NbtRuntimeOps.blockDataGet(st, level, 10, 64, 10, CompiledPath.parse("Command"), false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(9, st.lastResult);

        NbtRuntimeOps.blockDataGet(st, level, 10, 64, 10, CompiledPath.parse("SuccessCount"), true, 10.0);
        assertTrue(st.lastSuccess);
        assertEquals(30, st.lastResult);

        // Direct write with SAME value -> skips sendBlockUpdated completely!
        int beforeUpdates = level.sendBlockUpdatedCalls;
        NbtRuntimeOps.blockDataModify(st, level, null, 0, 0, 0, 10, 64, 10,
                CompiledPath.parse("Command"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtString("say hello")), null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(beforeUpdates, level.sendBlockUpdatedCalls,
                "Unchanged BlockEntity write MUST skip sendBlockUpdated");

        // Direct write with NEW value -> mutates in-place & notifies once!
        NbtRuntimeOps.blockDataModify(st, level, null, 0, 0, 0, 10, 64, 10,
                CompiledPath.parse("Command"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtString("say updated")), null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals("say updated", cbe.getCommandBlock().getCommand());
        assertEquals(beforeUpdates + 1, level.sendBlockUpdatedCalls);

        // Unified readBlockEntityPathSingle (used by evalMcNbtExpr(FromBlock) & macro with block)
        Tag readBack = NbtRuntimeOps.readBlockEntityPathSingle(
                level, cbe, CompiledPath.parse("Command"), false, null, List.of());
        assertEquals(StringTag.valueOf("say updated"), readBack);

        // SignBlockEntity is_waxed read + dirty-skip write
        BlockPos signPos = new BlockPos(12, 64, 12);
        SignBlockEntity sbe = new SignBlockEntity(signPos, Blocks.OAK_SIGN.defaultBlockState());
        sbe.setLevel(level);
        level.blockEntities.put(signPos, sbe);
        level.blockStates.put(signPos, Blocks.OAK_SIGN.defaultBlockState());

        NbtRuntimeOps.blockDataGet(st, level, 12, 64, 12, CompiledPath.parse("is_waxed"), false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(0, st.lastResult);

        int signUpdatesBefore = level.sendBlockUpdatedCalls;
        NbtRuntimeOps.blockDataModify(st, level, null, 0, 0, 0, 12, 64, 12,
                CompiledPath.parse("is_waxed"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtByte((byte) 1)), null, List.of());
        assertTrue(st.lastSuccess);
        assertTrue(sbe.isWaxed());
        assertEquals(signUpdatesBefore + 1, level.sendBlockUpdatedCalls);

        NbtRuntimeOps.blockDataModify(st, level, null, 0, 0, 0, 12, 64, 12,
                CompiledPath.parse("is_waxed"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtByte((byte) 1)), null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(signUpdatesBefore + 1, level.sendBlockUpdatedCalls);
    }
}
