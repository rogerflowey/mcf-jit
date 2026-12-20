package com.mcfjit.fabric12111;

import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2B (Fundamental Fix #1A) Fabric MC 26.x runtime bridge regression tests:
 * <ul>
 *   <li>Perf H4: {@link BlockRuntimeOps#dimensionId(Level)} returns identical interned/cached
 *       {@link String} references with zero allocation for {@code OVERWORLD}/{@code NETHER}/{@code END}
 *       and custom dimensions.</li>
 *   <li>P0-1: {@link BlockRuntimeOps#resolveLevel}, {@link BlockRuntimeOps#dimensionCoordScale},
 *       {@link BlockRuntimeOps#levelMatchesDim}, and {@link EntityRuntimeOps#entityLevel}.</li>
 *   <li>ABI contract: {@link RuntimeBridgeContract#verifyImplementation} passes 100% with zero errors
 *       after dropping {@code String dim} from the JIT ABI.</li>
 * </ul>
 */
final class Wave2BMc26LevelAbiTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    static class StubDimServer extends DedicatedServer {
        Map<ResourceKey<Level>, ServerLevel> levels;
        AtomicInteger getLevelCalls;

        StubDimServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public ServerLevel getLevel(ResourceKey<Level> key) {
            if (getLevelCalls != null) getLevelCalls.incrementAndGet();
            return levels != null ? levels.get(key) : null;
        }
    }

    static class StubDimLevel extends ServerLevel {
        MinecraftServer stubServer;
        ResourceKey<Level> stubDim;
        DimensionType stubDimType;

        StubDimLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, null, false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, null, false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }

        @Override
        public ResourceKey<Level> dimension() {
            return stubDim;
        }

        @Override
        public DimensionType dimensionType() {
            return stubDimType;
        }
    }

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static DimensionType fakeDimensionType(double coordScale) {
        try {
            java.lang.reflect.RecordComponent[] comps = DimensionType.class.getRecordComponents();
            Class<?>[] paramTypes = new Class<?>[comps.length];
            Object[] args = new Object[comps.length];
            for (int i = 0; i < comps.length; i++) {
                Class<?> t = comps[i].getType();
                String name = comps[i].getName();
                paramTypes[i] = t;
                if ("coordinateScale".equals(name)) {
                    args[i] = coordScale;
                } else if (t == boolean.class) {
                    args[i] = false;
                } else if (t == int.class) {
                    args[i] = ("height".equals(name) || "logicalHeight".equals(name)) ? 16 : 0;
                } else if (t == long.class) {
                    args[i] = 0L;
                } else if (t == float.class) {
                    args[i] = 0.0f;
                } else if (t == double.class) {
                    args[i] = 0.0;
                } else if (t == java.util.OptionalLong.class) {
                    args[i] = java.util.OptionalLong.empty();
                } else if (t == java.util.Optional.class) {
                    args[i] = java.util.Optional.empty();
                } else {
                    args[i] = null;
                }
            }
            var ctor = DimensionType.class.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            return ctor.newInstance(args);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private StubDimLevel makeLevel(MinecraftServer srv, ResourceKey<Level> dim, double coordScale) {
        StubDimLevel lvl = alloc(StubDimLevel.class);
        lvl.stubServer = srv;
        lvl.stubDim = dim;
        lvl.stubDimType = fakeDimensionType(coordScale);
        return lvl;
    }

    @Test
    void dimensionIdReturnsIdenticalCachedStringsForVanillaAndCustomDims() {
        StubDimServer srv = alloc(StubDimServer.class);
        serversToClean.add(srv);

        ResourceKey<Level> customKey = ResourceKey.create(Registries.DIMENSION, Identifier.parse("wave2b:custom_realm"));
        StubDimLevel ow = makeLevel(srv, Level.OVERWORLD, 1.0);
        StubDimLevel nether = makeLevel(srv, Level.NETHER, 8.0);
        StubDimLevel end = makeLevel(srv, Level.END, 1.0);
        StubDimLevel custom = makeLevel(srv, customKey, 4.0);

        String ow1 = BlockRuntimeOps.dimensionId(ow);
        String ow2 = BlockRuntimeOps.dimensionId(ow);
        assertEquals("minecraft:overworld", ow1);
        assertSame(ow1, ow2, "OVERWORLD dimensionId must return identical interned literal");
        assertSame("minecraft:overworld", ow1);

        String ne1 = BlockRuntimeOps.dimensionId(nether);
        String ne2 = BlockRuntimeOps.dimensionId(nether);
        assertEquals("minecraft:the_nether", ne1);
        assertSame(ne1, ne2, "NETHER dimensionId must return identical interned literal");
        assertSame("minecraft:the_nether", ne1);

        String en1 = BlockRuntimeOps.dimensionId(end);
        String en2 = BlockRuntimeOps.dimensionId(end);
        assertEquals("minecraft:the_end", en1);
        assertSame(en1, en2, "END dimensionId must return identical interned literal");
        assertSame("minecraft:the_end", en1);

        String cu1 = BlockRuntimeOps.dimensionId(custom);
        String cu2 = BlockRuntimeOps.dimensionId(custom);
        assertEquals("wave2b:custom_realm", cu1);
        assertSame(cu1, cu2, "Custom dimensionId must return identical cached String instance (zero alloc!)");

        assertSame("minecraft:overworld", BlockRuntimeOps.dimensionId((Level) null));
        assertSame("minecraft:overworld", BlockRuntimeOps.dimensionId((ResourceKey<Level>) null));
    }

    @Test
    void resolveLevelCoordScaleLevelMatchesDimAndEntityLevelBehaveCorrectly() {
        StubDimServer srv = alloc(StubDimServer.class);
        srv.levels = new HashMap<>();
        srv.getLevelCalls = new AtomicInteger(0);
        serversToClean.add(srv);

        ResourceKey<Level> customKey = ResourceKey.create(Registries.DIMENSION, Identifier.parse("wave2b:sky_islands"));
        StubDimLevel ow = makeLevel(srv, Level.OVERWORLD, 1.0);
        StubDimLevel nether = makeLevel(srv, Level.NETHER, 8.0);
        StubDimLevel custom = makeLevel(srv, customKey, 2.0);
        srv.levels.put(Level.OVERWORLD, ow);
        srv.levels.put(Level.NETHER, nether);
        srv.levels.put(customKey, custom);

        // Same-dimension fast-path returns currentLevel WITHOUT calling server.getLevel(...)
        assertSame(ow, BlockRuntimeOps.resolveLevel(ow, "minecraft:overworld"));
        assertSame(ow, BlockRuntimeOps.resolveLevel(ow, "overworld"));
        assertEquals(0, srv.getLevelCalls.get(), "Same-dimension resolveLevel must short-circuit without server lookup");

        // Cross-dimension lookup
        assertSame(nether, BlockRuntimeOps.resolveLevel(ow, "minecraft:the_nether"));
        assertSame(custom, BlockRuntimeOps.resolveLevel(ow, "wave2b:sky_islands"));

        // Unknown / invalid / null dimension returns null cleanly (NEVER falls back to caller level!)
        assertNull(BlockRuntimeOps.resolveLevel(ow, "minecraft:nonexistent_dim"));
        assertNull(BlockRuntimeOps.resolveLevel(ow, "bad:id:syntax"));
        assertNull(BlockRuntimeOps.resolveLevel(ow, ""));
        assertNull(BlockRuntimeOps.resolveLevel(ow, null));
        assertNull(BlockRuntimeOps.resolveLevel(null, "minecraft:overworld"));

        // Coordinate scaling via DimensionType.getTeleportationScale
        assertEquals(1.0, BlockRuntimeOps.dimensionCoordScale(ow, ow), 1e-12);
        assertEquals(0.125, BlockRuntimeOps.dimensionCoordScale(ow, nether), 1e-12);
        assertEquals(8.0, BlockRuntimeOps.dimensionCoordScale(nether, ow), 1e-12);
        assertEquals(0.5, BlockRuntimeOps.dimensionCoordScale(ow, custom), 1e-12);
        assertEquals(1.0, BlockRuntimeOps.dimensionCoordScale(null, ow), 1e-12);
        assertEquals(1.0, BlockRuntimeOps.dimensionCoordScale(ow, null), 1e-12);

        // levelMatchesDim
        assertTrue(BlockRuntimeOps.levelMatchesDim(ow, "minecraft:overworld"));
        assertFalse(BlockRuntimeOps.levelMatchesDim(ow, "minecraft:the_nether"));
        assertTrue(BlockRuntimeOps.levelMatchesDim(nether, "minecraft:the_nether"));
        assertTrue(BlockRuntimeOps.levelMatchesDim(custom, "wave2b:sky_islands"));
        assertFalse(BlockRuntimeOps.levelMatchesDim(null, "minecraft:overworld"));
        assertFalse(BlockRuntimeOps.levelMatchesDim(ow, null));

        // EntityRuntimeOps.entityLevel returns entity's actual ServerLevel or currentLevel on null
        Marker netherEntity = alloc(Marker.class);
        setField(netherEntity, Entity.class, "level", nether);
        assertSame(nether, EntityRuntimeOps.entityLevel(ow, netherEntity));
        assertSame(ow, EntityRuntimeOps.entityLevel(ow, null));
    }

    @Test
    void levelFirstAbiPassesRuntimeBridgeContractAcrossAllSevenDomains() {
        RuntimeAbiSpec abi = ServerJitManager.ABI;
        assertEquals(9, abi.plainMethodType().parameterCount(),
                "Level-first plain ABI must have 9 parameters (no redundant String dim)");
        assertEquals(10, abi.macroMethodType().parameterCount(),
                "Level-first macro ABI must have 10 parameters (no redundant String dim)");
        List<String> errors = RuntimeBridgeContract.findVerificationErrors(
                abi, ServerJitManager.DOMAIN_CLASSES, List.of());
        assertTrue(errors.isEmpty(), "RuntimeBridgeContract errors: " + errors);
    }
}
