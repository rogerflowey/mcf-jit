package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.EntitySelectorFastPath;
import com.mcfjit.turbo.entity.IndexedEntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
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
import java.util.function.BiConsumer;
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
    @Final
    private BiConsumer<Vec3, List<? extends Entity>> order;

    //? if <1.20.5 {
    //@Shadow
    //@Final
    //@Nullable
    //private AABB aabb;
    //? }

    @Shadow
    protected abstract int getResultLimit();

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
    public void dpturbo$setSinglePositiveTag(@Nullable String tag) {
        this.dpturbo$singlePositiveTag = (tag == null || tag.isEmpty()) ? null : tag;
    }

    @Override
    @Nullable
    public String dpturbo$getSinglePositiveTag() {
        return this.dpturbo$singlePositiveTag;
    }

    @Override
    public void dpturbo$setPositiveTags(@Nullable Set<String> positiveTags) {
        this.dpturbo$positiveTags = (positiveTags == null || positiveTags.isEmpty())
                ? null
                : positiveTags;
    }

    @Override
    public Set<String> dpturbo$getPositiveTags() {
        if (this.dpturbo$positiveTags != null) return this.dpturbo$positiveTags;
        return this.dpturbo$singlePositiveTag != null ? Set.of(this.dpturbo$singlePositiveTag) : Set.of();
    }

    @Override
    public void dpturbo$setPositiveTypeTags(@Nullable List<TagKey<EntityType<?>>> positiveTypeTags) {
        this.dpturbo$positiveTypeTags = (positiveTypeTags == null || positiveTypeTags.isEmpty())
                ? null
                : positiveTypeTags;
    }

    @Override
    @Nullable
    public List<TagKey<EntityType<?>>> dpturbo$getPositiveTypeTags() {
        return this.dpturbo$positiveTypeTags;
    }

    @Inject(method = "addEntities", at = @At("HEAD"), cancellable = true)
    private void dpturbo$fastAddEntities(
            List<Entity> result,
            ServerLevel level,
            //? if >=1.20.5 {
            @Nullable AABB aabb,
            //? } else {
            //Vec3 pos,
            //? }
            Predicate<Entity> predicate,
            CallbackInfo ci
    ) {
        //? if <1.20.5 {
        //AABB aabb = this.aabb != null ? this.aabb.move(pos) : null;
        //? }
        if (EntitySelectorFastPath.tryAddEntities(
                result,
                level,
                aabb,
                predicate,
                this.type,
                this.dpturbo$positiveTypeTags,
                this.dpturbo$singlePositiveTag,
                this.dpturbo$positiveTags,
                this.getResultLimit(),
                this.order != EntitySelectorParser.ORDER_RANDOM
        )) {
            ci.cancel();
        }
    }
}
