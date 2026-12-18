package com.mcfjit.indices.mixin;

import com.mcfjit.indices.entity.EntitySelectorFastPath;
import com.mcfjit.indices.entity.IndexedEntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Accelerates Vanilla {@link EntitySelector#addEntities} via the per-{@link ServerLevel}
 * secondary entity index while preserving 100% bit-exact predicate, AABB, sort, limit,
 * and multi-level semantics.
 */
@Mixin(EntitySelector.class)
public abstract class MixinEntitySelector implements IndexedEntitySelector {

    @Shadow
    @Final
    private EntityTypeTest<Entity, ?> type;

    @Shadow
    protected abstract int getResultLimit();

    @Unique
    @Nullable
    private String dpindex$singlePositiveTag;

    @Unique
    @Nullable
    private Set<String> dpindex$positiveTags;

    @Override
    public void dpindex$setSinglePositiveTag(@Nullable String tag) {
        this.dpindex$singlePositiveTag = (tag == null || tag.isEmpty()) ? null : tag;
    }

    @Override
    @Nullable
    public String dpindex$getSinglePositiveTag() {
        return this.dpindex$singlePositiveTag;
    }

    @Override
    public void dpindex$setPositiveTags(@Nullable Set<String> positiveTags) {
        this.dpindex$positiveTags = (positiveTags == null || positiveTags.isEmpty())
                ? null
                : positiveTags;
    }

    @Override
    public Set<String> dpindex$getPositiveTags() {
        if (this.dpindex$positiveTags != null) return this.dpindex$positiveTags;
        return this.dpindex$singlePositiveTag != null ? Set.of(this.dpindex$singlePositiveTag) : Set.of();
    }

    @Inject(method = "addEntities", at = @At("HEAD"), cancellable = true)
    private void dpindex$fastAddEntities(
            List<Entity> result,
            ServerLevel level,
            @Nullable AABB aabb,
            Predicate<Entity> predicate,
            CallbackInfo ci
    ) {
        if (EntitySelectorFastPath.tryAddEntities(
                result,
                level,
                aabb,
                predicate,
                this.type,
                this.dpindex$singlePositiveTag,
                this.dpindex$positiveTags,
                this.getResultLimit()
        )) {
            ci.cancel();
        }
    }
}
