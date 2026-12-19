package com.mcfjit.turbo.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC-version-specific mixins cleanly by
 * runtime class resource presence (without early classloading or brittle JSON line-filtering).
 */
public final class DatapackTurboMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.turbo.mixin.";

    private static final Set<String> PRE_26_3_MIXINS = Set.of(
            MIXIN_PREFIX + "AccessorContextAwarePredicate",
            MIXIN_PREFIX + "AccessorIntRange",
            MIXIN_PREFIX + "MixinConditionReference",
            MIXIN_PREFIX + "MixinContextAwarePredicate"
    );

    private static final Set<String> MC_26_3_PLUS_MIXINS = Set.of(
            MIXIN_PREFIX + "AccessorEntityPredicate",
            MIXIN_PREFIX + "AccessorIntRangeLine"
    );

    private boolean is263Plus;

    @Override
    public void onLoad(String mixinPackage) {
        this.is263Plus = hasClassResource("net.minecraft.world.level.storage.loot.IntRangePredicate$Line")
                && !hasClassResource("net.minecraft.advancements.criterion.ContextAwarePredicate");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (PRE_26_3_MIXINS.contains(mixinClassName)) {
            return !is263Plus && hasClassResource(mixinClassName) && hasClassResource(targetClassName);
        }
        if (MC_26_3_PLUS_MIXINS.contains(mixinClassName)) {
            return is263Plus && hasClassResource(mixinClassName) && hasClassResource(targetClassName);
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

    public boolean is263Plus() {
        return is263Plus;
    }

    private static boolean hasClassResource(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        String path = className.replace('.', '/') + ".class";
        ClassLoader own = DatapackTurboMixinPlugin.class.getClassLoader();
        if (own != null && own.getResource(path) != null) {
            return true;
        }
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        return ctx != null && ctx != own && ctx.getResource(path) != null;
    }
}
