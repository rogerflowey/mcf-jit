package com.mcfjit.fabric12111.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Standard {@link IMixinConfigPlugin} gating MC 26.4+ specific mixins cleanly by runtime
 * class resource presence without brittle JSON filtering (ADR-4).
 * <p>
 * MC 26.4+ mixins ({@code AccessorCommandBox}, {@code AccessorValidationWrapper}) are omitted
 * from static {@code mcf_jit.mixins.json} and returned dynamically from {@link #getMixins()}
 * ONLY when running on MC {@code >=26.4} (where {@code CommandParser.class}, target classes,
 * and the mixin {@code .class} resources all exist) so Sponge Mixin never attempts to load
 * non-existent mixin classes on MC 26.1.2 / 26.3 before {@link #shouldApplyMixin}.
 */
public final class McfJitMixinPlugin implements IMixinConfigPlugin {

    private static final String MIXIN_PREFIX = "com.mcfjit.fabric12111.mixin.";
    private static final String COMMAND_PARSER_RESOURCE = "net/minecraft/commands/functions/CommandParser.class";

    private static final List<String> MC_26_4_PLUS_SIMPLE_NAMES = List.of(
            "AccessorBrigadierWrapperArgument",
            "AccessorCommandBox",
            "AccessorValidationWrapper"
    );

    private static final Set<String> MC_26_4_PLUS_MIXINS = Set.of(
            MIXIN_PREFIX + "AccessorBrigadierWrapperArgument",
            MIXIN_PREFIX + "AccessorCommandBox",
            MIXIN_PREFIX + "AccessorValidationWrapper"
    );

    private boolean is264Plus;

    @Override
    public void onLoad(String mixinPackage) {
        this.is264Plus = hasResource(COMMAND_PARSER_RESOURCE)
                && hasClassResource("net.minecraft.commands.CommandBox")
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
        if (!this.is264Plus) {
            return null;
        }
        List<String> active = new ArrayList<>(MC_26_4_PLUS_SIMPLE_NAMES.size());
        for (String simpleName : MC_26_4_PLUS_SIMPLE_NAMES) {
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

    public boolean is264Plus() {
        return is264Plus;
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
