package com.mcfjit.frontend;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpDesc.ArgKind;
import com.mcfjit.ir.model.OpDesc.OpCategory;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ValueType;

import java.util.List;

/**
 * Declarative {@link OpDesc} registrations owned by `:mcf-brigadier-frontend` (ADR-1, ADR-2, ADR-8).
 * <p>
 * Registered directly into {@link OpRegistry} so all `:mcf-ir` analyses, optimization passes,
 * and `:mcf-jit-codegen` emitters consume them uniformly with zero core IR changes.
 */
public final class FrontendOps {

    private FrontendOps() {}

    @SuppressWarnings("unchecked")
    private static <T> T constArg(List<Expr> args, int idx, Class<T> type) {
        if (idx >= args.size()) return null;
        if (args.get(idx) instanceof Expr.Const c && type.isInstance(c.value())) {
            return type.cast(c.value());
        }
        return null;
    }

    /**
     * Plain Vanilla or modded command delegated directly to its pre-parsed {@code ContextChain} /
     * {@code UnboundEntryAction} with operand-derived {@link EffectSummary} (ADR-2):
     * {@code args = [VanillaCommandPayload (CONST_OBJ), invalidatesBlockCache (BOOL), EffectSummary (IR metadata at idx 2)]}.
     */
    public static final OpDesc VANILLA_ACTION = OpRegistry.register(
            OpDesc.builder("frontend.vanilla_action", "invokeVanillaAction")
                    .category(OpCategory.ACTION)
                    .returnType(ValueType.VOID)
                    .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL)
                    .needsState(true).needsLevel(true)
                    .materializeCtx(true).countsQuota(true).producesResult(true)
                    .effectFn((args, pack) -> {
                        EffectSummary eff = constArg(args, 2, EffectSummary.class);
                        return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
                    })
                    .build()
    );

    /**
     * Parametric macro command delegated to its {@code TemplateContextChain} (with single-call
     * Vanilla {@code StringTemplate} fallback on injection guard trip) + operand-derived {@link EffectSummary} (ADR-1 &amp; ADR-2):
     * {@code args = [VanillaCommandPayload (CONST_OBJ), invalidatesBlockCache (BOOL), EffectSummary (IR metadata at idx 2)]}.
     */
    public static final OpDesc TEMPLATE_ACTION = OpRegistry.register(
            OpDesc.builder("frontend.template_action", "invokeTemplateAction")
                    .category(OpCategory.MACRO_TEMPLATE)
                    .returnType(ValueType.VOID)
                    .argKinds(ArgKind.CONST_OBJ, ArgKind.BOOL)
                    .needsState(true).needsLevel(true).needsMacroContext(true)
                    .materializeCtx(true).countsQuota(true).producesResult(true)
                    .effectFn((args, pack) -> {
                        EffectSummary eff = constArg(args, 2, EffectSummary.class);
                        return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
                    })
                    .build()
    );

    /**
     * Compile-time pre-decoded residual Vanilla {@code LootItemCondition} object stored directly
     * in {@code ConstantDynamic} {@code classData} for zero-reparse runtime evaluation (ADR-8):
     * {@code args = [residualConditionObj (CONST_OBJ)] -> BOOL}.
     * <p>
     * Uses {@link OpCategory#OPAQUE} so {@link Expr#mayHaveSideEffects(Expr)} conservatively treats
     * residual predicates as side-effecting (e.g. RNG/mod callbacks) and never drops or reorders them.
     */
    public static final OpDesc PRED_RESIDUAL_COND = OpRegistry.register(
            OpDesc.builder("pred.residual_condition", "evalResidualCondition")
                    .category(OpCategory.OPAQUE)
                    .returnType(ValueType.BOOL)
                    .argKinds(ArgKind.CONST_OBJ)
                    .needsState(true).needsLevel(true).needsExecutor(true).needsPos(true)
                    .countsQuota(false).queryCost(35)
                    .effect(EffectSummary.OPAQUE_BARRIER)
                    .build()
    );

    /** Forces class initialization so all frontend {@link OpDesc}s are registered in {@link OpRegistry}. */
    public static void ensureRegistered() {
        // Trigger static initialization of VANILLA_ACTION, TEMPLATE_ACTION, PRED_RESIDUAL_COND.
    }
}
