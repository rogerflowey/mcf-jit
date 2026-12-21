package com.mcfjit.turbo.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC-version-specific mixins cleanly by
 * runtime class resource presence (without early classloading or brittle JSON line-filtering).
 * <p>
 * Version-conditional mixins are omitted from static {@code datapack_turbo.mixins.json} and
 * returned dynamically from {@link #getMixins()} ONLY for the active MC 26.x generation so
 * Sponge Mixin never attempts to load excluded mixin classes before {@link #shouldApplyMixin}.
 */
public final class DatapackTurboMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.turbo.mixin.";

    private static final List<String> PRE_26_3_SIMPLE_NAMES = List.of(
            "AccessorContextAwarePredicate",
            "AccessorIntRange",
            "MixinConditionReference",
            "MixinContextAwarePredicate"
    );

    private static final List<String> MC_26_3_PLUS_SIMPLE_NAMES = List.of(
            "AccessorEntityPredicate",
            "AccessorIntRangeLine"
    );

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

    //? if >=26.3 {
    private static final boolean COMPILED_263_PLUS = true;
    //? } else {
    //private static final boolean COMPILED_263_PLUS = false;
    //? }

    private boolean is263Plus;

    @Override
    public void onLoad(String mixinPackage) {
        this.is263Plus = COMPILED_263_PLUS;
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
        List<String> candidates = this.is263Plus ? MC_26_3_PLUS_SIMPLE_NAMES : PRE_26_3_SIMPLE_NAMES;
        List<String> active = new ArrayList<>(candidates.size());
        for (String simpleName : candidates) {
            if (hasClassResource(MIXIN_PREFIX + simpleName)) {
                active.add(simpleName);
            }
        }
        return active.isEmpty() ? null : List.copyOf(active);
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
