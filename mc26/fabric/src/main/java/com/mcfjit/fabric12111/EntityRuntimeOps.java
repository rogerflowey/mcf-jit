package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
//? } else {
//import net.minecraft.commands.CommandBuildContext;
//import net.minecraft.commands.Commands;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#ENTITY} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns entity properties, decoupled field reads/writes, sync fences, tags, teleports, rotations,
 * facing math, summon, kill, and entity item ops — all backed by server-scoped {@link ServerRuntimeCaches}.
 */
public final class EntityRuntimeOps {

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private EntityRuntimeOps() {}

    static void clearThreadLocals() {
        TL_MUTABLE_POS.remove();
    }

    // ---- BridgeDomain.ENTITY Core Position / Rotation Getters ----

    public static double getEntityX(Entity e) { return e == null ? 0.0 : e.getX(); }
    public static double getEntityY(Entity e) { return e == null ? 0.0 : e.getY(); }
    public static double getEntityZ(Entity e) { return e == null ? 0.0 : e.getZ(); }
    public static float getEntityYaw(Entity e) { return e == null ? 0.0f : e.getYRot(); }
    public static float getEntityPitch(Entity e) { return e == null ? 0.0f : e.getXRot(); }

    public static double entityEyeHeight(Entity executor, int anchorBit) {
        return (anchorBit == 1 && executor != null) ? (double) executor.getEyeHeight() : 0.0;
    }

    public static ServerLevel entityLevel(ServerLevel currentLevel, Entity entity) {
        if (entity != null && entity.level() instanceof ServerLevel sl) {
            return sl;
        }
        return currentLevel;
    }

    // ---- Decoupled Entity Field Reads / Writes & Sync Fences ----

    private static boolean hasPassengersSafe(Entity e) {
        List<Entity> p = e.getPassengers();
        return p != null && !p.isEmpty();
    }

    private static int countSaveablePassengers(Entity e) {
        List<Entity> p = e.getPassengers();
        if (p == null || p.isEmpty()) return 0;
        int count = 0;
        for (int i = 0; i < p.size(); i++) {
            Entity child = p.get(i);
            if (child == null || child instanceof ServerPlayer) continue;
            count++;
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    public static int readEntityField(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        EntityFieldId field = (EntityFieldId) fieldIdObj;
        boolean present = true;
        double raw;
        switch (field) {
            case POS_X -> {
                Entity v = target.getVehicle();
                raw = (v != null) ? v.getX() : target.getX();
            }
            case POS_Y -> raw = target.getY();
            case POS_Z -> {
                Entity v = target.getVehicle();
                raw = (v != null) ? v.getZ() : target.getZ();
            }
            case POS_XYZ -> raw = 3.0;
            case ROT_YAW -> raw = target.getYRot();
            case ROT_PITCH -> raw = target.getXRot();
            case ROT_YP -> raw = 2.0;
            case MOTION_X -> raw = target.getDeltaMovement().x;
            case MOTION_Y -> raw = target.getDeltaMovement().y;
            case MOTION_Z -> raw = target.getDeltaMovement().z;
            case MOTION_XYZ -> raw = 3.0;
            case HEALTH -> {
                if (target instanceof LivingEntity le) {
                    raw = le.getHealth();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case ABSORPTION -> {
                if (target instanceof LivingEntity le) {
                    raw = le.getAbsorptionAmount();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case DISPLAY_INTERPOLATION -> {
                if (target instanceof Display d) {
                    raw = ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case DISPLAY_START_INTERPOLATION -> {
                // Vanilla Display.addAdditionalSaveData never serializes write-only `start_interpolation`.
                present = false;
                raw = 0.0;
            }
            case DISPLAY_VIEW_RANGE -> {
                if (target instanceof Display d) {
                    raw = ((InvokerDisplay) d).mcfjit$getViewRange();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case DISPLAY_BRIGHTNESS -> {
                // Vanilla Display serializes `brightness` via storeNullable as {block, sky} CompoundTag (size 2).
                if (target instanceof Display d && ((InvokerDisplay) d).mcfjit$getBrightnessOverride() != null) {
                    raw = 2.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case NO_GRAVITY -> {
                if (target.isNoGravity()) {
                    raw = 1.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            //? if >=26.3 {
            case INVULNERABLE -> raw = target.isPermanentlyInvulnerable() ? 1.0 : 0.0;
            //? } else {
            //case INVULNERABLE -> raw = target.isInvulnerable() ? 1.0 : 0.0;
            //? }
            case SILENT -> {
                if (target.isSilent()) {
                    raw = 1.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case GLOWING -> {
                if (target.hasGlowingTag()) {
                    raw = 1.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case ON_FIRE -> raw = target.getRemainingFireTicks();
            case CUSTOM_NAME_VISIBLE -> {
                if (target.isCustomNameVisible()) {
                    raw = 1.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case TAGS -> {
                Set<String> tags = target.entityTags();
                if (tags != null && !tags.isEmpty()) {
                    raw = tags.size();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case PASSENGERS -> {
                int count = countSaveablePassengers(target);
                if (count > 0) {
                    raw = count;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case ON_GROUND -> raw = target.onGround() ? 1.0 : 0.0;
            case AIR -> raw = target.getAirSupply();
            case FALL_DISTANCE -> raw = target.fallDistance;
            case SELECTED_ITEM_SLOT -> {
                if (target instanceof Player p) {
                    raw = p.getInventory().getSelectedSlot();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            case NO_AI -> {
                if (target instanceof Mob m && m.isNoAi()) {
                    raw = 1.0;
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            default -> {
                present = false;
                raw = 0.0;
            }
        }
        if (!present) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = Mth.floor(raw * scale);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    private static final EntityFieldId[] ENTITY_FIELD_VALUES = EntityFieldId.values();

    public static boolean writeEntityLocalFieldDouble(Entity target, int fieldOrdinal, double val) {
        if (target == null || target instanceof Player) return false;
        return switch (ENTITY_FIELD_VALUES[fieldOrdinal]) {
            case POS_X -> {
                if (Double.compare(target.getX(), val) == 0) yield false;
                target.setPos(val, target.getY(), target.getZ());
                yield true;
            }
            case POS_Y -> {
                if (Double.compare(target.getY(), val) == 0) yield false;
                target.setPos(target.getX(), val, target.getZ());
                yield true;
            }
            case POS_Z -> {
                if (Double.compare(target.getZ(), val) == 0) yield false;
                target.setPos(target.getX(), target.getY(), val);
                yield true;
            }
            case MOTION_X -> {
                Vec3 m = target.getDeltaMovement();
                if (Double.compare(m.x, val) == 0) yield false;
                target.setDeltaMovement(val, m.y, m.z);
                yield true;
            }
            case MOTION_Y -> {
                Vec3 m = target.getDeltaMovement();
                if (Double.compare(m.y, val) == 0) yield false;
                target.setDeltaMovement(m.x, val, m.z);
                yield true;
            }
            case MOTION_Z -> {
                Vec3 m = target.getDeltaMovement();
                if (Double.compare(m.z, val) == 0) yield false;
                target.setDeltaMovement(m.x, m.y, val);
                yield true;
            }
            case FALL_DISTANCE -> {
                if (Double.compare(target.fallDistance, val) == 0) yield false;
                target.fallDistance = val;
                yield true;
            }
            default -> false;
        };
    }

    public static boolean writeEntityLocalFieldFloat(Entity target, int fieldOrdinal, float val) {
        if (target == null || target instanceof Player) return false;
        return switch (ENTITY_FIELD_VALUES[fieldOrdinal]) {
            case ROT_YAW -> {
                if (Float.compare(target.getYRot(), val) == 0) yield false;
                target.setYRot(val);
                yield true;
            }
            case ROT_PITCH -> {
                if (Float.compare(target.getXRot(), val) == 0) yield false;
                target.setXRot(val);
                yield true;
            }
            case HEALTH -> {
                if (!(target instanceof LivingEntity le)) yield false;
                if (Float.compare(le.getHealth(), val) == 0) yield false;
                le.setHealth(val);
                yield true;
            }
            case ABSORPTION -> {
                if (!(target instanceof LivingEntity le)) yield false;
                if (Float.compare(le.getAbsorptionAmount(), val) == 0) yield false;
                le.setAbsorptionAmount(val);
                yield true;
            }
            case DISPLAY_VIEW_RANGE -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                if (Float.compare(inv.mcfjit$getViewRange(), val) == 0) yield false;
                inv.mcfjit$setViewRange(val);
                yield true;
            }
            case FALL_DISTANCE -> {
                double dv = val;
                if (Double.compare(target.fallDistance, dv) == 0) yield false;
                target.fallDistance = dv;
                yield true;
            }
            default -> false;
        };
    }

    public static boolean writeEntityLocalFieldInt(Entity target, int fieldOrdinal, int val) {
        if (target == null || target instanceof Player) return false;
        return switch (ENTITY_FIELD_VALUES[fieldOrdinal]) {
            case AIR -> {
                if (target.getAirSupply() == val) yield false;
                target.setAirSupply(val);
                yield true;
            }
            case ON_FIRE -> {
                if (target.getRemainingFireTicks() == val) yield false;
                target.setRemainingFireTicks(val);
                yield true;
            }
            case DISPLAY_INTERPOLATION -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                if (inv.mcfjit$getTransformationInterpolationDuration() == val) yield false;
                inv.mcfjit$setTransformationInterpolationDuration(val);
                yield true;
            }
            case DISPLAY_START_INTERPOLATION -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                inv.mcfjit$setTransformationInterpolationDelay(val);
                yield true;
            }
            case DISPLAY_BRIGHTNESS -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                Brightness next = Brightness.unpack(val);
                if (Objects.equals(inv.mcfjit$getBrightnessOverride(), next)) yield false;
                inv.mcfjit$setBrightnessOverride(next);
                yield true;
            }
            default -> false;
        };
    }

    public static boolean writeEntityLocalFieldBool(Entity target, int fieldOrdinal, boolean val) {
        if (target == null || target instanceof Player) return false;
        return switch (ENTITY_FIELD_VALUES[fieldOrdinal]) {
            case NO_GRAVITY -> {
                if (target.isNoGravity() == val) yield false;
                target.setNoGravity(val);
                yield true;
            }
            //? if >=26.3 {
            case INVULNERABLE -> {
                if (target.isPermanentlyInvulnerable() == val) yield false;
                target.setPermanentlyInvulnerable(val);
                yield true;
            }
            //? } else {
            //case INVULNERABLE -> {
            //    if (target.isInvulnerable() == val) yield false;
            //    target.setInvulnerable(val);
            //    yield true;
            //}
            //? }
            case SILENT -> {
                if (target.isSilent() == val) yield false;
                target.setSilent(val);
                yield true;
            }
            case GLOWING -> {
                if (target.hasGlowingTag() == val) yield false;
                target.setGlowingTag(val);
                yield true;
            }
            case ON_GROUND -> {
                if (target.onGround() == val) yield false;
                target.setOnGround(val);
                yield true;
            }
            case CUSTOM_NAME_VISIBLE -> {
                if (target.isCustomNameVisible() == val) yield false;
                target.setCustomNameVisible(val);
                yield true;
            }
            case NO_AI -> {
                if (!(target instanceof Mob m)) yield false;
                if (m.isNoAi() == val) yield false;
                m.setNoAi(val);
                yield true;
            }
            default -> false;
        };
    }

    public static boolean writeEntityLocalFieldObj(ServerLevel level, Entity target, int fieldOrdinal, Object val) {
        return applyEntityFieldWrite(level, target, ENTITY_FIELD_VALUES[fieldOrdinal], val);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldDouble(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, double val,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return writeEntityLocalFieldDouble(target, fieldOrdinal, val);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldFloat(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, float val,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return writeEntityLocalFieldFloat(target, fieldOrdinal, val);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldInt(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, int val,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return writeEntityLocalFieldInt(target, fieldOrdinal, val);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldBool(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, boolean val,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return writeEntityLocalFieldBool(target, fieldOrdinal, val);
    }

    @SuppressWarnings("unchecked")
    public static boolean writeEntityFieldObj(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, int fieldOrdinal, Object val,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        return applyEntityFieldWrite(level, target, ENTITY_FIELD_VALUES[fieldOrdinal], val);
    }

    public static void syncEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        // Intentional no-op on MC 26.x: setters sync SynchedEntityData immediately.
    }

    public static void syncEntityLocal(Entity target) {
        // Intentional no-op on MC 26.x.
    }

    static boolean applyEntityFieldWrite(Entity target, EntityFieldId field, Object val) {
        ServerLevel level = (target != null && target.level() instanceof ServerLevel sl) ? sl : null;
        return applyEntityFieldWrite(level, target, field, val);
    }

    static boolean applyEntityFieldWrite(@Nullable ServerLevel level, Entity target, EntityFieldId field, Object val) {
        // Exact Vanilla EntityDataAccessor.setData() parity: players cannot be modified via entity data,
        // and missing (null) storage/entity sources fail without mutating the target!
        if (target == null || target instanceof Player || val == null) return false;
        return switch (field) {
            case DISPLAY_TRANSFORMATION -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                Transformation next = null;
                if (val instanceof NbtValue nv) {
                    ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
                    Optional<Transformation> t = caches.transformationsByIdentity.get(nv);
                    if (t == null) {
                        t = caches.transformations.computeIfAbsent(nv, key -> {
                            Tag mcTag = NbtRuntimeOps.irNbtToMcTag(key);
                            return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result();
                        });
                        if (t != null) {
                            caches.transformationsByIdentity.put(nv, t);
                        }
                    }
                    if (t != null && t.isPresent()) next = t.get();
                } else if (val instanceof Tag mcTag) {
                    next = Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result().orElse(null);
                }
                if (next == null) yield false;
                Transformation prev = null;
                try {
                    SynchedEntityData ed = display.getEntityData();
                    if (ed != null) prev = InvokerDisplay.mcfjit$createTransformation(ed);
                } catch (AssertionError ignored) {
                    // Non-Mixin unit test harness
                }
                if (prev != null && prev.equals(next)) yield false;
                inv.mcfjit$setTransformation(next);
                yield true;
            }
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, AIR, ON_FIRE ->
                    writeEntityLocalFieldInt(target, field.ordinal(), NbtRuntimeOps.toInt(val));
            case DISPLAY_VIEW_RANGE, ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION ->
                    writeEntityLocalFieldFloat(target, field.ordinal(), (float) NbtRuntimeOps.toDouble(val));
            case FALL_DISTANCE, POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z ->
                    writeEntityLocalFieldDouble(target, field.ordinal(), NbtRuntimeOps.toDouble(val));
            case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, CUSTOM_NAME_VISIBLE, ON_GROUND, NO_AI ->
                    writeEntityLocalFieldBool(target, field.ordinal(), NbtRuntimeOps.toBool(val));
            case DISPLAY_BRIGHTNESS -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                Brightness next;
                if (val instanceof NbtValue.NbtCompound cmp) {
                    int b = cmp.get("block") != null ? cmp.get("block").asInt() : 0;
                    int s = cmp.get("sky") != null ? cmp.get("sky").asInt() : 0;
                    next = new Brightness(b, s);
                } else if (val instanceof CompoundTag cmp) {
                    next = new Brightness(cmp.getIntOr("block", 0), cmp.getIntOr("sky", 0));
                } else {
                    next = Brightness.unpack(NbtRuntimeOps.toInt(val));
                }
                if (Objects.equals(inv.mcfjit$getBrightnessOverride(), next)) yield false;
                inv.mcfjit$setBrightnessOverride(next);
                yield true;
            }
            case POS_XYZ -> {
                double nx, ny, nz;
                if (val instanceof double[] d && d.length == 3) {
                    nx = d[0]; ny = d[1]; nz = d[2];
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    nx = NbtRuntimeOps.toDouble(lt.get(0));
                    ny = NbtRuntimeOps.toDouble(lt.get(1));
                    nz = NbtRuntimeOps.toDouble(lt.get(2));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    nx = nl.get(0).asDouble();
                    ny = nl.get(1).asDouble();
                    nz = nl.get(2).asDouble();
                } else {
                    yield false;
                }
                if (Double.compare(target.getX(), nx) == 0
                        && Double.compare(target.getY(), ny) == 0
                        && Double.compare(target.getZ(), nz) == 0) {
                    yield false;
                }
                target.setPos(nx, ny, nz);
                yield true;
            }
            case ROT_YP -> {
                float nyaw, npitch;
                if (val instanceof double[] d && d.length == 2) {
                    nyaw = (float) d[0]; npitch = (float) d[1];
                } else if (val instanceof float[] f && f.length == 2) {
                    nyaw = f[0]; npitch = f[1];
                } else if (val instanceof ListTag lt && lt.size() == 2) {
                    nyaw = (float) NbtRuntimeOps.toDouble(lt.get(0));
                    npitch = (float) NbtRuntimeOps.toDouble(lt.get(1));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 2) {
                    nyaw = (float) nl.get(0).asDouble();
                    npitch = (float) nl.get(1).asDouble();
                } else {
                    yield false;
                }
                if (Float.compare(target.getYRot(), nyaw) == 0 && Float.compare(target.getXRot(), npitch) == 0) {
                    yield false;
                }
                target.setYRot(nyaw);
                target.setXRot(npitch);
                yield true;
            }
            case MOTION_XYZ -> {
                double mx, my, mz;
                if (val instanceof double[] d && d.length == 3) {
                    mx = d[0]; my = d[1]; mz = d[2];
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    mx = NbtRuntimeOps.toDouble(lt.get(0));
                    my = NbtRuntimeOps.toDouble(lt.get(1));
                    mz = NbtRuntimeOps.toDouble(lt.get(2));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    mx = nl.get(0).asDouble();
                    my = nl.get(1).asDouble();
                    mz = nl.get(2).asDouble();
                } else {
                    yield false;
                }
                Vec3 m = target.getDeltaMovement();
                if (Double.compare(m.x, mx) == 0 && Double.compare(m.y, my) == 0 && Double.compare(m.z, mz) == 0) {
                    yield false;
                }
                target.setDeltaMovement(mx, my, mz);
                yield true;
            }
            case CUSTOM_MERGE -> {
                boolean changed;
                if (val instanceof NbtValue.NbtCompound cmp) {
                    changed = mergeEntityNbt(target, (CompoundTag) NbtRuntimeOps.irNbtToMcTag(cmp));
                } else if (val instanceof CompoundTag mcCmp) {
                    changed = mergeEntityNbt(target, mcCmp);
                } else {
                    yield false;
                }
                if (changed) {
                    invalidateActiveCssCaches(level, target);
                }
                yield changed;
            }
            case TAGS -> {
                Set<String> nextTags;
                if (val instanceof NbtValue.NbtList list) {
                    nextTags = new LinkedHashSet<>(list.size());
                    for (NbtValue el : list.elements()) nextTags.add(el.asString());
                } else if (val instanceof ListTag lt) {
                    nextTags = new LinkedHashSet<>(lt.size());
                    for (Tag el : lt) {
                        if (el instanceof StringTag st) nextTags.add(st.value());
                    }
                } else {
                    yield false;
                }
                if (target.entityTags().equals(nextTags)) yield false;
                for (String old : new ArrayList<>(target.entityTags())) target.removeTag(old);
                for (String tag : nextTags) target.addTag(tag);
                yield true;
            }
            default -> false;
        };
    }

    private static void invalidateActiveCssCaches(@Nullable ServerLevel level, @Nullable Entity target) {
        MinecraftServer srv = level != null ? level.getServer()
                : (target != null && target.level() instanceof ServerLevel sl ? sl.getServer() : null);
        ServerJitManager mgr = ServerJitManager.getIfPresent(srv);
        if (mgr != null) {
            mgr.invalidateActiveCssCaches();
        }
    }

    private static boolean mergeEntityNbt(Entity entity, CompoundTag patch) {
        if (entity instanceof Player || patch == null || patch.isEmpty()) return false;
        Set<String> patchKeys = patch.keySet();
        // Fast path: single-key `data` merge directly on Entity.customData (zero save/load!)
        if (patchKeys.size() == 1 && patchKeys.contains("data")
                && com.mcfjit.turbo.nbt.EntityNbtFilterBridge.hasDirectEntityDataKey(entity)
                && com.mcfjit.turbo.nbt.EntityNbtFilterBridge.usesVanillaSaveWithoutId(entity)
                && com.mcfjit.turbo.nbt.EntityNbtFilterBridge.usesVanillaLoad(entity)) {
            Tag dataVal = patch.get("data");
            if (dataVal instanceof CompoundTag srcData) {
                CompoundTag cur = com.mcfjit.turbo.nbt.EntityNbtFilterBridge.readEntityCustomDataReadOnly(entity);
                CompoundTag working = (cur == null || cur.isEmpty()) ? new CompoundTag() : cur.copy();
                if (!NbtRuntimeOps.mergeAndDetectChange(working, srcData, false)) {
                    return false;
                }
                com.mcfjit.turbo.nbt.EntityNbtFilterBridge.writeEntityCustomDataDirect(entity, working);
                return true;
            }
        }
        return com.mcfjit.turbo.nbt.EntityNbtFilterBridge.modifyEntitySelective(
                entity, patchKeys, working -> NbtRuntimeOps.mergeAndDetectChange(working, patch, false));
    }

    // ---- Tags, Entity Data Exists, Teleport, Rotate, Facing, Summon, Kill, Items ----

    public static void modifyTag(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String tag,
            boolean add
    ) {
        List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(
                targetRefObj, level, exec, x, y, z, null, List.of());
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            boolean ok = add ? e.addTag(tag) : e.removeTag(tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    @Nullable
    static Entity findEntityByUuidAcrossLevels(ServerLevel level, String raw) {
        if (level == null || raw == null || raw.length() != 36
                || raw.charAt(8) != '-' || raw.charAt(13) != '-'
                || raw.charAt(18) != '-' || raw.charAt(23) != '-') {
            return null;
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        Entity found = level.getEntity(uuid);
        if (found != null) return found;
        var server = level.getServer();
        if (server != null) {
            for (ServerLevel sl : server.getAllLevels()) {
                if (sl != level) {
                    found = sl.getEntity(uuid);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }

    static boolean allowsSelectors(@Nullable JitExecState state, ServerLevel level) {
        CommandSourceStack fallbackBase = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
        CommandSourceStack permSrc = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(
                state, level != null ? level.getServer() : null, fallbackBase);
        if (permSrc == null) return true;
        //? if >=26.4 {
        return permSrc.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ENTITY_SELECTORS);
        //? } else {
        //return EntitySelectorParser.allowSelectors(permSrc);
        //? }
    }

    public static void modifyTagDyn(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetObj,
            String tag,
            boolean add
    ) {
        if (level == null || targetObj == null || tag == null || tag.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<Entity> targets;
        if (targetObj instanceof EntityRef || targetObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef) {
            targets = SelectorRuntimeOps.resolveEntitiesObj(targetObj, level, exec, x, y, z, null, List.of());
        } else if (targetObj instanceof SelectorPlan plan) {
            targets = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, true);
        } else if (targetObj instanceof Entity e) {
            targets = List.of(e);
        } else if (targetObj instanceof EntitySelector es) {
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.deriveSourceFromBase(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                targets = new ArrayList<>(es.findEntities(css));
            } catch (Exception ignored) {
                targets = List.of();
            }
        } else if (targetObj instanceof String s) {
            if (s.startsWith("@")) {
                if (!allowsSelectors(state, level)) {
                    targets = List.of();
                } else if ("@s".equals(s)) {
                    targets = exec == null ? List.of() : List.of(exec);
                } else {
                    try {
                        StringReader reader = new StringReader(s);
                        EntitySelector es = new EntitySelectorParser(reader, true).parse();
                        if (reader.canRead()) {
                            targets = List.of();
                        } else {
                            CommandSourceStack css = CommandDispatchRuntimeOps.deriveSourceFromBase(
                                    state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                            targets = new ArrayList<>(es.findEntities(css));
                        }
                    } catch (Exception ignored) {
                        targets = List.of();
                    }
                }
            } else {
                Entity found = level.getServer() != null
                        ? level.getServer().getPlayerList().getPlayerByName(s) : null;
                if (found == null) {
                    found = findEntityByUuidAcrossLevels(level, s);
                }
                targets = found == null ? List.of() : List.of(found);
            }
        } else {
            targets = List.of();
        }
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            boolean ok = add ? e.addTag(tag) : e.removeTag(tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    public static boolean entityDataExists(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj
    ) {
        return entityDataExists(level, exec, x, y, z, targetRefObj, pathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static boolean entityDataExists(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(targetRefObj, level, exec, x, y, z, macroArgs, params);
        if (e == null) return false;
        CompiledPath path = (CompiledPath) pathObj;
        Boolean fast = NbtRuntimeOps.tryFastEntityDataExists(level, e, path, macroArgs, params);
        if (fast != null) return fast;
        CompoundTag partial = NbtRuntimeOps.saveEntityForDataExists(e, path);
        return NbtRuntimeOps.readMcTagPath(level, partial, path, macroArgs, params) != null;
    }

    public static int entityDataCount(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object compiledPathObj
    ) {
        return entityDataCount(level, exec, x, y, z, entityRefObj, compiledPathObj, null, List.of());
    }

    @SuppressWarnings("unchecked")
    public static int entityDataCount(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object compiledPathObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (!(compiledPathObj instanceof CompiledPath path)) {
            return -1;
        }
        List<String> params = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        Entity e;
        if (entityRefObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef linked) {
            if (level == null) return -1;
            List<Entity> list = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
            e = list.size() == 1 ? list.get(0) : null;
        } else if (entityRefObj instanceof EntityRef ref) {
            if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
                e = exec;
            } else if (ref instanceof EntityRef.SingleSelector ss) {
                if (level == null) return -1;
                List<Entity> list = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, ss.selector(), false);
                e = list.size() == 1 ? list.get(0) : null;
            } else {
                if (level == null) return -1;
                e = SelectorRuntimeOps.resolveEntityRef(ref, level, exec, x, y, z, macroArgs, params);
            }
        } else {
            return -1;
        }
        if (e == null) return -1;
        int fastCount = NbtRuntimeOps.tryFastEntityDataCount(level, e, path, macroArgs, params);
        if (fastCount >= 0) return fastCount;
        CompoundTag partial = NbtRuntimeOps.saveEntityForDataExists(e, path);
        return NbtRuntimeOps.countMcTagPath(level, partial, path, macroArgs, params);
    }

    @Nullable
    static Entity teleportEntityReturningMoved(
            Entity target, ServerLevel level, double tx, double ty, double tz,
            float yaw, float pitch, boolean preserveRotation
    ) {
        if (target == null || target.isRemoved()) {
            return null;
        }
        Set<Relative> relatives = preserveRotation ? Relative.ROTATION : Set.of();
        float effYaw = preserveRotation ? 0.0f : yaw;
        float effPitch = preserveRotation ? 0.0f : pitch;
        if (target instanceof ServerPlayer) {
            return target.teleportTo(level, tx, ty, tz, relatives, effYaw, effPitch, true) ? target : null;
        }
        return target.teleport(new TeleportTransition(
                level, new Vec3(tx, ty, tz), Vec3.ZERO, effYaw, effPitch, relatives, TeleportTransition.DO_NOTHING));
    }

    static void applyPostTeleportState(Entity target) {
        if (target == null || target.isRemoved()) return;
        if (!(target instanceof LivingEntity le) || !le.isFallFlying()) {
            Vec3 dm = target.getDeltaMovement();
            if (dm != null && dm.y != 0.0) {
                target.setDeltaMovement(dm.x, 0.0, dm.z);
            }
            target.setOnGround(true);
        }
        if (target instanceof PathfinderMob mob && mob.getNavigation() != null) {
            mob.getNavigation().stop();
        }
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntity(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (targets.isEmpty() || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int succeeded = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity target = targets.get(i);
            if (target == null || target.isRemoved()) {
                continue;
            }
            float yaw = Mth.wrapDegrees(hasRot ? tyaw : target.getYRot());
            float pitch = Math.clamp(Mth.wrapDegrees(hasRot ? tpitch : target.getXRot()), -90.0f, 90.0f);
            Entity moved;
            if (target instanceof LivingEntity || target.level() != level || hasPassengersSafe(target)) {
                moved = teleportEntityReturningMoved(target, level, tx, ty, tz, yaw, pitch, !hasRot);
                if (moved == null) {
                    continue;
                }
            } else {
                target.stopRiding();
                target.setPos(tx, ty, tz);
                if (hasRot) {
                    target.setYRot(yaw);
                    target.setXRot(pitch);
                    target.setYHeadRot(yaw);
                }
                target.setOldPosAndRot();
                moved = target;
            }
            applyPostTeleportState(moved);
            succeeded++;
        }
        state.lastSuccess = succeeded > 0;
        state.lastResult = succeeded;
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityToEntity(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, Object dstRefObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = SelectorRuntimeOps.resolveEntitiesObj(srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity dst = SelectorRuntimeOps.resolveEntityRefObj(dstRefObj, level, exec, x, y, z, macroArgs, params);
        if (srcs.isEmpty() || dst == null || !(dst.level() instanceof ServerLevel dstLevel)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        double dx = dst.getX(), dy = dst.getY(), dz = dst.getZ();
        if (!Level.isInSpawnableBounds(BlockPos.containing(dx, dy, dz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(dst.getYRot());
        float pitch = Math.clamp(Mth.wrapDegrees(dst.getXRot()), -90.0f, 90.0f);
        int succeeded = 0;
        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s == null || s.isRemoved()) continue;
            Entity moved;
            if (s instanceof LivingEntity || s.level() != dstLevel || hasPassengersSafe(s)) {
                moved = teleportEntityReturningMoved(s, dstLevel, dx, dy, dz, yaw, pitch, false);
                if (moved == null) continue;
            } else {
                s.stopRiding();
                s.setPos(dx, dy, dz);
                s.setYRot(yaw);
                s.setXRot(pitch);
                s.setYHeadRot(yaw);
                s.setOldPosAndRot();
                moved = s;
            }
            applyPostTeleportState(moved);
            succeeded++;
        }
        state.lastSuccess = succeeded > 0;
        state.lastResult = succeeded;
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, double tx, double ty, double tz,
            boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = SelectorRuntimeOps.resolveEntitiesObj(srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = SelectorRuntimeOps.resolveEntityRefObj(faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (faceEnt == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        if (srcs.isEmpty() || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        EntityAnchorArgument.Anchor srcAnchor = (state.matAnchor & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        EntityAnchorArgument.Anchor tgtAnchor = (faceAnchorBit & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        Vec3 targetVec = isEnt ? tgtAnchor.apply(faceEnt) : new Vec3(fx, fy, fz);

        int succeeded = 0;
        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s == null || s.isRemoved()) continue;
            Entity moved;
            if (s instanceof LivingEntity || s.level() != level || hasPassengersSafe(s)) {
                moved = teleportEntityReturningMoved(s, level, tx, ty, tz,
                        Mth.wrapDegrees(s.getYRot()),
                        Math.clamp(Mth.wrapDegrees(s.getXRot()), -90.0f, 90.0f),
                        true);
                if (moved == null) {
                    continue;
                }
            } else {
                s.stopRiding();
                s.setPos(tx, ty, tz);
                s.setOldPosAndRot();
                moved = s;
            }
            // P1-36: Apply lookAt & post-teleport state to the NEW entity in `level` (never the discarded cross-dim entity!)
            if (!moved.isRemoved()) {
                if (isEnt && moved instanceof ServerPlayer sp) {
                    sp.lookAt(srcAnchor, faceEnt, tgtAnchor);
                } else {
                    moved.lookAt(srcAnchor, targetVec);
                }
                applyPostTeleportState(moved);
            }
            succeeded++;
        }
        state.lastSuccess = succeeded > 0;
        state.lastResult = succeeded;
    }

    public static Entity summonEntity(
            JitExecState state,
            ServerLevel level,
            double x, double y, double z,
            Object entityTypeIdObj
    ) {
        BlockPos.MutableBlockPos bp = TL_MUTABLE_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (!Level.isInSpawnableBounds(bp)) return null;

        ResourceId typeId = (ResourceId) entityTypeIdObj;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
        Optional<EntityType<?>> optType = caches.entityTypes.get(typeId);
        if (optType == null) {
            optType = caches.entityTypes.computeIfAbsent(typeId,
                    id -> BuiltInRegistries.ENTITY_TYPE.getOptional(caches.toMcId(id)));
        }
        if (optType == null || optType.isEmpty()) return null;
        EntityType<?> type = optType.get();
        if (!type.canSummon()) return null;
        if (level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful()) return null;

        Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        if (entity == null) return null;
        entity.snapTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        }
        return level.tryAddFreshEntityWithPassengers(entity) ? entity : null;
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntity(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            float yaw, float pitch,
            boolean yawRel, boolean pitchRel,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (target instanceof ServerPlayer) {
            float yArg = yawRel ? (yaw - target.getYRot()) : yaw;
            float xArg = pitchRel ? (pitch - target.getXRot()) : pitch;
            target.forceSetRotation(yArg, yawRel, xArg, pitchRel);
        } else {
            float newPitch = Math.clamp(pitch, -90.0f, 90.0f);
            target.setYRot(yaw);
            target.setYHeadRot(yaw);
            target.setXRot(newPitch);
            target.setOldRot();
        }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(refObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = SelectorRuntimeOps.resolveEntityRefObj(faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (faceEnt == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        EntityAnchorArgument.Anchor srcAnchor = (state.matAnchor & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        EntityAnchorArgument.Anchor tgtAnchor = (faceAnchorBit & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        if (isEnt && target instanceof ServerPlayer sp) {
            sp.lookAt(srcAnchor, faceEnt, tgtAnchor);
        } else {
            Vec3 vec = isEnt ? tgtAnchor.apply(faceEnt) : new Vec3(fx, fy, fz);
            target.lookAt(srcAnchor, vec);
        }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void killEntities(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(
                targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        int count = targets.size();
        for (int i = 0; i < count; i++) {
            Entity target = targets.get(i);
            target.kill(target.level() instanceof ServerLevel tl ? tl : level);
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    public static float computeFacingPosYaw(Entity exec, double sx, double sy, double sz,
                                            int anchorBit, double tx, double ty, double tz) {
        double dx = tx - sx;
        double dz = tz - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingPosPitch(Entity exec, double sx, double sy, double sz,
                                              int anchorBit, double tx, double ty, double tz) {
        double oy = sy + ((anchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double dx = tx - sx;
        double dy = ty - oy;
        double dz = tz - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    public static float computeFacingEntityYaw(Entity exec, double sx, double sy, double sz,
                                               int srcAnchorBit, Entity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double dx = target.getX() - sx;
        double dz = target.getZ() - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingEntityPitch(Entity exec, double sx, double sy, double sz,
                                                 int srcAnchorBit, Entity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double oy = sy + ((srcAnchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double ty = target.getY() + ((tgtAnchorBit & 1) == 1 ? target.getEyeHeight() : 0.0);
        double dx = target.getX() - sx;
        double dy = ty - oy;
        double dz = target.getZ() - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    // ---- Entity Item Queries & Replace Fast-Path ----

    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof ItemCheckSpec spec) {
            return linkItemCheckSpec(caches, spec);
        }
        return entry;
    }

    /**
     * Direct zero-{@code itable-stub} matcher for the most common {@code execute if items}
     * predicates ({@code *}, item ID, {@code #item_tag}, plus optional {@code custom_data~{...}},
     * {@code custom_data={...}}, {@code custom_data}, {@code !custom_data}, and {@code count}
     * clauses) with 100% Vanilla {@link ItemPredicateArgument} parity.
     */
    static final class FastItemMatcher implements Predicate<ItemStack> {
        private static final int CLAUSE_CD_PARTIAL = 0;
        private static final int CLAUSE_CD_EXACT = 1;
        private static final int CLAUSE_CD_EXISTS = 2;
        private static final int CLAUSE_COUNT_RANGE = 3;

        private record Clause(
                int kind,
                boolean negated,
                @Nullable CompoundTag expectedTag,
                @Nullable CustomData expectedCustomData,
                int minCount,
                int maxCount
        ) {}

        @Nullable private final Item exactItem;
        @Nullable private final TagKey<Item> itemTag;
        @Nullable private final Clause[] clauses;

        private FastItemMatcher(
                @Nullable Item exactItem,
                @Nullable TagKey<Item> itemTag,
                @Nullable Clause[] clauses
        ) {
            this.exactItem = exactItem;
            this.itemTag = itemTag;
            this.clauses = clauses;
        }

        @Override
        public boolean test(ItemStack stack) {
            if (stack == null) {
                return false;
            }
            if (this.exactItem != null && !stack.is(this.exactItem)) {
                return false;
            }
            if (this.itemTag != null && !stack.is(this.itemTag)) {
                return false;
            }
            Clause[] cs = this.clauses;
            if (cs != null) {
                for (int i = 0; i < cs.length; i++) {
                    Clause c = cs[i];
                    boolean matched;
                    switch (c.kind) {
                        case CLAUSE_CD_PARTIAL -> {
                            CompoundTag exp = c.expectedTag;
                            if (exp == null || exp.isEmpty()) {
                                matched = true;
                            } else {
                                CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
                                CompoundTag actual = EntityNbtFilterBridge.readCustomDataReadOnly(cd);
                                matched = actual != null && NbtUtils.compareNbt(exp, actual, true);
                            }
                        }
                        case CLAUSE_CD_EXACT -> {
                            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
                            matched = c.expectedCustomData != null && c.expectedCustomData.equals(cd);
                        }
                        case CLAUSE_CD_EXISTS -> matched = stack.has(DataComponents.CUSTOM_DATA);
                        case CLAUSE_COUNT_RANGE -> {
                            int cnt = stack.getCount();
                            matched = cnt >= c.minCount && cnt <= c.maxCount;
                        }
                        default -> matched = false;
                    }
                    if (c.negated ? matched : !matched) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Nullable
        static FastItemMatcher tryCompile(@Nullable String raw) {
            if (raw == null) return null;
            String s = raw.trim();
            if (s.isEmpty()) return null;

            int bracketIdx = s.indexOf('[');
            String targetStr;
            String bracketBody = null;
            if (bracketIdx >= 0) {
                if (!s.endsWith("]")) return null;
                targetStr = s.substring(0, bracketIdx).trim();
                bracketBody = s.substring(bracketIdx + 1, s.length() - 1).trim();
                if (bracketBody.isEmpty()) return null;
            } else {
                targetStr = s;
            }

            Item exactItem = null;
            TagKey<Item> itemTag = null;
            if ("*".equals(targetStr)) {
                // Match any non-empty item
            } else if (targetStr.startsWith("#")) {
                String tagIdStr = targetStr.substring(1);
                if (tagIdStr.isEmpty() || hasWhitespace(tagIdStr)) return null;
                Identifier id = Identifier.tryParse(tagIdStr);
                if (id == null) return null;
                itemTag = TagKey.create(Registries.ITEM, id);
            } else {
                if (targetStr.isEmpty() || hasWhitespace(targetStr)) return null;
                Identifier id = Identifier.tryParse(targetStr);
                if (id == null) return null;
                exactItem = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
                if (exactItem == null) return null;
            }

            if (bracketBody == null) {
                return new FastItemMatcher(exactItem, itemTag, null);
            }

            List<String> parts = splitTopLevelClauses(bracketBody);
            if (parts == null || parts.isEmpty()) {
                return null;
            }
            Clause[] clauses = new Clause[parts.size()];
            for (int i = 0; i < parts.size(); i++) {
                Clause parsed = parseClause(parts.get(i));
                if (parsed == null) {
                    return null;
                }
                clauses[i] = parsed;
            }
            return new FastItemMatcher(exactItem, itemTag, clauses);
        }

        private static boolean hasWhitespace(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (Character.isWhitespace(s.charAt(i))) return true;
            }
            return false;
        }

        @Nullable
        private static List<String> splitTopLevelClauses(String body) {
            List<String> out = new ArrayList<>(2);
            int braceDepth = 0;
            int bracketDepth = 0;
            char quote = 0;
            int start = 0;
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (quote != 0) {
                    if (c == '\\') {
                        i++;
                    } else if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '"' || c == '\'') {
                    quote = c;
                } else if (c == '{') {
                    braceDepth++;
                } else if (c == '}') {
                    if (--braceDepth < 0) return null;
                } else if (c == '[') {
                    bracketDepth++;
                } else if (c == ']') {
                    if (--bracketDepth < 0) return null;
                } else if (braceDepth == 0 && bracketDepth == 0) {
                    if (c == '|') {
                        return null;
                    }
                    if (c == ',') {
                        String part = body.substring(start, i).trim();
                        if (part.isEmpty()) return null;
                        out.add(part);
                        start = i + 1;
                    }
                }
            }
            if (quote != 0 || braceDepth != 0 || bracketDepth != 0) {
                return null;
            }
            String last = body.substring(start).trim();
            if (last.isEmpty()) return null;
            out.add(last);
            return out;
        }

        @Nullable
        private static Clause parseClause(String rawClause) {
            String s = rawClause.trim();
            if (s.isEmpty()) return null;
            boolean negated = false;
            if (s.charAt(0) == '!') {
                negated = true;
                s = s.substring(1).trim();
                if (s.isEmpty()) return null;
            }
            int opIdx = -1;
            char op = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '~' || c == '=') {
                    opIdx = i;
                    op = c;
                    break;
                }
            }
            if (opIdx < 0) {
                String key = stripMinecraftNamespace(s);
                if ("custom_data".equals(key)) {
                    return new Clause(CLAUSE_CD_EXISTS, negated, null, null, 0, 0);
                }
                return null;
            }
            String key = stripMinecraftNamespace(s.substring(0, opIdx).trim());
            String valStr = s.substring(opIdx + 1).trim();
            if (valStr.isEmpty()) return null;

            if ("custom_data".equals(key)) {
                CompoundTag parsed = parseStrictCompound(valStr);
                if (parsed == null) return null;
                if (op == '~') {
                    return new Clause(CLAUSE_CD_PARTIAL, negated, parsed, null, 0, 0);
                }
                return new Clause(CLAUSE_CD_EXACT, negated, null, CustomData.of(parsed), 0, 0);
            }
            if ("count".equals(key)) {
                if (op == '=') {
                    Integer exact = parseNonNegativeInt(valStr);
                    if (exact == null || exact <= 0) return null;
                    return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, exact, exact);
                }
                if (op == '~') {
                    return parseCountRangeClause(valStr, negated);
                }
            }
            return null;
        }

        private static String stripMinecraftNamespace(String key) {
            return key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        }

        @Nullable
        private static CompoundTag parseStrictCompound(String snbt) {
            if (snbt.isEmpty() || snbt.charAt(0) != '{') {
                return null;
            }
            try {
                return TagParser.parseCompoundFully(snbt);
            } catch (Exception ignored) {
                return null;
            }
        }

        @Nullable
        private static Integer parseNonNegativeInt(String s) {
            if (s.isEmpty()) return null;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') return null;
            }
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        @Nullable
        private static Clause parseCountRangeClause(String s, boolean negated) {
            if (!s.isEmpty() && s.charAt(0) == '{') {
                CompoundTag tag = parseStrictCompound(s);
                if (tag == null) return null;
                int min = Integer.MIN_VALUE;
                int max = Integer.MAX_VALUE;
                for (String k : tag.keySet()) {
                    Tag v = tag.get(k);
                    if (!(v instanceof IntTag || v instanceof ShortTag || v instanceof ByteTag)) {
                        return null;
                    }
                    int iv = ((NumericTag) v).intValue();
                    if ("min".equals(k)) {
                        min = iv;
                    } else if ("max".equals(k)) {
                        max = iv;
                    } else {
                        return null;
                    }
                }
                if (min > max) return null;
                return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, min, max);
            }
            Integer exact = parseNonNegativeInt(s);
            if (exact == null) return null;
            return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, exact, exact);
        }
    }

    static final class LinkedItemCheckSlot {
        @Nullable final EntityRef targetRef;
        final boolean isSelf;
        @Nullable final SelectorRuntimeOps.CompiledSelector compiledSelector;
        final int[] slotIds;
        final int singleSlotId;
        @Nullable final FastItemMatcher fastMatcher;
        final String itemPredRaw;
        volatile ServerRuntimeCaches cachedOwner;
        volatile long cachedEpoch;
        volatile Predicate<ItemStack> cachedFallbackPred;

        LinkedItemCheckSlot(
                @Nullable EntityRef targetRef,
                boolean isSelf,
                @Nullable SelectorRuntimeOps.CompiledSelector compiledSelector,
                @Nullable int[] slotIds,
                @Nullable FastItemMatcher fastMatcher,
                String itemPredRaw
        ) {
            this.targetRef = targetRef;
            this.isSelf = isSelf;
            this.compiledSelector = compiledSelector;
            this.slotIds = slotIds;
            this.singleSlotId = (slotIds != null && slotIds.length == 1) ? slotIds[0] : -1;
            this.fastMatcher = fastMatcher;
            this.itemPredRaw = itemPredRaw;
        }

        Predicate<ItemStack> resolvePredicate(ServerLevel level) {
            FastItemMatcher fm = this.fastMatcher;
            if (fm != null) {
                return fm;
            }
            ServerRuntimeCaches caches = ServerRuntimeCaches.forLevelOrNull(level);
            if (caches != null) {
                long epoch = caches.reloadEpoch.get();
                Predicate<ItemStack> cached = this.cachedFallbackPred;
                if (cached != null && this.cachedOwner == caches && this.cachedEpoch == epoch) {
                    return cached;
                }
                Predicate<ItemStack> resolved = resolveItemPredicate(level, this.itemPredRaw);
                this.cachedOwner = caches;
                this.cachedEpoch = epoch;
                this.cachedFallbackPred = resolved;
                return resolved;
            }
            return resolveItemPredicate(level, this.itemPredRaw);
        }
    }

    static LinkedItemCheckSlot linkItemCheckSpec(ServerRuntimeCaches caches, ItemCheckSpec spec) {
        EntityRef ref = spec.targetRef();
        boolean isSelf = (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal);
        SelectorRuntimeOps.CompiledSelector compiledSel = (ref instanceof EntityRef.SingleSelector ss)
                ? SelectorRuntimeOps.compileSelector(caches, ss.selector())
                : null;
        SlotRange sr = SlotRanges.nameToIds(spec.slotSpec());
        int[] slotIds = null;
        if (sr != null) {
            var ids = sr.slots();
            int len = ids.size();
            slotIds = new int[len];
            for (int i = 0; i < len; i++) {
                slotIds[i] = ids.getInt(i);
            }
        }
        FastItemMatcher fastMatcher = FastItemMatcher.tryCompile(spec.itemPred());
        return new LinkedItemCheckSlot(ref, isSelf, compiledSel, slotIds, fastMatcher, spec.itemPred());
    }

    private static int countEntitySlotsFast(Entity e, LinkedItemCheckSlot slot, Predicate<ItemStack> pred) {
        int single = slot.singleSlotId;
        if (single >= 0) {
            SlotAccess sa = e.getSlot(single);
            if (sa != null) {
                ItemStack stack = sa.get();
                if (!stack.isEmpty() && pred.test(stack)) {
                    return stack.getCount();
                }
            }
            return 0;
        }
        int total = 0;
        int[] ids = slot.slotIds;
        for (int i = 0; i < ids.length; i++) {
            SlotAccess sa = e.getSlot(ids[i]);
            if (sa != null) {
                ItemStack stack = sa.get();
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
                }
            }
        }
        return total;
    }

    public static int checkEntityItemsSlot(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object slotObj
    ) {
        if (slotObj instanceof LinkedItemCheckSlot slot) {
            if (slot.slotIds == null) return -1;
            Predicate<ItemStack> pred = slot.resolvePredicate(level);
            if (pred == null) return -1;
            if (slot.isSelf) {
                return exec == null ? -1 : countEntitySlotsFast(exec, slot, pred);
            }
            List<Entity> targets;
            if (slot.compiledSelector != null) {
                targets = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, slot.compiledSelector, false);
            } else if (slot.targetRef != null) {
                Entity e = SelectorRuntimeOps.resolveEntityRef(slot.targetRef, level, exec, x, y, z, null, List.of());
                targets = e == null ? List.of() : List.of(e);
            } else {
                return -1;
            }
            if (targets.isEmpty()) return -1;
            int total = 0;
            for (int t = 0, n = targets.size(); t < n; t++) {
                total += countEntitySlotsFast(targets.get(t), slot, pred);
            }
            return total;
        }
        if (slotObj instanceof ItemCheckSpec spec) {
            return checkEntityItems(level, exec, x, y, z, spec.targetRef(), spec.slotSpec(), spec.itemPred());
        }
        return -1;
    }

    public static int checkEntityItems(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPredRaw
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        SlotRange slotRange = caches.slotRangeCached(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = caches.fastItemPredicateGet(itemPredRaw);
        if (pred == null) {
            pred = resolveItemPredicate(level, itemPredRaw);
            if (pred != null) {
                caches.fastItemPredicatePut(itemPredRaw, pred);
            }
        }
        if (pred == null) return -1;

        List<Entity> targets;
        if (targetRefObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef linked) {
            targets = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
        } else if (targetRefObj instanceof EntityRef ref) {
            if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
                targets = exec == null ? List.of() : List.of(exec);
            } else if (ref instanceof EntityRef.SingleSelector ss) {
                targets = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, ss.selector(), false);
            } else {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
                targets = e == null ? List.of() : List.of(e);
            }
        } else {
            return -1;
        }
        if (targets.isEmpty()) return -1;

        int total = 0;
        var slotIds = slotRange.slots();
        for (int t = 0; t < targets.size(); t++) {
            Entity e = targets.get(t);
            for (int i = 0; i < slotIds.size(); i++) {
                SlotAccess sa = e.getSlot(slotIds.getInt(i));
                if (sa != null) {
                    ItemStack stack = sa.get();
                    if (!stack.isEmpty() && pred.test(stack)) {
                        total += stack.getCount();
                    }
                }
            }
        }
        return total;
    }

    public static void invokeItemEntityOp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, int opMode, String slotSpec, String itemSpec, int count, Object rawCmdObj
    ) {
        if (opMode == 0 && count >= 1 && slotSpec != null && itemSpec != null && !itemSpec.isEmpty()) {
            SlotRange slotRange = ServerRuntimeCaches.forLevel(level).slotRangeCached(slotSpec);
            Optional<ItemInput> optItem = parseItemCached(level, itemSpec);
            if (slotRange != null && slotRange.size() == 1 && optItem.isPresent()) {
                int slotId = slotRange.slots().getInt(0);
                List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(
                        refObj, level, exec, x, y, z, null, List.of());
                int changed = 0;
                try {
                    for (int i = 0; i < targets.size(); i++) {
                        Entity e = targets.get(i);
                        SlotAccess sa = e.getSlot(slotId);
                        if (sa != null && sa.set(optItem.get().createItemStack(count))) {
                            changed++;
                            if (e instanceof ServerPlayer sp) {
                                sp.containerMenu.broadcastChanges();
                            }
                        }
                    }
                    state.lastSuccess = changed > 0;
                    state.lastResult = changed;
                    return;
                } catch (Exception ignored) {
                    // Fall through to cached Brigadier command on count > maxStackSize etc.
                }
            }
        }
        String rawCmd = (rawCmdObj instanceof String s) ? s : "";
        if (rawCmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CommandDispatchRuntimeOps.executeCachedCommand(state, level, rawCmd, false);
    }

    static Predicate<ItemStack> resolveItemPredicate(ServerLevel level, String raw) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        Predicate<ItemStack> cached = caches.itemPredicates.get(raw);
        if (cached != null) return cached;
        return caches.itemPredicates.computeIfAbsent(raw, s -> {
            FastItemMatcher fast = FastItemMatcher.tryCompile(s);
            if (fast != null) {
                return fast;
            }
            try {
                //? if >=26.4 {
                ParseContext parseCtx = createItemPredicateParseContext(level);
                return ItemPredicateArgument.INSTANCE.parse(new StringReader(s), parseCtx);
                //? } else {
                //CommandBuildContext ctx = Commands.createValidationContext(level.registryAccess());
                //return ItemPredicateArgument.itemPredicate(ctx).parse(new StringReader(s));
                //? }
            } catch (Exception e) {
                return stack -> false;
            }
        });
    }

    //? if >=26.4 {
    private static ParseContext createItemPredicateParseContext(ServerLevel level) {
        MinecraftServer server = level.getServer();
        if (server != null && server.reloadableRegistries() != null) {
            try {
                CommandSourceStack compSource = server.getFunctions() != null
                        ? server.getFunctions().getGameLoopSender()
                        : null;
                if (compSource == null && server.overworld() != null) {
                    compSource = server.createCommandSourceStack();
                }
                if (compSource != null) {
                    ServerJitManager mgr = ServerJitManager.getIfPresent(server);
                    if (mgr != null && mgr.cachedParseContext(compSource) instanceof ParseContext pc) {
                        return pc;
                    }
                    return ParseContext.of(compSource);
                }
            } catch (RuntimeException ignored) {
                // Fall back to ParseContext.Simple when server stubs lack full level map initialization
            }
        }
        FeatureFlagSet features = null;
        try {
            features = level.enabledFeatures();
        } catch (RuntimeException ignored) {
        }
        if (features == null) {
            features = FeatureFlags.VANILLA_SET;
        }
        return new ParseContext.Simple(
                LevelBasedPermissionSet.GAMEMASTER,
                level.registryAccess(),
                features,
                ValidationWrapper.Provider.IMMEDIATE);
    }
    //? }

    private static Optional<ItemInput> parseItemCached(ServerLevel level, String spec) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        Optional<ItemInput> opt = caches.itemSpecs.get(spec);
        if (opt == null) {
            opt = caches.itemSpecs.computeIfAbsent(spec, s -> {
                try {
                    return Optional.of(new ItemParser(level.registryAccess()).parse(new StringReader(s)));
                } catch (Exception e) {
                    return Optional.empty();
                }
            });
        }
        return opt != null ? opt : Optional.empty();
    }
}
