package com.mcfjit.ir.interp;

import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.SelectorPlan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure MC-version-independent simulated entity for differential oracle testing
 * and {@code MockRuntimeOps} JIT execution.
 */
public final class MockEntity {

    private final int id;
    private final String type;
    private final String name;

    private double x, y, z;
    private float yaw, pitch;
    private double mx, my, mz;
    private float health = 20.0f;
    private float absorption = 0.0f;

    private boolean noGravity;
    private boolean invulnerable;
    private boolean silent;
    private boolean glowing;
    private int onFire;
    private boolean customNameVisible;
    private boolean onGround = true;
    private boolean sneaking;
    // === PREDICATE IR V2 ===
    private boolean sprinting;
    private boolean swimming;
    private boolean flying;
    private boolean baby;
    private boolean inWater;
    private boolean fallFlying;
    private int air = 300;
    private float fallDistance = 0.0f;
    private int selectedItemSlot = 0;
    private boolean noAi = false;

    private double[] displayTransformation = new double[]{0, 0, 0, 1, 1, 1};
    private int displayInterpolation;
    private int displayStartInterpolation;
    private int displayBrightness = -1;
    private float displayViewRange = 1.0f;

    private final LinkedHashSet<String> tags = new LinkedHashSet<>();
    private NbtValue.NbtCompound customData = new NbtValue.NbtCompound();
    private boolean alive = true;

    // Entity relation links (stored by entity id for cycle-safe deepCopy & equality)
    private int vehicleId = -1;
    private final List<Integer> passengerIds = new ArrayList<>();
    private int ownerId = -1;
    private int attackerId = -1;
    private int targetId = -1;
    private int originId = -1;
    private int leasherId = -1;
    private int controllerId = -1;

    // Equipment / inventory slots for `execute if items entity ...`
    private final Map<String, String> itemSlots = new LinkedHashMap<>();

    // === VANILLA COMMAND COVERAGE ===
    private double eyeHeight = 1.62;
    private String dimension = "minecraft:overworld";
    private final Map<String, int[]> activeEffects = new LinkedHashMap<>();
    private final Map<String, Double> attributeBases = new LinkedHashMap<>();
    private final Map<String, Map<String, double[]>> attributeModifiers = new LinkedHashMap<>();
    private int xpPoints = 0;
    private int xpLevels = 0;
    private int gameMode = 0;
    private int clientInputMask = 0;
    private int tickCount = 0;
    private String team = null;
    private final Map<String, Integer> enchantments = new LinkedHashMap<>();

    /** Performance counter tracking entity dirty-sync notifications (ignored by semantic equality). */
    private int dirtySyncCount = 0;

    public MockEntity(int id, String type, String name, double x, double y, double z) {
        this.id = id;
        this.type = SelectorPlan.normalizeEntityType(Objects.requireNonNull(type));
        this.name = Objects.requireNonNull(name);
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public int id() { return id; }
    public String type() { return type; }
    public String name() { return name; }

    public double x() { return x; }
    public double y() { return y; }
    public double z() { return z; }
    public float yaw() { return yaw; }
    public float pitch() { return pitch; }
    public double mx() { return mx; }
    public double my() { return my; }
    public double mz() { return mz; }
    public float health() { return health; }
    public float absorption() { return absorption; }
    public boolean noGravity() { return noGravity; }
    public boolean invulnerable() { return invulnerable; }
    public boolean silent() { return silent; }
    public boolean glowing() { return glowing; }
    public int onFire() { return onFire; }
    public boolean customNameVisible() { return customNameVisible; }
    public boolean onGround() { return onGround; }
    public boolean sneaking() { return sneaking; }
    // === PREDICATE IR V2 ===
    public boolean sprinting() { return sprinting; }
    public boolean swimming() { return swimming; }
    public boolean flying() { return flying; }
    public boolean baby() { return baby; }
    public boolean inWater() { return inWater; }
    public boolean fallFlying() { return fallFlying; }
    public String gameModeName() {
        return switch (gameMode) {
            case 1 -> "creative";
            case 2 -> "adventure";
            case 3 -> "spectator";
            default -> "survival";
        };
    }
    public int clientInputMask() { return clientInputMask; }
    public MockEntity setClientInputMask(int mask) { this.clientInputMask = mask; return this; }
    public boolean hasEffect(String effectId) { return activeEffects.containsKey(com.mcfjit.ir.model.ResourceId.parse(effectId).toString()); }
    public int air() { return air; }
    public float fallDistance() { return fallDistance; }
    public int selectedItemSlot() { return selectedItemSlot; }
    public boolean noAi() { return noAi; }
    public double[] displayTransformation() { return Arrays.copyOf(displayTransformation, displayTransformation.length); }
    public int displayInterpolation() { return displayInterpolation; }
    public int displayStartInterpolation() { return displayStartInterpolation; }
    public int displayBrightness() { return displayBrightness; }
    public float displayViewRange() { return displayViewRange; }
    public Set<String> tags() { return Collections.unmodifiableSet(tags); }
    public NbtValue.NbtCompound customData() { return customData; }
    public boolean alive() { return alive; }
    public int dirtySyncCount() { return dirtySyncCount; }

    public void setPos(double x, double y, double z) { this.x = x; this.y = y; this.z = z; }
    public void setRot(float yaw, float pitch) { this.yaw = yaw; this.pitch = pitch; }
    public void setMotion(double mx, double my, double mz) { this.mx = mx; this.my = my; this.mz = mz; }
    public void setHealth(float h) { this.health = h; }
    public void setAbsorption(float a) { this.absorption = a; }
    public void setNoGravity(boolean v) { this.noGravity = v; }
    public void setInvulnerable(boolean v) { this.invulnerable = v; }
    public void setSilent(boolean v) { this.silent = v; }
    public void setGlowing(boolean v) { this.glowing = v; }
    public void setOnFire(int ticks) { this.onFire = ticks; }
    public void setCustomNameVisible(boolean v) { this.customNameVisible = v; }
    public void setOnGround(boolean v) { this.onGround = v; }
    public void setSneaking(boolean v) { this.sneaking = v; }
    // === PREDICATE IR V2 ===
    public void setSprinting(boolean v) { this.sprinting = v; }
    public void setSwimming(boolean v) { this.swimming = v; }
    public void setFlying(boolean v) { this.flying = v; }
    public void setBaby(boolean v) { this.baby = v; }
    public void setInWater(boolean v) { this.inWater = v; }
    public void setFallFlying(boolean v) { this.fallFlying = v; }
    public void setGameMode(String gm) {
        this.gameMode = switch (gm == null ? "survival" : gm) {
            case "creative" -> 1;
            case "adventure" -> 2;
            case "spectator" -> 3;
            default -> 0;
        };
    }
    public void addEffect(String effectId) { addEffect(effectId, 600, 0, false); }
    public void setAir(int v) { this.air = v; }
    public void setFallDistance(float v) { this.fallDistance = v; }
    public void setSelectedItemSlot(int v) { this.selectedItemSlot = v; }
    public void setNoAi(boolean v) { this.noAi = v; }
    public void setDisplayTransformation(double[] t) { this.displayTransformation = Arrays.copyOf(t, t.length); }
    public void setDisplayInterpolation(int v) { this.displayInterpolation = v; }
    public void setDisplayStartInterpolation(int v) { this.displayStartInterpolation = v; }
    public void setDisplayBrightness(int v) { this.displayBrightness = v; }
    public void setDisplayViewRange(float v) { this.displayViewRange = v; }
    public void setCustomData(NbtValue.NbtCompound c) { this.customData = c; }
    public void setAlive(boolean alive) { this.alive = alive; }

    public int vehicleId() { return vehicleId; }
    public List<Integer> passengerIds() { return Collections.unmodifiableList(passengerIds); }
    public int ownerId() { return ownerId; }
    public int attackerId() { return attackerId; }
    public int targetId() { return targetId; }
    public int originId() { return originId; }
    public int leasherId() { return leasherId; }
    public int controllerId() { return controllerId; }

    public void setVehicle(MockEntity vehicle) { this.vehicleId = vehicle == null ? -1 : vehicle.id(); }
    public void addPassenger(MockEntity passenger) { if (passenger != null && !passengerIds.contains(passenger.id())) passengerIds.add(passenger.id()); }
    public void removePassenger(int passengerId) { passengerIds.remove(Integer.valueOf(passengerId)); }
    public double eyeHeight() { return eyeHeight; }
    public void setEyeHeight(double h) { this.eyeHeight = h; }
    public String dimension() { return dimension; }
    public void setDimension(String dimension) {
        this.dimension = dimension == null ? "minecraft:overworld" : com.mcfjit.ir.model.ResourceId.parse(dimension).toString();
    }
    public int xpPoints() { return xpPoints; }
    public int xpLevels() { return xpLevels; }
    public void setXpPoints(int p) { this.xpPoints = Math.max(0, p); }
    public void setXpLevels(int l) { this.xpLevels = Math.max(0, l); }
    public void addXpPoints(int d) { this.xpPoints = Math.max(0, this.xpPoints + d); }
    public void addXpLevels(int d) { this.xpLevels = Math.max(0, this.xpLevels + d); }
    public int gameMode() { return gameMode; }
    public void setGameMode(int gm) { this.gameMode = gm; }
    public String team() { return team; }
    public void setTeam(String t) { this.team = t; }
    public int tickCount() { return tickCount; }
    public void setTickCount(int t) { this.tickCount = t; }
    public Map<String, int[]> activeEffects() { return activeEffects; }
    public boolean addEffect(String effectId, int duration, int amplifier, boolean hideParticles) {
        String norm = com.mcfjit.ir.model.ResourceId.parse(effectId).toString();
        activeEffects.put(norm, new int[]{duration, amplifier, hideParticles ? 1 : 0});
        return true;
    }
    public boolean removeEffect(String effectId) {
        if (effectId == null || effectId.isEmpty()) {
            boolean had = !activeEffects.isEmpty();
            activeEffects.clear();
            return had;
        }
        return activeEffects.remove(com.mcfjit.ir.model.ResourceId.parse(effectId).toString()) != null;
    }
    public double getAttributeBase(String attrId) {
        return attributeBases.getOrDefault(com.mcfjit.ir.model.ResourceId.parse(attrId).toString(), 1.0);
    }
    public void setAttributeBase(String attrId, double val) {
        attributeBases.put(com.mcfjit.ir.model.ResourceId.parse(attrId).toString(), val);
    }
    public void resetAttributeBase(String attrId) {
        attributeBases.remove(com.mcfjit.ir.model.ResourceId.parse(attrId).toString());
    }
    public double getAttributeValue(String attrId) {
        String k = com.mcfjit.ir.model.ResourceId.parse(attrId).toString();
        double base = attributeBases.getOrDefault(k, 1.0);
        Map<String, double[]> mods = attributeModifiers.get(k);
        if (mods == null || mods.isEmpty()) return base;
        double d0 = base;
        for (double[] m : mods.values()) if (m[1] == 0.0) d0 += m[0];
        double d1 = d0;
        for (double[] m : mods.values()) if (m[1] == 1.0) d1 += d0 * m[0];
        for (double[] m : mods.values()) if (m[1] == 2.0) d1 *= 1.0 + m[0];
        return d1;
    }
    public boolean addAttributeModifier(String attrId, String modId, double amount, int op) {
        String k = com.mcfjit.ir.model.ResourceId.parse(attrId).toString();
        String mk = com.mcfjit.ir.model.ResourceId.parse(modId).toString();
        Map<String, double[]> mods = attributeModifiers.computeIfAbsent(k, x -> new LinkedHashMap<>());
        if (mods.containsKey(mk)) return false;
        mods.put(mk, new double[]{amount, op});
        return true;
    }
    public boolean removeAttributeModifier(String attrId, String modId) {
        String k = com.mcfjit.ir.model.ResourceId.parse(attrId).toString();
        String mk = com.mcfjit.ir.model.ResourceId.parse(modId).toString();
        Map<String, double[]> mods = attributeModifiers.get(k);
        return mods != null && mods.remove(mk) != null;
    }
    public Double getAttributeModifierValue(String attrId, String modId) {
        String k = com.mcfjit.ir.model.ResourceId.parse(attrId).toString();
        String mk = com.mcfjit.ir.model.ResourceId.parse(modId).toString();
        Map<String, double[]> mods = attributeModifiers.get(k);
        if (mods == null) return null;
        double[] m = mods.get(mk);
        return m == null ? null : m[0];
    }
    public boolean enchantMainhand(String enchId, int level) {
        if (!itemSlots.containsKey("weapon.mainhand")) return false;
        enchantments.put(com.mcfjit.ir.model.ResourceId.parse(enchId).toString(), level);
        return true;
    }
    public int clearMatchingItems(String itemPred, int maxCount) {
        if (itemSlots.isEmpty()) return 0;
        boolean any = itemPred == null || itemPred.isEmpty() || itemPred.equals("*");
        String norm = any ? "*" : (itemPred.startsWith("#") ? itemPred : com.mcfjit.ir.model.ResourceId.parse(stripItemComponents(itemPred)).toString());
        int matched = 0;
        List<String> toRemove = new ArrayList<>();
        for (var e : itemSlots.entrySet()) {
            if (any || e.getValue().equals(norm)) {
                if (maxCount == 0) {
                    matched++;
                } else if (maxCount < 0 || matched < maxCount) {
                    toRemove.add(e.getKey());
                    matched++;
                }
            }
        }
        if (maxCount != 0) {
            for (String k : toRemove) itemSlots.remove(k);
        }
        return matched;
    }
    public void setOwner(MockEntity owner) { this.ownerId = owner == null ? -1 : owner.id(); }
    public void setAttacker(MockEntity attacker) { this.attackerId = attacker == null ? -1 : attacker.id(); }
    public void setTarget(MockEntity target) { this.targetId = target == null ? -1 : target.id(); }
    public void setOrigin(MockEntity origin) { this.originId = origin == null ? -1 : origin.id(); }
    public void setLeasher(MockEntity leasher) { this.leasherId = leasher == null ? -1 : leasher.id(); }
    public void setController(MockEntity controller) { this.controllerId = controller == null ? -1 : controller.id(); }

    public void setItemSlot(String slot, String itemId) {
        if (itemId == null) itemSlots.remove(slot);
        else itemSlots.put(slot, com.mcfjit.ir.model.ResourceId.parse(itemId).toString());
    }

    public Map<String, String> itemSlots() { return Collections.unmodifiableMap(itemSlots); }

    public int countMatchingItems(String slotSpec, String itemPred) {
        return countMatchingItemsInMap(this.itemSlots, slotSpec, itemPred);
    }

    public static int countMatchingItemsInMap(Map<String, String> slots, String slotSpec, String itemPred) {
        if (slots == null || slots.isEmpty()) return 0;
        boolean anyItem = itemPred.equals("*");
        String normPred = anyItem ? "*" : (itemPred.startsWith("#") ? itemPred : com.mcfjit.ir.model.ResourceId.parse(stripItemComponents(itemPred)).toString());
        int count = 0;
        for (var e : slots.entrySet()) {
            if (!matchesSlotSpec(e.getKey(), slotSpec)) continue;
            if (anyItem || e.getValue().equals(normPred)) {
                count++;
            }
        }
        return count;
    }

    private static String stripItemComponents(String pred) {
        int br = pred.indexOf('[');
        return br > 0 ? pred.substring(0, br) : pred;
    }

    private static boolean matchesSlotSpec(String actualSlot, String spec) {
        if (spec.equals("*") || spec.equals(actualSlot)) return true;
        if (spec.endsWith(".*")) {
            String prefix = spec.substring(0, spec.length() - 1);
            return actualSlot.startsWith(prefix);
        }
        return false;
    }

    public void markDirtySync() {
        this.dirtySyncCount++;
    }

    public void resetDirtySyncCount() {
        this.dirtySyncCount = 0;
    }

    boolean addTagInternal(String tag) {
        return tags.add(tag);
    }

    boolean removeTagInternal(String tag) {
        return tags.remove(tag);
    }

    public boolean hasTag(String tag) {
        return tags.contains(tag);
    }

    public double distanceSquared(double ox, double oy, double oz) {
        double dx = this.x - ox;
        double dy = this.y - oy;
        double dz = this.z - oz;
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * Reads a canonical entity field as a numeric value for {@code data get entity}.
     */
    public double readFieldNumeric(EntityFieldId field) {
        return switch (field) {
            case POS_X -> x;
            case POS_Y -> y;
            case POS_Z -> z;
            case ROT_YAW -> yaw;
            case ROT_PITCH -> pitch;
            case MOTION_X -> mx;
            case MOTION_Y -> my;
            case MOTION_Z -> mz;
            case HEALTH -> health;
            case ABSORPTION -> absorption;
            case NO_GRAVITY -> noGravity ? 1 : 0;
            case INVULNERABLE -> invulnerable ? 1 : 0;
            case SILENT -> silent ? 1 : 0;
            case GLOWING -> glowing ? 1 : 0;
            case ON_FIRE -> onFire;
            case ON_GROUND -> onGround ? 1 : 0;
            case AIR -> air;
            case FALL_DISTANCE -> fallDistance;
            case SELECTED_ITEM_SLOT -> selectedItemSlot;
            case NO_AI -> noAi ? 1 : 0;
            case CUSTOM_NAME_VISIBLE -> customNameVisible ? 1 : 0;
            case DISPLAY_INTERPOLATION -> displayInterpolation;
            case DISPLAY_START_INTERPOLATION -> displayStartInterpolation;
            case DISPLAY_BRIGHTNESS -> displayBrightness;
            case DISPLAY_VIEW_RANGE -> displayViewRange;
            case DISPLAY_TRANSFORMATION -> displayTransformation.length;
            case TAGS -> tags.size();
            case CUSTOM_DATA -> customData.entries().size();
            default -> 0.0;
        };
    }

    /**
     * Applies a single canonical entity field mutation WITHOUT marking dirty sync
     * (callers performing a single write call {@link #markDirtySync()}; batched writes call it once!).
     */
    /** Reads either a canonical entity field or custom NBT path as an {@link NbtValue}. */
    public NbtValue readEntityPath(com.mcfjit.ir.model.CompiledPath path) {
        if (path == null || path.isEmpty()) return customData.deepCopy();
        EntityFieldId field = EntityFieldId.fromNbtPath(path.rawPath());
        if (field != null) {
            return switch (field) {
                case POS_XYZ -> {
                    NbtValue.NbtList l = new NbtValue.NbtList();
                    l.add(new NbtValue.NbtDouble(x));
                    l.add(new NbtValue.NbtDouble(y));
                    l.add(new NbtValue.NbtDouble(z));
                    yield l;
                }
                case ROT_YP -> {
                    NbtValue.NbtList l = new NbtValue.NbtList();
                    l.add(new NbtValue.NbtFloat(yaw));
                    l.add(new NbtValue.NbtFloat(pitch));
                    yield l;
                }
                case MOTION_XYZ -> {
                    NbtValue.NbtList l = new NbtValue.NbtList();
                    l.add(new NbtValue.NbtDouble(mx));
                    l.add(new NbtValue.NbtDouble(my));
                    l.add(new NbtValue.NbtDouble(mz));
                    yield l;
                }
                case DISPLAY_TRANSFORMATION -> {
                    NbtValue.NbtList l = new NbtValue.NbtList();
                    for (double d : displayTransformation) l.add(new NbtValue.NbtFloat((float) d));
                    yield l;
                }
                case TAGS -> {
                    NbtValue.NbtList l = new NbtValue.NbtList();
                    for (String t : tags) l.add(new NbtValue.NbtString(t));
                    yield l;
                }
                case HEALTH -> new NbtValue.NbtFloat(health);
                case ABSORPTION -> new NbtValue.NbtFloat(absorption);
                case NO_GRAVITY -> NbtValue.NbtByte.of(noGravity);
                case INVULNERABLE -> NbtValue.NbtByte.of(invulnerable);
                case SILENT -> NbtValue.NbtByte.of(silent);
                case GLOWING -> NbtValue.NbtByte.of(glowing);
                case ON_FIRE -> new NbtValue.NbtShort((short) onFire);
                case AIR -> new NbtValue.NbtShort((short) air);
                case POS_X -> new NbtValue.NbtDouble(x);
                case POS_Y -> new NbtValue.NbtDouble(y);
                case POS_Z -> new NbtValue.NbtDouble(z);
                case ROT_YAW -> new NbtValue.NbtFloat(yaw);
                case ROT_PITCH -> new NbtValue.NbtFloat(pitch);
                default -> MockWorld.readPath(customData, path);
            };
        }
        return MockWorld.readPath(customData, path);
    }

    /** Counts exact Vanilla {@code NbtPath.countMatching} matches against this entity's canonical fields or custom NBT. */
    public int countEntityPath(com.mcfjit.ir.model.CompiledPath path) {
        if (path == null || path.isEmpty()) return 1;
        List<com.mcfjit.ir.model.CompiledPath.PathSegment> segs = path.segments();
        if (segs.get(0) instanceof com.mcfjit.ir.model.CompiledPath.PathSegment.FieldKey fk) {
            EntityFieldId topField = EntityFieldId.fromNbtPath(fk.key());
            if (topField != null && topField != EntityFieldId.CUSTOM_DATA && topField != EntityFieldId.CUSTOM_MERGE) {
                NbtValue topVal = readEntityPath(new com.mcfjit.ir.model.CompiledPath(List.of(segs.get(0)), fk.key()));
                if (topVal != null) {
                    return MockWorld.countPathMatches(topVal, segs.subList(1, segs.size()));
                }
            }
        }
        return MockWorld.countPathMatches(customData, path);
    }

    /**
     * Applies Vanilla-faithful {@code data merge/modify entity} against both canonical
     * {@link EntityFieldId} fields and residual {@link #customData}, returning {@code true}
     * if and only if the entity actually changed (and always {@code false} for players or null values).
     */
    public boolean modifyEntityPath(
            com.mcfjit.ir.model.CompiledPath path,
            NbtValue value,
            com.mcfjit.ir.model.StorageOpKind kind,
            int insertIdx
    ) {
        if ("minecraft:player".equals(this.type) || value == null) {
            return false;
        }
        if (path != null && path.isEmpty()
                && kind == com.mcfjit.ir.model.StorageOpKind.MERGE
                && value instanceof NbtValue.NbtCompound cmp) {
            boolean anyChanged = false;
            NbtValue.NbtCompound residual = null;
            for (var entry : cmp.entries().entrySet()) {
                EntityFieldId fid = EntityFieldId.fromNbtPath(entry.getKey());
                if (fid != null && fid != EntityFieldId.CUSTOM_DATA && fid != EntityFieldId.CUSTOM_MERGE) {
                    if (writeFieldUnchecked(fid, entry.getValue())) {
                        anyChanged = true;
                    }
                } else {
                    if (residual == null) residual = new NbtValue.NbtCompound();
                    residual.put(entry.getKey(), entry.getValue().deepCopy());
                }
            }
            if (residual != null && !residual.entries().isEmpty()) {
                NbtValue.NbtCompound before = this.customData.deepCopy();
                this.customData.mergeFrom(residual);
                if (!before.equals(this.customData)) {
                    anyChanged = true;
                }
            }
            if (anyChanged) markDirtySync();
            return anyChanged;
        }
        boolean ok = MockWorld.writeCompoundPath(this.customData, path, value.deepCopy(), kind, insertIdx);
        if (ok) markDirtySync();
        return ok;
    }

    public boolean writeFieldUnchecked(EntityFieldId field, Object value) {
        if ("minecraft:player".equals(this.type) || value == null) {
            return false;
        }
        try {
            return switch (field) {
                case POS_XYZ -> {
                    double[] v = toDoubleVec(value, 3);
                    if (v == null) yield false;
                    if (Double.compare(this.x, v[0]) == 0 && Double.compare(this.y, v[1]) == 0 && Double.compare(this.z, v[2]) == 0) yield false;
                    this.x = v[0]; this.y = v[1]; this.z = v[2];
                    yield true;
                }
                case POS_X -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.x, nv) == 0) yield false;
                    this.x = nv;
                    yield true;
                }
                case POS_Y -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.y, nv) == 0) yield false;
                    this.y = nv;
                    yield true;
                }
                case POS_Z -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.z, nv) == 0) yield false;
                    this.z = nv;
                    yield true;
                }
                case ROT_YP -> {
                    double[] v = toDoubleVec(value, 2);
                    if (v == null) yield false;
                    float ny = (float) v[0], np = (float) v[1];
                    if (Float.compare(this.yaw, ny) == 0 && Float.compare(this.pitch, np) == 0) yield false;
                    this.yaw = ny; this.pitch = np;
                    yield true;
                }
                case ROT_YAW -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.yaw, nv) == 0) yield false;
                    this.yaw = nv;
                    yield true;
                }
                case ROT_PITCH -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.pitch, nv) == 0) yield false;
                    this.pitch = nv;
                    yield true;
                }
                case MOTION_XYZ -> {
                    double[] v = toDoubleVec(value, 3);
                    if (v == null) yield false;
                    if (Double.compare(this.mx, v[0]) == 0 && Double.compare(this.my, v[1]) == 0 && Double.compare(this.mz, v[2]) == 0) yield false;
                    this.mx = v[0]; this.my = v[1]; this.mz = v[2];
                    yield true;
                }
                case MOTION_X -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.mx, nv) == 0) yield false;
                    this.mx = nv;
                    yield true;
                }
                case MOTION_Y -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.my, nv) == 0) yield false;
                    this.my = nv;
                    yield true;
                }
                case MOTION_Z -> {
                    double nv = toDouble(value);
                    if (Double.compare(this.mz, nv) == 0) yield false;
                    this.mz = nv;
                    yield true;
                }
                case HEALTH -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.health, nv) == 0) yield false;
                    this.health = nv;
                    yield true;
                }
                case ABSORPTION -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.absorption, nv) == 0) yield false;
                    this.absorption = nv;
                    yield true;
                }
                case NO_GRAVITY -> {
                    boolean nv = toBool(value);
                    if (this.noGravity == nv) yield false;
                    this.noGravity = nv;
                    yield true;
                }
                case INVULNERABLE -> {
                    boolean nv = toBool(value);
                    if (this.invulnerable == nv) yield false;
                    this.invulnerable = nv;
                    yield true;
                }
                case SILENT -> {
                    boolean nv = toBool(value);
                    if (this.silent == nv) yield false;
                    this.silent = nv;
                    yield true;
                }
                case GLOWING -> {
                    boolean nv = toBool(value);
                    if (this.glowing == nv) yield false;
                    this.glowing = nv;
                    yield true;
                }
                case ON_FIRE -> {
                    int nv = toInt(value);
                    if (this.onFire == nv) yield false;
                    this.onFire = nv;
                    yield true;
                }
                case ON_GROUND -> {
                    boolean nv = toBool(value);
                    if (this.onGround == nv) yield false;
                    this.onGround = nv;
                    yield true;
                }
                case AIR -> {
                    int nv = toInt(value);
                    if (this.air == nv) yield false;
                    this.air = nv;
                    yield true;
                }
                case FALL_DISTANCE -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.fallDistance, nv) == 0) yield false;
                    this.fallDistance = nv;
                    yield true;
                }
                case SELECTED_ITEM_SLOT -> {
                    int nv = toInt(value);
                    if (this.selectedItemSlot == nv) yield false;
                    this.selectedItemSlot = nv;
                    yield true;
                }
                case NO_AI -> {
                    boolean nv = toBool(value);
                    if (this.noAi == nv) yield false;
                    this.noAi = nv;
                    yield true;
                }
                case CUSTOM_NAME_VISIBLE -> {
                    boolean nv = toBool(value);
                    if (this.customNameVisible == nv) yield false;
                    this.customNameVisible = nv;
                    yield true;
                }
                case DISPLAY_INTERPOLATION -> {
                    int nv = toInt(value);
                    if (this.displayInterpolation == nv) yield false;
                    this.displayInterpolation = nv;
                    yield true;
                }
                case DISPLAY_START_INTERPOLATION -> {
                    int nv = toInt(value);
                    if (this.displayStartInterpolation == nv) yield false;
                    this.displayStartInterpolation = nv;
                    yield true;
                }
                case DISPLAY_BRIGHTNESS -> {
                    int nv;
                    if (value instanceof NbtValue.NbtCompound cmp) {
                        int b = cmp.get("block") != null ? cmp.get("block").asInt() : 0;
                        int s = cmp.get("sky") != null ? cmp.get("sky").asInt() : 0;
                        nv = (b << 4) | (s << 20);
                    } else {
                        nv = toInt(value);
                    }
                    if (this.displayBrightness == nv) yield false;
                    this.displayBrightness = nv;
                    yield true;
                }
                case DISPLAY_VIEW_RANGE -> {
                    float nv = (float) toDouble(value);
                    if (Float.compare(this.displayViewRange, nv) == 0) yield false;
                    this.displayViewRange = nv;
                    yield true;
                }
                case DISPLAY_TRANSFORMATION -> {
                    double[] next;
                    if (value instanceof double[] arr) {
                        next = Arrays.copyOf(arr, arr.length);
                    } else if (value instanceof NbtValue.NbtList l) {
                        next = new double[l.size()];
                        for (int i = 0; i < l.size(); i++) next[i] = l.get(i).asDouble();
                    } else if (value instanceof NbtValue.NbtCompound cmp) {
                        next = Arrays.copyOf(this.displayTransformation, 6);
                        if (cmp.get("translation") instanceof NbtValue.NbtList tl && tl.size() >= 3) {
                            next[0] = tl.get(0).asDouble();
                            next[1] = tl.get(1).asDouble();
                            next[2] = tl.get(2).asDouble();
                        }
                        if (cmp.get("scale") instanceof NbtValue.NbtList sl && sl.size() >= 3) {
                            next[3] = sl.get(0).asDouble();
                            next[4] = sl.get(1).asDouble();
                            next[5] = sl.get(2).asDouble();
                        }
                    } else {
                        double[] v = toDoubleVec(value, 3);
                        if (v == null) yield false;
                        next = Arrays.copyOf(this.displayTransformation, 6);
                        next[0] = v[0]; next[1] = v[1]; next[2] = v[2];
                    }
                    if (Arrays.equals(this.displayTransformation, next)) yield false;
                    this.displayTransformation = next;
                    yield true;
                }
                case CUSTOM_DATA -> {
                    if (value instanceof NbtValue.NbtCompound c) {
                        if (this.customData.equals(c)) yield false;
                        this.customData = c.deepCopy();
                        yield true;
                    } else if (value instanceof NbtValue nv) {
                        NbtValue old = this.customData.get("value");
                        if (Objects.equals(old, nv)) yield false;
                        this.customData.put("value", nv.deepCopy());
                        yield true;
                    }
                    yield false;
                }
                case CUSTOM_MERGE -> {
                    if (!(value instanceof NbtValue.NbtCompound c) || c.entries().isEmpty()) yield false;
                    NbtValue.NbtCompound before = this.customData.deepCopy();
                    this.customData.mergeFrom(c);
                    yield !before.equals(this.customData);
                }
                case TAGS -> {
                    if (!(value instanceof NbtValue.NbtList list)) yield false;
                    LinkedHashSet<String> next = new LinkedHashSet<>(list.size());
                    for (NbtValue el : list.elements()) next.add(el.asString());
                    if (this.tags.equals(next)) yield false;
                    this.tags.clear();
                    this.tags.addAll(next);
                    yield true;
                }
                default -> false;
            };
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        if (v instanceof Boolean b) return b ? 1.0 : 0.0;
        return Double.parseDouble(String.valueOf(v));
    }

    private static int toInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        if (v instanceof Boolean b) return b ? 1 : 0;
        return Integer.parseInt(String.valueOf(v));
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof NbtValue nv) return nv.asBoolean();
        return Boolean.parseBoolean(String.valueOf(v));
    }

    private static double[] toDoubleVec(Object v, int len) {
        if (v instanceof double[] arr) return arr.length >= len ? arr : null;
        if (v instanceof float[] arr) {
            if (arr.length < len) return null;
            double[] out = new double[len];
            for (int i = 0; i < len; i++) out[i] = arr[i];
            return out;
        }
        if (v instanceof NbtValue.NbtList l) {
            if (l.size() < len) return null;
            double[] out = new double[len];
            for (int i = 0; i < len; i++) out[i] = l.get(i).asDouble();
            return out;
        }
        return null;
    }

    public MockEntity deepCopy() {
        MockEntity copy = new MockEntity(id, type, name, x, y, z);
        copy.yaw = yaw;
        copy.pitch = pitch;
        copy.mx = mx;
        copy.my = my;
        copy.mz = mz;
        copy.health = health;
        copy.absorption = absorption;
        copy.noGravity = noGravity;
        copy.invulnerable = invulnerable;
        copy.silent = silent;
        copy.glowing = glowing;
        copy.onFire = onFire;
        copy.customNameVisible = customNameVisible;
        copy.onGround = onGround;
        copy.sneaking = sneaking;
        // === PREDICATE IR V2 ===
        copy.sprinting = sprinting;
        copy.swimming = swimming;
        copy.flying = flying;
        copy.baby = baby;
        copy.inWater = inWater;
        copy.fallFlying = fallFlying;
        copy.air = air;
        copy.fallDistance = fallDistance;
        copy.selectedItemSlot = selectedItemSlot;
        copy.noAi = noAi;
        copy.displayTransformation = Arrays.copyOf(displayTransformation, displayTransformation.length);
        copy.displayInterpolation = displayInterpolation;
        copy.displayStartInterpolation = displayStartInterpolation;
        copy.displayBrightness = displayBrightness;
        copy.displayViewRange = displayViewRange;
        copy.tags.addAll(tags);
        copy.customData = customData.deepCopy();
        copy.alive = alive;
        copy.vehicleId = vehicleId;
        copy.passengerIds.addAll(passengerIds);
        copy.ownerId = ownerId;
        copy.attackerId = attackerId;
        copy.targetId = targetId;
        copy.originId = originId;
        copy.leasherId = leasherId;
        copy.controllerId = controllerId;
        copy.itemSlots.putAll(itemSlots);
        copy.eyeHeight = eyeHeight;
        copy.dimension = dimension;
        for (var e : activeEffects.entrySet()) {
            copy.activeEffects.put(e.getKey(), Arrays.copyOf(e.getValue(), e.getValue().length));
        }
        copy.attributeBases.putAll(attributeBases);
        for (var e : attributeModifiers.entrySet()) {
            Map<String, double[]> m = new LinkedHashMap<>();
            for (var me : e.getValue().entrySet()) m.put(me.getKey(), Arrays.copyOf(me.getValue(), me.getValue().length));
            copy.attributeModifiers.put(e.getKey(), m);
        }
        copy.xpPoints = xpPoints;
        copy.xpLevels = xpLevels;
        copy.gameMode = gameMode;
        copy.clientInputMask = clientInputMask;
        copy.tickCount = tickCount;
        copy.team = team;
        copy.enchantments.putAll(enchantments);
        return copy;
    }

    public boolean semanticallyEquals(MockEntity o) {
        if (this == o) return true;
        if (o == null) return false;
        if (activeEffects.size() != o.activeEffects.size()) return false;
        for (var e : activeEffects.entrySet()) {
            if (!Arrays.equals(e.getValue(), o.activeEffects.get(e.getKey()))) return false;
        }
        if (attributeModifiers.size() != o.attributeModifiers.size()) return false;
        for (var e : attributeModifiers.entrySet()) {
            Map<String, double[]> om = o.attributeModifiers.get(e.getKey());
            if (om == null || om.size() != e.getValue().size()) return false;
            for (var me : e.getValue().entrySet()) {
                if (!Arrays.equals(me.getValue(), om.get(me.getKey()))) return false;
            }
        }
        return id == o.id
                && Objects.equals(type, o.type)
                && Objects.equals(name, o.name)
                && Double.compare(x, o.x) == 0
                && Double.compare(y, o.y) == 0
                && Double.compare(z, o.z) == 0
                && Float.compare(yaw, o.yaw) == 0
                && Float.compare(pitch, o.pitch) == 0
                && Double.compare(mx, o.mx) == 0
                && Double.compare(my, o.my) == 0
                && Double.compare(mz, o.mz) == 0
                && Float.compare(health, o.health) == 0
                && Float.compare(absorption, o.absorption) == 0
                && noGravity == o.noGravity
                && invulnerable == o.invulnerable
                && silent == o.silent
                && glowing == o.glowing
                && onFire == o.onFire
                && customNameVisible == o.customNameVisible
                && onGround == o.onGround
                && sneaking == o.sneaking
                && sprinting == o.sprinting
                && swimming == o.swimming
                && flying == o.flying
                && baby == o.baby
                && inWater == o.inWater
                && fallFlying == o.fallFlying
                && air == o.air
                && Float.compare(fallDistance, o.fallDistance) == 0
                && selectedItemSlot == o.selectedItemSlot
                && noAi == o.noAi
                && Arrays.equals(displayTransformation, o.displayTransformation)
                && displayInterpolation == o.displayInterpolation
                && displayStartInterpolation == o.displayStartInterpolation
                && displayBrightness == o.displayBrightness
                && Float.compare(displayViewRange, o.displayViewRange) == 0
                && Objects.equals(tags, o.tags)
                && Objects.equals(customData, o.customData)
                && alive == o.alive
                && vehicleId == o.vehicleId
                && Objects.equals(passengerIds, o.passengerIds)
                && ownerId == o.ownerId
                && attackerId == o.attackerId
                && targetId == o.targetId
                && originId == o.originId
                && leasherId == o.leasherId
                && controllerId == o.controllerId
                && Objects.equals(itemSlots, o.itemSlots)
                && Double.compare(eyeHeight, o.eyeHeight) == 0
                && Objects.equals(dimension, o.dimension)
                && Objects.equals(attributeBases, o.attributeBases)
                && xpPoints == o.xpPoints
                && xpLevels == o.xpLevels
                && gameMode == o.gameMode
                && clientInputMask == o.clientInputMask
                && tickCount == o.tickCount
                && Objects.equals(team, o.team)
                && Objects.equals(enchantments, o.enchantments);
    }

    @Override
    public String toString() {
        return "MockEntity{id=" + id + ", type=" + type + ", name=" + name
                + ", pos=(" + x + "," + y + "," + z + "), rot=(" + yaw + "," + pitch + "), tags=" + tags + "}";
    }
}
