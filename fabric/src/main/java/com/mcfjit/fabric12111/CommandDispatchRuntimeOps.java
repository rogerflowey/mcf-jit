package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.fusion.IrPhase2Compiler;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.MacroInlineCache;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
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
import net.minecraft.util.Mth;
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.CommandStorage;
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
 *   <li>Pre-parsed parameterized {@link TemplateContextChain} execution ({@link #invokeTemplateAction})
 *       using zero-{@code HashMap} {@link MacroArgMapView} with single-call Vanilla {@code StringTemplate}
 *       fallback whenever an injection guard trips.</li>
 *   <li>ADR-3 stack-depth trampoline ({@link #invokeHeapQueueFallback}) routing deep non-tail calls
 *       onto Vanilla's iterative heap-backed {@code ExecutionContext} queue at O(1) JVM stack depth.</li>
 *   <li>Bounded server-scoped caches in {@link ServerRuntimeCaches} (zero writes to AST cache slots).</li>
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

    /** Pre-linked compile-time carrier for parametric {@link VanillaCommandPayload} with epoch-validated inline cache. */
    static final class LinkedTemplateAction {
        @Nullable final TemplateContextChain<CommandSourceStack> tc;
        final String rawTemplate;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        volatile TemplateSiteCache siteCache;

        @SuppressWarnings("unchecked")
        LinkedTemplateAction(VanillaCommandPayload payload) {
            this.rawTemplate = payload.rawCommand();
            this.tc = payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc
                    ? (TemplateContextChain<CommandSourceStack>) rawTc : null;
            this.parsedTemplate = this.tc != null ? this.tc.parsedTemplate() : StringTemplateParser.parse(this.rawTemplate);
        }
    }

    /** Pre-linked compile-time carrier for {@link MacroTemplateSlot} with direct Tier-4 &amp; inline cache fields. */
    static final class LinkedMacroSlot {
        final MacroTemplateSlot slot;
        final String normalizedTemplate;
        volatile MacroInlineCache siteCache;
        volatile long siteEpoch;
        volatile Tier4FusedMacroLine<CommandSourceStack> tier4Line;
        volatile long tier4Epoch;
        volatile List<String> tier4FnParams;

        LinkedMacroSlot(MacroTemplateSlot slot) {
            this.slot = slot;
            this.normalizedTemplate = normalizeMacroTemplate(slot.rawTemplate());
        }
    }

    /** Per-callsite 32-entry direct-mapped cache for {@link #invokeTemplateAction}. */
    static final class TemplateSiteCache {
        final long epoch;
        final List<String> fnParams;
        final MacroTemplateSlot slot;
        @Nullable final TemplateContextChain<CommandSourceStack> tc;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        final boolean hasStructuralKind;
        final MacroInlineCache cache = new MacroInlineCache();

        TemplateSiteCache(
                long epoch,
                String rawTemplate,
                List<String> fnParams,
                @Nullable TemplateContextChain<CommandSourceStack> tc,
                StringTemplateParser.ParsedTemplate parsedTemplate
        ) {
            this.epoch = epoch;
            this.fnParams = fnParams;
            this.slot = new MacroTemplateSlot(rawTemplate, fnParams);
            this.tc = tc;
            this.parsedTemplate = parsedTemplate;
            this.hasStructuralKind = this.slot.kind() != MacroTemplateSlot.TemplateKind.GENERAL_COMMAND;
        }
    }

    /**
     * Compile-time {@code ConstPool} linker hook: wraps static {@link VanillaCommandPayload} and
     * {@link MacroTemplateSlot} constants once at hidden-class load time so hot dispatch performs
     * zero map lookups, zero string trimming, and zero per-call cache wrapper allocations.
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

    private record CachedMacroFnTarget(
            ResourceId targetId,
            boolean isTag,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode,
            net.minecraft.resources.Identifier argStorageId,
            CompiledPath argStoragePath,
            CompoundTag inlineArgTag,
            String rawExpanded
    ) {}

    private enum StorageMacroOpType {
        MODIFY_FROM_STORAGE, MODIFY_VALUE, REMOVE, GET, MERGE
    }

    private record CachedStorageOp(
            StorageMacroOpType opType,
            net.minecraft.resources.Identifier dstId,
            CompiledPath dstPath,
            StorageOpKind modifyKind,
            net.minecraft.resources.Identifier srcId,
            CompiledPath srcPath,
            Tag literalValue,
            boolean hasScale,
            double scale
    ) {}

    private enum ScoreMacroOpType {
        SET, ADD, REMOVE, GET, RESET
    }

    private record CachedScoreOp(
            ScoreMacroOpType opType,
            String holder,
            String objective,
            int amount
    ) {}

    record ParsedDataGetEntity(
            boolean supported,
            boolean isPlainSelf,
            SelectorPlan selectorPlan,
            EntitySelector vanillaSelector,
            NbtPathArgument.NbtPath nbtPath,
            boolean hasScale,
            double scale
    ) {
        static final ParsedDataGetEntity UNSUPPORTED =
                new ParsedDataGetEntity(false, false, null, null, null, false, 1.0);
    }

    /** Zero-{@code HashMap} read-only {@link Map} view over `(List<String> paramNames, Object[] macroArgs)`. */
    static final class MacroArgMapView extends AbstractMap<String, Object> {
        private final List<String> paramNames;
        private final Object[] args;

        MacroArgMapView(List<String> paramNames, Object[] args) {
            this.paramNames = paramNames != null ? paramNames : List.of();
            this.args = args;
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String k) || args == null) return null;
            int n = Math.min(paramNames.size(), args.length);
            for (int i = 0; i < n; i++) {
                if (k.equals(paramNames.get(i))) {
                    return args[i];
                }
            }
            return null;
        }

        @Override
        public boolean containsKey(Object key) {
            return get(key) != null;
        }

        @Override
        public int size() {
            return args == null ? 0 : Math.min(paramNames.size(), args.length);
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            int n = size();
            if (n == 0) return Set.of();
            Set<Entry<String, Object>> set = new LinkedHashSet<>(n);
            for (int i = 0; i < n; i++) {
                if (args[i] != null) {
                    set.add(new SimpleImmutableEntry<>(paramNames.get(i), args[i]));
                }
            }
            return set;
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
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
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
                Tag raw = NbtRuntimeOps.readMcTagPath(level, saved, ep);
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
        if (v instanceof EntityRuntimeOps.LinkedTransformation lt) return lt.raw().asInt();
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return NbtRuntimeOps.tagDouble(nt);
        if (v instanceof EntityRuntimeOps.LinkedTransformation lt) return lt.raw().asDouble();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NumericTag nt) return NbtRuntimeOps.tagFloat(nt);
        if (v instanceof EntityRuntimeOps.LinkedTransformation lt) return (float) lt.raw().asDouble();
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

    @Nullable
    private static Object permissionKey(@Nullable JitExecState state) {
        if (state != null && state.baseSource instanceof CommandSourceStack base) {
            //? if >=1.21.11 {
            return base.permissions();
            //? } else {
            //return Integer.valueOf(base.hasPermission(4) ? 4
            //        : (base.hasPermission(3) ? 3
            //        : (base.hasPermission(2) ? 2
            //        : (base.hasPermission(1) ? 1 : 0))));
            //? }
        }
        return null;
    }

    private static boolean hasGamemasterPermission(@Nullable JitExecState state, @Nullable ServerLevel execLevel) {
        if (state != null && state.baseSource instanceof CommandSourceStack base) {
            return hasGamemasterPerm(base);
        }
        if (execLevel != null && execLevel.getServer() != null && execLevel.getServer().getFunctions() != null) {
            CommandSourceStack gls = execLevel.getServer().getFunctions().getGameLoopSender();
            if (gls != null) {
                return hasGamemasterPerm(gls);
            }
        }
        return true;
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
     * ADR-2 pre-parsed parameterized {@link TemplateContextChain} execution hook with a 32-entry
     * direct-mapped per-site inline cache and general structural fast-paths ({@link CachedMacroFnTarget},
     * {@link CachedStorageOp}, {@link CachedScoreOp}, {@link ParsedDataGetEntity}, and cached
     * instantiated {@link ContextChain}s) — zero {@code MacroArgMapView}, zero {@code StringBuilder},
     * and zero {@code ArgBinder.parse} allocation on cache hits!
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
            if (templateObj instanceof ParameterizedChainBlueprint<?> rawBp) {
                ParameterizedChainBlueprint<CommandSourceStack> bp =
                        (ParameterizedChainBlueprint<CommandSourceStack>) rawBp;
                StepFrameState step = getStepFrameState(state);
                CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
                ContextChain<CommandSourceStack> chain = bp.instantiate(css, macroArgs, DEFAULT_UNPACKER);
                if (chain != null) {
                    String cmdInput = bp.trimmedSampleInput();
                    if (!tryExecuteDirectLeafChain(state, execLevel, chain, cmdInput)) {
                        executeContextChainOnSharedCtx(state, execLevel, cmdInput, chain);
                    }
                    ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
                    if (mgr != null) mgr.recordMacroTemplateFastDispatch();
                    return;
                }
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }

            if (templateObj instanceof PolymorphicMacroCache<?> rawPoly) {
                PolymorphicMacroCache<CommandSourceStack> poly = (PolymorphicMacroCache<CommandSourceStack>) rawPoly;
                MacroArgMapView argMap = new MacroArgMapView(fnParams, macroArgs);
                StepFrameState step = getStepFrameState(state);
                CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
                ContextChain<CommandSourceStack> chain = poly.instantiate(css, argMap, DEFAULT_UNPACKER);
                if (chain != null) {
                    String cmdInput = trimOptionalPrefix(poly.rawTemplate().trim());
                    if (!tryExecuteDirectLeafChain(state, execLevel, chain, cmdInput)) {
                        executeContextChainOnSharedCtx(state, execLevel, cmdInput, chain);
                    }
                    ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
                    if (mgr != null) mgr.recordMacroTemplateFastDispatch();
                    return;
                }
                executeStringTemplateFallback(state, execLevel, StringTemplateParser.parse(poly.rawTemplate()), argMap);
                return;
            }

            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
            long ep = caches.reloadEpoch.get();
            TemplateSiteCache siteCache = resolveTemplateSiteCache(templateObj, fnParams, caches, ep);
            if (siteCache == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }

            MacroTemplateSlot slot = siteCache.slot;
            int pCount = slot.paramCount();
            if (slot.allParamsResolved() && macroArgs != null) {
                Object curPerm = permissionKey(state);
                if (pCount == 1) {
                    int s0 = slot.paramSlot(0);
                    if (s0 >= 0 && s0 < macroArgs.length) {
                        Object a0 = macroArgs[s0];
                        if (MacroInlineCache.isImmutableMacroCacheKey(a0)) {
                            Object hit = siteCache.cache.lookup1(a0, curPerm);
                            if (hit != null) {
                                executeTemplateCachedPayload(state, execLevel, hit);
                                return;
                            }
                            Object resolved = resolveTemplateMiss(state, execLevel, siteCache, macroArgs, fnParams);
                            if (resolved != null) {
                                siteCache.cache.put1(a0, curPerm, resolved);
                                executeTemplateCachedPayload(state, execLevel, resolved);
                            }
                            return;
                        }
                    }
                } else if (pCount == 2) {
                    int s0 = slot.paramSlot(0);
                    int s1 = slot.paramSlot(1);
                    if (s0 >= 0 && s0 < macroArgs.length && s1 >= 0 && s1 < macroArgs.length) {
                        Object a0 = macroArgs[s0];
                        Object a1 = macroArgs[s1];
                        if (MacroInlineCache.isImmutableMacroCacheKey(a0)
                                && MacroInlineCache.isImmutableMacroCacheKey(a1)) {
                            Object hit = siteCache.cache.lookup2(a0, a1, curPerm);
                            if (hit != null) {
                                executeTemplateCachedPayload(state, execLevel, hit);
                                return;
                            }
                            Object resolved = resolveTemplateMiss(state, execLevel, siteCache, macroArgs, fnParams);
                            if (resolved != null) {
                                siteCache.cache.put2(a0, a1, curPerm, resolved);
                                executeTemplateCachedPayload(state, execLevel, resolved);
                            }
                            return;
                        }
                    }
                } else if (pCount == 0) {
                    Object hit = siteCache.cache.lookup0(curPerm);
                    if (hit != null) {
                        executeTemplateCachedPayload(state, execLevel, hit);
                        return;
                    }
                    Object resolved = resolveTemplateMiss(state, execLevel, siteCache, macroArgs, fnParams);
                    if (resolved != null) {
                        siteCache.cache.put0(curPerm, resolved);
                        executeTemplateCachedPayload(state, execLevel, resolved);
                    }
                    return;
                } else if (MacroInlineCache.allTupleArgsImmutable(slot, macroArgs)) {
                    Object hit = siteCache.cache.lookupTuple(slot, macroArgs, curPerm);
                    if (hit != null) {
                        executeTemplateCachedPayload(state, execLevel, hit);
                        return;
                    }
                    Object resolved = resolveTemplateMiss(state, execLevel, siteCache, macroArgs, fnParams);
                    if (resolved != null) {
                        siteCache.cache.putTuple(slot, macroArgs, curPerm, resolved);
                        executeTemplateCachedPayload(state, execLevel, resolved);
                    }
                    return;
                }
            }

            // Uncacheable path (missing/mutable/compound macro arg): direct instantiate or StringTemplate fallback
            executeTemplateUncached(state, execLevel, siteCache, macroArgs, fnParams);
        } finally {
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static TemplateSiteCache resolveTemplateSiteCache(
            Object templateObj, List<String> fnParams, ServerRuntimeCaches caches, long ep
    ) {
        if (templateObj instanceof LinkedTemplateAction lta) {
            TemplateSiteCache sc = lta.siteCache;
            if (sc != null && sc.epoch == ep && (sc.fnParams == fnParams || sc.fnParams.equals(fnParams))) {
                return sc;
            }
            sc = new TemplateSiteCache(ep, lta.rawTemplate, fnParams, lta.tc, lta.parsedTemplate);
            lta.siteCache = sc;
            return sc;
        }
        TemplateSiteCache cached = caches.templateSiteCaches.get(templateObj);
        if (cached != null && cached.epoch == ep && (cached.fnParams == fnParams || cached.fnParams.equals(fnParams))) {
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
        StringTemplateParser.ParsedTemplate pt = tc != null ? tc.parsedTemplate() : StringTemplateParser.parse(rawTemplate);
        TemplateSiteCache fresh = new TemplateSiteCache(ep, rawTemplate, fnParams, tc, pt);
        caches.templateSiteCaches.put(templateObj, fresh);
        return fresh;
    }

    /**
     * Resolves a cache miss on {@link TemplateSiteCache}: tries structural fast-paths first
     * ({@code function}, {@code data storage}, {@code scoreboard players}, {@code data get entity}),
     * then instantiates {@link TemplateContextChain} and returns the cacheable payload.
     * Returns {@code null} if the injection guard tripped and fallback already executed.
     */
    @Nullable
    private static Object resolveTemplateMiss(
            JitExecState state,
            ServerLevel execLevel,
            TemplateSiteCache siteCache,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (siteCache.hasStructuralKind && execLevel != null && execLevel.getServer() != null
                && hasGamemasterPermission(state, execLevel)) {
            String expanded = siteCache.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            Object structural = tryResolveStructuralMacroPayload(execLevel, siteCache.slot.kind(), expanded);
            if (structural != null) {
                return structural;
            }
        }
        MacroArgMapView argMap = new MacroArgMapView(fnParams, macroArgs);
        if (siteCache.tc != null) {
            StepFrameState step = getStepFrameState(state);
            CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
            ContextChain<CommandSourceStack> chain = siteCache.tc.instantiate(css, argMap, DEFAULT_UNPACKER);
            if (chain != null) {
                return new CachedCommandEntry(siteCache.slot.trimmedTemplate(), chain);
            }
            // Injection guard tripped or out-of-range/invalid arg -> single-call Vanilla fallback (uncached!)
            executeStringTemplateFallback(state, execLevel, siteCache.parsedTemplate, argMap);
            return null;
        }
        String expanded = siteCache.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
        Object payload = (execLevel != null && execLevel.getServer() != null)
                ? resolveMacroPayload(state, execLevel, siteCache.slot.kind(), expanded)
                : null;
        if (payload != null) {
            return payload;
        }
        state.lastSuccess = false;
        state.lastResult = 0;
        return null;
    }

    private static void executeTemplateUncached(
            JitExecState state,
            ServerLevel execLevel,
            TemplateSiteCache siteCache,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        MacroArgMapView argMap = new MacroArgMapView(fnParams, macroArgs);
        if (siteCache.tc != null) {
            StepFrameState step = getStepFrameState(state);
            CommandSourceStack css = materializeSourceForStep(state, execLevel, step.cmdCallback);
            ContextChain<CommandSourceStack> chain = siteCache.tc.instantiate(css, argMap, DEFAULT_UNPACKER);
            if (chain != null) {
                String cmdInput = siteCache.slot.trimmedTemplate();
                if (!tryExecuteDirectLeafChain(state, execLevel, chain, cmdInput)) {
                    executeContextChainOnSharedCtx(state, execLevel, cmdInput, chain);
                }
                return;
            }
            executeStringTemplateFallback(state, execLevel, siteCache.parsedTemplate, argMap);
            return;
        }
        executeStringTemplateFallback(state, execLevel, siteCache.parsedTemplate, argMap);
    }

    private static void executeTemplateCachedPayload(JitExecState state, ServerLevel execLevel, Object payload) {
        if (payload == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
        if (payload instanceof CachedCommandEntry entry) {
            executeCachedEntry(state, execLevel, entry);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof CachedMacroFnTarget fn) {
            if (mgr != null && executeCachedMacroFnTarget(mgr, state, execLevel, fn)) {
                mgr.recordMacroTemplateFastDispatch();
                return;
            }
            CachedCommandEntry fallback = lookupOrParseCommand(execLevel.getServer(), fn.rawExpanded(), true);
            executeCachedEntry(state, execLevel, fallback);
            return;
        }
        if (payload instanceof CachedStorageOp st) {
            executeCachedStorageOp(state, execLevel, st);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof ParsedDataGetEntity dg) {
            executeParsedDataGetEntity(state, execLevel, dg);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof CachedScoreOp sc) {
            executeCachedScoreOp(state, execLevel, sc);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
        }
    }

    @Nullable
    private static Object tryResolveStructuralMacroPayload(
            ServerLevel execLevel,
            MacroTemplateSlot.TemplateKind kind,
            String expanded
    ) {
        String s = expanded.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty() || s.contains("$(")) return null;
        return switch (kind) {
            case FUNCTION_CALL -> tryParseCachedMacroFnTarget(execLevel, s);
            case DATA_STORAGE -> tryParseCachedStorageOp(execLevel, s);
            case DATA_GET_ENTITY -> {
                ParsedDataGetEntity dg = parseDataGetEntityCached(execLevel, s);
                yield dg.supported() ? dg : null;
            }
            case SCOREBOARD_PLAYERS -> tryParseCachedScoreOp(s);
            case DYNAMIC_HEAD -> {
                CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(execLevel, s);
                if (fn != null) yield fn;
                CachedStorageOp st = tryParseCachedStorageOp(execLevel, s);
                if (st != null) yield st;
                ParsedDataGetEntity dg = parseDataGetEntityCached(execLevel, s);
                if (dg.supported()) yield dg;
                yield tryParseCachedScoreOp(s);
            }
            case GENERAL_COMMAND -> null;
        };
    }

    private static void executeStringTemplateFallback(
            JitExecState state,
            ServerLevel execLevel,
            StringTemplateParser.ParsedTemplate parsedTemplate,
            MacroArgMapView argMap
    ) {
        List<String> vars = parsedTemplate.variables();
        List<String> values = new ArrayList<>(vars.size());
        for (int i = 0; i < vars.size(); i++) {
            Object raw = argMap.get(vars.get(i));
            if (raw == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            values.add(NbtRuntimeOps.stringifyMacroArg(raw));
        }
        String expanded = parsedTemplate.substitute(values);
        if (state != null && state.baseSource instanceof CommandSourceStack base && !hasGamemasterPerm(base)) {
            String cmd = trimOptionalPrefix(expanded.trim());
            if (cmd.isEmpty() || execLevel == null || execLevel.getServer() == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            ContextChain<CommandSourceStack> chain = parseCommandChainForSource(
                    execLevel.getServer().getCommands().getDispatcher(), base, cmd);
            executeCachedEntry(state, execLevel, chain != null ? new CachedCommandEntry(cmd, chain) : null);
            return;
        }
        executeCachedCommand(state, execLevel, expanded, true);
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
            String trimmed = slot.trimmedCommand();
            if (trimmed.startsWith("data get entity ") && tryFastDataGetEntityDispatch(state, level, trimmed)) {
                return;
            }
            ServerJitManager mgr = ServerJitManager.resolve(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            executeCachedCommandSlot(state, level, slot);
            state.invalidateBlockCache();
            return;
        }
        String rawText = (String) rawTextObj;
        if (tryFastDataGetEntityDispatch(state, level, rawText)) {
            return;
        }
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
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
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
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep);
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
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p);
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
                    desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof CompoundTag cmp) argTag.merge(cmp);
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec,
                    state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep);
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
                Tag raw = p.isEmpty() ? btag : NbtRuntimeOps.readMcTagPath(execLevel, btag, p);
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

    // =========================================================================
    // 4. HYBRID MACRO TEMPLATE LINE (MacroInlineCache + PolymorphicMacroCache)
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
            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
            long ep = caches.reloadEpoch.get();
            MacroInlineCache cache = linked.siteCache;
            if (cache == null || linked.siteEpoch != ep) {
                cache = new MacroInlineCache();
                linked.siteCache = cache;
                linked.siteEpoch = ep;
            }
            invokeMacroTemplateSlotWithCache(state, execLevel, linked, linked.slot, cache, macroArgs, fnParams);
            return;
        }
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            invokeMacroTemplateSlot(state, execLevel, slot, macroArgs, fnParams);
            return;
        }
        String rawTemplate = (String) rawTemplateObj;
        // Try lock-free Tier-4 Packrat pipeline first when server dispatcher is available
        if (tryExecutePolymorphicMacro(state, execLevel, null, rawTemplate, macroArgs, fnParams)) {
            return;
        }
        String expanded = rawTemplate;
        List<String> lineParams = (List<String>) lineParamNamesObj;
        for (int i = 0; i < lineParams.size(); i++) {
            String pname = lineParams.get(i);
            int idx = fnParams.indexOf(pname);
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                expanded = expanded.replace("$(" + pname + ")", NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]));
            }
        }
        Object payload = resolveMacroPayload(state, execLevel, MacroTemplateSlot.TemplateKind.DYNAMIC_HEAD, expanded);
        executeMacroPayload(state, execLevel, payload);
    }

    private static void invokeMacroTemplateSlot(
            JitExecState state,
            ServerLevel execLevel,
            MacroTemplateSlot slot,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        // ADR-7: store per-site cache in server-scoped bounded LRU (NEVER mutate slot.runtimeCache!)
        MacroInlineCache cache = caches.macroSiteCaches.get(slot);
        if (cache == null) {
            cache = new MacroInlineCache();
            caches.macroSiteCaches.put(slot, cache);
        }
        invokeMacroTemplateSlotWithCache(state, execLevel, null, slot, cache, macroArgs, fnParams);
    }

    private static void invokeMacroTemplateSlotWithCache(
            JitExecState state,
            ServerLevel execLevel,
            @Nullable LinkedMacroSlot linked,
            MacroTemplateSlot slot,
            MacroInlineCache cache,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        Object curPerm = permissionKey(state);
        int pCount = slot.paramCount();
        if (pCount == 1 && slot.allParamsResolved() && macroArgs != null) {
            int s0 = slot.paramSlot(0);
            if (s0 >= 0 && s0 < macroArgs.length) {
                Object a0 = macroArgs[s0];
                if (MacroInlineCache.isImmutableMacroCacheKey(a0)) {
                    Object hit = cache.lookup1(a0, curPerm);
                    if (hit != null) {
                        executeMacroPayload(state, execLevel, hit);
                        return;
                    }
                    if (slot.kind() != MacroTemplateSlot.TemplateKind.FUNCTION_CALL
                            && slot.kind() != MacroTemplateSlot.TemplateKind.DATA_GET_ENTITY
                            && tryExecutePolymorphicMacro(state, execLevel, linked, slot.rawTemplate(), macroArgs, fnParams)) {
                        return;
                    }
                    String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
                    Object payload = resolveMacroPayload(state, execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.put1(a0, curPerm, payload);
                    }
                    executeMacroPayload(state, execLevel, payload);
                    return;
                }
            }
        } else if (pCount == 2 && slot.allParamsResolved() && macroArgs != null) {
            int s0 = slot.paramSlot(0);
            int s1 = slot.paramSlot(1);
            if (s0 >= 0 && s0 < macroArgs.length && s1 >= 0 && s1 < macroArgs.length) {
                Object a0 = macroArgs[s0];
                Object a1 = macroArgs[s1];
                if (MacroInlineCache.isImmutableMacroCacheKey(a0)
                        && MacroInlineCache.isImmutableMacroCacheKey(a1)) {
                    Object hit = cache.lookup2(a0, a1, curPerm);
                    if (hit != null) {
                        executeMacroPayload(state, execLevel, hit);
                        return;
                    }
                    if (slot.kind() != MacroTemplateSlot.TemplateKind.FUNCTION_CALL
                            && slot.kind() != MacroTemplateSlot.TemplateKind.DATA_GET_ENTITY
                            && tryExecutePolymorphicMacro(state, execLevel, linked, slot.rawTemplate(), macroArgs, fnParams)) {
                        return;
                    }
                    String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
                    Object payload = resolveMacroPayload(state, execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.put2(a0, a1, curPerm, payload);
                    }
                    executeMacroPayload(state, execLevel, payload);
                    return;
                }
            }
        }

        // For general/structural macros with high-cardinality numeric/value arguments, try lock-free Tier-4 Packrat
        if (slot.kind() == MacroTemplateSlot.TemplateKind.GENERAL_COMMAND
                || slot.kind() == MacroTemplateSlot.TemplateKind.DYNAMIC_HEAD) {
            if (tryExecutePolymorphicMacro(state, execLevel, linked, slot.rawTemplate(), macroArgs, fnParams)) {
                return;
            }
        }

        String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
        Object hit = cache.lookup1(expanded, curPerm);
        if (hit != null) {
            executeMacroPayload(state, execLevel, hit);
            return;
        }
        Object payload = resolveMacroPayload(state, execLevel, slot.kind(), expanded);
        if (payload != null) {
            cache.put1(expanded, curPerm, payload);
        }
        executeMacroPayload(state, execLevel, payload);
    }

    @Nullable
    private static String normalizeMacroTemplate(@Nullable String rawTemplate) {
        if (rawTemplate == null || !rawTemplate.contains("$(")) {
            return null;
        }
        String normalized = trimOptionalPrefix(rawTemplate.trim());
        if (normalized.startsWith("$")) {
            normalized = trimOptionalPrefix(normalized.substring(1).trim());
        }
        return (normalized.isEmpty() || !normalized.contains("$(")) ? null : normalized;
    }

    @Nullable
    private static CommandDispatcher<CommandSourceStack> safeGetDispatcher(@Nullable MinecraftServer srv) {
        if (srv == null) return null;
        try {
            Commands cmds = srv.getCommands();
            return cmds != null ? cmds.getDispatcher() : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    private record PackratLineCacheKey(String normalizedTemplate, List<String> fnParams) {}

    private static boolean tryExecutePolymorphicMacro(
            JitExecState state,
            ServerLevel execLevel,
            @Nullable LinkedMacroSlot linked,
            String rawTemplate,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (execLevel == null || execLevel.getServer() == null) {
            return false;
        }
        String normalized = linked != null ? linked.normalizedTemplate : normalizeMacroTemplate(rawTemplate);
        if (normalized == null) {
            return false;
        }

        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MinecraftServer server = execLevel.getServer();
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);

        // Resolve lightweight permission source without per-call CommandSourceStack allocation on Tier-4 hits!
        CommandSourceStack permSource = null;
        if (state != null && state.baseSource instanceof CommandSourceStack base) {
            permSource = base;
        } else if (server.getFunctions() != null) {
            permSource = server.getFunctions().getGameLoopSender();
        }
        if (permSource == null) {
            return false;
        }

        List<String> safeFnParams = fnParams != null ? fnParams : List.of();
        Tier4FusedMacroLine<CommandSourceStack> tier4Line = null;
        long ep = caches.reloadEpoch.get();
        if (linked != null && linked.tier4Epoch == ep
                && (linked.tier4FnParams == safeFnParams || safeFnParams.equals(linked.tier4FnParams))) {
            tier4Line = linked.tier4Line;
        }
        if (tier4Line == null) {
            CommandDispatcher<CommandSourceStack> dispatcher = safeGetDispatcher(server);
            if (dispatcher == null) {
                return false;
            }
            PackratLineCacheKey lineKey = new PackratLineCacheKey(normalized, safeFnParams);
            final String finalNormalized = normalized;
            tier4Line = caches.packratTier4Lines.get(lineKey);
            if (tier4Line == null) {
                tier4Line = caches.packratTier4Lines.computeIfAbsent(lineKey, cacheKey -> {
                    try {
                        BrigadierIncrementalMacroEngine<CommandSourceStack> engine =
                                caches.getOrCreatePackratEngine(dispatcher, DEFAULT_UNPACKER);
                        BrigadierToIrLifter.LiftOptions liftOpts = mgr != null
                                ? new BrigadierToIrLifter.LiftOptions(
                                        mgr.snapshotObjectiveKinds(),
                                        mgr::resolvePredicate,
                                        com.mcfjit.frontend.predicate.JsonPredicateLowerer.DEFAULT)
                                : BrigadierToIrLifter.LiftOptions.DEFAULT;
                        IrPhase2Compiler phase2 = mgr != null ? mgr.tier4FusedCompiler() : null;
                        return new Tier4FusedMacroLine<>(
                                engine,
                                StringTemplateParser.parse(finalNormalized),
                                safeFnParams,
                                liftOpts,
                                phase2
                        );
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        return null;
                    }
                });
            }
            if (linked != null && tier4Line != null) {
                linked.tier4Line = tier4Line;
                linked.tier4FnParams = safeFnParams;
                linked.tier4Epoch = ep;
            }
        }

        if (tier4Line != null) {
            // Tier 4: Lock-free Phase-1 Guard ASM -> Phase-2 Native IR-ASM (zero ContextChain / ExecutionContext!)
            if (state != null && tier4Line.tryExecuteFused(
                    permSource,
                    macroArgs,
                    state,
                    execLevel,
                    (Entity) state.matExecutor,
                    state.matX,
                    state.matY,
                    state.matZ,
                    state.matYaw,
                    state.matPitch,
                    state.matAnchor)) {
                if (mgr != null) {
                    mgr.recordPackratTier4Hit();
                    mgr.recordMacroTemplateFastDispatch();
                }
                return true;
            }

            // Tier 2 / 1 / 0: Single-parse Zero-Alloc Frontier Packrat + Tier-4 shape learning
            MacroArgMapView argMap = new MacroArgMapView(safeFnParams, macroArgs);
            BrigadierIncrementalMacroEngine.LineEvalResult<CommandSourceStack> res =
                    tier4Line.evaluateAndLearnFallback(permSource, macroArgs, argMap);
            if (res.succeeded()) {
                ContextChain<CommandSourceStack> chain = res.chain();
                String cmdInput = res.expandedText() != null ? res.expandedText() : normalized;
                if (!tryExecuteDirectLeafChain(state, execLevel, chain, cmdInput)) {
                    executeContextChainOnSharedCtx(state, execLevel, cmdInput, chain);
                }
                state.invalidateBlockCache();
                if (mgr != null) {
                    mgr.recordMacroTemplateFastDispatch();
                }
                return true;
            }
        }
        return false;
    }

    private static Object resolveMacroPayload(
            @Nullable JitExecState state,
            ServerLevel execLevel,
            MacroTemplateSlot.TemplateKind kind,
            String expanded
    ) {
        String s = expanded.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return null;

        if (!s.contains("$(") && hasGamemasterPermission(state, execLevel)) {
            switch (kind) {
                case FUNCTION_CALL -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(execLevel, s);
                    if (fn != null) return fn;
                }
                case DATA_STORAGE -> {
                    CachedStorageOp st = tryParseCachedStorageOp(execLevel, s);
                    if (st != null) return st;
                }
                case DATA_GET_ENTITY -> {
                    ParsedDataGetEntity dg = parseDataGetEntityCached(execLevel, s);
                    if (dg.supported()) return dg;
                }
                case SCOREBOARD_PLAYERS -> {
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case DYNAMIC_HEAD -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(execLevel, s);
                    if (fn != null) return fn;
                    CachedStorageOp st = tryParseCachedStorageOp(execLevel, s);
                    if (st != null) return st;
                    ParsedDataGetEntity dg = parseDataGetEntityCached(execLevel, s);
                    if (dg.supported()) return dg;
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case GENERAL_COMMAND -> {}
            }
        }
        if (state != null && state.baseSource instanceof CommandSourceStack base && !hasGamemasterPerm(base)) {
            MinecraftServer server = execLevel.getServer();
            if (server == null) return null;
            ContextChain<CommandSourceStack> chain = parseCommandChainForSource(
                    server.getCommands().getDispatcher(), base, s);
            return chain != null ? new CachedCommandEntry(s, chain) : null;
        }
        return lookupOrParseCommand(execLevel.getServer(), s, true);
    }

    private static void executeMacroPayload(JitExecState state, ServerLevel execLevel, Object payload) {
        if (payload == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
        if (payload instanceof CachedCommandEntry entry) {
            executeCachedEntry(state, execLevel, entry);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedMacroFnTarget fn) {
            if (mgr != null && executeCachedMacroFnTarget(mgr, state, execLevel, fn)) {
                mgr.recordMacroTemplateFastDispatch();
                return;
            }
            CachedCommandEntry fallback = lookupOrParseCommand(execLevel.getServer(), fn.rawExpanded(), true);
            executeCachedEntry(state, execLevel, fallback);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedStorageOp st) {
            executeCachedStorageOp(state, execLevel, st);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof ParsedDataGetEntity dg) {
            executeParsedDataGetEntity(state, execLevel, dg);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof CachedScoreOp sc) {
            executeCachedScoreOp(state, execLevel, sc);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
        }
    }

    private static CachedMacroFnTarget tryParseCachedMacroFnTarget(ServerLevel level, String s) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        String storeHolder = null;
        String storeObj = null;
        boolean storeSuccessMode = false;
        String work = s;
        if (work.startsWith("execute store ")) {
            int runIdx = work.indexOf(" run function ");
            if (runIdx < 0) return null;
            String prefix = work.substring("execute store ".length(), runIdx).trim();
            String[] parts = prefix.split("\\s+");
            if (parts.length != 4 || !parts[1].equals("score")) return null;
            if (parts[0].equals("result")) storeSuccessMode = false;
            else if (parts[0].equals("success")) storeSuccessMode = true;
            else return null;
            if (parts[2].startsWith("@") || parts[2].equals("*")) return null;
            storeHolder = parts[2];
            storeObj = parts[3];
            work = work.substring(runIdx + 5).trim();
        }
        if (!work.startsWith("function ")) return null;
        String rest = work.substring(9).trim();
        int sp = rest.indexOf(' ');
        String fnToken = sp < 0 ? rest : rest.substring(0, sp);
        if (fnToken.isEmpty()) return null;

        if (fnToken.startsWith("#")) {
            if (sp >= 0) return null;
            String tagStr = fnToken.substring(1);
            if (McIds.tryParse(tagStr) == null) return null;
            try {
                return new CachedMacroFnTarget(ResourceId.parse(tagStr), true,
                        storeHolder, storeObj, storeSuccessMode, null, null, null, s);
            } catch (Exception e) {
                return null;
            }
        }

        if (McIds.tryParse(fnToken) == null) return null;
        ResourceId fnId;
        try {
            fnId = ResourceId.parse(fnToken);
        } catch (Exception e) {
            return null;
        }

        net.minecraft.resources.Identifier argStorageId = null;
        CompiledPath argStoragePath = null;
        CompoundTag inlineArgTag = null;
        if (sp >= 0) {
            String tail = rest.substring(sp + 1).trim();
            if (tail.startsWith("with storage ")) {
                String stSpec = tail.substring(13).trim();
                int sp2 = stSpec.indexOf(' ');
                String nsTok = sp2 < 0 ? stSpec : stSpec.substring(0, sp2);
                argStorageId = caches.parseMcIdCached(nsTok);
                if (argStorageId == null) return null;
                if (sp2 < 0) {
                    argStoragePath = CompiledPath.ROOT;
                } else {
                    argStoragePath = parseStrictNbtPath(level, stSpec.substring(sp2 + 1).trim());
                    if (argStoragePath == null) return null;
                }
            } else if (tail.startsWith("{")) {
                try {
                    inlineArgTag = NbtRuntimeOps.parseCompoundTag(tail);
                } catch (Exception e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return new CachedMacroFnTarget(fnId, false, storeHolder, storeObj, storeSuccessMode,
                argStorageId, argStoragePath, inlineArgTag, s);
    }

    private static boolean executeCachedMacroFnTarget(
            ServerJitManager mgr,
            JitExecState state,
            ServerLevel execLevel,
            CachedMacroFnTarget fn
    ) {
        boolean deducted = false;
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            state.remainingQuota--;
            deducted = true;
        }
        Entity exec = (Entity) state.matExecutor;
        if (fn.isTag()) {
            boolean ok = mgr.tryInvokeTagFromRuntime(
                    fn.targetId(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor,
                    fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode());
            if (!ok && deducted) state.remainingQuota++;
            return ok;
        }
        CompoundTag argTag = fn.inlineArgTag();
        if (fn.argStorageId() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(fn.argStorageId());
            List<Tag> matches = NbtRuntimeOps.readAllMcTagPath(execLevel, root, fn.argStoragePath());
            if (matches.size() != 1 || !(matches.get(0) instanceof CompoundTag cmp)) {
                if (deducted) state.remainingQuota++;
                return false;
            }
            argTag = cmp;
        }
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fn.targetId(), state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor,
                argTag, fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode(), false);
        boolean ok = outcome != ExecOutcome.PRE_EXEC_FALLBACK;
        if (!ok && deducted) state.remainingQuota++;
        return ok;
    }

    @Nullable
    private static CompiledPath parseStrictNbtPath(ServerLevel level, String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            StringReader reader = new StringReader(raw);
            new NbtPathArgument().parse(reader);
            if (reader.canRead()) return null;
            return NbtRuntimeOps.parseCompiledPathCached(level, raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static CachedStorageOp tryParseCachedStorageOp(ServerLevel level, String s) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (s.startsWith("data modify storage ")) {
            String rest = s.substring("data modify storage ".length()).trim();
            int spNs = rest.indexOf(' ');
            if (spNs <= 0) return null;
            var dstId = caches.parseMcIdCached(rest.substring(0, spNs));
            if (dstId == null) return null;
            String afterNs = rest.substring(spNs + 1).trim();

            int opIdx = findTopLevelModifyKeyword(afterNs);
            if (opIdx <= 0) return null;
            String dstPathRaw = afterNs.substring(0, opIdx).trim();
            String tail = afterNs.substring(opIdx + 1).trim();
            StorageOpKind modifyKind;
            String opKw;
            if (tail.startsWith("set ")) {
                modifyKind = StorageOpKind.SET;
                opKw = tail.substring(4).trim();
            } else if (tail.startsWith("append ")) {
                modifyKind = StorageOpKind.APPEND;
                opKw = tail.substring(7).trim();
            } else if (tail.startsWith("prepend ")) {
                modifyKind = StorageOpKind.PREPEND;
                opKw = tail.substring(8).trim();
            } else if (tail.startsWith("merge ")) {
                modifyKind = StorageOpKind.MERGE;
                opKw = tail.substring(6).trim();
            } else {
                return null;
            }
            CompiledPath dstPath = parseStrictNbtPath(level, dstPathRaw);
            if (dstPath == null) return null;
            if (opKw.startsWith("from storage ")) {
                String srcPart = opKw.substring("from storage ".length()).trim();
                int spSrc = srcPart.indexOf(' ');
                if (spSrc <= 0) return null;
                var srcId = caches.parseMcIdCached(srcPart.substring(0, spSrc));
                if (srcId == null) return null;
                CompiledPath srcPath = parseStrictNbtPath(level, srcPart.substring(spSrc + 1).trim());
                if (srcPath == null || NbtRuntimeOps.hasComplexSegment(srcPath)) return null;
                return new CachedStorageOp(StorageMacroOpType.MODIFY_FROM_STORAGE,
                        dstId, dstPath, modifyKind, srcId, srcPath, null, false, 1.0);
            } else if (opKw.startsWith("value ")) {
                String snbt = opKw.substring(6).trim();
                try {
                    Tag val = NbtRuntimeOps.parseAnyTag(snbt);
                    if (val == null) return null;
                    if (modifyKind == StorageOpKind.MERGE && !(val instanceof CompoundTag)) return null;
                    return new CachedStorageOp(StorageMacroOpType.MODIFY_VALUE,
                            dstId, dstPath, modifyKind, null, null, val, false, 1.0);
                } catch (Exception e) {
                    return null;
                }
            }
            return null;
        }
        if (s.startsWith("data remove storage ")) {
            String rest = s.substring("data remove storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            var dstId = caches.parseMcIdCached(rest.substring(0, sp));
            if (dstId == null) return null;
            CompiledPath dstPath = parseStrictNbtPath(level, rest.substring(sp + 1).trim());
            if (dstPath == null) return null;
            return new CachedStorageOp(StorageMacroOpType.REMOVE,
                    dstId, dstPath, StorageOpKind.SET, null, null, null, false, 1.0);
        }
        if (s.startsWith("data merge storage ")) {
            String rest = s.substring("data merge storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            var dstId = caches.parseMcIdCached(rest.substring(0, sp));
            if (dstId == null) return null;
            try {
                CompoundTag cmp = NbtRuntimeOps.parseCompoundTag(rest.substring(sp + 1).trim());
                return new CachedStorageOp(StorageMacroOpType.MERGE,
                        dstId, CompiledPath.ROOT, StorageOpKind.MERGE, null, null, cmp, false, 1.0);
            } catch (Exception e) {
                return null;
            }
        }
        if (s.startsWith("data get storage ")) {
            String rest = s.substring("data get storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            var dstId = caches.parseMcIdCached(rest.substring(0, sp));
            if (dstId == null) return null;
            String after = rest.substring(sp + 1).trim();
            if (after.isEmpty()) return null;
            try {
                StringReader reader = new StringReader(after);
                int pStart = reader.getCursor();
                new NbtPathArgument().parse(reader);
                String pathStr = after.substring(pStart, reader.getCursor());
                CompiledPath dstPath = NbtRuntimeOps.parseCompiledPathCached(level, pathStr);
                if (NbtRuntimeOps.hasComplexSegment(dstPath)) return null;
                boolean hasScale = false;
                double scale = 1.0;
                if (reader.canRead()) {
                    if (reader.peek() != ' ') return null;
                    reader.skip();
                    scale = reader.readDouble();
                    if (!Double.isFinite(scale) || reader.canRead()) return null;
                    hasScale = true;
                }
                return new CachedStorageOp(StorageMacroOpType.GET,
                        dstId, dstPath, StorageOpKind.SET, null, null, null, hasScale, scale);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static int findTopLevelModifyKeyword(String s) {
        int depth = 0;
        boolean inQuote = false;
        char qChar = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < len) i++;
                else if (c == qChar) inQuote = false;
                continue;
            }
            if (c == '"' || c == '\'') {
                inQuote = true;
                qChar = c;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ' ' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static void executeCachedStorageOp(JitExecState state, ServerLevel execLevel, CachedStorageOp op) {
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }
        CommandStorage storage = execLevel.getServer().getCommandStorage();
        switch (op.opType()) {
            case MODIFY_FROM_STORAGE -> {
                CompoundTag srcRoot = storage.get(op.srcId());
                List<Tag> srcVals = NbtRuntimeOps.readAllMcTagPath(execLevel, srcRoot, op.srcPath());
                if (srcVals.isEmpty()) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                List<Tag> copies = new ArrayList<>(srcVals.size());
                for (int i = 0; i < srcVals.size(); i++) {
                    copies.add(srcVals.get(i).copy());
                }
                CompoundTag working = storage.get(op.dstId()).copy();
                boolean ok = NbtRuntimeOps.modifyMcTagPathAll(execLevel, working, op.dstPath(), op.modifyKind(), copies, 0);
                if (ok) storage.set(op.dstId(), working);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MODIFY_VALUE -> {
                CompoundTag working = storage.get(op.dstId()).copy();
                boolean ok = NbtRuntimeOps.modifyMcTagPath(execLevel, working, op.dstPath(), op.modifyKind(), op.literalValue().copy(), 0);
                if (ok) storage.set(op.dstId(), working);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case REMOVE -> {
                CompoundTag working = storage.get(op.dstId()).copy();
                boolean ok = NbtRuntimeOps.removeMcTagPath(execLevel, working, op.dstPath());
                if (ok) storage.set(op.dstId(), working);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MERGE -> {
                CompoundTag working = storage.get(op.dstId()).copy();
                boolean ok = NbtRuntimeOps.modifyMcTagPath(execLevel, working, CompiledPath.ROOT, StorageOpKind.MERGE, op.literalValue().copy(), 0);
                if (ok) storage.set(op.dstId(), working);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case GET -> {
                CompoundTag root = storage.get(op.dstId());
                List<Tag> matches = NbtRuntimeOps.readAllMcTagPath(execLevel, root, op.dstPath());
                if (matches.size() != 1) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                Tag found = matches.get(0);
                if (found == null || found instanceof EndTag) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                if (op.hasScale()) {
                    if (!(found instanceof NumericTag nt)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                    state.lastSuccess = true;
                    state.lastResult = Mth.floor(NbtRuntimeOps.tagDouble(nt) * op.scale());
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = NbtRuntimeOps.mcTagDataGetResult(found, 1.0);
            }
        }
    }

    private static CachedScoreOp tryParseCachedScoreOp(String s) {
        if (!s.startsWith("scoreboard players ")) return null;
        String[] parts = s.substring("scoreboard players ".length()).trim().split("\\s+");
        if (parts.length < 3 || parts.length > 4) return null;
        String sub = parts[0];
        String holder = parts[1];
        if (holder.isEmpty() || holder.startsWith("@") || holder.equals("*")) return null;
        String objective = parts[2];
        if (objective.isEmpty()) return null;
        if (parts.length == 3) {
            if ("get".equals(sub)) return new CachedScoreOp(ScoreMacroOpType.GET, holder, objective, 0);
            if ("reset".equals(sub)) return new CachedScoreOp(ScoreMacroOpType.RESET, holder, objective, 0);
            return null;
        }
        if (parts[3].startsWith("+")) return null;
        int amount;
        try {
            amount = Integer.parseInt(parts[3]);
        } catch (NumberFormatException e) {
            return null;
        }
        if ("set".equals(sub)) return new CachedScoreOp(ScoreMacroOpType.SET, holder, objective, amount);
        if ("add".equals(sub) && amount >= 0) return new CachedScoreOp(ScoreMacroOpType.ADD, holder, objective, amount);
        if ("remove".equals(sub) && amount >= 0) return new CachedScoreOp(ScoreMacroOpType.REMOVE, holder, objective, amount);
        return null;
    }

    private static void executeCachedScoreOp(JitExecState state, ServerLevel execLevel, CachedScoreOp op) {
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }
        switch (op.opType()) {
            case SET -> {
                boolean ok = ScoreRuntimeOps.setNamedScoreChecked(execLevel, op.holder(), op.objective(), op.amount());
                state.lastSuccess = ok;
                state.lastResult = ok ? op.amount() : 0;
            }
            case ADD -> {
                if (!ScoreRuntimeOps.isObjectiveWritable(execLevel, op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                int next = ScoreRuntimeOps.getNamedScore(execLevel, op.holder(), op.objective()) + op.amount();
                boolean ok = ScoreRuntimeOps.setNamedScoreChecked(execLevel, op.holder(), op.objective(), next);
                state.lastSuccess = ok;
                state.lastResult = ok ? next : 0;
            }
            case REMOVE -> {
                if (!ScoreRuntimeOps.isObjectiveWritable(execLevel, op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                int next = ScoreRuntimeOps.getNamedScore(execLevel, op.holder(), op.objective()) - op.amount();
                boolean ok = ScoreRuntimeOps.setNamedScoreChecked(execLevel, op.holder(), op.objective(), next);
                state.lastSuccess = ok;
                state.lastResult = ok ? next : 0;
            }
            case GET -> {
                if (!ScoreRuntimeOps.hasNamedScore(execLevel, op.holder(), op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = ScoreRuntimeOps.getNamedScore(execLevel, op.holder(), op.objective());
            }
            case RESET -> {
                int removed = ScoreRuntimeOps.resetNamedScore(execLevel, op.holder(), op.objective());
                state.lastSuccess = removed > 0;
                state.lastResult = removed;
            }
        }
    }

    private static ParsedDataGetEntity parseDataGetEntityCached(ServerLevel level, String cmd) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        return caches.dataGetEntity.computeIfAbsent(cmd, CommandDispatchRuntimeOps::parseDataGetEntity);
    }

    private static ParsedDataGetEntity parseDataGetEntity(String cmd) {
        if (!cmd.startsWith("data get entity ") || cmd.contains("$(")) {
            return ParsedDataGetEntity.UNSUPPORTED;
        }
        String rest = cmd.substring("data get entity ".length());
        try {
            StringReader reader = new StringReader(rest);
            int targetStart = reader.getCursor();
            EntitySelector selector = new EntitySelectorParser(reader, true).parse();
            if (selector.getMaxResults() > 1) return ParsedDataGetEntity.UNSUPPORTED;
            String targetRaw = rest.substring(targetStart, reader.getCursor());
            if (!reader.canRead() || reader.peek() != ' ') return ParsedDataGetEntity.UNSUPPORTED;
            reader.skip();
            NbtPathArgument.NbtPath nbtPath = new NbtPathArgument().parse(reader);
            boolean hasScale = false;
            double scale = 1.0;
            if (reader.canRead()) {
                if (reader.peek() != ' ') return ParsedDataGetEntity.UNSUPPORTED;
                reader.skip();
                scale = reader.readDouble();
                if (!Double.isFinite(scale) || reader.canRead()) return ParsedDataGetEntity.UNSUPPORTED;
                hasScale = true;
            }
            boolean isPlainSelf = "@s".equals(targetRaw);
            SelectorPlan plan = null;
            if (!isPlainSelf) {
                try {
                    plan = SelectorPlan.parse(targetRaw);
                } catch (Exception ignored) {
                }
            }
            return new ParsedDataGetEntity(true, isPlainSelf, plan, selector, nbtPath, hasScale, scale);
        } catch (Exception e) {
            return ParsedDataGetEntity.UNSUPPORTED;
        }
    }

    private static boolean tryFastDataGetEntityDispatch(
            JitExecState state, ServerLevel fallbackLevel, String rawCmd
    ) {
        if (rawCmd == null) return false;
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (!cmd.startsWith("data get entity ")) return false;
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        ParsedDataGetEntity parsed = parseDataGetEntityCached(execLevel, cmd);
        if (!parsed.supported()) return false;
        executeParsedDataGetEntity(state, execLevel, parsed);
        return true;
    }

    private static void executeParsedDataGetEntity(
            JitExecState state, ServerLevel execLevel, ParsedDataGetEntity parsed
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
        Entity target;
        if (parsed.isPlainSelf()) {
            target = exec;
        } else if (parsed.selectorPlan() != null
                && SelectorRuntimeOps.compileSelector(execLevel, parsed.selectorPlan()).fastPath) {
            target = SelectorRuntimeOps.selectSingleEntity(
                    execLevel, exec, state.matX, state.matY, state.matZ, parsed.selectorPlan());
        } else {
            try {
                CommandSourceStack css = materializeSource(
                        state, execLevel, exec, state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor,
                        CommandResultCallback.EMPTY);
                target = parsed.vanillaSelector().findSingleEntity(css);
            } catch (Exception e) {
                target = null;
            }
        }
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        CompoundTag partial = EntityNbtFilterBridge.saveForPath(target, parsed.nbtPath());
        List<Tag> matches;
        try {
            matches = parsed.nbtPath().get(partial);
        } catch (Exception e) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (matches.size() != 1) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag found = matches.get(0);
        if (parsed.hasScale()) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(NbtRuntimeOps.tagDouble(nt) * parsed.scale());
            return;
        }
        if (found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.lastSuccess = true;
        state.lastResult = NbtRuntimeOps.mcTagDataGetResult(found, 1.0);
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
