package com.mcfjit.frontend;

import com.mcfjit.frontend.TestBrigadierFixture.TestSource;
import com.mcfjit.frontend.TestBrigadierFixture.TestStrTag;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for P1-02 in {@link PolymorphicMacroCache}:
 * <ul>
 *   <li>Rejects trailing {@code '$'} structural values so {@code $say $(a)(b)} with {@code a="cost$"}
 *       cannot inject {@code $(b)} across {@code substitutePartial} boundaries.</li>
 *   <li>Rejects leading {@code '('} structural values preceded by {@code '$'} in template
 *       ({@code $say $$(a)} with {@code a="(b)"}).</li>
 *   <li>Isolates distinct source instances of the same class even when {@code permissionCacheKey} returns {@code null}.</li>
 *   <li>Maintains exact atomic {@code fastHits} counts under concurrent lock-free hits.</li>
 * </ul>
 */
class PolymorphicMacroCacheP1RegressionTest {

    private final TestBrigadierFixture fx = new TestBrigadierFixture();
    private final TemplateCommandParser parser = new TemplateCommandParser();

    @Test
    void p1_02_rejectsTrailingDollarAndPrecedingDollarMacroInjection() {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("say")
                .then(RequiredArgumentBuilder.<TestSource, String>argument("msg", StringArgumentType.greedyString())
                        .executes(c -> {
                            c.getSource().log.add(StringArgumentType.getString(c, "msg"));
                            return 1;
                        })));

        TestSource src = new TestSource("runner", new ArrayList<>());

        // 1. Trailing '$' in structural var $(a) right before literal "(b)" MUST be rejected!
        PolymorphicMacroCache<TestSource> trailingCache = new PolymorphicMacroCache<>(
                disp, "say $(a)(b)", List.of("a"), parser, 8);
        Optional<TemplateContextChain<TestSource>> injected = trailingCache.lookupOrSpecialize(
                Map.of("a", new TestStrTag("cost$"), "b", new TestStrTag("secret")),
                src, fx.unpacker, "GM");
        assertTrue(injected.isEmpty(),
                "Trailing '$' structural value MUST be rejected so '$(a)(b)' cannot synthesize '$(b)'!");

        // Normal safe value still works
        Optional<TemplateContextChain<TestSource>> safe = trailingCache.lookupOrSpecialize(
                Map.of("a", new TestStrTag("price"), "b", new TestStrTag("ignored")),
                src, fx.unpacker, "GM");
        assertTrue(safe.isPresent(), "Safe structural value without trailing '$' must still specialize");

        // 2. Leading '(' in structural var $(a) right after literal '$' ("say $$(a)") MUST be rejected!
        PolymorphicMacroCache<TestSource> precedingCache = new PolymorphicMacroCache<>(
                disp, "say $$(a)", List.of("a"), parser, 8);
        Optional<TemplateContextChain<TestSource>> injectedLead = precedingCache.lookupOrSpecialize(
                Map.of("a", new TestStrTag("(b)"), "b", new TestStrTag("secret")),
                src, fx.unpacker, "GM");
        assertTrue(injectedLead.isEmpty(),
                "Leading '(' structural value after literal '$' MUST be rejected so '$$(a)' cannot synthesize '$(b)'!");
    }

    @Test
    void p1_02_defaultPermissionKeyIsolatesDistinctSourceInstancesOfSameClass() {
        final class SameClassSource {
            final int perm;
            SameClassSource(int perm) { this.perm = perm; }
        }

        CommandDispatcher<SameClassSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<SameClassSource>literal("opcmd")
                .requires(s -> s.perm >= 2)
                .then(RequiredArgumentBuilder.<SameClassSource, Integer>argument("v", IntegerArgumentType.integer())
                        .executes(c -> IntegerArgumentType.getInteger(c, "v"))));

        PolymorphicMacroCache<SameClassSource> cache = new PolymorphicMacroCache<>(
                disp, "$(cmd) $(v)", List.of("cmd"), parser, 8);

        SameClassSource op = new SameClassSource(2);
        SameClassSource player = new SameClassSource(0);

        // fx.unpacker.permissionCacheKey(...) returns null -> triggers defaultPermissionKey fallback!
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("opcmd"), "v", new TestBrigadierFixture.TestNumTag(1)),
                op, fx.unpacker).isPresent());

        // Distinct instance of the SAME class with lower permissions MUST NOT hit op's cached TemplateContextChain!
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("opcmd"), "v", new TestBrigadierFixture.TestNumTag(1)),
                player, fx.unpacker).isEmpty(),
                "defaultPermissionKey MUST NOT collapse distinct instances of the same class!");

        // Same op instance still hits cache cleanly!
        long hitsBefore = cache.hits();
        assertTrue(cache.lookupOrSpecialize(Map.of("cmd", new TestStrTag("opcmd"), "v", new TestBrigadierFixture.TestNumTag(2)),
                op, fx.unpacker).isPresent());
        assertEquals(hitsBefore + 1, cache.hits());
    }

    @Test
    void p1_02_fastHitsCounterIsExactUnderConcurrentSnapshotReads() throws Exception {
        CommandDispatcher<TestSource> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<TestSource>literal("cmd")
                .then(LiteralArgumentBuilder.<TestSource>literal("inc")
                        .then(RequiredArgumentBuilder.<TestSource, Integer>argument("n", IntegerArgumentType.integer())
                                .executes(c -> IntegerArgumentType.getInteger(c, "n")))));

        TestSource src = new TestSource("runner", new ArrayList<>());
        PolymorphicMacroCache<TestSource> cache = PolymorphicMacroCache
                .createAuto(disp, "cmd $(op) $(n)", src, fx.unpacker, parser, 8)
                .orElseThrow();

        List<String> fnParams = List.of("op", "n");
        int[] structSlots = cache.resolveStructuralParamSlots(fnParams);

        // Prime entry (1 miss)
        assertNotNull(cache.lookupOrSpecializeChainIndexed(new Object[]{"inc", 1}, structSlots, src, fx.unpacker, "GM"));
        assertEquals(1L, cache.misses());
        assertEquals(0L, cache.hits());

        int threads = 4;
        int iters = 5000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                Object[] args = new Object[]{"inc", 42};
                for (int i = 0; i < iters; i++) {
                    ContextChain<TestSource> chain = cache.instantiate(src, args, fnParams, fx.unpacker, "GM");
                    assertNotNull(chain);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals((long) threads * iters, cache.hits(),
                "Atomic fastHits counter MUST NOT lose increments under concurrent lock-free hits!");
    }
}
