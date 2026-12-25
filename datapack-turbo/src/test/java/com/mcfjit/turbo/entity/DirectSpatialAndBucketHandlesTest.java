package com.mcfjit.turbo.entity;

import com.mcfjit.turbo.api.DirectSpatialEntityAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Mixin;
import sun.misc.Unsafe;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Track C Parts 2 &amp; 3 in {@code :datapack-turbo}:
 * <ul>
 *   <li>Direct {@link EntitySectionStorage} spatial accessor &amp; Moonrise-safe guards</li>
 *   <li>{@link ServerLevelEntityIndex.TypeEntry} and {@link ServerLevelEntityIndex.TagBucket} live handles,
 *       detach lifecycle, and {@link ServerLevelEntityIndex#bucketInsertEpoch()}</li>
 *   <li>Presence &amp; registration of all 4 new {@code Accessor*} mixins</li>
 * </ul>
 */
class DirectSpatialAndBucketHandlesTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 70_000;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> owner, String name, Object value) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static Entity stubMarker(double x, double y, double z, String... tags) {
        Entity e = alloc(Marker.class);
        int id = nextEntityId++;
        UUID uuid = new UUID(9L, id);
        setField(e, Entity.class, "id", id);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "tags", new HashSet<>(List.of(tags)));
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "bb", new AABB(x, y, z, x, y, z));
        return e;
    }

    private static final class SpatialTestLevel extends ServerLevel implements IndexedServerLevel {
        ServerLevelEntityIndex index = new ServerLevelEntityIndex();
        PersistentEntitySectionManager<Entity> entityMgr;
        LevelEntityGetter<Entity> entityGetter;

        SpatialTestLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return index; }
        @Override public PersistentEntitySectionManager<Entity> dpturbo$getEntityManager() { return entityMgr; }
        @Override public LevelEntityGetter<Entity> dpturbo$getLevelEntityGetter() { return entityGetter; }
    }

    @Test
    void directSpatialAccessExposesVanillaSectionsAndRejectsMoonriseOrNullManager() {
        EntitySectionStorage<Entity> storage = new EntitySectionStorage<>(Entity.class, chunkKey -> Visibility.TICKING);
        EntityLookup<Entity> visible = new EntityLookup<>();
        LevelEntityGetter<Entity> vanillaGetter = new LevelEntityGetterAdapter<>(visible, storage);

        @SuppressWarnings("unchecked")
        PersistentEntitySectionManager<Entity> mgr = alloc(PersistentEntitySectionManager.class);
        setField(mgr, PersistentEntitySectionManager.class, "visibleEntityStorage", visible);
        setField(mgr, PersistentEntitySectionManager.class, "sectionStorage", storage);
        setField(mgr, PersistentEntitySectionManager.class, "entityGetter", vanillaGetter);

        Entity m1 = stubMarker(4, 64, 4, "chest");
        Entity m2 = stubMarker(-20, -10, -20, "chest");
        Entity hidden = stubMarker(4, 64, 4, "hidden");
        EntitySection<Entity> secPos = storage.getOrCreateSection(SectionPos.asLong(0, 4, 0));
        secPos.add(m1);
        EntitySection<Entity> secNeg = storage.getOrCreateSection(SectionPos.asLong(-2, -1, -2));
        secNeg.add(m2);
        EntitySection<Entity> secHidden = storage.getOrCreateSection(SectionPos.asLong(1, 4, 0));
        secHidden.updateChunkStatus(Visibility.HIDDEN);
        secHidden.add(hidden);

        SpatialTestLevel level = alloc(SpatialTestLevel.class);
        level.entityMgr = mgr;
        level.entityGetter = vanillaGetter;

        // 1. Standard Vanilla wiring -> direct section map & RandomAccess section instances available
        assertTrue(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
        Long2ObjectMap<EntitySection<Entity>> map = DirectSpatialEntityAccess.getDirectSections(level);
        assertNotNull(map);
        assertSame(secPos, map.get(SectionPos.asLong(0, 4, 0)));
        assertSame(secNeg, map.get(SectionPos.asLong(-2, -1, -2)));
        assertFalse(secHidden.getStatus().isAccessible());

        List<Entity> instances = DirectSpatialEntityAccess.getSectionInstances(secPos);
        assertNotNull(instances);
        assertInstanceOf(RandomAccess.class, instances);
        assertEquals(List.of(m1), instances);

        // 2. Moonrise-style replaced LevelEntityGetter -> MUST reject direct access safely!
        LevelEntityGetter<Entity> replacedGetter = new LevelEntityGetterAdapter<>(new EntityLookup<>(), storage);
        level.entityGetter = replacedGetter;
        assertFalse(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
        assertNull(DirectSpatialEntityAccess.getDirectSections(level));

        // 3. Null entityManager (Moonrise / custom ServerLevel) -> MUST reject safely!
        level.entityMgr = null;
        level.entityGetter = vanillaGetter;
        assertFalse(DirectSpatialEntityAccess.isDirectAccessAvailable(level));
        assertNull(DirectSpatialEntityAccess.getDirectSections(level));
    }

    @Test
    void bucketHandlesTrackDetachmentAndInsertEpochPrecisely() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        assertNull(idx.getTypeEntryHandle(EntityType.MARKER));
        assertNull(idx.getTagBucketHandle("ChestMarker"));
        int ep0 = idx.bucketInsertEpoch();

        // 0 -> 1 transitions bump bucketInsertEpoch
        Entity e1 = stubMarker(0, 64, 0, "ChestMarker");
        idx.onEntityAdded(e1);
        int ep1 = idx.bucketInsertEpoch();
        assertTrue(ep1 > ep0, "0->1 TypeEntry & TagBucket creation must bump bucketInsertEpoch");

        ServerLevelEntityIndex.TypeEntry te = idx.getTypeEntryHandle(EntityType.MARKER);
        ServerLevelEntityIndex.TagBucket tb = idx.getTagBucketHandle("ChestMarker");
        assertNotNull(te);
        assertNotNull(tb);
        assertFalse(te.isDetached());
        assertFalse(tb.isDetached());
        assertEquals(1, te.size());
        assertEquals(1, tb.size());

        // 1 -> 2 transition into EXISTING buckets MUST NOT bump bucketInsertEpoch or detach handles
        Entity e2 = stubMarker(5, 64, 0, "ChestMarker");
        idx.onEntityAdded(e2);
        assertEquals(ep1, idx.bucketInsertEpoch(), "1->2 addition into existing buckets must not bump bucketInsertEpoch");
        assertFalse(te.isDetached());
        assertFalse(tb.isDetached());
        assertEquals(2, te.size());
        assertEquals(2, tb.size());
        assertArrayEquals(new Entity[]{e1, e2}, te.array());
        assertArrayEquals(new Entity[]{e1, e2}, tb.orderedEntitiesArray(idx));

        // Removing 1 of 2 keeps handles live; removing 2nd detaches BOTH handles!
        idx.onEntityRemoved(e1);
        assertFalse(te.isDetached());
        assertFalse(tb.isDetached());
        assertEquals(1, tb.size());

        idx.onEntityRemoved(e2);
        assertTrue(te.isDetached(), "Empty TypeEntry must detach");
        assertTrue(tb.isDetached(), "Empty TagBucket must detach");
        assertNull(idx.getTypeEntryHandle(EntityType.MARKER));
        assertNull(idx.getTagBucketHandle("ChestMarker"));

        // Re-adding creates fresh non-detached handles & bumps bucketInsertEpoch
        Entity e3 = stubMarker(10, 64, 0, "ChestMarker");
        idx.onEntityAdded(e3);
        assertTrue(idx.bucketInsertEpoch() > ep1);
        ServerLevelEntityIndex.TypeEntry te2 = idx.getTypeEntryHandle(EntityType.MARKER);
        ServerLevelEntityIndex.TagBucket tb2 = idx.getTagBucketHandle("ChestMarker");
        assertNotNull(te2);
        assertNotNull(tb2);
        assertNotSame(te, te2);
        assertNotSame(tb, tb2);
        assertFalse(te2.isDetached());
        assertFalse(tb2.isDetached());

        // clear() detaches all live handles & bumps bucketInsertEpoch
        int epBeforeClear = idx.bucketInsertEpoch();
        idx.clear();
        assertTrue(te2.isDetached(), "clear() must detach live TypeEntry handles");
        assertTrue(tb2.isDetached(), "clear() must detach live TagBucket handles");
        assertTrue(idx.bucketInsertEpoch() > epBeforeClear, "clear() must bump bucketInsertEpoch");
    }

    @Test
    void allFourDirectSpatialAccessorMixinsExistAndAreRegistered() throws Exception {
        String[] names = {
                "AccessorPersistentEntitySectionManager",
                "AccessorEntitySectionStorage",
                "AccessorEntitySection",
                "AccessorClassInstanceMultiMap"
        };
        String json;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("datapack_turbo.mixins.json")) {
            assertNotNull(in, "datapack_turbo.mixins.json must be on classpath");
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String name : names) {
            assertTrue(json.contains("\"" + name + "\""), name + " must be registered in datapack_turbo.mixins.json");
            Class<?> cls = Class.forName("com.mcfjit.turbo.mixin." + name);
            assertTrue(cls.isInterface(), name + " accessor mixin must be an interface");
            try (InputStream cf = cls.getResourceAsStream(name + ".class")) {
                assertNotNull(cf);
                String raw = new String(cf.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertTrue(raw.contains("Lorg/spongepowered/asm/mixin/Mixin;"), name + " bytecode must carry @Mixin");
                assertTrue(raw.contains("Lorg/spongepowered/asm/mixin/gen/Accessor;"), name + " bytecode must carry @Accessor");
            }
        }
    }
}
