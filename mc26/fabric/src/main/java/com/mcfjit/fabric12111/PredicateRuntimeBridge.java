package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.PredicateCacheSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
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
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.DamageSourceCondition;
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
import net.minecraft.world.level.storage.loot.predicates.EntityHasScoreCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
//? if >=26.3 {
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
import net.minecraft.world.level.storage.loot.predicates.MatchBlock;
//? } else {
//import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
//import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
//? }
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#PREDICATE} runtime bridge for MC 26.x
 * (ADR-4, ADR-7 &amp; ADR-8).
 * <p>
 * Backs all Orthogonal IR v2 predicate queries ({@code pred.*}, {@code query.predicate_eval},
 * {@code query.predicate_eval_inline}, compile-time pre-decoded {@code evalDecodedPredicate}),
 * AND compiled {@code @e[predicate=<id>]} entity selector filters via {@link JsonPredicateLowerer}
 * and strictly bounded LRU caches.
 */
public final class PredicateRuntimeBridge {

    private static final PredicateBytecodeCompiler PRED_COMPILER = new PredicateBytecodeCompiler(ServerJitManager.ABI);

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    private static final ThreadLocal<JitExecState> TL_PRED_STATE =
            ThreadLocal.withInitial(JitExecState::new);

    // Strictly bounded LRU per-reload caches (ADR-7)
    private static final BoundedReadCache<List<String>, ResolvedBiomeSet> BIOME_SET_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<PredicateLowerer.BlockSetSpec, ResolvedBlockSet> BLOCK_SET_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<PredicateLowerer.EntityTypeSpec, ResolvedEntityTypeSet> ENTITY_TYPE_SET_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<String, Predicate<Entity>> ENTITY_NBT_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<List<String>, Optional<List<Holder<MobEffect>>>> EFFECT_LIST_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<String, Optional<LootItemCondition>> INLINE_COND_CACHE = new BoundedReadCache<>(1024);

    /**
     * Server-scoped named &amp; selector predicate caches owned by {@link ServerJitManager} (B-P1-03).
     * Never shared across coexisting {@link MinecraftServer} instances in the same JVM!
     */
    static final class ServerPredicateCaches {
        final BoundedReadCache<ResourceId, Optional<Holder.Reference<LootItemCondition>>> namedPredCache =
                new BoundedReadCache<>(2048);
        final BoundedReadCache<ResourceId, CompiledNamedPredicate> selectorPredCache =
                new BoundedReadCache<>(1024);
        final AtomicLong epoch = new AtomicLong(1L);

        void clear() {
            epoch.incrementAndGet();
            namedPredCache.clear();
            selectorPredCache.clear();
        }
    }

    private static final Set<ServerPredicateCaches> ALL_SERVER_CACHES =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final ServerPredicateCaches DETACHED_CACHES = new ServerPredicateCaches();

    private static final AtomicLong RELOAD_EPOCH = new AtomicLong(1L);
    static final Object NOT_FOUND = new Object();

    private static final AtomicLong SELECTOR_COMPILED_HITS = new AtomicLong(0);
    private static final AtomicLong SELECTOR_VANILLA_FALLBACKS = new AtomicLong(0);

    private PredicateRuntimeBridge() {}

    static ServerPredicateCaches createServerCaches() {
        ServerPredicateCaches caches = new ServerPredicateCaches();
        synchronized (ALL_SERVER_CACHES) {
            ALL_SERVER_CACHES.add(caches);
        }
        return caches;
    }

    private static ServerPredicateCaches cachesFor(@Nullable ServerLevel level) {
        if (level != null) {
            MinecraftServer server = level.getServer();
            if (server != null) {
                return ServerJitManager.getOrCreate(server).predicateCaches();
            }
        }
        return DETACHED_CACHES;
    }

    public static long reloadEpoch() { return RELOAD_EPOCH.get(); }

    public static void clearCaches() {
        RELOAD_EPOCH.incrementAndGet();
        BIOME_SET_CACHE.clear();
        BLOCK_SET_CACHE.clear();
        ENTITY_TYPE_SET_CACHE.clear();
        ENTITY_NBT_CACHE.clear();
        EFFECT_LIST_CACHE.clear();
        INLINE_COND_CACHE.clear();
        DETACHED_CACHES.clear();
        synchronized (ALL_SERVER_CACHES) {
            for (ServerPredicateCaches caches : ALL_SERVER_CACHES) {
                if (caches != null) {
                    caches.clear();
                }
            }
        }
        TL_PRED_STATE.remove();
        TL_POS.remove();
    }

    public static long selectorCompiledHits() { return SELECTOR_COMPILED_HITS.get(); }
    public static long selectorVanillaFallbacks() { return SELECTOR_VANILLA_FALLBACKS.get(); }

    public static int compiledSelectorPredicateCount() {
        int total = DETACHED_CACHES.selectorPredCache.size();
        synchronized (ALL_SERVER_CACHES) {
            for (ServerPredicateCaches caches : ALL_SERVER_CACHES) {
                if (caches != null) {
                    total += caches.selectorPredCache.size();
                }
            }
        }
        return total;
    }

    // =========================================================================
    // 1. COMPILED @e[predicate=<id>] / @e[predicate=!<id>] SELECTOR FILTER
    // =========================================================================

    public static final class SelectorPredicateFilter {
        private final ResourceId predId;
        private final boolean negated;

        /** Server+epoch-validated inline cache holding {@link CompiledNamedPredicate} (excluded from equals/hashCode). */
        transient volatile Object cachedOwner;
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
        ServerPredicateCaches caches = cachesFor(entityLevel);
        long epoch = caches.epoch.get();
        CompiledNamedPredicate entry;
        if (filter.cachedOwner == caches
                && filter.cachedEpoch == epoch
                && filter.cachedEntry instanceof CompiledNamedPredicate cached) {
            entry = cached;
        } else {
            entry = caches.selectorPredCache.computeIfAbsent(filter.predId(),
                    id -> compileNamedPredicateForSelector(entityLevel, id));
            filter.cachedOwner = caches;
            filter.cachedEntry = entry;
            filter.cachedEpoch = epoch;
        }
        if (entry.state() == NamedPredState.MISSING) {
            return false;
        }
        if (entry.state() == NamedPredState.COMPILED && entry.loadedClass() != null) {
            JitExecState st = TL_PRED_STATE.get();
            try {
                MethodHandle mh = entry.loadedClass().entryHandle();
                String dim = entityLevel.dimension().identifier().toString();
                boolean res = (boolean) mh.invoke(st, entityLevel, entity,
                        entity.getX(), entity.getY(), entity.getZ(), dim);
                SELECTOR_COMPILED_HITS.incrementAndGet();
                return filter.negated() != res;
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable t) {
                // Fall through to Vanilla safety net
            } finally {
                st.invalidateBlockCache();
                st.lootContext = null;
            }
        }
        LootItemCondition cond = entry.vanillaCondition();
        if (cond == null) return false;
        SELECTOR_VANILLA_FALLBACKS.incrementAndGet();
        LootParams params = new LootParams.Builder(entityLevel)
                .withParameter(LootContextParams.THIS_ENTITY, entity)
                .withParameter(LootContextParams.ORIGIN, entity.position())
                .create(LootContextParamSets.SELECTOR);
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        if (!isNonRecursiveLeaf(cond)) {
            ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        }
        return filter.negated() != cond.test(ctx);
    }

    private static CompiledNamedPredicate compileNamedPredicateForSelector(ServerLevel level, ResourceId predId) {
        if (level == null || level.getServer() == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        Identifier mcId = Identifier.tryBuild(predId.namespace(), predId.path());
        if (mcId == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
        var reloadable = level.getServer().reloadableRegistries();
        if (reloadable == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        Optional<Holder.Reference<LootItemCondition>> holderOpt = reloadable.lookup()
                .lookup(Registries.PREDICATE)
                .flatMap(reg -> reg.get(key));
        if (holderOpt.isEmpty()) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null);
        }
        LootItemCondition vanillaCond = holderOpt.get().value();
        try {
            ServerJitManager mgr = ServerJitManager.getIfPresent(level.getServer());
            RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> resolver = rid -> {
                if (mgr != null) {
                    JsonPredicateLowerer.ResolvedPredicate rp = mgr.resolvePredicateElement(rid);
                    if (rp != null) return rp;
                }
                return encodeNamedPredicateElementFromServer(level, ops, rid);
            };
            Map<String, ObjectiveKind> objKinds = mgr != null ? mgr.snapshotObjectiveKindsPublic() : Map.of();
            JsonPredicateLowerer.Options lowerOpts = new JsonPredicateLowerer.Options(
                    resolver, objKinds, PredicateLowerer.ContextMode.COMMAND,
                    el -> LootItemCondition.DIRECT_CODEC.parse(ops, el).result().orElse(null));
            PredicateLowerer.LowerResult lr = JsonPredicateLowerer.DEFAULT.lowerNamed(predId, lowerOpts);
            if (lr.nativeLeafCount() == 0 && !lr.fullyNative()) {
                return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, vanillaCond);
            }
            HiddenClassLoader.LoadedClass loaded = PRED_COMPILER.compileAndLoad(predId.toString(), lr.expr());
            return new CompiledNamedPredicate(NamedPredState.COMPILED, loaded, vanillaCond);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            ServerJitManager.LOGGER.debug("Selector predicate {} falling back to Vanilla: {}", predId, t.toString());
            return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, vanillaCond);
        }
    }

    @Nullable
    static JsonPredicateLowerer.ResolvedPredicate encodeNamedPredicateElementFromServer(
            ServerLevel level, RegistryOps<JsonElement> ops, ResourceId rid
    ) {
        try {
            Identifier mcId = Identifier.tryBuild(rid.namespace(), rid.path());
            if (mcId == null) return null;
            ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            Optional<Holder.Reference<LootItemCondition>> opt = level.getServer()
                    .reloadableRegistries().lookup()
                    .lookup(Registries.PREDICATE)
                    .flatMap(reg -> reg.get(key));
            if (opt.isEmpty()) return null;
            LootItemCondition cond = opt.get().value();
            DataResult<JsonElement> enc = LootItemCondition.DIRECT_CODEC.encodeStart(ops, cond);
            return enc.result().map(el -> JsonPredicateLowerer.ResolvedPredicate.of(el, cond)).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // =========================================================================
    // 2. WORLD / GLOBAL PURE PREDICATE QUERIES (LICM-HOISTABLE!)
    // =========================================================================

    public static int predDayTime(ServerLevel level, Object periodObj) {
        long dt = level.getOverworldClockTime();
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
    // 3. LOCATION PREDICATE QUERIES (SHARES 16^3 CHUNK CACHE + TRIGGER EVAL CACHE)
    // =========================================================================

    private record ResolvedBiomeSet(
            Set<ResourceKey<Biome>> biomeKeys,
            List<TagKey<Biome>> biomeTags
    ) {}

    private static ResolvedBiomeSet resolveBiomeSet(List<String> specs) {
        return BIOME_SET_CACHE.computeIfAbsent(specs, list -> {
            Set<ResourceKey<Biome>> keys = new HashSet<>();
            List<TagKey<Biome>> tags = new ArrayList<>();
            for (String s : list) {
                if (s.startsWith("#")) {
                    Identifier id = Identifier.tryParse(s.substring(1));
                    if (id != null) tags.add(TagKey.create(Registries.BIOME, id));
                } else {
                    Identifier id = Identifier.tryParse(s);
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
        return BLOCK_SET_CACHE.computeIfAbsent(spec, s -> {
            boolean any = s.blockIds().isEmpty() && s.blockTags().isEmpty();
            Set<Block> blocks = new HashSet<>();
            for (String idStr : s.blockIds()) {
                if (idStr == null || idStr.isEmpty()) continue;
                Identifier id = Identifier.tryParse(idStr);
                if (id != null) {
                    BuiltInRegistries.BLOCK.getOptional(id).ifPresent(blocks::add);
                }
            }
            List<TagKey<Block>> tags = new ArrayList<>(s.blockTags().size());
            for (String tagStr : s.blockTags()) {
                if (tagStr == null || tagStr.isEmpty()) continue;
                Identifier id = Identifier.tryParse(tagStr);
                if (id != null) tags.add(TagKey.create(Registries.BLOCK, id));
            }
            return new ResolvedBlockSet(any, Set.copyOf(blocks), List.copyOf(tags), s.exactStateProps());
        });
    }

    public static boolean predBlockMatches(
            JitExecState state, ServerLevel level, double x, double y, double z, Object specObj
    ) {
        BlockState bs = BlockRuntimeOps.getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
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
            for (var e : rbs.stateProps().entrySet()) {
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
        return level.canSeeSky(bp);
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
    // 4. ENTITY PROPERTY PREDICATE QUERIES (ZERO LootContext ALLOCATION!)
    // =========================================================================

    private record ResolvedEntityTypeSet(
            Set<EntityType<?>> types,
            List<TagKey<EntityType<?>>> tags
    ) {}

    private static ResolvedEntityTypeSet resolveEntityTypeSet(PredicateLowerer.EntityTypeSpec spec) {
        return ENTITY_TYPE_SET_CACHE.computeIfAbsent(spec, s -> {
            Set<EntityType<?>> types = new HashSet<>();
            for (String t : s.entityTypes()) {
                Identifier id = Identifier.tryParse(t);
                if (id != null) BuiltInRegistries.ENTITY_TYPE.getOptional(id).ifPresent(types::add);
            }
            List<TagKey<EntityType<?>>> tags = new ArrayList<>(s.entityTypeTags().size());
            for (String tag : s.entityTypeTags()) {
                Identifier id = Identifier.tryParse(tag);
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
            if (actual.builtInRegistryHolder().is(tags.get(i))) return true;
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
        Predicate<Entity> pred = ENTITY_NBT_CACHE.computeIfAbsent(snbt, SelectorRuntimeOps::compileFastNbtPredicate);
        return pred.test(exec);
    }

    public static boolean predEntityDistance(Entity exec, double ox, double oy, double oz, Object specObj) {
        if (exec == null) return false;
        PredicateLowerer.DistanceSpec spec = (PredicateLowerer.DistanceSpec) specObj;
        return spec.matches(ox, oy, oz, exec.getX(), exec.getY(), exec.getZ());
    }

    public static boolean predPlayerGamemode(Entity exec, int mask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        GameType gt = sp.gameMode();
        if (gt == null) return false;
        int bit = switch (gt) {
            case SURVIVAL -> PredicateLowerer.GAMEMODE_SURVIVAL;
            case CREATIVE -> PredicateLowerer.GAMEMODE_CREATIVE;
            case ADVENTURE -> PredicateLowerer.GAMEMODE_ADVENTURE;
            case SPECTATOR -> PredicateLowerer.GAMEMODE_SPECTATOR;
        };
        return (mask & bit) != 0;
    }

    public static boolean predPlayerInput(Entity exec, int reqMask, int expMask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        if (reqMask == 0) return true;
        net.minecraft.world.entity.player.Input in = sp.getLastClientInput();
        if ((reqMask & PredicateLowerer.INPUT_FORWARD) != 0
                && in.forward() != ((expMask & PredicateLowerer.INPUT_FORWARD) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_BACKWARD) != 0
                && in.backward() != ((expMask & PredicateLowerer.INPUT_BACKWARD) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_LEFT) != 0
                && in.left() != ((expMask & PredicateLowerer.INPUT_LEFT) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_RIGHT) != 0
                && in.right() != ((expMask & PredicateLowerer.INPUT_RIGHT) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_JUMP) != 0
                && in.jump() != ((expMask & PredicateLowerer.INPUT_JUMP) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_SNEAK) != 0
                && in.shift() != ((expMask & PredicateLowerer.INPUT_SNEAK) != 0)) return false;
        if ((reqMask & PredicateLowerer.INPUT_SPRINT) != 0
                && in.sprint() != ((expMask & PredicateLowerer.INPUT_SPRINT) != 0)) return false;
        return true;
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityEffects(Entity exec, Object effectIdsObj) {
        if (!(exec instanceof LivingEntity le)) return false;
        List<String> ids = (List<String>) effectIdsObj;
        Optional<List<Holder<MobEffect>>> optHolders = EFFECT_LIST_CACHE.computeIfAbsent(ids, list -> {
            List<Holder<MobEffect>> out = new ArrayList<>(list.size());
            for (String s : list) {
                Identifier id = Identifier.tryParse(s);
                Optional<Holder.Reference<MobEffect>> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.get(id);
                if (opt.isEmpty()) {
                    return Optional.empty();
                }
                out.add(opt.get());
            }
            return Optional.of(List.copyOf(out));
        });
        if (optHolders.isEmpty()) return false;
        List<Holder<MobEffect>> holders = optHolders.get();
        for (int i = 0; i < holders.size(); i++) {
            if (!le.hasEffect(holders.get(i))) return false;
        }
        return true;
    }

    // =========================================================================
    // 5. ADR-8 ZERO-REPARSE DECODED RESIDUAL PREDICATE + NAMED/INLINE FALLBACKS
    // =========================================================================

    /**
     * ADR-8 compile-time pre-decoded residual {@link LootItemCondition} evaluation hook
     * (ZERO JSON parsing and ZERO Codec decoding at runtime).
     * <p>
     * When invoked through {@code PredicateFastPathSpi} with {@link JitExecState#lootContext}
     * attached, evaluates {@code cond.test(lootContext)} directly on the live passthrough context
     * (preserving custom RNG, damage source, attacker, tool, and visited-entry tracking).
     * Otherwise constructs a command {@link LootContext} from {@code (level, exec, x, y, z, dim)}.
     */
    public static boolean evalDecodedPredicate(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            String dim,
            Object compiledConditionObj
    ) {
        if (!(compiledConditionObj instanceof LootItemCondition cond)) {
            return false;
        }
        if (state != null && state.lootContext instanceof LootContext passthrough) {
            return cond.test(passthrough);
        }
        if (level == null) {
            return false;
        }
        ServerLevel actualLevel = BlockRuntimeOps.resolveLevelForDim(level, dim);
        return evalLootCondition(actualLevel, exec, x, y, z, cond, false);
    }

    public static boolean evalPredicateById(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predIdObj
    ) {
        if (level == null) return false;
        ResourceId predId;
        if (predIdObj instanceof PredicateCacheSlot slot) {
            predId = slot.resourceId();
        } else if (predIdObj instanceof ResourceId rid) {
            predId = rid;
        } else {
            return false;
        }
        if (predId == null) return false;
        ServerPredicateCaches caches = cachesFor(level);
        Optional<Holder.Reference<LootItemCondition>> opt =
                caches.namedPredCache.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
        if (opt.isEmpty()) return false;
        LootItemCondition cond = opt.get().value();
        boolean trackVisited = !isNonRecursiveLeaf(cond);
        if (state != null && state.lootContext instanceof LootContext passthrough) {
            if (!trackVisited) {
                return cond.test(passthrough);
            }
            LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(cond);
            if (passthrough.pushVisitedElement(entry)) {
                try {
                    return cond.test(passthrough);
                } finally {
                    passthrough.popVisitedElement(entry);
                }
            }
            return false;
        }
        return evalLootCondition(level, exec, x, y, z, cond, trackVisited);
    }

    private static Optional<Holder.Reference<LootItemCondition>> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        if (level == null || level.getServer() == null) return Optional.empty();
        Identifier mcId = Identifier.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        var reloadable = level.getServer().reloadableRegistries();
        if (reloadable == null) return Optional.empty();
        ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
        return reloadable.lookup()
                .lookup(Registries.PREDICATE)
                .flatMap(reg -> reg.get(key));
    }

    public static boolean evalPredicateInline(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predRefOrStr
    ) {
        if (predRefOrStr instanceof LootItemCondition cond) {
            return evalDecodedPredicate(state, level, exec, x, y, z, null, cond);
        }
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
                Optional<LootItemCondition> opt = INLINE_COND_CACHE.computeIfAbsent(leafJson, raw -> parseInlineCondition(level, raw));
                if (opt.isEmpty()) {
                    slot.runtimeCache = NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                cond = opt.get();
                slot.runtimeCache = cond;
                slot.runtimeCacheEpoch = epoch;
            }
            if (state != null && state.lootContext instanceof LootContext passthrough) {
                return cond.test(passthrough);
            }
            return evalLootCondition(level, exec, x, y, z, cond, false);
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
        Optional<LootItemCondition> opt = INLINE_COND_CACHE.computeIfAbsent(leafJson, raw -> parseInlineCondition(level, raw));
        if (opt.isEmpty()) return false;
        if (state != null && state.lootContext instanceof LootContext passthrough) {
            return opt.get().test(passthrough);
        }
        return evalLootCondition(level, exec, x, y, z, opt.get(), false);
    }

    static boolean isNonRecursiveLeaf(LootItemCondition cond) {
        return cond instanceof LootItemEntityPropertyCondition
                || cond instanceof LocationCheck
                || cond instanceof WeatherCheck
                || cond instanceof TimeCheck
                || cond instanceof LootItemRandomChanceCondition
                || cond instanceof EntityHasScoreCondition
                || cond instanceof DamageSourceCondition
                || cond instanceof MatchTool
                || cond instanceof LootItemKilledByPlayerCondition
                || cond instanceof EnchantmentActiveCheck
                //? if >=26.3 {
                || cond instanceof MatchBlock
                || cond instanceof IntValueCheck;
                //? } else {
                //|| cond instanceof LootItemBlockStatePropertyCondition
                //|| cond instanceof ValueCheckCondition;
                //? }
    }

    private static boolean evalLootCondition(
            ServerLevel level, Entity exec, double x, double y, double z,
            LootItemCondition cond, boolean trackVisited
    ) {
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, new Vec3(x, y, z))
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                //? if >=26.4 {
                .create(LootContextParamSets.COMMAND_PREDICATE);
                //? } else {
                //.create(LootContextParamSets.COMMAND);
                //? }
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        if (trackVisited) {
            ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        }
        return cond.test(ctx);
    }

    private static Optional<LootItemCondition> parseInlineCondition(ServerLevel level, String raw) {
        try {
            RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
            JsonElement elem = JsonParser.parseString(raw);
            return LootItemCondition.DIRECT_CODEC.parse(ops, elem).result();
        } catch (RuntimeException ex) {
            try {
                Object tree = PredicateLowerer.parseJsonOrSnbt(raw);
                String json = PredicateLowerer.toJsonString(tree);
                RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
                JsonElement elem = JsonParser.parseString(json);
                return LootItemCondition.DIRECT_CODEC.parse(ops, elem).result();
            } catch (RuntimeException ignored) {
                return Optional.empty();
            }
        }
    }
}
