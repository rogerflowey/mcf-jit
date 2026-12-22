package com.mcfjit.turbo.command;

//? if >=26.3 {
import net.minecraft.network.chat.CommonComponents;
//? }
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

/**
 * Private identity sentinels and exact Vanilla name-computation helpers backing
 * {@link com.mcfjit.turbo.mixin.MixinCommandSourceStack} across MC 26.1.2 (eager field
 * deferral via sentinels) and MC 26.3 / 26.4.1 (lazy {@code NamesProvider} per-instance caching)
 * (Stage 3A.1).
 */
public final class LazyCommandSourceNames {

    /** Non-interned identity sentinel for an uncomputed lazy {@code CommandSourceStack.textName} (MC &lt; 26.3). */
    @SuppressWarnings("StringOperationCanBeSimplified")
    public static final String LAZY_TEXT_SENTINEL = new String("dpturbo$lazy_text");

    /** Unique identity sentinel for an uncomputed lazy {@code CommandSourceStack.displayName} (MC &lt; 26.3). */
    public static final Component LAZY_DISPLAY_SENTINEL = Component.literal("dpturbo$lazy_display");

    private LazyCommandSourceNames() {}

    public static String computeTextName(@Nullable Entity entity) {
        if (entity == null) {
            return "";
        }
        return entity.getPlainTextName();
    }

    public static Component computeDisplayName(@Nullable Entity entity) {
        if (entity == null) {
            //? if >=26.3 {
            return CommonComponents.EMPTY;
            //? } else {
            //return Component.empty();
            //? }
        }
        return entity.getDisplayName();
    }
}
