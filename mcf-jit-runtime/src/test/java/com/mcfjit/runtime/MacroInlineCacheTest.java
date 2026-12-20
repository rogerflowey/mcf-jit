package com.mcfjit.runtime;

import com.mcfjit.ir.model.MacroTemplateSlot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MacroInlineCacheTest {

    @Test
    void immutableKeyClassification() {
        assertTrue(MacroInlineCache.isImmutableMacroCacheKey("abc"));
        assertTrue(MacroInlineCache.isImmutableMacroCacheKey(42));
        assertTrue(MacroInlineCache.isImmutableMacroCacheKey(3.14));
        assertTrue(MacroInlineCache.isImmutableMacroCacheKey(Boolean.TRUE));
        assertFalse(MacroInlineCache.isImmutableMacroCacheKey(null));
        assertFalse(MacroInlineCache.isImmutableMacroCacheKey(new Object()));
        assertFalse(MacroInlineCache.isImmutableMacroCacheKey(Map.of("a", 1)));
    }

    @Test
    void lookupAndPutZeroOneTwoAndTupleKeysWithStrictPermissions() {
        MacroInlineCache cache = new MacroInlineCache();
        Object permGm = "GAMEMASTER";
        Object permAll = "ALL";

        // 0-arg
        assertNull(cache.lookup0(permGm));
        cache.put0(permGm, "p0-gm");
        assertEquals("p0-gm", cache.lookup0(permGm));
        assertNull(cache.lookup0(permAll), "Different permsKey must NEVER alias 0-arg entry");
        assertNull(cache.lookup0(null), "Null permsKey must NEVER alias non-null permsKey");

        // 1-arg
        cache.put1("foo", permGm, "p1-foo-gm");
        assertEquals("p1-foo-gm", cache.lookup1("foo", permGm));
        assertNull(cache.lookup1("foo", permAll), "Different permsKey must NEVER alias 1-arg entry");
        assertNull(cache.lookup1("bar", permGm));

        // 1-arg with null permsKey must NOT match non-null permsKey
        cache.put1("nullperm", null, "p1-null");
        assertEquals("p1-null", cache.lookup1("nullperm", null));
        assertNull(cache.lookup1("nullperm", permAll));

        // 2-arg
        cache.put2("x", 10, permGm, "p2-x10");
        assertEquals("p2-x10", cache.lookup2("x", 10, permGm));
        assertNull(cache.lookup2("x", 11, permGm));
        assertNull(cache.lookup2("x", 10, permAll), "Different permsKey must NEVER alias 2-arg entry");

        // Array-based N-arg tuple (defensive copy prevents external mutation aliasing)
        Object[] tuple = new Object[]{"a", 2, true};
        cache.putTuple(tuple, permGm, "p3-a2t");
        tuple[0] = "mutated";
        assertEquals("p3-a2t", cache.lookupTuple(new Object[]{"a", 2, true}, permGm));
        assertNull(cache.lookupTuple(new Object[]{"mutated", 2, true}, permGm));
        assertNull(cache.lookupTuple(new Object[]{"a", 2, true}, permAll));
    }

    @Test
    void zeroAllocSlotBasedTupleLookupMatchesAndRejectsMutableArgs() {
        MacroTemplateSlot slot = new MacroTemplateSlot(
                "tp @s $(x) $(y) $(z)",
                List.of("ignored", "x", "y", "z")
        );
        Object[] args = new Object[]{"unused", 1, 64, -5};
        assertTrue(MacroInlineCache.allTupleArgsImmutable(slot, args));

        MacroInlineCache cache = new MacroInlineCache();
        cache.putTuple(slot, args, "GM", "payload-1-64--5");
        assertEquals("payload-1-64--5", cache.lookupTuple(slot, args, "GM"));
        assertNull(cache.lookupTuple(slot, args, "USER"));

        Object[] different = new Object[]{"unused", 1, 65, -5};
        assertNull(cache.lookupTuple(slot, different, "GM"));

        // Non-immutable arg detected properly
        Object[] mutableArgs = new Object[]{"unused", 1, new StringBuilder("64"), -5};
        assertFalse(MacroInlineCache.allTupleArgsImmutable(slot, mutableArgs));

        // Clear releases all entries
        cache.clear();
        assertNull(cache.lookupTuple(slot, args, "GM"));
    }

    @Test
    void directMappedBucketIsolationAcrossArities() {
        MacroInlineCache cache = new MacroInlineCache();
        Object k0 = "sameKey";
        cache.put1(k0, "P", "one-arg");
        // Even if bucket happens to collide, arity discriminators (k1/kMulti) prevent cross-arity hit
        assertNull(cache.lookup2(k0, "other", "P"));
        assertNull(cache.lookupTuple(new Object[]{k0}, "P"));
        assertEquals("one-arg", cache.lookup1(k0, "P"));
    }

    @Test
    void twoWaySetAssociativityEliminatesSinglePairCollisionsAndPreservesPerms() {
        assertEquals(64, MacroInlineCache.CAPACITY);
        assertEquals(32, MacroInlineCache.SETS);
        assertEquals(2, MacroInlineCache.WAYS);

        MacroInlineCache cache = new MacroInlineCache();
        // Find two distinct keys that map to the EXACT same set index
        String kA = "key_0";
        int targetSet = MacroInlineCache.bucket1(kA);
        String kB = null;
        String kC = null;
        for (int i = 1; i < 10_000; i++) {
            String candidate = "key_" + i;
            if (MacroInlineCache.bucket1(candidate) == targetSet) {
                if (kB == null) kB = candidate;
                else {
                    kC = candidate;
                    break;
                }
            }
        }
        assertNotNull(kB);
        assertNotNull(kC);

        // Both colliding keys coexist cleanly in the 2 ways of the same set!
        cache.put1(kA, "GM", "valA");
        cache.put1(kB, "GM", "valB");
        assertEquals("valA", cache.lookup1(kA, "GM"), "2-way set must keep first key alive on single collision");
        assertEquals("valB", cache.lookup1(kB, "GM"));
        assertNull(cache.lookup1(kA, "USER"), "Permission isolation must hold across both ways");
        assertNull(cache.lookup1(kB, "USER"));

        // Updating kA in-place must NOT evict kB!
        cache.put1(kA, "GM", "valA2");
        assertEquals("valA2", cache.lookup1(kA, "GM"));
        assertEquals("valB", cache.lookup1(kB, "GM"));

        // 3rd key in the same set evicts the older way (kB) while preserving MRU way (kA)
        cache.put1(kC, "GM", "valC");
        assertEquals("valC", cache.lookup1(kC, "GM"));
        assertEquals("valA2", cache.lookup1(kA, "GM"));
        assertNull(cache.lookup1(kB, "GM"));

        // 0-arg set 0 also holds two distinct permission levels simultaneously!
        cache.put0("GM", "zero-gm");
        cache.put0("USER", "zero-user");
        assertEquals("zero-gm", cache.lookup0("GM"));
        assertEquals("zero-user", cache.lookup0("USER"));
    }

    @Test
    void megamorphicDetectionTripsAtThresholdAndClearsSlots() {
        MacroInlineCache cache = new MacroInlineCache();
        cache.put1("hot", "GM", "payload");
        assertFalse(cache.isMegamorphic());

        // 63 misses with 0 hits -> not yet megamorphic (< 64)
        for (int i = 0; i < 63; i++) {
            cache.recordMiss();
        }
        assertFalse(cache.isMegamorphic());
        assertEquals("payload", cache.lookup1("hot", "GM"));

        // 64th miss with >50% miss rate -> trips megamorphic and drops cached slots!
        cache.recordMiss();
        assertTrue(cache.isMegamorphic());
        assertEquals(64, cache.misses());
        assertNull(cache.lookup1("hot", "GM"), "Transition to megamorphic must release retained entries");

        // Clear resets megamorphic state
        cache.clear();
        assertFalse(cache.isMegamorphic());
        assertEquals(0, cache.hits());
        assertEquals(0, cache.misses());

        // High hit rate (>50% hits) does NOT trip megamorphic even after 64 misses!
        for (int i = 0; i < 100; i++) {
            cache.recordHit();
        }
        for (int i = 0; i < 64; i++) {
            cache.recordMiss();
        }
        assertFalse(cache.isMegamorphic(), "64 misses with 100 hits (<50% miss rate) must NOT trip megamorphic");
    }

    @Test
    void negativeSentinelCachingRespectsPermissionIsolation() {
        MacroInlineCache cache = new MacroInlineCache();
        assertTrue(MacroInlineCache.isNegative(MacroInlineCache.NEGATIVE_SENTINEL));
        assertFalse(MacroInlineCache.isNegative(null));
        assertFalse(MacroInlineCache.isNegative("valid"));

        cache.put1("bad_cmd 1", "USER", MacroInlineCache.NEGATIVE_SENTINEL);
        Object hitUser = cache.lookup1("bad_cmd 1", "USER");
        assertSame(MacroInlineCache.NEGATIVE_SENTINEL, hitUser);
        assertTrue(MacroInlineCache.isNegative(hitUser));

        // Different permission key must NOT receive the cached negative sentinel
        assertNull(cache.lookup1("bad_cmd 1", "GM"));
    }
}
