package com.mcfjit.fabric12111;

import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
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
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dedicated Vanilla MC 1.21.11 command &amp; {@code execute} subclause runtime implementations
 * for Orthogonal IR v2 declarative {@link OpRegistry} entries.
 * <p>
 * Keeps {@link Mc12111RuntimeOps} lean and merge-conflict-free while providing bit-exact
 * Vanilla MC 1.21.11 execution semantics, cached parsers, and zero-barrier direct Java fast-paths.
 */
final class VanillaCommandRuntimeOps {

    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();

    private static final Heightmap.Types[] HEIGHTMAP_BY_ORD = {
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR
    };

    private static final ConcurrentHashMap<String, TagKey<Biome>> BIOME_TAG_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResourceKey<Biome>> BIOME_KEY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<ItemInput>> ITEM_SPEC_CACHE = new ConcurrentHashMap<>();

    static void clearCaches() {
        BIOME_TAG_CACHE.clear();
        BIOME_KEY_CACHE.clear();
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

    static boolean isPosLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.hasChunkAt(pos);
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
        if (vol > maxVol) return -1;

        BlockPos srcMin = new BlockPos(minX, minY, minZ);
        BlockPos srcMax = new BlockPos(maxX, maxY, maxZ);
        BlockPos dstMin = new BlockPos(ox, oy, oz);
        if (!isPosLoaded(level, srcMin) || !isPosLoaded(level, srcMax)
                || !isPosLoaded(level, dstMin)
                || !level.hasChunksAt(srcMin, srcMax)) {
            return -1;
        }
        if (!masked && !level.hasChunksAt(ox, oz, ox + spanX - 1, oz + spanZ - 1)) {
            return -1;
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
                    if (masked && !level.hasChunkAt(dPos)) return -1;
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

    static int blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return -1;
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        return (path == null || path.isEmpty() || Mc12111RuntimeOps.readMcTagPath(tag, path) != null) ? 1 : 0;
    }

    // =========================================================================
    // 2. EXTENDED TELEPORT, ROTATE FACING, SCOREBOARD, DATA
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
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        UUID savedUuid = e.getUUID();

        // Filtered destination no-op check: serialize ONLY the single target top-level key first.
        // If applying the modification produces an equal tag (no-op, e.g. unchanged Items copy),
        // return immediately WITHOUT paying for full Entity.saveWithoutId() or Entity.load()!
        String dstKey = TurboConfig.isNbtFilterEnabled() ? Mc12111RuntimeOps.extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = Mc12111RuntimeOps.modifyMcTagPath(partialDst, path, op, val, insertIdx);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            // Value actually changed -> perform safe full entity round-trip applying the updated top-level key.
            //? if >=1.21.6 {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            //? } else {
            //CompoundTag full = e.saveWithoutId(new CompoundTag());
            //Tag updatedTop = partialDst.get(dstKey);
            //if (updatedTop != null) full.put(dstKey, updatedTop);
            //else full.remove(dstKey);
            //e.load(full);
            //? }
            e.setUUID(savedUuid);
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }

        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = Mc12111RuntimeOps.modifyMcTagPath(full, path, op, val, insertIdx);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = Mc12111RuntimeOps.modifyMcTagPath(full, path, op, val, insertIdx);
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
        CompiledPath path = (CompiledPath) pathObj;
        UUID savedUuid = e.getUUID();
        String dstKey = TurboConfig.isNbtFilterEnabled() ? Mc12111RuntimeOps.extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = Mc12111RuntimeOps.removeMcTagPath(partialDst, path);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            //? if >=1.21.6 {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
            e.saveWithoutId(out);
            CompoundTag full = out.buildResult();
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            //? } else {
            //CompoundTag full = e.saveWithoutId(new CompoundTag());
            //Tag updatedTop = partialDst.get(dstKey);
            //if (updatedTop != null) full.put(dstKey, updatedTop);
            //else full.remove(dstKey);
            //e.load(full);
            //? }
            e.setUUID(savedUuid);
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
        e.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        boolean ok = Mc12111RuntimeOps.removeMcTagPath(full, path);
        if (ok) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
            e.load(in);
            e.setUUID(savedUuid);
        }
        //? } else {
        //CompoundTag full = e.saveWithoutId(new CompoundTag());
        //boolean ok = Mc12111RuntimeOps.removeMcTagPath(full, path);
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
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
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
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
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
                STORAGE_OP_VALUES[opOrd], val, insertIdx);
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
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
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
        if (!isPosLoaded(level, pos)) return;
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
        if (!isPosLoaded(level, pos)) return;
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
            BlockPos pos = BlockPos.containing(bx, by, bz);
            if (!isPosLoaded(execLevel, pos)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            BlockEntity be = execLevel.getBlockEntity(pos);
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
