package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.StringReader;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
//? if >=1.21.2 {
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.portal.TeleportTransition;
//? } else {
//import net.minecraft.world.entity.MobSpawnType;
//? }
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#ENTITY} static runtime bridge (ADR-4 &amp; ADR-7):
 * entity coordinates, decoupled field reads/writes, teleport/summon/rotate/kill, tags, facing
 * math, item checks/replace, and entity data existence queries — all backed by server-scoped
 * {@link ServerRuntimeCaches}.
 */
public final class EntityRuntimeOps {

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private EntityRuntimeOps() {}

    // =========================================================================
    // 1. ENTITY POSITION / ROTATION / DIMENSION / EYE HEIGHT ACCESSORS
    // =========================================================================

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

    // =========================================================================
    // 2. DECOUPLED ENTITY FIELD READS / WRITES & SYNC FENCES
    // =========================================================================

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
            if (child == null) continue;
            if (child instanceof ServerPlayer) continue;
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
            case INVULNERABLE -> raw = target.isInvulnerable() ? 1.0 : 0.0;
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
                Set<String> tags = target.getTags();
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
            //? if >=1.21.5 {
            case FALL_DISTANCE -> raw = target.fallDistance;
            case SELECTED_ITEM_SLOT -> {
                if (target instanceof Player p) {
                    raw = p.getInventory().getSelectedSlot();
                } else {
                    present = false;
                    raw = 0.0;
                }
            }
            //? } else {
            //case FALL_DISTANCE -> raw = (double) target.fallDistance;
            //case SELECTED_ITEM_SLOT -> {
            //    if (target instanceof Player p) {
            //        raw = p.getInventory().selected;
            //    } else {
            //        present = false;
            //        raw = 0.0;
            //    }
            //}
            //? }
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
            //? if >=1.21.5 {
            case FALL_DISTANCE -> {
                if (Double.compare(target.fallDistance, val) == 0) yield false;
                target.fallDistance = val;
                yield true;
            }
            //? } else {
            //case FALL_DISTANCE -> {
            //    float fv = (float) val;
            //    if (Float.compare(target.fallDistance, fv) == 0) yield false;
            //    target.fallDistance = fv;
            //    yield true;
            //}
            //? }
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
            //? if >=1.21.5 {
            case FALL_DISTANCE -> {
                double dv = val;
                if (Double.compare(target.fallDistance, dv) == 0) yield false;
                target.fallDistance = dv;
                yield true;
            }
            //? } else {
            //case FALL_DISTANCE -> {
            //    if (Float.compare(target.fallDistance, val) == 0) yield false;
            //    target.fallDistance = val;
            //    yield true;
            //}
            //? }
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
                if (inv.mcfjit$getTransformationInterpolationDelay() == val) yield false;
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
            case INVULNERABLE -> {
                if (target.isInvulnerable() == val) yield false;
                target.setInvulnerable(val);
                yield true;
            }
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
        // Intentional no-op on MC 1.21.x (SynchedEntityData syncs directly in setters).
    }

    public static void syncEntityLocal(Entity target) {
        // Intentional no-op on MC 1.21.x.
    }

    static boolean applyEntityFieldWrite(@Nullable ServerLevel level, Entity target, EntityFieldId field, Object val) {
        // Exact Vanilla EntityDataAccessor.setData() parity: players cannot be modified via entity data,
        // and missing (null) storage/entity sources fail without mutating the target!
        if (target == null || target instanceof Player || val == null) {
            return false;
        }
        return switch (field) {
            case DISPLAY_TRANSFORMATION -> {
                if (!(target instanceof Display display)) yield false;
                InvokerDisplay inv = (InvokerDisplay) display;
                Transformation next = null;
                if (val instanceof NbtValue nv) {
                    ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
                    Optional<Transformation> opt = caches.transformationsByIdentity.get(nv);
                    if (opt == null) {
                        opt = caches.transformations.computeIfAbsent(nv, key -> {
                            Tag mcTag = NbtRuntimeOps.irNbtToMcTag(key);
                            return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result();
                        });
                        if (opt != null) {
                            caches.transformationsByIdentity.put(nv, opt);
                        }
                    }
                    if (opt != null && opt.isPresent()) next = opt.get();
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
                    int b = NbtRuntimeOps.compoundIntOrZero(cmp, "block");
                    int s = NbtRuntimeOps.compoundIntOrZero(cmp, "sky");
                    next = new Brightness(b, s);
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
                if (val instanceof NbtValue.NbtCompound cmp) {
                    yield mergeEntityNbt(target, (CompoundTag) NbtRuntimeOps.irNbtToMcTag(cmp));
                } else if (val instanceof CompoundTag mcCmp) {
                    yield mergeEntityNbt(target, mcCmp);
                }
                yield false;
            }
            case TAGS -> {
                Set<String> nextTags;
                if (val instanceof NbtValue.NbtList list) {
                    nextTags = new LinkedHashSet<>(list.size());
                    for (NbtValue el : list.elements()) nextTags.add(el.asString());
                } else if (val instanceof ListTag lt) {
                    nextTags = new LinkedHashSet<>(lt.size());
                    for (Tag el : lt) {
                        if (el instanceof StringTag st) nextTags.add(NbtRuntimeOps.tagString(st));
                    }
                } else {
                    yield false;
                }
                if (target.getTags().equals(nextTags)) yield false;
                for (String old : new ArrayList<>(target.getTags())) target.removeTag(old);
                for (String tag : nextTags) target.addTag(tag);
                yield true;
            }
            default -> false;
        };
    }

    private static boolean mergeEntityNbt(Entity entity, CompoundTag patch) {
        if (entity instanceof Player || patch == null || patch.isEmpty()) return false;
        UUID savedUuid = entity.getUUID();
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        CompoundTag before = full.copy();
        full.merge(patch);
        if (before.equals(full)) return false;
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, entity.registryAccess(), full);
        entity.load(in);
        //? } else {
        //CompoundTag full = entity.saveWithoutId(new CompoundTag());
        //CompoundTag before = full.copy();
        //full.merge(patch);
        //if (before.equals(full)) return false;
        //entity.load(full);
        //? }
        entity.setUUID(savedUuid);
        return true;
    }

    // =========================================================================
    // 3. TELEPORT, FACING, SUMMON, ROTATE, KILL, TAGS, DATA EXISTS
    // =========================================================================

    static boolean teleportEntityInternal(
            Entity target, ServerLevel level, double tx, double ty, double tz, float yaw, float pitch
    ) {
        return teleportEntityReturningMoved(target, level, tx, ty, tz, yaw, pitch, false) != null;
    }

    @Nullable
    static Entity teleportEntityReturningMoved(
            Entity target, ServerLevel level, double tx, double ty, double tz,
            float yaw, float pitch, boolean preserveRotation
    ) {
        if (target == null || target.isRemoved()) {
            return null;
        }
        //? if >=1.21.2 {
        Set<Relative> relatives = preserveRotation ? Relative.ROTATION : Set.of();
        float effYaw = preserveRotation ? 0.0f : yaw;
        float effPitch = preserveRotation ? 0.0f : pitch;
        if (target instanceof ServerPlayer) {
            return target.teleportTo(level, tx, ty, tz, relatives, effYaw, effPitch, true) ? target : null;
        }
        return target.teleport(new TeleportTransition(
                level, new Vec3(tx, ty, tz), Vec3.ZERO, effYaw, effPitch, relatives, TeleportTransition.DO_NOTHING));
        //? } else {
        //boolean crossDim = target.level() != level;
        //if (!target.teleportTo(level, tx, ty, tz, Set.of(), yaw, pitch)) {
        //    return null;
        //}
        //if (crossDim && !(target instanceof ServerPlayer)) {
        //    Entity cloned = level.getEntity(target.getUUID());
        //    return cloned != null ? cloned : target;
        //}
        //return target;
        //? }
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
        if (targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (!Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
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
            if (target instanceof ServerPlayer || target.level() != level || hasPassengersSafe(target)) {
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
            if (s instanceof ServerPlayer || s.level() != dstLevel || hasPassengersSafe(s)) {
                moved = teleportEntityReturningMoved(s, dstLevel, dx, dy, dz, yaw, pitch, false);
                if (moved == null) continue;
            } else {
                s.stopRiding();
                s.setPos(dx, dy, dz);
                s.setYRot(yaw);
                s.setXRot(pitch);
                s.setYHeadRot(yaw);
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
            if (s instanceof ServerPlayer || s.level() != level || hasPassengersSafe(s)) {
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

    public static float computeFacingPosYaw(
            Entity exec, double sx, double sy, double sz, int anchorBit, double tx, double ty, double tz
    ) {
        double dx = tx - sx;
        double dz = tz - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingPosPitch(
            Entity exec, double sx, double sy, double sz, int anchorBit, double tx, double ty, double tz
    ) {
        double oy = sy + ((anchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double dx = tx - sx;
        double dy = ty - oy;
        double dz = sz == tz ? 0.0 : tz - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    public static float computeFacingEntityYaw(
            Entity exec, double sx, double sy, double sz, int srcAnchorBit, Entity target, int tgtAnchorBit
    ) {
        if (target == null) return 0.0f;
        double dx = target.getX() - sx;
        double dz = target.getZ() - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingEntityPitch(
            Entity exec, double sx, double sy, double sz, int srcAnchorBit, Entity target, int tgtAnchorBit
    ) {
        if (target == null) return 0.0f;
        double oy = sy + ((srcAnchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double ty = target.getY() + ((tgtAnchorBit & 1) == 1 ? target.getEyeHeight() : 0.0);
        double dx = target.getX() - sx;
        double dy = ty - oy;
        double dz = target.getZ() - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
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
        Optional<EntityType<?>> optType = caches.entityTypes.computeIfAbsent(typeId,
                id -> BuiltInRegistries.ENTITY_TYPE.getOptional(caches.toMcId(id)));
        if (optType == null || optType.isEmpty()) return null;
        EntityType<?> type = optType.get();
        if (!type.canSummon()) return null;
        //? if >=1.21.9 {
        if (level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful()) return null;
        //? }

        //? if >=1.21.5 {
        Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        if (entity == null) return null;
        entity.snapTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        }
        //? } else if >=1.21.2 {
        //Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        //}
        //? } else {
        //Entity entity = type.create(level);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null);
        //}
        //? }
        if (!level.tryAddFreshEntityWithPassengers(entity)) {
            return null;
        }
        return entity;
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
        //? if >=1.21.9 {
        if (target instanceof ServerPlayer) {
            float yArg = yawRel ? (yaw - target.getYRot()) : yaw;
            float xArg = pitchRel ? (pitch - target.getXRot()) : pitch;
            target.forceSetRotation(yArg, yawRel, xArg, pitchRel);
        } else {
            float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
            float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
            target.setYRot(newYaw);
            target.setYHeadRot(newYaw);
            target.setXRot(newPitch);
            target.setOldRot();
        }
        //? } else if >=1.21.2 {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    target.forceSetRotation(newYaw, newPitch);
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.setOldRot();
        //}
        //? } else {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    target.teleportTo(level, target.getX(), target.getY(), target.getZ(), Set.of(), newYaw, newPitch);
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.yRotO = newYaw;
        //    target.xRotO = newPitch;
        //}
        //? }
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
            //? if >=1.21.2 {
            target.kill(target.level() instanceof ServerLevel tl ? tl : level);
            //? } else {
            //target.kill();
            //? }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    public static void modifyTag(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String tag,
            boolean add
    ) {
        List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(targetRefObj, level, exec, x, y, z, null, List.of());
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            boolean ok = add ? e.addTag(tag) : e.removeTag(tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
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
        } else if (targetObj instanceof DynamicSelectorSpec) {
            targets = SelectorRuntimeOps.selectEntitiesDynTyped(level, exec, x, y, z, targetObj, true);
        } else if (targetObj instanceof Entity e) {
            targets = List.of(e);
        } else if (targetObj instanceof EntitySelector es) {
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                targets = new ArrayList<>(es.findEntities(css));
            } catch (Exception ignored) {
                targets = List.of();
            }
        } else if (targetObj instanceof String s) {
            if ("@s".equals(s)) {
                targets = exec == null ? List.of() : List.of(exec);
            } else if (s.startsWith("@")) {
                try {
                    StringReader reader = new StringReader(s);
                    EntitySelector es = new EntitySelectorParser(reader, true).parse();
                    if (reader.canRead()) {
                        targets = List.of();
                    } else {
                        CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                                state, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                        targets = new ArrayList<>(es.findEntities(css));
                    }
                } catch (Exception ignored) {
                    targets = List.of();
                }
            } else {
                ServerPlayer p = level.getServer() != null ? level.getServer().getPlayerList().getPlayerByName(s) : null;
                targets = p == null ? List.of() : List.of(p);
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

    // === PHASE 4 DOMAIN 3: PLAIN-ENTITY SSA LOCAL MICRO-OPS ===

    public static Entity resolveEntityDyn(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorOrTarget
    ) {
        return SelectorRuntimeOps.resolveSingleEntityDyn(level, exec, x, y, z, selectorOrTarget);
    }

    public static void teleportEntityLocal(
            JitExecState state,
            ServerLevel level,
            Entity target,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot
    ) {
        if (target == null || target.isRemoved() || level == null
                || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(hasRot ? tyaw : target.getYRot());
        float pitch = Math.clamp(Mth.wrapDegrees(hasRot ? tpitch : target.getXRot()), -90.0f, 90.0f);
        Entity moved;
        if (target instanceof ServerPlayer || target.level() != level || hasPassengersSafe(target)) {
            moved = teleportEntityReturningMoved(target, level, tx, ty, tz, yaw, pitch, !hasRot);
            if (moved == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        } else {
            target.stopRiding();
            target.setPos(tx, ty, tz);
            if (hasRot) {
                target.setYRot(yaw);
                target.setXRot(pitch);
                target.setYHeadRot(yaw);
            }
            moved = target;
        }
        applyPostTeleportState(moved);
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    public static void rotateEntityLocal(
            JitExecState state,
            Entity target,
            float yaw, float pitch,
            boolean yawRel, boolean pitchRel
    ) {
        if (target == null || target.isRemoved()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.9 {
        if (target instanceof ServerPlayer) {
            float yArg = yawRel ? (yaw - target.getYRot()) : yaw;
            float xArg = pitchRel ? (pitch - target.getXRot()) : pitch;
            target.forceSetRotation(yArg, yawRel, xArg, pitchRel);
        } else {
            float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
            float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
            target.setYRot(newYaw);
            target.setYHeadRot(newYaw);
            target.setXRot(newPitch);
            target.setOldRot();
        }
        //? } else if >=1.21.2 {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    target.forceSetRotation(newYaw, newPitch);
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.setOldRot();
        //}
        //? } else {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    if (target.level() instanceof ServerLevel sl) {
        //        target.teleportTo(sl, target.getX(), target.getY(), target.getZ(), Set.of(), newYaw, newPitch);
        //    }
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.yRotO = newYaw;
        //    target.xRotO = newPitch;
        //}
        //? }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    public static void modifyTagLocal(JitExecState state, Entity target, String tag, boolean add) {
        if (target == null || target.isRemoved() || tag == null || tag.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ok = add ? target.addTag(tag) : target.removeTag(tag);
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static boolean entityHasTagLocal(Entity target, String tag) {
        if (target == null || tag == null) return false;
        Set<String> tags = target.getTags();
        return tag.isEmpty() ? tags.isEmpty() : tags.contains(tag);
    }

    public static boolean entityInDistanceLocal(
            double x, double y, double z,
            Entity target,
            double minDist, double maxDist,
            boolean hasMin, boolean hasMax
    ) {
        if (target == null) return false;
        if ((hasMin && (minDist < 0.0 || Double.isNaN(minDist)))
                || (hasMax && (maxDist < 0.0 || Double.isNaN(maxDist)))
                || (hasMin && hasMax && minDist > maxDist)) {
            return false;
        }
        double dSq = target.distanceToSqr(x, y, z);
        if (hasMin && dSq < minDist * minDist) return false;
        if (hasMax && dSq > maxDist * maxDist) return false;
        return true;
    }

    public static boolean entityMatchesNameLocal(Entity target, String name, boolean negated) {
        if (target == null || name == null) return false;
        String ename = target.getName() != null ? target.getName().getString() : "";
        boolean eq = ename.equals(name);
        return negated ? !eq : eq;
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
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(
                targetRefObj, level, exec, x, y, z, macroArgs, params);
        if (e == null) return false;
        CompiledPath path = (CompiledPath) pathObj;
        Boolean fast = path.hasDynamicSegments() ? null : NbtRuntimeOps.tryFastEntityDataExists(e, path);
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
        Boolean fast = path.hasDynamicSegments() ? null : NbtRuntimeOps.tryFastEntityDataExists(e, path);
        if (fast != null) return fast ? 1 : 0;
        CompoundTag partial = NbtRuntimeOps.saveEntityForDataExists(e, path);
        return NbtRuntimeOps.countMcTagPath(level, partial, path, macroArgs, params);
    }

    // =========================================================================
    // 4. ENTITY ITEM QUERIES & REPLACE FAST-PATH
    // =========================================================================

    public static int checkEntityItems(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPredRaw
    ) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = resolveItemPredicate(level, itemPredRaw);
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
            SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
            Optional<ItemInput> optItem = parseItemCached(level, itemSpec);
            if (slotRange != null && slotRange.size() == 1 && optItem.isPresent()) {
                int slotId = slotRange.slots().getInt(0);
                List<Entity> targets = SelectorRuntimeOps.resolveEntitiesObj(refObj, level, exec, x, y, z, null, List.of());
                int changed = 0;
                try {
                    for (int i = 0; i < targets.size(); i++) {
                        Entity e = targets.get(i);
                        SlotAccess sa = e.getSlot(slotId);
                        if (sa != null && sa.set(optItem.get().createItemStack(count, true))) {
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
        return caches.itemPredicates.computeIfAbsent(raw, s -> {
            try {
                CommandBuildContext ctx = Commands.createValidationContext(level.registryAccess());
                return ItemPredicateArgument.itemPredicate(ctx).parse(new StringReader(s));
            } catch (Exception e) {
                return stack -> false;
            }
        });
    }

    private static Optional<ItemInput> parseItemCached(ServerLevel level, String spec) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        Optional<ItemInput> opt = caches.itemSpecs.computeIfAbsent(spec, s -> {
            try {
                ItemParser.ItemResult res = new ItemParser(level.registryAccess()).parse(new StringReader(s));
                return Optional.of(new ItemInput(res.item(), res.components()));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
        return opt != null ? opt : Optional.empty();
    }
}
