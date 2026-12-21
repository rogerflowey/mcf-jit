package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle A scaling and zero-allocation regression tests for {@link ServerLevelEntityIndex}
 * and {@link EntitySelectorFastPath} (MC 26.x).
 */
class EntityIndexScalingTest {

    private static Unsafe UNSAFE;
    private static Field ENTITY_TYPE_FIELD;
    private static Field ENTITY_TAGS_FIELD;
    private static Field ENTITY_ID_FIELD;
    private static Method BIND_TAGS_METHOD;
    private static int nextEntityId = 10_000;

    private static final EntityTypeTest<Entity, Entity> ANY_TYPE = new EntityTypeTest<>() {
        @Override public Entity tryCast(Entity e) { return e; }
        @Override public Class<? extends Entity> getBaseClass() { return Entity.class; }
    };

    private static EntityType<?> etMarker() {
        //? if >=26.3 {
        return EntityTypes.MARKER;
        //? } else {
        //return EntityType.MARKER;
        //? }
    }

    private static EntityType<?> etZombie() {
        //? if >=26.3 {
        return EntityTypes.ZOMBIE;
        //? } else {
        //return EntityType.ZOMBIE;
        //? }
    }

    private static EntityType<?> etSkeleton() {
        //? if >=26.3 {
        return EntityTypes.SKELETON;
        //? } else {
        //return EntityType.SKELETON;
        //? }
    }

    private static EntityType<?> etPig() {
        //? if >=26.3 {
        return EntityTypes.PIG;
        //? } else {
        //return EntityType.PIG;
        //? }
    }

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        ENTITY_TYPE_FIELD = Entity.class.getDeclaredField("type");
        ENTITY_TYPE_FIELD.setAccessible(true);
        ENTITY_TAGS_FIELD = Entity.class.getDeclaredField("tags");
        ENTITY_TAGS_FIELD.setAccessible(true);
        ENTITY_ID_FIELD = Entity.class.getDeclaredField("id");
        ENTITY_ID_FIELD.setAccessible(true);
        BIND_TAGS_METHOD = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        BIND_TAGS_METHOD.setAccessible(true);
    }

    @AfterEach
    void cleanup() {
        TurboServerContext.resetActiveForTests();
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static Entity stubEntity(EntityType<?> type, String... initialTags) {
        try {
            Entity e = alloc(Marker.class);
            ENTITY_ID_FIELD.setInt(e, nextEntityId++);
            ENTITY_TYPE_FIELD.set(e, type);
            Set<String> tagSet = new LinkedHashSet<>(Arrays.asList(initialTags));
            ENTITY_TAGS_FIELD.set(e, tagSet);
            return e;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static List<TagKey<EntityType<?>>> bindTempTags(EntityType<?> type, Collection<TagKey<EntityType<?>>> tags)
            throws Exception {
        Holder.Reference<EntityType<?>> holder = type.builtInRegistryHolder();
        List<TagKey<EntityType<?>>> prev = holder.tags().toList();
        BIND_TAGS_METHOD.invoke(holder, tags);
        return prev;
    }

    @Test
    void typeTagLookupUsesZeroCopyDisjointCompositeAndIntersectsMultipleTags() throws Exception {
        List<TagKey<EntityType<?>>> prevZombie = bindTempTags(etZombie(), List.of(EntityTypeTags.UNDEAD));
        List<TagKey<EntityType<?>>> prevSkeleton = bindTempTags(
                etSkeleton(), List.of(EntityTypeTags.UNDEAD, EntityTypeTags.SKELETONS));
        List<TagKey<EntityType<?>>> prevPig = bindTempTags(etPig(), List.of());
        try {
            ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
            List<Entity> zombies = new ArrayList<>();
            List<Entity> skeletons = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                Entity z = stubEntity(etZombie(), "common");
                zombies.add(z);
                idx.onEntityAdded(z);
            }
            for (int i = 0; i < 25; i++) {
                Entity s = stubEntity(etSkeleton(), "common");
                skeletons.add(s);
                idx.onEntityAdded(s);
            }
            Entity rareSkeleton = stubEntity(etSkeleton(), "common", "rare");
            skeletons.add(rareSkeleton);
            idx.onEntityAdded(rareSkeleton);
            for (int i = 0; i < 200; i++) {
                idx.onEntityAdded(stubEntity(etPig(), "common"));
            }

            // 1. Multi-type type=#undead returns zero-copy composite view (NOT ArrayList), strictly disjoint
            Collection<Entity> undeadView = idx.smallestCandidateBucket(null, List.of(EntityTypeTags.UNDEAD), null);
            assertNotNull(undeadView);
            assertFalse(undeadView instanceof ArrayList<?>,
                    "Multi-type #tag lookup MUST return zero-copy composite view, not an ArrayList copy");
            assertEquals(66, undeadView.size());
            assertTrue(undeadView.contains(zombies.get(0)));
            assertTrue(undeadView.contains(rareSkeleton));

            Set<Entity> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Entity e : undeadView) {
                assertTrue(seen.add(e), "Disjoint composite view MUST yield each entity at most once");
            }
            assertEquals(66, seen.size());

            // 2. Single-tag overload avoids Set.of(...) and selects smaller tag bucket ("rare":1 < undead:66)
            Collection<Entity> withRareTag = idx.smallestCandidateBucket(
                    null, List.of(EntityTypeTags.UNDEAD), "rare", null);
            assertNotNull(withRareTag);
            assertEquals(1, withRareTag.size());
            assertTrue(withRareTag.contains(rareSkeleton));

            // 3. When tag bucket ("common":266) is larger than undead (66), selects undead composite view
            Collection<Entity> withCommonTag = idx.smallestCandidateBucket(
                    null, List.of(EntityTypeTags.UNDEAD), "common", null);
            assertNotNull(withCommonTag);
            assertEquals(66, withCommonTag.size());
            assertFalse(withCommonTag instanceof ArrayList<?>);

            // 4. Multiple positive type=#tags intersect cleanly -> only SKELETON (26), returning raw bucket directly
            Collection<Entity> undeadSkeletons = idx.smallestCandidateBucket(
                    null, List.of(EntityTypeTags.UNDEAD, EntityTypeTags.SKELETONS), null, null);
            assertNotNull(undeadSkeletons);
            assertEquals(26, undeadSkeletons.size());
            assertEquals(skeletons, new ArrayList<>(undeadSkeletons));
        } finally {
            bindTempTags(etZombie(), prevZombie);
            bindTempTags(etSkeleton(), prevSkeleton);
            bindTempTags(etPig(), prevPig);
        }
    }

    @Test
    void fastPathEarlyReturnsForUnconstrainedSelectorsAndStreamsTypeTagsDirectly() throws Exception {
        // 1. Unconstrained selector (@e / @e[distance=..10]) MUST return false BEFORE touching level index
        ExplodingIndexedLevel explodingLevel = alloc(ExplodingIndexedLevel.class);
        List<Entity> out = new ArrayList<>();
        assertFalse(EntitySelectorFastPath.tryAddEntities(
                out, explodingLevel, new AABB(-10, -10, -10, 10, 10, 10),
                e -> true, ANY_TYPE, null, null, null, 10));
        assertTrue(out.isEmpty());

        // 2. Multi-type type=#undead in EntitySelectorFastPath iterates disjoint buckets with singleTag & limit
        List<TagKey<EntityType<?>>> prevZombie = bindTempTags(etZombie(), List.of(EntityTypeTags.UNDEAD));
        List<TagKey<EntityType<?>>> prevSkeleton = bindTempTags(etSkeleton(), List.of(EntityTypeTags.UNDEAD));
        try {
            StubTurboServer server = alloc(StubTurboServer.class);
            server.turboCtx = new TurboServerContext();
            StubIndexedLevel level = alloc(StubIndexedLevel.class);
            level.stubServer = server;
            level.entityIndex = new ServerLevelEntityIndex();

            for (int i = 0; i < 15; i++) {
                level.entityIndex.onEntityAdded(stubEntity(etZombie(), "mob"));
            }
            for (int i = 0; i < 15; i++) {
                level.entityIndex.onEntityAdded(stubEntity(etSkeleton(), "mob"));
            }
            for (int i = 0; i < 100; i++) {
                level.entityIndex.onEntityAdded(stubEntity(etMarker(), "mob"));
            }

            List<Entity> limited = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    limited, level, null,
                    e -> e.entityTags().contains("mob"),
                    ANY_TYPE, List.of(EntityTypeTags.UNDEAD), "mob", null, 5));
            assertEquals(5, limited.size());
            assertEquals(1, server.turboCtx.stats().entityLookups());
            assertEquals(1, server.turboCtx.stats().entityIndexHits());

            // Spatial fallback when type=#undead has > 32 entities and no positive tag
            for (int i = 0; i < 10; i++) {
                level.entityIndex.onEntityAdded(stubEntity(etZombie()));
            }
            List<Entity> spatialOut = new ArrayList<>();
            assertFalse(EntitySelectorFastPath.tryAddEntities(
                    spatialOut, level, new AABB(-5, -5, -5, 5, 5, 5),
                    e -> true, ANY_TYPE, List.of(EntityTypeTags.UNDEAD), null, null, 10));
            assertEquals(1, server.turboCtx.stats().entitySpatialFallbacks());
        } finally {
            bindTempTags(etZombie(), prevZombie);
            bindTempTags(etSkeleton(), prevSkeleton);
        }
    }

    @Test
    void onEntityTagsReloadedScalesLinearlyWithLargeArrayListSnapshotAndPreservesOrder() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity anchor = stubEntity(etMarker(), "keep_0");
        Entity target = stubEntity(etMarker());
        int tagCount = 2000;
        List<String> initialTags = new ArrayList<>(tagCount);
        for (int i = 0; i < tagCount; i++) {
            String t = (i < 1000) ? ("keep_" + i) : ("drop_" + i);
            initialTags.add(t);
            target.entityTags().add(t);
        }
        idx.onEntityAdded(anchor);
        idx.onEntityAdded(target);
        Entity follower = stubEntity(etMarker(), "keep_0");
        idx.onEntityAdded(follower);

        // Exact order before reload: [anchor, target, follower]
        assertEquals(List.of(anchor, target, follower), new ArrayList<>(idx.entitiesByTag("keep_0")));

        // Replace drop_* with add_* using an ArrayList previousTags snapshot (as ObservingTagSet produces)
        ArrayList<String> prevList = new ArrayList<>(initialTags);
        target.entityTags().clear();
        for (int i = 0; i < 1000; i++) {
            target.entityTags().add("keep_" + i);
            target.entityTags().add("add_" + i);
        }

        idx.onEntityTagsReloaded(target, prevList);

        assertEquals(List.of(anchor, target, follower), new ArrayList<>(idx.entitiesByTag("keep_0")),
                "Unchanged tags MUST preserve existing LinkedHashSet insertion order");
        assertTrue(idx.entitiesByTag("drop_1000").isEmpty());
        assertTrue(idx.entitiesByTag("drop_1999").isEmpty());
        assertEquals(List.of(target), new ArrayList<>(idx.entitiesByTag("add_0")));
        assertEquals(List.of(target), new ArrayList<>(idx.entitiesByTag("add_999")));
        assertEquals(2000, idx.indexedTagCount());
    }

    @Test
    void p1_46_sortArbitraryPreservesVanillaTrackingOrderForTypeTagsDynamicTagsAndBoundedAabb() throws Exception {
        List<TagKey<EntityType<?>>> prevZombie = bindTempTags(etZombie(), List.of(EntityTypeTags.UNDEAD));
        List<TagKey<EntityType<?>>> prevSkeleton = bindTempTags(etSkeleton(), List.of(EntityTypeTags.UNDEAD));
        try {
            StubTurboServer server = alloc(StubTurboServer.class);
            server.turboCtx = new TurboServerContext();
            StubIndexedLevel level = alloc(StubIndexedLevel.class);
            level.stubServer = server;
            level.entityIndex = new ServerLevelEntityIndex();

            // 1. Interleaved type=#undead tracking order: [z1, s1, z2, s2, z3]
            Entity z1 = stubEntity(etZombie());
            Entity s1 = stubEntity(etSkeleton());
            Entity z2 = stubEntity(etZombie());
            Entity s2 = stubEntity(etSkeleton());
            Entity z3 = stubEntity(etZombie());
            for (Entity e : List.of(z1, s1, z2, s2, z3)) {
                level.entityIndex.onEntityAdded(e);
            }

            List<Entity> top3 = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    top3, level, null, e -> true, ANY_TYPE, List.of(EntityTypeTags.UNDEAD), null, null, 3));
            assertEquals(List.of(z1, s1, z2), top3,
                    "type=#tag with limit=3 MUST follow exact Vanilla onTrackingStart order, not IdentityHashMap type-bucket order");

            List<Entity> allUndead = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    allUndead, level, null, e -> true, ANY_TYPE, List.of(EntityTypeTags.UNDEAD), null, null, Integer.MAX_VALUE));
            assertEquals(List.of(z1, s1, z2, s2, z3), allUndead,
                    "Unbounded type=#tag MUST follow exact Vanilla onTrackingStart order");

            // 2. Dynamic tag added to older entity z1 AFTER newer entity s2 already had the tag
            s2.entityTags().add("dyn");
            level.entityIndex.onTagAdded(s2, "dyn");
            z1.entityTags().add("dyn");
            level.entityIndex.onTagAdded(z1, "dyn");

            List<Entity> dynTop1 = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    dynTop1, level, null, e -> true, ANY_TYPE, null, "dyn", null, 1));
            assertEquals(List.of(z1), dynTop1,
                    "tag= with limit=1 MUST return older tracked entity z1 (Vanilla EntityLookup order), not tag-addition order s2");

            List<Entity> dynAll = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    dynAll, level, null, e -> true, ANY_TYPE, null, "dyn", null, Integer.MAX_VALUE));
            assertEquals(List.of(z1, s2), dynAll);

            // 3. Bounded aabb != null (sort=arbitrary with limit < MAX_VALUE):
            //    - empty bucket -> O(1) short-circuit (true)
            //    - singleton bucket -> fast path (true)
            //    - multi-candidate bucket -> spatial fallback (false) to preserve EntitySectionStorage order
            AABB box = new AABB(-10, -10, -10, 10, 10, 10);
            List<Entity> emptyOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    emptyOut, level, box, e -> true, ANY_TYPE, null, "missing_tag", null, 1));
            assertTrue(emptyOut.isEmpty());

            z3.entityTags().add("singleton");
            level.entityIndex.onTagAdded(z3, "singleton");
            List<Entity> singleOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    singleOut, level, box, e -> true, ANY_TYPE, null, "singleton", null, 1));
            assertEquals(List.of(z3), singleOut,
                    "Singleton tag bucket with bounded aabb must stay on fast path");

            long fallbacksBefore = server.turboCtx.stats().entitySpatialFallbacks();
            List<Entity> multiTagAabbOut = new ArrayList<>();
            assertFalse(EntitySelectorFastPath.tryAddEntities(
                    multiTagAabbOut, level, box, e -> true, ANY_TYPE, null, "dyn", null, 1),
                    "Multi-candidate tag bucket with bounded aabb MUST fall back to Vanilla EntitySectionStorage order");
            assertEquals(fallbacksBefore + 1, server.turboCtx.stats().entitySpatialFallbacks());

            List<Entity> multiTypeTagAabbOut = new ArrayList<>();
            assertFalse(EntitySelectorFastPath.tryAddEntities(
                    multiTypeTagAabbOut, level, box, e -> true, ANY_TYPE, List.of(EntityTypeTags.UNDEAD), null, null, 2),
                    "Multi-candidate type=#tag with bounded aabb MUST fall back to Vanilla EntitySectionStorage order");
            assertEquals(fallbacksBefore + 2, server.turboCtx.stats().entitySpatialFallbacks());

            // 4. Unbounded aabb (limit == Integer.MAX_VALUE, e.g. sort=nearest/furthest/random) stays on fast path!
            List<Entity> unboundedAabbOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    unboundedAabbOut, level, box, e -> true, ANY_TYPE, null, "dyn", null, Integer.MAX_VALUE),
                    "Unbounded aabb (sort=nearest/furthest/random) must remain on fast path");
            assertEquals(List.of(z1, s2), unboundedAabbOut);
        } finally {
            bindTempTags(etZombie(), prevZombie);
            bindTempTags(etSkeleton(), prevSkeleton);
        }
    }

    static final class StubTurboServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext turboCtx;

        StubTurboServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public TurboServerContext dpturbo$getServerContext() {
            return turboCtx;
        }
    }

    static final class StubIndexedLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer stubServer;
        ServerLevelEntityIndex entityIndex;

        StubIndexedLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
    }

    static final class ExplodingIndexedLevel extends ServerLevel implements IndexedServerLevel {
        ExplodingIndexedLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            throw new AssertionError("Unconstrained selector MUST return early before calling level.getServer()");
        }

        @Override
        public ServerLevelEntityIndex dpturbo$getEntityIndex() {
            throw new AssertionError("Unconstrained selector MUST return early before touching entity index");
        }
    }
}
