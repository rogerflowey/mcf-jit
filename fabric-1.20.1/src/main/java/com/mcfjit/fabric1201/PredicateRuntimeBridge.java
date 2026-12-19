package com.mcfjit.fabric1201;

import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.PredicateCacheSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Minecraft 1.20.1 runtime bridge backing all Orthogonal IR v2 predicate queries
 * ({@code pred.*}, {@code query.predicate_eval_inline}) AND compiled {@code @e[predicate=<id>]}
 * entity selector filters without constructing {@link LootParams}/{@link LootContext} per entity.
 */
public final class PredicateRuntimeBridge {

    private static final PredicateBytecodeCompiler PRED_COMPILER = new PredicateBytecodeCompiler(ServerJitManager.ABI);

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    private static final ThreadLocal<JitExecState> TL_PRED_STATE =
            ThreadLocal.withInitial(JitExecState::new);

    private static final ConcurrentHashMap<List<String>, ResolvedBiomeSet> BIOME_SET_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<PredicateLowerer.BlockSetSpec, ResolvedBlockSet> BLOCK_SET_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<PredicateLowerer.EntityTypeSpec, ResolvedEntityTypeSet> ENTITY_TYPE_SET_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Predicate<Entity>> ENTITY_NBT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<List<String>, Optional<List<MobEffect>>> EFFECT_LIST_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<LootItemCondition>> INLINE_COND_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, CompiledNamedPredicate> SELECTOR_PRED_CACHE = new ConcurrentHashMap<>();

    private static final AtomicLong RELOAD_EPOCH = new AtomicLong(1L);
    static final Object NOT_FOUND = new Object();

    private static final AtomicLong SELECTOR_COMPILED_HITS = new AtomicLong(0);
    private static final AtomicLong SELECTOR_VANILLA_FALLBACKS = new AtomicLong(0);

    private PredicateRuntimeBridge() {}

    public static long reloadEpoch() { return RELOAD_EPOCH.get(); }

    public static void clearCaches() {
        RELOAD_EPOCH.incrementAndGet();
        BIOME_SET_CACHE.clear();
        BLOCK_SET_CACHE.clear();
        ENTITY_TYPE_SET_CACHE.clear();
        ENTITY_NBT_CACHE.clear();
        EFFECT_LIST_CACHE.clear();
        INLINE_COND_CACHE.clear();
        SELECTOR_PRED_CACHE.clear();
        TL_PRED_STATE.remove();
    }

    public static long selectorCompiledHits() { return SELECTOR_COMPILED_HITS.get(); }
    public static long selectorVanillaFallbacks() { return SELECTOR_VANILLA_FALLBACKS.get(); }
    public static int compiledSelectorPredicateCount() { return SELECTOR_PRED_CACHE.size(); }

    // =========================================================================
    // 1. COMPILED @e[predicate=<id>] / @e[predicate=!<id>] SELECTOR FILTER
    // =========================================================================

    public static final class SelectorPredicateFilter {
        private final ResourceId predId;
        private final boolean negated;

        /** Epoch-validated inline cache holding {@link CompiledNamedPredicate} (excluded from equals/hashCode). */
        transient volatile Object cachedEntry;
        transient volatile long cachedEpoch;

        public SelectorPredicateFilter(ResourceId predId, boolean negated) {
            this.predId = Objects.requireNonNull(predId, "predId");
            this.negated = negated;
        }

        public ResourceId predId() { return predId; }
        public boolean negated() { return negated; }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof SelectorPredicateFilter that
                    && negated == that.negated && predId.equals(that.predId));
        }

        @Override
        public int hashCode() {
            return 31 * predId.hashCode() + Boolean.hashCode(negated);
        }

        @Override
        public String toString() {
            return "SelectorPredicateFilter[predId=" + predId + ", negated=" + negated + "]";
        }
    }

    private enum NamedPredState {
        MISSING,
        COMPILED,
        VANILLA_FALLBACK
    }

    private record CompiledNamedPredicate(
            NamedPredState state,
            @Nullable HiddenClassLoader.LoadedClass loadedClass,
            @Nullable LootItemCondition vanillaCondition
    ) {}

    @Nullable
    public static SelectorPredicateFilter tryParseSelectorPredicate(String rawVal) {
        if (rawVal == null || rawVal.isEmpty()) return null;
        boolean negated = rawVal.startsWith("!");
        String idStr = negated ? rawVal.substring(1).trim() : rawVal.trim();
        if (idStr.isEmpty() || idStr.startsWith("{") || idStr.startsWith("[")) {
            return null;
        }
        try {
            return new SelectorPredicateFilter(ResourceId.parse(idStr), negated);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public static boolean testSelectorPredicate(ServerLevel callerLevel, Entity entity, SelectorPredicateFilter filter) {
        if (entity == null || !(entity.level() instanceof ServerLevel entityLevel)) {
            return false;
        }
        long epoch = RELOAD_EPOCH.get();
        CompiledNamedPredicate entry;
        if (filter.cachedEpoch == epoch && filter.cachedEntry instanceof CompiledNamedPredicate cached) {
            entry = cached;
        } else {
            entry = SELECTOR_PRED_CACHE.get(filter.predId());
            if (entry == null) {
                entry = SELECTOR_PRED_CACHE.computeIfAbsent(filter.predId(),
                        id -> compileNamedPredicateForSelector(entityLevel, id));
            }
            filter.cachedEntry = entry;
            filter.cachedEpoch = epoch;
        }
        if (entry.state() == NamedPredState.MISSING) {
            // Exact Vanilla EntitySelectorOptions parity: missing predicate returns false even if negated!
            return false;
        }
        if (entry.state() == NamedPredState.COMPILED && entry.loadedClass() != null) {
            JitExecState st = TL_PRED_STATE.get();
            try {
                MethodHandle mh = entry.loadedClass().entryHandle();
                String dim = entityLevel.dimension().location().toString();
                boolean res = (boolean) mh.invoke(st, entityLevel, entity,
                        entity.getX(), entity.getY(), entity.getZ(), dim);
                SELECTOR_COMPILED_HITS.incrementAndGet();
                return filter.negated() != res;
            } catch (Throwable t) {
                // Fall through to Vanilla safety net
            } finally {
                st.invalidateBlockCache();
            }
        }
        LootItemCondition cond = entry.vanillaCondition();
        if (cond == null) return false;
        SELECTOR_VANILLA_FALLBACKS.incrementAndGet();
        LootParams params = new LootParams.Builder(entityLevel)
                .withParameter(LootContextParams.THIS_ENTITY, entity)
                .withParameter(LootContextParams.ORIGIN, entity.position())
                .create(LootContextParamSets.SELECTOR);
        LootContext ctx = new LootContext.Builder(params).create(null);
        ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        return filter.negated() != cond.test(ctx);
    }

    private static CompiledNamedPredicate compileNamedPredicateForSelector(ServerLevel level, ResourceId predId) {
        ResourceLocation mcId = ResourceLocation.tryBuild(predId.namespace(), predId.path());
        if (mcId == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        LootItemCondition vanillaCond = level.getServer().getLootData().getElement(LootDataType.PREDICATE, mcId);
        if (vanillaCond == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        try {
            ServerJitManager mgr = ServerJitManager.active();
            Function<String, String> resolver = idStr -> {
                if (mgr != null) {
                    String s = mgr.resolvePredicateJson(idStr);
                    if (s != null) return s;
                }
                return encodeNamedPredicateFromServer(level, idStr);
            };
            Map<String, ObjectiveKind> objKinds = mgr != null ? mgr.snapshotObjectiveKindsPublic() : Map.of();
            PredicateLowerer.LowerResult lr = PredicateLowerer.lowerNamed(
                    predId, resolver, objKinds, PredicateLowerer.ContextMode.COMMAND);
            if (lr.nativeLeafCount() == 0 && !lr.fullyNative()) {
                return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, vanillaCond);
            }
            HiddenClassLoader.LoadedClass loaded = PRED_COMPILER.compileAndLoad(predId.toString(), lr.expr());
            return new CompiledNamedPredicate(NamedPredState.COMPILED, loaded, vanillaCond);
        } catch (Throwable t) {
            ServerJitManager.LOGGER.debug("Selector predicate {} falling back to Vanilla: {}", predId, t.toString());
            return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, vanillaCond);
        }
    }

    @Nullable
    static String encodeNamedPredicateFromServer(ServerLevel level, String idStr) {
        try {
            ResourceId rid = ResourceId.parse(idStr);
            ResourceLocation mcId = ResourceLocation.tryBuild(rid.namespace(), rid.path());
            if (mcId == null) return null;
            LootItemCondition cond = level.getServer().getLootData().getElement(LootDataType.PREDICATE, mcId);
            return cond == null ? null : ServerJitManager.conditionGson().toJson(cond);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // =========================================================================
    // 2. WORLD / GLOBAL PURE PREDICATE QUERIES
    // =========================================================================

    public static int predDayTime(ServerLevel level, Object periodObj) {
        long dt = level.getDayTime();
        long period = ((Number) periodObj).longValue();
        if (period > 0L) {
            dt = dt % period;
        }
        return (int) dt;
    }

    public static boolean predIsRaining(ServerLevel level) {
        return level.isRaining();
    }

    public static boolean predIsThundering(ServerLevel level) {
        return level.isThundering();
    }

    public static boolean predRandomChance(ServerLevel level, float chance) {
        return level.getRandom().nextFloat() < chance;
    }

    public static int predRoundScaled(int val, float scale) {
        return Math.round((float) val * scale);
    }

    // =========================================================================
    // 3. LOCATION PREDICATE QUERIES
    // =========================================================================

    private record ResolvedBiomeSet(
            Set<ResourceKey<Biome>> biomeKeys,
            List<TagKey<Biome>> biomeTags
    ) {}

    private static ResolvedBiomeSet resolveBiomeSet(List<String> specs) {
        ResolvedBiomeSet cached = BIOME_SET_CACHE.get(specs);
        if (cached != null) return cached;
        return BIOME_SET_CACHE.computeIfAbsent(specs, list -> {
            Set<ResourceKey<Biome>> keys = new HashSet<>();
            List<TagKey<Biome>> tags = new ArrayList<>();
            for (String s : list) {
                if (s.startsWith("#")) {
                    ResourceLocation id = ResourceLocation.tryParse(s.substring(1));
                    if (id != null) tags.add(TagKey.create(Registries.BIOME, id));
                } else {
                    ResourceLocation id = ResourceLocation.tryParse(s);
                    if (id != null) keys.add(ResourceKey.create(Registries.BIOME, id));
                }
            }
            return new ResolvedBiomeSet(Set.copyOf(keys), List.copyOf(tags));
        });
    }

    @SuppressWarnings("unchecked")
    public static boolean predBiomeMatches(ServerLevel level, double x, double y, double z, Object biomeSpecsObj) {
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean loaded = (cache != null && cache.matchesLevel(level))
                ? cache.isLoaded(level, bp)
                : level.isLoaded(bp);
        if (!loaded) return false;
        Holder<Biome> biome = (cache != null && cache.matchesLevel(level))
                ? cache.getBiome(level, bp)
                : level.getBiome(bp);
        ResolvedBiomeSet set = resolveBiomeSet((List<String>) biomeSpecsObj);
        for (ResourceKey<Biome> key : set.biomeKeys()) {
            if (biome.is(key)) return true;
        }
        List<TagKey<Biome>> tags = set.biomeTags();
        for (int i = 0; i < tags.size(); i++) {
            if (biome.is(tags.get(i))) return true;
        }
        return false;
    }

    record ResolvedBlockSet(
            boolean matchAnyBlock,
            Set<Block> blocks,
            List<TagKey<Block>> tags,
            Map<String, String> stateProps
    ) {}

    static ResolvedBlockSet resolveBlockSet(PredicateLowerer.BlockSetSpec spec) {
        ResolvedBlockSet cached = BLOCK_SET_CACHE.get(spec);
        if (cached != null) return cached;
        return BLOCK_SET_CACHE.computeIfAbsent(spec, s -> {
            boolean any = s.blockIds().isEmpty() && s.blockTags().isEmpty();
            Set<Block> blocks = new HashSet<>();
            for (String idStr : s.blockIds()) {
                if (idStr == null || idStr.isEmpty()) continue;
                ResourceLocation id = ResourceLocation.tryParse(idStr);
                if (id != null) {
                    BuiltInRegistries.BLOCK.getOptional(id).ifPresent(blocks::add);
                }
            }
            List<TagKey<Block>> tags = new ArrayList<>(s.blockTags().size());
            for (String tagStr : s.blockTags()) {
                if (tagStr == null || tagStr.isEmpty()) continue;
                ResourceLocation id = ResourceLocation.tryParse(tagStr);
                if (id != null) tags.add(TagKey.create(Registries.BLOCK, id));
            }
            return new ResolvedBlockSet(any, Set.copyOf(blocks), List.copyOf(tags), s.exactStateProps());
        });
    }

    public static boolean predBlockMatches(
            JitExecState state, ServerLevel level, double x, double y, double z, Object specObj
    ) {
        BlockState bs = Mc1201RuntimeOps.getBlockStateCachedPackage(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        ResolvedBlockSet rbs = resolveBlockSet((PredicateLowerer.BlockSetSpec) specObj);
        if (!rbs.matchAnyBlock()) {
            boolean matched = rbs.blocks().contains(bs.getBlock());
            if (!matched) {
                List<TagKey<Block>> tags = rbs.tags();
                for (int i = 0; i < tags.size(); i++) {
                    if (bs.is(tags.get(i))) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) return false;
        }
        if (!rbs.stateProps().isEmpty()) {
            for (Map.Entry<String, String> e : rbs.stateProps().entrySet()) {
                Property<?> prop = bs.getBlock().getStateDefinition().getProperty(e.getKey());
                if (prop == null) return false;
                Optional<?> parsed = prop.getValue(e.getValue());
                if (parsed.isEmpty() || !Objects.equals(bs.getValue(prop), parsed.get())) {
                    return false;
                }
            }
        }
        return true;
    }

    public static int predLightLevel(ServerLevel level, double x, double y, double z) {
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean loaded = (cache != null && cache.matchesLevel(level))
                ? cache.isLoaded(level, bp)
                : level.isLoaded(bp);
        if (!loaded) return -1;
        return level.getMaxLocalRawBrightness(bp);
    }

    public static boolean predCanSeeSky(ServerLevel level, double x, double y, double z) {
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean loaded = (cache != null && cache.matchesLevel(level))
                ? cache.isLoaded(level, bp)
                : level.isLoaded(bp);
        return loaded && level.canSeeSky(bp);
    }

    public static boolean predIsSmokey(ServerLevel level, double x, double y, double z, boolean expected) {
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean loaded = (cache != null && cache.matchesLevel(level))
                ? cache.isLoaded(level, bp)
                : level.isLoaded(bp);
        return loaded && (CampfireBlock.isSmokeyPos(level, bp) == expected);
    }

    // =========================================================================
    // 4. ENTITY PROPERTY PREDICATE QUERIES
    // =========================================================================

    private record ResolvedEntityTypeSet(
            Set<EntityType<?>> types,
            List<TagKey<EntityType<?>>> tags
    ) {}

    private static ResolvedEntityTypeSet resolveEntityTypeSet(PredicateLowerer.EntityTypeSpec spec) {
        ResolvedEntityTypeSet cached = ENTITY_TYPE_SET_CACHE.get(spec);
        if (cached != null) return cached;
        return ENTITY_TYPE_SET_CACHE.computeIfAbsent(spec, s -> {
            Set<EntityType<?>> types = new HashSet<>();
            for (String t : s.entityTypes()) {
                ResourceLocation id = ResourceLocation.tryParse(t);
                if (id != null) BuiltInRegistries.ENTITY_TYPE.getOptional(id).ifPresent(types::add);
            }
            List<TagKey<EntityType<?>>> tags = new ArrayList<>(s.entityTypeTags().size());
            for (String tag : s.entityTypeTags()) {
                ResourceLocation id = ResourceLocation.tryParse(tag);
                if (id != null) tags.add(TagKey.create(Registries.ENTITY_TYPE, id));
            }
            return new ResolvedEntityTypeSet(Set.copyOf(types), List.copyOf(tags));
        });
    }

    public static boolean predEntityType(ServerLevel level, Entity exec, Object specObj) {
        if (exec == null) return false;
        ResolvedEntityTypeSet set = resolveEntityTypeSet((PredicateLowerer.EntityTypeSpec) specObj);
        EntityType<?> actual = exec.getType();
        if (set.types().contains(actual)) return true;
        List<TagKey<EntityType<?>>> tags = set.tags();
        for (int i = 0; i < tags.size(); i++) {
            if (actual.is(tags.get(i))) return true;
        }
        return false;
    }

    public static boolean predEntityFlags(Entity exec, int reqMask, int expMask) {
        if (exec == null) return false;
        if ((reqMask & PredicateLowerer.FLAG_ON_GROUND) != 0
                && exec.onGround() != ((expMask & PredicateLowerer.FLAG_ON_GROUND) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_ON_FIRE) != 0
                && exec.isOnFire() != ((expMask & PredicateLowerer.FLAG_ON_FIRE) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_SNEAKING) != 0
                && exec.isCrouching() != ((expMask & PredicateLowerer.FLAG_SNEAKING) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_SPRINTING) != 0
                && exec.isSprinting() != ((expMask & PredicateLowerer.FLAG_SPRINTING) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_SWIMMING) != 0
                && exec.isSwimming() != ((expMask & PredicateLowerer.FLAG_SWIMMING) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_FLYING) != 0) {
            boolean isFlying = (exec instanceof LivingEntity le)
                    && (le.isFallFlying() || (le instanceof Player p && p.getAbilities().flying));
            if (isFlying != ((expMask & PredicateLowerer.FLAG_FLYING) != 0)) return false;
        }
        if ((reqMask & PredicateLowerer.FLAG_IN_WATER) != 0
                && exec.isInWater() != ((expMask & PredicateLowerer.FLAG_IN_WATER) != 0)) return false;
        if ((reqMask & PredicateLowerer.FLAG_FALL_FLYING) != 0 && exec instanceof LivingEntity le) {
            if (le.isFallFlying() != ((expMask & PredicateLowerer.FLAG_FALL_FLYING) != 0)) return false;
        }
        if ((reqMask & PredicateLowerer.FLAG_BABY) != 0 && exec instanceof LivingEntity le) {
            if (le.isBaby() != ((expMask & PredicateLowerer.FLAG_BABY) != 0)) return false;
        }
        return true;
    }

    public static boolean predEntityNbt(Entity exec, String snbt) {
        if (exec == null || snbt == null) return false;
        Predicate<Entity> pred = ENTITY_NBT_CACHE.get(snbt);
        if (pred == null) {
            pred = ENTITY_NBT_CACHE.computeIfAbsent(snbt, Mc1201RuntimeOps::compileFastNbtPredicatePackage);
        }
        return pred.test(exec);
    }

    public static boolean predEntityDistance(Entity exec, double ox, double oy, double oz, Object specObj) {
        if (exec == null) return false;
        PredicateLowerer.DistanceSpec spec = (PredicateLowerer.DistanceSpec) specObj;
        return spec.matches(ox, oy, oz, exec.getX(), exec.getY(), exec.getZ());
    }

    public static boolean predPlayerGamemode(Entity exec, int mask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        GameType gt = sp.gameMode.getGameModeForPlayer();
        if (gt == null) return false;
        int bit = switch (gt) {
            case SURVIVAL -> PredicateLowerer.GAMEMODE_SURVIVAL;
            case CREATIVE -> PredicateLowerer.GAMEMODE_CREATIVE;
            case ADVENTURE -> PredicateLowerer.GAMEMODE_ADVENTURE;
            case SPECTATOR -> PredicateLowerer.GAMEMODE_SPECTATOR;
        };
        return (mask & bit) != 0;
    }

    /**
     * MC 1.20.1 safe fallback for {@code PRED_PLAYER_INPUT}: server-side {@code ServerPlayer.getLastClientInput()}
     * was added in MC 1.21.2, so directional/jump inputs return {@code false} while {@code sneak}/{@code sprint}
     * map cleanly to {@link ServerPlayer#isShiftKeyDown()} / {@link ServerPlayer#isSprinting()}.
     */
    public static boolean predPlayerInput(Entity exec, int reqMask, int expMask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        if (reqMask == 0) return true;
        int unsupported = reqMask & ~(PredicateLowerer.INPUT_SNEAK | PredicateLowerer.INPUT_SPRINT);
        if (unsupported != 0) return false;
        if ((reqMask & PredicateLowerer.INPUT_SNEAK) != 0
                && sp.isShiftKeyDown() != ((expMask & PredicateLowerer.INPUT_SNEAK) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_SPRINT) != 0
                && sp.isSprinting() != ((expMask & PredicateLowerer.INPUT_SPRINT) != 0)) return false;
        return true;
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityEffects(Entity exec, Object effectIdsObj) {
        if (!(exec instanceof LivingEntity le)) return false;
        List<String> ids = (List<String>) effectIdsObj;
        Optional<List<MobEffect>> optEffects = EFFECT_LIST_CACHE.get(ids);
        if (optEffects == null) {
            optEffects = EFFECT_LIST_CACHE.computeIfAbsent(ids, list -> {
                List<MobEffect> out = new ArrayList<>(list.size());
                for (String s : list) {
                    ResourceLocation id = ResourceLocation.tryParse(s);
                    Optional<MobEffect> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getOptional(id);
                    if (opt.isEmpty()) {
                        return Optional.empty();
                    }
                    out.add(opt.get());
                }
                return Optional.of(List.copyOf(out));
            });
        }
        if (optEffects.isEmpty()) return false;
        List<MobEffect> effects = optEffects.get();
        for (int i = 0; i < effects.size(); i++) {
            if (!le.hasEffect(effects.get(i))) return false;
        }
        return true;
    }

    // =========================================================================
    // 5. PER-LEAF HYBRID INLINE PREDICATE FALLBACK
    // =========================================================================

    public static boolean evalPredicateInline(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predRefOrStr
    ) {
        if (predRefOrStr instanceof PredicateCacheSlot slot) {
            long epoch = RELOAD_EPOCH.get();
            Object cached = (slot.runtimeCacheEpoch == epoch) ? slot.runtimeCache : null;
            if (cached == NOT_FOUND) return false;
            LootItemCondition cond;
            if (cached instanceof LootItemCondition c) {
                cond = c;
            } else {
                String leafJson = slot.predicateKey();
                if (leafJson.isEmpty()) {
                    slot.runtimeCache = NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                Optional<LootItemCondition> opt = INLINE_COND_CACHE.get(leafJson);
                if (opt == null) {
                    opt = INLINE_COND_CACHE.computeIfAbsent(leafJson, PredicateRuntimeBridge::parseInlineCondition);
                }
                if (opt.isEmpty()) {
                    slot.runtimeCache = NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                cond = opt.get();
                slot.runtimeCache = cond;
                slot.runtimeCacheEpoch = epoch;
            }
            return evalLootCondition(level, exec, x, y, z, cond);
        }
        return (predRefOrStr instanceof String leafJson)
                && evalPredicateInline(state, level, exec, x, y, z, leafJson);
    }

    public static boolean evalPredicateInline(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            String leafJson
    ) {
        if (leafJson == null || leafJson.isEmpty()) return false;
        Optional<LootItemCondition> opt = INLINE_COND_CACHE.get(leafJson);
        if (opt == null) {
            opt = INLINE_COND_CACHE.computeIfAbsent(leafJson, PredicateRuntimeBridge::parseInlineCondition);
        }
        if (opt.isEmpty()) return false;
        return evalLootCondition(level, exec, x, y, z, opt.get());
    }

    private static boolean evalLootCondition(
            ServerLevel level, Entity exec, double x, double y, double z, LootItemCondition cond
    ) {
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, new Vec3(x, y, z))
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                .create(LootContextParamSets.COMMAND);
        LootContext ctx = new LootContext.Builder(params).create(null);
        ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        return cond.test(ctx);
    }

    private static Optional<LootItemCondition> parseInlineCondition(String raw) {
        try {
            LootItemCondition parsed = ServerJitManager.conditionGson().fromJson(raw, LootItemCondition.class);
            return Optional.ofNullable(parsed);
        } catch (RuntimeException ex) {
            try {
                Object tree = PredicateLowerer.parseJsonOrSnbt(raw);
                String json = PredicateLowerer.toJsonString(tree);
                LootItemCondition parsed = ServerJitManager.conditionGson().fromJson(json, LootItemCondition.class);
                return Optional.ofNullable(parsed);
            } catch (RuntimeException ignored) {
                return Optional.empty();
            }
        }
    }
}
