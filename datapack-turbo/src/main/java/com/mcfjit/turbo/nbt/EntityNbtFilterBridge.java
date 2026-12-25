package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
//? if >=1.20.5 {
import com.mcfjit.turbo.mixin.AccessorCustomDataTag;
import com.mcfjit.turbo.mixin.InvokerBaseContainerBlockEntity;
import com.mojang.serialization.DataResult;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.storage.loot.LootTable;
//? }
//? if >=1.21.6 {
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueInputContextHelper;
//? } else {
//import com.mcfjit.turbo.mixin.AccessorMarkerData;
//import net.minecraft.world.entity.Marker;
//? }
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
import com.mcfjit.turbo.mixin.AccessorMob;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Container;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.MinecraftServer;
//? if >=1.21.6 {
import com.mojang.serialization.DynamicOps;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
//? }
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/**
 * General, zero-special-case Entity NBT filtering bridge backed by
 * {@code FilteringValueOutput} (MC &gt;=1.21.6) and {@code FilteringCompoundTag} (MC &lt;1.21.6) (ADR-6),
 * augmented with:
 * <ul>
 *   <li>Cached {@link RegistryOps}{@code <Tag>} lookup avoiding per-query {@code HolderLookupAdapter}
 *       + {@code ConcurrentHashMap} churn during {@code TagValueOutput} creation.</li>
 *   <li>Direct Vanilla-faithful base-entity field fast paths (zero {@code TagValueOutput} /
 *       {@code saveWithoutId} invocation) for common base {@link Entity}, {@link LivingEntity},
 *       and {@link Player} keys, automatically bypassed for any subclass that overrides
 *       {@code Entity.saveWithoutId}.</li>
 *   <li>Cached {@link NbtPredicate} key extraction and single-lookup server/config guards.</li>
 * </ul>
 * <p>
 * Completely standalone (zero {@code mcf-ir} / {@code mcf-jit} dependencies) and shared by both
 * Vanilla hooks in {@code datapack_turbo} and compiled runtime calls in {@code mcf_jit}.
 * All high-level entry points are gated by {@link TurboConfig#isNbtFilterEnabled()}.
 */
public final class EntityNbtFilterBridge {

    private static final String SELECTED_ITEM_KEY = "SelectedItem";
    private static final int MAX_DIRECT_MULTI_KEYS = 16;
    //? if >=1.21.6 {
    private static final int MAX_ENTITY_TAG_COUNT = 1024;
    private static final EquipmentSlot[] EQUIPMENT_SLOTS = EquipmentSlot.values();
    //? }

    private static final Object EMPTY_PREDICATE_KEYS = new Object();

    //? if >=1.21.6 {
    private record CachedRegistryOps(
            HolderLookup.Provider provider,
            RegistryOps<Tag> ops,
            ValueInputContextHelper inputContext
    ) {}
    //? } else {
    //private record CachedRegistryOps(HolderLookup.Provider provider, RegistryOps<Tag> ops) {}
    //? }

    private static volatile @Nullable CachedRegistryOps lastRegistryOps;
    private static final Map<HolderLookup.Provider, SoftReference<CachedRegistryOps>> REGISTRY_OPS_CACHE =
            new WeakHashMap<>();

    //? if >=1.21.6 {
    private static final @Nullable MethodHandle TAG_VALUE_OUTPUT_CTOR = resolveTagValueOutputCtor();
    private static final @Nullable MethodHandle TAG_VALUE_INPUT_CTOR = resolveTagValueInputCtor();
    //? }

    private static final @Nullable String SAVE_WITHOUT_ID_METHOD_NAME = resolveSaveWithoutIdMethodName();
    private static final @Nullable String LOAD_METHOD_NAME = resolveLoadMethodName();

    private static final ClassValue<Boolean> USES_VANILLA_SAVE_WITHOUT_ID = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (SAVE_WITHOUT_ID_METHOD_NAME == null) {
                return Boolean.FALSE;
            }
            try {
                //? if >=1.21.6 {
                return type.getMethod(SAVE_WITHOUT_ID_METHOD_NAME, ValueOutput.class).getDeclaringClass() == Entity.class;
                //? } else {
                //return type.getMethod(SAVE_WITHOUT_ID_METHOD_NAME, CompoundTag.class).getDeclaringClass() == Entity.class;
                //? }
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private static final ClassValue<Boolean> USES_VANILLA_LOAD = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (LOAD_METHOD_NAME == null) {
                return Boolean.FALSE;
            }
            try {
                //? if >=1.21.6 {
                return type.getMethod(LOAD_METHOD_NAME, net.minecraft.world.level.storage.ValueInput.class).getDeclaringClass() == Entity.class;
                //? } else {
                //return type.getMethod(LOAD_METHOD_NAME, CompoundTag.class).getDeclaringClass() == Entity.class;
                //? }
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private static volatile @Nullable Field nbtPathNodesField;
    private static volatile @Nullable Field compoundChildNameField;
    private static volatile @Nullable Field matchObjectNameField;

    private EntityNbtFilterBridge() {}

    public static long getFilteredEntityNbtReads() {
        return TurboStats.nbtFilteredReads();
    }

    public static long getFilteredEntityNbtPredicates() {
        return TurboStats.nbtFilteredPredicates();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return TurboStats.nbtUnfilteredFallbacks();
    }

    public static void resetStats() {
        TurboStats.resetNbt();
    }

    /** Clears cached {@link RegistryOps} strong/weak references on reload or server stop. */
    public static void clearCaches() {
        lastRegistryOps = null;
        synchronized (REGISTRY_OPS_CACHE) {
            REGISTRY_OPS_CACHE.clear();
        }
    }

    // =========================================================================
    // 0. CACHED RegistryOps<Tag> & TagValueOutput CONSTRUCTION
    // =========================================================================

    /**
     * Returns a cached {@link RegistryOps}{@code <Tag>} for {@code registries}, eliminating
     * per-call {@code HolderLookupAdapter} and {@code ConcurrentHashMap} allocations.
     * <p>
     * Uses a lock-free volatile last-entry identity check on the common single-server hot path
     * and falls back to a {@link SoftReference}-valued {@link WeakHashMap} (identity-verified)
     * so coexisting servers share zero contention while stopped servers are cleanly reclaimed by GC.
     */
    private static CachedRegistryOps getOrCreateCachedOps(HolderLookup.Provider registries) {
        CachedRegistryOps cached = lastRegistryOps;
        if (cached != null && cached.provider == registries) {
            return cached;
        }
        synchronized (REGISTRY_OPS_CACHE) {
            SoftReference<CachedRegistryOps> ref = REGISTRY_OPS_CACHE.get(registries);
            CachedRegistryOps entry = (ref != null) ? ref.get() : null;
            if (entry != null && entry.provider == registries) {
                lastRegistryOps = entry;
                return entry;
            }
            //? if >=1.21.6 {
            RegistryOps<Tag> created = registries.createSerializationContext(NbtOps.INSTANCE);
            ValueInputContextHelper inputCtx = new ValueInputContextHelper(registries, NbtOps.INSTANCE);
            CachedRegistryOps newEntry = new CachedRegistryOps(registries, created, inputCtx);
            //? } else if >=1.20.5 {
            //RegistryOps<Tag> created = registries.createSerializationContext(NbtOps.INSTANCE);
            //CachedRegistryOps newEntry = new CachedRegistryOps(registries, created);
            //? } else {
            //RegistryOps<Tag> created = RegistryOps.create(NbtOps.INSTANCE, registries);
            //CachedRegistryOps newEntry = new CachedRegistryOps(registries, created);
            //? }
            REGISTRY_OPS_CACHE.put(registries, new SoftReference<>(newEntry));
            lastRegistryOps = newEntry;
            return newEntry;
        }
    }

    public static RegistryOps<Tag> getOrCreateRegistryOps(HolderLookup.Provider registries) {
        return getOrCreateCachedOps(registries).ops;
    }

    //? if >=1.21.6 {
    public static ValueInputContextHelper getOrCreateValueInputContext(HolderLookup.Provider registries) {
        return getOrCreateCachedOps(registries).inputContext;
    }

    @Nullable
    private static MethodHandle resolveTagValueInputCtor() {
        try {
            Constructor<TagValueInput> ctor = TagValueInput.class.getDeclaredConstructor(
                    ProblemReporter.class,
                    ValueInputContextHelper.class,
                    CompoundTag.class
            );
            ctor.setAccessible(true);
            return MethodHandles.lookup()
                    .unreflectConstructor(ctor)
                    .asType(MethodType.methodType(
                            ValueInput.class,
                            ProblemReporter.class,
                            ValueInputContextHelper.class,
                            CompoundTag.class
                    ));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static ValueInput createTagValueInput(HolderLookup.Provider registries, CompoundTag tag) {
        MethodHandle ctor = TAG_VALUE_INPUT_CTOR;
        if (ctor != null && registries != null) {
            try {
                ValueInputContextHelper helper = getOrCreateValueInputContext(registries);
                return (ValueInput) ctor.invokeExact(ProblemReporter.DISCARDING, helper, tag);
            } catch (Throwable ignored) {
                /* Fall through cleanly to Vanilla factory */
            }
        }
        return TagValueInput.create(ProblemReporter.DISCARDING, registries, tag);
    }
    //? }

    //? if >=1.21.6 {
    @Nullable
    private static MethodHandle resolveTagValueOutputCtor() {
        try {
            Constructor<TagValueOutput> ctor = TagValueOutput.class.getDeclaredConstructor(
                    ProblemReporter.class,
                    DynamicOps.class,
                    CompoundTag.class
            );
            ctor.setAccessible(true);
            return MethodHandles.lookup()
                    .unreflectConstructor(ctor)
                    .asType(MethodType.methodType(
                            TagValueOutput.class,
                            ProblemReporter.class,
                            DynamicOps.class,
                            CompoundTag.class
                    ));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Creates a {@link TagValueOutput} backed by {@link ProblemReporter#DISCARDING} and the
     * cached {@link RegistryOps}{@code <Tag>} for {@code registries}, falling back cleanly to
     * {@link TagValueOutput#createWithContext(ProblemReporter, HolderLookup.Provider)}.
     */
    static TagValueOutput createTagValueOutput(HolderLookup.Provider registries) {
        MethodHandle ctor = TAG_VALUE_OUTPUT_CTOR;
        if (ctor != null && registries != null) {
            try {
                DynamicOps<Tag> ops = getOrCreateRegistryOps(registries);
                return (TagValueOutput) ctor.invokeExact(ProblemReporter.DISCARDING, ops, new CompoundTag());
            } catch (Throwable ignored) {
                /* Fall through cleanly to Vanilla factory */
            }
        }
        return TagValueOutput.createWithContext(ProblemReporter.DISCARDING, registries);
    }
    //? }

    @Nullable
    private static String resolveSaveWithoutIdMethodName() {
        String intermediaryMatch = null;
        int intermediaryCount = 0;
        String anyMatch = null;
        int anyCount = 0;
        for (Method m : Entity.class.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isPublic(mods) || Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) {
                continue;
            }
            if (m.getParameterCount() != 1) {
                continue;
            }
            //? if >=1.21.6 {
            if (m.getReturnType() != void.class || m.getParameterTypes()[0] != ValueOutput.class) {
                continue;
            }
            //? } else {
            //if (m.getReturnType() != CompoundTag.class || m.getParameterTypes()[0] != CompoundTag.class) {
            //    continue;
            //}
            //? }
            String name = m.getName();
            if ("saveWithoutId".equals(name)) {
                return name;
            }
            if (name.startsWith("method_")) {
                intermediaryMatch = name;
                intermediaryCount++;
            }
            anyMatch = name;
            anyCount++;
        }
        if (intermediaryCount == 1) {
            return intermediaryMatch;
        }
        return anyCount == 1 ? anyMatch : null;
    }

    public static boolean usesVanillaSaveWithoutId(Entity entity) {
        return USES_VANILLA_SAVE_WITHOUT_ID.get(entity.getClass());
    }

    public static boolean usesVanillaLoad(Entity entity) {
        return USES_VANILLA_LOAD.get(entity.getClass());
    }

    @Nullable
    private static String resolveLoadMethodName() {
        String intermediaryMatch = null;
        int intermediaryCount = 0;
        String anyMatch = null;
        int anyCount = 0;
        for (Method m : Entity.class.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isPublic(mods) || Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) {
                continue;
            }
            if (m.getParameterCount() != 1 || m.getReturnType() != void.class) {
                continue;
            }
            //? if >=1.21.6 {
            if (m.getParameterTypes()[0] != net.minecraft.world.level.storage.ValueInput.class) {
                continue;
            }
            //? } else {
            //if (m.getParameterTypes()[0] != CompoundTag.class) {
            //    continue;
            //}
            //? }
            String name = m.getName();
            if ("load".equals(name)) {
                return name;
            }
            if (name.startsWith("method_")) {
                intermediaryMatch = name;
                intermediaryCount++;
            }
            anyMatch = name;
            anyCount++;
        }
        if (intermediaryCount == 1) {
            return intermediaryMatch;
        }
        return anyCount == 1 ? anyMatch : null;
    }

    /**
     * Preserves Vanilla's {@code AbstractVillager.addAdditionalSaveData} side effect (lazily
     * initializing merchant offers via {@link AbstractVillager#getOffers()}) whenever an empty-key
     * filter, {@code SelectedItem}-only filter, or direct base-field fast path short-circuits
     * {@code Entity.saveWithoutId}.
     */
    private static void preserveEmptyFilterSideEffects(Entity entity) {
        if (entity instanceof AbstractVillager villager && villager.level() != null && !villager.level().isClientSide()) {
            villager.getOffers();
        }
    }

    // =========================================================================
    // 1. DIRECT BASE-ENTITY FIELD FAST PATHS (100% VANILLA PARITY)
    // =========================================================================

    private static boolean canWriteDirectBaseKey(Entity entity, String key) {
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

    private static boolean writeDirectBaseKey(Entity entity, String key, CompoundTag out) {
        switch (key) {
            case "OnGround" -> {
                out.putBoolean("OnGround", entity.onGround());
                return true;
            }
            case "Invulnerable" -> {
                out.putBoolean("Invulnerable", entity.isInvulnerable());
                return true;
            }
            case "NoGravity" -> {
                if (entity.isNoGravity()) {
                    out.putBoolean("NoGravity", true);
                }
                return true;
            }
            case "Silent" -> {
                if (entity.isSilent()) {
                    out.putBoolean("Silent", true);
                }
                return true;
            }
            case "Glowing" -> {
                if (entity.hasGlowingTag()) {
                    out.putBoolean("Glowing", true);
                }
                return true;
            }
            case "Fire" -> {
                out.putShort("Fire", (short) entity.getRemainingFireTicks());
                return true;
            }
            case "Air" -> {
                out.putShort("Air", (short) entity.getAirSupply());
                return true;
            }
            case "PortalCooldown" -> {
                out.putInt("PortalCooldown", entity.getPortalCooldown());
                return true;
            }
            case "TicksFrozen" -> {
                int tf = entity.getTicksFrozen();
                if (tf > 0) {
                    out.putInt("TicksFrozen", tf);
                }
                return true;
            }
            case "CustomNameVisible" -> {
                if (entity.isCustomNameVisible()) {
                    out.putBoolean("CustomNameVisible", true);
                }
                return true;
            }
            case "UUID" -> {
                UUID uuid = entity.getUUID();
                if (uuid == null) {
                    return false;
                }
                out.putIntArray("UUID", UUIDUtil.uuidToIntArray(uuid));
                return true;
            }
            case "Pos" -> {
                Entity vehicle = entity.getVehicle();
                double x;
                double y;
                double z;
                if (vehicle != null) {
                    if (vehicle.position() == null || entity.position() == null) {
                        return false;
                    }
                    x = vehicle.getX();
                    y = entity.getY();
                    z = vehicle.getZ();
                } else {
                    Vec3 pos = entity.position();
                    if (pos == null) {
                        return false;
                    }
                    x = pos.x;
                    y = pos.y;
                    z = pos.z;
                }
                ListTag list = new ListTag();
                list.add(DoubleTag.valueOf(x));
                list.add(DoubleTag.valueOf(y));
                list.add(DoubleTag.valueOf(z));
                out.put("Pos", list);
                return true;
            }
            case "Motion" -> {
                Vec3 mot = entity.getDeltaMovement();
                if (mot == null) {
                    return false;
                }
                ListTag list = new ListTag();
                list.add(DoubleTag.valueOf(mot.x));
                list.add(DoubleTag.valueOf(mot.y));
                list.add(DoubleTag.valueOf(mot.z));
                out.put("Motion", list);
                return true;
            }
            case "Rotation" -> {
                ListTag list = new ListTag();
                list.add(FloatTag.valueOf(entity.getYRot()));
                list.add(FloatTag.valueOf(entity.getXRot()));
                out.put("Rotation", list);
                return true;
            }
            case "Tags" -> {
                Set<String> tags = entity.getTags();
                if (tags == null) {
                    return false;
                }
                //? if >=1.21.6 {
                if (tags.size() > MAX_ENTITY_TAG_COUNT) {
                    return false;
                }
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
            case "Health" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putFloat("Health", living.getHealth());
                return true;
            }
            case "HurtTime" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putShort("HurtTime", (short) living.hurtTime);
                return true;
            }
            case "DeathTime" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putShort("DeathTime", (short) living.deathTime);
                return true;
            }
            case "HurtByTimestamp" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putInt("HurtByTimestamp", living.getLastHurtByMobTimestamp());
                return true;
            }
            case "AbsorptionAmount" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putFloat("AbsorptionAmount", living.getAbsorptionAmount());
                return true;
            }
            case "FallFlying" -> {
                if (!(entity instanceof LivingEntity living)) {
                    return false;
                }
                out.putBoolean("FallFlying", living.isFallFlying());
                return true;
            }
            case "NoAI" -> {
                if (!(entity instanceof Mob mob)) {
                    return false;
                }
                if (mob.isNoAi()) {
                    out.putBoolean("NoAI", true);
                }
                return true;
            }
            case "LeftHanded" -> {
                if (!(entity instanceof Mob mob)) {
                    return false;
                }
                out.putBoolean("LeftHanded", mob.isLeftHanded());
                return true;
            }
            case "CanPickUpLoot" -> {
                if (!(entity instanceof Mob mob)) {
                    return false;
                }
                out.putBoolean("CanPickUpLoot", mob.canPickUpLoot());
                return true;
            }
            case "PersistenceRequired" -> {
                if (!(entity instanceof Mob mob)) {
                    return false;
                }
                out.putBoolean("PersistenceRequired", mob.isPersistenceRequired());
                return true;
            }
            case "Age" -> {
                if (entity instanceof AgeableMob am) {
                    out.putInt("Age", am.getAge());
                    return true;
                }
                if (entity instanceof ItemEntity ie) {
                    out.putShort("Age", (short) ie.getAge());
                    return true;
                }
                return false;
            }
            case "Sitting" -> {
                if (!(entity instanceof TamableAnimal ta)) {
                    return false;
                }
                out.putBoolean("Sitting", ta.isOrderedToSit());
                return true;
            }
            case "SelectedItemSlot" -> {
                if (!(entity instanceof Player player)) {
                    return false;
                }
                Inventory inv = player.getInventory();
                if (inv == null) {
                    return false;
                }
                //? if >=1.21.6 {
                out.putInt("SelectedItemSlot", inv.getSelectedSlot());
                //? } else {
                //out.putInt("SelectedItemSlot", inv.selected);
                //? }
                return true;
            }
            case "data" -> {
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
            default -> {
                return false;
            }
        }
    }

    //? if >=1.20.5 {
    /**
     * Encodes a non-empty {@link ItemStack} using its intrinsic per-stack transient cache
     * ({@link EncodedItemStackCache} + {@link VersionedComponentMap}, zero external map).
     * <p>
     * Cache validation checks {@code (count, componentVersion, registryOpsIdentity)}; returns
     * a fresh {@link CompoundTag#copy()} on every hit so callers can safely mutate or add
     * {@code "Slot"} tags without corrupting the cached entry. Never caches on
     * {@link ItemStack#EMPTY}.
     */
    @Nullable
    public static CompoundTag encodeItemStackCached(
            @Nullable ItemStack stack,
            @Nullable HolderLookup.Provider registries
    ) {
        if (stack == null || stack.isEmpty() || stack == ItemStack.EMPTY || registries == null) {
            return null;
        }
        RegistryOps<Tag> ops = getOrCreateRegistryOps(registries);
        int count = stack.getCount();
        EncodedItemStackCache cache = (((Object) stack) instanceof EncodedItemStackCache c
                && c.dpturbo$isComponentVersioned()) ? c : null;
        int compVer = 0;
        if (cache != null) {
            compVer = cache.dpturbo$getComponentVersion();
            CompoundTag cached = cache.dpturbo$getCachedEncodedTag(count, compVer, ops);
            if (cached != null) {
                return cached.copy();
            }
        }
        DataResult<Tag> encoded = ItemStack.CODEC.encodeStart(ops, stack);
        Tag raw = encoded.result().orElse(null);
        if (!(raw instanceof CompoundTag encodedCmp)) {
            return null;
        }
        if (cache != null) {
            cache.dpturbo$setCachedEncodedTag(encodedCmp, count, compVer, ops);
            return encodedCmp.copy();
        }
        return encodedCmp;
    }
    //? }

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
                CompoundTag encoded = encodeItemStackCached(stack, registries);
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
                CompoundTag encoded = encodeItemStackCached(stack, registries);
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
                CompoundTag encoded = encodeItemStackCached(stack, registries);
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

    private static void writeSelectedItem(Entity entity, CompoundTag out) {
        if (entity instanceof Player player) {
            Inventory inv = player.getInventory();
            if (inv != null) {
                //? if >=1.21.6 {
                ItemStack selected = inv.getSelectedItem();
                if (!selected.isEmpty()) {
                    CompoundTag encoded = encodeItemStackCached(selected, entity.registryAccess());
                    if (encoded != null) {
                        out.put(SELECTED_ITEM_KEY, encoded);
                    }
                }
                //? } else if >=1.20.5 {
                //ItemStack selected = inv.getSelected();
                //if (!selected.isEmpty()) {
                //    CompoundTag encoded = encodeItemStackCached(selected, entity.registryAccess());
                //    if (encoded != null) {
                //        out.put(SELECTED_ITEM_KEY, encoded);
                //    } else {
                //        out.put(SELECTED_ITEM_KEY, selected.save(entity.registryAccess()));
                //    }
                //}
                //? } else {
                //ItemStack selected = inv.getSelected();
                //if (!selected.isEmpty()) {
                //    out.put(SELECTED_ITEM_KEY, selected.save(new CompoundTag()));
                //}
                //? }
            }
        }
    }

    //? if >=1.21.6 {
    @Nullable
    private static CompoundTag trySaveDirectContainerKey(Entity entity, String wantedKey) {
        if (!usesVanillaSaveWithoutId(entity)) {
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
                                getOrCreateRegistryOps(entity.registryAccess()),
                                eq
                        );
                        encoded.result().ifPresent(tag -> out.put("equipment", tag));
                    }
                }
                preserveEmptyFilterSideEffects(entity);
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
                TagValueOutput tmp = createTagValueOutput(entity.registryAccess());
                inv.save(tmp.list("Inventory", ItemStackWithSlot.CODEC));
                out = tmp.buildResult();
            }
            preserveEmptyFilterSideEffects(entity);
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
                TagValueOutput tmp = createTagValueOutput(entity.registryAccess());
                ender.storeAsSlots(tmp.list("EnderItems", ItemStackWithSlot.CODEC));
                out = tmp.buildResult();
            }
            preserveEmptyFilterSideEffects(entity);
            return out;
        }
        if ("Item".equals(wantedKey) && entity instanceof ItemEntity ie) {
            ItemStack stack = ie.getItem();
            CompoundTag out = new CompoundTag();
            if (!stack.isEmpty()) {
                CompoundTag encoded = encodeItemStackCached(stack, entity.registryAccess());
                if (encoded == null) {
                    return null;
                }
                out.put("Item", encoded);
            }
            preserveEmptyFilterSideEffects(entity);
            return out;
        }
        return null;
    }
    //? }

    @Nullable
    private static CompoundTag trySaveDirectSingle(Entity entity, String wantedKey) {
        if (!canWriteDirectBaseKey(entity, wantedKey) || !usesVanillaSaveWithoutId(entity)) {
            return null;
        }
        CompoundTag out = new CompoundTag();
        if (!writeDirectBaseKey(entity, wantedKey, out)) {
            return null;
        }
        preserveEmptyFilterSideEffects(entity);
        return out;
    }

    @Nullable
    private static CompoundTag trySaveDirectMulti(Entity entity, Set<String> wantedTopLevelKeys) {
        if (wantedTopLevelKeys.size() > MAX_DIRECT_MULTI_KEYS || !usesVanillaSaveWithoutId(entity)) {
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
        preserveEmptyFilterSideEffects(entity);
        return out;
    }

    /**
     * Zero-allocation direct key match with 100% parity to {@link NbtUtils#compareNbt(Tag, Tag, boolean)}.
     *
     * @return {@code 1} if matched, {@code 0} if definitively not matched, or {@code -1} if this key
     *         cannot be handled by the direct fast path and must fall back to filtered serialization.
     */
    //? if >=1.20.5 {
    /**
     * Strictly read-only access to {@link CustomData}'s backing {@link CompoundTag} without
     * paying a deep-copy. Callers MUST NEVER mutate the returned tag or leak mutable children
     * without calling {@code .copy()}.
     */
    @Nullable
    public static CompoundTag readCustomDataReadOnly(@Nullable CustomData customData) {
        if (customData == null || customData.isEmpty()) {
            return null;
        }
        if (((Object) customData) instanceof AccessorCustomDataTag acc) {
            return acc.dpturbo$getTag();
        }
        return customData.copyTag();
    }
    //? }

    /**
     * Strictly read-only access to an entity's {@code data} compound ({@link Entity#customData} on
     * MC &gt;=1.21.6, {@link Marker#data} on MC &lt;1.21.6) without running {@code saveWithoutId} or
     * deep-copying {@link CompoundTag}. Returns {@code null} if the entity has no {@code data} tag
     * (including empty {@code customData} on MC &gt;=1.21.6 where Vanilla omits {@code "data"}).
     */
    @Nullable
    public static CompoundTag readEntityCustomDataReadOnly(Entity entity) {
        //? if >=1.21.6 {
        if (((Object) entity) instanceof AccessorEntityCustomData acc) {
            return readCustomDataReadOnly(acc.dpturbo$getCustomData());
        }
        return null;
        //? } else {
        //if (entity instanceof Marker marker && ((Object) marker) instanceof AccessorMarkerData acc) {
        //    return acc.dpturbo$getData();
        //}
        //return null;
        //? }
    }

    /**
     * Returns {@code true} when {@link #readEntityCustomDataReadOnly(Entity)} is guaranteed to be
     * authoritative for {@code entity}'s {@code "data"} key (no fallback serialization needed).
     */
    public static boolean hasDirectEntityDataKey(Entity entity) {
        //? if >=1.21.6 {
        return ((Object) entity) instanceof AccessorEntityCustomData;
        //? } else {
        //return entity instanceof Marker marker && ((Object) marker) instanceof AccessorMarkerData;
        //? }
    }

    /**
     * Direct in-place write to an entity's {@code data} compound ({@link Entity#customData} on
     * MC &gt;=1.21.6, {@link Marker#data} on MC &lt;1.21.6), bypassing {@code saveWithoutId} and
     * {@code Entity.load} completely.
     */
    public static boolean writeEntityCustomDataDirect(Entity entity, @Nullable CompoundTag newTag) {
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
     * Returns the raw {@link LockCode} field on {@code be} via {@link AccessorBaseContainerBlockEntity},
     * or {@code null} when the mixin accessor is unavailable (e.g. non-Mixin unit test stubs).
     */
    @Nullable
    public static LockCode getContainerLockKey(@Nullable BaseContainerBlockEntity be) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            return acc.dpturbo$getLockKey();
        }
        return null;
    }

    /**
     * Returns {@code true} iff {@code lock} represents an absent (unlocked) lock tag matching
     * Vanilla's {@link LockCode#addToTag} omission rule for the active MC version.
     */
    public static boolean isLockAbsent(@Nullable LockCode lock) {
        if (lock == null) {
            return false;
        }
        //? if >=1.21.2 {
        return lock == LockCode.NO_LOCK;
        //? } else if >=1.20.5 {
        //return lock == LockCode.NO_LOCK || lock.key().isEmpty();
        //? } else {
        //return lock == LockCode.NO_LOCK;
        //? }
    }

    /**
     * Returns {@code true} iff {@code be} is definitively unlocked (its {@code lock}/{@code Lock}
     * NBT key is absent), or {@code false} if locked or unmixed.
     */
    public static boolean isContainerUnlocked(@Nullable BaseContainerBlockEntity be) {
        LockCode lock = getContainerLockKey(be);
        return lock != null && isLockAbsent(lock);
    }

    /**
     * Direct in-place write to {@code BaseContainerBlockEntity.lockKey}.
     *
     * @return {@code true} if written via {@link AccessorBaseContainerBlockEntity}
     */
    public static boolean setContainerLockKey(BaseContainerBlockEntity be, LockCode lockKey) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            acc.dpturbo$setLockKey(lockKey);
            return true;
        }
        return false;
    }

    /**
     * Direct in-place write to {@code BaseContainerBlockEntity.name} ({@code CustomName}).
     *
     * @return {@code true} if written via {@link AccessorBaseContainerBlockEntity}
     */
    public static boolean setContainerCustomName(BaseContainerBlockEntity be, @Nullable Component name) {
        if (((Object) be) instanceof AccessorBaseContainerBlockEntity acc) {
            acc.dpturbo$setName(name);
            return true;
        }
        return false;
    }

    private static boolean containerSavesEmptyItems(BlockEntity be) {
        return be instanceof ChestBlockEntity
                || be instanceof BarrelBlockEntity
                || be instanceof DispenserBlockEntity
                || be instanceof HopperBlockEntity
                || be instanceof AbstractFurnaceBlockEntity
                || be instanceof BrewingStandBlockEntity;
    }

    /**
     * Saves only a single top-level key from a {@link BlockEntity} using direct field fast paths
     * ({@code lock}/{@code Lock}, absent {@code CustomName}, {@code LootTable}/{@code LootTableSeed},
     * empty/cached {@code Items}) or {@link FilteringValueOutput} with cached
     * {@link RegistryOps}{@code <Tag>} (MC &gt;=1.21.6).
     */
    public static CompoundTag saveBlockEntityFilteredSingle(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable String wantedKey
    ) {
        if (wantedKey != null) {
            CompoundTag direct = trySaveBlockEntityDirectSingleKey(be, registries, wantedKey);
            if (direct != null) {
                return direct;
            }
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = createTagValueOutput(registries);
        if (wantedKey != null) {
            FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, wantedKey);
            be.saveWithFullMetadata(filtered);
        } else {
            be.saveWithFullMetadata(delegate);
        }
        return delegate.buildResult();
        //? } else if >=1.20.5 {
        //return be.saveWithFullMetadata(registries);
        //? } else {
        //return be.saveWithFullMetadata();
        //? }
    }

    /**
     * Saves only the specified top-level keys from a {@link BlockEntity} using
     * {@link FilteringValueOutput} on MC &gt;=1.21.6 (or {@link #saveBlockEntityFilteredSingle}
     * for single-key sets).
     */
    public static CompoundTag saveBlockEntityFilteredKeys(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            Set<String> wantedKeys
    ) {
        if (wantedKeys == null) {
            return saveBlockEntityFilteredSingle(be, registries, null);
        }
        int size = wantedKeys.size();
        if (size == 0) {
            return new CompoundTag();
        }
        if (size == 1) {
            return saveBlockEntityFilteredSingle(be, registries, wantedKeys.iterator().next());
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = createTagValueOutput(registries);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wantedKeys);
        be.saveWithFullMetadata(filtered);
        return delegate.buildResult();
        //? } else if >=1.20.5 {
        //return be.saveWithFullMetadata(registries);
        //? } else {
        //return be.saveWithFullMetadata();
        //? }
    }

    @Nullable
    private static CompoundTag trySaveBlockEntityDirectSingleKey(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            String singleKey
    ) {
        if (LockCode.TAG_LOCK.equals(singleKey) && be instanceof BaseContainerBlockEntity bcb) {
            LockCode lock = getContainerLockKey(bcb);
            if (lock != null) {
                if (isLockAbsent(lock)) {
                    return new CompoundTag();
                }
                //? if >=1.21.2 {
                if (registries != null) {
                    DataResult<Tag> encoded = LockCode.CODEC.encodeStart(getOrCreateRegistryOps(registries), lock);
                    Tag raw = encoded.result().orElse(null);
                    if (raw != null) {
                        CompoundTag out = new CompoundTag();
                        out.put(LockCode.TAG_LOCK, raw);
                        return out;
                    }
                }
                //? } else {
                //CompoundTag out = new CompoundTag();
                //lock.addToTag(out);
                //return out;
                //? }
            }
            return null;
        }
        if ("CustomName".equals(singleKey) && be instanceof BaseContainerBlockEntity bcb) {
            if (bcb.getCustomName() == null) {
                return new CompoundTag();
            }
            return null;
        }
        if ("LootTable".equals(singleKey) && be instanceof RandomizableContainer rc) {
            var loot = rc.getLootTable();
            CompoundTag out = new CompoundTag();
            if (loot != null) {
                //? if >=1.21.11 {
                out.putString("LootTable", loot.identifier().toString());
                //? } else if >=1.20.5 {
                //out.putString("LootTable", loot.location().toString());
                //? } else {
                //out.putString("LootTable", loot.toString());
                //? }
            }
            return out;
        }
        if ("LootTableSeed".equals(singleKey) && be instanceof RandomizableContainer rc) {
            CompoundTag out = new CompoundTag();
            if (rc.getLootTable() != null && rc.getLootTableSeed() != 0L) {
                out.putLong("LootTableSeed", rc.getLootTableSeed());
            }
            return out;
        }
        if ("Items".equals(singleKey) && be instanceof BaseContainerBlockEntity bcb
                && (containerSavesEmptyItems(be) || be instanceof ShulkerBoxBlockEntity)) {
            if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
                return new CompoundTag();
            }
            if (bcb.isEmpty()) {
                CompoundTag out = new CompoundTag();
                if (containerSavesEmptyItems(be)) {
                    out.put("Items", new ListTag());
                }
                return out;
            }
            //? if >=1.21.6 {
            if (registries != null && ((Object) bcb) instanceof InvokerBaseContainerBlockEntity inv) {
                ListTag list = encodeNonNullListSlotsCached(inv.dpturbo$getItems(), registries);
                if (list != null) {
                    CompoundTag out = new CompoundTag();
                    if (!list.isEmpty() || containerSavesEmptyItems(be)) {
                        out.put("Items", list);
                    }
                    return out;
                }
            }
            //? }
        }
        return null;
    }

    /**
     * Filtered {@link BlockEntity} NBT extraction for {@code BlockPredicate.matchesBlockEntity},
     * serializing ONLY the top-level keys present in {@code predicate.tag()} (or short-circuiting
     * empty / absent {@code CustomName} / {@code LootTable} checks completely).
     *
     * @return filtered {@link CompoundTag}, or {@code null} to delegate to Vanilla {@code saveWithFullMetadata}
     */
    @Nullable
    public static CompoundTag saveBlockEntityFilteredForNbtPredicate(
            @Nullable LevelReader level,
            @Nullable BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable NbtPredicate predicate
    ) {
        if (be == null || predicate == null) {
            return null;
        }
        MinecraftServer server = (level instanceof ServerLevel sl)
                ? sl.getServer()
                : (be.getLevel() instanceof ServerLevel sl ? sl.getServer() : null);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return null;
        }
        CompoundTag expected = predicate.tag();
        if (expected == null) {
            return null;
        }
        int size = expected.size();
        if (size == 0) {
            TurboStats.recordNbtFilteredPredicate(server);
            return new CompoundTag();
        }
        if (size == 1) {
            //? if >=1.21.5 {
            String singleKey = expected.keySet().iterator().next();
            //? } else {
            //String singleKey = expected.getAllKeys().iterator().next();
            //? }
            CompoundTag direct = trySaveBlockEntityDirectSingleKey(be, registries, singleKey);
            if (direct != null) {
                TurboStats.recordNbtFilteredPredicate(server);
                return direct;
            }
            //? if >=1.21.6 {
            if (registries == null) {
                return null;
            }
            TurboStats.recordNbtFilteredPredicate(server);
            return saveBlockEntityFilteredSingle(be, registries, singleKey);
            //? } else {
            //return null;
            //? }
        }
        //? if >=1.21.6 {
        if (registries == null) {
            return null;
        }
        TurboStats.recordNbtFilteredPredicate(server);
        TagValueOutput delegate = createTagValueOutput(registries);
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, expected.keySet());
        be.saveWithFullMetadata(filtered);
        return delegate.buildResult();
        //? } else {
        //return null;
        //? }
    }

    // =========================================================================
    // 1b. SELECTIVE ENTITY & BLOCK-ENTITY WRITE (DUAL OF FilteringValueOutput)
    // =========================================================================

    /**
     * Saves {@code entity} while skipping unmodified heavy subtrees in {@code excludedMask}
     * ({@link SelectiveNbtKeys}), retaining all cheap scalar fields, all modified keys, and
     * 100% of unknown/modded entity fields.
     */
    public static CompoundTag saveEntityExcluding(Entity entity, int excludedMask) {
        //? if >=1.21.6 {
        TagValueOutput delegate = createTagValueOutput(entity.registryAccess());
        if (excludedMask != 0) {
            entity.saveWithoutId(ExcludingValueOutput.of(delegate, excludedMask));
        } else {
            entity.saveWithoutId(delegate);
        }
        return delegate.buildResult();
        //? } else {
        //if (excludedMask != 0) {
        //    ExcludingCompoundTag ex = ExcludingCompoundTag.of(excludedMask);
        //    entity.saveWithoutId(ex);
        //    return ex.toPlainCompoundTag();
        //}
        //return entity.saveWithoutId(new CompoundTag());
        //? }
    }

    /**
     * Deserializes {@code tag} into {@code entity} while skipping unmodified heavy subtrees
     * in {@code excludedMask} (paired with {@link #saveEntityExcluding(Entity, int)} and
     * load-side Mixin guards) and preserving {@code entity}'s UUID identically to Vanilla.
     */
    public static void loadEntityExcluding(Entity entity, CompoundTag tag, int excludedMask) {
        UUID savedUuid = entity.getUUID();
        //? if >=1.21.6 {
        ValueInput base = createTagValueInput(entity.registryAccess(), tag);
        ValueInput input = excludedMask != 0
                ? PatchingValueInput.of(base, getOrCreateValueInputContext(entity.registryAccess()), excludedMask)
                : base;
        entity.load(input);
        //? } else {
        //CompoundTag input = excludedMask != 0 ? PatchingCompoundTag.of(tag, excludedMask) : tag;
        //entity.load(input);
        //? }
        entity.setUUID(savedUuid);
    }

    /**
     * Performs a complete selective read-modify-write cycle on {@code entity} targeting a single
     * top-level key {@code modifiedTopKey} (or full save+load when {@code modifiedTopKey == null}
     * or filtering is disabled). Skips {@code Entity.load} completely if {@code mutator} returns
     * {@code false}.
     */
    public static boolean modifyEntitySelectiveSingle(
            Entity entity,
            @Nullable String modifiedTopKey,
            Predicate<CompoundTag> mutator
    ) {
        return modifyEntitySelectiveSingle(entity, modifiedTopKey, false, mutator);
    }

    /**
     * Variant of {@link #modifyEntitySelectiveSingle(Entity, String, Predicate)} that optionally
     * runs a cheap {@link #saveFilteredSingle} no-op pre-check before {@link #saveEntityExcluding}
     * (ideal for {@code data remove} where missing keys skip full-entity serialization completely).
     */
    public static boolean modifyEntitySelectiveSingle(
            Entity entity,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        if (entity == null || entity instanceof Player) {
            return false;
        }
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        int excludedMask = (modifiedTopKey != null && TurboConfig.isNbtFilterEnabled(server))
                ? SelectiveNbtKeys.computeExcludedEntityMaskSingle(entity, modifiedTopKey)
                : 0;
        if (precheckNoOp && modifiedTopKey != null && excludedMask != 0) {
            CompoundTag pre = saveFilteredSingle(entity, modifiedTopKey);
            if (!mutator.test(pre)) {
                return false;
            }
            int saveMask = excludedMask | SelectiveNbtKeys.keyBit(modifiedTopKey);
            CompoundTag working = saveEntityExcluding(entity, saveMask);
            if (pre.contains(modifiedTopKey)) {
                working.put(modifiedTopKey, pre.get(modifiedTopKey));
            } else {
                working.remove(modifiedTopKey);
            }
            loadEntityExcluding(entity, working, excludedMask);
            return true;
        }
        CompoundTag working = saveEntityExcluding(entity, excludedMask);
        if (!mutator.test(working)) {
            return false;
        }
        loadEntityExcluding(entity, working, excludedMask);
        return true;
    }

    /**
     * Direct {@code Mob.DeathLootTable} write/remove without {@code saveWithoutId} or {@code Entity.load}.
     *
     * @param newId {@code null} to remove {@code DeathLootTable}, or a loot table identifier string to set
     * @return {@code 1} if changed, {@code 0} if already equal / already absent, or {@code -1} to fall back
     */
    public static int writeEntityDeathLootTable(Entity entity, @Nullable String newId) {
        if (!(entity instanceof Mob) || !(((Object) entity) instanceof AccessorMob acc)) {
            return -1;
        }
        //? if >=1.21.2 {
        Optional<ResourceKey<LootTable>> cur = acc.dpturbo$getLootTable();
        if (cur == null) {
            cur = Optional.empty();
        }
        if (newId == null) {
            if (cur.isEmpty()) {
                return 0;
            }
            acc.dpturbo$setLootTable(Optional.empty());
            return 1;
        }
        if (newId.isEmpty()) {
            return -1;
        }
        net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(newId);
        if (id == null) {
            return -1;
        }
        ResourceKey<LootTable> target = ResourceKey.create(Registries.LOOT_TABLE, id);
        //? if >=1.21.11 {
        if (cur.isPresent() && cur.get().equals(target) && cur.get().identifier().toString().equals(newId)) {
        //? } else {
        //if (cur.isPresent() && cur.get().equals(target) && cur.get().location().toString().equals(newId)) {
        //? }
            return 0;
        }
        acc.dpturbo$setLootTable(Optional.of(target));
        return 1;
        //? } else if >=1.20.5 {
        //ResourceKey<LootTable> cur = acc.dpturbo$getLootTable();
        //if (newId == null) {
        //    if (cur == null) {
        //        return 0;
        //    }
        //    acc.dpturbo$setLootTable(null);
        //    return 1;
        //}
        //if (newId.isEmpty()) {
        //    return -1;
        //}
        //net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(newId);
        //if (id == null) {
        //    return -1;
        //}
        //ResourceKey<LootTable> target = ResourceKey.create(Registries.LOOT_TABLE, id);
        //if (target.equals(cur) && cur.location().toString().equals(newId)) {
        //    return 0;
        //}
        //acc.dpturbo$setLootTable(target);
        //return 1;
        //? } else {
        //net.minecraft.resources.Identifier cur = acc.dpturbo$getLootTable();
        //if (newId == null) {
        //    if (cur == null) {
        //        return 0;
        //    }
        //    acc.dpturbo$setLootTable(null);
        //    return 1;
        //}
        //if (newId.isEmpty()) {
        //    return -1;
        //}
        //net.minecraft.resources.Identifier target = net.minecraft.resources.Identifier.tryParse(newId);
        //if (target == null) {
        //    return -1;
        //}
        //if (target.equals(cur) && cur.toString().equals(newId)) {
        //    return 0;
        //}
        //acc.dpturbo$setLootTable(target);
        //return 1;
        //? }
    }

    /**
     * Performs a complete selective read-modify-write cycle on {@code entity} targeting the
     * top-level keys in {@code modifiedTopKeys} (e.g. {@code data merge entity}).
     */
    public static boolean modifyEntitySelective(
            Entity entity,
            @Nullable Set<String> modifiedTopKeys,
            Predicate<CompoundTag> mutator
    ) {
        if (entity == null || entity instanceof Player) {
            return false;
        }
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        int excludedMask = (modifiedTopKeys != null && TurboConfig.isNbtFilterEnabled(server))
                ? SelectiveNbtKeys.computeExcludedEntityMask(entity, modifiedTopKeys)
                : 0;
        CompoundTag working = saveEntityExcluding(entity, excludedMask);
        if (!mutator.test(working)) {
            return false;
        }
        loadEntityExcluding(entity, working, excludedMask);
        return true;
    }

    /**
     * Performs a selective read-modify-write cycle on {@code be}, skipping container {@code Items}
     * serialization and deserialization whenever a {@code BaseContainerBlockEntity} is modified on
     * a non-{@code Items}/non-{@code LootTable} key, and skipping {@code setChanged()} /
     * {@code sendBlockUpdated(..., 3)} whenever {@code mutator} reports no change.
     */
    public static boolean modifyBlockEntitySelectiveSingle(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            @Nullable String modifiedTopKey,
            Predicate<CompoundTag> mutator
    ) {
        return modifyBlockEntitySelectiveSingle(level, pos, be, modifiedTopKey, false, mutator);
    }

    /**
     * Variant of {@link #modifyBlockEntitySelectiveSingle(ServerLevel, BlockPos, BlockEntity, String, Predicate)}
     * that optionally runs a single-key {@link #saveBlockEntityFilteredSingle} no-op pre-check before
     * saving unrelated metadata/subtrees and running {@code loadWithComponents}.
     */
    public static boolean modifyBlockEntitySelectiveSingle(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        if (be == null || level == null) {
            return false;
        }
        //? if >=1.21.6 {
        boolean filterEnabled = TurboConfig.isNbtFilterEnabled(level.getServer());
        boolean canSkipItems = modifiedTopKey != null
                && !"Items".equals(modifiedTopKey)
                && !"LootTable".equals(modifiedTopKey)
                && !"LootTableSeed".equals(modifiedTopKey)
                && !"components".equals(modifiedTopKey)
                && ((Object) be) instanceof InvokerBaseContainerBlockEntity
                && be.getClass().getName().startsWith("net.minecraft.")
                && (!(be instanceof RandomizableContainer rc) || rc.getLootTable() == null)
                && filterEnabled;
        if (precheckNoOp && modifiedTopKey != null && filterEnabled) {
            CompoundTag pre = saveBlockEntityFilteredSingle(be, level.registryAccess(), modifiedTopKey);
            if (!mutator.test(pre)) {
                return false;
            }
            NonNullList<ItemStack> savedItems = null;
            InvokerBaseContainerBlockEntity inv = null;
            if (canSkipItems) {
                inv = (InvokerBaseContainerBlockEntity) (Object) be;
                savedItems = inv.dpturbo$getItems();
            }
            TagValueOutput out = createTagValueOutput(level.registryAccess());
            boolean excludeItemsOnSave = canSkipItems
                    || ("Items".equals(modifiedTopKey) && ((Object) be) instanceof InvokerBaseContainerBlockEntity);
            if (excludeItemsOnSave) {
                be.saveWithFullMetadata(ExcludingValueOutput.of(out, SelectiveNbtKeys.BIT_ITEMS));
            } else {
                be.saveWithFullMetadata(out);
            }
            CompoundTag working = out.buildResult();
            if (pre.contains(modifiedTopKey)) {
                working.put(modifiedTopKey, pre.get(modifiedTopKey));
            } else {
                working.remove(modifiedTopKey);
            }
            ValueInput in = createTagValueInput(level.registryAccess(), working);
            be.loadWithComponents(in);
            if (canSkipItems) {
                inv.dpturbo$setItems(savedItems);
            }
            be.setChanged();
            BlockState bs = level.getBlockState(pos);
            level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
            return true;
        }
        if (canSkipItems) {
            InvokerBaseContainerBlockEntity inv = (InvokerBaseContainerBlockEntity) (Object) be;
            NonNullList<ItemStack> savedItems = inv.dpturbo$getItems();
            TagValueOutput out = createTagValueOutput(level.registryAccess());
            be.saveWithFullMetadata(ExcludingValueOutput.of(out, SelectiveNbtKeys.BIT_ITEMS));
            CompoundTag partial = out.buildResult();
            if (!mutator.test(partial)) {
                return false;
            }
            ValueInput in = createTagValueInput(level.registryAccess(), partial);
            be.loadWithComponents(in);
            inv.dpturbo$setItems(savedItems);
            be.setChanged();
            BlockState bs = level.getBlockState(pos);
            level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
            return true;
        }
        TagValueOutput out = createTagValueOutput(level.registryAccess());
        be.saveWithFullMetadata(out);
        CompoundTag full = out.buildResult();
        if (!mutator.test(full)) {
            return false;
        }
        ValueInput in = createTagValueInput(level.registryAccess(), full);
        be.loadWithComponents(in);
        be.setChanged();
        BlockState bs = level.getBlockState(pos);
        level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        return true;
        //? } else if >=1.20.5 {
        //CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        //if (!mutator.test(full)) {
        //    return false;
        //}
        //be.loadWithComponents(full, level.registryAccess());
        //be.setChanged();
        //BlockState bs = level.getBlockState(pos);
        //level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        //return true;
        //? } else {
        //CompoundTag full = be.saveWithFullMetadata();
        //if (!mutator.test(full)) {
        //    return false;
        //}
        //be.load(full);
        //be.setChanged();
        //BlockState bs = level.getBlockState(pos);
        //level.sendBlockUpdated(be.getBlockPos(), bs, bs, 3);
        //return true;
        //? }
    }

    //? if >=1.20.5 {
    private static int matchItemStackDirect(ItemStack stack, @Nullable Tag expectedTag) {
        if (expectedTag == null) {
            return -1;
        }
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        if (expectedTag.getClass() != CompoundTag.class) {
            return 0;
        }
        CompoundTag expected = (CompoundTag) expectedTag;
        if (expected.isEmpty()) {
            return 1;
        }
        //? if >=1.21.5 {
        Set<String> keys = expected.keySet();
        //? } else {
        //Set<String> keys = expected.getAllKeys();
        //? }
        for (String k : keys) {
            Tag expVal = expected.get(k);
            if ("id".equals(k)) {
                if (!(expVal instanceof StringTag st)) {
                    return 0;
                }
                //? if >=1.21.5 {
                String expId = st.value();
                //? } else {
                //String expId = st.getAsString();
                //? }
                String actualId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                if (!actualId.equals(expId)) {
                    return 0;
                }
            } else if ("count".equals(k)) {
                if (!matchIntTag(expVal, stack.getCount())) {
                    return 0;
                }
            } else if ("components".equals(k)) {
                if (!(expVal instanceof CompoundTag expComps) || expComps.isEmpty()) {
                    return -1;
                }
                //? if >=1.21.5 {
                Set<String> compKeys = expComps.keySet();
                //? } else {
                //Set<String> compKeys = expComps.getAllKeys();
                //? }
                if (compKeys.size() != 1 || !compKeys.contains("minecraft:custom_data")) {
                    return -1;
                }
                Tag expCd = expComps.get("minecraft:custom_data");
                Optional<? extends CustomData> patchOpt = stack.getComponentsPatch().get(DataComponents.CUSTOM_DATA);
                if (patchOpt == null || patchOpt.isEmpty()) {
                    return 0;
                }
                CompoundTag actualCd = readCustomDataReadOnly(patchOpt.get());
                if (actualCd == null || !NbtUtils.compareNbt(expCd, actualCd, true)) {
                    return 0;
                }
            } else {
                return -1;
            }
        }
        return 1;
    }
    //? }

    private static int tryMatchDirectKey(Entity entity, String key, @Nullable Tag expectedTag) {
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
            //? if >=1.20.5 {
            case "Item" -> {
                if (!(entity instanceof ItemEntity ie)) {
                    yield -1;
                }
                yield matchItemStackDirect(ie.getItem(), expectedTag);
            }
            case "SelectedItem" -> {
                if (!(entity instanceof Player player)) {
                    yield -1;
                }
                Inventory inv = player.getInventory();
                if (inv == null) {
                    yield -1;
                }
                //? if >=1.21.6 {
                ItemStack sel = inv.getSelectedItem();
                //? } else {
                //ItemStack sel = inv.getSelected();
                //? }
                yield matchItemStackDirect(sel, expectedTag);
            }
            //? }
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
                    int m = matchItemStackDirect(stack, expEquip.get(slotName));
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

    // =========================================================================
    // 2. FILTERED ENTITY NBT EXTRACTION
    // =========================================================================

    /**
     * Saves only a single top-level key from {@code entity} into a {@link CompoundTag},
     * matching {@link NbtPredicate#getEntityTagToCompare(Entity)} bit-for-bit on that key.
     * <p>
     * Uses direct base-entity field construction for verified base keys and skips
     * {@code Entity.saveWithoutId} completely for {@code "SelectedItem"}.
     */
    public static CompoundTag saveFilteredSingle(Entity entity, String wantedKey) {
        if (SELECTED_ITEM_KEY.equals(wantedKey)) {
            CompoundTag out = new CompoundTag();
            writeSelectedItem(entity, out);
            preserveEmptyFilterSideEffects(entity);
            return out;
        }
        //? if >=1.21.6 {
        CompoundTag directContainer = trySaveDirectContainerKey(entity, wantedKey);
        if (directContainer != null) {
            return directContainer;
        }
        //? }
        CompoundTag direct = trySaveDirectSingle(entity, wantedKey);
        if (direct != null) {
            return direct;
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = createTagValueOutput(entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, wantedKey);
        entity.saveWithoutId(filtered);
        return delegate.buildResult();
        //? } else {
        //FilteringCompoundTag filtered = FilteringCompoundTag.forSingleKey(wantedKey);
        //entity.saveWithoutId(filtered);
        //return filtered.toPlainCompoundTag();
        //? }
    }

    /**
     * Saves only the specified top-level keys from {@code entity} into a {@link CompoundTag},
     * matching {@link NbtPredicate#getEntityTagToCompare(Entity)} bit-for-bit on those keys.
     */
    public static CompoundTag saveFiltered(Entity entity, Set<String> wantedTopLevelKeys) {
        int size = wantedTopLevelKeys.size();
        if (size == 0) {
            preserveEmptyFilterSideEffects(entity);
            return new CompoundTag();
        }
        if (size == 1) {
            return saveFilteredSingle(entity, wantedTopLevelKeys.iterator().next());
        }
        CompoundTag direct = trySaveDirectMulti(entity, wantedTopLevelKeys);
        if (direct != null) {
            return direct;
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = createTagValueOutput(entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wantedTopLevelKeys);
        entity.saveWithoutId(filtered);
        CompoundTag result = delegate.buildResult();
        if (wantedTopLevelKeys.contains(SELECTED_ITEM_KEY)) {
            writeSelectedItem(entity, result);
        }
        return result;
        //? } else {
        //FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(wantedTopLevelKeys);
        //entity.saveWithoutId(filtered);
        //CompoundTag result = filtered.toPlainCompoundTag();
        //if (wantedTopLevelKeys.contains(SELECTED_ITEM_KEY)) {
        //    writeSelectedItem(entity, result);
        //}
        //return result;
        //? }
    }

    /**
     * Unfiltered fallback matching {@link NbtPredicate#getEntityTagToCompare(Entity)} and
     * {@link net.minecraft.server.commands.data.EntityDataAccessor#getData()} bit-for-bit.
     */
    public static CompoundTag saveUnfiltered(Entity entity) {
        return saveUnfilteredWithServer(entity, TurboServerAccess.serverOf(entity));
    }

    private static CompoundTag saveUnfilteredWithServer(Entity entity, @Nullable MinecraftServer server) {
        TurboStats.recordNbtUnfilteredFallback(server);
        //? if >=1.21.6 {
        TagValueOutput out = createTagValueOutput(entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag result = out.buildResult();
        writeSelectedItem(entity, result);
        return result;
        //? } else {
        //return NbtPredicate.getEntityTagToCompare(entity);
        //? }
    }

    /**
     * Saves either the single {@code topKey} (when non-null and {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)})
     * or falls back cleanly to {@link #saveUnfiltered(Entity)}.
     */
    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (topKey != null && TurboConfig.isNbtFilterEnabled(server)) {
            TurboStats.recordNbtFilteredRead(server);
            return saveFilteredSingle(entity, topKey);
        }
        return saveUnfilteredWithServer(entity, server);
    }

    /**
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}.
     * Never filters root-level {@code MatchRootObjectNode} paths (e.g. {@code {Health:20.0f}}),
     * preserving exact {@code DataCommands.getData} {@code CompoundTag.size()} semantics.
     */
    public static CompoundTag saveForPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        return saveForTopKey(entity, extractTopLevelKey(path));
    }

    /**
     * Saves the minimal top-level entity NBT for already-extracted match keys
     * (used by {@code MixinExecuteCommand} to avoid re-inspecting {@code NbtPath}).
     */
    public static CompoundTag saveForMatchKeys(Entity entity, Set<String> keys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        return saveForMatchKeysChecked(entity, keys, server);
    }

    private static CompoundTag saveForMatchKeysChecked(
            Entity entity,
            Set<String> keys,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredRead(server);
        if (keys.isEmpty()) {
            preserveEmptyFilterSideEffects(entity);
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return saveFilteredSingle(entity, keys.iterator().next());
        }
        return saveFiltered(entity, keys);
    }

    /**
     * Saves the minimal top-level entity NBT needed to evaluate a Vanilla {@link NbtPathArgument.NbtPath}
     * for {@code execute if/unless data entity} existence/matching checks.
     */
    public static CompoundTag saveForMatchPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return saveUnfilteredWithServer(entity, server);
        }
        return saveForMatchKeysChecked(entity, keys, server);
    }

    /**
     * Saves a filtered subset of top-level keys for entity read operations (e.g. macro parameter binding)
     * when {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)} is enabled, or falls back to {@link #saveUnfiltered(Entity)}.
     */
    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        TurboStats.recordNbtFilteredRead(server);
        return saveFiltered(entity, wantedKeys);
    }

    // =========================================================================
    // 3. NBT PREDICATE MATCHING (@e[nbt={...}] / @e[nbt=!{...}] / NbtPredicate)
    // =========================================================================

    /**
     * Extracts a compact, deeply-immutable cached key representation for {@link NbtPredicate}:
     * sentinel for empty tags, {@link String} for single-key tags, or immutable {@link Set}{@code <String>}
     * for multi-key tags. Safe for benign racy publication via a plain {@code @Unique} field.
     */
    public static Object extractPredicateKeyCache(@Nullable CompoundTag expected) {
        if (expected == null || expected.isEmpty()) {
            return EMPTY_PREDICATE_KEYS;
        }
        int size = expected.size();
        if (size == 1) {
            //? if >=1.21.5 {
            return expected.keySet().iterator().next();
            //? } else {
            //return expected.getAllKeys().iterator().next();
            //? }
        }
        //? if >=1.21.5 {
        return Set.copyOf(expected.keySet());
        //? } else {
        //return Set.copyOf(expected.getAllKeys());
        //? }
    }

    /**
     * Matches {@code entity} against {@code expected} using pre-extracted {@code cachedKeys}
     * (from {@link #extractPredicateKeyCache(CompoundTag)}) and an already-validated {@code server}
     * where {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)} is known to be {@code true}.
     */
    @SuppressWarnings("unchecked")
    public static boolean matchesNbtPredicateCached(
            Entity entity,
            CompoundTag expected,
            Object cachedKeys,
            @Nullable MinecraftServer server
    ) {
        if (cachedKeys == EMPTY_PREDICATE_KEYS) {
            return matchesEmptyNbtPredicateChecked(entity, server);
        }
        if (cachedKeys instanceof String singleKey) {
            return matchesNbtPredicateSingleChecked(entity, expected, singleKey, server);
        }
        return matchesNbtPredicateMultiChecked(entity, expected, (Set<String>) cachedKeys, server);
    }

    /**
     * Handles an empty {@code {}} NBT predicate match while preserving any version-specific
     * side effects and recording telemetry.
     */
    public static boolean matchesEmptyNbtPredicate(Entity entity) {
        return matchesEmptyNbtPredicateChecked(entity, TurboServerAccess.serverOf(entity));
    }

    /**
     * Pre-checked empty predicate fast path avoiding redundant {@code serverOf} / config lookups.
     */
    public static boolean matchesEmptyNbtPredicateChecked(Entity entity, @Nullable MinecraftServer server) {
        TurboStats.recordNbtFilteredPredicate(server);
        preserveEmptyFilterSideEffects(entity);
        return true;
    }

    /**
     * Matches {@code entity} against {@code expected} with 100% bit-exact parity to
     * {@link NbtPredicate#matches(Entity)} while only serializing top-level keys present in {@code expected}.
     */
    public static boolean matchesNbtPredicate(Entity entity, CompoundTag expected) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        int size = expected.size();
        if (size == 0) {
            return matchesEmptyNbtPredicateChecked(entity, server);
        }
        if (size == 1) {
            //? if >=1.21.5 {
            return matchesNbtPredicateSingleChecked(entity, expected, expected.keySet().iterator().next(), server);
            //? } else {
            //return matchesNbtPredicateSingleChecked(entity, expected, expected.getAllKeys().iterator().next(), server);
            //? }
        }
        //? if >=1.21.5 {
        return matchesNbtPredicateMultiChecked(entity, expected, expected.keySet(), server);
        //? } else {
        //return matchesNbtPredicateMultiChecked(entity, expected, expected.getAllKeys(), server);
        //? }
    }

    /**
     * Hot single-key predicate matching overload avoiding repeated key-set iteration.
     */
    public static boolean matchesNbtPredicateSingle(Entity entity, CompoundTag expected, String singleKey) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        return matchesNbtPredicateSingleChecked(entity, expected, singleKey, server);
    }

    /**
     * Pre-checked single-key predicate fast path (caller already verified {@link TurboConfig#isNbtFilterEnabled}).
     */
    public static boolean matchesNbtPredicateSingleChecked(
            Entity entity,
            CompoundTag expected,
            String singleKey,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredPredicate(server);
        if (expected.size() == 1 && usesVanillaSaveWithoutId(entity)) {
            int direct = tryMatchDirectKey(entity, singleKey, expected.get(singleKey));
            if (direct >= 0) {
                preserveEmptyFilterSideEffects(entity);
                return direct == 1;
            }
        }
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    /**
     * Hot multi-key predicate matching overload using a pre-captured immutable wanted key set.
     */
    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        return matchesNbtPredicateMultiChecked(entity, expected, wantedKeys, server);
    }

    /**
     * Pre-checked multi-key predicate fast path (caller already verified {@link TurboConfig#isNbtFilterEnabled}).
     */
    public static boolean matchesNbtPredicateMultiChecked(
            Entity entity,
            CompoundTag expected,
            Set<String> wantedKeys,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredPredicate(server);
        if (usesVanillaSaveWithoutId(entity)) {
            boolean allDirect = true;
            for (String key : wantedKeys) {
                int direct = tryMatchDirectKey(entity, key, expected.get(key));
                if (direct == 0) {
                    preserveEmptyFilterSideEffects(entity);
                    return false;
                }
                if (direct < 0) {
                    allDirect = false;
                }
            }
            if (allDirect && wantedKeys.size() == expected.size()) {
                preserveEmptyFilterSideEffects(entity);
                return true;
            }
        }
        CompoundTag partial = saveFiltered(entity, wantedKeys);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    // =========================================================================
    // 4. TOP-LEVEL ROOT KEY EXTRACTION DIRECTLY FROM NbtPath.nodes[0] (CACHED!)
    // =========================================================================

    /**
     * Extracts the required top-level root compound key directly from Vanilla's parsed
     * {@link NbtPathArgument.NbtPath} {@code nodes[0]} and memoizes the result on the
     * {@code NbtPath} instance via {@link NbtPathAccess}.
     * <p>
     * Returns {@code null} if {@code nodes[0]} is a root filter ({@code MatchRootObjectNode}),
     * list selector, or cannot be mapped to a single non-empty top-level key.
     */
    public static @Nullable String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        if (path instanceof NbtPathAccess acc) {
            if (acc.dpturbo$isTopKeyCached()) {
                return acc.dpturbo$getCachedTopKey();
            }
            String key = computeTopLevelKey(acc.dpturbo$getNodes());
            acc.dpturbo$cacheTopKey(key);
            return key;
        }
        return computeTopLevelKey(getNodesReflective(path));
    }

    /**
     * Extracts the top-level root compound key from a raw Minecraft NBT path string by parsing
     * it through Vanilla's {@link NbtPathArgument} and inspecting {@code nodes[0]}.
     */
    public static @Nullable String extractTopLevelKey(@Nullable String rawPath) {
        NbtPathArgument.NbtPath parsed = parseFullPath(rawPath);
        return parsed == null ? null : extractTopLevelKey(parsed);
    }

    /**
     * Extracts the set of required top-level root compound keys for existence/matching checks
     * ({@code execute if/unless data entity <target> <path>}) directly from Vanilla's parsed
     * {@link NbtPathArgument.NbtPath} {@code nodes[0]} (and {@code nodes[1]} after a leading
     * {@code MatchRootObjectNode}), caching the result on the {@code NbtPath} instance.
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable NbtPathArgument.NbtPath path) {
        if (path == null) return null;
        if (path instanceof NbtPathAccess acc) {
            if (acc.dpturbo$isMatchKeysCached()) {
                return acc.dpturbo$getCachedMatchKeys();
            }
            Set<String> keys = computeMatchKeys(path, acc.dpturbo$getNodes());
            acc.dpturbo$cacheMatchKeys(keys);
            return keys;
        }
        return computeMatchKeys(path, getNodesReflective(path));
    }

    /**
     * Extracts the required top-level root compound keys from a raw Minecraft NBT path string
     * for existence/matching checks using Vanilla's {@link NbtPathArgument} parser.
     */
    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable String rawPath) {
        NbtPathArgument.NbtPath parsed = parseFullPath(rawPath);
        return parsed == null ? null : extractTopLevelKeysForMatch(parsed);
    }

    @Nullable
    private static NbtPathArgument.NbtPath parseFullPath(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return null;
        }
        StringReader reader = new StringReader(rawPath);
        try {
            NbtPathArgument.NbtPath parsed = NbtPathArgument.nbtPath().parse(reader);
            if (reader.canRead()) {
                return null;
            }
            return parsed;
        } catch (CommandSyntaxException e) {
            return null;
        }
    }

    @Nullable
    private static String computeTopLevelKey(@Nullable Object[] nodes) {
        if (nodes == null || nodes.length == 0) {
            return null;
        }
        return extractKeyFromNode(nodes[0]);
    }

    @Nullable
    private static Set<String> computeMatchKeys(NbtPathArgument.NbtPath path, @Nullable Object[] nodes) {
        if (nodes == null || nodes.length == 0) {
            return null;
        }
        String single = extractKeyFromNode(nodes[0]);
        if (single != null) {
            return Set.of(single);
        }
        Set<String> rootKeys = extractRootFilterKeysFromNode(nodes[0], path);
        if (rootKeys == null) {
            return null;
        }
        if (nodes.length == 1) {
            return rootKeys;
        }
        String nextKey = extractKeyFromNode(nodes[1]);
        if (nextKey == null) {
            return null;
        }
        if (rootKeys.isEmpty()) {
            return Set.of(nextKey);
        }
        if (rootKeys.contains(nextKey)) {
            return rootKeys;
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(rootKeys.size() + 1);
        merged.addAll(rootKeys);
        merged.add(nextKey);
        return Set.copyOf(merged);
    }

    @Nullable
    private static String extractKeyFromNode(@Nullable Object node) {
        if (node == null) {
            return null;
        }
        if (node instanceof NbtPathKeyNodeAccess keyNode) {
            String key = keyNode.dpturbo$nodeKey();
            return (key == null || key.isEmpty()) ? null : key;
        }
        String className = node.getClass().getName();
        try {
            if (className.endsWith("$CompoundChildNode")) {
                Field f = compoundChildNameField;
                if (f == null) {
                    f = node.getClass().getDeclaredField("name");
                    f.setAccessible(true);
                    compoundChildNameField = f;
                }
                String key = (String) f.get(node);
                return (key == null || key.isEmpty()) ? null : key;
            }
            if (className.endsWith("$MatchObjectNode")) {
                Field f = matchObjectNameField;
                if (f == null) {
                    f = node.getClass().getDeclaredField("name");
                    f.setAccessible(true);
                    matchObjectNameField = f;
                }
                String key = (String) f.get(node);
                return (key == null || key.isEmpty()) ? null : key;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    @Nullable
    private static Set<String> extractRootFilterKeysFromNode(@Nullable Object node, NbtPathArgument.NbtPath path) {
        if (node == null) {
            return null;
        }
        if (node instanceof NbtPathRootFilterNodeAccess rootNode) {
            return rootNode.dpturbo$rootFilterKeys();
        }
        if (node.getClass().getName().endsWith("$MatchRootObjectNode")) {
            // Unmixed fallback (e.g. standalone JUnit): reuse Vanilla TagParser directly
            try {
                //? if >=1.21.5 {
                CompoundTag tag = TagParser.parseCompoundAsArgument(new StringReader(path.asString()));
                return tag.isEmpty() ? Set.of() : Set.copyOf(tag.keySet());
                //? } else {
                //CompoundTag tag = new TagParser(new StringReader(path.asString())).readStruct();
                //return tag.isEmpty() ? Set.of() : Set.copyOf(tag.getAllKeys());
                //? }
            } catch (CommandSyntaxException ignored) {
                return null;
            }
        }
        return null;
    }

    @Nullable
    private static Object[] getNodesReflective(NbtPathArgument.NbtPath path) {
        try {
            Field f = nbtPathNodesField;
            if (f == null) {
                f = NbtPathArgument.NbtPath.class.getDeclaredField("nodes");
                f.setAccessible(true);
                nbtPathNodesField = f;
            }
            return (Object[]) f.get(path);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
