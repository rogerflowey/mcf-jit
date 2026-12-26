package com.mcfjit.turbo.nbt;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.ArmorStand;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.Villager;
//? } else {
//import net.minecraft.world.entity.npc.Villager;
//? }
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies P3 generic selective NBT serialization &amp; deserialization across MC 1.20.4–1.21.11:
 * <ul>
 *   <li>{@link SelectiveNbtKeys} bitmask, cross-field dependencies ({@code VillagerData}/{@code Age} -&gt; Brain),
 *       {@code AbstractVillager}-only {@code Inventory} exclusion, and modded {@code saveWithoutId}/{@code load} guards.</li>
 *   <li>{@code ExcludingValueOutput} + {@code PatchingValueInput} (MC &gt;=1.21.6) and
 *       {@code ExcludingCompoundTag} + {@code PatchingCompoundTag} (MC &lt;1.21.6) skipping heavy keys
 *       while preserving non-excluded and arbitrary unknown/modded keys bit-for-bit.</li>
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
        CustomLoadMarker() { super(EntityType.MARKER, null); }

        //? if >=1.21.6 {
        @Override
        public void load(ValueInput input) {
            super.load(input);
        }
        //? } else {
        //@Override
        //public void load(CompoundTag nbt) {
        //    super.load(nbt);
        //}
        //? }
    }

    @Test
    void selectiveNbtKeysDependenciesVillagerInventoryAndCustomLoadGuard() {
        Villager villager = alloc(Villager.class);
        ArmorStand stand = alloc(ArmorStand.class);
        CustomLoadMarker customLoad = alloc(CustomLoadMarker.class);

        // Plain non-heavy key write on Villager excludes Brain, Offers, Gossips, Inventory, etc.
        int vMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, "NoAI");
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_BRAIN);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_OFFERS);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_GOSSIPS);
        assertNotEquals(0, vMask & SelectiveNbtKeys.BIT_INVENTORY,
                "Villager (AbstractVillager) must exclude Inventory on non-Inventory writes");

        // Non-AbstractVillager must NOT exclude Inventory (e.g. Allay/Piglin/Pillager)
        int standMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(stand, "NoGravity");
        assertEquals(0, standMask & SelectiveNbtKeys.BIT_INVENTORY,
                "Non-AbstractVillager entity must NEVER exclude Inventory");
        assertNotEquals(0, standMask & SelectiveNbtKeys.BIT_BRAIN);

        // Cross-field dependency: modifying VillagerData, VillagerDataFinalized, or Age must NOT exclude Brain!
        for (String brainDepKey : List.of("VillagerData", "VillagerDataFinalized", "Age", "Brain")) {
            int depMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, brainDepKey);
            assertEquals(0, depMask & SelectiveNbtKeys.BIT_BRAIN,
                    "Modifying " + brainDepKey + " must clear BIT_BRAIN so Villager.refreshBrain runs");
            assertNotEquals(0, depMask & SelectiveNbtKeys.BIT_OFFERS,
                    "Unrelated heavy key Offers stays excluded when modifying " + brainDepKey);
        }

        // Modifying a heavy key excludes all OTHER heavy keys, never itself
        int offersMask = SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, "Offers");
        assertEquals(0, offersMask & SelectiveNbtKeys.BIT_OFFERS);
        assertNotEquals(0, offersMask & SelectiveNbtKeys.BIT_BRAIN);
        assertNotEquals(0, offersMask & SelectiveNbtKeys.BIT_GOSSIPS);

        // Multi-key merge
        int multiMask = SelectiveNbtKeys.computeExcludedEntityMask(villager, Set.of("CustomName", "Age"));
        assertEquals(0, multiMask & SelectiveNbtKeys.BIT_CUSTOM_NAME);
        assertEquals(0, multiMask & SelectiveNbtKeys.BIT_BRAIN);
        assertNotEquals(0, multiMask & SelectiveNbtKeys.BIT_OFFERS);

        // Null modified key or custom Entity.load override must return 0 (safe full save/load fallback)
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMaskSingle(villager, null));
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMask(villager, null));
        assertFalse(EntityNbtFilterBridge.usesVanillaLoad(customLoad),
                "Subclass overriding Entity.load must be detected");
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMaskSingle(customLoad, "NoGravity"),
                "Custom Entity.load subclass must fall back to full save/load");

        // Modded subclass NOT overriding Entity.load (only extending Marker/Mob outside net.minecraft.*)
        // MUST ALSO fail closed cleanly!
        ModdedCustomMob moddedMob = alloc(ModdedCustomMob.class);
        assertFalse(EntityNbtFilterBridge.usesVanillaLoad(moddedMob),
                "Modded Entity subclass outside net.minecraft.* must fail closed for usesVanillaLoad");
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMaskSingle(moddedMob, "NoAI"),
                "Modded Entity subclass must receive 0 exclusion mask (full Vanilla save/load)");
        assertEquals(0, SelectiveNbtKeys.computeExcludedEntityMask(moddedMob, Set.of("NoAI", "Silent")));
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(moddedMob, "minecraft:entities/pig"),
                "Modded Mob subclass must fail closed for direct DeathLootTable write");
        assertFalse(EntityNbtFilterBridge.writeEntityCustomDataDirect(moddedMob, new CompoundTag()),
                "Modded Entity subclass must fail closed for direct custom data write");

        // Real vanilla classes (net.minecraft.*) remain eligible for selective load & write
        assertTrue(EntityNbtFilterBridge.usesVanillaLoad(villager),
                "Vanilla Villager (net.minecraft.*) must remain eligible for selective load");
        assertTrue(EntityNbtFilterBridge.usesVanillaLoad(stand),
                "Vanilla ArmorStand (net.minecraft.*) must remain eligible for selective load");
    }

    private static final class ModdedCustomMob extends net.minecraft.world.entity.Mob {
        ModdedCustomMob() {
            super(EntityType.ZOMBIE, null);
        }
    }

    @Test
    void excludingOutputAndPatchingInputSkipHeavyKeysAndPreserveModdedKeys() {
        int mask = SelectiveNbtKeys.BIT_BRAIN
                | SelectiveNbtKeys.BIT_OFFERS
                | SelectiveNbtKeys.BIT_GOSSIPS
                | SelectiveNbtKeys.BIT_ATTRIBUTES
                | SelectiveNbtKeys.BIT_ACTIVE_EFFECTS
                | SelectiveNbtKeys.BIT_TAGS;

        //? if >=1.21.6 {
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
        assertFalse(partial.contains("Brain"), "Excluded Brain must not be serialized");
        assertFalse(partial.contains("Offers"), "Excluded Offers must not be serialized");
        assertFalse(partial.contains("Gossips"), "Excluded Gossips must not be serialized");
        assertFalse(partial.contains("Tags"), "Excluded Tags must not be serialized");

        // Now wrap a compound containing BOTH heavy + modded keys in PatchingValueInput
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

        assertTrue(patchIn.read("Brain", Codec.STRING).isEmpty(), "Excluded key must read empty");
        assertTrue(patchIn.read("Offers", Codec.STRING).isEmpty(), "Excluded key must read empty");
        assertEquals(18.5f, patchIn.getFloatOr("Health", 0.0f));
        assertTrue(patchIn.getBooleanOr("NoAI", false));
        assertEquals(777, patchIn.getIntOr("mod:custom_mana", 0));
        //? } else {
        //ExcludingCompoundTag out = ExcludingCompoundTag.of(mask);
        //assertTrue(FilteringCompoundTag.shouldSkipKey(out, "Brain"));
        //assertTrue(FilteringCompoundTag.shouldSkipKey(out, "Attributes"));
        //assertTrue(FilteringCompoundTag.shouldSkipKey(out, "Offers"));
        //assertFalse(FilteringCompoundTag.shouldSkipKey(out, "Health"));
        //assertFalse(FilteringCompoundTag.shouldSkipKey(out, "mod:custom_mana"));
        //
        //out.putFloat("Health", 18.5f);
        //out.putBoolean("NoAI", true);
        //out.putInt("mod:custom_mana", 777);
        //out.putString("Brain", "huge_brain_payload");
        //out.putString("Offers", "huge_offers_payload");
        //ListTag tags = new ListTag();
        //tags.add(StringTag.valueOf("t1"));
        //out.put("Tags", tags);
        //
        //CompoundTag partial = out.toPlainCompoundTag();
        //assertTrue(partial.contains("Health"));
        //assertTrue(partial.contains("NoAI"));
        //assertTrue(partial.contains("mod:custom_mana"));
        //assertFalse(partial.contains("Brain"));
        //assertFalse(partial.contains("Offers"));
        //assertFalse(partial.contains("Tags"));
        //
        //CompoundTag full = partial.copy();
        //full.putString("Brain", "stale_brain");
        //full.put("Offers", new CompoundTag());
        //PatchingCompoundTag patchIn = PatchingCompoundTag.of(full, mask);
        //assertTrue(PatchingCompoundTag.shouldSkipBit(patchIn, SelectiveNbtKeys.BIT_BRAIN));
        //assertFalse(patchIn.contains("Brain"));
        //assertFalse(patchIn.contains("Offers"));
        //assertNull(patchIn.get("Brain"));
        //assertEquals(18.5f, patchIn.getFloat("Health"));
        //assertEquals(777, patchIn.getInt("mod:custom_mana"));
        //? }
    }

    @Test
    void allSelectiveLoadMixinsExistAndUseZeroOverwriteOrRedirect() throws Exception {
        List<String> classes = List.of(
                "com.mcfjit.turbo.mixin.MixinEntityFilterGuard",
                "com.mcfjit.turbo.mixin.MixinLivingEntityFilterGuard",
                "com.mcfjit.turbo.mixin.MixinAbstractVillagerLoadGuard",
                "com.mcfjit.turbo.mixin.MixinVillagerLoadGuard",
                "com.mcfjit.turbo.mixin.MixinDataCommands"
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
        // MC 1.21.2+ (both CompoundTag 1.21.2-1.21.5 and ValueInput >=1.21.6) clears CustomName
        // when omitted from Entity.load; MixinEntityFilterGuard must guard against wiping it.
        //? if >=1.21.2 {
        Class<?> entityGuard = Class.forName("com.mcfjit.turbo.mixin.MixinEntityFilterGuard");
        boolean hasCustomNameGuard = false;
        for (Method m : entityGuard.getDeclaredMethods()) {
            if ("dpturbo$preserveCustomNameOnPatchLoad".equals(m.getName())) {
                hasCustomNameGuard = true;
                break;
            }
        }
        assertTrue(hasCustomNameGuard,
                "MixinEntityFilterGuard must declare dpturbo$preserveCustomNameOnPatchLoad on MC >=1.21.2");
        //? }
    }
}
