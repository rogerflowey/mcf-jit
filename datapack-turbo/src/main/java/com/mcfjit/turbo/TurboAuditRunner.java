package com.mcfjit.turbo;

import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
//? if >=1.21.2 {
import net.minecraft.world.entity.EntitySpawnReason;
//? }
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.*;

/**
 * Live in-server runtime invariant &amp; parity auditor executed by {@code /dpturbo audit [quick]}
 * and automated headless conformance suites.
 * <p>
 * Verifies:
 * <ol>
 *   <li>Live {@link com.mcfjit.turbo.entity.ServerLevelEntityIndex} 1-to-1 consistency (counts,
 *       type buckets, tag buckets, absence of stale entries, and exact Vanilla tracking order)
 *       against {@link ServerLevel#getAllEntities()} across every loaded dimension.</li>
 *   <li>Live {@link EntitySelector} fast-path parity (exact element identity &amp; ordering)
 *       comparing {@code entityIndexEnabled = false} vs {@code true} across static and
 *       dynamically discovered world tags/types.</li>
 *   <li>Exhaustive registry {@link EntityType} selective-NBT parity (optional in {@code quick}
 *       mode): instantiates every spawnable registered {@code EntityType}, populates fields/gear,
 *       and verifies 100% bit-exact parity of {@link EntityNbtFilterBridge} filtered reads and
 *       predicate matches against full Vanilla {@code saveWithoutId} + {@link NbtUtils#compareNbt}.</li>
 * </ol>
 */
public final class TurboAuditRunner {

    public record AuditReport(
            int worldsAudited,
            int entitiesAudited,
            int selectorsAudited,
            int entityTypesNbtAudited,
            int nbtChecksPerformed,
            List<String> violations
    ) {
        public boolean isClean() {
            return violations.isEmpty();
        }

        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(
                    Locale.ROOT,
                    "[dpturbo audit] %s | worlds=%d | entities=%d | selectors=%d | nbtEntityTypes=%d | nbtChecks=%d | violations=%d",
                    isClean() ? "PASS" : "FAIL",
                    worldsAudited, entitiesAudited, selectorsAudited,
                    entityTypesNbtAudited, nbtChecksPerformed, violations.size()));
            int shown = Math.min(20, violations.size());
            for (int i = 0; i < shown; i++) {
                sb.append("\n  - ").append(violations.get(i));
            }
            if (violations.size() > shown) {
                sb.append("\n  ... and ").append(violations.size() - shown).append(" more");
            }
            return sb.toString();
        }
    }

    private static final String[] AUDIT_NBT_READ_PATHS = {
            "Pos",
            "Pos[1]",
            "Motion",
            "OnGround",
            "NoGravity",
            "Invulnerable",
            "Silent",
            "Tags",
            "UUID",
            "Fire",
            "Air",
            "Health",
            "CustomName",
            "SelectedItem",
            "Inventory",
            "VillagerData",
            "Offers",
            "transformation",
            "interpolation_duration",
            "{OnGround:0b}",
            "{NoGravity:1b}.Pos[0]"
    };

    private TurboAuditRunner() {}

    public static AuditReport run(MinecraftServer server, CommandSourceStack source, boolean includeAllEntityTypesNbt) {
        List<String> violations = new ArrayList<>();
        int worldsAudited = 0;
        int entitiesAudited = 0;
        Set<String> observedTags = new LinkedHashSet<>();
        Set<String> observedTypes = new LinkedHashSet<>();

        // 1. Live ServerLevelEntityIndex consistency across every loaded dimension
        for (ServerLevel level : server.getAllLevels()) {
            EntityIndexAccess idx = EntityIndexRegistry.get(level);
            if (idx == null || !idx.isActive()) {
                continue;
            }
            worldsAudited++;
            String dimName = String.valueOf(level.dimension().identifier());
            List<Entity> liveEntities = new ArrayList<>();
            for (Entity e : level.getAllEntities()) {
                liveEntities.add(e);
            }
            entitiesAudited += liveEntities.size();

            if (idx.trackedCount() != liveEntities.size()) {
                violations.add("EntityIndex[" + dimName + "] trackedCount=" + idx.trackedCount()
                        + " != live=" + liveEntities.size());
            }

            Map<Entity, Integer> livePos = new IdentityHashMap<>(liveEntities.size() * 2);
            Map<EntityType<?>, List<Entity>> expectedByType = new IdentityHashMap<>();
            Map<String, List<Entity>> expectedByTag = new HashMap<>();

            for (int i = 0; i < liveEntities.size(); i++) {
                Entity e = liveEntities.get(i);
                livePos.put(e, i);
                long seq = idx.trackingOrder(e);
                if (seq < 0L) {
                    violations.add("EntityIndex[" + dimName + "] missing trackingOrder for " + e.getStringUUID());
                }
                expectedByType.computeIfAbsent(e.getType(), k -> new ArrayList<>()).add(e);
                if (observedTypes.size() < 6) {
                    var key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                    if (key != null) observedTypes.add(key.toString());
                }
                for (String tag : e.getTags()) {
                    expectedByTag.computeIfAbsent(tag, k -> new ArrayList<>()).add(e);
                    if (observedTags.size() < 6 && isSelectorUnquotedTag(tag)) observedTags.add(tag);
                }
            }

            // Verify every live type bucket matches expected set & monotonic trackingOrder
            for (var entry : expectedByType.entrySet()) {
                Collection<Entity> actual = idx.entitiesByType(entry.getKey());
                verifyBucketParity(dimName, "type:" + entry.getKey(), entry.getValue(), actual, idx, violations);
            }
            // Verify NO ghost type buckets exist
            EntityIndexAccess.TypeBucket[] allTypeBuckets = idx.rawTypeBuckets();
            if (allTypeBuckets != null) {
                for (EntityIndexAccess.TypeBucket tb : allTypeBuckets) {
                    if (!tb.entities().isEmpty() && !expectedByType.containsKey(tb.type())) {
                        violations.add("EntityIndex[" + dimName + "] stale type bucket " + tb.type()
                                + " size=" + tb.entities().size());
                    }
                }
            }

            // Verify every live tag bucket matches expected set & monotonic trackingOrder
            for (var entry : expectedByTag.entrySet()) {
                Collection<Entity> actual = idx.entitiesByTag(entry.getKey());
                verifyBucketParity(dimName, "tag:" + entry.getKey(), entry.getValue(), actual, idx, violations);
            }
            // Verify NO ghost tag buckets exist
            for (String indexedTag : idx.indexedTagNames()) {
                Collection<Entity> actual = idx.entitiesByTag(indexedTag);
                if (!actual.isEmpty() && !expectedByTag.containsKey(indexedTag)) {
                    violations.add("EntityIndex[" + dimName + "] stale tag bucket '" + indexedTag
                            + "' size=" + actual.size());
                }
            }
        }

        // 2. Live EntitySelector Parity Matrix (entityIndex OFF vs ON)
        int selectorsAudited = auditSelectors(server, source, observedTags, observedTypes, violations);

        // 3. Exhaustive Registry EntityType Selective-NBT Parity Audit
        int[] nbtStats = includeAllEntityTypesNbt
                ? auditAllRegisteredEntityTypesNbt(server, violations)
                : new int[]{0, 0};

        return new AuditReport(
                worldsAudited,
                entitiesAudited,
                selectorsAudited,
                nbtStats[0],
                nbtStats[1],
                List.copyOf(violations));
    }

    private static void verifyBucketParity(
            String dimName,
            String bucketLabel,
            List<Entity> expected,
            Collection<Entity> actual,
            EntityIndexAccess idx,
            List<String> violations
    ) {
        if (actual.size() != expected.size()) {
            violations.add("EntityIndex[" + dimName + "] " + bucketLabel
                    + " size=" + actual.size() + " != expected=" + expected.size());
            return;
        }
        Set<Entity> expectedSet = Collections.newSetFromMap(new IdentityHashMap<>(expected.size() * 2));
        expectedSet.addAll(expected);
        long prevSeq = -1L;
        for (Entity e : actual) {
            if (!expectedSet.contains(e)) {
                violations.add("EntityIndex[" + dimName + "] " + bucketLabel + " unexpected entity " + e.getStringUUID());
                return;
            }
            long seq = idx.trackingOrder(e);
            if (seq < prevSeq) {
                violations.add("EntityIndex[" + dimName + "] " + bucketLabel
                        + " non-monotonic trackingOrder: " + seq + " < " + prevSeq);
                return;
            }
            prevSeq = seq;
        }
    }

    private static int auditSelectors(
            MinecraftServer server,
            CommandSourceStack source,
            Set<String> observedTags,
            Set<String> observedTypes,
            List<String> violations
    ) {
        List<String> queries = new ArrayList<>(List.of(
                "@e",
                "@e[type=minecraft:marker]",
                "@e[type=!minecraft:player]",
                "@e[type=!minecraft:player,sort=nearest]",
                "@e[type=!minecraft:player,sort=furthest]",
                "@e[type=!minecraft:player,sort=arbitrary]",
                "@e[distance=..64,sort=nearest,limit=5]",
                "@e[type=#minecraft:undead]",
                "@e[type=#minecraft:undead,sort=arbitrary]",
                "@e[tag=audit_nonexistent_tag]"
        ));
        for (String tag : observedTags) {
            queries.add("@e[tag=" + tag + "]");
            queries.add("@e[tag=" + tag + ",sort=nearest,limit=4]");
            queries.add("@e[tag=!" + tag + ",sort=arbitrary]");
        }
        for (String type : observedTypes) {
            queries.add("@e[type=" + type + "]");
            queries.add("@e[type=" + type + ",sort=nearest]");
        }

        TurboConfigState cfg = TurboServerAccess.of(server).config();
        boolean prevEnabled = cfg.isEnabled();
        boolean prevEntity = cfg.isRawEntityIndexEnabled();
        int audited = 0;

        try {
            for (String raw : queries) {
                try {
                    EntitySelector selVanilla = new EntitySelectorParser(new StringReader(raw), true).parse();
                    EntitySelector selIndexed = new EntitySelectorParser(new StringReader(raw), true).parse();

                    cfg.setEntityIndexEnabled(false);
                    TurboConfig.syncFieldsFromActive();
                    List<? extends Entity> expected = selVanilla.findEntities(source);

                    cfg.setEnabled(true);
                    cfg.setEntityIndexEnabled(true);
                    TurboConfig.syncFieldsFromActive();
                    List<? extends Entity> actual = selIndexed.findEntities(source);

                    audited++;
                    if (expected.size() != actual.size()) {
                        violations.add("Selector parity count mismatch for " + raw
                                + ": vanilla=" + expected.size() + " indexed=" + actual.size());
                    } else {
                        for (int i = 0; i < expected.size(); i++) {
                            if (expected.get(i) != actual.get(i)) {
                                violations.add("Selector parity order/identity mismatch for " + raw
                                        + " at index " + i + ": vanilla=" + expected.get(i).getStringUUID()
                                        + " indexed=" + actual.get(i).getStringUUID());
                                break;
                            }
                        }
                    }
                } catch (Exception ex) {
                    violations.add("Selector audit threw on " + raw + ": " + ex);
                }
            }
        } finally {
            cfg.setEnabled(prevEnabled);
            cfg.setEntityIndexEnabled(prevEntity);
            TurboConfig.syncFieldsFromActive();
        }
        return audited;
    }

    private static int[] auditAllRegisteredEntityTypesNbt(MinecraftServer server, List<String> violations) {
        ServerLevel overworld = server.overworld();
        if (overworld == null) return new int[]{0, 0};

        TurboConfigState cfg = TurboServerAccess.of(server).config();
        boolean prevEnabled = cfg.isEnabled();
        boolean prevNbt = cfg.isRawNbtFilterEnabled();

        List<NbtPathArgument.NbtPath> parsedPaths = new ArrayList<>(AUDIT_NBT_READ_PATHS.length);
        for (String p : AUDIT_NBT_READ_PATHS) {
            try {
                parsedPaths.add(NbtPathArgument.nbtPath().parse(new StringReader(p)));
            } catch (Exception ex) {
                violations.add("Audit failed to parse NbtPath '" + p + "': " + ex);
            }
        }
        List<CompoundTag> matchFilters = buildAuditNbtMatchFilters();

        int entityTypesAudited = 0;
        int checksPerformed = 0;
        try {
            cfg.setEnabled(true);
            cfg.setNbtFilterEnabled(true);
            TurboConfig.syncFieldsFromActive();

            for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
                if (type == EntityType.PLAYER) continue;
                Entity e;
                try {
                    //? if >=1.21.2 {
                    e = type.create(overworld, EntitySpawnReason.COMMAND);
                    //? } else {
                    //e = type.create(overworld);
                    //? }
                } catch (Throwable ignored) {
                    continue;
                }
                if (e == null) continue;
                entityTypesAudited++;
                String typeName = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(type));

                try {
                    e.setPos(12.5, 65.0, -7.25);
                    e.setDeltaMovement(0.125, -0.25, 0.5);
                    e.setNoGravity(true);
                    e.setInvulnerable(true);
                    e.setSilent(true);
                    e.addTag("audit_tag");
                    e.setCustomName(Component.literal("Audit_" + typeName));
                    if (e instanceof LivingEntity le) {
                        le.setHealth(Math.min(le.getMaxHealth(), 10.0f));
                        le.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIAMOND_SWORD));
                    }

                    CompoundTag fullTag = EntityNbtFilterBridge.saveUnfiltered(e);

                    // 3a. Filtered Path Read Parity
                    for (int pi = 0; pi < parsedPaths.size(); pi++) {
                        NbtPathArgument.NbtPath path = parsedPaths.get(pi);
                        String rawPath = AUDIT_NBT_READ_PATHS[pi];
                        CompoundTag filtered = EntityNbtFilterBridge.saveForPath(e, path);
                        List<Tag> expected = safeEvalPath(path, fullTag);
                        List<Tag> actual = safeEvalPath(path, filtered);
                        checksPerformed++;
                        if (!expected.equals(actual)) {
                            violations.add("NBT read mismatch on " + typeName + " path='" + rawPath
                                    + "': vanilla=" + expected + " filtered=" + actual);
                            if (violations.size() >= 40) return new int[]{entityTypesAudited, checksPerformed};
                        }
                    }

                    // 3b. Filtered Predicate Match Parity
                    for (CompoundTag filter : matchFilters) {
                        boolean expectedMatch = NbtUtils.compareNbt(filter, fullTag, true);
                        boolean actualMatch = EntityNbtFilterBridge.matchesNbtPredicate(e, filter);
                        checksPerformed++;
                        if (expectedMatch != actualMatch) {
                            violations.add("NBT match mismatch on " + typeName + " filter=" + filter
                                    + ": vanilla=" + expectedMatch + " filtered=" + actualMatch);
                            if (violations.size() >= 40) return new int[]{entityTypesAudited, checksPerformed};
                        }
                    }
                } catch (Throwable t) {
                    violations.add("NBT audit exception on " + typeName + ": " + t);
                }
            }
        } finally {
            cfg.setEnabled(prevEnabled);
            cfg.setNbtFilterEnabled(prevNbt);
            TurboConfig.syncFieldsFromActive();
        }
        return new int[]{entityTypesAudited, checksPerformed};
    }

    private static List<CompoundTag> buildAuditNbtMatchFilters() {
        List<CompoundTag> filters = new ArrayList<>();

        CompoundTag empty = new CompoundTag();
        filters.add(empty);

        CompoundTag onGroundTrue = new CompoundTag();
        onGroundTrue.putBoolean("OnGround", true);
        filters.add(onGroundTrue);

        CompoundTag onGroundFalse = new CompoundTag();
        onGroundFalse.putBoolean("OnGround", false);
        filters.add(onGroundFalse);

        CompoundTag noGravTrue = new CompoundTag();
        noGravTrue.putBoolean("NoGravity", true);
        filters.add(noGravTrue);

        CompoundTag multiPos = new CompoundTag();
        multiPos.putBoolean("NoGravity", true);
        multiPos.putBoolean("Invulnerable", true);
        multiPos.putBoolean("Silent", true);
        filters.add(multiPos);

        CompoundTag multiNeg = new CompoundTag();
        multiNeg.putBoolean("NoGravity", true);
        multiNeg.putBoolean("Silent", false);
        filters.add(multiNeg);

        CompoundTag tagHit = new CompoundTag();
        ListTag tlHit = new ListTag();
        tlHit.add(StringTag.valueOf("audit_tag"));
        tagHit.put("Tags", tlHit);
        filters.add(tagHit);

        CompoundTag tagMiss = new CompoundTag();
        ListTag tlMiss = new ListTag();
        tlMiss.add(StringTag.valueOf("missing_tag"));
        tagMiss.put("Tags", tlMiss);
        filters.add(tagMiss);

        CompoundTag healthCheck = new CompoundTag();
        healthCheck.putFloat("Health", 10.0f);
        filters.add(healthCheck);

        return filters;
    }

    private static boolean isSelectorUnquotedTag(String tag) {
        if (tag == null || tag.isEmpty()) return false;
        for (int i = 0; i < tag.length(); i++) {
            if (!StringReader.isAllowedInUnquotedString(tag.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<Tag> safeEvalPath(NbtPathArgument.NbtPath path, CompoundTag tag) {
        try {
            return path.get(tag);
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }
}
