package com.mcfjit.fabric12111.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC 26.4+ specific mixins cleanly by runtime
 * class resource presence without brittle JSON filtering (ADR-4).
 */
public final class McfJitMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.fabric12111.mixin.";

    private static final Set<String> MC_26_4_PLUS_MIXINS = Set.of(
            MIXIN_PREFIX + "AccessorCommandBox",
            MIXIN_PREFIX + "AccessorValidationWrapper"
    );

    private boolean is264Plus;

    @Override
    public void onLoad(String mixinPackage) {
        this.is264Plus = hasClassResource("net.minecraft.commands.CommandBox")
                && hasClassResource("net.minecraft.commands.arguments.ValidationWrapper");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (MC_26_4_PLUS_MIXINS.contains(mixinClassName)) {
            return is264Plus && hasClassResource(mixinClassName) && hasClassResource(targetClassName);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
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
        String path = className.replace('.', '/') + ".class";
        ClassLoader own = McfJitMixinPlugin.class.getClassLoader();
        if (own != null && own.getResource(path) != null) {
            return true;
        }
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        return ctx != null && ctx != own && ctx.getResource(path) != null;
    }
}
