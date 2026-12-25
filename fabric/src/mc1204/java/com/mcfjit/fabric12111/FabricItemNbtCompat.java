package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.StringReader;
import com.mojang.serialization.Codec;
import net.minecraft.commands.arguments.SlotArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemConditions;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

/**
 * MC 1.20.4 (&lt;1.20.5) version adapter for {@code :fabric} runtime ops ({@link NbtRuntimeOps},
 * {@link EntityRuntimeOps}, {@link BlockRuntimeOps}, {@link PredicateRuntimeBridge},
 * {@link ServerRuntimeCaches}). Pure 1.20.4 Java with zero preprocessor clutter.
 */
final class FabricItemNbtCompat {

    private FabricItemNbtCompat() {}

    /** No-op cache container on MC 1.20.4 (no DataComponents / SlotRanges). */
    static final class ItemNbtCaches {
        void clearOnReload() {}
        void clearAll() {}
    }

    // =========================================================================
    // 1. BLOCK ENTITY SAVE / LOAD / COMPARE
    // =========================================================================

    static CompoundTag saveBlockEntityFullMetadata(ServerLevel level, BlockEntity be) {
        return be.saveWithFullMetadata();
    }

    static void loadBlockEntity(ServerLevel level, BlockEntity be, CompoundTag full) {
        be.load(full);
    }

    static boolean blockEntitiesMatch(ServerLevel level, BlockEntity sBe, BlockEntity dBe) {
        if (sBe.getType() != dBe.getType()) return false;
        CompoundTag sTag = sBe.saveWithoutMetadata();
        CompoundTag dTag = dBe.saveWithoutMetadata();
        return Objects.equals(sTag, dTag);
    }

    // =========================================================================
    // 2. DATA COMPONENT / ItemStack NBT FAST PATHS (NO-OP ON 1.20.4)
    // =========================================================================

    static int tryFastItemStackComponentCount(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        return -1;
    }

    @Nullable
    static Boolean tryFastEntityItemStackExists(ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs) {
        return null;
    }

    static int tryFastEntityItemStackCount(ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs) {
        return -1;
    }

    static boolean isDefinitivelyAbsentEntityComponentPath(ServerLevel level, Entity e, CompiledPath path) {
        return false;
    }

    @Nullable
    static Tag tryFastReadEntityItemStackPath(
            ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs, boolean copyMutable
    ) {
        return null;
    }

    static boolean tryFastReadEntityItemStackScalar(
            JitExecState state, ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs,
            boolean hasScale, double scale
    ) {
        return false;
    }

    @Nullable
    static Tag tryFastReadBlockEntityItemSlot(
            ServerLevel level, BlockEntity be, RandomizableContainer rc,
            List<CompiledPath.PathSegment> segs, boolean copyMutable
    ) {
        return null;
    }

    static boolean tryFastReadBlockEntityItemSlotScalar(
            JitExecState state, ServerLevel level, BlockEntity be, RandomizableContainer rc,
            List<CompiledPath.PathSegment> segs, boolean hasScale, double scale
    ) {
        return false;
    }

    static int tryFastWriteEntityItemStackPath(
            ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs, StorageOpKind op,
            Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        return -1;
    }

    @Nullable
    static ItemStack tryFastMutateItemStackPath(
            ServerLevel level, ItemStack stack, List<CompiledPath.PathSegment> segs, int baseIdx,
            StorageOpKind op, Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        return null;
    }

    // =========================================================================
    // 3. ENTITY SUMMON, SLOT ARGUMENT & ITEM PARSER
    // =========================================================================

    @Nullable
    static Entity createAndFinalizeSummonedEntity(
            EntityType<?> type, ServerLevel level, double x, double y, double z
    ) {
        Entity entity = type.create(level);
        if (entity == null) return null;
        entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null, null);
        }
        return entity;
    }

    static Object linkItemCheckSpec(ServerRuntimeCaches caches, ItemCheckSpec spec) {
        return spec;
    }

    static int checkEntityItemsSlot(
            ServerLevel level, Entity exec, double x, double y, double z, Object slotObj
    ) {
        return -1;
    }

    static int checkEntityItems(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, String slotSpec, String itemPredRaw
    ) {
        return -1;
    }

    static int checkBlockItemsSlot(
            ServerLevel level, double bx, double by, double bz, Object slotObj
    ) {
        return -1;
    }

    static int checkBlockItems(
            ServerLevel level, double bx, double by, double bz, String slotSpec, String itemPredRaw
    ) {
        return -1;
    }

    static int resolveSingleSlotId(String slotSpec) {
        try {
            StringReader reader = new StringReader(slotSpec);
            Integer id = SlotArgument.slot().parse(reader);
            return (id != null && !reader.canRead()) ? id : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    @Nullable
    static Predicate<ItemStack> tryCompileFastItemMatcher(@Nullable String raw) {
        return null;
    }

    static Optional<ItemInput> parseItemSpec(ServerLevel level, String spec) {
        try {
            ItemParser.ItemResult res = ItemParser.parseForItem(
                    level.registryAccess().lookupOrThrow(Registries.ITEM), new StringReader(spec));
            return Optional.of(new ItemInput(res.item(), res.nbt()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // =========================================================================
    // 4. PREDICATE / NAMED PREDICATE / MOB EFFECT HELPERS
    // =========================================================================

    static Codec<LootItemCondition> conditionCodec() {
        return LootItemConditions.CODEC;
    }

    static Optional<LootItemCondition> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        if (level == null || level.getServer() == null) return Optional.empty();
        var mcId = McIds.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        return Optional.ofNullable(level.getServer().getLootData().getElement(LootDataType.PREDICATE, mcId));
    }

    static Optional<List<MobEffect>> buildResolvedEffectList(List<String> list) {
        List<MobEffect> out = new ArrayList<>(list.size());
        for (String s : list) {
            var id = McIds.tryParse(s);
            Optional<MobEffect> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getOptional(id);
            if (opt.isEmpty()) return Optional.empty();
            out.add(opt.get());
        }
        return Optional.of(List.copyOf(out));
    }

    @SuppressWarnings("unchecked")
    static boolean hasAllResolvedEffects(LivingEntity le, Object effectIdsObj) {
        Optional<List<MobEffect>> optEffects;
        if (effectIdsObj instanceof Optional<?> linked) {
            optEffects = (Optional<List<MobEffect>>) linked;
        } else if (effectIdsObj instanceof PredicateSpecs.EffectListSpec spec) {
            optEffects = buildResolvedEffectList(spec.effectIds());
        } else {
            optEffects = buildResolvedEffectList((List<String>) effectIdsObj);
        }
        if (optEffects == null || optEffects.isEmpty()) return false;
        List<MobEffect> effects = optEffects.get();
        for (int i = 0; i < effects.size(); i++) {
            if (!le.hasEffect(effects.get(i))) return false;
        }
        return true;
    }

    static boolean isExtraNonRecursiveLeaf(LootItemCondition cond) {
        return false;
    }
}
