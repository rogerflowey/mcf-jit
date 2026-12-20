package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
import com.mojang.brigadier.StringReader;
import com.mojang.math.Transformation;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
//? } else {
//import net.minecraft.commands.CommandBuildContext;
//import net.minecraft.commands.Commands;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#ENTITY} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns entity properties, decoupled field reads/writes, sync fences, tags, teleports, rotations,
 * facing math, summon, kill, entity item ops, and strictly bounded LRU entity/transformation/item caches.
 */
public final class EntityRuntimeOps {

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    // Strictly bounded LRU caches (ADR-7)
    private static final BoundedReadCache<ResourceId, Optional<EntityType<?>>> ENTITY_TYPE_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<NbtValue, Optional<Transformation>> TRANSFORMATION_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<String, Predicate<ItemStack>> ITEM_PRED_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<String, Optional<ItemInput>> ITEM_SPEC_CACHE = new BoundedReadCache<>(1024);

    private EntityRuntimeOps() {}

    public static void clearCaches() {
        ENTITY_TYPE_CACHE.clear();
        TRANSFORMATION_CACHE.clear();
        ITEM_PRED_CACHE.clear();
        ITEM_SPEC_CACHE.clear();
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

    public static String entityDimensionId(ServerLevel level, Entity entity) {
        if (entity != null && entity.level() != null) {
            return entity.level().dimension().identifier().toString();
        }
        return level != null ? level.dimension().identifier().toString() : "minecraft:overworld";
    }

    // ---- Decoupled Entity Field Reads / Writes & Sync Fences ----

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
        double raw = switch (field) {
            case POS_X -> target.getX();
            case POS_Y -> target.getY();
            case POS_Z -> target.getZ();
            case POS_XYZ -> 3.0;
            case ROT_YAW -> target.getYRot();
            case ROT_PITCH -> target.getXRot();
            case ROT_YP -> 2.0;
            case MOTION_X -> target.getDeltaMovement().x;
            case MOTION_Y -> target.getDeltaMovement().y;
            case MOTION_Z -> target.getDeltaMovement().z;
            case MOTION_XYZ -> 3.0;
            case HEALTH -> (target instanceof LivingEntity le) ? le.getHealth() : 0.0;
            case ABSORPTION -> (target instanceof LivingEntity le) ? le.getAbsorptionAmount() : 0.0;
            case DISPLAY_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration() : 0.0;
            case DISPLAY_START_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDelay() : 0.0;
            case DISPLAY_VIEW_RANGE -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getViewRange() : 0.0;
            case DISPLAY_BRIGHTNESS -> (target instanceof Display d && ((InvokerDisplay) d).mcfjit$getBrightnessOverride() != null)
                    ? ((InvokerDisplay) d).mcfjit$getBrightnessOverride().pack() : 0.0;
            case NO_GRAVITY -> target.isNoGravity() ? 1.0 : 0.0;
            //? if >=26.3 {
            case INVULNERABLE -> target.isPermanentlyInvulnerable() ? 1.0 : 0.0;
            //? } else {
            //case INVULNERABLE -> target.isInvulnerable() ? 1.0 : 0.0;
            //? }
            case SILENT -> target.isSilent() ? 1.0 : 0.0;
            case GLOWING -> target.hasGlowingTag() ? 1.0 : 0.0;
            case ON_FIRE -> target.getRemainingFireTicks();
            case CUSTOM_NAME_VISIBLE -> target.isCustomNameVisible() ? 1.0 : 0.0;
            case TAGS -> target.entityTags().size();
            case PASSENGERS -> target.getPassengers().size();
            case ON_GROUND -> target.onGround() ? 1.0 : 0.0;
            case AIR -> target.getAirSupply();
            case FALL_DISTANCE -> (float) target.fallDistance;
            case SELECTED_ITEM_SLOT -> (target instanceof Player p) ? p.getInventory().getSelectedSlot() : 0.0;
            case NO_AI -> (target instanceof Mob m && m.isNoAi()) ? 1.0 : 0.0;
            default -> 0.0;
        };
        if ((field == EntityFieldId.HEALTH || field == EntityFieldId.ABSORPTION) && !(target instanceof LivingEntity)
                || (field == EntityFieldId.NO_AI && !(target instanceof Mob))
                || (field == EntityFieldId.SELECTED_ITEM_SLOT && !(target instanceof Player))
                || ((field == EntityFieldId.DISPLAY_INTERPOLATION || field == EntityFieldId.DISPLAY_START_INTERPOLATION
                        || field == EntityFieldId.DISPLAY_VIEW_RANGE || field == EntityFieldId.DISPLAY_BRIGHTNESS)
                        && !(target instanceof Display))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = Mth.floor(raw * scale);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    /** Link-time pre-parsed Display {@link Transformation} stored directly in hidden-class {@code classData}. */
    record LinkedTransformation(NbtValue raw, Transformation transformation) {}

    /** Link-time pre-parsed constant {@link Expr.Const} wrapping a Display {@link Transformation}. */
    record LinkedConstTransformationExpr(Expr.Const expr, LinkedTransformation linked) {}

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-parsing constant Display
     * {@code transformation} {@link NbtValue}s once at compile time so per-tick bone updates
     * skip 16-float {@code NbtList.equals()} hashing and cache lookup completely.
     */
    static Object linkConstPoolEntry(Object entry) {
        if (entry instanceof NbtValue nv) {
            LinkedTransformation lt = tryLinkTransformation(nv);
            return lt != null ? lt : entry;
        }
        if (entry instanceof Expr.Const con && con.value() instanceof NbtValue nv) {
            LinkedTransformation lt = tryLinkTransformation(nv);
            return lt != null ? new LinkedConstTransformationExpr(con, lt) : entry;
        }
        return entry;
    }

    private static LinkedTransformation tryLinkTransformation(NbtValue nv) {
        if (!looksLikeTransformation(nv)) return null;
        try {
            Optional<Transformation> opt = TRANSFORMATION_CACHE.computeIfAbsent(nv, key -> {
                Tag mcTag = NbtRuntimeOps.irNbtToMcTag(key);
                return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result();
            });
            return (opt != null && opt.isPresent()) ? new LinkedTransformation(nv, opt.get()) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean looksLikeTransformation(NbtValue nv) {
        if (nv instanceof NbtValue.NbtList list) {
            return list.size() == 16;
        }
        if (nv instanceof NbtValue.NbtCompound cmp) {
            Map<String, NbtValue> m = cmp.entries();
            return m.size() == 4
                    && m.containsKey("translation")
                    && m.containsKey("scale")
                    && m.containsKey("left_rotation")
                    && m.containsKey("right_rotation");
        }
        return false;
    }

    public static void writeEntityLocalConstFieldNoSync(Entity target, Object fieldIdObj, Object constVal) {
        if (target != null) {
            applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, constVal);
        }
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityLocalFieldNoSync(
            ServerLevel level,
            Entity target,
            Entity exec,
            double x, double y, double z,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (target == null) return;
        Object val;
        if (exprObj instanceof LinkedConstTransformationExpr lcte) {
            val = lcte.linked();
        } else {
            Expr expr = (exprObj instanceof SelectorRuntimeOps.LinkedScoreLoad lsl) ? lsl.expr() : (Expr) exprObj;
            val = NbtRuntimeOps.evalExpr(expr, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        }
        applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, val);
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityFieldNoSync(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = (List<String>) paramNamesObj;
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(targetRefObj, level, exec, x, y, z, macroArgs, paramNames);
        if (target == null) return;
        Object val;
        if (exprObj instanceof LinkedConstTransformationExpr lcte) {
            val = lcte.linked();
        } else {
            Expr expr = (exprObj instanceof SelectorRuntimeOps.LinkedScoreLoad lsl) ? lsl.expr() : (Expr) exprObj;
            val = NbtRuntimeOps.evalExpr(expr, level, exec, x, y, z, macroArgs, paramNames);
        }
        applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, val);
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

    static void applyEntityFieldWrite(Entity target, EntityFieldId field, Object val) {
        // Exact Vanilla EntityDataAccessor.setData() parity: players cannot be modified via entity data!
        if (target == null || target instanceof Player) return;
        if (field != EntityFieldId.DISPLAY_TRANSFORMATION && val instanceof LinkedTransformation lt) {
            val = lt.raw();
        }
        switch (field) {
            case DISPLAY_TRANSFORMATION -> {
                if (target instanceof Display display) {
                    InvokerDisplay inv = (InvokerDisplay) display;
                    if (val instanceof LinkedTransformation lt) {
                        inv.mcfjit$setTransformation(lt.transformation());
                    } else if (val instanceof NbtValue nv) {
                        Optional<Transformation> t = TRANSFORMATION_CACHE.computeIfAbsent(nv, key -> {
                            Tag mcTag = NbtRuntimeOps.irNbtToMcTag(key);
                            return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result();
                        });
                        t.ifPresent(inv::mcfjit$setTransformation);
                    } else if (val instanceof Tag mcTag) {
                        Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result()
                                .ifPresent(inv::mcfjit$setTransformation);
                    }
                }
            }
            case DISPLAY_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setTransformationInterpolationDuration(NbtRuntimeOps.toInt(val));
                }
            }
            case DISPLAY_START_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setTransformationInterpolationDelay(NbtRuntimeOps.toInt(val));
                }
            }
            case DISPLAY_VIEW_RANGE -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setViewRange((float) NbtRuntimeOps.toDouble(val));
                }
            }
            case DISPLAY_BRIGHTNESS -> {
                if (target instanceof Display display) {
                    InvokerDisplay inv = (InvokerDisplay) display;
                    if (val instanceof NbtValue.NbtCompound cmp) {
                        int b = cmp.get("block") != null ? cmp.get("block").asInt() : 0;
                        int s = cmp.get("sky") != null ? cmp.get("sky").asInt() : 0;
                        inv.mcfjit$setBrightnessOverride(new Brightness(b, s));
                    } else if (val instanceof CompoundTag cmp) {
                        inv.mcfjit$setBrightnessOverride(new Brightness(cmp.getIntOr("block", 0), cmp.getIntOr("sky", 0)));
                    } else {
                        inv.mcfjit$setBrightnessOverride(Brightness.unpack(NbtRuntimeOps.toInt(val)));
                    }
                }
            }
            case POS_XYZ -> {
                if (val instanceof double[] d && d.length == 3) {
                    target.setPos(d[0], d[1], d[2]);
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    target.setPos(NbtRuntimeOps.toDouble(lt.get(0)), NbtRuntimeOps.toDouble(lt.get(1)), NbtRuntimeOps.toDouble(lt.get(2)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    target.setPos(nl.get(0).asDouble(), nl.get(1).asDouble(), nl.get(2).asDouble());
                }
            }
            case POS_X -> target.setPos(NbtRuntimeOps.toDouble(val), target.getY(), target.getZ());
            case POS_Y -> target.setPos(target.getX(), NbtRuntimeOps.toDouble(val), target.getZ());
            case POS_Z -> target.setPos(target.getX(), target.getY(), NbtRuntimeOps.toDouble(val));
            case ROT_YP -> {
                if (val instanceof double[] d && d.length == 2) {
                    target.setYRot((float) d[0]);
                    target.setXRot((float) d[1]);
                } else if (val instanceof float[] f && f.length == 2) {
                    target.setYRot(f[0]);
                    target.setXRot(f[1]);
                } else if (val instanceof ListTag lt && lt.size() == 2) {
                    target.setYRot((float) NbtRuntimeOps.toDouble(lt.get(0)));
                    target.setXRot((float) NbtRuntimeOps.toDouble(lt.get(1)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 2) {
                    target.setYRot((float) nl.get(0).asDouble());
                    target.setXRot((float) nl.get(1).asDouble());
                }
            }
            case ROT_YAW -> target.setYRot((float) NbtRuntimeOps.toDouble(val));
            case ROT_PITCH -> target.setXRot((float) NbtRuntimeOps.toDouble(val));
            case MOTION_XYZ -> {
                if (val instanceof double[] d && d.length == 3) {
                    target.setDeltaMovement(d[0], d[1], d[2]);
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    target.setDeltaMovement(NbtRuntimeOps.toDouble(lt.get(0)), NbtRuntimeOps.toDouble(lt.get(1)), NbtRuntimeOps.toDouble(lt.get(2)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    target.setDeltaMovement(nl.get(0).asDouble(), nl.get(1).asDouble(), nl.get(2).asDouble());
                }
            }
            case MOTION_X -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(NbtRuntimeOps.toDouble(val), m.y, m.z);
            }
            case MOTION_Y -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(m.x, NbtRuntimeOps.toDouble(val), m.z);
            }
            case MOTION_Z -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(m.x, m.y, NbtRuntimeOps.toDouble(val));
            }
            case HEALTH -> {
                if (target instanceof LivingEntity le) le.setHealth((float) NbtRuntimeOps.toDouble(val));
            }
            case ABSORPTION -> {
                if (target instanceof LivingEntity le) le.setAbsorptionAmount((float) NbtRuntimeOps.toDouble(val));
            }
            case NO_GRAVITY -> target.setNoGravity(NbtRuntimeOps.toBool(val));
            //? if >=26.3 {
            case INVULNERABLE -> target.setPermanentlyInvulnerable(NbtRuntimeOps.toBool(val));
            //? } else {
            //case INVULNERABLE -> target.setInvulnerable(NbtRuntimeOps.toBool(val));
            //? }
            case SILENT -> target.setSilent(NbtRuntimeOps.toBool(val));
            case GLOWING -> target.setGlowingTag(NbtRuntimeOps.toBool(val));
            case ON_FIRE -> target.setRemainingFireTicks(NbtRuntimeOps.toInt(val));
            case CUSTOM_NAME_VISIBLE -> target.setCustomNameVisible(NbtRuntimeOps.toBool(val));
            case ON_GROUND -> target.setOnGround(NbtRuntimeOps.toBool(val));
            case AIR -> target.setAirSupply(NbtRuntimeOps.toInt(val));
            case FALL_DISTANCE -> target.fallDistance = NbtRuntimeOps.toDouble(val);
            case SELECTED_ITEM_SLOT -> {
                if (target instanceof Player p) p.getInventory().setSelectedSlot(NbtRuntimeOps.toInt(val));
            }
            case NO_AI -> {
                if (target instanceof Mob m) m.setNoAi(NbtRuntimeOps.toBool(val));
            }
            case CUSTOM_MERGE -> {
                if (val instanceof NbtValue.NbtCompound cmp) {
                    mergeEntityNbt(target, (CompoundTag) NbtRuntimeOps.irNbtToMcTag(cmp));
                } else if (val instanceof CompoundTag mcCmp) {
                    mergeEntityNbt(target, mcCmp);
                }
            }
            case TAGS -> {
                if (val instanceof NbtValue.NbtList list) {
                    for (String old : new ArrayList<>(target.entityTags())) target.removeTag(old);
                    for (NbtValue el : list.elements()) target.addTag(el.asString());
                } else if (val instanceof ListTag lt) {
                    for (String old : new ArrayList<>(target.entityTags())) target.removeTag(old);
                    for (Tag el : lt) {
                        if (el instanceof StringTag st) target.addTag(st.value());
                    }
                }
            }
            default -> {}
        }
    }

    private static void mergeEntityNbt(Entity entity, CompoundTag patch) {
        if (entity instanceof Player) return;
        UUID savedUuid = entity.getUUID();
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        full.merge(patch);
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, entity.registryAccess(), full);
        entity.load(in);
        entity.setUUID(savedUuid);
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

    public static boolean entityDataExists(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj
    ) {
        Entity e = SelectorRuntimeOps.resolveEntityRefObj(targetRefObj, level, exec, x, y, z, null, List.of());
        if (e == null) return false;
        CompiledPath path = (CompiledPath) pathObj;
        Boolean fast = NbtRuntimeOps.tryFastEntityDataExists(e, path);
        if (fast != null) return fast;
        CompoundTag partial = NbtRuntimeOps.saveEntityForDataExists(e, path);
        return NbtRuntimeOps.readMcTagPath(partial, path) != null;
    }

    public static int entityDataCount(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object compiledPathObj
    ) {
        if (level == null || !(compiledPathObj instanceof CompiledPath path)) {
            return -1;
        }
        Entity e;
        if (entityRefObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef linked) {
            List<Entity> list = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
            e = list.size() == 1 ? list.get(0) : null;
        } else if (entityRefObj instanceof EntityRef ref) {
            if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
                e = exec;
            } else if (ref instanceof EntityRef.SingleSelector ss) {
                List<Entity> list = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, ss.selector(), false);
                e = list.size() == 1 ? list.get(0) : null;
            } else {
                e = SelectorRuntimeOps.resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
            }
        } else {
            return -1;
        }
        if (e == null) return -1;
        Boolean fast = NbtRuntimeOps.tryFastEntityDataExists(e, path);
        if (fast != null) return fast ? 1 : 0;
        CompoundTag partial = NbtRuntimeOps.saveEntityForDataExists(e, path);
        return NbtRuntimeOps.countMcTagPath(partial, path);
    }

    static boolean teleportEntityInternal(
            Entity target, ServerLevel level, double tx, double ty, double tz, float yaw, float pitch
    ) {
        return target.teleportTo(level, tx, ty, tz, Set.of(), yaw, pitch, true);
    }

    static void applyPostTeleportState(Entity target) {
        if (!(target instanceof LivingEntity le) || !le.isFallFlying()) {
            Vec3 dm = target.getDeltaMovement();
            if (dm.y != 0.0) {
                target.setDeltaMovement(dm.x, 0.0, dm.z);
            }
            target.setOnGround(true);
        }
        if (target instanceof PathfinderMob mob) {
            mob.getNavigation().stop();
        }
    }

    public static void teleportEntity(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot
    ) {
        Entity target = SelectorRuntimeOps.resolveEntityRefObj(targetRefObj, level, exec, x, y, z, null, List.of());
        if (target == null || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(hasRot ? tyaw : target.getYRot());
        float pitch = Mth.wrapDegrees(hasRot ? tpitch : target.getXRot());
        if (target instanceof ServerPlayer) {
            if (!teleportEntityInternal(target, level, tx, ty, tz, yaw, pitch)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        } else {
            if (target.level() == level) {
                target.setPos(tx, ty, tz);
                if (hasRot) {
                    target.setYRot(yaw);
                    target.setXRot(pitch);
                    target.setYHeadRot(yaw);
                }
            } else if (!teleportEntityInternal(target, level, tx, ty, tz, yaw, pitch)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        applyPostTeleportState(target);
        state.lastSuccess = true;
        state.lastResult = 1;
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
        float pitch = Mth.wrapDegrees(dst.getXRot());
        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s instanceof ServerPlayer || s.level() != dstLevel) {
                if (!teleportEntityInternal(s, dstLevel, dx, dy, dz, yaw, pitch)) continue;
            } else {
                s.setPos(dx, dy, dz);
                s.setYRot(yaw);
                s.setXRot(pitch);
                s.setYHeadRot(yaw);
            }
            applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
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

        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s instanceof ServerPlayer || s.level() != level) {
                if (!teleportEntityInternal(s, level, tx, ty, tz,
                        Mth.wrapDegrees(s.getYRot()), Mth.wrapDegrees(s.getXRot()))) {
                    continue;
                }
            } else {
                s.setPos(tx, ty, tz);
            }
            if (isEnt && s instanceof ServerPlayer sp) {
                sp.lookAt(srcAnchor, faceEnt, tgtAnchor);
            } else {
                s.lookAt(srcAnchor, targetVec);
            }
            applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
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
        Optional<EntityType<?>> optType = ENTITY_TYPE_CACHE.computeIfAbsent(typeId,
                id -> BuiltInRegistries.ENTITY_TYPE.getOptional(BlockRuntimeOps.toIdentifier(id)));
        if (optType.isEmpty()) return null;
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
            float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
            float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
            target.setYRot(newYaw);
            target.setYHeadRot(newYaw);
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
            targets.get(i).kill(level);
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
        if (opMode == 0 && slotSpec != null && itemSpec != null && !itemSpec.isEmpty()) {
            SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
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
        CommandDispatchRuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    static Predicate<ItemStack> resolveItemPredicate(ServerLevel level, String raw) {
        return ITEM_PRED_CACHE.computeIfAbsent(raw, s -> {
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
                if (server.overworld() != null) {
                    return ParseContext.of(server.createCommandSourceStack());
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
        return ITEM_SPEC_CACHE.computeIfAbsent(spec, s -> {
            try {
                return Optional.of(new ItemParser(level.registryAccess()).parse(new StringReader(s)));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }
}
