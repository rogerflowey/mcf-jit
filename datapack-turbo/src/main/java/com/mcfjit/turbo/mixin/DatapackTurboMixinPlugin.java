package com.mcfjit.turbo.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC-version-specific mixins cleanly via
 * Stonecutter compile-time version flag plus unobfuscated mod mixin class resource checks
 * (never probing Mojmap {@code net/minecraft/...} paths that do not exist under Intermediary
 * in production JARs).
 * <p>
 * Gates {@code MixinPlayerFilterGuard} strictly on MC {@code < 1.21.6} and
 * {@code MixinPlayerValueOutputFilterGuard} strictly on MC {@code >= 1.21.6}.
 */
public final class DatapackTurboMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.turbo.mixin.";
    private static final String PRE_1216_SIMPLE_NAME = "MixinPlayerFilterGuard";
    private static final String PRE_1216_FULL_NAME = MIXIN_PREFIX + PRE_1216_SIMPLE_NAME;
    private static final String POST_1216_SIMPLE_NAME = "MixinPlayerValueOutputFilterGuard";
    private static final String POST_1216_FULL_NAME = MIXIN_PREFIX + POST_1216_SIMPLE_NAME;
    private static final String POST_1205_ENCH_SIMPLE_NAME = "AccessorEnchantmentsPredicate";
    private static final String POST_1205_ENCH_FULL_NAME = MIXIN_PREFIX + POST_1205_ENCH_SIMPLE_NAME;
    private static final String POST_1205_CUSTOM_DATA_SIMPLE_NAME = "AccessorCustomDataTag";
    private static final String POST_1205_CUSTOM_DATA_FULL_NAME = MIXIN_PREFIX + POST_1205_CUSTOM_DATA_SIMPLE_NAME;
    private static final String POST_1205_CONTAINER_INVOKER_SIMPLE_NAME = "InvokerBaseContainerBlockEntity";
    private static final String POST_1205_CONTAINER_INVOKER_FULL_NAME = MIXIN_PREFIX + POST_1205_CONTAINER_INVOKER_SIMPLE_NAME;
    private static final String POST_1205_PATCHED_COMP_MAP_SIMPLE_NAME = "MixinPatchedDataComponentMap";
    private static final String POST_1205_PATCHED_COMP_MAP_FULL_NAME = MIXIN_PREFIX + POST_1205_PATCHED_COMP_MAP_SIMPLE_NAME;
    private static final String POST_1205_ITEM_STACK_SIMPLE_NAME = "MixinItemStack";
    private static final String POST_1205_ITEM_STACK_FULL_NAME = MIXIN_PREFIX + POST_1205_ITEM_STACK_SIMPLE_NAME;
    private static final String POST_1216_ENTITY_CUSTOM_DATA_SIMPLE_NAME = "AccessorEntityCustomData";
    private static final String POST_1216_ENTITY_CUSTOM_DATA_FULL_NAME = MIXIN_PREFIX + POST_1216_ENTITY_CUSTOM_DATA_SIMPLE_NAME;
    private static final String PRE_1216_MARKER_DATA_SIMPLE_NAME = "AccessorMarkerData";
    private static final String PRE_1216_MARKER_DATA_FULL_NAME = MIXIN_PREFIX + PRE_1216_MARKER_DATA_SIMPLE_NAME;
    //? if >=1.21.6 {
    private static final boolean COMPILED_POST_1216 = true;
    //? } else {
    //private static final boolean COMPILED_POST_1216 = false;
    //? }
    //? if >=1.20.5 {
    private static final boolean COMPILED_POST_1205 = true;
    //? } else {
    //private static final boolean COMPILED_POST_1205 = false;
    //? }

    private boolean isPre1216;
    private boolean isPost1216;
    private boolean isPost1205;

    @Override
    public void onLoad(String mixinPackage) {
        this.isPre1216 = !COMPILED_POST_1216 && hasClassResource(PRE_1216_FULL_NAME);
        this.isPost1216 = COMPILED_POST_1216 && hasClassResource(POST_1216_FULL_NAME);
        this.isPost1205 = COMPILED_POST_1205 && hasClassResource(POST_1205_ENCH_FULL_NAME);
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (PRE_1216_FULL_NAME.equals(mixinClassName) || PRE_1216_MARKER_DATA_FULL_NAME.equals(mixinClassName)) {
            return this.isPre1216 && hasClassResource(mixinClassName);
        }
        if (POST_1216_FULL_NAME.equals(mixinClassName) || POST_1216_ENTITY_CUSTOM_DATA_FULL_NAME.equals(mixinClassName)) {
            return this.isPost1216 && hasClassResource(mixinClassName);
        }
        if (POST_1205_ENCH_FULL_NAME.equals(mixinClassName)
                || POST_1205_CUSTOM_DATA_FULL_NAME.equals(mixinClassName)
                || POST_1205_CONTAINER_INVOKER_FULL_NAME.equals(mixinClassName)
                || POST_1205_PATCHED_COMP_MAP_FULL_NAME.equals(mixinClassName)
                || POST_1205_ITEM_STACK_FULL_NAME.equals(mixinClassName)) {
            return this.isPost1205 && hasClassResource(mixinClassName);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        java.util.ArrayList<String> extra = new java.util.ArrayList<>(4);
        if (this.isPre1216) {
            extra.add(PRE_1216_SIMPLE_NAME);
            extra.add(PRE_1216_MARKER_DATA_SIMPLE_NAME);
        }
        if (this.isPost1216) {
            extra.add(POST_1216_SIMPLE_NAME);
            extra.add(POST_1216_ENTITY_CUSTOM_DATA_SIMPLE_NAME);
        }
        if (this.isPost1205) {
            extra.add(POST_1205_ENCH_SIMPLE_NAME);
            extra.add(POST_1205_CUSTOM_DATA_SIMPLE_NAME);
            extra.add(POST_1205_CONTAINER_INVOKER_SIMPLE_NAME);
            extra.add(POST_1205_PATCHED_COMP_MAP_SIMPLE_NAME);
            extra.add(POST_1205_ITEM_STACK_SIMPLE_NAME);
        }
        return extra.isEmpty() ? null : extra;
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
