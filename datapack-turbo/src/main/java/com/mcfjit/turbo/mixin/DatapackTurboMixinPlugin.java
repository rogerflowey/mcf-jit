package com.mcfjit.turbo.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC-version-specific mixins cleanly by
 * runtime class resource presence (without early classloading or brittle JSON line-filtering).
 * <p>
 * Gates {@code MixinPlayerFilterGuard} strictly on MC {@code < 1.21.6} (where
 * {@code net/minecraft/world/level/storage/ValueOutput.class} is absent and
 * {@code MixinPlayerFilterGuard.class} is packaged from {@code src/pre1216}) and
 * {@code MixinPlayerValueOutputFilterGuard} strictly on MC {@code >= 1.21.6} (where
 * {@code ValueOutput.class} is present).
 */
public final class DatapackTurboMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.turbo.mixin.";
    private static final String PRE_1216_SIMPLE_NAME = "MixinPlayerFilterGuard";
    private static final String PRE_1216_FULL_NAME = MIXIN_PREFIX + PRE_1216_SIMPLE_NAME;
    private static final String POST_1216_SIMPLE_NAME = "MixinPlayerValueOutputFilterGuard";
    private static final String POST_1216_FULL_NAME = MIXIN_PREFIX + POST_1216_SIMPLE_NAME;
    private static final String VALUE_OUTPUT_RESOURCE = "net/minecraft/world/level/storage/ValueOutput.class";

    private boolean isPre1216;
    private boolean isPost1216;

    @Override
    public void onLoad(String mixinPackage) {
        boolean hasValueOutput = hasResource(VALUE_OUTPUT_RESOURCE);
        this.isPre1216 = !hasValueOutput && hasClassResource(PRE_1216_FULL_NAME);
        this.isPost1216 = hasValueOutput && hasClassResource(POST_1216_FULL_NAME);
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (PRE_1216_FULL_NAME.equals(mixinClassName)) {
            return this.isPre1216 && hasClassResource(mixinClassName);
        }
        if (POST_1216_FULL_NAME.equals(mixinClassName)) {
            return this.isPost1216 && hasClassResource(mixinClassName);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        if (this.isPre1216) {
            return List.of(PRE_1216_SIMPLE_NAME);
        }
        if (this.isPost1216) {
            return List.of(POST_1216_SIMPLE_NAME);
        }
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    public boolean isPre1216() {
        return this.isPre1216;
    }

    public boolean isPost1216() {
        return this.isPost1216;
    }

    private static boolean hasClassResource(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        return hasResource(className.replace('.', '/') + ".class");
    }

    private static boolean hasResource(String resourcePath) {
        ClassLoader own = DatapackTurboMixinPlugin.class.getClassLoader();
        if (own != null && own.getResource(resourcePath) != null) {
            return true;
        }
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        return ctx != null && ctx != own && ctx.getResource(resourcePath) != null;
    }
}
