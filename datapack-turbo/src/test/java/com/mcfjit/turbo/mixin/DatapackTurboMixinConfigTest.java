package com.mcfjit.turbo.mixin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies version-conditional mixin gating for {@code :datapack-turbo} across MC 1.21.1, 1.21.4,
 * 1.21.8, and 1.21.11:
 * <ul>
 *   <li>Neither {@code MixinPlayerFilterGuard} nor {@code MixinPlayerValueOutputFilterGuard} is
 *       statically listed in {@code datapack_turbo.mixins.json}.</li>
 *   <li>{@link DatapackTurboMixinPlugin} returns ONLY {@code MixinPlayerFilterGuard} on MC
 *       {@code < 1.21.6} and ONLY {@code MixinPlayerValueOutputFilterGuard} on MC
 *       {@code >= 1.21.6}.</li>
 *   <li>EVERY static and dynamic mixin resolves to an existing {@code .class} resource on the
 *       active version's classpath.</li>
 * </ul>
 */
class DatapackTurboMixinConfigTest {

    private static final Set<String> VERSION_CONDITIONAL_MIXINS = Set.of(
            "MixinPlayerFilterGuard",
            "MixinPlayerValueOutputFilterGuard",
            "AccessorEnchantmentsPredicate",
            "AccessorCustomDataTag",
            "InvokerBaseContainerBlockEntity",
            "MixinPatchedDataComponentMap",
            "MixinItemStack",
            "AccessorEntityCustomData",
            "AccessorMarkerData"
    );

    @Test
    void everyStaticAndDynamicMixinExistsOnClasspathAndPlayerFilterGuardGatingMatches() throws Exception {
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
        assertNotNull(dynamicMixins, "DatapackTurboMixinPlugin.getMixins() must return active version player guard");

        //? if >=1.21.6 {
        assertFalse(plugin.isPre1216());
        assertTrue(plugin.isPost1216());
        assertEquals(List.of(
                "MixinPlayerValueOutputFilterGuard",
                "AccessorEntityCustomData",
                "AccessorEnchantmentsPredicate",
                "AccessorCustomDataTag",
                "InvokerBaseContainerBlockEntity",
                "MixinPatchedDataComponentMap",
                "MixinItemStack"), dynamicMixins);
        assertTrue(plugin.shouldApplyMixin(
                "net.minecraft.world.entity.player.Player",
                "com.mcfjit.turbo.mixin.MixinPlayerValueOutputFilterGuard"));
        assertFalse(plugin.shouldApplyMixin(
                "net.minecraft.world.entity.player.Player",
                "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        assertTrue(hasMixinAnnotation(MixinPlayerValueOutputFilterGuard.class),
                "MC >= 1.21.6 MixinPlayerValueOutputFilterGuard must carry @Mixin annotation");

        Method emptyAbilitiesGetter = MixinPlayerValueOutputFilterGuard.class
                .getDeclaredMethod("dpturbo$getEmptyAbilities");
        emptyAbilitiesGetter.setAccessible(true);
        Object firstAbilities = emptyAbilitiesGetter.invoke(null);
        Object secondAbilities = emptyAbilitiesGetter.invoke(null);
        assertNotNull(firstAbilities);
        assertSame(firstAbilities, secondAbilities, "Empty Abilities.Packed sentinel must be lazily cached");
        //? } else if >=1.20.5 {
        //assertTrue(plugin.isPre1216());
        //assertFalse(plugin.isPost1216());
        //assertEquals(List.of(
        //        "MixinPlayerFilterGuard",
        //        "AccessorMarkerData",
        //        "AccessorEnchantmentsPredicate",
        //        "AccessorCustomDataTag",
        //        "InvokerBaseContainerBlockEntity",
        //        "MixinPatchedDataComponentMap",
        //        "MixinItemStack"), dynamicMixins);
        //assertTrue(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        //assertFalse(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerValueOutputFilterGuard"));
        //assertFalse(hasMixinAnnotation(MixinPlayerValueOutputFilterGuard.class),
        //        "Pre-1.21.6 stub must NOT carry @Mixin annotation");
        //? } else {
        //assertTrue(plugin.isPre1216());
        //assertFalse(plugin.isPost1216());
        //assertEquals(List.of("MixinPlayerFilterGuard", "AccessorMarkerData"), dynamicMixins);
        //assertTrue(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        //assertFalse(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerValueOutputFilterGuard"));
        //assertFalse(plugin.shouldApplyMixin(
        //        "net.minecraft.advancements.critereon.ItemEnchantmentsPredicate",
        //        "com.mcfjit.turbo.mixin.AccessorEnchantmentsPredicate"));
        //assertFalse(plugin.shouldApplyMixin(
        //        "net.minecraft.core.component.PatchedDataComponentMap",
        //        "com.mcfjit.turbo.mixin.MixinPatchedDataComponentMap"));
        //assertFalse(plugin.shouldApplyMixin(
        //        "net.minecraft.world.item.ItemStack",
        //        "com.mcfjit.turbo.mixin.MixinItemStack"));
        //assertFalse(hasMixinAnnotation(MixinPlayerValueOutputFilterGuard.class),
        //        "Pre-1.21.6 stub must NOT carry @Mixin annotation");
        //? }

        // Verify Entity tags guard shadow field & NbtPredicate key-cache field exist
        assertNotNull(MixinEntityFilterGuard.class.getDeclaredField("tags"));
        assertNotNull(MixinNbtPredicate.class.getDeclaredField("dpturbo$cachedKeys"));

        ClassLoader cl = DatapackTurboMixinPlugin.class.getClassLoader();
        List<String> allDeclared = new ArrayList<>(staticMixins.size() + dynamicMixins.size());
        allDeclared.addAll(staticMixins);
        allDeclared.addAll(dynamicMixins);

        for (String simpleName : allDeclared) {
            String resourcePath = (pkg + "." + simpleName).replace('.', '/') + ".class";
            assertNotNull(cl.getResource(resourcePath),
                    "Mixin class resource MUST exist on classpath: " + resourcePath);
        }
    }

    @Test
    void p0_01_mixinPluginContainsZeroMojmapMinecraftClassResourceProbes() throws Exception {
        String resourcePath = DatapackTurboMixinPlugin.class.getName().replace('.', '/') + ".class";
        byte[] bytes;
        try (InputStream in = DatapackTurboMixinPlugin.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "DatapackTurboMixinPlugin.class must be readable");
            bytes = in.readAllBytes();
        }
        String rawAscii = new String(bytes, StandardCharsets.ISO_8859_1);
        assertFalse(rawAscii.contains("net/minecraft/"),
                "DatapackTurboMixinPlugin MUST NOT probe unremapped Mojmap net/minecraft/... paths!");
        assertFalse(rawAscii.contains("ValueOutput.class"),
                "DatapackTurboMixinPlugin MUST NOT probe ValueOutput.class!");
    }

    private static boolean hasMixinAnnotation(Class<?> clazz) throws Exception {
        String resourcePath = clazz.getName().replace('.', '/') + ".class";
        try (InputStream in = clazz.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Class bytes must be readable for " + clazz.getName());
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (node.invisibleAnnotations != null) {
                for (AnnotationNode ann : node.invisibleAnnotations) {
                    if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(ann.desc)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
