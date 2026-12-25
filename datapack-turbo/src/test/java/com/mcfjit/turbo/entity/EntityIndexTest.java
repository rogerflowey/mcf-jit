package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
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
 * Unit tests for {@link ServerLevelEntityIndex}, {@link ObservingTagSet},
 * {@link TurboServerContext} config isolation, and {@link PredicateFastPathSpi}.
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
        assertNull(idx.smallestCandidateBucket(EntityType.MARKER, Set.of("a")));

        Entity e1 = stubEntity(EntityType.MARKER, "aj.root", "shared");
        Entity e2 = stubEntity(EntityType.MARKER, "shared");
        Entity e3 = stubEntity(EntityType.ITEM_DISPLAY, "aj.bone", "shared");

        idx.onEntityAdded(e1);
        idx.onEntityAdded(e2);
        idx.onEntityAdded(e3);

        assertTrue(idx.isActive());
        assertEquals(3, idx.trackedCount());
        assertEquals(2, idx.indexedTypeCount());
        assertEquals(3, idx.indexedTagCount());

        // Exact insertion order preserved
        assertEquals(List.of(e1, e2, e3), new ArrayList<>(idx.entitiesByTag("shared")));
        assertEquals(List.of(e1, e2), new ArrayList<>(idx.entitiesByType(EntityType.MARKER)));
        assertEquals(List.of(e3), new ArrayList<>(idx.entitiesByType(EntityType.ITEM_DISPLAY)));

        // Duplicate add is idempotent
        idx.onEntityAdded(e1);
        assertEquals(3, idx.trackedCount());

        // Remove middle entity preserves order of remaining entities
        idx.onEntityRemoved(e2);
        assertEquals(2, idx.trackedCount());
        assertEquals(List.of(e1, e3), new ArrayList<>(idx.entitiesByTag("shared")));
        assertEquals(List.of(e1), new ArrayList<>(idx.entitiesByType(EntityType.MARKER)));

        // Removing last entity of a tag cleans up empty tag bucket
        idx.onEntityRemoved(e3);
        assertTrue(idx.entitiesByTag("aj.bone").isEmpty());
        assertTrue(idx.entitiesByType(EntityType.ITEM_DISPLAY).isEmpty());
        assertEquals(1, idx.indexedTypeCount());
        assertEquals(2, idx.indexedTagCount());
    }

    @Test
    void testTagAddRemoveAndNbtReloadReconciliation() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity e = stubEntity(EntityType.MARKER, "initial");
        idx.onEntityAdded(e);

        // Live addTag / removeTag
        e.getTags().add("dynamic");
        idx.onTagAdded(e, "dynamic");
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("dynamic")));

        e.getTags().remove("initial");
        idx.onTagRemoved(e, "initial");
        assertTrue(idx.entitiesByTag("initial").isEmpty());

        // Simulate Entity.load (e.g. /data merge entity ... {Tags:["reloaded_a","reloaded_b"]})
        Set<String> prevTags = new HashSet<>(e.getTags());
        e.getTags().clear();
        e.getTags().add("reloaded_a");
        e.getTags().add("reloaded_b");
        idx.onEntityTagsReloaded(e, prevTags);

        assertTrue(idx.entitiesByTag("dynamic").isEmpty(), "Stale tag must be evicted after NBT reload");
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("reloaded_a")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("reloaded_b")));

        // Simulate clearing all tags via NBT reload
        Set<String> prevTags2 = new HashSet<>(e.getTags());
        e.getTags().clear();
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
            Entity m = stubEntity(EntityType.MARKER, "common");
            markers.add(m);
            idx.onEntityAdded(m);
        }
        Entity special = stubEntity(EntityType.MARKER, "common", "rare");
        idx.onEntityAdded(special);
        Entity pig = stubEntity(EntityType.PIG, "common");
        idx.onEntityAdded(pig);

        // Smallest bucket among (MARKER:11, common:12, rare:1) must pick rare:1
        Collection<Entity> bucket = idx.smallestCandidateBucket(EntityType.MARKER, Set.of("common", "rare"));
        assertNotNull(bucket);
        assertEquals(1, bucket.size());
        assertTrue(bucket.contains(special));

        // Smallest bucket among (PIG:1, common:12) must pick PIG:1
        Collection<Entity> pigBucket = idx.smallestCandidateBucket(EntityType.PIG, Set.of("common"));
        assertNotNull(pigBucket);
        assertEquals(1, pigBucket.size());
        assertTrue(pigBucket.contains(pig));

        // Missing positive tag -> instant O(1) empty collection
        Collection<Entity> emptyByTag = idx.smallestCandidateBucket(EntityType.MARKER, Set.of("nonexistent"));
        assertNotNull(emptyByTag);
        assertTrue(emptyByTag.isEmpty());

        // Missing positive type -> instant O(1) empty collection
        Collection<Entity> emptyByType = idx.smallestCandidateBucket(EntityType.ZOMBIE, Set.of("common"));
        assertNotNull(emptyByType);
        assertTrue(emptyByType.isEmpty());

        // No constraints -> null (fallback to full scan)
        assertNull(idx.smallestCandidateBucket(null, null));
        assertNull(idx.smallestCandidateBucket(null, Set.of()));

        // Type-group counting & zero-alloc rawTypeBucket (for type=#tag selectors!)
        assertEquals(12, idx.countTypeGroupEntities(new EntityType<?>[]{
                EntityType.MARKER,
                EntityType.PIG
        }));
        assertEquals(0, idx.countTypeGroupEntities(new EntityType<?>[]{
                EntityType.ARROW,
                EntityType.SPECTRAL_ARROW
        }));
        assertNotNull(idx.rawTypeBucket(EntityType.PIG));
        assertEquals(1, idx.rawTypeBucket(EntityType.PIG).size());
        assertNull(idx.rawTypeBucket(EntityType.ZOMBIE));

        // Encapsulated negated-type scans without exposing internal Map storage
        List<Entity> nonMarkers = new ArrayList<>();
        assertTrue(idx.forEachEntityExcludingTypes(
                et -> et == EntityType.MARKER, true, e -> { nonMarkers.add(e); return true; }));
        assertEquals(List.of(pig), nonMarkers);
        // With 2 non-excluded types and requireSingleBucket=true -> returns false (fallback for arbitrary order)
        assertFalse(idx.forEachEntityExcludingTypes(
                et -> et == EntityType.ZOMBIE, true, e -> true));
        // With requireSingleBucket=false -> scans all non-excluded buckets
        List<Entity> allNonZombies = new ArrayList<>();
        assertTrue(idx.forEachEntityExcludingTypes(
                et -> et == EntityType.ZOMBIE, false, e -> { allNonZombies.add(e); return true; }));
        assertEquals(12, allNonZombies.size());
        // Count with early-exit cap
        assertEquals(1, idx.countEntitiesExcludingTypes(et -> et == EntityType.MARKER, e -> true, 10));
        assertEquals(3, idx.countEntitiesExcludingTypes(et -> et == EntityType.ZOMBIE, e -> true, 3));
        idx.onEntityRemoved(pig);
        assertEquals(0, idx.countEntitiesExcludingTypes(et -> et == EntityType.MARKER, e -> true, 10));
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
        Entity dragon = stubEntity(EntityType.ENDER_DRAGON);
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
        Entity e = stubEntity(EntityType.MARKER);
        ObservingTagSet obs = new ObservingTagSet(e, Set.of("t1", "t2", "t3", "t4", "t5"));
        ENTITY_TAGS_FIELD.set(e, obs);

        idx.onEntityAdded(e);
        assertEquals(5, idx.indexedTagCount());
        assertSame(idx, obs.attachedIndex());

        // Direct add & addAll
        assertTrue(e.getTags().add("t6"));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t6")));
        assertTrue(e.getTags().addAll(List.of("t7", "t8")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t7")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t8")));

        // Direct remove
        assertTrue(e.getTags().remove("t1"));
        assertTrue(idx.entitiesByTag("t1").isEmpty());

        // Direct removeAll
        assertTrue(e.getTags().removeAll(List.of("t2", "t3", "nonexistent")));
        assertTrue(idx.entitiesByTag("t2").isEmpty());
        assertTrue(idx.entitiesByTag("t3").isEmpty());

        // Direct removeIf
        assertTrue(e.getTags().removeIf(t -> t.equals("t4")));
        assertTrue(idx.entitiesByTag("t4").isEmpty());

        // Direct iterator().remove()
        Iterator<String> it = e.getTags().iterator();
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
        assertTrue(e.getTags().retainAll(Set.of("t6", "t7")));
        assertTrue(idx.entitiesByTag("t8").isEmpty());
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t6")));
        assertEquals(List.of(e), new ArrayList<>(idx.entitiesByTag("t7")));

        // Direct clear()
        e.getTags().clear();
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
        Entity e = stubEntity(EntityType.MARKER);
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
    @SuppressWarnings("deprecation")
    void testServerContextIsolationAndLegacyCompatFieldSync() {
        TurboServerContext ctxA = new TurboServerContext();
        TurboServerContext ctxB = new TurboServerContext();
        try {
            TurboServerContext.bindActive(ctxA);
            TurboConfig.setNbtFilterEnabled(false);
            assertFalse(TurboConfig.isNbtFilterEnabled());
            assertFalse(TurboConfig.nbtFilterEnabled);

            // World switch to ctxB MUST NOT leak ctxA's disabled flag!
            TurboServerContext.bindActive(ctxB);
            assertTrue(TurboConfig.isNbtFilterEnabled(), "New server context must start with default enabled flags");
            TurboConfig.syncFieldsFromActive();
            assertTrue(TurboConfig.nbtFilterEnabled);

            // Mutations via TurboConfig setters keep deprecated compat fields in sync without hot-path polling
            TurboConfig.setNbtFilterEnabled(false);
            assertFalse(TurboConfig.isNbtFilterEnabled());
            assertFalse(TurboConfig.nbtFilterEnabled);
            TurboConfig.setNbtFilterEnabled(true);
            assertTrue(TurboConfig.isNbtFilterEnabled());
            assertTrue(TurboConfig.nbtFilterEnabled);
        } finally {
            ctxA.close();
            ctxB.close();
            TurboServerContext.resetActiveForTests();
            TurboConfig.syncFieldsFromActive();
        }
    }

    @Test
    void testObservingTagSetExtendsHashSetDirectlyAndRawTypeBucketsCacheStaysFresh() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        assertNull(idx.rawTypeBuckets(), "Inactive index must return null rawTypeBuckets");

        Entity e1 = stubEntity(EntityType.ARMOR_STAND);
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
        assertSame(EntityType.ARMOR_STAND, snap1[0].type());
        assertEquals(1, snap1[0].entities().size());
        assertSame(snap1, idx.rawTypeBuckets(), "Repeated rawTypeBuckets() must return cached array");

        // Adding another entity of the same type reuses cached array without rebuilding
        Entity e2 = stubEntity(EntityType.ARMOR_STAND);
        ENTITY_TAGS_FIELD.set(e2, new ObservingTagSet(e2, Set.of()));
        idx.onEntityAdded(e2);
        assertSame(snap1, idx.rawTypeBuckets());
        assertEquals(2, snap1[0].entities().size());

        // Adding a new EntityType invalidates & rebuilds snapshot
        Entity e3 = stubEntity(EntityType.ZOMBIE);
        ENTITY_TAGS_FIELD.set(e3, new ObservingTagSet(e3, Set.of()));
        idx.onEntityAdded(e3);
        EntityIndexAccess.TypeBucket[] snap2 = idx.rawTypeBuckets();
        assertNotNull(snap2);
        assertEquals(2, snap2.length);

        // Removing the sole entity of ZOMBIE invalidates & shrinks snapshot back to 1
        idx.onEntityRemoved(e3);
        EntityIndexAccess.TypeBucket[] snap3 = idx.rawTypeBuckets();
        assertNotNull(snap3);
        assertEquals(1, snap3.length);
        assertSame(EntityType.ARMOR_STAND, snap3[0].type());

        idx.clear();
        assertNull(idx.rawTypeBuckets());
    }

    @Test
    void testTagBucketLazyOrderingSkipsTimSortWhenUnorderedRequested() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity oldEnt = stubEntity(EntityType.MARKER);
        Entity newEnt = stubEntity(EntityType.MARKER);
        ENTITY_TAGS_FIELD.set(oldEnt, new ObservingTagSet(oldEnt, Set.of()));
        ENTITY_TAGS_FIELD.set(newEnt, new ObservingTagSet(newEnt, Set.of("chest")));

        idx.onEntityAdded(oldEnt); // seq 0
        idx.onEntityAdded(newEnt); // seq 1

        // Dynamically tag the OLDER entity -> TagBucket becomes out-of-order [newEnt, oldEnt]
        oldEnt.getTags().add("chest");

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
    void testObservingTagSetRemovedMidBulkLoadCleansUpSnapshotTags() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        Entity e = stubEntity(EntityType.MARKER);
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

        // Entity added while bulkDepth > 0 must capture its initial snapshot in attachIndex() and reconcile on endBulkLoad()
        Entity e2 = stubEntity(EntityType.MARKER);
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
    void testOrderNearestAndFurthestTieBreakingWithOutOfOrderTagBucket() throws Exception {
        TurboServerContext.resetActiveForTests();
        try {
            assertTrue(EntitySelector.ORDER_ARBITRARY != EntitySelectorParser.ORDER_RANDOM);
            assertTrue(EntitySelectorParser.ORDER_NEAREST != EntitySelectorParser.ORDER_RANDOM);
            assertTrue(EntitySelectorParser.ORDER_FURTHEST != EntitySelectorParser.ORDER_RANDOM);

            StubIndexedLevel level = (StubIndexedLevel) UNSAFE.allocateInstance(StubIndexedLevel.class);
            ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
            level.entityIndex = idx;

            Entity e0 = stubEntity(EntityType.MARKER);
            Entity e1 = stubEntity(EntityType.MARKER);
            Entity e2 = stubEntity(EntityType.MARKER);
            Entity far = stubEntity(EntityType.MARKER);
            Entity near = stubEntity(EntityType.MARKER);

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
                e1.getTags().add(tag);
                e0.getTags().add(tag);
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
            TurboConfig.syncFieldsFromActive();
        }
    }

    @Test
    void testTurboServerAccessNpeGuardsAndUnmixedServerIsolation() throws Exception {
        DedicatedServer srv1 = (DedicatedServer) UNSAFE.allocateInstance(DedicatedServer.class);
        DedicatedServer srv2 = (DedicatedServer) UNSAFE.allocateInstance(DedicatedServer.class);

        TurboServerContext ctx1 = TurboServerAccess.get(srv1);
        TurboServerContext ctx2 = TurboServerAccess.get(srv2);
        assertNotNull(ctx1);
        assertNotNull(ctx2);
        assertNotSame(ctx1, ctx2, "Distinct unmixed MinecraftServer instances must get isolated contexts");
        assertSame(ctx1, TurboServerAccess.get(srv1));

        ctx1.config().setEntityIndexEnabled(false);
        assertFalse(TurboConfig.isEntityIndexEnabled(srv1));
        assertTrue(TurboConfig.isEntityIndexEnabled(srv2));

        assertNull(TurboServerAccess.get(null));
        assertNull(TurboServerAccess.serverOf((ServerLevel) null));
        assertNull(TurboServerAccess.serverOf((Entity) null));
        Entity uninitializedEntity = (Entity) UNSAFE.allocateInstance(net.minecraft.world.entity.Marker.class);
        assertNull(TurboServerAccess.serverOf(uninitializedEntity));
        ServerLevel uninitializedLevel = (ServerLevel) UNSAFE.allocateInstance(ServerLevel.class);
        assertNull(TurboServerAccess.serverOf(uninitializedLevel));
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

        // Populate 256 inline tags (IDs 0..255) on eInline: must NOT allocate extraTagBits!
        Entity eInline = stubEntity(EntityType.MARKER);
        ObservingTagSet obsInline = new ObservingTagSet(eInline, Set.of());
        ENTITY_TAGS_FIELD.set(eInline, obsInline);
        idx.onEntityAdded(eInline);
        for (int i = 0; i < 256; i++) {
            assertTrue(eInline.getTags().add("t_" + i));
        }
        assertTrue(obsInline.isFastBitsetReady(idx));
        assertFalse(obsInline.hasExtraTagBitsAllocated(),
                "Tags 0..255 MUST fit strictly in 4 inline longs with zero extraTagBits allocation");

        // Verify all 4 inline 64-bit words via matchesTagMasks and matchesExcludedTagMasks
        int id0 = idx.getTagId("t_0");
        int id70 = idx.getTagId("t_70");
        int id140 = idx.getTagId("t_140");
        int id250 = idx.getTagId("t_250");
        assertTrue(id0 >= 0 && id0 < 64);
        assertTrue(id70 >= 64 && id70 < 128);
        assertTrue(id140 >= 128 && id140 < 192);
        assertTrue(id250 >= 192 && id250 < 256);

        assertTrue(obsInline.matchesTagMasks(
                1L << id0, 1L << (id70 - 64), 1L << (id140 - 128), 1L << (id250 - 192),
                0L, 0L, 0L, 0L));
        assertFalse(obsInline.matchesExcludedTagMasks(0L, 0L, 0L, 1L << (id250 - 192)));

        // Remove word-3 tag and verify mask updates accurately
        assertTrue(eInline.getTags().remove("t_250"));
        assertFalse(obsInline.hasTagBit(id250));
        assertTrue(obsInline.matchesExcludedTagMasks(0L, 0L, 0L, 1L << (id250 - 192)));
        assertFalse(obsInline.matchesTagMasks(0L, 0L, 0L, 1L << (id250 - 192), 0L, 0L, 0L, 0L));

        // Now add tags 256..599 (344 overflow tags, 600 total!) on a second entity
        Entity eHigh = stubEntity(EntityType.MARKER);
        ObservingTagSet obsHigh = new ObservingTagSet(eHigh, Set.of());
        ENTITY_TAGS_FIELD.set(eHigh, obsHigh);
        idx.onEntityAdded(eHigh);
        for (int i = 256; i < 600; i++) {
            assertTrue(eHigh.getTags().add("t_" + i));
        }
        assertTrue(obsHigh.isFastBitsetReady(idx), "600 distinct tags MUST remain fast-bitset-ready (no HashSet fallback!)");
        assertTrue(obsHigh.hasExtraTagBitsAllocated());
        assertFalse(obsInline.hasExtraTagBitsAllocated(), "Entity without >=256 tags must keep extraTagBits null");

        int id300 = idx.getTagId("t_300");
        int id511 = idx.getTagId("t_511");
        int id599 = idx.getTagId("t_599");
        assertTrue(id300 >= 256 && id511 >= 256 && id599 >= 256);
        assertTrue(obsHigh.hasTagBit(id300));
        assertTrue(obsHigh.hasTagBit(id511));
        assertTrue(obsHigh.hasTagBit(id599));
        assertFalse(obsInline.hasTagBit(id599));

        // Remove and bulk-reload high-ID tags
        assertTrue(eHigh.getTags().remove("t_511"));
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

        // Clear all and detach
        eHigh.getTags().clear();
        assertFalse(obsHigh.hasTagBit(id0));
        assertFalse(obsHigh.hasTagBit(id599));
        idx.onEntityRemoved(eHigh);
        assertFalse(obsHigh.isFastBitsetReady(idx));
    }

    @Test
    void testTagBucketArrayAndPrimitiveTrackingOrderSort() throws Exception {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        List<Entity> all = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            Entity e = stubEntity(EntityType.MARKER);
            ObservingTagSet obs = new ObservingTagSet(e, Set.of());
            ENTITY_TAGS_FIELD.set(e, obs);
            idx.onEntityAdded(e); // trackingOrder = 0..44
            all.add(e);
        }

        // Tag in reverse tracking order -> forces sorting for both <=32 (small_tag: 8) and >32 (big_tag: 45)
        for (int i = 44; i >= 0; i--) {
            all.get(i).getTags().add("big_tag");
            if (i < 8) {
                all.get(i).getTags().add("small_tag");
            }
        }

        assertEquals(45, idx.typeBucketSize(EntityType.MARKER));
        assertEquals(45, idx.tagBucketSize("big_tag"));
        assertEquals(8, idx.tagBucketSize("small_tag"));
        assertEquals(0, idx.tagBucketSize("missing_tag"));

        Entity[] typeArr = idx.rawTypeBucketArray(EntityType.MARKER);
        assertNotNull(typeArr);
        assertEquals(all, List.of(typeArr));

        // Unordered array skips sorting; ordered array returns exact ascending trackingOrder
        Entity[] unorderedBig = idx.tagBucketArray("big_tag", false);
        assertNotNull(unorderedBig);
        assertSame(all.get(44), unorderedBig[0], "Unordered array must skip tracking-order sort");

        Entity[] orderedSmall = idx.tagBucketArray("small_tag", true);
        assertNotNull(orderedSmall);
        assertEquals(all.subList(0, 8), List.of(orderedSmall), "Insertion-sort path (<=32) must match trackingOrder");

        Entity[] orderedBig = idx.tagBucketArray("big_tag", true);
        assertNotNull(orderedBig);
        assertEquals(all, List.of(orderedBig), "Merge-sort path (>32) must match trackingOrder");

        // Cache invalidates cleanly on entity removal and tag removal
        idx.onEntityRemoved(all.get(10));
        assertEquals(44, idx.typeBucketSize(EntityType.MARKER));
        assertEquals(44, idx.tagBucketSize("big_tag"));
        Entity[] orderedAfterRemove = idx.tagBucketArray("big_tag", true);
        assertNotNull(orderedAfterRemove);
        assertEquals(44, orderedAfterRemove.length);
        assertFalse(List.of(orderedAfterRemove).contains(all.get(10)));
        assertSame(all.get(9), orderedAfterRemove[9]);
        assertSame(all.get(11), orderedAfterRemove[10]);
    }

    private static final class StubIndexedLevel extends ServerLevel implements IndexedServerLevel {
        ServerLevelEntityIndex entityIndex;

        StubIndexedLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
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
