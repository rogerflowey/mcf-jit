package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the runtime integration bridge between {@code :fabric-1.21.11} ({@code mcf_jit})
 * and {@code :datapack-turbo-1.21.11} ({@code datapack_turbo}).
 */
class RuntimeBridgeIntegrationTest {

    @Test
    void compiledPathTopLevelKeyExtractionMatchesTurboBridge() {
        assertEquals("Xp", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Xp")));
        assertEquals("VillagerData", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData.level")));
        assertEquals("VillagerData", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("VillagerData{level:2}.profession")));
        assertEquals("Inventory", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Inventory[0].components.\"minecraft:custom_data\"")));
        assertEquals("Pos", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("Pos[1]")));
        assertEquals("minecraft:custom", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("\"minecraft:custom\"")));
        assertEquals("quoted.key", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("\"quoted.key\".sub")));
        assertEquals("single.quoted", Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("'single.quoted'.sub")));

        // Root compound filters & empty/null paths must never be filtered
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}")));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.parse("{Filter:1}.Xp")));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey(CompiledPath.ROOT));
        assertNull(Mc12111RuntimeOps.extractTopLevelKey((CompiledPath) null));
    }

    @Test
    void runtimeBridgeDelegatesTelemetryAndEntityRegistryToDatapackTurbo() {
        assertNull(EntityIndexRegistry.get(null));

        TurboStats.reset();
        TurboStats.recordNbtFilteredRead();
        TurboStats.recordNbtFilteredPredicate();
        TurboStats.recordNbtUnfilteredFallback();

        assertEquals(1, Mc12111RuntimeOps.getFilteredEntityNbtReads());
        assertEquals(1, Mc12111RuntimeOps.getFilteredEntityNbtPredicates());
        assertEquals(1, Mc12111RuntimeOps.getUnfilteredEntityNbtFallbacks());
        assertEquals(EntityNbtFilterBridge.getFilteredEntityNbtReads(), Mc12111RuntimeOps.getFilteredEntityNbtReads());

        TurboStats.reset();
    }

    @Test
    void invokeAnnotatedCommandExistsWithForwardCompatibleAbiSignature() throws Exception {
        var method = Mc12111RuntimeOps.class.getMethod(
                "invokeAnnotatedCommand",
                com.mcfjit.jit.abi.JitExecState.class,
                net.minecraft.server.level.ServerLevel.class,
                String.class,
                boolean.class
        );
        assertEquals(void.class, method.getReturnType());
        assertTrue(java.lang.reflect.Modifier.isStatic(method.getModifiers()));
    }
}
