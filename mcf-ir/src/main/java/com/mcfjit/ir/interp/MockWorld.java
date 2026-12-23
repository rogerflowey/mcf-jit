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

    @FunctionalInterface
    public interface ShadowSpillInterceptor {
        /**
         * Invoked before any scoreboard read/write/reset on {@code world} for {@code objective}
         * (or {@code null} when affecting all objectives), mirroring {@code MixinScoreboard}.
         */
        void onScoreAccess(MockWorld world, String objective);
    }

    private static final class SharedState {
        int nextEntityId = 1;
        final List<MockEntity> allEntities = new ArrayList<>();
        final Map<Integer, MockEntity> byId = new HashMap<>();
        final Map<String, List<MockEntity>> byType = new HashMap<>();
        final Map<String, List<MockEntity>> byTag = new HashMap<>();
        final Map<String, List<MockEntity>> byTypeAndTag = new HashMap<>();

        final Map<String, Set<String>> blockTags = new HashMap<>();
        final Map<String, Set<String>> fluidTags = new HashMap<>();
        final Map<String, Map<String, Integer>> scores = new LinkedHashMap<>();
        final Set<String> criterionObjectives = new LinkedHashSet<>();
        final Set<String> enabledTriggers = new LinkedHashSet<>();
        final Set<String> readOnlyObjectives = new HashSet<>();
        final Set<String> missingObjectives = new HashSet<>();

        final Map<ResourceId, NbtValue.NbtCompound> storage = new LinkedHashMap<>();
        final List<OpaqueRecord> opaqueLog = new ArrayList<>();
        OpaqueHandler opaqueHandler;

        final Map<String, Set<String>> biomeTags = new HashMap<>();
        final Map<ResourceId, int[]> bossbars = new LinkedHashMap<>();
        final Map<String, Set<String>> teams = new LinkedHashMap<>();
        final Map<String, Long> scheduledFunctions = new LinkedHashMap<>();
        long dayTime = 1000L;
        long gameTime = 1000L;
        long randomState = 0x5DEECE66DL;
        final Map<String, Long> randomSeqStates = new LinkedHashMap<>();

        long scoreMapAccessCount = 0;
        long snapshotAllocCount = 0;

        boolean raining = false;
        boolean thundering = false;
        final Map<String, Set<String>> entityTypeTags = new HashMap<>();
        java.util.Random rng = new java.util.Random(42L);
        long rngCallCount = 0L;
        java.util.function.BiPredicate<String, MockEntity> inlinePredicateHandler;

        final Map<String, MockWorld> dimensions = new LinkedHashMap<>();
        final Map<String, Double> customCoordScales = new LinkedHashMap<>();

        // Stage 3B: Shadow Spill Frame sentinel & interceptor (mirrors MixinScoreboard on ServerScoreboard)
        Object activeSpillState;
        ShadowSpillInterceptor shadowSpillInterceptor;
    }

    private final SharedState shared;
    private final String dimensionId;

    // Server-wide shared views (aliased to shared.*)
    private final List<MockEntity> allEntities;
    private final Map<Integer, MockEntity> byId;
    private final Map<String, List<MockEntity>> byType;
    private final Map<String, List<MockEntity>> byTag;
    private final Map<String, List<MockEntity>> byTypeAndTag;

    private final Map<String, Set<String>> blockTags;
    private final Map<String, Set<String>> fluidTags;
    private final Map<String, Map<String, Integer>> scores;
    private final Set<String> criterionObjectives;
    private final Set<String> enabledTriggers;
    private final Set<String> readOnlyObjectives;
    private final Set<String> missingObjectives;

    private final Map<ResourceId, NbtValue.NbtCompound> storage;
    private final List<OpaqueRecord> opaqueLog;
    private final Map<String, Set<String>> biomeTags;
    private final Map<ResourceId, int[]> bossbars;
    private final Map<String, Set<String>> teams;
    private final Map<String, Long> scheduledFunctions;
    private final Map<String, Long> randomSeqStates;
    private final Map<String, Set<String>> entityTypeTags;

    // Per-dimension world state (distinct for each dimension subview!)
    private final Map<Long, String> blocks = new HashMap<>();
    private final Map<Long, Map<String, String>> blockProps = new HashMap<>();
    private final Map<Long, String> fluids = new HashMap<>();
    private final Map<Long, Map<String, String>> fluidProps = new HashMap<>();
    private final Map<Long, Map<String, String>> blockItemSlots = new HashMap<>();
    private final Set<Long> unloadedChunks = new HashSet<>();
    private final Map<Long, NbtValue.NbtCompound> blockData = new HashMap<>();
    private final Map<Long, String> biomes = new HashMap<>();
    private final Map<Long, Integer> heightmapOverrides = new HashMap<>();
    private final Map<Long, Integer> lightLevels = new HashMap<>();
    private final Map<Long, Boolean> skyVisibility = new HashMap<>();
    private final Set<Long> smokeyPositions = new HashSet<>();

    public MockWorld() {
        this(new SharedState(), "minecraft:overworld");
    }

    private MockWorld(SharedState shared, String dimensionId) {
        this.shared = shared;
        this.dimensionId = dimensionId;
        this.allEntities = shared.allEntities;
        this.byId = shared.byId;
        this.byType = shared.byType;
        this.byTag = shared.byTag;
        this.byTypeAndTag = shared.byTypeAndTag;
        this.blockTags = shared.blockTags;
        this.fluidTags = shared.fluidTags;
        this.scores = shared.scores;
        this.criterionObjectives = shared.criterionObjectives;
        this.enabledTriggers = shared.enabledTriggers;
        this.readOnlyObjectives = shared.readOnlyObjectives;
        this.missingObjectives = shared.missingObjectives;
        this.storage = shared.storage;
        this.opaqueLog = shared.opaqueLog;
        this.biomeTags = shared.biomeTags;
        this.bossbars = shared.bossbars;
        this.teams = shared.teams;
        this.scheduledFunctions = shared.scheduledFunctions;
        this.randomSeqStates = shared.randomSeqStates;
        this.entityTypeTags = shared.entityTypeTags;
        shared.dimensions.put(dimensionId, this);
    }

    public String dimensionId() {
        return dimensionId;
    }

    /**
     * Returns (creating and registering if needed) the lightweight dimension subview for {@code dimId},
     * sharing scores, storages, entities, bossbars, and command logs while scoping blocks, biomes,
     * light, sky visibility, smokey positions, and loaded chunks per dimension.
     */
    public MockWorld inDimension(String dimId) {
        String norm = ResourceId.parse(Objects.requireNonNull(dimId, "dimId")).toString();
        if (norm.equals(this.dimensionId)) {
            return this;
        }
        MockWorld existing = shared.dimensions.get(norm);
        if (existing != null) {
            return existing;
        }
        return new MockWorld(shared, norm);
    }

    /**
     * Registers a custom dimension with an explicit coordinate scale (e.g. {@code 8.0} for Nether-like dims).
     */
    public MockWorld registerDimension(String dimId, double coordScale) {
        MockWorld view = inDimension(dimId);
        shared.customCoordScales.put(view.dimensionId, coordScale);
        return view;
    }

    /**
     * Resolves {@code dimId} to its {@link MockWorld} subview if registered or a standard vanilla
     * dimension ({@code minecraft:overworld}, {@code minecraft:the_nether}, {@code minecraft:the_end}),
     * returning {@code null} for unknown/unloaded dimensions.
     */
    public MockWorld resolveDimension(String dimId) {
        if (dimId == null || dimId.isEmpty()) {
            return null;
        }
        String norm;
        try {
            norm = ResourceId.parse(dimId).toString();
        } catch (RuntimeException ex) {
            return null;
        }
        if (norm.equals(this.dimensionId)) {
            return this;
        }
        MockWorld existing = shared.dimensions.get(norm);
        if (existing != null) {
            return existing;
        }
        if ("minecraft:overworld".equals(norm)
                || "minecraft:the_nether".equals(norm)
                || "minecraft:the_end".equals(norm)) {
            return new MockWorld(shared, norm);
        }
        return null;
    }

    public double coordScale() {
        Double custom = shared.customCoordScales.get(dimensionId);
        if (custom != null) return custom;
        return "minecraft:the_nether".equals(dimensionId) ? 8.0 : 1.0;
    }

    public static double dimensionCoordScale(MockWorld from, MockWorld to) {
        if (from == null || to == null || from == to) {
            return 1.0;
        }
        return from.coordScale() / to.coordScale();
    }

    public long dayTime() { return shared.dayTime; }
    public void setDayTime(long dayTime) { shared.dayTime = dayTime; }
    public boolean isRaining() { return shared.raining; }
    public void setRaining(boolean raining) { shared.raining = raining; }
    public boolean isThundering() { return shared.thundering; }
    public void setThundering(boolean thundering) { shared.thundering = thundering; }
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
        long key = packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        String actual = blocks.getOrDefault(key, "minecraft:air");
        if (!spec.blockIds().isEmpty() || !spec.blockTags().isEmpty()) {
            boolean matched = false;
            for (String id : spec.blockIds()) {
                if (actual.equals(ResourceId.parse(id).toString())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                for (String tag : spec.blockTags()) {
                    Set<String> members = blockTags.get(ResourceId.parse(tag).toString());
                    if (members != null && members.contains(actual)) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) return false;
        }
        if (!spec.exactStateProps().isEmpty()) {
            Map<String, String> actualProps = blockProps.get(key);
            if (actualProps == null) return false;
            for (var e : spec.exactStateProps().entrySet()) {
                if (!Objects.equals(actualProps.get(e.getKey()), e.getValue())) {
                    return false;
                }
            }
        }
        return true;
    }

    public void setFluid(int x, int y, int z, String fluidId) {
        setFluid(x, y, z, fluidId, Map.of());
    }

    public void setFluid(int x, int y, int z, String fluidId, Map<String, String> props) {
        long key = packBlockPos(x, y, z);
        String norm = ResourceId.parse(fluidId).toString();
        if ("minecraft:empty".equals(norm)) {
            fluids.remove(key);
            fluidProps.remove(key);
        } else {
            fluids.put(key, norm);
            if (props == null || props.isEmpty()) {
                fluidProps.remove(key);
            } else {
                fluidProps.put(key, new LinkedHashMap<>(props));
            }
        }
    }

    public String getFluid(int x, int y, int z) {
        return fluids.getOrDefault(packBlockPos(x, y, z), "minecraft:empty");
    }

    public void defineFluidTag(String tagId, String... memberFluids) {
        Set<String> set = fluidTags.computeIfAbsent(ResourceId.parse(tagId).toString(), k -> new LinkedHashSet<>());
        for (String f : memberFluids) set.add(ResourceId.parse(f).toString());
    }

    public boolean matchesFluidSet(double x, double y, double z, com.mcfjit.ir.parser.PredicateLowerer.FluidSetSpec spec) {
        if (!isLoaded(x, y, z)) return false;
        long key = packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        String actual = fluids.getOrDefault(key, "minecraft:empty");
        if (!spec.fluidIds().isEmpty() || !spec.fluidTags().isEmpty()) {
            boolean matched = false;
            for (String id : spec.fluidIds()) {
                if (actual.equals(ResourceId.parse(id).toString())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                for (String tag : spec.fluidTags()) {
                    Set<String> members = fluidTags.get(ResourceId.parse(tag).toString());
                    if (members != null && members.contains(actual)) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) return false;
        }
        if (!spec.exactStateProps().isEmpty()) {
            Map<String, String> actualProps = fluidProps.get(key);
            if (actualProps == null) return false;
            for (var e : spec.exactStateProps().entrySet()) {
                if (!Objects.equals(actualProps.get(e.getKey()), e.getValue())) {
                    return false;
                }
            }
        }
        return true;
    }

    public static double[] evalMockParsedPos(
            MockEntity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorBit,
            Object coordsObj
    ) {
        if (coordsObj == null) return null;
        if (coordsObj instanceof double[] arr) {
            return arr.length >= 3 ? new double[]{arr[0], arr[1], arr[2]} : null;
        }
        AnchorKind anchor = AnchorKind.fromFlagBit(anchorBit);
        if (coordsObj instanceof CoordExpr ce) {
            if (ce.isPureLocal()) {
                double lx = ce.x().value();
                double ly = ce.y().value();
                double lz = ce.z().value();
                double eyeOffset = (anchor == AnchorKind.EYES && exec != null) ? exec.eyeHeight() : 0.0;
                double yawRad = Math.toRadians(yaw + 90.0f);
                double pitchRad = Math.toRadians(-pitch);
                double pitchUpRad = Math.toRadians(-pitch + 90.0f);
                double cosYaw = Math.cos(yawRad), sinYaw = Math.sin(yawRad);
                double cosPitch = Math.cos(pitchRad), sinPitch = Math.sin(pitchRad);
                double cosUp = Math.cos(pitchUpRad), sinUp = Math.sin(pitchUpRad);
                double fx = cosYaw * cosPitch, fy = sinPitch, fz = sinYaw * cosPitch;
                double ux = cosYaw * cosUp, uy = sinUp, uz = sinYaw * cosUp;
                double rx = fy * uz - fz * uy;
                double ry = fz * ux - fx * uz;
                double rz = fx * uy - fy * ux;
                return new double[]{
                        x + fx * lz + ux * ly + rx * lx,
                        y + eyeOffset + fy * lz + uy * ly + ry * lx,
                        z + fz * lz + uz * ly + rz * lx
                };
            }
            double nx = ce.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + ce.x().value() : ce.x().value();
            double ny = ce.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + ce.y().value() : ce.y().value();
            double nz = ce.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + ce.z().value() : ce.z().value();
            return new double[]{nx, ny, nz};
        }
        if (coordsObj instanceof String s) {
            String[] parts = s.trim().split("\\s+");
            if (parts.length != 3) return null;
            try {
                return resolveMockCmdPos(exec, x, y, z, yaw, pitch, anchor, parts[0], parts[1], parts[2]);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static float[] evalMockParsedRot(float yaw, float pitch, Object rotObj) {
        if (rotObj == null) return null;
        if (rotObj instanceof float[] arr) {
            return arr.length >= 2 ? new float[]{arr[0], arr[1]} : null;
        }
        if (rotObj instanceof RotExpr re) {
            float ny = re.yaw().relative() ? yaw + re.yaw().value() : re.yaw().value();
            float np = re.pitch().relative() ? pitch + re.pitch().value() : re.pitch().value();
            return new float[]{ny, np};
        }
        if (rotObj instanceof String s) {
            String[] parts = s.trim().split("\\s+");
            if (parts.length != 2) return null;
            try {
                float ny = parts[0].startsWith("~")
                        ? yaw + (parts[0].length() > 1 ? Float.parseFloat(parts[0].substring(1)) : 0.0f)
                        : Float.parseFloat(parts[0]);
                float np = parts[1].startsWith("~")
                        ? pitch + (parts[1].length() > 1 ? Float.parseFloat(parts[1].substring(1)) : 0.0f)
                        : Float.parseFloat(parts[1]);
                return new float[]{ny, np};
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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
        shared.rng = new java.util.Random(seed);
        shared.rngCallCount = 0L;
    }
    public float nextRandomFloat() {
        shared.rngCallCount++;
        return shared.rng.nextFloat();
    }
    public long rngCallCount() { return shared.rngCallCount; }
    public void setInlinePredicateHandler(java.util.function.BiPredicate<String, MockEntity> handler) {
        shared.inlinePredicateHandler = handler;
    }
    public boolean evalInlinePredicateFallback(String json, MockEntity exec) {
        return shared.inlinePredicateHandler != null && shared.inlinePredicateHandler.test(json, exec);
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
        int bit = com.mcfjit.ir.parser.PredicateLowerer.gameModeBit(e.gameModeName());
        return bit != 0 && (mask & bit) != 0;
    }
    public static boolean matchesPlayerInput(MockEntity e, int reqMask, int expMask) {
        if (e == null || !"minecraft:player".equals(e.type())) return false;
        return (e.clientInputMask() & reqMask) == (expMask & reqMask);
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
        MockEntity e = new MockEntity(shared.nextEntityId++, type, name, x, y, z);
        e.setDimension(this.dimensionId);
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
            if (snapshot) shared.snapshotAllocCount++;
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
            shared.snapshotAllocCount++;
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

        if (snapshot) shared.snapshotAllocCount++;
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
        if ((plan.extraFilterFlags() & SelectorPlan.FILTER_GAMEMODE) != 0) {
            String raw = plan.rawSelector();
            int lb = raw.indexOf('[');
            int rb = raw.lastIndexOf(']');
            if (lb >= 0 && rb > lb) {
                for (String part : raw.substring(lb + 1, rb).split(",")) {
                    String trimmed = part.trim();
                    if (trimmed.startsWith("gamemode=")) {
                        String val = trimmed.substring("gamemode=".length()).trim();
                        boolean neg = val.startsWith("!");
                        String gm = neg ? val.substring(1) : val;
                        int expected = switch (gm.toLowerCase(java.util.Locale.ROOT)) {
                            case "survival" -> 0;
                            case "creative" -> 1;
                            case "adventure" -> 2;
                            case "spectator" -> 3;
                            default -> -1;
                        };
                        boolean eq = expected >= 0 && e.gameMode() == expected;
                        if (neg ? eq : !eq) return false;
                    }
                }
            }
        }
        return true;
    }

    // ---- Blocks ----

    private static long packBlockPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    public void setBlock(int x, int y, int z, String blockId) {
        setBlock(x, y, z, blockId, Map.of());
    }

    public void setBlock(int x, int y, int z, String blockId, Map<String, String> props) {
        long key = packBlockPos(x, y, z);
        String norm = ResourceId.parse(blockId).toString();
        if (norm.equals("minecraft:air")) {
            blocks.remove(key);
            blockProps.remove(key);
        } else {
            blocks.put(key, norm);
            if (props == null || props.isEmpty()) {
                blockProps.remove(key);
            } else {
                blockProps.put(key, new LinkedHashMap<>(props));
            }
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

    public void markObjectiveReadOnly(String objective) {
        readOnlyObjectives.add(objective);
    }

    public void markObjectiveMissing(String objective) {
        missingObjectives.add(objective);
    }

    public boolean isObjectiveMissing(String objective) {
        return missingObjectives.contains(objective);
    }

    public boolean isObjectiveWritable(String objective) {
        return !readOnlyObjectives.contains(objective) && !missingObjectives.contains(objective);
    }

    public boolean setScoreChecked(String holder, String objective, int value) {
        if (!isObjectiveWritable(objective)) return false;
        setScore(holder, objective, value);
        return true;
    }

    public int countBlockItems(double x, double y, double z, String slotSpec, String itemPred) {
        if (!isLoaded(x, y, z)) return -1;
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
        notifyShadowSpillAccess(objective);
        return enabledTriggers.add(holder + "|" + objective);
    }

    public boolean isTriggerEnabled(String holder, String objective) {
        return enabledTriggers.contains(holder + "|" + objective);
    }

    // ---- Shadow Spill Sentinel (Stage 3B Mock Scoreboard Parity) ----

    public Object getActiveSpillState() {
        return shared.activeSpillState;
    }

    public void setActiveSpillState(Object state) {
        shared.activeSpillState = state;
    }

    public void setShadowSpillInterceptor(ShadowSpillInterceptor interceptor) {
        shared.shadowSpillInterceptor = interceptor;
    }

    private void notifyShadowSpillAccess(String objective) {
        ShadowSpillInterceptor interceptor = shared.shadowSpillInterceptor;
        if (interceptor != null && shared.activeSpillState != null) {
            interceptor.onScoreAccess(this, objective);
        }
    }

    // ---- Scoreboards ----

    public void markCriterionObjective(String objective) {
        criterionObjectives.add(objective);
    }

    public boolean isCriterionObjective(String objective) {
        return criterionObjectives.contains(objective);
    }

    public boolean hasScore(String holder, String objective) {
        notifyShadowSpillAccess(objective);
        shared.scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap != null && objMap.containsKey(holder);
    }

    public Integer getScoreRaw(String holder, String objective) {
        notifyShadowSpillAccess(objective);
        shared.scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap == null ? null : objMap.get(holder);
    }

    public int getScore(String holder, String objective) {
        Integer v = getScoreRaw(holder, objective);
        return v == null ? 0 : v;
    }

    public void setScore(String holder, String objective, int value) {
        notifyShadowSpillAccess(objective);
        shared.scoreMapAccessCount++;
        scores.computeIfAbsent(objective, k -> new LinkedHashMap<>()).put(holder, value);
    }

    public boolean resetScore(String holder, String objective) {
        notifyShadowSpillAccess(objective);
        shared.scoreMapAccessCount++;
        Map<String, Integer> objMap = scores.get(objective);
        return objMap != null && objMap.remove(holder) != null;
    }

    public List<String> getTrackedScoreHolders() {
        Set<String> holders = new LinkedHashSet<>();
        for (Map<String, Integer> objMap : scores.values()) {
            holders.addAll(objMap.keySet());
        }
        return new ArrayList<>(holders);
    }

    public long scoreMapAccessCount() { return shared.scoreMapAccessCount; }
    public void resetPerfCounters() {
        shared.scoreMapAccessCount = 0;
        shared.snapshotAllocCount = 0;
        for (MockEntity e : allEntities) e.resetDirtySyncCount();
    }
    public long snapshotAllocCount() { return shared.snapshotAllocCount; }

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

    public int countStoragePath(ResourceId ns, CompiledPath path) {
        NbtValue.NbtCompound root = storage.get(ns);
        if (root == null) return 0;
        return countPathMatches(root, path);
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
        return modifyStoragePath(ns, path, op, value, 0);
    }

    public boolean modifyStoragePath(ResourceId ns, CompiledPath path, StorageOpKind op, NbtValue value, int insertIndex) {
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
        return writeCompoundPath(root, path, value.deepCopy(), op, insertIndex);
    }

    public static NbtValue readPath(NbtValue root, CompiledPath path) {
        NbtValue cur = root;
        for (CompiledPath.PathSegment seg : path.segments()) {
            if (cur == null) return null;
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (cur instanceof NbtValue.NbtCompound cmp) cur = cmp.get(fk.key());
                else return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (cur instanceof NbtValue.NbtList l) {
                    int i = idx.index() < 0 ? l.size() + idx.index() : idx.index();
                    cur = (i >= 0 && i < l.size()) ? l.get(i) : null;
                } else return null;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                if (!(cur instanceof NbtValue.NbtCompound cmp && cmp.matchesFilter(fc.filter()))) return null;
            } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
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
            } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                if (!(cur instanceof NbtValue.NbtList l && !l.elements().isEmpty())) return null;
            }
        }
        return cur;
    }

    /** Counts exact Vanilla {@code NbtPath.countMatching} matches for {@code path} rooted at {@code root}. */
    public static int countPathMatches(NbtValue root, CompiledPath path) {
        if (root == null) return 0;
        if (path == null || path.isEmpty()) return 1;
        return countPathMatches(root, path.segments());
    }

    /** Counts exact Vanilla {@code NbtPath.countMatching} matches for {@code segments} rooted at {@code root}. */
    public static int countPathMatches(NbtValue root, List<CompiledPath.PathSegment> segments) {
        if (root == null) return 0;
        if (segments == null || segments.isEmpty()) return 1;
        List<NbtValue> current = List.of(root);
        for (CompiledPath.PathSegment seg : segments) {
            List<NbtValue> next = new ArrayList<>();
            for (NbtValue cur : current) {
                if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                    if (cur instanceof NbtValue.NbtCompound cmp) {
                        NbtValue v = cmp.get(fk.key());
                        if (v != null) next.add(v);
                    }
                } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                    if (cur instanceof NbtValue.NbtList l) {
                        int i = idx.index() < 0 ? l.size() + idx.index() : idx.index();
                        if (i >= 0 && i < l.size()) next.add(l.get(i));
                    }
                } else if (seg instanceof CompiledPath.PathSegment.AllElements) {
                    if (cur instanceof NbtValue.NbtList l) {
                        next.addAll(l.elements());
                    }
                } else if (seg instanceof CompiledPath.PathSegment.FilteredCompound fc) {
                    if (cur instanceof NbtValue.NbtCompound cmp && cmp.matchesFilter(fc.filter())) {
                        next.add(cmp);
                    }
                } else if (seg instanceof CompiledPath.PathSegment.FilteredList fl) {
                    if (cur instanceof NbtValue.NbtList l) {
                        for (NbtValue elem : l.elements()) {
                            if (elem instanceof NbtValue.NbtCompound c && c.matchesFilter(fl.filter())) {
                                next.add(c);
                            }
                        }
                    }
                }
            }
            if (next.isEmpty()) return 0;
            current = next;
        }
        return current.size();
    }

    private static boolean writePath(NbtValue.NbtCompound root, CompiledPath path, NbtValue value, StorageOpKind op) {
        return writeCompoundPath(root, path, value, op, 0);
    }

    public static boolean writeCompoundPath(NbtValue.NbtCompound root, CompiledPath path, NbtValue value, StorageOpKind op, int insertIndex) {
        if (path.isEmpty()) {
            if (op == StorageOpKind.MERGE && value instanceof NbtValue.NbtCompound cmp) {
                root.mergeFrom(cmp);
                return true;
            }
            return false;
        }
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
                case INSERT -> {
                    NbtValue ex = cmp.get(fk.key());
                    NbtValue.NbtList list;
                    if (ex instanceof NbtValue.NbtList l) list = l;
                    else { list = new NbtValue.NbtList(); cmp.put(fk.key(), list); }
                    int pos = insertIndex < 0 ? Math.max(0, list.size() + insertIndex + 1) : Math.min(list.size(), insertIndex);
                    list.mutableElements().add(pos, value);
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

    public static boolean removeCompoundPath(NbtValue.NbtCompound root, CompiledPath path) {
        return removePath(root, path);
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

    // === VANILLA COMMAND COVERAGE ===

    public static float wrapDegrees(float deg) {
        float f = deg % 360.0f;
        if (f >= 180.0f) f -= 360.0f;
        if (f < -180.0f) f += 360.0f;
        return f == 0.0f ? 0.0f : f;
    }

    /** Exact Vanilla {@code CommandSourceStack.facing(Vec3)} angle math. */
    public static float[] computeFacingAngles(
            MockEntity exec, double sx, double sy, double sz, int anchorBit,
            double tx, double ty, double tz
    ) {
        double oy = sy + (anchorBit == AnchorKind.EYES.flagBit() && exec != null ? exec.eyeHeight() : 0.0);
        double dx = tx - sx;
        double dy = ty - oy;
        double dz = tz - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float pitch = wrapDegrees((float) (-(Math.atan2(dy, horiz) * 57.2957763671875)));
        float yaw = wrapDegrees((float) (Math.atan2(dz, dx) * 57.2957763671875) - 90.0f);
        return new float[]{yaw, pitch};
    }

    public static NbtValue sliceNbtString(NbtValue src, Integer startOpt, Integer endOpt) {
        if (src == null) return null;
        String s = src.asString();
        int len = s.length();
        int start = startOpt == null ? 0 : (startOpt < 0 ? len + startOpt : startOpt);
        int end = endOpt == null ? len : (endOpt < 0 ? len + endOpt : endOpt);
        if (start < 0 || end > len || start > end) return null;
        return new NbtValue.NbtString(s.substring(start, end));
    }

    public NbtValue.NbtCompound getBlockData(int x, int y, int z) {
        return blockData.get(packBlockPos(x, y, z));
    }

    public NbtValue.NbtCompound getOrCreateBlockData(int x, int y, int z) {
        return blockData.computeIfAbsent(packBlockPos(x, y, z), k -> new NbtValue.NbtCompound());
    }

    public void setBlockData(int x, int y, int z, NbtValue.NbtCompound data) {
        blockData.put(packBlockPos(x, y, z), data.deepCopy());
    }

    public boolean matchesBiome(double x, double y, double z, String biomeOrTag) {
        if (!isLoaded(x, y, z)) return false;
        String actual = biomes.getOrDefault(packBlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)), "minecraft:plains");
        if (biomeOrTag.startsWith("#")) {
            Set<String> members = biomeTags.get(ResourceId.parse(biomeOrTag).toString());
            return members != null && members.contains(actual);
        }
        return actual.equals(ResourceId.parse(biomeOrTag).toString());
    }

    public void setHeightmapY(int typeOrd, int bx, int bz, int y) {
        heightmapOverrides.put((((long) typeOrd) << 56) ^ packChunk(bx, bz), y);
    }

    public double getHeightmapY(int typeOrd, double x, double z) {
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        Integer ov = heightmapOverrides.get((((long) typeOrd) << 56) ^ packChunk(bx, bz));
        if (ov != null) return ov;
        int maxY = -64;
        for (var e : blocks.entrySet()) {
            long k = e.getKey();
            int ex = (int) (k >> 38);
            int ez = (int) ((k << 26) >> 38);
            int ey = (int) ((k << 52) >> 52);
            if (ex == bx && ez == bz && ey + 1 > maxY) {
                maxY = ey + 1;
            }
        }
        return maxY;
    }

    /**
     * Checks whether the source region matches the destination region, following the shared P1-35 contract:
     * <ul>
     *   <li>{@code >= 0}: matched block count ({@code 0} for all-air {@code masked} match)</li>
     *   <li>{@code -1}: block mismatch</li>
     *   <li>{@code -2}: error (unloaded chunk or volume {@code > 32768}, aborts both {@code if} and {@code unless})</li>
     * </ul>
     */
    public int checkBlocksRegion(double sx1, double sy1, double sz1, double sx2, double sy2, double sz2,
                                 double dx, double dy, double dz, boolean masked) {
        int x1 = (int) Math.floor(sx1), y1 = (int) Math.floor(sy1), z1 = (int) Math.floor(sz1);
        int x2 = (int) Math.floor(sx2), y2 = (int) Math.floor(sy2), z2 = (int) Math.floor(sz2);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int sizeX = maxX - minX + 1;
        int sizeY = maxY - minY + 1;
        int sizeZ = maxZ - minZ + 1;
        long vol = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (vol > 32768L) {
            return -2;
        }
        int ox = (int) Math.floor(dx), oy = (int) Math.floor(dy), oz = (int) Math.floor(dz);
        if (!isLoaded(minX, minY, minZ) || !isLoaded(maxX, maxY, maxZ)
                || !isLoaded(ox, oy, oz) || !isLoaded(ox + sizeX - 1, oy + sizeY - 1, oz + sizeZ - 1)) {
            return -2;
        }
        int count = 0;
        for (int z = minZ; z <= maxZ; z++) {
            for (int y = minY; y <= maxY; y++) {
                for (int x = minX; x <= maxX; x++) {
                    String src = getBlock(x, y, z);
                    if (masked && src.equals("minecraft:air")) continue;
                    String dst = getBlock(ox + (x - minX), oy + (y - minY), oz + (z - minZ));
                    if (!src.equals(dst)) return -1;
                    count++;
                }
            }
        }
        return count;
    }

    public boolean setBlockWithMode(double x, double y, double z, String blockSpec, int mode) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        if (mode == 2 && !getBlock(bx, by, bz).equals("minecraft:air")) {
            return false;
        }
        String baseBlock = blockSpec;
        int br = baseBlock.indexOf('[');
        if (br > 0) baseBlock = baseBlock.substring(0, br);
        int cb = baseBlock.indexOf('{');
        if (cb > 0) baseBlock = baseBlock.substring(0, cb);
        setBlock(bx, by, bz, baseBlock);
        return true;
    }

    public int resetAllScores(String holderOrWildcard, String optObjective) {
        notifyShadowSpillAccess(optObjective != null && !optObjective.isEmpty() ? optObjective : null);
        shared.scoreMapAccessCount++;
        boolean wildcard = "*".equals(holderOrWildcard);
        int removed = 0;
        if (optObjective != null && !optObjective.isEmpty()) {
            Map<String, Integer> map = scores.get(optObjective);
            if (map == null) return 0;
            if (wildcard) {
                removed = map.size();
                map.clear();
            } else if (map.remove(holderOrWildcard) != null) {
                removed = 1;
            }
            return removed;
        }
        for (Map<String, Integer> map : scores.values()) {
            if (wildcard) {
                removed += map.size();
                map.clear();
            } else if (map.remove(holderOrWildcard) != null) {
                removed++;
            }
        }
        return removed;
    }

    public Integer triggerScore(String holder, String obj, int mode, int val) {
        String key = holder + "|" + obj;
        if (!enabledTriggers.remove(key)) return null;
        int cur = getScore(holder, obj);
        int next = mode == 2 ? val : cur + val;
        setScore(holder, obj, next);
        return next;
    }

    public int[] getBossbar(ResourceId id) {
        return bossbars.get(id);
    }

    public int[] getOrCreateBossbar(ResourceId id) {
        return bossbars.computeIfAbsent(id, k -> new int[]{0, 100, 1});
    }

    public Map<ResourceId, int[]> bossbars() { return bossbars; }

    public int joinTeam(String teamName, List<String> members) {
        Set<String> set = teams.computeIfAbsent(teamName, k -> new LinkedHashSet<>());
        int added = 0;
        for (String m : members) {
            for (Set<String> other : teams.values()) other.remove(m);
            if (set.add(m)) added++;
        }
        return added;
    }

    public int leaveTeam(List<String> members) {
        int removed = 0;
        for (String m : members) {
            for (Set<String> s : teams.values()) {
                if (s.remove(m)) removed++;
            }
        }
        return removed;
    }

    public int emptyTeam(String teamName) {
        Set<String> s = teams.get(teamName);
        if (s == null) return 0;
        int n = s.size();
        s.clear();
        return n;
    }

    public long scheduleFunction(ResourceId id, boolean isTag, int delayTicks, boolean replace) {
        if (delayTicks <= 0) return -1L;
        String key = (isTag ? "#" : "") + id;
        long trigger = shared.gameTime + delayTicks;
        scheduledFunctions.put(key, trigger);
        return trigger;
    }

    public int scheduleClear(ResourceId id, boolean isTag) {
        String key = (isTag ? "#" : "") + id;
        return scheduledFunctions.remove(key) != null ? 1 : 0;
    }

    public Map<String, Long> scheduledFunctions() { return scheduledFunctions; }

    public void setGameTime(long t) { shared.gameTime = t; }

    public int queryTime(int kind) {
        return switch (kind) {
            case 0 -> (int) (shared.dayTime % 24000L);
            case 1 -> (int) (shared.gameTime % 2147483647L);
            case 2 -> (int) ((shared.dayTime / 24000L) % 2147483647L);
            default -> 0;
        };
    }

    /**
     * Exact Vanilla {@code DimensionType.getTeleportationScale(fromDim, toDim)}:
     * Overworld (1.0) &rarr; Nether (8.0) returns {@code 0.125}; Nether &rarr; Overworld returns {@code 8.0}.
     */
    public static double dimensionCoordScale(String fromDim, String toDim) {
        if (fromDim == null || toDim == null || fromDim.equals(toDim)) {
            return 1.0;
        }
        double fromScale = "minecraft:the_nether".equals(fromDim) ? 8.0 : 1.0;
        double toScale = "minecraft:the_nether".equals(toDim) ? 8.0 : 1.0;
        return fromScale / toScale;
    }

    public Integer nextRandom(int min, int max, boolean hasMin, boolean hasMax, String seqId) {
        int lo = hasMin ? min : Integer.MIN_VALUE;
        int hi = hasMax ? max : Integer.MAX_VALUE;
        long span = (long) hi - (long) lo;
        if (span <= 0L || span >= 2147483647L) return null;
        long s;
        if (seqId != null && !seqId.isEmpty()) {
            String k = ResourceId.parse(seqId).toString();
            s = randomSeqStates.getOrDefault(k, k.hashCode() * 0x9E3779B97F4A7C15L ^ 0xBF58476D1CE4E5B9L);
            s = (s * 6364136223846793005L) + 1442695040888963407L;
            randomSeqStates.put(k, s);
        } else {
            shared.randomState = (shared.randomState * 6364136223846793005L) + 1442695040888963407L;
            s = shared.randomState;
        }
        int bound = (int) (span + 1L);
        int r = Math.floorMod((int) (s >>> 33), bound);
        return lo + r;
    }

    // ---- Opaque Action Log & Hook ----

    public void setOpaqueHandler(OpaqueHandler handler) {
        shared.opaqueHandler = handler;
    }

    public int[] recordOpaque(OpaqueRecord rec) {
        opaqueLog.add(rec);
        if (shared.opaqueHandler != null) {
            return shared.opaqueHandler.execute(this, rec);
        }
        return new int[]{1, 1};
    }

    /**
     * Mock execution for {@code OpRegistry.ANNOTATED_OPAQUE_CMD} shared by both
     * {@link VanillaReferenceInterpreter} and {@code MockRuntimeOps} so unit tests can probe
     * materialized 5D coordinates/anchors via {@code setblock} while logging all other annotated commands.
     */
    public int[] executeAnnotatedCommand(
            MockEntity exec,
            double x, double y, double z,
            float yaw, float pitch,
            String dimension,
            AnchorKind anchor,
            String rawCmd
    ) {
        if (rawCmd != null && rawCmd.startsWith("setblock ")) {
            String[] parts = rawCmd.trim().split("\\s+");
            if (parts.length >= 5) {
                try {
                    double[] pos = resolveMockCmdPos(exec, x, y, z, yaw, pitch, anchor, parts[1], parts[2], parts[3]);
                    int bx = (int) Math.floor(pos[0]);
                    int by = (int) Math.floor(pos[1]);
                    int bz = (int) Math.floor(pos[2]);
                    String blockSpec = parts[4];
                    String mode = parts.length >= 6 ? parts[5] : "replace";
                    if (mode.equals("keep") && !getBlock(bx, by, bz).equals("minecraft:air")) {
                        return new int[]{0, 0};
                    }
                    setBlock(bx, by, bz, blockSpec);
                    return new int[]{1, 1};
                } catch (NumberFormatException ignored) {
                    // Fall through to opaque log
                }
            }
        }
        return recordOpaque(new OpaqueRecord(
                rawCmd,
                exec != null ? exec.name() : null,
                x, y, z, yaw, pitch, dimension, anchor));
    }

    private static double[] resolveMockCmdPos(
            MockEntity exec, double x, double y, double z, float yaw, float pitch, AnchorKind anchor,
            String sx, String sy, String sz
    ) {
        if (sx.startsWith("^")) {
            double lx = sx.length() > 1 ? Double.parseDouble(sx.substring(1)) : 0.0;
            double ly = sy.length() > 1 ? Double.parseDouble(sy.substring(1)) : 0.0;
            double lz = sz.length() > 1 ? Double.parseDouble(sz.substring(1)) : 0.0;
            double eyeOffset = (anchor == AnchorKind.EYES && exec != null) ? exec.eyeHeight() : 0.0;
            double yawRad = Math.toRadians(yaw + 90.0f);
            double pitchRad = Math.toRadians(-pitch);
            double pitchUpRad = Math.toRadians(-pitch + 90.0f);
            double cosYaw = Math.cos(yawRad), sinYaw = Math.sin(yawRad);
            double cosPitch = Math.cos(pitchRad), sinPitch = Math.sin(pitchRad);
            double cosUp = Math.cos(pitchUpRad), sinUp = Math.sin(pitchUpRad);
            double fx = cosYaw * cosPitch, fy = sinPitch, fz = sinYaw * cosPitch;
            double ux = cosYaw * cosUp, uy = sinUp, uz = sinYaw * cosUp;
            double rx = fy * uz - fz * uy;
            double ry = fz * ux - fx * uz;
            double rz = fx * uy - fy * ux;
            return new double[]{
                    x + fx * lz + ux * ly + rx * lx,
                    y + eyeOffset + fy * lz + uy * ly + ry * lx,
                    z + fz * lz + uz * ly + rz * lx
            };
        }
        double rx = sx.startsWith("~") ? x + (sx.length() > 1 ? Double.parseDouble(sx.substring(1)) : 0.0) : Double.parseDouble(sx);
        double ry = sy.startsWith("~") ? y + (sy.length() > 1 ? Double.parseDouble(sy.substring(1)) : 0.0) : Double.parseDouble(sy);
        double rz = sz.startsWith("~") ? z + (sz.length() > 1 ? Double.parseDouble(sz.substring(1)) : 0.0) : Double.parseDouble(sz);
        return new double[]{rx, ry, rz};
    }

    public List<OpaqueRecord> opaqueLog() {
        return Collections.unmodifiableList(opaqueLog);
    }

    // ---- Deep Copy & Bit-Exact Semantic Equivalence Check ----

    public MockWorld deepCopy() {
        MockWorld rootCopy = new MockWorld();
        rootCopy.shared.nextEntityId = this.shared.nextEntityId;
        for (MockEntity e : this.allEntities) {
            rootCopy.registerEntity(e.deepCopy());
        }
        for (var e : this.blockTags.entrySet()) {
            rootCopy.blockTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        }
        for (var e : this.fluidTags.entrySet()) {
            rootCopy.fluidTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        }
        for (var e : this.scores.entrySet()) {
            rootCopy.scores.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        rootCopy.criterionObjectives.addAll(this.criterionObjectives);
        rootCopy.enabledTriggers.addAll(this.enabledTriggers);
        rootCopy.readOnlyObjectives.addAll(this.readOnlyObjectives);
        rootCopy.missingObjectives.addAll(this.missingObjectives);
        for (var e : this.storage.entrySet()) {
            rootCopy.storage.put(e.getKey(), e.getValue().deepCopy());
        }
        rootCopy.opaqueLog.addAll(this.opaqueLog);
        rootCopy.shared.opaqueHandler = this.shared.opaqueHandler;
        // === PREDICATE IR V2 ===
        rootCopy.shared.raining = this.shared.raining;
        rootCopy.shared.thundering = this.shared.thundering;
        for (var e : this.entityTypeTags.entrySet()) rootCopy.entityTypeTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        rootCopy.shared.inlinePredicateHandler = this.shared.inlinePredicateHandler;
        // === VANILLA COMMAND COVERAGE ===
        for (var e : this.biomeTags.entrySet()) rootCopy.biomeTags.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        for (var e : this.bossbars.entrySet()) rootCopy.bossbars.put(e.getKey(), Arrays.copyOf(e.getValue(), e.getValue().length));
        for (var e : this.teams.entrySet()) rootCopy.teams.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        rootCopy.scheduledFunctions.putAll(this.scheduledFunctions);
        rootCopy.shared.dayTime = this.shared.dayTime;
        rootCopy.shared.gameTime = this.shared.gameTime;
        rootCopy.shared.randomState = this.shared.randomState;
        rootCopy.randomSeqStates.putAll(this.randomSeqStates);
        rootCopy.shared.customCoordScales.putAll(this.shared.customCoordScales);

        for (var dimEntry : this.shared.dimensions.entrySet()) {
            MockWorld srcDim = dimEntry.getValue();
            MockWorld dstDim = rootCopy.inDimension(dimEntry.getKey());
            dstDim.blocks.putAll(srcDim.blocks);
            dstDim.fluids.putAll(srcDim.fluids);
            for (var e : srcDim.fluidProps.entrySet()) {
                dstDim.fluidProps.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
            }
            for (var e : srcDim.blockItemSlots.entrySet()) {
                dstDim.blockItemSlots.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
            }
            dstDim.unloadedChunks.addAll(srcDim.unloadedChunks);
            dstDim.lightLevels.putAll(srcDim.lightLevels);
            dstDim.skyVisibility.putAll(srcDim.skyVisibility);
            dstDim.smokeyPositions.addAll(srcDim.smokeyPositions);
            for (var e : srcDim.blockData.entrySet()) dstDim.blockData.put(e.getKey(), e.getValue().deepCopy());
            dstDim.biomes.putAll(srcDim.biomes);
            dstDim.heightmapOverrides.putAll(srcDim.heightmapOverrides);
        }
        return rootCopy.inDimension(this.dimensionId);
    }

    /**
     * Verifies bit-for-bit semantic equivalence between two worlds (scores, storage, entities,
     * blocks across all dimensions, and opaque execution records — ignoring performance counters).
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

        // 3. Per-dimension Blocks, Block Item Slots, and Block Data across all dimensions
        Set<String> allDims = new LinkedHashSet<>();
        allDims.addAll(this.shared.dimensions.keySet());
        allDims.addAll(other.shared.dimensions.keySet());
        for (String d : allDims) {
            MockWorld w1 = this.shared.dimensions.get(d);
            MockWorld w2 = other.shared.dimensions.get(d);
            Map<Long, String> b1 = w1 != null ? w1.blocks : Map.of();
            Map<Long, String> b2 = w2 != null ? w2.blocks : Map.of();
            if (!b1.equals(b2)) {
                throw new AssertionError("Blocks differ in " + d + "!\nExpected: " + b1 + "\nActual:   " + b2);
            }
            Map<Long, Map<String, String>> bis1 = w1 != null ? w1.blockItemSlots : Map.of();
            Map<Long, Map<String, String>> bis2 = w2 != null ? w2.blockItemSlots : Map.of();
            if (!bis1.equals(bis2)) {
                throw new AssertionError("Block item slots differ in " + d + "!\nExpected: " + bis1 + "\nActual:   " + bis2);
            }
            Map<Long, NbtValue.NbtCompound> bd1 = w1 != null ? w1.blockData : Map.of();
            Map<Long, NbtValue.NbtCompound> bd2 = w2 != null ? w2.blockData : Map.of();
            if (!bd1.equals(bd2)) {
                throw new AssertionError("Block data differs in " + d + "!\nExpected: " + bd1 + "\nActual:   " + bd2);
            }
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

        // 5. Opaque Log & Triggers
        if (!this.opaqueLog.equals(other.opaqueLog)) {
            throw new AssertionError("Opaque log differs!\nExpected: " + this.opaqueLog + "\nActual:   " + other.opaqueLog);
        }
        if (!this.enabledTriggers.equals(other.enabledTriggers)) {
            throw new AssertionError("Enabled triggers differ!\nExpected: " + this.enabledTriggers + "\nActual:   " + other.enabledTriggers);
        }
        if (this.bossbars.size() != other.bossbars.size()) {
            throw new AssertionError("Bossbars differ!");
        }
        for (var e : this.bossbars.entrySet()) {
            if (!Arrays.equals(e.getValue(), other.bossbars.get(e.getKey()))) {
                throw new AssertionError("Bossbar " + e.getKey() + " differs!");
            }
        }
        if (!this.teams.equals(other.teams)) {
            throw new AssertionError("Teams differ!\nExpected: " + this.teams + "\nActual:   " + other.teams);
        }
        if (!this.scheduledFunctions.equals(other.scheduledFunctions)) {
            throw new AssertionError("Scheduled functions differ!\nExpected: " + this.scheduledFunctions + "\nActual:   " + other.scheduledFunctions);
        }
        if (this.shared.randomState != other.shared.randomState || !this.randomSeqStates.equals(other.randomSeqStates)) {
            throw new AssertionError("Random state differs!");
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
