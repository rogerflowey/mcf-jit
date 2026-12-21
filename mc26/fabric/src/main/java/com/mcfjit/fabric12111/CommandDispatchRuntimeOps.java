package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommandSourceStack;
import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.FunctionInstantiationException;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
//? } else {
//import com.mojang.brigadier.ParseResults;
//import net.minecraft.commands.Commands;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.CustomCommandExecutor;
import net.minecraft.commands.execution.EntryAction;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.execution.tasks.CallFunction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.TaskChainer;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Consumer;

/**
 * Domain-partitioned runtime bridge for {@link com.mcfjit.jit.abi.BridgeDomain#COMMAND} (ADR-2, ADR-3, ADR-4).
 * <p>
 * Owns:
 * <ul>
 *   <li>Shared {@link ExecutionContext} watermark draining with reusable zero-allocation callbacks</li>
 *   <li>{@code baseSource}-derived {@link CommandSourceStack} materialization preserving permissions,
 *       sender, silent flag, and display/text name</li>
 *   <li>Zero-reparse {@link #invokeVanillaAction} and parametric {@link #invokeTemplateAction}
 *       (with single-call Vanilla {@code StringTemplate} fallback on injection-guard trip)</li>
 *   <li>ADR-3 stack-depth trampoline {@link #invokeHeapQueueFallback}</li>
 *   <li>Structural macro {@link PolymorphicMacroCache} dispatch + bounded LRU fallback caches</li>
 * </ul>
 */
public final class CommandDispatchRuntimeOps {

    private static final TemplateCommandParser POLY_TEMPLATE_PARSER = new TemplateCommandParser();

    static final int LEAF_NONE = 0;
    static final int LEAF_SAFE = 1;
    static final int LEAF_WATERMARK = 2;

    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "experience", "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "place", "playsound", "random", "rotate",
            "say", "schedule", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "spectate", "stopwatch", "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "tick", "time", "title", "tm", "trigger", "w", "waypoint", "weather", "worldborder", "xp"
    );

    private static final Set<String> DIRECT_LEAF_FORBIDDEN_ROOTS = Set.of(
            "execute", "return", "function", "debug"
    );

    /**
     * Optional test hook mountable in {@link JitExecState#executionContext} for headless JUnit tests
     * exercising {@link #invokeHeapQueueFallback} without a full {@link ServerFunctionLibrary}.
     */
    @FunctionalInterface
    public interface HeapQueueHandler {
        void enqueue(
                JitExecState state,
                Object targetObj,
                ServerLevel level,
                Entity exec,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags,
                Object[] macroArgs
        );
    }

    private CommandDispatchRuntimeOps() {}
    // ---- Reusable Zero-Allocation Callbacks (ADR-2 & Battle C2) ----

    static final class ReusableStepCallback implements CommandResultCallback, JitExecState.ResettableCallback {
        boolean active;
        boolean called;
        boolean ok;
        int value;

        void resetForUse() {
            this.active = true;
            this.called = false;
            this.ok = false;
            this.value = 0;
        }

        void release() {
            this.active = false;
        }

        @Override
        public void resetForPool() {
            this.active = false;
            this.called = false;
            this.ok = false;
            this.value = 0;
        }

        @Override
        public void onResult(boolean success, int result) {
            this.called = true;
            this.ok = success;
            this.value = result;
        }
    }

    static final class ReusableReturnControl implements Frame.FrameControl, CommandResultCallback, JitExecState.ResettableCallback {
        boolean active;
        boolean didReturn;
        boolean retSuccess;
        int retValue;
        ExecutionContext<?> targetCtx;
        int discardDepth;
        private Frame cachedFrame;
        private int cachedFrameDepth = -1;

        Frame frameForDepth(int depth) {
            Frame f = this.cachedFrame;
            if (f != null && this.cachedFrameDepth == depth) {
                return f;
            }
            this.cachedFrameDepth = depth;
            f = new Frame(depth, this, this);
            this.cachedFrame = f;
            return f;
        }

        void resetForUse(ExecutionContext<?> ctx, int depth) {
            this.active = true;
            this.didReturn = false;
            this.retSuccess = false;
            this.retValue = 0;
            this.targetCtx = ctx;
            this.discardDepth = depth;
        }

        void release() {
            this.active = false;
            this.targetCtx = null;
        }

        @Override
        public void resetForPool() {
            this.active = false;
            this.didReturn = false;
            this.retSuccess = false;
            this.retValue = 0;
            this.targetCtx = null;
            this.discardDepth = 0;
        }

        @Override
        public void onResult(boolean success, int result) {
            this.retSuccess = success;
            this.retValue = result;
        }

        @Override
        public void discard() {
            this.didReturn = true;
            if (targetCtx != null) {
                targetCtx.discardAtDepthOrHigher(discardDepth);
            }
        }
    }

    private static ReusableStepCallback acquireStepCallback(JitExecState state) {
        if (state != null && state.reusableResultCallback instanceof ReusableStepCallback existing && !existing.active) {
            existing.resetForUse();
            return existing;
        }
        ReusableStepCallback fresh = new ReusableStepCallback();
        fresh.resetForUse();
        if (state != null && state.reusableResultCallback == null) {
            state.reusableResultCallback = fresh;
        }
        return fresh;
    }

    private static ReusableReturnControl acquireReturnControl(JitExecState state, ExecutionContext<?> ctx, int depth) {
        if (state != null && state.reusableFrameControl instanceof ReusableReturnControl existing && !existing.active) {
            existing.resetForUse(ctx, depth);
            return existing;
        }
        ReusableReturnControl fresh = new ReusableReturnControl();
        fresh.resetForUse(ctx, depth);
        if (state != null && state.reusableFrameControl == null) {
            state.reusableFrameControl = fresh;
        }
        return fresh;
    }

    // ---- Cached Command / Action Metadata ----

    static String firstCommandToken(String trimmedCmd) {
        if (trimmedCmd == null || trimmedCmd.isEmpty()) return "";
        int sp = trimmedCmd.indexOf(' ');
        return sp < 0 ? trimmedCmd : trimmedCmd.substring(0, sp);
    }

    static boolean isDirectLeafSafeRoot(String trimmedCmd) {
        return DIRECT_LEAF_SAFE_ROOTS.contains(firstCommandToken(trimmedCmd));
    }

    static String trimOptionalPrefix(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }

    static int classifyLeafMode(String trimmedCmd, @Nullable Command<?> cmd, boolean singleStage) {
        if (!singleStage || cmd == null || cmd instanceof CustomCommandExecutor<?>) {
            return LEAF_NONE;
        }
        String root = firstCommandToken(trimmedCmd);
        if (root.isEmpty() || DIRECT_LEAF_FORBIDDEN_ROOTS.contains(root)) {
            return LEAF_NONE;
        }
        return DIRECT_LEAF_SAFE_ROOTS.contains(root) ? LEAF_SAFE : LEAF_WATERMARK;
    }

    private static boolean isSingleBareMacroVar(String trimmed) {
        return trimmed.startsWith("$(") && trimmed.endsWith(")") && trimmed.indexOf(')') == trimmed.length() - 1;
    }

    private static final class CachedActionMeta {
        final String trimmedCmd;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;

        CachedActionMeta(String trimmedCmd, @Nullable ContextChain<CommandSourceStack> chain) {
            this.trimmedCmd = trimmedCmd;
            String root = firstCommandToken(trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            CommandContext<CommandSourceStack> top = (chain != null
                    && chain.getStage() == ContextChain.Stage.EXECUTE
                    && chain.nextStage() == null)
                    ? chain.getTopContext() : null;
            Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
            this.leafMode = classifyLeafMode(trimmedCmd, cmd, top != null);
            this.isDirectLeaf = this.leafMode == LEAF_SAFE;
            if (this.leafMode != LEAF_NONE) {
                this.directLeafCmd = cmd;
                this.directTopCtx = top;
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
            }
        }
    }

    /** Pre-linked compile-time metadata for plain {@link VanillaCommandPayload} (zero per-call trim/lookup!). */
    static final class LinkedVanillaAction {
        final String trimmedCmd;
        @Nullable final UnboundEntryAction<CommandSourceStack> origUnboundAction;
        @Nullable final ContextChain<CommandSourceStack> chain;
        final CachedActionMeta meta;

        @SuppressWarnings("unchecked")
        LinkedVanillaAction(VanillaCommandPayload payload) {
            this.trimmedCmd = trimOptionalPrefix(payload.rawCommand().trim());
            this.origUnboundAction = payload.originalUnboundAction() instanceof UnboundEntryAction<?> rawAction
                    ? (UnboundEntryAction<CommandSourceStack>) rawAction : null;
            this.chain = payload.contextChainOrTemplate() instanceof ContextChain<?> cc
                    ? (ContextChain<CommandSourceStack>) cc : null;
            this.meta = new CachedActionMeta(this.trimmedCmd, this.chain);
        }
    }

    private record BoundCache(
            List<String> fnParams,
            TemplateContextChain.BoundTemplate<Object> bound
    ) {}

    /**
     * Pre-linked compile-time carrier for parametric {@link VanillaCommandPayload} (Layer 3 + Battle C2):
     * caches the pre-resolved indexed {@link TemplateContextChain.BoundTemplate} once per function
     * parameter schema so every call binds directly from {@code macroArgs[slot]} with zero
     * {@code HashMap}, zero value-based caching, and direct-leaf (or watermark-guarded direct-leaf)
     * dispatch for single-stage leaf commands.
     */
    static final class LinkedTemplateAction {
        @Nullable final TemplateContextChain<Object> tc;
        final String trimmedTemplate;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
        final int leafMode;
        final boolean isDirectLeafSafe;
        final boolean mayMutateCss;
        volatile BoundCache boundCache;

        @SuppressWarnings("unchecked")
        LinkedTemplateAction(VanillaCommandPayload payload) {
            this(
                    payload.rawCommand(),
                    payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc
                            ? (TemplateContextChain<Object>) rawTc : null
            );
        }

        @SuppressWarnings("unchecked")
        LinkedTemplateAction(String rawTemplate, @Nullable TemplateContextChain<Object> tc) {
            this.tc = tc;
            this.trimmedTemplate = trimOptionalPrefix(rawTemplate.trim());
            this.parsedTemplate = tc != null ? tc.parsedTemplate() : StringTemplateParser.parse(rawTemplate);
            String root = firstCommandToken(this.trimmedTemplate);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            boolean singleStage = tc != null && tc.modifierStages().isEmpty();
            Command<?> leafCmd = singleStage ? tc.executableStage().command() : null;
            this.leafMode = classifyLeafMode(this.trimmedTemplate, leafCmd, singleStage);
            this.isDirectLeafSafe = this.leafMode == LEAF_SAFE;
            this.directLeafCmd = this.leafMode != LEAF_NONE ? (Command<CommandSourceStack>) leafCmd : null;
        }

        @Nullable
        TemplateContextChain.BoundTemplate<Object> boundFor(List<String> fnParams) {
            if (tc == null) return null;
            BoundCache c = this.boundCache;
            if (c != null && (c.fnParams == fnParams || c.fnParams.equals(fnParams))) {
                return c.bound;
            }
            TemplateContextChain.BoundTemplate<Object> fresh = tc.bindToParams(fnParams);
            this.boundCache = new BoundCache(fnParams, fresh);
            return fresh;
        }
    }

    private record StructSlotsCache(List<String> fnParams, int[] slots) {}

    /**
     * Epoch-scoped per-callsite Stage 1 macro holder isolating each line's {@link PolymorphicMacroCache}
     * (and cached structural parameter slot indices) or direct {@link LinkedTemplateAction} per call site
     * (Battle C3).
     */
    static final class MacroSlotSite {
        final long epoch;
        volatile boolean probed;
        @Nullable volatile PolymorphicMacroCache<Object> polyCache;
        @Nullable volatile StructSlotsCache structSlotsCache;
        @Nullable volatile LinkedTemplateAction directLta;

        MacroSlotSite(long epoch) {
            this.epoch = epoch;
        }

        int[] structSlotsFor(PolymorphicMacroCache<Object> poly, List<String> fnParams) {
            StructSlotsCache sc = this.structSlotsCache;
            if (sc != null && (sc.fnParams == fnParams || sc.fnParams.equals(fnParams))) {
                return sc.slots;
            }
            int[] resolved = poly.resolveStructuralParamSlots(fnParams);
            this.structSlotsCache = new StructSlotsCache(fnParams, resolved);
            return resolved;
        }
    }

    /** Pre-linked compile-time carrier for {@link MacroTemplateSlot} with isolated per-callsite Stage 1 state. */
    static final class LinkedMacroSlot {
        final MacroTemplateSlot slot;
        volatile MacroSlotSite site;

        LinkedMacroSlot(MacroTemplateSlot slot) {
            this.slot = slot;
        }

        MacroSlotSite siteForEpoch(long ep) {
            MacroSlotSite s = this.site;
            if (s != null && s.epoch == ep) {
                return s;
            }
            s = new MacroSlotSite(ep);
            this.site = s;
            return s;
        }
    }

    static Object linkConstPoolEntry(Object entry) {
        if (entry instanceof VanillaCommandPayload payload) {
            return payload.isTemplate() ? new LinkedTemplateAction(payload) : new LinkedVanillaAction(payload);
        }
        if (entry instanceof MacroTemplateSlot slot) {
            return new LinkedMacroSlot(slot);
        }
        return entry;
    }

    static final class CachedCommandEntry {
        final String trimmedCmd;
        final ContextChain<CommandSourceStack> chain;
        final CachedActionMeta meta;
        final @Nullable Object permKey;
        final @Nullable CachedCommandEntry nextPerm;

        CachedCommandEntry(String trimmedCmd, ContextChain<CommandSourceStack> chain) {
            this(trimmedCmd, chain, null, null);
        }

        CachedCommandEntry(
                String trimmedCmd,
                ContextChain<CommandSourceStack> chain,
                @Nullable Object permKey,
                @Nullable CachedCommandEntry nextPerm
        ) {
            this.trimmedCmd = trimmedCmd;
            this.chain = chain;
            this.meta = new CachedActionMeta(trimmedCmd, chain);
            this.permKey = permKey;
            this.nextPerm = nextPerm;
        }
    }

    // =========================================================================
    // 1. MACRO ARGUMENT EXTRACTION & UNBOXING
    // =========================================================================

    @SuppressWarnings("unchecked")
    public static Object[] extractMacroArgs(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        List<String> targetParams = desc.targetParamNames();
        Object[] out = new Object[targetParams.size()];

        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        CompoundTag storageCmp = null;
        if (desc.argStorageNs() != null) {
            CompoundTag root = level.getServer().getCommandStorage().get(caches.toMcId(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(level, root,
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                    callerArgs, callerParams);
            if (raw instanceof CompoundTag cmp) {
                storageCmp = cmp;
            }
        }
        CompoundTag entityCmp = null;
        if (desc.argEntityTarget() != null) {
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), level, exec, x, y, z, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved;
                if (ep.isEmpty()) {
                    Set<String> needed = null;
                    List<String> boundNames = desc.boundArgNames();
                    for (int i = 0; i < targetParams.size(); i++) {
                        String pname = targetParams.get(i);
                        if (!boundNames.contains(pname)) {
                            if (needed == null) needed = new HashSet<>(targetParams.size());
                            needed.add(pname);
                        }
                    }
                    saved = needed == null ? new CompoundTag() : EntityNbtFilterBridge.saveFilteredForRead(ent, needed);
                } else {
                    saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                }
                Tag raw = NbtRuntimeOps.readMcTagPath(level, saved, ep, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) {
                    entityCmp = cmp;
                }
            }
        }
        CompoundTag blockCmp = null;
        if (desc.argBlockPos() != null) {
            blockCmp = readBlockCompoundArg(level, x, y, z, desc.argBlockPos(), desc.argBlockPath(), callerArgs, callerParams);
        }

        List<String> boundNames = desc.boundArgNames();

        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            int bIdx = boundNames.indexOf(name);
            if (boundArgVals != null && bIdx >= 0 && bIdx < boundArgVals.length) {
                out[i] = boundArgVals[bIdx];
            } else if (storageCmp != null) {
                Tag t = storageCmp.get(name);
                out[i] = t == null ? null : NbtRuntimeOps.mcTagToJava(t);
            } else if (entityCmp != null) {
                Tag t = entityCmp.get(name);
                out[i] = t == null ? null : NbtRuntimeOps.mcTagToJava(t);
            } else if (blockCmp != null) {
                Tag t = blockCmp.get(name);
                out[i] = t == null ? null : NbtRuntimeOps.mcTagToJava(t);
            }
        }
        return out;
    }

    @Nullable
    private static CompoundTag readBlockCompoundArg(
            ServerLevel level, double x, double y, double z, CoordExpr posExpr, @Nullable CompiledPath path,
            Object[] callerArgs, List<String> callerParams
    ) {
        double bx = posExpr.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + posExpr.x().value() : posExpr.x().value();
        double by = posExpr.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + posExpr.y().value() : posExpr.y().value();
        double bz = posExpr.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + posExpr.z().value() : posExpr.z().value();
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return null;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return null;
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        Tag raw = (path == null || path.isEmpty()) ? full : NbtRuntimeOps.readMcTagPath(level, full, path, callerArgs, callerParams);
        return raw instanceof CompoundTag cmp ? cmp : null;
    }

    public static int macroArgAsInt(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0;
        Object v = args[idx];
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return nt.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return nt.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NumericTag nt) return nt.floatValue();
        if (v instanceof NbtValue nv) return (float) nv.asDouble();
        return Float.parseFloat(String.valueOf(v));
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        return NbtRuntimeOps.stringifyMacroArg(args[idx]);
    }

    // =========================================================================
    // 2. ADR-2 PRE-PARSED VANILLA ACTION & PARAMETRIC TEMPLATE ACTION
    // =========================================================================

    /**
     * ADR-2 zero-reparse execution hook for pre-parsed Vanilla {@link UnboundEntryAction} /
     * {@link ContextChain} embedded in {@link VanillaCommandPayload}.
     */
    @SuppressWarnings("unchecked")
    public static void invokeVanillaAction(
            JitExecState state,
            ServerLevel level,
            Object actionObj,
            boolean invalidatesBlockCache
    ) {
        try {
            if (actionObj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            ServerLevel execLevel = resolveMaterializedLevel(state, level);
            if (actionObj instanceof LinkedVanillaAction la) {
                executeLinkedVanillaAction(state, execLevel, la);
                return;
            }
            if (actionObj instanceof VanillaCommandPayload payload) {
                ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
                LinkedVanillaAction la = caches.actionMetaCache.get(payload);
                if (la == null) {
                    la = new LinkedVanillaAction(payload);
                    caches.actionMetaCache.put(payload, la);
                }
                executeLinkedVanillaAction(state, execLevel, la);
                return;
            }
            if (actionObj instanceof UnboundEntryAction<?> rawAction) {
                executeUnboundActionOnSharedContext(state, execLevel, (UnboundEntryAction<CommandSourceStack>) rawAction);
                return;
            }
            if (actionObj instanceof ContextChain<?> rawChain) {
                ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) rawChain;
                String input = chain.getTopContext() != null ? chain.getTopContext().getInput() : "";
                executeInstantiatedChain(state, execLevel, trimOptionalPrefix(input.trim()), chain);
                return;
            }
            if (actionObj instanceof CommandCacheSlot slot) {
                executeCachedCommandSlot(state, execLevel, slot);
                return;
            }
            if (actionObj instanceof String raw) {
                executeCachedCommand(state, execLevel, raw, false);
                return;
            }
            state.lastSuccess = false;
            state.lastResult = 0;
        } finally {
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    private static void executeLinkedVanillaAction(
            JitExecState state, ServerLevel execLevel, LinkedVanillaAction la
    ) {
        if (la.meta.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, la.meta.directLeafCmd, la.meta.directTopCtx, la.meta.mayMutateCss, null);
            return;
        }
        if (la.meta.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, la.meta.directLeafCmd, la.meta.directTopCtx,
                    la.trimmedCmd, la.chain, la.origUnboundAction, null);
            return;
        }
        if (la.origUnboundAction != null) {
            executeUnboundActionOnSharedContext(state, execLevel, la.origUnboundAction);
            return;
        }
        if (la.chain != null) {
            executeChainOnSharedContext(state, execLevel, la.trimmedCmd, la.chain);
            return;
        }
        executeCachedCommand(state, execLevel, la.trimmedCmd, false);
    }

    private static boolean hasGamemasterPerm(CommandSourceStack css) {
        var perms = css.permissions();
        return perms != null && perms.hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    private static int approximatePermLevel(CommandSourceStack css) {
        PermissionSet perms = css.permissions();
        if (perms == null || perms == PermissionSet.NO_PERMISSIONS) return -1;
        if (perms == PermissionSet.ALL_PERMISSIONS || perms.hasPermission(Permissions.COMMANDS_OWNER)) return 4;
        if (perms.hasPermission(Permissions.COMMANDS_ADMIN)) return 3;
        if (perms.hasPermission(Permissions.COMMANDS_GAMEMASTER)) return 2;
        if (perms.hasPermission(Permissions.COMMANDS_MODERATOR)) return 1;
        return 0;
    }

    /**
     * Builds the Vanilla function compilation source matching {@code server.properties}'s
     * {@code function-permission-level} ({@link MinecraftServer#getFunctionCompilationPermissions()})
     * rather than hardcoded level-2 {@code getGameLoopSender()}.
     */
    @Nullable
    static CommandSourceStack createFunctionCompileSource(@Nullable MinecraftServer server) {
        if (server == null) return null;
        try {
            var fns = server.getFunctions();
            CommandSourceStack base = fns != null ? fns.getGameLoopSender() : null;
            PermissionSet fnPerms = null;
            try {
                fnPerms = server.getFunctionCompilationPermissions();
            } catch (RuntimeException ignored) {
            }
            if (base != null) {
                return fnPerms != null ? base.withPermission(fnPerms) : base;
            }
            return null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Resolves the effective permission source for parsing/authorizing commands executed by a JIT frame:
     * honors {@code function-permission-level} (0/1 restricts even op/gameloop callers; 3/4 permits
     * admin/owner commands in functions) and never escalates a restricted caller below gamemaster level.
     */
    @Nullable
    static CommandSourceStack resolveEffectiveCommandParseSource(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server,
            @Nullable CommandSourceStack fallbackBase
    ) {
        CommandSourceStack fnComp = createFunctionCompileSource(server);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b)
                ? b : fallbackBase;
        if (base == null) return fnComp;
        if (fnComp == null) return base;
        int baseLvl = approximatePermLevel(base);
        if (baseLvl >= 2) {
            return fnComp;
        }
        int fnLvl = approximatePermLevel(fnComp);
        return fnLvl < baseLvl ? fnComp : base;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean canUseAllNodes(
            @Nullable ServerJitManager mgr,
            @Nullable ServerLevel execLevel,
            @Nullable CommandContext<CommandSourceStack> topCtx,
            @Nullable CommandSourceStack permSrc
    ) {
        if (topCtx == null || permSrc == null) {
            return true;
        }
        List<ParsedCommandNode<CommandSourceStack>> nodes = topCtx.getNodes();
        if (nodes.isEmpty()) {
            return true;
        }
        //? if >=26.4 {
        Object parseSrc = toParseSource(mgr, execLevel, permSrc);
        for (int i = 0, n = nodes.size(); i < n; i++) {
            com.mojang.brigadier.tree.CommandNode rawNode = nodes.get(i).getNode();
            try {
                if (!rawNode.canUse(parseSrc != null ? parseSrc : permSrc)) {
                    return false;
                }
            } catch (ClassCastException cce) {
                if (!rawNode.canUse(permSrc)) {
                    return false;
                }
            }
        }
        //? } else {
        //for (int i = 0, n = nodes.size(); i < n; i++) {
        //    if (!nodes.get(i).getNode().canUse(permSrc)) {
        //        return false;
        //    }
        //}
        //? }
        return true;
    }

    /**
     * Layer-3 parameterized Brigadier {@link TemplateContextChain} execution hook:
     * <ul>
     *   <li>Zero value-based caching: handles arbitrary argument cardinality with 0% cache thrashing.</li>
     *   <li>Pre-resolves each {@link com.mcfjit.frontend.template.ArgBinder}'s macro parameter slot
     *       index once into {@link TemplateContextChain.BoundTemplate} (zero {@code HashMap}).</li>
     *   <li>For single-stage direct-leaf commands, calls {@code leafCmd.run(execCtx)} directly
     *       (zero {@code ContextChain} allocation).</li>
     *   <li>Falls back cleanly to single-call uncached Vanilla {@code StringTemplate} execution
     *       whenever an injection/range/permission guard trips.</li>
     * </ul>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void invokeTemplateAction(
            JitExecState state,
            ServerLevel level,
            Object templateObj,
            boolean invalidatesBlockCache,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        try {
            if (templateObj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            ServerLevel execLevel = resolveMaterializedLevel(state, level);
            List<String> fnParams = fnParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();

            PolymorphicMacroCache<?> rawPoly = templateObj instanceof PolymorphicMacroCache<?> p ? p
                    : (templateObj instanceof VanillaCommandPayload vp
                            && vp.contextChainOrTemplate() instanceof PolymorphicMacroCache<?> p ? p : null);
            if (rawPoly != null) {
                PolymorphicMacroCache<Object> poly = (PolymorphicMacroCache<Object>) rawPoly;
                if (executePolymorphicMacroIndexed(state, execLevel, poly, macroArgs, fnParams)) {
                    return;
                }
                executeStringTemplateFallback(state, execLevel,
                        StringTemplateParser.parse(poly.rawTemplate()), macroArgs, fnParams);
                return;
            }

            LinkedTemplateAction lta = resolveLinkedTemplateAction(state, execLevel, templateObj);
            if (lta == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            executeLinkedTemplateAction(state, execLevel, lta, macroArgs, fnParams);
        } finally {
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static LinkedTemplateAction resolveLinkedTemplateAction(
            JitExecState state, ServerLevel execLevel, Object templateObj
    ) {
        if (templateObj instanceof LinkedTemplateAction lta) {
            return lta;
        }
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        LinkedTemplateAction cached = caches.templateActionCache.get(templateObj);
        if (cached != null) {
            return cached;
        }
        TemplateContextChain<Object> tc = null;
        String rawTemplate = null;
        if (templateObj instanceof VanillaCommandPayload payload) {
            rawTemplate = payload.rawCommand();
            if (payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc) {
                tc = (TemplateContextChain<Object>) rawTc;
            }
        } else if (templateObj instanceof TemplateContextChain<?> rawTc) {
            tc = (TemplateContextChain<Object>) rawTc;
            rawTemplate = tc.rawTemplate();
        } else if (templateObj instanceof String s) {
            rawTemplate = s;
        }
        if (rawTemplate == null) return null;
        LinkedTemplateAction fresh = new LinkedTemplateAction(rawTemplate, tc);
        caches.templateActionCache.put(templateObj, fresh);
        return fresh;
    }

    private static void executeLinkedTemplateAction(
            JitExecState state,
            ServerLevel execLevel,
            LinkedTemplateAction lta,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (lta.tc != null) {
            TemplateContextChain.BoundTemplate<Object> bound = lta.boundFor(fnParams);
            if (executeBoundTemplateFastOnly(state, execLevel, lta, bound, macroArgs)) {
                return;
            }
            String expanded = bound.expandFallbackIndexed(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            return;
        }
        executeStringTemplateFallback(state, execLevel, lta.parsedTemplate, macroArgs, fnParams);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean executeBoundTemplateFastOnly(
            JitExecState state,
            ServerLevel execLevel,
            LinkedTemplateAction lta,
            TemplateContextChain.BoundTemplate<Object> bound,
            Object[] macroArgs
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);

        if (lta.leafMode == LEAF_SAFE) {
            if (!state.strictQuota && state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
            Object parseSource = toParseSource(mgr, execLevel, css);
            if (parseSource == null) {
                return false;
            }
            CommandContext<CommandSourceStack> rawLeafCtx = (CommandContext<CommandSourceStack>) (CommandContext<?>)
                    bound.instantiateLeafContext(parseSource, macroArgs, unpacker);
            if (rawLeafCtx == null) {
                return false;
            }
            if (!state.strictQuota) {
                state.remainingQuota--;
            }
            CommandContext<CommandSourceStack> execCtx = (parseSource == css) ? rawLeafCtx : rawLeafCtx.copyFor(css);
            try {
                int result = lta.directLeafCmd.run(execCtx);
                state.lastSuccess = true;
                state.lastResult = result;
            } catch (CommandSyntaxException ex) {
                if (!css.isSilent()) {
                    css.sendFailure(ComponentUtils.fromMessage(ex.getRawMessage()));
                }
                state.lastSuccess = false;
                state.lastResult = 0;
            } finally {
                if (lta.mayMutateCss) {
                    state.invalidateCssCache();
                }
            }
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return true;
        }

        if (lta.leafMode == LEAF_WATERMARK && !isTracerActive(state) && hasExecutionContextAvailable(state)) {
            if (!state.strictQuota && state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
            Object parseSource = toParseSource(mgr, execLevel, css);
            if (parseSource == null) {
                return false;
            }
            CommandContext<CommandSourceStack> rawLeafCtx = (CommandContext<CommandSourceStack>) (CommandContext<?>)
                    bound.instantiateLeafContext(parseSource, macroArgs, unpacker);
            if (rawLeafCtx == null) {
                return false;
            }
            CommandContext<CommandSourceStack> execCtx = (parseSource == css) ? rawLeafCtx : rawLeafCtx.copyFor(css);
            executeWatermarkDirectLeaf(state, execLevel, lta.directLeafCmd, execCtx,
                    lta.trimmedTemplate, null, null, css);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return true;
        }

        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        // Single CSS materialization: derive css ONCE with stepCb and pass into both toParseSource & TopLevel!
        ReusableStepCallback stepCb = acquireStepCallback(state);
        try {
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = deriveSourceFromBase(
                    state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor,
                    stepCb);
            Object parseSource = toParseSource(mgr, execLevel, css);
            if (parseSource == null) {
                return false;
            }
            ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) (ContextChain<?>)
                    bound.instantiateIndexed(parseSource, macroArgs, unpacker);
            if (chain == null) {
                return false;
            }
            drainResolvedEntryAction(state, execLevel,
                    new BuildContexts.TopLevel<>(lta.trimmedTemplate, chain, css), stepCb);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return true;
        } finally {
            stepCb.release();
        }
    }

    private static boolean executePolymorphicMacroIndexed(
            JitExecState state,
            ServerLevel execLevel,
            PolymorphicMacroCache<Object> poly,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        return executePolymorphicMacroIndexed(state, execLevel, poly, poly.resolveStructuralParamSlots(fnParams), macroArgs, fnParams);
    }

    @SuppressWarnings("unchecked")
    private static boolean executePolymorphicMacroIndexed(
            JitExecState state,
            ServerLevel execLevel,
            PolymorphicMacroCache<Object> poly,
            int[] structSlots,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
        Entity exec = (Entity) state.matExecutor;
        CommandSourceStack probeCss = getOrMaterializeDirectCss(state, execLevel, exec);
        MinecraftServer srv = execLevel != null ? execLevel.getServer() : probeCss.getServer();
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, probeCss);
        Object parseSource = toParseSource(mgr, execLevel, permSrc != null ? permSrc : probeCss);
        if (parseSource == null) {
            return false;
        }
        TemplateContextChain<Object> tc =
                poly.lookupOrSpecializeChainIndexed(macroArgs, structSlots, parseSource, unpacker, null);
        if (tc == null) {
            return false;
        }
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        LinkedTemplateAction lta = caches.templateActionCache.get(tc);
        if (lta == null) {
            lta = new LinkedTemplateAction(tc.rawTemplate(), tc);
            caches.templateActionCache.put(tc, lta);
        }
        TemplateContextChain.BoundTemplate<Object> bound = lta.boundFor(fnParams);
        return executeBoundTemplateFastOnly(state, execLevel, lta, bound, macroArgs);
    }

    private static void executeStringTemplateFallback(
            JitExecState state,
            ServerLevel execLevel,
            StringTemplateParser.ParsedTemplate parsedTemplate,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        List<String> vars = parsedTemplate.variables();
        List<String> values = new ArrayList<>(vars.size());
        for (int i = 0; i < vars.size(); i++) {
            int slot = fnParams.indexOf(vars.get(i));
            if (macroArgs == null || slot < 0 || slot >= macroArgs.length || macroArgs[slot] == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            values.add(NbtRuntimeOps.stringifyMacroArg(macroArgs[slot]));
        }
        String expanded = parsedTemplate.substitute(values);
        executeUncachedCommand(state, execLevel, expanded);
    }

    private static void executeUncachedCommand(
            JitExecState state, ServerLevel execLevel, @Nullable String rawCmd
    ) {
        if (rawCmd == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        MinecraftServer server = execLevel != null ? execLevel.getServer()
                : (state != null && state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        if (server == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CommandSourceStack fallbackBase = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
        CommandSourceStack parseSrc = resolveEffectiveCommandParseSource(state, server, fallbackBase);
        ContextChain<CommandSourceStack> chain = parseSrc != null
                ? parseCommandChainForSource(server, parseSrc, cmd)
                : null;
        if (chain == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        executeInstantiatedChain(state, execLevel, cmd, chain);
    }

    private static void executeInstantiatedChain(
            JitExecState state,
            ServerLevel execLevel,
            String trimmedCmd,
            ContextChain<CommandSourceStack> chain
    ) {
        CommandContext<CommandSourceStack> top = (chain.getStage() == ContextChain.Stage.EXECUTE
                && chain.nextStage() == null)
                ? chain.getTopContext() : null;
        Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
        int leafMode = classifyLeafMode(trimmedCmd, cmd, top != null);
        if (leafMode == LEAF_SAFE) {
            String root = firstCommandToken(trimmedCmd);
            boolean mayMutateCss = "team".equals(root) || "data".equals(root);
            executeDirectLeaf(state, execLevel, cmd, top, mayMutateCss, null);
            return;
        }
        if (leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, cmd, top, trimmedCmd, chain, null, null);
            return;
        }
        executeChainOnSharedContext(state, execLevel, trimmedCmd, chain);
    }

    // =========================================================================
    // 3. ADR-3 SAFE STACK-DEPTH TRAMPOLINE (HEAP QUEUE FALLBACK)
    // =========================================================================

    /**
     * ADR-3 stack-depth trampoline invoked by compiled bytecode whenever
     * {@code state.callDepth >= state.safeStackDepth}.
     * <p>
     * Instantiates the callee (direct function, parameterized macro, or {@code #tag}) and
     * queues {@link CallFunction} onto the shared heap-backed {@link ExecutionContext} queue,
     * draining strictly to the entry watermark so deep recursion executes iteratively on the
     * heap without ever throwing {@link StackOverflowError}.
     */
    public static void invokeHeapQueueFallback(
            JitExecState state,
            Object targetObj,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        if (state == null || state.remainingQuota <= 0 || targetObj == null) {
            return;
        }
        // Optional test/custom heap-queue handler mounted in state.executionContext
        if (state.executionContext instanceof HeapQueueHandler customHandler) {
            customHandler.enqueue(state, targetObj, level, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs);
            return;
        }
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        ServerLevel execLevel = level;

        if (targetObj instanceof Callee.Tag tagCallee) {
            List<ResourceId> targets = mgr.resolveTagTargetIdsPublic(tagCallee.tagId());
            boolean anyRet = false;
            boolean anySucc = false;
            int sumVal = 0;
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                queueSingleFunctionOnHeap(mgr, targets.get(i), null, state, execLevel, exec,
                        x, y, z, yaw, pitch, ctxFlags);
                if (state.hasReturned) {
                    anyRet = true;
                    anySucc |= state.returnSuccess;
                    sumVal += state.returnValue;
                }
            }
            state.hasReturned = anyRet;
            state.returnSuccess = anyRet && anySucc;
            state.returnValue = anyRet ? sumVal : 0;
            return;
        }

        ResourceId fnId;
        if (targetObj instanceof Callee.Direct d) {
            fnId = d.target();
        } else if (targetObj instanceof Callee.ParamMacro pm) {
            fnId = pm.target();
        } else if (targetObj instanceof ResourceId rid) {
            fnId = rid;
        } else {
            return;
        }

        CompoundTag macroTag = null;
        if (macroArgs != null) {
            List<String> paramNames = mgr.macroParamNamesFor(fnId);
            macroTag = new CompoundTag();
            for (int i = 0; i < paramNames.size() && i < macroArgs.length; i++) {
                if (macroArgs[i] != null) {
                    macroTag.put(paramNames.get(i), NbtRuntimeOps.javaToMcTag(macroArgs[i]));
                }
            }
        }
        queueSingleFunctionOnHeap(mgr, fnId, macroTag, state, execLevel, exec,
                x, y, z, yaw, pitch, ctxFlags);
    }

    static boolean queueSingleFunctionOnHeap(
            ServerJitManager mgr,
            ResourceId fnId,
            @Nullable CompoundTag macroArgs,
            JitExecState state,
            ServerLevel execLevel,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        ServerFunctionLibrary lib = mgr.library();
        if (lib == null) return true;
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(mgr.caches().toMcId(fnId));
        if (opt.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        CommandFunction<CommandSourceStack> fn = opt.get();
        if (!ServerJitManager.hasAllRequiredMacroParams(fn, macroArgs)) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return false;
        }

        try {
            InstantiatedFunction<CommandSourceStack> inst;
            if (fn instanceof InstantiatedFunction<?> ready) {
                @SuppressWarnings("unchecked")
                InstantiatedFunction<CommandSourceStack> castReady = (InstantiatedFunction<CommandSourceStack>) ready;
                inst = castReady;
            } else {
                //? if >=26.4 {
                inst = fn.instantiate(macroArgs);
                //? } else {
                //MinecraftServer srv = mgr.server();
                //if (srv == null || srv.getCommands() == null) return true;
                //inst = fn.instantiate(macroArgs, srv.getCommands().getDispatcher());
                //? }
            }
            executeFunctionOnSharedContext(state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, inst);
            return true;
        } catch (FunctionInstantiationException e) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return false;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            ServerJitManager.LOGGER.warn("Heap-queue function execution failed for {}: {}", fnId, t.toString());
            return true;
        } finally {
            state.invalidateBlockCache();
            state.invalidateCssCache();
        }
    }

    // =========================================================================
    // 4. VISUAL/AUDIO, ANNOTATED COMMANDS, OPAQUE FALLBACK, HYBRID MACRO LINE
    // =========================================================================

    public static void invokeVisualAudio(JitExecState state, ServerLevel level, int kindOrdinal, Object rawTextObj) {
        if (rawTextObj instanceof LinkedVanillaAction || rawTextObj instanceof VanillaCommandPayload) {
            invokeVanillaAction(state, level, rawTextObj, false);
        } else if (rawTextObj instanceof LinkedTemplateAction lta) {
            invokeTemplateAction(state, level, lta, false, null, List.of());
        } else if (rawTextObj instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) rawTextObj, false);
        }
    }

    public static void invokeAnnotatedCommand(
            JitExecState state,
            ServerLevel level,
            Object cmdSlotOrStr,
            boolean invalidatesBlockCache
    ) {
        if (cmdSlotOrStr instanceof LinkedVanillaAction || cmdSlotOrStr instanceof VanillaCommandPayload) {
            invokeVanillaAction(state, level, cmdSlotOrStr, invalidatesBlockCache);
            return;
        }
        if (cmdSlotOrStr instanceof LinkedTemplateAction lta) {
            invokeTemplateAction(state, level, lta, invalidatesBlockCache, null, List.of());
            return;
        }
        if (cmdSlotOrStr instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) cmdSlotOrStr, false);
        }
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    public static void invokeAnnotatedCommand(
            JitExecState state,
            ServerLevel level,
            String rawCmd,
            boolean invalidatesBlockCache
    ) {
        executeCachedCommand(state, level, rawCmd, false);
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    public static void invokeOpaque(JitExecState state, ServerLevel level, Object rawTextObj) {
        if (rawTextObj instanceof LinkedVanillaAction || rawTextObj instanceof VanillaCommandPayload) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            invokeVanillaAction(state, level, rawTextObj, true);
            return;
        }
        if (rawTextObj instanceof LinkedTemplateAction lta) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            invokeTemplateAction(state, level, lta, true, null, List.of());
            return;
        }
        if (rawTextObj instanceof CommandCacheSlot slot) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
            if (mgr != null) {
                mgr.recordOpaqueFallback();
            }
            executeCachedCommandSlot(state, level, slot);
            state.invalidateBlockCache();
            return;
        }
        String rawText = (String) rawTextObj;
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr != null) {
            mgr.recordOpaqueFallback();
        }
        executeCachedCommand(state, level, rawText, false);
        state.invalidateBlockCache();
    }

    public static boolean evalFunctionPredicate(
            JitExecState state,
            ServerLevel level,
            Object calleeObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return false;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;
        return mgr.evalFunctionPredicate(
                (Callee) calleeObj, state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor);
    }

    @SuppressWarnings("unchecked")
    public static void invokeDynamicMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(mgr.caches(), desc, execLevel, exec,
                state.matX, state.matY, state.matZ, boundArgVals, callerArgs, callerParams);
        if (argTag == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, argTag, null, null, false, true);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            mgr.runVanillaSubFunction(desc.target(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, argTag);
        }
        state.invalidateBlockCache();
    }

    @SuppressWarnings("unchecked")
    public static void invokeTagMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] boundArgVals,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(mgr.caches(), desc, execLevel, exec,
                state.matX, state.matY, state.matZ, boundArgVals, callerArgs, callerParams);
        if (argTag == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        mgr.invokeTagWithMacroArgs(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, argTag);
        state.invalidateBlockCache();
    }

    @Nullable
    private static CompoundTag buildMacroCallCompound(
            ServerRuntimeCaches caches,
            SemanticToCfgLowerer.MacroCallDesc desc,
            ServerLevel execLevel,
            Entity exec,
            double x, double y, double z,
            Object[] boundArgVals,
            Object[] callerArgs,
            List<String> callerParams
    ) {
        List<String> boundNames = desc.boundArgNames();
        boolean hasBoundVals = boundArgVals != null && !boundNames.isEmpty();

        // Fast path: storage-only source -> avoid deep-copying an entire huge storage CompoundTag!
        if (desc.argStorageNs() != null && desc.argEntityTarget() == null && desc.argBlockPos() == null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(caches.toMcId(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, root,
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                    callerArgs, callerParams);
            if (!(raw instanceof CompoundTag cmp)) {
                CompoundTag argTag = new CompoundTag();
                applyBoundMacroArgs(argTag, boundNames, boundArgVals);
                return argTag;
            }
            List<String> targetParams = desc.targetParamNames();
            if (!hasBoundVals) {
                if (targetParams != null && !targetParams.isEmpty()) {
                    return copySelectedKeys(cmp, targetParams);
                }
                return cmp;
            }
            CompoundTag argTag = (targetParams != null && !targetParams.isEmpty())
                    ? copySelectedKeys(cmp, targetParams) : cmp.copy();
            applyBoundMacroArgs(argTag, boundNames, boundArgVals);
            return argTag;
        }

        CompoundTag argTag = new CompoundTag();
        if (desc.argStorageNs() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(caches.toMcId(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, root,
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                    callerArgs, callerParams);
            if (raw instanceof CompoundTag cmp) {
                argTag.merge(cmp);
            }
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec, x, y, z, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) {
                    argTag.merge(cmp);
                }
            }
        }
        if (desc.argBlockPos() != null) {
            CoordExpr bp = desc.argBlockPos();
            double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
            double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
            double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
            BlockPos pos = BlockPos.containing(bx, by, bz);
            if (!BlockRuntimeOps.isPosLoaded(execLevel, pos)) {
                return null;
            }
            BlockEntity be = execLevel.getBlockEntity(pos);
            if (be != null) {
                CompoundTag btag = be.saveWithFullMetadata(execLevel.registryAccess());
                CompiledPath p = desc.argBlockPath() == null ? CompiledPath.ROOT : desc.argBlockPath();
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) {
                    argTag.merge(cmp);
                }
            }
        }
        applyBoundMacroArgs(argTag, boundNames, boundArgVals);
        return argTag;
    }

    private static void applyBoundMacroArgs(CompoundTag argTag, List<String> boundNames, @Nullable Object[] boundArgVals) {
        if (boundArgVals == null || boundNames == null) return;
        for (int i = 0; i < boundNames.size() && i < boundArgVals.length; i++) {
            Object v = boundArgVals[i];
            if (v != null) {
                argTag.put(boundNames.get(i), NbtRuntimeOps.javaToMcTag(v));
            }
        }
    }

    private static CompoundTag copySelectedKeys(CompoundTag src, List<String> keys) {
        CompoundTag subset = new CompoundTag();
        for (int i = 0, n = keys.size(); i < n; i++) {
            String k = keys.get(i);
            Tag v = src.get(k);
            if (v != null) {
                subset.put(k, v.copy());
            }
        }
        return subset;
    }

    /**
     * Layer-2 native IR indirect dynamic function dispatch ({@link Callee.DynamicTarget}):
     * assembles the target {@link ResourceId} in O(1) from pre-resolved parameter slots with a
     * strict {@code ResourceLocation} injection guard, dispatches directly through
     * {@link ServerJitManager} (unbounded O(1) lookup, no 32-entry cache cap!), and falls back
     * cleanly to single-call uncached Vanilla execution whenever the injection guard trips.
     */
    @SuppressWarnings("unchecked")
    public static void invokeDynamicFunctionCall(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.DynamicTargetCallDesc desc = (SemanticToCfgLowerer.DynamicTargetCallDesc) descObj;
        List<String> callerParams = callerParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ServerLevel execLevel = resolveMaterializedLevel(state, level);

        ResourceIdTemplate.ResolvedTarget rt = desc.targetTemplate().resolveStrictTarget(
                callerArgs, desc.targetParamSlots(), callerParams, NbtRuntimeOps::stringifyMacroArg);
        if (rt == null) {
            if (desc.rawFallbackTemplate() != null && !desc.rawFallbackTemplate().isEmpty()) {
                executeStringTemplateFallback(state, execLevel,
                        StringTemplateParser.parse(desc.rawFallbackTemplate()), callerArgs, callerParams);
                state.invalidateBlockCache();
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }

        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        if (mgr == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerRuntimeCaches caches = mgr.caches();
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = null;
        if (desc.hasMacroArgs()) {
            List<String> boundNames = desc.boundArgNames();
            List<Expr> boundExprs = desc.boundArgExprs();
            if (desc.argStorageNs() != null) {
                CompoundTag root = execLevel.getServer().getCommandStorage().get(caches.toMcId(desc.argStorageNs()));
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, root,
                        desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                        callerArgs, callerParams);
                if (!(raw instanceof CompoundTag cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                argTag = boundNames.isEmpty() ? cmp : cmp.copy();
            } else if (desc.argEntityTarget() != null) {
                Entity ent = SelectorRuntimeOps.resolveEntityRef(
                        desc.argEntityTarget(), execLevel, exec,
                        state.matX, state.matY, state.matZ, callerArgs, callerParams);
                if (ent == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep, callerArgs, callerParams);
                if (!(raw instanceof CompoundTag cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                argTag = boundNames.isEmpty() ? cmp : cmp.copy();
            } else if (desc.argBlockPos() != null) {
                CompoundTag blockCmp = readBlockCompoundArg(execLevel, state.matX, state.matY, state.matZ,
                        desc.argBlockPos(), desc.argBlockPath(), callerArgs, callerParams);
                if (blockCmp == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                argTag = boundNames.isEmpty() ? blockCmp : blockCmp.copy();
            }
            if (!boundNames.isEmpty()) {
                if (argTag == null) argTag = new CompoundTag();
                for (int i = 0; i < boundNames.size() && i < boundExprs.size(); i++) {
                    Object v = NbtRuntimeOps.evalExpr(boundExprs.get(i), execLevel, exec,
                            state.matX, state.matY, state.matZ, callerArgs, callerParams);
                    if (v != null) {
                        argTag.put(boundNames.get(i), NbtRuntimeOps.javaToMcTag(v));
                    }
                }
            }
        }

        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        if (rt.isTag()) {
            ResourceId targetId = caches.parsedResourceIds.computeIfAbsent(rt.resourceId(), ResourceId::parse);
            mgr.invokeTagWithMacroArgs(targetId, state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, argTag);
            mgr.recordMacroTemplateFastDispatch();
        } else {
            ExecOutcome outcome = mgr.tryInvokeDynamicFunction(rt.resourceId(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, argTag);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                ResourceId targetId = caches.parsedResourceIds.computeIfAbsent(rt.resourceId(), ResourceId::parse);
                mgr.runVanillaSubFunction(targetId, state, execLevel, exec,
                        state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                        state.matAnchor, argTag);
            } else {
                mgr.recordMacroTemplateFastDispatch();
            }
        }
        state.invalidateBlockCache();
    }

    // ---- Structural Polymorphic Macro & Legacy Macro Line Dispatch (Layer 3) ----

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void invokeMacroTemplateLine(
            JitExecState state,
            ServerLevel level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        List<String> fnParams = fnParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        if (rawTemplateObj instanceof LinkedMacroSlot linked) {
            if (tryExecuteLinkedMacroSlot(state, execLevel, linked, macroArgs, fnParams)) {
                return;
            }
            String expanded = linked.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            state.invalidateBlockCache();
            return;
        }
        String rawTemplateStr = rawTemplateObj instanceof MacroTemplateSlot slot
                ? slot.rawTemplate()
                : (rawTemplateObj instanceof String s ? s : null);
        if (rawTemplateStr != null && tryExecutePolymorphicMacro(state, execLevel, rawTemplateStr, macroArgs, fnParams)) {
            return;
        }
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            state.invalidateBlockCache();
            return;
        }
        String expanded = String.valueOf(rawTemplateObj);
        List<String> lineParams = lineParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        for (int i = 0; i < lineParams.size(); i++) {
            String pname = lineParams.get(i);
            int idx = fnParams.indexOf(pname);
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                expanded = expanded.replace("$(" + pname + ")", NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]));
            }
        }
        executeUncachedCommand(state, execLevel, expanded);
        state.invalidateBlockCache();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean tryExecuteLinkedMacroSlot(
            JitExecState state,
            ServerLevel execLevel,
            LinkedMacroSlot linked,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (execLevel == null || execLevel.getServer() == null) {
            return false;
        }
        String trimmed = linked.slot.trimmedTemplate();
        if (!trimmed.contains("$(") || isSingleBareMacroVar(trimmed)) {
            return false;
        }
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MacroSlotSite site = linked.siteForEpoch(caches.reloadEpoch.get());
        if (!site.probed) {
            MinecraftServer server = execLevel.getServer();
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
            try {
                CommandDispatcher<Object> dispatcher =
                        (CommandDispatcher<Object>) (CommandDispatcher<?>) Mc26FunctionLifter.extractLiveDispatcher(server);
                Object compileSrc = Mc26FunctionLifter.createCompileSource(server);
                if (dispatcher != null && compileSrc != null) {
                    Optional<TemplateContextChain<Object>> directOpt =
                            POLY_TEMPLATE_PARSER.parse(dispatcher, trimmed, compileSrc, unpacker);
                    if (directOpt.isPresent()) {
                        site.directLta = new LinkedTemplateAction(trimmed, directOpt.get());
                    } else {
                        Optional<PolymorphicMacroCache<Object>> polyOpt = PolymorphicMacroCache.createAuto(
                                dispatcher, trimmed, compileSrc, unpacker, POLY_TEMPLATE_PARSER,
                                PolymorphicMacroCache.DEFAULT_MAX_ENTRIES);
                        if (polyOpt.isPresent()) {
                            site.polyCache = polyOpt.get();
                        }
                    }
                }
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
            }
            site.probed = true;
        }
        LinkedTemplateAction directLta = site.directLta;
        if (directLta != null && directLta.tc != null) {
            TemplateContextChain.BoundTemplate<Object> bound = directLta.boundFor(fnParams);
            if (executeBoundTemplateFastOnly(state, execLevel, directLta, bound, macroArgs)) {
                state.invalidateBlockCache();
                return true;
            }
            return false;
        }
        PolymorphicMacroCache<Object> poly = site.polyCache;
        if (poly != null) {
            int[] structSlots = site.structSlotsFor(poly, fnParams);
            if (executePolymorphicMacroIndexed(state, execLevel, poly, structSlots, macroArgs, fnParams)) {
                state.invalidateBlockCache();
                return true;
            }
            return false;
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean tryExecutePolymorphicMacro(
            JitExecState state,
            ServerLevel execLevel,
            String rawTemplate,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (execLevel == null || execLevel.getServer() == null || rawTemplate == null || !rawTemplate.contains("$(")) {
            return false;
        }
        String trimmed = trimOptionalPrefix(rawTemplate.trim());
        if (isSingleBareMacroVar(trimmed)) {
            return false;
        }
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        PolymorphicMacroCache<?> poly = mgr != null ? mgr.lookupPolymorphicMacroCache(trimmed) : null;
        if (poly == null) {
            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
            MinecraftServer server = execLevel.getServer();
            Optional<PolymorphicMacroCache<?>> optPoly = caches.polyMacroCaches.get(trimmed);
            if (optPoly == null) {
                Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
                optPoly = caches.polyMacroCaches.computeIfAbsent(trimmed, tpl -> {
                    try {
                        CommandDispatcher<Object> dispatcher =
                                (CommandDispatcher<Object>) (CommandDispatcher<?>) Mc26FunctionLifter.extractLiveDispatcher(server);
                        Object compileSrc = Mc26FunctionLifter.createCompileSource(server);
                        if (dispatcher == null || compileSrc == null) {
                            return Optional.empty();
                        }
                        Optional<PolymorphicMacroCache<Object>> created = PolymorphicMacroCache.createAuto(
                                dispatcher, tpl, compileSrc, unpacker, POLY_TEMPLATE_PARSER,
                                PolymorphicMacroCache.DEFAULT_MAX_ENTRIES);
                        return created.map(c -> (PolymorphicMacroCache<?>) c);
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        return Optional.empty();
                    }
                });
            }
            if (optPoly == null || optPoly.isEmpty()) {
                // Pure value-param template (zero structural params): parse once as direct TemplateContextChain!
                LinkedTemplateAction directLta = caches.templateActionCache.get(trimmed);
                if (directLta == null) {
                    Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
                    directLta = caches.templateActionCache.computeIfAbsent(trimmed, tpl -> {
                        try {
                            CommandDispatcher<Object> dispatcher =
                                    (CommandDispatcher<Object>) (CommandDispatcher<?>) Mc26FunctionLifter.extractLiveDispatcher(server);
                            Object compileSrc = Mc26FunctionLifter.createCompileSource(server);
                            if (dispatcher == null || compileSrc == null) {
                                return new LinkedTemplateAction((String) tpl, null);
                            }
                            Optional<TemplateContextChain<Object>> parsed = POLY_TEMPLATE_PARSER.parse(
                                    dispatcher, (String) tpl, compileSrc, unpacker);
                            return new LinkedTemplateAction((String) tpl, parsed.orElse(null));
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Throwable ignored) {
                            return new LinkedTemplateAction((String) tpl, null);
                        }
                    });
                }
                if (directLta != null && directLta.tc != null) {
                    TemplateContextChain.BoundTemplate<Object> bound = directLta.boundFor(fnParams);
                    if (executeBoundTemplateFastOnly(state, execLevel, directLta, bound, macroArgs)) {
                        state.invalidateBlockCache();
                        return true;
                    }
                }
                return false;
            }
            poly = optPoly.get();
        }
        if (executePolymorphicMacroIndexed(state, execLevel, (PolymorphicMacroCache<Object>) poly, macroArgs, fnParams)) {
            state.invalidateBlockCache();
            return true;
        }
        return false;
    }

    // =========================================================================
    // 5. CACHED COMMAND PARSING, SHARED EXECUTION CONTEXT & WATERMARK DRAIN
    // =========================================================================

    static void executeCachedCommandSlot(JitExecState state, ServerLevel fallbackLevel, CommandCacheSlot slot) {
        String cmd = slot.trimmedCommand();
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        MinecraftServer server = execLevel != null ? execLevel.getServer()
                : (state != null && state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        CommandSourceStack fallbackBase = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
        CommandSourceStack parseSrc = resolveEffectiveCommandParseSource(state, server, fallbackBase);
        Object permKey = parseSrc != null ? Mc26ArgUnpacker.DEFAULT.permissionCacheKey(parseSrc) : null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        CachedCommandEntry entry = caches.cmdSlotCache.get(slot);
        if (entry == null || !Objects.equals(entry.permKey, permKey)) {
            entry = lookupOrParseCommand(state, server, cmd, false, fallbackBase);
            if (entry != null && caches.cmdSlotCache.get(slot) == null) {
                caches.cmdSlotCache.put(slot, entry);
            }
        }
        executeCachedEntry(state, execLevel, entry);
    }

    static void executeCachedCommand(JitExecState state, ServerLevel fallbackLevel, String rawCmd, boolean useMacroCache) {
        if (rawCmd == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        MinecraftServer server = execLevel != null ? execLevel.getServer()
                : (state != null && state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        CommandSourceStack fallbackBase = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
        CachedCommandEntry entry = lookupOrParseCommand(state, server, cmd, useMacroCache, fallbackBase);
        executeCachedEntry(state, execLevel, entry);
    }

    @Nullable
    private static CachedCommandEntry lookupOrParseCommand(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server,
            String cmd,
            boolean useMacroCache,
            @Nullable CommandSourceStack fallbackBase
    ) {
        if (server == null) return null;
        CommandSourceStack parseSrc = resolveEffectiveCommandParseSource(state, server, fallbackBase);
        if (parseSrc == null) return null;
        Object permKey = Mc26ArgUnpacker.DEFAULT.permissionCacheKey(parseSrc);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forServer(server);
        var map = useMacroCache ? caches.macroCommands : caches.opaqueCommands;
        CachedCommandEntry head = map.get(cmd);
        int depth = 0;
        for (CachedCommandEntry cur = head; cur != null; cur = cur.nextPerm) {
            if (Objects.equals(cur.permKey, permKey)) {
                return cur;
            }
            depth++;
        }
        ContextChain<CommandSourceStack> chain = parseCommandChainForSource(server, parseSrc, cmd);
        if (chain == null) return null;
        CachedCommandEntry entry = new CachedCommandEntry(cmd, chain, permKey, depth < 8 ? head : null);
        if (depth < 8) {
            map.put(cmd, entry);
        }
        return entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, @Nullable CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (entry.meta.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, entry.meta.directLeafCmd, entry.meta.directTopCtx,
                    entry.meta.mayMutateCss, null);
            return;
        }
        if (entry.meta.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, entry.meta.directLeafCmd, entry.meta.directTopCtx,
                    entry.trimmedCmd, entry.chain, null, null);
            return;
        }
        executeChainOnSharedContext(state, execLevel, entry.trimmedCmd, entry.chain);
    }

    private static void executeDirectLeaf(
            JitExecState state,
            ServerLevel execLevel,
            Command<CommandSourceStack> leafCmd,
            CommandContext<CommandSourceStack> topCtx,
            boolean mayMutateCss,
            @Nullable CommandSourceStack preMaterializedCss
    ) {
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }
        CommandSourceStack css = preMaterializedCss != null
                ? preMaterializedCss
                : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
        MinecraftServer srv = execLevel != null ? execLevel.getServer() : css.getServer();
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, css);
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        if (!canUseAllNodes(mgr, execLevel, topCtx, permSrc != null ? permSrc : css)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        try {
            CommandContext<CommandSourceStack> bound = topCtx.getSource() == css ? topCtx : topCtx.copyFor(css);
            int result = leafCmd.run(bound);
            state.lastSuccess = true;
            state.lastResult = result;
        } catch (CommandSyntaxException ex) {
            if (!css.isSilent()) {
                css.sendFailure(ComponentUtils.fromMessage(ex.getRawMessage()));
            }
            state.lastSuccess = false;
            state.lastResult = 0;
        } finally {
            if (mayMutateCss) {
                state.invalidateCssCache();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean isTracerActive(JitExecState state) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> mounted = tl != null ? tl.get() : null;
        if (mounted == null && state.executionContext instanceof ExecutionContext<?> existing) {
            mounted = (ExecutionContext<CommandSourceStack>) existing;
        }
        return mounted != null && mounted.tracer() != null;
    }

    /**
     * Watermark-guarded direct-leaf execution (Battle C2) for single-stage non-{@link CustomCommandExecutor}
     * leaf commands outside {@link #DIRECT_LEAF_SAFE_ROOTS} (e.g. {@code effect}, {@code damage},
     * {@code give}, {@code clear}, {@code item}, {@code loot}, {@code ride}, {@code enchant},
     * {@code summon}, {@code tp}, {@code kill}, {@code recipe}, {@code advancement}, and modded leaves).
     */
    @SuppressWarnings("unchecked")
    private static boolean hasExecutionContextAvailable(JitExecState state) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        if (tl == null) return false;
        return tl.get() != null || (state != null && state.executionContext instanceof ExecutionContext<?>);
    }

    @SuppressWarnings("unchecked")
    private static void executeWatermarkDirectLeaf(
            JitExecState state,
            ServerLevel execLevel,
            Command<CommandSourceStack> leafCmd,
            CommandContext<CommandSourceStack> topCtx,
            String trimmedCmd,
            @Nullable ContextChain<CommandSourceStack> chain,
            @Nullable UnboundEntryAction<CommandSourceStack> fallbackUnbound,
            @Nullable CommandSourceStack preMaterializedCss
    ) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> prevMounted = tl != null ? tl.get() : null;
        ExecutionContext<CommandSourceStack> mounted = prevMounted;
        boolean mountedHere = false;
        if (mounted == null && state.executionContext instanceof ExecutionContext<?> existing) {
            mounted = (ExecutionContext<CommandSourceStack>) existing;
            if (tl != null) {
                tl.set(mounted);
                mountedHere = true;
            }
        }
        // P1-30: NEVER execute watermark-class commands raw without a mounted ExecutionContext —
        // otherwise advancement reward functions run synchronously mid-loop and bypass quota!
        if (mounted == null || tl == null) {
            if (mountedHere && tl != null) {
                tl.set(prevMounted);
            }
            if (fallbackUnbound != null) {
                executeUnboundActionOnSharedContext(state, execLevel, fallbackUnbound);
            } else if (chain != null) {
                executeChainOnSharedContext(state, execLevel, trimmedCmd, chain);
            } else {
                executeChainOnSharedContext(state, execLevel, trimmedCmd, new ContextChain<>(List.of(), topCtx));
            }
            return;
        }
        if (mounted != null && mounted.tracer() != null) {
            if (mountedHere) {
                tl.set(prevMounted);
            }
            if (fallbackUnbound != null) {
                executeUnboundActionOnSharedContext(state, execLevel, fallbackUnbound);
            } else if (chain != null) {
                executeChainOnSharedContext(state, execLevel, trimmedCmd, chain);
            }
            return;
        }

        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                if (mountedHere) {
                    tl.set(prevMounted);
                }
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }

        CommandSourceStack css = preMaterializedCss != null
                ? preMaterializedCss
                : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
        MinecraftServer srv = execLevel != null ? execLevel.getServer() : css.getServer();
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, css);
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        if (!canUseAllNodes(mgr, execLevel, topCtx, permSrc != null ? permSrc : css)) {
            if (mountedHere) {
                tl.set(prevMounted);
            }
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        Deque<CommandQueueEntry<CommandSourceStack>> queue = null;
        List<CommandQueueEntry<CommandSourceStack>> newTop = null;
        int wm = 0;
        int savedDepth = 0;
        List<CommandQueueEntry<CommandSourceStack>> savedNewTop = null;
        if (mounted != null) {
            queue = ecGetCommandQueue(mounted);
            newTop = ecGetNewTopCommands(mounted);
            if (queue != null && newTop != null) {
                wm = queue.size();
                savedDepth = ecGetCurrentFrameDepth(mounted);
                if (!newTop.isEmpty()) {
                    savedNewTop = new ArrayList<>(newTop);
                    newTop.clear();
                }
                ecSetCommandQuota(mounted, Math.max(0, state.remainingQuota));
                ecSetCurrentFrameDepth(mounted, Math.max(1, savedDepth + 1));
            } else {
                mounted = null;
            }
        }

        try {
            CommandContext<CommandSourceStack> bound = topCtx.getSource() == css ? topCtx : topCtx.copyFor(css);
            int result = leafCmd.run(bound);
            state.lastSuccess = true;
            state.lastResult = result;
        } catch (CommandSyntaxException ex) {
            if (!css.isSilent()) {
                css.sendFailure(ComponentUtils.fromMessage(ex.getRawMessage()));
            }
            state.lastSuccess = false;
            state.lastResult = 0;
        } finally {
            try {
                if (mounted != null && queue != null && newTop != null) {
                    boolean drainedAny = false;
                    try {
                        if (!newTop.isEmpty() || queue.size() > wm) {
                            drainedAny = true;
                            ecPushNewCommands(mounted);
                            while (queue.size() > wm) {
                                if (ecGetCommandQuota(mounted) <= 0 || ecIsQueueOverflow(mounted)) {
                                    while (queue.size() > wm) {
                                        queue.pollFirst();
                                    }
                                    newTop.clear();
                                    break;
                                }
                                CommandQueueEntry<CommandSourceStack> next = queue.pollFirst();
                                if (next == null) break;
                                ecSetCurrentFrameDepth(mounted, next.frame().depth());
                                next.execute(mounted);
                                if (ecGetCommandQuota(mounted) <= 0 || ecIsQueueOverflow(mounted)) {
                                    while (queue.size() > wm) {
                                        queue.pollFirst();
                                    }
                                    newTop.clear();
                                    break;
                                }
                                ecPushNewCommands(mounted);
                            }
                        }
                    } finally {
                        ecSetCurrentFrameDepth(mounted, savedDepth);
                        if (savedNewTop != null) {
                            newTop.addAll(savedNewTop);
                        }
                        if (drainedAny) {
                            int afterQuota = ecGetCommandQuota(mounted);
                            if (afterQuota >= 0) {
                                state.remainingQuota = Math.min(state.remainingQuota, afterQuota);
                            } else {
                                state.remainingQuota = 0;
                            }
                            state.invalidateBlockCache();
                        }
                    }
                }
            } finally {
                if (mountedHere) {
                    tl.set(prevMounted);
                }
                state.invalidateCssCache();
            }
        }
    }

    private static void executeUnboundActionOnSharedContext(
            JitExecState state,
            ServerLevel execLevel,
            UnboundEntryAction<CommandSourceStack> unbound
    ) {
        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ReusableStepCallback stepCb = acquireStepCallback(state);
        try {
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = deriveSourceFromBase(
                    state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor,
                    stepCb);
            drainResolvedEntryAction(state, execLevel, unbound.bind(css), stepCb);
        } finally {
            stepCb.release();
        }
    }

    private static void executeChainOnSharedContext(
            JitExecState state,
            ServerLevel execLevel,
            String trimmedCmd,
            ContextChain<CommandSourceStack> chain
    ) {
        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ReusableStepCallback stepCb = acquireStepCallback(state);
        try {
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = deriveSourceFromBase(
                    state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor,
                    stepCb);
            drainResolvedEntryAction(state, execLevel, new BuildContexts.TopLevel<>(trimmedCmd, chain, css), stepCb);
        } finally {
            stepCb.release();
        }
    }

    private static void drainResolvedEntryAction(
            JitExecState state,
            ServerLevel execLevel,
            EntryAction<CommandSourceStack> entryAction,
            ReusableStepCallback stepCb
    ) {
        ExecutionContext<CommandSourceStack> shared = resolveOrCreateSharedContext(state, execLevel);
        if (shared != null) {
            drainEntryOnContext(shared, state, entryAction, stepCb, false);
        } else {
            int maxForks = state.forkLimit > 0 ? state.forkLimit
                    : (execLevel != null ? Math.max(1, execLevel.getGameRules().get(GameRules.MAX_COMMAND_FORKS)) : 65536);
            runWithTemporaryContext(state, maxForks, tmpCtx ->
                    drainEntryOnContext(tmpCtx, state, entryAction, stepCb, false));
        }
        state.invalidateCssCache();
        state.lastSuccess = stepCb.ok;
        state.lastResult = stepCb.value;
    }

    /**
     * Executes an instantiated Vanilla function on the shared {@link ExecutionContext} via
     * {@link CallFunction}, draining strictly to the entry watermark (used by ADR-3 heap-queue
     * trampoline and Tier-0 sub-function fallbacks).
     */
    static void executeFunctionOnSharedContext(
            JitExecState state,
            ServerLevel execLevel,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            InstantiatedFunction<CommandSourceStack> inst
    ) {
        if (state.remainingQuota <= 0) {
            return;
        }
        ReusableStepCallback fnCb = acquireStepCallback(state);
        try {
            // Match Vanilla FunctionCommand.queueFunctionsNoReturn: inner commands clear callbacks so
            // fnCb is ONLY invoked by explicit /return (including `/return fail` -> ok=false, value=0).
            CommandSourceStack css = deriveSourceFromBase(
                    state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, CommandResultCallback.EMPTY);
            EntryAction<CommandSourceStack> entryAction = new CallFunction<>(inst, fnCb, false).bind(css);

            ExecutionContext<CommandSourceStack> shared = resolveOrCreateSharedContext(state, execLevel);
            if (shared != null) {
                drainEntryOnContext(shared, state, entryAction, fnCb, true);
            } else {
                int maxForks = state.forkLimit > 0 ? state.forkLimit
                        : (execLevel != null ? Math.max(1, execLevel.getGameRules().get(GameRules.MAX_COMMAND_FORKS)) : 65536);
                runWithTemporaryContext(state, maxForks, tmpCtx ->
                        drainEntryOnContext(tmpCtx, state, entryAction, fnCb, true));
            }
            if (fnCb.called) {
                state.hasReturned = true;
                state.returnSuccess = fnCb.ok;
                state.returnValue = fnCb.value;
                state.lastSuccess = fnCb.ok;
                state.lastResult = fnCb.value;
            }
        } finally {
            fnCb.release();
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static ExecutionContext<CommandSourceStack> resolveOrCreateSharedContext(
            JitExecState state, @Nullable ServerLevel execLevel
    ) {
        if (state.executionContext instanceof ExecutionContext<?> existing) {
            return (ExecutionContext<CommandSourceStack>) existing;
        }
        ExecutionContext<CommandSourceStack> mounted = ServerJitManager.currentVanillaExecutionContext();
        if (mounted != null) {
            state.executionContext = mounted;
            return mounted;
        }
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        if (mgr != null && mgr.isActiveState(state)) {
            int maxSeq = Math.max(1, state.remainingQuota);
            int maxForks = state.forkLimit > 0 ? state.forkLimit
                    : (execLevel != null ? Math.max(1, execLevel.getGameRules().get(GameRules.MAX_COMMAND_FORKS)) : 65536);
            ExecutionContext<CommandSourceStack> lazy = new ExecutionContext<>(maxSeq, maxForks, Profiler.get());
            state.executionContext = lazy;
            // CRITICAL (P0-3): NEVER mount an idle owned ExecutionContext on CURRENT_EXECUTION_CONTEXT here!
            // drainEntryOnContext mounts and restores CURRENT_EXECUTION_CONTEXT strictly around active drain loops.
            return lazy;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static void drainAndCloseOwnedContext(
            ExecutionContext<?> ec,
            JitExecState state,
            @Nullable ExecutionContext<CommandSourceStack> restoreCtx
    ) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> cssEc = (ExecutionContext<CommandSourceStack>) ec;
        try {
            ecPushNewCommands(ec);
            Deque<CommandQueueEntry<CommandSourceStack>> queue = ecGetCommandQueue(cssEc);
            boolean hasResidual = (queue == null) || !queue.isEmpty();
            if (hasResidual && !ecIsQueueOverflow(ec)) {
                int quota = Math.max(0, state.remainingQuota);
                if (quota > 0) {
                    ecSetCommandQuota(ec, quota);
                    if (tl != null) tl.set(cssEc);
                    try {
                        ec.runCommandQueue();
                    } finally {
                        int afterQuota = ecGetCommandQuota(ec);
                        if (afterQuota >= 0) {
                            state.remainingQuota = Math.min(state.remainingQuota, afterQuota);
                        } else {
                            state.remainingQuota = 0;
                        }
                    }
                }
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
        } finally {
            try {
                ec.close();
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
            }
            if (tl != null) {
                tl.set(restoreCtx);
            }
        }
    }

    private static void runWithTemporaryContext(
            JitExecState state,
            int maxForks,
            Consumer<ExecutionContext<CommandSourceStack>> body
    ) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> saved = tl != null ? tl.get() : null;
        try (ExecutionContext<CommandSourceStack> fresh = new ExecutionContext<>(
                Math.max(1, state.strictQuota ? state.remainingQuota + 1 : state.remainingQuota),
                Math.max(1, maxForks), Profiler.get())) {
            if (tl != null) tl.set(fresh);
            body.accept(fresh);
        } finally {
            if (tl != null) tl.set(saved);
        }
    }

    /**
     * Queues {@code entryAction} onto {@code ctx} at {@code subFrameDepth = Math.max(1, currentFrameDepth + 1)}
     * and drains {@code ctx.commandQueue} strictly back down to its pre-call watermark, synchronizing
     * {@code state.remainingQuota} and capturing explicit {@code /return} via {@link ReusableReturnControl}.
     */
    static void drainEntryOnContext(
            ExecutionContext<CommandSourceStack> ctx,
            JitExecState state,
            EntryAction<CommandSourceStack> entryAction,
            ReusableStepCallback stepCb,
            boolean isFunctionCall
    ) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> prevTl = tl != null ? tl.get() : null;
        if (tl != null && prevTl != ctx) {
            tl.set(ctx);
        }

        Deque<CommandQueueEntry<CommandSourceStack>> queue = ecGetCommandQueue(ctx);
        List<CommandQueueEntry<CommandSourceStack>> newTop = ecGetNewTopCommands(ctx);
        int watermark = queue != null ? queue.size() : 0;
        int savedFrameDepth = ecGetCurrentFrameDepth(ctx);
        int subFrameDepth = Math.max(1, savedFrameDepth + 1);

        // Preserve any pending newTop entries belonging to an outer Vanilla frame (P1-2 parity)
        List<CommandQueueEntry<CommandSourceStack>> savedNewTop = null;
        if (newTop != null && !newTop.isEmpty()) {
            savedNewTop = new ArrayList<>(newTop);
            newTop.clear();
        }

        ReusableReturnControl retCtrl = acquireReturnControl(state, ctx, subFrameDepth);
        try {
            int initialQuota = (!isFunctionCall && state.strictQuota)
                    ? Math.max(1, state.remainingQuota + 1)
                    : Math.max(0, state.remainingQuota);
            ecSetCommandQuota(ctx, initialQuota);
            ecSetCurrentFrameDepth(ctx, subFrameDepth);
            Frame subFrame = retCtrl.frameForDepth(subFrameDepth);
            ctx.queueNext(new CommandQueueEntry<>(subFrame, entryAction));

            if (queue != null) {
                ecPushNewCommands(ctx);
                while (queue.size() > watermark) {
                    if (ecGetCommandQuota(ctx) <= 0 || ecIsQueueOverflow(ctx)) {
                        while (queue.size() > watermark) {
                            queue.pollFirst();
                        }
                        ecClearNewTopCommands(ctx);
                        break;
                    }
                    CommandQueueEntry<CommandSourceStack> next = queue.pollFirst();
                    if (next == null) break;
                    ecSetCurrentFrameDepth(ctx, next.frame().depth());
                    next.execute(ctx);
                    if (ecGetCommandQuota(ctx) <= 0 || ecIsQueueOverflow(ctx)) {
                        while (queue.size() > watermark) {
                            queue.pollFirst();
                        }
                        ecClearNewTopCommands(ctx);
                        break;
                    }
                    ecPushNewCommands(ctx);
                }
            } else {
                // Ultimate fallback if neither Mixin nor reflection can inspect commandQueue
                ctx.runCommandQueue();
            }

            if (retCtrl.didReturn) {
                state.hasReturned = true;
                state.returnSuccess = retCtrl.retSuccess;
                state.returnValue = retCtrl.retValue;
                if (isFunctionCall) {
                    stepCb.called = true;
                    stepCb.ok = retCtrl.retSuccess;
                    stepCb.value = retCtrl.retValue;
                }
            }
        } finally {
            ecSetCurrentFrameDepth(ctx, savedFrameDepth);
            if (savedNewTop != null && newTop != null) {
                newTop.addAll(savedNewTop);
            }
            int afterQuota = ecGetCommandQuota(ctx);
            if (afterQuota >= 0) {
                state.remainingQuota = Math.min(state.remainingQuota, afterQuota);
            } else {
                state.remainingQuota = 0;
            }
            retCtrl.release();
            if (tl != null && prevTl != ctx) {
                tl.set(prevTl);
            }
        }
    }

    /**
     * Compatibility helper retained for existing tests &amp; callers.
     */
    public static void runSynchronouslyInFreshContext(
            ServerLevel level,
            JitExecState state,
            Consumer<ExecutionContext<CommandSourceStack>> action
    ) {
        if (state != null && state.remainingQuota <= 0) {
            return;
        }
        int maxSeq = state != null ? state.remainingQuota
                : Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH));
        int maxForks = state != null ? Math.max(1, state.forkLimit > 0 ? state.forkLimit : state.remainingForks)
                : Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_FORKS));

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> saved = tl != null ? tl.get() : null;
        try (ExecutionContext<CommandSourceStack> fresh = new ExecutionContext<>(maxSeq, maxForks, Profiler.get())) {
            if (tl != null) tl.set(fresh);
            try {
                action.accept(fresh);
                fresh.runCommandQueue();
            } finally {
                if (state != null) {
                    int rem = ecGetCommandQuota(fresh);
                    if (rem >= 0) {
                        state.remainingQuota = Math.min(state.remainingQuota, rem);
                    }
                }
            }
        } finally {
            if (tl != null) tl.set(saved);
        }
    }

    // ---- ExecutionContext Accessor + Headless Test Reflection Fallback ----

    @SuppressWarnings("unchecked")
    @Nullable
    static ThreadLocal<ExecutionContext<CommandSourceStack>> getCurrentExecutionContextThreadLocal() {
        try {
            return AccessorCommands.mcfjit$getCurrentExecutionContext();
        } catch (AssertionError ignored) {
            if (COMMANDS_CURRENT_EXEC_CTX_FIELD != null) {
                try {
                    return (ThreadLocal<ExecutionContext<CommandSourceStack>>) COMMANDS_CURRENT_EXEC_CTX_FIELD.get(null);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) throw vme;
                }
            }
            return null;
        }
    }

    static void setCurrentVanillaExecutionContext(@Nullable ExecutionContext<CommandSourceStack> ctx) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        if (tl != null) {
            tl.set(ctx);
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static Deque<CommandQueueEntry<CommandSourceStack>> ecGetCommandQueue(ExecutionContext<CommandSourceStack> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return (Deque<CommandQueueEntry<CommandSourceStack>>) (Deque<?>) acc.mcfjit$getCommandQueue();
        }
        if (EC_COMMAND_QUEUE_FIELD != null) {
            try {
                return (Deque<CommandQueueEntry<CommandSourceStack>>) EC_COMMAND_QUEUE_FIELD.get(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    static int ecGetCommandQuota(ExecutionContext<?> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return acc.mcfjit$getCommandQuota();
        }
        if (EC_COMMAND_QUOTA_FIELD != null) {
            try {
                return EC_COMMAND_QUOTA_FIELD.getInt(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return -1;
    }

    static void ecSetCommandQuota(ExecutionContext<?> ctx, int quota) {
        if (ctx instanceof AccessorExecutionContext acc) {
            acc.mcfjit$setCommandQuota(quota);
            return;
        }
        if (EC_COMMAND_QUOTA_FIELD != null) {
            try {
                EC_COMMAND_QUOTA_FIELD.setInt(ctx, quota);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
    }

    private static int ecGetCurrentFrameDepth(ExecutionContext<?> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return acc.mcfjit$getCurrentFrameDepth();
        }
        if (EC_CURRENT_FRAME_DEPTH_FIELD != null) {
            try {
                return EC_CURRENT_FRAME_DEPTH_FIELD.getInt(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return 0;
    }

    private static void ecSetCurrentFrameDepth(ExecutionContext<?> ctx, int depth) {
        if (ctx instanceof AccessorExecutionContext acc) {
            acc.mcfjit$setCurrentFrameDepth(depth);
            return;
        }
        if (EC_CURRENT_FRAME_DEPTH_FIELD != null) {
            try {
                EC_CURRENT_FRAME_DEPTH_FIELD.setInt(ctx, depth);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
    }

    private static boolean ecIsQueueOverflow(ExecutionContext<?> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return acc.mcfjit$isQueueOverflow();
        }
        if (EC_QUEUE_OVERFLOW_FIELD != null) {
            try {
                return EC_QUEUE_OVERFLOW_FIELD.getBoolean(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return false;
    }

    private static void ecPushNewCommands(ExecutionContext<?> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            acc.mcfjit$pushNewCommands();
            return;
        }
        if (EC_PUSH_NEW_COMMANDS_METHOD != null) {
            try {
                EC_PUSH_NEW_COMMANDS_METHOD.invoke(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static List<CommandQueueEntry<CommandSourceStack>> ecGetNewTopCommands(ExecutionContext<CommandSourceStack> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return (List<CommandQueueEntry<CommandSourceStack>>) (List<?>) acc.mcfjit$getNewTopCommands();
        }
        if (EC_NEW_TOP_COMMANDS_FIELD != null) {
            try {
                Object val = EC_NEW_TOP_COMMANDS_FIELD.get(ctx);
                if (val instanceof List<?> list) {
                    return (List<CommandQueueEntry<CommandSourceStack>>) list;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    private static void ecClearNewTopCommands(ExecutionContext<?> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            List<?> list = acc.mcfjit$getNewTopCommands();
            if (list != null) list.clear();
            return;
        }
        if (EC_NEW_TOP_COMMANDS_FIELD != null) {
            try {
                if (EC_NEW_TOP_COMMANDS_FIELD.get(ctx) instanceof List<?> list) {
                    list.clear();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
    }

    private static Field declaredField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Method declaredMethod(Class<?> cls, String name) {
        try {
            Method m = cls.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static final Field EC_COMMAND_QUEUE_FIELD = declaredField(ExecutionContext.class, "commandQueue");
    private static final Field EC_NEW_TOP_COMMANDS_FIELD = declaredField(ExecutionContext.class, "newTopCommands");
    private static final Field EC_COMMAND_QUOTA_FIELD = declaredField(ExecutionContext.class, "commandQuota");
    private static final Field EC_CURRENT_FRAME_DEPTH_FIELD = declaredField(ExecutionContext.class, "currentFrameDepth");
    private static final Field EC_QUEUE_OVERFLOW_FIELD = declaredField(ExecutionContext.class, "queueOverflow");
    private static final Method EC_PUSH_NEW_COMMANDS_METHOD = declaredMethod(ExecutionContext.class, "pushNewCommands");
    private static final Field COMMANDS_CURRENT_EXEC_CTX_FIELD =
            declaredField(net.minecraft.commands.Commands.class, "CURRENT_EXECUTION_CONTEXT");

    // =========================================================================
    // 6. baseSource-PRESERVING CommandSourceStack MATERIALIZATION (ADR-2)
    // =========================================================================

    @Nullable
    static Object toParseSource(
            @Nullable ServerJitManager mgr,
            @Nullable ServerLevel execLevel,
            @Nullable CommandSourceStack css
    ) {
        //? if >=26.4 {
        if (css != null && css.getLevel() != null && css.getServer() != null
                && css.getServer().reloadableRegistries() != null) {
            if (mgr != null) {
                return mgr.cachedParseContext(css);
            }
            return ParseContext.of(css);
        }
        ServerLevel lvl = (css != null && css.getLevel() != null) ? css.getLevel() : execLevel;
        if (lvl != null || css != null) {
            var perms = (css != null && css.permissions() != null)
                    ? css.permissions() : LevelBasedPermissionSet.GAMEMASTER;
            RegistryAccess regAccess = (lvl != null && lvl.registryAccess() != null)
                    ? lvl.registryAccess() : RegistryAccess.EMPTY;
            FeatureFlagSet features = (lvl != null && lvl.enabledFeatures() != null)
                    ? lvl.enabledFeatures() : FeatureFlags.VANILLA_SET;
            return new ParseContext.Simple(perms, regAccess, features, ValidationWrapper.Provider.IMMEDIATE);
        }
        return null;
        //? } else {
        //return css;
        //? }
    }

    @Nullable
    private static ContextChain<CommandSourceStack> parseCommandChain(
            MinecraftServer server,
            String cmd,
            @Nullable CommandSourceStack fallbackBase
    ) {
        try {
            CommandSourceStack compSource = createFunctionCompileSource(server);
            if (compSource == null) compSource = fallbackBase;
            if (compSource == null) return null;
            return parseCommandChainForSource(server, compSource, cmd);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static ContextChain<CommandSourceStack> parseCommandChainForSource(
            MinecraftServer server,
            CommandSourceStack compSource,
            String cmd
    ) {
        try {
            //? if >=26.4 {
            ServerJitManager mgr = ServerJitManager.getIfPresent(server);
            Object cached = mgr != null ? mgr.cachedParseContext(compSource) : null;
            ParseContext pc = cached instanceof ParseContext c ? c : ParseContext.of(compSource);
            ParseBox.Result parsed = server.getCommands().parseBox().parse(cmd, pc);
            return parsed.unpack();
            //? } else {
            //CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
            //ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, compSource);
            //if (Commands.getParseException(parsed) != null) return null;
            //return ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElse(null);
            //? }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            return null;
        }
    }

    private static CommandSourceStack getOrMaterializeDirectCss(JitExecState state, ServerLevel execLevel, Entity exec) {
        Component curCustomName = exec != null ? exec.getCustomName() : null;
        if (state.cachedCss instanceof CommandSourceStack cached
                && state.cachedCssLevel == execLevel
                && state.cachedCssExec == exec
                && state.cachedCssX == state.matX
                && state.cachedCssY == state.matY
                && state.cachedCssZ == state.matZ
                && state.cachedCssYaw == state.matYaw
                && state.cachedCssPitch == state.matPitch
                && state.cachedCssAnchor == state.matAnchor
                && Objects.equals(state.cachedCssCustomName, curCustomName)) {
            return cached;
        }
        CommandSourceStack css = deriveSourceFromBase(
                state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor,
                CommandResultCallback.EMPTY);
        state.cachedCss = css;
        state.cachedCssLevel = execLevel;
        state.cachedCssExec = exec;
        state.cachedCssX = state.matX;
        state.cachedCssY = state.matY;
        state.cachedCssZ = state.matZ;
        state.cachedCssYaw = state.matYaw;
        state.cachedCssPitch = state.matPitch;
        state.cachedCssAnchor = state.matAnchor;
        state.cachedCssCustomName = curCustomName;
        return css;
    }

    /**
     * Derives a {@link CommandSourceStack} from {@code state.baseSource} when available,
     * preserving the original entry {@code CommandSource}, {@code permissions()}, {@code isSilent()},
     * sender name/display name, and signing context (ADR-2).
     * <p>
     * Guards against {@code withEntity(null)} NPE on MC 26.1.2 / 26.4.1 by keeping {@code base}
     * intact whenever both {@code exec == null} and {@code base.getEntity() == null}.
     */
    public static CommandSourceStack deriveSourceFromBase(
            @Nullable JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable CommandResultCallback callback
    ) {
        if (state == null || !(state.baseSource instanceof CommandSourceStack base)) {
            return materializeSource(level, exec, x, y, z, yaw, pitch, anchorFlags, callback);
        }
        ServerLevel actualLevel = level;
        EntityAnchorArgument.Anchor wantAnchor = (anchorFlags & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES
                : EntityAnchorArgument.Anchor.FEET;
        CommandResultCallback effectiveCb = callback != null ? callback : CommandResultCallback.EMPTY;

        if (exec == null && base.getEntity() != null) {
            // Synthetic edge case: base had an entity but target executor is null -> preserve perms & exact silent flag!
            //? if >=26.3 {
            CommandSourceStack fresh = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(x, y, z),
                    new Vec2(pitch, yaw),
                    actualLevel,
                    base.permissions(),
                    actualLevel != null ? actualLevel.getServer() : base.getServer(),
                    null
            );
            //? } else {
            //CommandSourceStack fresh = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(x, y, z),
            //        new Vec2(pitch, yaw),
            //        actualLevel,
            //        base.permissions(),
            //        "Server",
            //        Component.literal("Server"),
            //        actualLevel != null ? actualLevel.getServer() : base.getServer(),
            //        null
            //);
            //? }
            if (base.isSilent()) {
                fresh = fresh.withSuppressedOutput();
            }
            if (wantAnchor == EntityAnchorArgument.Anchor.EYES) {
                fresh = fresh.withAnchor(wantAnchor);
            }
            if (effectiveCb != CommandResultCallback.EMPTY) {
                fresh = fresh.withCallback(effectiveCb);
            }
            return fresh;
        }

        boolean diffLevel = actualLevel != null && base.getLevel() != actualLevel;
        boolean diffEntity = exec != null && base.getEntity() != exec;
        Vec3 basePos = base.getPosition();
        boolean diffPos = basePos == null || basePos.x != x || basePos.y != y || basePos.z != z;
        Vec2 baseRot = base.getRotation();
        boolean diffRot = baseRot == null || baseRot.x != pitch || baseRot.y != yaw;
        boolean diffAnchor = base.getAnchor() != wantAnchor;
        boolean diffCb = base.callback() != effectiveCb && !Objects.equals(base.callback(), effectiveCb);

        int diffs = (diffLevel ? 1 : 0) + (diffEntity ? 1 : 0) + (diffPos ? 1 : 0)
                + (diffRot ? 1 : 0) + (diffAnchor ? 1 : 0) + (diffCb ? 1 : 0);
        if (diffs == 0) {
            return base;
        }
        if (diffs == 1 && !diffLevel) {
            if (diffEntity) return base.withEntity(exec);
            if (diffPos) return base.withPosition(new Vec3(x, y, z));
            if (diffRot) return base.withRotation(new Vec2(pitch, yaw));
            if (diffAnchor) return base.withAnchor(wantAnchor);
            return base.withCallback(effectiveCb);
        }

        // Single-allocation CommandSourceStack construction (Battle C2):
        // Also handles diffLevel without Vanilla withLevel()'s teleportation-scale position drift!
        ServerLevel finalLevel = diffLevel ? actualLevel : base.getLevel();
        Entity finalEntity = diffEntity ? exec : base.getEntity();
        Vec3 finalPos = diffPos ? new Vec3(x, y, z) : basePos;
        Vec2 finalRot = diffRot ? new Vec2(pitch, yaw) : baseRot;
        CommandSourceStack single = constructSingleAllocSource(
                base, finalLevel, finalEntity, finalPos, finalRot, wantAnchor, effectiveCb, diffEntity);
        if (single != null) {
            return single;
        }

        // Fallback (only if neither Mixin nor headless reflection is available)
        CommandSourceStack css = base;
        if (diffEntity) css = css.withEntity(exec);
        if (diffLevel) css = css.withLevel(actualLevel);
        Vec3 curPos = css.getPosition();
        if (curPos == null || curPos.x != x || curPos.y != y || curPos.z != z) {
            css = css.withPosition(finalPos);
        }
        if (diffRot) css = css.withRotation(finalRot);
        if (diffAnchor) css = css.withAnchor(wantAnchor);
        if (diffCb) css = css.withCallback(effectiveCb);
        return css;
    }

    @Nullable
    static CommandSourceStack constructSingleAllocSource(
            CommandSourceStack base,
            ServerLevel finalLevel,
            @Nullable Entity finalEntity,
            Vec3 finalPos,
            Vec2 finalRot,
            EntityAnchorArgument.Anchor wantAnchor,
            CommandResultCallback wantCb,
            boolean entityChanged
    ) {
        if ((Object) base instanceof AccessorCommandSourceStack acc) {
            //? if >=26.3 {
            CommandSourceStack.NamesProvider namesProvider = entityChanged
                    ? CommandSourceStack.NamesProvider.FOR_ENTITY
                    : acc.mcfjit$getNamesProvider();
            return AccessorCommandSourceStack.mcfjit$create(
                    acc.mcfjit$getSource(),
                    finalPos,
                    finalRot,
                    finalLevel,
                    base.permissions(),
                    namesProvider,
                    base.getServer(),
                    finalEntity,
                    base.isSilent(),
                    wantCb,
                    wantAnchor,
                    base.getSigningContext(),
                    base.getChatMessageChainer()
            );
            //? } else {
            //String textName = entityChanged ? finalEntity.getPlainTextName() : base.getTextName();
            //Component displayName = entityChanged ? finalEntity.getDisplayName() : base.getDisplayName();
            //return AccessorCommandSourceStack.mcfjit$create(
            //        acc.mcfjit$getSource(),
            //        finalPos,
            //        finalRot,
            //        finalLevel,
            //        base.permissions(),
            //        textName,
            //        displayName,
            //        base.getServer(),
            //        finalEntity,
            //        base.isSilent(),
            //        wantCb,
            //        wantAnchor,
            //        base.getSigningContext(),
            //        base.getChatMessageChainer()
            //);
            //? }
        }

        // Non-Mixin JUnit test fallback ONLY (exercises identical single-allocation constructor!)
        Constructor<CommandSourceStack> ctor = CSS_FULL_CTOR;
        Field srcField = CSS_SOURCE_FIELD;
        if (ctor == null || srcField == null) {
            return null;
        }
        try {
            CommandSource src = (CommandSource) srcField.get(base);
            //? if >=26.3 {
            Field npField = CSS_NAMES_PROVIDER_FIELD;
            if (npField == null) return null;
            CommandSourceStack.NamesProvider namesProvider = entityChanged
                    ? CommandSourceStack.NamesProvider.FOR_ENTITY
                    : (CommandSourceStack.NamesProvider) npField.get(base);
            return ctor.newInstance(
                    src,
                    finalPos,
                    finalRot,
                    finalLevel,
                    base.permissions(),
                    namesProvider,
                    base.getServer(),
                    finalEntity,
                    base.isSilent(),
                    wantCb,
                    wantAnchor,
                    base.getSigningContext(),
                    base.getChatMessageChainer()
            );
            //? } else {
            //String textName = entityChanged ? finalEntity.getPlainTextName() : base.getTextName();
            //Component displayName = entityChanged ? finalEntity.getDisplayName() : base.getDisplayName();
            //return ctor.newInstance(
            //        src,
            //        finalPos,
            //        finalRot,
            //        finalLevel,
            //        base.permissions(),
            //        textName,
            //        displayName,
            //        base.getServer(),
            //        finalEntity,
            //        base.isSilent(),
            //        wantCb,
            //        wantAnchor,
            //        base.getSigningContext(),
            //        base.getChatMessageChainer()
            //);
            //? }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    private static final Field CSS_SOURCE_FIELD = declaredField(CommandSourceStack.class, "source");
    //? if >=26.3 {
    private static final Field CSS_NAMES_PROVIDER_FIELD = declaredField(CommandSourceStack.class, "namesProvider");
    //? }
    private static final Constructor<CommandSourceStack> CSS_FULL_CTOR = findCssFullConstructor();

    @Nullable
    private static Constructor<CommandSourceStack> findCssFullConstructor() {
        try {
            //? if >=26.3 {
            Constructor<CommandSourceStack> c = CommandSourceStack.class.getDeclaredConstructor(
                    CommandSource.class, Vec3.class, Vec2.class, ServerLevel.class,
                    PermissionSet.class, CommandSourceStack.NamesProvider.class, MinecraftServer.class,
                    Entity.class, boolean.class, CommandResultCallback.class,
                    EntityAnchorArgument.Anchor.class, CommandSigningContext.class, TaskChainer.class
            );
            //? } else {
            //Constructor<CommandSourceStack> c = CommandSourceStack.class.getDeclaredConstructor(
            //        CommandSource.class, Vec3.class, Vec2.class, ServerLevel.class,
            //        PermissionSet.class, String.class, Component.class, MinecraftServer.class,
            //        Entity.class, boolean.class, CommandResultCallback.class,
            //        EntityAnchorArgument.Anchor.class, CommandSigningContext.class, TaskChainer.class
            //);
            //? }
            c.setAccessible(true);
            return c;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    public static CommandSourceStack materializeSource(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable CommandResultCallback callback
    ) {
        ServerLevel actualLevel = level;
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(x, y, z),
                new Vec2(pitch, yaw),
                actualLevel,
                LevelBasedPermissionSet.GAMEMASTER,
                actualLevel != null ? actualLevel.getServer() : null,
                exec
        ).withSuppressedOutput();
        //? } else {
        //String textName = exec != null ? exec.getScoreboardName() : "Server";
        //Component displayName = exec != null ? exec.getDisplayName() : Component.literal("Server");
        //CommandSourceStack css = new CommandSourceStack(
        //        CommandSource.NULL,
        //        new Vec3(x, y, z),
        //        new Vec2(pitch, yaw),
        //        actualLevel,
        //        LevelBasedPermissionSet.GAMEMASTER,
        //        textName,
        //        displayName,
        //        actualLevel != null ? actualLevel.getServer() : null,
        //        exec
        //).withSuppressedOutput();
        //? }
        if ((anchorFlags & 1) == 1) {
            css = css.withAnchor(EntityAnchorArgument.Anchor.EYES);
        }
        if (callback != null && callback != CommandResultCallback.EMPTY) {
            css = css.withCallback(callback);
        }
        return css;
    }

    static ServerLevel resolveMaterializedLevel(JitExecState state, ServerLevel fallback) {
        if (state != null && state.matLevel instanceof ServerLevel sl) {
            return sl;
        }
        return fallback;
    }
}
