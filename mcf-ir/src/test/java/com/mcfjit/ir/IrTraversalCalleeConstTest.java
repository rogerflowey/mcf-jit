package com.mcfjit.ir;

import com.mcfjit.ir.model.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link IrTraversal} handling {@link Callee} payloads embedded inside
 * {@link Expr.Const} (e.g. {@link OpRegistry#CALL_FUNCTION_PRED}).
 */
class IrTraversalCalleeConstTest {

    private static List<Callee> allEntityHoldingCallees(EntityRef ref) {
        ResourceId fn = ResourceId.of("demo", "callee");
        ResourceId tag = ResourceId.of("demo", "tag");
        CompiledPath path = CompiledPath.parse("Custom");
        return List.of(
                new Callee.ParamMacro(fn, List.of(), null, null, ref, path),
                new Callee.TagMacro(tag, List.of(), null, null, ref, path, null, null),
                new Callee.DynamicMacro(fn, List.of(), null, null, ref, path),
                new Callee.DynamicTarget(
                        new ResourceIdTemplate(List.of("demo:", ""), List.of("k"), false, "demo:$(k)"),
                        List.of(), null, null, ref, path, null, null, null)
        );
    }

    @Test
    void calleeInsideExprConstHandledByAllTraversalAndRewriteMethods() {
        EntityRef.EntityLocal local3 = new EntityRef.EntityLocal(3, false);

        for (Callee callee : allEntityHoldingCallees(local3)) {
            Expr constExpr = Expr.Const.ofObj(callee);
            IrOp.Intrinsic predOp = new IrOp.Intrinsic(
                    OpRegistry.CALL_FUNCTION_PRED, List.of(constExpr), -1, 1);

            // 1. forEachEntityRef(Expr)
            List<EntityRef> refs = new ArrayList<>();
            IrTraversal.forEachEntityRef(constExpr, refs::add);
            assertEquals(List.of(local3), refs, "forEachEntityRef missed Callee in Expr.Const: " + callee);

            // 2. collectUsedLocals(Expr) & collectUsedLocalsInOp
            Set<Integer> usedFromExpr = new HashSet<>();
            IrTraversal.collectUsedLocals(constExpr, usedFromExpr);
            assertEquals(Set.of(3), usedFromExpr, "collectUsedLocals(Expr) missed local in Callee: " + callee);

            Set<Integer> usedFromOp = new HashSet<>();
            IrTraversal.collectUsedLocalsInOp(predOp, usedFromOp);
            assertEquals(Set.of(3), usedFromOp, "collectUsedLocalsInOp missed local in Callee: " + callee);

            // 3. forEachStateLocInOp
            List<StateLoc> locs = new ArrayList<>();
            IrTraversal.forEachStateLocInOp(predOp, locs::add);
            assertTrue(locs.stream().anyMatch(l -> l instanceof StateLoc.EntityPath ep && ep.entity().equals(local3)),
                    "forEachStateLocInOp missed EntityPath in Const(Callee): " + callee);

            // 4. renameExpr
            Expr renamed = IrTraversal.renameExpr(constExpr, 3, 9);
            assertInstanceOf(Expr.Const.class, renamed);
            Callee renamedCallee = assertInstanceOf(Callee.class, ((Expr.Const) renamed).value());
            Set<Integer> renamedLocals = new HashSet<>();
            IrTraversal.collectUsedLocals(renamedCallee, renamedLocals);
            assertEquals(Set.of(9), renamedLocals, "renameExpr failed to rename local inside Const(Callee): " + callee);

            // 5. replaceEntityLocalWithSelfExpr
            Expr replaced = IrTraversal.replaceEntityLocalWithSelfExpr(constExpr, 3);
            assertInstanceOf(Expr.Const.class, replaced);
            Callee replacedCallee = assertInstanceOf(Callee.class, ((Expr.Const) replaced).value());
            List<EntityRef> replacedRefs = new ArrayList<>();
            IrTraversal.forEachEntityRef(replacedCallee, replacedRefs::add);
            assertEquals(List.of(EntityRef.SELF), replacedRefs,
                    "replaceEntityLocalWithSelfExpr failed for Const(Callee): " + callee);
        }
    }
}
