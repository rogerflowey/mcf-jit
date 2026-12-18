package com.mcfjit.ir.interp;

import com.mcfjit.ir.model.*;

import java.util.*;

/**
 * Pure-Java simulated Minecraft world used by both {@link VanillaReferenceInterpreter}
 * and {@code MockRuntimeOps} for bit-exact differential equivalence testing and microbenchmarking.
 * <p>
 * Features:
 * <ul>
 *   <li>Type + Tag indexed entity buckets ({@code O(1)} lookup for {@code @e[type=...,tag=...]})</li>
 *   <li>3D integer block grid + block tags</li>
 *   <li>Dummy and criterion scoreboards with access counters</li>
 *   <li>Command storage NBT tree with full {@link CompiledPath} navigation</li>
 *   <li>Opaque action log + pluggable handler for barrier verification</li>
 * </ul>
 */
public final class MockWorld {

    public record OpaqueRecord(
            String rawText,
            String executorName,
            double x, double y, double z,
            float yaw, float pitch,
            String dimension,
            AnchorKind anchor
    ) {}

    @FunctionalInterface
    public interface OpaqueHandler {
        /**
         * Handles an opaque command, optionally reading/mutating {@code world},
         * and returning {@code int[]{success ? 1 : 0, result}}.
         */
        int[] execute(MockWorld world, OpaqueRecord record);
    }

    private int nextEntityId = 1;
    private final List<MockEntity> allEntities = new ArrayList<>();
    private final Map<Integer, MockEntity> byId = new HashMap<>();
    private final Map<String, List<MockEntity>> byType = new HashMap<>();
    private final Map<String, List<MockEntity>> byTag = new HashMap<>();
    private final Map<String, List<MockEntity>> byTypeAndTag = new HashMap<>();

    private final Map<Long, String> blocks = new HashMap<>();
    private final Map<String, Set<String>> blockTags = new HashMap<>();
    private final Map<Long, Map<String, String>> blockItemSlots = new HashMap<>();
    private final Set<Long> unloadedChunks = new HashSet<>();

    // objective -> (holderName -> value)
    private final Map<String, Map<String, Integer>> scores = new LinkedHashMap<>();
    private final Set<String> criterionObjectives = new LinkedHashSet<>();
    private final Set<String> enabledTriggers = new LinkedHashSet<>();

    private final Map<ResourceId, NbtValue.NbtCompound> storage = new LinkedHashMap<>();
    private final List<OpaqueRecord> opaqueLog = new ArrayList<>();
    private OpaqueHandler opaqueHandler;

    // Performance counters (excluded from semantic world equality)
    private long scoreMapAccessCount = 0;
    private long snapshotAllocCount = 0;

    // === PREDICATE IR V2 ===
    private long dayTime = 0L;
    private boolean raining = false;
    private boolean thundering = false;
    private final Map<Long, String> biomes = new HashMap<>();
    private final Map<String, Set<String>> biomeTags = new HashMap<>();
    private final Map<String, Set<String>> entityTypeTags = new HashMap<>();
    private final Map<Long, Integer> lightLevels = new HashMap<>();
    private final Map<Long, Boolean> skyVisibility = new HashMap<>();
    private final Set<Long> smokeyPositions = new HashSet<>();
    private java.util.Random rng = new java.util.Random(42L);
    private long rngCallCount = 0L;
    private java.util.function.BiPredicate<String, MockEntity> inlinePredicateHandler;

    public long dayTime() { return dayTime; }
    public void setDayTime(long dayTime) { this.dayTime = dayTime; }
    public boolean isRaining() { return raining; }
    public void setRaining(boolean raining) { this.raining = raining; }
    public boolean isThundering() { return thundering; }
    public void setThundering(boolean thundering) { this.thundering = thundering; }
    public void setBiome(int x, int y, int z, String biomeId) {
        biomes.put(packBlockPos(x, y, z), ResourceId.parse(biomeId).toString());
    }
    public String getBiome(int x, int y, int z) {
        return biomes.getOrDefault(packBlockPos(x, y, z), "minecraft:plains");
    }
    public void defineBiomeTag(String tagId, String... members) {
        Set<String> set = biomeTags.computeIfAbsent(ResourceId.parse(tagId).toString(), k -> new LinkedHashSet<>());
        for (String m : members) set.add(ResourceId.parse(m).toString());
    }
    public boolean matchesBiomes(double x, double y, double z, List<String> specs) {
        if (!isLoaded(x, y, z)) return false;
        String actual = getBiome((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        for (String s : specs) {
            if (s.startsWith("#")) {
                Set<String> members = biomeTags.get(ResourceId.parse(s.substring(1)).toString());
                if (members != null && members.contains(actual)) return true;
            } else if (actual.equals(ResourceId.parse(s).toString())) {
                return true;
            }
        }
        return false;
    }
    public void defineEntityTypeTag(String tagId, String... members) {
        Set<String> set = entityTypeTags.computeIfAbsent(ResourceId.parse(tagId).toString(), k -> new LinkedHashSet<>());
        for (String m : members) set.add(SelectorPlan.normalizeEntityType(m));
    }
    public boolean matchesEntityTypeSpec(MockEntity entity, com.mcfjit.ir.parser.PredicateLowerer.EntityTypeSpec spec) {
        if (entity == null) return false;
        String actual = entity.type();
        for (String t : spec.entityTypes()) {
            if (actual.equals(SelectorPlan.normalizeEntityType(t))) return true;
        }
        for (String tag : spec.entityTypeTags()) {
            Set<String> members = entityTypeTags.get(ResourceId.parse(tag).toString());
            if (members != null && members.contains(actual)) return true;
        }
        return false;
    }
    public boolean matchesBlockSet(double x, double y, double z, com.mcfjit.ir.parser.PredicateLowerer.BlockSetSpec spec) {
        if (!isLoaded(x, y, z)) return false;
        String actual = getBlock((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        if (spec.blockIds().isEmpty() && spec.blockTags().isEmpty()) {
            return true;
        }
        for (String id : spec.blockIds()) {
            if (actual.equals(ResourceId.parse(id).toString())) return true;
        }
        for (String tag : spec.blockTags()) {
            Set<String> members = blockTags.get(ResourceId.parse(tag).toString());
            if (members != null && members.contains(actual)) return true;
        }
        return false;
    }
    public void setLightLevel(int x, int y, int z, int level) {
        lightLevels.put(packBlockPos(x, y, z), level);
    }
    public int getLightLevel(double x, double y, double z) {
        if (!isLoaded(x, y, z)) return -1;
        return lightLevels.getOrDefault(packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)), 15);
    }
    public void setCanSeeSky(int x, int y, int z, boolean canSee) {
        skyVisibility.put(packBlockPos(x, y, z), canSee);
    }
    public boolean canSeeSky(double x, double y, double z) {
        return skyVisibility.getOrDefault(packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)), true);
    }
    public void setSmokey(int x, int y, int z, boolean smokey) {
        long key = packBlockPos(x, y, z);
        if (smokey) smokeyPositions.add(key);
        else smokeyPositions.remove(key);
    }
    public boolean isSmokey(double x, double y, double z, boolean expected) {
        if (!isLoaded(x, y, z)) return false;
        return smokeyPositions.contains(packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z))) == expected;
    }
    public void setRngSeed(long seed) {
        this.rng = new java.util.Random(seed);
        this.rngCallCount = 0L;
    }
    public float nextRandomFloat() {
        rngCallCount++;
        return rng.nextFloat();
    }
    public long rngCallCount() { return rngCallCount; }
    public void setInlinePredicateHandler(java.util.function.BiPredicate<String, MockEntity> handler) {
        this.inlinePredicateHandler = handler;
    }
    public boolean evalInlinePredicateFallback(String json, MockEntity exec) {
        return inlinePredicateHandler != null && inlinePredicateHandler.test(json, exec);
    }
    public static boolean matchesEntityFlags(MockEntity e, int reqMask, int expMask) {
        if (e == null) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_ON_GROUND) != 0
                && e.onGround() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_ON_GROUND) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_ON_FIRE) != 0
                && (e.onFire() > 0) != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_ON_FIRE) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SNEAKING) != 0
                && e.sneaking() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SNEAKING) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SPRINTING) != 0
                && e.sprinting() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SPRINTING) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SWIMMING) != 0
                && e.swimming() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_SWIMMING) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_FLYING) != 0
                && e.flying() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_FLYING) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_BABY) != 0
                && e.baby() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_BABY) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_IN_WATER) != 0
                && e.inWater() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_IN_WATER) != 0)) return false;
        if ((reqMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_FALL_FLYING) != 0
                && e.fallFlying() != ((expMask & com.mcfjit.ir.parser.PredicateLowerer.FLAG_FALL_FLYING) != 0)) return false;
        return true;
    }
    public static boolean matchesEntityNbt(MockEntity e, String snbt) {
        if (e == null || snbt == null) return false;
        try {
            NbtValue parsed = NbtValue.parseSnbt(snbt);
            if (!(parsed instanceof NbtValue.NbtCompound cmp)) return false;
            for (var entry : cmp.entries().entrySet()) {
                String k = entry.getKey();
                NbtValue want = entry.getValue();
                if ("OnGround".equals(k)) {
                    if (e.onGround() != want.asBoolean()) return false;
                } else if ("NoGravity".equals(k)) {
                    if (e.noGravity() != want.asBoolean()) return false;
                } else if ("Tags".equals(k) && want instanceof NbtValue.NbtList lt) {
                    for (NbtValue tv : lt.elements()) {
                        if (!e.hasTag(tv.asString())) return false;
                    }
                } else {
                    NbtValue actual = e.customData().get(k);
                    if (actual == null) return false;
                    if (actual instanceof NbtValue.NbtCompound ac && want instanceof NbtValue.NbtCompound wc) {
                        if (!ac.matchesFilter(wc.entries())) return false;
                    } else if (!actual.equals(want)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }
    public static boolean matchesPlayerGamemode(MockEntity e, int mask) {
        if (e == null || !"minecraft:player".equals(e.type())) return false;
        int bit = com.mcfjit.ir.parser.PredicateLowerer.gameModeBit(e.gameMode());
        return bit != 0 && (mask & bit) != 0;
    }
    public static boolean matchesEntityEffects(MockEntity e, List<String> effectIds) {
        if (e == null) return false;
        for (String id : effectIds) {
            if (!e.hasEffect(id)) return false;
        }
        return true;
    }

    // ---- Entity Management & Type+Tag Index ----

    public MockEntity spawnEntity(String type, String name, double x, double y, double z, String... initialTags) {
        MockEntity e = new MockEntity(nextEntityId++, type, name, x, y, z);
        for (String tag : initialTags) {
            e.addTagInternal(tag);
        }
        registerEntity(e);
        return e;
    }

    private void registerEntity(MockEntity e) {
        allEntities.add(e);
        byId.put(e.id(), e);
        byType.computeIfAbsent(e.type(), k -> new ArrayList<>()).add(e);
        for (String tag : e.tags()) {
            byTag.computeIfAbsent(tag, k -> new ArrayList<>()).add(e);
            byTypeAndTag.computeIfAbsent(typeTagKey(e.type(), tag), k -> new ArrayList<>()).add(e);
        }
    }

    public MockEntity entityById(int id) {
        return byId.get(id);
    }

    /**
     * Resolves {@code execute on <relation>} from {@code exec}.
     */
    public List<MockEntity> resolveEntityRelation(MockEntity exec, EntityRelation relation, boolean snapshot) {
        if (exec == null || !exec.alive()) return List.of();
        if (relation == EntityRelation.PASSENGERS) {
            List<Integer> pids = exec.passengerIds();
            if (pids.isEmpty()) return List.of();
            if (snapshot) snapshotAllocCount++;
            List<MockEntity> out = new ArrayList<>(pids.size());
            for (int pid : pids) {
                MockEntity p = byId.get(pid);
                if (p != null && p.alive()) out.add(p);
            }
            return out;
        }
        int targetId = switch (relation) {
            case VEHICLE -> exec.vehicleId();
            case OWNER -> exec.ownerId();
            case ATTACKER -> exec.attackerId();
            case TARGET -> exec.targetId();
            case ORIGIN -> exec.originId();
            case LEASHER -> exec.leasherId();
            case CONTROLLER -> exec.controllerId();
            case PASSENGERS -> -1;
        };
        if (targetId < 0) return List.of();
        MockEntity target = byId.get(targetId);
        return (target != null && target.alive()) ? List.of(target) : List.of();
    }

    public boolean addEntityTag(MockEntity e, String tag) {
        if (!e.addTagInternal(tag)) return false;
        byTag.computeIfAbsent(tag, k -> new ArrayList<>()).add(e);
        byTypeAndTag.computeIfAbsent(typeTagKey(e.type(), tag), k -> new ArrayList<>()).add(e);
        return true;
    }

    public boolean removeEntityTag(MockEntity e, String tag) {
        if (!e.removeTagInternal(tag)) return false;
        List<MockEntity> tList = byTag.get(tag);
        if (tList != null) tList.remove(e);
        List<MockEntity> ttList = byTypeAndTag.get(typeTagKey(e.type(), tag));
        if (ttList != null) ttList.remove(e);
        return true;
    }

    private static String typeTagKey(String type, String tag) {
        return type + "|" + tag;
    }

    public List<MockEntity> allEntities() {
        return Collections.unmodifiableList(allEntities);
    }

    /**
     * Selects entities matching {@code plan}. When {@code snapshot == false} and the selector
     * matches an exact indexed bucket (e.g. {@code @e[type=item_display,tag=bone]} with no extra filters),
     * returns the indexed bucket directly with ZERO allocation!
     */
    public List<MockEntity> selectEntities(
            SelectorPlan plan,
            MockEntity self,
            double originX,
            double originY,
            double originZ,
            boolean snapshot
    ) {
        if (plan.base() == SelectorPlan.SelectorBase.SELF) {
            if (self == null || !self.alive()) return List.of();
            if (!matchesFilters(self, plan, originX, originY, originZ)) return List.of();
            return List.of(self);
        }

        // Fast O(1) indexed bucket path: exact type + single required tag, no extra filters, arbitrary sort
        if (plan.base() == SelectorPlan.SelectorBase.ALL_ENTITIES
                && plan.entityType() != null && !plan.entityTypeNegated()
                && plan.requiredTags().size() == 1
                && plan.excludedTags().isEmpty()
                && plan.minDistance() == null && plan.maxDistance() == null
                && plan.scoreFilters().isEmpty()
                && plan.namedTarget() == null
                && plan.limit() == null
                && plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) {
            String tag = plan.requiredTags().iterator().next();
            List<MockEntity> bucket = byTypeAndTag.get(typeTagKey(plan.entityType(), tag));
            if (bucket == null || bucket.isEmpty()) return List.of();
            if (!snapshot) {
                return bucket; // Zero-allocation direct bucket iteration!
            }
            snapshotAllocCount++;
            return new ArrayList<>(bucket);
        }

        // Narrow candidate pool via available indexes
        List<MockEntity> candidates;
        if (plan.entityType() != null && !plan.entityTypeNegated() && !plan.requiredTags().isEmpty()) {
            String firstTag = plan.requiredTags().iterator().next();
            candidates = byTypeAndTag.getOrDefault(typeTagKey(plan.entityType(), firstTag), List.of());
        } else if (plan.entityType() != null && !plan.entityTypeNegated()) {
            candidates = byType.getOrDefault(plan.entityType(), List.of());
        } else if (plan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                || plan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                || plan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
            candidates = byType.getOrDefault("minecraft:player", List.of());
        } else if (!plan.requiredTags().isEmpty()) {
            String firstTag = plan.requiredTags().iterator().next();
            candidates = byTag.getOrDefault(firstTag, List.of());
        } else {
            candidates = allEntities;
        }

        if (snapshot) snapshotAllocCount++;
        List<MockEntity> matched = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            MockEntity e = candidates.get(i);
            if (!e.alive()) continue;
            if (matchesFilters(e, plan, originX, originY, originZ)) {
                matched.add(e);
            }
        }

        if (plan.sort() == SelectorPlan.SelectorSort.NEAREST) {
            matched.sort(Comparator.comparingDouble(e -> e.distanceSquared(originX, originY, originZ)));
        } else if (plan.sort() == SelectorPlan.SelectorSort.FURTHEST) {
            matched.sort((a, b) -> Double.compare(
                    b.distanceSquared(originX, originY, originZ),
                    a.distanceSquared(originX, originY, originZ)));
        }

        if (plan.limit() != null && matched.size() > plan.limit()) {
            return new ArrayList<>(matched.subList(0, plan.limit()));
        }
        return matched;
    }

    private boolean matchesFilters(MockEntity e, SelectorPlan plan, double ox, double oy, double oz) {
        if (plan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                || plan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                || plan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
            if (!e.type().equals("minecraft:player")) return false;
        }
        if (plan.namedTarget() != null && !e.name().equals(plan.namedTarget())) {
            return false;
        }
        if (plan.entityType() != null) {
            boolean eq = e.type().equals(plan.entityType());
            if (plan.entityTypeNegated() ? eq : !eq) return false;
        }
        for (String req : plan.requiredTags()) {
            if (!e.hasTag(req)) return false;
        }
        for (String exc : plan.excludedTags()) {
            if (e.hasTag(exc)) return false;
        }
        if (plan.minDistance() != null || plan.maxDistance() != null) {
            double d2 = e.distanceSquared(ox, oy, oz);
            if (plan.minDistance() != null && d2 < plan.minDistance() * plan.minDistance()) return false;
            if (plan.maxDistance() != null && d2 > plan.maxDistance() * plan.maxDistance()) return false;
        }
        if (!plan.scoreFilters().isEmpty()) {
            for (var sf : plan.scoreFilters().entrySet()) {
                Integer val = getScoreRaw(e.name(), sf.getKey());
                if (val == null || !sf.getValue().matches(val)) return false;
            }
        }
        return true;
    }

    // ---- Blocks ----

    private static long packBlockPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    public void setBlock(int x, int y, int z, String blockId) {
        String norm = ResourceId.parse(blockId).toString();
        if (norm.equals("minecraft:air")) {
            blocks.remove(packBlockPos(x, y, z));
        } else {
            blocks.put(packBlockPos(x, y, z), norm);
        }
    }

    public String getBlock(int x, int y, int z) {
        return blocks.getOrDefault(packBlockPos(x, y, z), "minecraft:air");
    }

    public void defineBlockTag(String tagId, String... memberBlocks) {
        Set<String> set = blockTags.computeIfAbsent(ResourceId.parse(tagId).toString(), k -> new LinkedHashSet<>());
        for (String b : memberBlocks) set.add(ResourceId.parse(b).toString());
    }

    public boolean matchesBlock(double x, double y, double z, BlockMatcher matcher) {
        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(z);
        String actual = getBlock(bx, by, bz);
        if (matcher.isTag()) {
            Set<String> members = blockTags.get(matcher.blockId().toString());
            return members != null && members.contains(actual);
        }
        return actual.equals(matcher.blockId().toString());
    }

    public void setBlockItemSlot(int x, int y, int z, String slot, String itemId) {
        long key = packBlockPos(x, y, z);
        if (itemId == null) {
            Map<String, String> m = blockItemSlots.get(key);
            if (m != null) m.remove(slot);
        } else {
            blockItemSlots.computeIfAbsent(key, k -> new LinkedHashMap<>())
                    .put(slot, ResourceId.parse(itemId).toString());
        }
    }

    public int countBlockItems(double x, double y, double z, String slotSpec, String itemPred) {
        long key = packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        return MockEntity.countMatchingItemsInMap(blockItemSlots.get(key), slotSpec, itemPred);
    }

    private static long packChunk(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    public void setChunkLoaded(int chunkX, int chunkZ, boolean loaded) {
        long k = packChunk(chunkX, chunkZ);
        if (loaded) unloadedChunks.remove(k);
        else unloadedChunks.add(k);
    }

    public boolean isLoaded(double x, double y, double z) {
        int cx = ((int) Math.floor(x)) >> 4;
        int cz = ((int) Math.floor(z)) >> 4;
        return !unloadedChunks.contains(packChunk(cx, cz));
    }

    public boolean enableTrigger(String holder, String objective) {
        return enabledTriggers.add(holder + "|" + objective);
    }

    public boolean isTriggerEnabled(String holder, String objective) {
        return enabledTriggers.contains(holder + "|" + objective);
    }

    // ---- Scoreboards ----

    public void markCriterionObjective(String objective) {
        criterionObjectives.add(objective);
    }

    public boolean isCriterionObjective(String objective) {
        return criterionObjectives.contains(objective);
    }

    public boolean hasScore(String holder, String objective) {
        scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap != null && objMap.containsKey(holder);
    }

    public Integer getScoreRaw(String holder, String objective) {
        scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap == null ? null : objMap.get(holder);
    }

    public int getScore(String holder, String objective) {
        Integer v = getScoreRaw(holder, objective);
        return v == null ? 0 : v;
    }

    public void setScore(String holder, String objective, int value) {
        scoreMapAccessCount++;
        scores.computeIfAbsent(objective, k -> new LinkedHashMap<>()).put(holder, value);
    }

    public boolean resetScore(String holder, String objective) {
        scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap != null && objMap.remove(holder) != null;
    }

    public long scoreMapAccessCount() { return scoreMapAccessCount; }
    public void resetPerfCounters() {
        scoreMapAccessCount = 0;
        snapshotAllocCount = 0;
        for (MockEntity e : allEntities) e.resetDirtySyncCount();
    }
    public long snapshotAllocCount() { return snapshotAllocCount; }

    // ---- Command Storage (CompiledPath traversal) ----

    public NbtValue.NbtCompound getOrCreateStorage(ResourceId ns) {
        return storage.computeIfAbsent(ns, k -> new NbtValue.NbtCompound());
    }

    public NbtValue getStoragePath(ResourceId ns, CompiledPath path) {
        NbtValue.NbtCompound root = storage.get(ns);
        if (root == null) return null;
        return readPath(root, path);
    }

    public boolean storagePathExists(ResourceId ns, CompiledPath path) {
        return getStoragePath(ns, path) != null;
    }

    public void setStoragePath(ResourceId ns, CompiledPath path, NbtValue value) {
        NbtValue.NbtCompound root = getOrCreateStorage(ns);
        if (path.isEmpty()) {
            if (value instanceof NbtValue.NbtCompound cmp) {
                storage.put(ns, cmp.deepCopy());
            }
            return;
        }
        writePath(root, path, value.deepCopy(), StorageOpKind.SET);
    }

    public boolean modifyStoragePath(ResourceId ns, CompiledPath path, StorageOpKind op, NbtValue value) {
        NbtValue.NbtCompound root = getOrCreateStorage(ns);
        if (op == StorageOpKind.REMOVE) {
            return removePath(root, path);
        }
        if (path.isEmpty()) {
            if (op == StorageOpKind.MERGE && value instanceof NbtValue.NbtCompound cmp) {
                root.mergeFrom(cmp);
                return true;
            }
            if (op == StorageOpKind.SET && value instanceof NbtValue.NbtCompound cmp) {
                storage.put(ns, cmp.deepCopy());
                return true;
            }
            return false;
        }
        return writePath(root, path, value.deepCopy(), op);
    }

    public static NbtValue readPath(NbtValue root, CompiledPath path) {
        NbtValue cur = root;
        for (CompiledPath.PathSegment seg : path.segments()) {
            if (cur == null) return null;
            switch (seg) {
                case CompiledPath.PathSegment.FieldKey fk -> {
                    if (cur instanceof NbtValue.NbtCompound cmp) cur = cmp.get(fk.key());
                    else return null;
                }
                case CompiledPath.PathSegment.Index idx -> {
                    if (cur instanceof NbtValue.NbtList l) {
                        int i = idx.index() < 0 ? l.size() + idx.index() : idx.index();
                        cur = (i >= 0 && i < l.size()) ? l.get(i) : null;
                    } else return null;
                }
                case CompiledPath.PathSegment.FilteredCompound fc -> {
                    if (!(cur instanceof NbtValue.NbtCompound cmp && cmp.matchesFilter(fc.filter()))) return null;
                }
                case CompiledPath.PathSegment.FilteredList fl -> {
                    if (cur instanceof NbtValue.NbtList l) {
                        NbtValue found = null;
                        for (NbtValue elem : l.elements()) {
                            if (elem instanceof NbtValue.NbtCompound c && c.matchesFilter(fl.filter())) {
                                found = c;
                                break;
                            }
                        }
                        cur = found;
                    } else return null;
                }
                case CompiledPath.PathSegment.AllElements ignored -> {
                    if (!(cur instanceof NbtValue.NbtList l && !l.elements().isEmpty())) return null;
                }
            }
        }
        return cur;
    }

    private static boolean writePath(NbtValue.NbtCompound root, CompiledPath path, NbtValue value, StorageOpKind op) {
        List<CompiledPath.PathSegment> segs = path.segments();
        NbtValue cur = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof NbtValue.NbtCompound cmp)) return false;
                NbtValue next = cmp.get(fk.key());
                if (next == null) {
                    next = (segs.get(i + 1) instanceof CompiledPath.PathSegment.Index)
                            ? new NbtValue.NbtList()
                            : new NbtValue.NbtCompound();
                    cmp.put(fk.key(), next);
                }
                cur = next;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx && cur instanceof NbtValue.NbtList l) {
                int k = idx.index() < 0 ? l.size() + idx.index() : idx.index();
                if (k < 0 || k >= l.size()) return false;
                cur = l.get(k);
            } else {
                return false;
            }
        }

        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && cur instanceof NbtValue.NbtCompound cmp) {
            return switch (op) {
                case SET -> { cmp.put(fk.key(), value); yield true; }
                case MERGE -> {
                    NbtValue ex = cmp.get(fk.key());
                    if (ex instanceof NbtValue.NbtCompound ec && value instanceof NbtValue.NbtCompound vc) {
                        ec.mergeFrom(vc);
                    } else {
                        cmp.put(fk.key(), value);
                    }
                    yield true;
                }
                case APPEND -> {
                    NbtValue ex = cmp.get(fk.key());
                    NbtValue.NbtList list;
                    if (ex instanceof NbtValue.NbtList l) list = l;
                    else { list = new NbtValue.NbtList(); cmp.put(fk.key(), list); }
                    list.add(value);
                    yield true;
                }
                case PREPEND -> {
                    NbtValue ex = cmp.get(fk.key());
                    NbtValue.NbtList list;
                    if (ex instanceof NbtValue.NbtList l) list = l;
                    else { list = new NbtValue.NbtList(); cmp.put(fk.key(), list); }
                    list.mutableElements().add(0, value);
                    yield true;
                }
                default -> false;
            };
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && cur instanceof NbtValue.NbtList l) {
            int k = idx.index() < 0 ? l.size() + idx.index() : idx.index();
            if (k < 0 || k >= l.size()) return false;
            l.mutableElements().set(k, value);
            return true;
        }
        return false;
    }

    private static boolean removePath(NbtValue.NbtCompound root, CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) return false;
        NbtValue cur = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            if (segs.get(i) instanceof CompiledPath.PathSegment.FieldKey fk && cur instanceof NbtValue.NbtCompound cmp) {
                cur = cmp.get(fk.key());
            } else {
                return false;
            }
            if (cur == null) return false;
        }
        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && cur instanceof NbtValue.NbtCompound cmp) {
            return cmp.remove(fk.key()) != null;
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && cur instanceof NbtValue.NbtList l) {
            int k = idx.index() < 0 ? l.size() + idx.index() : idx.index();
            if (k >= 0 && k < l.size()) {
                l.mutableElements().remove(k);
                return true;
            }
        }
        return false;
    }

    // ---- Opaque Action Log & Hook ----

    public void setOpaqueHandler(OpaqueHandler handler) {
        this.opaqueHandler = handler;
    }

    public int[] recordOpaque(OpaqueRecord rec) {
        opaqueLog.add(rec);
        if (opaqueHandler != null) {
            return opaqueHandler.execute(this, rec);
        }
        return new int[]{1, 1};
    }

    public List<OpaqueRecord> opaqueLog() {
        return Collections.unmodifiableList(opaqueLog);
    }

    // ---- Deep Copy & Bit-Exact Semantic Equivalence Check ----

    public MockWorld deepCopy() {
        MockWorld copy = new MockWorld();
        copy.nextEntityId = this.nextEntityId;
        for (MockEntity e : this.allEntities) {
            copy.registerEntity(e.deepCopy());
        }
        copy.blocks.putAll(this.blocks);
        for (var e : this.blockTags.entrySet()) {
            copy.blockTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        }
        for (var e : this.blockItemSlots.entrySet()) {
            copy.blockItemSlots.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        copy.unloadedChunks.addAll(this.unloadedChunks);
        for (var e : this.scores.entrySet()) {
            copy.scores.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        copy.criterionObjectives.addAll(this.criterionObjectives);
        copy.enabledTriggers.addAll(this.enabledTriggers);
        for (var e : this.storage.entrySet()) {
            copy.storage.put(e.getKey(), e.getValue().deepCopy());
        }
        copy.opaqueLog.addAll(this.opaqueLog);
        copy.opaqueHandler = this.opaqueHandler;
        // === PREDICATE IR V2 ===
        copy.dayTime = this.dayTime;
        copy.raining = this.raining;
        copy.thundering = this.thundering;
        copy.biomes.putAll(this.biomes);
        for (var e : this.biomeTags.entrySet()) copy.biomeTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        for (var e : this.entityTypeTags.entrySet()) copy.entityTypeTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        copy.lightLevels.putAll(this.lightLevels);
        copy.skyVisibility.putAll(this.skyVisibility);
        copy.smokeyPositions.addAll(this.smokeyPositions);
        copy.inlinePredicateHandler = this.inlinePredicateHandler;
        return copy;
    }

    /**
     * Verifies bit-for-bit semantic equivalence between two worlds (scores, storage, entities,
     * blocks, and opaque execution records — ignoring performance counters like {@code dirtySyncCount}).
     */
    public void assertEquivalentTo(MockWorld other) {
        // 1. Scoreboards (strip empty objective maps)
        Map<String, Map<String, Integer>> s1 = normalizedScores(this.scores);
        Map<String, Map<String, Integer>> s2 = normalizedScores(other.scores);
        if (!s1.equals(s2)) {
            throw new AssertionError("Scoreboards differ!\nExpected: " + s1 + "\nActual:   " + s2);
        }

        // 2. Storage
        if (!this.storage.equals(other.storage)) {
            throw new AssertionError("Storage differs!\nExpected: " + this.storage + "\nActual:   " + other.storage);
        }

        // 3. Blocks
        if (!this.blocks.equals(other.blocks)) {
            throw new AssertionError("Blocks differ!\nExpected: " + this.blocks + "\nActual:   " + other.blocks);
        }

        // 4. Entities
        if (this.allEntities.size() != other.allEntities.size()) {
            throw new AssertionError("Entity count differs: expected " + this.allEntities.size()
                    + ", actual " + other.allEntities.size());
        }
        for (int i = 0; i < this.allEntities.size(); i++) {
            MockEntity a = this.allEntities.get(i);
            MockEntity b = other.allEntities.get(i);
            if (!a.semanticallyEquals(b)) {
                throw new AssertionError("Entity #" + i + " differs!\nExpected: " + a + "\nActual:   " + b);
            }
        }

        // 5. Opaque Log & Triggers & Block Slots
        if (!this.opaqueLog.equals(other.opaqueLog)) {
            throw new AssertionError("Opaque log differs!\nExpected: " + this.opaqueLog + "\nActual:   " + other.opaqueLog);
        }
        if (!this.enabledTriggers.equals(other.enabledTriggers)) {
            throw new AssertionError("Enabled triggers differ!\nExpected: " + this.enabledTriggers + "\nActual:   " + other.enabledTriggers);
        }
        if (!this.blockItemSlots.equals(other.blockItemSlots)) {
            throw new AssertionError("Block item slots differ!\nExpected: " + this.blockItemSlots + "\nActual:   " + other.blockItemSlots);
        }
    }

    private static Map<String, Map<String, Integer>> normalizedScores(Map<String, Map<String, Integer>> raw) {
        Map<String, Map<String, Integer>> out = new TreeMap<>();
        for (var e : raw.entrySet()) {
            if (!e.getValue().isEmpty()) {
                out.put(e.getKey(), new TreeMap<>(e.getValue()));
            }
        }
        return out;
    }
}
