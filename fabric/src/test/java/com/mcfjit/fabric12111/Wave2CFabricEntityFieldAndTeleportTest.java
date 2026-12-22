package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2C Fabric 1.21.11 regression tests for Fundamental Fix #2 ({@code P0-2} + {@code P1-10})
 * and {@code P0-4} ({@code ENTITY_TELEPORT} macro target ABI).
 */
final class Wave2CFabricEntityFieldAndTeleportTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    static final class InMemoryCommandStorage extends CommandStorage {
        Map<net.minecraft.resources.Identifier, CompoundTag> data;

        InMemoryCommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            CompoundTag found = data.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            data.put(id, tag);
        }
    }

    static class StubServer extends DedicatedServer {
        List<ServerLevel> allLevels;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return allLevels != null ? allLevels : List.of(); }
    }

    static class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        List<Entity> entities;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, null, false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, null, false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }

        @Override
        public <T extends Entity> void getEntities(
                net.minecraft.world.level.entity.EntityTypeTest<Entity, T> test,
                java.util.function.Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            if (entities == null) return;
            for (Entity e : entities) {
                T cast = test.tryCast(e);
                if (cast != null && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }
    }

    static class StubLivingMob extends Mob {
        boolean stubNoGravity;
        boolean stubSilent;
        boolean stubNoAi;
        boolean stubOnGround;
        float stubHealth;
        int stubAir;
        AtomicBoolean stoppedRiding;

        StubLivingMob() { super(null, null); }

        @Override public boolean isNoGravity() { return stubNoGravity; }
        @Override public void setNoGravity(boolean v) { stubNoGravity = v; }
        @Override public boolean isSilent() { return stubSilent; }
        @Override public void setSilent(boolean v) { stubSilent = v; }
        @Override public boolean isNoAi() { return stubNoAi; }
        @Override public void setNoAi(boolean v) { stubNoAi = v; }
        @Override public float getHealth() { return stubHealth; }
        @Override public void setHealth(float v) { stubHealth = v; }
        @Override public int getAirSupply() { return stubAir; }
        @Override public void setAirSupply(int v) { stubAir = v; }
        @Override public boolean isFallFlying() { return false; }
        @Override public boolean isAlive() { return true; }
        @Override public void setOnGround(boolean v) { stubOnGround = v; }
        @Override public String getScoreboardName() { return getUUID().toString(); }
        @Override public net.minecraft.network.chat.Component getDisplayName() {
            return net.minecraft.network.chat.Component.literal("StubMob");
        }
        @Override public void setPos(double x, double y, double z) {
            setField(this, Entity.class, "position", new Vec3(x, y, z));
        }
        @Override public void stopRiding() {
            if (stoppedRiding != null) stoppedRiding.set(true);
        }
        //? if >=1.21.2 {
        @Override
        public Entity teleport(net.minecraft.world.level.portal.TeleportTransition transition) {
            stopRiding();
            Vec3 pos = transition.position();
            setPos(pos.x, pos.y, pos.z);
            if (!transition.relatives().contains(net.minecraft.world.entity.Relative.Y_ROT)) {
                setYRot(transition.yRot());
            }
            if (!transition.relatives().contains(net.minecraft.world.entity.Relative.X_ROT)) {
                setXRot(transition.xRot());
            }
            setOldPosAndRot();
            return this;
        }
        //? } else {
        //@Override
        //public boolean teleportTo(ServerLevel level, double x, double y, double z,
        //                          Set<net.minecraft.world.entity.RelativeMovement> rel, float yaw, float pitch) {
        //    setPos(x, y, z);
        //    if (!rel.contains(net.minecraft.world.entity.RelativeMovement.Y_ROT)) {
        //        setYRot(yaw);
        //    }
        //    if (!rel.contains(net.minecraft.world.entity.RelativeMovement.X_ROT)) {
        //        setXRot(pitch);
        //    }
        //    setOldPosAndRot();
        //    return true;
        //}
        //? }
    }

    static class StubMarker extends Marker {
        boolean stubNoGravity;

        StubMarker() { super(null, null); }

        @Override public boolean isNoGravity() { return stubNoGravity; }
        @Override public void setNoGravity(boolean v) { stubNoGravity = v; }
        @Override public void setPos(double x, double y, double z) {
            setField(this, Entity.class, "position", new Vec3(x, y, z));
        }
        @Override public void stopRiding() {}
    }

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

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private StubLivingMob makeMob(ServerLevel level, String... tags) {
        StubLivingMob m = alloc(StubLivingMob.class);
        setField(m, Entity.class, "level", level);
        setField(m, Entity.class, "type", EntityType.ZOMBIE);
        setField(m, Entity.class, "position", new Vec3(0, 64, 0));
        setField(m, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(m, Entity.class, "uuid", UUID.randomUUID());
        setField(m, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(m, Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
        setField(m, Entity.class, "blockPosition", net.minecraft.core.BlockPos.ZERO);
        setField(m, Entity.class, "removalReason", null);
        m.stubHealth = 20.0f;
        m.stubAir = 300;
        m.stoppedRiding = new AtomicBoolean(false);
        return m;
    }

    private StubMarker makeMarker(ServerLevel level, String... tags) {
        StubMarker m = alloc(StubMarker.class);
        setField(m, Entity.class, "level", level);
        setField(m, Entity.class, "type", EntityType.MARKER);
        setField(m, Entity.class, "position", new Vec3(0, 64, 0));
        setField(m, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(m, Entity.class, "uuid", UUID.randomUUID());
        setField(m, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(m, Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
        setField(m, Entity.class, "blockPosition", net.minecraft.core.BlockPos.ZERO);
        setField(m, Entity.class, "removalReason", null);
        return m;
    }

    @Test
    void runtimeBridgeContractPasses100PercentWithTypedEntityFieldAndMacroTeleportAbis() {
        com.mcfjit.frontend.FrontendOps.ensureRegistered();
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));
        assertTrue(OpRegistry.ENTITY_TELEPORT.needsMacroContext());
        String tpDesc = RuntimeBridgeContract.descriptorForOp(OpRegistry.ENTITY_TELEPORT, ServerJitManager.ABI);
        assertTrue(tpDesc.endsWith("[Ljava/lang/Object;Ljava/lang/Object;)V"),
                "ENTITY_TELEPORT descriptor must accept (macroArgs, paramNamesObj): " + tpDesc);
    }

    @Test
    void p1_10_typedEntityFieldWritesReturnAccurateChangedBooleanAndRejectInvalidTargets() {
        StubServer server = alloc(StubServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        level.entities = new ArrayList<>();

        StubLivingMob mob = makeMob(level, "m");
        StubMarker marker = makeMarker(level, "mk");
        ServerPlayer player = alloc(ServerPlayer.class);
        setField(player, Entity.class, "level", level);
        setField(player, Entity.class, "position", new Vec3(1, 64, 1));
        setField(player, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(player, Entity.class, "tags", new LinkedHashSet<>());

        // 1. Null target -> false
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldBool(null, EntityFieldId.NO_GRAVITY.ordinal(), true));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldDouble(null, EntityFieldId.POS_X.ordinal(), 5.0));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldFloat(null, EntityFieldId.HEALTH.ordinal(), 10.0f));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldInt(null, EntityFieldId.AIR.ordinal(), 50));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldObj(level, null, EntityFieldId.POS_XYZ.ordinal(), new double[]{1, 2, 3}));

        // 2. Player target -> false (zero mutation!)
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldBool(player, EntityFieldId.NO_GRAVITY.ordinal(), true));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldDouble(player, EntityFieldId.POS_X.ordinal(), 99.0));
        assertEquals(1.0, player.getX(), 1e-9);

        // 3. Wrong subtype -> false (HEALTH on Marker, NO_AI on Marker, DISPLAY_INTERPOLATION on Mob)
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldFloat(marker, EntityFieldId.HEALTH.ordinal(), 5.0f));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldBool(marker, EntityFieldId.NO_AI.ordinal(), true));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldInt(mob, EntityFieldId.DISPLAY_INTERPOLATION.ordinal(), 4));

        // 4. Missing storage / null value -> false (zero mutation!)
        mob.stubNoGravity = true;
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldObj(level, mob, EntityFieldId.NO_GRAVITY.ordinal(), null));
        assertTrue(mob.isNoGravity());

        // 5. Real modification returns true; identical repeat write returns false!
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldBool(mob, EntityFieldId.NO_GRAVITY.ordinal(), true));
        assertTrue(EntityRuntimeOps.writeEntityLocalFieldBool(mob, EntityFieldId.NO_GRAVITY.ordinal(), false));
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldBool(mob, EntityFieldId.NO_GRAVITY.ordinal(), false));

        assertTrue(EntityRuntimeOps.writeEntityLocalFieldFloat(mob, EntityFieldId.HEALTH.ordinal(), 12.5f));
        assertEquals(12.5f, mob.getHealth(), 1e-6f);
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldFloat(mob, EntityFieldId.HEALTH.ordinal(), 12.5f));

        assertTrue(EntityRuntimeOps.writeEntityLocalFieldInt(mob, EntityFieldId.AIR.ordinal(), 100));
        assertEquals(100, mob.getAirSupply());
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldInt(mob, EntityFieldId.AIR.ordinal(), 100));

        assertTrue(EntityRuntimeOps.writeEntityLocalFieldDouble(mob, EntityFieldId.POS_X.ordinal(), 42.5));
        assertEquals(42.5, mob.getX(), 1e-9);
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldDouble(mob, EntityFieldId.POS_X.ordinal(), 42.5));

        // 6. Object write from ByteTag(1b) / ByteTag(0b) & double[] POS_XYZ
        assertTrue(EntityRuntimeOps.writeEntityLocalFieldObj(level, mob, EntityFieldId.NO_GRAVITY.ordinal(), ByteTag.valueOf(true)));
        assertTrue(mob.isNoGravity());
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldObj(level, mob, EntityFieldId.NO_GRAVITY.ordinal(), ByteTag.valueOf(true)));
        assertTrue(EntityRuntimeOps.writeEntityLocalFieldObj(level, mob, EntityFieldId.POS_XYZ.ordinal(), new double[]{7.0, 80.0, -3.0}));
        assertEquals(7.0, mob.getX(), 1e-9);
        assertFalse(EntityRuntimeOps.writeEntityLocalFieldObj(level, mob, EntityFieldId.POS_XYZ.ordinal(), new double[]{7.0, 80.0, -3.0}));
    }

    @Test
    void p0_2_readStorageObjectAndEvalNbtTemplateWorkCleanlyWithRealCompoundTags() {
        InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
        storage.data = new HashMap<>();
        StubServer server = alloc(StubServer.class);
        serversToClean.add(server);
        setField(server, MinecraftServer.class, "commandStorage", storage);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        level.entities = new ArrayList<>();
        server.allLevels = List.of(level);
        setField(server, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));

        CompoundTag cfg = new CompoundTag();
        cfg.put("flag", ByteTag.valueOf(true));
        ListTag vec = new ListTag();
        vec.add(DoubleTag.valueOf(1.5));
        vec.add(DoubleTag.valueOf(65.0));
        vec.add(DoubleTag.valueOf(-2.5));
        cfg.put("vec", vec);
        storage.set(ServerRuntimeCaches.forLevel(level).toMcId(ResourceId.parse("w2c:cfg")), cfg);

        Object flagObj = NbtRuntimeOps.readStorageObject(level, ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag"));
        assertEquals(ByteTag.valueOf(true), flagObj);
        assertNull(NbtRuntimeOps.readStorageObject(level, ResourceId.parse("w2c:cfg"), CompiledPath.parse("missing")));

        Object vecObj = NbtRuntimeOps.readStorageObject(level, ResourceId.parse("w2c:cfg"), CompiledPath.parse("vec"));
        assertEquals(vec, vecObj);

        Object tplObj = NbtRuntimeOps.evalNbtTemplate(level, null, 0, 0, 0,
                new NbtValueExpr.FromStorage(ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag")),
                null, List.of());
        assertEquals(ByteTag.valueOf(true), tplObj);
    }

    @Test
    void p0_4_teleportEntityResolvesMacroSelectorMultiAndSingleTargetsAndClampsPitch() {
        StubServer server = alloc(StubServer.class);
        serversToClean.add(server);
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        level.entities = new ArrayList<>();
        server.allLevels = List.of(level);
        setField(server, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));

        StubLivingMob m1 = makeMob(level, "mob");
        StubLivingMob m2 = makeMob(level, "mob");
        StubLivingMob keep = makeMob(level, "keep");
        level.entities.addAll(List.of(m1, m2, keep));

        JitExecState st = new JitExecState();
        // Multi-entity macro selector `@e[tag=mob]` with out-of-range pitch 120.0f -> clamped to 90.0f!
        EntityRuntimeOps.teleportEntity(
                st, level, m1, 0, 64, 0,
                new EntityRef.MacroEntity("target"),
                15.0, 72.0, -5.0,
                45.0f, 120.0f, true,
                new Object[]{"@e[tag=mob]"}, List.of("target"));

        assertTrue(st.lastSuccess);
        assertEquals(2, st.lastResult);
        for (StubLivingMob m : List.of(m1, m2)) {
            assertEquals(15.0, m.getX(), 1e-9);
            assertEquals(72.0, m.getY(), 1e-9);
            assertEquals(-5.0, m.getZ(), 1e-9);
            assertEquals(90.0f, m.getXRot(), 1e-6f, "Pitch 120f must be clamped to 90f");
            assertTrue(m.stoppedRiding.get(), "Same-dim teleport must call stopRiding()");
        }
        assertEquals(0.0, keep.getX(), 1e-9, "Untagged mob must not be teleported");

        // Single `@s` macro selector resolves using caller `exec`!
        EntityRuntimeOps.teleportEntity(
                st, level, keep, 0, 64, 0,
                new EntityRef.MacroEntity("target"),
                33.0, 68.0, 44.0,
                0.0f, 0.0f, false,
                new Object[]{"@s"}, List.of("target"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(33.0, keep.getX(), 1e-9);
    }
}
