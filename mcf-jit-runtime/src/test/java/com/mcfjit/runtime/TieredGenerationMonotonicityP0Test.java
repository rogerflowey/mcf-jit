package com.mcfjit.runtime;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for P0-13: verifies {@link TieredCallSiteRuntime#reload} and
 * {@link TieredCallSiteRuntime#invalidateAssumption} allocate generation IDs strictly inside
 * {@code synchronized (installLock)} so {@link TieredCallSiteRuntime#reloadGeneration()} is strictly
 * monotonic under concurrent reloads/invalidations and never leaks stale queued compile tasks.
 */
class TieredGenerationMonotonicityP0Test {

    @Test
    void p0_13_concurrentReloadAndInvalidateAssumptionMaintainStrictlyMonotonicGenerationIds() throws Exception {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("test:gen_mono", "scoreboard players set #x s 1\n")
                .build();
        LazyFunctionProvider provider = LazyFunctionProvider.fromStaticPack(pack);
        Tier0FallbackInvoker<MockWorld, MockEntity> fallback =
                (id, isMacro, state, level, exec, x, y, z, yaw, pitch, flags, args) -> {
                    state.lastSuccess = true;
                    state.lastResult = 1;
                };
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .build();

        List<Long> observedInvalidations = new CopyOnWriteArrayList<>();
        AtomicBoolean regressed = new AtomicBoolean(false);
        AtomicLong maxObserved = new AtomicLong(0L);

        CompilationListener listener = new CompilationListener() {
            @Override
            public void onReload(long oldGenId, long newGenId) {
                if (newGenId <= oldGenId) {
                    regressed.set(true);
                }
                observedInvalidations.add(newGenId);
            }

            @Override
            public void onAssumptionInvalidated(long oldGenId, long newGenId, String reason) {
                if (newGenId <= oldGenId) {
                    regressed.set(true);
                }
                observedInvalidations.add(newGenId);
            }
        };

        try (TieredCallSiteRuntime<MockWorld, MockEntity> runtime = new TieredCallSiteRuntime<>(
                cfg, provider, fallback, listener)) {

            int threads = 4;
            int iterationsPerThread = 75;
            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean done = new AtomicBoolean(false);

            // Reader thread continuously observes runtime.reloadGeneration() and asserts it NEVER regresses!
            Future<?> reader = pool.submit(() -> {
                long prev = runtime.reloadGeneration();
                while (!done.get()) {
                    long cur = runtime.reloadGeneration();
                    if (cur < prev) {
                        regressed.set(true);
                    }
                    prev = cur;
                    maxObserved.accumulateAndGet(cur, Math::max);
                }
            });

            List<Future<?>> writers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                writers.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < iterationsPerThread; i++) {
                        if ((i + tid) % 2 == 0) {
                            runtime.reload(provider, fallback);
                        } else {
                            runtime.invalidateAssumption("stress_" + tid + "_" + i);
                        }
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : writers) {
                f.get(15, TimeUnit.SECONDS);
            }
            done.set(true);
            reader.get(5, TimeUnit.SECONDS);
            pool.shutdownNow();

            assertFalse(regressed.get(), "activeGeneration MUST NEVER regress under concurrent reload/invalidateAssumption!");
            long expectedFinalGen = 1L + (long) threads * iterationsPerThread;
            assertEquals(expectedFinalGen, runtime.reloadGeneration(),
                    "Every reload/invalidation must monotonically advance reloadGeneration without lost or out-of-order updates");
            assertEquals(threads * iterationsPerThread, observedInvalidations.size());
        }
    }
}
