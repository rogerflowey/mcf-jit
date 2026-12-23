package com.mcfjit.frontend;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mcfjit.ir.model.AnchorKind;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.SingleRedirectModifier;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java realistic Vanilla-shaped Brigadier command tree and {@link McArgUnpacker} test fixture
 * (ZERO {@code net.minecraft.*} imports).
 */
public final class TestBrigadierFixture {

    private static LiteralArgumentBuilder<TestSource> literal(String name) {
        return LiteralArgumentBuilder.literal(name);
    }

    private static <T> RequiredArgumentBuilder<TestSource, T> argument(String name, ArgumentType<T> type) {
        return RequiredArgumentBuilder.argument(name, type);
    }

    private static final SimpleCommandExceptionType ERR = new SimpleCommandExceptionType(() -> "Invalid test arg");

    // ---- Test Source & Execution Recording ----

    public static final class TestSource {
        public final String name;
        public final List<String> log;

        public TestSource(String name, List<String> log) {
            this.name = name;
            this.log = log;
        }

        public TestSource withName(String newName) {
            return new TestSource(newName, log);
        }
    }

    // ---- Mock Vanilla Domain Objects (Parsed by Test ArgumentTypes) ----

    public record TestCoords(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local) {
        public CoordExpr toIr() {
            return new CoordExpr(comp(x, relX, local), comp(y, relY, local), comp(z, relZ, local));
        }
        private static CoordExpr.CoordComponent comp(double v, boolean rel, boolean loc) {
            if (loc) return CoordExpr.CoordComponent.local(v);
            return rel ? CoordExpr.CoordComponent.relative(v) : CoordExpr.CoordComponent.absolute(v);
        }
    }

    public record TestVec2(double x, boolean relX, double z, boolean relZ) {}

    public record TestRot(float yaw, boolean relYaw, float pitch, boolean relPitch) {
        public RotExpr toIr() {
            return new RotExpr(
                    relYaw ? RotExpr.RotComponent.relative(yaw) : RotExpr.RotComponent.absolute(yaw),
                    relPitch ? RotExpr.RotComponent.relative(pitch) : RotExpr.RotComponent.absolute(pitch)
            );
        }
    }

    public record TestSelector(SelectorPlan plan) {}
    public record TestScoreHolder(ScoreHolder holder) {}
    public record TestNbtPath(CompiledPath path) {}
    public record TestResRef(ResourceId id, boolean isTag) {}
    public record TestSwizzle(int mask) {}
    public record TestScoreOp(ScoreArithKind kind) {}
    public record TestUnknownValue(String text) {}
    public record FakeLootCondition(String label) {}
    public record TestPredicateRef(ResourceId namedId, JsonElement json, FakeLootCondition liveCondition) {}

    /** Simulated Vanilla Tag wrapper for testing zero-parse numeric/compound direct binding. */
    public sealed interface TestTag permits TestNumTag, TestStrTag, TestCompoundTag {}
    public record TestNumTag(Number value) implements TestTag {}
    public record TestStrTag(String value) implements TestTag {}
    public static final class TestCompoundTag implements TestTag {
        public final Map<String, Object> entries;
        public TestCompoundTag(Map<String, Object> entries) {
            this.entries = new LinkedHashMap<>(entries);
        }
        public TestCompoundTag copy() {
            return new TestCompoundTag(entries);
        }
        @Override public String toString() {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (var e : entries.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            return sb.append('}').toString();
        }
        @Override public boolean equals(Object o) {
            return this == o || (o instanceof TestCompoundTag other && entries.equals(other.entries));
        }
        @Override public int hashCode() { return entries.hashCode(); }
    }

    // ---- Custom Test ArgumentTypes (Matching Vanilla MC Parsing Semantics) ----

    public static final class TestCoordsArg implements ArgumentType<TestCoords> {
        public final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public TestCoords parse(StringReader r) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            double[] vals = new double[3];
            boolean[] rels = new boolean[3];
            boolean[] locs = new boolean[3];
            for (int i = 0; i < 3; i++) {
                if (i > 0) {
                    if (!r.canRead() || r.peek() != ' ') throw ERR.createWithContext(r);
                    r.skip();
                }
                if (!r.canRead()) throw ERR.createWithContext(r);
                if (r.peek() == '~') {
                    r.skip();
                    rels[i] = true;
                    vals[i] = (r.canRead() && r.peek() != ' ') ? r.readDouble() : 0.0;
                } else if (r.peek() == '^') {
                    r.skip();
                    locs[i] = true;
                    vals[i] = (r.canRead() && r.peek() != ' ') ? r.readDouble() : 0.0;
                } else {
                    vals[i] = r.readDouble();
                }
            }
            boolean anyLoc = locs[0] || locs[1] || locs[2];
            boolean allLoc = locs[0] && locs[1] && locs[2];
            if (anyLoc && !allLoc) throw ERR.createWithContext(r);
            return new TestCoords(vals[0], rels[0], vals[1], rels[1], vals[2], rels[2], allLoc);
        }
    }

    public static final class TestRotArg implements ArgumentType<TestRot> {
        public final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public TestRot parse(StringReader r) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            float[] vals = new float[2];
            boolean[] rels = new boolean[2];
            for (int i = 0; i < 2; i++) {
                if (i > 0) {
                    if (!r.canRead() || r.peek() != ' ') throw ERR.createWithContext(r);
                    r.skip();
                }
                if (!r.canRead()) throw ERR.createWithContext(r);
                if (r.peek() == '~') {
                    r.skip();
                    rels[i] = true;
                    vals[i] = (r.canRead() && r.peek() != ' ') ? r.readFloat() : 0.0f;
                } else {
                    vals[i] = r.readFloat();
                }
            }
            return new TestRot(vals[0], rels[0], vals[1], rels[1]);
        }
    }

    public static final class TestVec2Arg implements ArgumentType<TestVec2> {
        @Override
        public TestVec2 parse(StringReader r) throws CommandSyntaxException {
            double[] vals = new double[2];
            boolean[] rels = new boolean[2];
            for (int i = 0; i < 2; i++) {
                if (i > 0) {
                    if (!r.canRead() || r.peek() != ' ') throw ERR.createWithContext(r);
                    r.skip();
                }
                if (!r.canRead()) throw ERR.createWithContext(r);
                if (r.peek() == '~') {
                    r.skip();
                    rels[i] = true;
                    vals[i] = (r.canRead() && r.peek() != ' ') ? r.readDouble() : 0.0;
                } else {
                    vals[i] = r.readDouble();
                }
            }
            return new TestVec2(vals[0], rels[0], vals[1], rels[1]);
        }
    }

    public static final class TestEntityArg implements ArgumentType<TestSelector> {
        @Override
        public TestSelector parse(StringReader r) throws CommandSyntaxException {
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            if (!tok.startsWith("@") && !isValidEntityName(tok)) throw ERR.createWithContext(r);
            try {
                return new TestSelector(SelectorPlan.parse(tok));
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestScoreHolderArg implements ArgumentType<TestScoreHolder> {
        @Override
        public TestScoreHolder parse(StringReader r) throws CommandSyntaxException {
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                return new TestScoreHolder(ScoreHolder.parse(tok));
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestIntRangeArg implements ArgumentType<ScoreRange> {
        @Override
        public ScoreRange parse(StringReader r) throws CommandSyntaxException {
            String tok = readWordNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                return ScoreRange.parse(tok);
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestNbtArg implements ArgumentType<NbtValue> {
        public final AtomicInteger parseCalls = new AtomicInteger();
        @Override
        public NbtValue parse(StringReader r) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                return NbtValue.parseSnbt(tok);
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestCompoundOnlyArg implements ArgumentType<Object> {
        public final AtomicInteger parseCalls = new AtomicInteger();
        @Override
        public Object parse(StringReader r) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            if (!r.canRead() || r.peek() != '{') throw ERR.createWithContext(r);
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                NbtValue v = NbtValue.parseSnbt(tok);
                if (!(v instanceof NbtValue.NbtCompound)) throw ERR.createWithContext(r);
                return v;
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestNbtPathArg implements ArgumentType<TestNbtPath> {
        @Override
        public TestNbtPath parse(StringReader r) throws CommandSyntaxException {
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            // Reject pure integers so optional path before start/end ints works cleanly in `data modify ... string`
            if (tok.chars().allMatch(c -> c == '-' || (c >= '0' && c <= '9'))) {
                throw ERR.createWithContext(r);
            }
            try {
                return new TestNbtPath(CompiledPath.parse(tok));
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestBlockArg implements ArgumentType<BlockMatcher> {
        @Override
        public BlockMatcher parse(StringReader r) throws CommandSyntaxException {
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                return BlockMatcher.parse(tok);
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestResourceArg implements ArgumentType<TestResRef> {
        @Override
        public TestResRef parse(StringReader r) throws CommandSyntaxException {
            String tok = readWordNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            boolean isTag = tok.startsWith("#");
            try {
                return new TestResRef(ResourceId.parse(tok), isTag);
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestSwizzleArg implements ArgumentType<TestSwizzle> {
        @Override
        public TestSwizzle parse(StringReader r) throws CommandSyntaxException {
            String tok = readWordNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            try {
                return new TestSwizzle(StateLoc.parseAlignMask(tok));
            } catch (RuntimeException ex) {
                throw ERR.createWithContext(r);
            }
        }
    }

    public static final class TestScoreOpArg implements ArgumentType<TestScoreOp> {
        @Override
        public TestScoreOp parse(StringReader r) throws CommandSyntaxException {
            String tok = readWordNonSpace(r);
            ScoreArithKind kind = switch (tok) {
                case "=" -> ScoreArithKind.ASSIGN;
                case "+=" -> ScoreArithKind.ADD;
                case "-=" -> ScoreArithKind.SUB;
                case "*=" -> ScoreArithKind.MUL;
                case "/=" -> ScoreArithKind.DIV;
                case "%=" -> ScoreArithKind.MOD;
                case "<" -> ScoreArithKind.MIN;
                case ">" -> ScoreArithKind.MAX;
                case "><" -> ScoreArithKind.SWAP;
                default -> null;
            };
            if (kind == null) throw ERR.createWithContext(r);
            return new TestScoreOp(kind);
        }
    }

    public static final class TestPredicateArg implements ArgumentType<TestPredicateRef> {
        @Override
        public TestPredicateRef parse(StringReader r) throws CommandSyntaxException {
            String tok = readBalancedNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            if (tok.startsWith("{") || tok.startsWith("[")) {
                try {
                    JsonElement el = JsonParser.parseString(tok);
                    return new TestPredicateRef(null, el, new FakeLootCondition("inline:" + tok));
                } catch (RuntimeException ex) {
                    throw ERR.createWithContext(r);
                }
            }
            return new TestPredicateRef(ResourceId.parse(tok), null, null);
        }
    }

    public static final class TestUnknownModArg implements ArgumentType<TestUnknownValue> {
        public final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public TestUnknownValue parse(StringReader r) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            String tok = readWordNonSpace(r);
            if (tok.isEmpty() || tok.contains("$(")) throw ERR.createWithContext(r);
            return new TestUnknownValue(tok);
        }
    }

    // ---- Test McArgUnpacker Implementation ----

    public static final class TestMcArgUnpacker implements McArgUnpacker {
        public final AtomicInteger makeVec3Calls = new AtomicInteger();
        public final AtomicInteger makeVec2Calls = new AtomicInteger();
        public final AtomicInteger makeRotCalls = new AtomicInteger();
        public final AtomicInteger copyCompoundCalls = new AtomicInteger();
        public final AtomicInteger decodeResidualCalls = new AtomicInteger();

        @Override
        public ArgSpanKind classifyArgumentType(ArgumentType<?> type) {
            if (type instanceof TestCoordsArg) return ArgSpanKind.VEC3_OR_BLOCKPOS;
            if (type instanceof TestRotArg || type instanceof TestVec2Arg) return ArgSpanKind.VEC2_OR_ROT;
            if (type instanceof TestEntityArg) return ArgSpanKind.ENTITY_SELECTOR;
            if (type instanceof TestNbtArg || type instanceof TestCompoundOnlyArg || type instanceof TestPredicateArg) {
                return ArgSpanKind.COMPOUND_OR_NBT;
            }
            if (type instanceof TestNbtPathArg) return ArgSpanKind.NBT_PATH;
            if (type instanceof TestBlockArg) return ArgSpanKind.BLOCK_OR_ITEM;
            if (type instanceof TestScoreHolderArg || type instanceof TestIntRangeArg
                    || type instanceof TestResourceArg || type instanceof TestSwizzleArg
                    || type instanceof TestScoreOpArg) {
                return ArgSpanKind.SCALAR_SINGLE_WORD;
            }
            if (type instanceof TestUnknownModArg) return ArgSpanKind.UNKNOWN;
            return ArgSpanKind.UNKNOWN;
        }

        @Override
        public boolean isCoordinatesArgumentType(ArgumentType<?> type) {
            return type instanceof TestCoordsArg;
        }

        @Override
        public boolean isRotationArgumentType(ArgumentType<?> type) {
            return type instanceof TestRotArg;
        }

        @Override
        public boolean isCompoundTagOnlyType(ArgumentType<?> type) {
            return type instanceof TestCompoundOnlyArg;
        }

        @Override
        public boolean isScoreHolderArgumentType(ArgumentType<?> type) {
            return type instanceof TestScoreHolderArg;
        }

        @Override
        public CoordExpr unpackCoordinates(Object argValue) {
            return argValue instanceof TestCoords c ? c.toIr() : null;
        }

        @Override
        public RotExpr unpackRotation(Object argValue) {
            return argValue instanceof TestRot r ? r.toIr() : null;
        }

        @Override
        public SelectorPlan unpackEntitySelector(Object argValue) {
            return argValue instanceof TestSelector s ? s.plan() : null;
        }

        @Override
        public ScoreHolder unpackScoreHolders(Object argValue) {
            return argValue instanceof TestScoreHolder h ? h.holder() : null;
        }

        @Override
        public ScoreRange unpackIntRange(Object argValue) {
            return argValue instanceof ScoreRange sr ? sr : null;
        }

        @Override
        public NbtValue unpackNbtTag(Object argValue) {
            if (argValue instanceof NbtValue nv) return nv;
            if (argValue instanceof TestCompoundTag ct) {
                NbtValue.NbtCompound out = new NbtValue.NbtCompound();
                for (var e : ct.entries.entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof Integer i) out.put(e.getKey(), new NbtValue.NbtInt(i));
                    else if (v instanceof Double d) out.put(e.getKey(), new NbtValue.NbtDouble(d));
                    else if (v instanceof Float f) out.put(e.getKey(), new NbtValue.NbtFloat(f));
                    else out.put(e.getKey(), new NbtValue.NbtString(String.valueOf(v)));
                }
                return out;
            }
            return null;
        }

        @Override
        public CompiledPath unpackNbtPath(Object argValue) {
            return argValue instanceof TestNbtPath p ? p.path() : null;
        }

        @Override
        public BlockMatcher unpackBlockMatcher(Object argValue) {
            return argValue instanceof BlockMatcher bm ? bm : null;
        }

        @Override
        public ResourceId unpackResourceId(Object argValue) {
            if (argValue instanceof TestResRef rr && !rr.isTag()) return rr.id();
            if (argValue instanceof ResourceId id) return id;
            return null;
        }

        @Override
        public ResourceRef unpackResourceOrTag(Object argValue) {
            if (argValue instanceof TestResRef rr) return new ResourceRef(rr.id(), rr.isTag());
            return McArgUnpacker.super.unpackResourceOrTag(argValue);
        }

        @Override
        public int unpackSwizzle(Object argValue) {
            return argValue instanceof TestSwizzle sw ? sw.mask() : -1;
        }

        @Override
        public ScoreArithKind unpackScoreOp(Object argValue) {
            return argValue instanceof TestScoreOp op ? op.kind() : null;
        }

        @Override
        public PredicatePayload unpackPredicateToJson(Object argValue) {
            if (argValue instanceof TestPredicateRef pr) {
                return new PredicatePayload(pr.namedId(), pr.json(), pr.liveCondition());
            }
            return null;
        }

        @Override
        public Object decodeResidualPredicate(JsonElement residualJson) {
            decodeResidualCalls.incrementAndGet();
            return new FakeLootCondition("decoded:" + residualJson.toString());
        }

        @Override
        public Object makeVec3Coordinates(double x, boolean relX, double y, boolean relY, double z, boolean relZ, boolean local) {
            makeVec3Calls.incrementAndGet();
            return new TestCoords(x, relX, y, relY, z, relZ, local);
        }

        @Override
        public Object makeVec2Coordinates(double x, boolean relX, double z, boolean relZ) {
            makeVec2Calls.incrementAndGet();
            return new TestVec2(x, relX, z, relZ);
        }

        @Override
        public Object makeRotation(float yaw, boolean relYaw, float pitch, boolean relPitch) {
            makeRotCalls.incrementAndGet();
            return new TestRot(yaw, relYaw, pitch, relPitch);
        }

        @Override
        public Number unwrapNumericTag(Object nbtTag) {
            if (nbtTag instanceof Number n) return n;
            if (nbtTag instanceof TestNumTag t) return t.value();
            return null;
        }

        @Override
        public String unwrapStringTag(Object nbtTag) {
            if (nbtTag instanceof String s) return s;
            if (nbtTag instanceof TestStrTag t) return t.value();
            return null;
        }

        @Override
        public Object copyCompoundTag(Object nbtTag) {
            if (nbtTag instanceof TestCompoundTag ct) {
                copyCompoundCalls.incrementAndGet();
                return ct.copy();
            }
            return null;
        }

        @Override
        public String stringifyVanillaTag(Object nbtTag) {
            if (nbtTag instanceof TestStrTag st) return st.value();
            if (nbtTag instanceof TestNumTag nt) return String.valueOf(nt.value());
            if (nbtTag instanceof TestCompoundTag ct) return ct.toString();
            return String.valueOf(nbtTag);
        }
    }

    // ---- Shared Realistic Dispatcher Builder ----

    public final CommandDispatcher<TestSource> dispatcher = new CommandDispatcher<>();
    public final TestMcArgUnpacker unpacker = new TestMcArgUnpacker();
    public final TestCoordsArg coordsArg = new TestCoordsArg();
    public final TestRotArg rotArg = new TestRotArg();
    public final TestCompoundOnlyArg compoundArg = new TestCompoundOnlyArg();
    public final TestNbtArg nbtArg = new TestNbtArg();
    public final TestUnknownModArg unknownModArg = new TestUnknownModArg();

    public TestBrigadierFixture() {
        registerAll();
    }

    public ContextChain<TestSource> parsePlain(String cmd) throws CommandSyntaxException {
        var parsed = dispatcher.parse(cmd, new TestSource("compile", new ArrayList<>()));
        if (!parsed.getExceptions().isEmpty() || parsed.getReader().canRead()) {
            throw new IllegalArgumentException("Failed to parse plain command: " + cmd + " -> " + parsed.getExceptions());
        }
        return ContextChain.tryFlatten(parsed.getContext().build(cmd))
                .orElseThrow(() -> new IllegalArgumentException("Not executable: " + cmd));
    }

    private void registerAll() {
        Command<TestSource> noop = ctx -> {
            ctx.getSource().log.add("exec:" + ctx.getSource().name + ":" + ctx.getInput());
            return 1;
        };

        // 1. scoreboard players ...
        dispatcher.register(literal("scoreboard")
                .then(literal("players")
                        .then(literal("set")
                                .then(argument("targets", new TestScoreHolderArg())
                                        .then(argument("objective", StringArgumentType.word())
                                                .then(argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            String obj = StringArgumentType.getString(ctx, "objective");
                                                            TestScoreHolder h = ctx.getArgument("targets", TestScoreHolder.class);
                                                            ctx.getSource().log.add("sb:set:" + h.holder() + ":" + obj + "=" + val);
                                                            return val;
                                                        })))))
                        .then(literal("add")
                                .then(argument("targets", new TestScoreHolderArg())
                                        .then(argument("objective", StringArgumentType.word())
                                                .then(argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            ctx.getSource().log.add("sb:add:" + val);
                                                            return val;
                                                        })))))
                        .then(literal("remove")
                                .then(argument("targets", new TestScoreHolderArg())
                                        .then(argument("objective", StringArgumentType.word())
                                                .then(argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            ctx.getSource().log.add("sb:remove:" + val);
                                                            return val;
                                                        })))))
                        .then(literal("get")
                                .then(argument("target", new TestScoreHolderArg())
                                        .then(argument("objective", StringArgumentType.word()).executes(noop))))
                        .then(literal("enable")
                                .then(argument("targets", new TestScoreHolderArg())
                                        .then(argument("objective", StringArgumentType.word()).executes(noop))))
                        .then(literal("reset")
                                .then(argument("targets", new TestScoreHolderArg()).executes(noop)
                                        .then(argument("objective", StringArgumentType.word()).executes(noop))))
                        .then(literal("operation")
                                .then(argument("targets", new TestScoreHolderArg())
                                        .then(argument("targetObjective", StringArgumentType.word())
                                                .then(argument("operation", new TestScoreOpArg())
                                                        .then(argument("source", new TestScoreHolderArg())
                                                                .then(argument("sourceObjective", StringArgumentType.word()).executes(noop)))))))))
        ;

        // 2. tag <targets> (add|remove|list)
        dispatcher.register(literal("tag")
                .then(argument("targets", new TestEntityArg())
                        .then(literal("add").then(argument("name", StringArgumentType.word()).executes(noop)))
                        .then(literal("remove").then(argument("name", StringArgumentType.word()).executes(noop)))
                        .then(literal("list").executes(noop))));

        // 2b. kill [<targets>]
        dispatcher.register(literal("kill")
                .executes(noop)
                .then(argument("targets", new TestEntityArg()).executes(noop)));

        // 3. teleport / tp
        LiteralCommandNode<TestSource> tpNode = dispatcher.register(literal("teleport")
                .then(argument("location", coordsArg).executes(ctx -> {
                    TestCoords c = ctx.getArgument("location", TestCoords.class);
                    ctx.getSource().log.add("tp:self:" + c);
                    return 1;
                }))
                .then(argument("destination", new TestEntityArg()).executes(noop))
                .then(argument("targets", new TestEntityArg())
                        .then(argument("location", coordsArg)
                                .executes(ctx -> {
                                    TestCoords c = ctx.getArgument("location", TestCoords.class);
                                    TestSelector s = ctx.getArgument("targets", TestSelector.class);
                                    ctx.getSource().log.add("tp:" + s.plan().rawSelector() + ":" + c);
                                    return 1;
                                })
                                .then(argument("rotation", rotArg).executes(ctx -> {
                                    TestCoords c = ctx.getArgument("location", TestCoords.class);
                                    TestRot r = ctx.getArgument("rotation", TestRot.class);
                                    ctx.getSource().log.add("tp_rot:" + c + ":" + r);
                                    return 1;
                                }))
                                .then(literal("facing")
                                        .then(argument("facingLocation", coordsArg).executes(noop))
                                        .then(literal("entity")
                                                .then(argument("facingEntity", new TestEntityArg()).executes(noop)
                                                        .then(literal("eyes").executes(noop))
                                                        .then(literal("feet").executes(noop))))))
                        .then(argument("destination", new TestEntityArg()).executes(noop))));
        dispatcher.register(literal("tp").redirect(tpNode));

        // 4. rotate
        dispatcher.register(literal("rotate")
                .then(argument("target", new TestEntityArg())
                        .then(argument("rotation", rotArg).executes(ctx -> {
                            TestRot r = ctx.getArgument("rotation", TestRot.class);
                            ctx.getSource().log.add("rot:" + r);
                            return 1;
                        }))
                        .then(literal("facing")
                                .then(argument("facingLocation", coordsArg).executes(noop))
                                .then(literal("entity")
                                        .then(argument("facingEntity", new TestEntityArg()).executes(noop)
                                                .then(literal("eyes").executes(noop))
                                                .then(literal("feet").executes(noop)))))));

        // 5. data (get|remove|merge|modify) for storage|entity|block (+ MC 26.4 `compute` fail-closed test)
        dispatcher.register(literal("data")
                .then(literal("get")
                        .then(literal("storage").then(argument("target", new TestResourceArg()).executes(noop)
                                .then(argument("path", new TestNbtPathArg()).executes(noop)
                                        .then(argument("scale", DoubleArgumentType.doubleArg()).executes(noop)))))
                        .then(literal("entity").then(argument("target", new TestEntityArg()).executes(noop)
                                .then(argument("path", new TestNbtPathArg()).executes(noop)
                                        .then(argument("scale", DoubleArgumentType.doubleArg()).executes(noop)))))
                        .then(literal("block").then(argument("targetPos", coordsArg).executes(noop)
                                .then(argument("path", new TestNbtPathArg()).executes(noop)
                                        .then(argument("scale", DoubleArgumentType.doubleArg()).executes(noop))))))
                .then(literal("remove")
                        .then(literal("storage").then(argument("target", new TestResourceArg())
                                .then(argument("path", new TestNbtPathArg()).executes(noop))))
                        .then(literal("entity").then(argument("target", new TestEntityArg())
                                .then(argument("path", new TestNbtPathArg()).executes(noop))))
                        .then(literal("block").then(argument("targetPos", coordsArg)
                                .then(argument("path", new TestNbtPathArg()).executes(noop)))))
                .then(literal("merge")
                        .then(literal("storage").then(argument("target", new TestResourceArg())
                                .then(argument("nbt", compoundArg).executes(ctx -> {
                                    Object nbt = ctx.getArgument("nbt", Object.class);
                                    ctx.getSource().log.add("data:merge:" + nbt);
                                    return 1;
                                }))))
                        .then(literal("entity").then(argument("target", new TestEntityArg())
                                .then(argument("nbt", compoundArg).executes(noop))))
                        .then(literal("block").then(argument("targetPos", coordsArg)
                                .then(argument("nbt", compoundArg).executes(noop)))))
                .then(literal("modify")
                        .then(literal("storage").then(argument("target", new TestResourceArg())
                                .then(argument("targetPath", new TestNbtPathArg())
                                        .then(buildModifyModes(noop)))))
                        .then(literal("entity").then(argument("target", new TestEntityArg())
                                .then(argument("targetPath", new TestNbtPathArg())
                                        .then(buildModifyModes(noop)))))
                        .then(literal("block").then(argument("targetPos", coordsArg)
                                .then(argument("targetPath", new TestNbtPathArg())
                                        .then(buildModifyModes(noop)))))));

        // 6. function
        dispatcher.register(literal("function")
                .then(argument("name", new TestResourceArg()).executes(noop)
                        .then(argument("arguments", compoundArg).executes(ctx -> {
                            ctx.getSource().log.add("fn:args:" + ctx.getArgument("arguments", Object.class));
                            return 1;
                        }))
                        .then(literal("with")
                                .then(literal("storage").then(argument("source", new TestResourceArg()).executes(noop)
                                        .then(argument("path", new TestNbtPathArg()).executes(noop))))
                                .then(literal("entity").then(argument("source", new TestEntityArg()).executes(noop)
                                        .then(argument("path", new TestNbtPathArg()).executes(noop))))
                                .then(literal("block").then(argument("sourcePos", coordsArg).executes(noop)
                                        .then(argument("path", new TestNbtPathArg()).executes(noop)))))));

        // 7. return (<value> | fail | run -> root)
        dispatcher.register(literal("return")
                .then(argument("value", IntegerArgumentType.integer()).executes(noop))
                .then(literal("fail").executes(noop))
                .then(literal("run").redirect(dispatcher.getRoot())));

        // 8. time (query daytime|gametime|day + MC 26.4 `of <clock> query`)
        dispatcher.register(literal("time")
                .then(literal("query")
                        .then(literal("daytime").executes(noop))
                        .then(literal("gametime").executes(noop))
                        .then(literal("day").executes(noop)))
                .then(literal("of").then(argument("clock", new TestResourceArg())
                        .then(literal("query").then(literal("daytime").executes(noop))))));

        // 9. random
        dispatcher.register(literal("random")
                .then(literal("value").then(argument("range", new TestIntRangeArg()).executes(noop)
                        .then(argument("sequence", new TestResourceArg()).executes(noop))))
                .then(literal("roll").then(argument("range", new TestIntRangeArg()).executes(noop)
                        .then(argument("sequence", new TestResourceArg()).executes(noop)))));

        // 10. item replace entity
        dispatcher.register(literal("item")
                .then(literal("replace")
                        .then(literal("entity")
                                .then(argument("targets", new TestEntityArg())
                                        .then(argument("slot", StringArgumentType.word())
                                                .then(literal("with")
                                                        .then(argument("item", new TestBlockArg()).executes(noop)
                                                                .then(argument("count", IntegerArgumentType.integer(1, 99)).executes(noop)))))))));

        // 11. Non-hot Vanilla & Modded commands
        dispatcher.register(literal("setblock")
                .then(argument("pos", coordsArg)
                        .then(argument("block", new TestBlockArg()).executes(noop)
                                .then(literal("replace").executes(noop).then(literal("strict").executes(noop)))
                                .then(literal("destroy").executes(noop))
                                .then(literal("keep").executes(noop)))));

        dispatcher.register(literal("particle")
                .then(argument("name", new TestResourceArg())
                        .then(argument("pos", coordsArg)
                                .then(argument("delta", coordsArg)
                                        .then(argument("speed", FloatArgumentType.floatArg(0.0f))
                                                .then(argument("count", IntegerArgumentType.integer(0)).executes(ctx -> {
                                                    ctx.getSource().log.add("particle:" + ctx.getArgument("pos", TestCoords.class)
                                                            + ":count=" + IntegerArgumentType.getInteger(ctx, "count"));
                                                    return 1;
                                                })))))));

        dispatcher.register(literal("say")
                .then(argument("message", StringArgumentType.greedyString()).executes(ctx -> {
                    String msg = StringArgumentType.getString(ctx, "message");
                    ctx.getSource().log.add("say:" + ctx.getSource().name + ":" + msg);
                    return 1;
                })));

        dispatcher.register(literal("summon")
                .then(argument("entity", new TestResourceArg()).executes(noop)
                        .then(argument("pos", coordsArg).executes(noop)
                                .then(argument("nbt", compoundArg).executes(noop)))));

        dispatcher.register(literal("scalar_test")
                .then(argument("i", IntegerArgumentType.integer(0, 100))
                        .then(argument("l", LongArgumentType.longArg(-10L, 1000L))
                                .then(argument("d", DoubleArgumentType.doubleArg(-50.0, 50.0))
                                        .then(argument("f", FloatArgumentType.floatArg(0.0f, 10.0f))
                                                .then(argument("b", BoolArgumentType.bool())
                                                        .then(argument("w", StringArgumentType.word())
                                                                .then(argument("q", StringArgumentType.string()).executes(ctx -> {
                                                                    ctx.getSource().log.add(
                                                                            IntegerArgumentType.getInteger(ctx, "i") + ","
                                                                                    + LongArgumentType.getLong(ctx, "l") + ","
                                                                                    + DoubleArgumentType.getDouble(ctx, "d") + ","
                                                                                    + FloatArgumentType.getFloat(ctx, "f") + ","
                                                                                    + BoolArgumentType.getBool(ctx, "b") + ","
                                                                                    + StringArgumentType.getString(ctx, "w") + ","
                                                                                    + StringArgumentType.getString(ctx, "q"));
                                                                    return 1;
                                                                })))))))));

        dispatcher.register(literal("vec2_cmd")
                .then(argument("pos2", new TestVec2Arg()).executes(ctx -> {
                    ctx.getSource().log.add("vec2:" + ctx.getArgument("pos2", TestVec2.class));
                    return 1;
                })));

        dispatcher.register(literal("modcmd")
                .then(argument("custom", unknownModArg)
                        .then(argument("val", IntegerArgumentType.integer()).executes(ctx -> {
                            ctx.getSource().log.add("modcmd:" + ctx.getArgument("custom", TestUnknownValue.class).text()
                                    + ":" + IntegerArgumentType.getInteger(ctx, "val"));
                            return 1;
                        }))));

        dispatcher.register(literal("mymod:zap")
                .then(argument("targets", new TestEntityArg()).executes(noop)));

        dispatcher.register(literal("ambig")
                .then(argument("as_int", IntegerArgumentType.integer()).executes(noop))
                .then(argument("as_word", StringArgumentType.word()).executes(noop)));

        // 12. execute (full modifier, conditional, store, and run redirect graph)
        registerExecute(noop);
    }

    private LiteralArgumentBuilder<TestSource> buildModifyModes(Command<TestSource> noop) {
        return literal("set")
                .then(literal("value").then(argument("value", nbtArg).executes(ctx -> {
                    ctx.getSource().log.add("data:set:" + ctx.getArgument("targetPath", TestNbtPath.class).path().rawPath()
                            + "=" + ctx.getArgument("value", NbtValue.class));
                    return 1;
                })))
                .then(literal("from")
                        .then(literal("storage").then(argument("source", new TestResourceArg()).executes(noop)
                                .then(argument("sourcePath", new TestNbtPathArg()).executes(noop))))
                        .then(literal("entity").then(argument("source", new TestEntityArg()).executes(noop)
                                .then(argument("sourcePath", new TestNbtPathArg()).executes(noop))))
                        .then(literal("block").then(argument("sourcePos", coordsArg).executes(noop)
                                .then(argument("sourcePath", new TestNbtPathArg()).executes(noop)))))
                .then(literal("string")
                        .then(literal("storage").then(argument("source", new TestResourceArg()).executes(noop)
                                .then(argument("sourcePath", new TestNbtPathArg()).executes(noop)
                                        .then(argument("start", IntegerArgumentType.integer()).executes(noop)
                                                .then(argument("end", IntegerArgumentType.integer()).executes(noop))))
                                .then(argument("start", IntegerArgumentType.integer()).executes(noop)
                                        .then(argument("end", IntegerArgumentType.integer()).executes(noop))))))
                .then(literal("compute").then(argument("expr", StringArgumentType.word()).executes(noop)));
    }

    private void registerExecute(Command<TestSource> noop) {
        LiteralCommandNode<TestSource> execRoot = dispatcher.register(literal("execute"));
        RedirectModifier<TestSource> asFork = ctx -> {
            TestSelector sel = ctx.getArgument("targets", TestSelector.class);
            TestSource src = ctx.getSource();
            return List.of(src.withName(sel.plan().rawSelector() + "#1"), src.withName(sel.plan().rawSelector() + "#2"));
        };
        RedirectModifier<TestSource> passFork = ctx -> List.of(ctx.getSource());
        SingleRedirectModifier<TestSource> passMod = CommandContext::getSource;

        dispatcher.register(literal("execute")
                .then(literal("run").redirect(dispatcher.getRoot()))
                .then(literal("as").then(argument("targets", new TestEntityArg()).fork(execRoot, asFork)))
                .then(literal("at").then(argument("targets", new TestEntityArg()).fork(execRoot, passFork)))
                .then(literal("positioned")
                        .then(argument("pos", coordsArg).redirect(execRoot, passMod))
                        .then(literal("as").then(argument("targets", new TestEntityArg()).fork(execRoot, passFork)))
                        .then(literal("over").then(literal("motion_blocking").redirect(execRoot, passMod))))
                .then(literal("rotated")
                        .then(argument("rot", rotArg).redirect(execRoot, passMod))
                        .then(literal("as").then(argument("targets", new TestEntityArg()).fork(execRoot, passFork))))
                .then(literal("facing")
                        .then(argument("pos", coordsArg).redirect(execRoot, passMod))
                        .then(literal("entity").then(argument("targets", new TestEntityArg())
                                .then(literal("eyes").fork(execRoot, passFork))
                                .then(literal("feet").fork(execRoot, passFork)))))
                .then(literal("align").then(argument("axes", new TestSwizzleArg()).redirect(execRoot, passMod)))
                .then(literal("anchored")
                        .then(literal("eyes").redirect(execRoot, passMod))
                        .then(literal("feet").redirect(execRoot, passMod)))
                .then(literal("in").then(argument("dimension", new TestResourceArg()).redirect(execRoot, passMod)))
                .then(literal("on")
                        .then(literal("vehicle").redirect(execRoot, passMod))
                        .then(literal("passengers").fork(execRoot, passFork))
                        .then(literal("attacker").redirect(execRoot, passMod)))
                .then(literal("summon").then(argument("entity", new TestResourceArg()).redirect(execRoot, passMod)))
                .then(buildConditional(execRoot, "if", noop, passFork))
                .then(buildConditional(execRoot, "unless", noop, passFork))
                .then(literal("store")
                        .then(buildStoreMode(execRoot, "result", passMod))
                        .then(buildStoreMode(execRoot, "success", passMod))));
    }

    private LiteralArgumentBuilder<TestSource> buildConditional(
            LiteralCommandNode<TestSource> execRoot,
            String lit,
            Command<TestSource> noop,
            RedirectModifier<TestSource> passMod
    ) {
        return literal(lit)
                .then(literal("score")
                        .then(argument("target", new TestScoreHolderArg())
                                .then(argument("targetObjective", StringArgumentType.word())
                                        .then(literal("matches").then(argument("range", new TestIntRangeArg()).fork(execRoot, passMod).executes(noop)))
                                        .then(literal("=").then(argument("source", new TestScoreHolderArg()).then(argument("sourceObjective", StringArgumentType.word()).fork(execRoot, passMod).executes(noop))))
                                        .then(literal("<").then(argument("source", new TestScoreHolderArg()).then(argument("sourceObjective", StringArgumentType.word()).fork(execRoot, passMod).executes(noop)))))))
                .then(literal("entity").then(argument("entities", new TestEntityArg()).fork(execRoot, passMod).executes(noop)))
                .then(literal("block").then(argument("pos", coordsArg).then(argument("block", new TestBlockArg()).fork(execRoot, passMod).executes(noop))))
                .then(literal("blocks").then(argument("start", coordsArg).then(argument("end", coordsArg).then(argument("destination", coordsArg)
                        .then(literal("all").fork(execRoot, passMod).executes(noop))
                        .then(literal("masked").fork(execRoot, passMod).executes(noop))))))
                .then(literal("data")
                        .then(literal("storage").then(argument("source", new TestResourceArg()).then(argument("path", new TestNbtPathArg()).fork(execRoot, passMod).executes(noop))))
                        .then(literal("entity").then(argument("source", new TestEntityArg()).then(argument("path", new TestNbtPathArg()).fork(execRoot, passMod).executes(noop))))
                        .then(literal("block").then(argument("sourcePos", coordsArg).then(argument("path", new TestNbtPathArg()).fork(execRoot, passMod).executes(noop)))))
                .then(literal("predicate").then(argument("predicate", new TestPredicateArg()).fork(execRoot, passMod).executes(noop)))
                .then(literal("function").then(argument("name", new TestResourceArg()).fork(execRoot, passMod).executes(noop)))
                .then(literal("loaded").then(argument("pos", coordsArg).fork(execRoot, passMod).executes(noop)))
                .then(literal("dimension").then(argument("dimension", new TestResourceArg()).fork(execRoot, passMod).executes(noop)))
                .then(literal("biome").then(argument("pos", coordsArg).then(argument("biome", new TestResourceArg()).fork(execRoot, passMod).executes(noop))))
                .then(literal("items")
                        .then(literal("entity").then(argument("source", new TestEntityArg()).then(argument("slots", StringArgumentType.word()).then(argument("item_predicate", new TestBlockArg()).fork(execRoot, passMod).executes(noop)))))
                        .then(literal("block").then(argument("sourcePos", coordsArg).then(argument("slots", StringArgumentType.word()).then(argument("item_predicate", new TestBlockArg()).fork(execRoot, passMod).executes(noop))))))
                // MC 26.4 unsupported condition to verify strict fail-closed preservation!
                .then(literal("stopwatch").then(argument("id", new TestResourceArg()).fork(execRoot, passMod).executes(noop)));
    }

    private LiteralArgumentBuilder<TestSource> buildStoreMode(
            LiteralCommandNode<TestSource> execRoot,
            String mode,
            SingleRedirectModifier<TestSource> passMod
    ) {
        return literal(mode)
                .then(literal("score")
                        .then(argument("targets", new TestScoreHolderArg())
                                .then(argument("objective", StringArgumentType.word()).redirect(execRoot, passMod))))
                .then(literal("storage")
                        .then(argument("target", new TestResourceArg())
                                .then(argument("path", new TestNbtPathArg())
                                        .then(literal("int").then(argument("scale", DoubleArgumentType.doubleArg()).redirect(execRoot, passMod)))
                                        .then(literal("double").then(argument("scale", DoubleArgumentType.doubleArg()).redirect(execRoot, passMod))))))
                .then(literal("entity")
                        .then(argument("target", new TestEntityArg())
                                .then(argument("path", new TestNbtPathArg())
                                        .then(literal("float").then(argument("scale", DoubleArgumentType.doubleArg()).redirect(execRoot, passMod))))))
                .then(literal("block")
                        .then(argument("targetPos", coordsArg)
                                .then(argument("path", new TestNbtPathArg())
                                        .then(literal("int").then(argument("scale", DoubleArgumentType.doubleArg()).redirect(execRoot, passMod))))))
                .then(literal("bossbar")
                        .then(argument("id", new TestResourceArg())
                                .then(literal("value").redirect(execRoot, passMod))
                                .then(literal("max").redirect(execRoot, passMod))));
    }

    // ---- Reader Helpers ----

    private static String readWordNonSpace(StringReader r) {
        int start = r.getCursor();
        while (r.canRead() && r.peek() != ' ') r.skip();
        return r.getString().substring(start, r.getCursor());
    }

    private static String readBalancedNonSpace(StringReader r) throws CommandSyntaxException {
        int start = r.getCursor();
        int brace = 0, bracket = 0;
        boolean inQ = false;
        char q = 0;
        while (r.canRead()) {
            char c = r.peek();
            if (inQ) {
                r.skip();
                if (c == '\\' && r.canRead()) { r.skip(); continue; }
                if (c == q) inQ = false;
                continue;
            }
            if (c == ' ' && brace == 0 && bracket == 0) break;
            if (c == '"' || c == '\'') { inQ = true; q = c; }
            else if (c == '{') brace++;
            else if (c == '}') { if (brace == 0) throw ERR.createWithContext(r); brace--; }
            else if (c == '[') bracket++;
            else if (c == ']') { if (bracket == 0) throw ERR.createWithContext(r); bracket--; }
            r.skip();
        }
        if (inQ || brace != 0 || bracket != 0) throw ERR.createWithContext(r);
        return r.getString().substring(start, r.getCursor());
    }

    private static boolean isValidEntityName(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
                return false;
            }
        }
        return !s.isEmpty();
    }
}
