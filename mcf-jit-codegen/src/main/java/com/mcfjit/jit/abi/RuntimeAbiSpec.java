package com.mcfjit.jit.abi;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.OpDesc;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * MC-version-independent runtime bridge ABI specification (ADR-4).
 * <p>
 * Supports both legacy single-owner bridge classes (defaulting every {@link BridgeDomain} to
 * {@link #runtimeOpsOwner()}) and domain-partitioned multi-owner bridge classes via
 * {@link #domainOwners()} / {@link #withDomainOwners(Map)}.
 * <p>
 * Bytecode compilers NEVER hardcode {@code net.minecraft.*} class or method names: every
 * bridge {@code INVOKESTATIC} call routes through {@link #ownerFor(BridgeDomain)} /
 * {@link #ownerFor(OpDesc)} and {@link RuntimeBridgeContract}.
 */
public record RuntimeAbiSpec(
        String runtimeOpsOwner,
        String execStateInternalName,
        String levelInternalName,
        String entityInternalName,
        String nbtInternalName,
        Class<?> levelClass,
        Class<?> entityClass,
        Map<BridgeDomain, String> domainOwners
) {
    public RuntimeAbiSpec {
        Objects.requireNonNull(runtimeOpsOwner, "runtimeOpsOwner");
        Objects.requireNonNull(execStateInternalName, "execStateInternalName");
        Objects.requireNonNull(levelInternalName, "levelInternalName");
        Objects.requireNonNull(entityInternalName, "entityInternalName");
        Objects.requireNonNull(nbtInternalName, "nbtInternalName");
        EnumMap<BridgeDomain, String> normalized = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            String owner = (domainOwners != null && domainOwners.containsKey(d))
                    ? domainOwners.get(d)
                    : runtimeOpsOwner;
            normalized.put(d, Objects.requireNonNull(owner, "domain owner for " + d));
        }
        domainOwners = Collections.unmodifiableMap(normalized);
    }

    /** Legacy 7-argument single-owner constructor (maps all {@link BridgeDomain}s to {@code runtimeOpsOwner}). */
    public RuntimeAbiSpec(
            String runtimeOpsOwner,
            String execStateInternalName,
            String levelInternalName,
            String entityInternalName,
            String nbtInternalName,
            Class<?> levelClass,
            Class<?> entityClass
    ) {
        this(runtimeOpsOwner, execStateInternalName, levelInternalName, entityInternalName, nbtInternalName,
                levelClass, entityClass, defaultDomainOwners(runtimeOpsOwner));
    }

    /** Legacy 5-argument single-owner constructor (maps all {@link BridgeDomain}s to {@code runtimeOpsOwner}). */
    public RuntimeAbiSpec(
            String runtimeOpsOwner,
            String execStateInternalName,
            String levelInternalName,
            String entityInternalName,
            String nbtInternalName
    ) {
        this(runtimeOpsOwner, execStateInternalName, levelInternalName, entityInternalName, nbtInternalName,
                Object.class, Object.class, defaultDomainOwners(runtimeOpsOwner));
    }

    private static Map<BridgeDomain, String> defaultDomainOwners(String defaultOwner) {
        EnumMap<BridgeDomain, String> map = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            map.put(d, defaultOwner);
        }
        return map;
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

    /**
     * Returns a copy of this spec overriding one or more {@link BridgeDomain} owner internal names.
     */
    public RuntimeAbiSpec withDomainOwners(Map<BridgeDomain, String> overrides) {
        EnumMap<BridgeDomain, String> merged = new EnumMap<>(this.domainOwners);
        if (overrides != null) {
            for (var e : overrides.entrySet()) {
                merged.put(Objects.requireNonNull(e.getKey(), "domain"),
                        Objects.requireNonNull(e.getValue(), "owner"));
            }
        }
        return new RuntimeAbiSpec(runtimeOpsOwner, execStateInternalName, levelInternalName,
                entityInternalName, nbtInternalName, levelClass, entityClass, merged);
    }

    /**
     * Returns a copy of this spec overriding domain owners from Java {@link Class} objects.
     */
    public RuntimeAbiSpec withDomainOwnerClasses(Map<BridgeDomain, Class<?>> ownerClasses) {
        EnumMap<BridgeDomain, String> overrides = new EnumMap<>(BridgeDomain.class);
        if (ownerClasses != null) {
            for (var e : ownerClasses.entrySet()) {
                overrides.put(Objects.requireNonNull(e.getKey(), "domain"),
                        Type.getInternalName(Objects.requireNonNull(e.getValue(), "ownerClass")));
            }
        }
        return withDomainOwners(overrides);
    }

    /** Returns the JVM internal class name owning bridge methods for {@code domain}. */
    public String ownerFor(BridgeDomain domain) {
        Objects.requireNonNull(domain, "domain");
        return domainOwners.getOrDefault(domain, runtimeOpsOwner);
    }

    /** Returns the JVM internal class name owning bridge methods for {@code desc}. */
    public String ownerFor(OpDesc desc) {
        BridgeDomain domain = RuntimeBridgeContract.domainForOp(desc);
        return domain != null ? ownerFor(domain) : runtimeOpsOwner;
    }

    /**
     * Reflectively verifies EVERY method in {@link RuntimeBridgeContract} AND {@link com.mcfjit.ir.model.OpRegistry}
     * exists on the given domain-partitioned implementation classes with the EXACT JVM descriptor.
     */
    public void verifyImplementation(Map<BridgeDomain, Class<?>> domainClasses) {
        RuntimeBridgeContract.verifyImplementation(this, domainClasses);
    }

    /**
     * Single-class overload verifying EVERY method in {@link RuntimeBridgeContract} AND
     * {@link com.mcfjit.ir.model.OpRegistry} against a single monolithic bridge class.
     */
    public void verifyImplementation(Class<?> singleOwnerClass) {
        Objects.requireNonNull(singleOwnerClass, "singleOwnerClass");
        EnumMap<BridgeDomain, Class<?>> all = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            all.put(d, singleOwnerClass);
        }
        verifyImplementation(all);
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
