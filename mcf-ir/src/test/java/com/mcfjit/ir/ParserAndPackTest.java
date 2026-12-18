package com.mcfjit.ir;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ParserAndPackTest {

    @Test
    void parsesCoreCommandsAndLexicalExecuteOrder() {
        String src = """
                # comment line
                scoreboard players set #a obj 10
                scoreboard players add #a obj 5
                execute if score #cond obj matches 1 \\
                  store result score #out obj run scoreboard players get #a obj
                execute store result score #out2 obj if score #cond obj matches 1 run scoreboard players get #a obj
                execute as @e[type=item_display,tag=bone] at @s run data merge entity @s {NoGravity:1b,Invulnerable:1b}
                say hello world
                gamerule doDaylightCycle false
                """;
        McFunctionParser parser = new McFunctionParser();
        IrFunction fn = parser.parseFunction(ResourceId.parse("demo:test"), src);

        assertEquals(FunctionKind.PLAIN, fn.kind());
        assertEquals(7, fn.body().ops().size());

        // Line 4: if ... store -> If wraps CaptureResult
        IrOp.If g = assertInstanceOf(IrOp.If.class, fn.body().ops().get(2));
        assertInstanceOf(IrOp.CaptureResult.class, g.thenBody().ops().get(0));

        // Line 6: store ... if -> CaptureResult wraps If
        IrOp.CaptureResult s = assertInstanceOf(IrOp.CaptureResult.class, fn.body().ops().get(3));
        assertInstanceOf(IrOp.If.class, s.body().ops().get(0));

        // Non-mutating chat command lifts to declarative VisualAudio op (non-barrier)
        IrOp.Intrinsic sayOp = assertInstanceOf(IrOp.Intrinsic.class, fn.body().ops().get(5));
        assertEquals(OpRegistry.visualAudioFor(VisualAudioKind.SAY), sayOp.desc());
        assertEquals("say hello world", ((Expr.Const) sayOp.args().get(1)).value());

        // Tier-3 admin command lifts to declarative Intrinsic(OPAQUE_ACTION)
        IrOp.Intrinsic opaque = assertInstanceOf(IrOp.Intrinsic.class, fn.body().ops().get(6));
        assertEquals(OpRegistry.OPAQUE_ACTION, opaque.desc());
        assertEquals("gamerule doDaylightCycle false", ((Expr.Const) opaque.args().get(0)).value());
    }

    @Test
    void classifiesStructuredVsDynamicMacros() {
        McFunctionParser parser = new McFunctionParser();

        IrFunction structured = parser.parseFunction(ResourceId.parse("demo:s_macro"), """
                $tp @s $(x) $(y) $(z)
                $scoreboard players set #val obj $(val)
                $data modify storage demo:buf out set value {x:$(x),v:$(val)}
                $return $(val)
                """);
        assertEquals(FunctionKind.STRUCTURED_MACRO, structured.kind());
        assertEquals(List.of("x", "y", "z", "val"),
                structured.params().stream().map(MacroParamSchema::name).toList());

        IrFunction dynamic = parser.parseFunction(ResourceId.parse("demo:d_macro"), """
                $execute $(subcmd)
                """);
        assertEquals(FunctionKind.DYNAMIC_MACRO, dynamic.kind());
        assertEquals(1, dynamic.rawTemplateLines().size());
    }

    @Test
    void loadsDatapackFromDirectoryAndZip(@TempDir Path tmp) throws Exception {
        Path packDir = tmp.resolve("pack");
        Files.createDirectories(packDir.resolve("data/demo/function"));
        Files.createDirectories(packDir.resolve("data/demo/tags/function"));
        Files.createDirectories(packDir.resolve("data/demo/predicate"));

        Files.writeString(packDir.resolve("data/demo/function/init.mcfunction"), """
                scoreboard objectives add score dummy
                scoreboard objectives add hp health
                scoreboard players set #x score 7
                """);
        Files.writeString(packDir.resolve("data/demo/tags/function/tick.json"), """
                {"values": ["demo:init"]}
                """);
        Files.writeString(packDir.resolve("data/demo/predicate/is_player.json"), """
                {"condition": "minecraft:entity_properties", "entity": "this", "predicate": {"type": "minecraft:player"}}
                """);

        McFunctionParser parser = new McFunctionParser();
        IrPack fromDir = parser.parsePack(packDir);
        assertNotNull(fromDir.function(ResourceId.parse("demo:init")));
        assertEquals(List.of(ResourceId.parse("demo:init")), fromDir.tagTargets(ResourceId.parse("demo:tick")));
        assertInstanceOf(PredExpr.EntityProps.class, fromDir.predicate(ResourceId.parse("demo:is_player")));
        assertTrue(fromDir.isDummyObjective("score"));
        assertFalse(fromDir.isDummyObjective("hp"));

        // Also test zip archive with legacy `functions/` path
        Path zipPath = tmp.resolve("pack.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("data/legacy/functions/main.mcfunction"));
            zos.write("scoreboard players set #z obj 123\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        IrPack fromZip = parser.parsePack(zipPath);
        assertNotNull(fromZip.function(ResourceId.parse("legacy:main")));
    }

    @Test
    void parsePackDiscoversPackMcmetaOverlaysInDeclaredOrder(@TempDir Path tmp) throws Exception {
        // UTF-8 BOM + multiple overlays matching Minecraft 1.20.2-1.21+ overlay layout (e.g. amh.zip)
        String packMcmeta = "\uFEFF" + """
                {
                  "pack": { "pack_format": 16, "description": "Overlay test pack" },
                  "overlays": {
                    "entries": [
                      { "formats": { "min_inclusive": 16, "max_inclusive": 44 }, "directory": "overlay-16-44" },
                      { "formats": { "min_inclusive": 45, "max_inclusive": 999 }, "directory": "overlay-45-999" },
                      { "formats": { "min_inclusive": 72, "max_inclusive": 999 }, "directory": "overlay-72-" }
                    ]
                  }
                }
                """;

        Path zipPath = tmp.resolve("overlay_pack.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            writeZipEntry(zos, "pack.mcmeta", packMcmeta);
            // Base function (will be overridden by overlay-16-44 and overlay-45-999)
            writeZipEntry(zos, "data/ov/function/shared.mcfunction", "scoreboard players set #ver obj 1\n");
            writeZipEntry(zos, "data/ov/function/base_only.mcfunction", "scoreboard players set #base obj 10\n");
            // Overlay 1 (legacy plural `functions/` + `tags/functions/`)
            writeZipEntry(zos, "overlay-16-44/data/ov/functions/shared.mcfunction", "scoreboard players set #ver obj 16\n");
            writeZipEntry(zos, "overlay-16-44/data/ov/functions/from_early.mcfunction", "scoreboard players set #early obj 16\n");
            writeZipEntry(zos, "overlay-16-44/data/minecraft/tags/functions/load.json", "{\"values\": [\"ov:from_early\"]}\n");
            // Overlay 2 (1.21+ singular `function/` overrides Overlay 1!)
            writeZipEntry(zos, "overlay-45-999/data/ov/function/shared.mcfunction", "scoreboard players set #ver obj 45\n");
            writeZipEntry(zos, "overlay-45-999/data/minecraft/tags/function/load.json", "{\"values\": [\"ov:shared\"]}\n");
            // Overlay 3 (adds a brand new function)
            writeZipEntry(zos, "overlay-72-/data/ov/function/extra_new.mcfunction", "scoreboard players set #new obj 72\n");
            // Undeclared overlay directory MUST NOT be loaded!
            writeZipEntry(zos, "undeclared-overlay/data/ov/function/ignored.mcfunction", "scoreboard players set #bad obj 999\n");
        }

        McFunctionParser parser = new McFunctionParser();
        IrPack pack = parser.parsePack(zipPath);

        assertEquals(4, pack.functions().size(), "Expected base + 3 overlay functions, ignoring undeclared dir");
        assertNotNull(pack.function(ResourceId.parse("ov:base_only")));
        assertNotNull(pack.function(ResourceId.parse("ov:from_early")));
        assertNotNull(pack.function(ResourceId.parse("ov:extra_new")));
        assertNull(pack.function(ResourceId.parse("ov:ignored")), "Undeclared overlay directory must not be loaded");

        // Verify later overlay (`overlay-45-999`) overrode earlier (`overlay-16-44`) and base (`data/`)
        IrFunction shared = pack.function(ResourceId.parse("ov:shared"));
        assertNotNull(shared);
        assertEquals("overlay-45-999/data/ov/function/shared.mcfunction", shared.sourceFile());
        IrOp.WriteState ws = assertInstanceOf(IrOp.WriteState.class, shared.body().ops().get(0));
        assertEquals(Expr.Const.ofInt(45), ws.value(), "Later overlay must override earlier overlay and base");

        // Verify tag override in overlay order
        assertEquals(List.of(ResourceId.parse("ov:shared")), pack.tagTargets(ResourceId.parse("minecraft:load")));
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
