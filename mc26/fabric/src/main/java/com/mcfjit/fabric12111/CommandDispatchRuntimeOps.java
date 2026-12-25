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
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSigningContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.FunctionInstantiationException;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.LootModifierArgument;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
//? } else {
//import com.mojang.brigadier.ParseResults;
//import net.minecraft.commands.Commands;
//import net.minecraft.commands.arguments.ResourceOrIdArgument;
//import net.minecraft.resources.ResourceKey;
//? }
//? if >=26.3 {
import net.minecraft.commands.arguments.SlotSourceArgument;
import net.minecraft.world.inventory.SlotRanges;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.resources.Identifier;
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
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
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
import java.util.function.Predicate;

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
 *   <li>Packrat Tier-4 fused macro dispatch + bounded LRU fallback caches</li>
 * </ul>
 */
public final class CommandDispatchRuntimeOps {

    static final int LEAF_NONE = DirectLeafCommandPolicy.LEAF_NONE;
    static final int LEAF_SAFE = DirectLeafCommandPolicy.LEAF_SAFE;
    static final int LEAF_WATERMARK = DirectLeafCommandPolicy.LEAF_WATERMARK;

    /** Depth-indexed {@link MutableCssView} pool capacity for reentrant {@code LEAF_WATERMARK} commands. */
    static final int MUTABLE_CSS_POOL_SIZE = DirectLeafCommandPolicy.MUTABLE_CSS_POOL_SIZE;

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
            return la.meta.preservesBlockSectionCache;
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
     * Zero-exception native executor for high-frequency silent RPG leaf commands
     * ({@code attribute modifier remove}, {@code bossbar set ... players},
     * {@code effect clear}, {@code particle}). Runs ONLY when {@code css.isSilent()} so
     * non-silent callers receive 100% exact Vanilla feedback/failure messages.
     */
    @FunctionalInterface
    interface DirectNativeLeaf {
        boolean tryExecuteSilent(JitExecState state, ServerLevel execLevel, CommandSourceStack css);
    }

    @FunctionalInterface
    interface BlueprintNativeLeaf {
        boolean tryExecuteSilent(
                JitExecState state,
                ServerLevel execLevel,
                CommandSourceStack css,
                CommandContext<CommandSourceStack> leafCtx
        );
    }

    static boolean allowSelectors(CommandSourceStack css) {
        //? if >=26.4 {
        return css.permissions().hasPermission(Permissions.COMMANDS_ENTITY_SELECTORS);
        //? } else {
        //return EntitySelectorParser.allowSelectors(css);
        //? }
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
        //? if >=26.4 {
        ValidationWrapper<LootItemFunction> wrapper = LootModifierArgument.getLootModifier(top, argName);
        if (wrapper == null) return null;
        return css -> {
            try {
                Holder<LootItemFunction> h = wrapper.validateAndGet(LootContextParamSets.COMMAND_MODIFIER);
                return h != null ? h.value() : null;
            } catch (CommandSyntaxException ex) {
                return null;
            }
        };
        //? } else {
        //Holder<LootItemFunction> holder = ResourceOrIdArgument.getLootModifier(top, argName);
        //if (holder == null) return null;
        //LootItemFunction fn = holder.value();
        //return css -> fn;
        //? }
    }

    //? if >=26.3 {
    private static int tryExtractSingleSlotId(CommandContext<CommandSourceStack> top, String argName) {
        var res = SlotSourceArgument.getSlotSource(top, argName);
        if (res == null) return Integer.MIN_VALUE;
        //? if >=26.4 {
        var srOpt = res.originalSlotRange();
        if (srOpt.isPresent()) {
            var slots = srOpt.get().slots();
            return slots.size() == 1 ? slots.getInt(0) : Integer.MIN_VALUE;
        }
        //? }
        var nameOpt = res.name();
        if (nameOpt.isEmpty()) return Integer.MIN_VALUE;
        var range = SlotRanges.nameToIds(nameOpt.get());
        if (range == null || range.slots().size() != 1) return Integer.MIN_VALUE;
        return range.slots().getInt(0);
    }
    //? }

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
            if (sa != null && sa.set(stack.copy())) {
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

    @Nullable
    private static DirectNativeLeaf tryBuildDirectNativeLeaf(
            String root, String trimmedCmd, @Nullable CommandContext<CommandSourceStack> top
    ) {
        if (top == null || trimmedCmd == null) return null;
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
                if ("modifier".equals(sub) && n >= 6) {
                    String modOp = nodes.get(4).getNode().getName();
                    if (n == 6 && "remove".equals(modOp)) {
                        FastLeafSelector targetSel = FastLeafSelector.bind(
                                top, nodes, 1, top.getArgument("target", EntitySelector.class));
                        Holder<Attribute> attr = ResourceArgument.getAttribute(top, "attribute");
                        Identifier modId = top.getArgument("id", Identifier.class);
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
                        Identifier modId = top.getArgument("id", Identifier.class);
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
                        Identifier modId = top.getArgument("id", Identifier.class);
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
                    //? if >=26.3 {
                    boolean dryRun = maxCount == 0;
                    //? }
                    int total = 0;
                    if (targetsSel == null) {
                        if (!(css.getEntity() instanceof ServerPlayer sp)) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        //? if >=26.3 {
                        total = sp.getInventory().clearOrCountMatchingItems(
                                itemPred, dryRun, maxCount, sp.inventoryMenu.getCraftSlots());
                        if (!dryRun) {
                            sp.containerMenu.broadcastChanges();
                            sp.inventoryMenu.slotsChanged(sp.getInventory());
                        }
                        //? } else {
                        //total = sp.getInventory().clearOrCountMatchingItems(
                        //        itemPred, maxCount, sp.inventoryMenu.getCraftSlots());
                        //sp.containerMenu.broadcastChanges();
                        //sp.inventoryMenu.slotsChanged(sp.getInventory());
                        //? }
                    } else {
                        List<ServerPlayer> players = targetsSel.findPlayers(execLevel, css);
                        if (players == null || players.isEmpty()) {
                            state.lastSuccess = false;
                            state.lastResult = 0;
                            return true;
                        }
                        for (int i = 0, sz = players.size(); i < sz; i++) {
                            ServerPlayer sp = players.get(i);
                            //? if >=26.3 {
                            total += sp.getInventory().clearOrCountMatchingItems(
                                    itemPred, dryRun, maxCount, sp.inventoryMenu.getCraftSlots());
                            if (!dryRun) {
                                sp.containerMenu.broadcastChanges();
                                sp.inventoryMenu.slotsChanged(sp.getInventory());
                            }
                            //? } else {
                            //total += sp.getInventory().clearOrCountMatchingItems(
                            //        itemPred, maxCount, sp.inventoryMenu.getCraftSlots());
                            //sp.containerMenu.broadcastChanges();
                            //sp.inventoryMenu.slotsChanged(sp.getInventory());
                            //? }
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
                Identifier barId = top.getArgument("id", Identifier.class);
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
            if ("effect".equals(root) && (n == 3 || n == 4)
                    && "clear".equals(nodes.get(1).getNode().getName())) {
                FastLeafSelector targetsSel = FastLeafSelector.bind(
                        top, nodes, 2, top.getArgument("targets", EntitySelector.class));
                Holder<MobEffect> effect = null;
                if (n == 4) {
                    //? if >=26.4 {
                    var res = ResourceOrTagArgument.getResourceOrTag(top, "effect", Registries.MOB_EFFECT);
                    effect = res.unwrap().left().orElse(null);
                    if (effect == null) return null;
                    //? } else {
                    //effect = ResourceArgument.getMobEffect(top, "effect");
                    //? }
                }
                final Holder<MobEffect> finalEffect = effect;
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
                            boolean ok = (finalEffect == null)
                                    ? living.removeAllEffects()
                                    : living.removeEffect(finalEffect);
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
                //? if >=26.4 {
                var res = ResourceOrTagArgument.getResourceOrTag(top, "effect", Registries.MOB_EFFECT);
                Holder<MobEffect> effect = res.unwrap().left().orElse(null);
                if (effect == null) return null;
                //? } else {
                //Holder<MobEffect> effect = ResourceArgument.getMobEffect(top, "effect");
                //? }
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
                //? if >=26.3 {
                boolean inst = effect.value().isInstantaneous();
                //? } else {
                //boolean inst = effect.value().isInstantenous();
                //? }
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
                            MobEffectInstance mei = new MobEffectInstance(effect, ticks, amplifier, false, showParticles);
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
                Identifier sound = n == 4 ? top.getArgument("sound", Identifier.class) : null;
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
                //? if >=26.4 {
                Holder.Reference<Advancement> advRef = ResourceArgument.getAdvancement(top, "advancement");
                Identifier advId = advRef.key().identifier();
                //? } else {
                //ResourceKey<?> advKey = top.getArgument("advancement", ResourceKey.class);
                //Identifier advId = advKey.identifier();
                //? }
                String criterion = n == 6 ? top.getArgument("criterion", String.class) : null;
                return (state, execLevel, css) -> {
                    if (!css.isSilent() || css.getServer() == null) return false;
                    AdvancementHolder holder = css.getServer().getAdvancements().get(advId);
                    //? if >=26.4 {
                    if (holder == null) {
                        holder = AdvancementHolder.wrap(advRef);
                    }
                    //? }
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
                        if (execLevel.sendParticles(player, particle, force, false,
                                pos.x, pos.y, pos.z, count, delta.x, delta.y, delta.z, speed)) {
                            sent++;
                        }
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
            // Unexpected argument shape -> fall back cleanly to Vanilla command lambda.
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
        //? if >=26.3 {
        Coordinates targetPos = targetBlock ? top.getArgument("target", Coordinates.class) : null;
        FastLeafSelector targetSel = targetBlock ? null : FastLeafSelector.bind(
                top, nodes, 3, top.getArgument("target", EntitySelector.class));
        int targetSlot = tryExtractSingleSlotId(top, "slots");
        if (targetSlot == Integer.MIN_VALUE) return null;
        //? } else {
        //Coordinates targetPos = targetBlock ? top.getArgument("pos", Coordinates.class) : null;
        //FastLeafSelector targetSel = targetBlock ? null : FastLeafSelector.bind(
        //        top, nodes, 3, top.getArgument("targets", EntitySelector.class));
        //int targetSlot = top.getArgument("slot", Integer.class);
        //? }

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
                    if (sa == null) continue;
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
                int itemCount = n == 8 ? top.getArgument("count", Integer.class) : 1;
                return (state, execLevel, css) -> {
                    if (!css.isSilent()) return false;
                    ItemStack stack;
                    try {
                        stack = itemInput.createItemStack(itemCount);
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
                EntitySelector rawSrcSel = srcBlock ? null : top.getArgument("source", EntitySelector.class);
                //? if >=26.3 {
                if (!srcBlock && rawSrcSel.getMaxResults() > 1) return null;
                int srcSlot = tryExtractSingleSlotId(top, "sourceSlots");
                if (srcSlot == Integer.MIN_VALUE) return null;
                //? } else {
                //int srcSlot = top.getArgument("sourceSlot", Integer.class);
                //? }
                FastLeafSelector srcSel = srcBlock ? null : FastLeafSelector.bind(top, nodes, 7, rawSrcSel);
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
                        if (ssa == null) {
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
        Identifier targetId = top.getArgument("target", Identifier.class);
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
                Identifier srcId = top.getArgument("source", Identifier.class);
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
            sampleCtx.getArgument("target", Identifier.class);
            String sub = nodes.get(1).getNode().getName();
            if ("get".equals(sub)) {
                if (n == 4) {
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", Identifier.class),
                                    null, false, 1.0);
                }
                if (n == 5) {
                    sampleCtx.getArgument("path", NbtPathArgument.NbtPath.class);
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", Identifier.class),
                                    ctx.getArgument("path", NbtPathArgument.NbtPath.class),
                                    false, 1.0);
                }
                if (n == 6) {
                    sampleCtx.getArgument("path", NbtPathArgument.NbtPath.class);
                    sampleCtx.getArgument("scale", Double.class);
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageGet(
                                    state, execLevel,
                                    ctx.getArgument("target", Identifier.class),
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
                                ctx.getArgument("target", Identifier.class),
                                ctx.getArgument("path", NbtPathArgument.NbtPath.class));
            }
            if ("merge".equals(sub) && n == 5) {
                sampleCtx.getArgument("nbt", CompoundTag.class);
                return (state, execLevel, css, ctx) -> css.isSilent()
                        && NbtRuntimeOps.executeSilentStorageMerge(
                                state, execLevel,
                                ctx.getArgument("target", Identifier.class),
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
                                    ctx.getArgument("target", Identifier.class),
                                    ctx.getArgument("targetPath", NbtPathArgument.NbtPath.class),
                                    op,
                                    hasIdx ? ctx.getArgument("index", Integer.class) : 0,
                                    ctx.getArgument("value", Tag.class),
                                    null, null);
                }
                if ((n == srcStart + 3 || n == srcStart + 4)
                        && "from".equals(nodes.get(srcStart).getNode().getName())
                        && "storage".equals(nodes.get(srcStart + 1).getNode().getName())) {
                    sampleCtx.getArgument("source", Identifier.class);
                    boolean hasSrcPath = n == srcStart + 4;
                    if (hasSrcPath) {
                        sampleCtx.getArgument("sourcePath", NbtPathArgument.NbtPath.class);
                    }
                    return (state, execLevel, css, ctx) -> css.isSilent()
                            && NbtRuntimeOps.executeSilentStorageModify(
                                    state, execLevel,
                                    ctx.getArgument("target", Identifier.class),
                                    ctx.getArgument("targetPath", NbtPathArgument.NbtPath.class),
                                    op,
                                    hasIdx ? ctx.getArgument("index", Integer.class) : 0,
                                    null,
                                    ctx.getArgument("source", Identifier.class),
                                    hasSrcPath ? ctx.getArgument("sourcePath", NbtPathArgument.NbtPath.class) : null);
                }
            }
        } catch (Throwable ignored) {
            // Unexpected or modded argument shape -> fall back cleanly to Vanilla command lambda.
        }
        return null;
    }

    static final class CachedActionMeta {
        final String trimmedCmd;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        @Nullable final DirectNativeLeaf directNativeLeaf;
        final int leafMode;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;
        final boolean allowMutableCss;
        final boolean preservesBlockSectionCache;

        CachedActionMeta(String trimmedCmd, @Nullable ContextChain<CommandSourceStack> chain) {
            this.trimmedCmd = trimmedCmd;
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
    }

    /** Pre-linked compile-time metadata for plain {@link VanillaCommandPayload} (zero per-call trim/lookup!). */
    static final class LinkedVanillaAction implements PermCheckCache {
        final String trimmedCmd;
        @Nullable final UnboundEntryAction<CommandSourceStack> origUnboundAction;
        @Nullable final ContextChain<CommandSourceStack> chain;
        final CachedActionMeta meta;
        volatile CommandSourceStack lastAllowedPermSrc;
        volatile CommandSourceStack lastBoundCss;
        volatile CommandContext<CommandSourceStack> cachedBoundCtx;

        @SuppressWarnings("unchecked")
        LinkedVanillaAction(VanillaCommandPayload payload) {
            this.trimmedCmd = trimOptionalPrefix(payload.rawCommand().trim());
            this.origUnboundAction = payload.originalUnboundAction() instanceof UnboundEntryAction<?> rawAction
                    ? (UnboundEntryAction<CommandSourceStack>) rawAction : null;
            this.chain = payload.contextChainOrTemplate() instanceof ContextChain<?> cc
                    ? (ContextChain<CommandSourceStack>) cc : null;
            this.meta = new CachedActionMeta(this.trimmedCmd, this.chain);
        }

        @Nullable
        DirectNativeLeaf directNativeLeaf() {
            return this.meta.directNativeLeaf;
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
        final ParameterizedChainBlueprint<Object> blueprint;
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

        @SuppressWarnings({"unchecked", "rawtypes"})
        LinkedBlueprintAction(ParameterizedChainBlueprint<?> rawBlueprint) {
            this.blueprint = (ParameterizedChainBlueprint<Object>) rawBlueprint;
            this.trimmedCmd = trimOptionalPrefix(this.blueprint.trimmedSampleInput().trim());
            String root = firstCommandToken(this.trimmedCmd);
            this.isDataRoot = "data".equals(root);
            this.mayMutateCss = "team".equals(root) || this.isDataRoot;
            this.allowMutableCss = isMutableCssSafeRoot(root);
            this.preservesBlockSectionCache = isInPlaceBlockMutatorRoot(root);
            boolean singleStage = this.blueprint.isSingleExecuteStage();
            Command<CommandSourceStack> cmd = singleStage
                    ? (Command<CommandSourceStack>) (Command) this.blueprint.singleStageCommand() : null;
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

    record MacroDirectFunctionPlan(
            @Nullable Identifier condMcId,
            @Nullable CompiledPath condPath,
            boolean condUnless,
            ResolvedFunctionTarget fnTarget,
            @Nullable Identifier withMcId,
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
        volatile Tier4FusedMacroLine<Object> tier4Line;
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

    /** Lightweight zero-{@code HashMap} read-only {@link Map} view over {@code (List<String> names, Object[] args)}. */
    private static final class MacroParamMapView extends AbstractMap<String, Object> {
        private final List<String> names;
        private final Object[] args;

        MacroParamMapView(List<String> names, Object[] args) {
            this.names = names != null ? names : List.of();
            this.args = args;
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String k) || args == null) return null;
            int n = Math.min(names.size(), args.length);
            for (int i = 0; i < n; i++) {
                if (k.equals(names.get(i))) {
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
            return args == null ? 0 : Math.min(names.size(), args.length);
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            int n = size();
            if (n == 0) return Set.of();
            Set<Entry<String, Object>> set = new LinkedHashSet<>(n);
            for (int i = 0; i < n; i++) {
                if (args[i] != null) {
                    set.add(new SimpleImmutableEntry<>(names.get(i), args[i]));
                }
            }
            return set;
        }
    }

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
        final CachedActionMeta meta;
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
            this.meta = new CachedActionMeta(trimmedCmd, chain);
            this.permKey = permKey;
            this.nextPerm = nextPerm;
        }

        @Nullable
        DirectNativeLeaf directNativeLeaf() {
            return this.meta.directNativeLeaf;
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
            if (invalidatesBlockCache && !preservesBlockSectionCache(actionObj)) {
                state.invalidateBlockCache();
            }
        }
    }

    private static void executeLinkedVanillaAction(
            JitExecState state, ServerLevel execLevel, LinkedVanillaAction la
    ) {
        if (la.meta.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, la.meta.directLeafCmd, la.meta.directTopCtx,
                    la.meta.mayMutateCss, la.meta.allowMutableCss, la, la.meta.directNativeLeaf, la, false);
            return;
        }
        if (la.meta.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, la.meta.directLeafCmd, la.meta.directTopCtx,
                    la.trimmedCmd, la.chain, la.origUnboundAction, la.meta.allowMutableCss, la.meta.directNativeLeaf, la, false);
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
            CommandSourceStack compiled = null;
            if (base != null) {
                compiled = fnPerms != null ? base.withPermission(fnPerms) : base;
            }
            if (caches != null && compiled != null) {
                caches.cachedFnComp = new ServerRuntimeCaches.CachedFnComp(fns, fnPerms, compiled);
            }
            return compiled;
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
     * honors {@code function-permission-level} (0/1 restricts even op/gameloop callers; 3/4 permits
     * admin/owner commands in functions) and never escalates a restricted caller below gamemaster level.
     */
    @Nullable
    static CommandSourceStack resolveEffectiveCommandParseSource(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server,
            @Nullable CommandSourceStack fallbackBase
    ) {
        return resolveEffectiveCommandParseSource(state, server, fallbackBase, ServerRuntimeCaches.forServerOrNull(server));
    }

    @Nullable
    static CommandSourceStack resolveEffectiveCommandParseSource(
            @Nullable JitExecState state,
            @Nullable MinecraftServer server,
            @Nullable CommandSourceStack fallbackBase,
            @Nullable ServerRuntimeCaches caches
    ) {
        CommandSourceStack fnComp = createFunctionCompileSource(server, caches);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b)
                ? b : fallbackBase;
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
            state.cachedEffectivePermKey = (eff != null) ? Mc26ArgUnpacker.DEFAULT.permissionCacheKey(eff) : null;
        }
        return eff;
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
     * Packrat Tier-4 {@link ParameterizedChainBlueprint} execution hook (with safe single-call
     * uncached Vanilla {@link StringTemplateParser} fallback for any raw template payload).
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
        boolean preservedBlockCache = false;
        try {
            if (templateObj == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            ServerLevel execLevel = resolveMaterializedLevel(state, level);
            List<String> fnParams = fnParamNamesObj instanceof List<?> l ? (List<String>) l : List.of();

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

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void executeLinkedBlueprintAction(
            JitExecState state,
            ServerLevel execLevel,
            LinkedBlueprintAction lba,
            Object[] macroArgs
    ) {
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
        MinecraftServer srv = execLevel != null ? execLevel.getServer()
                : (state.baseSource instanceof CommandSourceStack b ? b.getServer() : null);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, null, caches);
        CommandSourceStack effPerm = permSrc != null
                ? permSrc
                : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
        Object parseSource = toParseSource(mgr, execLevel, effPerm);
        if (parseSource == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (lba.lastAllowedPermSrc != effPerm) {
            if (!lba.blueprint.canUseAllNodes(parseSource)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            if (isCachedFnCompSingleton(caches, effPerm)) {
                lba.lastAllowedPermSrc = effPerm;
            }
        }
        if (lba.leafMode == LEAF_SAFE && lba.directLeafCmd != null) {
            CommandContext<CommandSourceStack> leafCtx = (CommandContext<CommandSourceStack>) (CommandContext)
                    lba.blueprint.instantiateLeafContext(parseSource, macroArgs, unpacker);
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
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (lba.leafMode == LEAF_WATERMARK && lba.directLeafCmd != null) {
            CommandContext<CommandSourceStack> leafCtx = (CommandContext<CommandSourceStack>) (CommandContext)
                    lba.blueprint.instantiateLeafContext(parseSource, macroArgs, unpacker);
            if (leafCtx == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            executeWatermarkDirectLeaf(state, execLevel, lba.directLeafCmd, leafCtx,
                    lba.trimmedCmd, null, null, lba.allowMutableCss, null, lba, true);
            if (mgr != null) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) (ContextChain<?>)
                lba.blueprint.instantiate(parseSource, macroArgs, unpacker);
        if (chain != null) {
            executeChainOnSharedContext(state, execLevel, lba.trimmedCmd, chain);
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
        String root = firstCommandToken(trimmedCmd);
        boolean allowMutableCss = isMutableCssSafeRoot(root);
        if (leafMode == LEAF_SAFE) {
            boolean mayMutateCss = "team".equals(root) || "data".equals(root);
            executeDirectLeaf(state, execLevel, cmd, top, mayMutateCss, allowMutableCss, null, null, null, false);
            return;
        }
        if (leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, cmd, top, trimmedCmd, chain, null, allowMutableCss, null, null, false);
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
            boolean shortCircuitReturn = state.returnRunTagCall;
            state.returnRunTagCall = false;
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
                    if (shortCircuitReturn) {
                        return;
                    }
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
            ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
            if (mgr != null) mgr.recordOpaqueFallback();
            invokeVanillaAction(state, level, rawTextObj, true);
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

    // ---- Phase 2 Domain 1: Value-Oriented Dynamic Function Micro-Ops ----

    record ResolvedFunctionTarget(ResourceId id, String rawId, boolean isTag) {}

    public static Object resolveFunctionTarget(ServerLevel level, Object targetObj) {
        if (level == null || targetObj == null) {
            return null;
        }
        if (targetObj instanceof ResolvedFunctionTarget rt) {
            return rt;
        }
        com.mcfjit.frontend.McArgUnpacker.ResourceRef ref = Mc26ArgUnpacker.DEFAULT.unpackResourceOrTag(targetObj);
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
                if (!EntityRuntimeOps.allowsSelectors(state, level)) return null;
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
                //? if >=26.4 {
                Vec3 v = new LocalCoordinates.XYZ(bp.x().value(), bp.y().value(), bp.z().value()).getPosition(css);
                //? } else {
                //Vec3 v = new LocalCoordinates(bp.x().value(), bp.y().value(), bp.z().value()).getPosition(css);
                //? }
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
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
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
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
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
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(mgr.caches(), desc, execLevel, exec,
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
        ServerJitManager mgr = ServerJitManager.resolveFromState(state, level);
        if (mgr == null) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = buildMacroCallCompound(mgr.caches(), desc, execLevel, exec,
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
            Entity ent = SelectorRuntimeOps.resolveEntityRef(desc.argEntityTarget(), execLevel, exec, x, y, z, callerArgs, callerParams);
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
        for (String k : src.keySet()) {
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
                argTag = boundNames.isEmpty() ? blockCmp : shallowCopyCompound(blockCmp);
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

    // ---- Packrat Tier-4 & Legacy Macro Line Dispatch ----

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

    private record PackratLineCacheKey(String normalizedTemplate, List<String> fnParams) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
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

        ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, execLevel);
        MinecraftServer server = execLevel.getServer();

        CommandSourceStack fallbackBase = (state != null && state.baseSource instanceof CommandSourceStack base)
                ? base
                : getOrMaterializeDirectCss(state, execLevel, state != null ? (Entity) state.matExecutor : null);
        CommandSourceStack permCss = resolveEffectiveCommandParseSource(state, server, fallbackBase);
        if (permCss == null) {
            permCss = fallbackBase;
        }
        Object parseSource;
        try {
            parseSource = toParseSource(mgr, execLevel, permCss);
        } catch (NullPointerException ignored) {
            return false;
        }
        if (parseSource == null) {
            return false;
        }

        List<String> safeFnParams = fnParams != null ? fnParams : List.of();
        Tier4FusedMacroLine<Object> tier4Line = null;
        long ep = caches.cacheEpoch.get();
        if (linked != null && linked.tier4Epoch == ep
                && (linked.tier4FnParams == safeFnParams || safeFnParams.equals(linked.tier4FnParams))) {
            tier4Line = linked.tier4Line;
        }
        if (tier4Line == null) {
            CommandDispatcher<?> dispatcher;
            try {
                dispatcher = Mc26FunctionLifter.extractLiveDispatcher(server);
            } catch (NullPointerException ignored) {
                return false;
            }
            if (dispatcher == null) {
                return false;
            }
            Mc26ArgUnpacker unpacker = mgr != null ? mgr.activeArgUnpacker() : Mc26ArgUnpacker.forLevel(execLevel);
            PackratLineCacheKey lineKey = new PackratLineCacheKey(normalized, safeFnParams);
            final String finalNormalized = normalized;
            tier4Line = caches.packratTier4Lines.get(lineKey);
            if (tier4Line == null) {
                BrigadierIncrementalMacroEngine<Object> engine =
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
            // Tier 4: Lock-free Phase-1 Guard ASM -> Phase-2 Native IR-ASM
            if (state != null && tier4Line.tryExecuteFused(
                    parseSource,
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
            if (!tier4Line.needsDiscovery(parseSource)) {
                tier4Line.releaseFallbackState(parseSource);
                return false;
            }

            // Tier 2 / 1 / 0: Single-parse Zero-Alloc Frontier Packrat + Tier-4 shape learning
            MacroParamMapView argMap = new MacroParamMapView(safeFnParams, macroArgs);
            BrigadierIncrementalMacroEngine.LineEvalResult<Object> res =
                    tier4Line.evaluateAndLearnFallback(parseSource, macroArgs, argMap);
            if (res.succeeded()) {
                ContextChain<CommandSourceStack> chain =
                        (ContextChain<CommandSourceStack>) (ContextChain<?>) res.chain();
                String cmdInput = res.expandedText() != null ? res.expandedText() : normalized;
                executeInstantiatedChain(state, execLevel, cmdInput, chain);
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
    @SuppressWarnings("unchecked")
    static void executeLearnedTier4Chains(
            JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            List<ContextChain<Object>> chains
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
                ContextChain<CommandSourceStack> chain =
                        (ContextChain<CommandSourceStack>) (ContextChain<?>) chains.get(i);
                String rawInput = chain.getTopContext() != null && chain.getTopContext().getInput() != null
                        ? trimOptionalPrefix(chain.getTopContext().getInput().trim())
                        : "";
                executeInstantiatedChain(state, level, rawInput, chain);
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
                    entry.meta.mayMutateCss, entry.meta.allowMutableCss, null, entry.meta.directNativeLeaf, entry, false);
            return;
        }
        if (entry.meta.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, entry.meta.directLeafCmd, entry.meta.directTopCtx,
                    entry.trimmedCmd, entry.chain, null, entry.meta.allowMutableCss, entry.meta.directNativeLeaf, entry, false);
            return;
        }
        executeChainOnSharedContext(state, execLevel, entry.trimmedCmd, entry.chain);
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
        Identifier condMcId = null;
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
        Identifier withMcId = null;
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

    private static void executeCachedEntryLocal(
            JitExecState state, ServerLevel execLevel, CachedCommandEntry entry
    ) {
        CachedActionMeta m = entry.meta;
        if (m.leafMode == LEAF_SAFE) {
            executeDirectLeaf(state, execLevel, m.directLeafCmd, m.directTopCtx,
                    m.mayMutateCss, m.allowMutableCss, null, m.directNativeLeaf, entry, false);
        } else if (m.leafMode == LEAF_WATERMARK) {
            executeWatermarkDirectLeaf(state, execLevel, m.directLeafCmd, m.directTopCtx,
                    entry.trimmedCmd, entry.chain, null, m.allowMutableCss, m.directNativeLeaf, entry, false);
        } else {
            executeChainOnSharedContext(state, execLevel, entry.trimmedCmd, entry.chain);
        }
        if (!m.preservesBlockSectionCache) {
            state.invalidateBlockCache();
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
        CommandSourceStack fallbackBase = state != null && state.baseSource instanceof CommandSourceStack b ? b : null;
        CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, server, fallbackBase, caches);
        Object permKey = (state != null && state.cachedEffectivePermSource == permSrc)
                ? state.cachedEffectivePermKey
                : (permSrc != null ? Mc26ArgUnpacker.DEFAULT.permissionCacheKey(permSrc) : null);

        MacroCmdPicEntry hit = lookupMacroCmdPic(linked, cmd, permKey, epoch);
        if (hit != null) {
            if (hit.directPlan() != null) {
                executeDirectMacroFunctionPlan(state, execLevel, hit.directPlan(), cmd);
                return;
            }
            if (hit.cachedEntry() != null) {
                executeCachedEntryLocal(state, execLevel, hit.cachedEntry());
                return;
            }
        }

        if (ServerJitManager.resolveFromState(state, execLevel) != null) {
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
                ? parseCommandChainForSource(server, permSrc, cmd)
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
        executeCachedEntryLocal(state, execLevel, entry);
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
            CommandSourceStack fallbackBase = state.baseSource instanceof CommandSourceStack b ? b : null;
            CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, fallbackBase, caches);
            CommandSourceStack effPerm = permSrc != null ? permSrc : css;
            if (permCache == null || permCache.getLastAllowedPermSrc() != effPerm) {
                ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
                if (!canUseAllNodes(mgr, execLevel, topCtx, effPerm)) {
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
                    if (mutableView != null && !mayMutateCss && linkedAction.meta.leafMode == LEAF_SAFE) {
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
            } else {
                executeChainOnSharedContext(state, execLevel, trimmedCmd, new ContextChain<>(List.of(), topCtx));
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
            CommandSourceStack fallbackPerm = state.baseSource instanceof CommandSourceStack b ? b : null;
            CommandSourceStack permSrc = resolveEffectiveCommandParseSource(state, srv, fallbackPerm, caches);
            CommandSourceStack effPerm = permSrc != null
                    ? permSrc
                    : getOrMaterializeDirectCss(state, execLevel, (Entity) state.matExecutor);
            if (permCache == null || permCache.getLastAllowedPermSrc() != effPerm) {
                ServerJitManager mgr = ServerJitManager.resolveFromState(state, execLevel);
                if (!canUseAllNodes(mgr, execLevel, topCtx, effPerm)) {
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
        CommandSourceStack safeCss = (css instanceof MutableCssView mv) ? mv.materializeImmutableSnapshot() : css;
        if (safeCss != null && safeCss.getLevel() != null && safeCss.getServer() != null
                && safeCss.getServer().reloadableRegistries() != null) {
            if (mgr != null) {
                return mgr.cachedParseContext(safeCss);
            }
            return ParseContext.of(safeCss);
        }
        ServerLevel lvl = (safeCss != null && safeCss.getLevel() != null) ? safeCss.getLevel() : execLevel;
        if (lvl != null || safeCss != null) {
            var perms = (safeCss != null && safeCss.permissions() != null)
                    ? safeCss.permissions() : LevelBasedPermissionSet.GAMEMASTER;
            RegistryAccess regAccess = (lvl != null && lvl.registryAccess() != null)
                    ? lvl.registryAccess() : RegistryAccess.EMPTY;
            FeatureFlagSet features = (lvl != null && lvl.enabledFeatures() != null)
                    ? lvl.enabledFeatures() : FeatureFlags.VANILLA_SET;
            return new ParseContext.Simple(perms, regAccess, features, ValidationWrapper.Provider.IMMEDIATE);
        }
        return null;
        //? } else {
        //return (css instanceof MutableCssView mv) ? mv.materializeImmutableSnapshot() : css;
        //? }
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
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        return deriveFromBaseOrMaterialize(base, level, exec, x, y, z, yaw, pitch, anchorFlags, callback);
    }

    static CommandSourceStack deriveFromBaseOrMaterialize(
            @Nullable CommandSourceStack rawBase,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            @Nullable CommandResultCallback callback
    ) {
        CommandSourceStack base = (rawBase instanceof MutableCssView mv) ? mv.materializeImmutableSnapshot() : rawBase;
        if (base == null) {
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
            return new Vec3(wc.x().get(x), wc.y().get(y), wc.z().get(z));
        }
        MutableCssView view = borrowEvalView(state);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        view.update(base, level, exec, x, y, z, yaw, pitch, anchor, CommandResultCallback.EMPTY);
        return coords.getPosition(view);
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
            return new Vec2((float) wc.x().get(pitch), (float) wc.y().get(yaw));
        }
        MutableCssView view = borrowEvalView(state);
        CommandSourceStack base = (state != null && state.baseSource instanceof CommandSourceStack b) ? b : null;
        view.update(base, level, null, 0.0, 0.0, 0.0, yaw, pitch, 0, CommandResultCallback.EMPTY);
        return coords.getRotation(view);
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
