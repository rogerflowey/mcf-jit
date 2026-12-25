package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.jit.abi.CompiledMacroEntry;
import com.mcfjit.jit.abi.CompiledPlainEntry;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Loads generated JVM bytecode as an unloadable Java 21 hidden class via
 * {@link MethodHandles.Lookup#defineHiddenClassWithClassData(byte[], Object, boolean, MethodHandles.Lookup.ClassOption...)}
 * WITHOUT {@code ClassOption.STRONG}, so retired/reloaded datapack functions unload cleanly on GC.
 */
public final class HiddenClassLoader {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    public static final String GENERATED_PACKAGE_PREFIX = "com/mcfjit/jit/codegen/";
    /** System property enabling full IR + Lowered CFG/SSA + ASM CheckClassAdapter verification on compile. */
    public static final String VERIFY_SYS_PROP = "mcfjit.verify";
    /** Optional system property causing verification failures to throw immediately instead of falling back. */
    public static final String VERIFY_FAIL_FAST_SYS_PROP = "mcfjit.verify.failFast";

    private HiddenClassLoader() {}

    /** Returns {@code true} iff {@code -Dmcfjit.verify=true} is active. */
    public static boolean isGlobalVerifyEnabled() {
        return Boolean.getBoolean(VERIFY_SYS_PROP);
    }

    /** Returns {@code true} iff {@code -Dmcfjit.verify.failFast=true} is active. */
    public static boolean isGlobalVerifyFailFast() {
        return Boolean.getBoolean(VERIFY_FAIL_FAST_SYS_PROP);
    }

    /**
     * Compact handle to an unloadable hidden JIT class (ADR-7).
     * <p>
     * Intentionally retains ONLY {@code hiddenClass}, {@code entryHandle}, and lightweight debug size
     * metrics — NEVER retaining raw {@code byte[]} classfiles or {@link ConstPool} arrays on live
     * production runtime slots.
     */
    public record LoadedClass(
            Class<?> hiddenClass,
            MethodHandle entryHandle,
            int bytecodeSize,
            int constPoolSize,
            MethodHandle checkedEntryHandle,
            MethodHandle faultTokenSetter,
            CompiledPlainEntry plainEntry,
            CompiledMacroEntry macroEntry
    ) {
        /** Source-compatible 4-arg constructor without optional checked/SAM bridges. */
        public LoadedClass(
                Class<?> hiddenClass,
                MethodHandle entryHandle,
                int bytecodeSize,
                int constPoolSize
        ) {
            this(hiddenClass, entryHandle, bytecodeSize, constPoolSize, null, null, null, null);
        }

        /** Source-compatible constructor extracting size metrics without retaining raw buffers. */
        public LoadedClass(
                Class<?> hiddenClass,
                MethodHandle entryHandle,
                byte[] bytecode,
                ConstPool constPool
        ) {
            this(hiddenClass, entryHandle,
                    bytecode != null ? bytecode.length : 0,
                    constPool != null ? constPool.size() : 0,
                    null, null, null, null);
        }

        /** Binds the runtime slot fault token once before publishing {@link #checkedEntryHandle()}. */
        public void bindFaultToken(Object token) {
            if (faultTokenSetter != null) {
                try {
                    faultTokenSetter.invokeExact(token);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable t) {
                    throw new IllegalStateException("Failed to bind fault token on hidden class", t);
                }
            }
        }
    }

    public static final String CHECKED_ENTRY_NAME = "$runChecked";
    public static final String FAULT_TOKEN_FIELD = "$mcfjitFaultToken";

    public static LoadedClass defineHidden(
            byte[] bytecode,
            ConstPool constPool,
            String entryMethodName,
            MethodType entryMethodType
    ) {
        try {
            // Pass unmodifiable List view of ConstPool array as classData for MethodHandles.classDataAt.
            // Explicitly pass NO ClassOption.STRONG so hidden classes unload cleanly on /reload GC!
            MethodHandles.Lookup hiddenLookup = LOOKUP.defineHiddenClassWithClassData(
                    bytecode,
                    constPool.asClassDataList(),
                    false
            );
            Class<?> cls = hiddenLookup.lookupClass();
            MethodHandle mh = hiddenLookup.findStatic(cls, entryMethodName, entryMethodType);
            MethodHandle checkedMh = null;
            MethodHandle tokenSetter = null;
            CompiledPlainEntry plainEntry = null;
            CompiledMacroEntry macroEntry = null;
            try {
                checkedMh = hiddenLookup.findStatic(cls, CHECKED_ENTRY_NAME, entryMethodType);
                tokenSetter = hiddenLookup.findStaticSetter(cls, FAULT_TOKEN_FIELD, Object.class);
            } catch (NoSuchMethodException | NoSuchFieldException ignored) {
                // Predicates / legacy classes without $runChecked stay fully compatible.
            }
            if (CompiledPlainEntry.class.isAssignableFrom(cls)) {
                plainEntry = (CompiledPlainEntry) hiddenLookup.findConstructor(cls, MethodType.methodType(void.class)).invoke();
            } else if (CompiledMacroEntry.class.isAssignableFrom(cls)) {
                macroEntry = (CompiledMacroEntry) hiddenLookup.findConstructor(cls, MethodType.methodType(void.class)).invoke();
            }
            return new LoadedClass(cls, mh, bytecode.length, constPool.size(),
                    checkedMh, tokenSetter, plainEntry, macroEntry);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden JIT class", t);
        }
    }

    /**
     * Defines an unloadable non-{@code STRONG} hidden class with {@code constPool} bound as
     * {@code classData}, instantiates its public no-arg constructor, and returns it typed as
     * {@code iface} (used by Wave R3 single-class fused Parse+IR HiddenClasses).
     */
    public static <T> T defineHiddenInstance(
            byte[] bytecode,
            ConstPool constPool,
            Class<T> iface
    ) {
        try {
            MethodHandles.Lookup hiddenLookup = LOOKUP.defineHiddenClassWithClassData(
                    bytecode,
                    constPool.asClassDataList(),
                    false
            );
            Class<?> cls = hiddenLookup.lookupClass();
            MethodHandle ctor = hiddenLookup.findConstructor(cls, MethodType.methodType(void.class));
            return iface.cast(ctor.invoke());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden JIT instance class", t);
        }
    }

    /**
     * Resolves a direct monomorphic {@link MethodHandle} to {@code methodName} on a hidden-class
     * instance defined by {@link #defineHiddenInstance}, bound to {@code hiddenInstance} so callers
     * can install it directly into a {@link java.lang.invoke.MutableCallSite} without megamorphic
     * {@code invokeinterface} dispatch.
     */
    public static MethodHandle findBoundVirtual(
            Object hiddenInstance,
            String methodName,
            MethodType methodType
    ) {
        if (hiddenInstance == null) {
            return null;
        }
        try {
            return LOOKUP.findVirtual(hiddenInstance.getClass(), methodName, methodType)
                    .bindTo(hiddenInstance);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Runs OW2 ASM {@link CheckClassAdapter#verify} (full bytecode + stack-map + dataflow verifier).
     * Throws {@link AssertionError} if any bytecode verification error is detected.
     */
    public static void verifyBytecode(byte[] bytecode) {
        verifyBytecode(bytecode, HiddenClassLoader.class.getClassLoader());
    }

    /**
     * Runs OW2 ASM {@link CheckClassAdapter#verify} using an explicit {@link ClassLoader}
     * (e.g. when verifying a fused HiddenClass implementing an interface from another module).
     */
    public static void verifyBytecode(byte[] bytecode, ClassLoader loader) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        ClassReader cr = new ClassReader(bytecode);
        CheckClassAdapter.verify(cr, loader != null ? loader : HiddenClassLoader.class.getClassLoader(), false, pw);
        pw.flush();
        String output = sw.toString().trim();
        if (!output.isEmpty()) {
            throw new AssertionError("ASM CheckClassAdapter verification failed:\n" + output);
        }
    }

    /**
     * Measures exact bytecode length (in bytes) of every method in the generated classfile
     * (useful to verify HotSpot C2 {@code HugeMethodLimit = 8000} splitting budget {@code < 6000}).
     * <p>
     * Parses constant-pool UTF-8 offsets and method {@code Code} attribute lengths directly from
     * {@code bytecode} in a single linear pass with zero ASM tree/writer allocations.
     */
    public static Map<String, Integer> measureMethodBytecodeSizes(byte[] bytecode) {
        Map<String, Integer> sizes = new LinkedHashMap<>();
        int idx = 8; // magic (4) + minor (2) + major (2)
        int cpCount = u2(bytecode, idx);
        idx += 2;
        int[] utf8Off = new int[cpCount];
        int[] utf8Len = new int[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = bytecode[idx++] & 0xFF;
            switch (tag) {
                case 1 -> { // CONSTANT_Utf8
                    int len = u2(bytecode, idx);
                    idx += 2;
                    utf8Off[i] = idx;
                    utf8Len[i] = len;
                    idx += len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> idx += 4;
                case 5, 6 -> { idx += 8; i++; }
                case 7, 8, 16, 19, 20 -> idx += 2;
                case 15 -> idx += 3;
                default -> throw new IllegalStateException("Unknown CP tag: " + tag);
            }
        }
        idx += 6; // access_flags (2) + this_class (2) + super_class (2)
        int ifaces = u2(bytecode, idx);
        idx += 2 + 2 * ifaces;
        int fields = u2(bytecode, idx);
        idx += 2;
        for (int f = 0; f < fields; f++) {
            idx += 6; // access_flags + name_index + descriptor_index
            int attrs = u2(bytecode, idx);
            idx += 2;
            for (int a = 0; a < attrs; a++) {
                int alen = u4(bytecode, idx + 2);
                idx += 6 + alen;
            }
        }
        int methods = u2(bytecode, idx);
        idx += 2;
        for (int m = 0; m < methods; m++) {
            int nameIdx = u2(bytecode, idx + 2);
            idx += 6; // access_flags (2) + name_index (2) + descriptor_index (2)
            String methodName = new String(bytecode, utf8Off[nameIdx], utf8Len[nameIdx], StandardCharsets.UTF_8);
            int attrs = u2(bytecode, idx);
            idx += 2;
            int codeLen = 0;
            for (int a = 0; a < attrs; a++) {
                int attrNameIdx = u2(bytecode, idx);
                int alen = u4(bytecode, idx + 2);
                if (isCodeAttrName(bytecode, utf8Off[attrNameIdx], utf8Len[attrNameIdx])) {
                    codeLen = u4(bytecode, idx + 6 + 4); // skip max_stack(2)+max_locals(2) -> code_length(4)
                }
                idx += 6 + alen;
            }
            sizes.put(methodName, codeLen);
        }
        return sizes;
    }

    private static boolean isCodeAttrName(byte[] b, int off, int len) {
        return len == 4
                && b[off] == 'C'
                && b[off + 1] == 'o'
                && b[off + 2] == 'd'
                && b[off + 3] == 'e';
    }

    private static int u2(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int u4(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
}
