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
}
