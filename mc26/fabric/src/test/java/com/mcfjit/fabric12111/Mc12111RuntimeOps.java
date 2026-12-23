package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Thin compatibility facade over the 7 domain-partitioned MC 26.x runtime bridge classes
 * registered in {@link ServerJitManager#DOMAIN_CLASSES} (ADR-4):
 * <ul>
 *   <li>{@link ScoreRuntimeOps} ({@code BridgeDomain.SCORE})</li>
 *   <li>{@link SelectorRuntimeOps} ({@code BridgeDomain.SELECTOR})</li>
 *   <li>{@link EntityRuntimeOps} ({@code BridgeDomain.ENTITY})</li>
 *   <li>{@link BlockRuntimeOps} ({@code BridgeDomain.BLOCK})</li>
 *   <li>{@link NbtRuntimeOps} ({@code BridgeDomain.NBT})</li>
 *   <li>{@link CommandDispatchRuntimeOps} ({@code BridgeDomain.COMMAND})</li>
 *   <li>{@link PredicateRuntimeBridge} ({@code BridgeDomain.PREDICATE})</li>
 * </ul>
 */
public final class Mc12111RuntimeOps {

    private Mc12111RuntimeOps() {}

    /**
     * Clears ONLY the headless fallback caches and thread-local scratch state (ADR-7, Lead F).
     * Never wipes live server-scoped {@link ServerRuntimeCaches} belonging to coexisting servers!
     */
    public static void clearCaches() {
        ServerRuntimeCaches.clearHeadlessCaches();
        PredicateRuntimeBridge.clearThreadLocals();
        BlockRuntimeOps.clearThreadLocals();
        EntityRuntimeOps.clearThreadLocals();
        NbtRuntimeOps.clearThreadLocals();
        SelectorRuntimeOps.clearThreadLocals();
    }

    // ---- Thin Facade Helpers Retained for Existing Integration/Regression Tests ----

    static boolean hasRetainedFastScoreCacheRefs() {
        return ServerRuntimeCaches.HEADLESS_FALLBACK.hasRetainedFastScoreCacheRefs();
    }

    public static long getFilteredEntityNbtReads() {
        return EntityNbtFilterBridge.getFilteredEntityNbtReads();
    }

    public static long getFilteredEntityNbtPredicates() {
        return EntityNbtFilterBridge.getFilteredEntityNbtPredicates();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return EntityNbtFilterBridge.getUnfilteredEntityNbtFallbacks();
    }

    static String extractTopLevelKey(CompiledPath path) {
        return NbtRuntimeOps.extractTopLevelKey(path);
    }

    static Set<String> extractTopLevelKeysForMatch(CompiledPath path) {
        return NbtRuntimeOps.extractTopLevelKeysForMatch(path);
    }

    static boolean isDirectLeafSafeRoot(String trimmedCmd) {
        return CommandDispatchRuntimeOps.isDirectLeafSafeRoot(trimmedCmd);
    }

    static SelectorRuntimeOps.CompiledSelector compileSelector(SelectorPlan plan) {
        return SelectorRuntimeOps.compileSelector(plan);
    }

    static boolean matchesFast(
            ServerLevel level, Entity e, double x, double y, double z, SelectorRuntimeOps.CompiledSelector cs
    ) {
        return SelectorRuntimeOps.matchesFast(level, e, x, y, z, cs);
    }

    static List<Entity> selectEntitiesTyped(
            ServerLevel level, Entity exec, double x, double y, double z, SelectorPlan plan, boolean snapshot
    ) {
        return SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, snapshot);
    }

    public static boolean hasAnyEntity(
            ServerLevel level, Entity exec, double x, double y, double z, Object selectorPlanObj
    ) {
        return SelectorRuntimeOps.hasAnyEntity(level, exec, x, y, z, selectorPlanObj);
    }

    public static int countEntities(
            ServerLevel level, Entity exec, double x, double y, double z, Object selectorPlanObj
    ) {
        return SelectorRuntimeOps.countEntities(level, exec, x, y, z, selectorPlanObj);
    }

    public static Entity selectSingleEntity(
            ServerLevel level, Entity exec, double x, double y, double z, Object selectorPlanObj
    ) {
        return SelectorRuntimeOps.selectSingleEntity(level, exec, x, y, z, selectorPlanObj);
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value) {
        return NbtRuntimeOps.modifyMcTagPath(root, path, op, value);
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx) {
        return NbtRuntimeOps.modifyMcTagPath(root, path, op, value, insertIdx);
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr, ServerLevel level, Entity exec, double x, double y, double z,
            Object[] macroArgs, List<String> paramNames
    ) {
        return NbtRuntimeOps.evalMcNbtExpr(expr, level, exec, x, y, z, macroArgs, paramNames);
    }

    static CompiledPath parseCompiledPathCached(String raw) {
        return NbtRuntimeOps.parseCompiledPathCached(raw);
    }

    public static void scoreOpComplex(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object dstSlotObj, int opKindOrd, Object rhsExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ScoreRuntimeOps.scoreOpComplex(state, level, exec, x, y, z, dstSlotObj, opKindOrd, rhsExprObj, macroArgs, paramNamesObj);
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        return ScoreRuntimeOps.isObjectiveWritable(level, objective);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        return ScoreRuntimeOps.setEntityScoreChecked(level, entity, objective, value);
    }

    public static void ensureEntityScorePresent(ServerLevel level, Entity entity, String objective) {
        ScoreRuntimeOps.ensureEntityScorePresent(level, entity, objective);
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        ScoreRuntimeOps.setEntityScore(level, entity, objective, value);
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        return ScoreRuntimeOps.hasEntityScore(level, entity, objective);
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        return ScoreRuntimeOps.getEntityScore(level, entity, objective);
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        return ScoreRuntimeOps.resetEntityScore(level, entity, objective);
    }

    public static boolean setNamedScoreChecked(ServerLevel level, String holder, String objective, int value) {
        return ScoreRuntimeOps.setNamedScoreChecked(level, holder, objective, value);
    }

    public static void ensureNamedScorePresent(ServerLevel level, String holder, String objective) {
        ScoreRuntimeOps.ensureNamedScorePresent(level, holder, objective);
    }

    public static void setNamedScore(ServerLevel level, String holder, String objective, int value) {
        ScoreRuntimeOps.setNamedScore(level, holder, objective, value);
    }

    public static boolean hasNamedScore(ServerLevel level, String holder, String objective) {
        return ScoreRuntimeOps.hasNamedScore(level, holder, objective);
    }

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        return ScoreRuntimeOps.getNamedScore(level, holder, objective);
    }

    public static void commitStoreSink(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object locObj, Object numTypeObj, double scale, int rawValue
    ) {
        NbtRuntimeOps.commitStoreSink(level, exec, x, y, z, locObj, numTypeObj, scale, rawValue);
    }

    static void applyEntityFieldWrite(Entity target, EntityFieldId field, Object val) {
        EntityRuntimeOps.applyEntityFieldWrite(target, field, val);
    }

    static void applyPostTeleportState(Entity target) {
        EntityRuntimeOps.applyPostTeleportState(target);
    }

    public static boolean checkBlock(
            JitExecState state, ServerLevel level, double x, double y, double z, Object blockMatcherObj
    ) {
        return BlockRuntimeOps.checkBlock(state, level, x, y, z, blockMatcherObj);
    }

    public static int checkBlockItems(
            ServerLevel level, double x, double y, double z, String slotName, String itemPredRaw
    ) {
        return BlockRuntimeOps.checkBlockItems(level, x, y, z, slotName, itemPredRaw);
    }

    public static void invokeAnnotatedCommand(
            JitExecState state, ServerLevel level, String rawCmd, boolean invalidatesBlockCache
    ) {
        CommandDispatchRuntimeOps.invokeAnnotatedCommand(state, level, rawCmd, invalidatesBlockCache);
    }

    public static void invokeMacroTemplateLine(
            JitExecState state, ServerLevel level, Object rawTemplateObj, Object lineParamNamesObj,
            Object[] macroArgs, Object fnParamNamesObj
    ) {
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(state, level, rawTemplateObj, lineParamNamesObj, macroArgs, fnParamNamesObj);
    }

    public static void runSynchronouslyInFreshContext(
            ServerLevel level, JitExecState state, Consumer<ExecutionContext<CommandSourceStack>> action
    ) {
        CommandDispatchRuntimeOps.runSynchronouslyInFreshContext(level, state, action);
    }
}
