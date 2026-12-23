package com.mcfjit.jit.codegen;

import org.objectweb.asm.ClassWriter;

/**
 * {@link ClassWriter} with {@code COMPUTE_FRAMES} that gracefully falls back to {@code java/lang/Object}
 * when computing common superclasses for version-specific target types not loaded on the compiler classpath
 * (e.g. {@code net.minecraft.*} descriptors in cross-version tests), while NEVER swallowing
 * {@link VirtualMachineError} ({@link OutOfMemoryError}, {@link StackOverflowError}, etc.).
 */
public final class SafeClassWriter extends ClassWriter {

    private final ClassLoader frameClassLoader;

    public SafeClassWriter() {
        this(ClassWriter.COMPUTE_FRAMES, null);
    }

    public SafeClassWriter(int flags) {
        this(flags, null);
    }

    public SafeClassWriter(int flags, ClassLoader frameClassLoader) {
        super(flags);
        this.frameClassLoader = frameClassLoader;
    }

    @Override
    protected ClassLoader getClassLoader() {
        return frameClassLoader != null ? frameClassLoader : SafeClassWriter.class.getClassLoader();
    }

    @Override
    protected String getCommonSuperClass(String type1, String type2) {
        if (type1.equals(type2)) {
            return type1;
        }
        try {
            return super.getCommonSuperClass(type1, type2);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            // Handles ClassNotFoundException / TypeNotPresentException / NoClassDefFoundError / LinkageError
            return "java/lang/Object";
        }
    }
}
