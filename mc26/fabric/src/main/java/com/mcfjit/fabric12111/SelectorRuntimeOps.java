package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.EntityRelation;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Holder;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Attackable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.Targeting;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#SELECTOR} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns compiled fast-path entity selectors, entity relation traversal, entity counting/presence checks,
 * and link-time {@link com.mcfjit.ir.model.ConstPool} selector binding — all backed strictly by
 * server-scoped {@link ServerRuntimeCaches} (with ZERO mutable fields on {@link SelectorPlan} IR objects).
 */
public final class SelectorRuntimeOps {

    private static final EntityType<?>[] EMPTY_ENTITY_TYPES = new EntityType<?>[0];
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final ScoreRange[] EMPTY_SCORE_RANGES = new ScoreRange[0];

    private record FastNbtFilter(boolean negated, Predicate<Entity> predicate) {}

    /** Link-time bound {@link com.mcfjit.ir.model.ScoreHolder.Selected} stored directly in hidden-class {@code classData}. */
    record LinkedSelectedScoreHolder(CompiledSelector compiled) {}

    /** Link-time bound {@link EntityRef.SingleSelector} stored directly in hidden-class {@code classData}. */
    record LinkedSingleSelectorRef(CompiledSelector compiled) {}

    /** Link-time bound {@link com.mcfjit.ir.model.ScoreSlot} with {@link com.mcfjit.ir.model.ScoreHolder.Selected}. */
    record LinkedScoreSlot(com.mcfjit.ir.model.ScoreSlot slot, CompiledSelector compiled) {}

    /** Link-time bound {@link com.mcfjit.ir.model.Expr.Load} of a selected {@link com.mcfjit.ir.model.StateLoc.Score}. */
    record LinkedScoreLoad(com.mcfjit.ir.model.Expr.Load expr, com.mcfjit.ir.model.ScoreSlot slot, CompiledSelector compiled) {}

    private SelectorRuntimeOps() {}

    static final class CompiledSelector {
        final SelectorPlan plan;
        final boolean fastPath;
        final boolean worldLimited;
        final EntityType<?> positiveType;
        final List<EntityType<?>> excludedTypes;
        final List<TagKey<EntityType<?>>> positiveTypeTags;
        final List<TagKey<EntityType<?>>> excludedTypeTags;
        final boolean requireNoTags;
        final boolean requireAnyTag;
        final boolean hasPositiveName;
        final String positiveName;
        final List<String> excludedNames;
        final boolean hasGamemodeFilter;
        final int gamemodeAllowedMask;
        final boolean hasPositiveTeam;
        final String positiveTeam;
        final boolean requireAnyTeam;
        final List<String> excludedTeams;
        final boolean hasRotX;
        final float rotXMin;
        final float rotXMax;
        final boolean hasRotY;
        final float rotYMin;
        final float rotYMax;
        final boolean hasSelX;
        final double selX;
        final boolean hasSelY;
        final double selY;
        final boolean hasSelZ;
        final double selZ;
        final boolean hasDeltaBox;
        final double boxMinX, boxMinY, boxMinZ;
        final double boxMaxX, boxMaxY, boxMaxZ;
        final List<FastNbtFilter> nbtFilters;
        final List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters;
        final EntitySelector vanillaSelector;
        final String[] requiredTagsArr;
        final String[] excludedTagsArr;
        final String[] scoreFilterObjs;
        final ScoreRange[] scoreFilterRanges;
        final Predicate<EntityType<?>> typeExcludedPredicate = this::isTypeExcluded;
        private volatile EntityType<?>[] primaryTypeTagMembers;

        CompiledSelector(SelectorPlan plan, boolean fastPath, boolean worldLimited,
                         EntityType<?> positiveType, List<EntityType<?>> excludedTypes,
                         List<TagKey<EntityType<?>>> positiveTypeTags,
                         List<TagKey<EntityType<?>>> excludedTypeTags,
                         boolean requireNoTags, boolean requireAnyTag,
                         boolean hasPositiveName, String positiveName, List<String> excludedNames,
                         boolean hasGamemodeFilter, int gamemodeAllowedMask,
                         boolean hasPositiveTeam, String positiveTeam, boolean requireAnyTeam, List<String> excludedTeams,
                         boolean hasRotX, float rotXMin, float rotXMax,
                         boolean hasRotY, float rotYMin, float rotYMax,
                         boolean hasSelX, double selX, boolean hasSelY, double selY, boolean hasSelZ, double selZ,
                         boolean hasDeltaBox, double boxMinX, double boxMinY, double boxMinZ,
                         double boxMaxX, double boxMaxY, double boxMaxZ,
                         List<FastNbtFilter> nbtFilters,
                         List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters,
                         EntitySelector vanillaSelector) {
            this.plan = plan;
            this.fastPath = fastPath;
            this.worldLimited = worldLimited;
            this.positiveType = positiveType;
            this.excludedTypes = excludedTypes;
            this.positiveTypeTags = positiveTypeTags;
            this.excludedTypeTags = excludedTypeTags;
            this.requireNoTags = requireNoTags;
            this.requireAnyTag = requireAnyTag;
            this.hasPositiveName = hasPositiveName;
            this.positiveName = positiveName;
            this.excludedNames = excludedNames;
            this.hasGamemodeFilter = hasGamemodeFilter;
            this.gamemodeAllowedMask = gamemodeAllowedMask;
            this.hasPositiveTeam = hasPositiveTeam;
            this.positiveTeam = positiveTeam;
            this.requireAnyTeam = requireAnyTeam;
            this.excludedTeams = excludedTeams;
            this.hasRotX = hasRotX;
            this.rotXMin = rotXMin;
            this.rotXMax = rotXMax;
            this.hasRotY = hasRotY;
            this.rotYMin = rotYMin;
            this.rotYMax = rotYMax;
            this.hasSelX = hasSelX;
            this.selX = selX;
            this.hasSelY = hasSelY;
            this.selY = selY;
            this.hasSelZ = hasSelZ;
            this.selZ = selZ;
            this.hasDeltaBox = hasDeltaBox;
            this.boxMinX = boxMinX;
            this.boxMinY = boxMinY;
            this.boxMinZ = boxMinZ;
            this.boxMaxX = boxMaxX;
            this.boxMaxY = boxMaxY;
            this.boxMaxZ = boxMaxZ;
            this.nbtFilters = nbtFilters;
            this.predicateFilters = predicateFilters;
            this.vanillaSelector = vanillaSelector;
            Set<String> reqTags = plan.requiredTags();
            if (reqTags.isEmpty()) {
                this.requiredTagsArr = EMPTY_STRINGS;
            } else {
                List<String> nonEmpty = new ArrayList<>(reqTags.size());
                for (String t : reqTags) {
                    if (!t.isEmpty()) nonEmpty.add(t);
                }
                this.requiredTagsArr = nonEmpty.isEmpty() ? EMPTY_STRINGS : nonEmpty.toArray(EMPTY_STRINGS);
            }
            Set<String> excTags = plan.excludedTags();
            if (excTags.isEmpty()) {
                this.excludedTagsArr = EMPTY_STRINGS;
            } else {
                List<String> nonEmpty = new ArrayList<>(excTags.size());
                for (String t : excTags) {
                    if (!t.isEmpty()) nonEmpty.add(t);
                }
                this.excludedTagsArr = nonEmpty.isEmpty() ? EMPTY_STRINGS : nonEmpty.toArray(EMPTY_STRINGS);
            }
            Map<String, ScoreRange> sf = plan.scoreFilters();
            if (sf.isEmpty()) {
                this.scoreFilterObjs = EMPTY_STRINGS;
                this.scoreFilterRanges = EMPTY_SCORE_RANGES;
            } else {
                this.scoreFilterObjs = new String[sf.size()];
                this.scoreFilterRanges = new ScoreRange[sf.size()];
                int i = 0;
                for (var entry : sf.entrySet()) {
                    this.scoreFilterObjs[i] = entry.getKey();
                    this.scoreFilterRanges[i] = entry.getValue();
                    i++;
                }
            }
        }

        EntityType<?>[] resolvePrimaryTypeTagMembers() {
            EntityType<?>[] cached = this.primaryTypeTagMembers;
            if (cached != null) return cached;
            if (positiveTypeTags.isEmpty()) {
                this.primaryTypeTagMembers = EMPTY_ENTITY_TYPES;
                return EMPTY_ENTITY_TYPES;
            }
            ArrayList<EntityType<?>> list = new ArrayList<>(8);
            for (Holder<EntityType<?>> h : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(positiveTypeTags.get(0))) {
                EntityType<?> et = h.value();
                if (!list.contains(et)) {
                    list.add(et);
                }
            }
            EntityType<?>[] arr = list.isEmpty() ? EMPTY_ENTITY_TYPES : list.toArray(EMPTY_ENTITY_TYPES);
            this.primaryTypeTagMembers = arr;
            return arr;
        }

        boolean isTypeExcluded(EntityType<?> et) {
            for (int i = 0, n = excludedTypes.size(); i < n; i++) {
                if (et == excludedTypes.get(i)) return true;
            }
            for (int i = 0, n = excludedTypeTags.size(); i < n; i++) {
                if (et.builtInRegistryHolder().is(excludedTypeTags.get(i))) return true;
            }
            return false;
        }
    }

    static CompiledSelector compileSelector(SelectorPlan plan) {
        return compileSelector(ServerRuntimeCaches.HEADLESS_FALLBACK, plan);
    }

    static CompiledSelector compileSelector(@Nullable ServerLevel level, SelectorPlan plan) {
        return compileSelector(ServerRuntimeCaches.forLevel(level), plan);
    }

    static CompiledSelector compileSelector(ServerRuntimeCaches caches, SelectorPlan plan) {
        CompiledSelector cached = caches.selectors.get(plan);
        if (cached != null) return cached;
        return caches.selectors.computeIfAbsent(plan, p -> buildCompiledSelector(caches, p));
    }

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-compiling selector descriptors into
     * immutable {@link CompiledSelector} instances embedded directly in hidden-class {@code classData}.
     */
    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof SelectorPlan plan) {
            return compileSelector(caches, plan);
        }
        if (entry instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedSelectedScoreHolder(compileSelector(caches, sel.selector()));
        }
        if (entry instanceof EntityRef.SingleSelector ss) {
            return new LinkedSingleSelectorRef(compileSelector(caches, ss.selector()));
        }
        if (entry instanceof com.mcfjit.ir.model.ScoreSlot slot
                && slot.holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedScoreSlot(slot, compileSelector(caches, sel.selector()));
        }
        if (entry instanceof com.mcfjit.ir.model.Expr.Load ld
                && ld.loc() instanceof com.mcfjit.ir.model.StateLoc.Score sc
                && sc.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedScoreLoad(ld, sc.slot(), compileSelector(caches, sel.selector()));
        }
        return entry;
    }

    static CompiledSelector resolveCompiledSelector(ServerLevel level, Object selectorObj) {
        if (selectorObj instanceof CompiledSelector cs) return cs;
        return compileSelector(level, (SelectorPlan) selectorObj);
    }

    private static int gamemodeBitForName(String name) {
        return switch (name) {
            case "survival" -> 1 << 0;
            case "creative" -> 1 << 1;
            case "adventure" -> 1 << 2;
            case "spectator" -> 1 << 3;
            default -> 0;
        };
    }

    private static int gamemodeBitForType(GameType gt) {
        return switch (gt) {
            case SURVIVAL -> 1 << 0;
            case CREATIVE -> 1 << 1;
            case ADVENTURE -> 1 << 2;
            case SPECTATOR -> 1 << 3;
        };
    }

    private static float[] parseWrappedRotationRange(String v) {
        try {
            int dots = v.indexOf("..");
            float rawMin, rawMax;
            if (dots < 0) {
                float f = Float.parseFloat(v);
                if (!Float.isFinite(f)) return null;
                rawMin = f;
                rawMax = f;
            } else {
                String lo = v.substring(0, dots).trim();
                String hi = v.substring(dots + 2).trim();
                if (lo.isEmpty() && hi.isEmpty()) return null;
                rawMin = lo.isEmpty() ? 0.0f : Float.parseFloat(lo);
                rawMax = hi.isEmpty() ? 359.0f : Float.parseFloat(hi);
                if (!Float.isFinite(rawMin) || !Float.isFinite(rawMax)) return null;
            }
            return new float[]{Mth.wrapDegrees(rawMin), Mth.wrapDegrees(rawMax)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String parseSelectorStringArg(String raw) {
        try {
            StringReader reader = new StringReader(raw);
            String s = reader.readString();
            reader.skipWhitespace();
            return reader.canRead() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static CompiledSelector buildCompiledSelector(ServerRuntimeCaches caches, SelectorPlan plan) {
        String raw = plan.rawSelector();
        boolean needsVanilla = false;
        boolean requireNoTags = false;
        boolean requireAnyTag = false;
        EntityType<?> positiveType = null;
        boolean hasPositiveType = false;
        List<EntityType<?>> excludedTypes = List.of();
        List<TagKey<EntityType<?>>> positiveTypeTags = List.of();
        List<TagKey<EntityType<?>>> excludedTypeTags = List.of();
        boolean hasPositiveName = false;
        String positiveName = null;
        List<String> excludedNames = List.of();
        boolean hasGamemodeFilter = false;
        boolean hasPositiveGamemode = false;
        boolean hasNegatedGamemode = false;
        int gamemodeAllowedMask = 0xF;
        boolean hasPositiveTeam = false;
        String positiveTeam = null;
        boolean requireAnyTeam = false;
        List<String> excludedTeams = List.of();
        boolean hasRotX = false;
        float rotXMin = 0f, rotXMax = 0f;
        boolean hasRotY = false;
        float rotYMin = 0f, rotYMax = 0f;
        boolean hasSelX = false, hasSelY = false, hasSelZ = false;
        double selX = 0.0, selY = 0.0, selZ = 0.0;
        boolean hasDx = false, hasDy = false, hasDz = false;
        double dx = 0.0, dy = 0.0, dz = 0.0;
        List<FastNbtFilter> nbtFilters = List.of();
        List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters = List.of();

        if (raw.startsWith("@") && raw.length() > 2 && raw.charAt(2) == '[') {
            String inner = raw.substring(3, raw.length() - 1);
            int depth = 0;
            boolean inStr = false;
            char strQuote = 0;
            int start = 0;
            for (int i = 0; i <= inner.length(); i++) {
                char c = i < inner.length() ? inner.charAt(i) : ',';
                if (inStr) {
                    if (c == '\\' && i + 1 < inner.length()) { i++; continue; }
                    if (c == strQuote) inStr = false;
                    continue;
                }
                if (c == '"' || c == '\'') { inStr = true; strQuote = c; continue; }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                else if (c == ',' && depth == 0) {
                    String part = inner.substring(start, i).trim();
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        String k = part.substring(0, eq).trim();
                        String v = part.substring(eq + 1).trim();
                        switch (k) {
                            case "type" -> {
                                if (plan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                                        || plan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                                        || plan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
                                    needsVanilla = true;
                                } else if (v.startsWith("!#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        Identifier tid = caches.parseMcIdCached(v.substring(2).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypeTags.isEmpty()) excludedTypeTags = new ArrayList<>(2);
                                            excludedTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        Identifier tid = caches.parseMcIdCached(v.substring(1).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (positiveTypeTags.isEmpty()) positiveTypeTags = new ArrayList<>(2);
                                            positiveTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        String norm = SelectorPlan.normalizeEntityType(v.substring(1).trim());
                                        Identifier tid = caches.parseMcIdCached(norm);
                                        EntityType<?> et = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (et == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypes.isEmpty()) excludedTypes = new ArrayList<>(2);
                                            excludedTypes.add(et);
                                        }
                                    }
                                } else {
                                    if (hasPositiveType || !excludedTypes.isEmpty()
                                            || !positiveTypeTags.isEmpty() || !excludedTypeTags.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        hasPositiveType = true;
                                        String norm = SelectorPlan.normalizeEntityType(v);
                                        Identifier tid = caches.parseMcIdCached(norm);
                                        positiveType = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (positiveType == null) {
                                            needsVanilla = true;
                                        }
                                    }
                                }
                            }
                            case "tag" -> {
                                if (v.isEmpty()) requireNoTags = true;
                                else if (v.equals("!")) requireAnyTag = true;
                            }
                            case "distance", "limit", "sort", "scores" -> {}
                            case "name" -> {
                                boolean neg = v.startsWith("!");
                                String body = neg ? v.substring(1).trim() : v;
                                String parsed = parseSelectorStringArg(body);
                                if (parsed == null) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveName) needsVanilla = true;
                                    else {
                                        if (excludedNames.isEmpty()) excludedNames = new ArrayList<>(2);
                                        excludedNames.add(parsed);
                                    }
                                } else {
                                    if (hasPositiveName || !excludedNames.isEmpty()) needsVanilla = true;
                                    else {
                                        hasPositiveName = true;
                                        positiveName = parsed;
                                    }
                                }
                            }
                            case "gamemode" -> {
                                boolean neg = v.startsWith("!");
                                String gmName = neg ? v.substring(1).trim() : v;
                                int bit = gamemodeBitForName(gmName);
                                if (bit == 0) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveGamemode) needsVanilla = true;
                                    else {
                                        hasGamemodeFilter = true;
                                        hasNegatedGamemode = true;
                                        gamemodeAllowedMask &= ~bit;
                                    }
                                } else {
                                    if (hasPositiveGamemode || hasNegatedGamemode) needsVanilla = true;
                                    else {
                                        hasGamemodeFilter = true;
                                        hasPositiveGamemode = true;
                                        gamemodeAllowedMask = bit;
                                    }
                                }
                            }
                            case "team" -> {
                                if (v.isEmpty()) {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) needsVanilla = true;
                                    else { hasPositiveTeam = true; positiveTeam = ""; }
                                } else if (v.equals("!")) {
                                    if (hasPositiveTeam) needsVanilla = true;
                                    else requireAnyTeam = true;
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveTeam) needsVanilla = true;
                                    else {
                                        String tname = parseSelectorStringArg(v.substring(1).trim());
                                        if (tname == null) needsVanilla = true;
                                        else {
                                            if (excludedTeams.isEmpty()) excludedTeams = new ArrayList<>(2);
                                            excludedTeams.add(tname);
                                        }
                                    }
                                } else {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) needsVanilla = true;
                                    else {
                                        String tname = parseSelectorStringArg(v);
                                        if (tname == null) needsVanilla = true;
                                        else { hasPositiveTeam = true; positiveTeam = tname; }
                                    }
                                }
                            }
                            case "x_rotation" -> {
                                if (hasRotX) needsVanilla = true;
                                else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else { hasRotX = true; rotXMin = mm[0]; rotXMax = mm[1]; }
                                }
                            }
                            case "y_rotation" -> {
                                if (hasRotY) needsVanilla = true;
                                else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else { hasRotY = true; rotYMin = mm[0]; rotYMax = mm[1]; }
                                }
                            }
                            case "x" -> {
                                if (hasSelX) needsVanilla = true;
                                else {
                                    try { selX = Double.parseDouble(v); if (Double.isFinite(selX)) hasSelX = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "y" -> {
                                if (hasSelY) needsVanilla = true;
                                else {
                                    try { selY = Double.parseDouble(v); if (Double.isFinite(selY)) hasSelY = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "z" -> {
                                if (hasSelZ) needsVanilla = true;
                                else {
                                    try { selZ = Double.parseDouble(v); if (Double.isFinite(selZ)) hasSelZ = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dx" -> {
                                if (hasDx) needsVanilla = true;
                                else {
                                    try { dx = Double.parseDouble(v); if (Double.isFinite(dx)) hasDx = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dy" -> {
                                if (hasDy) needsVanilla = true;
                                else {
                                    try { dy = Double.parseDouble(v); if (Double.isFinite(dy)) hasDy = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dz" -> {
                                if (hasDz) needsVanilla = true;
                                else {
                                    try { dz = Double.parseDouble(v); if (Double.isFinite(dz)) hasDz = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "nbt" -> {
                                FastNbtFilter f = tryCompileFastNbtFilter(v);
                                if (f != null) {
                                    if (nbtFilters.isEmpty()) nbtFilters = new ArrayList<>(2);
                                    nbtFilters.add(f);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            case "predicate" -> {
                                PredicateRuntimeBridge.SelectorPredicateFilter pf =
                                        PredicateRuntimeBridge.tryParseSelectorPredicate(v);
                                if (pf != null) {
                                    if (predicateFilters.isEmpty()) predicateFilters = new ArrayList<>(2);
                                    predicateFilters.add(pf);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            default -> needsVanilla = true;
                        }
                    }
                    start = i + 1;
                }
            }
        }

        if (needsVanilla) {
            try {
                EntitySelectorParser parser = new EntitySelectorParser(new StringReader(raw), true);
                EntitySelector es = parser.parse();
                return new CompiledSelector(plan, false, es.isWorldLimited(), null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), es);
            } catch (Exception e) {
                return new CompiledSelector(plan, false, false, null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), null);
            }
        }

        boolean hasDeltaBox = hasDx || hasDy || hasDz;
        double bMinX = hasDeltaBox ? (dx < 0.0 ? dx : 0.0) : 0.0;
        double bMinY = hasDeltaBox ? (dy < 0.0 ? dy : 0.0) : 0.0;
        double bMinZ = hasDeltaBox ? (dz < 0.0 ? dz : 0.0) : 0.0;
        double bMaxX = hasDeltaBox ? ((dx < 0.0 ? 0.0 : dx) + 1.0) : 0.0;
        double bMaxY = hasDeltaBox ? ((dy < 0.0 ? 0.0 : dy) + 1.0) : 0.0;
        double bMaxZ = hasDeltaBox ? ((dz < 0.0 ? 0.0 : dz) + 1.0) : 0.0;

        boolean worldLimited = plan.minDistance() != null || plan.maxDistance() != null
                || hasSelX || hasSelY || hasSelZ || hasDeltaBox;
        return new CompiledSelector(plan, true, worldLimited, positiveType,
                excludedTypes.isEmpty() ? List.of() : List.copyOf(excludedTypes),
                positiveTypeTags.isEmpty() ? List.of() : List.copyOf(positiveTypeTags),
                excludedTypeTags.isEmpty() ? List.of() : List.copyOf(excludedTypeTags),
                requireNoTags, requireAnyTag,
                hasPositiveName, positiveName, excludedNames.isEmpty() ? List.of() : List.copyOf(excludedNames),
                hasGamemodeFilter, gamemodeAllowedMask,
                hasPositiveTeam, positiveTeam, requireAnyTeam, excludedTeams.isEmpty() ? List.of() : List.copyOf(excludedTeams),
                hasRotX, rotXMin, rotXMax, hasRotY, rotYMin, rotYMax,
                hasSelX, selX, hasSelY, selY, hasSelZ, selZ,
                hasDeltaBox, bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ,
                nbtFilters, predicateFilters, null);
    }

    static Predicate<Entity> compileFastNbtPredicate(String snbt) {
        String trimmed = snbt == null ? "" : snbt.trim();
        if (!trimmed.startsWith("{")) return e -> false;
        FastNbtFilter filter = tryCompileFastNbtFilter(trimmed);
        return filter == null ? e -> false : filter.predicate();
    }

    private static FastNbtFilter tryCompileFastNbtFilter(String rawVal) {
        boolean negated = rawVal.startsWith("!");
        String snbt = negated ? rawVal.substring(1).trim() : rawVal;
        if (!snbt.startsWith("{") || !snbt.endsWith("}")) return null;
        CompoundTag cmp;
        try {
            cmp = NbtRuntimeOps.parseCompoundTag(snbt);
        } catch (Exception e) {
            return null;
        }
        if (cmp.isEmpty()) return new FastNbtFilter(negated, e -> true);

        List<Predicate<Entity>> checks = new ArrayList<>(cmp.size());
        CompoundTag filteredRemainder = null;
        for (String key : cmp.keySet()) {
            Tag expected = cmp.get(key);
            if (expected == null) return null;
            Predicate<Entity> baseCheck = compileBaseEntityNbtFieldCheck(key, expected);
            if (baseCheck != null) {
                checks.add(baseCheck);
            } else {
                if (filteredRemainder == null) filteredRemainder = new CompoundTag();
                filteredRemainder.put(key, expected);
            }
        }
        if (filteredRemainder != null && !filteredRemainder.isEmpty()) {
            final CompoundTag rem = filteredRemainder;
            if (rem.size() == 1) {
                final String singleKey = rem.keySet().iterator().next();
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateSingle(e, rem, singleKey));
            } else {
                final Set<String> wantedKeys = Set.copyOf(rem.keySet());
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateMulti(e, rem, wantedKeys));
            }
        }
        Predicate<Entity> combined = checks.size() == 1 ? checks.get(0) : e -> {
            for (int i = 0; i < checks.size(); i++) {
                if (!checks.get(i).test(e)) return false;
            }
            return true;
        };
        return new FastNbtFilter(negated, combined);
    }

    private static Predicate<Entity> compileBaseEntityNbtFieldCheck(String key, Tag expected) {
        return switch (key) {
            case "OnGround" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = bt.byteValue();
                if (bv == 1) yield Entity::onGround;
                if (bv == 0) yield e -> !e.onGround();
                yield e -> false;
            }
            case "Invulnerable" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = bt.byteValue();
                //? if >=26.3 {
                if (bv == 1) yield Entity::isPermanentlyInvulnerable;
                if (bv == 0) yield e -> !e.isPermanentlyInvulnerable();
                //? } else {
                //if (bv == 1) yield Entity::isInvulnerable;
                //if (bv == 0) yield e -> !e.isInvulnerable();
                //? }
                yield e -> false;
            }
            case "NoGravity" -> (expected instanceof ByteTag bt && bt.byteValue() == 1) ? Entity::isNoGravity : e -> false;
            case "Silent" -> (expected instanceof ByteTag bt && bt.byteValue() == 1) ? Entity::isSilent : e -> false;
            case "Glowing" -> (expected instanceof ByteTag bt && bt.byteValue() == 1) ? Entity::hasGlowingTag : e -> false;
            case "Fire" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = st.shortValue();
                yield e -> (short) e.getRemainingFireTicks() == want;
            }
            case "Air" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = st.shortValue();
                yield e -> (short) e.getAirSupply() == want;
            }
            case "UUID" -> {
                if (!(expected instanceof IntArrayTag ia) || ia.getAsIntArray().length != 4) yield e -> false;
                UUID wantUuid = UUIDUtil.uuidFromIntArray(ia.getAsIntArray());
                yield e -> wantUuid.equals(e.getUUID());
            }
            case "Tags" -> {
                if (!(expected instanceof ListTag lt) || lt.isEmpty()) yield null;
                Set<String> reqSet = new LinkedHashSet<>(lt.size());
                for (int i = 0; i < lt.size(); i++) {
                    if (!(lt.get(i) instanceof StringTag st)) yield null;
                    reqSet.add(st.value());
                }
                String[] reqTags = reqSet.toArray(String[]::new);
                yield e -> {
                    Set<String> tags = e.entityTags();
                    if (tags.size() < reqTags.length) return false;
                    for (String req : reqTags) {
                        if (!tags.contains(req)) return false;
                    }
                    return true;
                };
            }
            default -> null;
        };
    }

    // ---- BridgeDomain.SELECTOR Public Static ABI Methods ----

    @SuppressWarnings("rawtypes")
    public static List selectEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            boolean snapshot
    ) {
        return selectEntitiesCompiled(level, exec, x, y, z, resolveCompiledSelector(level, selectorPlanObj), snapshot);
    }

    static List<Entity> selectEntitiesTyped(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            SelectorPlan plan,
            boolean snapshot
    ) {
        return selectEntitiesCompiled(level, exec, x, y, z, compileSelector(level, plan), snapshot);
    }

    static List<Entity> selectEntitiesCompiled(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs,
            boolean snapshot
    ) {
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath) {
            if (cs.vanillaSelector == null) return List.of();
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(level, exec, x, y, z, 0f, 0f, 0,
                        CommandResultCallback.EMPTY);
                List<? extends Entity> found = cs.vanillaSelector.findEntities(css);
                if (found.isEmpty()) return List.of();
                return snapshot ? new ArrayList<>(found) : Collections.unmodifiableList(found);
            } catch (Exception e) {
                return List.of();
            }
        }

        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;

        switch (plan.base()) {
            case SELF -> {
                if (exec == null || (cs.worldLimited && exec.level() != level)) return List.of();
                return matchesFast(level, exec, ox, oy, oz, cs) ? List.of(exec) : List.of();
            }
            case NAMED_ENTITY -> {
                Entity target = findByNameOrUuid(level, plan.namedTarget());
                if (target == null) return List.of();
                return List.of(target);
            }
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) return List.of();
                List<Entity> matched = new ArrayList<>(players.size());
                for (int i = 0; i < players.size(); i++) {
                    ServerPlayer p = players.get(i);
                    if (matchesFast(level, p, ox, oy, oz, cs)) {
                        matched.add(p);
                    }
                }
                return finalizeSelection(matched, plan, ox, oy, oz);
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                EntityType<?> positiveType = cs.positiveType;
                List<Entity> matched = new ArrayList<>();
                if (cs.worldLimited || level.getServer() == null) {
                    collectMatchingEntitiesInLevel(level, positiveType, plan.requiredTags(), ox, oy, oz, cs, matched);
                } else {
                    for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                        collectMatchingEntitiesInLevel(searchLevel, positiveType, plan.requiredTags(), ox, oy, oz, cs, matched);
                    }
                }
                return finalizeSelection(matched, plan, ox, oy, oz);
            }
        }
        return List.of();
    }

    private static void collectMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            List<Entity> out
    ) {
        boolean handledByIndex = false;
        if (TurboConfig.isEntityIndexEnabled(searchLevel != null ? searchLevel.getServer() : null)) {
            EntityIndexAccess idx = EntityIndexRegistry.get(searchLevel);
            if (idx != null && idx.isActive()) {
                if (positiveType != null) {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    out.add(e);
                                }
                            }
                        }
                    }
                } else if (!cs.positiveTypeTags.isEmpty()) {
                    handledByIndex = true;
                    Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                    if (tagBucket == null || !tagBucket.isEmpty()) {
                        EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                        int typeGroupTotal = idx.countTypeGroupEntities(members);
                        if (typeGroupTotal > 0) {
                            if (tagBucket != null && tagBucket.size() <= typeGroupTotal) {
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                        out.add(e);
                                    }
                                }
                            } else {
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                            out.add(e);
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (!requiredTags.isEmpty()) {
                    Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    out.add(e);
                                }
                            }
                        }
                    }
                } else if (!cs.excludedTypes.isEmpty() || !cs.excludedTypeTags.isEmpty()) {
                    EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                    if (buckets != null) {
                        if (cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) {
                            Collection<Entity> singleBucket = null;
                            int nonExcluded = 0;
                            for (int i = 0; i < buckets.length; i++) {
                                if (!cs.isTypeExcluded(buckets[i].type())) {
                                    if (++nonExcluded == 1) {
                                        singleBucket = buckets[i].entities();
                                    } else {
                                        break;
                                    }
                                }
                            }
                            if (nonExcluded <= 1) {
                                handledByIndex = true;
                                if (singleBucket != null) {
                                    for (Entity e : singleBucket) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) out.add(e);
                                    }
                                }
                            }
                        } else {
                            handledByIndex = true;
                            for (int i = 0; i < buckets.length; i++) {
                                if (cs.isTypeExcluded(buckets[i].type())) continue;
                                for (Entity e : buckets[i].entities()) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) out.add(e);
                                }
                            }
                        }
                    } else {
                        handledByIndex = idx.forEachEntityExcludingTypes(
                                cs.typeExcludedPredicate,
                                cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY,
                                e -> {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) out.add(e);
                                    return true;
                                });
                    }
                }
            }
        }
        if (!handledByIndex) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                    out.add(e);
                }
            }
        }
        if (cs.hasDeltaBox && (positiveType == null || positiveType == /*? if >=26.3 {*/ net.minecraft.world.entity.EntityTypes.ENDER_DRAGON /*?} else {*/ /*EntityType.ENDER_DRAGON*/ /*?}*/)) {
            Collection<? extends Entity> parts = searchLevel.dragonParts();
            if (parts != null && !parts.isEmpty()) {
                for (Entity part : parts) {
                    if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                        out.add(part);
                    }
                }
            }
        }
    }

    private static int countMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            int remainingCap
    ) {
        if (remainingCap <= 0) return 0;
        int found = 0;
        boolean handledByIndex = false;
        if (TurboConfig.isEntityIndexEnabled(searchLevel != null ? searchLevel.getServer() : null)) {
            EntityIndexAccess idx = EntityIndexRegistry.get(searchLevel);
            if (idx != null && idx.isActive()) {
                if (positiveType != null) {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                } else if (!cs.positiveTypeTags.isEmpty()) {
                    handledByIndex = true;
                    Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                    if (tagBucket == null || !tagBucket.isEmpty()) {
                        EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                        int typeGroupTotal = idx.countTypeGroupEntities(members);
                        if (typeGroupTotal > 0) {
                            if (tagBucket != null && tagBucket.size() <= typeGroupTotal) {
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                        if (++found >= remainingCap) return found;
                                    }
                                }
                            } else {
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                            if (++found >= remainingCap) return found;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (!requiredTags.isEmpty()) {
                    Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                } else if (!cs.excludedTypes.isEmpty() || !cs.excludedTypeTags.isEmpty()) {
                    EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                    if (buckets != null) {
                        handledByIndex = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    } else {
                        int counted = idx.countEntitiesExcludingTypes(
                                cs.typeExcludedPredicate,
                                e -> e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs),
                                remainingCap);
                        if (counted >= 0) {
                            handledByIndex = true;
                            found = counted;
                            if (found >= remainingCap) return found;
                        }
                    }
                }
            }
        }
        if (!handledByIndex) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                    if (++found >= remainingCap) return found;
                }
            }
        }
        if (found < remainingCap && cs.hasDeltaBox && (positiveType == null || positiveType == /*? if >=26.3 {*/ net.minecraft.world.entity.EntityTypes.ENDER_DRAGON /*?} else {*/ /*EntityType.ENDER_DRAGON*/ /*?}*/)) {
            Collection<? extends Entity> parts = searchLevel.dragonParts();
            if (parts != null && !parts.isEmpty()) {
                for (Entity part : parts) {
                    if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                        if (++found >= remainingCap) return found;
                    }
                }
            }
        }
        return found;
    }

    static boolean matchesFast(ServerLevel level, Entity e, double x, double y, double z, CompiledSelector cs) {
        SelectorPlan plan = cs.plan;
        if (cs.positiveType != null && e.getType() != cs.positiveType) return false;
        if (!cs.excludedTypes.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.excludedTypes.size(); i++) {
                if (et == cs.excludedTypes.get(i)) return false;
            }
        }
        if (!cs.positiveTypeTags.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.positiveTypeTags.size(); i++) {
                if (!et.builtInRegistryHolder().is(cs.positiveTypeTags.get(i))) return false;
            }
        }
        if (!cs.excludedTypeTags.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.excludedTypeTags.size(); i++) {
                if (et.builtInRegistryHolder().is(cs.excludedTypeTags.get(i))) return false;
            }
        }
        if (cs.requireNoTags && !e.entityTags().isEmpty()) return false;
        if (cs.requireAnyTag && e.entityTags().isEmpty()) return false;
        if (cs.requiredTagsArr.length > 0) {
            Set<String> tags = e.entityTags();
            String[] reqs = cs.requiredTagsArr;
            for (int i = 0; i < reqs.length; i++) {
                if (!tags.contains(reqs[i])) return false;
            }
        }
        if (cs.excludedTagsArr.length > 0) {
            Set<String> tags = e.entityTags();
            String[] excs = cs.excludedTagsArr;
            for (int i = 0; i < excs.length; i++) {
                if (tags.contains(excs[i])) return false;
            }
        }
        if (cs.hasDeltaBox) {
            if (!e.getBoundingBox().intersects(
                    x + cs.boxMinX, y + cs.boxMinY, z + cs.boxMinZ,
                    x + cs.boxMaxX, y + cs.boxMaxY, z + cs.boxMaxZ)) {
                return false;
            }
        }
        if (plan.minDistance() != null || plan.maxDistance() != null) {
            double dx = e.getX() - x;
            double dy = e.getY() - y;
            double dz = e.getZ() - z;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (plan.minDistance() != null) {
                double min = plan.minDistance();
                if (distSq < min * min) return false;
            }
            if (plan.maxDistance() != null) {
                double max = plan.maxDistance();
                if (distSq > max * max) return false;
            }
        }
        if (cs.hasGamemodeFilter) {
            if (!(e instanceof ServerPlayer sp)) return false;
            GameType gt = sp.gameMode();
            if (gt == null || (cs.gamemodeAllowedMask & gamemodeBitForType(gt)) == 0) return false;
        }
        if (cs.hasPositiveTeam || cs.requireAnyTeam || !cs.excludedTeams.isEmpty()) {
            PlayerTeam team = e.getTeam();
            String tname = team == null ? "" : team.getName();
            if (cs.hasPositiveTeam && !tname.equals(cs.positiveTeam)) return false;
            if (cs.requireAnyTeam && tname.isEmpty()) return false;
            for (int i = 0; i < cs.excludedTeams.size(); i++) {
                if (tname.equals(cs.excludedTeams.get(i))) return false;
            }
        }
        if (cs.hasRotX) {
            float rot = Mth.wrapDegrees(e.getXRot());
            if (cs.rotXMin > cs.rotXMax) {
                if (rot < cs.rotXMin && rot > cs.rotXMax) return false;
            } else {
                if (rot < cs.rotXMin || rot > cs.rotXMax) return false;
            }
        }
        if (cs.hasRotY) {
            float rot = Mth.wrapDegrees(e.getYRot());
            if (cs.rotYMin > cs.rotYMax) {
                if (rot < cs.rotYMin && rot > cs.rotYMax) return false;
            } else {
                if (rot < cs.rotYMin || rot > cs.rotYMax) return false;
            }
        }
        if (cs.hasPositiveName || !cs.excludedNames.isEmpty()) {
            String ename = e.getName().getString();
            if (cs.hasPositiveName && !ename.equals(cs.positiveName)) return false;
            for (int i = 0; i < cs.excludedNames.size(); i++) {
                if (ename.equals(cs.excludedNames.get(i))) return false;
            }
        }
        if (cs.scoreFilterObjs.length > 0) {
            ServerScoreboard sb = level.getScoreboard();
            String[] objs = cs.scoreFilterObjs;
            ScoreRange[] ranges = cs.scoreFilterRanges;
            for (int i = 0; i < objs.length; i++) {
                Objective obj = ScoreRuntimeOps.getObjectiveCached(level, sb, objs[i]);
                if (obj == null) return false;
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(e, obj);
                if (info == null || !ranges[i].matches(info.value())) return false;
            }
        }
        if (!cs.nbtFilters.isEmpty()) {
            for (int i = 0; i < cs.nbtFilters.size(); i++) {
                FastNbtFilter f = cs.nbtFilters.get(i);
                boolean hit = f.predicate().test(e);
                if (f.negated() ? hit : !hit) return false;
            }
        }
        if (!cs.predicateFilters.isEmpty()) {
            for (int i = 0; i < cs.predicateFilters.size(); i++) {
                if (!PredicateRuntimeBridge.testSelectorPredicate(level, e, cs.predicateFilters.get(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<Entity> finalizeSelection(List<Entity> matched, SelectorPlan plan, double x, double y, double z) {
        if (matched.isEmpty()) return List.of();
        if (matched.size() > 1) {
            switch (plan.sort()) {
                case NEAREST -> matched.sort(Comparator.comparingDouble(e -> e.distanceToSqr(x, y, z)));
                case FURTHEST -> matched.sort(Comparator.comparingDouble((Entity e) -> e.distanceToSqr(x, y, z)).reversed());
                case RANDOM -> Collections.shuffle(matched);
                case ARBITRARY -> {}
            }
        }
        Integer limit = plan.limit();
        if (limit != null && matched.size() > limit) {
            return new ArrayList<>(matched.subList(0, Math.max(0, limit)));
        }
        return matched;
    }

    public static boolean hasAnyEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath || !cs.predicateFilters.isEmpty()) {
            return !selectEntitiesCompiled(level, exec, x, y, z, cs, false).isEmpty();
        }
        Integer limit = plan.limit();
        if (limit != null && limit <= 0) return false;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> exec != null && (!cs.worldLimited || exec.level() == level)
                    && matchesFast(level, exec, ox, oy, oz, cs);
            case NAMED_ENTITY -> findByNameOrUuid(level, plan.namedTarget()) != null;
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                for (int i = 0; i < players.size(); i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs)) yield true;
                }
                yield false;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    yield countMatchingEntitiesInLevel(level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, 1) > 0;
                }
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    if (countMatchingEntitiesInLevel(searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, 1) > 0) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    public static int countEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath || !cs.predicateFilters.isEmpty()) {
            return selectEntitiesCompiled(level, exec, x, y, z, cs, false).size();
        }
        Integer limit = plan.limit();
        int cap = (limit != null) ? Math.max(0, limit) : Integer.MAX_VALUE;
        if (cap == 0) return 0;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> (exec != null && (!cs.worldLimited || exec.level() == level)
                    && matchesFast(level, exec, ox, oy, oz, cs)) ? 1 : 0;
            case NAMED_ENTITY -> findByNameOrUuid(level, plan.namedTarget()) != null ? 1 : 0;
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                int count = 0;
                for (int i = 0; i < players.size(); i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs)) {
                        if (++count >= cap) yield cap;
                    }
                }
                yield count;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    yield countMatchingEntitiesInLevel(level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, cap);
                }
                int total = 0;
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    total += countMatchingEntitiesInLevel(searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, cap - total);
                    if (total >= cap) yield cap;
                }
                yield total;
            }
        };
    }

    public static Entity selectSingleEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        return selectSingleEntityCompiled(level, exec, x, y, z, resolveCompiledSelector(level, selectorPlanObj));
    }

    static Entity selectSingleEntityCompiled(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs
    ) {
        SelectorPlan plan = cs.plan;
        if (cs.fastPath && plan.base() == SelectorPlan.SelectorBase.SELF) {
            if (exec == null || (cs.worldLimited && exec.level() != level)) return null;
            double ox = cs.hasSelX ? cs.selX : x;
            double oy = cs.hasSelY ? cs.selY : y;
            double oz = cs.hasSelZ ? cs.selZ : z;
            return matchesFast(level, exec, ox, oy, oz, cs) ? exec : null;
        }
        List<Entity> list = selectEntitiesCompiled(level, exec, x, y, z, cs, false);
        return list.isEmpty() ? null : list.get(0);
    }

    @SuppressWarnings("unchecked")
    public static Entity resolveEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        return resolveEntityRefObj(entityRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    static Entity resolveEntityRefObj(
            Object entityRefObj,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (entityRefObj instanceof LinkedSingleSelectorRef linked) {
            return selectSingleEntityCompiled(level, exec, x, y, z, linked.compiled());
        }
        if (entityRefObj instanceof EntityRef ref) {
            return resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        }
        return null;
    }

    static List<Entity> resolveEntitiesObj(
            Object entityRefObj,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (entityRefObj instanceof LinkedSingleSelectorRef linked) {
            return selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), true);
        }
        if (entityRefObj instanceof EntityRef ref) {
            return resolveEntities(ref, level, exec, x, y, z, macroArgs, paramNames);
        }
        return List.of();
    }

    @SuppressWarnings("rawtypes")
    public static List resolveEntityRelation(
            ServerLevel level,
            Entity exec,
            Object relationObj,
            boolean snapshot
    ) {
        if (exec == null) return List.of();
        EntityRelation rel = (EntityRelation) relationObj;
        return switch (rel) {
            case PASSENGERS -> {
                List<Entity> ps = exec.getPassengers();
                if (ps.isEmpty()) yield List.of();
                yield snapshot ? new ArrayList<>(ps) : ps;
            }
            case VEHICLE -> {
                Entity v = exec.getVehicle();
                yield v == null ? List.of() : List.of(v);
            }
            case CONTROLLER -> {
                Entity c = exec.getControllingPassenger();
                yield c == null ? List.of() : List.of(c);
            }
            case OWNER -> {
                Entity o = (exec instanceof OwnableEntity oe) ? oe.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ORIGIN -> {
                Entity o = (exec instanceof TraceableEntity te) ? te.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ATTACKER -> {
                Entity a = (exec instanceof Attackable at) ? at.getLastAttacker() : null;
                yield a == null ? List.of() : List.of(a);
            }
            case TARGET -> {
                Entity t = (exec instanceof Targeting tg) ? tg.getTarget() : null;
                yield t == null ? List.of() : List.of(t);
            }
            case LEASHER -> {
                Entity l = (exec instanceof Leashable le) ? le.getLeashHolder() : null;
                yield l == null ? List.of() : List.of(l);
            }
        };
    }

    static Entity resolveEntityRef(
            EntityRef ref,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (ref) {
            case EntityRef.Self ignored -> exec;
            case EntityRef.EntityLocal ignored -> exec;
            case EntityRef.SingleSelector ss -> selectSingleEntity(level, exec, x, y, z, ss.selector());
            case EntityRef.MacroEntity me -> resolveMacroSingleEntity(
                    level, exec, x, y, z, resolveMacroEntityTarget(me, macroArgs, paramNames));
        };
    }

    static List<Entity> resolveEntities(
            EntityRef ref, ServerLevel level, Entity exec, double x, double y, double z,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec == null ? List.of() : List.of(exec);
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        }
        if (ref instanceof EntityRef.MacroEntity me) {
            return resolveMacroEntities(level, exec, x, y, z, resolveMacroEntityTarget(me, macroArgs, paramNames));
        }
        Entity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
    }

    private static String resolveMacroEntityTarget(
            EntityRef.MacroEntity me, Object[] macroArgs, List<String> paramNames
    ) {
        int idx = paramNames.indexOf(me.paramName());
        if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
            return null;
        }
        return NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
    }

    private static Entity resolveMacroSingleEntity(
            ServerLevel level, Entity exec, double x, double y, double z, String targetName
    ) {
        if (targetName == null || targetName.isEmpty()) return null;
        if (targetName.startsWith("@")) {
            try {
                StringReader reader = new StringReader(targetName);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead() || es.getMaxResults() > 1) return null;
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.size() == 1 ? found.get(0) : null;
            } catch (Exception ignored) {
                return null;
            }
        }
        return findByNameOrUuid(level, targetName);
    }

    private static List<Entity> resolveMacroEntities(
            ServerLevel level, Entity exec, double x, double y, double z, String targetName
    ) {
        if (targetName == null || targetName.isEmpty()) return List.of();
        if (targetName.startsWith("@")) {
            try {
                StringReader reader = new StringReader(targetName);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead()) return List.of();
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.isEmpty() ? List.of() : new ArrayList<>(found);
            } catch (Exception ignored) {
                return List.of();
            }
        }
        Entity e = findByNameOrUuid(level, targetName);
        return e == null ? List.of() : List.of(e);
    }

    static Entity findByNameOrUuid(ServerLevel level, String nameOrUuid) {
        if (level == null || nameOrUuid == null || nameOrUuid.isEmpty()) return null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (nameOrUuid.indexOf('-') > 0) {
            Optional<UUID> optUuid = caches.uuidParse.get(nameOrUuid);
            if (optUuid == null) {
                optUuid = caches.uuidParse.computeIfAbsent(nameOrUuid, s -> {
                    try {
                        return Optional.of(UUID.fromString(s));
                    } catch (IllegalArgumentException e) {
                        return Optional.empty();
                    }
                });
            }
            if (optUuid != null && optUuid.isPresent()) {
                UUID uuid = optUuid.get();
                Entity e = level.getEntity(uuid);
                if (e != null) return e;
                MinecraftServer server = level.getServer();
                if (server != null) {
                    Iterable<ServerLevel> allLevels = server.getAllLevels();
                    if (allLevels != null) {
                        for (ServerLevel other : allLevels) {
                            if (other != level) {
                                e = other.getEntity(uuid);
                                if (e != null) return e;
                            }
                        }
                    }
                }
                return null;
            }
        }
        MinecraftServer server = level.getServer();
        if (server != null && server.getPlayerList() != null) {
            ServerPlayer player = server.getPlayerList().getPlayerByName(nameOrUuid);
            if (player != null) return player;
        }
        return null;
    }
}
