package com.mcfjit.jit.abi;

import com.mcfjit.ir.model.CtxDelta;

/**
 * Reusable execution state passed as argument 0 to every JIT-compiled function.
 * Public fields allow single-instruction {@code GETFIELD}/{@code PUTFIELD} access
 * without virtual dispatch or object allocation.
 */
public final class JitExecState {

    public int remainingQuota;
    public int remainingForks;
    public int returnValue;
    public boolean returnSuccess;
    public boolean hasReturned;
    public boolean strictQuota;

    public int lastResult;
    public boolean lastSuccess;

    // Lazy materialized 5D context fields (populated ONLY by CtxMaterialize before OpaqueInvoke / DynamicMacroInvoke)
    public double matX;
    public double matY;
    public double matZ;
    public float matYaw;
    public float matPitch;
    public Object matExecutor;
    public Object matLevel;
    public int matAnchor;
    public String matDimension;

    /** Optional host reference (e.g. TieredJitEngine / IrPack) for predicates and dynamic macros. */
    public Object runtimeHost;

    public JitExecState() {
        reset(65536, 65536, false);
    }

    public void reset(int maxQuota, int maxForks, boolean strictQuota) {
        this.remainingQuota = maxQuota;
        this.remainingForks = maxForks;
        this.returnValue = 0;
        this.returnSuccess = false;
        this.hasReturned = false;
        this.strictQuota = strictQuota;
        this.lastResult = 0;
        this.lastSuccess = false;
        this.matX = 0;
        this.matY = 0;
        this.matZ = 0;
        this.matYaw = 0;
        this.matPitch = 0;
        this.matExecutor = null;
        this.matLevel = null;
        this.matAnchor = CtxDelta.AnchorKind.FEET.flagBit();
        this.matDimension = "minecraft:overworld";
    }
}
