package com.mcfjit.turbo.nbt;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies P3 generic selective NBT serialization &amp; deserialization across MC 26.1.2–26.4.1:
 * <ul>
 *   <li>{@link SelectiveNbtKeys} bitmask, cross-field dependencies ({@code VillagerData}/{@code Age} -&gt; Brain),
 *       {@code AbstractVillager}-only {@code Inventory} exclusion, and modded {@code saveWithoutId}/{@code load} guards.</li>
 *   <li>{@link ExcludingValueOutput} + {@link PatchingValueInput} skipping heavy keys while preserving
 *       non-excluded and arbitrary unknown/modded keys bit-for-bit.</li>
 *   <li>Zero {@code @Overwrite} / {@code @Redirect} on all selective-deserialization Mixins.</li>
 * </ul>
 */
class SelectiveNbtDeserializationTest {

    private static Unsafe UNSAFE;
    private static RegistryAccess REGISTRIES;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
        REGISTRIES = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static final class CustomLoadMarker extends Marker {
        CustomLoadMarker() { super(null, null); }

        @Override
        public void load(ValueInput input) {
            super.load(input);
        }
    }

    @Test
    void selectiveNbtKeysDependenciesVillagerInventoryAndCustomLoadGuard() {
        Villager villager = alloc(Villager.class);
        ArmorStand stand = alloc(ArmorStand.class);
        CustomLoadMarker customLoad = alloc(CustomLoadMarker.class);

        int vMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, "NoAI");
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_BRAIN);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_OFFERS);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_GOSSIPS);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_INVENTORY);

        int standMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(stand, "NoGravity");
        assertEquals(0, standMask & SelectiveNbtKeys.BIT_INVENTORY);
        assertNotEquals(0, standMask & SelectiveNbtKeys.BIT_BRAIN);

        for (String brainDepKey : List.of("VillagerData", "VillagerDataFinalized", "Age", "Brain")) {
            int depMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, brainDepKey);
            assertEquals(0, depMask & SelectiveNbtKeys.BIT_BRAIN,
                    "Modifying " + brainDepKey + " must clear BIT_BRAIN so Villager.refreshBrain runs");
            assertNotEquals(0, depMask & SelectiveNbtKeys.BIT_OFFERS);
        }

        int offersMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, "Offers");
        assertEquals(0, offersMask & SelectiveNbtKeys.BIT_OFFERS);
        assertNotEquals(0, offersMask & SelectiveNbtKeys.BIT_BRAIN);

        int multiMask = SelectiveNbtKeys.computeExcludedEntityMask(villager, Set.of("CustomName", "Age"));
        assertEquals(0, multiMask & SelectiveNbtKeys.BIT_CUSTOM_NAME);
        assertEquals(0, multiMask & SelectiveNbtKeys.BIT_BRAIN);
        assertNotEquals(0, multiMask & SelectiveNbtKeys.BIT_OFFERS);

        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, null));
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMask(villager, null));
        assertFalse(EntityNbtFilterBridge.usesVanillaLoad(customLoad));
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMaskSingle(customLoad, "NoGravity"));
    }

    @Test
    void excludingOutputAndPatchingInputSkipHeavyKeysAndPreserveModdedKeys() {
        int mask = SelectiveNbtKeys.BIT_BRAIN
                | SelectiveNbtKeys.BIT_OFFERS
                | SelectiveNbtKeys.BIT_GOSSIPS
                | SelectiveNbtKeys.BIT_ATTRIBUTES
                | SelectiveNbtKeys.BIT_ACTIVE_EFFECTS
                | SelectiveNbtKeys.BIT_TAGS;

        TagValueOutput delegate = EntityNbtFilterBridge.createTagValueOutput(REGISTRIES);
        ExcludingValueOutput out = ExcludingValueOutput.of(delegate, mask);

        assertTrue(FilteringValueOutput.shouldSkipKey(out, "Brain"));
        assertTrue(FilteringValueOutput.shouldSkipKey(out, "Offers"));
        assertTrue(FilteringValueOutput.shouldSkipKey(out, "attributes"));
        assertTrue(FilteringValueOutput.shouldSkipKey(out, "Tags"));
        assertFalse(FilteringValueOutput.shouldSkipKey(out, "Health"));
        assertFalse(FilteringValueOutput.shouldSkipKey(out, "mod:custom_mana"));

        out.putFloat("Health", 18.5f);
        out.putBoolean("NoAI", true);
        out.putInt("mod:custom_mana", 777);
        out.store("Brain", Codec.STRING, "huge_brain_payload");
        out.store("Offers", Codec.STRING, "huge_offers_payload");
        out.child("Gossips").putInt("reputation", 100);
        out.list("Tags", Codec.STRING).add("t1");
        out.list("mod:abilities", Codec.STRING).add("fireball");

        CompoundTag partial = out.buildResult();
        assertTrue(partial.contains("Health"));
        assertTrue(partial.contains("NoAI"));
        assertTrue(partial.contains("mod:custom_mana"));
        assertTrue(partial.contains("mod:abilities"));
        assertFalse(partial.contains("Brain"));
        assertFalse(partial.contains("Offers"));
        assertFalse(partial.contains("Gossips"));
        assertFalse(partial.contains("Tags"));

        CompoundTag full = partial.copy();
        full.putString("Brain", "stale_brain");
        full.putString("Offers", "stale_offers");
        ValueInput baseIn = EntityNbtFilterBridge.createTagValueInput(REGISTRIES, full);
        PatchingValueInput patchIn = PatchingValueInput.of(
                baseIn, EntityNbtFilterBridge.getOrCreateValueInputContext(REGISTRIES), mask);

        assertTrue(PatchingValueInput.shouldSkipBit(patchIn, SelectiveNbtKeys.BIT_BRAIN));
        assertTrue(PatchingValueInput.shouldSkipKey(patchIn, "Offers"));
        assertFalse(PatchingValueInput.shouldSkipKey(patchIn, "Health"));
        assertFalse(PatchingValueInput.shouldSkipKey(patchIn, "mod:custom_mana"));

        assertNotNull(patchIn.lookup());
        assertTrue(patchIn.read("Brain", Codec.STRING).isEmpty());
        assertTrue(patchIn.read("Offers", Codec.STRING).isEmpty());
        assertEquals(18.5f, patchIn.getFloatOr("Health", 0.0f));
        assertTrue(patchIn.getBooleanOr("NoAI", false));
        assertEquals(777, patchIn.getIntOr("mod:custom_mana", 0));
    }

    @Test
    void allSelectiveLoadMixinsExistAndUseZeroOverwriteOrRedirect() throws Exception {
        List<String> classes = List.of(
                "com.mcfjit.turbo.mixin.MixinEntityFilterGuard",
                "com.mcfjit.turbo.mixin.MixinLivingEntityFilterGuard",
                "com.mcfjit.turbo.mixin.MixinAbstractVillagerLoadGuard",
                "com.mcfjit.turbo.mixin.MixinVillagerLoadGuard",
                "com.mcfjit.turbo.mixin.MixinDataCommands",
                "com.mcfjit.turbo.mixin.InvokerBaseContainerBlockEntity"
        );
        for (String name : classes) {
            Class<?> cls = Class.forName(name);
            for (Method m : cls.getDeclaredMethods()) {
                for (var ann : m.getDeclaredAnnotations()) {
                    String annName = ann.annotationType().getName();
                    assertNotEquals("org.spongepowered.asm.mixin.Overwrite", annName,
                            name + "#" + m.getName() + " must not use @Overwrite");
                    assertNotEquals("org.spongepowered.asm.mixin.injection.Redirect", annName,
                            name + "#" + m.getName() + " must not use @Redirect");
                }
            }
        }
    }
}
