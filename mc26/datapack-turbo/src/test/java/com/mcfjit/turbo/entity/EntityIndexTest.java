package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ServerLevelEntityIndex} and {@link PredicateFastPathSpi}.
 */
class EntityIndexTest {

    private static Unsafe UNSAFE;
    private static Field ENTITY_TYPE_FIELD;
    private static Field ENTITY_TAGS_FIELD;
    private static Field ENTITY_ID_FIELD;
    private static int nextEntityId = 100;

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
    }

    private static Entity stubEntity(EntityType<?> type, String... initialTags) {
        try {
            Entity e = (Entity) UNSAFE.allocateInstance(net.minecraft.world.entity.Marker.class);
            ENTITY_ID_FIELD.setInt(e, nextEntityId++);
            ENTITY_TYPE_FIELD.set(e, type);
            Set<String> tagSet = new HashSet<>(List.of(initialTags));
            ENTITY_TAGS_FIELD.set(e, tagSet);
            return e;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @Test
    void testLifecycleInsertionOrderAndRemoval() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        assertFalse(idx.isActive());
        assertNull(idx.smallestCandidateBucket(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, Set.of("a")));

        Entity e1 = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "aj.root", "shared");
        Entity e2 = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "shared");
        Entity e3 = stubEntity(/*? if >=26.3 {*/ EntityTypes.ITEM_DISPLAY /*?} else {*/ /*EntityType.ITEM_DISPLAY*/ /*?}*/, "aj.bone", "shared");

        idx.onEntityAdded(e1);
        idx.onEntityAdded(e2);
        idx.onEntityAdded(e3);

        assertTrue(idx.isActive());
        assertEquals(3, idx.trackedCount());
        assertEquals(2, idx.indexedTypeCount());
        assertEquals(3, idx.indexedTagCount());

        // Exact insertion order preserved
        assertEquals(List.of(e1, e2, e3), new ArrayList<>(idx.entitiesByTag("shared")));
        assertEquals(List.of(e1, e2), new ArrayList<>(idx.entitiesByType(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/)));
        assertEquals(List.of(e3), new ArrayList<>(idx.entitiesByType(/*? if >=26.3 {*/ EntityTypes.ITEM_DISPLAY /*?} else {*/ /*EntityType.ITEM_DISPLAY*/ /*?}*/)));

        // Duplicate add is idempotent
        idx.onEntityAdded(e1);
        assertEquals(3, idx.trackedCount());

        // Remove middle entity preserves order of remaining entities
        idx.onEntityRemoved(e2);
        assertEquals(2, idx.trackedCount());
        assertEquals(List.of(e1, e3), new ArrayList<>(idx.entitiesByTag("shared")));
        assertEquals(List.of(e1), new ArrayList<>(idx.entitiesByType(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/)));

        // Removing last entity of a tag cleans up empty tag bucket
        idx.onEntityRemoved(e3);
        assertTrue(idx.entitiesByTag("aj.bone").isEmpty());
        assertTrue(idx.entitiesByType(/*? if >=26.3 {*/ EntityTypes.ITEM_DISPLAY /*?} else {*/ /*EntityType.ITEM_DISPLAY*/ /*?}*/).isEmpty());
        assertEquals(1, idx.indexedTypeCount());
        assertEquals(2, idx.indexedTagCount());
    }

    @Test
    void testTagAddRemoveAndNbtReloadReconciliation() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity e = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "initial");
        idx.onEntityAdded(e);

        // Live addTag / removeTag
        e.entityTags().add("dynamic");
        idx.onTagAdded(e, "dynamic");
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("dynamic")));

        e.entityTags().remove("initial");
        idx.onTagRemoved(e, "initial");
        assertTrue(idx.entitiesByTag("initial").isEmpty());

        // Simulate Entity.load (e.g. /data merge entity ... {Tags:["reloaded_a","reloaded_b"]})
        Set<String> prevTags = new HashSet<>(e.entityTags());
        e.entityTags().clear();
        e.entityTags().add("reloaded_a");
        e.entityTags().add("reloaded_b");
        idx.onEntityTagsReloaded(e, prevTags);

        assertTrue(idx.entitiesByTag("dynamic").isEmpty(), "Stale tag must be evicted after NBT reload");
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("reloaded_a")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("reloaded_b")));

        // Simulate clearing all tags via NBT reload
        Set<String> prevTags2 = new HashSet<>(e.entityTags());
        e.entityTags().clear();
        idx.onEntityTagsReloaded(e, prevTags2);

        assertTrue(idx.entitiesByTag("reloaded_a").isEmpty());
        assertTrue(idx.entitiesByTag("reloaded_b").isEmpty());
        assertEquals(0, idx.indexedTagCount());
        assertEquals(1, idx.trackedCount(), "Entity remains tracked by type after tags cleared");
    }

    @Test
    void testSmallestCandidateBucketAndEmptyShortCircuit() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        List<Entity> markers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Entity m = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "common");
            markers.add(m);
            idx.onEntityAdded(m);
        }
        Entity special = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "common", "rare");
        idx.onEntityAdded(special);
        Entity pig = stubEntity(/*? if >=26.3 {*/ EntityTypes.PIG /*?} else {*/ /*EntityType.PIG*/ /*?}*/, "common");
        idx.onEntityAdded(pig);

        // Smallest bucket among (MARKER:11, common:12, rare:1) must pick rare:1
        Collection<Entity> bucket = idx.smallestCandidateBucket(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, Set.of("common", "rare"));
        assertNotNull(bucket);
        assertEquals(1, bucket.size());
        assertTrue(bucket.contains(special));

        // Smallest bucket among (PIG:1, common:12) must pick PIG:1
        Collection<Entity> pigBucket = idx.smallestCandidateBucket(/*? if >=26.3 {*/ EntityTypes.PIG /*?} else {*/ /*EntityType.PIG*/ /*?}*/, Set.of("common"));
        assertNotNull(pigBucket);
        assertEquals(1, pigBucket.size());
        assertTrue(pigBucket.contains(pig));

        // Missing positive tag -> instant O(1) empty collection
        Collection<Entity> emptyByTag = idx.smallestCandidateBucket(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, Set.of("nonexistent"));
        assertNotNull(emptyByTag);
        assertTrue(emptyByTag.isEmpty());

        // Missing positive type -> instant O(1) empty collection
        Collection<Entity> emptyByType = idx.smallestCandidateBucket(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/, Set.of("common"));
        assertNotNull(emptyByType);
        assertTrue(emptyByType.isEmpty());

        // No constraints -> null (fallback to full scan)
        assertNull(idx.smallestCandidateBucket(null, null));
        assertNull(idx.smallestCandidateBucket(null, Set.of()));

        // Type-group counting & zero-alloc rawTypeBucket (for type=#tag selectors!)
        assertEquals(12, idx.countTypeGroupEntities(new EntityType<?>[]{
                /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/,
                /*? if >=26.3 {*/ EntityTypes.PIG /*?} else {*/ /*EntityType.PIG*/ /*?}*/
        }));
        assertEquals(0, idx.countTypeGroupEntities(new EntityType<?>[]{
                /*? if >=26.3 {*/ EntityTypes.ARROW /*?} else {*/ /*EntityType.ARROW*/ /*?}*/,
                /*? if >=26.3 {*/ EntityTypes.SPECTRAL_ARROW /*?} else {*/ /*EntityType.SPECTRAL_ARROW*/ /*?}*/
        }));
        assertNotNull(idx.rawTypeBucket(/*? if >=26.3 {*/ EntityTypes.PIG /*?} else {*/ /*EntityType.PIG*/ /*?}*/));
        assertEquals(1, idx.rawTypeBucket(/*? if >=26.3 {*/ EntityTypes.PIG /*?} else {*/ /*EntityType.PIG*/ /*?}*/).size());
        assertNull(idx.rawTypeBucket(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/));
    }

    @Test
    void testEnderDragonTrackingAndClear() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity dragon = stubEntity(/*? if >=26.3 {*/ EntityTypes.ENDER_DRAGON /*?} else {*/ /*EntityType.ENDER_DRAGON*/ /*?}*/);
        idx.onEntityAdded(dragon);
        assertTrue(idx.hasEnderDragons());

        idx.onEntityRemoved(dragon);
        assertFalse(idx.hasEnderDragons());

        idx.onEntityAdded(dragon);
        idx.clear();
        assertFalse(idx.isActive());
        assertFalse(idx.hasEnderDragons());
        assertEquals(0, idx.trackedCount());
    }

    @Test
    void testPredicateFastPathSpi() {
        assertFalse(PredicateFastPathSpi.hasEvaluators());
        assertNull(PredicateFastPathSpi.tryEvaluate(null, null));

        PredicateFastPathSpi.CompiledEvaluator eval = (cond, ctx) -> Boolean.TRUE;
        PredicateFastPathSpi.register(eval);
        try {
            assertTrue(PredicateFastPathSpi.hasEvaluators());
            assertEquals(Boolean.TRUE, PredicateFastPathSpi.tryEvaluate(null, null));
        } finally {
            PredicateFastPathSpi.unregister(eval);
        }
        assertFalse(PredicateFastPathSpi.hasEvaluators());
    }
}
