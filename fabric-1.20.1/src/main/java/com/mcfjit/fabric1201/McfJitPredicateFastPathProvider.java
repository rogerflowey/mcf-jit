package com.mcfjit.fabric1201;

import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootDataResolver;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * {@link PredicateFastPathSpi.Provider} registered by {@code :fabric-1.20.1} into
 * standalone {@code :datapack-turbo-1.20.1} (keeping {@code :datapack-turbo-1.20.1} strictly ZERO-JIT!).
 * <p>
 * Lazily promotes hot named {@code minecraft:reference} loot predicates after
 * {@link #DEFAULT_HOT_THRESHOLD} evaluations into unloadable Java 17 hidden-class bytecode.
 */
public final class McfJitPredicateFastPathProvider implements PredicateFastPathSpi.Provider {

    public static final int DEFAULT_HOT_THRESHOLD = 16;
    private static final int MAX_CACHE_ENTRIES = 4096;

    public static final McfJitPredicateFastPathProvider INSTANCE = new McfJitPredicateFastPathProvider();

    private static final ThreadLocal<JitExecState> TL_STATE = ThreadLocal.withInitial(JitExecState::new);

    private enum SlotState {
        COLD,
        COMPILED,
        UNSUPPORTED
    }

    private static final class ConditionSlot {
        volatile SlotState state = SlotState.COLD;
        final AtomicInteger hits = new AtomicInteger(0);
        volatile HiddenClassLoader.LoadedClass loadedClass;
        volatile boolean usesOrigin;
        volatile boolean usesThisEntity;
    }

    private final PredicateBytecodeCompiler compiler;
    private final ConcurrentHashMap<ResourceLocation, ConditionSlot> cache = new ConcurrentHashMap<>();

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
    public long compiledCount() { return compiledCount.get(); }
    public long unsupportedCount() { return unsupportedCount.get(); }
    public long fastPathHits() { return fastPathHits.get(); }
    public long reloadClearCount() { return reloadClearCount.get(); }
    public int cacheSize() { return cache.size(); }

    public void clearCaches() {
        cache.clear();
        TL_STATE.remove();
        reloadClearCount.incrementAndGet();
    }

    @Override
    public void onServerReload(@Nullable MinecraftServer server) {
        clearCaches();
    }

    @Override
    @Nullable
    public Boolean tryEvalReference(ResourceLocation predId, LootContext context) {
        if (!enabled || predId == null || context == null) {
            return null;
        }
        ServerJitManager activeMgr = ServerJitManager.active();
        if (activeMgr != null && !activeMgr.isEnabled()) {
            return null;
        }
        ConditionSlot slot = cache.get(predId);
        if (slot == null) {
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                return null;
            }
            slot = cache.computeIfAbsent(predId, k -> new ConditionSlot());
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
            promoteReference(predId, context, slot);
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

        double ox = 0.0, oy = 0.0, oz = 0.0;
        if (slot.usesOrigin) {
            Vec3 origin = context.getParamOrNull(LootContextParams.ORIGIN);
            if (origin == null) {
                return null;
            }
            ox = origin.x;
            oy = origin.y;
            oz = origin.z;
        }
        Entity thisEntity = slot.usesThisEntity
                ? context.getParamOrNull(LootContextParams.THIS_ENTITY)
                : null;
        ServerLevel level = context.getLevel();
        if (level == null) {
            return null;
        }
        String dim = level.dimension().location().toString();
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

    private void promoteReference(ResourceLocation predId, LootContext context, ConditionSlot slot) {
        try {
            LootDataResolver resolver = context.getResolver();
            LootItemCondition condition = resolver != null
                    ? resolver.getElement(LootDataType.PREDICATE, predId)
                    : null;
            if (condition == null) {
                markUnsupported(slot);
                return;
            }
            String encodedJson = ServerJitManager.conditionGson().toJson(condition);
            if (encodedJson == null || encodedJson.isEmpty()) {
                markUnsupported(slot);
                return;
            }
            ServerJitManager mgr = ServerJitManager.active();
            Function<String, String> refResolver = idStr -> resolveRefJson(idStr, mgr, resolver);
            Map<String, ObjectiveKind> objKinds = (mgr != null) ? mgr.snapshotObjectiveKindsPublic() : Map.of();

            PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(
                    encodedJson, refResolver, objKinds, PredicateLowerer.ContextMode.LOOT_CONTEXT);

            if (!lr.fullyNative() || lr.usesNonThisEntity() || lr.usesRng()) {
                markUnsupported(slot);
                return;
            }

            HiddenClassLoader.LoadedClass loaded = compiler.compileAndLoad("spi_" + predId.getPath(), lr.expr());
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

    @Nullable
    private static String resolveRefJson(
            String idStr,
            @Nullable ServerJitManager mgr,
            @Nullable LootDataResolver resolver
    ) {
        if (mgr != null) {
            String cached = mgr.resolvePredicateJson(idStr);
            if (cached != null) return cached;
        }
        if (resolver == null) return null;
        try {
            ResourceId rid = ResourceId.parse(idStr);
            ResourceLocation mcId = ResourceLocation.tryBuild(rid.namespace(), rid.path());
            if (mcId == null) return null;
            LootItemCondition cond = resolver.getElement(LootDataType.PREDICATE, mcId);
            return cond == null ? null : ServerJitManager.conditionGson().toJson(cond);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
