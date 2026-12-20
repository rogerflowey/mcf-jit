package com.mcfjit.turbo;

import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.common.TurboStatsCollector;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Facade over per-server {@link TurboStatsCollector} (ADR-7).
 * <p>
 * Holds ZERO mutable static counters: runtime hooks pass a resolved {@link MinecraftServer}
 * so telemetry is recorded onto that server's own {@link TurboServerContext} without cross-server
 * leakage, falling back to {@link TurboServerContext#active()} only when no server is available.
 */
public final class TurboStats {

    private TurboStats() {
    }

    public static TurboStatsCollector activeCollector() {
        return TurboServerContext.active().stats();
    }

    public static TurboStatsCollector collectorFor(@Nullable MinecraftServer server) {
        return TurboServerContext.statsOf(TurboServerAccess.get(server));
    }

    public static void recordEntityLookup() {
        activeCollector().recordEntityLookup();
    }

    public static void recordEntityLookup(@Nullable MinecraftServer server) {
        collectorFor(server).recordEntityLookup();
    }

    public static void recordEntityIndexHit(int candidatesScanned) {
        activeCollector().recordEntityIndexHit(candidatesScanned);
    }

    public static void recordEntityIndexHit(@Nullable MinecraftServer server, int candidatesScanned) {
        collectorFor(server).recordEntityIndexHit(candidatesScanned);
    }

    public static void recordEntityEmptyShortCircuit() {
        activeCollector().recordEntityEmptyShortCircuit();
    }

    public static void recordEntityEmptyShortCircuit(@Nullable MinecraftServer server) {
        collectorFor(server).recordEntityEmptyShortCircuit();
    }

    public static void recordEntitySpatialFallback() {
        activeCollector().recordEntitySpatialFallback();
    }

    public static void recordEntitySpatialFallback(@Nullable MinecraftServer server) {
        collectorFor(server).recordEntitySpatialFallback();
    }

    public static void recordTriggerDispatch(String triggerName, int totalListeners, int candidateListeners) {
        activeCollector().recordTriggerDispatch(triggerName, totalListeners, candidateListeners);
    }

    public static void recordTriggerDispatch(
            @Nullable MinecraftServer server,
            String triggerName,
            int totalListeners,
            int candidateListeners
    ) {
        collectorFor(server).recordTriggerDispatch(triggerName, totalListeners, candidateListeners);
    }

    public static void recordTriggerDispatch(
            int triggerSlot,
            String triggerName,
            int totalListeners,
            int candidateListeners
    ) {
        activeCollector().recordTriggerDispatch(triggerSlot, triggerName, totalListeners, candidateListeners);
    }

    public static void recordTriggerDispatch(
            @Nullable MinecraftServer server,
            int triggerSlot,
            String triggerName,
            int totalListeners,
            int candidateListeners
    ) {
        collectorFor(server).recordTriggerDispatch(triggerSlot, triggerName, totalListeners, candidateListeners);
    }

    public static void recordParkedSkips(int count) {
        activeCollector().recordParkedSkips(count);
    }

    public static void recordParkedSkips(@Nullable MinecraftServer server, int count) {
        collectorFor(server).recordParkedSkips(count);
    }

    public static void recordGateSkips(int count) {
        activeCollector().recordGateSkips(count);
    }

    public static void recordGateSkips(@Nullable MinecraftServer server, int count) {
        collectorFor(server).recordGateSkips(count);
    }

    public static void recordEvalCacheHit() {
        activeCollector().recordEvalCacheHit();
    }

    public static void recordEvalCacheHit(@Nullable MinecraftServer server) {
        collectorFor(server).recordEvalCacheHit();
    }

    public static void recordNbtFilteredRead() {
        activeCollector().recordNbtFilteredRead();
    }

    public static void recordNbtFilteredRead(@Nullable MinecraftServer server) {
        collectorFor(server).recordNbtFilteredRead();
    }

    public static void recordNbtFilteredPredicate() {
        activeCollector().recordNbtFilteredPredicate();
    }

    public static void recordNbtFilteredPredicate(@Nullable MinecraftServer server) {
        collectorFor(server).recordNbtFilteredPredicate();
    }

    public static void recordNbtUnfilteredFallback() {
        activeCollector().recordNbtUnfilteredFallback();
    }

    public static void recordNbtUnfilteredFallback(@Nullable MinecraftServer server) {
        collectorFor(server).recordNbtUnfilteredFallback();
    }

    public static long entityLookups() { return activeCollector().entityLookups(); }
    public static long entityIndexHits() { return activeCollector().entityIndexHits(); }
    public static long entityEmptyShortCircuits() { return activeCollector().entityEmptyShortCircuits(); }
    public static long entitySpatialFallbacks() { return activeCollector().entitySpatialFallbacks(); }
    public static long entityCandidatesScanned() { return activeCollector().entityCandidatesScanned(); }

    public static long advTriggerCalls() { return activeCollector().advTriggerCalls(); }
    public static long advTotalListeners() { return activeCollector().advTotalListeners(); }
    public static long advCandidateListeners() { return activeCollector().advCandidateListeners(); }
    public static long advParkedSkips() { return activeCollector().advParkedSkips(); }
    public static long advGateSkips() { return activeCollector().advGateSkips(); }
    public static long advEvalCacheHits() { return activeCollector().advEvalCacheHits(); }

    public static long nbtFilteredReads() { return activeCollector().nbtFilteredReads(); }
    public static long nbtFilteredPredicates() { return activeCollector().nbtFilteredPredicates(); }
    public static long nbtUnfilteredFallbacks() { return activeCollector().nbtUnfilteredFallbacks(); }

    public static Map<String, long[]> perTriggerSnapshot() {
        return activeCollector().perTriggerSnapshot();
    }

    public static void resetNbt() {
        activeCollector().resetNbt();
    }

    public static void reset() {
        activeCollector().reset();
    }
}
