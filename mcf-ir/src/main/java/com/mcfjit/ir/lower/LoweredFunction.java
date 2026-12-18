package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ResourceId;

import java.util.List;
import java.util.Objects;

/**
 * Layer 2 lowered control-flow graph ready for JVM bytecode compilation.
 */
public record LoweredFunction(
        ResourceId id,
        FunctionKind kind,
        List<MacroParamSchema> params,
        ConstPool constPool,
        String sourceFile,
        List<PromotedSlot> promotedSlots,
        int tempLocalCount,
        int ctxSaveSlotCount,
        int forkLoopCount,
        int tailLoopCount,
        int liveInCtxMask,
        int exitBlockId,
        List<BasicBlock> blocks,
        List<String> rawTemplateLines,
        boolean containsOpaqueBarrier
) {
    public LoweredFunction {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        params = List.copyOf(params == null ? List.of() : params);
        Objects.requireNonNull(constPool, "constPool");
        Objects.requireNonNull(sourceFile, "sourceFile");
        promotedSlots = List.copyOf(promotedSlots == null ? List.of() : promotedSlots);
        blocks = List.copyOf(Objects.requireNonNull(blocks, "blocks"));
        rawTemplateLines = List.copyOf(rawTemplateLines == null ? List.of() : rawTemplateLines);
    }

    public int promotedIndexOf(com.mcfjit.ir.model.ScoreSlot slot) {
        for (PromotedSlot p : promotedSlots) {
            if (p.slot().equals(slot)) return p.promotedIdx();
        }
        return -1;
    }

    public int paramIndex(String name) {
        for (int i = 0; i < params.size(); i++) {
            if (params.get(i).name().equals(name)) return i;
        }
        return -1;
    }

    public boolean hasInstOfType(Class<? extends LoweredInst> type) {
        for (BasicBlock b : blocks) {
            for (LoweredInst inst : b.instructions()) {
                if (type.isInstance(inst)) return true;
            }
        }
        return false;
    }
}
