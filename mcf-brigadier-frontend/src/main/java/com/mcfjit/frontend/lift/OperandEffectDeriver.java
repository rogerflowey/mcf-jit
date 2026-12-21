package com.mcfjit.frontend.lift;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.fusion.SpineStageView;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.VisualAudioKind;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Automatically derives a sound {@link EffectSummary} (and {@code invalidatesBlockCache} flag)
 * for non-native Vanilla and modded commands directly from their Brigadier root literal and
 * unpacked operand descriptors ({@link SelectorPlan}, {@link CoordExpr}, {@link RotExpr},
 * {@link ScoreHolder}, {@link BlockMatcher}, {@link NbtValue}) (ADR-1 &amp; ADR-2).
 * <p>
 * Strictly fail-closed: any multi-stage unrecognized chain, unknown/modded command root,
 * or callback-capable operation conservatively yields {@link EffectSummary#OPAQUE_BARRIER}
 * or {@link EffectSummary#callbackCapable(int)}.
 */
public final class OperandEffectDeriver {

    private static final long PLAYER_TYPE_MASK = SelectorPlan.typeBit("minecraft:player");
    private static final long ITEM_TYPE_MASK = SelectorPlan.typeBit("minecraft:item");

    /** Non-Mob Vanilla entities that NEVER invoke {@code Mob.finalizeSpawn()} or spawn riders on NBT-less {@code /summon}. */
    private static final Set<String> NON_RIDER_SUMMON_TYPES = Set.of(
            "minecraft:marker",
            "minecraft:item_display",
            "minecraft:block_display",
            "minecraft:text_display",
            "minecraft:interaction",
            "minecraft:armor_stand",
            "minecraft:area_effect_cloud"
    );

    private static final EffectSummary DYNAMIC_SELECTOR_READ_EFFECT = new EffectSummary(
            StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_ANCHOR_MASK,
            0,
            ScoreEffect.READ_ALL,
            StorageEffect.READ_ALL,
            EntityEffect.READ_ALL,
            true, false, false, false,
            true, false, true,
            true, false, false);

    public record DerivedEffect(EffectSummary summary, boolean invalidatesBlockCache) {}

    private OperandEffectDeriver() {}

    /**
     * Derives an operand-informed {@link EffectSummary} for a single plain Brigadier stage
     * or multi-stage chain.
     */
    public static <S> DerivedEffect deriveForPlain(
            List<CommandContext<S>> stages,
            String rawCommand,
            McArgUnpacker unpacker,
            boolean selfGuaranteedNonPlayer
    ) {
        if (stages == null || stages.isEmpty()) {
            return new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        }
        // Single-literal alias redirect (e.g. `xp` -> `experience`, `w`/`tell` -> `msg`, `tm` -> `teammsg`).
        if (stages.size() == 2 && isSimpleAliasRedirect(stages.get(0))) {
            OperandScan scan = scanPlainStage(stages.get(1), unpacker);
            scan.rootLiteral = ((LiteralCommandNode<S>) stages.get(0).getNodes().get(0).getNode()).getLiteral();
            return classifyRootCommand(scan, rawCommand, false, selfGuaranteedNonPlayer);
        }
        // Multi-stage unrecognized execute/redirect chain -> strictly fail-closed OPAQUE_BARRIER!
        if (stages.size() > 1) {
            return new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        }
        CommandContext<S> ctx = stages.get(0);
        OperandScan scan = scanPlainStage(ctx, unpacker);
        return classifyRootCommand(scan, rawCommand, false, selfGuaranteedNonPlayer);
    }

    /**
     * Derives an operand-informed {@link EffectSummary} for a stabilized Packrat
     * {@link SpineStageView} suffix bridged via {@code ParameterizedChainBlueprint}.
     * Multi-stage non-alias suffixes strictly fail closed to {@link EffectSummary#OPAQUE_BARRIER}.
     */
    public static <S> DerivedEffect deriveForSpineSuffix(
            List<SpineStageView<S>> suffixStages,
            String rawSuffixCommand,
            McArgUnpacker unpacker,
            boolean selfGuaranteedNonPlayer
    ) {
        if (suffixStages == null || suffixStages.isEmpty()) {
            return new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        }
        if (suffixStages.size() == 2 && isSimpleSpineAliasRedirect(suffixStages.get(0))) {
            OperandScan scan = scanSpineStage(suffixStages.get(1), unpacker);
            scan.rootLiteral = ((LiteralCommandNode<S>) suffixStages.get(0).nodes().get(0).getNode()).getLiteral();
            return classifyRootCommand(scan, rawSuffixCommand, true, selfGuaranteedNonPlayer);
        }
        if (suffixStages.size() > 1) {
            return new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        }
        OperandScan scan = scanSpineStage(suffixStages.get(0), unpacker);
        return classifyRootCommand(scan, rawSuffixCommand, true, selfGuaranteedNonPlayer);
    }

    private static <S> boolean isSimpleSpineAliasRedirect(SpineStageView<S> st) {
        return st.redirectModifier() == null
                && !st.forks()
                && st.nodes().size() == 1
                && st.nodes().get(0).getNode() instanceof LiteralCommandNode<S>;
    }

    private static <S> OperandScan scanSpineStage(SpineStageView<S> stage, McArgUnpacker unpacker) {
        OperandScan scan = new OperandScan();
        List<ParsedCommandNode<S>> nodes = stage.nodes();
        for (int i = 0; i < nodes.size(); i++) {
            ParsedCommandNode<S> pn = nodes.get(i);
            if (pn.getNode() instanceof LiteralCommandNode<S> lit) {
                String name = lit.getLiteral();
                if (i == 0) scan.rootLiteral = name;
                scan.literals.add(name);
            } else if (pn.getNode() instanceof ArgumentCommandNode<S, ?> argNode) {
                String argName = argNode.getName();
                if (stage.isStaticArg(argName)) {
                    inspectStaticArg(stage.staticArgValue(argName), argNode, unpacker, scan);
                } else {
                    inspectDynamicSpineArg(stage, argName, argNode, unpacker, scan);
                }
            }
        }
        return scan;
    }

    private static <S> boolean isSimpleAliasRedirect(CommandContext<S> ctx) {
        return ctx.getRedirectModifier() == null
                && !ctx.isForked()
                && ctx.getNodes().size() == 1
                && ctx.getNodes().get(0).getNode() instanceof LiteralCommandNode<S>;
    }

    private static final class OperandScan {
        String rootLiteral;
        final List<String> literals = new ArrayList<>();
        final List<SelectorPlan> selectors = new ArrayList<>();
        final List<EntitySelectorPackratGrammar.StaticSelectorHints> dynamicSelectorHints = new ArrayList<>();
        final List<ResourceId> resourceIds = new ArrayList<>();
        final List<NbtValue> nbtValues = new ArrayList<>();
        EffectSummary readEffect = EffectSummary.PURE;
        boolean hasDynamicUnknownSelector = false;
        boolean hasDynamicNbt = false;
        boolean hasDynamicResource = false;
    }

    private static <S> OperandScan scanPlainStage(CommandContext<S> ctx, McArgUnpacker unpacker) {
        OperandScan scan = new OperandScan();
        List<ParsedCommandNode<S>> nodes = ctx.getNodes();
        for (int i = 0; i < nodes.size(); i++) {
            ParsedCommandNode<S> pn = nodes.get(i);
            if (pn.getNode() instanceof LiteralCommandNode<S> lit) {
                String name = lit.getLiteral();
                if (i == 0) scan.rootLiteral = name;
                scan.literals.add(name);
            } else if (pn.getNode() instanceof ArgumentCommandNode<S, ?> argNode) {
                Object val = safeGetArg(ctx, argNode.getName());
                inspectStaticArg(val, argNode, unpacker, scan);
            }
        }
        return scan;
    }

    private static <S> void inspectStaticArg(
            Object val,
            ArgumentCommandNode<S, ?> argNode,
            McArgUnpacker unpacker,
            OperandScan scan
    ) {
        if (val == null || unpacker == null) return;
        ArgSpanKind kind = unpacker.classifyArgumentType(argNode.getType());

        SelectorPlan sel = unpacker.unpackEntitySelector(val);
        if (sel != null) {
            scan.selectors.add(sel);
            scan.readEffect = scan.readEffect.merge(EffectAnalyzer.selectorReadEffect(sel));
            return;
        }
        ScoreHolder sh = unpacker.unpackScoreHolders(val);
        if (sh != null) {
            if (sh instanceof ScoreHolder.Selected s) {
                scan.selectors.add(s.selector());
                scan.readEffect = scan.readEffect.merge(EffectAnalyzer.selectorReadEffect(s.selector()));
            } else {
                int ctxMask = EffectAnalyzer.scoreHolderCtxRead(sh);
                EntityEffect ee = EffectAnalyzer.scoreHolderEntityEffect(sh);
                scan.readEffect = scan.readEffect.merge(
                        new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false));
            }
            return;
        }
        CoordExpr coord = unpacker.unpackCoordinates(val);
        if (coord != null) {
            int ctxMask = StateLoc.CTX_DIM_MASK;
            if (coord.readsPosition()) ctxMask |= StateLoc.CTX_POS_MASK;
            if (coord.readsRotation()) ctxMask |= StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK;
            scan.readEffect = scan.readEffect.merge(
                    new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                            false, false, false, false));
            return;
        }
        RotExpr rot = unpacker.unpackRotation(val);
        if (rot != null) {
            if (rot.readsRotation()) {
                scan.readEffect = scan.readEffect.merge(
                        new EffectSummary(StateLoc.CTX_ROT_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                                false, false, false, false));
            }
            return;
        }
        NbtValue nbt = unpacker.unpackNbtTag(val);
        if (nbt != null) {
            scan.nbtValues.add(nbt);
            return;
        }
        BlockMatcher bm = unpacker.unpackBlockMatcher(val);
        if (bm != null) {
            scan.readEffect = scan.readEffect.merge(
                    new EffectSummary(StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                            true, false, false, false));
            return;
        }
        ResourceId rid = unpacker.unpackResourceId(val);
        if (rid != null) {
            scan.resourceIds.add(rid);
            return;
        }
        if (kind == ArgSpanKind.ENTITY_SELECTOR) {
            scan.hasDynamicUnknownSelector = true;
            scan.readEffect = scan.readEffect.merge(DYNAMIC_SELECTOR_READ_EFFECT);
        }
    }

    private static <S> void inspectDynamicSpineArg(
            SpineStageView<S> stage,
            String argName,
            ArgumentCommandNode<S, ?> argNode,
            McArgUnpacker unpacker,
            OperandScan scan
    ) {
        CoordExpr coord = stage.dynamicCoordExpr(argName);
        if (coord != null) {
            int ctxMask = StateLoc.CTX_DIM_MASK;
            if (coord.readsPosition()) ctxMask |= StateLoc.CTX_POS_MASK;
            if (coord.readsRotation()) ctxMask |= StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK;
            scan.readEffect = scan.readEffect.merge(
                    new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                            false, false, false, false));
            return;
        }
        RotExpr rot = stage.dynamicRotExpr(argName);
        if (rot != null) {
            if (rot.readsRotation()) {
                scan.readEffect = scan.readEffect.merge(
                        new EffectSummary(StateLoc.CTX_ROT_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                                false, false, false, false));
            }
            return;
        }
        if (stage.dynamicNbtExpr(argName) != null) {
            scan.hasDynamicNbt = true;
            return;
        }
        SpineStageView.DynamicSelectorSlot dynSel = stage.dynamicSelector(argName);
        if (dynSel != null) {
            EntitySelectorPackratGrammar.StaticSelectorHints hints = dynSel.hints();
            scan.dynamicSelectorHints.add(hints);
            scan.readEffect = scan.readEffect.merge(hints.toRefinedReadEffect());
            return;
        }
        ArgSpanKind kind = unpacker != null ? unpacker.classifyArgumentType(argNode.getType()) : ArgSpanKind.UNKNOWN;
        if (kind == ArgSpanKind.ENTITY_SELECTOR) {
            scan.hasDynamicUnknownSelector = true;
            scan.readEffect = scan.readEffect.merge(DYNAMIC_SELECTOR_READ_EFFECT);
        } else if (kind == ArgSpanKind.COMPOUND_OR_NBT) {
            scan.hasDynamicNbt = true;
        } else if (kind == ArgSpanKind.VEC3_OR_BLOCKPOS) {
            scan.readEffect = scan.readEffect.merge(
                    new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK
                            | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_DIM_MASK, 0,
                            ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false));
        } else if (kind == ArgSpanKind.VEC2_OR_ROT) {
            scan.readEffect = scan.readEffect.merge(
                    new EffectSummary(StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK, 0,
                            ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, false, false, false, false));
        } else if (kind == ArgSpanKind.SCALAR_SINGLE_WORD) {
            scan.hasDynamicResource = true;
        }
    }

    private static DerivedEffect classifyRootCommand(
            OperandScan scan,
            String rawCommand,
            boolean isTemplate,
            boolean selfGuaranteedNonPlayer
    ) {
        if (scan.rootLiteral == null) {
            return new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        }
        String root = scan.rootLiteral;

        // 1. Visual / audio commands: non-mutating client feedback + operand read effects.
        VisualAudioKind va = VisualAudioKind.fromVerb(root);
        if (va != null) {
            EffectSummary vaEff = OpRegistry.computeVisualAudioEffect(va, rawCommand, isTemplate);
            return new DerivedEffect(vaEff.merge(scan.readEffect), false);
        }

        // 2. Known non-barrier Vanilla command families with operand-derived precision.
        return switch (root) {
            case "setblock", "fill", "clone" -> {
                boolean isDestroy = scan.literals.contains("destroy");
                EntityEffect ee = isDestroy ? EntityEffect.spawnType(ITEM_TYPE_MASK) : EntityEffect.NONE;
                EffectSummary blkEff = new EffectSummary(
                        StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee,
                        true, true, false, false);
                yield new DerivedEffect(blkEff.merge(scan.readEffect), true);
            }
            case "summon" -> {
                // Without explicit NBT, Vanilla SummonCommand runs Mob.finalizeSpawn() on Mob entities,
                // which consumes RNG, reads world/block state, and can spawn riders (e.g. spider/chicken/strider jockeys)!
                boolean hasStaticNbt = !scan.nbtValues.isEmpty();
                EntityEffect ee = EntityEffect.SPAWN;
                boolean knownNonRider = false;
                if (!scan.hasDynamicResource && !scan.hasDynamicNbt && !scan.resourceIds.isEmpty()) {
                    String typeStr = scan.resourceIds.get(0).toString();
                    knownNonRider = NON_RIDER_SUMMON_TYPES.contains(typeStr);
                    boolean hasPassengers = false;
                    for (NbtValue nbt : scan.nbtValues) {
                        if (nbt instanceof NbtValue.NbtCompound cmp && cmp.contains("Passengers")) {
                            hasPassengers = true;
                            break;
                        }
                    }
                    if (!hasPassengers && (hasStaticNbt || knownNonRider)) {
                        ee = EntityEffect.spawnType(SelectorPlan.typeBit(typeStr));
                    }
                }
                boolean mayFinalizeSpawn = (!hasStaticNbt && !knownNonRider) || scan.hasDynamicNbt;
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee,
                        mayFinalizeSpawn, false, false, false,
                        mayFinalizeSpawn, false, true);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "schedule" -> {
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        false, false, false, false,
                        false, true, false,
                        false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "gamemode" -> {
                boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                        EntityEffect.writeFields(PLAYER_TYPE_MASK, EntityFieldId.GAMEMODE.bitMask(), nonSelf),
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "xp", "experience" -> {
                boolean isQuery = scan.literals.contains("query");
                boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                EntityEffect ee = isQuery
                        ? EntityEffect.readFields(PLAYER_TYPE_MASK, EntityFieldId.XP.bitMask(), nonSelf)
                        : EntityEffect.writeFields(PLAYER_TYPE_MASK, EntityFieldId.XP.bitMask(), nonSelf);
                ScoreEffect se = isQuery
                        ? ScoreEffect.NONE
                        : new ScoreEffect(Set.of(), Set.of(), false, false, Set.of(), Set.of(), false, true);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, se, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "attribute" -> {
                boolean isQuery = scan.literals.contains("get");
                long tMask = combinedTypeMask(scan.selectors, scan.dynamicSelectorHints, scan.hasDynamicUnknownSelector);
                boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                long attrWriteFields = EntityFieldId.ATTRIBUTES.bitMask()
                        | EntityFieldId.HEALTH.bitMask()
                        | EntityFieldId.ABSORPTION.bitMask();
                EntityEffect ee = isQuery
                        ? EntityEffect.readFields(tMask, EntityFieldId.ATTRIBUTES.bitMask(), nonSelf)
                        : EntityEffect.writeFields(tMask, attrWriteFields, nonSelf);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "enchant" -> {
                long tMask = combinedTypeMask(scan.selectors, scan.dynamicSelectorHints, scan.hasDynamicUnknownSelector);
                boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                EntityEffect ee = EntityEffect.writeFields(tMask, EntityFieldId.EQUIPMENT.bitMask(), nonSelf);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "tag" -> {
                boolean isList = scan.literals.contains("list");
                long tMask = combinedTypeMask(scan.selectors, scan.dynamicSelectorHints, scan.hasDynamicUnknownSelector);
                boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                EntityEffect ee = isList
                        ? EntityEffect.readSelector(tMask, Set.of(), true, 0L, nonSelf)
                        : EntityEffect.writeFieldsAndAllTags(tMask, 0L, nonSelf);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "team" -> {
                EntityEffect ee = EntityEffect.writeFields(-1L, EntityFieldId.TEAM.bitMask(), true);
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "bossbar" -> {
                boolean mayReadTextComponents = scan.literals.contains("add") || scan.literals.contains("name") || isTemplate;
                ScoreEffect se = mayReadTextComponents ? ScoreEffect.READ_ALL : ScoreEffect.NONE;
                StorageEffect ste = mayReadTextComponents ? StorageEffect.READ_ALL : StorageEffect.NONE;
                EntityEffect ee = mayReadTextComponents ? EntityEffect.READ_ALL : EntityEffect.NONE;
                EffectSummary eff = new EffectSummary(
                        StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK, 0,
                        se, ste, ee, mayReadTextComponents, false, false, false,
                        false, false, false,
                        true, true, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "advancement" -> {
                // ONLY `advancement revoke` is non-barrier; `grant` can fire reward functions!
                if (scan.literals.size() >= 2 && "revoke".equals(scan.literals.get(1))) {
                    boolean nonSelf = scan.hasDynamicUnknownSelector || anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                    EffectSummary eff = new EffectSummary(
                            StateLoc.CTX_EXECUTOR_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE,
                            EntityEffect.writeFields(PLAYER_TYPE_MASK, EntityFieldId.CUSTOM_MERGE.singleBit(), nonSelf),
                            false, false, false, false);
                    yield new DerivedEffect(eff.merge(scan.readEffect), false);
                }
                yield new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
            }
            case "effect" -> {
                boolean isClear = scan.literals.size() >= 2 && "clear".equals(scan.literals.get(1));
                // Fail-closed: `effect give` with unrecognized/missing resourceId (e.g. Holder.Reference<MobEffect>)
                // MUST NOT assume safe non-killing effect!
                boolean canKill = !isClear && (scan.hasDynamicResource || scan.resourceIds.isEmpty()
                        || scan.resourceIds.stream().anyMatch(id ->
                                id.path().contains("instant_damage") || id.path().contains("instant_health")));
                boolean nonPlayer = !scan.hasDynamicUnknownSelector
                        && allSelectorsNonPlayer(scan.selectors, scan.dynamicSelectorHints, selfGuaranteedNonPlayer);
                int ctxMask = scan.readEffect.ctxReadMask() | StateLoc.CTX_EXECUTOR_MASK;
                if (canKill || !nonPlayer) {
                    yield new DerivedEffect(EffectSummary.callbackCapable(ctxMask), true);
                }
                long tMask = combinedTypeMask(scan.selectors, scan.dynamicSelectorHints, false);
                boolean nonSelf = anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                long effectWriteFields = EntityFieldId.ACTIVE_EFFECTS.bitMask()
                        | EntityFieldId.ATTRIBUTES.bitMask()
                        | EntityFieldId.HEALTH.bitMask()
                        | EntityFieldId.ABSORPTION.bitMask()
                        | EntityFieldId.GLOWING.bitMask();
                EntityEffect ee = EntityEffect.writeFields(tMask, effectWriteFields, nonSelf);
                EffectSummary eff = new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "item" -> {
                boolean isStrictReplace = scan.literals.size() >= 2
                        && "replace".equals(scan.literals.get(1))
                        && !scan.literals.contains("modify")
                        && !scan.literals.contains("from");
                boolean isBlock = scan.literals.contains("block");
                if (isBlock) {
                    EffectSummary eff = isStrictReplace
                            ? new EffectSummary(
                                    StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, true, true, false, false)
                            : new EffectSummary(
                                    StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                                    ScoreEffect.READ_ALL, StorageEffect.READ_ALL, EntityEffect.READ_ALL,
                                    true, true, false, false,
                                    true, true, true);
                    yield new DerivedEffect(eff.merge(scan.readEffect), false);
                }
                boolean nonPlayer = !scan.hasDynamicUnknownSelector
                        && allSelectorsNonPlayer(scan.selectors, scan.dynamicSelectorHints, selfGuaranteedNonPlayer);
                int ctxMask = scan.readEffect.ctxReadMask() | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                if (!nonPlayer) {
                    yield new DerivedEffect(EffectSummary.callbackCapable(ctxMask), true);
                }
                long tMask = combinedTypeMask(scan.selectors, scan.dynamicSelectorHints, false);
                boolean nonSelf = anyNonSelf(scan.selectors, scan.dynamicSelectorHints);
                EntityEffect writeEquip = EntityEffect.writeFields(tMask, EntityFieldId.EQUIPMENT.bitMask(), nonSelf);
                EffectSummary eff = isStrictReplace
                        ? new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, writeEquip,
                                true, false, false, false)
                        : new EffectSummary(ctxMask, 0,
                                ScoreEffect.READ_ALL, StorageEffect.READ_ALL, EntityEffect.READ_ALL.merge(writeEquip),
                                true, false, false, false,
                                true, true, true);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "ride" -> {
                boolean isMount = scan.literals.contains("mount");
                boolean nonPlayer = !scan.hasDynamicUnknownSelector
                        && allSelectorsNonPlayer(scan.selectors, scan.dynamicSelectorHints, selfGuaranteedNonPlayer);
                int ctxMask = scan.readEffect.ctxReadMask() | StateLoc.CTX_EXECUTOR_MASK;
                if (isMount && !nonPlayer) {
                    yield new DerivedEffect(EffectSummary.callbackCapable(ctxMask), true);
                }
                long rideWriteFields = EntityFieldId.PASSENGERS.bitMask()
                        | EntityFieldId.ALL_POS_MASK
                        | EntityFieldId.ALL_ROT_MASK
                        | EntityFieldId.ALL_MOTION_MASK
                        | EntityFieldId.ON_GROUND.bitMask();
                EntityEffect ee = EntityEffect.writeFields(-1L, rideWriteFields, true);
                EffectSummary eff = new EffectSummary(ctxMask, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                        false, false, false, false);
                yield new DerivedEffect(eff.merge(scan.readEffect), false);
            }
            case "clear", "give", "damage", "kill" -> {
                int ctxMask = scan.readEffect.ctxReadMask()
                        | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                yield new DerivedEffect(EffectSummary.callbackCapable(ctxMask), true);
            }
            // Any unknown / modded command or unrecognized variant of hot commands -> strictly OPAQUE_BARRIER!
            default -> new DerivedEffect(EffectSummary.OPAQUE_BARRIER, true);
        };
    }

    private static boolean anyNonSelf(
            List<SelectorPlan> selectors,
            List<EntitySelectorPackratGrammar.StaticSelectorHints> hints
    ) {
        for (SelectorPlan sel : selectors) {
            if (!sel.isSelfOnly()) return true;
        }
        for (EntitySelectorPackratGrammar.StaticSelectorHints h : hints) {
            if (!h.isSelfOnly()) return true;
        }
        return false;
    }

    private static long combinedTypeMask(
            List<SelectorPlan> selectors,
            List<EntitySelectorPackratGrammar.StaticSelectorHints> hints,
            boolean hasUnknown
    ) {
        if (hasUnknown || (selectors.isEmpty() && hints.isEmpty())) return -1L;
        long mask = 0L;
        for (SelectorPlan sel : selectors) {
            mask |= sel.entityTypeMask();
        }
        for (EntitySelectorPackratGrammar.StaticSelectorHints h : hints) {
            mask |= h.entityTypeMask();
        }
        return mask == 0L ? -1L : mask;
    }

    private static boolean allSelectorsNonPlayer(
            List<SelectorPlan> selectors,
            List<EntitySelectorPackratGrammar.StaticSelectorHints> hints,
            boolean selfGuaranteedNonPlayer
    ) {
        if (selectors.isEmpty() && hints.isEmpty()) {
            return selfGuaranteedNonPlayer;
        }
        for (SelectorPlan sel : selectors) {
            if (sel.isSelfOnly()) {
                if (!selfGuaranteedNonPlayer) return false;
            } else if (EffectAnalyzer.canBePlayer(EntityRef.fromSelector(sel))) {
                return false;
            }
        }
        for (EntitySelectorPackratGrammar.StaticSelectorHints h : hints) {
            if (h.isSelfOnly()) {
                if (!selfGuaranteedNonPlayer) return false;
            } else if (!h.isGuaranteedNonPlayer()) {
                return false;
            }
        }
        return true;
    }

    private static <S> Object safeGetArg(CommandContext<S> ctx, String name) {
        try {
            return ctx.getArgument(name, Object.class);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
