package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommandSourceStack;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.Command;
//? if <26.4 {
//import com.mojang.brigadier.ParseResults;
//? }
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.CustomCommandExecutor;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.commands.FunctionCommand;
import net.minecraft.server.level.ServerLevel;
//? if <26.4 {
//import net.minecraft.server.permissions.PermissionSet;
//? }
import net.minecraft.util.Util;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * First-class deduplicated two-level compilation &amp; zero-reparse executor for
 * {@link net.minecraft.world.level.BaseCommandBlock} on MC 26.x (26.1.2, 26.3, 26.4.1).
 * <ul>
 *   <li><b>Per-block intrinsic inline cache</b> ({@link CommandBlockJitCacheAccess}): steady-state
 *       repeating command blocks execute with zero map lookup, zero Brigadier/{@code ParseBox} parse,
 *       and automatic invalidation on {@code setCommand}, {@code load}, {@code /reload}, and
 *       scoreboard objective assumption changes.</li>
 *   <li><b>Level 1A (Direct Function Fast-Path)</b>: plain {@code function <id>} command blocks
 *       bypass {@code ExecutionContext}/{@code BuildContexts}/{@code FunctionCommand} and invoke
 *       MCF-JIT compiled functions directly while emitting 100% bit-exact {@code lastOutput},
 *       admin broadcasts, and {@code successCount}.</li>
 *   <li><b>Level 1B (Full MCF-JIT Bytecode Compilation)</b>: hot silent command blocks
 *       ({@code isOutputSuppressed(source)}) are lifted directly from their cached {@link ContextChain}
 *       through MCF-JIT's Brigadier &rarr; Orthogonal IR v2 ({@link StoreMode#COUNT_SUCCESS}) &rarr;
 *       {@link McfBytecodeCompiler} pipeline for exact {@code successCount} parity at native JVM speed.</li>
 *   <li><b>Level 2 (Universal Zero-Reparse Cached {@link ContextChain})</b>: every command block
 *       (including output-tracking blocks, modded commands, and cached syntax errors) parses at most
 *       once per {@code (normalizedCommand, permKey)} inside a bounded 4096-entry cache and executes
 *       via {@link Commands#executeCommandInContext}.</li>
 * </ul>
 */
public final class CommandBlockJitExecutor {

    /** Bounded per-server deduplication cache cap preventing leaks from self-modifying command blocks. */
    public static final int MAX_CACHE_ENTRIES = 4096;

    /** Default silent execution warmup threshold before promoting a command block to Level 1B JIT bytecode. */
    public static final int DEFAULT_LEVEL1_THRESHOLD = ServerJitManager.T1_THRESHOLD;

    private static final AtomicLong SYNTHETIC_ID_SEQ = new AtomicLong(0L);
    @Nullable
    private static final Field F_CSS_SOURCE = findCssSourceField();

    private record CacheKey(String normalizedCommand, @Nullable Object permKey) {}

    /**
     * Deduplicated compiled/parsed entry for one {@code (normalizedCommand, permKey)} pair within an epoch.
     */
    public static final class CompiledCommandEntry {
        final long epoch;
        final String normalizedCommand;
        @Nullable final Object permKey;
        @Nullable final ContextChain<CommandSourceStack> chain;
        @Nullable final CommandSyntaxException syntaxError;
        @Nullable final Identifier directFunctionId;
        volatile @Nullable MethodHandle compiledSilentHandle;
        /** 0 = eligible/uncompiled, 1 = compiled Level 1B active, -1 = permanently ineligible/demoted. */
        volatile int silentCompileState;
        final AtomicInteger silentExecCount = new AtomicInteger(0);

        CompiledCommandEntry(
                long epoch,
                String normalizedCommand,
                @Nullable Object permKey,
                @Nullable ContextChain<CommandSourceStack> chain,
                @Nullable CommandSyntaxException syntaxError,
                @Nullable Identifier directFunctionId
        ) {
            this.epoch = epoch;
            this.normalizedCommand = normalizedCommand;
            this.permKey = permKey;
            this.chain = chain;
            this.syntaxError = syntaxError;
            this.directFunctionId = directFunctionId;
            if (chain == null) {
                this.silentCompileState = -1;
            }
        }

        public boolean isSyntaxError() { return syntaxError != null; }
        public boolean isCompiledSilent() { return compiledSilentHandle != null; }
        public String normalizedCommand() { return normalizedCommand; }
    }

    private final ServerJitManager mgr;
    private final BoundedReadCache<CacheKey, CompiledCommandEntry> cache = new BoundedReadCache<>(MAX_CACHE_ENTRIES);
    private final AtomicLong epoch = new AtomicLong(1L);
    private final Set<String> assumedDummyObjectives = ConcurrentHashMap.newKeySet();

    private volatile boolean enabled = !"false".equalsIgnoreCase(System.getProperty("mcfjit.enabled"));
    private volatile int level1Threshold = DEFAULT_LEVEL1_THRESHOLD;

    // Telemetry counters
    private final LongAdder totalExecutions = new LongAdder();
    private final LongAdder inlineCacheHits = new LongAdder();
    private final LongAdder dedupCacheHits = new LongAdder();
    private final LongAdder parseCount = new LongAdder();
    private final LongAdder level1FunctionHits = new LongAdder();
    private final LongAdder level1JitHits = new LongAdder();
    private final LongAdder level2Hits = new LongAdder();
    private final LongAdder syntaxErrorHits = new LongAdder();
    private final AtomicInteger compiledSilentCount = new AtomicInteger(0);

    CommandBlockJitExecutor(ServerJitManager mgr) {
        this.mgr = Objects.requireNonNull(mgr, "mgr");
    }

    // ---- Lifecycle & Configuration ----

    public long epoch() { return epoch.get(); }
    public boolean isEnabled() { return enabled && mgr.isEnabled() && !mgr.isClosed(); }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int level1Threshold() { return level1Threshold; }
    public void setLevel1Threshold(int threshold) { this.level1Threshold = Math.max(1, threshold); }

    public int cacheSize() { return cache.size(); }
    public long totalExecutions() { return totalExecutions.sum(); }
    public long inlineCacheHits() { return inlineCacheHits.sum(); }
    public long dedupCacheHits() { return dedupCacheHits.sum(); }
    public long parseCount() { return parseCount.sum(); }
    public long level1FunctionHits() { return level1FunctionHits.sum(); }
    public long level1JitHits() { return level1JitHits.sum(); }
    public long level2Hits() { return level2Hits.sum(); }
    public long syntaxErrorHits() { return syntaxErrorHits.sum(); }
    public int compiledSilentCount() { return compiledSilentCount.get(); }

    void onReload() {
        epoch.incrementAndGet();
        cache.clear();
        assumedDummyObjectives.clear();
        compiledSilentCount.set(0);
    }

    void onScoreboardAssumptionChanged(@Nullable String objectiveName) {
        boolean global = (objectiveName == null || objectiveName.isEmpty());
        if (global || assumedDummyObjectives.contains(objectiveName)) {
            epoch.incrementAndGet();
            cache.clear();
            assumedDummyObjectives.clear();
            compiledSilentCount.set(0);
        }
    }

    void close() {
        epoch.incrementAndGet();
        cache.clear();
        assumedDummyObjectives.clear();
        compiledSilentCount.set(0);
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
        ServerJitManager mgr = ServerJitManager.getIfPresent(server);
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
            entry = exec.resolveOrCompile(commands, source, rawCommand, permKey, curEpoch);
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

    CompiledCommandEntry resolveOrCompile(
            Commands commands,
            CommandSourceStack source,
            String rawCommand,
            @Nullable Object permKey,
            long curEpoch
    ) {
        // Match Vanilla Commands.performPrefixedCommand / trimOptionalPrefix: strip ONLY a single leading '/'!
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
        try {
            //? if >=26.4 {
            ParseBox.Result parsed = commands.parseBox().parse(normalized, ParseContext.of(source));
            chain = parsed.unpack();
            //? } else {
            //CommandSourceStack parseSource = detachParseSource(source);
            //ParseResults<CommandSourceStack> parsed = commands.getDispatcher().parse(normalized, parseSource);
            //Commands.validateParseResults(parsed);
            //chain = ContextChain.tryFlatten(parsed.getContext().build(normalized))
            //        .orElseThrow(() -> CommandSyntaxException.BUILT_IN_EXCEPTIONS
            //                .dispatcherUnknownCommand()
            //                .createWithContext(parsed.getReader()));
            //? }
        } catch (CommandSyntaxException e) {
            syntaxError = e;
        } catch (RuntimeException e) {
            return null;
        }

        Identifier directFnId = (chain != null) ? detectDirectPlainFunctionId(chain) : null;
        CompiledCommandEntry entry = new CompiledCommandEntry(
                curEpoch, normalized, permKey, chain, syntaxError, directFnId);
        if (this.epoch.get() == curEpoch) {
            cache.put(key, entry);
        }
        return entry;
    }

    // ---- Execution Dispatch (Level 1A -> Level 1B -> Level 2) ----

    void execute(CompiledCommandEntry entry, CommandSourceStack source) {
        totalExecutions.increment();
        if (entry.syntaxError != null) {
            syntaxErrorHits.increment();
            ProfilerFiller profiler = Profiler.get();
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

        boolean canDirectExecute = ServerJitManager.currentVanillaExecutionContext() == null
                && !mgr.isAtSafeStackDepthCap();

        // Level 1A: Direct plain `function <id>` fast-path (bit-exact for BOTH trackOutput=true & false!)
        if (canDirectExecute && entry.directFunctionId != null
                && tryExecuteDirectFunction(entry, source)) {
            return;
        }

        // Level 1B: Full MCF-JIT bytecode compilation for hot silent command blocks
        if (canDirectExecute && entry.silentCompileState >= 0 && isOutputSuppressed(source)
                && tryExecuteSilentJit(entry, source)) {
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
            return false;
        }
        CommandFunction<CommandSourceStack> fn = optFn.get();
        if (fn instanceof MacroFunction<?>) {
            return false;
        }

        ResourceId resId = ServerJitManager.toResourceId(fn.id());
        TieredCallSiteRuntime.Tier tier = mgr.runtime().tierOf(resId, false);
        if (tier == TieredCallSiteRuntime.Tier.FAILED_FALLBACK
                || tier == TieredCallSiteRuntime.Tier.TIER_1_COMPILING) {
            return false;
        }
        if (tier == TieredCallSiteRuntime.Tier.TIER_0_FALLBACK) {
            ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(fn, false, null);
            if (prepared == null) {
                return false;
            }
            tier = mgr.runtime().tierOf(resId, false);
            if (tier != TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                    && tier != TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                return false;
            }
        }

        ScoreRuntimeOps.drainIfActive(source.getLevel().getScoreboard());

        ProfilerFiller profiler = Profiler.get();
        profiler.push(() -> "/" + entry.normalizedCommand);
        try {
            source.sendSuccess(
                    () -> Component.translatable("commands.function.scheduled.single",
                            Component.translationArg(fn.id())),
                    true);
            CommandResultCallback origCb = source.callback();
            CommandResultCallback effectiveCb = (source.isSilent() || isOutputSuppressed(source))
                    ? origCb
                    : (success, value) -> {
                        source.sendSuccess(
                                () -> Component.translatable("commands.function.result",
                                        Component.translationArg(fn.id()), value),
                                true);
                        if (origCb != null && origCb != CommandResultCallback.EMPTY) {
                            origCb.onResult(success, value);
                        }
                    };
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

    // ---- Level 1B: Full MCF-JIT Compilation for Silent Command Blocks ----

    private boolean tryExecuteSilentJit(CompiledCommandEntry entry, CommandSourceStack source) {
        MethodHandle mh = entry.compiledSilentHandle;
        if (mh == null) {
            if (entry.silentCompileState != 0 || entry.chain == null) {
                return false;
            }
            if (entry.silentExecCount.incrementAndGet() < level1Threshold) {
                return false;
            }
            mh = compileSilentCommandBlock(entry, source);
            if (mh == null) {
                return false;
            }
        }

        ServerLevel level = source.getLevel();
        if (level == null) {
            return false;
        }
        ScoreRuntimeOps.drainIfActive(level.getScoreboard());

        Entity executor = source.getEntity();
        Vec3 pos = source.getPosition();
        Vec2 rot = source.getRotation();
        int ctxFlags = source.getAnchor() == EntityAnchorArgument.Anchor.EYES
                ? AnchorKind.EYES.flagBit() : AnchorKind.FEET.flagBit();

        CommandSourceStack silentBase = source.withSuppressedOutput().withCallback(CommandResultCallback.EMPTY);
        ProfilerFiller profiler = Profiler.get();
        profiler.push(() -> "/" + entry.normalizedCommand);
        JitExecState state = mgr.borrowState(level, silentBase, null);
        try {
            if (state.remainingQuota < 1) {
                state.remainingQuota = 1;
            }
            state.successCount = 0;
            mh.invokeExact(state, level, executor, pos.x, pos.y, pos.z, rot.y, rot.x, ctxFlags);
            int count = state.successCount;
            if (count > 0) {
                CommandResultCallback cb = source.callback();
                if (cb != null && cb != CommandResultCallback.EMPTY) {
                    for (int i = 0; i < count; i++) {
                        cb.onSuccess(1);
                    }
                }
            }
            level1JitHits.increment();
            return true;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            // Permanently demote future executions; NEVER re-execute partially completed side effects!
            entry.compiledSilentHandle = null;
            entry.silentCompileState = -1;
            ServerJitManager.LOGGER.error(
                    "Command-block Level-1 JIT execution failed for '/{}', falling back to cached ContextChain",
                    entry.normalizedCommand, t);
            return true;
        } finally {
            mgr.releaseState(state, null);
            profiler.pop();
        }
    }

    @Nullable
    private MethodHandle compileSilentCommandBlock(CompiledCommandEntry entry, CommandSourceStack source) {
        synchronized (entry) {
            if (entry.compiledSilentHandle != null) {
                return entry.compiledSilentHandle;
            }
            if (entry.silentCompileState != 0 || entry.chain == null) {
                return null;
            }
            long expectedEpoch = entry.epoch;
            if (this.epoch.get() != expectedEpoch || mgr.isClosed()) {
                return null;
            }
            try {
                IdentityHashMap<EntitySelector, String> capturedSelectors = captureSelectorsFromChain(entry.chain);
                Mc26ArgUnpacker unpacker = mgr.activeArgUnpacker();

                long objSnapStamp = mgr.runtime().currentObjectiveChangeStamp();
                Map<String, ObjectiveKind> objKinds = mgr.snapshotObjectiveKinds();
                BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                        Map.of(), mgr::resolvePredicateElement, JsonPredicateLowerer.DEFAULT);
                BuildContexts.Unbound<CommandSourceStack> unboundAction =
                        new BuildContexts.Unbound<>(entry.normalizedCommand, entry.chain);

                Region body;
                if (capturedSelectors != null) {
                    Mc26ArgUnpacker.beginSelectorCaptureScope(capturedSelectors);
                }
                try {
                    body = new BrigadierToIrLifter().liftPlainCommand(
                            entry.chain, unboundAction, entry.normalizedCommand, 1, unpacker, liftOpts, true);
                } finally {
                    if (capturedSelectors != null) {
                        Mc26ArgUnpacker.endSelectorCaptureScope();
                    }
                }

                if (!isEligibleForSilentJit(body, mgr.library(), entry.permKey)) {
                    entry.silentCompileState = -1;
                    return null;
                }

                int accLocalId = findMaxLocalId(body) + 1;
                Region wrapped = Region.of(new IrOp.CaptureResult(
                        StoreMode.COUNT_SUCCESS,
                        new StateLoc.Local(accLocalId, ValueType.INT),
                        body,
                        1
                ));
                ResourceId syntheticId = ResourceId.of("mcfjit_cb", "cb_" + SYNTHETIC_ID_SEQ.incrementAndGet());
                IrFunction rawFn = new IrFunction(
                        syntheticId,
                        FunctionKind.PLAIN,
                        List.of(),
                        wrapped,
                        ConstPool.EMPTY,
                        "command_block/" + syntheticId.path(),
                        List.of(entry.normalizedCommand)
                );

                IrPack rawPack = mgr.buildClosurePackForExternalIr(rawFn, objKinds);
                Set<String> assumedDummies = IrTraversal.collectAssumedDummyObjectives(rawPack, syntheticId);
                if (!assumedDummies.isEmpty()) {
                    assumedDummyObjectives.addAll(assumedDummies);
                    if (mgr.runtime().hasObjectiveChangedSince(assumedDummies, objSnapStamp)) {
                        return null;
                    }
                }

                boolean verify = ServerJitManager.isVerifyEnabled();
                IrPack optPack = verify
                        ? IrPassPipeline.structuralOnly().runWithStats(rawPack, syntheticId, new AnalysisManager(), true).pack()
                        : IrPassPipeline.structuralOnly().runForFunction(rawPack, syntheticId, new AnalysisManager());
                IrFunction optFn = optPack.function(syntheticId);
                if (optFn == null) {
                    entry.silentCompileState = -1;
                    return null;
                }

                EffectAnalyzer effects = new EffectAnalyzer(optPack);
                ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(optPack, effects);
                SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true)
                        .withCfgInlining(!mgr.runtime().config().strictQuota());
                McfBytecodeCompiler compiler = new McfBytecodeCompiler(
                        ServerJitManager.ABI, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
                McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                        optFn, optPack, lowerer, effects, liveness, mgr.runtime());

                if (verify) {
                    if (art.lowered() != null) {
                        IrVerifier.assertValid(art.lowered());
                    }
                    HiddenClassLoader.verifyBytecode(art.bytecode(), CommandBlockJitExecutor.class.getClassLoader());
                }
                if (this.epoch.get() != expectedEpoch || mgr.isClosed()) {
                    return null;
                }

                ConstPool linkedPool = linkConstPool(art.constPool());
                HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                        art.bytecode(), linkedPool, art.entryMethodName(), ServerJitManager.ABI.plainMethodType());
                MethodHandle mh = loaded.entryHandle();
                entry.compiledSilentHandle = mh;
                entry.silentCompileState = 1;
                compiledSilentCount.incrementAndGet();
                return mh;
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (IrVerifier.IrVerificationException | AssertionError ve) {
                mgr.recordVerifyFailure("cb:" + entry.normalizedCommand, ve);
                entry.silentCompileState = -1;
                if (HiddenClassLoader.isGlobalVerifyFailFast()) {
                    throw ve;
                }
                return null;
            } catch (Throwable t) {
                ServerJitManager.LOGGER.debug(
                        "Command-block Level-1 JIT declined for '/{}': {}", entry.normalizedCommand, t.toString());
                entry.silentCompileState = -1;
                return null;
            }
        }
    }

    private boolean isEligibleForSilentJit(
            @Nullable Region body,
            @Nullable ServerFunctionLibrary library,
            @Nullable Object permKey
    ) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        if (body.ops().size() == 1
                && body.ops().get(0) instanceof IrOp.Intrinsic intr
                && intr.desc() == FrontendOps.VANILLA_ACTION) {
            return false;
        }
        boolean[] hasVanillaAction = new boolean[1];
        if (!checkRegionEligible(body, library, hasVanillaAction)) {
            return false;
        }
        if (hasVanillaAction[0]) {
            CommandSourceStack fnComp = CommandDispatchRuntimeOps.createFunctionCompileSource(mgr.server(), mgr.caches());
            if (fnComp != null && !samePermKey(permissionKeyOf(fnComp), permKey)) {
                return false;
            }
        }
        return true;
    }

    private boolean checkRegionEligible(
            Region region,
            @Nullable ServerFunctionLibrary library,
            boolean[] hasVanillaAction
    ) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Return) {
                return false;
            }
            if (op instanceof IrOp.Call call) {
                if (library == null) {
                    return false;
                }
                switch (call.target()) {
                    case Callee.Direct d -> {
                        Optional<CommandFunction<CommandSourceStack>> opt =
                                library.getFunction(mgr.caches().toMcId(d.target()));
                        if (opt.isEmpty() || opt.get() instanceof MacroFunction<?>) {
                            return false;
                        }
                    }
                    case Callee.Tag t -> {
                        Collection<CommandFunction<CommandSourceStack>> fns =
                                getLibraryTagFunctions(library, mgr.caches().toMcId(t.tagId()));
                        if (fns.isEmpty()) {
                            return false;
                        }
                        for (CommandFunction<CommandSourceStack> f : fns) {
                            if (f instanceof MacroFunction<?>) {
                                return false;
                            }
                        }
                    }
                    case Callee.ParamMacro pm -> {
                        Optional<CommandFunction<CommandSourceStack>> opt =
                                library.getFunction(mgr.caches().toMcId(pm.target()));
                        if (opt.isEmpty()) {
                            return false;
                        }
                    }
                    case Callee.DynamicMacro ignored -> {
                        return false;
                    }
                    case Callee.TagMacro ignored -> {
                        return false;
                    }
                    case Callee.DynamicTarget ignored -> {
                        return false;
                    }
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.desc() == FrontendOps.VANILLA_ACTION) {
                    if (intr.args().isEmpty()
                            || !(intr.args().get(0) instanceof Expr.Const con)
                            || !(con.value() instanceof VanillaCommandPayload payload)
                            || !(payload.contextChainOrTemplate() instanceof ContextChain<?> leafChain)) {
                        return false;
                    }
                    if (leafChain.getStage() != ContextChain.Stage.EXECUTE || leafChain.nextStage() != null) {
                        return false;
                    }
                    Command<?> leafCmd = leafChain.getTopContext() != null
                            ? leafChain.getTopContext().getCommand() : null;
                    if (leafCmd == null || leafCmd instanceof CustomCommandExecutor<?>) {
                        return false;
                    }
                    hasVanillaAction[0] = true;
                } else if (intr.desc() == OpRegistry.CALL_FUNCTION_PRED) {
                    if (library == null || intr.args().isEmpty()
                            || !(intr.args().get(0) instanceof Expr.Const con)
                            || !(con.value() instanceof Callee callee)) {
                        return false;
                    }
                    if (callee instanceof Callee.Direct d) {
                        Optional<CommandFunction<CommandSourceStack>> opt =
                                library.getFunction(mgr.caches().toMcId(d.target()));
                        if (opt.isEmpty() || opt.get() instanceof MacroFunction<?>) {
                            return false;
                        }
                    } else if (callee instanceof Callee.Tag t) {
                        Collection<CommandFunction<CommandSourceStack>> fns =
                                getLibraryTagFunctions(library, mgr.caches().toMcId(t.tagId()));
                        for (CommandFunction<CommandSourceStack> f : fns) {
                            if (f instanceof MacroFunction<?>) {
                                return false;
                            }
                        }
                    } else {
                        return false;
                    }
                }
            }
            for (Region child : op.childRegions()) {
                if (!checkRegionEligible(child, library, hasVanillaAction)) {
                    return false;
                }
            }
        }
        return true;
    }

    private ConstPool linkConstPool(ConstPool pool) {
        ServerRuntimeCaches caches = mgr.caches();
        return pool.map(entry -> {
            if (mgr.isClosed()) return entry;
            Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(entry);
            if (linked != entry) return linked;
            linked = ScoreRuntimeOps.linkConstPoolEntry(entry);
            if (linked != entry) return linked;
            linked = SelectorRuntimeOps.linkConstPoolEntry(caches, entry);
            if (linked != entry) return linked;
            linked = EntityRuntimeOps.linkConstPoolEntry(caches, entry);
            if (linked != entry) return linked;
            linked = BlockRuntimeOps.linkConstPoolEntry(caches, entry);
            if (linked != entry) return linked;
            linked = PredicateRuntimeBridge.linkConstPoolEntry(caches, entry);
            if (linked != entry) return linked;
            return NbtRuntimeOps.linkConstPoolEntry(caches, entry);
        });
    }

    @Nullable
    private static IdentityHashMap<EntitySelector, String> captureSelectorsFromChain(ContextChain<?> chain) {
        IdentityHashMap<EntitySelector, String> out = null;
        for (ContextChain<?> cur = chain; cur != null; cur = cur.nextStage()) {
            CommandContext<?> ctx = cur.getTopContext();
            if (ctx == null) continue;
            String input = ctx.getInput();
            if (input == null) continue;
            for (ParsedCommandNode<?> pn : ctx.getNodes()) {
                if (!(pn.getNode() instanceof ArgumentCommandNode<?, ?> an)) continue;
                Object val;
                try {
                    val = ctx.getArgument(an.getName(), Object.class);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                EntitySelector es = null;
                if (val instanceof EntitySelector direct) {
                    es = direct;
                } else if (val instanceof ScoreHolderArgument.SelectorResult sr) {
                    es = Mc26ArgUnpacker.extractSelectorFromScoreHolderResult(sr);
                }
                if (es == null) continue;
                String slice = pn.getRange().get(input);
                if (slice == null || slice.isEmpty()) continue;
                if (out == null) out = new IdentityHashMap<>();
                out.put(es, slice);
            }
        }
        return out;
    }

    // ---- Level 2: Universal Zero-Reparse Cached ContextChain Execution ----

    private static void executeCachedChain(
            String normalizedCommand,
            ContextChain<CommandSourceStack> chain,
            CommandSourceStack source
    ) {
        ProfilerFiller profiler = Profiler.get();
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
                    .withStyle(style -> style.withHoverEvent(new HoverEvent.ShowText(detail))));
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
                    .withStyle(style -> style.withClickEvent(new ClickEvent.SuggestCommand("/" + normalizedCommand)));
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

    // ---- Static Classification & Helpers ----

    @Nullable
    private static Identifier detectDirectPlainFunctionId(ContextChain<CommandSourceStack> chain) {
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
        return Identifier.tryParse(rawTarget);
    }

    private static Collection<CommandFunction<CommandSourceStack>> getLibraryTagFunctions(
            ServerFunctionLibrary library,
            Identifier tagId
    ) {
        //? if >=26.4 {
        return library.getTag(tagId).orElse(List.of());
        //? } else {
        //return library.getTag(tagId);
        //? }
    }

    private static boolean isVerboseCommandErrors() {
        //? if >=26.4 {
        return SharedConstants.DEBUG_VERBOSE_COMMAND_ERRORS || net.minecraft.util.DevUtil.IS_RUNNING_IN_IDE;
        //? } else {
        //return SharedConstants.DEBUG_VERBOSE_COMMAND_ERRORS || SharedConstants.IS_RUNNING_IN_IDE;
        //? }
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
        return Mc26ArgUnpacker.DEFAULT.permissionCacheKey(source);
    }

    static boolean samePermKey(@Nullable Object a, @Nullable Object b) {
        return a == b || Objects.equals(a, b);
    }

    //? if <26.4 {
    //private static CommandSourceStack detachParseSource(CommandSourceStack source) {
    //    PermissionSet perms = source.permissions() != null
    //            ? source.permissions() : PermissionSet.NO_PERMISSIONS;
    //    return Commands.createCompilationContext(perms);
    //}
    //? }

    private static int findMaxLocalId(Region region) {
        int max = 0;
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.ForEachEntity f) {
                if (f.elemLocal() > max) max = f.elemLocal();
            } else if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (l.id() > max) max = l.id();
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() > max) {
                max = intr.dstLocal();
            } else if (op instanceof IrOp.CaptureResult cr && cr.sink() instanceof StateLoc.Local l) {
                if (l.id() > max) max = l.id();
            }
            for (Region child : op.childRegions()) {
                int cmax = findMaxLocalId(child);
                if (cmax > max) max = cmax;
            }
        }
        return max;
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
