package com.mcfjit.fabric12111.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC {@code >=1.21.2} specific mixins cleanly
 * by runtime class resource presence without brittle JSON filtering (Stage 3C.1).
 * <p>
 * {@code InvokerContextMap} is omitted from static {@code mcf_jit.mixins.json} and returned
 * dynamically from {@link #getMixins()} ONLY when running on MC {@code >=1.21.2} (where
 * {@code net.minecraft.util.context.ContextMap} and the compiled mixin class both exist),
 * so MC 1.21.1 never attempts to load it.
 */
public final class McfJitMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.fabric12111.mixin.";
    private static final String CONTEXT_MAP_RESOURCE = "net/minecraft/util/context/ContextMap.class";
    private static final String INVOKER_CONTEXT_MAP_SIMPLE = "InvokerContextMap";
    private static final String INVOKER_CONTEXT_MAP_FQN = MIXIN_PREFIX + INVOKER_CONTEXT_MAP_SIMPLE;

    private boolean hasContextMap;

    @Override
    public void onLoad(String mixinPackage) {
        this.hasContextMap = hasResource(CONTEXT_MAP_RESOURCE)
                && hasClassResource(INVOKER_CONTEXT_MAP_FQN);
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (INVOKER_CONTEXT_MAP_FQN.equals(mixinClassName)) {
            return this.hasContextMap && hasClassResource(targetClassName);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return this.hasContextMap ? List.of(INVOKER_CONTEXT_MAP_SIMPLE) : null;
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
