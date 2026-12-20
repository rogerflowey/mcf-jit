package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.FunctionInstantiationException;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
//? } else {
//import com.mojang.brigadier.CommandDispatcher;
//import com.mojang.brigadier.ParseResults;
//import net.minecraft.commands.Commands;
//? }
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
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Mth;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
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

    private static final int MACRO_SITE_CACHE_SIZE = 32;
    private static final int MACRO_SITE_CACHE_MASK = MACRO_SITE_CACHE_SIZE - 1;

    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "playsound", "random", "rotate",
            "say", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "time", "title", "tm", "w", "waypoint", "weather", "worldborder"
    );

    private static final AtomicLong RELOAD_EPOCH = new AtomicLong(1L);
    private static final Object ZERO_ARG_KEY = new Object();

    // Strictly bounded LRU caches (ADR-7: zero unbounded static maps, zero deprecated IR field mutation)
    private static final BoundedReadCache<String, CachedCommandEntry> OPAQUE_CMD_CACHE = new BoundedReadCache<>(4096);
    private static final BoundedReadCache<String, CachedCommandEntry> MACRO_CMD_CACHE = new BoundedReadCache<>(4096);
    private static final BoundedReadCache<String, ParsedDataGetEntity> DATA_GET_ENTITY_CACHE = new BoundedReadCache<>(2048);
    private static final BoundedReadCache<MacroTemplateSlot, MacroSiteCache> MACRO_SITE_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<Object, TemplateSiteCache> TEMPLATE_SITE_CACHE = new BoundedReadCache<>(2048);
    private static final BoundedReadCache<CommandCacheSlot, CachedCommandEntry> CMD_SLOT_CACHE = new BoundedReadCache<>(2048);
    private static final BoundedReadCache<Object, LinkedVanillaAction> ACTION_META_CACHE = new BoundedReadCache<>(2048);

    private CommandDispatchRuntimeOps() {}

    public static void clearCaches() {
        RELOAD_EPOCH.incrementAndGet();
        OPAQUE_CMD_CACHE.clear();
        MACRO_CMD_CACHE.clear();
        DATA_GET_ENTITY_CACHE.clear();
        MACRO_SITE_CACHE.clear();
        TEMPLATE_SITE_CACHE.clear();
        CMD_SLOT_CACHE.clear();
        ACTION_META_CACHE.clear();
    }

    // ---- Reusable Zero-Allocation Callbacks (ADR-2) ----

    static final class ReusableStepCallback implements CommandResultCallback {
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
        public void onResult(boolean success, int result) {
            this.called = true;
            this.ok = success;
            this.value = result;
        }
    }

    static final class ReusableReturnControl implements Frame.FrameControl, CommandResultCallback {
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

    // ---- Lightweight Zero-HashMap Macro Parameter Map View ----

    private static final class MacroParamMapView extends AbstractMap<String, Object> {
        private final List<String> names;
        private final Object[] args;

        MacroParamMapView(List<String> names, Object[] args) {
            this.names = names != null ? names : List.of();
            this.args = args;
        }

        @Override
        public Object get(Object key) {
            if (args == null || !(key instanceof String s)) return null;
            int lim = Math.min(names.size(), args.length);
            for (int i = 0; i < lim; i++) {
                if (s.equals(names.get(i))) {
                    return args[i];
                }
            }
            return null;
        }

        @Override
        public boolean containsKey(Object key) {
            if (args == null || !(key instanceof String s)) return false;
            int lim = Math.min(names.size(), args.length);
            for (int i = 0; i < lim; i++) {
                if (s.equals(names.get(i))) {
                    return args[i] != null;
                }
            }
            return false;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            int lim = args == null ? 0 : Math.min(names.size(), args.length);
            Set<Entry<String, Object>> set = new LinkedHashSet<>(lim);
            for (int i = 0; i < lim; i++) {
                if (args[i] != null) {
                    set.add(new SimpleImmutableEntry<>(names.get(i), args[i]));
                }
            }
            return set;
        }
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

    private static final class CachedActionMeta {
        final String trimmedCmd;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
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

    /** Pre-linked compile-time carrier for parametric {@link VanillaCommandPayload} with epoch-validated inline cache. */
    static final class LinkedTemplateAction {
        @Nullable final TemplateContextChain<?> tc;
        final String rawTemplate;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        volatile TemplateSiteCache siteCache;

        LinkedTemplateAction(VanillaCommandPayload payload) {
            this.rawTemplate = payload.rawCommand();
            this.tc = payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc ? rawTc : null;
            this.parsedTemplate = this.tc != null ? this.tc.parsedTemplate() : StringTemplateParser.parse(this.rawTemplate);
        }
    }

    /** Pre-linked compile-time carrier for {@link MacroTemplateSlot} with epoch-validated inline cache. */
    static final class LinkedMacroSlot {
        final MacroTemplateSlot slot;
        volatile MacroSiteCache siteCache;
        volatile long siteEpoch;

        LinkedMacroSlot(MacroTemplateSlot slot) {
            this.slot = slot;
        }
    }

    /** Per-callsite 32-entry direct-mapped inline cache for {@link #invokeTemplateAction}. */
    static final class TemplateSiteCache {
        final long epoch;
        final List<String> fnParams;
        final MacroTemplateSlot slot;
        @Nullable final TemplateContextChain<?> tc;
        final StringTemplateParser.ParsedTemplate parsedTemplate;
        final boolean hasStructuralKind;
        final MacroSiteEntry[] table = new MacroSiteEntry[MACRO_SITE_CACHE_SIZE];

        TemplateSiteCache(
                long epoch,
                String rawTemplate,
                List<String> fnParams,
                @Nullable TemplateContextChain<?> tc,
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

        CachedCommandEntry(String trimmedCmd, ContextChain<CommandSourceStack> chain) {
            this.trimmedCmd = trimmedCmd;
            this.chain = chain;
            this.meta = new CachedActionMeta(trimmedCmd, chain);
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
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        List<String> targetParams = desc.targetParamNames();
        Object[] out = new Object[targetParams.size()];

        CompoundTag storageCmp = null;
        if (desc.argStorageNs() != null) {
            CompoundTag root = level.getServer().getCommandStorage().get(BlockRuntimeOps.toIdentifier(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(root, desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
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
                Tag raw = NbtRuntimeOps.readMcTagPath(saved, ep);
                if (raw instanceof CompoundTag cmp) {
                    entityCmp = cmp;
                }
            }
        }
        CompoundTag blockCmp = null;
        if (desc.argBlockPos() != null) {
            blockCmp = readBlockCompoundArg(level, x, y, z, desc.argBlockPos(), desc.argBlockPath());
        }

        List<String> boundNames = desc.boundArgNames();
        List<Expr> boundExprs = desc.boundArgExprs();

        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            Expr bound = null;
            for (int b = 0; b < boundNames.size() && b < boundExprs.size(); b++) {
                if (boundNames.get(b).equals(name)) {
                    bound = boundExprs.get(b);
                    break;
                }
            }
            if (bound != null) {
                out[i] = NbtRuntimeOps.evalExpr(bound, level, exec, x, y, z, callerArgs, callerParams);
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
            ServerLevel level, double x, double y, double z, CoordExpr posExpr, @Nullable CompiledPath path
    ) {
        double bx = posExpr.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + posExpr.x().value() : posExpr.x().value();
        double by = posExpr.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + posExpr.y().value() : posExpr.y().value();
        double bz = posExpr.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + posExpr.z().value() : posExpr.z().value();
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!BlockRuntimeOps.isPosLoaded(level, pos)) return null;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return null;
        CompoundTag full = be.saveWithFullMetadata(level.registryAccess());
        Tag raw = (path == null || path.isEmpty()) ? full : NbtRuntimeOps.readMcTagPath(full, path);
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
                LinkedVanillaAction la = ACTION_META_CACHE.get(payload);
                if (la == null) {
                    la = new LinkedVanillaAction(payload);
                    ACTION_META_CACHE.put(payload, la);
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
                executeChainOnSharedContext(state, execLevel, trimOptionalPrefix(input.trim()), chain);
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
        if (la.meta.isDirectLeaf) {
            executeDirectLeaf(state, execLevel, la.meta);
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

    @Nullable
    private static Object permissionKey(@Nullable JitExecState state) {
        if (state != null && state.baseSource instanceof CommandSourceStack base) {
            return base.permissions();
        }
        return null;
    }

    /**
     * ADR-1 &amp; ADR-2 parameterized Brigadier {@link TemplateContextChain} execution hook with
     * a 32-entry direct-mapped per-site inline cache and general structural fast-paths
     * ({@link CachedMacroFnTarget}, {@link CachedStorageOp}, {@link CachedScoreOp},
     * {@link ParsedDataGetEntity}, and cached instantiated {@link ContextChain}s).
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
            long ep = RELOAD_EPOCH.get();
            TemplateSiteCache siteCache = resolveTemplateSiteCache(templateObj, fnParams, ep);
            if (siteCache == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }

            MacroTemplateSlot slot = siteCache.slot;
            int pCount = slot.paramCount();
            if (slot.allParamsResolved() && macroArgs != null) {
                if (pCount == 1) {
                    int s0 = slot.paramSlot(0);
                    if (s0 >= 0 && s0 < macroArgs.length) {
                        Object a0 = macroArgs[s0];
                        if (isImmutableMacroCacheKey(a0)) {
                            int bucket = mix32(a0.hashCode()) & MACRO_SITE_CACHE_MASK;
                            MacroSiteEntry entry = siteCache.table[bucket];
                            if (entry != null && entry.k1 == null && entry.kMulti == null && a0.equals(entry.k0)
                                    && (entry.permsKey == null || Objects.equals(entry.permsKey, permissionKey(state)))) {
                                executeTemplateCachedPayload(state, execLevel, entry.payload);
                                return;
                            }
                            Object curPerm = permissionKey(state);
                            Object resolved = resolveAndCacheTemplateMiss(
                                    state, execLevel, siteCache, bucket, a0, null, null, curPerm, macroArgs, fnParams);
                            if (resolved != null) {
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
                        if (isImmutableMacroCacheKey(a0) && isImmutableMacroCacheKey(a1)) {
                            int bucket = mix32(a0.hashCode() * 31 + a1.hashCode()) & MACRO_SITE_CACHE_MASK;
                            MacroSiteEntry entry = siteCache.table[bucket];
                            if (entry != null && entry.k1 != null && entry.kMulti == null
                                    && a0.equals(entry.k0) && a1.equals(entry.k1)
                                    && (entry.permsKey == null || Objects.equals(entry.permsKey, permissionKey(state)))) {
                                executeTemplateCachedPayload(state, execLevel, entry.payload);
                                return;
                            }
                            Object curPerm = permissionKey(state);
                            Object resolved = resolveAndCacheTemplateMiss(
                                    state, execLevel, siteCache, bucket, a0, a1, null, curPerm, macroArgs, fnParams);
                            if (resolved != null) {
                                executeTemplateCachedPayload(state, execLevel, resolved);
                            }
                            return;
                        }
                    }
                } else if (pCount == 0) {
                    MacroSiteEntry entry = siteCache.table[0];
                    if (entry != null && entry.k0 == ZERO_ARG_KEY
                            && (entry.permsKey == null || Objects.equals(entry.permsKey, permissionKey(state)))) {
                        executeTemplateCachedPayload(state, execLevel, entry.payload);
                        return;
                    }
                    Object curPerm = permissionKey(state);
                    Object resolved = resolveAndCacheTemplateMiss(
                            state, execLevel, siteCache, 0, ZERO_ARG_KEY, null, null, curPerm, macroArgs, fnParams);
                    if (resolved != null) {
                        executeTemplateCachedPayload(state, execLevel, resolved);
                    }
                    return;
                } else if (allTupleArgsImmutable(slot, macroArgs, pCount)) {
                    int h = 1;
                    for (int i = 0; i < pCount; i++) {
                        h = 31 * h + macroArgs[slot.paramSlot(i)].hashCode();
                    }
                    int bucket = mix32(h) & MACRO_SITE_CACHE_MASK;
                    MacroSiteEntry entry = siteCache.table[bucket];
                    if (entry != null && entry.kMulti != null && tupleMatches(entry.kMulti, slot, macroArgs, pCount)
                            && (entry.permsKey == null || Objects.equals(entry.permsKey, permissionKey(state)))) {
                        executeTemplateCachedPayload(state, execLevel, entry.payload);
                        return;
                    }
                    Object curPerm = permissionKey(state);
                    Object[] keyTuple = new Object[pCount];
                    for (int i = 0; i < pCount; i++) {
                        keyTuple[i] = macroArgs[slot.paramSlot(i)];
                    }
                    Object resolved = resolveAndCacheTemplateMiss(
                            state, execLevel, siteCache, bucket, null, null, keyTuple, curPerm, macroArgs, fnParams);
                    if (resolved != null) {
                        executeTemplateCachedPayload(state, execLevel, resolved);
                    }
                    return;
                }
            }

            executeTemplateUncached(state, execLevel, siteCache, macroArgs, fnParams);
        } finally {
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    private static boolean allTupleArgsImmutable(MacroTemplateSlot slot, Object[] macroArgs, int pCount) {
        for (int i = 0; i < pCount; i++) {
            int s = slot.paramSlot(i);
            if (s < 0 || s >= macroArgs.length || !isImmutableMacroCacheKey(macroArgs[s])) {
                return false;
            }
        }
        return true;
    }

    private static boolean tupleMatches(Object[] cached, MacroTemplateSlot slot, Object[] macroArgs, int pCount) {
        if (cached.length != pCount) return false;
        for (int i = 0; i < pCount; i++) {
            if (!cached[i].equals(macroArgs[slot.paramSlot(i)])) return false;
        }
        return true;
    }

    @Nullable
    private static TemplateSiteCache resolveTemplateSiteCache(Object templateObj, List<String> fnParams, long ep) {
        if (templateObj instanceof LinkedTemplateAction lta) {
            TemplateSiteCache sc = lta.siteCache;
            if (sc != null && sc.epoch == ep && (sc.fnParams == fnParams || sc.fnParams.equals(fnParams))) {
                return sc;
            }
            sc = new TemplateSiteCache(ep, lta.rawTemplate, fnParams, lta.tc, lta.parsedTemplate);
            lta.siteCache = sc;
            return sc;
        }
        TemplateSiteCache cached = TEMPLATE_SITE_CACHE.get(templateObj);
        if (cached != null && cached.epoch == ep && (cached.fnParams == fnParams || cached.fnParams.equals(fnParams))) {
            return cached;
        }
        TemplateContextChain<?> tc = null;
        String rawTemplate = null;
        if (templateObj instanceof VanillaCommandPayload payload) {
            rawTemplate = payload.rawCommand();
            if (payload.contextChainOrTemplate() instanceof TemplateContextChain<?> rawTc) {
                tc = rawTc;
            }
        } else if (templateObj instanceof TemplateContextChain<?> rawTc) {
            tc = rawTc;
            rawTemplate = tc.rawTemplate();
        } else if (templateObj instanceof String s) {
            rawTemplate = s;
        }
        if (rawTemplate == null) return null;
        StringTemplateParser.ParsedTemplate pt = tc != null ? tc.parsedTemplate() : StringTemplateParser.parse(rawTemplate);
        TemplateSiteCache fresh = new TemplateSiteCache(ep, rawTemplate, fnParams, tc, pt);
        TEMPLATE_SITE_CACHE.put(templateObj, fresh);
        return fresh;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Nullable
    private static Object resolveAndCacheTemplateMiss(
            JitExecState state,
            ServerLevel execLevel,
            TemplateSiteCache siteCache,
            int bucket,
            @Nullable Object k0,
            @Nullable Object k1,
            @Nullable Object[] kMulti,
            @Nullable Object curPerm,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        if (siteCache.hasStructuralKind && execLevel != null && execLevel.getServer() != null) {
            String expanded = siteCache.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            Object structural = tryResolveStructuralMacroPayload(siteCache.slot.kind(), expanded);
            if (structural != null) {
                siteCache.table[bucket] = new MacroSiteEntry(k0, k1, kMulti, null, structural);
                return structural;
            }
        }
        MacroParamMapView argMap = new MacroParamMapView(fnParams, macroArgs);
        if (siteCache.tc != null) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack probeCss = getOrMaterializeDirectCss(state, execLevel, exec);
            Object parseSource = toParseSource(mgr, probeCss);
            ContextChain<CommandSourceStack> instantiated = (ContextChain<CommandSourceStack>) (ContextChain<?>)
                    ((TemplateContextChain<Object>) siteCache.tc).instantiate(parseSource, argMap, unpacker);
            if (instantiated != null) {
                CachedCommandEntry cce = new CachedCommandEntry(siteCache.slot.trimmedTemplate(), instantiated);
                siteCache.table[bucket] = new MacroSiteEntry(k0, k1, kMulti, curPerm, cce);
                return cce;
            }
            String expanded = expandParsedTemplate(siteCache.parsedTemplate, argMap);
            if (expanded != null) {
                executeCachedCommand(state, execLevel, expanded, true);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return null;
        }
        String expanded = siteCache.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
        Object payload = (execLevel != null && execLevel.getServer() != null)
                ? resolveMacroPayload(execLevel, siteCache.slot.kind(), expanded)
                : null;
        if (payload != null) {
            Object perm = (payload instanceof CachedCommandEntry) ? curPerm : null;
            siteCache.table[bucket] = new MacroSiteEntry(k0, k1, kMulti, perm, payload);
            return payload;
        }
        state.lastSuccess = false;
        state.lastResult = 0;
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void executeTemplateUncached(
            JitExecState state,
            ServerLevel execLevel,
            TemplateSiteCache siteCache,
            Object[] macroArgs,
            List<String> fnParams
    ) {
        MacroParamMapView argMap = new MacroParamMapView(fnParams, macroArgs);
        if (siteCache.tc != null) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack probeCss = getOrMaterializeDirectCss(state, execLevel, exec);
            Object parseSource = toParseSource(mgr, probeCss);
            ContextChain<CommandSourceStack> instantiated = (ContextChain<CommandSourceStack>) (ContextChain<?>)
                    ((TemplateContextChain<Object>) siteCache.tc).instantiate(parseSource, argMap, unpacker);
            if (instantiated != null) {
                executeInstantiatedChain(state, execLevel, siteCache.slot.trimmedTemplate(), instantiated);
                return;
            }
        }
        String expanded = expandParsedTemplate(siteCache.parsedTemplate, argMap);
        if (expanded != null) {
            executeCachedCommand(state, execLevel, expanded, true);
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
        }
    }

    private static void executeTemplateCachedPayload(JitExecState state, ServerLevel execLevel, Object payload) {
        if (payload == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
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
    private static Object tryResolveStructuralMacroPayload(MacroTemplateSlot.TemplateKind kind, String expanded) {
        String s = expanded.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty() || s.contains("$(")) return null;
        return switch (kind) {
            case FUNCTION_CALL -> tryParseCachedMacroFnTarget(s);
            case DATA_STORAGE -> tryParseCachedStorageOp(s);
            case DATA_GET_ENTITY -> {
                ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                yield dg.supported() ? dg : null;
            }
            case SCOREBOARD_PLAYERS -> tryParseCachedScoreOp(s);
            case DYNAMIC_HEAD -> {
                CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(s);
                if (fn != null) yield fn;
                CachedStorageOp st = tryParseCachedStorageOp(s);
                if (st != null) yield st;
                ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                if (dg.supported()) yield dg;
                yield tryParseCachedScoreOp(s);
            }
            case GENERAL_COMMAND -> null;
        };
    }

    private static void executeInstantiatedChain(
            JitExecState state,
            ServerLevel execLevel,
            String trimmedCmd,
            ContextChain<CommandSourceStack> chain
    ) {
        String root = firstCommandToken(trimmedCmd);
        CommandContext<CommandSourceStack> top = (chain.getStage() == ContextChain.Stage.EXECUTE
                && chain.nextStage() == null)
                ? chain.getTopContext() : null;
        Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
        if (cmd != null && !(cmd instanceof CustomCommandExecutor<?>) && DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
            Entity exec = (Entity) state.matExecutor;
            CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
            try {
                int result = cmd.run(top.copyFor(css));
                state.lastSuccess = true;
                state.lastResult = result;
            } catch (CommandSyntaxException ex) {
                state.lastSuccess = false;
                state.lastResult = 0;
            } finally {
                if ("team".equals(root) || "data".equals(root)) {
                    state.invalidateCssCache();
                }
            }
            return;
        }
        executeChainOnSharedContext(state, execLevel, trimmedCmd, chain);
    }

    @Nullable
    private static String expandParsedTemplate(StringTemplateParser.ParsedTemplate pt, Map<String, Object> argMap) {
        List<String> vars = pt.variables();
        List<String> values = new ArrayList<>(vars.size());
        for (int i = 0; i < vars.size(); i++) {
            Object v = argMap.get(vars.get(i));
            if (v == null) {
                return null;
            }
            values.add(NbtRuntimeOps.stringifyMacroArg(v));
        }
        return pt.substitute(values);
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
            String dim,
            Object[] macroArgs
    ) {
        if (state == null || state.remainingQuota <= 0 || targetObj == null) {
            return;
        }
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) {
            return;
        }

        ServerLevel execLevel = BlockRuntimeOps.resolveLevelForDim(level, dim);

        if (targetObj instanceof Callee.Tag tagCallee) {
            List<ResourceId> targets = mgr.resolveTagTargetIdsPublic(tagCallee.tagId());
            boolean anyRet = false;
            boolean lastSucc = false;
            int lastVal = 0;
            for (int i = 0; i < targets.size(); i++) {
                if (state.remainingQuota <= 0) break;
                state.hasReturned = false;
                state.returnSuccess = false;
                state.returnValue = 0;
                queueSingleFunctionOnHeap(mgr, targets.get(i), null, state, execLevel, exec,
                        x, y, z, yaw, pitch, ctxFlags, dim);
                if (state.hasReturned) {
                    anyRet = true;
                    lastSucc = state.returnSuccess;
                    lastVal = state.returnValue;
                }
            }
            state.hasReturned = anyRet;
            state.returnSuccess = anyRet && lastSucc;
            state.returnValue = anyRet ? lastVal : 0;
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
                x, y, z, yaw, pitch, ctxFlags, dim);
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
            int ctxFlags,
            String dim
    ) {
        ServerFunctionLibrary lib = mgr.library();
        if (lib == null) return true;
        Optional<CommandFunction<CommandSourceStack>> opt = lib.getFunction(BlockRuntimeOps.toIdentifier(fnId));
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
                //inst = fn.instantiate(macroArgs, mgr.server().getCommands().getDispatcher());
                //? }
            }
            executeFunctionOnSharedContext(state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, dim, inst);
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
        if (rawTextObj instanceof CommandCacheSlot slot) {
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
        if (rawTextObj instanceof CommandCacheSlot slot) {
            String trimmed = slot.trimmedCommand();
            if (trimmed.startsWith("data get entity ") && tryFastDataGetEntityDispatch(state, level, trimmed)) {
                return;
            }
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
            if (mgr != null) {
                mgr.recordOpaqueFallback();
            }
            executeCachedCommandSlot(state, level, slot);
            state.invalidateBlockCache();
            return;
        }
        String rawText = (String) rawTextObj;
        if (tryFastDataGetEntityDispatch(state, level, rawText)) {
            return;
        }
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
                state.matAnchor, state.matDimension);
    }

    @SuppressWarnings("unchecked")
    public static void invokeDynamicMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(desc, execLevel, exec,
                state.matX, state.matY, state.matZ, callerArgs, callerParams);

        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension, argTag, null, null, false, true);
        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
            mgr.runVanillaSubFunction(desc.target(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, state.matDimension, argTag);
        }
        state.invalidateBlockCache();
    }

    @SuppressWarnings("unchecked")
    public static void invokeTagMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(desc, execLevel, exec,
                state.matX, state.matY, state.matZ, callerArgs, callerParams);

        mgr.invokeTagWithMacroArgs(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension, argTag);
        state.invalidateBlockCache();
    }

    private static CompoundTag buildMacroCallCompound(
            SemanticToCfgLowerer.MacroCallDesc desc,
            ServerLevel execLevel,
            Entity exec,
            double x, double y, double z,
            Object[] callerArgs,
            List<String> callerParams
    ) {
        CompoundTag argTag = new CompoundTag();
        if (desc.argStorageNs() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(BlockRuntimeOps.toIdentifier(desc.argStorageNs()));
            Tag raw = NbtRuntimeOps.readMcTagPath(root, desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof CompoundTag cmp) {
                argTag.merge(cmp);
            }
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec, x, y, z, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                Tag raw = NbtRuntimeOps.readMcTagPath(saved, ep);
                if (raw instanceof CompoundTag cmp) {
                    argTag.merge(cmp);
                }
            }
        }
        if (desc.argBlockPos() != null) {
            CompoundTag blockCmp = readBlockCompoundArg(execLevel, x, y, z, desc.argBlockPos(), desc.argBlockPath());
            if (blockCmp != null) {
                argTag.merge(blockCmp);
            }
        }
        List<String> boundNames = desc.boundArgNames();
        List<Expr> boundExprs = desc.boundArgExprs();
        for (int i = 0; i < boundNames.size() && i < boundExprs.size(); i++) {
            Object v = NbtRuntimeOps.evalExpr(boundExprs.get(i), execLevel, exec, x, y, z, callerArgs, callerParams);
            if (v != null) {
                argTag.put(boundNames.get(i), NbtRuntimeOps.javaToMcTag(v));
            }
        }
        return argTag;
    }

    // ---- Hybrid Macro Template Line (PolymorphicMacroCache + Bounded Site IC) ----

    private static final class MacroSiteCache {
        final MacroSiteEntry[] table = new MacroSiteEntry[MACRO_SITE_CACHE_SIZE];
    }

    private static final class MacroSiteEntry {
        final Object k0;
        @Nullable final Object k1;
        @Nullable final Object[] kMulti;
        @Nullable final Object permsKey;
        final Object payload;

        MacroSiteEntry(Object k0, @Nullable Object k1, Object payload) {
            this(k0, k1, null, null, payload);
        }

        MacroSiteEntry(
                @Nullable Object k0,
                @Nullable Object k1,
                @Nullable Object[] kMulti,
                @Nullable Object permsKey,
                Object payload
        ) {
            this.k0 = k0;
            this.k1 = k1;
            this.kMulti = kMulti;
            this.permsKey = permsKey;
            this.payload = payload;
        }
    }

    private record CachedMacroFnTarget(
            ResourceId targetId,
            boolean isTag,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode,
            Identifier argStorageId,
            CompiledPath argStoragePath,
            CompoundTag inlineArgTag,
            String rawExpanded
    ) {}

    private enum StorageMacroOpType {
        MODIFY_FROM_STORAGE, MODIFY_VALUE, REMOVE, GET, MERGE
    }

    private record CachedStorageOp(
            StorageMacroOpType opType,
            Identifier dstId,
            CompiledPath dstPath,
            StorageOpKind modifyKind,
            Identifier srcId,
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

    private static boolean isImmutableMacroCacheKey(Object v) {
        return v instanceof String || v instanceof Number || v instanceof Boolean;
    }

    private static int mix32(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        return h;
    }

    private static MacroSiteCache getOrCreateMacroSiteCache(MacroTemplateSlot slot) {
        return MACRO_SITE_CACHE.computeIfAbsent(slot, k -> new MacroSiteCache());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void invokeMacroTemplateLine(
            JitExecState state,
            ServerLevel level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        // ADR-1: Try PolymorphicMacroCache first for structural/keyword macros (e.g. $scoreboard players $(op) ...)
        String rawTemplateStr = rawTemplateObj instanceof LinkedMacroSlot linked
                ? linked.slot.rawTemplate()
                : (rawTemplateObj instanceof MacroTemplateSlot slot
                        ? slot.rawTemplate()
                        : (rawTemplateObj instanceof String s ? s : null));
        ServerJitManager polyMgr = rawTemplateStr != null ? ServerJitManager.resolveFromState(state, level) : null;
        if (polyMgr != null) {
            PolymorphicMacroCache<?> poly = polyMgr.lookupPolymorphicMacroCache(rawTemplateStr);
            if (poly != null) {
                ServerLevel execLevel = resolveMaterializedLevel(state, level);
                List<String> fnParams = fnParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();
                MacroParamMapView argMap = new MacroParamMapView(fnParams, macroArgs);
                Entity exec = (Entity) state.matExecutor;
                CommandSourceStack probeCss = getOrMaterializeDirectCss(state, execLevel, exec);
                Object parseSource = toParseSource(polyMgr, probeCss);
                ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) (ContextChain<?>)
                        ((PolymorphicMacroCache<Object>) poly).instantiate(parseSource, argMap, polyMgr.activeArgUnpacker());
                if (chain != null) {
                    executeInstantiatedChain(state, execLevel, trimOptionalPrefix(rawTemplateStr.trim()), chain);
                    state.invalidateBlockCache();
                    polyMgr.recordMacroTemplateFastDispatch();
                    return;
                }
            }
        }

        if (rawTemplateObj instanceof LinkedMacroSlot linked) {
            long ep = RELOAD_EPOCH.get();
            MacroSiteCache cache = linked.siteCache;
            if (cache == null || linked.siteEpoch != ep) {
                cache = new MacroSiteCache();
                linked.siteCache = cache;
                linked.siteEpoch = ep;
            }
            invokeMacroTemplateSlotWithCache(state, level, linked.slot, cache, macroArgs);
            return;
        }
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            invokeMacroTemplateSlot(state, level, slot, macroArgs);
            return;
        }
        String expanded = (String) rawTemplateObj;
        List<String> lineParams = (List<String>) lineParamNamesObj;
        List<String> fnParams = (List<String>) fnParamNamesObj;
        for (int i = 0; i < lineParams.size(); i++) {
            String pname = lineParams.get(i);
            int idx = fnParams.indexOf(pname);
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                expanded = expanded.replace("$(" + pname + ")", NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]));
            }
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Object payload = resolveMacroPayload(execLevel, MacroTemplateSlot.TemplateKind.DYNAMIC_HEAD, expanded);
        executeMacroPayload(state, execLevel, payload);
    }

    private static void invokeMacroTemplateSlot(
            JitExecState state,
            ServerLevel level,
            MacroTemplateSlot slot,
            Object[] macroArgs
    ) {
        MacroSiteCache cache = MACRO_SITE_CACHE.get(slot);
        if (cache == null) {
            cache = new MacroSiteCache();
            MACRO_SITE_CACHE.put(slot, cache);
        }
        invokeMacroTemplateSlotWithCache(state, level, slot, cache, macroArgs);
    }

    private static void invokeMacroTemplateSlotWithCache(
            JitExecState state,
            ServerLevel level,
            MacroTemplateSlot slot,
            MacroSiteCache cache,
            Object[] macroArgs
    ) {
        int pCount = slot.paramCount();
        if (pCount == 1 && slot.allParamsResolved() && macroArgs != null) {
            int s0 = slot.paramSlot(0);
            if (s0 >= 0 && s0 < macroArgs.length) {
                Object a0 = macroArgs[s0];
                if (isImmutableMacroCacheKey(a0)) {
                    int bucket = mix32(a0.hashCode()) & MACRO_SITE_CACHE_MASK;
                    MacroSiteEntry entry = cache.table[bucket];
                    if (entry != null && entry.k1 == null && a0.equals(entry.k0)) {
                        ServerLevel execLevel = resolveMaterializedLevel(state, level);
                        executeMacroPayload(state, execLevel, entry.payload);
                        return;
                    }
                    String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
                    ServerLevel execLevel = resolveMaterializedLevel(state, level);
                    Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.table[bucket] = new MacroSiteEntry(a0, null, payload);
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
                if (isImmutableMacroCacheKey(a0) && isImmutableMacroCacheKey(a1)) {
                    int bucket = mix32(a0.hashCode() * 31 + a1.hashCode()) & MACRO_SITE_CACHE_MASK;
                    MacroSiteEntry entry = cache.table[bucket];
                    if (entry != null && entry.k1 != null && a0.equals(entry.k0) && a1.equals(entry.k1)) {
                        ServerLevel execLevel = resolveMaterializedLevel(state, level);
                        executeMacroPayload(state, execLevel, entry.payload);
                        return;
                    }
                    String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
                    ServerLevel execLevel = resolveMaterializedLevel(state, level);
                    Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.table[bucket] = new MacroSiteEntry(a0, a1, payload);
                    }
                    executeMacroPayload(state, execLevel, payload);
                    return;
                }
            }
        }

        String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
        int bucket = mix32(expanded.hashCode()) & MACRO_SITE_CACHE_MASK;
        MacroSiteEntry entry = cache.table[bucket];
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        if (entry != null && entry.k1 == null && expanded.equals(entry.k0)) {
            executeMacroPayload(state, execLevel, entry.payload);
            return;
        }
        Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
        if (payload != null) {
            cache.table[bucket] = new MacroSiteEntry(expanded, null, payload);
        }
        executeMacroPayload(state, execLevel, payload);
    }

    private static Object resolveMacroPayload(
            ServerLevel execLevel,
            MacroTemplateSlot.TemplateKind kind,
            String expanded
    ) {
        String s = expanded.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return null;

        if (!s.contains("$(")) {
            switch (kind) {
                case FUNCTION_CALL -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(s);
                    if (fn != null) return fn;
                }
                case DATA_STORAGE -> {
                    CachedStorageOp st = tryParseCachedStorageOp(s);
                    if (st != null) return st;
                }
                case DATA_GET_ENTITY -> {
                    ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                    if (dg.supported()) return dg;
                }
                case SCOREBOARD_PLAYERS -> {
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case DYNAMIC_HEAD -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(s);
                    if (fn != null) return fn;
                    CachedStorageOp st = tryParseCachedStorageOp(s);
                    if (st != null) return st;
                    ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                    if (dg.supported()) return dg;
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case GENERAL_COMMAND -> {}
            }
        }
        return execLevel != null ? lookupOrParseCommand(execLevel.getServer(), s, true) : null;
    }

    private static void executeMacroPayload(JitExecState state, ServerLevel execLevel, Object payload) {
        if (payload == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (payload instanceof CachedCommandEntry entry) {
            executeCachedEntry(state, execLevel, entry);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedMacroFnTarget fn) {
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            if (mgr != null && executeCachedMacroFnTarget(mgr, state, execLevel, fn)) {
                mgr.recordMacroTemplateFastDispatch();
                return;
            }
            CachedCommandEntry fallback = execLevel != null
                    ? lookupOrParseCommand(execLevel.getServer(), fn.rawExpanded(), true) : null;
            executeCachedEntry(state, execLevel, fallback);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedStorageOp st) {
            executeCachedStorageOp(state, execLevel, st);
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof ParsedDataGetEntity dg) {
            executeParsedDataGetEntity(state, execLevel, dg);
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof CachedScoreOp sc) {
            executeCachedScoreOp(state, execLevel, sc);
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
        }
    }

    private static CachedMacroFnTarget tryParseCachedMacroFnTarget(String s) {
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
            if (Identifier.tryParse(tagStr) == null) return null;
            try {
                return new CachedMacroFnTarget(ResourceId.parse(tagStr), true,
                        storeHolder, storeObj, storeSuccessMode, null, null, null, s);
            } catch (Exception e) {
                return null;
            }
        }

        if (Identifier.tryParse(fnToken) == null) return null;
        ResourceId fnId;
        try {
            fnId = ResourceId.parse(fnToken);
        } catch (Exception e) {
            return null;
        }

        Identifier argStorageId = null;
        CompiledPath argStoragePath = null;
        CompoundTag inlineArgTag = null;
        if (sp >= 0) {
            String tail = rest.substring(sp + 1).trim();
            if (tail.startsWith("with storage ")) {
                String stSpec = tail.substring(13).trim();
                int sp2 = stSpec.indexOf(' ');
                String nsTok = sp2 < 0 ? stSpec : stSpec.substring(0, sp2);
                argStorageId = BlockRuntimeOps.parseIdentifierCached(nsTok);
                if (argStorageId == null) return null;
                try {
                    argStoragePath = sp2 < 0 ? CompiledPath.ROOT : NbtRuntimeOps.parseCompiledPathCached(stSpec.substring(sp2 + 1).trim());
                } catch (Exception e) {
                    return null;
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
        Entity exec = (Entity) state.matExecutor;
        if (fn.isTag()) {
            return mgr.tryInvokeTagFromRuntime(
                    fn.targetId(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor, state.matDimension,
                    fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode());
        }
        CompoundTag argTag = fn.inlineArgTag();
        if (fn.argStorageId() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(fn.argStorageId());
            Tag raw = NbtRuntimeOps.readMcTagPath(root, fn.argStoragePath());
            if (!(raw instanceof CompoundTag cmp)) return false;
            argTag = cmp;
        }
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fn.targetId(), state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
                argTag, fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode(), false);
        return outcome != ExecOutcome.PRE_EXEC_FALLBACK;
    }

    private static CachedStorageOp tryParseCachedStorageOp(String s) {
        if (s.startsWith("data modify storage ")) {
            String rest = s.substring("data modify storage ".length()).trim();
            int spNs = rest.indexOf(' ');
            if (spNs <= 0) return null;
            Identifier dstId = BlockRuntimeOps.parseIdentifierCached(rest.substring(0, spNs));
            if (dstId == null) return null;
            String afterNs = rest.substring(spNs + 1).trim();

            StorageOpKind modifyKind;
            String opKw;
            int opIdx = findTopLevelModifyKeyword(afterNs);
            if (opIdx <= 0) return null;
            String dstPathRaw = afterNs.substring(0, opIdx).trim();
            String tail = afterNs.substring(opIdx + 1).trim();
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
            CompiledPath dstPath;
            try {
                dstPath = NbtRuntimeOps.parseCompiledPathCached(dstPathRaw);
            } catch (Exception e) {
                return null;
            }
            if (opKw.startsWith("from storage ")) {
                String srcPart = opKw.substring("from storage ".length()).trim();
                int spSrc = srcPart.indexOf(' ');
                if (spSrc <= 0) return null;
                Identifier srcId = BlockRuntimeOps.parseIdentifierCached(srcPart.substring(0, spSrc));
                if (srcId == null) return null;
                try {
                    CompiledPath srcPath = NbtRuntimeOps.parseCompiledPathCached(srcPart.substring(spSrc + 1).trim());
                    if (NbtRuntimeOps.hasComplexSegment(srcPath)) return null;
                    return new CachedStorageOp(StorageMacroOpType.MODIFY_FROM_STORAGE,
                            dstId, dstPath, modifyKind, srcId, srcPath, null, false, 1.0);
                } catch (Exception e) {
                    return null;
                }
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
            Identifier dstId = BlockRuntimeOps.parseIdentifierCached(rest.substring(0, sp));
            if (dstId == null) return null;
            try {
                CompiledPath dstPath = NbtRuntimeOps.parseCompiledPathCached(rest.substring(sp + 1).trim());
                return new CachedStorageOp(StorageMacroOpType.REMOVE,
                        dstId, dstPath, StorageOpKind.SET, null, null, null, false, 1.0);
            } catch (Exception e) {
                return null;
            }
        }
        if (s.startsWith("data merge storage ")) {
            String rest = s.substring("data merge storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            Identifier dstId = BlockRuntimeOps.parseIdentifierCached(rest.substring(0, sp));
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
            Identifier dstId = BlockRuntimeOps.parseIdentifierCached(rest.substring(0, sp));
            if (dstId == null) return null;
            String after = rest.substring(sp + 1).trim();
            if (after.isEmpty()) return null;
            try {
                StringReader reader = new StringReader(after);
                int pStart = reader.getCursor();
                NbtPathArgument.nbtPath().parse(reader);
                String pathStr = after.substring(pStart, reader.getCursor());
                CompiledPath dstPath = NbtRuntimeOps.parseCompiledPathCached(pathStr);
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
                if (c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == qChar) {
                    inQuote = false;
                }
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
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        CommandStorage storage = execLevel.getServer().getCommandStorage();
        switch (op.opType()) {
            case MODIFY_FROM_STORAGE -> {
                CompoundTag srcRoot = storage.get(op.srcId());
                Tag srcVal = NbtRuntimeOps.readMcTagPath(srcRoot, op.srcPath());
                if (srcVal == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = NbtRuntimeOps.modifyMcTagPath(dstRoot, op.dstPath(), op.modifyKind(), srcVal);
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MODIFY_VALUE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = NbtRuntimeOps.modifyMcTagPath(dstRoot, op.dstPath(), op.modifyKind(), op.literalValue().copy());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case REMOVE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = NbtRuntimeOps.removeMcTagPath(dstRoot, op.dstPath());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MERGE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = NbtRuntimeOps.modifyMcTagPath(dstRoot, CompiledPath.ROOT, StorageOpKind.MERGE, op.literalValue().copy());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case GET -> {
                CompoundTag root = storage.get(op.dstId());
                Tag found = NbtRuntimeOps.readMcTagPath(root, op.dstPath());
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
                    state.lastResult = Mth.floor(nt.doubleValue() * op.scale());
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
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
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

    // ---- Fast Filtered `data get entity` Dispatch ----

    private record ParsedDataGetEntity(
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

    private static ParsedDataGetEntity parseDataGetEntityCached(String cmd) {
        return DATA_GET_ENTITY_CACHE.computeIfAbsent(cmd, CommandDispatchRuntimeOps::parseDataGetEntity);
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
            if (selector.getMaxResults() > 1) {
                return ParsedDataGetEntity.UNSUPPORTED;
            }
            String targetRaw = rest.substring(targetStart, reader.getCursor());
            if (!reader.canRead() || reader.peek() != ' ') {
                return ParsedDataGetEntity.UNSUPPORTED;
            }
            reader.skip();
            NbtPathArgument.NbtPath nbtPath = NbtPathArgument.nbtPath().parse(reader);
            boolean hasScale = false;
            double scale = 1.0;
            if (reader.canRead()) {
                if (reader.peek() != ' ') return ParsedDataGetEntity.UNSUPPORTED;
                reader.skip();
                scale = reader.readDouble();
                if (!Double.isFinite(scale) || reader.canRead()) {
                    return ParsedDataGetEntity.UNSUPPORTED;
                }
                hasScale = true;
            }
            boolean isPlainSelf = "@s".equals(targetRaw);
            SelectorPlan plan = null;
            if (!isPlainSelf) {
                try {
                    plan = SelectorPlan.parse(targetRaw);
                } catch (Exception ignored) {
                    plan = null;
                }
            }
            return new ParsedDataGetEntity(true, isPlainSelf, plan, selector, nbtPath, hasScale, scale);
        } catch (Exception e) {
            return ParsedDataGetEntity.UNSUPPORTED;
        }
    }

    private static boolean tryFastDataGetEntityDispatch(
            JitExecState state,
            ServerLevel fallbackLevel,
            String rawCmd
    ) {
        if (rawCmd == null) return false;
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (!cmd.startsWith("data get entity ")) return false;
        ParsedDataGetEntity parsed = parseDataGetEntityCached(cmd);
        if (!parsed.supported()) return false;
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        executeParsedDataGetEntity(state, execLevel, parsed);
        return true;
    }

    private static void executeParsedDataGetEntity(
            JitExecState state,
            ServerLevel execLevel,
            ParsedDataGetEntity parsed
    ) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        Entity exec = (Entity) state.matExecutor;
        Entity target;
        if (parsed.isPlainSelf()) {
            target = exec;
        } else if (parsed.selectorPlan() != null && SelectorRuntimeOps.compileSelector(parsed.selectorPlan()).fastPath) {
            target = SelectorRuntimeOps.selectSingleEntity(execLevel, exec, state.matX, state.matY, state.matZ, parsed.selectorPlan());
        } else {
            try {
                CommandSourceStack css = deriveSourceFromBase(
                        state, execLevel, exec, state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor, state.matDimension,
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
            state.lastResult = Mth.floor(nt.doubleValue() * parsed.scale());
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
        CachedCommandEntry entry = CMD_SLOT_CACHE.get(slot);
        if (entry == null && execLevel != null) {
            entry = lookupOrParseCommand(execLevel.getServer(), cmd, false);
            if (entry != null) {
                CMD_SLOT_CACHE.put(slot, entry);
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
                : (state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        CommandSourceStack fallbackBase = state.baseSource instanceof CommandSourceStack b ? b : null;
        CachedCommandEntry entry = lookupOrParseCommand(server, cmd, useMacroCache, fallbackBase);
        executeCachedEntry(state, execLevel, entry);
    }

    @Nullable
    private static CachedCommandEntry lookupOrParseCommand(
            @Nullable MinecraftServer server, String cmd, boolean useMacroCache
    ) {
        return lookupOrParseCommand(server, cmd, useMacroCache, null);
    }

    @Nullable
    private static CachedCommandEntry lookupOrParseCommand(
            @Nullable MinecraftServer server,
            String cmd,
            boolean useMacroCache,
            @Nullable CommandSourceStack fallbackBase
    ) {
        if (server == null) return null;
        BoundedReadCache<String, CachedCommandEntry> map = useMacroCache ? MACRO_CMD_CACHE : OPAQUE_CMD_CACHE;
        CachedCommandEntry entry = map.get(cmd);
        if (entry != null) return entry;
        ContextChain<CommandSourceStack> chain = parseCommandChain(server, cmd, fallbackBase);
        if (chain == null) return null;
        entry = new CachedCommandEntry(cmd, chain);
        map.put(cmd, entry);
        return entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, @Nullable CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (entry.meta.isDirectLeaf) {
            executeDirectLeaf(state, execLevel, entry.meta);
            return;
        }
        executeChainOnSharedContext(state, execLevel, entry.trimmedCmd, entry.chain);
    }

    private static void executeDirectLeaf(JitExecState state, ServerLevel execLevel, CachedActionMeta meta) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        Entity exec = (Entity) state.matExecutor;
        CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
        try {
            int result = meta.directLeafCmd.run(meta.directTopCtx.copyFor(css));
            state.lastSuccess = true;
            state.lastResult = result;
        } catch (CommandSyntaxException ex) {
            state.lastSuccess = false;
            state.lastResult = 0;
        } finally {
            if (meta.mayMutateCss) {
                state.invalidateCssCache();
            }
        }
    }

    private static void executeUnboundActionOnSharedContext(
            JitExecState state,
            ServerLevel execLevel,
            UnboundEntryAction<CommandSourceStack> unbound
    ) {
        if (state.remainingQuota <= 0) {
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
                    state.matAnchor, state.matDimension,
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
        if (state.remainingQuota <= 0) {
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
                    state.matAnchor, state.matDimension,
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
            String dim,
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
                    state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, dim, CommandResultCallback.EMPTY);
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
                Math.max(1, state.remainingQuota), Math.max(1, maxForks), Profiler.get())) {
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

        // Flush any pending newTopCommands before measuring watermark
        ecPushNewCommands(ctx);
        Deque<CommandQueueEntry<CommandSourceStack>> queue = ecGetCommandQueue(ctx);
        int watermark = queue != null ? queue.size() : 0;
        int savedFrameDepth = ecGetCurrentFrameDepth(ctx);
        int subFrameDepth = Math.max(1, savedFrameDepth + 1);

        ReusableReturnControl retCtrl = acquireReturnControl(state, ctx, subFrameDepth);
        try {
            ecSetCommandQuota(ctx, state.remainingQuota);
            ecSetCurrentFrameDepth(ctx, subFrameDepth);
            Frame subFrame = retCtrl.frameForDepth(subFrameDepth);
            ctx.queueNext(new CommandQueueEntry<>(subFrame, entryAction));

            if (queue != null) {
                ecPushNewCommands(ctx);
                while (queue.size() > watermark) {
                    if (ecGetCommandQuota(ctx) <= 0 || ecIsQueueOverflow(ctx)) {
                        ctx.discardAtDepthOrHigher(subFrameDepth);
                        ecClearNewTopCommands(ctx);
                        break;
                    }
                    CommandQueueEntry<CommandSourceStack> next = queue.pollFirst();
                    if (next == null) break;
                    ecSetCurrentFrameDepth(ctx, next.frame().depth());
                    next.execute(ctx);
                    if (ecIsQueueOverflow(ctx)) {
                        ctx.discardAtDepthOrHigher(subFrameDepth);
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

    private static Object toParseSource(@Nullable ServerJitManager mgr, CommandSourceStack css) {
        //? if >=26.4 {
        if (css != null && css.getLevel() != null && css.getServer() != null
                && css.getServer().reloadableRegistries() != null) {
            if (mgr != null) {
                return mgr.cachedParseContext(css);
            }
            return ParseContext.of(css);
        }
        return css;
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
            CommandSourceStack compSource = server.getFunctions() != null
                    ? server.getFunctions().getGameLoopSender()
                    : fallbackBase;
            if (compSource == null) return null;
            //? if >=26.4 {
            ParseBox.Result parsed = server.getCommands().parseBox().parse(cmd, ParseContext.of(compSource));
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
                && Objects.equals(state.cachedCssDim, state.matDimension)
                && Objects.equals(state.cachedCssCustomName, curCustomName)) {
            return cached;
        }
        CommandSourceStack css = deriveSourceFromBase(
                state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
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
        state.cachedCssDim = state.matDimension;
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
            @Nullable String dim,
            @Nullable CommandResultCallback callback
    ) {
        if (state == null || !(state.baseSource instanceof CommandSourceStack base)) {
            return materializeSource(level, exec, x, y, z, yaw, pitch, anchorFlags, dim, callback);
        }
        ServerLevel actualLevel = BlockRuntimeOps.resolveLevelForDim(level, dim);
        CommandSourceStack css = base;

        if (exec != null) {
            if (css.getEntity() != exec) {
                css = css.withEntity(exec);
            }
        } else if (css.getEntity() != null) {
            // Synthetic edge case: base had an entity but target executor is null -> preserve perms & silence safely
            css = materializeSource(actualLevel, null, x, y, z, yaw, pitch, anchorFlags, dim, callback)
                    .withPermission(base.permissions());
            return css;
        }

        if (actualLevel != null && css.getLevel() != actualLevel) {
            css = css.withLevel(actualLevel);
        }
        Vec3 curPos = css.getPosition();
        if (curPos.x != x || curPos.y != y || curPos.z != z) {
            css = css.withPosition(new Vec3(x, y, z));
        }
        Vec2 curRot = css.getRotation();
        if (curRot.x != pitch || curRot.y != yaw) {
            css = css.withRotation(new Vec2(pitch, yaw));
        }
        EntityAnchorArgument.Anchor wantAnchor = (anchorFlags & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES
                : EntityAnchorArgument.Anchor.FEET;
        if (css.getAnchor() != wantAnchor) {
            css = css.withAnchor(wantAnchor);
        }
        CommandResultCallback effectiveCb = callback != null ? callback : CommandResultCallback.EMPTY;
        if (css.callback() != effectiveCb) {
            css = css.withCallback(effectiveCb);
        }
        return css;
    }

    public static CommandSourceStack materializeSource(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable String dim,
            @Nullable CommandResultCallback callback
    ) {
        ServerLevel actualLevel = BlockRuntimeOps.resolveLevelForDim(level, dim);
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
        if (state.matLevel instanceof ServerLevel sl) {
            fallback = sl;
        }
        return BlockRuntimeOps.resolveLevelForDim(fallback, state.matDimension);
    }
}
