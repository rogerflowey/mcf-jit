package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.entity.IndexedEntitySelectorParser;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Compositionally wraps selector option handlers at registration time (ADR-6):
 * <ul>
 *   <li>{@code "tag"}: delegates to the registered handler and captures positive required tags onto
 *       {@link EntitySelectorParser} for O(1) secondary entity index lookups.</li>
 *   <li>{@code "type"}: delegates to the registered handler and captures positive {@code #tag}
 *       entity-type tags for secondary entity index candidate selection.</li>
 *   <li>{@code "nbt"}: accelerates Vanilla's {@code nbt} handler through {@link EntityNbtFilterBridge}
 *       while preserving any third-party modded {@code nbt} handler untouched and falling back
 *       cleanly to Vanilla when NBT filtering is disabled.</li>
 * </ul>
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

    @Unique
    private static boolean dpturbo$isVanillaOptionHandler(EntitySelectorOptions.Modifier handler) {
        return handler != null
                && handler.getClass().getName().startsWith(EntitySelectorOptions.class.getName());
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
        } else if ("type".equals(id)) {
            dpturbo$wrappingOption = true;
            try {
                register(id, parser -> {
                    StringReader reader = parser.getReader();
                    int start = reader.getCursor();
                    handler.handle(parser);
                    int end = reader.getCursor();
                    if (end > start && parser instanceof IndexedEntitySelectorParser indexed) {
                        String raw = reader.getString().substring(start, end).trim();
                        if (raw.length() > 1 && raw.charAt(0) == '#') {
                            net.minecraft.resources.Identifier tagId =
                                    net.minecraft.resources.Identifier.tryParse(raw.substring(1).trim());
                            if (tagId != null) {
                                indexed.dpturbo$addPositiveTypeTag(TagKey.create(Registries.ENTITY_TYPE, tagId));
                            }
                        }
                    }
                }, predicate, description);
            } finally {
                dpturbo$wrappingOption = false;
            }
            ci.cancel();
        } else if ("nbt".equals(id) && dpturbo$isVanillaOptionHandler(handler)) {
            dpturbo$wrappingOption = true;
            try {
                register(id, parser -> {
                    boolean invert = parser.shouldInvertValue();
                    //? if >=1.21.5 {
                    CompoundTag expected = TagParser.parseCompoundAsArgument(parser.getReader());
                    int size = expected.size();
                    String singleKey = (size == 1) ? expected.keySet().iterator().next() : null;
                    Set<String> wantedKeys = (size > 1) ? Set.copyOf(expected.keySet()) : null;
                    //? } else {
                    //CompoundTag expected = new TagParser(parser.getReader()).readStruct();
                    //int size = expected.size();
                    //String singleKey = (size == 1) ? expected.getAllKeys().iterator().next() : null;
                    //Set<String> wantedKeys = (size > 1) ? Set.copyOf(expected.getAllKeys()) : null;
                    //? }
                    parser.addPredicate(entity -> {
                        if (entity != null) {
                            MinecraftServer server = TurboServerAccess.serverOf(entity);
                            if (TurboConfig.isNbtFilterEnabled(server)) {
                                boolean matched;
                                if (size == 0) {
                                    matched = EntityNbtFilterBridge.matchesEmptyNbtPredicateChecked(entity, server);
                                } else if (size == 1) {
                                    matched = EntityNbtFilterBridge.matchesNbtPredicateSingleChecked(entity, expected, singleKey, server);
                                } else {
                                    matched = EntityNbtFilterBridge.matchesNbtPredicateMultiChecked(entity, expected, wantedKeys, server);
                                }
                                return matched != invert;
                            }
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
