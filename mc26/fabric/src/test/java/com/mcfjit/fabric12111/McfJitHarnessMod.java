package com.mcfjit.fabric12111;

import net.fabricmc.api.ModInitializer;

/**
 * Dev/harness-only Fabric initializer (never packaged into production {@code mcf-jit-fabric} JARs).
 * Installs optional conformance, replay, and benchmark server harnesses when requested via JVM flags.
 */
public final class McfJitHarnessMod implements ModInitializer {

    @Override
    public void onInitialize() {
        ConformanceServerHarness.installIfRequested();
        DatapackVerifyAndReplayHarness.installIfRequested();
        BenchmarkServerHarness.installIfRequested();
    }
}
