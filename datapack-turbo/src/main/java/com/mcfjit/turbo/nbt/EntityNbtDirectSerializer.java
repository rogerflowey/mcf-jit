package com.mcfjit.turbo.nbt;

//? if >=1.21.6 {
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import com.mojang.serialization.DataResult;
import net.minecraft.core.NonNullList;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.storage.TagValueOutput;
//? } else {
//import com.mcfjit.turbo.mixin.AccessorMarkerData;
//import net.minecraft.world.entity.Marker;
//? }
import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;

/**
 * Package-private collaborator for {@link EntityNbtFilterBridge} implementing Vanilla-faithful
 * direct entity field serialization, zero-allocation NBT predicate matching, cached ItemStack/container
 * encoding, and direct {@code data} custom-compound access.
 */
final class EntityNbtDirectSerializer {

    static final String SELECTED_ITEM_KEY = "SelectedItem";
    private static final int MAX_DIRECT_MULTI_KEYS = 16;
    //? if >=1.21.6 {
    private static final int MAX_ENTITY_TAG_COUNT = 1024;
    private static final EquipmentSlot[] EQUIPMENT_SLOTS = EquipmentSlot.values();
    //? }

    private EntityNbtDirectSerializer() {}

    static boolean canWriteDirectBaseKey(Entity entity, String key) {
        return switch (key) {
            case "OnGround", "Invulnerable", "NoGravity", "Silent", "Glowing",
                 "Fire", "Air", "PortalCooldown", "TicksFrozen", "CustomNameVisible",
                 "UUID", "Pos", "Motion", "Rotation", "Tags" -> true;
            case "Health", "HurtTime", "DeathTime", "HurtByTimestamp", "AbsorptionAmount", "FallFlying" ->
                    entity instanceof LivingEntity;
            case "NoAI", "LeftHanded", "CanPickUpLoot", "PersistenceRequired" ->
                    entity instanceof Mob;
            case "Age" -> entity instanceof AgeableMob || entity instanceof ItemEntity;
            case "Sitting" -> entity instanceof TamableAnimal;
            case "SelectedItemSlot" -> entity instanceof Player;
            case "data" -> hasDirectEntityDataKey(entity);
            default -> false;
        };
    }

    /**
     * Single source of truth for reading a base Vanilla entity top-level NBT key directly as a
     * {@link Tag} without invoking {@code Entity.saveWithoutId} or allocating a wrapping {@link CompoundTag}.
     * Returns {@code null} when the key is omitted in Vanilla (e.g. {@code NoGravity==false},
     * empty {@code Tags}), unsupported on {@code entity}'s class, or exceeds direct fast-path limits.
     */
    @Nullable
    static Tag readDirectBaseKeyTag(Entity entity, String key) {
        return switch (key) {
            case "OnGround" -> ByteTag.valueOf(entity.onGround());
            case "Invulnerable" -> ByteTag.valueOf(entity.isInvulnerable());
            case "NoGravity" -> entity.isNoGravity() ? ByteTag.ONE : null;
            case "Silent" -> entity.isSilent() ? ByteTag.ONE : null;
            case "Glowing" -> entity.hasGlowingTag() ? ByteTag.ONE : null;
            case "Fire" -> ShortTag.valueOf((short) entity.getRemainingFireTicks());
            case "Air" -> ShortTag.valueOf((short) entity.getAirSupply());
            case "PortalCooldown" -> IntTag.valueOf(entity.getPortalCooldown());
            case "TicksFrozen" -> {
                int tf = entity.getTicksFrozen();
                yield tf > 0 ? IntTag.valueOf(tf) : null;
            }
            case "CustomNameVisible" -> entity.isCustomNameVisible() ? ByteTag.ONE : null;
            case "UUID" -> {
                UUID uuid = entity.getUUID();
                yield uuid == null ? null : new IntArrayTag(UUIDUtil.uuidToIntArray(uuid));
            }
            case "Pos" -> {
                Entity vehicle = entity.getVehicle();
                double x;
                double y;
                double z;
                if (vehicle != null) {
                    if (vehicle.position() == null || entity.position() == null) {
                        yield null;
                    }
                    x = vehicle.getX();
                    y = entity.getY();
                    z = vehicle.getZ();
                } else {
                    Vec3 pos = entity.position();
                    if (pos == null) {
                        yield null;
                    }
                    x = pos.x;
                    y = pos.y;
                    z = pos.z;
                }
                ListTag list = new ListTag();
                list.add(DoubleTag.valueOf(x));
                list.add(DoubleTag.valueOf(y));
                list.add(DoubleTag.valueOf(z));
                yield list;
            }
            case "Motion" -> {
                Vec3 mot = entity.getDeltaMovement();
                if (mot == null) {
                    yield null;
                }
                ListTag list = new ListTag();
                list.add(DoubleTag.valueOf(mot.x));
                list.add(DoubleTag.valueOf(mot.y));
                list.add(DoubleTag.valueOf(mot.z));
                yield list;
            }
            case "Rotation" -> {
                ListTag list = new ListTag();
                list.add(FloatTag.valueOf(entity.getYRot()));
                list.add(FloatTag.valueOf(entity.getXRot()));
                yield list;
            }
            case "Tags" -> {
                Set<String> tags = entity.getTags();
                if (tags == null || tags.isEmpty()) {
                    yield null;
                }
                //? if >=1.21.6 {
                if (tags.size() > MAX_ENTITY_TAG_COUNT) {
                    yield null;
                }
                //? }
                ListTag list = new ListTag();
                for (String tag : tags) {
                    list.add(StringTag.valueOf(tag));
                }
                yield list;
            }
            case "Health" -> (entity instanceof LivingEntity living) ? FloatTag.valueOf(living.getHealth()) : null;
            case "HurtTime" -> (entity instanceof LivingEntity living) ? ShortTag.valueOf((short) living.hurtTime) : null;
            case "DeathTime" -> (entity instanceof LivingEntity living) ? ShortTag.valueOf((short) living.deathTime) : null;
            case "HurtByTimestamp" -> (entity instanceof LivingEntity living) ? IntTag.valueOf(living.getLastHurtByMobTimestamp()) : null;
            case "AbsorptionAmount" -> (entity instanceof LivingEntity living) ? FloatTag.valueOf(living.getAbsorptionAmount()) : null;
            case "FallFlying" -> (entity instanceof LivingEntity living) ? ByteTag.valueOf(living.isFallFlying()) : null;
            case "NoAI" -> (entity instanceof Mob mob && mob.isNoAi()) ? ByteTag.ONE : null;
            case "LeftHanded" -> (entity instanceof Mob mob) ? ByteTag.valueOf(mob.isLeftHanded()) : null;
            case "CanPickUpLoot" -> (entity instanceof Mob mob) ? ByteTag.valueOf(mob.canPickUpLoot()) : null;
            case "PersistenceRequired" -> (entity instanceof Mob mob) ? ByteTag.valueOf(mob.isPersistenceRequired()) : null;
            case "Age" -> {
                if (entity instanceof AgeableMob am) yield IntTag.valueOf(am.getAge());
                if (entity instanceof ItemEntity ie) yield ShortTag.valueOf((short) ie.getAge());
                yield null;
            }
            case "Sitting" -> (entity instanceof TamableAnimal ta) ? ByteTag.valueOf(ta.isOrderedToSit()) : null;
            case "SelectedItemSlot" -> {
                if (!(entity instanceof Player player)) yield null;
                Inventory inv = player.getInventory();
                if (inv == null) yield null;
                //? if >=1.21.6 {
                yield IntTag.valueOf(inv.getSelectedSlot());
                //? } else {
                //yield IntTag.valueOf(inv.selected);
                //? }
            }
            default -> null;
        };
    }

    /**
     * Zero-allocation existence check for base Vanilla entity top-level NBT keys.
     * Returns {@link Boolean#TRUE}, {@link Boolean#FALSE}, or {@code null} if unknown/unhandled.
     */
    @Nullable
    static Boolean checkDirectBaseKeyExists(Entity entity, String key) {
        return switch (key) {
            case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air",
                 "PortalCooldown", "UUID" -> Boolean.TRUE;
            case "NoGravity" -> entity.isNoGravity();
            case "Silent" -> entity.isSilent();
            case "Glowing" -> entity.hasGlowingTag();
            case "CustomNameVisible" -> entity.isCustomNameVisible();
            case "CustomName" -> entity.getCustomName() != null;
            case "TicksFrozen" -> entity.getTicksFrozen() > 0;
            case "Tags" -> !entity.getTags().isEmpty();
            case "Health", "HurtTime", "DeathTime", "HurtByTimestamp", "AbsorptionAmount", "FallFlying" ->
                    (entity instanceof LivingEntity) ? Boolean.TRUE : null;
            case "NoAI" -> (entity instanceof Mob m) ? m.isNoAi() : null;
            case "LeftHanded", "CanPickUpLoot", "PersistenceRequired" ->
                    (entity instanceof Mob) ? Boolean.TRUE : null;
            case "Age" -> (entity instanceof AgeableMob || entity instanceof ItemEntity) ? Boolean.TRUE : null;
            case "Sitting" -> (entity instanceof TamableAnimal) ? Boolean.TRUE : null;
            case "SelectedItemSlot" -> (entity instanceof Player);
            case "SelectedItem" -> (entity instanceof Player p) ? !p.getMainHandItem().isEmpty() : Boolean.FALSE;
            case "Item" -> (entity instanceof ItemEntity ie) ? !ie.getItem().isEmpty() : null;
            case "playerGameType" -> (entity instanceof ServerPlayer);
            default -> null;
        };
    }

    static boolean writeDirectBaseKey(Entity entity, String key, CompoundTag out) {
        if ("data".equals(key)) {
            if (!hasDirectEntityDataKey(entity)) {
                return false;
            }
            CompoundTag customTag = readEntityCustomDataReadOnly(entity);
            if (customTag != null) {
                out.put("data", customTag.copy());
            }
            //? if <1.21.6 {
            //else {
            //    return false;
            //}
            //? }
            return true;
        }
        switch (key) {
            case "NoGravity" -> {
                if (entity.isNoGravity()) out.putBoolean("NoGravity", true);
                return true;
            }
            case "Silent" -> {
                if (entity.isSilent()) out.putBoolean("Silent", true);
                return true;
            }
            case "Glowing" -> {
                if (entity.hasGlowingTag()) out.putBoolean("Glowing", true);
                return true;
            }
            case "TicksFrozen" -> {
                int tf = entity.getTicksFrozen();
                if (tf > 0) out.putInt("TicksFrozen", tf);
                return true;
            }
            case "CustomNameVisible" -> {
                if (entity.isCustomNameVisible()) out.putBoolean("CustomNameVisible", true);
                return true;
            }
            case "NoAI" -> {
                if (!(entity instanceof Mob mob)) return false;
                if (mob.isNoAi()) out.putBoolean("NoAI", true);
                return true;
            }
            case "Tags" -> {
                Set<String> tags = entity.getTags();
                if (tags == null) return false;
                //? if >=1.21.6 {
                if (tags.size() > MAX_ENTITY_TAG_COUNT) return false;
                //? }
                if (!tags.isEmpty()) {
                    ListTag list = new ListTag();
                    for (String tag : tags) {
                        list.add(StringTag.valueOf(tag));
                    }
                    out.put("Tags", list);
                }
                return true;
            }
            default -> {
                Tag direct = readDirectBaseKeyTag(entity, key);
                if (direct == null) {
                    return false;
                }
                out.put(key, direct);
                return true;
            }
        }
    }

    //? if >=1.21.6 {
    @Nullable
    static CompoundTag encodeEntityEquipmentCached(EntityEquipment eq, HolderLookup.Provider registries) {
        boolean isPlayerEq = eq instanceof net.minecraft.world.entity.player.PlayerEquipment;
        CompoundTag equipTag = new CompoundTag();
        for (EquipmentSlot slot : EQUIPMENT_SLOTS) {
            // PlayerEquipment overrides get(MAINHAND) to read Inventory.getSelectedItem(),
            // while EntityEquipment.CODEC only serializes the backing EnumMap (never MAINHAND on players).
            if (isPlayerEq && slot == EquipmentSlot.MAINHAND) {
                continue;
            }
            ItemStack stack = eq.get(slot);
            if (!stack.isEmpty()) {
                CompoundTag encoded = TurboItemNbtCompat.encodeItemStackCached(stack, registries);
                if (encoded == null) {
                    return null;
                }
                equipTag.put(slot.getSerializedName(), encoded);
            }
        }
        return equipTag;
    }

    @Nullable
    static ListTag encodeNonNullListSlotsCached(NonNullList<ItemStack> items, HolderLookup.Provider registries) {
        int size = items.size();
        ListTag list = new ListTag();
        for (int i = 0; i < size; i++) {
            ItemStack stack = items.get(i);
            if (!stack.isEmpty()) {
                if (i > 255) {
                    return null;
                }
                CompoundTag encoded = TurboItemNbtCompat.encodeItemStackCached(stack, registries);
                if (encoded == null) {
                    return null;
                }
                encoded.putByte("Slot", (byte) i);
                list.add(encoded);
            }
        }
        return list;
    }

    @Nullable
    static ListTag encodeContainerSlotsCached(Container container, HolderLookup.Provider registries) {
        int size = container.getContainerSize();
        ListTag list = new ListTag();
        for (int i = 0; i < size; i++) {
            ItemStack stack = container.getItem(i);
            if (!stack.isEmpty()) {
                if (i > 255) {
                    return null;
                }
                CompoundTag encoded = TurboItemNbtCompat.encodeItemStackCached(stack, registries);
                if (encoded == null) {
                    return null;
                }
                encoded.putByte("Slot", (byte) i);
                list.add(encoded);
            }
        }
        return list;
    }
    //? }

    static void writeSelectedItem(Entity entity, CompoundTag out) {
        if (entity instanceof Player player) {
            Inventory inv = player.getInventory();
            if (inv != null) {
                TurboItemNbtCompat.writeSelectedItem(inv, entity, out, SELECTED_ITEM_KEY);
            }
        }
    }

    //? if >=1.21.6 {
    @Nullable
    static CompoundTag trySaveDirectContainerKey(Entity entity, String wantedKey) {
        if (!RegistryOpsCache.usesVanillaSaveWithoutId(entity)) {
            return null;
        }
        if ("equipment".equals(wantedKey)) {
            if (entity instanceof LivingEntity && ((Object) entity) instanceof LivingEntityEquipmentAccess acc) {
                EntityEquipment eq = acc.dpturbo$getEquipment();
                if (eq == null) {
                    return null;
                }
                CompoundTag out = new CompoundTag();
                if (!eq.isEmpty()) {
                    CompoundTag equipTag = encodeEntityEquipmentCached(eq, entity.registryAccess());
                    if (equipTag != null) {
                        out.put("equipment", equipTag);
                    } else {
                        DataResult<Tag> encoded = EntityEquipment.CODEC.encodeStart(
                                RegistryOpsCache.getOrCreateRegistryOps(entity.registryAccess()),
                                eq
                        );
                        encoded.result().ifPresent(tag -> out.put("equipment", tag));
                    }
                }
                RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
                return out;
            }
            return null;
        }
        if ("Inventory".equals(wantedKey) && entity instanceof Player player) {
            Inventory inv = player.getInventory();
            if (inv == null) {
                return null;
            }
            ListTag list = encodeNonNullListSlotsCached(inv.getNonEquipmentItems(), entity.registryAccess());
            CompoundTag out;
            if (list != null) {
                out = new CompoundTag();
                out.put("Inventory", list);
            } else {
                TagValueOutput tmp = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
                inv.save(tmp.list("Inventory", ItemStackWithSlot.CODEC));
                out = tmp.buildResult();
            }
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return out;
        }
        if ("EnderItems".equals(wantedKey) && entity instanceof Player player) {
            var ender = player.getEnderChestInventory();
            if (ender == null) {
                return null;
            }
            ListTag list = encodeContainerSlotsCached(ender, entity.registryAccess());
            CompoundTag out;
            if (list != null) {
                out = new CompoundTag();
                out.put("EnderItems", list);
            } else {
                TagValueOutput tmp = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
                ender.storeAsSlots(tmp.list("EnderItems", ItemStackWithSlot.CODEC));
                out = tmp.buildResult();
            }
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return out;
        }
        if ("Item".equals(wantedKey) && entity instanceof ItemEntity ie) {
            ItemStack stack = ie.getItem();
            CompoundTag out = new CompoundTag();
            if (!stack.isEmpty()) {
                CompoundTag encoded = TurboItemNbtCompat.encodeItemStackCached(stack, entity.registryAccess());
                if (encoded == null) {
                    return null;
                }
                out.put("Item", encoded);
            }
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return out;
        }
        return null;
    }
    //? }

    @Nullable
    static CompoundTag trySaveDirectSingle(Entity entity, String wantedKey) {
        if (!canWriteDirectBaseKey(entity, wantedKey) || !RegistryOpsCache.usesVanillaSaveWithoutId(entity)) {
            return null;
        }
        CompoundTag out = new CompoundTag();
        if (!writeDirectBaseKey(entity, wantedKey, out)) {
            return null;
        }
        RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
        return out;
    }

    @Nullable
    static CompoundTag trySaveDirectMulti(Entity entity, Set<String> wantedTopLevelKeys) {
        if (wantedTopLevelKeys.size() > MAX_DIRECT_MULTI_KEYS || !RegistryOpsCache.usesVanillaSaveWithoutId(entity)) {
            return null;
        }
        boolean wantsSelectedItem = false;
        for (String key : wantedTopLevelKeys) {
            if (SELECTED_ITEM_KEY.equals(key)) {
                wantsSelectedItem = true;
            } else if (!canWriteDirectBaseKey(entity, key)) {
                return null;
            }
        }
        CompoundTag out = new CompoundTag();
        for (String key : wantedTopLevelKeys) {
            if (SELECTED_ITEM_KEY.equals(key)) {
                continue;
            }
            if (!writeDirectBaseKey(entity, key, out)) {
                return null;
            }
        }
        if (wantsSelectedItem) {
            writeSelectedItem(entity, out);
        }
        RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
        return out;
    }

    @Nullable
    static CompoundTag readEntityCustomDataReadOnly(Entity entity) {
        //? if >=1.21.6 {
        if (((Object) entity) instanceof AccessorEntityCustomData acc) {
            return TurboItemNbtCompat.readCustomDataReadOnly(acc.dpturbo$getCustomData());
        }
        return null;
        //? } else {
        //if (entity instanceof Marker marker && ((Object) marker) instanceof AccessorMarkerData acc) {
        //    return acc.dpturbo$getData();
        //}
        //return null;
        //? }
    }

    static boolean hasDirectEntityDataKey(Entity entity) {
        //? if >=1.21.6 {
        return ((Object) entity) instanceof AccessorEntityCustomData;
        //? } else {
        //return entity instanceof Marker marker && ((Object) marker) instanceof AccessorMarkerData;
        //? }
    }

    static boolean writeEntityCustomDataDirect(Entity entity, @Nullable CompoundTag newTag) {
        if (!RegistryOpsCache.usesVanillaLoad(entity)) {
            return false;
        }
        //? if >=1.21.6 {
        if (((Object) entity) instanceof AccessorEntityCustomData acc) {
            acc.dpturbo$setCustomData((newTag == null || newTag.isEmpty()) ? CustomData.EMPTY : CustomData.of(newTag));
            return true;
        }
        return false;
        //? } else {
        //if (entity instanceof Marker marker && ((Object) marker) instanceof AccessorMarkerData acc) {
        //    acc.dpturbo$setData(newTag == null ? new CompoundTag() : newTag.copy());
        //    return true;
        //}
        //return false;
        //? }
    }

    /**
     * Zero-allocation direct key match with 100% parity to {@link NbtUtils#compareNbt(Tag, Tag, boolean)}.
     *
     * @return {@code 1} if matched, {@code 0} if definitively not matched, or {@code -1} to fall back.
     */
    static int tryMatchDirectKey(Entity entity, String key, @Nullable Tag expectedTag) {
        if (expectedTag == null) {
            return -1;
        }
        return switch (key) {
            case "data" -> {
                if (!hasDirectEntityDataKey(entity)) {
                    yield -1;
                }
                CompoundTag customTag = readEntityCustomDataReadOnly(entity);
                if (customTag == null) {
                    yield 0;
                }
                yield NbtUtils.compareNbt(expectedTag, customTag, true) ? 1 : 0;
            }
            case "playerGameType" -> {
                if (!(entity instanceof ServerPlayer sp)) {
                    yield -1;
                }
                //? if >=1.21.5 {
                var gt = sp.gameMode();
                //? } else {
                //var gt = sp.gameMode != null ? sp.gameMode.getGameModeForPlayer() : null;
                //? }
                if (gt == null) {
                    yield -1;
                }
                yield matchIntTag(expectedTag, gt.getId()) ? 1 : 0;
            }
            case "Item" -> {
                if (!(entity instanceof ItemEntity ie)) {
                    yield -1;
                }
                yield TurboItemNbtCompat.matchItemStackDirect(ie.getItem(), expectedTag);
            }
            case "SelectedItem" -> {
                if (!(entity instanceof Player player)) {
                    yield -1;
                }
                Inventory inv = player.getInventory();
                if (inv == null) {
                    yield -1;
                }
                yield TurboItemNbtCompat.matchItemStackDirect(TurboItemNbtCompat.getSelectedItem(inv), expectedTag);
            }
            //? if >=1.21.6 {
            case "equipment" -> {
                if (!(entity instanceof LivingEntity living)) {
                    yield -1;
                }
                if (expectedTag.getClass() != CompoundTag.class) {
                    yield 0;
                }
                CompoundTag expEquip = (CompoundTag) expectedTag;
                if (expEquip.isEmpty()) {
                    yield -1;
                }
                boolean isPlayer = entity instanceof Player;
                boolean allDirect = true;
                for (String slotName : expEquip.keySet()) {
                    EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotName);
                    if (slot == null || (isPlayer && slot == EquipmentSlot.MAINHAND)) {
                        yield 0;
                    }
                    ItemStack stack = living.getItemBySlot(slot);
                    int m = TurboItemNbtCompat.matchItemStackDirect(stack, expEquip.get(slotName));
                    if (m == 0) {
                        yield 0;
                    }
                    if (m < 0) {
                        allDirect = false;
                    }
                }
                yield allDirect ? 1 : -1;
            }
            //? }
            case "OnGround" -> matchByteTag(expectedTag, entity.onGround() ? (byte) 1 : (byte) 0) ? 1 : 0;
            case "Invulnerable" -> matchByteTag(expectedTag, entity.isInvulnerable() ? (byte) 1 : (byte) 0) ? 1 : 0;
            case "NoGravity" -> (entity.isNoGravity() && matchByteTag(expectedTag, (byte) 1)) ? 1 : 0;
            case "Silent" -> (entity.isSilent() && matchByteTag(expectedTag, (byte) 1)) ? 1 : 0;
            case "Glowing" -> (entity.hasGlowingTag() && matchByteTag(expectedTag, (byte) 1)) ? 1 : 0;
            case "Fire" -> matchShortTag(expectedTag, (short) entity.getRemainingFireTicks()) ? 1 : 0;
            case "Air" -> matchShortTag(expectedTag, (short) entity.getAirSupply()) ? 1 : 0;
            case "PortalCooldown" -> matchIntTag(expectedTag, entity.getPortalCooldown()) ? 1 : 0;
            case "TicksFrozen" -> {
                int tf = entity.getTicksFrozen();
                yield (tf > 0 && matchIntTag(expectedTag, tf)) ? 1 : 0;
            }
            case "CustomNameVisible" -> (entity.isCustomNameVisible() && matchByteTag(expectedTag, (byte) 1)) ? 1 : 0;
            case "CustomName" -> entity.getCustomName() == null ? 0 : -1;
            case "HurtTime" -> (entity instanceof LivingEntity living)
                    ? (matchShortTag(expectedTag, (short) living.hurtTime) ? 1 : 0) : -1;
            case "DeathTime" -> (entity instanceof LivingEntity living)
                    ? (matchShortTag(expectedTag, (short) living.deathTime) ? 1 : 0) : -1;
            case "HurtByTimestamp" -> (entity instanceof LivingEntity living)
                    ? (matchIntTag(expectedTag, living.getLastHurtByMobTimestamp()) ? 1 : 0) : -1;
            case "AbsorptionAmount" -> (entity instanceof LivingEntity living)
                    ? (matchFloatTag(expectedTag, living.getAbsorptionAmount()) ? 1 : 0) : -1;
            case "FallFlying" -> (entity instanceof LivingEntity living)
                    ? (matchByteTag(expectedTag, living.isFallFlying() ? (byte) 1 : (byte) 0) ? 1 : 0) : -1;
            case "NoAI" -> (entity instanceof Mob mob)
                    ? ((mob.isNoAi() && matchByteTag(expectedTag, (byte) 1)) ? 1 : 0) : -1;
            case "LeftHanded" -> (entity instanceof Mob mob)
                    ? (matchByteTag(expectedTag, mob.isLeftHanded() ? (byte) 1 : (byte) 0) ? 1 : 0) : -1;
            case "CanPickUpLoot" -> (entity instanceof Mob mob)
                    ? (matchByteTag(expectedTag, mob.canPickUpLoot() ? (byte) 1 : (byte) 0) ? 1 : 0) : -1;
            case "PersistenceRequired" -> (entity instanceof Mob mob)
                    ? (matchByteTag(expectedTag, mob.isPersistenceRequired() ? (byte) 1 : (byte) 0) ? 1 : 0) : -1;
            case "Age" -> {
                if (entity instanceof AgeableMob am) {
                    yield matchIntTag(expectedTag, am.getAge()) ? 1 : 0;
                }
                if (entity instanceof ItemEntity ie) {
                    yield matchShortTag(expectedTag, (short) ie.getAge()) ? 1 : 0;
                }
                yield -1;
            }
            case "Sitting" -> (entity instanceof TamableAnimal ta)
                    ? (matchByteTag(expectedTag, ta.isOrderedToSit() ? (byte) 1 : (byte) 0) ? 1 : 0) : -1;
            case "UUID" -> {
                UUID uuid = entity.getUUID();
                if (uuid == null) {
                    yield -1;
                }
                if (expectedTag.getClass() != IntArrayTag.class) {
                    yield 0;
                }
                int[] arr = ((IntArrayTag) expectedTag).getAsIntArray();
                if (arr.length != 4) {
                    yield 0;
                }
                long msb = uuid.getMostSignificantBits();
                long lsb = uuid.getLeastSignificantBits();
                yield (arr[0] == (int) (msb >> 32)
                        && arr[1] == (int) msb
                        && arr[2] == (int) (lsb >> 32)
                        && arr[3] == (int) lsb) ? 1 : 0;
            }
            case "Pos" -> {
                Entity vehicle = entity.getVehicle();
                double x;
                double y;
                double z;
                if (vehicle != null) {
                    if (vehicle.position() == null || entity.position() == null) {
                        yield -1;
                    }
                    x = vehicle.getX();
                    y = entity.getY();
                    z = vehicle.getZ();
                } else {
                    Vec3 pos = entity.position();
                    if (pos == null) {
                        yield -1;
                    }
                    x = pos.x;
                    y = pos.y;
                    z = pos.z;
                }
                yield matchDouble3List(expectedTag, x, y, z) ? 1 : 0;
            }
            case "Motion" -> {
                Vec3 mot = entity.getDeltaMovement();
                if (mot == null) {
                    yield -1;
                }
                yield matchDouble3List(expectedTag, mot.x, mot.y, mot.z) ? 1 : 0;
            }
            case "Rotation" -> matchFloat2List(expectedTag, entity.getYRot(), entity.getXRot()) ? 1 : 0;
            case "Tags" -> {
                Set<String> tags = entity.getTags();
                if (tags == null) {
                    yield -1;
                }
                //? if >=1.21.6 {
                if (tags.size() > MAX_ENTITY_TAG_COUNT) {
                    yield -1;
                }
                //? }
                if (tags.isEmpty() || expectedTag.getClass() != ListTag.class) {
                    yield 0;
                }
                ListTag expectedList = (ListTag) expectedTag;
                int expectedSize = expectedList.size();
                if (expectedSize == 0 || expectedSize > tags.size()) {
                    yield 0;
                }
                for (int i = 0; i < expectedSize; i++) {
                    Tag elem = expectedList.get(i);
                    if (elem.getClass() != StringTag.class) {
                        yield 0;
                    }
                    //? if >=1.21.5 {
                    if (!tags.contains(((StringTag) elem).value())) {
                        yield 0;
                    }
                    //? } else {
                    //if (!tags.contains(((StringTag) elem).getAsString())) {
                    //    yield 0;
                    //}
                    //? }
                }
                yield 1;
            }
            case "Health" -> {
                if (!(entity instanceof LivingEntity living)) {
                    yield -1;
                }
                yield matchFloatTag(expectedTag, living.getHealth()) ? 1 : 0;
            }
            case "SelectedItemSlot" -> {
                if (!(entity instanceof Player player)) {
                    yield -1;
                }
                Inventory inv = player.getInventory();
                if (inv == null) {
                    yield -1;
                }
                //? if >=1.21.6 {
                yield matchIntTag(expectedTag, inv.getSelectedSlot()) ? 1 : 0;
                //? } else {
                //yield matchIntTag(expectedTag, inv.selected) ? 1 : 0;
                //? }
            }
            default -> -1;
        };
    }

    private static boolean matchByteTag(Tag expectedTag, byte actual) {
        if (expectedTag.getClass() != ByteTag.class) {
            return false;
        }
        //? if >=1.21.5 {
        return ((ByteTag) expectedTag).value() == actual;
        //? } else {
        //return ((ByteTag) expectedTag).getAsByte() == actual;
        //? }
    }

    private static boolean matchShortTag(Tag expectedTag, short actual) {
        if (expectedTag.getClass() != ShortTag.class) {
            return false;
        }
        //? if >=1.21.5 {
        return ((ShortTag) expectedTag).value() == actual;
        //? } else {
        //return ((ShortTag) expectedTag).getAsShort() == actual;
        //? }
    }

    private static boolean matchIntTag(Tag expectedTag, int actual) {
        if (expectedTag.getClass() != IntTag.class) {
            return false;
        }
        //? if >=1.21.5 {
        return ((IntTag) expectedTag).value() == actual;
        //? } else {
        //return ((IntTag) expectedTag).getAsInt() == actual;
        //? }
    }

    private static boolean matchFloatTag(Tag expectedTag, float actual) {
        if (expectedTag.getClass() != FloatTag.class) {
            return false;
        }
        //? if >=1.21.5 {
        return Float.compare(((FloatTag) expectedTag).value(), actual) == 0;
        //? } else {
        //return ((FloatTag) expectedTag).getAsFloat() == actual;
        //? }
    }

    private static boolean matchDouble3List(Tag expectedTag, double x, double y, double z) {
        if (expectedTag.getClass() != ListTag.class) {
            return false;
        }
        ListTag expectedList = (ListTag) expectedTag;
        int size = expectedList.size();
        if (size == 0 || size > 3) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            Tag elem = expectedList.get(i);
            if (elem.getClass() != DoubleTag.class) {
                return false;
            }
            //? if >=1.21.5 {
            double v = ((DoubleTag) elem).value();
            if (Double.compare(v, x) != 0 && Double.compare(v, y) != 0 && Double.compare(v, z) != 0) {
                return false;
            }
            //? } else {
            //double v = ((DoubleTag) elem).getAsDouble();
            //if (v != x && v != y && v != z) {
            //    return false;
            //}
            //? }
        }
        return true;
    }

    private static boolean matchFloat2List(Tag expectedTag, float yRot, float xRot) {
        if (expectedTag.getClass() != ListTag.class) {
            return false;
        }
        ListTag expectedList = (ListTag) expectedTag;
        int size = expectedList.size();
        if (size == 0 || size > 2) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            Tag elem = expectedList.get(i);
            if (elem.getClass() != FloatTag.class) {
                return false;
            }
            //? if >=1.21.5 {
            float v = ((FloatTag) elem).value();
            if (Float.compare(v, yRot) != 0 && Float.compare(v, xRot) != 0) {
                return false;
            }
            //? } else {
            //float v = ((FloatTag) elem).getAsFloat();
            //if (v != yRot && v != xRot) {
            //    return false;
            //}
            //? }
        }
        return true;
    }
}
