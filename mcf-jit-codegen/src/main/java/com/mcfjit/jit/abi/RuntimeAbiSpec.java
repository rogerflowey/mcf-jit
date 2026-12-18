package com.mcfjit.jit.abi;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.NbtValue;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodType;
import java.util.Objects;

/**
 * MC-version-independent runtime bridge ABI specification.
 * <p>
 * {@code McfBytecodeCompiler} NEVER hardcodes {@code net.minecraft.*} class or method names:
 * every bridge {@code INVOKESTATIC} call uses {@link #runtimeOpsOwner()} and descriptors built
 * exclusively from this spec. Swapping to {@code :adapter-1.21.11} or {@code :adapter-26.x}
 * requires only supplying a version-specific {@link RuntimeAbiSpec}.
 */
public record RuntimeAbiSpec(
        String runtimeOpsOwner,
        String execStateInternalName,
        String levelInternalName,
        String entityInternalName,
        String nbtInternalName,
        Class<?> levelClass,
        Class<?> entityClass
) {
    public RuntimeAbiSpec {
        Objects.requireNonNull(runtimeOpsOwner, "runtimeOpsOwner");
        Objects.requireNonNull(execStateInternalName, "execStateInternalName");
        Objects.requireNonNull(levelInternalName, "levelInternalName");
        Objects.requireNonNull(entityInternalName, "entityInternalName");
        Objects.requireNonNull(nbtInternalName, "nbtInternalName");
    }

    public RuntimeAbiSpec(
            String runtimeOpsOwner,
            String execStateInternalName,
            String levelInternalName,
            String entityInternalName,
            String nbtInternalName
    ) {
        this(runtimeOpsOwner, execStateInternalName, levelInternalName, entityInternalName, nbtInternalName,
                Object.class, Object.class);
    }

    public static RuntimeAbiSpec forMock() {
        return new RuntimeAbiSpec(
                Type.getInternalName(MockRuntimeOps.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(MockWorld.class),
                Type.getInternalName(MockEntity.class),
                Type.getInternalName(NbtValue.class),
                MockWorld.class,
                MockEntity.class
        );
    }

    public String execStateDesc() { return "L" + execStateInternalName + ";"; }
    public String levelDesc() { return "L" + levelInternalName + ";"; }
    public String entityDesc() { return "L" + entityInternalName + ";"; }
    public String nbtDesc() { return "L" + nbtInternalName + ";"; }

    /**
     * Compiled plain function signature:
     * {@code (JitExecState state, Level level, Entity executor, double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim) -> void}
     */
    public String plainMethodDesc() {
        return "(" + execStateDesc() + levelDesc() + entityDesc() + "DDDFFILjava/lang/String;)V";
    }

    /**
     * Compiled structured macro function signature:
     * {@code (JitExecState state, Level level, Entity executor, double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim, Object[] macroArgs) -> void}
     */
    public String macroMethodDesc() {
        return "(" + execStateDesc() + levelDesc() + entityDesc() + "DDDFFILjava/lang/String;[Ljava/lang/Object;)V";
    }

    public MethodType plainMethodType() {
        return MethodType.methodType(
                void.class,
                JitExecState.class,
                levelClass,
                entityClass,
                double.class, double.class, double.class,
                float.class, float.class,
                int.class,
                String.class
        );
    }

    public MethodType macroMethodType() {
        return MethodType.methodType(
                void.class,
                JitExecState.class,
                levelClass,
                entityClass,
                double.class, double.class, double.class,
                float.class, float.class,
                int.class,
                String.class,
                Object[].class
        );
    }
}
