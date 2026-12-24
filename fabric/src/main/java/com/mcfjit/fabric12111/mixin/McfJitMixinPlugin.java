package com.mcfjit.fabric12111.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC {@code >=1.21.2} specific mixins cleanly
 * by compiled mixin {@code .class} resource presence (never probing Mojmap {@code net/minecraft/...}
 * paths that do not exist under Intermediary production jars! Stage 3C.1).
 * <p>
 * {@code InvokerContextMap} is omitted from static {@code mcf_jit.mixins.json} and returned
 * dynamically from {@link #getMixins()} ONLY when its Stonecutter-gated {@code .class} resource
 * is packaged in the jar ({@code >=1.21.2}), so MC 1.21.1 never attempts to load it and MC
 * 1.21.4/1.21.8/1.21.11 always register it under both Mojmap dev and Intermediary production!
 */
public final class McfJitMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.fabric12111.mixin.";
    private static final String INVOKER_CONTEXT_MAP_SIMPLE = "InvokerContextMap";
    private static final String INVOKER_CONTEXT_MAP_FQN = MIXIN_PREFIX + INVOKER_CONTEXT_MAP_SIMPLE;
    private static final String ACCESSOR_CUSTOM_DATA_SIMPLE = "AccessorCustomData";
    private static final String ACCESSOR_CUSTOM_DATA_FQN = MIXIN_PREFIX + ACCESSOR_CUSTOM_DATA_SIMPLE;
    //? if >=1.21.2 {
    private static final boolean COMPILED_POST_1212 = true;
    //? } else {
    //private static final boolean COMPILED_POST_1212 = false;
    //? }
    //? if >=1.20.5 {
    private static final boolean COMPILED_POST_1205 = true;
    //? } else {
    //private static final boolean COMPILED_POST_1205 = false;
    //? }

    private boolean hasContextMap;
    private boolean hasCustomData;

    @Override
    public void onLoad(String mixinPackage) {
        this.hasContextMap = COMPILED_POST_1212 && hasClassResource(INVOKER_CONTEXT_MAP_FQN);
        this.hasCustomData = COMPILED_POST_1205 && hasClassResource(ACCESSOR_CUSTOM_DATA_FQN);
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (INVOKER_CONTEXT_MAP_FQN.equals(mixinClassName)) {
            return this.hasContextMap && hasClassResource(mixinClassName);
        }
        if (ACCESSOR_CUSTOM_DATA_FQN.equals(mixinClassName)) {
            return this.hasCustomData && hasClassResource(mixinClassName);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        java.util.ArrayList<String> extra = new java.util.ArrayList<>(2);
        if (this.hasContextMap) {
            extra.add(INVOKER_CONTEXT_MAP_SIMPLE);
        }
        if (this.hasCustomData) {
            extra.add(ACCESSOR_CUSTOM_DATA_SIMPLE);
        }
        return extra.isEmpty() ? null : extra;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    private static boolean hasClassResource(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        return hasResource(className.replace('.', '/') + ".class");
    }

    private static boolean hasResource(String resourcePath) {
        ClassLoader own = McfJitMixinPlugin.class.getClassLoader();
        if (own != null && own.getResource(resourcePath) != null) {
            return true;
        }
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        return ctx != null && ctx != own && ctx.getResource(resourcePath) != null;
    }
}
