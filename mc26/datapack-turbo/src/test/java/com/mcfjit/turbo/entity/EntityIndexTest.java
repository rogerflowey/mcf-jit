package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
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
    private static Field ENTITY_POSITION_FIELD;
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
        ENTITY_POSITION_FIELD = Entity.class.getDeclaredField("position");
        ENTITY_POSITION_FIELD.setAccessible(true);
    }

    private static void setPos(Entity entity, double x, double y, double z) {
        try {
            ENTITY_POSITION_FIELD.set(entity, new Vec3(x, y, z));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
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

        // Encapsulated negated-type scans without exposing internal Map storage
        List<Entity> nonMarkers = new ArrayList<>();
        assertTrue(idx.forEachEntityExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/,
                true, e -> { nonMarkers.add(e); return true; }));
        assertEquals(List.of(pig), nonMarkers);
        // With 2 non-excluded types and requireSingleBucket=true -> returns false (fallback for arbitrary order)
        assertFalse(idx.forEachEntityExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/,
                true, e -> true));
        // With requireSingleBucket=false -> scans all non-excluded buckets
        List<Entity> allNonZombies = new ArrayList<>();
        assertTrue(idx.forEachEntityExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/,
                false, e -> { allNonZombies.add(e); return true; }));
        assertEquals(12, allNonZombies.size());
        // Count with early-exit cap
        assertEquals(1, idx.countEntitiesExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, e -> true, 10));
        assertEquals(3, idx.countEntitiesExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/, e -> true, 3));
        idx.onEntityRemoved(pig);
        assertEquals(0, idx.countEntitiesExcludingTypes(
                et -> et == /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, e -> true, 10));
        idx.onEntityAdded(pig);

        // type=#tag lookup via smallestCandidateBucket(null, positiveTypeTags, requiredTags)
        var arrowTag = net.minecraft.tags.EntityTypeTags.ARROWS;
        Collection<Entity> emptyTypeTagBucket = idx.smallestCandidateBucket(null, List.of(arrowTag), Set.of("common"));
        assertNotNull(emptyTypeTagBucket);
        assertTrue(emptyTypeTagBucket.isEmpty(), "Empty type=#tag group must short-circuit in O(1)");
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

    @Test
    void testObservingTagSetDirectMutationsSyncWithIndex() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity e = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        ObservingTagSet obs = new ObservingTagSet(e, Set.of("t1", "t2", "t3", "t4", "t5"));
        ENTITY_TAGS_FIELD.set(e, obs);

        idx.onEntityAdded(e);
        assertEquals(5, idx.indexedTagCount());
        assertSame(idx, obs.attachedIndex());

        // Direct add & addAll
        assertTrue(e.entityTags().add("t6"));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t6")));
        assertTrue(e.entityTags().addAll(List.of("t7", "t8")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t7")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t8")));

        // Direct remove
        assertTrue(e.entityTags().remove("t1"));
        assertTrue(idx.entitiesByTag("t1").isEmpty());

        // Direct removeAll
        assertTrue(e.entityTags().removeAll(List.of("t2", "t3", "nonexistent")));
        assertTrue(idx.entitiesByTag("t2").isEmpty());
        assertTrue(idx.entitiesByTag("t3").isEmpty());

        // Direct removeIf
        assertTrue(e.entityTags().removeIf(t -> t.equals("t4")));
        assertTrue(idx.entitiesByTag("t4").isEmpty());

        // Direct iterator().remove()
        Iterator<String> it = e.entityTags().iterator();
        String removedByIter = null;
        while (it.hasNext()) {
            String cur = it.next();
            if ("t5".equals(cur)) {
                it.remove();
                removedByIter = cur;
            }
        }
        assertEquals("t5", removedByIter);
        assertTrue(idx.entitiesByTag("t5").isEmpty());

        // Direct retainAll
        assertTrue(e.entityTags().retainAll(Set.of("t6", "t7")));
        assertTrue(idx.entitiesByTag("t8").isEmpty());
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t6")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t7")));

        // Direct clear()
        e.entityTags().clear();
        assertTrue(idx.entitiesByTag("t6").isEmpty());
        assertTrue(idx.entitiesByTag("t7").isEmpty());
        assertEquals(0, idx.indexedTagCount());
        assertEquals(1, idx.trackedCount(), "Entity remains tracked by type after tags cleared");

        // Detach on entity removal
        idx.onEntityRemoved(e);
        assertNull(obs.attachedIndex());
    }

    @Test
    void testObservingTagSetBulkLoadDiffAndExceptionSafety() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity e = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        ObservingTagSet obs = new ObservingTagSet(e, Set.of("keep", "drop"));
        ENTITY_TAGS_FIELD.set(e, obs);
        idx.onEntityAdded(e);

        // Reentrant bulk load with net change + simulated exception mid-load
        obs.beginBulkLoad();
        try {
            obs.beginBulkLoad();
            try {
                obs.clear();
                obs.add("keep");
                obs.add("added_before_throw");
                throw new RuntimeException("simulated readAdditionalSaveData error");
            } finally {
                obs.endBulkLoad();
            }
        } catch (RuntimeException expected) {
            // expected
        } finally {
            obs.endBulkLoad();
        }

        assertTrue(idx.entitiesByTag("drop").isEmpty(), "Removed tag must be evicted even when load throws");
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("keep")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("added_before_throw")));

        // Bulk load with identical tag set must leave index consistent
        obs.beginBulkLoad();
        try {
            obs.clear();
            obs.add("keep");
            obs.add("added_before_throw");
        } finally {
            obs.endBulkLoad();
        }
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("keep")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("added_before_throw")));
    }

    @Test
    void testPredicateFastPathSpiFailOpenAndConfigGating() {
        TurboServerContext.resetActiveForTests();
        PredicateFastPathSpi.CompiledEvaluator brokenRuntime = (c, ctx) -> {
            throw new IllegalStateException("spi failure");
        };
        PredicateFastPathSpi.CompiledEvaluator brokenLinkage = (c, ctx) -> {
            throw new NoSuchMethodError("spi linkage");
        };
        PredicateFastPathSpi.CompiledEvaluator healthy = (c, ctx) -> Boolean.FALSE;
        PredicateFastPathSpi.CompiledEvaluator fatal = (c, ctx) -> {
            throw new StackOverflowError("vm error");
        };

        PredicateFastPathSpi.register(brokenRuntime);
        PredicateFastPathSpi.register(brokenLinkage);
        PredicateFastPathSpi.register(healthy);
        try {
            assertEquals(Boolean.FALSE, PredicateFastPathSpi.tryEvaluate(null, null));
            assertEquals(Boolean.FALSE, PredicateFastPathSpi.tryEvaluateAdvancement(null, null));

            TurboConfig.setAdvancementIndexEnabled(false);
            assertNull(PredicateFastPathSpi.tryEvaluateAdvancement(null, null),
                    "Advancement SPI must respect TurboConfig.isAdvancementIndexEnabled()");
        } finally {
            TurboConfig.setAdvancementIndexEnabled(true);
            PredicateFastPathSpi.unregister(brokenRuntime);
            PredicateFastPathSpi.unregister(brokenLinkage);
            PredicateFastPathSpi.unregister(healthy);
        }

        PredicateFastPathSpi.register(fatal);
        try {
            assertThrows(StackOverflowError.class, () -> PredicateFastPathSpi.tryEvaluate(null, null));
        } finally {
            PredicateFastPathSpi.unregister(fatal);
        }
    }

    @Test
    void testObservingTagSetExtendsHashSetDirectlyAndRawTypeBucketsCacheStaysFresh() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        assertNull(idx.rawTypeBuckets(), "Inactive index must return null rawTypeBuckets");

        EntityType<?> armorStandType = /*? if >=26.3 {*/ EntityTypes.ARMOR_STAND /*?} else {*/ /*EntityType.ARMOR_STAND*/ /*?}*/;
        EntityType<?> zombieType = /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/;

        Entity e1 = stubEntity(armorStandType);
        ObservingTagSet obs = new ObservingTagSet(e1, Set.of("alpha", "beta"));
        assertInstanceOf(java.util.HashSet.class, obs, "ObservingTagSet MUST directly extend HashSet<String>");
        ENTITY_TAGS_FIELD.set(e1, obs);
        idx.onEntityAdded(e1);

        assertTrue(obs.contains("alpha"));
        assertTrue(obs.contains("beta"));
        assertFalse(obs.contains("gamma"));
        assertEquals(2, obs.size());

        EntityIndexAccess.TypeBucket[] snap1 = idx.rawTypeBuckets();
        assertNotNull(snap1);
        assertEquals(1, snap1.length);
        assertSame(armorStandType, snap1[0].type());
        assertEquals(1, snap1[0].entities().size());
        assertSame(snap1, idx.rawTypeBuckets(), "Repeated rawTypeBuckets() must return cached array");

        Entity e2 = stubEntity(zombieType);
        ENTITY_TAGS_FIELD.set(e2, new ObservingTagSet(e2, Set.of()));
        idx.onEntityAdded(e2);
        EntityIndexAccess.TypeBucket[] snap2 = idx.rawTypeBuckets();
        assertNotNull(snap2);
        assertEquals(2, snap2.length);

        idx.onEntityRemoved(e2);
        EntityIndexAccess.TypeBucket[] snap3 = idx.rawTypeBuckets();
        assertNotNull(snap3);
        assertEquals(1, snap3.length);
        assertSame(armorStandType, snap3[0].type());

        idx.clear();
        assertNull(idx.rawTypeBuckets());
    }

    @Test
    void testObservingTagSetRemovedMidBulkLoadCleansUpSnapshotTags() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        EntityType<?> markerType = /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/;
        Entity e = stubEntity(markerType);
        ObservingTagSet obs = new ObservingTagSet(e, Set.of("old_a", "old_b"));
        ENTITY_TAGS_FIELD.set(e, obs);
        idx.onEntityAdded(e);

        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("old_a")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("old_b")));

        // Simulate Entity.load mutating tags while bulkDepth > 0 and removing the entity before endBulkLoad()
        obs.beginBulkLoad();
        try {
            obs.beginBulkLoad();
            try {
                obs.clear();
                obs.add("new_c");
                idx.onEntityRemoved(e);

                assertEquals(0, idx.trackedCount());
                assertEquals(0, idx.indexedTagCount(),
                        "Removing an entity mid-bulk-load must evict all snapshot tags from byTag");
                assertTrue(idx.entitiesByTag("old_a").isEmpty());
                assertTrue(idx.entitiesByTag("old_b").isEmpty());
                assertTrue(idx.entitiesByTag("new_c").isEmpty());
                assertNull(obs.attachedIndex());
            } finally {
                obs.endBulkLoad();
            }
        } finally {
            obs.endBulkLoad();
        }

        // Exiting bulk load after detachment must remain a clean no-op
        assertEquals(0, idx.trackedCount());
        assertEquals(0, idx.indexedTagCount());

        // Entity added while bulkDepth > 0 must capture its initial snapshot and reconcile on endBulkLoad()
        Entity e2 = stubEntity(markerType);
        ObservingTagSet obs2 = new ObservingTagSet(e2, Set.of("pre_tag"));
        ENTITY_TAGS_FIELD.set(e2, obs2);
        obs2.beginBulkLoad();
        try {
            idx.onEntityAdded(e2);
            obs2.clear();
            obs2.add("post_tag");
        } finally {
            obs2.endBulkLoad();
        }
        assertTrue(idx.entitiesByTag("pre_tag").isEmpty(),
                "Tags removed after onEntityAdded mid-bulk-load must be reconciled on endBulkLoad()");
        assertEquals(List.of(e2), new ArrayList<>(idx.entitiesByTag("post_tag")));
    }

    @Test
    void testTagBucketLazyOrderingSkipsTimSortWhenUnorderedRequested() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        EntityType<?> markerType = /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/;
        Entity oldEnt = stubEntity(markerType);
        Entity newEnt = stubEntity(markerType);
        ENTITY_TAGS_FIELD.set(oldEnt, new ObservingTagSet(oldEnt, Set.of()));
        ENTITY_TAGS_FIELD.set(newEnt, new ObservingTagSet(newEnt, Set.of("chest")));

        idx.onEntityAdded(oldEnt); // seq 0
        idx.onEntityAdded(newEnt); // seq 1

        // Dynamically tag the OLDER entity -> TagBucket becomes out-of-order [newEnt, oldEnt]
        oldEnt.entityTags().add("chest");

        // Unordered lookup (requireTrackingOrder=false) MUST NOT re-sort!
        Collection<Entity> raw = idx.smallestTagBucket(Set.of("chest"), false);
        assertNotNull(raw);
        assertEquals(List.of(newEnt, oldEnt), new ArrayList<>(raw),
                "Unordered lookup must skip TimSort and return raw insertion order");

        // Ordered lookup (requireTrackingOrder=true) restores exact Vanilla onTrackingStart order [oldEnt, newEnt]
        Collection<Entity> ordered = idx.smallestTagBucket(Set.of("chest"), true);
        assertNotNull(ordered);
        assertEquals(List.of(oldEnt, newEnt), new ArrayList<>(ordered),
                "Ordered lookup must lazily sort into exact trackingOrder");

        // Entity override traits
        assertFalse(ServerLevelEntityIndex.overridesGetTeam(net.minecraft.world.entity.Marker.class));
        assertTrue(ServerLevelEntityIndex.overridesGetTeam(net.minecraft.world.entity.TamableAnimal.class));
        assertFalse(ServerLevelEntityIndex.overridesNonPlayerScoreboardName(net.minecraft.world.entity.Marker.class));
        assertFalse(ServerLevelEntityIndex.overridesNonPlayerScoreboardName(net.minecraft.server.level.ServerPlayer.class));
    }

    @Test
    void testOrderNearestAndFurthestTieBreakingWithOutOfOrderTagBucket() throws Exception {
        TurboServerContext.resetActiveForTests();
        try {
            assertTrue(EntitySelector.ORDER_ARBITRARY != EntitySelectorParser.ORDER_RANDOM);
            assertTrue(EntitySelectorParser.ORDER_NEAREST != EntitySelectorParser.ORDER_RANDOM);
            assertTrue(EntitySelectorParser.ORDER_FURTHEST != EntitySelectorParser.ORDER_RANDOM);

            StubIndexedLevel level = (StubIndexedLevel) UNSAFE.allocateInstance(StubIndexedLevel.class);
            ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
            level.entityIndex = idx;

            EntityType<?> markerType = /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/;
            Entity e0 = stubEntity(markerType);
            Entity e1 = stubEntity(markerType);
            Entity e2 = stubEntity(markerType);
            Entity far = stubEntity(markerType);
            Entity near = stubEntity(markerType);

            ENTITY_TAGS_FIELD.set(e0, new ObservingTagSet(e0, Set.of()));
            ENTITY_TAGS_FIELD.set(e1, new ObservingTagSet(e1, Set.of()));
            ENTITY_TAGS_FIELD.set(e2, new ObservingTagSet(e2, Set.of("tie_near", "tie_far", "tie_aabb")));
            ENTITY_TAGS_FIELD.set(far, new ObservingTagSet(far, Set.of("tie_near", "tie_far", "tie_aabb")));
            ENTITY_TAGS_FIELD.set(near, new ObservingTagSet(near, Set.of("tie_near", "tie_far", "tie_aabb")));

            setPos(e0, 10.0, 64.0, 0.0);
            setPos(e1, 10.0, 64.0, 0.0);
            setPos(e2, 10.0, 64.0, 0.0);
            setPos(far, 50.0, 64.0, 0.0);
            setPos(near, 2.0, 64.0, 0.0);

            idx.onEntityAdded(e0);   // seq 0
            idx.onEntityAdded(e1);   // seq 1
            idx.onEntityAdded(e2);   // seq 2
            idx.onEntityAdded(far);  // seq 3
            idx.onEntityAdded(near); // seq 4

            // Dynamically tag older entities in reverse tracking order -> out-of-order TagBuckets [e2, far, near, e1, e0]
            for (String tag : List.of("tie_near", "tie_far", "tie_aabb")) {
                e1.entityTags().add(tag);
                e0.entityTags().add(tag);
            }

            // 1. ORDER_RANDOM skips TimSort (requireTrackingOrder == false)
            List<Entity> randomOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    randomOut, level, null, e -> true, EntityTypeTest.forClass(Entity.class),
                    null, "tie_near", null, Integer.MAX_VALUE,
                    EntitySelectorParser.ORDER_RANDOM != EntitySelectorParser.ORDER_RANDOM));
            assertEquals(List.of(e2, far, near, e1, e0), randomOut,
                    "ORDER_RANDOM must skip TagBucket TimSort and return raw order");

            // 2. ORDER_NEAREST (aabb == null) preserves exact Vanilla tracking-order tie-breaking [e0, e1, e2]
            List<Entity> nearestOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    nearestOut, level, null, e -> true, EntityTypeTest.forClass(Entity.class),
                    null, "tie_near", null, Integer.MAX_VALUE,
                    EntitySelectorParser.ORDER_NEAREST != EntitySelectorParser.ORDER_RANDOM));
            EntitySelectorParser.ORDER_NEAREST.accept(Vec3.ZERO, nearestOut);
            assertEquals(List.of(near, e0, e1, e2, far), nearestOut,
                    "ORDER_NEAREST must break equal-distance ties in exact Vanilla onTrackingStart order");

            // 3. ORDER_FURTHEST (aabb == null) preserves exact Vanilla tracking-order tie-breaking [e0, e1, e2]
            List<Entity> furthestOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    furthestOut, level, null, e -> true, EntityTypeTest.forClass(Entity.class),
                    null, "tie_far", null, Integer.MAX_VALUE,
                    EntitySelectorParser.ORDER_FURTHEST != EntitySelectorParser.ORDER_RANDOM));
            EntitySelectorParser.ORDER_FURTHEST.accept(Vec3.ZERO, furthestOut);
            assertEquals(List.of(far, e0, e1, e2, near), furthestOut,
                    "ORDER_FURTHEST must break equal-distance ties in exact Vanilla onTrackingStart order");

            // 4. ORDER_NEAREST (aabb != null) also preserves exact Vanilla tracking-order tie-breaking [e0, e1, e2]
            List<Entity> aabbOut = new ArrayList<>();
            assertTrue(EntitySelectorFastPath.tryAddEntities(
                    aabbOut, level, new AABB(-100, -100, -100, 100, 100, 100), e -> true,
                    EntityTypeTest.forClass(Entity.class), null, "tie_aabb", null, Integer.MAX_VALUE,
                    EntitySelectorParser.ORDER_NEAREST != EntitySelectorParser.ORDER_RANDOM));
            EntitySelectorParser.ORDER_NEAREST.accept(Vec3.ZERO, aabbOut);
            assertEquals(List.of(near, e0, e1, e2, far), aabbOut,
                    "ORDER_NEAREST with aabb must break equal-distance ties in exact Vanilla onTrackingStart order");
        } finally {
            TurboServerContext.resetActiveForTests();
        }
    }

    @SuppressWarnings("unused")
    private static final class MixinDollarCollisionFixture {
        public String getRealTeam() { return "real"; }
        public String mcfjit$getCachedTeam() { return "cached"; }
    }

    @Test
    void testResolveUniqueZeroArgMethodIgnoresMixinDollarMethods() {
        var resolved = ServerLevelEntityIndex.resolveUniqueZeroArgMethod(MixinDollarCollisionFixture.class, String.class);
        assertNotNull(resolved, "Mixin $-named zero-arg method MUST NOT break unique method resolution");
        assertEquals("getRealTeam", resolved);
    }

    @Test
    void testObservingTagSet512BitInlineAndOverflowParity() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        EntityType<?> markerType = /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/;

        Entity eInline = stubEntity(markerType);
        ObservingTagSet obsInline = new ObservingTagSet(eInline, Set.of());
        ENTITY_TAGS_FIELD.set(eInline, obsInline);
        idx.onEntityAdded(eInline);
        for (int i = 0; i < 256; i++) {
            assertTrue(eInline.entityTags().add("t_" + i));
        }
        assertTrue(obsInline.isFastBitsetReady(idx));
        assertFalse(obsInline.hasExtraTagBitsAllocated(),
                "Tags 0..255 MUST fit strictly in 4 inline longs with zero extraTagBits allocation");

        int id0 = idx.getTagId("t_0");
        int id70 = idx.getTagId("t_70");
        int id140 = idx.getTagId("t_140");
        int id250 = idx.getTagId("t_250");
        assertTrue(obsInline.matchesTagMasks(
                1L << id0, 1L << (id70 - 64), 1L << (id140 - 128), 1L << (id250 - 192),
                0L, 0L, 0L, 0L));
        assertFalse(obsInline.matchesExcludedTagMasks(0L, 0L, 0L, 1L << (id250 - 192)));

        assertTrue(eInline.entityTags().remove("t_250"));
        assertFalse(obsInline.hasTagBit(id250));
        assertTrue(obsInline.matchesExcludedTagMasks(0L, 0L, 0L, 1L << (id250 - 192)));

        Entity eHigh = stubEntity(markerType);
        ObservingTagSet obsHigh = new ObservingTagSet(eHigh, Set.of());
        ENTITY_TAGS_FIELD.set(eHigh, obsHigh);
        idx.onEntityAdded(eHigh);
        for (int i = 256; i < 600; i++) {
            assertTrue(eHigh.entityTags().add("t_" + i));
        }
        assertTrue(obsHigh.isFastBitsetReady(idx), "600 distinct tags MUST remain fast-bitset-ready");
        assertTrue(obsHigh.hasExtraTagBitsAllocated());
        assertFalse(obsInline.hasExtraTagBitsAllocated());

        int id300 = idx.getTagId("t_300");
        int id511 = idx.getTagId("t_511");
        int id599 = idx.getTagId("t_599");
        assertTrue(obsHigh.hasTagBit(id300));
        assertTrue(obsHigh.hasTagBit(id511));
        assertTrue(obsHigh.hasTagBit(id599));
        assertFalse(obsInline.hasTagBit(id599));

        assertTrue(eHigh.entityTags().remove("t_511"));
        assertFalse(obsHigh.hasTagBit(id511));

        obsHigh.beginBulkLoad();
        try {
            obsHigh.clear();
            obsHigh.add("t_0");
            obsHigh.add("t_599");
        } finally {
            obsHigh.endBulkLoad();
        }
        assertTrue(obsHigh.isFastBitsetReady(idx));
        assertTrue(obsHigh.hasTagBit(id0));
        assertTrue(obsHigh.hasTagBit(id599));
        assertFalse(obsHigh.hasTagBit(id300));

        eHigh.entityTags().clear();
        idx.onEntityRemoved(eHigh);
        assertFalse(obsHigh.isFastBitsetReady(idx));
    }

    @Test
    void testTagBucketArrayAndPrimitiveTrackingOrderSort() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        EntityType<?> markerType = /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/;
        List<Entity> all = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            Entity e = stubEntity(markerType);
            ObservingTagSet obs = new ObservingTagSet(e, Set.of());
            ENTITY_TAGS_FIELD.set(e, obs);
            idx.onEntityAdded(e);
            all.add(e);
        }
        for (int i = 44; i >= 0; i--) {
            all.get(i).entityTags().add("big_tag");
            if (i < 8) {
                all.get(i).entityTags().add("small_tag");
            }
        }

        assertEquals(45, idx.typeBucketSize(markerType));
        assertEquals(45, idx.tagBucketSize("big_tag"));
        assertEquals(8, idx.tagBucketSize("small_tag"));

        Entity[] unorderedBig = idx.tagBucketArray("big_tag", false);
        assertNotNull(unorderedBig);
        assertSame(all.get(44), unorderedBig[0]);

        Entity[] orderedSmall = idx.tagBucketArray("small_tag", true);
        assertNotNull(orderedSmall);
        assertEquals(all.subList(0, 8), List.of(orderedSmall));

        Entity[] orderedBig = idx.tagBucketArray("big_tag", true);
        assertNotNull(orderedBig);
        assertEquals(all, List.of(orderedBig));

        idx.onEntityRemoved(all.get(10));
        Entity[] orderedAfterRemove = idx.tagBucketArray("big_tag", true);
        assertNotNull(orderedAfterRemove);
        assertEquals(44, orderedAfterRemove.length);
        assertSame(all.get(9), orderedAfterRemove[9]);
        assertSame(all.get(11), orderedAfterRemove[10]);
    }

    private static final class StubIndexedLevel extends ServerLevel implements IndexedServerLevel {
        ServerLevelEntityIndex entityIndex;

        StubIndexedLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return null;
        }

        @Override
        public ServerLevelEntityIndex dpturbo$getEntityIndex() {
            return entityIndex;
        }
    }
}
