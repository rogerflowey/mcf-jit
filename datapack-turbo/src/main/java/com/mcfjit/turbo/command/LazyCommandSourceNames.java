package com.mcfjit.turbo.command;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

/**
 * Private identity sentinels and exact Vanilla name-computation helpers backing
 * {@link com.mcfjit.turbo.mixin.MixinCommandSourceStack} (Stage 3A.1).
 * <p>
 * Using dedicated non-interned identity sentinel objects guarantees:
 * <ul>
 *   <li>Chained {@code CommandSourceStack.with*()} calls (e.g. {@code withEntity(e).withPosition(...)})
 *       automatically propagate the lazy sentinel untouched without hooking every {@code with*()} method.</li>
 *   <li>A caller's real {@code textName} or {@code displayName} (even empty strings or components) can
 *       NEVER collide by reference identity ({@code ==}) with the lazy sentinels.</li>
 *   <li>Neither {@code textName} nor {@code displayName} is ever {@code null}.</li>
 * </ul>
 */
public final class LazyCommandSourceNames {

    /** Non-interned identity sentinel for an uncomputed lazy {@code CommandSourceStack.textName}. */
    @SuppressWarnings("StringOperationCanBeSimplified")
    public static final String LAZY_TEXT_SENTINEL = new String("dpturbo$lazy_text");

    /** Unique identity sentinel for an uncomputed lazy {@code CommandSourceStack.displayName}. */
    public static final Component LAZY_DISPLAY_SENTINEL = Component.literal("dpturbo$lazy_display");

    private LazyCommandSourceNames() {}

    public static String computeTextName(@Nullable Entity entity) {
        if (entity == null) {
            return "";
        }
        //? if >=1.21.11 {
        return entity.getPlainTextName();
        //? } else {
        //return entity.getName().getString();
        //? }
    }

    public static Component computeDisplayName(@Nullable Entity entity) {
        if (entity == null) {
            return Component.empty();
        }
        return entity.getDisplayName();
    }
}
