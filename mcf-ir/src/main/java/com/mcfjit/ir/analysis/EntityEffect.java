package com.mcfjit.ir.analysis;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Entity effect domain: {@code typeMask x tagSet x fieldMask x lifecycle} plus whether
 * non-{@code @s} entities are touched (crucial for cross-entity loop fusion soundness).
 */
public final class EntityEffect {

    public static final EntityEffect NONE = new EntityEffect(
            0L, 0L, Set.of(), Set.of(), false, false, 0L, 0L, false, false, false);

    public static final EntityEffect READ_ALL = new EntityEffect(
            -1L, 0L, Set.of(), Set.of(), true, false, -1L, 0L, false, false, true);

    public static final EntityEffect ALL = new EntityEffect(
            -1L, -1L, Set.of(), Set.of(), true, true, -1L, -1L, true, true, true);

    public static final EntityEffect SPAWN = new EntityEffect(
            0L, -1L, Set.of(), Set.of(), false, false, 0L, 0L, true, false, true);

    public static final EntityEffect KILL = new EntityEffect(
            -1L, -1L, Set.of(), Set.of(), false, false, 0L, 0L, false, true, true);

    private final long readTypeMask;
    private final long writeTypeMask;
    private final Set<String> readTags;
    private final Set<String> writtenTags;
    private final boolean readAllTags;
    private final boolean writeAllTags;
    private final long readFieldMask;
    private final long writeFieldMask;
    private final boolean spawnsEntities;
    private final boolean killsEntities;
    private final boolean touchesNonSelfEntities;

    public EntityEffect(
            long readTypeMask,
            long writeTypeMask,
            Set<String> readTags,
            Set<String> writtenTags,
            boolean readAllTags,
            boolean writeAllTags,
            long readFieldMask,
            long writeFieldMask,
            boolean spawnsEntities,
            boolean killsEntities,
            boolean touchesNonSelfEntities
    ) {
        this.readTypeMask = readTypeMask;
        this.writeTypeMask = writeTypeMask;
        this.readTags = Set.copyOf(readTags);
        this.writtenTags = Set.copyOf(writtenTags);
        this.readAllTags = readAllTags;
        this.writeAllTags = writeAllTags;
        this.readFieldMask = readFieldMask;
        this.writeFieldMask = writeFieldMask;
        this.spawnsEntities = spawnsEntities;
        this.killsEntities = killsEntities;
        this.touchesNonSelfEntities = touchesNonSelfEntities;
    }

    public long readTypeMask() { return readTypeMask; }
    public long writeTypeMask() { return writeTypeMask; }
    public Set<String> readTags() { return readTags; }
    public Set<String> writtenTags() { return writtenTags; }
    public boolean readAllTags() { return readAllTags; }
    public boolean writeAllTags() { return writeAllTags; }
    public long readFieldMask() { return readFieldMask; }
    public long writeFieldMask() { return writeFieldMask; }
    public boolean spawnsEntities() { return spawnsEntities; }
    public boolean killsEntities() { return killsEntities; }
    public boolean touchesNonSelfEntities() { return touchesNonSelfEntities; }

    public static EntityEffect readFields(long typeMask, long fieldMask, boolean nonSelf) {
        return new EntityEffect(typeMask, 0L, Set.of(), Set.of(), false, false, fieldMask, 0L, false, false, nonSelf);
    }

    public static EntityEffect writeFields(long typeMask, long fieldMask, boolean nonSelf) {
        return new EntityEffect(0L, typeMask, Set.of(), Set.of(), false, false, 0L, fieldMask, false, false, nonSelf);
    }

    public static EntityEffect writeFieldsAndAllTags(long typeMask, long fieldMask, boolean nonSelf) {
        return new EntityEffect(0L, typeMask, Set.of(), Set.of(), false, true, 0L, fieldMask, false, false, nonSelf);
    }

    public static EntityEffect readSelector(long typeMask, Set<String> tags, boolean readAllTags, long fieldMask, boolean nonSelf) {
        return new EntityEffect(typeMask, 0L, tags, Set.of(), readAllTags, false, fieldMask, 0L, false, false, nonSelf);
    }

    public static EntityEffect writeTag(long typeMask, String tag, boolean nonSelf) {
        return new EntityEffect(0L, typeMask, Set.of(), Set.of(tag), false, false, 0L, 0L, false, false, nonSelf);
    }

    public static EntityEffect readSelector(long typeMask, Set<String> tags, long fieldMask, boolean nonSelf) {
        return new EntityEffect(typeMask, 0L, tags, Set.of(), false, false, fieldMask, 0L, false, false, nonSelf);
    }

    // === VANILLA COMMAND COVERAGE ===
    /** Typed entity spawn: proves spawning a {@code marker} / {@code item_display} cannot alias {@code @a} or unrelated types. */
    public static EntityEffect spawnType(long typeMask) {
        return new EntityEffect(0L, typeMask, Set.of(), Set.of(), false, false, 0L, 0L, true, false, true);
    }

    public EntityEffect merge(EntityEffect other) {
        if (this == NONE) return other;
        if (other == NONE) return this;
        if (this == ALL || other == ALL) return ALL;
        Set<String> rt = new LinkedHashSet<>(this.readTags);
        rt.addAll(other.readTags);
        Set<String> wt = new LinkedHashSet<>(this.writtenTags);
        wt.addAll(other.writtenTags);
        return new EntityEffect(
                this.readTypeMask | other.readTypeMask,
                this.writeTypeMask | other.writeTypeMask,
                rt, wt,
                this.readAllTags || other.readAllTags,
                this.writeAllTags || other.writeAllTags,
                this.readFieldMask | other.readFieldMask,
                this.writeFieldMask | other.writeFieldMask,
                this.spawnsEntities || other.spawnsEntities,
                this.killsEntities || other.killsEntities,
                this.touchesNonSelfEntities || other.touchesNonSelfEntities
        );
    }

    public boolean conflictsWith(EntityEffect other) {
        if (this == NONE || other == NONE) return false;
        if (this.spawnsEntities || this.killsEntities || other.spawnsEntities || other.killsEntities) {
            return true;
        }
        // Check field conflicts where type masks overlap
        if ((this.writeTypeMask & other.readTypeMask) != 0 && (this.writeFieldMask & other.readFieldMask) != 0) return true;
        if ((this.writeTypeMask & other.writeTypeMask) != 0 && (this.writeFieldMask & other.writeFieldMask) != 0) return true;
        if ((other.writeTypeMask & this.readTypeMask) != 0 && (other.writeFieldMask & this.readFieldMask) != 0) return true;

        // Check tag conflicts where type masks overlap
        if ((this.writeTypeMask & other.readTypeMask) != 0 && tagsOverlap(this.writtenTags, this.writeAllTags, other.readTags, other.readAllTags)) {
            return true;
        }
        if ((this.writeTypeMask & other.writeTypeMask) != 0 && tagsOverlap(this.writtenTags, this.writeAllTags, other.writtenTags, other.writeAllTags)) {
            return true;
        }
        if ((other.writeTypeMask & this.readTypeMask) != 0 && tagsOverlap(other.writtenTags, other.writeAllTags, this.readTags, this.readAllTags)) {
            return true;
        }
        return false;
    }

    private static boolean tagsOverlap(Set<String> a, boolean aAll, Set<String> b, boolean bAll) {
        if (aAll && (bAll || !b.isEmpty())) return true;
        if (bAll && !a.isEmpty()) return true;
        return !Collections.disjoint(a, b);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof EntityEffect that)) return false;
        return readTypeMask == that.readTypeMask && writeTypeMask == that.writeTypeMask
                && readAllTags == that.readAllTags && writeAllTags == that.writeAllTags
                && readFieldMask == that.readFieldMask && writeFieldMask == that.writeFieldMask
                && spawnsEntities == that.spawnsEntities && killsEntities == that.killsEntities
                && touchesNonSelfEntities == that.touchesNonSelfEntities
                && Objects.equals(readTags, that.readTags)
                && Objects.equals(writtenTags, that.writtenTags);
    }

    @Override
    public int hashCode() {
        return Objects.hash(readTypeMask, writeTypeMask, readTags, writtenTags, readAllTags, writeAllTags,
                readFieldMask, writeFieldMask, spawnsEntities, killsEntities, touchesNonSelfEntities);
    }
}
