package com.mcfjit.fabric12111;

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
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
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
import net.minecraft.server.permissions.Permissions;
//? }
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

import java.lang.reflect.Field;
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

    /**
     * Explicit allowlist of provably non-reentrant Vanilla leaf command roots safe for direct
     * {@link Command#run} execution without queueing onto {@link ExecutionContext}.
     */
    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "playsound", "random", "rotate",
            "say", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "time", "title", "tm", "w", "waypoint", "weather", "worldborder"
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
     * stored in {@link JitExecState#reusableResultCallback} (ADR-2).
     */
    static final class StepFrameState {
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
    }

    /** Pre-linked compile-time metadata for plain {@link VanillaCommandPayload} (zero per-call trim/lookup!). */
    static final class LinkedVanillaAction {
        final String trimmedCmd;
        @Nullable final UnboundEntryAction<CommandSourceStack> origUnboundAction;
        @Nullable final ContextChain<CommandSourceStack> chain;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
        @Nullable final CommandContext<CommandSourceStack> directTopCtx;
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
            if (cmd != null && !(cmd instanceof CustomCommandExecutor<?>) && DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
                this.directLeafCmd = cmd;
                this.directTopCtx = top;
                this.isDirectLeaf = true;
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.isDirectLeaf = false;
            }
        }
    }

    private record BoundCache(
            List<String> fnParams,
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound
    ) {}

    /**
     * Pre-linked compile-time carrier for parametric {@link VanillaCommandPayload} (Layer 3):
     * resolves each {@link com.mcfjit.frontend.template.ArgBinder}'s macro parameter slot indices
     * once per function parameter list so hot execution binds directly from {@code macroArgs[slot]}
     * with zero {@code HashMap}, zero {@code MacroArgMapView}, and (for direct-leaf commands) zero
     * {@code ContextChain} allocation at arbitrary argument cardinality.
     */
    static final class LinkedTemplateAction {
        @Nullable final TemplateContextChain<CommandSourceStack> tc;
        final String trimmedTemplate;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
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
            Command<CommandSourceStack> leafCmd = (tc != null && tc.modifierStages().isEmpty())
                    ? tc.executableStage().command() : null;
            if (leafCmd != null && !(leafCmd instanceof CustomCommandExecutor<?>)
                    && DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
                this.directLeafCmd = leafCmd;
                this.isDirectLeafSafe = true;
            } else {
                this.directLeafCmd = null;
                this.isDirectLeafSafe = false;
            }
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

    /**
     * Compile-time {@code ConstPool} linker hook: wraps static {@link VanillaCommandPayload}
     * constants once at hidden-class load time so hot dispatch performs zero map lookups and
     * zero string trimming.
     */
    static Object linkConstPoolEntry(Object entry) {
        if (entry instanceof VanillaCommandPayload payload) {
            return payload.isTemplate() ? new LinkedTemplateAction(payload) : new LinkedVanillaAction(payload);
        }
        return entry;
    }

    static final class CachedCommandEntry {
        final String trimmedCmd;
        final ContextChain<CommandSourceStack> chain;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;

        CachedCommandEntry(String trimmedCmd, ContextChain<CommandSourceStack> chain) {
            this.trimmedCmd = trimmedCmd;
            this.chain = chain;
            String root = firstCommandToken(trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            CommandContext<CommandSourceStack> top = (chain != null
                    && chain.getStage() == ContextChain.Stage.EXECUTE
                    && chain.nextStage() == null)
                    ? chain.getTopContext() : null;
            Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
            if (cmd != null && !(cmd instanceof CustomCommandExecutor<?>) && DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
                this.directLeafCmd = cmd;
                this.directTopCtx = top;
                this.isDirectLeaf = true;
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.isDirectLeaf = false;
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
            }
        }
        return out;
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
        if (la.isDirectLeaf) {
            executeDirectLeaf(state, execLevel, la.directLeafCmd, la.directTopCtx, la.mayMutateCss);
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
     */
    private static boolean executeBoundTemplateFastOnly(
            JitExecState state,
            ServerLevel execLevel,
            LinkedTemplateAction lta,
            TemplateContextChain.BoundTemplate<CommandSourceStack> bound,
            Object[] macroArgs
    ) {
        if (lta.isDirectLeafSafe) {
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

        StepFrameState step = getStepFrameState(state);
        CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
        ContextChain<CommandSourceStack> chain = bound.instantiateIndexed(css, macroArgs, DEFAULT_UNPACKER);
        if (chain == null) {
            return false;
        }
        executeContextChainOnSharedCtx(state, execLevel, lta.trimmedTemplate, chain);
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
        Entity exec = (Entity) state.matExecutor;
        CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
        int[] structSlots = poly.resolveStructuralParamSlots(fnParams);
        Optional<TemplateContextChain<CommandSourceStack>> specialized =
                poly.lookupOrSpecializeIndexed(macroArgs, structSlots, css, DEFAULT_UNPACKER, null);
        if (specialized.isEmpty()) {
            return false;
        }
        TemplateContextChain<CommandSourceStack> tc = specialized.get();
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
        ContextChain<CommandSourceStack> chain;
        if (state != null && state.baseSource instanceof CommandSourceStack base && !hasGamemasterPerm(base)) {
            chain = parseCommandChainForSource(server.getCommands().getDispatcher(), base, cmd);
        } else {
            chain = parseCommandChain(server.getCommands().getDispatcher(), server, cmd);
        }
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
            boolean lastRetSucc = false;
            int lastRetVal = 0;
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
                    lastRetSucc = state.returnSuccess;
                    lastRetVal = state.returnValue;
                }
            }
            state.hasReturned = anyRet;
            state.returnSuccess = anyRet && lastRetSucc;
            state.returnValue = anyRet ? lastRetVal : 0;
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
                    desc.argEntityTarget(), execLevel, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams);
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
            if (be != null) {
                CompoundTag btag = be.saveWithFullMetadata(execLevel.registryAccess());
                CompiledPath p = desc.argBlockPath() == null ? CompiledPath.ROOT : desc.argBlockPath();
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
            }
        }
        if (boundArgVals != null) {
            List<String> boundNames = desc.boundArgNames();
            for (int i = 0; i < boundNames.size() && i < boundArgVals.length; i++) {
                Object v = boundArgVals[i];
                if (v != null) {
                    argTag.put(boundNames.get(i), NbtRuntimeOps.javaToMcTag(v));
                }
            }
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

        CompoundTag argTag = new CompoundTag();
        if (desc.argStorageNs() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(caches.toMcId(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, root,
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath(),
                    callerArgs, callerParams);
            if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec,
                    state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
            }
        }
        if (desc.argBlockPos() != null) {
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
            if (be != null) {
                CompoundTag btag = be.saveWithFullMetadata(execLevel.registryAccess());
                CompiledPath p = desc.argBlockPath() == null ? CompiledPath.ROOT : desc.argBlockPath();
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p, callerArgs, callerParams);
                if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
            }
        }
        if (boundArgVals != null) {
            List<String> boundNames = desc.boundArgNames();
            for (int i = 0; i < boundNames.size() && i < boundArgVals.length; i++) {
                Object v = boundArgVals[i];
                if (v != null) {
                    argTag.put(boundNames.get(i), NbtRuntimeOps.javaToMcTag(v));
                }
            }
        }
        mgr.invokeTagWithMacroArgs(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, argTag);
        state.invalidateBlockCache();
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
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MinecraftServer server = execLevel.getServer();
        Optional<PolymorphicMacroCache<CommandSourceStack>> optPoly = caches.polyMacroCaches.get(rawTemplate);
        if (optPoly == null) {
            optPoly = caches.polyMacroCaches.computeIfAbsent(rawTemplate, tpl -> {
                try {
                    CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
                    CommandSourceStack compileSrc = server.getFunctions().getGameLoopSender();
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
            LinkedTemplateAction directLta = caches.templateActionCache.get(rawTemplate);
            if (directLta == null) {
                directLta = caches.templateActionCache.computeIfAbsent(rawTemplate, tpl -> {
                    try {
                        CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
                        CommandSourceStack compileSrc = server.getFunctions().getGameLoopSender();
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
        CachedCommandEntry entry = lookupOrParseCommand(execLevel.getServer(), cmd, false);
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
        CachedCommandEntry entry = lookupOrParseCommand(execLevel.getServer(), cmd, useMacroCache);
        executeCachedEntry(state, execLevel, entry);
    }

    private static CachedCommandEntry lookupOrParseCommand(
            MinecraftServer server, String cmd, boolean useMacroCache
    ) {
        if (server == null) return null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forServer(server);
        var cache = useMacroCache ? caches.macroCommands : caches.opaqueCommands;
        CachedCommandEntry entry = cache.get(cmd);
        if (entry != null) {
            return entry;
        }
        ContextChain<CommandSourceStack> chain = parseCommandChain(server.getCommands().getDispatcher(), server, cmd);
        if (chain == null) {
            return null;
        }
        entry = new CachedCommandEntry(cmd, chain);
        cache.put(cmd, entry);
        return entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (entry.isDirectLeaf) {
            executeDirectLeaf(state, execLevel, entry.directLeafCmd, entry.directTopCtx, entry.mayMutateCss);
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
        String root = firstCommandToken(trimmedCmd);
        if (!DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
            return false;
        }
        CommandContext<CommandSourceStack> top = chain.getTopContext();
        Command<CommandSourceStack> cmd = top.getCommand();
        if (cmd == null || cmd instanceof CustomCommandExecutor<?>) {
            return false;
        }
        boolean mayMutateCss = "team".equals(root) || "data".equals(root);
        executeDirectLeaf(state, execLevel, cmd, top, mayMutateCss);
        return true;
    }

    private static void executeDirectLeaf(
            JitExecState state,
            ServerLevel execLevel,
            Command<CommandSourceStack> leafCmd,
            CommandContext<CommandSourceStack> topCtx,
            boolean mayMutateCss
    ) {
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }
        Entity exec = (Entity) state.matExecutor;
        CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
        try {
            int result = leafCmd.run(topCtx.copyFor(css));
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
        //return new ExecutionContext<>(maxSeq, maxForks, level != null ? level.getProfiler() : InactiveProfiler.INSTANCE);
        //? }
    }

    private static ContextChain<CommandSourceStack> parseCommandChain(
            CommandDispatcher<CommandSourceStack> dispatcher,
            MinecraftServer server,
            String cmd
    ) {
        try {
            return parseCommandChainForSource(dispatcher, server.getFunctions().getGameLoopSender(), cmd);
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
                CommandSourceStack css = base;
                if (actualLevel != null && css.getLevel() != actualLevel) {
                    css = css.withLevel(actualLevel);
                }
                if (exec != null && css.getEntity() != exec) {
                    css = css.withEntity(exec);
                }
                Vec3 curPos = css.getPosition();
                if (curPos == null || curPos.x != x || curPos.y != y || curPos.z != z) {
                    css = css.withPosition(new Vec3(x, y, z));
                }
                Vec2 curRot = css.getRotation();
                if (curRot == null || curRot.x != pitch || curRot.y != yaw) {
                    css = css.withRotation(new Vec2(pitch, yaw));
                }
                if (css.getAnchor() != wantAnchor) {
                    css = css.withAnchor(wantAnchor);
                }
                if (css.callback() != wantCb) {
                    css = css.withCallback(wantCb);
                }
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
}
