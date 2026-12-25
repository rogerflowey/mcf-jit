package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommandSourceStack;
import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.DirectLeafCommandPolicy;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.ResourceArgument;
//? if >=1.20.5 {
import net.minecraft.commands.arguments.ResourceOrIdArgument;
//? } else {
//import net.minecraft.world.level.storage.loot.LootDataType;
//? }
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
//? }
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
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
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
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
import java.util.function.Predicate;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#COMMAND} static runtime bridge (ADR-2, ADR-3, ADR-4, ADR-7):
 * <ul>
 *   <li>Shared {@link ExecutionContext} watermark draining with zero per-command context creation and
 *       reusable zero-allocation {@link StepFrameState}.</li>
 *   <li>Pre-parsed Vanilla {@link UnboundEntryAction} / {@link ContextChain} execution
 *       ({@link #invokeVanillaAction}) preserving {@code state.baseSource} sender/permissions/silent flags.</li>
 *   <li>Layer-2 native indirect dynamic function dispatch ({@link #invokeDynamicFunctionCall}) with
 *       strict {@link ResourceIdTemplate} injection guards and O(1) runtime lookup (no value cache).</li>
 *   <li>Packrat Tier-4 single-class unboxed Parse+IR fusion and {@link ParameterizedChainBlueprint}
 *       execution ({@link #invokeTemplateAction} / {@link #invokeMacroTemplateLine}) with single-call
 *       uncached Vanilla {@code StringTemplate} fallback whenever an injection/permission guard trips.</li>
 *   <li>ADR-3 stack-depth trampoline ({@link #invokeHeapQueueFallback}) routing deep non-tail calls
 *       onto Vanilla's iterative heap-backed {@code ExecutionContext} queue at O(1) JVM stack depth.</li>
 * </ul>
 */
public final class CommandDispatchRuntimeOps {

    private static final Mc121ArgUnpacker DEFAULT_UNPACKER = new Mc121ArgUnpacker();

    static final int LEAF_NONE = DirectLeafCommandPolicy.LEAF_NONE;
    static final int LEAF_SAFE = DirectLeafCommandPolicy.LEAF_SAFE;
    static final int LEAF_WATERMARK = DirectLeafCommandPolicy.LEAF_WATERMARK;

    /** Depth-indexed {@link MutableCssView} pool capacity for reentrant {@code LEAF_WATERMARK} commands. */
    static final int MUTABLE_CSS_POOL_SIZE = DirectLeafCommandPolicy.MUTABLE_CSS_POOL_SIZE;

    /** 1-slot permission-reference cache carrier (Stage 3A.2). */
    private interface PermCheckCache {
        @Nullable CommandSourceStack getLastAllowedPermSrc();
        void setLastAllowedPermSrc(@Nullable CommandSourceStack src);
    }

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

    /**
     * Zero-exception native executor for high-frequency silent RPG leaf commands
     * ({@code attribute modifier remove}, {@code bossbar set ... players},
     * {@code effect clear}, {@code particle}). Runs ONLY when {@code css.isSilent()} so
     * non-silent callers receive 100% exact Vanilla feedback/failure messages.
     */
    @FunctionalInterface
    interface DirectNativeLeaf {
        /** Returns {@code true} if handled natively (writing {@code state.lastSuccess/lastResult}). */
        boolean tryExecuteSilent(JitExecState state, ServerLevel execLevel, CommandSourceStack css);
    }

    /**
     * Native silent fast-path for parameterized {@link LinkedBlueprintAction} commands whose
     * Brigadier command shape is fixed while argument values vary per macro call (e.g. Tier-4
     * {@code $data modify/remove/get/merge storage ...}). Bypasses {@code leafCtx.copyFor(css)},
     * Vanilla {@code DataCommands}, and {@code CommandSyntaxException} allocation.
     */
    @FunctionalInterface
    interface BlueprintNativeLeaf {
        boolean tryExecuteSilent(
                JitExecState state,
                ServerLevel execLevel,
                CommandSourceStack css,
                CommandContext<CommandSourceStack> leafCtx
        );
    }

    /** Pre-linked compile-time metadata for plain {@link VanillaCommandPayload} (zero per-call trim/lookup!). */
    static final class LinkedVanillaAction implements PermCheckCache {
        final String trimmedCmd;
        @Nullable final UnboundEntryAction<CommandSourceStack> origUnboundAction;
        @Nullable final ContextChain<CommandSourceStack> chain;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
        @Nullable final CommandContext<CommandSourceStack> directTopCtx;
        @Nullable final DirectNativeLeaf directNativeLeaf;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;
        final boolean allowMutableCss;
        final boolean preservesBlockSectionCache;
        volatile CommandSourceStack lastAllowedPermSrc;
        volatile CommandSourceStack lastBoundCss;
        volatile CommandContext<CommandSourceStack> cachedBoundCtx;

        @SuppressWarnings("unchecked")
        LinkedVanillaAction(VanillaCommandPayload payload) {
            this.trimmedCmd = trimOptionalPrefix(payload.rawCommand().trim());
            this.origUnboundAction = payload.originalUnboundAction() instanceof UnboundEntryAction<?> uea
                    ? (UnboundEntryAction<CommandSourceStack>) uea : null;
            this.chain = payload.contextChainOrTemplate() instanceof ContextChain<?> cc
                    ? (ContextChain<CommandSourceStack>) cc : null;
            String root = firstCommandToken(this.trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            this.allowMutableCss = isMutableCssSafeRoot(root);
            this.preservesBlockSectionCache = isInPlaceBlockMutatorRoot(root);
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
                this.directNativeLeaf = tryBuildDirectNativeLeaf(root, this.trimmedCmd, top);
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.directNativeLeaf = null;
            }
        }

        @Override
        public CommandSourceStack getLastAllowedPermSrc() {
            return this.lastAllowedPermSrc;
        }

        @Override
        public void setLastAllowedPermSrc(CommandSourceStack src) {
            this.lastAllowedPermSrc = src;
        }
    }

    /** Pre-linked compile-time metadata for {@link ParameterizedChainBlueprint} (Phase-C direct-leaf bypass). */
    static final class LinkedBlueprintAction implements PermCheckCache {
        final ParameterizedChainBlueprint<CommandSourceStack> blueprint;
        final String trimmedCmd;
        final int leafMode;
        final boolean isDataRoot;
        final boolean mayMutateCss;
        final boolean allowMutableCss;
        final boolean preservesBlockSectionCache;
        @Nullable final Command<CommandSourceStack> directLeafCmd;
        volatile CommandSourceStack lastAllowedPermSrc;
        @Nullable BlueprintNativeLeaf blueprintNativeLeaf;
        volatile boolean blueprintNativeChecked;

        @SuppressWarnings("unchecked")
        LinkedBlueprintAction(ParameterizedChainBlueprint<?> rawBlueprint) {
            this.blueprint = (ParameterizedChainBlueprint<CommandSourceStack>) rawBlueprint;
            this.trimmedCmd = trimOptionalPrefix(this.blueprint.trimmedSampleInput().trim());
            String root = firstCommandToken(this.trimmedCmd);
            this.isDataRoot = "data".equals(root);
            this.mayMutateCss = "team".equals(root) || this.isDataRoot;
            this.allowMutableCss = isMutableCssSafeRoot(root);
            this.preservesBlockSectionCache = isInPlaceBlockMutatorRoot(root);
            boolean singleStage = this.blueprint.isSingleExecuteStage();
            Command<CommandSourceStack> cmd = singleStage ? this.blueprint.singleStageCommand() : null;
            this.leafMode = classifyLeafMode(this.trimmedCmd, cmd, singleStage);
            this.directLeafCmd = this.leafMode != LEAF_NONE ? cmd : null;
        }

        @Override
        public CommandSourceStack getLastAllowedPermSrc() {
            return this.lastAllowedPermSrc;
        }

        @Override
        public void setLastAllowedPermSrc(CommandSourceStack src) {
            this.lastAllowedPermSrc = src;
        }
    }

    static final int MACRO_CMD_PIC_ARRAY_MAX = 8;
    static final int MACRO_CMD_PIC_MAX = 256;
    static final int MACRO_CMD_PIC_MAX_CMD_LEN = 512;

    /**
     * Pre-parsed zero-{@code ExecutionContext} direct dispatch plan for hot {@code $(cmd)} macro
     * invocations matching:
     * <ul>
     *   <li>{@code function <id>}</li>
     *   <li>{@code function <id> with storage <ns> [<path>]}</li>
     *   <li>{@code execute (if|unless) data storage <condNs> <condPath> run function <id> [with storage <argNs> [<argPath>]]}</li>
     * </ul>
     */
    record MacroDirectFunctionPlan(
            @Nullable net.minecraft.resources.Identifier condMcId,
            @Nullable CompiledPath condPath,
            boolean condUnless,
            ResolvedFunctionTarget fnTarget,
            @Nullable net.minecraft.resources.Identifier withMcId,
            @Nullable CompiledPath withPath,
            boolean sameStorage
    ) {}

    private record MacroPicKey(String trimmedCmd, @Nullable Object permKey) {}

    record MacroCmdPicEntry(
            String trimmedCmd,
            @Nullable Object permKey,
            long cacheEpoch,
            @Nullable MacroDirectFunctionPlan directPlan,
            @Nullable CachedCommandEntry cachedEntry
    ) {}

    /** Pre-linked compile-time carrier for {@link MacroTemplateSlot} with Tier-4 line cache and bounded LRU {@code $(cmd)} PIC. */
    static final class LinkedMacroSlot {
        final MacroTemplateSlot slot;
        final String normalizedTemplate;
        final boolean isBareMacroVar;
        volatile Tier4FusedMacroLine<CommandSourceStack> tier4Line;
        volatile long tier4Epoch;
        volatile List<String> tier4FnParams;
        volatile MacroCmdPicEntry lastPicHit;
        volatile MacroCmdPicEntry[] cmdPic;
        volatile boolean hasLru;
        long lruEpoch;
        @Nullable LinkedHashMap<MacroPicKey, MacroCmdPicEntry> cmdLru;

        LinkedMacroSlot(MacroTemplateSlot slot) {
            this.slot = slot;
            this.normalizedTemplate = normalizeMacroTemplate(slot.rawTemplate());
            this.isBareMacroVar = this.normalizedTemplate != null && isSingleBareMacroVar(this.normalizedTemplate);
        }

        int picSize() {
            if (hasLru) {
                synchronized (this) {
                    return cmdLru == null ? 0 : cmdLru.size();
                }
            }
            MacroCmdPicEntry[] arr = cmdPic;
            return arr == null ? 0 : arr.length;
        }
    }

    /** Zero-{@code HashMap} read-only {@link Map} view over {@code (List<String> paramNames, Object[] macroArgs)}. */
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

    /**
     * Compile-time {@code ConstPool} linker hook: wraps static {@link VanillaCommandPayload}
     * and {@link MacroTemplateSlot} constants once at hidden-class load time so hot dispatch
     * performs zero map lookups and zero string trimming.
     */
    static Object linkConstPoolEntry(Object entry) {
        if (entry instanceof ParameterizedChainBlueprint<?> bp) {
            return new LinkedBlueprintAction(bp);
        }
        if (entry instanceof VanillaCommandPayload payload) {
            if (payload.isTemplate() && payload.contextChainOrTemplate() instanceof ParameterizedChainBlueprint<?> bp) {
                return new LinkedBlueprintAction(bp);
            }
            if (!payload.isTemplate()) {
                return new LinkedVanillaAction(payload);
            }
        }
        if (entry instanceof MacroTemplateSlot slot) {
            return new LinkedMacroSlot(slot);
        }
        return entry;
    }

    static final class CachedCommandEntry implements PermCheckCache {
        final String trimmedCmd;
        final ContextChain<CommandSourceStack> chain;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        @Nullable final DirectNativeLeaf directNativeLeaf;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;
        final boolean allowMutableCss;
        final boolean preservesBlockSectionCache;
        final @Nullable Object permKey;
        final @Nullable CachedCommandEntry nextPerm;
        volatile CommandSourceStack lastAllowedPermSrc;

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
            this.allowMutableCss = isMutableCssSafeRoot(root);
            this.preservesBlockSectionCache = isInPlaceBlockMutatorRoot(root);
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
                this.directNativeLeaf = tryBuildDirectNativeLeaf(root, trimmedCmd, top);
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.directNativeLeaf = null;
            }
        }

        @Override
        public CommandSourceStack getLastAllowedPermSrc() {
            return this.lastAllowedPermSrc;
        }

        @Override
        public void setLastAllowedPermSrc(CommandSourceStack src) {
            this.lastAllowedPermSrc = src;
        }
    }

    private CommandDispatchRuntimeOps() {}

    static String firstCommandToken(String trimmedCmd) {
        return DirectLeafCommandPolicy.firstCommandToken(trimmedCmd);
    }

    static boolean isDirectLeafSafeRoot(String trimmedCmd) {
        return DirectLeafCommandPolicy.isDirectLeafSafeRoot(trimmedCmd);
    }

    static boolean isMutableCssSafeRoot(String root) {
        return DirectLeafCommandPolicy.isMutableCssSafeRoot(root);
    }

    static boolean isInPlaceBlockMutatorRoot(String root) {
        return DirectLeafCommandPolicy.isInPlaceBlockMutatorRoot(root);
    }

    private static boolean preservesBlockSectionCache(@Nullable Object actionObj) {
        if (actionObj instanceof LinkedVanillaAction la) {
            return la.preservesBlockSectionCache;
        }
        if (actionObj instanceof LinkedBlueprintAction lba) {
            return lba.preservesBlockSectionCache;
        }
        if (actionObj instanceof VanillaCommandPayload vp) {
            String raw = vp.rawCommand();
            return raw != null && isInPlaceBlockMutatorRoot(firstCommandToken(trimOptionalPrefix(raw.trim())));
        }
        if (actionObj instanceof CommandCacheSlot slot) {
            return isInPlaceBlockMutatorRoot(firstCommandToken(slot.trimmedCommand()));
        }
        if (actionObj instanceof ContextChain<?> cc) {
            String input = cc.getTopContext() != null ? cc.getTopContext().getInput() : null;
            return input != null && isInPlaceBlockMutatorRoot(firstCommandToken(trimOptionalPrefix(input.trim())));
        }
        if (actionObj instanceof String s) {
            return isInPlaceBlockMutatorRoot(firstCommandToken(trimOptionalPrefix(s.trim())));
        }
        return false;
    }

    static String trimOptionalPrefix(String s) {
        return DirectLeafCommandPolicy.trimOptionalPrefix(s);
    }

    static int classifyLeafMode(String trimmedCmd, @Nullable Command<?> cmd, boolean singleStage) {
        if (!singleStage || cmd == null || cmd instanceof CustomCommandExecutor<?>) {
            return LEAF_NONE;
        }
        return DirectLeafCommandPolicy.classifyLeafRoot(trimmedCmd);
    }

    private static boolean isSingleBareMacroVar(String trimmed) {
        return DirectLeafCommandPolicy.isSingleBareMacroVar(trimmed);
    }

    /**
     * Link-time pre-bound entity selector wrapper for {@link DirectNativeLeaf} commands.
     * Routes bare {@code @s} and supported {@code @e/@a/@p/@r/@n} selectors through
     * {@link SelectorRuntimeOps} (indexed entity lookup, zero {@code EntitySelector.findEntities}
     * linear scan, zero {@code CommandSyntaxException} allocation), while falling back cleanly to
     * Vanilla {@link EntitySelector} for player names, UUIDs, or unsupported selector options.
     */
    static final class FastLeafSelector {
        private final EntitySelector vanilla;
        private final boolean usesSelector;
        private final boolean isBareSelf;
        @Nullable private final SelectorRuntimeOps.CompiledSelector compiled;

        private FastLeafSelector(
                EntitySelector vanilla,
                boolean isBareSelf,
                @Nullable SelectorRuntimeOps.CompiledSelector compiled
        ) {
            this.vanilla = vanilla;
            this.usesSelector = vanilla.usesSelector();
            this.isBareSelf = isBareSelf;
            this.compiled = compiled;
        }

        static FastLeafSelector bind(
                CommandContext<CommandSourceStack> top,
                List<ParsedCommandNode<CommandSourceStack>> nodes,
                int nodeIdx,
                EntitySelector vanilla
        ) {
            if (nodeIdx >= 0 && nodeIdx < nodes.size()) {
                String rawSel = nodes.get(nodeIdx).getRange().get(top.getInput()).trim();
                if ("@s".equals(rawSel)) {
                    return new FastLeafSelector(vanilla, true, null);
                }
                if (rawSel.startsWith("@")) {
                    SelectorPlan plan = SelectorPlan.parse(rawSel);
                    if (plan != null) {
                        SelectorRuntimeOps.CompiledSelector cs = SelectorRuntimeOps.buildCompiledSelectorForLeaf(plan);
                        if (cs != null && cs.fastPath) {
                            return new FastLeafSelector(vanilla, false, cs);
                        }
                    }
                }
            }
            return new FastLeafSelector(vanilla, false, null);
        }

        boolean usesCompiledFastPath() {
            return this.isBareSelf || this.compiled != null;
        }

        @Nullable
        List<? extends Entity> findEntities(ServerLevel execLevel, CommandSourceStack css) {
            if (this.usesSelector && !allowSelectors(css)) {
                return null;
            }
            if (this.isBareSelf) {
                Entity e = css.getEntity();
                return e == null ? List.of() : List.of(e);
            }
            if (this.compiled != null) {
                Vec3 pos = css.getPosition();
                return SelectorRuntimeOps.selectEntitiesCompiled(
                        execLevel, css.getEntity(), pos.x, pos.y, pos.z, this.compiled, false);
            }
            try {
                return this.vanilla.findEntities(css);
            } catch (CommandSyntaxException ex) {
                return null;
            }
        }

        @Nullable
        Entity findSingleEntity(ServerLevel execLevel, CommandSourceStack css) {
            if (this.usesSelector && !allowSelectors(css)) {
                return null;
            }
            if (this.isBareSelf) {
                return css.getEntity();
            }
            if (this.compiled != null) {
                Vec3 pos = css.getPosition();
                if (this.compiled.effectiveLimit == 1 || this.compiled.plan.base() == SelectorPlan.SelectorBase.SELF) {
                    return SelectorRuntimeOps.selectSingleEntityCompiled(
                            execLevel, css.getEntity(), pos.x, pos.y, pos.z, this.compiled);
                }
                List<Entity> found = SelectorRuntimeOps.selectEntitiesCompiled(
                        execLevel, css.getEntity(), pos.x, pos.y, pos.z, this.compiled, false);
                return found.size() == 1 ? found.get(0) : null;
            }
            try {
                return this.vanilla.findSingleEntity(css);
            } catch (CommandSyntaxException ex) {
                return null;
            }
        }

        @Nullable
        List<ServerPlayer> findPlayers(ServerLevel execLevel, CommandSourceStack css) {
            if (this.usesSelector && !allowSelectors(css)) {
                return null;
            }
            if (this.isBareSelf) {
                return css.getEntity() instanceof ServerPlayer sp ? List.of(sp) : List.of();
            }
            if (this.compiled != null) {
                Vec3 pos = css.getPosition();
                List<Entity> found = SelectorRuntimeOps.selectEntitiesCompiled(
                        execLevel, css.getEntity(), pos.x, pos.y, pos.z, this.compiled, false);
                int sz = found.size();
                if (sz == 0) return List.of();
                if (sz == 1) {
                    return found.get(0) instanceof ServerPlayer sp ? List.of(sp) : List.of();
                }
                ArrayList<ServerPlayer> out = new ArrayList<>(sz);
                for (int i = 0; i < sz; i++) {
                    if (found.get(i) instanceof ServerPlayer sp) {
                        out.add(sp);
                    }
                }
                return out;
            }
            try {
                return this.vanilla.findPlayers(css);
            } catch (CommandSyntaxException ex) {
                return null;
            }
        }
    }

    @FunctionalInterface
    private interface LootModifierResolver {
        @Nullable LootItemFunction resolve(CommandSourceStack css);
    }

    @Nullable
    private static LootModifierResolver extractLootModifierResolver(
            CommandContext<CommandSourceStack> top, String argName
    ) {
        //? if >=1.20.5 {
        Holder<LootItemFunction> holder = ResourceOrIdArgument.getLootModifier(top, argName);
        if (holder == null) return null;
        LootItemFunction fn = holder.value();
        return css -> fn;
        //? } else {
        //net.minecraft.resources.ResourceLocation modId =
        //        top.getArgument(argName, net.minecraft.resources.ResourceLocation.class);
        //if (modId == null) return null;
        //return css -> {
        //    if (css.getServer() == null) return null;
        //    return css.getServer().getLootData().getElement(LootDataType.MODIFIER, modId);
        //};
        //? }
    }

    private static boolean isValidSlotAccess(@Nullable SlotAccess sa) {
        //? if >=1.21.11 {
        return sa != null;
        //? } else {
        //return sa != null && sa != SlotAccess.NULL;
        //? }
    }

    @Nullable
    private static Container getLoadedBlockContainer(
            ServerLevel execLevel, CommandSourceStack css, Coordinates posCoord
    ) {
        BlockPos pos = posCoord.getBlockPos(css);
        if (!execLevel.hasChunkAt(pos) || !execLevel.isInWorldBounds(pos)) {
            return null;
        }
        BlockEntity be = execLevel.getBlockEntity(pos);
        return be instanceof Container c ? c : null;
    }

    private static boolean setBlockSlotSilent(
            JitExecState state, ServerLevel execLevel, CommandSourceStack css,
            Coordinates posCoord, int slot, ItemStack stack
    ) {
        Container c = getLoadedBlockContainer(execLevel, css, posCoord);
        if (c == null || slot < 0 || slot >= c.getContainerSize()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        c.setItem(slot, stack);
        state.lastSuccess = true;
        state.lastResult = 1;
        return true;
    }

    private static boolean setEntitySlotsSilent(
            JitExecState state, ServerLevel execLevel, CommandSourceStack css,
            FastLeafSelector targetsSel, int slot, ItemStack stack
    ) {
        List<? extends Entity> targets = targetsSel.findEntities(execLevel, css);
        if (targets == null || targets.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        int count = 0;
        for (int i = 0, sz = targets.size(); i < sz; i++) {
            Entity e = targets.get(i);
            SlotAccess sa = e.getSlot(slot);
            if (isValidSlotAccess(sa) && sa.set(stack.copy())) {
                count++;
                if (e instanceof ServerPlayer sp) {
                    sp.containerMenu.broadcastChanges();
                }
            }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
        return true;
    }

    /**
     * Pre-extracts immutable parsed arguments ONCE at link time for hot silent RPG leaf commands,
     * eliminating per-call {@code CommandContext.getArgument} lookups and exception-as-control-flow
     * ({@code CommandSyntaxException} + {@code TranslatableContents} regex formatting).
     */
    @SuppressWarnings("unchecked")
    @Nullable
    private static DirectNativeLeaf tryBuildDirectNativeLeaf(
            String root, String trimmedCmd, @Nullable CommandContext<CommandSourceStack> top
    ) {
        if (top == null) return null;
        try {
            List<ParsedCommandNode<CommandSourceStack>> nodes = top.getNodes();
            int n = nodes.size();
            if ("attribute".equals(root) && n >= 4) {
                String sub = nodes.get(3).getNode().getName();
                if ((n == 4 || n == 5) && "get".equals(sub)) {
                    FastLeafSelector targetSel = FastLeafSelector.bind(
                            top, nodes, 1, top.getArgument("target", EntitySelector.class));
                    Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                    double scale = n == 5 ? top.getArgument("scale", Double.class) : 1.0;
                    return (state, execLevel, css) -> {
                        if (!css.isSilent()) return false;
                        Entity target = targetSel.findSingleEntity(execLevel, css);
                        if (!(target instanceof LivingEntity living) || !living.getAttributes().hasAttribute(attr)) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        state.lastSuccess = true;
                        state.lastResult = (int) (living.getAttributeValue(attr) * scale);
                        return true;
                    };
                }
                if ("base".equals(sub) && n >= 5) {
                    String baseOp = nodes.get(4).getNode().getName();
                    if ((n == 5 || n == 6) && "get".equals(baseOp)) {
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        double scale = n == 6 ? top.getArgument("scale", Double.class) : 1.0;
                        return (state, execLevel, css) -> {
                            if (!css.isSilent()) return false;
                            Entity target = targetSel.findSingleEntity(execLevel, css);
                            if (!(target instanceof LivingEntity living) || !living.getAttributes().hasAttribute(attr)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            state.lastSuccess = true;
                            state.lastResult = (int) (living.getAttributeBaseValue(attr) * scale);
                            return true;
                        };
                    }
                    if (n == 6 && "set".equals(baseOp)) {
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        double value = top.getArgument("value", Double.class);
                        return (state, execLevel, css) -> {
                            if (!css.isSilent()) return false;
                            Entity target = targetSel.findSingleEntity(execLevel, css);
                            if (!(target instanceof LivingEntity living)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            AttributeInstance inst = living.getAttributes().getInstance(attr);
                            if (inst == null) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            inst.setBaseValue(value);
                            state.lastSuccess = true;
                            state.lastResult = 1;
                            return true;
                        };
                    }
                }
                //? if >=1.21 {
                if ("modifier".equals(sub) && n >= 6) {
                    String modOp = nodes.get(4).getNode().getName();
                    if (n == 6 && "remove".equals(modOp)) {
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        net.minecraft.resources.Identifier modId =
                                top.getArgument("id", net.minecraft.resources.Identifier.class);
                        return (state, execLevel, css) -> {
                            if (!css.isSilent()) return false;
                            Entity target = targetSel.findSingleEntity(execLevel, css);
                            if (!(target instanceof LivingEntity living)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            AttributeInstance inst = living.getAttributes().getInstance(attr);
                            if (inst == null) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            boolean removed = inst.removeModifier(modId);
                            state.lastSuccess = removed;
                            state.lastResult = removed ? 1 : 0;
                            return true;
                        };
                    }
                    if ((n == 7 || n == 8) && "value".equals(modOp)
                            && "get".equals(nodes.get(5).getNode().getName())) {
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        net.minecraft.resources.Identifier modId =
                                top.getArgument("id", net.minecraft.resources.Identifier.class);
                        double scale = n == 8 ? top.getArgument("scale", Double.class) : 1.0;
                        return (state, execLevel, css) -> {
                            if (!css.isSilent()) return false;
                            Entity target = targetSel.findSingleEntity(execLevel, css);
                            if (!(target instanceof LivingEntity living)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            AttributeMap attrs = living.getAttributes();
                            if (!attrs.hasAttribute(attr) || !attrs.hasModifier(attr, modId)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            state.lastSuccess = true;
                            state.lastResult = (int) (attrs.getModifierValue(attr, modId) * scale);
                            return true;
                        };
                    }
                    if (n == 8 && "add".equals(modOp)) {
                        String opName = nodes.get(7).getNode().getName();
                        AttributeModifier.Operation op = switch (opName) {
                            case "add_value" -> AttributeModifier.Operation.ADD_VALUE;
                            case "add_multiplied_base" -> AttributeModifier.Operation.ADD_MULTIPLIED_BASE;
                            case "add_multiplied_total" -> AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL;
                            default -> null;
                        };
                        if (op == null) return null;
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        net.minecraft.resources.Identifier modId =
                                top.getArgument("id", net.minecraft.resources.Identifier.class);
                        double value = top.getArgument("value", Double.class);
                        AttributeModifier prebuiltMod = new AttributeModifier(modId, value, op);
                        return (state, execLevel, css) -> {
                            if (!css.isSilent()) return false;
                            Entity target = targetSel.findSingleEntity(execLevel, css);
                            if (!(target instanceof LivingEntity living)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            AttributeInstance inst = living.getAttributes().getInstance(attr);
                            if (inst == null || inst.hasModifier(modId)) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return true;
                            }
                            inst.addPermanentModifier(prebuiltMod);
                            state.lastSuccess = true;
                            state.lastResult = 1;
                            return true;
                        };
                    }
                }
                //? }
            }
            if ("clear".equals(root) && n >= 1 && n <= 4) {
                if (n >= 2 && !"targets".equals(nodes.get(1).getNode().getName())) return null;
                if (n >= 3 && !"item".equals(nodes.get(2).getNode().getName())) return null;
                if (n == 4 && !"maxCount".equals(nodes.get(3).getNode().getName())) return null;
                FastLeafSelector targetsSel = n >= 2
                        ? FastLeafSelector.bind(top, nodes, 1, top.getArgument("targets", EntitySelector.class))
                        : null;
                Predicate<ItemStack> itemPred = n >= 3
                        ? ItemPredicateArgument.getItemPredicate(top, "item")
                        : stack -> true;
                int maxCount = n == 4 ? top.getArgument("maxCount", Integer.class) : -1;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    int total = 0;
                    if (targetsSel == null) {
                        if (!(css.getEntity() instanceof ServerPlayer sp)) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        total = sp.getInventory().clearOrCountMatchingItems(
                                itemPred, maxCount, sp.inventoryMenu.getCraftSlots());
                        sp.containerMenu.broadcastChanges();
                        sp.inventoryMenu.slotsChanged(sp.getInventory());
                    } else {
                        List<ServerPlayer> players = targetsSel.findPlayers(execLevel, css);
                        if (players == null || players.isEmpty()) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        for (int i = 0, sz = players.size(); i < sz; i++) {
                            ServerPlayer sp = players.get(i);
                            total += sp.getInventory().clearOrCountMatchingItems(
                                    itemPred, maxCount, sp.inventoryMenu.getCraftSlots());
                            sp.containerMenu.broadcastChanges();
                            sp.inventoryMenu.slotsChanged(sp.getInventory());
                        }
                    }
                    state.lastSuccess = total > 0;
                    state.lastResult = total;
                    return true;
                };
            }
            if ("bossbar".equals(root) && (n == 4 || n == 5)
                    && "set".equals(nodes.get(1).getNode().getName())
                    && "players".equals(nodes.get(3).getNode().getName())) {
                net.minecraft.resources.Identifier barId =
                        top.getArgument("id", net.minecraft.resources.Identifier.class);
                FastLeafSelector playersSel = n == 5
                        ? FastLeafSelector.bind(top, nodes, 4, top.getArgument("targets", EntitySelector.class))
                        : null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent() || css.getServer() == null) return false;
                    CustomBossEvent bar = css.getServer().getCustomBossEvents().get(barId);
                    if (bar == null) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    Collection<ServerPlayer> nextPlayers;
                    if (playersSel == null) {
                        nextPlayers = List.of();
                    } else {
                        List<ServerPlayer> resolved = playersSel.findPlayers(execLevel, css);
                        if (resolved == null) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        nextPlayers = resolved;
                    }
                    Collection<ServerPlayer> cur = bar.getPlayers();
                    if (cur.size() == nextPlayers.size()) {
                        boolean same = true;
                        if (!cur.isEmpty()) {
                            if (cur.size() == 1) {
                                same = cur.iterator().next() == nextPlayers.iterator().next();
                            } else {
                                for (ServerPlayer p : nextPlayers) {
                                    if (!cur.contains(p)) {
                                        same = false;
                                        break;
                                    }
                                }
                            }
                        }
                        if (same) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                    }
                    boolean changed = bar.setPlayers(nextPlayers);
                    state.lastSuccess = changed;
                    state.lastResult = changed ? bar.getPlayers().size() : 0;
                    return true;
                };
            }
            if ("effect".equals(root) && n >= 3 && "clear".equals(nodes.get(1).getNode().getName())
                    && (n == 3 || n == 4)) {
                FastLeafSelector targetsSel = FastLeafSelector.bind(
                        top, nodes, 2, top.getArgument("targets", EntitySelector.class));
                Holder<MobEffect> effect = n == 4
                        ? ResourceArgument.getMobEffect(top, "effect") : null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    List<? extends Entity> targets = targetsSel.findEntities(execLevel, css);
                    if (targets == null || targets.isEmpty()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    int count = 0;
                    for (int i = 0, sz = targets.size(); i < sz; i++) {
                        Entity e = targets.get(i);
                        if (e instanceof LivingEntity living) {
                            boolean ok = (effect == null)
                                    ? living.removeAllEffects()
                                    //? if >=1.20.5 {
                                    : living.removeEffect(effect);
                                    //? } else {
                                    //: living.removeEffect(effect.value());
                                    //? }
                            if (ok) count++;
                        }
                    }
                    state.lastSuccess = count > 0;
                    state.lastResult = count;
                    return true;
                };
            }
            if ("effect".equals(root) && n >= 4 && n <= 7
                    && "give".equals(nodes.get(1).getNode().getName())) {
                FastLeafSelector targetsSel = FastLeafSelector.bind(
                        top, nodes, 2, top.getArgument("targets", EntitySelector.class));
                Holder<MobEffect> effect = ResourceArgument.getMobEffect(top, "effect");
                Integer seconds = null;
                if (n >= 5) {
                    String durNode = nodes.get(4).getNode().getName();
                    if ("infinite".equals(durNode)) {
                        seconds = -1;
                    } else if ("seconds".equals(durNode)) {
                        seconds = top.getArgument("seconds", Integer.class);
                    } else {
                        return null;
                    }
                }
                int amplifier = n >= 6 ? top.getArgument("amplifier", Integer.class) : 0;
                boolean showParticles = n < 7 || !top.getArgument("hideParticles", Boolean.class);
                boolean inst = effect.value().isInstantenous();
                int ticks = (seconds != null)
                        ? (inst ? seconds : (seconds == -1 ? -1 : seconds * 20))
                        : (inst ? 1 : 600);
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    List<? extends Entity> targets = targetsSel.findEntities(execLevel, css);
                    if (targets == null || targets.isEmpty()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    Entity srcEnt = css.getEntity();
                    int count = 0;
                    for (int i = 0, sz = targets.size(); i < sz; i++) {
                        Entity e = targets.get(i);
                        if (e instanceof LivingEntity living) {
                            //? if >=1.20.5 {
                            MobEffectInstance mei = new MobEffectInstance(effect, ticks, amplifier, false, showParticles);
                            //? } else {
                            //MobEffectInstance mei = new MobEffectInstance(effect.value(), ticks, amplifier, false, showParticles);
                            //? }
                            if (living.addEffect(mei, srcEnt)) {
                                count++;
                            }
                        }
                    }
                    state.lastSuccess = count > 0;
                    state.lastResult = count;
                    return true;
                };
            }
            if ("stopsound".equals(root) && n >= 2 && n <= 4
                    && "targets".equals(nodes.get(1).getNode().getName())) {
                FastLeafSelector targetsSel = FastLeafSelector.bind(
                        top, nodes, 1, top.getArgument("targets", EntitySelector.class));
                SoundSource source = null;
                if (n >= 3) {
                    String srcName = nodes.get(2).getNode().getName();
                    if (!"*".equals(srcName)) {
                        for (SoundSource s : SoundSource.values()) {
                            if (s.getName().equals(srcName)) {
                                source = s;
                                break;
                            }
                        }
                        if (source == null) return null;
                    }
                }
                net.minecraft.resources.Identifier sound = n == 4
                        ? top.getArgument("sound", net.minecraft.resources.Identifier.class) : null;
                ClientboundStopSoundPacket packet = new ClientboundStopSoundPacket(sound, source);
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    List<ServerPlayer> players = targetsSel.findPlayers(execLevel, css);
                    if (players == null || players.isEmpty()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    for (int i = 0, sz = players.size(); i < sz; i++) {
                        ServerPlayer sp = players.get(i);
                        if (sp.connection != null) {
                            sp.connection.send(packet);
                        }
                    }
                    state.lastSuccess = true;
                    state.lastResult = players.size();
                    return true;
                };
            }
            if ("advancement".equals(root) && (n == 5 || n == 6)
                    && "only".equals(nodes.get(3).getNode().getName())) {
                String actionName = nodes.get(1).getNode().getName();
                boolean isGrant;
                if ("grant".equals(actionName)) {
                    isGrant = true;
                } else if ("revoke".equals(actionName)) {
                    isGrant = false;
                } else {
                    return null;
                }
                FastLeafSelector targetsSel = FastLeafSelector.bind(
                        top, nodes, 2, top.getArgument("targets", EntitySelector.class));
                //? if >=1.21.2 {
                ResourceKey<?> advKey = top.getArgument("advancement", ResourceKey.class);
                //? if >=1.21.11 {
                net.minecraft.resources.Identifier advId = advKey.identifier();
                //? } else {
                //net.minecraft.resources.Identifier advId = advKey.location();
                //? }
                //? } else {
                //net.minecraft.resources.Identifier advId =
                //        top.getArgument("advancement", net.minecraft.resources.Identifier.class);
                //? }
                String criterion = n == 6 ? top.getArgument("criterion", String.class) : null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent() || css.getServer() == null) return false;
                    AdvancementHolder holder = css.getServer().getAdvancements().get(advId);
                    if (holder == null) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    if (criterion != null && !holder.value().criteria().containsKey(criterion)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    List<ServerPlayer> players = targetsSel.findPlayers(execLevel, css);
                    if (players == null || players.isEmpty()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    int count = 0;
                    for (int i = 0, sz = players.size(); i < sz; i++) {
                        ServerPlayer sp = players.get(i);
                        PlayerAdvancements pa = sp.getAdvancements();
                        if (criterion != null) {
                            boolean ok = isGrant ? pa.award(holder, criterion) : pa.revoke(holder, criterion);
                            if (ok) count++;
                        } else {
                            AdvancementProgress progress = pa.getOrStartProgress(holder);
                            if (isGrant) {
                                if (!progress.isDone()) {
                                    for (String c : progress.getRemainingCriteria()) {
                                        pa.award(holder, c);
                                    }
                                    count++;
                                }
                            } else {
                                if (progress.hasProgress()) {
                                    for (String c : progress.getCompletedCriteria()) {
                                        pa.revoke(holder, c);
                                    }
                                    count++;
                                }
                            }
                        }
                    }
                    state.lastSuccess = count > 0;
                    state.lastResult = count;
                    return true;
                };
            }
            if ("item".equals(root) && n >= 6) {
                return tryBuildItemDirectLeaf(top, nodes);
            }
            if ("particle".equals(root) && n >= 2 && n <= 8) {
                ParticleOptions particle = top.getArgument("name", ParticleOptions.class);
                Coordinates posCoord = n >= 3 ? top.getArgument("pos", Coordinates.class) : null;
                Coordinates deltaCoord = n >= 4 ? top.getArgument("delta", Coordinates.class) : null;
                float speed = n >= 5 ? top.getArgument("speed", Float.class) : 0.0f;
                int count = n >= 6 ? top.getArgument("count", Integer.class) : 0;
                boolean force = n >= 7 && "force".equals(nodes.get(6).getNode().getName());
                FastLeafSelector viewersSel = n == 8
                        ? FastLeafSelector.bind(top, nodes, 7, top.getArgument("viewers", EntitySelector.class))
                        : null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    Vec3 pos = posCoord != null ? posCoord.getPosition(css) : css.getPosition();
                    Vec3 delta = deltaCoord != null ? deltaCoord.getPosition(css) : Vec3.ZERO;
                    Collection<ServerPlayer> viewers;
                    if (viewersSel != null) {
                        List<ServerPlayer> resolved = viewersSel.findPlayers(execLevel, css);
                        if (resolved == null || resolved.isEmpty()) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        viewers = resolved;
                    } else if (css.getServer() != null) {
                        viewers = css.getServer().getPlayerList().getPlayers();
                    } else {
                        viewers = execLevel.players();
                    }
                    int sent = 0;
                    for (ServerPlayer player : viewers) {
                        //? if >=1.21.4 {
                        if (execLevel.sendParticles(player, particle, force, false,
                                pos.x, pos.y, pos.z, count, delta.x, delta.y, delta.z, speed)) {
                            sent++;
                        }
                        //? } else {
                        //if (execLevel.sendParticles(player, particle, force,
                        //        pos.x, pos.y, pos.z, count, delta.x, delta.y, delta.z, speed)) {
                        //    sent++;
                        //}
                        //? }
                    }
                    state.lastSuccess = sent > 0;
                    state.lastResult = sent;
                    return true;
                };
            }
            if ("data".equals(root)) {
                return tryBuildDataStorageDirectLeaf(top, nodes);
            }
        } catch (Throwable ignored) {
            // Modded or unexpected argument shape -> fall back cleanly to Vanilla command lambda.
        }
        return null;
    }

    @Nullable
    private static DirectNativeLeaf tryBuildItemDirectLeaf(
            CommandContext<CommandSourceStack> top,
            List<ParsedCommandNode<CommandSourceStack>> nodes
    ) {
        int n = nodes.size();
        String op = nodes.get(1).getNode().getName();
        String targetKind = nodes.get(2).getNode().getName();
        boolean targetBlock;
        if ("block".equals(targetKind)) {
            targetBlock = true;
        } else if ("entity".equals(targetKind)) {
            targetBlock = false;
        } else {
            return null;
        }
        Coordinates targetPos = targetBlock ? top.getArgument("pos", Coordinates.class) : null;
        FastLeafSelector targetSel = targetBlock ? null : FastLeafSelector.bind(
                top, nodes, 3, top.getArgument("targets", EntitySelector.class));
        int targetSlot = top.getArgument("slot", Integer.class);

        if ("modify".equals(op) && n == 6) {
            LootModifierResolver modRes = extractLootModifierResolver(top, "modifier");
            if (modRes == null) return null;
            if (targetBlock) {
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    LootItemFunction fn = modRes.resolve(css);
                    if (fn == null) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    Container c = getLoadedBlockContainer(execLevel, css, targetPos);
                    if (c == null || targetSlot < 0 || targetSlot >= c.getContainerSize()) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    Vec3 origin = css.getPosition();
                    ItemStack modified = ReusableCommandLootContext.applyModifier(
                            state, execLevel, css.getEntity(), origin.x, origin.y, origin.z,
                            fn, c.getItem(targetSlot).copy());
                    c.setItem(targetSlot, modified);
                    state.lastSuccess = true;
                    state.lastResult = 1;
                    return true;
                };
            }
            return (state, execLevel, css) -> {
                if (!css.isSilent()) return false;
                LootItemFunction fn = modRes.resolve(css);
                if (fn == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                List<? extends Entity> targets = targetSel.findEntities(execLevel, css);
                if (targets == null || targets.isEmpty()) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return true;
                }
                Vec3 origin = css.getPosition();
                Entity srcEnt = css.getEntity();
                int count = 0;
                for (int i = 0, sz = targets.size(); i < sz; i++) {
                    Entity e = targets.get(i);
                    SlotAccess sa = e.getSlot(targetSlot);
                    if (!isValidSlotAccess(sa)) continue;
                    ItemStack modified = ReusableCommandLootContext.applyModifier(
                            state, execLevel, srcEnt, origin.x, origin.y, origin.z,
                            fn, sa.get().copy());
                    if (sa.set(modified)) {
                        count++;
                        if (e instanceof ServerPlayer sp) {
                            sp.containerMenu.broadcastChanges();
                        }
                    }
                }
                state.lastSuccess = count > 0;
                state.lastResult = count;
                return true;
            };
        }

        if ("replace".equals(op) && n >= 7) {
            String srcMode = nodes.get(5).getNode().getName();
            if ("with".equals(srcMode) && (n == 7 || n == 8)) {
                ItemInput itemInput = top.getArgument("item", ItemInput.class);
                boolean explicitCount = n == 8;
                int itemCount = explicitCount ? top.getArgument("count", Integer.class) : 1;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    ItemStack stack;
                    try {
                        stack = itemInput.createItemStack(itemCount, explicitCount);
                    } catch (CommandSyntaxException ex) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return true;
                    }
                    return targetBlock
                            ? setBlockSlotSilent(state, execLevel, css, targetPos, targetSlot, stack)
                            : setEntitySlotsSilent(state, execLevel, css, targetSel, targetSlot, stack);
                };
            }
            if ("from".equals(srcMode) && (n == 9 || n == 10)) {
                String srcKind = nodes.get(6).getNode().getName();
                boolean srcBlock;
                if ("block".equals(srcKind)) {
                    srcBlock = true;
                } else if ("entity".equals(srcKind)) {
                    srcBlock = false;
                } else {
                    return null;
                }
                Coordinates srcPos = srcBlock ? top.getArgument("source", Coordinates.class) : null;
                FastLeafSelector srcSel = srcBlock ? null : FastLeafSelector.bind(
                        top, nodes, 7, top.getArgument("source", EntitySelector.class));
                int srcSlot = top.getArgument("sourceSlot", Integer.class);
                LootModifierResolver modRes = n == 10 ? extractLootModifierResolver(top, "modifier") : null;
                if (n == 10 && modRes == null) return null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    ItemStack srcStack;
                    if (srcBlock) {
                        Container sc = getLoadedBlockContainer(execLevel, css, srcPos);
                        if (sc == null || srcSlot < 0 || srcSlot >= sc.getContainerSize()) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        srcStack = sc.getItem(srcSlot).copy();
                    } else {
                        Entity se = srcSel.findSingleEntity(execLevel, css);
                        if (se == null) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        SlotAccess ssa = se.getSlot(srcSlot);
                        if (!isValidSlotAccess(ssa)) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        srcStack = ssa.get().copy();
                    }
                    if (modRes != null) {
                        LootItemFunction fn = modRes.resolve(css);
                        if (fn == null) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        Vec3 origin = css.getPosition();
                        srcStack = ReusableCommandLootContext.applyModifier(
                                state, execLevel, css.getEntity(), origin.x, origin.y, origin.z, fn, srcStack);
                    }
                    return targetBlock
                            ? setBlockSlotSilent(state, execLevel, css, targetPos, targetSlot, srcStack)
                            : setEntitySlotsSilent(state, execLevel, css, targetSel, targetSlot, srcStack);
                };
            }
        }
        return null;
    }

    @Nullable
    private static StorageOpKind classifyStorageModifyOp(String opName) {
        return switch (opName) {
            case "set" -> StorageOpKind.SET;
            case "merge" -> StorageOpKind.MERGE;
            case "append" -> StorageOpKind.APPEND;
            case "prepend" -> StorageOpKind.PREPEND;
            case "insert" -> StorageOpKind.INSERT;
            default -> null;
        };
    }

    @Nullable
    private static DirectNativeLeaf tryBuildDataStorageDirectLeaf(
            CommandContext<CommandSourceStack> top,
            List<ParsedCommandNode<CommandSourceStack>> nodes
    ) {
        int n = nodes.size();
        if (n < 4 || !"storage".equals(nodes.get(2).getNode().getName())) {
            return null;
        }
        String sub = nodes.get(1).getNode().getName();
        net.minecraft.resources.Identifier targetId =
                top.getArgument("target", net.minecraft.resources.Identifier.class);
        if ("get".equals(sub)) {
            if (n == 4) {
                return (state, execLevel, css) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageGet(state, execLevel, targetId, null, false, 1.0);
            }
            if (n == 5) {
                NbtPathArgument.NbtPath path = top.getArgument("path", NbtPathArgument.NbtPath.class);
                return (state, execLevel, css) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageGet(state, execLevel, targetId, path, false, 1.0);
            }
            if (n == 6) {
                NbtPathArgument.NbtPath path = top.getArgument("path", NbtPathArgument.NbtPath.class);
                double scale = top.getArgument("scale", Double.class);
                return (state, execLevel, css) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageGet(state, execLevel, targetId, path, true, scale);
            }
            return null;
        }
        if ("remove".equals(sub) && n == 5) {
            NbtPathArgument.NbtPath path = top.getArgument("path", NbtPathArgument.NbtPath.class);
            return (state, execLevel, css) -> css.isSilent()
                    && NbtRuntimeOps.executeSilentStorageRemove(state, execLevel, targetId, path);
        }
        if ("merge".equals(sub) && n == 5) {
            CompoundTag patch = top.getArgument("nbt", CompoundTag.class);
            return (state, execLevel, css) -> css.isSilent()
                    && NbtRuntimeOps.executeSilentStorageMerge(state, execLevel, targetId, patch);
        }
        if ("modify".equals(sub) && n >= 8) {
            StorageOpKind op = classifyStorageModifyOp(nodes.get(5).getNode().getName());
            if (op == null) return null;
            NbtPathArgument.NbtPath targetPath = top.getArgument("targetPath", NbtPathArgument.NbtPath.class);
            int insertIdx = op == StorageOpKind.INSERT ? top.getArgument("index", Integer.class) : 0;
            int srcStart = op == StorageOpKind.INSERT ? 7 : 6;
            if (n == srcStart + 2 && "value".equals(nodes.get(srcStart).getNode().getName())) {
                Tag val = top.getArgument("value", Tag.class);
                return (state, execLevel, css) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageModify(
                                state, execLevel, targetId, targetPath, op, insertIdx, val, null, null);
            }
            if ((n == srcStart + 3 || n == srcStart + 4)
                    && "from".equals(nodes.get(srcStart).getNode().getName())
                    && "storage".equals(nodes.get(srcStart + 1).getNode().getName())) {
                net.minecraft.resources.Identifier srcId =
                        top.getArgument("source", net.minecraft.resources.Identifier.class);
                NbtPathArgument.NbtPath srcPath = n == srcStart + 4
                        ? top.getArgument("sourcePath", NbtPathArgument.NbtPath.class) : null;
                return (state, execLevel, css) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageModify(
                                state, execLevel, targetId, targetPath, op, insertIdx, null, srcId, srcPath);
            }
        }
        return null;
    }

    @Nullable
    static BlueprintNativeLeaf tryBuildDataStorageBlueprintLeaf(
            CommandContext<CommandSourceStack> sampleCtx
    ) {
        if (sampleCtx == null) return null;
        try {
            List<ParsedCommandNode<CommandSourceStack>> nodes = sampleCtx.getNodes();
            int n = nodes.size();
            if (n < 4 || !"data".equals(nodes.get(0).getNode().getName())
                    || !"storage".equals(nodes.get(2).getNode().getName())) {
                return null;
            }
            // Validate argument types on the sample context before installing the fast leaf.
            sampleCtx.getArgument("target", net.minecraft.resources.Identifier.class);
            String sub = nodes.get(1).getNode().getName();
            if ("get".equals(sub)) {
                if (n == 4) {
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                    null, false, 1.0);
                }
                if (n == 5) {
                    sampleCtx.getArgument("path", NbtPathArgument.NbtPath.class);
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                    ctx.getArgument("path", NbtPathArgument.NbtPath.class),
                                    false, 1.0);
                }
                if (n == 6) {
                    sampleCtx.getArgument("path", NbtPathArgument.NbtPath.class);
                    sampleCtx.getArgument("scale", Double.class);
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                    ctx.getArgument("path", NbtPathArgument.NbtPath.class),
                                    true, ctx.getArgument("scale", Double.class));
                }
                return null;
            }
            if ("remove".equals(sub) && n == 5) {
                sampleCtx.getArgument("path", NbtPathArgument.NbtPath.class);
                return (state, execLevel, css, ctx) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageRemove(
                                state, execLevel,
                                ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                ctx.getArgument("path", NbtPathArgument.NbtPath.class));
            }
            if ("merge".equals(sub) && n == 5) {
                sampleCtx.getArgument("nbt", CompoundTag.class);
                return (state, execLevel, css, ctx) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageMerge(
                                state, execLevel,
                                ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                ctx.getArgument("nbt", CompoundTag.class));
            }
            if ("modify".equals(sub) && n >= 8) {
                StorageOpKind op = classifyStorageModifyOp(nodes.get(5).getNode().getName());
                if (op == null) return null;
                sampleCtx.getArgument("targetPath", NbtPathArgument.NbtPath.class);
                boolean hasIdx = op == StorageOpKind.INSERT;
                if (hasIdx) {
                    sampleCtx.getArgument("index", Integer.class);
                }
                int srcStart = hasIdx ? 7 : 6;
                if (n == srcStart + 2 && "value".equals(nodes.get(srcStart).getNode().getName())) {
                    sampleCtx.getArgument("value", Tag.class);
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageModify(
                                    state, execLevel,
                                    ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                    ctx.getArgument("targetPath", NbtPathArgument.NbtPath.class),
                                    op,
                                    hasIdx ? ctx.getArgument("index", Integer.class) : 0,
                                    ctx.getArgument("value", Tag.class),
                                    null, null);
                }
                if ((n == srcStart + 3 || n == srcStart + 4)
                        && "from".equals(nodes.get(srcStart).getNode().getName())
                        && "storage".equals(nodes.get(srcStart + 1).getNode().getName())) {
                    sampleCtx.getArgument("source", net.minecraft.resources.Identifier.class);
                    boolean hasSrcPath = n == srcStart + 4;
                    if (hasSrcPath) {
                        sampleCtx.getArgument("sourcePath", NbtPathArgument.NbtPath.class);
                    }
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageModify(
                                    state, execLevel,
                                    ctx.getArgument("target", net.minecraft.resources.Identifier.class),
                                    ctx.getArgument("targetPath", NbtPathArgument.NbtPath.class),
                                    op,
                                    hasIdx ? ctx.getArgument("index", Integer.class) : 0,
                                    null,
                                    ctx.getArgument("source", net.minecraft.resources.Identifier.class),
                                    hasSrcPath ? ctx.getArgument("sourcePath", NbtPathArgument.NbtPath.class) : null);
                }
            }
        } catch (Throwable ignored) {
            // Unexpected or modded argument shape -> fall back cleanly to Vanilla command lambda.
        }
        return null;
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
                Tag raw;
                if (NbtRuntimeOps.isDirectEntityDataPath(ep, callerArgs, callerParams)
                        && EntityNbtFilterBridge.hasDirectEntityDataKey(ent)
                        && EntityNbtFilterBridge.usesVanillaSaveWithoutId(ent)) {
                    raw = NbtRuntimeOps.readEntityCustomDataPathReadOnly(level, ent, ep, callerArgs, callerParams);
                } else {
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
                        saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep, callerArgs, callerParams);
                    }
                    raw = NbtRuntimeOps.readMcTagPath(level, saved, ep, callerArgs, callerParams);
                }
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

        boolean storageBorrowSafe = desc.argStorageBorrowSafe();
        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            int bIdx = boundNames.indexOf(name);
            if (boundArgVals != null && bIdx >= 0 && bIdx < boundArgVals.length) {
                out[i] = boundArgVals[bIdx];
            } else if (storageCmp != null) {
                Tag t = storageCmp.get(name);
                out[i] = t == null ? null : (storageBorrowSafe
                        ? NbtRuntimeOps.mcTagToJavaReadOnly(t) : NbtRuntimeOps.mcTagToJava(t));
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
        Tag raw = NbtRuntimeOps.readBlockEntityPathSingle(level, be, path, false, callerArgs, callerParams);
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
            if (invalidatesBlockCache && !preservesBlockSectionCache(actionObj)) {
                state.invalidateBlockCache();
            }
        }
    }

    private static void executeLinkedVanillaAction(
            JitExecState state, ServerLevel execLevel, LinkedVanillaAction la
    ) {
        if (la.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, la.directLeafCmd, la.directTopCtx,
                    la.mayMutateCss, la.allowMutableCss, la, la.directNativeLeaf, la, false);
            return;
        }
        if (la.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, la.directLeafCmd, la.directTopCtx,
                    la.trimmedCmd, la.chain, la.origUnboundAction, la.allowMutableCss, la.directNativeLeaf, la, false);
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
        return createFunctionCompileSource(server, ServerRuntimeCaches.forServerOrNull(server));
    }

    @Nullable
    static CommandSourceStack createFunctionCompileSource(
            @Nullable MinecraftServer server,
            @Nullable ServerRuntimeCaches caches
    ) {
        if (server == null) return null;
        try {
            var fns = server.getFunctions();
            //? if >=1.21.11 {
            PermissionSet fnPerms = null;
            try {
                fnPerms = server.getFunctionCompilationPermissions();
            } catch (RuntimeException ignored) {
            }
            if (caches != null) {
                ServerRuntimeCaches.CachedFnComp cached = caches.cachedFnComp;
                if (cached != null
                        && cached.fnManager() == fns
                        && (cached.fnPerms() == fnPerms || Objects.equals(cached.fnPerms(), fnPerms))
                        && cached.compileSource() != null) {
                    return cached.compileSource();
                }
            }
            CommandSourceStack base = fns != null ? fns.getGameLoopSender() : null;
            CommandSourceStack compiled;
            if (base != null) {
                compiled = fnPerms != null ? base.withPermission(fnPerms) : base;
            } else {
                compiled = fnPerms != null ? Commands.createCompilationContext(fnPerms) : null;
            }
            if (caches != null && compiled != null) {
                caches.cachedFnComp = new ServerRuntimeCaches.CachedFnComp(fns, fnPerms, compiled);
            }
            return compiled;
            //? } else {
            //if (fns == null) return null;
            //int fnLevel = -1;
            //boolean hasLevel = false;
            //try {
            //    fnLevel = server.getFunctionCompilationLevel();
            //    hasLevel = true;
            //} catch (RuntimeException ignored) {
            //}
            //if (caches != null && hasLevel) {
            //    ServerRuntimeCaches.CachedFnComp cached = caches.cachedFnComp;
            //    if (cached != null && cached.fnManager() == fns && cached.fnLevel() == fnLevel
            //            && cached.compileSource() != null) {
            //        return cached.compileSource();
            //    }
            //}
            //CommandSourceStack base = fns.getGameLoopSender();
            //if (base == null) return null;
            //CommandSourceStack compiled = hasLevel ? base.withPermission(fnLevel) : base;
            //if (caches != null && hasLevel && compiled != null) {
            //    caches.cachedFnComp = new ServerRuntimeCaches.CachedFnComp(fns, fnLevel, compiled);
            //}
            //return compiled;
            //? }
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isCachedFnCompSingleton(
            @Nullable ServerRuntimeCaches caches, @Nullable CommandSourceStack permSrc
    ) {
        if (caches == null || permSrc == null) {
            return false;
        }
        ServerRuntimeCaches.CachedFnComp cached = caches.cachedFnComp;
        return cached != null && cached.compileSource() == permSrc;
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
        return resolveEffectiveCommandParseSource(state, server, ServerRuntimeCaches.forServerOrNull(server));
    }

    @Nullable
    static CommandSourceStack resolveEffectiveCommandParseSource(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server,
            @Nullable ServerRuntimeCaches caches
    ) {
        CommandSourceStack fnComp = createFunctionCompileSource(server, caches);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        if (state != null
                && state.cachedFnCompRef == fnComp
                && state.cachedPermBaseRef == base
                && state.cachedEffectivePermSource instanceof CommandSourceStack cachedEff) {
            return cachedEff;
        }
        CommandSourceStack eff;
        if (base == null) {
            eff = fnComp;
        } else if (fnComp == null) {
            eff = base;
        } else {
            int baseLvl = approximatePermLevel(base);
            if (baseLvl >= 2) {
                eff = fnComp;
            } else {
                int fnLvl = approximatePermLevel(fnComp);
                eff = fnLvl < baseLvl ? fnComp : base;
            }
        }
        if (state != null) {
            state.cachedFnCompRef = fnComp;
            state.cachedPermBaseRef = base;
            state.cachedEffectivePermSource = eff;
            state.cachedEffectivePermKey = (eff != null) ? DEFAULT_UNPACKER.permissionCacheKey(eff) : null;
        }
        return eff;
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
     * Packrat Tier-4 {@link ParameterizedChainBlueprint} execution hook (with safe single-call
     * uncached Vanilla {@link StringTemplateParser} fallback for any raw template payload).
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

        boolean preservedBlockCache = false;
        try {
            LinkedBlueprintAction lba = templateObj instanceof LinkedBlueprintAction linked ? linked : null;
            if (lba == null) {
                ParameterizedChainBlueprint<?> rawBp = templateObj instanceof ParameterizedChainBlueprint<?> bp ? bp
                        : (templateObj instanceof VanillaCommandPayload vp
                                && vp.contextChainOrTemplate() instanceof ParameterizedChainBlueprint<?> bp ? bp : null);
                if (rawBp != null) {
                    lba = new LinkedBlueprintAction(rawBp);
                }
            }
            if (lba != null) {
                preservedBlockCache = lba.preservesBlockSectionCache;
                executeLinkedBlueprintAction(state, execLevel, lba, macroArgs);
                return;
            }

            String rawTemplate = templateObj instanceof VanillaCommandPayload payload
                    ? payload.rawCommand()
                    : (templateObj instanceof String s ? s : null);
            if (rawTemplate == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            executeStringTemplateFallback(state, execLevel, StringTemplateParser.parse(rawTemplate), macroArgs, fnParams);
        } finally {
            if (invalidatesBlockCache && !preservedBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    private static void executeLinkedBlueprintAction(
            JitExecState state,
            ServerLevel execLevel,
            LinkedBlueprintAction lba,
            Object[] macroArgs
    ) {
        MinecraftServer srv = execLevel != null ? execLevel.getServer()
                : (state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, caches);
        CommandSourceStack parseSrc = permSrc != null
                ? permSrc
                : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
        if (lba.lastAllowedPermSrc != parseSrc) {
            if (!lba.blueprint.canUseAllNodes(parseSrc)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (isCachedFnCompSingleton(caches, parseSrc)) {
                lba.lastAllowedPermSrc = parseSrc;
            }
        }
        if (lba.leafMode == LEAF_SAFE && lba.directLeafCmd != null) {
            CommandContext<CommandSourceStack> leafCtx =
                    lba.blueprint.instantiateLeafContext(parseSrc, macroArgs, DEFAULT_UNPACKER);
            if (leafCtx == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            BlueprintNativeLeaf bpLeaf = null;
            if (lba.isDataRoot) {
                if (lba.blueprintNativeChecked) {
                    bpLeaf = lba.blueprintNativeLeaf;
                } else {
                    bpLeaf = tryBuildDataStorageBlueprintLeaf(leafCtx);
                    lba.blueprintNativeLeaf = bpLeaf;
                    lba.blueprintNativeChecked = true;
                }
            }
            executeDirectLeaf(state, execLevel, lba.directLeafCmd, leafCtx,
                    lba.mayMutateCss, lba.allowMutableCss, null, null, bpLeaf, lba, true);
            ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (lba.leafMode == LEAF_WATERMARK && lba.directLeafCmd != null) {
            CommandContext<CommandSourceStack> leafCtx =
                    lba.blueprint.instantiateLeafContext(parseSrc, macroArgs, DEFAULT_UNPACKER);
            if (leafCtx == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            executeWatermarkDirectLeaf(state, execLevel, lba.directLeafCmd, leafCtx,
                    lba.trimmedCmd, null, null, lba.allowMutableCss, null, lba, true);
            ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        ContextChain<CommandSourceStack> chain = lba.blueprint.instantiate(parseSrc, macroArgs, DEFAULT_UNPACKER);
        if (chain != null) {
            executeContextChainOnSharedCtx(state, execLevel, lba.trimmedCmd, chain);
            ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        state.lastSuccess = false;
        state.lastResult = 0;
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
            boolean shortCircuitReturn = state.returnRunTagCall;
            state.returnRunTagCall = false;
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
                    if (shortCircuitReturn) {
                        return;
                    }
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

        CommandSourceStack css = materializeSource(
                state, execLevel, exec, x, y, z, yaw, pitch, ctxFlags, CommandResultCallback.EMPTY);

        InstantiatedFunction<CommandSourceStack> inst;
        try {
            //? if >=1.20.5 {
            inst = fn.instantiate(macroArgs, dispatcher);
            //? } else {
            //inst = fn.instantiate(macroArgs, dispatcher, css);
            //? }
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
        if (cmdSlotOrStr instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) cmdSlotOrStr, false);
        }
        if (invalidatesBlockCache && !preservesBlockSectionCache(cmdSlotOrStr)) {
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
        if (invalidatesBlockCache && !preservesBlockSectionCache(rawCmd)) {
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

    // ---- Phase 2 Domain 1: Value-Oriented Dynamic Function Micro-Ops ----

    record ResolvedFunctionTarget(ResourceId id, String rawId, boolean isTag) {}

    public static Object resolveFunctionTarget(ServerLevel level, Object targetObj) {
        if (level == null || targetObj == null) {
            return null;
        }
        if (targetObj instanceof ResolvedFunctionTarget rt) {
            return rt;
        }
        com.mcfjit.frontend.McArgUnpacker.ResourceRef ref = DEFAULT_UNPACKER.unpackResourceOrTag(targetObj);
        if (ref == null) {
            return null;
        }
        ResourceId rid = ref.id();
        return new ResolvedFunctionTarget(rid, rid.toString(), ref.isTag());
    }

    public static void invokeResolvedFunction(
            JitExecState state,
            ServerLevel level,
            Object resolvedFnObj,
            Object macroCompoundObj,
            boolean hasMacroArgs
    ) {
        if (!(resolvedFnObj instanceof ResolvedFunctionTarget rt)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag argTag = null;
        if (hasMacroArgs) {
            if (macroCompoundObj instanceof CompoundTag ct) {
                argTag = ct;
            } else if (macroCompoundObj instanceof NbtValue.NbtCompound nc) {
                Tag converted = NbtRuntimeOps.irNbtToMcTag(nc);
                if (converted instanceof CompoundTag ct) {
                    argTag = ct;
                } else {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        dispatchResolvedFunction(state, resolveMaterializedLevel(state, level), rt, argTag);
    }

    public static void invokeResolvedFunctionWithData(
            JitExecState state,
            ServerLevel level,
            Object resolvedFnObj,
            int srcKind,
            Object srcTarget,
            Object compiledPathObj
    ) {
        if (!(resolvedFnObj instanceof ResolvedFunctionTarget rt)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        if (execLevel == null || execLevel.getServer() == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = compiledPathObj instanceof CompiledPath cp ? cp : CompiledPath.ROOT;
        CompoundTag argTag = null;
        if (srcKind == 0) {
            Object rootObj = NbtRuntimeOps.getStorageRoot(execLevel, srcTarget);
            if (!(rootObj instanceof CompoundTag root)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            Tag raw = path.isEmpty() ? root : NbtRuntimeOps.readMcTagPath(execLevel, root, path);
            if (!(raw instanceof CompoundTag cmp)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            argTag = cmp;
        } else if (srcKind == 1) {
            Entity ent = resolveSingleEntityForMacroData(
                    state, execLevel, (Entity) state.matExecutor,
                    state.matX, state.matY, state.matZ, srcTarget);
            if (ent == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, path);
            Tag raw = path.isEmpty() ? saved : NbtRuntimeOps.readMcTagPath(execLevel, saved, path);
            if (!(raw instanceof CompoundTag cmp)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            argTag = cmp;
        } else if (srcKind == 2) {
            BlockPos pos = resolveBlockPosForMacroData(state, execLevel, srcTarget);
            if (pos == null || !BlockRuntimeOps.isPosLoaded(execLevel, pos)) {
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
            Tag raw = NbtRuntimeOps.readBlockEntityPathSingle(execLevel, be, path, false, null, List.of());
            if (!(raw instanceof CompoundTag cmp)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            argTag = cmp;
        } else {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        dispatchResolvedFunction(state, execLevel, rt, argTag);
    }

    static boolean allowSelectors(CommandSourceStack permSrc) {
        //? if >=1.21 {
        return EntitySelectorParser.allowSelectors(permSrc);
        //? } else {
        //return permSrc.hasPermission(2);
        //? }
    }

    @Nullable
    private static Entity resolveSingleEntityForMacroData(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, Object targetObj
    ) {
        if (targetObj == null) return null;
        if (targetObj instanceof Entity e) return e;
        if (targetObj instanceof EntityRef || targetObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef) {
            return SelectorRuntimeOps.resolveEntityRefObj(targetObj, level, exec, x, y, z, null, List.of());
        }
        if (targetObj instanceof SelectorPlan plan) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, true);
            return found.size() == 1 ? found.get(0) : null;
        }
        if (targetObj instanceof EntitySelector es) {
            try {
                CommandSourceStack base = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
                return SelectorRuntimeOps.findSingleEntityWithView(es, base, level, exec, x, y, z);
            } catch (Exception ignored) {
                return null;
            }
        }
        if (targetObj instanceof String s) {
            if (s.startsWith("@")) {
                CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, level.getServer());
                boolean allowSel = permSrc == null || allowSelectors(permSrc);
                if (!allowSel) return null;
                if ("@s".equals(s)) return exec;
                try {
                    StringReader reader = new StringReader(s);
                    EntitySelector es = new EntitySelectorParser(reader, true).parse();
                    if (reader.canRead()) return null;
                    CommandSourceStack base = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
                    return SelectorRuntimeOps.findSingleEntityWithView(es, base, level, exec, x, y, z);
                } catch (Exception ignored) {
                    return null;
                }
            }
            Entity found = level.getServer() != null
                    ? level.getServer().getPlayerList().getPlayerByName(s) : null;
            if (found == null) {
                found = EntityRuntimeOps.findEntityByUuidAcrossLevels(level, s);
            }
            return found;
        }
        return null;
    }

    @Nullable
    private static BlockPos resolveBlockPosForMacroData(JitExecState state, ServerLevel execLevel, Object srcTarget) {
        if (srcTarget instanceof CoordExpr bp) {
            if (bp.x().kind() == CoordExpr.CoordKind.LOCAL) {
                CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
                Vec3 v = new LocalCoordinates(bp.x().value(), bp.y().value(), bp.z().value()).getPosition(css);
                return BlockPos.containing(v.x, v.y, v.z);
            }
            double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? state.matX + bp.x().value() : bp.x().value();
            double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? state.matY + bp.y().value() : bp.y().value();
            double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? state.matZ + bp.z().value() : bp.z().value();
            return BlockPos.containing(bx, by, bz);
        }
        if (srcTarget instanceof double[] arr && arr.length >= 3) {
            return BlockPos.containing(arr[0], arr[1], arr[2]);
        }
        return null;
    }

    private static void dispatchResolvedFunction(
            JitExecState state,
            ServerLevel execLevel,
            ResolvedFunctionTarget rt,
            @Nullable CompoundTag argTag
    ) {
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);
        if (mgr == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Entity exec = (Entity) state.matExecutor;
        boolean savedHasRet = state.hasReturned;
        boolean savedRetSucc = state.returnSuccess;
        int savedRetVal = state.returnValue;
        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        try {
            if (rt.isTag()) {
                state.returnRunTagCall = shortCircuitReturn;
                try {
                    mgr.invokeTagWithMacroArgs(rt.id(), state, execLevel, exec,
                            state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                            state.matAnchor, argTag);
                } finally {
                    state.returnRunTagCall = false;
                }
                mgr.recordMacroTemplateFastDispatch();
            } else {
                ExecOutcome outcome = mgr.tryInvokeDynamicFunction(rt.rawId(), state, execLevel, exec,
                        state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                        state.matAnchor, argTag);
                if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                    mgr.runVanillaSubFunction(rt.id(), state, execLevel, exec,
                            state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                            state.matAnchor, argTag);
                    boolean didRet = state.hasReturned;
                    state.lastSuccess = didRet && state.returnSuccess;
                    state.lastResult = didRet ? state.returnValue : 0;
                } else {
                    mgr.recordMacroTemplateFastDispatch();
                }
            }
            state.invalidateBlockCache();
        } finally {
            state.hasReturned = savedHasRet;
            state.returnSuccess = savedRetSucc;
            state.returnValue = savedRetVal;
        }
    }

    public static boolean evalDynamicFunctionPredicate(
            JitExecState state,
            ServerLevel level,
            Object resolvedFnObj
    ) {
        if (!(resolvedFnObj instanceof ResolvedFunctionTarget rt)) {
            return false;
        }
        ServerJitManager mgr = ServerJitManager.resolve(state, level);
        if (mgr == null) {
            return false;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;
        Callee callee = rt.isTag() ? new Callee.Tag(rt.id()) : new Callee.Direct(rt.id());
        return mgr.evalFunctionPredicate(
                callee, state, execLevel, exec,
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
                state.matX, state.matY, state.matZ, boundArgVals, callerArgs, callerParams, true);
        if (argTag == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        boolean borrowSafe = desc.argStorageBorrowSafe()
                && desc.argStorageNs() != null && desc.argEntityTarget() == null && desc.argBlockPos() == null;
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, argTag, null, null, false, true, borrowSafe);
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
                state.matX, state.matY, state.matZ, boundArgVals, callerArgs, callerParams, false);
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
            List<String> callerParams,
            boolean singleFunctionCall
    ) {
        List<String> boundNames = desc.boundArgNames();
        boolean hasBoundVals = boundArgVals != null && !boundNames.isEmpty();

        // Fast path: storage-only source -> zero-copy read-only pass-through whenever safe!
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
                if (singleFunctionCall || desc.argStorageBorrowSafe()) {
                    return cmp;
                }
                if (targetParams != null && !targetParams.isEmpty()) {
                    return copySelectedKeys(cmp, targetParams);
                }
                return cmp.copy();
            }
            CompoundTag argTag;
            if (singleFunctionCall || desc.argStorageBorrowSafe()) {
                argTag = (targetParams != null && !targetParams.isEmpty())
                        ? shallowSelectKeys(cmp, targetParams) : shallowCopyCompound(cmp);
            } else {
                argTag = (targetParams != null && !targetParams.isEmpty())
                        ? copySelectedKeys(cmp, targetParams) : cmp.copy();
            }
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
                Tag fast = ep.hasDynamicSegments() ? null : NbtRuntimeOps.tryFastReadEntityNbtPath(execLevel, ent, ep, false);
                Tag raw;
                if (fast != null) {
                    raw = fast;
                } else {
                    CompoundTag saved = NbtRuntimeOps.saveEntityForCompiledPath(ent, ep);
                    raw = NbtRuntimeOps.readMcTagPath(execLevel, saved, ep, callerArgs, callerParams);
                }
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
                Tag raw = NbtRuntimeOps.readBlockEntityPathSingle(
                        execLevel, be, desc.argBlockPath(), false, callerArgs, callerParams);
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
                subset.put(k, NbtRuntimeOps.isImmutableTag(v) ? v : v.copy());
            }
        }
        return subset;
    }

    private static CompoundTag shallowSelectKeys(CompoundTag src, List<String> keys) {
        CompoundTag subset = new CompoundTag();
        for (int i = 0, n = keys.size(); i < n; i++) {
            String k = keys.get(i);
            Tag v = src.get(k);
            if (v != null) {
                subset.put(k, v);
            }
        }
        return subset;
    }

    private static CompoundTag shallowCopyCompound(CompoundTag src) {
        CompoundTag out = new CompoundTag();
        for (String k : NbtRuntimeOps.compoundKeys(src)) {
            Tag v = src.get(k);
            if (v != null) {
                out.put(k, v);
            }
        }
        return out;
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
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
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
                Tag raw = NbtRuntimeOps.readBlockEntityPathSingle(
                        execLevel, be, desc.argBlockPath(), false, callerArgs, callerParams);
                if (!(raw instanceof CompoundTag cmp)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                argTag = boundNames.isEmpty() ? cmp : shallowCopyCompound(cmp);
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
            state.returnRunTagCall = shortCircuitReturn;
            try {
                mgr.invokeTagWithMacroArgs(targetId, state, execLevel, exec,
                        state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                        state.matAnchor, argTag);
            } finally {
                state.returnRunTagCall = false;
            }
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
    // 4. PACKRAT TIER-4 & LEGACY MACRO LINE DISPATCH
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
            if (!linked.isBareMacroVar
                    && tryExecutePolymorphicMacro(state, execLevel, linked, linked.slot.rawTemplate(), macroArgs, fnParams)) {
                return;
            }
            String expanded = linked.slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeMacroCommandWithPic(state, execLevel, linked, expanded);
            return;
        }
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            if (tryExecutePolymorphicMacro(state, execLevel, null, slot.rawTemplate(), macroArgs, fnParams)) {
                return;
            }
            String expanded = slot.expand(macroArgs, NbtRuntimeOps::stringifyMacroArg);
            executeUncachedCommand(state, execLevel, expanded);
            state.invalidateBlockCache();
            return;
        }
        String rawTemplate = String.valueOf(rawTemplateObj);
        if (tryExecutePolymorphicMacro(state, execLevel, null, rawTemplate, macroArgs, fnParams)) {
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

    private static int skipSpaces(String s, int pos) {
        int n = s.length();
        while (pos < n && s.charAt(pos) == ' ') pos++;
        return pos;
    }

    private static int readSimpleTokenEnd(String s, int pos) {
        int n = s.length();
        while (pos < n && s.charAt(pos) != ' ') pos++;
        return pos;
    }

    private static int readNbtPathTokenEnd(String s, int pos) {
        int n = s.length();
        int braces = 0;
        int brackets = 0;
        char quote = 0;
        while (pos < n) {
            char c = s.charAt(pos);
            if (quote != 0) {
                if (c == '\\' && pos + 1 < n) {
                    pos += 2;
                    continue;
                }
                if (c == quote) {
                    quote = 0;
                }
                pos++;
                continue;
            }
            if (c == ' ' && braces == 0 && brackets == 0) {
                return pos;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{') {
                braces++;
            } else if (c == '}') {
                if (braces == 0) return -1;
                braces--;
            } else if (c == '[') {
                brackets++;
            } else if (c == ']') {
                if (brackets == 0) return -1;
                brackets--;
            }
            pos++;
        }
        return (quote == 0 && braces == 0 && brackets == 0) ? pos : -1;
    }

    private static boolean isDeterministicSingleTagPath(CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (!(seg instanceof CompiledPath.PathSegment.FieldKey)
                    && !(seg instanceof CompiledPath.PathSegment.Index)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasInvalidIdChars(String tok) {
        for (int i = 0, n = tok.length(); i < n; i++) {
            char c = tok.charAt(i);
            if (c <= ' ' || c == '\\' || c == '{' || c == '}' || c == '"' || c == '\'') {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses hot {@code $(cmd)} macro dispatch patterns directly into a zero-{@code ExecutionContext}
     * {@link MacroDirectFunctionPlan}, supporting:
     * <ul>
     *   <li>{@code function <id>}</li>
     *   <li>{@code function <id> with storage <ns> [<path>]}</li>
     *   <li>{@code execute (if|unless) data storage <condNs> <condPath> run function <id> [with storage <argNs> [<argPath>]]}</li>
     * </ul>
     * Any other syntax or permission level &lt; 2 returns {@code null} and falls back cleanly to Brigadier.
     */
    @Nullable
    static MacroDirectFunctionPlan tryParseDirectMacroFunctionPlan(
            String cmd, @Nullable CommandSourceStack permSrc, ServerRuntimeCaches caches
    ) {
        if (permSrc == null || approximatePermLevel(permSrc) < 2) {
            return null;
        }
        int len = cmd.length();
        if (len < 10) return null;
        for (int i = 0; i < len; i++) {
            if (cmd.charAt(i) < ' ') return null;
        }

        int pos = 0;
        net.minecraft.resources.Identifier condMcId = null;
        CompiledPath condPath = null;
        boolean condUnless = false;

        if (cmd.startsWith("execute ")) {
            pos = skipSpaces(cmd, 8);
            int tokEnd = readSimpleTokenEnd(cmd, pos);
            if (tokEnd <= pos) return null;
            if (cmd.regionMatches(pos, "if", 0, 2) && tokEnd - pos == 2) {
                condUnless = false;
            } else if (cmd.regionMatches(pos, "unless", 0, 6) && tokEnd - pos == 6) {
                condUnless = true;
            } else {
                return null;
            }
            pos = skipSpaces(cmd, tokEnd);
            tokEnd = readSimpleTokenEnd(cmd, pos);
            if (tokEnd - pos != 4 || !cmd.regionMatches(pos, "data", 0, 4)) return null;

            pos = skipSpaces(cmd, tokEnd);
            tokEnd = readSimpleTokenEnd(cmd, pos);
            if (tokEnd - pos != 7 || !cmd.regionMatches(pos, "storage", 0, 7)) return null;

            pos = skipSpaces(cmd, tokEnd);
            tokEnd = readSimpleTokenEnd(cmd, pos);
            if (tokEnd <= pos) return null;
            String condNsStr = cmd.substring(pos, tokEnd);
            if (hasInvalidIdChars(condNsStr)) return null;
            condMcId = caches.parseMcIdCached(condNsStr);
            if (condMcId == null) return null;

            pos = skipSpaces(cmd, tokEnd);
            int pathEnd = readNbtPathTokenEnd(cmd, pos);
            if (pathEnd <= pos) return null;
            String condPathStr = cmd.substring(pos, pathEnd);
            try {
                condPath = CompiledPath.parseStrict(condPathStr);
            } catch (RuntimeException ignored) {
                return null;
            }
            if (condPath.isEmpty() || condPath.hasDynamicSegments()) return null;

            pos = skipSpaces(cmd, pathEnd);
            tokEnd = readSimpleTokenEnd(cmd, pos);
            if (tokEnd - pos != 3 || !cmd.regionMatches(pos, "run", 0, 3)) return null;
            pos = skipSpaces(cmd, tokEnd);
        }

        int fnKwEnd = readSimpleTokenEnd(cmd, pos);
        if (fnKwEnd - pos != 8 || !cmd.regionMatches(pos, "function", 0, 8)) {
            return null;
        }
        pos = skipSpaces(cmd, fnKwEnd);
        int fnTokEnd = readSimpleTokenEnd(cmd, pos);
        if (fnTokEnd <= pos) return null;
        String fnTok = cmd.substring(pos, fnTokEnd);
        if (hasInvalidIdChars(fnTok)) return null;
        ResolvedFunctionTarget fnTarget;
        try {
            boolean isTag = fnTok.charAt(0) == '#';
            String idPart = isTag ? fnTok.substring(1) : fnTok;
            if (idPart.isEmpty()) return null;
            ResourceId rid = ResourceId.parse(idPart);
            String canonical = rid.toString();
            if (caches.parseMcIdCached(canonical) == null) return null;
            fnTarget = new ResolvedFunctionTarget(rid, canonical, isTag);
        } catch (RuntimeException ignored) {
            return null;
        }

        pos = skipSpaces(cmd, fnTokEnd);
        net.minecraft.resources.Identifier withMcId = null;
        CompiledPath withPath = null;
        if (pos < len) {
            int withEnd = readSimpleTokenEnd(cmd, pos);
            if (withEnd - pos != 4 || !cmd.regionMatches(pos, "with", 0, 4)) return null;
            pos = skipSpaces(cmd, withEnd);
            int storEnd = readSimpleTokenEnd(cmd, pos);
            if (storEnd - pos != 7 || !cmd.regionMatches(pos, "storage", 0, 7)) return null;
            pos = skipSpaces(cmd, storEnd);
            int nsEnd = readSimpleTokenEnd(cmd, pos);
            if (nsEnd <= pos) return null;
            String argNsStr = cmd.substring(pos, nsEnd);
            if (hasInvalidIdChars(argNsStr)) return null;
            withMcId = caches.parseMcIdCached(argNsStr);
            if (withMcId == null) return null;

            pos = skipSpaces(cmd, nsEnd);
            if (pos >= len) {
                withPath = CompiledPath.ROOT;
            } else {
                String argPathStr = cmd.substring(pos).trim();
                try {
                    withPath = CompiledPath.parseStrict(argPathStr);
                } catch (RuntimeException ignored) {
                    return null;
                }
                if (withPath.isEmpty() || withPath.hasDynamicSegments()
                        || !isDeterministicSingleTagPath(withPath)) {
                    return null;
                }
            }
        }

        boolean sameStorage = condMcId != null && withMcId != null
                && (condMcId == withMcId || condMcId.equals(withMcId));
        return new MacroDirectFunctionPlan(condMcId, condPath, condUnless, fnTarget, withMcId, withPath, sameStorage);
    }

    private static LinkedHashMap<MacroPicKey, MacroCmdPicEntry> createMacroPicLruMap() {
        return new LinkedHashMap<>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MacroPicKey, MacroCmdPicEntry> eldest) {
                return size() > MACRO_CMD_PIC_MAX;
            }
        };
    }

    @Nullable
    private static MacroCmdPicEntry lookupMacroCmdPic(
            LinkedMacroSlot linked, String cmd, @Nullable Object permKey, long epoch
    ) {
        MacroCmdPicEntry hit = linked.lastPicHit;
        if (hit != null && hit.cacheEpoch() == epoch
                && hit.trimmedCmd().equals(cmd)
                && Objects.equals(hit.permKey(), permKey)) {
            return hit;
        }
        if (!linked.hasLru) {
            MacroCmdPicEntry[] arr = linked.cmdPic;
            if (arr != null) {
                for (int i = 0; i < arr.length; i++) {
                    MacroCmdPicEntry cand = arr[i];
                    if (cand.cacheEpoch() == epoch
                            && cand.trimmedCmd().equals(cmd)
                            && Objects.equals(cand.permKey(), permKey)) {
                        linked.lastPicHit = cand;
                        return cand;
                    }
                }
            }
            return null;
        }
        synchronized (linked) {
            if (linked.lruEpoch != epoch || linked.cmdLru == null) {
                return null;
            }
            MacroCmdPicEntry cand = linked.cmdLru.get(new MacroPicKey(cmd, permKey));
            if (cand != null && cand.cacheEpoch() == epoch) {
                linked.lastPicHit = cand;
                return cand;
            }
            return null;
        }
    }

    private static void recordMacroCmdPic(LinkedMacroSlot linked, MacroCmdPicEntry entry) {
        linked.lastPicHit = entry;
        synchronized (linked) {
            if (linked.hasLru) {
                if (linked.lruEpoch != entry.cacheEpoch() || linked.cmdLru == null) {
                    linked.cmdLru = createMacroPicLruMap();
                    linked.lruEpoch = entry.cacheEpoch();
                    linked.cmdPic = null;
                }
                linked.cmdLru.put(new MacroPicKey(entry.trimmedCmd(), entry.permKey()), entry);
                return;
            }
            MacroCmdPicEntry[] prev = linked.cmdPic;
            if (prev == null || prev.length == 0 || prev[0].cacheEpoch() != entry.cacheEpoch()) {
                linked.cmdPic = new MacroCmdPicEntry[]{entry};
                return;
            }
            for (int i = 0; i < prev.length; i++) {
                MacroCmdPicEntry cur = prev[i];
                if (cur.trimmedCmd().equals(entry.trimmedCmd()) && Objects.equals(cur.permKey(), entry.permKey())) {
                    return;
                }
            }
            if (prev.length < MACRO_CMD_PIC_ARRAY_MAX) {
                MacroCmdPicEntry[] next = Arrays.copyOf(prev, prev.length + 1);
                next[prev.length] = entry;
                linked.cmdPic = next;
                return;
            }
            LinkedHashMap<MacroPicKey, MacroCmdPicEntry> lru = createMacroPicLruMap();
            for (int i = 0; i < prev.length; i++) {
                MacroCmdPicEntry cur = prev[i];
                lru.put(new MacroPicKey(cur.trimmedCmd(), cur.permKey()), cur);
            }
            lru.put(new MacroPicKey(entry.trimmedCmd(), entry.permKey()), entry);
            linked.cmdLru = lru;
            linked.lruEpoch = entry.cacheEpoch();
            linked.cmdPic = null;
            linked.hasLru = true;
        }
    }

    private static void executeDirectMacroFunctionPlan(
            JitExecState state, ServerLevel execLevel, MacroDirectFunctionPlan plan, String rawCmd
    ) {
        if (!state.strictQuota && state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        CommandStorage storage = (plan.condMcId() != null || plan.withMcId() != null)
                ? execLevel.getServer().getCommandStorage() : null;
        if ((plan.condMcId() != null || plan.withMcId() != null) && storage == null) {
            executeUncachedCommand(state, execLevel, rawCmd);
            state.invalidateBlockCache();
            return;
        }

        CompoundTag condRoot = null;
        if (plan.condMcId() != null) {
            condRoot = storage.get(plan.condMcId());
            boolean exists = condRoot != null && NbtRuntimeOps.readMcTagPath(execLevel, condRoot, plan.condPath()) != null;
            boolean pass = plan.condUnless() ? !exists : exists;
            if (!pass) {
                if (!state.strictQuota) {
                    state.remainingQuota--;
                }
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }

        CompoundTag argTag = null;
        if (plan.withMcId() != null) {
            CompoundTag withRoot = plan.sameStorage() ? condRoot : storage.get(plan.withMcId());
            Tag raw;
            if (plan.withPath().isEmpty()) {
                raw = (withRoot != null) ? withRoot : new CompoundTag();
            } else {
                raw = (withRoot != null) ? NbtRuntimeOps.readMcTagPath(execLevel, withRoot, plan.withPath()) : null;
            }
            if (!(raw instanceof CompoundTag argCmp)) {
                if (state.baseSource instanceof CommandSourceStack base && !base.isSilent()) {
                    executeUncachedCommand(state, execLevel, rawCmd);
                    state.invalidateBlockCache();
                    return;
                }
                if (!state.strictQuota) {
                    state.remainingQuota--;
                }
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            argTag = plan.fnTarget().isTag() ? argCmp.copy() : argCmp;
        }

        if (!state.strictQuota) {
            state.remainingQuota--;
        }
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        dispatchResolvedFunction(state, execLevel, plan.fnTarget(), argTag);
        state.invalidateBlockCache();
    }

    private static void executeMacroCommandWithPic(
            JitExecState state, ServerLevel execLevel, LinkedMacroSlot linked, @Nullable String rawCmd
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
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        long epoch = caches.cacheEpoch.get();
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, server, caches);
        Object permKey = (state != null && state.cachedEffectivePermSource == permSrc)
                ? state.cachedEffectivePermKey
                : (permSrc != null ? DEFAULT_UNPACKER.permissionCacheKey(permSrc) : null);

        MacroCmdPicEntry hit = lookupMacroCmdPic(linked, cmd, permKey, epoch);
        if (hit != null) {
            if (hit.directPlan() != null) {
                executeDirectMacroFunctionPlan(state, execLevel, hit.directPlan(), cmd);
                return;
            }
            if (hit.cachedEntry() != null) {
                executeCachedEntry(state, execLevel, hit.cachedEntry());
                if (!hit.cachedEntry().preservesBlockSectionCache) {
                    state.invalidateBlockCache();
                }
                return;
            }
        }

        if (ServerJitManager.resolve(state, execLevel) != null) {
            MacroDirectFunctionPlan directPlan = tryParseDirectMacroFunctionPlan(cmd, permSrc, caches);
            if (directPlan != null) {
                if (cmd.length() <= MACRO_CMD_PIC_MAX_CMD_LEN) {
                    recordMacroCmdPic(linked, new MacroCmdPicEntry(cmd, permKey, epoch, directPlan, null));
                }
                executeDirectMacroFunctionPlan(state, execLevel, directPlan, cmd);
                return;
            }
        }

        ContextChain<CommandSourceStack> chain = permSrc != null
                ? parseCommandChainForSource(server.getCommands().getDispatcher(), permSrc, cmd)
                : null;
        if (chain == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CachedCommandEntry entry = new CachedCommandEntry(cmd, chain, permKey, null);
        if (cmd.length() <= MACRO_CMD_PIC_MAX_CMD_LEN) {
            recordMacroCmdPic(linked, new MacroCmdPicEntry(cmd, permKey, epoch, null, entry));
        }
        executeCachedEntry(state, execLevel, entry);
        if (!entry.preservesBlockSectionCache) {
            state.invalidateBlockCache();
        }
    }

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
        if (normalized == null || isSingleBareMacroVar(normalized)) {
            return false;
        }

        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MinecraftServer server = execLevel.getServer();
        ServerJitManager mgr = ServerJitManager.resolve(state, execLevel);

        // Resolve effective permission source (honors function-permission-level & never escalates restricted callers)
        CommandSourceStack permSource = resolveEffectiveCommandParseSource(state, server);
        if (permSource == null) {
            if (state != null && state.baseSource instanceof CommandSourceStack base) {
                permSource = base;
            } else if (server.getFunctions() != null) {
                permSource = server.getFunctions().getGameLoopSender();
            }
        }
        if (permSource == null) {
            return false;
        }

        List<String> safeFnParams = fnParams != null ? fnParams : List.of();
        Tier4FusedMacroLine<CommandSourceStack> tier4Line = null;
        long ep = caches.cacheEpoch.get();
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
                Mc121ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : DEFAULT_UNPACKER;
                BrigadierIncrementalMacroEngine<CommandSourceStack> engine =
                        caches.getOrCreatePackratEngine(dispatcher, unpacker);
                tier4Line = caches.packratTier4Lines.computeIfAbsent(lineKey, cacheKey -> {
                    try {
                        StringTemplateParser.ParsedTemplate parsedTpl = StringTemplateParser.parse(finalNormalized);
                        if (mgr != null) {
                            return mgr.createTier4FusedMacroLine(engine, parsedTpl, safeFnParams);
                        }
                        return new Tier4FusedMacroLine<>(
                                engine,
                                parsedTpl,
                                safeFnParams,
                                BrigadierToIrLifter.LiftOptions.DEFAULT,
                                null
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

            // A4 Bimodal Direct Fallback: once discovery ends, drop Tier-2 Packrat and release MemoTable
            // so misses fall straight through to StringTemplate -> Vanilla parse -> Battle C2!
            if (!tier4Line.needsDiscovery(permSource)) {
                tier4Line.releaseFallbackState(permSource);
                return false;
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

    /**
     * Executes the already-parsed {@link ContextChain}s returned by
     * {@link com.mcfjit.jit.macro.Tier4FusedMacroFunction#instantiateAndLearnFromRawArgs}
     * directly via Battle C2 direct-leaf + shared {@link ExecutionContext}, avoiding duplicate
     * warmup parsing and eliminating throwaway per-line {@link Tier4FusedMacroLine} compilations.
     */
    static void executeLearnedTier4Chains(
            JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            List<ContextChain<CommandSourceStack>> chains
    ) {
        Object savedMatLevel = state.matLevel;
        Object savedMatExec = state.matExecutor;
        double savedMatX = state.matX;
        double savedMatY = state.matY;
        double savedMatZ = state.matZ;
        float savedMatYaw = state.matYaw;
        float savedMatPitch = state.matPitch;
        int savedMatAnchor = state.matAnchor;
        boolean savedStrictQuota = state.strictQuota;
        state.strictQuota = false;
        try {
            for (int i = 0, n = chains.size(); i < n; i++) {
                if (state.hasReturned || state.remainingQuota <= 0) {
                    break;
                }
                state.matLevel = level;
                state.matExecutor = exec;
                state.matX = x;
                state.matY = y;
                state.matZ = z;
                state.matYaw = yaw;
                state.matPitch = pitch;
                state.matAnchor = ctxFlags;
                ContextChain<CommandSourceStack> chain = chains.get(i);
                String rawInput = chain.getTopContext() != null && chain.getTopContext().getInput() != null
                        ? trimOptionalPrefix(chain.getTopContext().getInput().trim())
                        : "";
                if (!tryExecuteDirectLeafChain(state, level, chain, rawInput)) {
                    executeContextChainOnSharedCtx(state, level, rawInput, chain);
                }
            }
        } finally {
            state.matLevel = savedMatLevel;
            state.matExecutor = savedMatExec;
            state.matX = savedMatX;
            state.matY = savedMatY;
            state.matZ = savedMatZ;
            state.matYaw = savedMatYaw;
            state.matPitch = savedMatPitch;
            state.matAnchor = savedMatAnchor;
            state.strictQuota = savedStrictQuota;
            state.invalidateCssCache();
            state.invalidateBlockCache();
        }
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
        CommandSourceStack parseSrc = server != null ? resolveEffectiveCommandParseSource(state, server) : null;
        Object permKey = parseSrc != null ? DEFAULT_UNPACKER.permissionCacheKey(parseSrc) : null;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        CachedCommandEntry entry = caches.cmdSlotCache.get(slot);
        if (entry == null || !Objects.equals(entry.permKey, permKey)) {
            entry = lookupOrParseCommand(state, server, cmd, false);
            if (entry != null && caches.cmdSlotCache.get(slot) == null) {
                caches.cmdSlotCache.put(slot, entry);
            }
        }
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
            executeDirectLeaf(state, execLevel, entry.directLeafCmd, entry.directTopCtx,
                    entry.mayMutateCss, entry.allowMutableCss, null, entry.directNativeLeaf, entry, false);
            return;
        }
        if (entry.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, entry.directLeafCmd, entry.directTopCtx,
                    entry.trimmedCmd, entry.chain, null, entry.allowMutableCss, entry.directNativeLeaf, entry, false);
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
        String root = firstCommandToken(trimmedCmd);
        boolean allowMutableCss = isMutableCssSafeRoot(root);
        if (leafMode == LEAF_SAFE) {
            boolean mayMutateCss = "team".equals(root) || "data".equals(root);
            executeDirectLeaf(state, execLevel, cmd, top, mayMutateCss, allowMutableCss, null, null, null, false);
            return true;
        }
        executeWatermarkDirectLeaf(state, execLevel, cmd, top, trimmedCmd, chain, null, allowMutableCss, null, null, false);
        return true;
    }

    private static CommandSourceStack acquireLeafSafeCss(
            JitExecState state, ServerLevel execLevel, @Nullable Entity exec, boolean allowMutableCss
    ) {
        if (!allowMutableCss) {
            return getOrMaterializeDirectCss(state, execLevel, exec);
        }
        MutableCssView view;
        if (state.mutableCssView instanceof MutableCssView existing && !existing.isFrozen()) {
            view = existing;
        } else {
            view = new MutableCssView();
            state.mutableCssView = view;
        }
        CommandSourceStack base = state.baseSource instanceof CommandSourceStack b ? b : null;
        view.update(
                base, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor,
                CommandResultCallback.EMPTY);
        return view;
    }

    private static void executeDirectLeaf(
            JitExecState state,
            ServerLevel execLevel,
            Command<CommandSourceStack> leafCmd,
            CommandContext<CommandSourceStack> topCtx,
            boolean mayMutateCss,
            boolean allowMutableCss,
            @Nullable LinkedVanillaAction linkedAction,
            @Nullable DirectNativeLeaf directNativeLeaf,
            @Nullable PermCheckCache permCache,
            boolean permAlreadyChecked
    ) {
        executeDirectLeaf(state, execLevel, leafCmd, topCtx, mayMutateCss, allowMutableCss,
                linkedAction, directNativeLeaf, null, permCache, permAlreadyChecked);
    }

    private static void executeDirectLeaf(
            JitExecState state,
            ServerLevel execLevel,
            Command<CommandSourceStack> leafCmd,
            CommandContext<CommandSourceStack> topCtx,
            boolean mayMutateCss,
            boolean allowMutableCss,
            @Nullable LinkedVanillaAction linkedAction,
            @Nullable DirectNativeLeaf directNativeLeaf,
            @Nullable BlueprintNativeLeaf blueprintNativeLeaf,
            @Nullable PermCheckCache permCache,
            boolean permAlreadyChecked
    ) {
        if (!state.strictQuota) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
        }
        CommandSourceStack css = acquireLeafSafeCss(state, execLevel, (Entity) state.matExecutor, allowMutableCss);
        if (!permAlreadyChecked) {
            MinecraftServer srv = execLevel != null ? execLevel.getServer() : css.getServer();
            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
            CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, caches);
            CommandSourceStack effPerm = permSrc != null ? permSrc : css;
            if (permCache == null || permCache.getLastAllowedPermSrc() != effPerm) {
                if (!canUseAllNodes(topCtx, effPerm)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                if (permCache != null && isCachedFnCompSingleton(caches, effPerm)) {
                    permCache.setLastAllowedPermSrc(effPerm);
                }
            }
        }
        MutableCssView mutableView = css instanceof MutableCssView mv ? mv : null;
        if (mutableView != null) {
            mutableView.freeze();
        }
        try {
            if (directNativeLeaf != null && directNativeLeaf.tryExecuteSilent(state, execLevel, css)) {
                return;
            }
            if (blueprintNativeLeaf != null && blueprintNativeLeaf.tryExecuteSilent(state, execLevel, css, topCtx)) {
                return;
            }
            CommandContext<CommandSourceStack> bound;
            if (linkedAction != null) {
                CommandContext<CommandSourceStack> cached = linkedAction.cachedBoundCtx;
                if (cached != null && linkedAction.lastBoundCss == css && cached.getSource() == css) {
                    bound = cached;
                } else {
                    bound = topCtx.getSource() == css ? topCtx : topCtx.copyFor(css);
                    if (mutableView != null && !mayMutateCss && linkedAction.leafMode == LEAF_SAFE) {
                        linkedAction.cachedBoundCtx = bound;
                        linkedAction.lastBoundCss = css;
                    }
                }
            } else {
                bound = topCtx.getSource() == css ? topCtx : topCtx.copyFor(css);
            }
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
            if (mutableView != null) {
                mutableView.unfreeze();
            }
            if (mayMutateCss) {
                state.invalidateCssCache();
            }
        }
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
            boolean allowMutableCss,
            @Nullable DirectNativeLeaf directNativeLeaf,
            @Nullable PermCheckCache permCache,
            boolean permAlreadyChecked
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
            } else {
                executeContextChainOnSharedCtx(state, execLevel, trimmedCmd, new ContextChain<>(List.of(), topCtx));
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

        if (!permAlreadyChecked) {
            MinecraftServer srv = execLevel != null ? execLevel.getServer()
                    : (state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
            CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, caches);
            CommandSourceStack effPerm = permSrc != null
                    ? permSrc
                    : (state.baseSource instanceof CommandSourceStack b
                            ? b : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor));
            if (permCache == null || permCache.getLastAllowedPermSrc() != effPerm) {
                if (!canUseAllNodes(topCtx, effPerm)) {
                    if (mountedHere) {
                        tl.set(prevMounted);
                    }
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                if (permCache != null && isCachedFnCompSingleton(caches, effPerm)) {
                    permCache.setLastAllowedPermSrc(effPerm);
                }
            }
        }

        MutableCssView pooledView = null;
        int savedViewDepth = state.mutableCssDepth;
        CommandSourceStack css;
        if (allowMutableCss && savedViewDepth >= 0 && savedViewDepth < MUTABLE_CSS_POOL_SIZE) {
            Object[] pool = state.mutableCssPool;
            if (pool == null) {
                pool = new Object[MUTABLE_CSS_POOL_SIZE];
                state.mutableCssPool = pool;
            }
            Object slot = pool[savedViewDepth];
            if (slot instanceof MutableCssView existing && !existing.isFrozen()) {
                pooledView = existing;
            } else {
                pooledView = new MutableCssView();
                pool[savedViewDepth] = pooledView;
            }
            CommandSourceStack base = state.baseSource instanceof CommandSourceStack b ? b : null;
            pooledView.update(
                    base, execLevel, (Entity) state.matExecutor,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor,
                    CommandResultCallback.EMPTY);
            pooledView.freeze();
            state.mutableCssDepth = savedViewDepth + 1;
            css = pooledView;
        } else {
            css = getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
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
            if (directNativeLeaf != null && directNativeLeaf.tryExecuteSilent(state, execLevel, css)) {
                // Fall through cleanly to finally (watermark drain + css scrub).
            } else {
                CommandContext<CommandSourceStack> bound = topCtx.getSource() == css ? topCtx : topCtx.copyFor(css);
                int result = leafCmd.run(bound);
                state.lastSuccess = true;
                state.lastResult = result;
            }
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
                if (pooledView != null) {
                    pooledView.scrub();
                    state.mutableCssDepth = savedViewDepth;
                }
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
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        return materializeFromBase(base, level, exec, x, y, z, yaw, pitch, anchorFlags, callback);
    }

    static CommandSourceStack materializeFromBase(
            @Nullable CommandSourceStack rawBase,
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
        CommandSourceStack base = (rawBase instanceof MutableCssView mv) ? mv.materializeImmutableSnapshot() : rawBase;

        if (base != null) {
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

    @Nullable
    static CommandSource readSourceReflective(CommandSourceStack css) {
        Field f = CSS_SOURCE_FIELD;
        if (f == null || css == null) return null;
        try {
            return (CommandSource) f.get(css);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }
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

    // =========================================================================
    // Stage 3C.3: Dynamic `execute positioned $(pos)` / `rotated $(rot)` Bridge
    // =========================================================================

    @Nullable
    public static Object evalParsedPos(
            @Nullable JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchor,
            @Nullable Object coordsObj
    ) {
        if (!(coordsObj instanceof Coordinates coords)) {
            return null;
        }
        if (coords instanceof WorldCoordinates wc) {
            WorldCoordinate wx = Mc121ArgUnpacker.getWorldCoordAxis(wc, 0);
            WorldCoordinate wy = Mc121ArgUnpacker.getWorldCoordAxis(wc, 1);
            WorldCoordinate wz = Mc121ArgUnpacker.getWorldCoordAxis(wc, 2);
            if (wx != null && wy != null && wz != null) {
                return new Vec3(wx.get(x), wy.get(y), wz.get(z));
            }
        }
        MutableCssView view = borrowEvalView(state);
        boolean temporary = (state == null || view != state.mutableCssView);
        try {
            CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
            view.update(base, level, exec, x, y, z, yaw, pitch, anchor, CommandResultCallback.EMPTY);
            return coords.getPosition(view);
        } finally {
            if (temporary) {
                view.scrub();
            }
        }
    }

    public static double vec3X(@Nullable Object vecObj) {
        return vecObj instanceof Vec3 v ? v.x : 0.0;
    }

    public static double vec3Y(@Nullable Object vecObj) {
        return vecObj instanceof Vec3 v ? v.y : 0.0;
    }

    public static double vec3Z(@Nullable Object vecObj) {
        return vecObj instanceof Vec3 v ? v.z : 0.0;
    }

    @Nullable
    public static Object evalParsedRot(
            @Nullable JitExecState state,
            ServerLevel level,
            float yaw, float pitch,
            @Nullable Object rotObj
    ) {
        if (!(rotObj instanceof Coordinates coords)) {
            return null;
        }
        if (coords instanceof WorldCoordinates wc) {
            WorldCoordinate wpitch = Mc121ArgUnpacker.getWorldCoordAxis(wc, 0);
            WorldCoordinate wyaw = Mc121ArgUnpacker.getWorldCoordAxis(wc, 1);
            if (wpitch != null && wyaw != null) {
                return new Vec2((float) wpitch.get(pitch), (float) wyaw.get(yaw));
            }
        }
        MutableCssView view = borrowEvalView(state);
        boolean temporary = (state == null || view != state.mutableCssView);
        try {
            CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
            view.update(base, level, null, 0.0, 0.0, 0.0, yaw, pitch, 0, CommandResultCallback.EMPTY);
            return coords.getRotation(view);
        } finally {
            if (temporary) {
                view.scrub();
            }
        }
    }

    public static float rotYaw(@Nullable Object rotObj) {
        return rotObj instanceof Vec2 v ? v.y : 0.0f;
    }

    public static float rotPitch(@Nullable Object rotObj) {
        return rotObj instanceof Vec2 v ? v.x : 0.0f;
    }

    private static MutableCssView borrowEvalView(@Nullable JitExecState state) {
        if (state != null) {
            if (state.mutableCssView instanceof MutableCssView existing) {
                return existing.isFrozen() ? new MutableCssView() : existing;
            }
            MutableCssView created = new MutableCssView();
            state.mutableCssView = created;
            return created;
        }
        return new MutableCssView();
    }
}
