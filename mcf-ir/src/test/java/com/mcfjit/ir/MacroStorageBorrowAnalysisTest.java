package com.mcfjit.ir;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies P1 compile-time effect-driven macro storage borrow analysis
 * ({@link SemanticToCfgLowerer.MacroCallDesc#argStorageBorrowSafe()}):
 * <ul>
 *   <li>Read-only / score-only / disjoint-namespace / disjoint-top-key callees prove
 *       {@code argStorageBorrowSafe == true} (zero-copy read-only borrow).</li>
 *   <li>Same-storage same-top-key mutation, root storage mutation, opaque barriers,
 *       dynamic storage paths, and tag calls fail closed to {@code argStorageBorrowSafe == false}.</li>
 * </ul>
 */
class MacroStorageBorrowAnalysisTest {

    private static IrPack buildPack(Map<String, String> fns, Map<ResourceId, List<ResourceId>> tags) {
        McFunctionParser parser = new McFunctionParser();
        Map<ResourceId, IrFunction> map = new LinkedHashMap<>();
        for (var e : fns.entrySet()) {
            ResourceId id = ResourceId.parse(e.getKey());
            map.put(id, parser.parseFunction(id, e.getValue()));
        }
        return new IrPack(map, tags, Map.of(), Map.of());
    }

    private static SemanticToCfgLowerer.MacroCallDesc findFirstMacroCallDesc(LoweredFunction lf) {
        for (BasicBlock bb : lf.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.CallInst call && call.macroDesc() != null) {
                    return call.macroDesc();
                }
            }
        }
        fail("Expected a LoweredInst.Call with macroDesc in " + lf.id());
        return null;
    }

    @Test
    void safeBorrowForReadOnlyDisjointNamespaceAndDisjointTopKeyCallees() {
        IrPack pack = buildPack(Map.of(
                "demo:callee_ro",
                        "$scoreboard players set #x obj $(val)\n",
                "demo:callee_other_ns",
                        "$data modify storage demo:other payload.v set value $(val)\n",
                "demo:callee_other_key",
                        "$data modify storage demo:db other_key.v set value $(val)\n",
                "demo:call_ro",
                        "function demo:callee_ro with storage demo:db payload\n",
                "demo:call_other_ns",
                        "function demo:callee_other_ns with storage demo:db payload\n",
                "demo:call_other_key",
                        "function demo:callee_other_key with storage demo:db payload\n"
        ), Map.of());

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);
        assertTrue(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_ro")), pack))
                .argStorageBorrowSafe(), "Score-only macro callee must be borrow-safe");
        assertTrue(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_other_ns")), pack))
                .argStorageBorrowSafe(), "Callee writing a different storage namespace must be borrow-safe");
        assertTrue(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_other_key")), pack))
                .argStorageBorrowSafe(), "Callee writing a disjoint top-level key in same storage must be borrow-safe");
    }

    @Test
    void unsafeBorrowFailsClosedOnConflictingWriteRootWriteOpaqueAndTagCall() {
        IrPack pack = buildPack(
                Map.of(
                        "demo:callee_same_key",
                                "$data modify storage demo:db payload.v set value $(val)\n",
                        "demo:callee_root_merge",
                                "$data merge storage demo:db {a:$(val)}\n",
                        "demo:callee_opaque",
                                "$gamerule randomTickSpeed $(val)\n",
                        "demo:call_same_key",
                                "function demo:callee_same_key with storage demo:db payload\n",
                        "demo:call_root_merge",
                                "function demo:callee_root_merge with storage demo:db payload\n",
                        "demo:call_root_arg",
                                "function demo:callee_same_key with storage demo:db\n",
                        "demo:call_opaque",
                                "function demo:callee_opaque with storage demo:db payload\n",
                        "demo:call_tag",
                                "function #demo:handlers with storage demo:db payload\n",
                        "demo:call_dyn_path",
                                "$function demo:callee_other_key with storage demo:db $(k)\n"
                ),
                Map.of(ResourceId.parse("demo:handlers"), List.of(ResourceId.parse("demo:callee_same_key")))
        );

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false);
        assertFalse(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_same_key")), pack))
                .argStorageBorrowSafe(), "Callee writing same (ns, topKey) must NOT borrow");
        assertFalse(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_root_merge")), pack))
                .argStorageBorrowSafe(), "Callee merging root of arg storage must NOT borrow");
        assertFalse(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_root_arg")), pack))
                .argStorageBorrowSafe(), "Passing root storage when callee writes any key in that ns must NOT borrow");
        assertFalse(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_opaque")), pack))
                .argStorageBorrowSafe(), "Callee with opaque barrier must fail closed to non-borrow");
        assertFalse(findFirstMacroCallDesc(lowerer.lower(pack.function(ResourceId.parse("demo:call_tag")), pack))
                .argStorageBorrowSafe(), "Tag macro call with conflicting member must NOT borrow");

        // Directly construct a ParamMacro call with dynamic storage path -> must fail closed to non-borrow
        IrFunction dynCaller = new IrFunction(
                ResourceId.parse("demo:call_dyn_path_ir"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("k", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(
                        new IrOp.Call(
                                new Callee.ParamMacro(
                                        ResourceId.parse("demo:callee_other_key"),
                                        List.of(),
                                        ResourceId.parse("demo:db"),
                                        CompiledPath.tryParseTemplate("$(k)"),
                                        null, null),
                                List.of(), 0, 1)
                )),
                ConstPool.EMPTY
        );
        assertFalse(findFirstMacroCallDesc(lowerer.lower(dynCaller, pack))
                .argStorageBorrowSafe(), "Dynamic storage arg path must fail closed to non-borrow");
    }
}
