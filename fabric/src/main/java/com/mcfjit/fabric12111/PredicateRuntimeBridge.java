package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.PredicateCacheSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.ir.model.JsonSnbtCodec;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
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
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
//? if >=1.21.5 {
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.criterion.DataComponentMatchers;
import net.minecraft.advancements.criterion.EntityEquipmentPredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.predicates.CustomDataPredicate;
import net.minecraft.core.component.predicates.DataComponentPredicate;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.item.component.CustomData;
//? }
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.scores.Team;
import net.minecraft.world.level.storage.loot.LootContext;
//? if <1.20.5 {
//import net.minecraft.world.level.storage.loot.LootDataType;
//import net.minecraft.world.level.storage.loot.predicates.LootItemConditions;
//? }
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.DamageSourceCondition;
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
//? }
import net.minecraft.world.level.storage.loot.predicates.EntityHasScoreCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#PREDICATE} static runtime bridge (ADR-4, ADR-7, ADR-8):
 * backs all Orthogonal IR v2 {@code pred.*} queries, compile-time pre-decoded residual
 * {@link LootItemCondition} leaves ({@link #evalDecodedPredicate}), named/inline predicate fallback,
 * and compiled {@code @e[predicate=<id>]} entity selector filters — all using server-scoped
 * bounded LRU caches in {@link ServerRuntimeCaches}.
 */
public final class PredicateRuntimeBridge {

    static final MethodType EXACT_PREDICATE_TYPE = MethodType.methodType(
            boolean.class,
            JitExecState.class,
            ServerLevel.class,
            Entity.class,
            double.class, double.class, double.class
    );

    private static final PredicateBytecodeCompiler PRED_COMPILER = new PredicateBytecodeCompiler(ServerJitManager.ABI);

    private static final class SelectorPredThreadSlot {
        final JitExecState state = new JitExecState();
        final ReusableCommandLootContext fallbackLootCtx = new ReusableCommandLootContext();
        int depth;
        int lastTick = Integer.MIN_VALUE;
        long lastReloadEpoch = Long.MIN_VALUE;
    }

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    private static final ThreadLocal<SelectorPredThreadSlot> TL_PRED_STATE =
            ThreadLocal.withInitial(SelectorPredThreadSlot::new);

    private static final AtomicLong SELECTOR_COMPILED_HITS = new AtomicLong(0);
    private static final AtomicLong SELECTOR_VANILLA_FALLBACKS = new AtomicLong(0);

    private PredicateRuntimeBridge() {}

    public static void clearThreadLocals() {
        TL_PRED_STATE.remove();
        TL_POS.remove();
    }

    private static final Predicate<Entity> FALSE_ENTITY_PRED = e -> false;

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-resolving predicate block/fluid/biome/
     * entity-type/effect/NBT descriptors and wrapping {@link PredicateCacheSlot}s into server+epoch-validated
     * inline slots embedded directly in hidden-class {@code classData} (zero runtime cache-map lookup).
     */
    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof PredicateSpecs.BlockSetSpec spec) {
            return resolveBlockSet(caches, spec);
        }
        if (entry instanceof PredicateSpecs.FluidSetSpec spec) {
            return resolveFluidSet(caches, spec);
        }
        if (entry instanceof PredicateSpecs.EntityTypeSpec spec) {
            return resolveEntityTypeSet(caches, spec);
        }
        if (entry instanceof PredicateSpecs.BiomeSetSpec spec) {
            return buildResolvedBiomeSet(spec.biomes());
        }
        if (entry instanceof PredicateSpecs.EffectListSpec spec) {
            return buildResolvedEffectList(spec.effectIds());
        }
        if (entry instanceof PredicateSpecs.EntityNbtSpec spec) {
            Predicate<Entity> compiled = SelectorRuntimeOps.compileFastNbtPredicate(spec.snbt());
            return compiled != null ? compiled : FALSE_ENTITY_PRED;
        }
        if (entry instanceof PredicateCacheSlot slot) {
            return slot.resourceId() != null
                    ? new LinkedNamedPredicateSlot(slot.resourceId())
                    : new LinkedInlinePredicateSlot(slot.predicateKey());
        }
        return entry;
    }

    /** Per-server+epoch inline slot for compiled named predicates (bypasses {@code namedPredicates} map). */
    static final class LinkedNamedPredicateSlot {
        final ResourceId predId;
        volatile ServerRuntimeCaches cachedOwner;
        volatile long cachedEpoch;
        //? if >=1.20.5 {
        volatile Optional<Holder.Reference<LootItemCondition>> cachedOpt;
        //? } else {
        //volatile Optional<LootItemCondition> cachedOpt;
        //? }

        LinkedNamedPredicateSlot(ResourceId predId) {
            this.predId = predId;
        }
    }

    /** Per-server+epoch inline slot for compiled inline residual predicates (bypasses {@code predInlineConds} map). */
    static final class LinkedInlinePredicateSlot {
        final String leafJson;
        volatile ServerRuntimeCaches cachedOwner;
        volatile long cachedEpoch;
        volatile Optional<LootItemCondition> cachedOpt;

        LinkedInlinePredicateSlot(String leafJson) {
            this.leafJson = leafJson;
        }
    }

    /**
     * Combined link-time {@code ConstPool} mapper used when compiling standalone predicates
     * ({@link McfJitPredicateFastPathProvider} and selector predicates).
     */
    static Object linkPredicateConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        Object linked = linkConstPoolEntry(caches, entry);
        if (linked != entry) return linked;
        linked = BlockRuntimeOps.linkConstPoolEntry(caches, entry);
        if (linked != entry) return linked;
        linked = SelectorRuntimeOps.linkConstPoolEntry(caches, entry);
        if (linked != entry) return linked;
        return NbtRuntimeOps.linkConstPoolEntry(caches, entry);
    }

    public static long selectorCompiledHits() { return SELECTOR_COMPILED_HITS.get(); }
    public static long selectorVanillaFallbacks() { return SELECTOR_VANILLA_FALLBACKS.get(); }

    // =========================================================================
    // 1. COMPILED @e[predicate=<id>] / @e[predicate=!<id>] SELECTOR FILTER
    // =========================================================================

    public static final class SelectorPredicateFilter {
        private final ResourceId predId;
        private final boolean negated;

        /** Server+epoch-validated inline cache holding {@link CompiledNamedPredicate}. */
        transient volatile ServerRuntimeCaches cachedOwner;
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

    enum NamedPredState {
        MISSING,
        COMPILED,
        VANILLA_FALLBACK
    }

    record CompiledNamedPredicate(
            NamedPredState state,
            @Nullable HiddenClassLoader.LoadedClass loadedClass,
            @Nullable MethodHandle exactHandle,
            @Nullable LootItemCondition vanillaCondition,
            boolean trackVisited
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

    /**
     * Evaluates {@code @e[predicate=<id>]} / {@code @e[predicate=!<id>]} against candidate {@code entity}.
     * Preserves 100% Vanilla {@code EntitySelectorOptions} parity (missing predicate returns {@code false}
     * even when negated).
     */
    public static boolean testSelectorPredicate(ServerLevel callerLevel, Entity entity, SelectorPredicateFilter filter) {
        if (entity == null || !(entity.level() instanceof ServerLevel entityLevel)) {
            return false;
        }
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevelOrNull(entityLevel);
        CompiledNamedPredicate entry;
        long epoch;
        if (caches != null) {
            epoch = caches.reloadEpoch.get();
            if (filter.cachedOwner == caches && filter.cachedEpoch == epoch
                    && filter.cachedEntry instanceof CompiledNamedPredicate cached) {
                entry = cached;
            } else {
                entry = caches.selectorPredicates.get(filter.predId());
                if (entry == null) {
                    entry = caches.selectorPredicates.computeIfAbsent(filter.predId(),
                            id -> compileNamedPredicateForSelector(entityLevel, id));
                }
                filter.cachedOwner = caches;
                filter.cachedEntry = entry;
                filter.cachedEpoch = epoch;
            }
        } else {
            epoch = Long.MIN_VALUE;
            entry = compileNamedPredicateForSelector(entityLevel, filter.predId());
        }
        if (entry == null || entry.state() == NamedPredState.MISSING) {
            return false;
        }
        if (entry.state() == NamedPredState.COMPILED && entry.exactHandle() != null) {
            MinecraftServer srv = entityLevel.getServer();
            boolean onServerThread = srv != null && srv.isSameThread();
            SelectorPredThreadSlot tlSlot = TL_PRED_STATE.get();
            JitExecState st = tlSlot.state;
            int tick = srv != null ? srv.getTickCount() : Integer.MIN_VALUE;
            if (!onServerThread || tlSlot.depth > 0 || tlSlot.lastTick != tick
                    || tlSlot.lastReloadEpoch != epoch
                    || st.cachedChunkLevel != entityLevel) {
                st.invalidateBlockCache();
                tlSlot.lastTick = tick;
                tlSlot.lastReloadEpoch = epoch;
            }
            tlSlot.depth++;
            try {
                MethodHandle mh = entry.exactHandle();
                boolean res = (boolean) mh.invokeExact(st, entityLevel, entity,
                        entity.getX(), entity.getY(), entity.getZ());
                SELECTOR_COMPILED_HITS.incrementAndGet();
                return filter.negated() != res;
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable t) {
                // Fall through to Vanilla safety net
            } finally {
                tlSlot.depth--;
                if (tlSlot.depth <= 0) {
                    tlSlot.depth = 0;
                    if (onServerThread) {
                        st.scrubPredicateKeepingBlockCache();
                    } else {
                        st.releaseAll();
                        TL_PRED_STATE.remove();
                    }
                } else {
                    st.invalidateBlockCache();
                }
            }
        }
        LootItemCondition cond = entry.vanillaCondition();
        if (cond == null) return false;
        SELECTOR_VANILLA_FALLBACKS.incrementAndGet();
        MinecraftServer srv = entityLevel.getServer();
        boolean onServerThread = srv != null && srv.isSameThread();
        boolean res;
        if (onServerThread) {
            SelectorPredThreadSlot tlSlot = TL_PRED_STATE.get();
            int tick = srv.getTickCount();
            if (tlSlot.lastTick != tick || tlSlot.lastReloadEpoch != epoch) {
                tlSlot.state.invalidateBlockCache();
                tlSlot.fallbackLootCtx.resetForPool();
                tlSlot.lastTick = tick;
                tlSlot.lastReloadEpoch = epoch;
            }
            res = tlSlot.fallbackLootCtx.eval(entityLevel, entity,
                    entity.getX(), entity.getY(), entity.getZ(), cond, entry.trackVisited());
        } else {
            res = ReusableCommandLootContext.evalFresh(entityLevel, entity,
                    entity.getX(), entity.getY(), entity.getZ(), cond, entry.trackVisited());
        }
        return filter.negated() != res;
    }

    static Codec<LootItemCondition> conditionCodec() {
        //? if >=1.20.5 {
        return LootItemCondition.DIRECT_CODEC;
        //? } else {
        //return LootItemConditions.CODEC;
        //? }
    }

    private static CompiledNamedPredicate compileNamedPredicateForSelector(ServerLevel level, ResourceId predId) {
        LootItemCondition vanillaCond = lookupNamedPredicateValue(level, predId);
        if (vanillaCond == null) {
            return new CompiledNamedPredicate(NamedPredState.MISSING, null, null, null, false);
        }
        boolean trackVisited = !isNonRecursiveLeaf(vanillaCond);
        try {
            ServerJitManager mgr = ServerJitManager.get(level.getServer());
            DynamicOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
            DataResult<JsonElement> encoded = conditionCodec().encodeStart(ops, vanillaCond);
            JsonElement rootJson = encoded.result().orElse(null);
            if (rootJson == null) {
                return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, null, vanillaCond, trackVisited);
            }

            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> resolver = id -> {
                if (mgr != null) {
                    JsonPredicateLowerer.ResolvedPredicate rp = mgr.resolvePredicate(id);
                    if (rp != null) return rp;
                }
                return resolveNamedPredicateFromServer(level, ops, id);
            };
            Map<String, ObjectiveKind> objKinds = mgr != null ? mgr.snapshotObjectiveKindsPublic() : Map.of();
            Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(ops);
            JsonPredicateLowerer.Options opts = new JsonPredicateLowerer.Options(
                    resolver, objKinds, PredicateSpecs.ContextMode.COMMAND, unpacker::decodeResidualPredicate);
            PredicateSpecs.LowerResult lr = JsonPredicateLowerer.DEFAULT.lower(rootJson, vanillaCond, predId, opts);
            if (lr.nativeLeafCount() == 0 && !lr.fullyNative()) {
                return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, null, vanillaCond, trackVisited);
            }
            ServerRuntimeCaches caches = mgr != null ? mgr.caches() : ServerRuntimeCaches.forLevel(level);
            HiddenClassLoader.LoadedClass loaded = PRED_COMPILER.compileAndLoad(
                    predId.toString(), lr.expr(), null,
                    entry -> linkPredicateConstPoolEntry(caches, entry));
            MethodHandle exact = loaded.entryHandle().asType(EXACT_PREDICATE_TYPE);
            return new CompiledNamedPredicate(NamedPredState.COMPILED, loaded, exact, vanillaCond, trackVisited);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            ServerJitManager.LOGGER.debug("Selector predicate {} falling back to Vanilla: {}", predId, t.toString());
            return new CompiledNamedPredicate(NamedPredState.VANILLA_FALLBACK, null, null, vanillaCond, trackVisited);
        }
    }

    @Nullable
    static JsonPredicateLowerer.ResolvedPredicate resolveNamedPredicateFromServer(
            ServerLevel level, DynamicOps<JsonElement> ops, ResourceId id
    ) {
        LootItemCondition cond = lookupNamedPredicateValue(level, id);
        if (cond == null) return null;
        JsonElement encoded = conditionCodec().encodeStart(ops, cond).result().orElse(null);
        return encoded != null ? JsonPredicateLowerer.ResolvedPredicate.of(encoded, cond) : null;
    }

    @Nullable
    private static LootItemCondition lookupNamedPredicateValue(ServerLevel level, ResourceId id) {
        //? if >=1.20.5 {
        return lookupNamedPredicate(level, id).map(Holder.Reference::value).orElse(null);
        //? } else {
        //if (level == null || level.getServer() == null) return null;
        //var mcId = McIds.tryBuild(id.namespace(), id.path());
        //if (mcId == null) return null;
        //return level.getServer().getLootData().getElement(LootDataType.PREDICATE, mcId);
        //? }
    }

    //? if >=1.20.5 {
    private static Optional<Holder.Reference<LootItemCondition>> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        if (level == null || level.getServer() == null) return Optional.empty();
        var mcId = McIds.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
        return level.getServer().reloadableRegistries().lookup()
                .lookup(Registries.PREDICATE)
                .flatMap(reg -> reg.get(key));
    }
    //? }

    // =========================================================================
    // 2. WORLD / GLOBAL PURE PREDICATE QUERIES (LICM-HOISTABLE)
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
    // 3. LOCATION PREDICATE QUERIES (SHARES 16^3 CHUNK CACHE + TRIGGER EVAL CACHE)
    // =========================================================================

    record ResolvedBiomeSet(
            Set<ResourceKey<Biome>> biomeKeys,
            List<TagKey<Biome>> biomeTags
    ) {}

    private static ResolvedBiomeSet buildResolvedBiomeSet(List<String> specs) {
        Set<ResourceKey<Biome>> keys = new HashSet<>();
        List<TagKey<Biome>> tags = new ArrayList<>();
        for (String s : specs) {
            if (s.startsWith("#")) {
                var id = McIds.tryParse(s.substring(1));
                if (id != null) tags.add(TagKey.create(Registries.BIOME, id));
            } else {
                var id = McIds.tryParse(s);
                if (id != null) keys.add(ResourceKey.create(Registries.BIOME, id));
            }
        }
        return new ResolvedBiomeSet(Set.copyOf(keys), List.copyOf(tags));
    }

    @SuppressWarnings("unchecked")
    public static boolean predBiomeMatches(ServerLevel level, double x, double y, double z, Object biomeSpecsObj) {
        if (level == null) return false;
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
        ResolvedBiomeSet set;
        if (biomeSpecsObj instanceof ResolvedBiomeSet linked) {
            set = linked;
        } else if (biomeSpecsObj instanceof PredicateSpecs.BiomeSetSpec spec) {
            set = buildResolvedBiomeSet(spec.biomes());
        } else {
            set = buildResolvedBiomeSet((List<String>) biomeSpecsObj);
        }
        for (ResourceKey<Biome> key : set.biomeKeys()) {
            if (biome.is(key)) return true;
        }
        List<TagKey<Biome>> tags = set.biomeTags();
        for (int i = 0; i < tags.size(); i++) {
            if (biome.is(tags.get(i))) return true;
        }
        return false;
    }

    private record BlockPropBinding(
            Block block,
            Property<?>[] props,
            Object[] values,
            boolean impossible
    ) {}

    static final class ResolvedBlockSet {
        final boolean matchAnyBlock;
        final Block singleBlock;
        final Set<Block> blocks;
        final List<TagKey<Block>> tags;
        final Map<String, String> stateProps;
        final Property<?>[] preParsedProps;
        final Object[] preParsedValues;
        final boolean impossibleProps;
        final String[] dynPropNames;
        final String[] dynPropValues;
        volatile BlockPropBinding lastPropBinding;

        ResolvedBlockSet(
                boolean matchAnyBlock,
                Set<Block> blocks,
                List<TagKey<Block>> tags,
                Map<String, String> stateProps
        ) {
            this.matchAnyBlock = matchAnyBlock;
            this.blocks = blocks;
            this.tags = tags;
            this.stateProps = stateProps == null ? Map.of() : stateProps;
            this.singleBlock = (!matchAnyBlock && blocks.size() == 1 && tags.isEmpty())
                    ? blocks.iterator().next()
                    : null;
            if (this.stateProps.isEmpty()) {
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.dynPropNames = null;
                this.dynPropValues = null;
            } else if (this.singleBlock != null) {
                int n = this.stateProps.size();
                Property<?>[] props = new Property<?>[n];
                Object[] vals = new Object[n];
                boolean impossible = false;
                int i = 0;
                var stateDef = this.singleBlock.getStateDefinition();
                for (Map.Entry<String, String> e : this.stateProps.entrySet()) {
                    Property<?> prop = stateDef.getProperty(e.getKey());
                    if (prop == null) {
                        impossible = true;
                        break;
                    }
                    Optional<?> parsed = prop.getValue(e.getValue());
                    if (parsed.isEmpty()) {
                        impossible = true;
                        break;
                    }
                    props[i] = prop;
                    vals[i] = parsed.get();
                    i++;
                }
                this.preParsedProps = impossible ? null : props;
                this.preParsedValues = impossible ? null : vals;
                this.impossibleProps = impossible;
                this.dynPropNames = null;
                this.dynPropValues = null;
            } else {
                int n = this.stateProps.size();
                String[] names = new String[n];
                String[] vals = new String[n];
                int i = 0;
                for (Map.Entry<String, String> e : this.stateProps.entrySet()) {
                    names[i] = e.getKey();
                    vals[i] = e.getValue();
                    i++;
                }
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.dynPropNames = names;
                this.dynPropValues = vals;
            }
        }

        boolean matchAnyBlock() { return matchAnyBlock; }
        Set<Block> blocks() { return blocks; }
        List<TagKey<Block>> tags() { return tags; }
        Map<String, String> stateProps() { return stateProps; }
    }

    static ResolvedBlockSet resolveBlockSet(PredicateSpecs.BlockSetSpec spec) {
        return resolveBlockSet(ServerRuntimeCaches.HEADLESS_FALLBACK, spec);
    }

    static ResolvedBlockSet resolveBlockSet(@Nullable ServerLevel level, PredicateSpecs.BlockSetSpec spec) {
        return resolveBlockSet(ServerRuntimeCaches.forLevel(level), spec);
    }

    static ResolvedBlockSet resolveBlockSet(ServerRuntimeCaches caches, PredicateSpecs.BlockSetSpec s) {
        boolean any = s.blockIds().isEmpty() && s.blockTags().isEmpty();
        Set<Block> blocks = new HashSet<>();
        for (String idStr : s.blockIds()) {
            if (idStr == null || idStr.isEmpty()) continue;
            var id = McIds.tryParse(idStr);
            if (id != null) {
                BuiltInRegistries.BLOCK.getOptional(id).ifPresent(blocks::add);
            }
        }
        List<TagKey<Block>> tags = new ArrayList<>(s.blockTags().size());
        for (String tagStr : s.blockTags()) {
            if (tagStr == null || tagStr.isEmpty()) continue;
            var id = McIds.tryParse(tagStr);
            if (id != null) tags.add(TagKey.create(Registries.BLOCK, id));
        }
        return new ResolvedBlockSet(any, Set.copyOf(blocks), List.copyOf(tags), s.exactStateProps());
    }

    private static BlockPropBinding bindBlockProperties(Block block, String[] names, String[] valStrs) {
        var stateDef = block.getStateDefinition();
        int n = names.length;
        Property<?>[] props = new Property<?>[n];
        Object[] vals = new Object[n];
        for (int i = 0; i < n; i++) {
            Property<?> prop = stateDef.getProperty(names[i]);
            if (prop == null) {
                return new BlockPropBinding(block, null, null, true);
            }
            Optional<?> parsed = prop.getValue(valStrs[i]);
            if (parsed.isEmpty()) {
                return new BlockPropBinding(block, null, null, true);
            }
            props[i] = prop;
            vals[i] = parsed.get();
        }
        return new BlockPropBinding(block, props, vals, false);
    }

    public static boolean predBlockMatches(
            JitExecState state, ServerLevel level, double x, double y, double z, Object specObj
    ) {
        if (level == null) return false;
        BlockState bs = BlockRuntimeOps.getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        ResolvedBlockSet rbs = (specObj instanceof ResolvedBlockSet linked)
                ? linked
                : resolveBlockSet(ServerRuntimeCaches.forState(state, level), (PredicateSpecs.BlockSetSpec) specObj);
        return matchesResolvedBlockSet(bs, rbs);
    }

    static boolean matchesResolvedBlockSet(BlockState bs, ResolvedBlockSet rbs) {
        if (rbs.singleBlock != null) {
            if (bs.getBlock() != rbs.singleBlock) return false;
            if (rbs.impossibleProps) return false;
            Property<?>[] props = rbs.preParsedProps;
            if (props != null) {
                Object[] expected = rbs.preParsedValues;
                for (int i = 0; i < props.length; i++) {
                    Object actual = bs.getValue(props[i]);
                    if (actual != expected[i] && !expected[i].equals(actual)) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (!rbs.matchAnyBlock) {
            boolean matched = rbs.blocks.contains(bs.getBlock());
            if (!matched) {
                List<TagKey<Block>> tags = rbs.tags;
                for (int i = 0; i < tags.size(); i++) {
                    if (bs.is(tags.get(i))) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) return false;
        }
        String[] names = rbs.dynPropNames;
        if (names != null) {
            Block blk = bs.getBlock();
            BlockPropBinding binding = rbs.lastPropBinding;
            if (binding == null || binding.block != blk) {
                binding = bindBlockProperties(blk, names, rbs.dynPropValues);
                rbs.lastPropBinding = binding;
            }
            if (binding.impossible) return false;
            Property<?>[] props = binding.props;
            Object[] expected = binding.values;
            for (int i = 0; i < props.length; i++) {
                Object actual = bs.getValue(props[i]);
                if (actual != expected[i] && !expected[i].equals(actual)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static int predLightLevel(ServerLevel level, double x, double y, double z) {
        if (level == null) return -1;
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
        if (level == null) return false;
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        return level.canSeeSky(bp);
    }

    public static boolean predIsSmokey(ServerLevel level, double x, double y, double z, boolean expected) {
        if (level == null) return false;
        BlockPos.MutableBlockPos bp = TL_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean loaded = (cache != null && cache.matchesLevel(level))
                ? cache.isLoaded(level, bp)
                : level.isLoaded(bp);
        return loaded && (CampfireBlock.isSmokeyPos(level, bp) == expected);
    }

    private record FluidPropBinding(
            Fluid fluid,
            Property<?>[] props,
            Object[] values,
            boolean impossible
    ) {}

    static final class ResolvedFluidSet {
        final boolean matchAnyFluid;
        final Fluid singleFluid;
        final Set<Fluid> fluids;
        final List<TagKey<Fluid>> tags;
        final Property<?>[] preParsedProps;
        final Object[] preParsedValues;
        final boolean impossibleProps;
        final String[] dynPropNames;
        final String[] dynPropValues;
        volatile FluidPropBinding lastPropBinding;

        ResolvedFluidSet(
                boolean matchAnyFluid,
                Set<Fluid> fluids,
                List<TagKey<Fluid>> tags,
                Map<String, String> stateProps
        ) {
            this.matchAnyFluid = matchAnyFluid;
            this.fluids = fluids;
            this.tags = tags;
            Map<String, String> sp = stateProps == null ? Map.of() : stateProps;
            this.singleFluid = (!matchAnyFluid && fluids.size() == 1 && tags.isEmpty())
                    ? fluids.iterator().next()
                    : null;
            if (sp.isEmpty()) {
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.dynPropNames = null;
                this.dynPropValues = null;
            } else if (this.singleFluid != null) {
                int n = sp.size();
                Property<?>[] props = new Property<?>[n];
                Object[] vals = new Object[n];
                boolean impossible = false;
                int i = 0;
                var stateDef = this.singleFluid.getStateDefinition();
                for (Map.Entry<String, String> e : sp.entrySet()) {
                    Property<?> prop = stateDef.getProperty(e.getKey());
                    if (prop == null) {
                        impossible = true;
                        break;
                    }
                    Optional<?> parsed = prop.getValue(e.getValue());
                    if (parsed.isEmpty()) {
                        impossible = true;
                        break;
                    }
                    props[i] = prop;
                    vals[i] = parsed.get();
                    i++;
                }
                this.preParsedProps = impossible ? null : props;
                this.preParsedValues = impossible ? null : vals;
                this.impossibleProps = impossible;
                this.dynPropNames = null;
                this.dynPropValues = null;
            } else {
                int n = sp.size();
                String[] names = new String[n];
                String[] vals = new String[n];
                int i = 0;
                for (Map.Entry<String, String> e : sp.entrySet()) {
                    names[i] = e.getKey();
                    vals[i] = e.getValue();
                    i++;
                }
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.dynPropNames = names;
                this.dynPropValues = vals;
            }
        }
    }

    static ResolvedFluidSet resolveFluidSet(ServerRuntimeCaches caches, PredicateSpecs.FluidSetSpec s) {
        boolean any = s.fluidIds().isEmpty() && s.fluidTags().isEmpty();
        Set<Fluid> fluids = new HashSet<>();
        for (String idStr : s.fluidIds()) {
            if (idStr == null || idStr.isEmpty()) continue;
            var id = McIds.tryParse(idStr);
            if (id != null) {
                BuiltInRegistries.FLUID.getOptional(id).ifPresent(fluids::add);
            }
        }
        List<TagKey<Fluid>> tags = new ArrayList<>(s.fluidTags().size());
        for (String tagStr : s.fluidTags()) {
            if (tagStr == null || tagStr.isEmpty()) continue;
            var id = McIds.tryParse(tagStr);
            if (id != null) tags.add(TagKey.create(Registries.FLUID, id));
        }
        return new ResolvedFluidSet(any, Set.copyOf(fluids), List.copyOf(tags), s.exactStateProps());
    }

    private static FluidPropBinding bindFluidProperties(Fluid fluid, String[] names, String[] valStrs) {
        var stateDef = fluid.getStateDefinition();
        int n = names.length;
        Property<?>[] props = new Property<?>[n];
        Object[] vals = new Object[n];
        for (int i = 0; i < n; i++) {
            Property<?> prop = stateDef.getProperty(names[i]);
            if (prop == null) {
                return new FluidPropBinding(fluid, null, null, true);
            }
            Optional<?> parsed = prop.getValue(valStrs[i]);
            if (parsed.isEmpty()) {
                return new FluidPropBinding(fluid, null, null, true);
            }
            props[i] = prop;
            vals[i] = parsed.get();
        }
        return new FluidPropBinding(fluid, props, vals, false);
    }

    public static boolean predFluidMatches(
            JitExecState state, ServerLevel level, double x, double y, double z, Object specObj
    ) {
        if (level == null) return false;
        int bx = Mth.floor(x);
        int by = Mth.floor(y);
        int bz = Mth.floor(z);
        FluidState fs;
        if (level.getChunkSource() != null) {
            BlockState bs = BlockRuntimeOps.getBlockStateCached(state, level, bx, by, bz);
            if (bs == null) return false;
            fs = bs.getFluidState();
        } else {
            BlockPos.MutableBlockPos bp = TL_POS.get();
            bp.set(bx, by, bz);
            if (!level.isLoaded(bp)) return false;
            fs = level.getFluidState(bp);
        }
        if (fs == null) return false;
        ResolvedFluidSet rfs = (specObj instanceof ResolvedFluidSet linked)
                ? linked
                : resolveFluidSet(ServerRuntimeCaches.forState(state, level), (PredicateSpecs.FluidSetSpec) specObj);
        return matchesResolvedFluidSet(fs, rfs);
    }

    static boolean matchesResolvedFluidSet(FluidState fs, ResolvedFluidSet rfs) {
        if (rfs.singleFluid != null) {
            if (fs.getType() != rfs.singleFluid) return false;
            if (rfs.impossibleProps) return false;
            Property<?>[] props = rfs.preParsedProps;
            if (props != null) {
                Object[] expected = rfs.preParsedValues;
                for (int i = 0; i < props.length; i++) {
                    Object actual = fs.getValue(props[i]);
                    if (actual != expected[i] && !expected[i].equals(actual)) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (!rfs.matchAnyFluid) {
            boolean matched = rfs.fluids.contains(fs.getType());
            if (!matched) {
                List<TagKey<Fluid>> tags = rfs.tags;
                for (int i = 0; i < tags.size(); i++) {
                    if (fs.is(tags.get(i))) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) return false;
        }
        String[] names = rfs.dynPropNames;
        if (names != null) {
            Fluid fl = fs.getType();
            FluidPropBinding binding = rfs.lastPropBinding;
            if (binding == null || binding.fluid != fl) {
                binding = bindFluidProperties(fl, names, rfs.dynPropValues);
                rfs.lastPropBinding = binding;
            }
            if (binding.impossible) return false;
            Property<?>[] props = binding.props;
            Object[] expected = binding.values;
            for (int i = 0; i < props.length; i++) {
                Object actual = fs.getValue(props[i]);
                if (actual != expected[i] && !expected[i].equals(actual)) {
                    return false;
                }
            }
        }
        return true;
    }

    // =========================================================================
    // 4. ENTITY PROPERTY PREDICATE QUERIES (ZERO LootContext ALLOCATION)
    // =========================================================================

    record ResolvedEntityTypeSet(
            @Nullable EntityType<?> singleType,
            Set<EntityType<?>> types,
            List<TagKey<EntityType<?>>> tags
    ) {}

    static ResolvedEntityTypeSet resolveEntityTypeSet(ServerRuntimeCaches caches, PredicateSpecs.EntityTypeSpec s) {
        Set<EntityType<?>> types = new HashSet<>();
        for (String t : s.entityTypes()) {
            var id = McIds.tryParse(t);
            if (id != null) BuiltInRegistries.ENTITY_TYPE.getOptional(id).ifPresent(types::add);
        }
        List<TagKey<EntityType<?>>> tags = new ArrayList<>(s.entityTypeTags().size());
        for (String tag : s.entityTypeTags()) {
            var id = McIds.tryParse(tag);
            if (id != null) tags.add(TagKey.create(Registries.ENTITY_TYPE, id));
        }
        Set<EntityType<?>> immutableTypes = Set.copyOf(types);
        List<TagKey<EntityType<?>>> immutableTags = List.copyOf(tags);
        EntityType<?> single = (immutableTypes.size() == 1 && immutableTags.isEmpty())
                ? immutableTypes.iterator().next()
                : null;
        return new ResolvedEntityTypeSet(single, immutableTypes, immutableTags);
    }

    public static boolean predEntityType(ServerLevel level, Entity exec, Object specObj) {
        if (exec == null) return false;
        ResolvedEntityTypeSet set = (specObj instanceof ResolvedEntityTypeSet linked)
                ? linked
                : resolveEntityTypeSet(ServerRuntimeCaches.forLevel(level), (PredicateSpecs.EntityTypeSpec) specObj);
        EntityType<?> actual = exec.getType();
        if (set.singleType() != null) {
            return actual == set.singleType();
        }
        if (set.types().contains(actual)) return true;
        List<TagKey<EntityType<?>>> tags = set.tags();
        for (int i = 0; i < tags.size(); i++) {
            if (actual.is(tags.get(i))) return true;
        }
        return false;
    }

    public static boolean predEntityFlags(Entity exec, int reqMask, int expMask) {
        if (exec == null) return false;
        if ((reqMask & PredicateSpecs.FLAG_ON_GROUND) != 0
                && exec.onGround() != ((expMask & PredicateSpecs.FLAG_ON_GROUND) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_ON_FIRE) != 0
                && exec.isOnFire() != ((expMask & PredicateSpecs.FLAG_ON_FIRE) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_SNEAKING) != 0
                && exec.isCrouching() != ((expMask & PredicateSpecs.FLAG_SNEAKING) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_SPRINTING) != 0
                && exec.isSprinting() != ((expMask & PredicateSpecs.FLAG_SPRINTING) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_SWIMMING) != 0
                && exec.isSwimming() != ((expMask & PredicateSpecs.FLAG_SWIMMING) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_FLYING) != 0) {
            boolean isFlying = (exec instanceof LivingEntity le)
                    && (le.isFallFlying() || (le instanceof Player p && p.getAbilities().flying));
            if (isFlying != ((expMask & PredicateSpecs.FLAG_FLYING) != 0)) return false;
        }
        if ((reqMask & PredicateSpecs.FLAG_IN_WATER) != 0
                && exec.isInWater() != ((expMask & PredicateSpecs.FLAG_IN_WATER) != 0)) return false;
        if ((reqMask & PredicateSpecs.FLAG_FALL_FLYING) != 0 && exec instanceof LivingEntity le) {
            if (le.isFallFlying() != ((expMask & PredicateSpecs.FLAG_FALL_FLYING) != 0)) return false;
        }
        if ((reqMask & PredicateSpecs.FLAG_BABY) != 0 && exec instanceof LivingEntity le) {
            if (le.isBaby() != ((expMask & PredicateSpecs.FLAG_BABY) != 0)) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityNbt(Entity exec, Object predObj) {
        if (exec == null || predObj == null) return false;
        if (predObj instanceof Predicate<?> linked) {
            return ((Predicate<Entity>) linked).test(exec);
        }
        String snbt = (predObj instanceof PredicateSpecs.EntityNbtSpec spec)
                ? spec.snbt()
                : String.valueOf(predObj);
        Predicate<Entity> compiled = SelectorRuntimeOps.compileFastNbtPredicate(snbt);
        return compiled != null && compiled.test(exec);
    }

    public static boolean predEntityDistance(Entity exec, double ox, double oy, double oz, Object specObj) {
        if (exec == null) return false;
        PredicateSpecs.DistanceSpec spec = (PredicateSpecs.DistanceSpec) specObj;
        return spec.matches(ox, oy, oz, exec.getX(), exec.getY(), exec.getZ());
    }

    public static boolean predPlayerGamemode(Entity exec, int mask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        //? if >=1.21.5 {
        GameType gt = sp.gameMode();
        //? } else {
        //GameType gt = sp.gameMode.getGameModeForPlayer();
        //? }
        if (gt == null) return false;
        int bit = switch (gt) {
            case SURVIVAL -> PredicateSpecs.GAMEMODE_SURVIVAL;
            case CREATIVE -> PredicateSpecs.GAMEMODE_CREATIVE;
            case ADVENTURE -> PredicateSpecs.GAMEMODE_ADVENTURE;
            case SPECTATOR -> PredicateSpecs.GAMEMODE_SPECTATOR;
        };
        return (mask & bit) != 0;
    }

    public static boolean predPlayerInput(Entity exec, int reqMask, int expMask) {
        if (!(exec instanceof ServerPlayer sp)) return false;
        if (reqMask == 0) return true;
        //? if >=1.21.2 {
        net.minecraft.world.entity.player.Input in = sp.getLastClientInput();
        if ((reqMask & PredicateSpecs.INPUT_FORWARD) != 0
                && in.forward() != ((expMask & PredicateSpecs.INPUT_FORWARD) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_BACKWARD) != 0
                && in.backward() != ((expMask & PredicateSpecs.INPUT_BACKWARD) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_LEFT) != 0
                && in.left() != ((expMask & PredicateSpecs.INPUT_LEFT) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_RIGHT) != 0
                && in.right() != ((expMask & PredicateSpecs.INPUT_RIGHT) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_JUMP) != 0
                && in.jump() != ((expMask & PredicateSpecs.INPUT_JUMP) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_SNEAK) != 0
                && in.shift() != ((expMask & PredicateSpecs.INPUT_SNEAK) != 0)) return false;
        if ((reqMask & PredicateSpecs.INPUT_SPRINT) != 0
                && in.sprint() != ((expMask & PredicateSpecs.INPUT_SPRINT) != 0)) return false;
        return true;
        //? } else {
        //return true;
        //? }
    }

    //? if >=1.20.5 {
    private static Optional<List<Holder<MobEffect>>> buildResolvedEffectList(List<String> list) {
        List<Holder<MobEffect>> out = new ArrayList<>(list.size());
        for (String s : list) {
            var id = McIds.tryParse(s);
            //? if >=1.21.2 {
            Optional<Holder.Reference<MobEffect>> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.get(id);
            //? } else {
            //Optional<Holder.Reference<MobEffect>> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getHolder(id);
            //? }
            if (opt.isEmpty()) return Optional.empty();
            out.add(opt.get());
        }
        return Optional.of(List.copyOf(out));
    }

    @SuppressWarnings("unchecked")
    public static boolean predEntityEffects(Entity exec, Object effectIdsObj) {
        if (!(exec instanceof LivingEntity le)) return false;
        Optional<List<Holder<MobEffect>>> optHolders;
        if (effectIdsObj instanceof Optional<?> linked) {
            optHolders = (Optional<List<Holder<MobEffect>>>) linked;
        } else if (effectIdsObj instanceof PredicateSpecs.EffectListSpec spec) {
            optHolders = buildResolvedEffectList(spec.effectIds());
        } else {
            optHolders = buildResolvedEffectList((List<String>) effectIdsObj);
        }
        if (optHolders == null || optHolders.isEmpty()) return false;
        List<Holder<MobEffect>> holders = optHolders.get();
        for (int i = 0; i < holders.size(); i++) {
            if (!le.hasEffect(holders.get(i))) return false;
        }
        return true;
    }
    //? } else {
    //private static Optional<List<MobEffect>> buildResolvedEffectList(List<String> list) {
    //    List<MobEffect> out = new ArrayList<>(list.size());
    //    for (String s : list) {
    //        var id = McIds.tryParse(s);
    //        Optional<MobEffect> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getOptional(id);
    //        if (opt.isEmpty()) return Optional.empty();
    //        out.add(opt.get());
    //    }
    //    return Optional.of(List.copyOf(out));
    //}
    //
    //@SuppressWarnings("unchecked")
    //public static boolean predEntityEffects(Entity exec, Object effectIdsObj) {
    //    if (!(exec instanceof LivingEntity le)) return false;
    //    Optional<List<MobEffect>> optEffects;
    //    if (effectIdsObj instanceof Optional<?> linked) {
    //        optEffects = (Optional<List<MobEffect>>) linked;
    //    } else if (effectIdsObj instanceof PredicateSpecs.EffectListSpec spec) {
    //        optEffects = buildResolvedEffectList(spec.effectIds());
    //    } else {
    //        optEffects = buildResolvedEffectList((List<String>) effectIdsObj);
    //    }
    //    if (optEffects == null || optEffects.isEmpty()) return false;
    //    List<MobEffect> effects = optEffects.get();
    //    for (int i = 0; i < effects.size(); i++) {
    //        if (!le.hasEffect(effects.get(i))) return false;
    //    }
    //    return true;
    //}
    //? }

    // === STAGE 3C: BUCKET-A ENTITY PREDICATE QUERIES ===

    public static boolean predEntityTeam(Entity exec, String expectedTeam) {
        if (exec == null || expectedTeam == null) return false;
        Team team = exec.getTeam();
        return team != null && expectedTeam.equals(team.getName());
    }

    public static boolean predSteppingOnReady(Entity exec) {
        if (exec == null) return false;
        //? if >=1.21.5 {
        return exec.onGround();
        //? } else {
        //return true;
        //? }
    }

    public static double predEntityOnPosX(Entity exec) {
        return exec == null ? 0.0 : exec.getOnPos().getX() + 0.5;
    }

    public static double predEntityOnPosY(Entity exec) {
        return exec == null ? 0.0 : exec.getOnPos().getY() + 0.5;
    }

    public static double predEntityOnPosZ(Entity exec) {
        return exec == null ? 0.0 : exec.getOnPos().getZ() + 0.5;
    }

    public static boolean predEntityPeriodicTick(Entity exec, int period) {
        return exec != null && period > 0 && (exec.tickCount % period == 0);
    }

    public static boolean predEntityHasVehicle(Entity exec) {
        return exec != null && exec.getVehicle() != null;
    }

    public static boolean predEntityHasPassenger(Entity exec) {
        return exec != null && !exec.getPassengers().isEmpty();
    }

    public static boolean predEntityHasTarget(Entity exec) {
        return exec instanceof Mob mob && mob.getTarget() != null;
    }

    // =========================================================================
    // 5. ADR-8 PRE-DECODED RESIDUAL, NAMED, AND INLINE PREDICATE FALLBACKS
    // =========================================================================

    /**
     * ADR-8 compile-time decoded residual {@link LootItemCondition} evaluation hook (zero re-parsing!).
     * When {@code state.lootContext} carries a live {@link LootContext} (e.g. from
     * {@link McfJitPredicateFastPathProvider} mixed partial-native evaluation), delegates directly
     * to {@code cond.test(lc)} so custom seeded RNG and all loot parameters are preserved bit-for-bit.
     */
    //? if >=1.21.5 {
    private record FastEquipSlot(
            EquipmentSlot slot,
            @Nullable HolderSet<Item> items,
            MinMaxBounds.Ints count,
            @Nullable CompoundTag expectedCustomData,
            @Nullable ItemPredicate fallbackPred
    ) {}

    static final class FastEquipmentCheck {
        final FastEquipSlot[] slots;

        FastEquipmentCheck(FastEquipSlot[] slots) {
            this.slots = slots;
        }

        boolean test(@Nullable Entity exec) {
            if (!(exec instanceof LivingEntity living)) {
                return false;
            }
            for (int i = 0; i < slots.length; i++) {
                FastEquipSlot s = slots[i];
                ItemStack stack = living.getItemBySlot(s.slot);
                if (s.fallbackPred != null) {
                    if (!s.fallbackPred.test(stack)) return false;
                    continue;
                }
                if (s.items != null && !s.items.contains(stack.getItemHolder())) return false;
                if (!s.count.matches(stack.getCount())) return false;
                if (s.expectedCustomData != null) {
                    CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
                    CompoundTag actual = EntityNbtFilterBridge.readCustomDataReadOnly(cd);
                    if (actual == null || !NbtUtils.compareNbt(s.expectedCustomData, actual, true)) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    @Nullable
    private static FastEquipSlot buildFastEquipSlot(EquipmentSlot slot, ItemPredicate pred) {
        DataComponentMatchers matchers = pred.components();
        if (matchers.exact().isEmpty()) {
            Map<DataComponentPredicate.Type<?>, DataComponentPredicate> partial = matchers.partial();
            if (partial.isEmpty()) {
                return new FastEquipSlot(slot, pred.items().orElse(null), pred.count(), null, null);
            }
            if (partial.size() == 1) {
                DataComponentPredicate p = partial.get(DataComponentPredicates.CUSTOM_DATA);
                if (p instanceof CustomDataPredicate cdp) {
                    CompoundTag expected = cdp.value().tag();
                    if (!expected.isEmpty()) {
                        return new FastEquipSlot(slot, pred.items().orElse(null), pred.count(), expected, null);
                    }
                }
            }
        }
        return new FastEquipSlot(slot, null, pred.count(), null, pred);
    }

    @Nullable
    private static FastEquipmentCheck tryCompileFastEquipment(LootItemCondition cond) {
        if (!(cond instanceof LootItemEntityPropertyCondition epc)
                || epc.entityTarget() != LootContext.EntityTarget.THIS) {
            return null;
        }
        EntityPredicate ep = epc.predicate().orElse(null);
        if (ep == null || ep.equipment().isEmpty()) {
            return null;
        }
        if (ep.entityType().isPresent() || ep.distanceToPlayer().isPresent() || ep.movement().isPresent()
                || ep.effects().isPresent() || ep.nbt().isPresent() || ep.flags().isPresent()
                || ep.subPredicate().isPresent() || ep.periodicTick().isPresent()
                || ep.vehicle().isPresent() || ep.passenger().isPresent() || ep.targetedEntity().isPresent()
                || ep.team().isPresent() || ep.slots().isPresent() || !ep.components().isEmpty()) {
            return null;
        }
        var loc = ep.location();
        if (loc.located().isPresent() || loc.steppingOn().isPresent()
                || loc.affectsMovement().isPresent()) {
            return null;
        }
        EntityEquipmentPredicate eq = ep.equipment().get();
        List<FastEquipSlot> list = new ArrayList<>(4);
        eq.head().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.HEAD, p)));
        eq.chest().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.CHEST, p)));
        eq.legs().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.LEGS, p)));
        eq.feet().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.FEET, p)));
        eq.body().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.BODY, p)));
        eq.mainhand().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.MAINHAND, p)));
        eq.offhand().ifPresent(p -> list.add(buildFastEquipSlot(EquipmentSlot.OFFHAND, p)));
        return list.isEmpty() ? null : new FastEquipmentCheck(list.toArray(new FastEquipSlot[0]));
    }
    //? }

    public static boolean evalDecodedPredicate(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object compiledCondition
    ) {
        if (!(compiledCondition instanceof LootItemCondition cond)) {
            return false;
        }
        //? if >=1.21.5 {
        if (cond instanceof LootItemEntityPropertyCondition) {
            ServerRuntimeCaches caches = ServerRuntimeCaches.forStateOrNull(state, level);
            if (caches != null) {
                Optional<FastEquipmentCheck> opt = caches.predFastEquip.get(cond);
                if (opt == null) {
                    opt = Optional.ofNullable(tryCompileFastEquipment(cond));
                    caches.predFastEquip.put(cond, opt);
                }
                if (opt.isPresent()) {
                    return opt.get().test(exec);
                }
            }
        }
        //? }
        if (state != null && state.lootContext instanceof LootContext lc) {
            return cond.test(lc);
        }
        return evalLootCondition(state, level, exec, x, y, z, cond, !isNonRecursiveLeaf(cond));
    }

    public static boolean evalPredicateById(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predIdObj
    ) {
        ResourceId predId;
        LinkedNamedPredicateSlot linkedSlot = null;
        if (predIdObj instanceof LinkedNamedPredicateSlot ls) {
            linkedSlot = ls;
            predId = ls.predId;
        } else if (predIdObj instanceof PredicateCacheSlot slot) {
            predId = slot.resourceId();
        } else if (predIdObj instanceof ResourceId rid) {
            predId = rid;
        } else {
            return false;
        }
        if (predId == null) return false;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forStateOrNull(state, level);
        //? if >=1.20.5 {
        Optional<Holder.Reference<LootItemCondition>> opt;
        if (caches != null) {
            if (linkedSlot != null) {
                long epoch = caches.reloadEpoch.get();
                if (linkedSlot.cachedOwner == caches && linkedSlot.cachedEpoch == epoch && linkedSlot.cachedOpt != null) {
                    opt = linkedSlot.cachedOpt;
                } else {
                    opt = lookupNamedPredicate(level, predId);
                    linkedSlot.cachedOwner = caches;
                    linkedSlot.cachedEpoch = epoch;
                    linkedSlot.cachedOpt = opt;
                }
            } else {
                opt = caches.namedPredicates.get(predId);
                if (opt == null) {
                    opt = caches.namedPredicates.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
                }
            }
        } else {
            opt = lookupNamedPredicate(level, predId);
        }
        if (opt == null || opt.isEmpty()) return false;
        LootItemCondition cond = opt.get().value();
        //? } else {
        //Optional<LootItemCondition> opt;
        //if (caches != null) {
        //    if (linkedSlot != null) {
        //        long epoch = caches.reloadEpoch.get();
        //        if (linkedSlot.cachedOwner == caches && linkedSlot.cachedEpoch == epoch && linkedSlot.cachedOpt != null) {
        //            opt = linkedSlot.cachedOpt;
        //        } else {
        //            opt = Optional.ofNullable(lookupNamedPredicateValue(level, predId));
        //            linkedSlot.cachedOwner = caches;
        //            linkedSlot.cachedEpoch = epoch;
        //            linkedSlot.cachedOpt = opt;
        //        }
        //    } else {
        //        opt = caches.namedPredicates.get(predId);
        //        if (opt == null) {
        //            opt = caches.namedPredicates.computeIfAbsent(predId, id -> Optional.ofNullable(lookupNamedPredicateValue(level, id)));
        //        }
        //    }
        //} else {
        //    opt = Optional.ofNullable(lookupNamedPredicateValue(level, predId));
        //}
        //if (opt == null || opt.isEmpty()) return false;
        //LootItemCondition cond = opt.get();
        //? }
        boolean trackVisited = !isNonRecursiveLeaf(cond);
        if (state != null && state.lootContext instanceof LootContext lc) {
            if (!trackVisited) {
                return cond.test(lc);
            }
            LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(cond);
            if (lc.pushVisitedElement(entry)) {
                try {
                    return cond.test(lc);
                } finally {
                    lc.popVisitedElement(entry);
                }
            }
            return false;
        }
        return evalLootCondition(state, level, exec, x, y, z, cond, trackVisited);
    }

    public static boolean evalPredicateInline(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predRefOrStr
    ) {
        String leafJson;
        if (predRefOrStr instanceof LinkedInlinePredicateSlot ls) {
            if (ls.leafJson == null || ls.leafJson.isEmpty()) return false;
            ServerRuntimeCaches caches = ServerRuntimeCaches.forStateOrNull(state, level);
            Optional<LootItemCondition> opt;
            if (caches != null) {
                long epoch = caches.reloadEpoch.get();
                if (ls.cachedOwner == caches && ls.cachedEpoch == epoch && ls.cachedOpt != null) {
                    opt = ls.cachedOpt;
                } else {
                    opt = parseInlineCondition(level, ls.leafJson);
                    ls.cachedOwner = caches;
                    ls.cachedEpoch = epoch;
                    ls.cachedOpt = opt;
                }
            } else {
                opt = parseInlineCondition(level, ls.leafJson);
            }
            if (opt == null || opt.isEmpty()) return false;
            LootItemCondition cond = opt.get();
            if (state != null && state.lootContext instanceof LootContext lc) {
                return cond.test(lc);
            }
            return evalLootCondition(state, level, exec, x, y, z, cond, !isNonRecursiveLeaf(cond));
        } else if (predRefOrStr instanceof PredicateCacheSlot slot) {
            leafJson = slot.predicateKey();
        } else if (predRefOrStr instanceof String s) {
            leafJson = s;
        } else if (predRefOrStr instanceof LootItemCondition cond) {
            return evalDecodedPredicate(state, level, exec, x, y, z, cond);
        } else {
            return false;
        }
        return evalPredicateInline(state, level, exec, x, y, z, leafJson);
    }

    public static boolean evalPredicateInline(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            String leafJson
    ) {
        if (leafJson == null || leafJson.isEmpty()) return false;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
        Optional<LootItemCondition> opt = caches.predInlineConds.get(leafJson);
        if (opt == null) {
            opt = caches.predInlineConds.computeIfAbsent(leafJson, raw -> parseInlineCondition(level, raw));
        }
        if (opt == null || opt.isEmpty()) return false;
        LootItemCondition cond = opt.get();
        if (state != null && state.lootContext instanceof LootContext lc) {
            return cond.test(lc);
        }
        return evalLootCondition(state, level, exec, x, y, z, cond, !isNonRecursiveLeaf(cond));
    }

    /**
     * Returns {@code true} for standard Vanilla leaf {@link LootItemCondition} types and bounded-depth
     * acyclic {@link AllOfCondition}/{@link AnyOfCondition}/{@link InvertedLootItemCondition} trees
     * built solely from those leaves. Skipping {@code LootContext.pushVisitedElement} for these avoids
     * {@code VisitedEntry} allocations and recursive {@code EntityPredicate.hashCode()} trees on every tick
     * while preserving 100% exact Vanilla cycle detection for {@code ConditionReference} / modded conditions.
     */
    static boolean isNonRecursiveLeaf(LootItemCondition cond) {
        return isNonRecursiveCondition(cond, 0);
    }

    private static boolean isNonRecursiveCondition(LootItemCondition cond, int depth) {
        if (cond == null || depth > 16) return false;
        if (cond instanceof LootItemEntityPropertyCondition
                || cond instanceof LocationCheck
                || cond instanceof WeatherCheck
                || cond instanceof TimeCheck
                || cond instanceof LootItemRandomChanceCondition
                || cond instanceof EntityHasScoreCondition
                || cond instanceof DamageSourceCondition
                || cond instanceof MatchTool
                || cond instanceof LootItemKilledByPlayerCondition
                //? if >=1.20.5 {
                || cond instanceof EnchantmentActiveCheck
                //? }
                || cond instanceof LootItemBlockStatePropertyCondition
                || cond instanceof ValueCheckCondition) {
            return true;
        }
        if (cond instanceof InvertedLootItemCondition inv) {
            return isNonRecursiveCondition(inv.term(), depth + 1);
        }
        if (cond instanceof AllOfCondition || cond instanceof AnyOfCondition) {
            List<LootItemCondition> terms = ReusableCommandLootContext.getCompositeTerms((CompositeLootItemCondition) cond);
            if (terms == null) return false;
            for (int i = 0, n = terms.size(); i < n; i++) {
                if (!isNonRecursiveCondition(terms.get(i), depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    static boolean evalLootCondition(
            @Nullable JitExecState state,
            ServerLevel level, Entity exec, double x, double y, double z,
            LootItemCondition cond, boolean trackVisited
    ) {
        if (level == null || cond == null) return false;
        if (state != null) {
            return ReusableCommandLootContext.forState(state)
                    .eval(level, exec, x, y, z, cond, trackVisited);
        }
        return ReusableCommandLootContext.evalFresh(level, exec, x, y, z, cond, trackVisited);
    }

    private static Optional<LootItemCondition> parseInlineCondition(ServerLevel level, String raw) {
        try {
            DynamicOps<JsonElement> ops = (level != null && level.registryAccess() != null)
                    ? RegistryOps.create(JsonOps.INSTANCE, level.registryAccess())
                    : JsonOps.INSTANCE;
            JsonElement elem = JsonParser.parseString(raw);
            return conditionCodec().parse(ops, elem).result();
        } catch (RuntimeException ex) {
            try {
                Object tree = JsonSnbtCodec.parseJsonOrSnbt(raw);
                String json = JsonSnbtCodec.toJsonString(tree);
                DynamicOps<JsonElement> ops = (level != null && level.registryAccess() != null)
                        ? RegistryOps.create(JsonOps.INSTANCE, level.registryAccess())
                        : JsonOps.INSTANCE;
                JsonElement elem = JsonParser.parseString(json);
                return conditionCodec().parse(ops, elem).result();
            } catch (RuntimeException ignored) {
                return Optional.empty();
            }
        }
    }
}
