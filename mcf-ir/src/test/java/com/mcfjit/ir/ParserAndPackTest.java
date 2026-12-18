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
                """;
        McFunctionParser parser = new McFunctionParser();
        IrFunction fn = parser.parseFunction(ResourceId.parse("demo:test"), src);

        assertEquals(FunctionKind.PLAIN, fn.kind());
        assertEquals(6, fn.body().ops().size());

        // Line 4: if ... store -> GuardScope wraps StoreScope
        assertInstanceOf(IrOp.GuardScope.class, fn.body().ops().get(2));
        IrOp.GuardScope g = (IrOp.GuardScope) fn.body().ops().get(2);
        assertInstanceOf(IrOp.StoreScope.class, g.thenBody().ops().get(0));

        // Line 6: store ... if -> StoreScope wraps GuardScope
        assertInstanceOf(IrOp.StoreScope.class, fn.body().ops().get(3));
        IrOp.StoreScope s = (IrOp.StoreScope) fn.body().ops().get(3);
        assertInstanceOf(IrOp.GuardScope.class, s.body().ops().get(0));

        // Unrecognized command lifts to OpaqueCmd
        assertInstanceOf(IrOp.OpaqueCmd.class, fn.body().ops().get(5));
        assertEquals("say hello world", ((IrOp.OpaqueCmd) fn.body().ops().get(5)).rawText());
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
}
