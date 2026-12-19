package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedEntitySelector;
import com.mcfjit.turbo.entity.IndexedEntitySelectorParser;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Stores positive required {@code tag=} and {@code type=#tag} constraints captured during selector
 * parsing and attaches them onto the built {@link EntitySelector}. Uses a zero-allocation
 * single-tag field for the common single-tag case (critical for macro functions re-parsed every tick).
 */
@Mixin(EntitySelectorParser.class)
public abstract class MixinEntitySelectorParser implements IndexedEntitySelectorParser {

    @Unique
    @Nullable
    private String dpturbo$singlePositiveTag;

    @Unique
    @Nullable
    private Set<String> dpturbo$positiveTags;

    @Unique
    @Nullable
    private List<TagKey<EntityType<?>>> dpturbo$positiveTypeTags;

    @Override
    public void dpturbo$addPositiveTag(String tag) {
        if (tag == null || tag.isEmpty()) return;
        if (this.dpturbo$positiveTags != null) {
            this.dpturbo$positiveTags.add(tag);
            return;
        }
        if (this.dpturbo$singlePositiveTag == null) {
            this.dpturbo$singlePositiveTag = tag;
            return;
        }
        if (this.dpturbo$singlePositiveTag.equals(tag)) {
            return;
        }
        this.dpturbo$positiveTags = new LinkedHashSet<>(4);
        this.dpturbo$positiveTags.add(this.dpturbo$singlePositiveTag);
        this.dpturbo$positiveTags.add(tag);
        this.dpturbo$singlePositiveTag = null;
    }

    @Override
    public Set<String> dpturbo$getPositiveTags() {
        if (this.dpturbo$positiveTags != null) {
            return this.dpturbo$positiveTags;
        }
        return this.dpturbo$singlePositiveTag != null ? Set.of(this.dpturbo$singlePositiveTag) : Set.of();
    }

    @Override
    public void dpturbo$addPositiveTypeTag(TagKey<EntityType<?>> typeTag) {
        if (typeTag == null) return;
        if (this.dpturbo$positiveTypeTags == null) {
            this.dpturbo$positiveTypeTags = new ArrayList<>(2);
        }
        if (!this.dpturbo$positiveTypeTags.contains(typeTag)) {
            this.dpturbo$positiveTypeTags.add(typeTag);
        }
    }

    @Override
    public List<TagKey<EntityType<?>>> dpturbo$getPositiveTypeTags() {
        return this.dpturbo$positiveTypeTags != null ? this.dpturbo$positiveTypeTags : List.of();
    }

    @Inject(method = "getSelector", at = @At("RETURN"))
    private void dpturbo$attachIndexedConstraints(CallbackInfoReturnable<EntitySelector> cir) {
        EntitySelector selector = cir.getReturnValue();
        if (!(selector instanceof IndexedEntitySelector indexed)) {
            return;
        }
        if (this.dpturbo$singlePositiveTag != null) {
            indexed.dpturbo$setSinglePositiveTag(this.dpturbo$singlePositiveTag);
        } else if (this.dpturbo$positiveTags != null && !this.dpturbo$positiveTags.isEmpty()) {
            indexed.dpturbo$setPositiveTags(Set.copyOf(this.dpturbo$positiveTags));
        }
        if (this.dpturbo$positiveTypeTags != null && !this.dpturbo$positiveTypeTags.isEmpty()) {
            indexed.dpturbo$setPositiveTypeTags(List.copyOf(this.dpturbo$positiveTypeTags));
        }
    }
}
