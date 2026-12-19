package com.mcfjit.jit.abi;

import com.mcfjit.ir.model.AnchorKind;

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

    /** Optional host reference (e.g. TieredJitEngine / ServerJitManager) for predicates and dynamic macros. */
    public Object runtimeHost;

    // Intra-LevelChunkSection 16^3 block lookup cache (MC-version-independent Object ref, invalidated per reset & world barrier)
    public Object cachedChunkLevel;
    public int cachedSecX = Integer.MIN_VALUE;
    public int cachedSecY = Integer.MIN_VALUE;
    public int cachedSecZ = Integer.MIN_VALUE;
    public Object cachedChunkSection;

    // Reusable immutable CommandSourceStack (with CommandResultCallback.EMPTY) for direct leaf command dispatch
    public Object cachedCss;
    public Object cachedCssLevel;
    public Object cachedCssExec;
    public double cachedCssX;
    public double cachedCssY;
    public double cachedCssZ;
    public float cachedCssYaw;
    public float cachedCssPitch;
    public int cachedCssAnchor;
    public String cachedCssDim;
    public Object cachedCssCustomName;

    public JitExecState() {
        reset(65536, 65536, false);
    }

    public void invalidateBlockCache() {
        this.cachedChunkSection = null;
        this.cachedChunkLevel = null;
        this.cachedSecX = Integer.MIN_VALUE;
        this.cachedSecY = Integer.MIN_VALUE;
        this.cachedSecZ = Integer.MIN_VALUE;
    }

    public void invalidateCssCache() {
        this.cachedCss = null;
        this.cachedCssLevel = null;
        this.cachedCssExec = null;
        this.cachedCssDim = null;
        this.cachedCssCustomName = null;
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
        this.matAnchor = AnchorKind.FEET.flagBit();
        this.matDimension = "minecraft:overworld";
        invalidateBlockCache();
        invalidateCssCache();
    }
}
