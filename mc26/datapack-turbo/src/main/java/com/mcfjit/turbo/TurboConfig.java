package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboServerContext;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Facade over per-server {@link TurboConfigState} (ADR-7).
 * <p>
 * Holds ZERO mutable global toggle state of its own: all feature flags live on the
 * {@link TurboServerContext} bound to each {@link MinecraftServer}. Runtime callers with a
 * {@link MinecraftServer} reference MUST use the server-scoped overloads
 * ({@link #isEnabled(MinecraftServer)}, {@link #isEntityIndexEnabled(MinecraftServer)},
 * {@link #isAdvancementIndexEnabled(MinecraftServer)}, {@link #isAdvancementsEnabled(MinecraftServer)},
 * {@link #isNbtFilterEnabled(MinecraftServer)}, {@link #isPredicateFastPathEnabled(MinecraftServer)})
 * so toggling features on one server never leaks across coexisting servers.
 */
public final class TurboConfig {

    private static final Map<MinecraftServer, TurboServerContext> UNMIXED_SERVER_CONTEXTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private TurboConfig() {
    }

    static TurboServerContext unmixedContextFor(MinecraftServer server) {
        synchronized (UNMIXED_SERVER_CONTEXTS) {
            return UNMIXED_SERVER_CONTEXTS.computeIfAbsent(server, k -> new TurboServerContext());
        }
    }

    public static TurboConfigState activeState() {
        return TurboServerContext.active().config();
    }

    public static TurboConfigState stateOf(@Nullable MinecraftServer server) {
        return TurboServerContext.configOf(TurboServerAccess.get(server));
    }

    public static boolean isEnabled() {
        return activeState().isEnabled();
    }

    public static boolean isEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isEnabled();
    }

    public static void setEnabled(boolean enabled) {
        activeState().setEnabled(enabled);
    }

    public static boolean isEntityIndexEnabled() {
        return activeState().isEntityIndexEnabled();
    }

    public static boolean isEntityIndexEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isEntityIndexEnabled();
    }

    public static void setEntityIndexEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setEntityIndexEnabled(enabled);
    }

    public static boolean isAdvancementIndexEnabled() {
        return activeState().isAdvancementIndexEnabled();
    }

    public static boolean isAdvancementIndexEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isAdvancementIndexEnabled();
    }

    public static boolean isAdvancementsEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isAdvancementIndexEnabled();
    }

    public static void setAdvancementIndexEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setAdvancementIndexEnabled(enabled);
    }

    public static boolean isNbtFilterEnabled() {
        return activeState().isNbtFilterEnabled();
    }

    public static boolean isNbtFilterEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isNbtFilterEnabled();
    }

    public static void setNbtFilterEnabled(boolean enabled) {
        TurboConfigState cfg = activeState();
        if (enabled && !cfg.isEnabled()) {
            cfg.setEnabled(true);
        }
        cfg.setNbtFilterEnabled(enabled);
    }

    public static boolean isPredicateFastPathEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isAdvancementIndexEnabled();
    }

    public static boolean isAllEnabled() {
        return activeState().isAllEnabled();
    }

    public static boolean isAllEnabled(@Nullable MinecraftServer server) {
        return stateOf(server).isAllEnabled();
    }

    public static void setAllEnabled(boolean enabled) {
        activeState().setAllEnabled(enabled);
    }
}
