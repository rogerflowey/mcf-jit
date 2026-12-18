package com.mcfjit.ir.parser;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Standalone {@code .mcfunction} text lifter and datapack loader (directory or {@code .zip}).
 * Supports MC 1.21+ ({@code function/}, {@code tags/function/}, {@code predicate/}) and
 * legacy plural folder names ({@code functions/}, {@code tags/functions/}, {@code predicates/}).
 */
public final class McFunctionParser {

    private static final Pattern MACRO_VAR_PATTERN = Pattern.compile("\\$\\(([A-Za-z0-9_]+)\\)");

    private final AtomicInteger callSiteSeq = new AtomicInteger(1);
    private final AtomicInteger localSeq = new AtomicInteger(1);

    public IrFunction parseFunction(ResourceId id, String content) {
        return parseFunction(id, content, Map.of(), null);
    }

    public IrFunction parseFunction(ResourceId id, String content, Map<String, ObjectiveKind> objectiveKinds) {
        return parseFunction(id, content, objectiveKinds, null);
    }

    public IrFunction parseFunction(
            ResourceId id,
            String content,
            Map<String, ObjectiveKind> objectiveKinds,
            String sourceFile
    ) {
        Map<String, ObjectiveKind> objKinds = new LinkedHashMap<>(objectiveKinds == null ? Map.of() : objectiveKinds);
        ConstPool.Builder pool = ConstPool.builder();
        List<LogicalLine> lines = preprocessLines(content);

        boolean hasMacroLines = false;
        boolean hasUnparseableTopControlFlow = false;
        boolean hasStructuredOps = false;
        Map<String, MacroParamSchema.MacroParamType> inferredParams = new LinkedHashMap<>();
        List<String> rawTemplateLines = new ArrayList<>();
        List<IrOp> ops = new ArrayList<>();

        for (LogicalLine line : lines) {
            String text = line.text();
            boolean isMacroLine = text.startsWith("$");
            if (isMacroLine) {
                hasMacroLines = true;
                rawTemplateLines.add(text);
                String body = text.substring(1).trim();
                List<String> vars = extractMacroVars(body);
                for (String v : vars) {
                    inferredParams.putIfAbsent(v, MacroParamSchema.MacroParamType.ANY);
                }
                List<IrOp> parsed = parseCommandMulti(body, line.lineNumber(), true, objKinds, pool, inferredParams);
                if (isTopLevelDynamicControlFlow(body)) {
                    hasUnparseableTopControlFlow = true;
                }
                for (IrOp op : parsed) {
                    if (!(op instanceof IrOp.MacroOpaqueLine || op instanceof IrOp.OpaqueCmd)) {
                        hasStructuredOps = true;
                    }
                }
                ops.addAll(parsed);
            } else {
                rawTemplateLines.add(text);
                List<IrOp> parsed = parseCommandMulti(text, line.lineNumber(), false, objKinds, pool, inferredParams);
                if (!parsed.isEmpty()) hasStructuredOps = true;
                ops.addAll(parsed);
            }
        }

        // Only mark DYNAMIC_MACRO when the function has pure top-level unparseable dynamic control flow
        // (e.g. `$$(cmd)` or `$execute $(subcmd)`) with no structured ops; otherwise keep STRUCTURED_MACRO
        // (pure or per-line hybrid via IrOp.MacroOpaqueLine)!
        FunctionKind kind = !hasMacroLines
                ? FunctionKind.PLAIN
                : ((hasUnparseableTopControlFlow && !hasStructuredOps) ? FunctionKind.DYNAMIC_MACRO : FunctionKind.STRUCTURED_MACRO);

        List<MacroParamSchema> paramSchemas = new ArrayList<>();
        for (var e : inferredParams.entrySet()) {
            paramSchemas.add(new MacroParamSchema(e.getKey(), e.getValue()));
        }

        return new IrFunction(
                id,
                kind,
                paramSchemas,
                new Region(ops),
                pool.build(),
                sourceFile != null ? sourceFile : ("data/" + id.namespace() + "/function/" + id.path() + ".mcfunction"),
                hasMacroLines ? rawTemplateLines : List.of()
        );
    }

    /**
     * Parses a datapack directory or {@code .zip} archive into an {@link IrPack}.
     */
    public IrPack parsePack(Path datapackPath) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        if (Files.isDirectory(datapackPath)) {
            try (Stream<Path> walk = Files.walk(datapackPath)) {
                List<Path> sorted = walk.filter(Files::isRegularFile).sorted().toList();
                for (Path p : sorted) {
                    String rel = datapackPath.relativize(p).toString().replace('\\', '/');
                    files.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                }
            }
        } else if (Files.isRegularFile(datapackPath) && datapackPath.toString().endsWith(".zip")) {
            try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(datapackPath))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.isDirectory()) {
                        String rel = entry.getName().replace('\\', '/');
                        files.put(rel, new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        } else {
            throw new IOException("Unsupported datapack path: " + datapackPath);
        }

        PackSourceBuilder builder = new PackSourceBuilder();
        for (var e : files.entrySet()) {
            String rel = e.getKey();
            if (!rel.startsWith("data/")) continue;
            String rest = rel.substring("data/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) continue;
            String ns = rest.substring(0, slash);
            String sub = rest.substring(slash + 1);

            if ((sub.startsWith("function/") || sub.startsWith("functions/")) && sub.endsWith(".mcfunction")) {
                String prefix = sub.startsWith("function/") ? "function/" : "functions/";
                String fnPath = sub.substring(prefix.length(), sub.length() - ".mcfunction".length());
                builder.function(new ResourceId(ns, fnPath), e.getValue(), rel);
            } else if ((sub.startsWith("tags/function/") || sub.startsWith("tags/functions/")) && sub.endsWith(".json")) {
                String prefix = sub.startsWith("tags/function/") ? "tags/function/" : "tags/functions/";
                String tagPath = sub.substring(prefix.length(), sub.length() - ".json".length());
                builder.functionTagJson(new ResourceId(ns, tagPath), e.getValue());
            } else if ((sub.startsWith("predicate/") || sub.startsWith("predicates/")) && sub.endsWith(".json")) {
                String prefix = sub.startsWith("predicate/") ? "predicate/" : "predicates/";
                String predPath = sub.substring(prefix.length(), sub.length() - ".json".length());
                builder.predicateJson(new ResourceId(ns, predPath), e.getValue());
            }
        }
        return builder.build(this);
    }

    /**
     * Ergonomic builder for constructing an {@link IrPack} from raw {@code .mcfunction} sources,
     * tags, predicates, and scoreboard objective metadata.
     */
    public static final class PackSourceBuilder {
        private final Map<ResourceId, FunctionSource> sources = new LinkedHashMap<>();
        private final Map<ResourceId, List<ResourceId>> tags = new LinkedHashMap<>();
        private final Map<ResourceId, PredExpr> predicates = new LinkedHashMap<>();
        private final Map<String, ObjectiveKind> objectiveKinds = new LinkedHashMap<>();

        private record FunctionSource(String content, String sourceFile) {}

        public PackSourceBuilder function(String id, String content) {
            return function(ResourceId.parse(id), content, null);
        }

        public PackSourceBuilder function(ResourceId id, String content) {
            return function(id, content, null);
        }

        public PackSourceBuilder function(ResourceId id, String content, String sourceFile) {
            sources.put(id, new FunctionSource(content, sourceFile));
            return this;
        }

        public PackSourceBuilder functionTag(String tagId, String... targets) {
            List<ResourceId> list = new ArrayList<>();
            for (String t : targets) list.add(ResourceId.parse(t));
            tags.put(ResourceId.parse(tagId), list);
            return this;
        }

        @SuppressWarnings("unchecked")
        public PackSourceBuilder functionTagJson(ResourceId tagId, String json) {
            Object parsed = MiniJson.parse(json);
            if (parsed instanceof Map<?, ?> map) {
                Object values = map.get("values");
                if (values instanceof List<?> list) {
                    List<ResourceId> targets = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof String s) {
                            targets.add(ResourceId.parse(s));
                        } else if (item instanceof Map<?, ?> obj && obj.get("id") instanceof String s) {
                            targets.add(ResourceId.parse(s));
                        }
                    }
                    tags.put(tagId, targets);
                }
            }
            return this;
        }

        public PackSourceBuilder predicate(String id, PredExpr expr) {
            predicates.put(ResourceId.parse(id), expr);
            return this;
        }

        public PackSourceBuilder predicateJson(ResourceId predId, String json) {
            Object parsed = MiniJson.parse(json);
            predicates.put(predId, liftPredicateJson(predId, parsed));
            return this;
        }

        public PackSourceBuilder objectiveKind(String objective, ObjectiveKind kind) {
            objectiveKinds.put(objective, kind);
            return this;
        }

        public PackSourceBuilder criterionObjective(String objective) {
            objectiveKinds.put(objective, ObjectiveKind.CRITERION);
            return this;
        }

        public PackSourceBuilder dummyObjective(String objective) {
            objectiveKinds.put(objective, ObjectiveKind.DUMMY);
            return this;
        }

        public IrPack build() {
            return build(new McFunctionParser());
        }

        public IrPack build(McFunctionParser parser) {
            // Pass 1: discover any scoreboard objectives add <name> <criteria> across all files
            Map<String, ObjectiveKind> resolvedKinds = new LinkedHashMap<>(objectiveKinds);
            for (FunctionSource src : sources.values()) {
                for (LogicalLine line : preprocessLines(src.content())) {
                    List<String> toks = tokenize(line.text().startsWith("$") ? line.text().substring(1).trim() : line.text());
                    if (toks.size() >= 5 && toks.get(0).equals("scoreboard") && toks.get(1).equals("objectives") && toks.get(2).equals("add")) {
                        String obj = toks.get(3);
                        String criteria = toks.get(4);
                        resolvedKinds.putIfAbsent(obj, criteria.equals("dummy") ? ObjectiveKind.DUMMY : ObjectiveKind.CRITERION);
                    }
                }
            }

            // Pass 2: parse all functions with full objective metadata
            IrPack.Builder packBuilder = IrPack.builder();
            for (var e : resolvedKinds.entrySet()) {
                packBuilder.objectiveKind(e.getKey(), e.getValue());
            }
            Map<ResourceId, IrFunction> parsedFns = new LinkedHashMap<>();
            for (var e : sources.entrySet()) {
                IrFunction fn = parser.parseFunction(e.getKey(), e.getValue().content(), resolvedKinds, e.getValue().sourceFile());
                parsedFns.put(e.getKey(), fn);
            }

            // Pass 3: classify CallParamMacro -> CallDynamicMacro if callee is DYNAMIC_MACRO
            for (var e : parsedFns.entrySet()) {
                IrFunction fn = e.getValue();
                Region linkedBody = relinkMacroCalls(fn.body(), parsedFns);
                packBuilder.addFunction(fn.withBody(linkedBody));
            }
            for (var e : tags.entrySet()) {
                packBuilder.addFunctionTag(e.getKey(), e.getValue());
            }
            for (var e : predicates.entrySet()) {
                packBuilder.addPredicate(e.getKey(), e.getValue());
            }
            return packBuilder.build();
        }
    }

    private static Region relinkMacroCalls(Region region, Map<ResourceId, IrFunction> fns) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            out.add(relinkOp(op, fns));
        }
        return new Region(out);
    }

    private static IrOp relinkOp(IrOp op, Map<ResourceId, IrFunction> fns) {
        return switch (op) {
            case IrOp.CtxScope c -> new IrOp.CtxScope(c.delta(), relinkMacroCalls(c.body(), fns), c.sourceLine());
            case IrOp.ForkScope f -> new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), relinkMacroCalls(f.body(), fns), f.sourceLine());
            case IrOp.GuardScope g -> new IrOp.GuardScope(g.cond(), g.negated(), relinkMacroCalls(g.thenBody(), fns), relinkMacroCalls(g.elseBody(), fns), g.sourceLine());
            case IrOp.StoreScope s -> new IrOp.StoreScope(s.mode(), s.target(), relinkMacroCalls(s.body(), fns), s.sourceLine());
            case IrOp.TailLoop t -> new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), relinkMacroCalls(t.body(), fns), t.propagateReturn(), t.sourceLine());
            case IrOp.ScoreSwitch sw -> new IrOp.ScoreSwitch(sw.slot(),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), relinkMacroCalls(c.body(), fns))).toList(),
                    relinkMacroCalls(sw.defaultBody(), fns), sw.sourceLine());
            case IrOp.ReturnOp r -> r.isRunWrapper()
                    ? new IrOp.ReturnOp(r.value(), r.isFail(), true, relinkMacroCalls(r.runBody(), fns), r.sourceLine())
                    : r;
            case IrOp.CallParamMacro m -> {
                IrFunction callee = fns.get(m.target());
                if (callee != null && callee.kind() == FunctionKind.DYNAMIC_MACRO) {
                    yield new IrOp.CallDynamicMacro(m.target(), m.argStorageNs(), m.argStoragePath(),
                            m.argEntityTarget(), m.argEntityPath(), m.boundArgs(), m.callSiteId(), m.sourceLine());
                }
                yield m;
            }
            default -> op;
        };
    }

    // ---- Command Lifting ----

    private List<IrOp> parseCommandMulti(
            String cmd,
            int lineNum,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        String trimmed = cmd.trim();
        if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
        if (trimmed.isEmpty()) return List.of();

        List<String> tokens = tokenize(trimmed);
        if (tokens.isEmpty()) return List.of();
        String head = tokens.get(0);

        // If command head itself contains $(...), lift as per-line MacroOpaqueLine
        if (containsMacroVar(head)) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine, pool));
        }

        // Non-mutating client visual/audio commands (particle, playsound, tellraw, title)
        VisualAudioKind vaKind = VisualAudioKind.fromVerb(head);
        if (vaKind != null) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine, pool));
        }

        try {
            return switch (head) {
                case "scoreboard" -> parseScoreboard(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                case "execute" -> parseExecute(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                case "data" -> parseData(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                case "tp", "teleport" -> parseTeleport(tokens, trimmed, lineNum, isMacroLine, pool, paramTypes);
                case "tag" -> parseTag(tokens, trimmed, lineNum, isMacroLine, pool);
                case "function" -> parseFunctionCall(tokens, trimmed, lineNum, isMacroLine, pool, paramTypes);
                case "return" -> parseReturn(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                default -> List.of(makeFallback(trimmed, lineNum, isMacroLine, pool));
            };
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine, pool));
        }
    }

    private List<IrOp> parseScoreboard(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() >= 5 && t.get(1).equals("objectives") && t.get(2).equals("add")) {
            String obj = t.get(3);
            String criteria = t.get(4);
            objKinds.putIfAbsent(obj, criteria.equals("dummy") ? ObjectiveKind.DUMMY : ObjectiveKind.CRITERION);
            return List.of(makeFallback(raw, line, isMacroLine, pool));
        }
        if (t.size() < 4 || !t.get(1).equals("players")) {
            return List.of(makeFallback(raw, line, isMacroLine, pool));
        }
        String action = t.get(2);
        String holderRaw = t.get(3);
        if (containsMacroVar(holderRaw) && !(holderRaw.startsWith("$(") && holderRaw.endsWith(")"))) {
            return List.of(makeFallback(raw, line, isMacroLine, pool));
        }
        ScoreHolder holder = ScoreHolder.parse(holderRaw);
        if (holder instanceof ScoreHolder.MacroHolder mh) {
            paramTypes.put(mh.paramName(), MacroParamSchema.MacroParamType.STRING);
        }

        if (action.equals("reset")) {
            if (t.size() >= 5) {
                String obj = t.get(4);
                if (containsMacroVar(obj)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                ScoreSlot slot = makeSlot(holder, obj, objKinds);
                return List.of(new IrOp.ScoreOp(slot, ScoreArithKind.RESET, ScoreOperand.NONE, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine, pool));
        }

        if (t.size() < 5) return List.of(makeFallback(raw, line, isMacroLine, pool));
        String obj = t.get(4);
        if (containsMacroVar(obj)) return List.of(makeFallback(raw, line, isMacroLine, pool));
        ScoreSlot dst = makeSlot(holder, obj, objKinds);

        return switch (action) {
            case "get" -> List.of(new IrOp.ScoreOp(dst, ScoreArithKind.GET, ScoreOperand.NONE, line));
            case "enable" -> List.of(new IrOp.ScoreOp(dst, ScoreArithKind.ENABLE, ScoreOperand.NONE, line));
            case "set", "add", "remove" -> {
                if (t.size() < 6) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                ScoreArithKind kind = switch (action) {
                    case "set" -> ScoreArithKind.SET;
                    case "add" -> ScoreArithKind.ADD;
                    default -> ScoreArithKind.SUB;
                };
                ScoreOperand rhs = parseScoreIntOperand(t.get(5), paramTypes);
                yield List.of(new IrOp.ScoreOp(dst, kind, rhs, line));
            }
            case "operation" -> {
                if (t.size() < 8) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                String opSym = t.get(5);
                ScoreArithKind kind = switch (opSym) {
                    case "=" -> ScoreArithKind.ASSIGN;
                    case "+=" -> ScoreArithKind.ADD;
                    case "-=" -> ScoreArithKind.SUB;
                    case "*=" -> ScoreArithKind.MUL;
                    case "/=" -> ScoreArithKind.DIV;
                    case "%=" -> ScoreArithKind.MOD;
                    case "<" -> ScoreArithKind.MIN;
                    case ">" -> ScoreArithKind.MAX;
                    case "><" -> ScoreArithKind.SWAP;
                    default -> throw new IllegalArgumentException("Unknown scoreboard op: " + opSym);
                };
                String srcHolderRaw = t.get(6);
                String srcObj = t.get(7);
                if (containsMacroVar(srcObj)) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                ScoreSlot src = makeSlot(ScoreHolder.parse(srcHolderRaw), srcObj, objKinds);
                yield List.of(new IrOp.ScoreOp(dst, kind, new ScoreOperand.SlotRef(src), line));
            }
            default -> List.of(makeFallback(raw, line, isMacroLine, pool));
        };
    }

    private ScoreOperand parseScoreIntOperand(String token, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (token.startsWith("$(") && token.endsWith(")")) {
            String p = token.substring(2, token.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.INT);
            return new ScoreOperand.MacroParam(p);
        }
        return new ScoreOperand.ConstInt(Integer.parseInt(token));
    }

    private List<IrOp> parseExecute(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        List<ExecuteFrame> frames = new ArrayList<>();
        int i = 1;
        List<IrOp> leafOps = null;

        while (i < t.size()) {
            String kw = t.get(i);
            if (containsMacroVar(kw)) {
                return List.of(makeFallback(raw, line, isMacroLine, pool));
            }
            switch (kw) {
                case "run" -> {
                    String subCmd = joinTokens(t, i + 1);
                    leafOps = parseCommandMulti(subCmd, line, isMacroLine, objKinds, pool, paramTypes);
                    i = t.size();
                }
                case "as" -> {
                    String selRaw = t.get(++i);
                    if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                    SelectorPlan sel = SelectorPlan.parse(selRaw);
                    frames.add(body -> new IrOp.ForkScope(sel, false, true, null, body, line));
                    i++;
                }
                case "at" -> {
                    String selRaw = t.get(++i);
                    if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                    SelectorPlan sel = SelectorPlan.parse(selRaw);
                    if (sel.isSelfOnly()) {
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.atEntity(EntityRef.SELF), body, line));
                    } else if (sel.isSingleEntity()) {
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.atEntity(new EntityRef.SingleSelector(sel)), body, line));
                    } else {
                        frames.add(body -> new IrOp.ForkScope(sel, true, true, null, body, line));
                    }
                    i++;
                }
                case "on" -> {
                    String relRaw = t.get(++i);
                    if (containsMacroVar(relRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                    EntityRelation rel = EntityRelation.parse(relRaw);
                    frames.add(body -> new IrOp.ForkScope(SelectorPlan.SELF, false, rel.isMultiTarget(), rel, body, line));
                    i++;
                }
                case "positioned" -> {
                    if (i + 1 < t.size() && t.get(i + 1).equals("as")) {
                        String selRaw = t.get(i + 2);
                        if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                        SelectorPlan sel = SelectorPlan.parse(selRaw);
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.positionedAs(EntityRef.fromSelector(sel)), body, line));
                        i += 3;
                    } else {
                        CoordExpr coord = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.positioned(coord), body, line));
                        i += 4;
                    }
                }
                case "rotated" -> {
                    if (i + 1 < t.size() && t.get(i + 1).equals("as")) {
                        String selRaw = t.get(i + 2);
                        if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                        SelectorPlan sel = SelectorPlan.parse(selRaw);
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.rotatedAs(EntityRef.fromSelector(sel)), body, line));
                        i += 3;
                    } else {
                        RotExpr rot = parseRot(t.get(i + 1), t.get(i + 2), paramTypes);
                        frames.add(body -> new IrOp.CtxScope(CtxDelta.rotated(rot), body, line));
                        i += 3;
                    }
                }
                case "anchored" -> {
                    String a = t.get(++i);
                    CtxDelta.AnchorKind kind = a.equals("eyes") ? CtxDelta.AnchorKind.EYES : CtxDelta.AnchorKind.FEET;
                    frames.add(body -> new IrOp.CtxScope(CtxDelta.anchored(kind), body, line));
                    i++;
                }
                case "align" -> {
                    int mask = CtxDelta.parseAlignMask(t.get(++i));
                    frames.add(body -> new IrOp.CtxScope(CtxDelta.aligned(mask), body, line));
                    i++;
                }
                case "in" -> {
                    ResourceId dim = ResourceId.parse(t.get(++i));
                    frames.add(body -> new IrOp.CtxScope(CtxDelta.inDimension(dim), body, line));
                    i++;
                }
                case "if", "unless" -> {
                    boolean negated = kw.equals("unless");
                    String condKind = t.get(++i);
                    CondExpr cond;
                    switch (condKind) {
                        case "score" -> {
                            ScoreSlot lhs = makeSlot(ScoreHolder.parse(t.get(++i)), t.get(++i), objKinds);
                            String op = t.get(++i);
                            if (op.equals("matches")) {
                                ScoreRange range = ScoreRange.parse(t.get(++i));
                                cond = new CondExpr.ScoreMatches(lhs, range);
                            } else {
                                CompareOp cmp = CompareOp.parse(op);
                                ScoreSlot rhs = makeSlot(ScoreHolder.parse(t.get(++i)), t.get(++i), objKinds);
                                cond = new CondExpr.ScoreCompare(lhs, cmp, rhs);
                            }
                            i++;
                        }
                        case "entity" -> {
                            String selRaw = t.get(++i);
                            if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                            cond = new CondExpr.EntityExists(SelectorPlan.parse(selRaw));
                            i++;
                        }
                        case "block" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            BlockMatcher matcher = BlockMatcher.parse(t.get(i + 4));
                            cond = new CondExpr.BlockMatches(pos, matcher);
                            i += 5;
                        }
                        case "data" -> {
                            String dataKind = t.get(++i);
                            if (dataKind.equals("storage")) {
                                ResourceId ns = ResourceId.parse(t.get(++i));
                                CompiledPath path = CompiledPath.parse(t.get(++i));
                                cond = new CondExpr.StorageExists(ns, path);
                            } else if (dataKind.equals("entity")) {
                                SelectorPlan sel = SelectorPlan.parse(t.get(++i));
                                CompiledPath path = CompiledPath.parse(t.get(++i));
                                cond = new CondExpr.EntityDataExists(EntityRef.fromSelector(sel), path);
                            } else {
                                return List.of(makeFallback(raw, line, isMacroLine, pool));
                            }
                            i++;
                        }
                        case "predicate" -> {
                            ResourceId predId = ResourceId.parse(t.get(++i));
                            cond = new CondExpr.PredicateRef(predId);
                            i++;
                        }
                        case "items" -> {
                            String targetKind = t.get(++i);
                            if (targetKind.equals("entity")) {
                                String selRaw = t.get(++i);
                                if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                                String slotSpec = t.get(++i);
                                String itemPred = t.get(++i);
                                if (containsMacroVar(slotSpec) || containsMacroVar(itemPred)) {
                                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                                }
                                cond = new CondExpr.ItemsMatch(false, EntityRef.fromSelector(SelectorPlan.parse(selRaw)), null, slotSpec, itemPred);
                                i++;
                            } else if (targetKind.equals("block")) {
                                CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                                String slotSpec = t.get(i + 4);
                                String itemPred = t.get(i + 5);
                                if (containsMacroVar(slotSpec) || containsMacroVar(itemPred)) {
                                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                                }
                                cond = new CondExpr.ItemsMatch(true, null, pos, slotSpec, itemPred);
                                i += 6;
                            } else {
                                return List.of(makeFallback(raw, line, isMacroLine, pool));
                            }
                        }
                        case "loaded" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            cond = new CondExpr.Loaded(pos);
                            i += 4;
                        }
                        case "dimension" -> {
                            String dimRaw = t.get(++i);
                            if (containsMacroVar(dimRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
                            cond = new CondExpr.InDimension(ResourceId.parse(dimRaw));
                            i++;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine, pool));
                        }
                    }
                    final CondExpr finalCond = cond;
                    frames.add(body -> new IrOp.GuardScope(finalCond, negated, body, Region.EMPTY, line));
                }
                case "store" -> {
                    StoreMode mode = t.get(++i).equals("success") ? StoreMode.SUCCESS : StoreMode.RESULT;
                    String targetKind = t.get(++i);
                    StoreTarget target;
                    switch (targetKind) {
                        case "score" -> {
                            ScoreSlot slot = makeSlot(ScoreHolder.parse(t.get(++i)), t.get(++i), objKinds);
                            target = new StoreTarget.ScoreTarget(slot);
                            i++;
                        }
                        case "storage" -> {
                            ResourceId ns = ResourceId.parse(t.get(++i));
                            CompiledPath path = CompiledPath.parse(t.get(++i));
                            StoreTarget.NumericType numType = StoreTarget.NumericType.parse(t.get(++i));
                            double scale = Double.parseDouble(t.get(++i));
                            target = new StoreTarget.StorageTarget(ns, path, numType, scale);
                            i++;
                        }
                        case "entity" -> {
                            SelectorPlan sel = SelectorPlan.parse(t.get(++i));
                            String pathRaw = t.get(++i);
                            StoreTarget.NumericType numType = StoreTarget.NumericType.parse(t.get(++i));
                            double scale = Double.parseDouble(t.get(++i));
                            EntityFieldId fieldId = EntityFieldId.fromNbtPath(pathRaw);
                            EntityRef ref = EntityRef.fromSelector(sel);
                            target = fieldId != null
                                    ? new StoreTarget.EntityFieldTarget(ref, fieldId, numType, scale)
                                    : new StoreTarget.EntityPathTarget(ref, CompiledPath.parse(pathRaw), numType, scale);
                            i++;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine, pool));
                        }
                    }
                    final StoreTarget finalTarget = target;
                    frames.add(body -> new IrOp.StoreScope(mode, finalTarget, body, line));
                }
                default -> {
                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                }
            }
        }

        // Fold frames right-to-left to preserve EXACT lexical nesting (e.g. if ... store vs store ... if)!
        Region current = leafOps == null ? Region.EMPTY : new Region(leafOps);
        for (int f = frames.size() - 1; f >= 0; f--) {
            current = Region.of(frames.get(f).wrap(current));
        }
        return current.ops();
    }

    @FunctionalInterface
    private interface ExecuteFrame {
        IrOp wrap(Region body);
    }

    private List<IrOp> parseData(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() < 4) return List.of(makeFallback(raw, line, isMacroLine, pool));
        String action = t.get(1);
        String targetType = t.get(2);

        if (targetType.equals("storage")) {
            if (containsMacroVar(t.get(3))) return List.of(makeFallback(raw, line, isMacroLine, pool));
            ResourceId ns = ResourceId.parse(t.get(3));
            return switch (action) {
                case "get" -> {
                    if (t.size() >= 5 && containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    CompiledPath path = t.size() >= 5 ? CompiledPath.parse(t.get(4)) : CompiledPath.ROOT;
                    double scale = t.size() >= 6 ? Double.parseDouble(t.get(5)) : 1.0;
                    yield List.of(new IrOp.StorageOp(ns, path, StorageOpKind.GET, NbtValueExpr.NONE, scale, line));
                }
                case "remove" -> {
                    if (containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    yield List.of(new IrOp.StorageOp(ns, path, StorageOpKind.REMOVE, NbtValueExpr.NONE, 1.0, line));
                }
                case "merge" -> {
                    NbtValueExpr val = parseNbtValueExpr(joinTokens(t, 4), paramTypes);
                    yield List.of(new IrOp.StorageOp(ns, CompiledPath.ROOT, StorageOpKind.MERGE, val, 1.0, line));
                }
                case "modify" -> {
                    if (t.size() < 7 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    StorageOpKind kind = switch (t.get(5)) {
                        case "set" -> StorageOpKind.SET;
                        case "merge" -> StorageOpKind.MERGE;
                        case "append" -> StorageOpKind.APPEND;
                        case "prepend" -> StorageOpKind.PREPEND;
                        default -> throw new IllegalArgumentException("Unsupported data modify mode: " + t.get(5));
                    };
                    String srcMode = t.get(6);
                    NbtValueExpr val;
                    if (srcMode.equals("value")) {
                        val = parseNbtValueExpr(joinTokens(t, 7), paramTypes);
                    } else if (srcMode.equals("from") && t.size() >= 9) {
                        String fromType = t.get(7);
                        if (fromType.equals("storage")) {
                            if (containsMacroVar(t.get(8)) || (t.size() >= 10 && containsMacroVar(t.get(9)))) {
                                yield List.of(makeFallback(raw, line, isMacroLine, pool));
                            }
                            ResourceId srcNs = ResourceId.parse(t.get(8));
                            CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                            val = new NbtValueExpr.FromStorage(srcNs, srcPath);
                        } else if (fromType.equals("entity")) {
                            if (containsMacroVar(t.get(8)) || (t.size() >= 10 && containsMacroVar(t.get(9)))) {
                                yield List.of(makeFallback(raw, line, isMacroLine, pool));
                            }
                            SelectorPlan sel = SelectorPlan.parse(t.get(8));
                            CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                            val = new NbtValueExpr.FromEntity(EntityRef.fromSelector(sel), srcPath);
                        } else {
                            yield List.of(makeFallback(raw, line, isMacroLine, pool));
                        }
                    } else {
                        yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    }
                    yield List.of(new IrOp.StorageOp(ns, path, kind, val, 1.0, line));
                }
                default -> List.of(makeFallback(raw, line, isMacroLine, pool));
            };
        }

        if (targetType.equals("entity")) {
            String targetTok = t.get(3);
            EntityRef ref;
            if (targetTok.startsWith("$(") && targetTok.endsWith(")") && countMacroVars(targetTok) == 1) {
                String pname = targetTok.substring(2, targetTok.length() - 1);
                paramTypes.putIfAbsent(pname, MacroParamSchema.MacroParamType.STRING);
                ref = new EntityRef.MacroEntity(pname);
            } else if (containsMacroVar(targetTok)) {
                return List.of(makeFallback(raw, line, isMacroLine, pool));
            } else {
                SelectorPlan sel = SelectorPlan.parse(targetTok);
                ref = EntityRef.fromSelector(sel);
            }
            return switch (action) {
                case "get" -> {
                    if (t.size() < 5 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    if (field == null) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    double scale = t.size() >= 6 ? Double.parseDouble(t.get(5)) : 1.0;
                    yield List.of(new IrOp.EntityFieldRead(ref, field, localSeq.getAndIncrement(), scale, line));
                }
                case "modify" -> {
                    if (t.size() < 8 || !t.get(5).equals("set") || containsMacroVar(t.get(4))) {
                        yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    }
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    if (field == null) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    if (t.get(6).equals("value")) {
                        ValueExpr val = parseEntityFieldValueExpr(field, joinTokens(t, 7), paramTypes);
                        yield List.of(new IrOp.EntityFieldWrite(ref, field, val, line));
                    }
                    if (t.get(6).equals("from") && t.size() >= 9 && t.get(7).equals("storage")) {
                        ResourceId srcNs = ResourceId.parse(t.get(8));
                        CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                        yield List.of(new IrOp.EntityFieldWrite(ref, field, new ValueExpr.StorageRead(srcNs, srcPath, 1.0), line));
                    }
                    yield List.of(makeFallback(raw, line, isMacroLine, pool));
                }
                case "merge" -> {
                    String snbt = joinTokens(t, 4);
                    NbtValueExpr parsed = parseNbtValueExpr(snbt, paramTypes);
                    List<IrOp> writes = liftEntityMergeCompound(ref, parsed, line);
                    if (writes == null || writes.isEmpty()) yield List.of(makeFallback(raw, line, isMacroLine, pool));
                    yield writes;
                }
                default -> List.of(makeFallback(raw, line, isMacroLine, pool));
            };
        }
        return List.of(makeFallback(raw, line, isMacroLine, pool));
    }

    private List<IrOp> liftEntityMergeCompound(EntityRef ref, NbtValueExpr expr, int line) {
        List<IrOp> writes = new ArrayList<>();
        if (expr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            NbtValue.NbtCompound residual = new NbtValue.NbtCompound();
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (field != null) {
                    writes.add(new IrOp.EntityFieldWrite(ref, field, nbtToValueExpr(field, e.getValue()), line));
                } else {
                    residual.put(e.getKey(), e.getValue());
                }
            }
            if (!residual.entries().isEmpty()) {
                writes.add(new IrOp.EntityFieldWrite(ref, EntityFieldId.CUSTOM_MERGE, new ValueExpr.NbtConst(residual), line));
            }
            return writes;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            NbtValue.NbtCompound residualLit = new NbtValue.NbtCompound();
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (field != null) {
                    ValueExpr v = nbtExprToValueExpr(field, e.getValue());
                    if (v == null) return null;
                    writes.add(new IrOp.EntityFieldWrite(ref, field, v, line));
                } else if (e.getValue() instanceof NbtValueExpr.Literal lit) {
                    residualLit.put(e.getKey(), lit.value());
                } else {
                    return null;
                }
            }
            if (!residualLit.entries().isEmpty()) {
                writes.add(new IrOp.EntityFieldWrite(ref, EntityFieldId.CUSTOM_MERGE, new ValueExpr.NbtConst(residualLit), line));
            }
            return writes;
        }
        return null;
    }

    private ValueExpr parseEntityFieldValueExpr(EntityFieldId field, String rawVal, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        String s = rawVal.trim();
        if (s.startsWith("$(") && s.endsWith(")")) {
            String p = s.substring(2, s.length() - 1);
            paramTypes.put(p, fieldParamType(field));
            return new ValueExpr.MacroParamRef(p);
        }
        NbtValueExpr nbtExpr = parseNbtValueExpr(s, paramTypes);
        ValueExpr v = nbtExprToValueExpr(field, nbtExpr);
        if (v == null) {
            throw new IllegalArgumentException("Unsupported entity field value expression: " + rawVal);
        }
        return v;
    }

    private static MacroParamSchema.MacroParamType fieldParamType(EntityFieldId field) {
        return switch (field) {
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z -> MacroParamSchema.MacroParamType.DOUBLE;
            case ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE -> MacroParamSchema.MacroParamType.FLOAT;
            case DISPLAY_INTERPOLATION, DISPLAY_BRIGHTNESS, ON_FIRE -> MacroParamSchema.MacroParamType.INT;
            default -> MacroParamSchema.MacroParamType.NBT;
        };
    }

    private static ValueExpr nbtToValueExpr(EntityFieldId field, NbtValue v) {
        return switch (field) {
            case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, CUSTOM_NAME_VISIBLE -> new ValueExpr.BoolConst(v.asBoolean());
            case DISPLAY_INTERPOLATION, DISPLAY_BRIGHTNESS, ON_FIRE -> new ValueExpr.IntConst(v.asInt());
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, ROT_YAW, ROT_PITCH ->
                    new ValueExpr.DoubleConst(v.asDouble());
            case POS_XYZ, MOTION_XYZ -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 3) {
                    yield new ValueExpr.Vec3Const(l.get(0).asDouble(), l.get(1).asDouble(), l.get(2).asDouble());
                }
                yield new ValueExpr.NbtConst(v);
            }
            case ROT_YP -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 2) {
                    yield new ValueExpr.Vec2Const((float) l.get(0).asDouble(), (float) l.get(1).asDouble());
                }
                yield new ValueExpr.NbtConst(v);
            }
            default -> new ValueExpr.NbtConst(v);
        };
    }

    private static ValueExpr nbtExprToValueExpr(EntityFieldId field, NbtValueExpr expr) {
        return switch (expr) {
            case NbtValueExpr.Literal lit -> nbtToValueExpr(field, lit.value());
            case NbtValueExpr.MacroParam mp -> new ValueExpr.MacroParamRef(mp.paramName());
            case NbtValueExpr.MacroTemplateList ml -> {
                if (ml.elements().size() == 3) {
                    ValueExpr vx = nbtExprToValueExpr(EntityFieldId.POS_X, ml.elements().get(0));
                    ValueExpr vy = nbtExprToValueExpr(EntityFieldId.POS_Y, ml.elements().get(1));
                    ValueExpr vz = nbtExprToValueExpr(EntityFieldId.POS_Z, ml.elements().get(2));
                    if (vx != null && vy != null && vz != null) {
                        yield new ValueExpr.MacroVec3(vx, vy, vz);
                    }
                }
                yield null;
            }
            default -> null;
        };
    }

    private List<IrOp> parseTeleport(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() == 4) {
            CoordExpr pos = parseCoord(t.get(1), t.get(2), t.get(3), paramTypes);
            return List.of(new IrOp.TeleportOp(EntityRef.SELF, pos, null, line));
        }
        if (t.size() == 5) {
            if (containsMacroVar(t.get(1))) return List.of(makeFallback(raw, line, isMacroLine, pool));
            SelectorPlan sel = SelectorPlan.parse(t.get(1));
            CoordExpr pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
            return List.of(new IrOp.TeleportOp(EntityRef.fromSelector(sel), pos, null, line));
        }
        if (t.size() == 7) {
            if (containsMacroVar(t.get(1))) return List.of(makeFallback(raw, line, isMacroLine, pool));
            SelectorPlan sel = SelectorPlan.parse(t.get(1));
            CoordExpr pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
            RotExpr rot = parseRot(t.get(5), t.get(6), paramTypes);
            return List.of(new IrOp.TeleportOp(EntityRef.fromSelector(sel), pos, rot, line));
        }
        return List.of(makeFallback(raw, line, isMacroLine, pool));
    }

    private List<IrOp> parseTag(List<String> t, String raw, int line, boolean isMacroLine, ConstPool.Builder pool) {
        if (t.size() < 4) return List.of(makeFallback(raw, line, isMacroLine, pool));
        String selRaw = t.get(1);
        String action = t.get(2);
        String tag = t.get(3);
        if (containsMacroVar(selRaw) || containsMacroVar(tag)) return List.of(makeFallback(raw, line, isMacroLine, pool));
        if (!action.equals("add") && !action.equals("remove")) return List.of(makeFallback(raw, line, isMacroLine, pool));
        SelectorPlan sel = SelectorPlan.parse(selRaw);
        return List.of(new IrOp.TagOp(EntityRef.fromSelector(sel), tag, action.equals("add"), line));
    }

    private List<IrOp> parseFunctionCall(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() < 2) return List.of(makeFallback(raw, line, isMacroLine, pool));
        String targetRaw = t.get(1);
        if (containsMacroVar(targetRaw)) return List.of(makeFallback(raw, line, isMacroLine, pool));
        int csId = callSiteSeq.getAndIncrement();
        if (targetRaw.startsWith("#")) {
            if (t.size() > 2) return List.of(makeFallback(raw, line, isMacroLine, pool));
            return List.of(new IrOp.CallTag(ResourceId.parse(targetRaw), csId, line));
        }
        ResourceId target = ResourceId.parse(targetRaw);
        if (t.size() == 2) {
            return List.of(new IrOp.CallDirect(target, csId, line));
        }
        if (t.get(2).equals("with") && t.size() >= 5) {
            String srcKind = t.get(3);
            if (srcKind.equals("storage")) {
                if (containsMacroVar(t.get(4)) || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                }
                ResourceId ns = ResourceId.parse(t.get(4));
                CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                return List.of(new IrOp.CallParamMacro(target, Map.of(), ns, path, null, null, csId, line));
            }
            if (srcKind.equals("entity")) {
                if (containsMacroVar(t.get(4)) || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                }
                SelectorPlan sel = SelectorPlan.parse(t.get(4));
                CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                return List.of(new IrOp.CallParamMacro(target, Map.of(), null, null, EntityRef.fromSelector(sel), path, csId, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine, pool));
        }
        // Inline compound arguments: function ns:fn {x:1.0, y:2.0, val:42}
        String snbt = joinTokens(t, 2);
        NbtValueExpr argExpr = parseNbtValueExpr(snbt, paramTypes);
        Map<String, ValueExpr> bound = new LinkedHashMap<>();
        if (argExpr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            for (var e : cmp.entries().entrySet()) {
                bound.put(e.getKey(), literalNbtToArgValue(e.getValue()));
            }
            return List.of(new IrOp.CallParamMacro(target, bound, null, null, null, null, csId, line));
        }
        if (argExpr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            for (var e : cmp.entries().entrySet()) {
                if (e.getValue() instanceof NbtValueExpr.Literal l) {
                    bound.put(e.getKey(), literalNbtToArgValue(l.value()));
                } else if (e.getValue() instanceof NbtValueExpr.MacroParam mp) {
                    bound.put(e.getKey(), new ValueExpr.MacroParamRef(mp.paramName()));
                } else {
                    return List.of(makeFallback(raw, line, isMacroLine, pool));
                }
            }
            return List.of(new IrOp.CallParamMacro(target, bound, null, null, null, null, csId, line));
        }
        return List.of(makeFallback(raw, line, isMacroLine, pool));
    }

    private static ValueExpr literalNbtToArgValue(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtInt i -> new ValueExpr.IntConst(i.value());
            case NbtValue.NbtByte b -> new ValueExpr.IntConst(b.value());
            case NbtValue.NbtShort s -> new ValueExpr.IntConst(s.value());
            case NbtValue.NbtLong l -> new ValueExpr.IntConst((int) l.value());
            case NbtValue.NbtDouble d -> new ValueExpr.DoubleConst(d.value());
            case NbtValue.NbtFloat f -> new ValueExpr.DoubleConst(f.value());
            case NbtValue.NbtString s -> new ValueExpr.StringConst(s.value());
            default -> new ValueExpr.NbtConst(v);
        };
    }

    private List<IrOp> parseReturn(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() < 2) return List.of(makeFallback(raw, line, isMacroLine, pool));
        String arg = t.get(1);
        if (arg.equals("fail")) {
            return List.of(new IrOp.ReturnOp(null, true, false, Region.EMPTY, line));
        }
        if (arg.equals("run")) {
            String sub = joinTokens(t, 2);
            List<IrOp> inner = parseCommandMulti(sub, line, isMacroLine, objKinds, pool, paramTypes);
            return List.of(new IrOp.ReturnOp(null, false, true, new Region(inner), line));
        }
        if (arg.startsWith("$(") && arg.endsWith(")")) {
            String p = arg.substring(2, arg.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.INT);
            return List.of(new IrOp.ReturnOp(new ValueExpr.MacroParamRef(p), false, false, Region.EMPTY, line));
        }
        int v = Integer.parseInt(arg);
        return List.of(new IrOp.ReturnOp(new ValueExpr.IntConst(v), false, false, Region.EMPTY, line));
    }

    // ---- Helper parsers ----

    private CoordExpr parseCoord(String sx, String sy, String sz, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        CoordExpr.CoordComponent cx = CoordExpr.CoordComponent.parse(sx);
        CoordExpr.CoordComponent cy = CoordExpr.CoordComponent.parse(sy);
        CoordExpr.CoordComponent cz = CoordExpr.CoordComponent.parse(sz);
        if (cx.isMacro()) paramTypes.put(cx.macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
        if (cy.isMacro()) paramTypes.put(cy.macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
        if (cz.isMacro()) paramTypes.put(cz.macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
        return new CoordExpr(cx, cy, cz);
    }

    private RotExpr parseRot(String syaw, String spitch, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        RotExpr.RotComponent yaw = RotExpr.RotComponent.parse(syaw);
        RotExpr.RotComponent pitch = RotExpr.RotComponent.parse(spitch);
        if (yaw.isMacro()) paramTypes.put(yaw.macroParam(), MacroParamSchema.MacroParamType.FLOAT);
        if (pitch.isMacro()) paramTypes.put(pitch.macroParam(), MacroParamSchema.MacroParamType.FLOAT);
        return new RotExpr(yaw, pitch);
    }

    private NbtValueExpr parseNbtValueExpr(String raw, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        String s = raw.trim();
        if (!containsMacroVar(s)) {
            return new NbtValueExpr.Literal(NbtValue.parseSnbt(s));
        }
        if (s.startsWith("$(") && s.endsWith(")") && countMacroVars(s) == 1) {
            String p = s.substring(2, s.length() - 1);
            paramTypes.putIfAbsent(p, MacroParamSchema.MacroParamType.ANY);
            return new NbtValueExpr.MacroParam(p);
        }
        if (s.startsWith("{") && s.endsWith("}")) {
            String inner = s.substring(1, s.length() - 1).trim();
            Map<String, NbtValueExpr> entries = new LinkedHashMap<>();
            if (!inner.isEmpty()) {
                for (String kv : splitTopLevel(inner, ',')) {
                    int colon = findTopLevelColon(kv);
                    if (colon <= 0) throw new IllegalArgumentException("Bad SNBT compound entry: " + kv);
                    String k = kv.substring(0, colon).trim();
                    if ((k.startsWith("\"") && k.endsWith("\"")) || (k.startsWith("'") && k.endsWith("'"))) {
                        k = k.substring(1, k.length() - 1);
                    }
                    String v = kv.substring(colon + 1).trim();
                    entries.put(k, parseNbtValueExpr(v, paramTypes));
                }
            }
            return new NbtValueExpr.MacroTemplateCompound(entries);
        }
        if (s.startsWith("[") && s.endsWith("]")) {
            String inner = s.substring(1, s.length() - 1).trim();
            List<NbtValueExpr> elems = new ArrayList<>();
            if (!inner.isEmpty()) {
                for (String item : splitTopLevel(inner, ',')) {
                    elems.add(parseNbtValueExpr(item.trim(), paramTypes));
                }
            }
            return new NbtValueExpr.MacroTemplateList(elems);
        }
        throw new IllegalArgumentException("Cannot lift embedded macro SNBT token: " + raw);
    }

    private static ScoreSlot makeSlot(ScoreHolder holder, String obj, Map<String, ObjectiveKind> objKinds) {
        boolean isDummy = objKinds.getOrDefault(obj, ObjectiveKind.DUMMY) == ObjectiveKind.DUMMY;
        return new ScoreSlot(holder, obj, isDummy);
    }

    private static IrOp makeFallback(String rawText, int line, boolean isMacroLine, ConstPool.Builder pool) {
        String trimmed = rawText.trim();
        int sp = trimmed.indexOf(' ');
        String verb = sp < 0 ? trimmed : trimmed.substring(0, sp);
        VisualAudioKind va = VisualAudioKind.fromVerb(verb);
        int constId = pool.add(trimmed);
        if (isMacroLine && containsMacroVar(trimmed)) {
            EffectSummary eff = va != null ? EffectSummary.AUDIO_VISUAL_ONLY : EffectSummary.OPAQUE_BARRIER;
            return new IrOp.MacroOpaqueLine(constId, trimmed, extractMacroVars(trimmed), line, eff);
        }
        if (va != null) {
            return new IrOp.VisualAudioCmd(va, constId, trimmed, line);
        }
        return new IrOp.OpaqueCmd(constId, trimmed, line, EffectSummary.OPAQUE_BARRIER);
    }

    private static boolean isTopLevelDynamicControlFlow(String body) {
        List<String> toks = tokenize(body.trim());
        if (toks.isEmpty()) return true;
        String head = toks.get(0);
        if (containsMacroVar(head)) return true;
        return head.equals("execute") && toks.size() >= 2 && containsMacroVar(toks.get(1));
    }

    private static boolean containsMacroVar(String s) {
        return s.contains("$(");
    }

    private static int countMacroVars(String s) {
        int count = 0;
        Matcher m = MACRO_VAR_PATTERN.matcher(s);
        while (m.find()) count++;
        return count;
    }

    public static List<String> extractMacroVars(String s) {
        Set<String> vars = new LinkedHashSet<>();
        Matcher m = MACRO_VAR_PATTERN.matcher(s);
        while (m.find()) {
            vars.add(m.group(1));
        }
        return new ArrayList<>(vars);
    }

    // ---- Predicate JSON Lifter ----

    @SuppressWarnings("unchecked")
    private static PredExpr liftPredicateJson(ResourceId id, Object json) {
        if (!(json instanceof Map<?, ?> map)) {
            return new PredExpr.OpaquePredicate(id, -1);
        }
        String cond = Objects.toString(map.get("condition"), "");
        if (!cond.contains(":")) cond = "minecraft:" + cond;
        return switch (cond) {
            case "minecraft:random_chance" -> {
                Object chance = map.get("chance");
                double p = chance instanceof Number n ? n.doubleValue() : 0.0;
                yield new PredExpr.RandomChance(p);
            }
            case "minecraft:inverted" -> new PredExpr.Inverted(liftPredicateJson(id, map.get("term")));
            case "minecraft:all_of" -> {
                List<PredExpr> terms = new ArrayList<>();
                if (map.get("terms") instanceof List<?> list) {
                    for (Object item : list) terms.add(liftPredicateJson(id, item));
                }
                yield new PredExpr.AllOf(terms);
            }
            case "minecraft:any_of" -> {
                List<PredExpr> terms = new ArrayList<>();
                if (map.get("terms") instanceof List<?> list) {
                    for (Object item : list) terms.add(liftPredicateJson(id, item));
                }
                yield new PredExpr.AnyOf(terms);
            }
            case "minecraft:entity_properties" -> {
                String entityType = null;
                Boolean onGround = null;
                Boolean sneaking = null;
                if (map.get("predicate") instanceof Map<?, ?> pred) {
                    if (pred.get("type") instanceof String t) entityType = SelectorPlan.normalizeEntityType(t);
                    if (pred.get("flags") instanceof Map<?, ?> flags) {
                        if (flags.get("is_sneaking") instanceof Boolean b) sneaking = b;
                        if (flags.get("is_on_ground") instanceof Boolean b) onGround = b;
                    }
                }
                yield new PredExpr.EntityProps(entityType, Set.of(), Set.of(), Map.of(), onGround, sneaking);
            }
            default -> new PredExpr.OpaquePredicate(id, -1);
        };
    }

    // ---- Line Preprocessor & Tokenizer ----

    private record LogicalLine(int lineNumber, String text) {}

    private static List<LogicalLine> preprocessLines(String content) {
        String[] rawLines = content.split("\\r?\\n");
        List<LogicalLine> result = new ArrayList<>();
        StringBuilder acc = null;
        int startLine = 0;

        for (int idx = 0; idx < rawLines.length; idx++) {
            String line = rawLines[idx].trim();
            if (acc == null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                startLine = idx + 1;
                if (line.endsWith("\\")) {
                    acc = new StringBuilder(line.substring(0, line.length() - 1));
                } else {
                    result.add(new LogicalLine(startLine, line));
                }
            } else {
                if (line.endsWith("\\")) {
                    acc.append(line, 0, line.length() - 1);
                } else {
                    acc.append(line);
                    result.add(new LogicalLine(startLine, acc.toString().trim()));
                    acc = null;
                }
            }
        }
        if (acc != null) {
            result.add(new LogicalLine(startLine, acc.toString().trim()));
        }
        return result;
    }

    /**
     * Splits a command line on whitespace while keeping quoted strings, {@code {...}},
     * and {@code [...]} intact as single tokens.
     */
    static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int braceDepth = 0;
        int bracketDepth = 0;
        boolean inQuote = false;
        char quoteChar = 0;

        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote) {
                cur.append(c);
                if (c == '\\' && i + 1 < line.length()) {
                    cur.append(line.charAt(++i));
                } else if (c == quoteChar) {
                    inQuote = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inQuote = true;
                quoteChar = c;
                cur.append(c);
            } else if (c == '{') {
                braceDepth++;
                cur.append(c);
            } else if (c == '}') {
                braceDepth = Math.max(0, braceDepth - 1);
                cur.append(c);
            } else if (c == '[') {
                bracketDepth++;
                cur.append(c);
            } else if (c == ']') {
                bracketDepth = Math.max(0, bracketDepth - 1);
                cur.append(c);
            } else if (Character.isWhitespace(c) && braceDepth == 0 && bracketDepth == 0) {
                if (!cur.isEmpty()) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    private static String joinTokens(List<String> tokens, int start) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < tokens.size(); i++) {
            if (i > start) sb.append(' ');
            sb.append(tokens.get(i));
        }
        return sb.toString();
    }

    private static List<String> splitTopLevel(String s, char sep) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        char quoteChar = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\') { i++; continue; }
                if (c == quoteChar) inQuote = false;
            } else {
                if (c == '"' || c == '\'') { inQuote = true; quoteChar = c; }
                else if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                else if (c == sep && depth == 0) {
                    out.add(s.substring(start, i));
                    start = i + 1;
                }
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static int findTopLevelColon(String s) {
        int depth = 0;
        boolean inQuote = false;
        char quoteChar = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\') { i++; continue; }
                if (c == quoteChar) inQuote = false;
            } else {
                if (c == '"' || c == '\'') { inQuote = true; quoteChar = c; }
                else if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                else if (c == ':' && depth == 0) return i;
            }
        }
        return -1;
    }
}
