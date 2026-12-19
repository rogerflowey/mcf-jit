package com.mcfjit.fabric12111;

import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
import net.minecraft.util.RandomSource;
import net.minecraft.world.Clearable;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
//? if >=1.21.2 {
import net.minecraft.world.entity.EntitySpawnReason;
//? } else {
//import net.minecraft.world.entity.MobSpawnType;
//? }
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.level.timers.FunctionCallback;
import net.minecraft.world.level.timers.FunctionTagCallback;
import net.minecraft.world.level.timers.TimerQueue;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Dedicated Vanilla MC 1.21.11 command &amp; {@code execute} subclause runtime implementations
 * for Orthogonal IR v2 declarative {@link OpRegistry} entries.
 * <p>
 * Keeps {@link Mc12111RuntimeOps} lean and merge-conflict-free while providing bit-exact
 * Vanilla MC 1.21.11 execution semantics, cached parsers, and zero-barrier direct Java fast-paths.
 */
final class VanillaCommandRuntimeOps {

    private static final Heightmap.Types[] HEIGHTMAP_BY_ORD = {
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR
    };

    private static final ConcurrentHashMap<String, TagKey<Biome>> BIOME_TAG_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResourceKey<Biome>> BIOME_KEY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<Holder.Reference<MobEffect>>> EFFECT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<Holder.Reference<Attribute>>> ATTRIBUTE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<BlockStateParser.BlockResult>> BLOCK_SPEC_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<ItemInput>> ITEM_SPEC_CACHE = new ConcurrentHashMap<>();

    static void clearCaches() {
        BIOME_TAG_CACHE.clear();
        BIOME_KEY_CACHE.clear();
        EFFECT_CACHE.clear();
        ATTRIBUTE_CACHE.clear();
        BLOCK_SPEC_CACHE.clear();
        ITEM_SPEC_CACHE.clear();
    }

    private VanillaCommandRuntimeOps() {}

    // =========================================================================
    // 1. EXECUTE SUBCLAUSES (FACING, HEIGHTMAP, BIOME, BLOCKS, BLOCK DATA)
    // =========================================================================

    static float computeFacingPosYaw(Entity exec, double sx, double sy, double sz,
                                     int anchorBit, double tx, double ty, double tz) {
        double dx = tx - sx;
        double dz = tz - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    static float computeFacingPosPitch(Entity exec, double sx, double sy, double sz,
                                       int anchorBit, double tx, double ty, double tz) {
        double oy = sy + ((anchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double dx = tx - sx;
        double dy = ty - oy;
        double dz = tz - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    static float computeFacingEntityYaw(Entity exec, double sx, double sy, double sz,
                                        int srcAnchorBit, Entity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double dx = target.getX() - sx;
        double dz = target.getZ() - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    static float computeFacingEntityPitch(Entity exec, double sx, double sy, double sz,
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

    static boolean hasChunk(ServerLevel level, double x, double z) {
        return level.hasChunk(SectionPos.blockToSectionCoord(Mth.floor(x)),
                SectionPos.blockToSectionCoord(Mth.floor(z)));
    }

    static double getHeightmapY(ServerLevel level, int typeOrd, double x, double z) {
        Heightmap.Types type = (typeOrd >= 0 && typeOrd < HEIGHTMAP_BY_ORD.length)
                ? HEIGHTMAP_BY_ORD[typeOrd]
                : Heightmap.Types.WORLD_SURFACE;
        return level.getHeight(type, Mth.floor(x), Mth.floor(z));
    }

    static boolean checkBiome(ServerLevel level, double x, double y, double z, Object biomeObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!level.isLoaded(pos)) return false;
        String spec = String.valueOf(biomeObj);
        Holder<Biome> holder = level.getBiome(pos);
        if (spec.startsWith("#")) {
            TagKey<Biome> tag = BIOME_TAG_CACHE.computeIfAbsent(spec, s -> {
                Identifier id = Mc12111RuntimeOps.parseIdentifierCached(s.substring(1));
                return id == null ? null : TagKey.create(Registries.BIOME, id);
            });
            return tag != null && holder.is(tag);
        }
        ResourceKey<Biome> key = BIOME_KEY_CACHE.computeIfAbsent(spec, s -> {
            Identifier id = Mc12111RuntimeOps.parseIdentifierCached(s);
            return id == null ? null : ResourceKey.create(Registries.BIOME, id);
        });
        return key != null && holder.is(key);
    }

    static int checkBlocksRegion(
            ServerLevel level,
            double sx1, double sy1, double sz1,
            double sx2, double sy2, double sz2,
            double dx, double dy, double dz,
            boolean masked
    ) {
        int x1 = Mth.floor(sx1), y1 = Mth.floor(sy1), z1 = Mth.floor(sz1);
        int x2 = Mth.floor(sx2), y2 = Mth.floor(sy2), z2 = Mth.floor(sz2);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int ox = Mth.floor(dx), oy = Mth.floor(dy), oz = Mth.floor(dz);
        int spanX = maxX - minX + 1, spanY = maxY - minY + 1, spanZ = maxZ - minZ + 1;
        long vol = (long) spanX * (long) spanY * (long) spanZ;
        //? if >=1.21.11 {
        int maxVol = level.getGameRules().get(GameRules.MAX_BLOCK_MODIFICATIONS);
        //? } else {
        //int maxVol = level.getGameRules().getInt(GameRules.RULE_COMMAND_MODIFICATION_BLOCK_LIMIT);
        //? }
        if (vol > maxVol) return 0;

        BlockPos srcMin = new BlockPos(minX, minY, minZ);
        BlockPos srcMax = new BlockPos(maxX, maxY, maxZ);
        BlockPos dstMin = new BlockPos(ox, oy, oz);
        BlockPos dstMax = new BlockPos(ox + spanX - 1, oy + spanY - 1, oz + spanZ - 1);
        if (!level.hasChunksAt(srcMin, srcMax) || !level.hasChunksAt(dstMin, dstMax)) {
            return 0;
        }

        BlockPos.MutableBlockPos sPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dPos = new BlockPos.MutableBlockPos();
        int matched = 0;
        for (int z = 0; z < spanZ; z++) {
            for (int y = 0; y < spanY; y++) {
                for (int x = 0; x < spanX; x++) {
                    sPos.set(minX + x, minY + y, minZ + z);
                    dPos.set(ox + x, oy + y, oz + z);
                    BlockState sState = level.getBlockState(sPos);
                    if (masked && sState.isAir()) continue;
                    BlockState dState = level.getBlockState(dPos);
                    if (!sState.equals(dState)) return 0;
                    BlockEntity sBe = level.getBlockEntity(sPos);
                    BlockEntity dBe = level.getBlockEntity(dPos);
                    if (sBe != null || dBe != null) {
                        if (sBe == null || dBe == null) return 0;
                        CompoundTag sTag = sBe.saveCustomOnly(level.registryAccess());
                        CompoundTag dTag = dBe.saveCustomOnly(level.registryAccess());
                        if (!sTag.equals(dTag)) return 0;
                    }
                    matched++;
                }
            }
        }
        return matched;
    }

    static boolean blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        BlockEntity be = level.getBlockEntity(BlockPos.containing(x, y, z));
        if (be == null) return false;
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        return path == null || path.isEmpty() || Mc12111RuntimeOps.readMcTagPath(tag, path) != null;
    }

    // =========================================================================
    // 2. EXTENDED TELEPORT, ROTATE FACING, SCOREBOARD, TRIGGER, DATA
    // =========================================================================

    @SuppressWarnings("unchecked")
    static void teleportEntityToEntity(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, Object dstRefObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity dst = Mc12111RuntimeOps.resolveEntityRef((EntityRef) dstRefObj, level, exec, x, y, z, macroArgs, params);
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
                if (!Mc12111RuntimeOps.teleportEntityInternal(s, dstLevel, dx, dy, dz, yaw, pitch)) continue;
            } else {
                s.setPos(dx, dy, dz);
                s.setYRot(yaw);
                s.setXRot(pitch);
                s.setYHeadRot(yaw);
            }
            Mc12111RuntimeOps.applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
    }

    @SuppressWarnings("unchecked")
    static void teleportEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, double tx, double ty, double tz,
            boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = Mc12111RuntimeOps.resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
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
                if (!Mc12111RuntimeOps.teleportEntityInternal(s, level, tx, ty, tz,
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
            Mc12111RuntimeOps.applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
    }

    @SuppressWarnings("unchecked")
    static void rotateEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity target = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = Mc12111RuntimeOps.resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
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
    static void scoreResetAll(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ServerScoreboard sb = level.getScoreboard();
        com.mcfjit.ir.model.ScoreHolder irHolder = (com.mcfjit.ir.model.ScoreHolder) holderObj;
        Collection<ScoreHolder> targets;
        if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.Named n && "*".equals(n.name())) {
            targets = new ArrayList<>(sb.getTrackedPlayers());
        } else {
            targets = Mc12111RuntimeOps.resolveScoreHolders(irHolder, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        }
        if (optObj != null && !optObj.isEmpty()) {
            Objective obj = Mc12111RuntimeOps.getObjectiveCached(sb, optObj);
            if (obj == null || targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetSinglePlayerScore(h, obj);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        } else {
            if (targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetAllPlayerScores(h);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        }
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void scoreDisplay(JitExecState state, ServerLevel level, Object rawCmdObj) {
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void triggerScore(JitExecState state, ServerLevel level, Entity exec,
                             String objName, int mode, int val) {
        if (!(exec instanceof ServerPlayer player)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = Mc12111RuntimeOps.getObjectiveCached(sb, objName);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (sb.getPlayerScoreInfo(player, obj) == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ScoreAccess acc = sb.getOrCreatePlayerScore(player, obj);
        if (acc.locked()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int next = switch (mode) {
            case 2 -> val;
            default -> acc.get() + val;
        };
        acc.set(next);
        acc.lock();
        state.lastSuccess = true;
        state.lastResult = next;
    }

    @SuppressWarnings("unchecked")
    static void entityDataGetPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, boolean hasScale, double scale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? null : Mc12111RuntimeOps.tryFastReadEntityNbtPath(e, path);
        if (found == null) {
            CompoundTag partial = Mc12111RuntimeOps.saveEntityForCompiledPath(e, path);
            found = (path == null || path.isEmpty()) ? partial : Mc12111RuntimeOps.readMcTagPath(partial, path);
        }
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(Mc12111RuntimeOps.tagDouble(nt) * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = Mc12111RuntimeOps.mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    static void entityDataModifyPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, int opOrd, int insertIdx, Object valExprObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity e = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag val = Mc12111RuntimeOps.evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        UUID savedUuid = e.getUUID();
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = Mc12111RuntimeOps.modifyMcTagPath(full, (CompiledPath) pathObj,
                StorageOpKind.values()[opOrd], val, insertIdx);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = Mc12111RuntimeOps.modifyMcTagPath(full, (CompiledPath) pathObj,
        //        StorageOpKind.values()[opOrd], val, insertIdx);
        //if (ok) {
        //    e.load(full);
        //    e.setUUID(savedUuid);
        //}
        //? }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    @SuppressWarnings("unchecked")
    static void entityDataRemovePath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        UUID savedUuid = e.getUUID();
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = Mc12111RuntimeOps.removeMcTagPath(full, (CompiledPath) pathObj);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = Mc12111RuntimeOps.removeMcTagPath(full, (CompiledPath) pathObj);
        //if (ok) {
        //    e.load(full);
        //    e.setUUID(savedUuid);
        //}
        //? }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void blockDataGet(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        BlockEntity be = level.getBlockEntity(BlockPos.containing(bx, by, bz));
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? tag : Mc12111RuntimeOps.readMcTagPath(tag, path);
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(Mc12111RuntimeOps.tagDouble(nt) * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = Mc12111RuntimeOps.mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    static void blockDataModify(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            double bx, double by, double bz, Object pathObj, int opOrd, int insertIdx,
            Object valExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag val = Mc12111RuntimeOps.evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = Mc12111RuntimeOps.modifyMcTagPath(full, (CompiledPath) pathObj,
                StorageOpKind.values()[opOrd], val, insertIdx);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void blockDataRemove(
            JitExecState state, ServerLevel level, double bx, double by, double bz, Object pathObj
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        boolean ok = Mc12111RuntimeOps.removeMcTagPath(full, (CompiledPath) pathObj);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static void saveBlockEntityNbt(ServerLevel level, BlockPos pos, BlockEntity be, CompoundTag full) {
        BlockState bs = level.getBlockState(pos);
        //? if >=1.21.6 {
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), full);
        be.loadWithComponents(in);
        //? } else {
        //be.loadWithComponents(full, level.registryAccess());
        //? }
        be.setChanged();
        level.sendBlockUpdated(pos, bs, bs, 3);
    }

    // =========================================================================
    // 3. HOT VANILLA GAMEPLAY COMMANDS (DIRECT MC 1.21.11 FAST-PATHS)
    // =========================================================================

    static void invokeItemEntityOp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, int opMode, String slotSpec, String itemSpec, int count, Object rawCmdObj
    ) {
        if (opMode == 0 && slotSpec != null && itemSpec != null && !itemSpec.isEmpty()) {
            SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
            Optional<ItemInput> optItem = parseItemCached(level, itemSpec);
            if (slotRange != null && slotRange.size() == 1 && optItem.isPresent()) {
                int slotId = slotRange.slots().getInt(0);
                List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
                int changed = 0;
                try {
                    for (int i = 0; i < targets.size(); i++) {
                        Entity e = targets.get(i);
                        SlotAccess sa = e.getSlot(slotId);
                        if (sa != null && sa.set(optItem.get().createItemStack(count, false))) {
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
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void invokeItemBlockOp(JitExecState state, ServerLevel level, boolean readsEntity, Object rawCmdObj) {
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void effectGive(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, String effectId, int seconds, int amplifier, boolean hideParticles,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Optional<Holder.Reference<MobEffect>> optEff = resolveMobEffectCached(effectId);
        if (optEff.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Holder<MobEffect> holder = optEff.get();
        boolean inst = holder.value().isInstantenous();
        int duration;
        if (seconds == -2) {
            duration = inst ? 1 : 600;
        } else if (seconds == -1) {
            duration = MobEffectInstance.INFINITE_DURATION;
        } else {
            duration = inst ? seconds : seconds * 20;
        }
        boolean visible = !hideParticles;
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        int count = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            if (e instanceof LivingEntity le) {
                MobEffectInstance instEff = new MobEffectInstance(holder, duration, amplifier, false, visible);
                if (le.addEffect(instEff, exec)) {
                    count++;
                }
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void effectClear(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, String effectId, Object[] macroArgs, Object paramNamesObj
    ) {
        Holder<MobEffect> specific = null;
        if (effectId != null && !effectId.isEmpty()) {
            Optional<Holder.Reference<MobEffect>> opt = resolveMobEffectCached(effectId);
            if (opt.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            specific = opt.get();
        }
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        int count = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            if (e instanceof LivingEntity le) {
                boolean removed = specific == null ? le.removeAllEffects() : le.removeEffect(specific);
                if (removed) count++;
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void attributeOp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, String attrId, int mode, String modId, double valOrScale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (!(e instanceof LivingEntity le)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Optional<Holder.Reference<Attribute>> optAttr = resolveAttributeCached(attrId);
        if (optAttr.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Holder<Attribute> attrHolder = optAttr.get();
        AttributeInstance inst = le.getAttribute(attrHolder);
        if (inst == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        switch (mode) {
            case 0 -> { // get [scale]
                state.lastSuccess = true;
                state.lastResult = (int) (inst.getValue() * valOrScale);
            }
            case 1 -> { // base get [scale]
                state.lastSuccess = true;
                state.lastResult = (int) (inst.getBaseValue() * valOrScale);
            }
            case 2 -> { // base set <val>
                inst.setBaseValue(valOrScale);
                state.lastSuccess = true;
                state.lastResult = 1;
            }
            case 3 -> { // base reset
                //? if >=1.21.2 {
                boolean ok = le.getAttributes().resetBaseValue(attrHolder);
                //? } else {
                //boolean ok = false;
                //? }
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case 4, 5, 6 -> { // modifier add
                Identifier mid = Mc12111RuntimeOps.parseIdentifierCached(modId);
                if (mid == null || inst.hasModifier(mid)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                AttributeModifier.Operation op = mode == 4 ? AttributeModifier.Operation.ADD_VALUE
                        : (mode == 5 ? AttributeModifier.Operation.ADD_MULTIPLIED_BASE
                        : AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL);
                inst.addPermanentModifier(new AttributeModifier(mid, valOrScale, op));
                state.lastSuccess = true;
                state.lastResult = 1;
            }
            case 7 -> { // modifier remove
                Identifier mid = Mc12111RuntimeOps.parseIdentifierCached(modId);
                boolean ok = mid != null && inst.removeModifier(mid);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case 8 -> { // modifier value get [scale]
                Identifier mid = Mc12111RuntimeOps.parseIdentifierCached(modId);
                AttributeModifier mod = mid == null ? null : inst.getModifier(mid);
                if (mod == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = (int) (mod.amount() * valOrScale);
            }
            default -> {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
        }
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void scheduleFunction(
            JitExecState state, ServerLevel level, Object resIdObj, boolean isTag, int delayTicks, boolean replace
    ) {
        if (delayTicks <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Identifier id = Mc12111RuntimeOps.toIdentifier((ResourceId) resIdObj);
        MinecraftServer server = level.getServer();
        ServerFunctionLibrary lib = ServerJitManager.active() != null ? ServerJitManager.active().library() : null;
        if (!isTag) {
            Optional<CommandFunction<net.minecraft.commands.CommandSourceStack>> fn =
                    lib != null ? lib.getFunction(id) : server.getFunctions().get(id);
            if (fn.isEmpty() || fn.get() instanceof MacroFunction<?>) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        } else {
            var tagFns = server.getFunctions().getTag(id);
            if (tagFns.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        long triggerTime = level.getGameTime() + delayTicks;
        TimerQueue<MinecraftServer> queue = server.getWorldData().overworldData().getScheduledEvents();
        String key = isTag ? ("#" + id) : id.toString();
        if (replace) queue.remove(key);
        queue.schedule(key, triggerTime, isTag ? new FunctionTagCallback(id) : new FunctionCallback(id));
        state.lastSuccess = true;
        state.lastResult = (int) triggerTime;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void scheduleClear(JitExecState state, ServerLevel level, Object resIdObj, boolean isTag) {
        Identifier id = Mc12111RuntimeOps.toIdentifier((ResourceId) resIdObj);
        String key = isTag ? ("#" + id) : id.toString();
        TimerQueue<MinecraftServer> queue = level.getServer().getWorldData().overworldData().getScheduledEvents();
        int removed = queue.remove(key);
        state.lastSuccess = removed > 0;
        state.lastResult = removed;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void worldSetBlock(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            String blockSpec, int mode, boolean strict
    ) {
        if (level.isDebug()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!level.isLoaded(pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Optional<BlockStateParser.BlockResult> opt = parseBlockCached(level, blockSpec);
        if (opt.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (mode == 2 && !level.isEmptyBlock(pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockStateParser.BlockResult parsed = opt.get();
        BlockInput blockInput = new BlockInput(parsed.blockState(), parsed.properties().keySet(), parsed.nbt());
        //? if >=1.21.5 {
        boolean shouldPlace;
        if (mode == 1) {
            level.destroyBlock(pos, true);
            shouldPlace = !blockInput.getState().isAir() || !level.getBlockState(pos).isAir();
        } else {
            shouldPlace = true;
        }
        BlockState oldState = level.getBlockState(pos);
        if (shouldPlace) {
            int flags = 2 | (strict ? 816 : 256);
            if (!blockInput.place(level, pos, flags)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        if (!strict) {
            level.updateNeighboursOnBlockSet(pos, oldState);
        }
        //? } else {
        //if (mode == 1) {
        //    level.destroyBlock(pos, true);
        //    if (blockInput.getState().isAir() && level.getBlockState(pos).isAir()) {
        //        state.invalidateBlockCache();
        //        state.lastSuccess = true;
        //        state.lastResult = 1;
        //        return;
        //    }
        //} else {
        //    Clearable.tryClear(level.getBlockEntity(pos));
        //}
        //if (!blockInput.place(level, pos, 2)) {
        //    state.lastSuccess = false;
        //    state.lastResult = 0;
        //    return;
        //}
        //level.blockUpdated(pos, blockInput.getState().getBlock());
        //? }
        state.invalidateBlockCache();
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void worldFill(JitExecState state, ServerLevel level, boolean isDestroy, boolean readsBlocks, Object rawCmdObj) {
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
        state.invalidateBlockCache();
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void worldClone(JitExecState state, ServerLevel level, Object rawCmdObj) {
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
        state.invalidateBlockCache();
    }

    static void worldRandom(
            JitExecState state, ServerLevel level, Entity exec,
            int min, int max, boolean hasMin, boolean hasMax, String seqId, boolean isRoll
    ) {
        int lo = hasMin ? min : Integer.MIN_VALUE;
        int hi = hasMax ? max : Integer.MAX_VALUE;
        long span = (long) hi - (long) lo;
        if (span <= 0L || span >= 2147483647L) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        RandomSource rng;
        if (seqId != null && !seqId.isEmpty()) {
            Identifier id = Mc12111RuntimeOps.parseIdentifierCached(seqId);
            if (id == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            rng = level.getRandomSequence(id);
        } else {
            rng = level.getRandom();
        }
        int rolled = Mth.randomBetweenInclusive(rng, lo, hi);
        if (isRoll) {
            Component name = exec != null ? exec.getDisplayName() : Component.literal("Server");
            level.getServer().getPlayerList().broadcastSystemMessage(
                    Component.translatable("commands.random.roll", name, rolled, lo, hi), false);
        }
        state.lastSuccess = true;
        state.lastResult = rolled;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void worldSummon(
            JitExecState state, ServerLevel level, Object typeIdObj,
            double sx, double sy, double sz, String nbtStr, boolean hasPassengers
    ) {
        BlockPos pos = BlockPos.containing(sx, sy, sz);
        if (!Level.isInSpawnableBounds(pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Identifier typeMcId = Mc12111RuntimeOps.toIdentifier((ResourceId) typeIdObj);
        Optional<EntityType<?>> optType = BuiltInRegistries.ENTITY_TYPE.getOptional(typeMcId);
        if (optType.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        EntityType<?> type = optType.get();
        //? if >=1.21.9 {
        if (!type.canSummon() || (level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful())) {
        //? } else {
        //if (!type.canSummon()) {
        //? }
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        Entity entity;
        if (nbtStr != null && !nbtStr.isEmpty()) {
            CompoundTag tag;
            try {
                tag = Mc12111RuntimeOps.parseCompoundTag(nbtStr);
            } catch (Exception e) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            tag.putString("id", typeMcId.toString());
            //? if >=1.21.5 {
            entity = EntityType.loadEntityRecursive(tag, level, EntitySpawnReason.COMMAND, ent -> {
                ent.snapTo(sx, sy, sz, ent.getYRot(), ent.getXRot());
                return ent;
            });
            //? } else if >=1.21.2 {
            //entity = EntityType.loadEntityRecursive(tag, level, EntitySpawnReason.COMMAND, ent -> {
            //    ent.moveTo(sx, sy, sz, ent.getYRot(), ent.getXRot());
            //    return ent;
            //});
            //? } else {
            //entity = EntityType.loadEntityRecursive(tag, level, ent -> {
            //    ent.moveTo(sx, sy, sz, ent.getYRot(), ent.getXRot());
            //    return ent;
            //});
            //? }
        } else {
            //? if >=1.21.5 {
            entity = type.create(level, EntitySpawnReason.COMMAND);
            if (entity != null) {
                entity.snapTo(sx, sy, sz, entity.getYRot(), entity.getXRot());
                if (entity instanceof Mob mob) {
                    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
                }
            }
            //? } else if >=1.21.2 {
            //entity = type.create(level, EntitySpawnReason.COMMAND);
            //if (entity != null) {
            //    entity.moveTo(sx, sy, sz, entity.getYRot(), entity.getXRot());
            //    if (entity instanceof Mob mob) {
            //        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
            //    }
            //}
            //? } else {
            //entity = type.create(level);
            //if (entity != null) {
            //    entity.moveTo(sx, sy, sz, entity.getYRot(), entity.getXRot());
            //    if (entity instanceof Mob mob) {
            //        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null);
            //    }
            //}
            //? }
        }
        if (entity == null || !level.tryAddFreshEntityWithPassengers(entity)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void advancementRevoke(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, int mode, String advId, String criterion, Object rawCmdObj
    ) {
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void playerClearItems(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, String itemPredRaw, int maxCount
    ) {
        Predicate<ItemStack> pred = (itemPredRaw == null || itemPredRaw.isEmpty() || itemPredRaw.equals("*"))
                ? stack -> true
                : Mc12111RuntimeOps.resolveItemPredicate(level, itemPredRaw);
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
        int total = 0;
        if (maxCount == 0) {
            // Pure read-only count fast-path (ZERO inventory mutation, ZERO broadcastChanges!)
            for (int i = 0; i < targets.size(); i++) {
                if (targets.get(i) instanceof ServerPlayer sp) {
                    var inv = sp.getInventory();
                    for (int s = 0; s < inv.getContainerSize(); s++) {
                        ItemStack st = inv.getItem(s);
                        if (!st.isEmpty() && pred.test(st)) total += st.getCount();
                    }
                    ItemStack carried = sp.containerMenu.getCarried();
                    if (!carried.isEmpty() && pred.test(carried)) total += carried.getCount();
                    var craft = sp.inventoryMenu.getCraftSlots();
                    for (int s = 0; s < craft.getContainerSize(); s++) {
                        ItemStack st = craft.getItem(s);
                        if (!st.isEmpty() && pred.test(st)) total += st.getCount();
                    }
                }
            }
        } else {
            for (int i = 0; i < targets.size(); i++) {
                if (targets.get(i) instanceof ServerPlayer sp) {
                    int cleared = sp.getInventory().clearOrCountMatchingItems(pred, maxCount, sp.inventoryMenu.getCraftSlots());
                    sp.containerMenu.broadcastChanges();
                    sp.inventoryMenu.slotsChanged(sp.getInventory());
                    total += cleared;
                }
            }
        }
        state.lastSuccess = total > 0;
        state.lastResult = total;
    }

    /** Exact Vanilla {@code GiveCommand.MAX_ALLOWED_ITEMSTACKS}. */
    static final int MAX_ALLOWED_GIVE_STACKS = 100;

    static boolean isValidGiveCount(ItemStack sample, int count) {
        int maxStack = Math.max(1, sample.getMaxStackSize());
        long maxAllowed = (long) maxStack * MAX_ALLOWED_GIVE_STACKS;
        return count > 0 && count <= maxAllowed;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void playerGiveItem(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, String itemSpec, int count
    ) {
        Optional<ItemInput> optItem = parseItemCached(level, itemSpec);
        if (optItem.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int playersGiven = 0;
        try {
            ItemInput input = optItem.get();
            // Construct sample ItemStack FIRST so component overrides (e.g. max_stack_size) are respected
            // and enforce Vanilla's 100-stack limit BEFORE any player mutation!
            ItemStack sample = input.createItemStack(1, false);
            int maxStack = Math.max(1, sample.getMaxStackSize());
            if (!isValidGiveCount(sample, count)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
            for (int i = 0; i < targets.size(); i++) {
                if (!(targets.get(i) instanceof ServerPlayer sp)) continue;
                int remaining = count;
                while (remaining > 0) {
                    int batch = Math.min(maxStack, remaining);
                    remaining -= batch;
                    ItemStack stack = input.createItemStack(batch, false);
                    boolean added = sp.getInventory().add(stack);
                    if (added && stack.isEmpty()) {
                        sp.inventoryMenu.broadcastChanges();
                    } else {
                        ItemEntity drop = sp.drop(stack, false);
                        if (drop != null) {
                            drop.setNoPickUpDelay();
                            drop.setTarget(sp.getUUID());
                        }
                    }
                }
                playersGiven++;
            }
        } catch (Exception e) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.lastSuccess = playersGiven > 0;
        state.lastResult = playersGiven;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void entityDamage(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, float amount, String dmgTypeStr, boolean hasExtra, Object rawCmdObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        if (hasExtra) {
            Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
            return;
        }
        Entity target = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Identifier dtId = Mc12111RuntimeOps.parseIdentifierCached(dmgTypeStr);
        if (dtId == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.2 {
        Optional<Holder.Reference<DamageType>> optType = level.registryAccess()
                .lookupOrThrow(Registries.DAMAGE_TYPE)
                .get(ResourceKey.create(Registries.DAMAGE_TYPE, dtId));
        //? } else {
        //Optional<Holder.Reference<DamageType>> optType = level.registryAccess()
        //        .registryOrThrow(Registries.DAMAGE_TYPE)
        //        .getHolder(ResourceKey.create(Registries.DAMAGE_TYPE, dtId));
        //? }
        if (optType.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.2 {
        boolean hurt = target.hurtServer(level, new DamageSource(optType.get()), amount);
        //? } else {
        //boolean hurt = target.hurt(new DamageSource(optType.get()), amount);
        //? }
        state.lastSuccess = hurt;
        state.lastResult = hurt ? 1 : 0;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void playerXp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, int mode, int amount, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        if (mode >= 4) {
            Entity e = Mc12111RuntimeOps.resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
            if (!(e instanceof ServerPlayer sp)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            // Bit-exact with ExperienceCommand$Type.POINTS / LEVELS query lambdas
            int q = mode == 4
                    ? Mth.floor(sp.experienceProgress * (float) sp.getXpNeededForNextLevel())
                    : sp.experienceLevel;
            state.lastSuccess = true;
            state.lastResult = q;
            return;
        }
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        int count = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (!(targets.get(i) instanceof ServerPlayer sp)) continue;
            switch (mode) {
                case 0 -> { sp.giveExperiencePoints(amount); count++; }
                case 1 -> { sp.giveExperienceLevels(amount); count++; }
                case 2 -> {
                    if (amount >= 0 && amount < sp.getXpNeededForNextLevel()) {
                        sp.setExperiencePoints(amount);
                        count++;
                    }
                }
                case 3 -> {
                    if (amount >= 0) {
                        sp.setExperienceLevels(amount);
                        count++;
                    }
                }
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void playerGameMode(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, int gameModeId
    ) {
        GameType gt = GameType.byId(gameModeId);
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i) instanceof ServerPlayer sp && sp.setGameMode(gt)) {
                changed++;
            }
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    @SuppressWarnings("unchecked")
    static void entityRide(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, boolean nonPlayer, boolean isMount, Object vehRefObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity target = Mc12111RuntimeOps.resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, params);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (!isMount) {
            if (target.getVehicle() == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            target.stopRiding();
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        Entity veh = Mc12111RuntimeOps.resolveEntityRef((EntityRef) vehRefObj, level, exec, x, y, z, macroArgs, params);
        if (veh == null || target.getVehicle() != null || veh.getType() == EntityType.PLAYER
                || target.getSelfAndPassengers().anyMatch(e -> e == veh)
                || target.level() != veh.level()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.9 {
        boolean ok = target.startRiding(veh, true, true);
        //? } else {
        //boolean ok = target.startRiding(veh, true);
        //? }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void worldBossbar(
            JitExecState state, ServerLevel level, int actionCode, Object resIdObj, int intArg, Object rawCmdObj
    ) {
        if (actionCode == 99) {
            Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
            return;
        }
        Identifier id = Mc12111RuntimeOps.toIdentifier((ResourceId) resIdObj);
        CustomBossEvent bar = level.getServer().getCustomBossEvents().get(id);
        if (bar == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        switch (actionCode) {
            case 0 -> { state.lastSuccess = true; state.lastResult = bar.getValue(); }
            case 1 -> { state.lastSuccess = true; state.lastResult = bar.getMax(); }
            case 2 -> { state.lastSuccess = true; state.lastResult = bar.isVisible() ? 1 : 0; }
            case 3 -> { state.lastSuccess = true; state.lastResult = bar.getPlayers().size(); }
            case 10 -> {
                if (bar.getValue() == intArg) { state.lastSuccess = false; state.lastResult = 0; return; }
                bar.setValue(intArg);
                state.lastSuccess = true;
                state.lastResult = intArg;
            }
            case 11 -> {
                if (intArg < 1 || bar.getMax() == intArg) { state.lastSuccess = false; state.lastResult = 0; return; }
                bar.setMax(intArg);
                state.lastSuccess = true;
                state.lastResult = intArg;
            }
            case 12 -> {
                boolean vis = intArg != 0;
                if (bar.isVisible() == vis) { state.lastSuccess = false; state.lastResult = 0; return; }
                bar.setVisible(vis);
                state.lastSuccess = true;
                state.lastResult = 1;
            }
            default -> {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
        }
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void scoreTeam(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            int actionCode, String teamName, Object holderObj, Object rawCmdObj
    ) {
        ServerScoreboard sb = level.getScoreboard();
        if (actionCode == 0) {
            PlayerTeam team = sb.getPlayerTeam(teamName);
            if (team == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<ScoreHolder> members = Mc12111RuntimeOps.resolveScoreHolders(
                    (com.mcfjit.ir.model.ScoreHolder) holderObj, level, exec, x, y, z, null, List.of());
            for (ScoreHolder m : members) sb.addPlayerToTeam(m.getScoreboardName(), team);
            state.lastSuccess = !members.isEmpty();
            state.lastResult = members.size();
            return;
        }
        if (actionCode == 1) {
            List<ScoreHolder> members = Mc12111RuntimeOps.resolveScoreHolders(
                    (com.mcfjit.ir.model.ScoreHolder) holderObj, level, exec, x, y, z, null, List.of());
            for (ScoreHolder m : members) sb.removePlayerFromTeam(m.getScoreboardName());
            state.lastSuccess = !members.isEmpty();
            state.lastResult = members.size();
            return;
        }
        if (actionCode == 2) {
            PlayerTeam team = sb.getPlayerTeam(teamName);
            if (team == null || team.getPlayers().isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<String> copy = new ArrayList<>(team.getPlayers());
            for (String m : copy) sb.removePlayerFromTeam(m, team);
            state.lastSuccess = true;
            state.lastResult = copy.size();
            return;
        }
        Mc12111RuntimeOps.executeCachedCommand(state, level, (String) rawCmdObj, false);
    }

    // TODO(post-merge-annotated-cmd): superseded by invokeAnnotatedCommand
    static void entityEnchant(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, String enchantId, int enchantLevel
    ) {
        Identifier id = Mc12111RuntimeOps.parseIdentifierCached(enchantId);
        if (id == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.2 {
        Optional<Holder.Reference<Enchantment>> optEnch = level.registryAccess()
                .lookupOrThrow(Registries.ENCHANTMENT)
                .get(ResourceKey.create(Registries.ENCHANTMENT, id));
        //? } else {
        //Optional<Holder.Reference<Enchantment>> optEnch = level.registryAccess()
        //        .registryOrThrow(Registries.ENCHANTMENT)
        //        .getHolder(ResourceKey.create(Registries.ENCHANTMENT, id));
        //? }
        if (optEnch.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Holder<Enchantment> holder = optEnch.get();
        Enchantment ench = holder.value();
        if (enchantLevel > ench.getMaxLevel()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
        int count = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i) instanceof LivingEntity le) {
                ItemStack stack = le.getMainHandItem();
                if (!stack.isEmpty() && ench.canEnchant(stack)
                        && EnchantmentHelper.isEnchantmentCompatible(
                                EnchantmentHelper.getEnchantmentsForCrafting(stack).keySet(), holder)) {
                    stack.enchant(holder, enchantLevel);
                    count++;
                }
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    static void worldTimeQuery(JitExecState state, ServerLevel level, int queryKind) {
        int val = switch (queryKind) {
            case 0 -> (int) (level.getDayTime() % 24000L);
            case 1 -> (int) (level.getGameTime() % 2147483647L);
            //? if >=1.21.11 {
            case 2 -> (int) (level.getDayCount() % 2147483647L);
            //? } else {
            //case 2 -> (int) (level.getDayTime() / 24000L % 2147483647L);
            //? }
            default -> 0;
        };
        state.lastSuccess = true;
        state.lastResult = val;
    }

    // =========================================================================
    // 4. STORE SINKS (BLOCK PATH & BOSSBAR) + #TAG MACRO INVOCATION
    // =========================================================================

    static void commitBlockPathStore(ServerLevel level, double x, double y, double z,
                                     StateLoc.BlockPath bp, NumericType numType, double scale, int val) {
        double bx = bp.pos().x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.pos().x().value() : bp.pos().x().value();
        double by = bp.pos().y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.pos().y().value() : bp.pos().y().value();
        double bz = bp.pos().z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.pos().z().value() : bp.pos().z().value();
        BlockPos pos = BlockPos.containing(bx, by, bz);
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        Tag boxed = Mc12111RuntimeOps.irNbtToMcTag(numType.boxScaled(val, scale));
        if (Mc12111RuntimeOps.modifyMcTagPath(full, bp.path(), StorageOpKind.SET, boxed, 0)) {
            saveBlockEntityNbt(level, pos, be, full);
        }
    }

    static void commitBossbarStore(ServerLevel level, StateLoc.Bossbar bb, int val) {
        CustomBossEvent bar = level.getServer().getCustomBossEvents().get(Mc12111RuntimeOps.toIdentifier(bb.id()));
        if (bar == null) return;
        if (bb.isMax()) {
            bar.setMax(Math.max(1, val));
        } else {
            bar.setValue(val);
        }
    }

    @SuppressWarnings("unchecked")
    static void invokeTagMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        if (!(state.runtimeHost instanceof ServerJitManager mgr)) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = Mc12111RuntimeOps.resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = new CompoundTag();
        if (desc.argStorageNs() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(Mc12111RuntimeOps.toIdentifier(desc.argStorageNs()));
            Tag raw = Mc12111RuntimeOps.readMcTagPath(root, desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = Mc12111RuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec,
                    state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = Mc12111RuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = Mc12111RuntimeOps.readMcTagPath(saved, ep);
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
            }
        }
        if (desc.argBlockPos() != null) {
            CoordExpr bp = desc.argBlockPos();
            double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? state.matX + bp.x().value() : bp.x().value();
            double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? state.matY + bp.y().value() : bp.y().value();
            double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? state.matZ + bp.z().value() : bp.z().value();
            BlockEntity be = execLevel.getBlockEntity(BlockPos.containing(bx, by, bz));
            if (be != null) {
                CompoundTag btag = be.saveWithFullMetadata(execLevel.registryAccess());
                CompiledPath p = desc.argBlockPath() == null ? CompiledPath.ROOT : desc.argBlockPath();
                Tag raw = p.isEmpty() ? btag : Mc12111RuntimeOps.readMcTagPath(btag, p);
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
            }
        }
        List<String> boundNames = desc.boundArgNames();
        List<Expr> boundExprs = desc.boundArgExprs();
        for (int i = 0; i < boundNames.size() && i < boundExprs.size(); i++) {
            Object v = Mc12111RuntimeOps.evalExpr(boundExprs.get(i), execLevel, exec,
                    state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (v != null) {
                argTag.put(boundNames.get(i), Mc12111RuntimeOps.javaToMcTag(v));
            }
        }
        mgr.invokeTagWithMacroArgs(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension, argTag);
        state.invalidateBlockCache();
    }

    // =========================================================================
    // 5. INTERNAL HELPERS & CACHED PARSERS
    // =========================================================================

    private static List<Entity> resolveEntities(
            EntityRef ref, ServerLevel level, Entity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec == null ? List.of() : List.of(exec);
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return Mc12111RuntimeOps.selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        }
        Entity e = Mc12111RuntimeOps.resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
    }

    private static Optional<Holder.Reference<MobEffect>> resolveMobEffectCached(String effectId) {
        return EFFECT_CACHE.computeIfAbsent(effectId, s -> {
            Identifier id = Mc12111RuntimeOps.parseIdentifierCached(s);
            if (id == null) return Optional.empty();
            //? if >=1.21.2 {
            return BuiltInRegistries.MOB_EFFECT.get(id);
            //? } else {
            //return BuiltInRegistries.MOB_EFFECT.getHolder(id);
            //? }
        });
    }

    private static Optional<Holder.Reference<Attribute>> resolveAttributeCached(String attrId) {
        return ATTRIBUTE_CACHE.computeIfAbsent(attrId, s -> {
            Identifier id = Mc12111RuntimeOps.parseIdentifierCached(s);
            if (id == null) return Optional.empty();
            //? if >=1.21.2 {
            return BuiltInRegistries.ATTRIBUTE.get(id);
            //? } else {
            //return BuiltInRegistries.ATTRIBUTE.getHolder(id);
            //? }
        });
    }

    private static Optional<BlockStateParser.BlockResult> parseBlockCached(ServerLevel level, String spec) {
        return BLOCK_SPEC_CACHE.computeIfAbsent(spec, s -> {
            try {
                return Optional.of(BlockStateParser.parseForBlock(level.holderLookup(Registries.BLOCK), s, true));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }

    private static Optional<ItemInput> parseItemCached(ServerLevel level, String spec) {
        return ITEM_SPEC_CACHE.computeIfAbsent(spec, s -> {
            try {
                ItemParser.ItemResult res = new ItemParser(level.registryAccess()).parse(new StringReader(s));
                return Optional.of(new ItemInput(res.item(), res.components()));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }
}
