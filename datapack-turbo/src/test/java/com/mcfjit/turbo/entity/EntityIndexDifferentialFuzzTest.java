package com.mcfjit.turbo.entity;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stateful differential fuzzer for {@link ServerLevelEntityIndex} across MC 1.21.1–1.21.11.
 * <p>
 * Executes 1,500 randomized entity lifecycle &amp; tag mutations (spawns, duplicate adds, tag
 * adds/removes, bulk NBT tag reloads, mid-stream removals, re-adds) and verifies exact set AND
 * {@code trackingOrder} parity against an oracle {@link LinkedHashSet} ground truth on EVERY
 * type, tag, and multi-tag {@code smallestCandidateBucket} query!
 */
class EntityIndexDifferentialFuzzTest {

    private static Unsafe UNSAFE;
    private static Field ENTITY_TYPE_FIELD;
    private static Field ENTITY_TAGS_FIELD;
    private static Field ENTITY_ID_FIELD;
    private static Field ENTITY_POSITION_FIELD;
    private static int nextEntityId = 10_000;

    private static EntityType<?>[] TYPES;
    private static final String[] TAG_POOL = {
            "t_a", "t_b", "t_c", "t_d", "t_e", "t_rare", "t_common", "t_boss"
    };

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TYPES = new EntityType<?>[]{
                EntityType.MARKER, EntityType.ARMOR_STAND, EntityType.ITEM_DISPLAY,
                EntityType.PIG, EntityType.VILLAGER, EntityType.ZOMBIE
        };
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

    private static Entity stubEntity(EntityType<?> type, Collection<String> initialTags) {
        try {
            Entity e = (Entity) UNSAFE.allocateInstance(net.minecraft.world.entity.Marker.class);
            ENTITY_ID_FIELD.setInt(e, nextEntityId++);
            ENTITY_TYPE_FIELD.set(e, type);
            ENTITY_TAGS_FIELD.set(e, new HashSet<>(initialTags));
            ENTITY_POSITION_FIELD.set(e, Vec3.ZERO);
            return e;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @Test
    void randomizedLifecycleAndTagMutationFuzz1500StepsMatchesGroundTruthAndTrackingOrder() {
        Random rng = new Random(0xE171_1210_1500L);
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        LinkedHashSet<Entity> liveOracle = new LinkedHashSet<>();
        List<Entity> pool = new ArrayList<>();

        for (int step = 0; step < 1500; step++) {
            int action = rng.nextInt(100);
            if (liveOracle.size() < 5 || (action < 28 && liveOracle.size() < 80)) {
                // Spawn new entity (or occasionally re-add a previously removed entity)
                Entity e;
                if (!pool.isEmpty() && rng.nextInt(5) == 0) {
                    e = pool.remove(rng.nextInt(pool.size()));
                } else {
                    EntityType<?> t = TYPES[rng.nextInt(TYPES.length)];
                    Set<String> initTags = new HashSet<>();
                    int tc = rng.nextInt(4);
                    for (int i = 0; i < tc; i++) initTags.add(TAG_POOL[rng.nextInt(TAG_POOL.length)]);
                    e = stubEntity(t, initTags);
                }
                idx.onEntityAdded(e);
                liveOracle.add(e);
            } else if (action < 44 && !liveOracle.isEmpty()) {
                // Remove entity
                Entity e = pick(liveOracle, rng);
                idx.onEntityRemoved(e);
                liveOracle.remove(e);
                if (pool.size() < 20) pool.add(e);
            } else if (action < 68 && !liveOracle.isEmpty()) {
                // Add tag (either via index hook or duplicate add)
                Entity e = pick(liveOracle, rng);
                String tag = TAG_POOL[rng.nextInt(TAG_POOL.length)];
                if (e.getTags().add(tag)) {
                    idx.onTagAdded(e, tag);
                } else {
                    // Duplicate onTagAdded must be idempotent and preserve trackingOrder!
                    idx.onTagAdded(e, tag);
                }
            } else if (action < 88 && !liveOracle.isEmpty()) {
                // Remove tag
                Entity e = pick(liveOracle, rng);
                String tag = TAG_POOL[rng.nextInt(TAG_POOL.length)];
                if (e.getTags().remove(tag)) {
                    idx.onTagRemoved(e, tag);
                } else {
                    idx.onTagRemoved(e, tag);
                }
            } else if (!liveOracle.isEmpty()) {
                // Bulk NBT tag reload reconciliation
                Entity e = pick(liveOracle, rng);
                List<String> prev = new ArrayList<>(e.getTags());
                e.getTags().clear();
                int tc = rng.nextInt(4);
                for (int i = 0; i < tc; i++) e.getTags().add(TAG_POOL[rng.nextInt(TAG_POOL.length)]);
                idx.onEntityTagsReloaded(e, prev);
            }

            // Every 5 steps, assert full structural + trackingOrder parity across ALL types, tags, and combinations
            if (step % 5 == 0) {
                assertEquals(liveOracle.size(), idx.trackedCount(), "trackedCount mismatch at step " + step);

                // Verify trackingOrder is strictly increasing in liveOracle insertion order
                long prevOrder = -1L;
                for (Entity e : liveOracle) {
                    assertTrue(idx.isTracked(e), "Missing tracked entity at step " + step);
                    long ord = idx.trackingOrder(e);
                    assertTrue(ord > prevOrder,
                            "trackingOrder violated at step " + step + ": prev=" + prevOrder + " cur=" + ord);
                    prevOrder = ord;
                }

                // Verify every EntityType bucket matches linear scan in exact tracking order
                for (EntityType<?> t : TYPES) {
                    List<Entity> expected = new ArrayList<>();
                    for (Entity e : liveOracle) if (e.getType() == t) expected.add(e);
                    List<Entity> actual = new ArrayList<>(idx.entitiesByType(t));
                    assertEquals(expected, actual, "entitiesByType(" + t + ") mismatch at step " + step);
                }

                // Verify every tag bucket matches linear scan in exact tracking order
                for (String tag : TAG_POOL) {
                    List<Entity> expected = new ArrayList<>();
                    for (Entity e : liveOracle) if (e.getTags().contains(tag)) expected.add(e);
                    List<Entity> actual = new ArrayList<>(idx.entitiesByTag(tag));
                    assertEquals(expected, actual, "entitiesByTag(" + tag + ") mismatch at step " + step);
                }

                // Verify random multi-tag + type smallestCandidateBucket returns a valid superset in tracking order
                EntityType<?> qType = rng.nextBoolean() ? TYPES[rng.nextInt(TYPES.length)] : null;
                Set<String> qTags = new LinkedHashSet<>();
                int qTagCount = rng.nextInt(3);
                for (int i = 0; i < qTagCount; i++) qTags.add(TAG_POOL[rng.nextInt(TAG_POOL.length)]);
                if (qType != null || !qTags.isEmpty()) {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(qType, qTags);
                    assertNotNull(bucket, "smallestCandidateBucket returned null when index active at step " + step);
                    List<Entity> expectedFiltered = new ArrayList<>();
                    for (Entity e : liveOracle) {
                        if (qType != null && e.getType() != qType) continue;
                        if (!e.getTags().containsAll(qTags)) continue;
                        expectedFiltered.add(e);
                    }
                    List<Entity> actualFiltered = new ArrayList<>();
                    long lastOrd = -1L;
                    for (Entity e : bucket) {
                        long o = idx.trackingOrder(e);
                        assertTrue(o > lastOrd, "Candidate bucket out of trackingOrder at step " + step);
                        lastOrd = o;
                        if (qType != null && e.getType() != qType) continue;
                        if (!e.getTags().containsAll(qTags)) continue;
                        actualFiltered.add(e);
                    }
                    assertEquals(expectedFiltered, actualFiltered,
                            "smallestCandidateBucket filtered result mismatch at step " + step
                                    + " qType=" + qType + " qTags=" + qTags);
                }
            }
        }

        // Drain all remaining entities and verify zero leaked buckets
        for (Entity e : new ArrayList<>(liveOracle)) {
            idx.onEntityRemoved(e);
        }
        assertEquals(0, idx.trackedCount());
        assertEquals(0, idx.indexedTypeCount());
        assertEquals(0, idx.indexedTagCount());
    }

    private static Entity pick(LinkedHashSet<Entity> set, Random rng) {
        int target = rng.nextInt(set.size());
        int i = 0;
        for (Entity e : set) {
            if (i++ == target) return e;
        }
        throw new AssertionError();
    }
}
