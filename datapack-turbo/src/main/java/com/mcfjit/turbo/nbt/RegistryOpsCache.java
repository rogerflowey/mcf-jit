package com.mcfjit.turbo.nbt;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.entity.Entity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
//? if >=1.21.6 {
import com.mojang.serialization.DynamicOps;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueInputContextHelper;
import net.minecraft.world.level.storage.ValueOutput;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
//? }
import org.jetbrains.annotations.Nullable;

import java.lang.ref.SoftReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Package-private collaborator for {@link EntityNbtFilterBridge} managing cached
 * {@link RegistryOps}{@code <Tag>} / {@code TagValueOutput} / {@code ValueInput} construction,
 * monotonic cache epochs, Vanilla class/override verification, and empty-filter side effects.
 */
final class RegistryOpsCache {

    private static final AtomicInteger REGISTRY_OPS_EPOCH = new AtomicInteger(1);

    private static volatile @Nullable EntityNbtFilterBridge.CachedRegistryOps lastRegistryOps;
    private static final Map<HolderLookup.Provider, SoftReference<EntityNbtFilterBridge.CachedRegistryOps>>
            REGISTRY_OPS_CACHE = new WeakHashMap<>();

    private static final Set<Class<?>> TEST_TRUSTED_VANILLA_CLASSES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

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
            if (!isVanillaMinecraftClass(type) || LOAD_METHOD_NAME == null) {
                return Boolean.FALSE;
            }
            try {
                //? if >=1.21.6 {
                return type.getMethod(LOAD_METHOD_NAME, ValueInput.class).getDeclaringClass() == Entity.class;
                //? } else {
                //return type.getMethod(LOAD_METHOD_NAME, CompoundTag.class).getDeclaringClass() == Entity.class;
                //? }
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private RegistryOpsCache() {}

    private static int nextRegEpoch() {
        int e = REGISTRY_OPS_EPOCH.incrementAndGet();
        return e == 0 ? REGISTRY_OPS_EPOCH.incrementAndGet() : e;
    }

    static boolean isVanillaMinecraftClass(Class<?> type) {
        return type.getName().startsWith("net.minecraft.")
                || (!TEST_TRUSTED_VANILLA_CLASSES.isEmpty() && TEST_TRUSTED_VANILLA_CLASSES.contains(type));
    }

    static void registerTestTrustedVanillaClass(Class<?> type) {
        TEST_TRUSTED_VANILLA_CLASSES.add(type);
        USES_VANILLA_LOAD.remove(type);
    }

    static void clearCaches() {
        lastRegistryOps = null;
        synchronized (REGISTRY_OPS_CACHE) {
            REGISTRY_OPS_CACHE.clear();
        }
        nextRegEpoch();
    }

    static EntityNbtFilterBridge.CachedRegistryOps getOrCreateCachedOps(HolderLookup.Provider registries) {
        EntityNbtFilterBridge.CachedRegistryOps cached = lastRegistryOps;
        if (cached != null && cached.provider() == registries) {
            return cached;
        }
        synchronized (REGISTRY_OPS_CACHE) {
            SoftReference<EntityNbtFilterBridge.CachedRegistryOps> ref = REGISTRY_OPS_CACHE.get(registries);
            EntityNbtFilterBridge.CachedRegistryOps entry = (ref != null) ? ref.get() : null;
            if (entry != null && entry.provider() == registries) {
                lastRegistryOps = entry;
                return entry;
            }
            RegistryOps<Tag> created = TurboItemNbtCompat.createRegistryOps(registries);
            int epoch = nextRegEpoch();
            //? if >=1.21.6 {
            ValueInputContextHelper inputCtx = new ValueInputContextHelper(registries, NbtOps.INSTANCE);
            EntityNbtFilterBridge.CachedRegistryOps newEntry =
                    new EntityNbtFilterBridge.CachedRegistryOps(registries, created, epoch, inputCtx);
            //? } else {
            //EntityNbtFilterBridge.CachedRegistryOps newEntry =
            //        new EntityNbtFilterBridge.CachedRegistryOps(registries, created, epoch);
            //? }
            REGISTRY_OPS_CACHE.put(registries, new SoftReference<>(newEntry));
            lastRegistryOps = newEntry;
            return newEntry;
        }
    }

    static RegistryOps<Tag> getOrCreateRegistryOps(HolderLookup.Provider registries) {
        return getOrCreateCachedOps(registries).ops();
    }

    static int getOrCreateRegistryOpsEpoch(HolderLookup.Provider registries) {
        return getOrCreateCachedOps(registries).epoch();
    }

    //? if >=1.21.6 {
    static ValueInputContextHelper getOrCreateValueInputContext(HolderLookup.Provider registries) {
        return getOrCreateCachedOps(registries).inputContext();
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

    static boolean usesVanillaSaveWithoutId(Entity entity) {
        return USES_VANILLA_SAVE_WITHOUT_ID.get(entity.getClass());
    }

    static boolean usesVanillaLoad(Entity entity) {
        return USES_VANILLA_LOAD.get(entity.getClass());
    }

    static void preserveEmptyFilterSideEffects(Entity entity) {
        if (entity instanceof AbstractVillager villager && villager.level() != null && !villager.level().isClientSide()) {
            villager.getOffers();
        }
    }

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
            if (m.getParameterTypes()[0] != ValueInput.class) {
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
}
