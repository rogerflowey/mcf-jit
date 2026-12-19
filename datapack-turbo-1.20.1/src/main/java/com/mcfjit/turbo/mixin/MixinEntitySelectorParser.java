package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedEntitySelector;
import com.mcfjit.turbo.entity.IndexedEntitySelectorParser;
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

@Mixin(EntitySelectorParser.class)
public abstract class MixinEntitySelectorParser implements IndexedEntitySelectorParser {

    @Unique
    @Nullable
    private String dpturbo$singlePositiveTag;

    @Unique
    @Nullable
    private Set<String> dpturbo$positiveTags;

    @Override
    public void dpturbo$addPositiveTag(String tag) {
        if (tag == null || tag.isEmpty()) return;
        if (this.dpturbo$positiveTags != null) {
            this.dpturbo$positiveTags.add(tag);
        } else if (this.dpturbo$singlePositiveTag == null) {
            this.dpturbo$singlePositiveTag = tag;
        } else if (!this.dpturbo$singlePositiveTag.equals(tag)) {
            this.dpturbo$positiveTags = new LinkedHashSet<>(4);
            this.dpturbo$positiveTags.add(this.dpturbo$singlePositiveTag);
            this.dpturbo$positiveTags.add(tag);
            this.dpturbo$singlePositiveTag = null;
        }
    }

    @Inject(method = "getSelector", at = @At("RETURN"))
    private void dpturbo$attachTags(CallbackInfoReturnable<EntitySelector> cir) {
        if (this.dpturbo$singlePositiveTag != null) {
            EntitySelector selector = cir.getReturnValue();
            if (selector instanceof IndexedEntitySelector indexed) {
                indexed.dpturbo$setSinglePositiveTag(this.dpturbo$singlePositiveTag);
            }
        } else if (this.dpturbo$positiveTags != null && !this.dpturbo$positiveTags.isEmpty()) {
            EntitySelector selector = cir.getReturnValue();
            if (selector instanceof IndexedEntitySelector indexed) {
                indexed.dpturbo$setPositiveTags(Set.copyOf(this.dpturbo$positiveTags));
            }
        }
    }
}
