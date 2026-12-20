package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.ArmorStand;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.Villager;
//? } else {
//import net.minecraft.world.entity.npc.Villager;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.Level;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
//? } else {
//import net.minecraft.core.BlockPos;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies D2 optimizations across MC 1.21.1, 1.21.4, 1.21.8, and 1.21.11:
 * <ul>
 *   <li>Cached {@link RegistryOps}{@code <Tag>} identity reuse and {@code TagValueOutput} parity.</li>
 *   <li>Direct base-entity field fast paths (zero {@code saveWithoutId} invocation) with 100%
 *       bit-for-bit parity to Vanilla {@code Entity.saveWithoutId} across all 15 verified keys.</li>
 *   <li>Proper fallback for non-{@code LivingEntity} {@code Health} ({@link ExperienceOrb}),
 *       non-{@code Player} {@code SelectedItemSlot}, custom {@code saveWithoutId} overrides, and
 *       {@code AbstractVillager.getOffers()} side-effect preservation.</li>
 *   <li>Zero-allocation {@code NbtPredicate} direct matching and cached key-extraction parity.</li>
 * </ul>
 */
class EntityNbtFastPathTest {

    private static Unsafe UNSAFE;
    private static StubLevel LEVEL;

    private static final List<String> BASE_ENTITY_KEYS = List.of(
            "OnGround", "Invulnerable", "NoGravity", "Silent", "Glowing",
            "Fire", "Air", "PortalCooldown", "UUID", "Pos", "Motion",
            "Rotation", "Tags"
    );

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        LEVEL = alloc(StubLevel.class);
        LEVEL.stubRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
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

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static CompoundTag parseSnbt(String snbt) throws Exception {
        //? if >=1.21.5 {
        return TagParser.parseCompoundFully(snbt);
        //? } else {
        //return TagParser.parseTag(snbt);
        //? }
    }

    private static CompoundTag vanillaSaveWithoutId(Entity entity) {
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        return out.buildResult();
        //? } else {
        //return entity.saveWithoutId(new CompoundTag());
        //? }
    }

    private static CompoundTag extractKeyFromFull(CompoundTag full, String key) {
        CompoundTag expected = new CompoundTag();
        Tag val = full.get(key);
        if (val != null) {
            expected.put(key, val.copy());
        }
        return expected;
    }

    private static void configureCommonFields(Entity entity, boolean flagsOn, boolean withTags) {
        entity.setPos(12.5, 64.25, -99.75);
        entity.setDeltaMovement(0.125, -0.5, 0.75);
        entity.setYRot(135.5f);
        entity.setXRot(-22.25f);
        entity.setRemainingFireTicks(flagsOn ? 80 : -1);
        entity.setAirSupply(flagsOn ? 180 : 300);
        setField(entity, Entity.class, "onGround", flagsOn);
        entity.setInvulnerable(flagsOn);
        entity.setPortalCooldown(flagsOn ? 42 : 0);
        entity.setUUID(UUID.fromString("12345678-9abc-def0-1122-334455667788"));
        entity.setNoGravity(flagsOn);
        entity.setSilent(flagsOn);
        entity.setGlowingTag(flagsOn);
        if (withTags) {
            entity.addTag("boss");
            entity.addTag("phase_2");
        }
    }

    // -------------------------------------------------------------------------
    // 1. RegistryOps<Tag> cache & TagValueOutput factory parity
    // -------------------------------------------------------------------------

    @Test
    void registryOpsCacheReusesPerProviderAndIsolatesDistinctProviders() {
        RegistryAccess regA = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        RegistryAccess regB = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

        RegistryOps<Tag> opsA1 = EntityNbtFilterBridge.getOrCreateRegistryOps(regA);
        RegistryOps<Tag> opsA2 = EntityNbtFilterBridge.getOrCreateRegistryOps(regA);
        RegistryOps<Tag> opsB1 = EntityNbtFilterBridge.getOrCreateRegistryOps(regB);
        RegistryOps<Tag> opsA3 = EntityNbtFilterBridge.getOrCreateRegistryOps(regA);

        assertNotNull(opsA1);
        assertSame(opsA1, opsA2, "Repeated lookup for same RegistryAccess must hit volatile cache");
        assertNotSame(opsA1, opsB1, "Distinct RegistryAccess instances must not share RegistryOps");
        assertSame(opsA1, opsA3, "Returning to prior RegistryAccess must hit WeakHashMap fallback cache");

        //? if >=1.21.6 {
        TagValueOutput cachedOut = EntityNbtFilterBridge.createTagValueOutput(regA);
        cachedOut.putInt("k", 7);
        cachedOut.putBoolean("flag", true);
        TagValueOutput vanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, regA);
        vanillaOut.putInt("k", 7);
        vanillaOut.putBoolean("flag", true);
        assertEquals(vanillaOut.buildResult(), cachedOut.buildResult());
        //? }
    }

    // -------------------------------------------------------------------------
    // 2. Direct base-entity field fast paths: bit-for-bit Vanilla parity & 0 save calls
    // -------------------------------------------------------------------------

    @Test
    void directBaseEntityFastPathsMatchVanillaBitForBitWithFlagsOnAndOff() {
        for (boolean flagsOn : new boolean[]{false, true}) {
            for (boolean withTags : new boolean[]{false, true}) {
                SpyMarker entity = new SpyMarker(LEVEL);
                configureCommonFields(entity, flagsOn, withTags);
                assertTrue(EntityNbtFilterBridge.usesVanillaSaveWithoutId(entity));

                CompoundTag vanillaFull = vanillaSaveWithoutId(entity);
                entity.addAdditionalSaveCalls.set(0);

                for (String key : BASE_ENTITY_KEYS) {
                    CompoundTag expected = extractKeyFromFull(vanillaFull, key);
                    CompoundTag actual = EntityNbtFilterBridge.saveFilteredSingle(entity, key);
                    assertEquals(expected, actual,
                            "Single-key mismatch for '" + key + "' (flagsOn=" + flagsOn + ", withTags=" + withTags + ")");
                }

                // Multi-key fast path combining all 13 base keys at once
                Set<String> allBase = Set.copyOf(BASE_ENTITY_KEYS);
                CompoundTag multiActual = EntityNbtFilterBridge.saveFiltered(entity, allBase);
                CompoundTag multiExpected = new CompoundTag();
                for (String key : BASE_ENTITY_KEYS) {
                    Tag v = vanillaFull.get(key);
                    if (v != null) {
                        multiExpected.put(key, v.copy());
                    }
                }
                assertEquals(multiExpected, multiActual,
                        "Multi-key direct fast path mismatch (flagsOn=" + flagsOn + ", withTags=" + withTags + ")");
                assertEquals(0, entity.addAdditionalSaveCalls.get(),
                        "Direct base-entity fast paths MUST NOT call Entity.saveWithoutId / addAdditionalSaveData");
            }
        }
    }

    @Test
    void directPosFastPathMatchesVanillaWhenRidingVehicle() {
        SpyMarker vehicle = new SpyMarker(LEVEL);
        vehicle.setPos(100.25, 70.0, -55.75);

        SpyMarker passenger = new SpyMarker(LEVEL);
        passenger.setPos(1.5, 64.5, 2.25);
        setField(passenger, Entity.class, "vehicle", vehicle);

        CompoundTag vanillaFull = vanillaSaveWithoutId(passenger);
        passenger.addAdditionalSaveCalls.set(0);

        CompoundTag directPos = EntityNbtFilterBridge.saveFilteredSingle(passenger, "Pos");
        assertEquals(extractKeyFromFull(vanillaFull, "Pos"), directPos,
                "Riding Pos fast path must use (vehicle.x, passenger.y, vehicle.z) identically to Vanilla");
        assertEquals(0, passenger.addAdditionalSaveCalls.get());
    }

    @Test
    void directHealthAndSelectedItemSlotMatchVanillaAndFallbackSafelyForNonMatchingTypes() {
        // LivingEntity -> direct Health fast path (float)
        SpyArmorStand stand = new SpyArmorStand(LEVEL);
        stand.setHealth(13.5f);
        CompoundTag standFull = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);

        assertEquals(extractKeyFromFull(standFull, "Health"),
                EntityNbtFilterBridge.saveFilteredSingle(stand, "Health"));
        assertEquals(0, stand.addAdditionalSaveCalls.get(),
                "LivingEntity Health fast path must bypass saveWithoutId");

        // ExperienceOrb (NOT a LivingEntity!) writes Health as ShortTag -> MUST fall back to saveWithoutId!
        ExperienceOrb orb = new ExperienceOrb(EntityType.EXPERIENCE_ORB, LEVEL);
        CompoundTag orbFull = vanillaSaveWithoutId(orb);
        CompoundTag orbHealth = EntityNbtFilterBridge.saveFilteredSingle(orb, "Health");
        assertEquals(extractKeyFromFull(orbFull, "Health"), orbHealth,
                "Non-LivingEntity ExperienceOrb Health (short) MUST match Vanilla via fallback");
        assertTrue(orbHealth.contains("Health"));

        // Player -> direct SelectedItemSlot + Health fast paths
        SpyPlayer player = new SpyPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "TestPlayer"));
        //? if >=1.21.6 {
        player.getInventory().setSelectedSlot(6);
        //? } else {
        //player.getInventory().selected = 6;
        //? }
        player.setHealth(17.25f);
        CompoundTag playerFull = vanillaSaveWithoutId(player);
        player.addAdditionalSaveCalls.set(0);

        assertEquals(extractKeyFromFull(playerFull, "SelectedItemSlot"),
                EntityNbtFilterBridge.saveFilteredSingle(player, "SelectedItemSlot"));
        assertEquals(extractKeyFromFull(playerFull, "Health"),
                EntityNbtFilterBridge.saveFilteredSingle(player, "Health"));
        assertEquals(0, player.addAdditionalSaveCalls.get(),
                "Player SelectedItemSlot & Health fast paths must bypass saveWithoutId");
    }

    // -------------------------------------------------------------------------
    // 3. Direct zero-allocation NbtPredicate matching & cached key extraction parity
    // -------------------------------------------------------------------------

    @Test
    void directPredicateMatchingMatchesVanillaCompareNbtAcrossEdgeCases() throws Exception {
        SpyPlayer player = new SpyPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "PredTester"));
        configureCommonFields(player, true, true);
        //? if >=1.21.6 {
        player.getInventory().setSelectedSlot(4);
        //? } else {
        //player.getInventory().selected = 4;
        //? }
        player.setHealth(15.5f);

        SpyMarker quietMarker = new SpyMarker(LEVEL);
        configureCommonFields(quietMarker, false, false);

        String[] snbtCases = {
                "{}",
                "{OnGround:1b}",
                "{OnGround:0b}",
                "{OnGround:2b}",
                "{OnGround:1}",
                "{Invulnerable:1b}",
                "{Invulnerable:0b}",
                "{NoGravity:1b}",
                "{NoGravity:0b}",
                "{Silent:1b}",
                "{Silent:0b}",
                "{Glowing:1b}",
                "{Glowing:0b}",
                "{Fire:80s}",
                "{Fire:-1s}",
                "{Fire:80}",
                "{Air:180s}",
                "{Air:300s}",
                "{PortalCooldown:42}",
                "{PortalCooldown:0}",
                "{PortalCooldown:42s}",
                "{UUID:[I;305419896,-1698898192,287454020,1432778632]}",
                "{UUID:[I;1,2,3,4]}",
                "{UUID:[I;1,2,3]}",
                "{Pos:[12.5d,64.25d,-99.75d]}",
                "{Pos:[64.25d]}",
                "{Pos:[12.5f]}",
                "{Pos:[]}",
                "{Pos:[12.5d,64.25d,-99.75d,0.0d]}",
                "{Motion:[0.125d,-0.5d,0.75d]}",
                "{Motion:[-0.5d]}",
                "{Motion:[9.0d]}",
                "{Rotation:[135.5f,-22.25f]}",
                "{Rotation:[-22.25f]}",
                "{Rotation:[135.5d]}",
                "{Rotation:[]}",
                "{Tags:[\"boss\"]}",
                "{Tags:[\"phase_2\",\"boss\"]}",
                "{Tags:[\"boss\",\"missing\"]}",
                "{Tags:[]}",
                "{Tags:[1]}",
                "{Health:15.5f}",
                "{Health:20.0f}",
                "{Health:15.5d}",
                "{SelectedItemSlot:4}",
                "{SelectedItemSlot:0}",
                "{SelectedItemSlot:4s}",
                "{OnGround:1b,NoGravity:1b,Tags:[\"boss\"],SelectedItemSlot:4,Health:15.5f}",
                "{OnGround:0b,NoGravity:1b}",
                "{OnGround:1b,Silent:0b}"
        };

        for (Entity entity : List.of(player, quietMarker)) {
            CompoundTag full = vanillaSaveWithoutId(entity);
            if (entity instanceof SpyPlayer sp) sp.addAdditionalSaveCalls.set(0);
            if (entity instanceof SpyMarker sm) sm.addAdditionalSaveCalls.set(0);

            for (String snbt : snbtCases) {
                CompoundTag expected = parseSnbt(snbt);
                boolean vanillaMatch = NbtUtils.compareNbt(expected, full, true);
                boolean bridgeMatch = EntityNbtFilterBridge.matchesNbtPredicate(entity, expected);
                Object cachedKeys = EntityNbtFilterBridge.extractPredicateKeyCache(expected);
                boolean cachedMatch = EntityNbtFilterBridge.matchesNbtPredicateCached(entity, expected, cachedKeys, null);

                assertEquals(vanillaMatch, bridgeMatch,
                        "matchesNbtPredicate mismatch on " + entity.getClass().getSimpleName() + " for " + snbt);
                assertEquals(vanillaMatch, cachedMatch,
                        "matchesNbtPredicateCached mismatch on " + entity.getClass().getSimpleName() + " for " + snbt);
            }

            if (entity instanceof SpyPlayer sp) {
                assertEquals(0, sp.addAdditionalSaveCalls.get(),
                        "All 15 base keys on SpyPlayer must match with zero saveWithoutId invocations");
            }
        }

        // Verify multi-key predicate short-circuits on a failing base key without calling saveWithoutId
        quietMarker.addAdditionalSaveCalls.set(0);
        assertFalse(EntityNbtFilterBridge.matchesNbtPredicate(
                quietMarker, parseSnbt("{OnGround:1b,CustomExtra:1}")));
        assertEquals(0, quietMarker.addAdditionalSaveCalls.get(),
                "Failing base key in multi-key predicate must short-circuit before saveWithoutId");
    }

    // -------------------------------------------------------------------------
    // 4. Subclass override safety & AbstractVillager side-effect preservation
    // -------------------------------------------------------------------------

    @Test
    void customSaveWithoutIdOverrideIsNeverBypassedByDirectFastPath() throws Exception {
        CustomSaveMarker custom = new CustomSaveMarker(LEVEL);
        setField(custom, Entity.class, "onGround", false);
        assertFalse(EntityNbtFilterBridge.usesVanillaSaveWithoutId(custom),
                "Subclass overriding saveWithoutId must be detected by ClassValue");

        CompoundTag saved = EntityNbtFilterBridge.saveFilteredSingle(custom, "OnGround");
        assertTrue(saved.contains("OnGround"));
        assertEquals(1, custom.customSaveCalls.get(),
                "Overridden saveWithoutId must be invoked rather than bypassed");
        assertTrue(EntityNbtFilterBridge.matchesNbtPredicate(custom, parseSnbt("{OnGround:1b}")));
        assertEquals(2, custom.customSaveCalls.get());
    }

    @Test
    void abstractVillagerOfferSideEffectIsPreservedOnDirectFastPath() throws Exception {
        CountingVillager villager = alloc(CountingVillager.class);
        villager.offerCalls = new AtomicInteger();
        setField(villager, Entity.class, "level", LEVEL);
        setField(villager, Entity.class, "onGround", true);

        EntityNbtFilterBridge.saveFilteredSingle(villager, "OnGround");
        assertEquals(1, villager.offerCalls.get(),
                "Direct single-key fast path must preserve AbstractVillager.getOffers() side effect");

        EntityNbtFilterBridge.matchesNbtPredicateSingle(villager, parseSnbt("{OnGround:1b}"), "OnGround");
        assertEquals(2, villager.offerCalls.get(),
                "Direct zero-alloc predicate fast path must preserve AbstractVillager.getOffers() side effect");
    }

    // -------------------------------------------------------------------------
    // Test helpers / stubs
    // -------------------------------------------------------------------------

    static final class StubLevel extends ServerLevel {
        RegistryAccess stubRegistries;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override
        public RegistryAccess registryAccess() {
            return stubRegistries;
        }

        @Override
        public MinecraftServer getServer() {
            return null;
        }
    }

    static final class SpyMarker extends Marker {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyMarker(Level level) {
            super(EntityType.MARKER, level);
        }

        //? if >=1.21.6 {
        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override
        //protected void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }

    static final class SpyArmorStand extends ArmorStand {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyArmorStand(Level level) {
            super(EntityType.ARMOR_STAND, level);
        }

        //? if >=1.21.6 {
        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override
        //public void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }

    static final class SpyPlayer extends Player {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyPlayer(Level level, GameProfile profile) {
            //? if >=1.21.6 {
            super(level, profile);
            //? } else {
            //super(level, BlockPos.ZERO, 0.0f, profile);
            //? }
        }

        //? if >=1.21.6 {
        @Override
        public GameType gameMode() {
            return GameType.SURVIVAL;
        }

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override
        //public boolean isSpectator() {
        //    return false;
        //}
        //
        //@Override
        //public boolean isCreative() {
        //    return false;
        //}
        //
        //@Override
        //public void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }

    static final class CustomSaveMarker extends Marker {
        final AtomicInteger customSaveCalls = new AtomicInteger();

        CustomSaveMarker(Level level) {
            super(EntityType.MARKER, level);
        }

        //? if >=1.21.6 {
        @Override
        public void saveWithoutId(ValueOutput output) {
            customSaveCalls.incrementAndGet();
            output.putBoolean("OnGround", true);
        }
        //? } else {
        //@Override
        //public CompoundTag saveWithoutId(CompoundTag output) {
        //    customSaveCalls.incrementAndGet();
        //    output.putBoolean("OnGround", true);
        //    return output;
        //}
        //? }
    }

    static final class CountingVillager extends Villager {
        AtomicInteger offerCalls;

        CountingVillager() {
            super(null, null);
        }

        @Override
        public MerchantOffers getOffers() {
            offerCalls.incrementAndGet();
            return new MerchantOffers();
        }
    }
}
