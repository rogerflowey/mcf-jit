package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.Direction;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-Minecraft Brigadier / Packrat / SNBT / NbtPath / Macro Stringification differential fuzzer
 * across MC 1.21.1–1.21.11.
 * <p>
 * Compares MCF-JIT's Packrat grammars, {@link McPackratArgumentBindings},
 * {@link FusedMacroRuntimeHelper#stringify}, and {@link Tier4FusedMacroLine} directly against
 * live Vanilla {@link MacroFunction}, {@link CommandDispatcher#parse}, {@link NbtPathArgument},
 * {@link CompoundTagArgument}, {@link NbtTagArgument}, coordinate/range/identifier arguments.
 */
class BrigadierPackratDifferentialFuzzTest {

    private static Method VANILLA_MACRO_STRINGIFY;
    private static CommandSourceStack TEST_SOURCE;
    private static CommandDispatcher<CommandSourceStack> DISP;
    private static Mc121ArgUnpacker UNPACKER;
    private static BrigadierIncrementalMacroEngine<CommandSourceStack> ENGINE;
    private static ProjectedCommandGrammar<CommandSourceStack> PROJ;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FrontendOps.ensureRegistered();

        for (Method m : MacroFunction.class.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == Tag.class
                    && m.getReturnType() == String.class) {
                m.setAccessible(true);
                VANILLA_MACRO_STRINGIFY = m;
                break;
            }
        }
        assertNotNull(VANILLA_MACRO_STRINGIFY, "Could not locate MacroFunction.stringify(Tag)");

        //? if >=1.21.11 {
        TEST_SOURCE = new CommandSourceStack(
                CommandSource.NULL, new Vec3(10.25, 64.5, -3.75), new Vec2(30.0f, -15.0f), null,
                LevelBasedPermissionSet.GAMEMASTER, "Fuzz", Component.literal("Fuzz"), null, null);
        //? } else {
        //TEST_SOURCE = new CommandSourceStack(
        //        CommandSource.NULL, new Vec3(10.25, 64.5, -3.75), new Vec2(30.0f, -15.0f), null,
        //        2, "Fuzz", Component.literal("Fuzz"), null, null);
        //? }

        DISP = buildFuzzDispatcher();
        UNPACKER = new Mc121ArgUnpacker();
        ArgumentGrammarRegistry reg = McPackratArgumentBindings.createRegistry();
        ENGINE = BrigadierIncrementalMacroEngine.create(DISP, reg, UNPACKER, PackratEngineConfig.DEFAULT);
        PROJ = ENGINE.projectedGrammar();
    }

    private static CommandDispatcher<CommandSourceStack> buildFuzzDispatcher() {
        CommandDispatcher<CommandSourceStack> d = new CommandDispatcher<>();
        d.register(Commands.literal("cmp").then(Commands.argument("a", CompoundTagArgument.compoundTag()).executes(c -> 1)));
        d.register(Commands.literal("tag").then(Commands.argument("a", NbtTagArgument.nbtTag()).executes(c -> 1)));
        d.register(Commands.literal("path").then(Commands.argument("a", NbtPathArgument.nbtPath()).executes(c -> 1)));
        d.register(Commands.literal("bpos").then(Commands.argument("a", BlockPosArgument.blockPos()).executes(c -> 1)));
        d.register(Commands.literal("cpos").then(Commands.argument("a", ColumnPosArgument.columnPos()).executes(c -> 1)));
        d.register(Commands.literal("v3c").then(Commands.argument("a", Vec3Argument.vec3(true)).executes(c -> 1)));
        d.register(Commands.literal("v3r").then(Commands.argument("a", Vec3Argument.vec3(false)).executes(c -> 1)));
        d.register(Commands.literal("v2c").then(Commands.argument("a", Vec2Argument.vec2(true)).executes(c -> 1)));
        d.register(Commands.literal("v2r").then(Commands.argument("a", Vec2Argument.vec2(false)).executes(c -> 1)));
        d.register(Commands.literal("rot").then(Commands.argument("a", RotationArgument.rotation()).executes(c -> 1)));
        d.register(Commands.literal("swiz").then(Commands.argument("a", SwizzleArgument.swizzle()).executes(c -> 1)));
        d.register(Commands.literal("irng").then(Commands.argument("a", RangeArgument.intRange()).executes(c -> 1)));
        d.register(Commands.literal("frng").then(Commands.argument("a", RangeArgument.floatRange()).executes(c -> 1)));
        d.register(Commands.literal("rid").then(Commands.argument("a", net.minecraft.commands.arguments.IdentifierArgument.id()).executes(c -> 1)));
        d.register(Commands.literal("dim").then(Commands.argument("a", DimensionArgument.dimension()).executes(c -> 1)));
        d.register(Commands.literal("fn").then(Commands.argument("a", FunctionArgument.functions()).executes(c -> 1)));
        d.register(Commands.literal("obj").then(Commands.argument("a", ObjectiveArgument.objective()).executes(c -> 1)));
        // Multi-argument commands for incremental macro fuzzing
        d.register(Commands.literal("mmerge")
                .then(Commands.argument("id", net.minecraft.commands.arguments.IdentifierArgument.id())
                        .then(Commands.argument("nbt", CompoundTagArgument.compoundTag()).executes(c -> 1))));
        d.register(Commands.literal("mpos")
                .then(Commands.argument("p", Vec3Argument.vec3(true))
                        .then(Commands.argument("r", RotationArgument.rotation()).executes(c -> 1))));
        d.register(Commands.literal("mpath")
                .then(Commands.argument("id", net.minecraft.commands.arguments.IdentifierArgument.id())
                        .then(Commands.argument("path", NbtPathArgument.nbtPath())
                                .then(Commands.argument("val", NbtTagArgument.nbtTag()).executes(c -> 1)))));
        return d;
    }

    // ---- 1. Macro Stringification Differential Fuzzer (2,500+ edge + random tags) ----

    @Test
    void macroStringificationMatchesVanillaMacroFunctionAcross2500Tags() throws Exception {
        List<Tag> edgeTags = new ArrayList<>();
        // Adversarial doubles (IEEE-754 rounding, -0.0, powers of 10, subnormals, 2^53 boundaries, overflow)
        double[] edgeDoubles = {
                0.0, -0.0, 1.0, -1.0, 0.5, -0.5, 0.1, 0.2, 0.1 + 0.2,
                1e-16, -1e-16, 1e-15, 5e-16, 1.2345678901234567, -1.2345678901234567,
                999999999999999.5, 1e15, 1e16, 1e20, -1e20, 1e100, 1e-300,
                Double.MIN_VALUE, Double.MIN_NORMAL, Double.MAX_VALUE, -Double.MAX_VALUE,
                (double) (1L << 53), (double) ((1L << 53) - 1), -(double) (1L << 53),
                123456.99999999999, 0.0000000000000005, 0.0000000000000015,
                Math.PI, -Math.E, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
        };
        for (double v : edgeDoubles) edgeTags.add(DoubleTag.valueOf(v));

        float[] edgeFloats = {
                0.0f, -0.0f, 1.0f, -1.0f, 0.1f, 0.25f, 16777216.0f, 16777217.0f,
                Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, 1e-7f, 1e10f,
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
        };
        for (float v : edgeFloats) edgeTags.add(FloatTag.valueOf(v));

        for (byte b : new byte[]{Byte.MIN_VALUE, -1, 0, 1, 42, Byte.MAX_VALUE}) edgeTags.add(ByteTag.valueOf(b));
        for (short s : new short[]{Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE}) edgeTags.add(ShortTag.valueOf(s));
        for (int i : new int[]{Integer.MIN_VALUE, -1, 0, 1, 1000000, Integer.MAX_VALUE}) edgeTags.add(IntTag.valueOf(i));
        for (long l : new long[]{Long.MIN_VALUE, -1L, 0L, 1L, 1L << 40, Long.MAX_VALUE}) edgeTags.add(LongTag.valueOf(l));
        for (String s : new String[]{"", " ", "hello", "\"quoted\"", "'sq'", "a.b[0]", "123", "~0.5", "a\\b"}) {
            edgeTags.add(StringTag.valueOf(s));
        }

        Random rng = new Random(0x57A1_61F7_2026L);
        for (int i = 0; i < 1500; i++) {
            double mantissa = (rng.nextDouble() * 2.0 - 1.0);
            int exp = rng.nextInt(40) - 20;
            edgeTags.add(DoubleTag.valueOf(mantissa * Math.pow(10.0, exp)));
        }
        for (int i = 0; i < 400; i++) {
            edgeTags.add(FloatTag.valueOf((float) ((rng.nextDouble() * 2.0 - 1.0) * Math.pow(10.0, rng.nextInt(20) - 10))));
        }
        for (int i = 0; i < 400; i++) {
            edgeTags.add(randomCompoundTag(rng, 0));
        }

        for (Tag tag : edgeTags) {
            String expected = (String) VANILLA_MACRO_STRINGIFY.invoke(null, tag);
            String actual = FusedMacroRuntimeHelper.stringify(tag, UNPACKER);
            assertEquals(expected, actual, "Macro stringify mismatch for " + tag.getClass().getSimpleName() + ": " + tag);
        }
    }

    // ---- 2. Real MC Argument Types vs McPackratArgumentBindings Differential Fuzzer (2,000+ inputs) ----

    @Test
    void packratArgumentBindingsMatchVanillaBrigadierAcross2000RandomAndAdversarialInputs() {
        Random rng = new Random(0xB416_AD1E_2026L);

        // 2a. SNBT Compounds & Tags
        List<String> snbtCases = new ArrayList<>(List.of(
                "{}", "{a:1}", "{a:1b,b:2s,c:3L,d:4.5f,e:6.25d}",
                "{\"\":1}", "{\"a.b\":'',c:\"x\\\"y\",d:'a\\'b'}",
                "{arr:[I;1,-2,3],ba:[B;0b,1b,-1b],la:[L;1L,2L],lst:[1,2,3]}",
                "{empty_str:\"\",single_empty:''}",
                "{unclosed:1", "{a:}", "{:1}", "{} trailing", " {a:1}", "{a:1,}",
                "{nested:{deep:{val:[{k:\"v\"}]}}}"
        ));
        for (int i = 0; i < 300; i++) snbtCases.add(generateRandomSnbt(rng, 0));
        for (String s : snbtCases) {
            assertCommandParity("cmp " + s, "a");
            assertCommandParity("tag " + s, "a");
        }

        // 2b. NBT Paths (including empty quoted keys, trailing dot, compound filters, array indices, invalid syntax)
        List<String> pathCases = new ArrayList<>(List.of(
                "a", "a.b.c", "a[0]", "a[-1].b[2]", "a[]", "a[{id:\"minecraft:stone\"}].count",
                "{OnGround:1b}", "{OnGround:1b}.Pos[1]", "\"quoted.key\".sub", "'single.key'.sub",
                "\"\"", "a.\"\"", "a.", ".a", "a..b", "a[", "a[abc]", "a{}", "foo:bar", "a b"
        ));
        for (int i = 0; i < 300; i++) pathCases.add(generateRandomNbtPath(rng));
        for (String p : pathCases) {
            assertCommandParity("path " + p, "a");
        }

        // 2c. Coordinates, Rotations & Swizzles
        List<String> coord3Cases = new ArrayList<>(List.of(
                "0 64 0", "-10 0 25", "1.5 64.25 -3.75", "~ ~ ~", "~0.5 ~-1.25 ~2.5",
                "^ ^ ^", "^0.5 ^-1 ^2.25", "~ ^ 0", "0 ~ ^1", "~1.0 ~2.0 ~3.0",
                "0.5 64 0", "1 2", "1 2 3 4", "~abc 0 0", "NaN 0 0"
        ));
        for (int i = 0; i < 250; i++) coord3Cases.add(generateRandomCoord3(rng));
        for (String c : coord3Cases) {
            assertCommandParity("bpos " + c, "a");
            assertCommandParity("v3c " + c, "a");
            assertCommandParity("v3r " + c, "a");
        }

        List<String> coord2Cases = new ArrayList<>(List.of(
                "0 0", "-5 10", "0.5 -2.5", "~ ~", "~0.5 ~-2.5", "^1 ^2", "1", "1 2 3", "~x 0"
        ));
        for (int i = 0; i < 200; i++) coord2Cases.add(generateRandomCoord2(rng));
        for (String c : coord2Cases) {
            assertCommandParity("cpos " + c, "a");
            assertCommandParity("v2c " + c, "a");
            assertCommandParity("v2r " + c, "a");
            assertCommandParity("rot " + c, "a");
        }

        for (String sw : List.of("x", "y", "z", "xy", "xz", "yz", "xyz", "zyx", "xx", "xyx", "a", "xyza", "")) {
            assertCommandParity("swiz " + sw, "a");
        }

        // 2d. Ranges, Identifiers, Dimensions, Functions, Objectives
        List<String> rangeCases = new ArrayList<>(List.of(
                "0", "-5", "10", "0..10", "-5..5", "1..", "..10", "5..2", "..", "1...2",
                "0.5", "-1.25..3.5", ".5..1.", "1.5..", "..-0.25", "abc", "1..abc", "1..2..3"
        ));
        for (int i = 0; i < 250; i++) rangeCases.add(generateRandomRange(rng));
        for (String r : rangeCases) {
            assertCommandParity("irng " + r, "a");
            assertCommandParity("frng " + r, "a");
        }

        List<String> idCases = new ArrayList<>(List.of(
                "stone", "minecraft:stone", "ns:a/b/c", ":foo/bar", "demo:", ":",
                "#ns:tag", "BAD:Upper", "a:b:c", "a..b", "a-b_c.d/e", "ns:a b", ""
        ));
        for (int i = 0; i < 200; i++) idCases.add(generateRandomResourceId(rng));
        for (String id : idCases) {
            assertCommandParity("rid " + id, "a");
            assertCommandParity("dim " + id, "a");
            assertCommandParity("fn " + id, "a");
            assertCommandParity("obj " + id, "a");
        }
    }

    // ---- 3. Incremental Packrat + Tier4FusedMacroLine Differential Fuzzer (1,200 inputs) ----

    @Test
    void incrementalMacroEngineAndTier4LineMatchVanillaAcross1200PolymorphicInputs() {
        Random rng = new Random(0x71E4_F022_2026L);

        String[] templates = {
                "mmerge $(ns):$(path) {a:$(v),b:\"$(s)\",arr:[I;$(v),2]}",
                "mpos ~$(x) ~$(y) ~$(z) ~$(yaw) ~$(pitch)",
                "mpath $(ns):st $(p) $(v)"
        };
        List<List<String>> paramNames = List.of(
                List.of("ns", "path", "v", "s"),
                List.of("x", "y", "z", "yaw", "pitch"),
                List.of("ns", "p", "v")
        );

        for (int t = 0; t < templates.length; t++) {
            String tmpl = templates[t];
            List<String> names = paramNames.get(t);
            StringTemplateParser.ParsedTemplate parsed = StringTemplateParser.parse(tmpl);
            BrigadierIncrementalMacroEngine.CompiledMacroLine<CommandSourceStack> line = ENGINE.compileLine(tmpl);

            for (int i = 0; i < 400; i++) {
                Object[] rawArgs = generateMacroArgsForTemplate(rng, t, i);
                Map<String, String> strMap = new LinkedHashMap<>();
                for (int k = 0; k < names.size(); k++) {
                    strMap.put(names.get(k), FusedMacroRuntimeHelper.stringify(rawArgs[k], UNPACKER));
                }
                String expanded = expandVanillaTemplate(parsed, names, rawArgs);

                ParseResults<CommandSourceStack> vanilla = DISP.parse(expanded, TEST_SOURCE);
                boolean vanillaOk = isVanillaCompleteParse(vanilla);

                BrigadierIncrementalMacroEngine.LineEvalResult<CommandSourceStack> packrat =
                        line.instantiateStrings(TEST_SOURCE, strMap);
                boolean packratOk = packrat != null && packrat.succeeded() && packrat.chain() != null;

                assertEquals(vanillaOk, packratOk,
                        "Incremental Packrat accept/reject mismatch on template[" + t + "] iter=" + i
                                + " expanded=[" + expanded + "]");
                if (vanillaOk) {
                    CommandContext<CommandSourceStack> vCtx = vanilla.getContext().build(expanded);
                    CommandContext<CommandSourceStack> pCtx = packrat.chain().getTopContext();
                    assertParsedContextParity(expanded, vCtx, pCtx);
                }
            }
        }
    }

    // =========================================================================
    // Parity Helpers & Generators
    // =========================================================================

    private static void assertCommandParity(String cmd, String argName) {
        ParseResults<CommandSourceStack> vanilla = DISP.parse(cmd, TEST_SOURCE);
        boolean vanillaOk = isVanillaCompleteParse(vanilla);

        ContextChain<CommandSourceStack> packrat = PROJ.parseAndMaterialize(cmd, TEST_SOURCE);
        boolean packratOk = packrat != null;

        assertEquals(vanillaOk, packratOk,
                "Packrat vs Vanilla Brigadier accept/reject mismatch for command: [" + cmd + "]"
                        + " vanillaExceptions=" + vanilla.getExceptions());

        if (vanillaOk) {
            CommandContext<CommandSourceStack> vCtx = vanilla.getContext().build(cmd);
            CommandContext<CommandSourceStack> pCtx = packrat.getTopContext();
            assertSingleArgEqual(cmd, argName, vCtx, pCtx);
        }
    }

    private static boolean isVanillaCompleteParse(ParseResults<CommandSourceStack> pr) {
        return pr.getExceptions().isEmpty()
                && !pr.getReader().canRead()
                && pr.getContext().getCommand() != null;
    }

    private static void assertParsedContextParity(
            String cmd,
            CommandContext<CommandSourceStack> vCtx,
            CommandContext<CommandSourceStack> pCtx
    ) {
        if (cmd.startsWith("mmerge ")) {
            assertSingleArgEqual(cmd, "id", vCtx, pCtx);
            assertSingleArgEqual(cmd, "nbt", vCtx, pCtx);
        } else if (cmd.startsWith("mpos ")) {
            assertSingleArgEqual(cmd, "p", vCtx, pCtx);
            assertSingleArgEqual(cmd, "r", vCtx, pCtx);
        } else if (cmd.startsWith("mpath ")) {
            assertSingleArgEqual(cmd, "id", vCtx, pCtx);
            assertSingleArgEqual(cmd, "path", vCtx, pCtx);
            assertSingleArgEqual(cmd, "val", vCtx, pCtx);
        }
    }

    private static void assertSingleArgEqual(
            String cmd,
            String argName,
            CommandContext<CommandSourceStack> vCtx,
            CommandContext<CommandSourceStack> pCtx
    ) {
        Object vVal = vCtx.getArgument(argName, Object.class);
        Object pVal = pCtx.getArgument(argName, Object.class);

        if (vVal instanceof Tag vTag && pVal instanceof Tag pTag) {
            assertEquals(vTag, pTag, "Tag mismatch for [" + cmd + "]");
        } else if (vVal instanceof NbtPathArgument.NbtPath vp && pVal instanceof NbtPathArgument.NbtPath pp) {
            assertNbtPathEqual(cmd, vp, pp);
        } else if (vVal instanceof Coordinates vc && pVal instanceof Coordinates pc) {
            Vec3 vv = vc.getPosition(TEST_SOURCE);
            Vec3 pv = pc.getPosition(TEST_SOURCE);
            assertEquals(vv.x, pv.x, 1e-9, "Coord X mismatch for [" + cmd + "]");
            assertEquals(vv.y, pv.y, 1e-9, "Coord Y mismatch for [" + cmd + "]");
            assertEquals(vv.z, pv.z, 1e-9, "Coord Z mismatch for [" + cmd + "]");
            Vec2 vr = vc.getRotation(TEST_SOURCE);
            Vec2 pr = pc.getRotation(TEST_SOURCE);
            assertEquals(vr.x, pr.x, 1e-6f, "Rot X mismatch for [" + cmd + "]");
            assertEquals(vr.y, pr.y, 1e-6f, "Rot Y mismatch for [" + cmd + "]");
            assertEquals(vc.isXRelative(), pc.isXRelative(), "Coord isXRelative mismatch for [" + cmd + "]");
            assertEquals(vc.isYRelative(), pc.isYRelative(), "Coord isYRelative mismatch for [" + cmd + "]");
            assertEquals(vc.isZRelative(), pc.isZRelative(), "Coord isZRelative mismatch for [" + cmd + "]");
        } else if (vVal instanceof MinMaxBounds.Ints vi && pVal instanceof MinMaxBounds.Ints pi) {
            assertEquals(vi.min(), pi.min(), "IntRange min mismatch for [" + cmd + "]");
            assertEquals(vi.max(), pi.max(), "IntRange max mismatch for [" + cmd + "]");
        } else if (vVal instanceof MinMaxBounds.Doubles vd && pVal instanceof MinMaxBounds.Doubles pd) {
            assertEquals(vd.min(), pd.min(), "FloatRange min mismatch for [" + cmd + "]");
            assertEquals(vd.max(), pd.max(), "FloatRange max mismatch for [" + cmd + "]");
        } else if (vVal instanceof EnumSet<?> vs && pVal instanceof EnumSet<?> ps) {
            assertEquals(vs, ps, "Swizzle mismatch for [" + cmd + "]");
        } else if (vVal instanceof FunctionArgument.Result vr && pVal instanceof FunctionArgument.Result pr) {
            assertEquals(UNPACKER.unpackResourceOrTag(vr), UNPACKER.unpackResourceOrTag(pr),
                    "FunctionArgument mismatch for [" + cmd + "]");
        } else {
            assertEquals(vVal, pVal, "Parsed arg '" + argName + "' mismatch for [" + cmd + "]");
        }
    }

    private static void assertNbtPathEqual(String cmd, NbtPathArgument.NbtPath vp, NbtPathArgument.NbtPath pp) {
        assertEquals(vp.asString(), pp.asString(), "NbtPath asString mismatch for [" + cmd + "]");

        // 1. Structural materialization check via set() on empty compounds
        CompoundTag vCreated = new CompoundTag();
        CompoundTag pCreated = new CompoundTag();
        int vSet = safeSetPath(vp, vCreated, IntTag.valueOf(77));
        int pSet = safeSetPath(pp, pCreated, IntTag.valueOf(77));
        assertEquals(vSet, pSet, "NbtPath set count mismatch for [" + cmd + "]");
        assertEquals(vCreated, pCreated, "NbtPath materialized structure mismatch for [" + cmd + "]");

        // 2. Rich nested probe matching fuzzer key/list/filter alphabet (read + remove parity)
        CompoundTag probe = buildRichNbtPathProbe();
        assertEquals(safeGetPath(vp, probe), safeGetPath(pp, probe),
                "NbtPath get mismatch on rich probe for [" + cmd + "]");
        CompoundTag vRem = probe.copy();
        CompoundTag pRem = probe.copy();
        assertEquals(vp.remove(vRem), pp.remove(pRem),
                "NbtPath remove count mismatch on rich probe for [" + cmd + "]");
        assertEquals(vRem, pRem, "NbtPath remove result mismatch on rich probe for [" + cmd + "]");
    }

    private static CompoundTag buildRichNbtPathProbe() {
        CompoundTag leaf = new CompoundTag();
        leaf.putInt("a", 1);
        leaf.putInt("count", 5);
        leaf.putInt("sub", 9);
        leaf.putInt("c", 3);
        for (int i = 0; i < 5; i++) leaf.putInt("k" + i, i + 10);
        for (int i = 0; i < 3; i++) {
            leaf.putInt("a.b" + i, i + 20);
            leaf.putInt("s" + i, i + 30);
        }

        CompoundTag stoneItem = leaf.copy();
        stoneItem.putString("id", "minecraft:stone");
        CompoundTag dirtItem = new CompoundTag();
        dirtItem.putString("id", "minecraft:dirt");
        dirtItem.putInt("a", 2);
        dirtItem.putInt("count", 8);

        ListTag aList = new ListTag();
        aList.add(stoneItem);
        aList.add(dirtItem);
        aList.add(leaf.copy());

        CompoundTag root = new CompoundTag();
        root.putInt("a", 1);
        root.putBoolean("OnGround", true);
        root.put("quoted.key", leaf.copy());
        for (int i = 0; i < 5; i++) {
            CompoundTag sub = leaf.copy();
            sub.put("b", aList.copy());
            root.put("k" + i, sub);
        }
        for (int i = 0; i < 3; i++) {
            root.put("a.b" + i, leaf.copy());
            root.put("s" + i, leaf.copy());
        }
        // Also populate list form on "a" when queried as a list via dedicated key-rich nested compound
        root.put("a", aList);
        return root;
    }

    private static int safeSetPath(NbtPathArgument.NbtPath path, CompoundTag root, Tag val) {
        try {
            return path.set(root, val);
        } catch (Exception e) {
            return -1;
        }
    }

    private static List<Tag> safeGetPath(NbtPathArgument.NbtPath path, Tag root) {
        try {
            return path.get(root);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String expandVanillaTemplate(
            StringTemplateParser.ParsedTemplate parsed,
            List<String> paramNames,
            Object[] rawArgs
    ) {
        List<String> strArgs = new ArrayList<>(rawArgs.length);
        for (Object arg : rawArgs) {
            if (arg instanceof Tag tag) {
                try {
                    strArgs.add((String) VANILLA_MACRO_STRINGIFY.invoke(null, tag));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            } else {
                strArgs.add(String.valueOf(arg));
            }
        }
        StringBuilder sb = new StringBuilder();
        List<String> segs = parsed.segments();
        List<String> vars = parsed.variables();
        for (int i = 0; i < vars.size(); i++) {
            sb.append(segs.get(i));
            int idx = paramNames.indexOf(vars.get(i));
            sb.append(idx >= 0 ? strArgs.get(idx) : "");
        }
        sb.append(segs.get(segs.size() - 1));
        return sb.toString();
    }

    private static Object[] generateMacroArgsForTemplate(Random rng, int tmplIdx, int iter) {
        boolean adversarial = (iter % 9 == 0);
        return switch (tmplIdx) {
            case 0 -> new Object[]{
                    adversarial ? (rng.nextBoolean() ? "" : "bad space") : (rng.nextBoolean() ? "demo" : "minecraft"),
                    adversarial ? (rng.nextBoolean() ? "" : "UPPER") : "st_" + rng.nextInt(5),
                    adversarial ? StringTag.valueOf("1} extra")
                            : (rng.nextBoolean() ? IntTag.valueOf(rng.nextInt(200) - 100) : DoubleTag.valueOf(rng.nextInt(50) - 25)),
                    adversarial ? StringTag.valueOf("unclosed\"") : StringTag.valueOf("val_" + rng.nextInt(20))
            };
            case 1 -> new Object[]{
                    adversarial ? StringTag.valueOf("bad") : DoubleTag.valueOf((rng.nextInt(40) - 20) * 0.25),
                    IntTag.valueOf(rng.nextInt(10) - 5),
                    FloatTag.valueOf((rng.nextInt(20) - 10) * 0.5f),
                    DoubleTag.valueOf((rng.nextInt(12) - 6) * 15.0),
                    adversarial ? StringTag.valueOf("0 extra") : DoubleTag.valueOf((rng.nextInt(6) - 3) * 10.0)
            };
            default -> new Object[]{
                    rng.nextBoolean() ? "demo" : "ns",
                    adversarial ? StringTag.valueOf("\"\"") : StringTag.valueOf(generateRandomNbtPath(rng)),
                    adversarial ? StringTag.valueOf("{broken") : (rng.nextBoolean()
                            ? IntTag.valueOf(rng.nextInt(50))
                            : DoubleTag.valueOf((rng.nextInt(100) - 50) * 0.1))
            };
        };
    }

    private static CompoundTag randomCompoundTag(Random rng, int depth) {
        CompoundTag cmp = new CompoundTag();
        int n = rng.nextInt(4);
        for (int i = 0; i < n; i++) {
            String k = "k" + i;
            switch (rng.nextInt(depth < 2 ? 7 : 5)) {
                case 0 -> cmp.putInt(k, rng.nextInt(200) - 100);
                case 1 -> cmp.putDouble(k, (rng.nextInt(100) - 50) * 0.125);
                case 2 -> cmp.putByte(k, (byte) (rng.nextInt(4) - 2));
                case 3 -> cmp.putString(k, rng.nextBoolean() ? "s" + rng.nextInt(10) : "a\"b");
                case 4 -> cmp.putIntArray(k, new int[]{rng.nextInt(10), -rng.nextInt(10)});
                case 5 -> cmp.put(k, randomCompoundTag(rng, depth + 1));
                default -> {
                    ListTag list = new ListTag();
                    list.add(IntTag.valueOf(rng.nextInt(10)));
                    list.add(IntTag.valueOf(rng.nextInt(10)));
                    cmp.put(k, list);
                }
            }
        }
        return cmp;
    }

    private static String generateRandomSnbt(Random rng, int depth) {
        if (depth >= 2 || rng.nextInt(4) == 0) {
            return switch (rng.nextInt(10)) {
                case 0 -> String.valueOf(rng.nextInt(200) - 100);
                case 1 -> (rng.nextInt(100) - 50) + "b";
                case 2 -> (rng.nextInt(100) - 50) + "s";
                case 3 -> (rng.nextInt(100) - 50) + "L";
                case 4 -> ((rng.nextInt(100) - 50) * 0.25) + "f";
                case 5 -> ((rng.nextInt(100) - 50) * 0.25) + "d";
                case 6 -> "\"str_" + rng.nextInt(10) + (rng.nextBoolean() ? "" : "\\\"q") + "\"";
                case 7 -> "'sq_" + rng.nextInt(10) + "'";
                case 8 -> "[I;" + rng.nextInt(10) + "," + (-rng.nextInt(10)) + "]";
                default -> "true";
            };
        }
        if (rng.nextInt(5) == 0) {
            // List
            int len = rng.nextInt(3);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                sb.append(rng.nextInt(20) - 10);
            }
            return sb.append(']').toString();
        }
        int entries = rng.nextInt(4);
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < entries; i++) {
            if (i > 0) sb.append(',');
            String key = switch (rng.nextInt(4)) {
                case 0 -> "k" + i;
                case 1 -> "\"q." + i + "\"";
                case 2 -> "'s." + i + "'";
                default -> "key_" + i;
            };
            sb.append(key).append(':').append(generateRandomSnbt(rng, depth + 1));
        }
        if (rng.nextInt(12) == 0) {
            // Adversarial syntax fault
            return sb.toString(); // missing '}'
        }
        return sb.append('}').toString();
    }

    private static String generateRandomNbtPath(Random rng) {
        int segs = 1 + rng.nextInt(3);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs; i++) {
            int kind = rng.nextInt(6);
            if (i > 0 && kind != 2 && kind != 3) sb.append('.');
            switch (kind) {
                case 0 -> sb.append("k").append(rng.nextInt(5));
                case 1 -> sb.append(rng.nextInt(8) == 0 ? "\"\"" : "\"a.b" + rng.nextInt(3) + "\"");
                case 2 -> sb.append(i == 0 ? "a[" : "[").append(rng.nextInt(5) - 2).append(']');
                case 3 -> sb.append(i == 0 ? "a[]" : "[]");
                case 4 -> sb.append(i == 0 ? "{a:1}" : "[{a:1}]");
                default -> sb.append("'s").append(rng.nextInt(3)).append('\'');
            }
        }
        if (rng.nextInt(10) == 0) sb.append('.');
        return sb.toString();
    }

    private static String generateRandomCoordAtom(Random rng, boolean allowLocal) {
        int kind = rng.nextInt(allowLocal ? 6 : 4);
        return switch (kind) {
            case 0 -> String.valueOf(rng.nextInt(40) - 20);
            case 1 -> String.valueOf((rng.nextInt(40) - 20) * 0.25);
            case 2 -> "~";
            case 3 -> "~" + ((rng.nextInt(20) - 10) * 0.5);
            case 4 -> "^";
            default -> "^" + ((rng.nextInt(20) - 10) * 0.5);
        };
    }

    private static String generateRandomCoord3(Random rng) {
        boolean local = rng.nextInt(4) == 0;
        if (local) {
            return "^" + (rng.nextBoolean() ? "" : ((rng.nextInt(10) - 5) * 0.5))
                    + " ^" + (rng.nextBoolean() ? "" : ((rng.nextInt(10) - 5) * 0.5))
                    + " ^" + (rng.nextBoolean() ? "" : ((rng.nextInt(10) - 5) * 0.5));
        }
        return generateRandomCoordAtom(rng, rng.nextInt(10) == 0) + " "
                + generateRandomCoordAtom(rng, false) + " "
                + generateRandomCoordAtom(rng, false);
    }

    private static String generateRandomCoord2(Random rng) {
        return generateRandomCoordAtom(rng, rng.nextInt(10) == 0) + " "
                + generateRandomCoordAtom(rng, false);
    }

    private static String generateRandomRange(Random rng) {
        boolean dbl = rng.nextBoolean();
        String a = dbl ? String.valueOf((rng.nextInt(20) - 10) * 0.5) : String.valueOf(rng.nextInt(20) - 10);
        String b = dbl ? String.valueOf((rng.nextInt(20) - 10) * 0.5) : String.valueOf(rng.nextInt(20) - 10);
        return switch (rng.nextInt(5)) {
            case 0 -> a;
            case 1 -> a + ".." + b;
            case 2 -> a + "..";
            case 3 -> ".." + b;
            default -> b + ".." + a; // possibly inverted
        };
    }

    @Test
    void mcSnbtHostOpsAndDirectExtractorsMatchLiveTagParserBitExactly() throws Exception {
        // 1. Differential parity of McSnbtHostOps.parseLeaf vs live Mojang TagParser.parseFully
        String[] leafCases = {
                "0", "-0", "1", "-1", "42", "-123456",
                "0b", "-0b", "1b", "-128b", "127b", "128b", "-129b", "200b", "1B", "1.5b",
                "0s", "-0s", "-32768s", "32767s", "32768s", "-32769s", "1S", "1.5s",
                "0l", "-0l", "0L", "-9223372036854775808L", "9223372036854775807L", "9223372036854775808L",
                "2147483647", "-2147483648", "2147483648", "-2147483649",
                "0.0", "-0.0", "0.25", "-0.25", "1.0", "0.25d", "-0.25d", "0d", "-0d", "1D", "1.0D",
                "0f", "-0f", "0.5f", "-0.5f", "1F", "123.456f", "1e39f", "1e309d",
                "true", "false", "TRUE", "False", "True", "FALSE",
                "01", "01d", "00.5", "1.", ".5", "+1", "+1.5d", "1e5", "1_000", "0x10", "0b10", "200ub",
                "NaN", "Infinity", "-Infinity", "Inf", "minecraft", "foo_bar_1", "k1", "a.b", "a-b", "a+b",
                "uuid(\"00000000-0000-0000-0000-000000000000\")", "bool(1)"
        };
        for (String leaf : leafCases) {
            com.mcfjit.ir.model.NbtValue actual = McSnbtHostOps.INSTANCE.parseLeaf(leaf);
            com.mcfjit.ir.model.NbtValue expected;
            try {
                expected = McSnbtHostOps.tagToIrNbt(NbtRuntimeOps.parseAnyTag(leaf));
            } catch (Exception ignored) {
                expected = null;
            }
            assertEquals(expected, actual, "McSnbtHostOps.parseLeaf mismatch for [" + leaf + "]");
            if (expected instanceof com.mcfjit.ir.model.NbtValue.NbtDouble ed
                    && actual instanceof com.mcfjit.ir.model.NbtValue.NbtDouble ad) {
                assertEquals(Double.doubleToRawLongBits(ed.value()), Double.doubleToRawLongBits(ad.value()),
                        "Double bit mismatch for [" + leaf + "]");
            }
            if (expected instanceof com.mcfjit.ir.model.NbtValue.NbtFloat ef
                    && actual instanceof com.mcfjit.ir.model.NbtValue.NbtFloat af) {
                assertEquals(Float.floatToRawIntBits(ef.value()), Float.floatToRawIntBits(af.value()),
                        "Float bit mismatch for [" + leaf + "]");
            }
        }

        // 2. Differential parity of McSnbtHostOps.parseQuotedString vs live Mojang TagParser.parseFully
        String[] quotedCases = {
                "\"\"", "''", "\"k1\"", "'k1'", "\"hi world!\"", "\"it's ok\"", "'say \"hi\"'",
                "\"escaped\\\"quote\"", "\"back\\\\slash\"", "\"line\\nbreak\"", "\"unicode\\u0041\"",
                "\"中文测试\"", "'日本語'", "\"a\"b\"", "\"unclosed", "\"raw\nnewline\"", "\"raw\ttab\""
        };
        for (String q : quotedCases) {
            com.mcfjit.ir.model.NbtValue actual = McSnbtHostOps.INSTANCE.parseQuotedString(q);
            com.mcfjit.ir.model.NbtValue expected;
            try {
                Tag t = NbtRuntimeOps.parseAnyTag(q);
                expected = (t instanceof StringTag st)
                        ? new com.mcfjit.ir.model.NbtValue.NbtString(NbtRuntimeOps.tagString(st)) : null;
            } catch (Exception ignored) {
                expected = null;
            }
            assertEquals(expected, actual, "McSnbtHostOps.parseQuotedString mismatch for [" + q + "]");
        }

        // 3. Differential parity of extractSuffixedNbtNumberHole & extractSnbtQuotedStringSpanUnboxed vs Vanilla MacroFunction + TagParser
        Tag[] sampleTags = {
                ByteTag.valueOf((byte) 0), ByteTag.valueOf((byte) -128), ByteTag.valueOf((byte) 127),
                ShortTag.valueOf((short) -32768), ShortTag.valueOf((short) 32767),
                IntTag.valueOf(0), IntTag.valueOf(-1), IntTag.valueOf(42), IntTag.valueOf(Integer.MAX_VALUE), IntTag.valueOf(Integer.MIN_VALUE),
                LongTag.valueOf(0L), LongTag.valueOf(Long.MAX_VALUE), LongTag.valueOf(Long.MIN_VALUE),
                FloatTag.valueOf(0.0f), FloatTag.valueOf(-0.0f), FloatTag.valueOf(0.1f), FloatTag.valueOf(0.25f),
                FloatTag.valueOf(-123.456f), FloatTag.valueOf(Float.MIN_VALUE), FloatTag.valueOf(Float.NaN), FloatTag.valueOf(Float.POSITIVE_INFINITY),
                DoubleTag.valueOf(0.0), DoubleTag.valueOf(-0.0), DoubleTag.valueOf(0.25), DoubleTag.valueOf(0.1),
                DoubleTag.valueOf(1.0), DoubleTag.valueOf(1e-16), DoubleTag.valueOf(-1e-20), DoubleTag.valueOf(1e20),
                DoubleTag.valueOf(Double.NaN), DoubleTag.valueOf(Double.NEGATIVE_INFINITY),
                StringTag.valueOf(""), StringTag.valueOf("0"), StringTag.valueOf("-0"), StringTag.valueOf("01"),
                StringTag.valueOf("42"), StringTag.valueOf("-128"), StringTag.valueOf("128"),
                StringTag.valueOf("0.25"), StringTag.valueOf("-1.5"), StringTag.valueOf("1.5f"),
                StringTag.valueOf("k1"), StringTag.valueOf("a\"b"), StringTag.valueOf("a\\b"), StringTag.valueOf("a\nb")
        };
        char[] suffixes = {'b', 's', 'l', 'f', 'd'};
        for (Tag tag : sampleTags) {
            String vanillaStr = (String) VANILLA_MACRO_STRINGIFY.invoke(null, tag);
            // Suffixed numbers: whenever direct extractor returns non-null, it MUST match Vanilla MacroFunction + TagParser bit-for-bit!
            for (char suf : suffixes) {
                com.mcfjit.ir.model.NbtValue fast =
                        FusedMacroRuntimeHelper.extractSuffixedNbtNumberHole(tag, suf, UNPACKER);
                if (fast != null) {
                    Tag vTag = NbtRuntimeOps.parseAnyTag(vanillaStr + suf);
                    com.mcfjit.ir.model.NbtValue expected = McSnbtHostOps.tagToIrNbt(vTag);
                    assertEquals(expected, fast, "Suffixed '" + suf + "' mismatch for tag=" + tag + " (str=" + vanillaStr + ")");
                    if (expected instanceof com.mcfjit.ir.model.NbtValue.NbtDouble ed) {
                        assertEquals(Double.doubleToRawLongBits(ed.value()),
                                Double.doubleToRawLongBits(((com.mcfjit.ir.model.NbtValue.NbtDouble) fast).value()),
                                "Double raw bits mismatch for tag=" + tag + suf);
                    }
                    if (expected instanceof com.mcfjit.ir.model.NbtValue.NbtFloat ef) {
                        assertEquals(Float.floatToRawIntBits(ef.value()),
                                Float.floatToRawIntBits(((com.mcfjit.ir.model.NbtValue.NbtFloat) fast).value()),
                                "Float raw bits mismatch for tag=" + tag + suf);
                    }
                }
            }
            // Quoted string interpolation: whenever direct extractor returns non-null, MUST match Vanilla MacroFunction + TagParser!
            com.mcfjit.ir.model.NbtValue qFast =
                    FusedMacroRuntimeHelper.extractSnbtQuotedStringSpanUnboxed(tag, "hi ", "!", UNPACKER);
            if (qFast != null) {
                Tag vTag = NbtRuntimeOps.parseAnyTag("\"hi " + vanillaStr + "!\"");
                assertEquals(McSnbtHostOps.tagToIrNbt(vTag), qFast,
                        "Quoted SNBT mismatch for tag=" + tag + " (str=" + vanillaStr + ")");
            }
        }
    }

    private static String generateRandomResourceId(Random rng) {
        String[] ns = {"minecraft", "demo", "", "a_b", "BAD"};
        String[] paths = {"foo", "a/b/c", "", "x.y-z_1", "bad space", "UPPER"};
        int mode = rng.nextInt(4);
        String n = ns[rng.nextInt(ns.length)];
        String p = paths[rng.nextInt(paths.length)];
        return switch (mode) {
            case 0 -> n + ":" + p;
            case 1 -> p;
            case 2 -> "#" + n + ":" + p;
            default -> ":" + p;
        };
    }
}
