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
     * Returns {@code true} if this function is a per-line hybrid {@link FunctionKind#STRUCTURED_MACRO}
     * containing at least one {@link IrOp.MacroOpaqueLine}.
     */
    public boolean isHybridMacro() {
        return kind == FunctionKind.STRUCTURED_MACRO && regionHasMacroOpaque(body);
    }

    private static boolean regionHasMacroOpaque(Region r) {
        for (IrOp op : r.ops()) {
            boolean found = switch (op) {
                case IrOp.MacroOpaqueLine ignored -> true;
                case IrOp.CtxScope c -> regionHasMacroOpaque(c.body());
                case IrOp.ForkScope f -> regionHasMacroOpaque(f.body());
                case IrOp.GuardScope g -> regionHasMacroOpaque(g.thenBody()) || regionHasMacroOpaque(g.elseBody());
                case IrOp.StoreScope s -> regionHasMacroOpaque(s.body());
                case IrOp.TailLoop t -> regionHasMacroOpaque(t.body());
                case IrOp.ScoreSwitch sw -> {
                    boolean f = regionHasMacroOpaque(sw.defaultBody());
                    for (IrOp.SwitchCase sc : sw.cases()) f |= regionHasMacroOpaque(sc.body());
                    yield f;
                }
                case IrOp.ReturnOp ro -> ro.isRunWrapper() && regionHasMacroOpaque(ro.runBody());
                default -> false;
            };
            if (found) return true;
        }
        return false;
    }
}
