package com.mcfjit.indices.mixin;

import com.mcfjit.indices.entity.IndexedEntitySelectorParser;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;

/**
 * Wraps the {@code "tag"} selector option handler at registration time to capture positive
 * (non-inverted, non-empty) required tags onto {@link EntitySelectorParser}.
 */
@Mixin(EntitySelectorOptions.class)
public abstract class MixinEntitySelectorOptions {

    @Unique
    private static boolean dpindex$wrappingTag = false;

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
    private static void dpindex$wrapTagOption(
            String id,
            EntitySelectorOptions.Modifier handler,
            Predicate<EntitySelectorParser> predicate,
            Component description,
            CallbackInfo ci
    ) {
        if (!dpindex$wrappingTag && "tag".equals(id)) {
            dpindex$wrappingTag = true;
            try {
                register(id, parser -> {
                    StringReader reader = parser.getReader();
                    int start = reader.getCursor();
                    handler.handle(parser);
                    int end = reader.getCursor();
                    if (end > start && parser instanceof IndexedEntitySelectorParser indexed) {
                        String raw = reader.getString().substring(start, end).trim();
                        if (!raw.isEmpty() && raw.charAt(0) != '!') {
                            indexed.dpindex$addPositiveTag(raw);
                        }
                    }
                }, predicate, description);
            } finally {
                dpindex$wrappingTag = false;
            }
            ci.cancel();
        }
    }
}
