package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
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

    private HiddenClassLoader() {}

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
            int constPoolSize
    ) {
        /** Source-compatible constructor extracting size metrics without retaining raw buffers. */
        public LoadedClass(
                Class<?> hiddenClass,
                MethodHandle entryHandle,
                byte[] bytecode,
                ConstPool constPool
        ) {
            this(hiddenClass, entryHandle,
                    bytecode != null ? bytecode.length : 0,
                    constPool != null ? constPool.size() : 0);
        }
    }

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
            return new LoadedClass(cls, mh, bytecode.length, constPool.size());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden JIT class", t);
        }
    }

    /**
     * Runs OW2 ASM {@link CheckClassAdapter#verify} (full bytecode + stack-map + dataflow verifier).
     * Throws {@link AssertionError} if any bytecode verification error is detected.
     */
    public static void verifyBytecode(byte[] bytecode) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        ClassReader cr = new ClassReader(bytecode);
        CheckClassAdapter.verify(cr, HiddenClassLoader.class.getClassLoader(), false, pw);
        pw.flush();
        String output = sw.toString().trim();
        if (!output.isEmpty()) {
            throw new AssertionError("ASM CheckClassAdapter verification failed:\n" + output);
        }
    }

    /**
     * Measures exact bytecode length (in bytes) of every method in the generated classfile
     * (useful to verify HotSpot C2 {@code HugeMethodLimit = 8000} splitting budget {@code < 6000}).
     */
    public static Map<String, Integer> measureMethodBytecodeSizes(byte[] bytecode) {
        Map<String, Integer> sizes = new LinkedHashMap<>();
        ClassReader cr = new ClassReader(bytecode);
        org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
        cr.accept(cn, 0);
        // Re-measure via a lightweight writer per method or direct Code attribute byte count:
        // Read exact Code attribute length from the classfile bytes cleanly via ClassVisitor + Label offsets!
        ClassReader cr2 = new ClassReader(bytecode);
        cr2.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                org.objectweb.asm.ClassWriter mini = new org.objectweb.asm.ClassWriter(0);
                mini.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "MeasureTmp", null, "java/lang/Object", null);
                MethodVisitor mv = mini.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitEnd() {
                        super.visitEnd();
                        mini.visitEnd();
                        sizes.put(name, extractSingleMethodCodeLength(mini.toByteArray()));
                    }
                };
            }
        }, 0);
        return sizes;
    }

    private static int extractSingleMethodCodeLength(byte[] classBytes) {
        // Parse constant pool + single method Code attribute length directly from JVM classfile spec
        int idx = 8; // magic (4) + minor (2) + major (2)
        int cpCount = u2(classBytes, idx);
        idx += 2;
        String[] utf8 = new String[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = classBytes[idx++] & 0xFF;
            switch (tag) {
                case 1 -> { // Utf8
                    int len = u2(classBytes, idx);
                    idx += 2;
                    utf8[i] = new String(classBytes, idx, len, java.nio.charset.StandardCharsets.UTF_8);
                    idx += len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> idx += 4;
                case 5, 6 -> { idx += 8; i++; }
                case 7, 8, 16, 19, 20 -> idx += 2;
                case 15 -> idx += 3;
                default -> throw new IllegalStateException("Unknown CP tag: " + tag);
            }
        }
        idx += 6; // access, this, super
        int ifaces = u2(classBytes, idx); idx += 2 + 2 * ifaces;
        int fields = u2(classBytes, idx); idx += 2;
        for (int f = 0; f < fields; f++) {
            idx += 6;
            int attrs = u2(classBytes, idx); idx += 2;
            for (int a = 0; a < attrs; a++) {
                int alen = u4(classBytes, idx + 2);
                idx += 6 + alen;
            }
        }
        int methods = u2(classBytes, idx); idx += 2;
        for (int m = 0; m < methods; m++) {
            idx += 6;
            int attrs = u2(classBytes, idx); idx += 2;
            for (int a = 0; a < attrs; a++) {
                int nameIdx = u2(classBytes, idx);
                int alen = u4(classBytes, idx + 2);
                if ("Code".equals(utf8[nameIdx])) {
                    return u4(classBytes, idx + 6 + 4); // skip max_stack(2)+max_locals(2) -> code_length(4)
                }
                idx += 6 + alen;
            }
        }
        return 0;
    }

    private static int u2(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int u4(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
}
