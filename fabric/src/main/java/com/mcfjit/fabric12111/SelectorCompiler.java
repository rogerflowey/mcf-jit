package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.GameType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Package-private selector parser/compiler extracted from {@link SelectorRuntimeOps}:
 * translates {@link SelectorPlan} IR descriptors into immutable {@link SelectorRuntimeOps.CompiledSelector}
 * instances and compiles fast direct-field {@link FastNbtFilter} predicates.
 */
final class SelectorCompiler {

    record FastNbtFilter(boolean negated, Predicate<Entity> predicate) {}

    static final FastNbtFilter[] EMPTY_NBT_FILTERS = new FastNbtFilter[0];

    private SelectorCompiler() {}

    static int gamemodeBitForName(String name) {
        return switch (name) {
            case "survival" -> 1 << 0;
            case "creative" -> 1 << 1;
            case "adventure" -> 1 << 2;
            case "spectator" -> 1 << 3;
            default -> 0;
        };
    }

    static int gamemodeBitForType(GameType gt) {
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

    private static int[] parseNonNegativeIntRange(String v) {
        try {
            int dots = v.indexOf("..");
            int lo, hi;
            if (dots < 0) {
                int n = Integer.parseInt(v);
                if (n < 0) return null;
                lo = n;
                hi = n;
            } else {
                String loStr = v.substring(0, dots).trim();
                String hiStr = v.substring(dots + 2).trim();
                if (loStr.isEmpty() && hiStr.isEmpty()) return null;
                lo = loStr.isEmpty() ? Integer.MIN_VALUE : Integer.parseInt(loStr);
                hi = hiStr.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(hiStr);
                if ((!loStr.isEmpty() && lo < 0) || (!hiStr.isEmpty() && hi < 0) || lo > hi) return null;
            }
            return new int[]{lo, hi};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static SelectorRuntimeOps.CompiledSelector buildCompiledSelector(ServerRuntimeCaches caches, SelectorPlan plan) {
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
        boolean hasLevelFilter = false;
        int levelMin = 0;
        int levelMax = Integer.MAX_VALUE;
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
                                        var tid = caches.parseMcIdCached(v.substring(2).trim());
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
                                        var tid = caches.parseMcIdCached(v.substring(1).trim());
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
                                        var tid = caches.parseMcIdCached(norm);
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
                                        var tid = caches.parseMcIdCached(norm);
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
                            case "level" -> {
                                if (hasLevelFilter) {
                                    needsVanilla = true;
                                } else {
                                    int[] mm = parseNonNegativeIntRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else {
                                        hasLevelFilter = true;
                                        levelMin = mm[0];
                                        levelMax = mm[1];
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
                return new SelectorRuntimeOps.CompiledSelector(plan, false, es.isWorldLimited(), null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, 0, Integer.MAX_VALUE,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), es);
            } catch (Exception e) {
                return new SelectorRuntimeOps.CompiledSelector(plan, false, false, null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, 0, Integer.MAX_VALUE,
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
        return new SelectorRuntimeOps.CompiledSelector(plan, true, worldLimited, positiveType,
                excludedTypes.isEmpty() ? List.of() : List.copyOf(excludedTypes),
                positiveTypeTags.isEmpty() ? List.of() : List.copyOf(positiveTypeTags),
                excludedTypeTags.isEmpty() ? List.of() : List.copyOf(excludedTypeTags),
                requireNoTags, requireAnyTag,
                hasPositiveName, positiveName, excludedNames.isEmpty() ? List.of() : List.copyOf(excludedNames),
                hasGamemodeFilter, gamemodeAllowedMask,
                hasLevelFilter, levelMin, levelMax,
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
        for (String key : NbtRuntimeOps.compoundKeys(cmp)) {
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
                final String singleKey = NbtRuntimeOps.compoundKeys(rem).iterator().next();
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateSingle(e, rem, singleKey));
            } else {
                final Set<String> wantedKeys = Set.copyOf(NbtRuntimeOps.compoundKeys(rem));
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
                byte bv = NbtRuntimeOps.tagByte(bt);
                if (bv == 1) yield Entity::onGround;
                if (bv == 0) yield e -> !e.onGround();
                yield e -> false;
            }
            case "Invulnerable" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = NbtRuntimeOps.tagByte(bt);
                if (bv == 1) yield Entity::isInvulnerable;
                if (bv == 0) yield e -> !e.isInvulnerable();
                yield e -> false;
            }
            case "NoGravity" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::isNoGravity : e -> false;
            case "Silent" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::isSilent : e -> false;
            case "Glowing" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::hasGlowingTag : e -> false;
            case "Fire" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = NbtRuntimeOps.tagShort(st);
                yield e -> (short) e.getRemainingFireTicks() == want;
            }
            case "Air" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = NbtRuntimeOps.tagShort(st);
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
                    reqSet.add(NbtRuntimeOps.tagString(st));
                }
                String[] reqTags = reqSet.toArray(String[]::new);
                yield e -> {
                    Set<String> tags = e.getTags();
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
}
