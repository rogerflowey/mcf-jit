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
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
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
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
//? }
import net.minecraft.util.TaskChainer;
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#COMMAND} static runtime bridge (ADR-2, ADR-3, ADR-4, ADR-7):
 * <ul>
 *   <li>Shared {@link ExecutionContext} watermark draining with zero per-command context creation and
 *       reusable zero-allocation {@link StepFrameState}.</li>
 *   <li>Pre-parsed Vanilla {@link UnboundEntryAction} / {@link ContextChain} execution
 *       ({@link #invokeVanillaAction}) preserving {@code state.baseSource} sender/permissions/silent flags.</li>
 *   <li>Layer-2 native indirect dynamic function dispatch ({@link #invokeDynamicFunctionCall}) with
 *       strict {@link ResourceIdTemplate} injection guards and O(1) runtime lookup (no value cache).</li>
 *   <li>Layer-3 zero-reparse, indexed {@link TemplateContextChain.BoundTemplate} execution
 *       ({@link #invokeTemplateAction}) with direct-leaf dispatch (zero {@code HashMap}, zero
 *       {@code ContextChain}) and structural-only {@link PolymorphicMacroCache}.</li>
 *   <li>ADR-3 stack-depth trampoline ({@link #invokeHeapQueueFallback}) routing deep non-tail calls
 *       onto Vanilla's iterative heap-backed {@code ExecutionContext} queue at O(1) JVM stack depth.</li>
 * </ul>
 */
public final class CommandDispatchRuntimeOps {

    private static final TemplateCommandParser POLY_TEMPLATE_PARSER = new TemplateCommandParser();
    private static final Mc121ArgUnpacker DEFAULT_UNPACKER = new Mc121ArgUnpacker();

    static final int LEAF_NONE = 0;
    static final int LEAF_SAFE = 1;
    static final int LEAF_WATERMARK = 2;

    /**
     * Explicit allowlist of provably non-reentrant Vanilla leaf command roots safe for direct
     * {@link Command#run} execution without queueing onto {@link ExecutionContext}.
     */
    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "experience", "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "place", "playsound", "random", "rotate",
            "say", "schedule", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "spectate", "stopwatch", "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "tick", "time", "title", "tm", "trigger", "w", "waypoint", "weather", "worldborder", "xp"
    );

    /** Control-flow / meta roots that MUST ALWAYS execute via {@link ExecutionContext}. */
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

    /**
     * Reusable zero-allocation per-{@link JitExecState} callback &amp; frame control state
     * stored in {@link JitExecState#reusableResultCallback} (ADR-2 &amp; Battle C2).
     * Implements {@link JitExecState.ResettableCallback} so pool {@code scrub()} clears all
     * transient fields without destroying the 5 cached wrapper/lambda/{@link Frame} objects.
     */
    static final class StepFrameState implements JitExecState.ResettableCallback {
        boolean lastSuccess;
        int lastResult;
        boolean didReturn;
        boolean returnSuccess;
        int returnValue;
        ExecutionContext<CommandSourceStack> activeCtx;
        int activeStepDepth;
        private Frame cachedFrame;
        private int cachedFrameDepth = -1;

        final CommandResultCallback cmdCallback = (success, result) -> {
            this.lastSuccess = success;
            this.lastResult = result;
        };

        final CommandResultCallback returnCallback = (success, result) -> {
            this.returnSuccess = success;
            this.returnValue = result;
        };

        final Frame.FrameControl frameControl = () -> {
            this.didReturn = true;
            ExecutionContext<CommandSourceStack> c = this.activeCtx;
            if (c != null) {
                c.discardAtDepthOrHigher(this.activeStepDepth);
            }
        };

        Frame frameForDepth(int stepDepth) {
            Frame f = this.cachedFrame;
            if (f != null && this.cachedFrameDepth == stepDepth) {
                return f;
            }
            this.cachedFrameDepth = stepDepth;
            f = new Frame(stepDepth, this.returnCallback, this.frameControl);
            this.cachedFrame = f;
            return f;
        }

        void reset(ExecutionContext<CommandSourceStack> ctx, int stepDepth) {
            this.lastSuccess = false;
            this.lastResult = 0;
            this.didReturn = false;
            this.returnSuccess = false;
            this.returnValue = 0;
            this.activeCtx = ctx;
            this.activeStepDepth = stepDepth;
        }

        void clearActive() {
            this.activeCtx = null;
        }

        @Override
        public void resetForPool() {
            this.lastSuccess = false;
            this.lastResult = 0;
            this.didReturn = false;
            this.returnSuccess = false;
            this.returnValue = 0;
            this.activeCtx = null;
            this.activeStepDepth = 0;
        }
    }

    /** Pre-linked compile-time metadata for plain {@link VanillaCommandPayload} (zero per-call trim/lookup!). */
    static final class LinkedVanillaAction {
        final String trimmedCmd;
        @Nullable final UnboundEntryAction<CommandSourceStack> origUnboundAction;
        @Nullable final ContextChain<CommandSourceStack> chain;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
        @Nullable final CommandContext<CommandSourceStack> directTopCtx;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;

        @SuppressWarnings("unchecked")
        LinkedVanillaAction(VanillaCommandPayload payload) {
            this.trimmedCmd = trimOptionalPrefix(payload.rawCommand().trim());
            this.origUnboundAction = payload.originalUnboundAction() instanceof UnboundEntryAction<?> uea
                    ? (UnboundEntryAction<CommandSourceStack>) uea : null;
            this.chain = payload.contextChainOrTemplate() instanceof ContextChain<?> cc
                    ? (ContextChain<CommandSourceStack>) cc : null;
            String root = firstCommandToken(this.trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            CommandContext<CommandSourceStack> top = (this.chain != null
                    && this.chain.getStage() == ContextChain.Stage.EXECUTE
                    && this.chain.nextStage() == null)
                    ? this.chain.getTopContext() : null;
            Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
            this.leafMode = classifyLeafMode(this.trimmedCmd, cmd, top != null);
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

    private record BoundCache(
            List<String> fnParams,
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound
    ) {}

    /**
     * Pre-linked compile-time carrier for parametric {@link VanillaCommandPayload} (Layer 3 + Battle C2):
     * resolves each {@link com.mcfjit.frontend.template.ArgBinder}'s macro parameter slot indices
     * once per function parameter list so hot execution binds directly from {@code macroArgs[slot]}
     * with zero {@code HashMap}, zero {@code MacroArgMapView}, and (for safe or watermark-guarded
     * direct-leaf commands) zero {@code ContextChain} allocation at arbitrary argument cardinality.
     */
    static final class LinkedTemplateAction {
        @Nullable final TemplateContextChain<CommandSourceStack> tc;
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
                            ? (TemplateContextChain<CommandSourceStack>) rawTc : null
            );
        }

        LinkedTemplateAction(String rawTemplate, @Nullable TemplateContextChain<CommandSourceStack> tc) {
            this.tc = tc;
            this.trimmedTemplate = trimOptionalPrefix(rawTemplate.trim());
            this.parsedTemplate = tc != null ? tc.parsedTemplate() : StringTemplateParser.parse(rawTemplate);
            String root = firstCommandToken(this.trimmedTemplate);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            boolean singleStage = tc != null && tc.modifierStages().isEmpty();
            Command<CommandSourceStack> leafCmd = singleStage ? tc.executableStage().command() : null;
            this.leafMode = classifyLeafMode(this.trimmedTemplate, leafCmd, singleStage);
            this.isDirectLeafSafe = this.leafMode == LEAF_SAFE;
            this.directLeafCmd = this.leafMode != LEAF_NONE ? leafCmd : null;
        }

        @Nullable
        TemplateContextChain.BoundTemplate<CommandSourceStack> boundFor(List<String> fnParams) {
            if (tc == null) return null;
            BoundCache c = this.boundCache;
            if (c != null && (c.fnParams == fnParams || c.fnParams.equals(fnParams))) {
                return c.bound;
            }
            TemplateContextChain.BoundTemplate<CommandSourceStack> fresh = tc.bindToParams(fnParams);
            this.boundCache = new BoundCache(fnParams, fresh);
            return fresh;
        }
    }

    private record StructSlotsCache(List<String> fnParams, int[] slots) {}

    /**
     * Epoch-scoped per-callsite Stage 1 macro holder isolating each line's {@link PolymorphicMacroCache}
     * (and cached structural parameter slot indices) or direct {@link LinkedTemplateAction} cleanly
     * per call site instead of sharing the global {@code caches.polyMacroCaches} table (Battle C3).
     */
    static final class MacroSlotSite {
        final long epoch;
        volatile boolean probed;
        @Nullable volatile PolymorphicMacroCache<CommandSourceStack> polyCache;
        @Nullable volatile StructSlotsCache structSlotsCache;
        @Nullable volatile LinkedTemplateAction directLta;

        MacroSlotSite(long epoch) {
            this.epoch = epoch;
        }

        int[] structSlotsFor(PolymorphicMacroCache<CommandSourceStack> poly, List<String> fnParams) {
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

    /**
     * Compile-time {@code ConstPool} linker hook: wraps static {@link VanillaCommandPayload}
     * and {@link MacroTemplateSlot} constants once at hidden-class load time so hot dispatch
     * performs zero map lookups and zero string trimming.
     */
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
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;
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
            this.permKey = permKey;
            this.nextPerm = nextPerm;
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

    private CommandDispatchRuntimeOps() {}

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

    // =========================================================================
    // 1. MACRO ARGUMENT EXTRACTION & COERCION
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
            Entity ent = SelectorRuntimeOps.resolveEntityRef(
                    desc.argEntityTarget(), level, exec, x, y, z, callerArgs, callerParams);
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
        if (v instanceof NumericTag nt) return NbtRuntimeOps.tagInt(nt);
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return NbtRuntimeOps.tagDouble(nt);
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NumericTag nt) return NbtRuntimeOps.tagFloat(nt);
        if (v instanceof NbtValue nv) return (float) nv.asDouble();
        return Float.parseFloat(String.valueOf(v));
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        return NbtRuntimeOps.stringifyMacroArg(args[idx]);
    }

    // =========================================================================
    // 2. ADR-2 PRE-PARSED VANILLA & TEMPLATE COMMAND EXECUTION HOOKS
    // =========================================================================

    /**
     * ADR-2 pre-parsed Vanilla {@link UnboundEntryAction} / {@link ContextChain} execution hook:
     * reuses the pre-parsed Brigadier artifact directly on the shared {@link ExecutionContext} with
     * {@code state.baseSource} preservation and watermark queue drain — zero re-parsing, zero
     * per-command {@code new ExecutionContext}, and zero 5-array/closure boxing!
     */
    @SuppressWarnings("unchecked")
    public static void invokeVanillaAction(
            JitExecState state,
            ServerLevel level,
            Object actionObj,
            boolean invalidatesBlockCache
    ) {
        if (actionObj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        try {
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
            if (actionObj instanceof UnboundEntryAction<?> uea) {
                executeUnboundActionOnSharedCtx(state, execLevel, (UnboundEntryAction<CommandSourceStack>) uea);
                return;
            }
            if (actionObj instanceof ContextChain<?> rawChain) {
                ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) rawChain;
                String input = chain.getTopContext().getInput();
                String raw = input != null ? trimOptionalPrefix(input.trim()) : "";
                if (tryExecuteDirectLeafChain(state, execLevel, chain, raw)) {
                    return;
                }
                executeContextChainOnSharedCtx(state, execLevel, raw, chain);
                return;
            }
            if (actionObj instanceof CommandCacheSlot slot) {
                executeCachedCommandSlot(state, execLevel, slot);
                return;
            }
            executeCachedCommand(state, execLevel, String.valueOf(actionObj), false);
        } finally {
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    private static void executeLinkedVanillaAction(
            JitExecState state, ServerLevel execLevel, LinkedVanillaAction la
    ) {
        if (la.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, la.directLeafCmd, la.directTopCtx, la.mayMutateCss, null);
            return;
        }
        if (la.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, la.directLeafCmd, la.directTopCtx,
                    la.trimmedCmd, la.chain, la.origUnboundAction, null);
            return;
        }
        if (la.origUnboundAction != null) {
            executeUnboundActionOnSharedCtx(state, execLevel, la.origUnboundAction);
            return;
        }
        if (la.chain != null) {
            executeContextChainOnSharedCtx(state, execLevel, la.trimmedCmd, la.chain);
            return;
        }
        executeCachedCommand(state, execLevel, la.trimmedCmd, false);
    }

    private static boolean hasGamemasterPerm(CommandSourceStack css) {
        //? if >=1.21.11 {
        var perms = css.permissions();
        return perms != null && perms.hasPermission(Permissions.COMMANDS_GAMEMASTER);
        //? } else {
        //return css.hasPermission(2);
        //? }
    }

    private static int approximatePermLevel(CommandSourceStack css) {
        //? if >=1.21.11 {
        PermissionSet perms = css.permissions();
        if (perms == null || perms == PermissionSet.NO_PERMISSIONS) return -1;
        if (perms == PermissionSet.ALL_PERMISSIONS || perms.hasPermission(Permissions.COMMANDS_OWNER)) return 4;
        if (perms.hasPermission(Permissions.COMMANDS_ADMIN)) return 3;
        if (perms.hasPermission(Permissions.COMMANDS_GAMEMASTER)) return 2;
        if (perms.hasPermission(Permissions.COMMANDS_MODERATOR)) return 1;
        return 0;
        //? } else {
        //if (css.hasPermission(4)) return 4;
        //if (css.hasPermission(3)) return 3;
        //if (css.hasPermission(2)) return 2;
        //if (css.hasPermission(1)) return 1;
        //return 0;
        //? }
    }

    /**
     * Builds the Vanilla function compilation source matching {@code server.properties}'s
     * {@code function-permission-level} ({@link MinecraftServer#getFunctionCompilationPermissions()}
     * on 1.21.11+ / {@code getFunctionCompilationLevel()} on &lt;1.21.11) rather than hardcoded
     * level-2 {@code getGameLoopSender()}.
     */
    @Nullable
    static CommandSourceStack createFunctionCompileSource(@Nullable MinecraftServer server) {
        if (server == null) return null;
        try {
            var fns = server.getFunctions();
            CommandSourceStack base = fns != null ? fns.getGameLoopSender() : null;
            //? if >=1.21.11 {
            PermissionSet fnPerms = null;
            try {
                fnPerms = server.getFunctionCompilationPermissions();
            } catch (RuntimeException ignored) {
            }
            if (base != null) {
                return fnPerms != null ? base.withPermission(fnPerms) : base;
            }
            return fnPerms != null ? Commands.createCompilationContext(fnPerms) : null;
            //? } else {
            //if (base == null) return null;
            //try {
            //    int fnLevel = server.getFunctionCompilationLevel();
            //    return base.withPermission(fnLevel);
            //} catch (RuntimeException ignored) {
            //    return base;
            //}
            //? }
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Resolves the effective permission source for parsing/authorizing commands executed by a JIT frame:
     * <ul>
     *   <li>Honors {@code function-permission-level} (0/1 restricts even op/gameloop callers; 3/4 permits
     *       admin/owner commands in functions).</li>
     *   <li>Never escalates a restricted caller ({@code baseSource} below gamemaster level) above its own
     *       permissions or above {@code function-permission-level}.</li>
     * </ul>
     */
    @Nullable
    static CommandSourceStack resolveEffectiveCommandParseSource(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server
    ) {
        CommandSourceStack fnComp = createFunctionCompileSource(server);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        if (base == null) return fnComp;
        if (fnComp == null) return base;
        int baseLvl = approximatePermLevel(base);
        if (baseLvl >= 2) {
            return fnComp;
        }
        int fnLvl = approximatePermLevel(fnComp);
        return fnLvl < baseLvl ? fnComp : base;
    }

    private static boolean canUseAllNodes(
            @Nullable CommandContext<CommandSourceStack> topCtx,
            @Nullable CommandSourceStack permSrc
    ) {
        if (topCtx == null || permSrc == null) {
            return true;
        }
        List<ParsedCommandNode<CommandSourceStack>> nodes = topCtx.getNodes();
        for (int i = 0, n = nodes.size(); i < n; i++) {
            if (!nodes.get(i).getNode().canUse(permSrc)) {
                return false;
            }
        }
        return true;
    }
    /**
     * Layer-3 pre-parsed parameterized {@link TemplateContextChain} execution hook:
     * <ul>
     *   <li>Zero value-based caching: handles arbitrary argument cardinality with 0% cache thrashing.</li>
     *   <li>Pre-resolves each {@link com.mcfjit.frontend.template.ArgBinder}'s macro parameter slot
     *       index once into {@link TemplateContextChain.BoundTemplate} (zero {@code HashMap}, zero
     *       {@code MacroArgMapView}).</li>
     *   <li>For single-stage direct-leaf commands, calls {@code leafCmd.run(leafCtx)} directly
     *       (zero {@code ContextChain}, zero {@code copyFor(css)}).</li>
     *   <li>Falls back cleanly to single-call uncached Vanilla {@code StringTemplate} execution
     *       whenever an injection/range/permission guard trips.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    public static void invokeTemplateAction(
            JitExecState state,
            ServerLevel level,
            Object templateObj,
            boolean invalidatesBlockCache,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        if (templateObj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        List<String> fnParams = (fnParamNamesObj instanceof List<?> l) ? (List<String>) l : List.of();

        try {
            if (templateObj instanceof PolymorphicMacroCache<?> rawPoly) {
                PolymorphicMacroCache<CommandSourceStack> poly = (PolymorphicMacroCache<CommandSourceStack>) rawPoly;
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
        TemplateContextChain<CommandSourceStack> tc = null;
        String rawTemplate = null;
        if (templateObj instanceof VanillaCommandPayload payload) {
            if (payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc) {
                tc = (TemplateContextChain<CommandSourceStack>) rawTc;
            }
            rawTemplate = payload.rawCommand();
        } else if (templateObj instanceof TemplateContextChain<?> rawTc) {
            tc = (TemplateContextChain<CommandSourceStack>) rawTc;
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
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound = lta.boundFor(fnParams);
            if (executeBoundTemplateFastOnly(state, execLevel, lta, bound, macroArgs)) {
                return;
            }
            // Injection/permission/range guard tripped -> single-call uncached Vanilla StringTemplate fallback!
            String expanded = bound.expandFallbackIndexed(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            return;
        }
        executeStringTemplateFallback(state, execLevel, lta.parsedTemplate, macroArgs, fnParams);
    }

    /**
     * Executes a {@link LinkedTemplateAction} via its pre-bound {@link TemplateContextChain.BoundTemplate}.
     * Returns {@code true} if the template fast path ran (including quota exhaustion or command syntax error),
     * or {@code false} if an injection/permission/range guard tripped so the caller should run single-call
     * uncached Vanilla {@code StringTemplate} fallback.
     * <p>
     * Battle C2:
     * <ul>
     *   <li>Materializes {@link CommandSourceStack} ONCE across both {@code instantiate} and execution.</li>
     *   <li>Dispatches both {@link #LEAF_SAFE} and {@link #LEAF_WATERMARK} single-stage leaves via
     *       {@link TemplateContextChain.BoundTemplate#instantiateLeafContext} (zero {@link ContextChain},
     *       zero {@code BuildContexts.TopLevel}, zero queue push/poll unless rewards are queued).</li>
     * </ul>
     */
    private static boolean executeBoundTemplateFastOnly(
            JitExecState state,
            ServerLevel execLevel,
            LinkedTemplateAction lta,
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound,
            Object[] macroArgs
    ) {
        if (lta.leafMode == LEAF_SAFE) {
            if (!state.strictQuota && state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
            CommandContext<CommandSourceStack> leafCtx =
                    bound.instantiateLeafContext(css, macroArgs, DEFAULT_UNPACKER);
            if (leafCtx == null) {
                return false;
            }
            if (!state.strictQuota) {
                state.remainingQuota--;
            }
            try {
                int result = lta.directLeafCmd.run(leafCtx);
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
            ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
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
            CommandContext<CommandSourceStack> leafCtx =
                    bound.instantiateLeafContext(css, macroArgs, DEFAULT_UNPACKER);
            if (leafCtx == null) {
                return false;
            }
            executeWatermarkDirectLeaf(state, execLevel, lta.directLeafCmd, leafCtx,
                    lta.trimmedTemplate, null, null, css);
            ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return true;
        }

        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        // Single CSS materialization: pass the SAME css into both instantiateIndexed AND BuildContexts.TopLevel!
        StepFrameState step = getStepFrameState(state);
        CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
        ContextChain<CommandSourceStack> chain = bound.instantiateIndexed(css, macroArgs, DEFAULT_UNPACKER);
        if (chain == null) {
            return false;
        }
        executeEntryActionWithWatermark(execLevel, state, step,
                new BuildContexts.TopLevel<>(lta.trimmedTemplate, chain, css));
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
        if (mgr != null) mgr.recordMacroTemplateFastDispatch();
        return true;
    }

    private static boolean executePolymorphicMacroIndexed(
            JitExecState state,
            ServerLevel execLevel,
            PolymorphicMacroCache<CommandSourceStack> poly,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        return executePolymorphicMacroIndexed(state, execLevel, poly, poly.resolveStructuralParamSlots(fnParams), macroArgs, fnParams);
    }

    private static boolean executePolymorphicMacroIndexed(
            JitExecState state,
            ServerLevel execLevel,
            PolymorphicMacroCache<CommandSourceStack> poly,
            int[] structSlots,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        Entity exec = (Entity) state.matExecutor;
        CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
        MinecraftServer srv = execLevel != null ? execLevel.getServer() : css.getServer();
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv);
        CommandSourceStack compileSrc = permSrc != null ? permSrc : css;
        TemplateContextChain<CommandSourceStack> tc =
                poly.lookupOrSpecializeChainIndexed(macroArgs, structSlots, compileSrc, DEFAULT_UNPACKER, null);
        if (tc == null) {
            return false;
        }
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        LinkedTemplateAction lta = caches.templateActionCache.get(tc);
        if (lta == null) {
            lta = new LinkedTemplateAction(tc.rawTemplate(), tc);
            caches.templateActionCache.put(tc, lta);
        }
        TemplateContextChain.BoundTemplate<CommandSourceStack> bound = lta.boundFor(fnParams);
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
        if (rawCmd == null || execLevel == null || execLevel.getServer() == null) {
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
        MinecraftServer server = execLevel.getServer();
        CommandSourceStack parseSrc = resolveEffectiveCommandParseSource(state, server);
        ContextChain<CommandSourceStack> chain = parseSrc != null
                ? parseCommandChainForSource(server.getCommands().getDispatcher(), parseSrc, cmd)
                : null;
        if (chain == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (!tryExecuteDirectLeafChain(state, execLevel, chain, cmd)) {
            executeContextChainOnSharedCtx(state, execLevel, cmd, chain);
        }
    }

    /**
     * ADR-3 stack-depth trampoline fallback invoked when {@code state.callDepth >= state.safeStackDepth}.
     * Routes deep non-tail calls iteratively onto Vanilla's heap-backed {@link ExecutionContext} queue
     * (at O(1) JVM stack depth!) so recursion up to the full 65,536 quota NEVER triggers {@link StackOverflowError}.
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
        // 1. Optional test/custom heap-queue handler mounted in state.executionContext
        if (state.executionContext instanceof HeapQueueHandler customHandler) {
            customHandler.enqueue(state, targetObj, level, exec, x, y, z, yaw, pitch, ctxFlags, macroArgs);
            return;
        }

        ServerJitManager mgr = ServerJitManager.resolve(state, level);
        if (mgr == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerFunctionLibrary lib = mgr.library();
        if (lib == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        ServerLevel execLevel = level;
        ServerRuntimeCaches caches = mgr.caches();

        if (targetObj instanceof Callee.Tag tagCallee) {
            List<ResourceId> targets = mgr.resolveTagTargetIds(tagCallee.tagId());
            boolean anyRet = false;
            boolean anyRetSucc = false;
            int sumRetVal = 0;
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                executeVanillaFunctionOnSharedHeapQueue(
                        mgr, lib, caches, targets.get(i), null,
                        state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags);
                if (state.hasReturned) {
                    anyRet = true;
                    anyRetSucc |= state.returnSuccess;
                    sumRetVal += state.returnValue;
                }
            }
            state.hasReturned = anyRet;
            state.returnSuccess = anyRet && anyRetSucc;
            state.returnValue = anyRet ? sumRetVal : 0;
            return;
        }

        ResourceId fnId;
        CompoundTag macroTag = null;
        if (targetObj instanceof Callee.Direct d) {
            fnId = d.target();
        } else if (targetObj instanceof Callee.ParamMacro pm) {
            fnId = pm.target();
            macroTag = packMacroArgsToCompound(mgr.resolveMacroParamsForFallback(fnId), macroArgs);
        } else if (targetObj instanceof ResourceId rid) {
            fnId = rid;
            if (macroArgs != null) {
                macroTag = packMacroArgsToCompound(mgr.resolveMacroParamsForFallback(fnId), macroArgs);
            }
        } else {
            return;
        }

        executeVanillaFunctionOnSharedHeapQueue(
                mgr, lib, caches, fnId, macroTag,
                state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags);
    }

    private static CompoundTag packMacroArgsToCompound(List<MacroParamSchema> params, @Nullable Object[] macroArgs) {
        CompoundTag tag = new CompoundTag();
        if (params != null && macroArgs != null) {
            for (int i = 0; i < params.size() && i < macroArgs.length; i++) {
                if (macroArgs[i] != null) {
                    tag.put(params.get(i).name(), NbtRuntimeOps.javaToMcTag(macroArgs[i]));
                }
            }
        }
        return tag;
    }

    private static void executeVanillaFunctionOnSharedHeapQueue(
            ServerJitManager mgr,
            ServerFunctionLibrary lib,
            ServerRuntimeCaches caches,
            ResourceId fnId,
            @Nullable CompoundTag macroArgs,
            JitExecState state,
            ServerLevel execLevel,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) {
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(caches.toMcId(fnId));
        if (opt.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CommandFunction<CommandSourceStack> fn = opt.get();
        if (!ServerJitManager.hasAllRequiredMacroParams(fn, macroArgs)) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CommandDispatcher<CommandSourceStack> dispatcher = mgr.dispatcher();
        if (dispatcher == null) return;

        InstantiatedFunction<CommandSourceStack> inst;
        try {
            inst = fn.instantiate(macroArgs, dispatcher);
        } catch (net.minecraft.commands.FunctionInstantiationException e) {
            state.hasReturned = true;
            state.returnSuccess = false;
            state.returnValue = 0;
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        CommandResultCallback retCb = (success, value) -> {
            state.hasReturned = true;
            state.returnSuccess = success;
            state.returnValue = value;
        };
        CommandSourceStack css = materializeSource(
                state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, CommandResultCallback.EMPTY);

        // Execute iteratively on the shared ExecutionContext heap queue!
        // Because state.callDepth >= state.safeStackDepth, MixinFunctionCommand will NOT re-enter
        // recursive JVM frames and will let Vanilla CallFunction run purely iteratively on the heap deque!
        runOnSharedExecutionContext(execLevel, state, (ctx, stepFrame) ->
                ctx.queueNext(new CommandQueueEntry<>(stepFrame, new CallFunction<>(inst, retCb, false).bind(css))));
        state.invalidateBlockCache();
        state.invalidateCssCache();
    }

    // =========================================================================
    // 3. LEGACY / ANNOTATED / VISUAL / OPAQUE / DYNAMIC MACRO COMMAND HOOKS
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
            ServerJitManager mgr = ServerJitManager.resolve(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            invokeVanillaAction(state, level, rawTextObj, true);
            return;
        }
        if (rawTextObj instanceof LinkedTemplateAction lta) {
            ServerJitManager mgr = ServerJitManager.resolve(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            invokeTemplateAction(state, level, lta, true, null, List.of());
            return;
        }
        if (rawTextObj instanceof CommandCacheSlot slot) {
            ServerJitManager mgr = ServerJitManager.resolve(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            executeCachedCommandSlot(state, level, slot);
            state.invalidateBlockCache();
            return;
        }
        String rawText = (String) rawTextObj;
        ServerJitManager mgr = ServerJitManager.resolve(state, level);
        if (mgr != null) mgr.recordOpaqueFallback();
        executeCachedCommand(state, level, rawText, false);
        state.invalidateBlockCache();
    }

    public static boolean evalFunctionPredicate(
            JitExecState state,
            ServerLevel level,
            Object calleeObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolve(state, level);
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
        ServerJitManager mgr = ServerJitManager.resolve(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;
        ServerRuntimeCaches caches = mgr.caches();

        CompoundTag argTag = buildMacroCallCompound(caches, desc, execLevel, exec,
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
        ServerJitManager mgr = ServerJitManager.resolve(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;
        ServerRuntimeCaches caches = mgr.caches();

        CompoundTag argTag = buildMacroCallCompound(caches, desc, execLevel, exec,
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
                // Read-only pass-through when callee parameter list is unknown (e.g. #tag) and no bound overrides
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
            Entity ent = SelectorRuntimeOps.resolveEntityRef(
                    desc.argEntityTarget(), execLevel, exec, x, y, z, callerArgs, callerParams);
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
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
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
        List<String> callerParams = (callerParamNamesObj instanceof List<?> l) ? (List<String>) l : List.of();
        ServerLevel execLevel = resolveMaterializedLevel(state, level);

        ResourceIdTemplate.ResolvedTarget rt = desc.targetTemplate().resolveStrictTarget(
                callerArgs, desc.targetParamSlots(), callerParams, NbtRuntimeOps::stringifyMacroArg);
        if (rt == null) {
            // Injection guard or missing macro arg tripped -> fail closed to single-call uncached Vanilla fallback!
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

        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
        if (mgr == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = null;
        if (desc.hasMacroArgs()) {
            List<String> boundNames = desc.boundArgNames();
            List<Expr> boundExprs = desc.boundArgExprs();
            if (desc.argStorageNs() != null) {
                ServerRuntimeCaches caches = mgr.caches();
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
                CoordExpr bp = desc.argBlockPos();
                double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? state.matX + bp.x().value() : bp.x().value();
                double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? state.matY + bp.y().value() : bp.y().value();
                double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? state.matZ + bp.z().value() : bp.z().value();
                BlockPos pos = BlockPos.containing(bx, by, bz);
                if (!BlockRuntimeOps.isPosLoaded(execLevel, pos)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                BlockEntity be = execLevel.getBlockEntity(pos);
                if (be == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                CompoundTag btag = be.saveWithFullMetadata(execLevel.registryAccess());
                CompiledPath p = desc.argBlockPath() == null ? CompiledPath.ROOT : desc.argBlockPath();
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p, callerArgs, callerParams);
                if (!(raw instanceof CompoundTag cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                argTag = boundNames.isEmpty() ? cmp : cmp.copy();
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
            ResourceId targetId = mgr.caches().parsedResourceIds.computeIfAbsent(rt.resourceId(), ResourceId::parse);
            mgr.invokeTagWithMacroArgs(targetId, state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, argTag);
            mgr.recordMacroTemplateFastDispatch();
        } else {
            ExecOutcome outcome = mgr.tryInvokeDynamicFunction(rt.resourceId(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, argTag);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                ResourceId targetId = mgr.caches().parsedResourceIds.computeIfAbsent(rt.resourceId(), ResourceId::parse);
                mgr.runVanillaSubFunction(targetId, state, execLevel, exec,
                        state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                        state.matAnchor, argTag);
            } else {
                mgr.recordMacroTemplateFastDispatch();
            }
        }
        state.invalidateBlockCache();
    }

    // =========================================================================
    // 4. STRUCTURAL POLYMORPHIC MACRO & LEGACY MACRO LINE DISPATCH (LAYER 3)
    // =========================================================================
    @SuppressWarnings("unchecked")
    public static void invokeMacroTemplateLine(
            JitExecState state,
            ServerLevel level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        List<String> fnParams = (fnParamNamesObj instanceof List<?> l) ? (List<String>) l : List.of();
        if (rawTemplateObj instanceof LinkedMacroSlot linked) {
            if (tryExecuteLinkedMacroSlot(state, execLevel, linked, macroArgs, fnParams)) {
                return;
            }
            String expanded = linked.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            state.invalidateBlockCache();
            return;
        }
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            if (tryExecutePolymorphicMacro(state, execLevel, slot.rawTemplate(), macroArgs, fnParams)) {
                return;
            }
            String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            state.invalidateBlockCache();
            return;
        }
        String rawTemplate = String.valueOf(rawTemplateObj);
        if (tryExecutePolymorphicMacro(state, execLevel, rawTemplate, macroArgs, fnParams)) {
            return;
        }
        String expanded = rawTemplate;
        List<String> lineParams = (lineParamNamesObj instanceof List<?> l) ? (List<String>) l : List.of();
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
            try {
                CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
                CommandSourceStack compileSrc = createFunctionCompileSource(server);
                if (dispatcher != null && compileSrc != null) {
                    Optional<TemplateContextChain<CommandSourceStack>> directOpt =
                            POLY_TEMPLATE_PARSER.parse(dispatcher, trimmed, compileSrc, DEFAULT_UNPACKER);
                    if (directOpt.isPresent()) {
                        site.directLta = new LinkedTemplateAction(trimmed, directOpt.get());
                    } else {
                        Optional<PolymorphicMacroCache<CommandSourceStack>> polyOpt = PolymorphicMacroCache.createAuto(
                                dispatcher, trimmed, compileSrc, DEFAULT_UNPACKER, POLY_TEMPLATE_PARSER,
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
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound = directLta.boundFor(fnParams);
            if (executeBoundTemplateFastOnly(state, execLevel, directLta, bound, macroArgs)) {
                state.invalidateBlockCache();
                return true;
            }
            return false;
        }
        PolymorphicMacroCache<CommandSourceStack> poly = site.polyCache;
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
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MinecraftServer server = execLevel.getServer();
        Optional<PolymorphicMacroCache<CommandSourceStack>> optPoly = caches.polyMacroCaches.get(trimmed);
        if (optPoly == null) {
            optPoly = caches.polyMacroCaches.computeIfAbsent(trimmed, tpl -> {
                try {
                    CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
                    CommandSourceStack compileSrc = createFunctionCompileSource(server);
                    if (dispatcher == null || compileSrc == null) return Optional.empty();
                    return PolymorphicMacroCache.createAuto(
                            dispatcher, tpl, compileSrc, DEFAULT_UNPACKER, POLY_TEMPLATE_PARSER,
                            PolymorphicMacroCache.DEFAULT_MAX_ENTRIES);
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
                directLta = caches.templateActionCache.computeIfAbsent(trimmed, tpl -> {
                    try {
                        CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
                        CommandSourceStack compileSrc = createFunctionCompileSource(server);
                        if (dispatcher == null || compileSrc == null) {
                            return new LinkedTemplateAction((String) tpl, null);
                        }
                        Optional<TemplateContextChain<CommandSourceStack>> parsed = POLY_TEMPLATE_PARSER.parse(
                                dispatcher, (String) tpl, compileSrc, DEFAULT_UNPACKER);
                        return new LinkedTemplateAction((String) tpl, parsed.orElse(null));
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        return new LinkedTemplateAction((String) tpl, null);
                    }
                });
            }
            if (directLta != null && directLta.tc != null) {
                TemplateContextChain.BoundTemplate<CommandSourceStack> bound = directLta.boundFor(fnParams);
                if (executeBoundTemplateFastOnly(state, execLevel, directLta, bound, macroArgs)) {
                    state.invalidateBlockCache();
                    return true;
                }
            }
            return false;
        }
        if (executePolymorphicMacroIndexed(state, execLevel, optPoly.get(), macroArgs, fnParams)) {
            state.invalidateBlockCache();
            return true;
        }
        return false;
    }

    // =========================================================================
    // 5. SHARED ExecutionContext WATERMARK DRAIN & DIRECT LEAF DISPATCH (ADR-2)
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
        CachedCommandEntry entry = lookupOrParseCommand(state, server, cmd, false);
        executeCachedEntry(state, execLevel, entry);
    }

    static void executeCachedCommand(
            JitExecState state, ServerLevel fallbackLevel, String rawCmd, boolean useMacroCache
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
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        MinecraftServer server = execLevel != null ? execLevel.getServer()
                : (state != null && state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        CachedCommandEntry entry = lookupOrParseCommand(state, server, cmd, useMacroCache);
        executeCachedEntry(state, execLevel, entry);
    }

    private static CachedCommandEntry lookupOrParseCommand(
            @Nullable JitExecState state, @Nullable MinecraftServer server, String cmd, boolean useMacroCache
    ) {
        if (server == null) return null;
        CommandSourceStack parseSrc = resolveEffectiveCommandParseSource(state, server);
        if (parseSrc == null) return null;
        Object permKey = DEFAULT_UNPACKER.permissionCacheKey(parseSrc);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forServer(server);
        var cache = useMacroCache ? caches.macroCommands : caches.opaqueCommands;
        CachedCommandEntry head = cache.get(cmd);
        int depth = 0;
        for (CachedCommandEntry cur = head; cur != null; cur = cur.nextPerm) {
            if (Objects.equals(cur.permKey, permKey)) {
                return cur;
            }
            depth++;
        }
        ContextChain<CommandSourceStack> chain =
                parseCommandChainForSource(server.getCommands().getDispatcher(), parseSrc, cmd);
        if (chain == null) {
            return null;
        }
        CachedCommandEntry entry = new CachedCommandEntry(cmd, chain, permKey, depth < 8 ? head : null);
        if (depth < 8) {
            cache.put(cmd, entry);
        }
        return entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (entry.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, entry.directLeafCmd, entry.directTopCtx, entry.mayMutateCss, null);
            return;
        }
        if (entry.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, entry.directLeafCmd, entry.directTopCtx,
                    entry.trimmedCmd, entry.chain, null, null);
            return;
        }
        executeContextChainOnSharedCtx(state, execLevel, entry.trimmedCmd, entry.chain);
    }

    private static boolean tryExecuteDirectLeafChain(
            JitExecState state, ServerLevel execLevel, ContextChain<CommandSourceStack> chain, String trimmedCmd
    ) {
        if (chain == null || chain.getStage() != ContextChain.Stage.EXECUTE || chain.nextStage() != null) {
            return false;
        }
        CommandContext<CommandSourceStack> top = chain.getTopContext();
        Command<CommandSourceStack> cmd = top.getCommand();
        int leafMode = classifyLeafMode(trimmedCmd, cmd, true);
        if (leafMode == LEAF_NONE) {
            return false;
        }
        if (leafMode == LEAF_SAFE) {
            String root = firstCommandToken(trimmedCmd);
            boolean mayMutateCss = "team".equals(root) || "data".equals(root);
            executeDirectLeaf(state, execLevel, cmd, top, mayMutateCss, null);
            return true;
        }
        executeWatermarkDirectLeaf(state, execLevel, cmd, top, trimmedCmd, chain, null, null);
        return true;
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
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv);
        if (!canUseAllNodes(topCtx, permSrc != null ? permSrc : css)) {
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
     * <p>
     * Runs {@code leafCmd.run(boundCtx)} directly (skipping {@code BuildContexts.TopLevel},
     * {@code CommandQueueEntry}, and {@code Deque} push/poll), while preserving 100% soundness:
     * if an outer {@link ExecutionContext} is mounted and {@code leafCmd.run} queues advancement rewards
     * or sub-functions above watermark, drains those entries strictly down to the watermark immediately!
     */
    @SuppressWarnings("unchecked")
    private static boolean hasExecutionContextAvailable(JitExecState state) {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        if (tl == null) return false;
        return tl.get() != null || (state != null && state.executionContext instanceof ExecutionContext<?>);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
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
        // P1-30: NEVER execute watermark-class commands (give/effect/damage/advancement/tp/kill) raw
        // without a mounted ExecutionContext — otherwise advancement reward functions run synchronously
        // mid-loop and bypass the caller's command quota. Delegate cleanly to the shared-context path!
        if (mounted == null || tl == null) {
            if (mountedHere && tl != null) {
                tl.set(prevMounted);
            }
            if (fallbackUnbound != null) {
                executeUnboundActionOnSharedCtx(state, execLevel, fallbackUnbound);
            } else if (chain != null) {
                executeContextChainOnSharedCtx(state, execLevel, trimmedCmd, chain);
            } else {
                executeContextChainOnSharedCtx(state, execLevel, trimmedCmd, new ContextChain<>(List.of(), topCtx));
            }
            return;
        }
        if (mounted != null && mounted.tracer() != null) {
            if (mountedHere) {
                tl.set(prevMounted);
            }
            if (fallbackUnbound != null) {
                executeUnboundActionOnSharedCtx(state, execLevel, fallbackUnbound);
            } else if (chain != null) {
                executeContextChainOnSharedCtx(state, execLevel, trimmedCmd, chain);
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
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv);
        if (!canUseAllNodes(topCtx, permSrc != null ? permSrc : css)) {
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

    // ---- ExecutionContext Accessor + Headless JUnit Reflection Fallback ----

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

    @SuppressWarnings("unchecked")
    @Nullable
    private static List<CommandQueueEntry<CommandSourceStack>> ecGetNewTopCommands(ExecutionContext<CommandSourceStack> ctx) {
        if (ctx instanceof AccessorExecutionContext acc) {
            return (List<CommandQueueEntry<CommandSourceStack>>) (List<?>) acc.mcfjit$getNewTopCommands();
        }
        if (EC_NEW_TOP_COMMANDS_FIELD != null) {
            try {
                return (List<CommandQueueEntry<CommandSourceStack>>) EC_NEW_TOP_COMMANDS_FIELD.get(ctx);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    private static int ecGetCommandQuota(ExecutionContext<?> ctx) {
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

    private static void ecSetCommandQuota(ExecutionContext<?> ctx, int quota) {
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

    private static void executeUnboundActionOnSharedCtx(
            JitExecState state, ServerLevel execLevel, UnboundEntryAction<CommandSourceStack> action
    ) {
        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        StepFrameState step = getStepFrameState(state);
        CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
        executeEntryActionWithWatermark(execLevel, state, step, action.bind(css));
    }

    private static void executeContextChainOnSharedCtx(
            JitExecState state, ServerLevel execLevel, String cmdInput, ContextChain<CommandSourceStack> chain
    ) {
        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        StepFrameState step = getStepFrameState(state);
        CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
        executeEntryActionWithWatermark(execLevel, state, step, new BuildContexts.TopLevel<>(cmdInput, chain, css));
    }

    /**
     * Zero-lambda, zero-Frame-allocation watermark drain for a single {@link EntryAction} on the
     * shared {@link ExecutionContext} (Fix 4). Reuses {@link StepFrameState#frameForDepth(int)}
     * and fast-paths already-mounted {@code state.executionContext} without redundant ThreadLocal
     * writes or {@code ServerJitManager.resolve} lookups.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void executeEntryActionWithWatermark(
            ServerLevel level,
            JitExecState state,
            StepFrameState step,
            EntryAction<CommandSourceStack> entryAction
    ) {
        ExecutionContext<CommandSourceStack> shared;
        boolean closeLocally = false;
        if (state.executionContext instanceof ExecutionContext<?> existing) {
            shared = (ExecutionContext<CommandSourceStack>) existing;
        } else {
            ExecutionContext<CommandSourceStack> mounted = ServerJitManager.currentVanillaExecutionContext();
            if (mounted != null) {
                shared = mounted;
                state.executionContext = shared;
            } else {
                ServerJitManager mgr = ServerJitManager.resolve(state, level);
                if (mgr != null && mgr.isActiveState(state)) {
                    shared = mgr.acquireOwnedSharedContext(state, level);
                } else {
                    shared = createExecutionContext(level, state);
                    closeLocally = true;
                }
            }
        }

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> prevMounted = tl != null ? tl.get() : null;
        boolean mountedHere = (tl != null && prevMounted != shared);
        if (mountedHere) {
            tl.set(shared);
        }

        try {
            if (shared instanceof AccessorExecutionContext acc) {
                // Under strictQuota=true, the compiled QuotaCheck already deducted 1 quota for this top-level
                // bridged command; supply remainingQuota + 1 so Vanilla's incrementCost() consumes that 1
                // while nested/forked sub-commands draw from state.remainingQuota (exact 1x deduction!).
                int initialQuota = state.strictQuota
                        ? Math.max(1, state.remainingQuota + 1)
                        : Math.max(0, state.remainingQuota);
                acc.mcfjit$setCommandQuota(initialQuota);

                Deque<CommandQueueEntry<CommandSourceStack>> queue = (Deque) acc.mcfjit$getCommandQueue();
                List<CommandQueueEntry<CommandSourceStack>> newTop = (List) acc.mcfjit$getNewTopCommands();
                int savedDepth = acc.mcfjit$getCurrentFrameDepth();
                int stepDepth = Math.max(1, savedDepth + 1);
                int watermark = queue.size();

                List<CommandQueueEntry<CommandSourceStack>> savedNewTop = null;
                if (!newTop.isEmpty()) {
                    savedNewTop = new ArrayList<>(newTop);
                    newTop.clear();
                }

                acc.mcfjit$setCurrentFrameDepth(stepDepth);
                try {
                    step.reset(shared, stepDepth);
                    Frame realFrame = step.frameForDepth(stepDepth);
                    shared.queueNext(new CommandQueueEntry<>(realFrame, entryAction));
                    acc.mcfjit$pushNewCommands();

                    while (queue.size() > watermark) {
                        if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                            while (queue.size() > watermark) {
                                queue.pollFirst();
                            }
                            newTop.clear();
                            break;
                        }
                        CommandQueueEntry<CommandSourceStack> entry = queue.pollFirst();
                        if (entry == null) break;
                        acc.mcfjit$setCurrentFrameDepth(entry.frame().depth());
                        entry.execute(shared);
                        if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                            while (queue.size() > watermark) {
                                queue.pollFirst();
                            }
                            newTop.clear();
                            break;
                        }
                        acc.mcfjit$pushNewCommands();
                    }
                } finally {
                    acc.mcfjit$setCurrentFrameDepth(savedDepth);
                    if (savedNewTop != null) {
                        newTop.addAll(savedNewTop);
                    }
                    state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
                }
            } else {
                step.reset(shared, 1);
                shared.queueNext(new CommandQueueEntry<>(step.frameForDepth(1), entryAction));
                shared.runCommandQueue();
            }
        } finally {
            step.clearActive();
            if (mountedHere) {
                tl.set(prevMounted);
            }
            if (closeLocally) {
                shared.close();
            }
        }
        state.invalidateCssCache();
        state.lastSuccess = step.lastSuccess;
        state.lastResult = step.lastResult;
        if (step.didReturn) {
            state.hasReturned = true;
            state.returnSuccess = step.returnSuccess;
            state.returnValue = step.returnValue;
        }
    }

    private static StepFrameState getStepFrameState(JitExecState state) {
        if (state.reusableResultCallback instanceof StepFrameState sfs) {
            return sfs;
        }
        StepFrameState sfs = new StepFrameState();
        state.reusableResultCallback = sfs;
        return sfs;
    }

    private static CommandSourceStack materializeSourceForStep(
            JitExecState state, ServerLevel execLevel, CommandResultCallback cb
    ) {
        return materializeSource(
                state, execLevel, (Entity) state.matExecutor,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, cb);
    }

    /**
     * Runs one Vanilla command step using the shared {@link ExecutionContext} and reusable
     * {@link StepFrameState} with watermark queue draining (ADR-2):
     * <ul>
     *   <li>Zero per-command {@code new ExecutionContext}, zero 5-array/closure allocations!</li>
     *   <li>Sets {@code stepDepth = Math.max(1, savedFrameDepth + 1)} so nested callbacks
     *       calling {@code return} NEVER trigger {@code commandQueue::clear} on outer commands!</li>
     *   <li>Drains ONLY entries pushed above the entry watermark (including advancement rewards
     *       and sub-functions queued during this step) before returning to JIT bytecode!</li>
     * </ul>
     */
    private static void runStepWithWatermarkDrain(
            ServerLevel level,
            JitExecState state,
            StepFrameState step,
            BiConsumer<ExecutionContext<CommandSourceStack>, Frame> enqueuer
    ) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        runOnSharedExecutionContext(level, state, (ctx, stepFrame) -> {
            step.reset(ctx, stepFrame.depth());
            Frame realFrame = new Frame(stepFrame.depth(), step.returnCallback, step.frameControl);
            enqueuer.accept(ctx, realFrame);
        });
        step.clearActive();
        state.invalidateCssCache();
        state.lastSuccess = step.lastSuccess;
        state.lastResult = step.lastResult;
        if (step.didReturn) {
            state.hasReturned = true;
            state.returnSuccess = step.returnSuccess;
            state.returnValue = step.returnValue;
        }
    }

    /**
     * Executes {@code action} on the shared {@link ExecutionContext} using watermark draining when
     * Mixin {@link AccessorExecutionContext} is active, or falls back cleanly to a fresh context
     * in non-Mixin JUnit environments.
     */
    @SuppressWarnings("unchecked")
    public static void runOnSharedExecutionContext(
            ServerLevel level,
            JitExecState state,
            BiConsumer<ExecutionContext<CommandSourceStack>, Frame> action
    ) {
        if (state != null && state.remainingQuota <= 0) {
            return;
        }

        // Resolve or lazily acquire a shared ExecutionContext for this top-level execution tree
        ExecutionContext<CommandSourceStack> shared = null;
        boolean closeLocally = false;
        if (state != null && state.executionContext instanceof ExecutionContext<?> existing) {
            shared = (ExecutionContext<CommandSourceStack>) existing;
        }
        if (shared == null) {
            ExecutionContext<CommandSourceStack> mounted = ServerJitManager.currentVanillaExecutionContext();
            if (mounted != null) {
                shared = mounted;
                if (state != null) state.executionContext = shared;
            }
        }
        if (shared == null) {
            ServerJitManager mgr = ServerJitManager.resolve(state, level);
            if (mgr != null && state != null && mgr.isActiveState(state)) {
                shared = mgr.acquireOwnedSharedContext(state, level);
            } else {
                shared = createExecutionContext(level, state);
                closeLocally = true;
            }
        }

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> prevMounted = tl != null ? tl.get() : null;
        if (tl != null && prevMounted != shared) {
            tl.set(shared);
        }

        try {
            if (shared instanceof AccessorExecutionContext acc) {
                drainWithWatermark(shared, acc, state, action);
            } else {
                // Non-Mixin JUnit fallback: run directly on the fresh ExecutionContext
                Frame topFrame = new Frame(1, CommandResultCallback.EMPTY, () -> {});
                action.accept(shared, topFrame);
                shared.runCommandQueue();
            }
        } finally {
            if (tl != null && prevMounted != shared) {
                tl.set(prevMounted);
            }
            if (closeLocally) {
                shared.close();
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void drainWithWatermark(
            ExecutionContext<CommandSourceStack> ctx,
            AccessorExecutionContext acc,
            @Nullable JitExecState state,
            BiConsumer<ExecutionContext<CommandSourceStack>, Frame> action
    ) {
        if (state != null) {
            acc.mcfjit$setCommandQuota(Math.max(0, state.remainingQuota));
        }

        Deque<CommandQueueEntry<CommandSourceStack>> queue = (Deque) acc.mcfjit$getCommandQueue();
        List<CommandQueueEntry<CommandSourceStack>> newTop = (List) acc.mcfjit$getNewTopCommands();
        int savedDepth = acc.mcfjit$getCurrentFrameDepth();
        int stepDepth = Math.max(1, savedDepth + 1);
        int watermark = queue.size();

        // Preserve any pending newTop entries belonging to an outer Vanilla frame
        List<CommandQueueEntry<CommandSourceStack>> savedNewTop = null;
        if (!newTop.isEmpty()) {
            savedNewTop = new ArrayList<>(newTop);
            newTop.clear();
        }

        // CRITICAL: set currentFrameDepth = stepDepth (>= 1) BEFORE executing so createTopFrame
        // uses frameControlForDepth(stepDepth) instead of commandQueue::clear!
        acc.mcfjit$setCurrentFrameDepth(stepDepth);
        try {
            Frame stepFrame = new Frame(stepDepth, CommandResultCallback.EMPTY, ctx.frameControlForDepth(stepDepth));
            action.accept(ctx, stepFrame);
            acc.mcfjit$pushNewCommands();

            while (queue.size() > watermark) {
                if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                    // Discard only entries belonging to this step above the outer watermark (never loop on quota <= 0!)
                    while (queue.size() > watermark) {
                        queue.pollFirst();
                    }
                    newTop.clear();
                    break;
                }
                CommandQueueEntry<CommandSourceStack> entry = queue.pollFirst();
                if (entry == null) break;
                acc.mcfjit$setCurrentFrameDepth(entry.frame().depth());
                entry.execute(ctx);
                if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                    // Discard only entries belonging to this step above the outer watermark
                    while (queue.size() > watermark) {
                        queue.pollFirst();
                    }
                    newTop.clear();
                    break;
                }
                acc.mcfjit$pushNewCommands();
            }
        } finally {
            acc.mcfjit$setCurrentFrameDepth(savedDepth);
            if (savedNewTop != null) {
                newTop.addAll(savedNewTop);
            }
            if (state != null) {
                state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
            }
        }
    }

    /**
     * Drains any residual queued entries on a lazily-owned {@link ExecutionContext} before closing it,
     * mounting it strictly on {@code Commands.CURRENT_EXECUTION_CONTEXT} for the duration of the drain
     * and restoring the previous value in {@code finally}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void drainResidualOwnedContext(
            ExecutionContext<CommandSourceStack> owned,
            @Nullable JitExecState state
    ) {
        if (owned == null) return;
        boolean hasWork;
        if (owned instanceof AccessorExecutionContext acc) {
            Deque<?> queue = acc.mcfjit$getCommandQueue();
            List<?> newTop = acc.mcfjit$getNewTopCommands();
            hasWork = (queue != null && !queue.isEmpty()) || (newTop != null && !newTop.isEmpty());
        } else {
            hasWork = true;
        }
        if (!hasWork) {
            if (state != null && owned instanceof AccessorExecutionContext acc) {
                state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
            }
            return;
        }

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> prevMounted = tl != null ? tl.get() : null;
        if (tl != null && prevMounted != owned) {
            tl.set(owned);
        }

        try {
            if (owned instanceof AccessorExecutionContext acc) {
                if (state != null) {
                    acc.mcfjit$setCommandQuota(Math.max(0, state.remainingQuota));
                }
                acc.mcfjit$pushNewCommands();
                Deque<CommandQueueEntry<CommandSourceStack>> queue = (Deque) acc.mcfjit$getCommandQueue();
                List<CommandQueueEntry<CommandSourceStack>> newTop = (List) acc.mcfjit$getNewTopCommands();
                while (!queue.isEmpty()) {
                    if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                        queue.clear();
                        newTop.clear();
                        break;
                    }
                    CommandQueueEntry<CommandSourceStack> entry = queue.pollFirst();
                    if (entry == null) break;
                    acc.mcfjit$setCurrentFrameDepth(entry.frame().depth());
                    entry.execute(owned);
                    if (acc.mcfjit$getCommandQuota() <= 0 || acc.mcfjit$isQueueOverflow()) {
                        queue.clear();
                        newTop.clear();
                        break;
                    }
                    acc.mcfjit$pushNewCommands();
                }
            } else {
                owned.runCommandQueue();
            }
        } finally {
            if (state != null && owned instanceof AccessorExecutionContext acc) {
                state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
            }
            if (tl != null && prevMounted != owned) {
                tl.set(prevMounted);
            }
        }
    }

    private static volatile Field COMMANDS_CURRENT_EXEC_CTX_FIELD;
    private static volatile boolean COMMANDS_CURRENT_EXEC_CTX_INIT;

    @SuppressWarnings("unchecked")
    @Nullable
    static ThreadLocal<ExecutionContext<CommandSourceStack>> getCurrentExecutionContextThreadLocal() {
        try {
            return AccessorCommands.mcfjit$getCurrentExecutionContext();
        } catch (AssertionError ignored) {
            // Non-Mixin JUnit test fallback ONLY
            if (!COMMANDS_CURRENT_EXEC_CTX_INIT) {
                try {
                    Field f = Commands.class.getDeclaredField("CURRENT_EXECUTION_CONTEXT");
                    f.setAccessible(true);
                    COMMANDS_CURRENT_EXEC_CTX_FIELD = f;
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) throw vme;
                    COMMANDS_CURRENT_EXEC_CTX_FIELD = null;
                }
                COMMANDS_CURRENT_EXEC_CTX_INIT = true;
            }
            Field f = COMMANDS_CURRENT_EXEC_CTX_FIELD;
            if (f != null) {
                try {
                    return (ThreadLocal<ExecutionContext<CommandSourceStack>>) f.get(null);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) throw vme;
                }
            }
            return null;
        }
    }

    /**
     * Backwards-compatible synchronous execution helper used by sub-function fallbacks and tests.
     * Reuses the shared {@link ExecutionContext} with watermark draining when mounted; otherwise
     * runs in a scoped fresh context and syncs remaining quota back to {@code state}.
     */
    public static void runSynchronouslyInFreshContext(
            ServerLevel level,
            JitExecState state,
            Consumer<ExecutionContext<CommandSourceStack>> action
    ) {
        if (state != null && state.remainingQuota <= 0) {
            return;
        }
        if (state != null && state.executionContext instanceof ExecutionContext<?> ctx
                && ctx instanceof AccessorExecutionContext) {
            runOnSharedExecutionContext(level, state, (shared, ignoredFrame) -> action.accept(shared));
            return;
        }

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = getCurrentExecutionContextThreadLocal();
        ExecutionContext<CommandSourceStack> saved = tl != null ? tl.get() : null;
        try (ExecutionContext<CommandSourceStack> fresh = createExecutionContext(level, state)) {
            if (tl != null) tl.set(fresh);
            try {
                action.accept(fresh);
                fresh.runCommandQueue();
            } finally {
                if (state != null && fresh instanceof AccessorExecutionContext acc) {
                    state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
                }
            }
        } finally {
            if (tl != null) tl.set(saved);
        }
    }

    static ExecutionContext<CommandSourceStack> createExecutionContext(
            @Nullable ServerLevel level, @Nullable JitExecState state
    ) {
        int maxSeq;
        int maxForks;
        if (state != null) {
            maxSeq = Math.max(1, state.strictQuota ? state.remainingQuota + 1 : state.remainingQuota);
            maxForks = Math.max(0, state.forkLimit > 0 ? state.forkLimit : state.remainingForks);
        } else if (level != null) {
            //? if >=1.21.11 {
            maxSeq = Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH));
            maxForks = Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_FORKS));
            //? } else {
            //maxSeq = Math.max(1, level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH));
            //maxForks = Math.max(1, level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_FORK_COUNT));
            //? }
        } else {
            maxSeq = 65536;
            maxForks = 65536;
        }
        //? if >=1.21.2 {
        return new ExecutionContext<>(maxSeq, maxForks, Profiler.get());
        //? } else {
        //net.minecraft.util.profiling.ProfilerFiller prof = InactiveProfiler.INSTANCE;
        //if (level != null) {
        //    try {
        //        net.minecraft.util.profiling.ProfilerFiller lp = level.getProfiler();
        //        if (lp != null) prof = lp;
        //    } catch (NullPointerException ignored) {}
        //}
        //return new ExecutionContext<>(maxSeq, maxForks, prof);
        //? }
    }

    private static ContextChain<CommandSourceStack> parseCommandChain(
            CommandDispatcher<CommandSourceStack> dispatcher,
            MinecraftServer server,
            String cmd
    ) {
        try {
            CommandSourceStack compSource = createFunctionCompileSource(server);
            return compSource != null ? parseCommandChainForSource(dispatcher, compSource, cmd) : null;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            return null;
        }
    }

    private static ContextChain<CommandSourceStack> parseCommandChainForSource(
            CommandDispatcher<CommandSourceStack> dispatcher,
            CommandSourceStack compSource,
            String cmd
    ) {
        try {
            ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, compSource);
            if (Commands.getParseException(parsed) != null) return null;
            return ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElse(null);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            return null;
        }
    }

    // =========================================================================
    // 6. CommandSourceStack MATERIALIZATION (ADR-2 baseSource PRESERVATION!)
    // =========================================================================

    private static CommandSourceStack getOrMaterializeDirectCss(
            JitExecState state, ServerLevel execLevel, Entity exec
    ) {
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
        CommandSourceStack css = materializeSource(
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
     * Materializes a {@link CommandSourceStack} for the current 5D execution context, deriving
     * incrementally from {@link JitExecState#baseSource} whenever present so caller permissions,
     * {@link CommandSource}, {@code silent} flag, signing context, and chat chainer are preserved!
     */
    public static CommandSourceStack materializeSource(
            @Nullable JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable CommandResultCallback callback
    ) {
        ServerLevel actualLevel = level;
        EntityAnchorArgument.Anchor wantAnchor = (anchorFlags & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        CommandResultCallback wantCb = callback != null ? callback : CommandResultCallback.EMPTY;

        if (state != null && state.baseSource instanceof CommandSourceStack base) {
            // Guard Vanilla CommandSourceStack.withEntity(null) NPE when base had an entity but exec is null
            if (exec != null || base.getEntity() == null) {
                boolean diffLevel = actualLevel != null && base.getLevel() != actualLevel;
                boolean diffEntity = exec != null && base.getEntity() != exec;
                Vec3 basePos = base.getPosition();
                boolean diffPos = basePos == null || basePos.x != x || basePos.y != y || basePos.z != z;
                Vec2 baseRot = base.getRotation();
                boolean diffRot = baseRot == null || baseRot.x != pitch || baseRot.y != yaw;
                boolean diffAnchor = base.getAnchor() != wantAnchor;
                boolean diffCb = base.callback() != wantCb && !Objects.equals(base.callback(), wantCb);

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
                    return base.withCallback(wantCb);
                }

                // Single-allocation CommandSourceStack construction (Battle C2):
                // Also handles diffLevel without Vanilla withLevel()'s teleportation-scale position drift!
                ServerLevel finalLevel = diffLevel ? actualLevel : base.getLevel();
                Entity finalEntity = diffEntity ? exec : base.getEntity();
                Vec3 finalPos = diffPos ? new Vec3(x, y, z) : basePos;
                Vec2 finalRot = diffRot ? new Vec2(pitch, yaw) : baseRot;
                CommandSourceStack single = constructSingleAllocSource(
                        base, finalLevel, finalEntity, finalPos, finalRot, wantAnchor, wantCb, diffEntity);
                if (single != null) {
                    return single;
                }

                // Fallback (only if neither Mixin nor headless reflection is available)
                CommandSourceStack css = base;
                if (diffLevel) css = css.withLevel(actualLevel);
                if (diffEntity) css = css.withEntity(exec);
                Vec3 curPos = css.getPosition();
                if (curPos == null || curPos.x != x || curPos.y != y || curPos.z != z) {
                    css = css.withPosition(finalPos);
                }
                if (diffRot) css = css.withRotation(finalRot);
                if (diffAnchor) css = css.withAnchor(wantAnchor);
                if (diffCb) css = css.withCallback(wantCb);
                return css;
            }
            // Rare synthetic case: base had an entity, exec is explicitly null -> preserve permissions & silent flag
            CommandSourceStack fresh = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(x, y, z),
                    new Vec2(pitch, yaw),
                    actualLevel,
                    //? if >=1.21.11 {
                    base.permissions(),
                    //? } else {
                    //base.hasPermission(4) ? 4 : (base.hasPermission(3) ? 3 : (base.hasPermission(2) ? 2 : (base.hasPermission(1) ? 1 : 0))),
                    //? }
                    "Server",
                    Component.literal("Server"),
                    actualLevel != null ? actualLevel.getServer() : base.getServer(),
                    null
            );
            if (base.isSilent()) fresh = fresh.withSuppressedOutput();
            if (wantAnchor == EntityAnchorArgument.Anchor.EYES) fresh = fresh.withAnchor(wantAnchor);
            if (wantCb != CommandResultCallback.EMPTY) fresh = fresh.withCallback(wantCb);
            return fresh;
        }

        String textName = exec != null ? exec.getScoreboardName() : "Server";
        Component displayName = exec != null ? exec.getDisplayName() : Component.literal("Server");
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(x, y, z),
                new Vec2(pitch, yaw),
                actualLevel,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.GAMEMASTER,
                //? } else {
                //Commands.LEVEL_GAMEMASTERS,
                //? }
                textName,
                displayName,
                actualLevel != null ? actualLevel.getServer() : null,
                exec
        ).withSuppressedOutput();
        if (wantAnchor == EntityAnchorArgument.Anchor.EYES) {
            css = css.withAnchor(EntityAnchorArgument.Anchor.EYES);
        }
        if (wantCb != CommandResultCallback.EMPTY) {
            css = css.withCallback(wantCb);
        }
        return css;
    }

    static ServerLevel resolveMaterializedLevel(JitExecState state, ServerLevel fallback) {
        if (state != null && state.matLevel instanceof ServerLevel sl) {
            return sl;
        }
        return fallback;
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
        // Exact Vanilla withEntity(Entity) textName & displayName semantics:
        // >=1.21.11 uses entity.getPlainTextName(), <1.21.11 uses entity.getName().getString().
        //? if >=1.21.11 {
        String textName = entityChanged ? finalEntity.getPlainTextName() : base.getTextName();
        //? } else {
        //String textName = entityChanged ? finalEntity.getName().getString() : base.getTextName();
        //? }
        Component displayName = entityChanged ? finalEntity.getDisplayName() : base.getDisplayName();

        if ((Object) base instanceof AccessorCommandSourceStack acc) {
            //? if >=1.21.11 {
            return AccessorCommandSourceStack.mcfjit$create(
                    acc.mcfjit$getSource(),
                    finalPos,
                    finalRot,
                    finalLevel,
                    base.permissions(),
                    textName,
                    displayName,
                    base.getServer(),
                    finalEntity,
                    base.isSilent(),
                    wantCb,
                    wantAnchor,
                    base.getSigningContext(),
                    base.getChatMessageChainer()
            );
            //? } else {
            //return AccessorCommandSourceStack.mcfjit$create(
            //        acc.mcfjit$getSource(),
            //        finalPos,
            //        finalRot,
            //        finalLevel,
            //        acc.mcfjit$getPermissionLevel(),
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
            //? if >=1.21.11 {
            return ctor.newInstance(
                    src,
                    finalPos,
                    finalRot,
                    finalLevel,
                    base.permissions(),
                    textName,
                    displayName,
                    base.getServer(),
                    finalEntity,
                    base.isSilent(),
                    wantCb,
                    wantAnchor,
                    base.getSigningContext(),
                    base.getChatMessageChainer()
            );
            //? } else {
            //Field permField = CSS_PERM_LEVEL_FIELD;
            //if (permField == null) return null;
            //return ctor.newInstance(
            //        src,
            //        finalPos,
            //        finalRot,
            //        finalLevel,
            //        permField.getInt(base),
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
    //? if <1.21.11 {
    //private static final Field CSS_PERM_LEVEL_FIELD = declaredField(CommandSourceStack.class, "permissionLevel");
    //? }
    private static final Constructor<CommandSourceStack> CSS_FULL_CTOR = findCssFullConstructor();

    @Nullable
    private static Constructor<CommandSourceStack> findCssFullConstructor() {
        try {
            //? if >=1.21.11 {
            Constructor<CommandSourceStack> c = CommandSourceStack.class.getDeclaredConstructor(
                    CommandSource.class, Vec3.class, Vec2.class, ServerLevel.class,
                    PermissionSet.class, String.class, Component.class, MinecraftServer.class,
                    Entity.class, boolean.class, CommandResultCallback.class,
                    EntityAnchorArgument.Anchor.class, CommandSigningContext.class, TaskChainer.class
            );
            //? } else {
            //Constructor<CommandSourceStack> c = CommandSourceStack.class.getDeclaredConstructor(
            //        CommandSource.class, Vec3.class, Vec2.class, ServerLevel.class,
            //        int.class, String.class, Component.class, MinecraftServer.class,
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
}
