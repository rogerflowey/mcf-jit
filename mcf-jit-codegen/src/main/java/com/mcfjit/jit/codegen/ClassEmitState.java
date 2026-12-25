package com.mcfjit.jit.codegen;

import java.util.HashSet;

/**
 * Per-class bytecode emission state shared across all methods of a single generated hidden class.
 * Tracks:
 * <ul>
 *   <li>Class internal name (for invoking per-class private helpers such as {@code call$fb})</li>
 *   <li>Whether {@code ConstPool} entries use single-BSM indexed {@code Object[]} access</li>
 *   <li>Whether a cold {@code call$fb} depth-fallback helper method must be emitted before {@code visitEnd()}</li>
 *   <li>Distinct direct-LDC {@link String} cap so even functions with &gt;16k unique strings spill cleanly
 *       into indexed {@code ConstPool} instead of exceeding the JVM {@code u2} constant pool limit</li>
 * </ul>
 */
final class ClassEmitState {

    /**
     * Cap direct {@code LDC String} constants per class to 16,384 (at most 32,768 CP entries,
     * well below the JVM 65,535 {@code u2} limit); any further unique strings spill into indexed {@code ConstPool}.
     */
    static final int MAX_DIRECT_LDC_STRINGS = 16384;

    final String className;
    final boolean useIndexedConstPool;
    boolean needsCallFallback;
    boolean needsPlainSlotSlowHelper;
    boolean needsSpillEagerHelper;
    private HashSet<String> directLdcStrings;

    ClassEmitState(String className, boolean useIndexedConstPool) {
        this.className = className;
        this.useIndexedConstPool = useIndexedConstPool;
    }

    boolean allowDirectLdcString(String s) {
        if (directLdcStrings == null) {
            directLdcStrings = new HashSet<>(32);
        }
        if (directLdcStrings.contains(s)) {
            return true;
        }
        if (directLdcStrings.size() >= MAX_DIRECT_LDC_STRINGS) {
            return false;
        }
        directLdcStrings.add(s);
        return true;
    }
}
