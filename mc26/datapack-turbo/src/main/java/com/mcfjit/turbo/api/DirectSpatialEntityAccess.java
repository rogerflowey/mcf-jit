package com.mcfjit.turbo.api;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.mixin.AccessorClassInstanceMultiMap;
import com.mcfjit.turbo.mixin.AccessorEntitySection;
import com.mcfjit.turbo.mixin.AccessorEntitySectionStorage;
import com.mcfjit.turbo.mixin.AccessorPersistentEntitySectionManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.List;
import java.util.RandomAccess;

/**
 * Moonrise-safe direct access to Vanilla {@link EntitySectionStorage#sections} and
 * {@link ClassInstanceMultiMap#allInstances} for zero-allocation, zero-{@code LongAVLTreeSet},
 * zero-{@code UnmodifiableCollection} spatial section iteration.
 * <p>
 * Automatically disables direct section access and falls back cleanly to
 * {@link ServerLevel#getEntities} whenever:
 * <ul>
 *   <li>Moonrise is present ({@code ChunkSystemServerLevel} detected),</li>
 *   <li>{@code ServerLevel.entityManager} is {@code null} or replaced,</li>
 *   <li>{@code ServerLevel.getEntities()} does not match {@code entityManager.getEntityGetter()}, or</li>
 *   <li>{@code sectionStorage}, {@code sections}, or {@code allInstances} is missing or non-{@link RandomAccess}.</li>
 * </ul>
 */
public final class DirectSpatialEntityAccess {

    private static final boolean MOONRISE_PRESENT = detectMoonrise();

    private static final boolean MIXINS_APPLIED =
            AccessorPersistentEntitySectionManager.class.isAssignableFrom(PersistentEntitySectionManager.class)
                    && AccessorEntitySectionStorage.class.isAssignableFrom(EntitySectionStorage.class)
                    && AccessorEntitySection.class.isAssignableFrom(EntitySection.class)
                    && AccessorClassInstanceMultiMap.class.isAssignableFrom(ClassInstanceMultiMap.class);

    // Non-Mixin test-JVM reflective fallbacks (NEVER touched in production Fabric where MIXINS_APPLIED == true)
    @Nullable
    private static final Field F_SECTION_STORAGE = MIXINS_APPLIED ? null
            : findField(PersistentEntitySectionManager.class, "sectionStorage");
    @Nullable
    private static final Field F_SECTIONS = MIXINS_APPLIED ? null
            : findField(EntitySectionStorage.class, "sections");
    @Nullable
    private static final Field F_SECTION_MULTI_MAP = MIXINS_APPLIED ? null
            : findField(EntitySection.class, "storage");
    @Nullable
    private static final Field F_ALL_INSTANCES = MIXINS_APPLIED ? null
            : findField(ClassInstanceMultiMap.class, "allInstances");

    private DirectSpatialEntityAccess() {}

    private static boolean detectMoonrise() {
        ClassLoader cl = DirectSpatialEntityAccess.class.getClassLoader();
        try {
            Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel", false, cl);
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    @Nullable
    private static Field findField(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isMoonrisePresent() {
        return MOONRISE_PRESENT;
    }

    public static boolean isDirectAccessAvailable(@Nullable ServerLevel level) {
        return getDirectSections(level) != null;
    }

    /**
     * Returns the live {@link Long2ObjectMap} of {@link EntitySection}s for {@code level} if and only
     * if Vanilla {@link PersistentEntitySectionManager} is active and matches {@code level.getEntities()},
     * or {@code null} to fall back cleanly to {@link ServerLevel#getEntities}.
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public static Long2ObjectMap<EntitySection<Entity>> getDirectSections(@Nullable ServerLevel level) {
        if (MOONRISE_PRESENT || level == null) {
            return null;
        }
        if (!(level instanceof IndexedServerLevel indexed)) {
            return null;
        }
        PersistentEntitySectionManager<Entity> mgr = indexed.dpturbo$getEntityManager();
        if (mgr == null) {
            return null;
        }
        LevelEntityGetter<Entity> getter = indexed.dpturbo$getLevelEntityGetter();
        if (getter == null || getter != mgr.getEntityGetter()) {
            return null;
        }
        if (MIXINS_APPLIED) {
            EntitySectionStorage<Entity> storage =
                    ((AccessorPersistentEntitySectionManager<Entity>) (Object) mgr).dpturbo$getSectionStorage();
            if (storage == null) {
                return null;
            }
            return ((AccessorEntitySectionStorage<Entity>) (Object) storage).dpturbo$getSections();
        }
        // Non-Mixin JUnit test path
        EntitySectionStorage<Entity> storage = null;
        if ((Object) mgr instanceof AccessorPersistentEntitySectionManager<?> acc) {
            storage = (EntitySectionStorage<Entity>) acc.dpturbo$getSectionStorage();
        } else if (F_SECTION_STORAGE != null) {
            try {
                storage = (EntitySectionStorage<Entity>) F_SECTION_STORAGE.get(mgr);
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (storage == null) {
            return null;
        }
        if ((Object) storage instanceof AccessorEntitySectionStorage<?> acc) {
            return (Long2ObjectMap<EntitySection<Entity>>) (Long2ObjectMap<?>) acc.dpturbo$getSections();
        }
        if (F_SECTIONS != null) {
            try {
                return (Long2ObjectMap<EntitySection<Entity>>) F_SECTIONS.get(storage);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Returns the backing {@link RandomAccess} entity list of an accessible non-empty {@link EntitySection},
     * or {@code null} if direct access is unavailable (caller should fall back to {@code ServerLevel.getEntities}).
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public static List<Entity> getSectionInstances(@Nullable EntitySection<Entity> section) {
        if (section == null) {
            return null;
        }
        if (MIXINS_APPLIED) {
            ClassInstanceMultiMap<Entity> storage =
                    ((AccessorEntitySection<Entity>) (Object) section).dpturbo$getStorage();
            if (storage == null) {
                return null;
            }
            List<Entity> all = ((AccessorClassInstanceMultiMap<Entity>) (Object) storage).dpturbo$getAllInstances();
            return (all instanceof RandomAccess) ? all : null;
        }
        // Non-Mixin JUnit test path
        ClassInstanceMultiMap<Entity> storage = null;
        if ((Object) section instanceof AccessorEntitySection<?> acc) {
            storage = (ClassInstanceMultiMap<Entity>) acc.dpturbo$getStorage();
        } else if (F_SECTION_MULTI_MAP != null) {
            try {
                storage = (ClassInstanceMultiMap<Entity>) F_SECTION_MULTI_MAP.get(section);
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (storage == null) {
            return null;
        }
        List<Entity> all = null;
        if ((Object) storage instanceof AccessorClassInstanceMultiMap<?> acc) {
            all = (List<Entity>) acc.dpturbo$getAllInstances();
        } else if (F_ALL_INSTANCES != null) {
            try {
                all = (List<Entity>) F_ALL_INSTANCES.get(storage);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return (all instanceof RandomAccess) ? all : null;
    }
}
