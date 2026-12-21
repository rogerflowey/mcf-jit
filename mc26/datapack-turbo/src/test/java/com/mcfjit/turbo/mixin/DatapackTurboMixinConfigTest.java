package com.mcfjit.turbo.mixin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies P0-1 mixin startup safety for {@code mc26/:datapack-turbo} across MC 26.1.2, 26.3, and 26.4.1:
 * <ul>
 *   <li>Version-conditional mixins are NOT statically listed in {@code datapack_turbo.mixins.json}.</li>
 *   <li>{@link DatapackTurboMixinPlugin#getMixins()} returns ONLY the active MC generation's mixins.</li>
 *   <li>EVERY mixin in {@code datapack_turbo.mixins.json} AND EVERY mixin returned by {@code getMixins()}
 *       resolves to an existing {@code .class} resource on the active version's classpath.</li>
 * </ul>
 */
class DatapackTurboMixinConfigTest {

    private static final Set<String> VERSION_CONDITIONAL_MIXINS = Set.of(
            "AccessorContextAwarePredicate",
            "AccessorIntRange",
            "MixinConditionReference",
            "MixinContextAwarePredicate",
            "AccessorEntityPredicate",
            "AccessorIntRangeLine"
    );

    @Test
    void everyStaticAndDynamicMixinExistsOnClasspathAndVersionGatingMatches() throws Exception {
        JsonObject config;
        try (InputStream in = DatapackTurboMixinConfigTest.class.getResourceAsStream("/datapack_turbo.mixins.json")) {
            assertNotNull(in, "datapack_turbo.mixins.json must be on test classpath");
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            config = JsonParser.parseString(json).getAsJsonObject();
        }

        String pkg = config.get("package").getAsString();
        assertEquals("com.mcfjit.turbo.mixin", pkg);
        assertEquals("com.mcfjit.turbo.mixin.DatapackTurboMixinPlugin", config.get("plugin").getAsString());

        JsonArray staticMixinsArr = config.getAsJsonArray("mixins");
        assertNotNull(staticMixinsArr);
        List<String> staticMixins = new ArrayList<>();
        for (JsonElement el : staticMixinsArr) {
            String name = el.getAsString();
            staticMixins.add(name);
            assertFalse(VERSION_CONDITIONAL_MIXINS.contains(name),
                    "Version-conditional mixin '" + name + "' MUST NOT be statically listed in datapack_turbo.mixins.json");
        }

        DatapackTurboMixinPlugin plugin = new DatapackTurboMixinPlugin();
        plugin.onLoad(pkg);
        List<String> dynamicMixins = plugin.getMixins();
        assertNotNull(dynamicMixins, "DatapackTurboMixinPlugin.getMixins() must return active version mixins");

        //? if >=26.3 {
        assertTrue(plugin.is263Plus());
        assertEquals(Set.of("AccessorEntityPredicate", "AccessorIntRangeLine"), new LinkedHashSet<>(dynamicMixins));
        //? } else {
        //assertFalse(plugin.is263Plus());
        //assertEquals(
        //        Set.of("AccessorContextAwarePredicate", "AccessorIntRange", "MixinConditionReference", "MixinContextAwarePredicate"),
        //        new LinkedHashSet<>(dynamicMixins));
        //? }

        ClassLoader cl = DatapackTurboMixinPlugin.class.getClassLoader();
        List<String> allDeclared = new ArrayList<>(staticMixins.size() + dynamicMixins.size());
        allDeclared.addAll(staticMixins);
        allDeclared.addAll(dynamicMixins);

        for (String simpleName : allDeclared) {
            String resourcePath = (pkg + "." + simpleName).replace('.', '/') + ".class";
            assertNotNull(cl.getResource(resourcePath),
                    "Mixin class resource MUST exist on classpath: " + resourcePath);
        }

        assertTrue(staticMixins.contains("MixinPlayerValueOutputFilterGuard"),
                "mc26 datapack_turbo.mixins.json must register MixinPlayerValueOutputFilterGuard");
        assertNotNull(MixinEntityFilterGuard.class.getDeclaredField("tags"));
        assertNotNull(MixinNbtPredicate.class.getDeclaredField("dpturbo$cachedKeys"));

        Method emptyAbilitiesGetter = MixinPlayerValueOutputFilterGuard.class
                .getDeclaredMethod("dpturbo$getEmptyAbilities");
        emptyAbilitiesGetter.setAccessible(true);
        Object firstAbilities = emptyAbilitiesGetter.invoke(null);
        Object secondAbilities = emptyAbilitiesGetter.invoke(null);
        assertNotNull(firstAbilities);
        assertSame(firstAbilities, secondAbilities, "Empty Abilities.Packed sentinel must be lazily cached");
    }

    @Test
    void p0_01_mixinPluginUsesCompileTimeGenerationFlagWithoutMcPathProbes() throws Exception {
        String resourcePath = DatapackTurboMixinPlugin.class.getName().replace('.', '/') + ".class";
        byte[] bytes;
        try (InputStream in = DatapackTurboMixinPlugin.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "DatapackTurboMixinPlugin.class must be readable");
            bytes = in.readAllBytes();
        }
        String rawAscii = new String(bytes, StandardCharsets.ISO_8859_1);
        assertFalse(rawAscii.contains("net.minecraft.world.level.storage.loot.IntRangePredicate"),
                "mc26 DatapackTurboMixinPlugin should use Stonecutter compile-time flag rather than MC path probes");
    }
}
