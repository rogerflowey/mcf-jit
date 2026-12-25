package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommandSourceStack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
//? if >=1.21.11 {
import net.minecraft.util.Util;
//? } else {
//import net.minecraft.Util;
//? }
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.execution.CustomCommandExecutor;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.commands.FunctionCommand;
//? if >=1.21.11 {
import net.minecraft.server.permissions.PermissionSet;
//? } else {
//import net.minecraft.world.phys.Vec2;
//import net.minecraft.world.phys.Vec3;
//? }
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.util.profiling.ProfilerFiller;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Deduplicated fast executor for {@link net.minecraft.world.level.BaseCommandBlock} (MC 1.20.4–1.21.11):
 * <ul>
 *   <li><b>Per-block intrinsic inline cache</b> ({@link CommandBlockJitCacheAccess}): steady-state
 *       repeating command blocks execute with zero map lookup, zero Brigadier parse, and automatic
 *       invalidation on {@code setCommand}, {@code load}, and {@code /reload}.</li>
 *   <li><b>Level 1A (Direct Function Fast-Path)</b>: plain {@code function <id>} command blocks
 *       bypass {@code ExecutionContext}/{@code BuildContexts}/{@code FunctionCommand} and invoke
 *       MCF-JIT compiled functions directly while emitting 100% bit-exact {@code lastOutput},
 *       admin broadcasts, and {@code successCount}.</li>
 *   <li><b>Level 2 (Universal Zero-Reparse Cached {@link ContextChain})</b>: every command block
 *       (including output-tracking blocks, modded commands, and cached syntax errors) parses at most
 *       once per {@code (normalizedCommand, permKey)} with a detached parse source inside a bounded
 *       4096-entry cache and executes via {@link Commands#executeCommandInContext}.</li>
 * </ul>
 */
public final class CommandBlockJitExecutor {

    /** Bounded per-server deduplication cache cap preventing leaks from self-modifying command blocks. */
    public static final int MAX_CACHE_ENTRIES = 4096;

    private static final Mc121ArgUnpacker DEFAULT_PERM_UNPACKER = new Mc121ArgUnpacker();
    @Nullable
    private static final Field F_CSS_SOURCE = findCssSourceField();

    private record CacheKey(String normalizedCommand, @Nullable Object permKey) {}

    /**
     * Deduplicated parsed entry for one {@code (normalizedCommand, permKey)} pair within an epoch.
     */
    public static final class CompiledCommandEntry {
        final long epoch;
        final String normalizedCommand;
        @Nullable final Object permKey;
        @Nullable final ContextChain<CommandSourceStack> chain;
        @Nullable final CommandSyntaxException syntaxError;
        @Nullable final net.minecraft.resources.Identifier directFunctionId;

        CompiledCommandEntry(
                long epoch,
                String normalizedCommand,
                @Nullable Object permKey,
                @Nullable ContextChain<CommandSourceStack> chain,
                @Nullable CommandSyntaxException syntaxError,
                @Nullable net.minecraft.resources.Identifier directFunctionId
        ) {
            this.epoch = epoch;
            this.normalizedCommand = normalizedCommand;
            this.permKey = permKey;
            this.chain = chain;
            this.syntaxError = syntaxError;
            this.directFunctionId = directFunctionId;
        }

        public boolean isSyntaxError() { return syntaxError != null; }
        public String normalizedCommand() { return normalizedCommand; }
    }

    private final ServerJitManager mgr;
    private final BoundedReadCache<CacheKey, CompiledCommandEntry> cache = new BoundedReadCache<>(MAX_CACHE_ENTRIES);
    private final AtomicLong epoch = new AtomicLong(1L);

    private volatile boolean enabled = !"false".equalsIgnoreCase(System.getProperty("mcfjit.enabled"));

    // Telemetry counters
    private final LongAdder totalExecutions = new LongAdder();
    private final LongAdder inlineCacheHits = new LongAdder();
    private final LongAdder dedupCacheHits = new LongAdder();
    private final LongAdder parseCount = new LongAdder();
    private final LongAdder level1FunctionHits = new LongAdder();
    private final LongAdder level2Hits = new LongAdder();
    private final LongAdder syntaxErrorHits = new LongAdder();

    CommandBlockJitExecutor(ServerJitManager mgr) {
        this.mgr = Objects.requireNonNull(mgr, "mgr");
    }

    // ---- Lifecycle & Configuration ----

    public long epoch() { return epoch.get(); }
    public boolean isEnabled() { return enabled && mgr.isEnabled() && !mgr.isClosed(); }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int cacheSize() { return cache.size(); }
    public long totalExecutions() { return totalExecutions.sum(); }
    public long inlineCacheHits() { return inlineCacheHits.sum(); }
    public long dedupCacheHits() { return dedupCacheHits.sum(); }
    public long parseCount() { return parseCount.sum(); }
    public long level1FunctionHits() { return level1FunctionHits.sum(); }
    public long level2Hits() { return level2Hits.sum(); }
    public long syntaxErrorHits() { return syntaxErrorHits.sum(); }

    void onReload() {
        epoch.incrementAndGet();
        cache.clear();
    }

    void close() {
        epoch.incrementAndGet();
        cache.clear();
    }

    // ---- Primary Entrypoint (Invoked by MixinBaseCommandBlock & Tests) ----

    /**
     * Entrypoint invoked from {@code MixinBaseCommandBlock}'s {@code @WrapOperation} on
     * {@code Commands.performPrefixedCommand(CommandSourceStack, String)}.
     *
     * @return {@code true} if handled by MCF-JIT; {@code false} to delegate to Vanilla's original call
     */
    public static boolean tryExecuteCommandBlock(
            @Nullable CommandBlockJitCacheAccess cacheAccess,
            Commands commands,
            CommandSourceStack source,
            String rawCommand
    ) {
        if (commands == null || source == null || rawCommand == null) {
            return false;
        }
        MinecraftServer server = source.getServer();
        if (server == null) {
            return false;
        }
        ServerJitManager mgr = ServerJitManager.get(server);
        if (mgr == null) {
            if ("false".equalsIgnoreCase(System.getProperty("mcfjit.enabled"))) {
                return false;
            }
            mgr = ServerJitManager.getOrCreate(server);
        }
        if (!mgr.isEnabled()) {
            return false;
        }
        CommandBlockJitExecutor exec = mgr.commandBlockExecutor();
        if (!exec.isEnabled()) {
            return false;
        }

        long curEpoch = exec.epoch();
        Object permKey = permissionKeyOf(source);
        CompiledCommandEntry entry = null;
        if (cacheAccess != null) {
            CompiledCommandEntry inline = cacheAccess.mcfjit$getCachedEntry();
            if (inline != null
                    && cacheAccess.mcfjit$getCachedRawCommand() == rawCommand
                    && cacheAccess.mcfjit$getCachedGenId() == curEpoch
                    && samePermKey(cacheAccess.mcfjit$getCachedPermKey(), permKey)) {
                entry = inline;
                exec.inlineCacheHits.increment();
            }
        }
        if (entry == null) {
            entry = exec.resolveOrParse(commands, source, rawCommand, permKey, curEpoch);
            if (entry == null) {
                return false;
            }
            if (cacheAccess != null) {
                // Store BEFORE execution so self-modifying commands calling setCommand()/load()
                // during execution cleanly invalidate this entry rather than being overwritten!
                cacheAccess.mcfjit$setCached(entry, rawCommand, curEpoch, permKey);
            }
        }
        exec.execute(entry, source);
        return true;
    }

    /** Convenience entrypoint for callers/tests invoking without a MixinExtras {@code Operation}. */
    public static void executeCommandBlock(
            @Nullable CommandBlockJitCacheAccess cacheAccess,
            Commands commands,
            CommandSourceStack source,
            String rawCommand
    ) {
        if (!tryExecuteCommandBlock(cacheAccess, commands, source, rawCommand) && commands != null) {
            commands.performPrefixedCommand(source, rawCommand);
        }
    }

    // ---- Deduplicated Resolution & Parsing ----

    CompiledCommandEntry resolveOrParse(
            Commands commands,
            CommandSourceStack source,
            String rawCommand,
            @Nullable Object permKey,
            long curEpoch
    ) {
        // Match Vanilla Commands.performPrefixedCommand: strip ONLY a single leading '/', never trim whitespace!
        String normalized = rawCommand.startsWith("/") ? rawCommand.substring(1) : rawCommand;
        CacheKey key = new CacheKey(normalized, permKey);
        CompiledCommandEntry cached = cache.get(key);
        if (cached != null && cached.epoch == curEpoch) {
            dedupCacheHits.increment();
            return cached;
        }

        parseCount.increment();
        ContextChain<CommandSourceStack> chain = null;
        CommandSyntaxException syntaxError = null;
        // Parse with a detached stateless CommandSourceStack matching permissions so cached
        // ContextChains never pin BaseCommandBlock / CommandBlockEntity / MinecartCommandBlock / ServerLevel.
        CommandSourceStack parseSource = detachParseSource(source);
        try {
            ParseResults<CommandSourceStack> parsed = commands.getDispatcher().parse(normalized, parseSource);
            Commands.validateParseResults(parsed);
            chain = ContextChain.tryFlatten(parsed.getContext().build(normalized))
                    .orElseThrow(() -> CommandSyntaxException.BUILT_IN_EXCEPTIONS
                            .dispatcherUnknownCommand()
                            .createWithContext(parsed.getReader()));
        } catch (CommandSyntaxException e) {
            syntaxError = e;
        } catch (RuntimeException e) {
            // A modded command's requires() predicate may inspect live level/server state during parse;
            // fall back uncached to Vanilla performPrefixedCommand.
            return null;
        }

        net.minecraft.resources.Identifier directFnId = (chain != null)
                ? detectDirectPlainFunctionId(chain) : null;
        CompiledCommandEntry entry = new CompiledCommandEntry(
                curEpoch, normalized, permKey, chain, syntaxError, directFnId);
        if (this.epoch.get() == curEpoch) {
            cache.put(key, entry);
        }
        return entry;
    }

    // ---- Execution Dispatch (Level 1A -> Level 2) ----

    void execute(CompiledCommandEntry entry, CommandSourceStack source) {
        totalExecutions.increment();
        if (entry.syntaxError != null) {
            syntaxErrorHits.increment();
            ProfilerFiller profiler = activeProfiler(source);
            profiler.push(() -> "/" + entry.normalizedCommand);
            try {
                reportSyntaxError(source, entry.normalizedCommand, entry.syntaxError);
            } finally {
                profiler.pop();
            }
            return;
        }
        if (entry.chain == null) {
            return;
        }

        // Level 1A: Direct plain `function <id>` fast-path (bit-exact for BOTH trackOutput=true & false!)
        if (entry.directFunctionId != null
                && ServerJitManager.currentVanillaExecutionContext() == null
                && !mgr.isAtSafeStackDepth()
                && tryExecuteDirectFunction(entry, source)) {
            return;
        }

        // Level 2: Universal zero-reparse cached ContextChain execution
        level2Hits.increment();
        executeCachedChain(entry.normalizedCommand, entry.chain, source);
    }

    // ---- Level 1A: Direct `function <id>` Execution ----

    private boolean tryExecuteDirectFunction(CompiledCommandEntry entry, CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        if (server == null || source.getLevel() == null) {
            return false;
        }
        ServerFunctionManager fnMgr;
        try {
            fnMgr = server.getFunctions();
        } catch (NullPointerException ignored) {
            return false;
        }
        if (fnMgr == null) {
            return false;
        }
        Optional<CommandFunction<CommandSourceStack>> optFn = fnMgr.get(entry.directFunctionId);
        if (optFn.isEmpty()) {
            return false; // Missing function -> Level 2 throws exact Vanilla ERROR_NO_FUNCTIONS
        }
        CommandFunction<CommandSourceStack> fn = optFn.get();
        if (fn instanceof MacroFunction<?>) {
            return false; // Macro called without args -> Level 2 throws exact Vanilla instantiation error
        }

        ResourceId resId = McIds.toResourceId(fn.id());
        TieredCallSiteRuntime.Tier tier = mgr.runtime().tierOf(resId, false);
        if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            return false;
        }
        if (tier == TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
            ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(fn, false, null);
            if (prepared == null) {
                return false; // Warming up or async-compiling -> Level 2 runs Vanilla FunctionCommand
            }
            tier = mgr.runtime().tierOf(resId, false);
            if (tier != TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    && tier != TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                return false;
            }
        }

        // Match Vanilla FunctionCommand$FunctionCustomExecutor.runGuarded + queueFunctionsNoReturn:
        // 1. Emit `commands.function.scheduled.single` (no-op when output suppressed).
        // 2. Execute function with suppressed output, permission capped at GAMEMASTER/2, and cleared callbacks.
        // 3. On explicit `/return`, emit `commands.function.result` (even for `/return fail`, matching Vanilla!)
        //    and forward `(success, value)` to the command block's original callback (`++successCount` iff success).
        ProfilerFiller profiler = activeProfiler(source);
        profiler.push(() -> "/" + entry.normalizedCommand);
        try {
            source.sendSuccess(
                    () -> Component.translatable("commands.function.scheduled.single",
                            Component.translationArg(fn.id())),
                    true);
            CommandResultCallback origCb = source.callback();
            //? if >=1.20.5 {
            CommandResultCallback effectiveCb;
            if (source.isSilent() || isOutputSuppressed(source)) {
                effectiveCb = origCb;
            } else {
                effectiveCb = (success, value) -> {
                    source.sendSuccess(
                            () -> Component.translatable("commands.function.result",
                                    Component.translationArg(fn.id()), value),
                            true);
                    if (origCb != null && origCb != CommandResultCallback.EMPTY) {
                        origCb.onResult(success, value);
                    }
                };
            }
            //? } else {
            //CommandResultCallback effectiveCb;
            //if (source.isSilent()) {
            //    effectiveCb = origCb;
            //} else {
            //    effectiveCb = (success, value) -> {
            //        source.sendSuccess(
            //                () -> Component.translatable("commands.function.result",
            //                        Component.translationArg(fn.id()), value),
            //                true);
            //        if (origCb != null && origCb != CommandResultCallback.EMPTY) {
            //            // Exact MC 1.20.4 Vanilla FunctionCommand.decorateOutputIfNeeded parity (MC-267262):
            //            // non-silent function calls always forward onSuccess(value) on explicit return.
            //            origCb.onSuccess(value);
            //        }
            //    };
            //}
            //? }
            CommandSourceStack execSource = FunctionCommand.modifySenderForExecution(source)
                    .withCallback(CommandResultCallback.EMPTY);
            ExecOutcome outcome = mgr.tryExecuteEntry(fn, execSource, null, effectiveCb);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                return false;
            }
            level1FunctionHits.increment();
            return true;
        } finally {
            profiler.pop();
        }
    }

    // ---- Level 2: Universal Zero-Reparse Cached ContextChain Execution ----

    private static void executeCachedChain(
            String normalizedCommand,
            ContextChain<CommandSourceStack> chain,
            CommandSourceStack source
    ) {
        ProfilerFiller profiler = activeProfiler(source);
        profiler.push(() -> "/" + normalizedCommand);
        try {
            Commands.executeCommandInContext(
                    source,
                    ctx -> ExecutionContext.queueInitialCommandExecution(
                            ctx, normalizedCommand, chain, source, CommandResultCallback.EMPTY));
        } catch (Exception e) {
            MutableComponent detail = Component.literal(
                    e.getMessage() == null ? e.getClass().getName() : e.getMessage());
            if (ServerJitManager.LOGGER.isDebugEnabled()) {
                ServerJitManager.LOGGER.error("Command exception: /{}", normalizedCommand, e);
                StackTraceElement[] trace = e.getStackTrace();
                for (int i = 0; i < Math.min(trace.length, 3); i++) {
                    detail.append("\n\n")
                            .append(trace[i].getMethodName())
                            .append("\n")
                            .append(trace[i].getFileName())
                            .append(":")
                            .append(String.valueOf(trace[i].getLineNumber()));
                }
            }
            source.sendFailure(Component.translatable("command.failed")
                    .withStyle(style -> withHoverShowText(style, detail)));
            if (isVerboseCommandErrors()) {
                source.sendFailure(Component.literal(Util.describeError(e)));
                ServerJitManager.LOGGER.error("'/{}' threw an exception", normalizedCommand, e);
            }
        } finally {
            profiler.pop();
        }
    }

    /** Exact Vanilla {@code Commands.finishParsing} syntax-error formatting without re-parsing! */
    private static void reportSyntaxError(
            CommandSourceStack source,
            String normalizedCommand,
            CommandSyntaxException e
    ) {
        source.sendFailure(ComponentUtils.fromMessage(e.getRawMessage()));
        if (e.getInput() != null && e.getCursor() >= 0) {
            int pos = Math.min(e.getInput().length(), e.getCursor());
            MutableComponent context = Component.empty()
                    .withStyle(ChatFormatting.GRAY)
                    .withStyle(style -> withSuggestCommandClick(style, normalizedCommand));
            if (pos > 10) {
                context.append(CommonComponents.ELLIPSIS);
            }
            context.append(e.getInput().substring(Math.max(0, pos - 10), pos));
            if (pos < e.getInput().length()) {
                MutableComponent bad = Component.literal(e.getInput().substring(pos))
                        .withStyle(ChatFormatting.RED, ChatFormatting.UNDERLINE);
                context.append(bad);
            }
            context.append(Component.translatable("command.context.here")
                    .withStyle(ChatFormatting.RED, ChatFormatting.ITALIC));
            source.sendFailure(context);
        }
    }

    // ---- Static Classification & Version-Portability Helpers ----

    @Nullable
    private static net.minecraft.resources.Identifier detectDirectPlainFunctionId(
            ContextChain<CommandSourceStack> chain
    ) {
        if (chain.getStage() != ContextChain.Stage.EXECUTE || chain.nextStage() != null) {
            return null;
        }
        CommandContext<CommandSourceStack> top = chain.getTopContext();
        if (top == null) {
            return null;
        }
        Command<CommandSourceStack> cmd = top.getCommand();
        if (!(cmd instanceof CustomCommandExecutor<?>)
                || !cmd.getClass().getName().startsWith(FunctionCommand.class.getName() + "$")) {
            return null;
        }
        List<ParsedCommandNode<CommandSourceStack>> nodes = top.getNodes();
        if (nodes.size() != 2) {
            return null;
        }
        if (!(nodes.get(0).getNode() instanceof LiteralCommandNode<?> lit)
                || !"function".equals(lit.getLiteral())) {
            return null;
        }
        if (!(nodes.get(1).getNode() instanceof ArgumentCommandNode<?, ?> arg)
                || !"name".equals(arg.getName())) {
            return null;
        }
        String input = top.getInput();
        if (input == null) {
            return null;
        }
        String rawTarget = nodes.get(1).getRange().get(input);
        if (rawTarget == null || rawTarget.isEmpty() || rawTarget.startsWith("#")) {
            return null;
        }
        return McIds.tryParse(rawTarget);
    }

    static boolean isOutputSuppressed(CommandSourceStack source) {
        if (source.isSilent()) {
            return true;
        }
        CommandSource cmdSource = getCommandSource(source);
        if (cmdSource == null || cmdSource == CommandSource.NULL) {
            return true;
        }
        return !cmdSource.acceptsSuccess()
                && !cmdSource.acceptsFailure()
                && !cmdSource.shouldInformAdmins();
    }

    @Nullable
    static Object permissionKeyOf(CommandSourceStack source) {
        return DEFAULT_PERM_UNPACKER.permissionCacheKey(source);
    }

    static boolean samePermKey(@Nullable Object a, @Nullable Object b) {
        return a == b || Objects.equals(a, b);
    }

    private static CommandSourceStack detachParseSource(CommandSourceStack source) {
        //? if >=1.21.11 {
        PermissionSet perms = source.permissions() != null
                ? source.permissions() : PermissionSet.NO_PERMISSIONS;
        return Commands.createCompilationContext(perms);
        //? } else {
        //int permLevel = source.hasPermission(4) ? 4
        //        : (source.hasPermission(3) ? 3
        //        : (source.hasPermission(2) ? 2
        //        : (source.hasPermission(1) ? 1 : 0)));
        //return new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, permLevel,
        //        "", CommonComponents.EMPTY, null, null);
        //? }
    }

    private static ProfilerFiller activeProfiler(CommandSourceStack source) {
        //? if >=1.21.2 {
        return Profiler.get();
        //? } else {
        //MinecraftServer srv = source.getServer();
        //ProfilerFiller p = srv != null ? srv.getProfiler() : null;
        //return p != null ? p : InactiveProfiler.INSTANCE;
        //? }
    }

    private static boolean isVerboseCommandErrors() {
        //? if >=1.21.11 {
        return SharedConstants.DEBUG_VERBOSE_COMMAND_ERRORS || SharedConstants.IS_RUNNING_IN_IDE;
        //? } else {
        //return SharedConstants.IS_RUNNING_IN_IDE;
        //? }
    }

    private static Style withSuggestCommandClick(Style style, String normalizedCommand) {
        //? if >=1.21.5 {
        return style.withClickEvent(new ClickEvent.SuggestCommand("/" + normalizedCommand));
        //? } else {
        //return style.withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/" + normalizedCommand));
        //? }
    }

    private static Style withHoverShowText(Style style, MutableComponent hoverText) {
        //? if >=1.21.5 {
        return style.withHoverEvent(new HoverEvent.ShowText(hoverText));
        //? } else {
        //return style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverText));
        //? }
    }

    @Nullable
    private static CommandSource getCommandSource(CommandSourceStack css) {
        if (css instanceof AccessorCommandSourceStack acc) {
            return acc.mcfjit$getSource();
        }
        if (F_CSS_SOURCE != null) {
            try {
                return (CommandSource) F_CSS_SOURCE.get(css);
            } catch (IllegalAccessException ignored) {
                return null;
            }
        }
        return null;
    }

    @Nullable
    private static Field findCssSourceField() {
        try {
            Field f = CommandSourceStack.class.getDeclaredField("source");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
