package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Stage B {@link PredicateFastPathSpi} provider registered by {@code :fabric-1.21.11} into
 * standalone {@code :datapack-turbo-1.21.11} (keeping {@code :datapack-turbo-1.21.11} strictly ZERO-JIT!).
 * <p>
 * Lazily promotes hot {@link LootItemCondition} instances after {@link #DEFAULT_HOT_THRESHOLD} calls
 * (zero {@code /reload} overhead for cold predicates):
 * <ol>
 *   <li>Encodes {@code condition} once via {@link LootItemCondition#DIRECT_CODEC}</li>
 *   <li>Lowers via pure-Java {@link PredicateLowerer} ({@link PredicateLowerer.ContextMode#LOOT_CONTEXT})</li>
 *   <li>Strictly conservative gate: promotes ONLY if {@code fullyNative() && !usesRng && !usesNonThisEntity};
 *       otherwise marks {@code UNSUPPORTED} and falls back cleanly to Vanilla {@code cond.test(ctx)} with zero overhead</li>
 *   <li>Compiles via {@link PredicateBytecodeCompiler} into an unloadable Java 21 hidden-class static predicate</li>
 *   <li>Clears all compiled entries and releases hidden classes cleanly on every {@code /reload} and server shutdown</li>
 * </ol>
 */
public final class McfJitPredicateFastPathProvider implements PredicateFastPathSpi.CompiledEvaluator {

    public static final int DEFAULT_HOT_THRESHOLD = 16;
    private static final int MAX_CACHE_ENTRIES = 4096;

    public static final McfJitPredicateFastPathProvider INSTANCE = new McfJitPredicateFastPathProvider();

    private static final ThreadLocal<JitExecState> TL_STATE = ThreadLocal.withInitial(JitExecState::new);

    private enum SlotState {
        COLD,
        COMPILED,
        UNSUPPORTED
    }

    /** Identity-equality key so conditions without structural equals/hashCode (e.g. IntRange) cache safely in O(1). */
    private static final class IdentityKey {
        final LootItemCondition ref;
        final int hash;

        IdentityKey(LootItemCondition ref) {
            this.ref = ref;
            this.hash = System.identityHashCode(ref);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof IdentityKey other) && this.ref == other.ref;
        }
    }

    private static final class ConditionSlot {
        volatile SlotState state = SlotState.COLD;
        final AtomicInteger hits = new AtomicInteger(0);
        volatile HiddenClassLoader.LoadedClass loadedClass;
        volatile boolean usesOrigin;
        volatile boolean usesThisEntity;
    }

    private final PredicateBytecodeCompiler compiler;
    private final ConcurrentHashMap<IdentityKey, ConditionSlot> cache = new ConcurrentHashMap<>();

    private volatile boolean enabled = true;
    private volatile int hotThreshold = DEFAULT_HOT_THRESHOLD;

    private final AtomicLong compiledCount = new AtomicLong(0);
    private final AtomicLong unsupportedCount = new AtomicLong(0);
    private final AtomicLong fastPathHits = new AtomicLong(0);
    private final AtomicLong reloadClearCount = new AtomicLong(0);

    public McfJitPredicateFastPathProvider() {
        this(new PredicateBytecodeCompiler(ServerJitManager.ABI));
    }

    public McfJitPredicateFastPathProvider(PredicateBytecodeCompiler compiler) {
        this.compiler = compiler;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int hotThreshold() { return hotThreshold; }
    public void setHotThreshold(int threshold) { this.hotThreshold = Math.max(1, threshold); }
    public long compiledCount() { return compiledCount.get(); }
    public long unsupportedCount() { return unsupportedCount.get(); }
    public long fastPathHits() { return fastPathHits.get(); }
    public long reloadClearCount() { return reloadClearCount.get(); }
    public int cacheSize() { return cache.size(); }

    /** Clears all cached compiled hidden classes and unsupported markers (called on {@code /reload} &amp; stop). */
    public void clearCaches() {
        cache.clear();
        TL_STATE.remove();
        reloadClearCount.incrementAndGet();
    }

    @Override
    @Nullable
    public Boolean tryEvaluate(LootItemCondition condition, LootContext context) {
        if (!enabled || condition == null || context == null) {
            return null;
        }
        ServerJitManager activeMgr = ServerJitManager.active();
        if (activeMgr != null && !activeMgr.isEnabled()) {
            return null;
        }
        IdentityKey key = new IdentityKey(condition);
        ConditionSlot slot = cache.get(key);
        if (slot == null) {
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                return null;
            }
            slot = cache.computeIfAbsent(key, k -> new ConditionSlot());
        }

        SlotState st = slot.state;
        if (st == SlotState.UNSUPPORTED) {
            return null;
        }
        if (st == SlotState.COMPILED) {
            return invokeCompiled(slot, context);
        }

        int count = slot.hits.incrementAndGet();
        if (count < hotThreshold) {
            return null;
        }
        if (count == hotThreshold) {
            promoteCondition(condition, context, slot);
            if (slot.state == SlotState.COMPILED) {
                return invokeCompiled(slot, context);
            }
        }
        return null;
    }

    @Nullable
    private Boolean invokeCompiled(ConditionSlot slot, LootContext context) {
        HiddenClassLoader.LoadedClass loaded = slot.loadedClass;
        if (loaded == null) return null;

        // Strictly conservative: if predicate reads ORIGIN and LootContext lacks ORIGIN, fall back to Vanilla!
        double ox = 0.0, oy = 0.0, oz = 0.0;
        if (slot.usesOrigin) {
            //? if >=1.21.2 {
            Vec3 origin = context.getOptionalParameter(LootContextParams.ORIGIN);
            //? } else {
            //Vec3 origin = context.getParamOrNull(LootContextParams.ORIGIN);
            //? }
            if (origin == null) {
                return null;
            }
            ox = origin.x;
            oy = origin.y;
            oz = origin.z;
        }
        //? if >=1.21.2 {
        Entity thisEntity = slot.usesThisEntity ? context.getOptionalParameter(LootContextParams.THIS_ENTITY) : null;
        //? } else {
        //Entity thisEntity = slot.usesThisEntity ? context.getParamOrNull(LootContextParams.THIS_ENTITY) : null;
        //? }
        ServerLevel level = context.getLevel();
        if (level == null) {
            return null;
        }
        String dim = level.dimension().identifier().toString();
        JitExecState execState = TL_STATE.get();
        try {
            MethodHandle mh = loaded.entryHandle();
            boolean result = (boolean) mh.invoke(execState, level, thisEntity, ox, oy, oz, dim);
            fastPathHits.incrementAndGet();
            return result ? Boolean.TRUE : Boolean.FALSE;
        } catch (Throwable t) {
            slot.state = SlotState.UNSUPPORTED;
            slot.loadedClass = null;
            unsupportedCount.incrementAndGet();
            return null;
        } finally {
            execState.invalidateBlockCache();
        }
    }

    private void promoteCondition(LootItemCondition condition, LootContext context, ConditionSlot slot) {
        try {
            ServerLevel level = context.getLevel();
            DynamicOps<JsonElement> ops = (level != null && level.registryAccess() != null)
                    ? RegistryOps.create(JsonOps.INSTANCE, level.registryAccess())
                    : JsonOps.INSTANCE;

            String encodedJson = encodeConditionToJson(condition, ops);
            if (encodedJson == null) {
                markUnsupported(slot);
                return;
            }

            HolderGetter.Provider resolverProvider = context.getResolver();
            ServerJitManager mgr = ServerJitManager.active();
            Function<String, String> refResolver = idStr -> resolveRefJson(idStr, mgr, resolverProvider, ops);
            Map<String, ObjectiveKind> objKinds = (mgr != null) ? mgr.snapshotObjectiveKindsPublic() : Map.of();

            PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(
                    encodedJson, refResolver, objKinds, PredicateLowerer.ContextMode.LOOT_CONTEXT);

            // Strictly conservative gate:
            // - Zero fallback leaves (must be 100% natively lowered)
            // - Zero non-"this" entity references
            // - Zero RNG (LootTables may use a custom seeded LootContext.getRandom())
            if (!lr.fullyNative() || lr.usesNonThisEntity() || lr.usesRng()) {
                markUnsupported(slot);
                return;
            }

            HiddenClassLoader.LoadedClass loaded = compiler.compileAndLoad("spi_" + condition.getClass().getSimpleName(), lr.expr());
            slot.usesOrigin = lr.usesOrigin();
            slot.usesThisEntity = lr.usesThisEntity();
            slot.loadedClass = loaded;
            slot.state = SlotState.COMPILED;
            compiledCount.incrementAndGet();
        } catch (Throwable t) {
            markUnsupported(slot);
        }
    }

    private void markUnsupported(ConditionSlot slot) {
        slot.loadedClass = null;
        slot.state = SlotState.UNSUPPORTED;
        unsupportedCount.incrementAndGet();
    }

    /**
     * Encodes a MC 1.21.11 {@link LootItemCondition} into JSON using {@link LootItemCondition#DIRECT_CODEC}.
     * Package-private for direct unit testing.
     */
    @Nullable
    static String encodeConditionToJson(LootItemCondition condition, DynamicOps<JsonElement> ops) {
        try {
            DataResult<JsonElement> res = LootItemCondition.DIRECT_CODEC.encodeStart(ops, condition);
            return res.result().map(JsonElement::toString).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @Nullable
    private static String resolveRefJson(
            String idStr,
            @Nullable ServerJitManager mgr,
            @Nullable HolderGetter.Provider resolverProvider,
            DynamicOps<JsonElement> ops
    ) {
        if (mgr != null) {
            String cached = mgr.resolvePredicateJson(idStr);
            if (cached != null) return cached;
        }
        if (resolverProvider == null) return null;
        try {
            ResourceId rid = ResourceId.parse(idStr);
            Identifier mcId = Identifier.tryBuild(rid.namespace(), rid.path());
            if (mcId == null) return null;
            ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
            //? if >=1.21.2 {
            Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(key);
            //? } else {
            //Optional<Holder.Reference<LootItemCondition>> opt = resolverProvider.get(Registries.PREDICATE, key);
            //? }
            if (opt.isEmpty()) return null;
            return encodeConditionToJson(opt.get().value(), ops);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
