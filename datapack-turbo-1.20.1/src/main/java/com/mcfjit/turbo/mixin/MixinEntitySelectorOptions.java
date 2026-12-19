package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.entity.IndexedEntitySelectorParser;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.advancements.critereon.NbtPredicate;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Wraps {@code "tag"} and {@code "nbt"} selector option handlers at registration time in MC 1.20.1.
 */
@Mixin(EntitySelectorOptions.class)
public abstract class MixinEntitySelectorOptions {

    @Unique
    private static boolean dpturbo$wrappingOption = false;

    @Shadow
    private static void register(
            String id,
            EntitySelectorOptions.Modifier handler,
            Predicate<EntitySelectorParser> predicate,
            Component description
    ) {
        throw new AssertionError();
    }

    @Inject(method = "register", at = @At("HEAD"), cancellable = true)
    private static void dpturbo$wrapSelectorOptions(
            String id,
            EntitySelectorOptions.Modifier handler,
            Predicate<EntitySelectorParser> predicate,
            Component description,
            CallbackInfo ci
    ) {
        if (dpturbo$wrappingOption) {
            return;
        }
        if ("tag".equals(id)) {
            dpturbo$wrappingOption = true;
            try {
                register(id, parser -> {
                    StringReader reader = parser.getReader();
                    int start = reader.getCursor();
                    handler.handle(parser);
                    int end = reader.getCursor();
                    if (end > start && parser instanceof IndexedEntitySelectorParser indexed) {
                        String raw = reader.getString().substring(start, end).trim();
                        if (!raw.isEmpty() && raw.charAt(0) != '!') {
                            indexed.dpturbo$addPositiveTag(raw);
                        }
                    }
                }, predicate, description);
            } finally {
                dpturbo$wrappingOption = false;
            }
            ci.cancel();
        } else if ("nbt".equals(id)) {
            dpturbo$wrappingOption = true;
            try {
                register(id, parser -> {
                    boolean invert = parser.shouldInvertValue();
                    CompoundTag expected = new TagParser(parser.getReader()).readStruct();
                    int size = expected.size();
                    String singleKey = (size == 1) ? expected.getAllKeys().iterator().next() : null;
                    Set<String> wantedKeys = (size > 1) ? Set.copyOf(expected.getAllKeys()) : null;
                    parser.addPredicate(entity -> {
                        if (entity != null && TurboConfig.isNbtFilterEnabled()) {
                            boolean matched;
                            if (size == 0) {
                                TurboStats.recordNbtFilteredPredicate();
                                matched = true;
                            } else if (size == 1) {
                                matched = EntityNbtFilterBridge.matchesNbtPredicateSingle(entity, expected, singleKey);
                            } else {
                                matched = EntityNbtFilterBridge.matchesNbtPredicateMulti(entity, expected, wantedKeys);
                            }
                            return matched != invert;
                        }
                        return NbtUtils.compareNbt(expected, NbtPredicate.getEntityTagToCompare(entity), true) != invert;
                    });
                }, predicate, description);
            } finally {
                dpturbo$wrappingOption = false;
            }
            ci.cancel();
        }
    }
}
