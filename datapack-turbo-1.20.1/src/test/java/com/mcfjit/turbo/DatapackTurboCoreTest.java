package com.mcfjit.turbo;

import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DatapackTurboCoreTest {

    @Test
    void emptyIndexIsInactiveAndSafe() {
        ServerLevelEntityIndex idx = new ServerLevelEntityIndex();
        assertFalse(idx.isActive());
        assertEquals(0, idx.totalTrackedEntities());
        assertEquals(0, idx.distinctTagCount());
        assertEquals(0, idx.distinctTypeCount());
        assertNull(idx.smallestCandidateBucket(null, "foo"));
        assertNull(idx.smallestCandidateBucket(null, Set.of("foo", "bar")));
        assertNull(idx.smallestTagBucket(Set.of("foo")));
        assertNull(idx.rawTypeBucket(null));
        assertEquals(0, idx.countTypeGroupEntities(new net.minecraft.world.entity.EntityType<?>[0]));
        assertFalse(idx.hasEnderDragons());
    }

    @Test
    void configTogglesRespectMasterFlag() {
        try {
            TurboConfig.setMasterEnabled(true);
            TurboConfig.setEntityIndexEnabled(true);
            TurboConfig.setAdvancementIndexEnabled(true);
            TurboConfig.setNbtFilterEnabled(true);
            assertTrue(TurboConfig.isEntityIndexEnabled());
            assertTrue(TurboConfig.isAdvancementIndexEnabled());
            assertTrue(TurboConfig.isNbtFilterEnabled());

            TurboConfig.setMasterEnabled(false);
            assertFalse(TurboConfig.isEntityIndexEnabled());
            assertFalse(TurboConfig.isAdvancementIndexEnabled());
            assertFalse(TurboConfig.isNbtFilterEnabled());

            TurboConfig.setMasterEnabled(true);
            TurboConfig.setNbtFilterEnabled(false);
            assertTrue(TurboConfig.isEntityIndexEnabled());
            assertFalse(TurboConfig.isNbtFilterEnabled());
        } finally {
            TurboConfig.setMasterEnabled(true);
            TurboConfig.setEntityIndexEnabled(true);
            TurboConfig.setAdvancementIndexEnabled(true);
            TurboConfig.setNbtFilterEnabled(true);
        }
    }

    @Test
    void predicateFastPathSpiRegistersAndInvokes() {
        PredicateFastPathSpi.Provider prev = PredicateFastPathSpi.getProvider();
        try {
            PredicateFastPathSpi.register(null);
            assertNull(PredicateFastPathSpi.tryEvalReference(new ResourceLocation("test", "pred"), null));

            PredicateFastPathSpi.register((id, ctx) -> "yes".equals(id.getPath()) ? Boolean.TRUE : null);
            assertEquals(Boolean.TRUE, PredicateFastPathSpi.tryEvalReference(new ResourceLocation("test", "yes"), null));
            assertNull(PredicateFastPathSpi.tryEvalReference(new ResourceLocation("test", "other"), null));
        } finally {
            PredicateFastPathSpi.register(prev);
        }
    }

    @Test
    void statsResetClearsAllCounters() {
        TurboStats.recordEntityIndexHit(3, 100);
        TurboStats.recordAdvDispatch(50, 2, 1);
        TurboStats.recordNbtFilteredRead();
        TurboStats.recordNbtFilteredPredicate();
        assertTrue(TurboStats.entityIndexHits() > 0);
        assertTrue(TurboStats.entityEntitiesAvoided() >= 97);
        assertTrue(TurboStats.advDispatches() > 0);
        assertTrue(TurboStats.nbtFilteredReads() > 0);

        TurboStats.reset();
        assertEquals(0, TurboStats.entityIndexHits());
        assertEquals(0, TurboStats.entityEntitiesAvoided());
        assertEquals(0, TurboStats.advDispatches());
        assertEquals(0, TurboStats.nbtFilteredReads());
        assertEquals(0, TurboStats.nbtFilteredPredicates());
    }
}
