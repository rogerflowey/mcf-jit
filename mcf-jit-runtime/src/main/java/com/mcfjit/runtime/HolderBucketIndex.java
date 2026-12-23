package com.mcfjit.runtime;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Compact per-objective / per-team reverse-index bucket partitioning scoreboard holder names into:
 * <ul>
 *   <li>{@link #entityUuids}: pre-parsed {@link UUID}s for standard non-player entity holders
 *       ({@code Entity.getScoreboardName() == entity.getStringUUID()}). Immune to fake-player bloat.</li>
 *   <li>{@link #nonUuidHolders}: player names, fake players ({@code #...}), or custom-named holders.</li>
 * </ul>
 * Pure JDK implementation in {@code :mcf-jit-runtime} shared across MC 1.21.x and 26.x.
 */
public final class HolderBucketIndex {

    public static final HolderBucketIndex EMPTY = new HolderBucketIndex(true);

    private final boolean readOnlyEmpty;
    private HashSet<UUID> entityUuids;
    private HashSet<String> nonUuidHolders;

    public HolderBucketIndex() {
        this(false);
    }

    private HolderBucketIndex(boolean readOnlyEmpty) {
        this.readOnlyEmpty = readOnlyEmpty;
    }

    /**
     * Zero-substring fast UUID parser for canonical 36-char lowercase hyphenated UUIDs
     * ({@code xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx}, matching {@code Entity.getStringUUID()}).
     * Returns {@code null} immediately for fake players, player usernames, uppercase hex,
     * or any non-canonical UUID string.
     */
    public static UUID tryParseUuid(String s) {
        if (s == null || s.length() != 36) return null;
        if (s.charAt(8) != '-' || s.charAt(13) != '-' || s.charAt(18) != '-' || s.charAt(23) != '-') {
            return null;
        }
        long a = parseHex(s, 0, 8);
        long b = parseHex(s, 9, 13);
        long c = parseHex(s, 14, 18);
        long d = parseHex(s, 19, 23);
        long e = parseHex(s, 24, 36);
        if ((a | b | c | d | e) < 0L) return null;
        long msb = (a << 32) | (b << 16) | c;
        long lsb = (d << 48) | e;
        return new UUID(msb, lsb);
    }

    private static long parseHex(String s, int start, int end) {
        long v = 0L;
        for (int i = start; i < end; i++) {
            int ch = s.charAt(i);
            int d;
            if (ch >= '0' && ch <= '9') d = ch - '0';
            else if (ch >= 'a' && ch <= 'f') d = ch - 'a' + 10;
            else return -1L;
            v = (v << 4) | d;
        }
        return v;
    }

    /** Adds a holder entry; returns {@code true} iff this holder was not already present. */
    public boolean add(String holderName, UUID parsedUuid) {
        if (readOnlyEmpty) return false;
        if (parsedUuid != null) {
            HashSet<UUID> set = this.entityUuids;
            if (set == null) {
                set = new HashSet<>(4);
                this.entityUuids = set;
            }
            return set.add(parsedUuid);
        }
        if (holderName == null) return false;
        HashSet<String> set = this.nonUuidHolders;
        if (set == null) {
            set = new HashSet<>(4);
            this.nonUuidHolders = set;
        }
        return set.add(holderName);
    }

    /** Removes a holder entry; returns {@code true} iff the holder was present. */
    public boolean remove(String holderName, UUID parsedUuid) {
        if (readOnlyEmpty) return false;
        if (parsedUuid != null) {
            HashSet<UUID> set = this.entityUuids;
            return set != null && set.remove(parsedUuid);
        }
        if (holderName == null) return false;
        HashSet<String> set = this.nonUuidHolders;
        return set != null && set.remove(holderName);
    }

    public int entityUuidCount() {
        return entityUuids == null ? 0 : entityUuids.size();
    }

    public int nonUuidCount() {
        return nonUuidHolders == null ? 0 : nonUuidHolders.size();
    }

    public int totalCount() {
        return entityUuidCount() + nonUuidCount();
    }

    public boolean isEmpty() {
        return entityUuidCount() == 0 && nonUuidCount() == 0;
    }

    public boolean hasNonUuid() {
        return nonUuidHolders != null && !nonUuidHolders.isEmpty();
    }

    public Set<UUID> entityUuids() {
        return entityUuids;
    }

    public boolean containsEntityUuid(UUID uuid) {
        return entityUuids != null && entityUuids.contains(uuid);
    }

    public boolean containsNonUuid(String holderName) {
        return nonUuidHolders != null && nonUuidHolders.contains(holderName);
    }
}
