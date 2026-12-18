package com.mcfjit.ir.model;

import java.util.List;
import java.util.Objects;

/**
 * Layer 1 compiled IR function corresponding to a single {@code .mcfunction} file.
 */
public record IrFunction(
        ResourceId id,
        FunctionKind kind,
        List<MacroParamSchema> params,
        Region body,
        ConstPool constPool,
        String sourceFile,
        List<String> rawTemplateLines
) {
    public IrFunction(ResourceId id, FunctionKind kind, List<MacroParamSchema> params, Region body, ConstPool constPool) {
        this(id, kind, params, body, constPool,
                "data/" + id.namespace() + "/function/" + id.path() + ".mcfunction",
                List.of());
    }

    public IrFunction {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        params = List.copyOf(params == null ? List.of() : params);
        Objects.requireNonNull(body, "body");
        constPool = constPool == null ? ConstPool.EMPTY : constPool;
        sourceFile = sourceFile == null ? ("data/" + id.namespace() + "/function/" + id.path() + ".mcfunction") : sourceFile;
        rawTemplateLines = List.copyOf(rawTemplateLines == null ? List.of() : rawTemplateLines);
    }

    public IrFunction withBody(Region newBody) {
        return new IrFunction(id, kind, params, newBody, constPool, sourceFile, rawTemplateLines);
    }

    public IrFunction withBodyAndPool(Region newBody, ConstPool newPool) {
        return new IrFunction(id, kind, params, newBody, newPool, sourceFile, rawTemplateLines);
    }

    public int paramIndex(String name) {
        for (int i = 0; i < params.size(); i++) {
            if (params.get(i).name().equals(name)) return i;
        }
        return -1;
    }

    /**
     * Returns the recursive total {@link IrOp} count across this function's body and all nested regions.
     */
    public int totalOpCount() {
        return body.totalOpCount();
    }

    /**
     * Returns {@code true} if this function is a per-line hybrid {@link FunctionKind#STRUCTURED_MACRO}
     * containing at least one {@link OpRegistry#MACRO_TEMPLATE_LINE} intrinsic.
     */
    public boolean isHybridMacro() {
        return kind == FunctionKind.STRUCTURED_MACRO && regionHasMacroTemplate(body);
    }

    private static boolean regionHasMacroTemplate(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic intr && intr.desc().equals(OpRegistry.MACRO_TEMPLATE_LINE)) {
                return true;
            }
            for (Region child : op.childRegions()) {
                if (regionHasMacroTemplate(child)) return true;
            }
        }
        return false;
    }
}
