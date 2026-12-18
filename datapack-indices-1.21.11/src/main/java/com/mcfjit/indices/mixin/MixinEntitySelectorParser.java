package com.mcfjit.indices.mixin;

import com.mcfjit.indices.entity.IndexedEntitySelector;
import com.mcfjit.indices.entity.IndexedEntitySelectorParser;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Stores positive required {@code tag=} constraints captured during selector parsing and attaches
 * them onto the built {@link EntitySelector}. Uses a zero-allocation single-tag field for the
 * common single-tag case (critical for 1.21+ macro functions re-parsed every tick).
 */
@Mixin(EntitySelectorParser.class)
public abstract class MixinEntitySelectorParser implements IndexedEntitySelectorParser {

    @Unique
    @Nullable
    private String dpindex$singlePositiveTag;

    @Unique
    @Nullable
    private Set<String> dpindex$positiveTags;

    @Override
    public void dpindex$addPositiveTag(String tag) {
        if (tag == null || tag.isEmpty()) return;
        if (this.dpindex$positiveTags != null) {
            this.dpindex$positiveTags.add(tag);
            return;
        }
        if (this.dpindex$singlePositiveTag == null) {
            this.dpindex$singlePositiveTag = tag;
            return;
        }
        if (this.dpindex$singlePositiveTag.equals(tag)) {
            return;
        }
        this.dpindex$positiveTags = new LinkedHashSet<>(4);
        this.dpindex$positiveTags.add(this.dpindex$singlePositiveTag);
        this.dpindex$positiveTags.add(tag);
        this.dpindex$singlePositiveTag = null;
    }

    @Override
    public Set<String> dpindex$getPositiveTags() {
        if (this.dpindex$positiveTags != null) {
            return this.dpindex$positiveTags;
        }
        return this.dpindex$singlePositiveTag != null ? Set.of(this.dpindex$singlePositiveTag) : Set.of();
    }

    @Inject(method = "getSelector", at = @At("RETURN"))
    private void dpindex$attachPositiveTags(CallbackInfoReturnable<EntitySelector> cir) {
        if (this.dpindex$singlePositiveTag != null) {
            EntitySelector selector = cir.getReturnValue();
            if (selector instanceof IndexedEntitySelector indexed) {
                indexed.dpindex$setSinglePositiveTag(this.dpindex$singlePositiveTag);
            }
        } else if (this.dpindex$positiveTags != null && !this.dpindex$positiveTags.isEmpty()) {
            EntitySelector selector = cir.getReturnValue();
            if (selector instanceof IndexedEntitySelector indexed) {
                indexed.dpindex$setPositiveTags(Set.copyOf(this.dpindex$positiveTags));
            }
        }
    }
}
