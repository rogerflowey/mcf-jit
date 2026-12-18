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
 * Standalone {@code .mcfunction} text lifter and datapack loader (directory or {@code .zip})
 * targeting Orthogonal Minimal Core IR v2 (10 fixed structural {@link IrOp}s + unified
 * {@link StateLoc} + unified {@link Expr} + declarative {@link OpRegistry}).
 */
public final class McFunctionParser {

    private static final Pattern MACRO_VAR_PATTERN = Pattern.compile("\\$\\(([A-Za-z0-9_]+)\\)");

    private final AtomicInteger callSiteSeq = new AtomicInteger(1);
    private final AtomicInteger localSeq = new AtomicInteger(1);
    // === PREDICATE IR V2 ===
    private java.util.function.Function<String, String> activePredicateResolver;

    public IrFunction parseFunction(ResourceId id, String content) {
        return parseFunction(id, content, Map.of(), null, null);
    }

    public IrFunction parseFunction(ResourceId id, String content, Map<String, ObjectiveKind> objectiveKinds) {
        return parseFunction(id, content, objectiveKinds, null, null);
    }

    public IrFunction parseFunction(
            ResourceId id,
            String content,
            Map<String, ObjectiveKind> objectiveKinds,
            String sourceFile
    ) {
        return parseFunction(id, content, objectiveKinds, sourceFile, null);
    }

    // === PREDICATE IR V2 ===
    public IrFunction parseFunction(
            ResourceId id,
            String content,
            Map<String, ObjectiveKind> objectiveKinds,
            String sourceFile,
            java.util.function.Function<String, String> predicateJsonResolver
    ) {
        java.util.function.Function<String, String> prevResolver = this.activePredicateResolver;
        this.activePredicateResolver = predicateJsonResolver;
        try {
            return parseFunctionInternal(id, content, objectiveKinds, sourceFile);
        } finally {
            this.activePredicateResolver = prevResolver;
        }
    }

    private IrFunction parseFunctionInternal(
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
                    if (!isOpaqueOrMacroTemplate(op)) {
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

    private static boolean isOpaqueOrMacroTemplate(IrOp op) {
        return op instanceof IrOp.Intrinsic intr
                && (intr.desc().category() == OpDesc.OpCategory.MACRO_TEMPLATE
                || intr.desc().category() == OpDesc.OpCategory.OPAQUE);
    }

    /**
     * Parses a datapack directory or {@code .zip} archive into an {@link IrPack},
     * including any {@code overlays.entries[].directory} overlays declared in {@code pack.mcmeta}
     * (applied in declared order after base {@code data/}, with later overlays overriding earlier ones).
     */
    public IrPack parsePack(Path datapackPath) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        if (Files.isDirectory(datapackPath)) {
            try (Stream<Path> walk = Files.walk(datapackPath)) {
                List<Path> sorted = walk.filter(Files::isRegularFile).sorted().toList();
                for (Path p : sorted) {
                    String rel = normalizeRelPath(datapackPath.relativize(p).toString());
                    if (isRelevantPackEntry(rel)) {
                        files.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                    }
                }
            }
        } else if (Files.isRegularFile(datapackPath) && datapackPath.toString().endsWith(".zip")) {
            try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(datapackPath))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.isDirectory()) {
                        String rel = normalizeRelPath(entry.getName());
                        if (isRelevantPackEntry(rel)) {
                            files.put(rel, new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        } else {
            throw new IOException("Unsupported datapack path: " + datapackPath);
        }

        // Build ordered list of data roots: base "data/" first, then each pack.mcmeta overlay "<dir>/data/"
        List<String> dataRoots = new ArrayList<>();
        dataRoots.add("data/");
        String packMcmeta = files.get("pack.mcmeta");
        if (packMcmeta != null) {
            for (String overlayDir : parseOverlayDirectories(packMcmeta)) {
                dataRoots.add(overlayDir + "/data/");
            }
        }

        PackSourceBuilder builder = new PackSourceBuilder();
        for (String dataRoot : dataRoots) {
            for (var e : files.entrySet()) {
                String rel = e.getKey();
                if (!rel.startsWith(dataRoot)) continue;
                String rest = rel.substring(dataRoot.length());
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
        }
        return builder.build(this);
    }

    private static String normalizeRelPath(String raw) {
        String rel = raw.replace('\\', '/');
        while (rel.startsWith("./")) rel = rel.substring(2);
        while (rel.startsWith("/")) rel = rel.substring(1);
        return rel;
    }

    private static boolean isRelevantPackEntry(String rel) {
        if (rel.equals("pack.mcmeta") || rel.endsWith(".mcfunction")) {
            return true;
        }
        return rel.endsWith(".json")
                && (rel.contains("/tags/function/")
                || rel.contains("/tags/functions/")
                || rel.contains("/predicate/")
                || rel.contains("/predicates/"));
    }

    /**
     * Parses {@code overlays.entries[].directory} from a datapack's {@code pack.mcmeta} JSON
     * in declared order using {@link MiniJson} (zero external dependencies).
     */
    static List<String> parseOverlayDirectories(String packMcmetaJson) {
        List<String> dirs = new ArrayList<>();
        try {
            Object parsed = MiniJson.parse(packMcmetaJson);
            if (!(parsed instanceof Map<?, ?> root)) return dirs;
            Object overlaysObj = root.get("overlays");
            if (!(overlaysObj instanceof Map<?, ?> overlays)) return dirs;
            Object entriesObj = overlays.get("entries");
            if (!(entriesObj instanceof List<?> entries)) return dirs;
            for (Object item : entries) {
                if (item instanceof Map<?, ?> entry && entry.get("directory") instanceof String rawDir) {
                    String dir = normalizeRelPath(rawDir);
                    while (dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
                    if (!dir.isEmpty() && !dir.equals(".") && !dir.contains("..")) {
                        dirs.add(dir);
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Malformed pack.mcmeta: fall back cleanly to base data/ only
        }
        return dirs;
    }

    /**
     * Ergonomic builder for constructing an {@link IrPack} from raw {@code .mcfunction} sources,
     * tags, predicates, and scoreboard objective metadata.
     */
    public static final class PackSourceBuilder {
        private final Map<ResourceId, FunctionSource> sources = new LinkedHashMap<>();
        private final Map<ResourceId, List<ResourceId>> tags = new LinkedHashMap<>();
        private final Map<ResourceId, PredExpr> predicates = new LinkedHashMap<>();
        // === PREDICATE IR V2 ===
        private final Map<ResourceId, String> predicateJsons = new LinkedHashMap<>();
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
            // === PREDICATE IR V2 ===
            predicateJsons.put(predId, json);
            try {
                Object parsed = MiniJson.parse(json);
                predicates.put(predId, liftPredicateJson(predId, parsed));
            } catch (RuntimeException ignored) {
                predicates.put(predId, new PredExpr.OpaquePredicate(predId, -1));
            }
            return this;
        }

        // === PREDICATE IR V2 ===
        public PackSourceBuilder predicateJson(String id, String json) {
            return predicateJson(ResourceId.parse(id), json);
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
            // Pass 1: discover scoreboard objectives add <name> <criteria>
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

            // Pass 2: parse all functions
            IrPack.Builder packBuilder = IrPack.builder();
            for (var e : resolvedKinds.entrySet()) {
                packBuilder.objectiveKind(e.getKey(), e.getValue());
            }
            // === PREDICATE IR V2 ===
            java.util.function.Function<String, String> predResolver = predicateJsons.isEmpty()
                    ? null
                    : idStr -> predicateJsons.get(ResourceId.parse(idStr));
            Map<ResourceId, IrFunction> parsedFns = new LinkedHashMap<>();
            for (var e : sources.entrySet()) {
                IrFunction fn = parser.parseFunction(e.getKey(), e.getValue().content(), resolvedKinds,
                        e.getValue().sourceFile(), predResolver);
                parsedFns.put(e.getKey(), fn);
            }

            // Pass 3: classify ParamMacro -> DynamicMacro if callee is DYNAMIC_MACRO
            for (var e : parsedFns.entrySet()) {
                IrFunction fn = e.getValue();
                packBuilder.addFunction(fn.withBody(relinkMacroCalls(fn.body(), parsedFns)));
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
            if (op instanceof IrOp.Call call && call.target() instanceof Callee.ParamMacro pm) {
                IrFunction callee = fns.get(pm.target());
                if (callee != null && callee.kind() == FunctionKind.DYNAMIC_MACRO) {
                    Callee.DynamicMacro dm = new Callee.DynamicMacro(
                            pm.target(), pm.boundArgNames(), pm.argStorageNs(), pm.argStoragePath(),
                            pm.argEntityTarget(), pm.argEntityPath());
                    out.add(new IrOp.Call(dm, call.args(), call.callSiteId(), call.sourceLine()));
                    continue;
                }
            }
            out.add(op.mapRegions(r -> relinkMacroCalls(r, fns)));
        }
        return new Region(out);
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

        if (containsMacroVar(head)) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine));
        }

        VisualAudioKind vaKind = VisualAudioKind.fromVerb(head);
        if (vaKind != null) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine));
        }

        try {
            return switch (head) {
                case "scoreboard" -> parseScoreboard(tokens, trimmed, lineNum, isMacroLine, objKinds, paramTypes);
                case "execute" -> parseExecute(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                case "data" -> parseData(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "tp", "teleport" -> parseTeleport(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "rotate" -> parseRotate(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "kill" -> parseKill(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "tag" -> parseTag(tokens, trimmed, lineNum, isMacroLine);
                case "function" -> parseFunctionCall(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "return" -> parseReturn(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                default -> List.of(makeFallback(trimmed, lineNum, isMacroLine));
            };
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            return List.of(makeFallback(trimmed, lineNum, isMacroLine));
        }
    }

    private List<IrOp> parseScoreboard(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() >= 5 && t.get(1).equals("objectives") && t.get(2).equals("add")) {
            String obj = t.get(3);
            String criteria = t.get(4);
            objKinds.putIfAbsent(obj, criteria.equals("dummy") ? ObjectiveKind.DUMMY : ObjectiveKind.CRITERION);
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        if (t.size() < 4 || !t.get(1).equals("players")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String action = t.get(2);
        String holderRaw = t.get(3);
        if (containsMacroVar(holderRaw) && !(holderRaw.startsWith("$(") && holderRaw.endsWith(")"))) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        ScoreHolder holder = ScoreHolder.parse(holderRaw);
        if (holder instanceof ScoreHolder.MacroHolder mh) {
            paramTypes.put(mh.paramName(), MacroParamSchema.MacroParamType.STRING);
        }

        if (action.equals("reset")) {
            if (t.size() >= 5) {
                String obj = t.get(4);
                if (containsMacroVar(obj)) return List.of(makeFallback(raw, line, isMacroLine));
                ScoreSlot slot = makeSlot(holder, obj, objKinds);
                if (isComplexHolder(holder)) {
                    return List.of(complexScoreOp(slot, ScoreArithKind.RESET, Expr.ZERO_INT, line));
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET, List.of(Expr.Const.ofObj(slot)), -1, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }

        if (t.size() < 5) return List.of(makeFallback(raw, line, isMacroLine));
        String obj = t.get(4);
        if (containsMacroVar(obj)) return List.of(makeFallback(raw, line, isMacroLine));
        ScoreSlot dst = makeSlot(holder, obj, objKinds);
        StateLoc.Score dstLoc = new StateLoc.Score(dst);
        boolean complexDst = isComplexHolder(holder);

        return switch (action) {
            case "get" -> List.of(complexDst
                    ? complexScoreOp(dst, ScoreArithKind.GET, Expr.ZERO_INT, line)
                    : new IrOp.Intrinsic(OpRegistry.SCORE_GET, List.of(Expr.Const.ofObj(dst)), -1, line));
            case "enable" -> List.of(complexDst
                    ? complexScoreOp(dst, ScoreArithKind.ENABLE, Expr.ZERO_INT, line)
                    : new IrOp.Intrinsic(OpRegistry.SCORE_ENABLE, List.of(Expr.Const.ofObj(dst)), -1, line));
            case "set", "add", "remove" -> {
                if (t.size() < 6) yield List.of(makeFallback(raw, line, isMacroLine));
                ScoreArithKind kind = switch (action) {
                    case "set" -> ScoreArithKind.SET;
                    case "add" -> ScoreArithKind.ADD;
                    default -> ScoreArithKind.SUB;
                };
                Expr rhs = parseScoreIntExpr(t.get(5), paramTypes);
                if (complexDst) {
                    yield List.of(complexScoreOp(dst, kind, rhs, line));
                }
                Expr val = switch (kind) {
                    case SET -> rhs;
                    case ADD -> Expr.add(new Expr.Load(dstLoc, ValueType.INT), rhs, ValueType.INT);
                    default -> Expr.sub(new Expr.Load(dstLoc, ValueType.INT), rhs, ValueType.INT);
                };
                yield List.of(new IrOp.WriteState(dstLoc, val, true, line));
            }
            case "operation" -> {
                if (t.size() < 8) yield List.of(makeFallback(raw, line, isMacroLine));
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
                if (containsMacroVar(srcObj)) yield List.of(makeFallback(raw, line, isMacroLine));
                ScoreHolder srcHolder = ScoreHolder.parse(srcHolderRaw);
                if (srcHolder instanceof ScoreHolder.MacroHolder mh) {
                    paramTypes.put(mh.paramName(), MacroParamSchema.MacroParamType.STRING);
                }
                ScoreSlot src = makeSlot(srcHolder, srcObj, objKinds);
                StateLoc.Score srcLoc = new StateLoc.Score(src);
                Expr srcLoad = new Expr.Load(srcLoc, ValueType.INT);
                if (complexDst || isComplexHolder(srcHolder)) {
                    yield List.of(complexScoreOp(dst, kind, srcLoad, line));
                }
                yield switch (kind) {
                    case ASSIGN -> List.of(new IrOp.WriteState(dstLoc, srcLoad, true, line));
                    case ADD -> List.of(new IrOp.WriteState(dstLoc, Expr.add(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                    case SUB -> List.of(new IrOp.WriteState(dstLoc, Expr.sub(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                    case MUL -> List.of(new IrOp.WriteState(dstLoc, Expr.mul(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                    case MIN -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MIN, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                    case MAX -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MAX, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                    case DIV -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_DIV, List.of(Expr.Const.ofObj(dst), srcLoad), -1, line));
                    case MOD -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MOD, List.of(Expr.Const.ofObj(dst), srcLoad), -1, line));
                    case SWAP -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_SWAP, List.of(Expr.Const.ofObj(dst), Expr.Const.ofObj(src)), -1, line));
                    default -> List.of(makeFallback(raw, line, isMacroLine));
                };
            }
            default -> List.of(makeFallback(raw, line, isMacroLine));
        };
    }

    private static boolean isComplexHolder(ScoreHolder h) {
        return h instanceof ScoreHolder.Selected || h instanceof ScoreHolder.MacroHolder;
    }

    private static IrOp.Intrinsic complexScoreOp(ScoreSlot dst, ScoreArithKind kind, Expr rhsExpr, int line) {
        return new IrOp.Intrinsic(
                OpRegistry.SCORE_OP_COMPLEX,
                List.of(Expr.Const.ofObj(dst), Expr.Const.ofInt(kind.ordinal()), Expr.Const.ofObj(rhsExpr)),
                -1, line);
    }

    private Expr parseScoreIntExpr(String token, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (token.startsWith("$(") && token.endsWith(")")) {
            String p = token.substring(2, token.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.INT);
            return new Expr.MacroArg(p, ValueType.INT);
        }
        return Expr.Const.ofInt(Integer.parseInt(token));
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
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            switch (kw) {
                case "run" -> {
                    String subCmd = joinTokens(t, i + 1);
                    leafOps = parseCommandMulti(subCmd, line, isMacroLine, objKinds, pool, paramTypes);
                    i = t.size();
                }
                case "as" -> {
                    String selRaw = t.get(++i);
                    if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    SelectorPlan sel = SelectorPlan.parse(selRaw);
                    int elemLocal = localSeq.getAndIncrement();
                    frames.add(body -> {
                        List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                        inner.add(new IrOp.WriteState(
                                StateLoc.CTX_EXECUTOR,
                                new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY),
                                false, line));
                        inner.addAll(body.ops());
                        return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, new Region(inner), line));
                    });
                    i++;
                }
                case "at" -> {
                    String selRaw = t.get(++i);
                    if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    SelectorPlan sel = SelectorPlan.parse(selRaw);
                    if (sel.isSelfOnly()) {
                        frames.add(body -> wrapCtxWrites(
                                List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                List.of(
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                ), body, line));
                    } else if (sel.isSingleEntity()) {
                        int eLocal = localSeq.getAndIncrement();
                        EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
                        frames.add(body -> {
                            Region guardedBody = wrapCtxWrites(
                                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                    ), body, line);
                            IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                    List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                            Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                    new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                            IrOp guard = new IrOp.If(notNull, guardedBody, Region.EMPTY, false, line);
                            return Region.of(resolve, guard);
                        });
                    } else {
                        int elemLocal = localSeq.getAndIncrement();
                        EntityRef eRef = new EntityRef.EntityLocal(elemLocal, false);
                        frames.add(body -> {
                            Region iterBody = wrapCtxWrites(
                                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                    ), body, line);
                            return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, iterBody, line));
                        });
                    }
                    i++;
                }
                case "on" -> {
                    String relRaw = t.get(++i);
                    if (containsMacroVar(relRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    EntityRelation rel = EntityRelation.parse(relRaw);
                    int elemLocal = localSeq.getAndIncrement();
                    frames.add(body -> {
                        List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                        inner.add(new IrOp.WriteState(
                                StateLoc.CTX_EXECUTOR,
                                new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY),
                                false, line));
                        inner.addAll(body.ops());
                        return Region.of(new IrOp.ForEachEntity(SelectorPlan.SELF, rel, elemLocal, new Region(inner), line));
                    });
                    i++;
                }
                case "positioned" -> {
                    if (i + 1 < t.size() && t.get(i + 1).equals("as")) {
                        String selRaw = t.get(i + 2);
                        if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                        SelectorPlan sel = SelectorPlan.parse(selRaw);
                        if (sel.isSelfOnly()) {
                            frames.add(body -> wrapCtxWrites(
                                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE)
                                    ), body, line));
                        } else {
                            int eLocal = localSeq.getAndIncrement();
                            EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
                            frames.add(body -> {
                                Region guarded = wrapCtxWrites(
                                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE)
                                        ), body, line);
                                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                        new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
                            });
                        }
                        i += 3;
                    } else {
                        CoordExpr coord = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                        Expr[] xyz = coordToExprs(coord);
                        frames.add(body -> wrapCtxWrites(
                                List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                                List.of(xyz[0], xyz[1], xyz[2]), body, line));
                        i += 4;
                    }
                }
                case "rotated" -> {
                    if (i + 1 < t.size() && t.get(i + 1).equals("as")) {
                        String selRaw = t.get(i + 2);
                        if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                        SelectorPlan sel = SelectorPlan.parse(selRaw);
                        if (sel.isSelfOnly()) {
                            frames.add(body -> wrapCtxWrites(
                                    List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                            new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                    ), body, line));
                        } else {
                            int eLocal = localSeq.getAndIncrement();
                            EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
                            frames.add(body -> {
                                Region guarded = wrapCtxWrites(
                                        List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                        ), body, line);
                                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                        new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
                            });
                        }
                        i += 3;
                    } else {
                        RotExpr rot = parseRot(t.get(i + 1), t.get(i + 2), paramTypes);
                        Expr[] yp = rotToExprs(rot);
                        frames.add(body -> wrapCtxWrites(
                                List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                List.of(yp[0], yp[1]), body, line));
                        i += 3;
                    }
                }
                case "anchored" -> {
                    String a = t.get(++i);
                    if (containsMacroVar(a)) return List.of(makeFallback(raw, line, isMacroLine));
                    AnchorKind kind = a.equals("eyes") ? AnchorKind.EYES : AnchorKind.FEET;
                    frames.add(body -> wrapCtxWrites(
                            List.of(StateLoc.CTX_ANCHOR),
                            List.of(Expr.Const.ofInt(kind.flagBit())), body, line));
                    i++;
                }
                case "align" -> {
                    String al = t.get(++i);
                    if (containsMacroVar(al)) return List.of(makeFallback(raw, line, isMacroLine));
                    int mask = StateLoc.parseAlignMask(al);
                    List<StateLoc> slots = new ArrayList<>(3);
                    List<Expr> vals = new ArrayList<>(3);
                    if ((mask & StateLoc.ALIGN_X) != 0) {
                        slots.add(StateLoc.CTX_X);
                        vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.DOUBLE));
                    }
                    if ((mask & StateLoc.ALIGN_Y) != 0) {
                        slots.add(StateLoc.CTX_Y);
                        vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), ValueType.DOUBLE));
                    }
                    if ((mask & StateLoc.ALIGN_Z) != 0) {
                        slots.add(StateLoc.CTX_Z);
                        vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), ValueType.DOUBLE));
                    }
                    frames.add(body -> wrapCtxWrites(slots, vals, body, line));
                    i++;
                }
                case "in" -> {
                    String dimRaw = t.get(++i);
                    if (containsMacroVar(dimRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    ResourceId dim = ResourceId.parse(dimRaw);
                    frames.add(body -> wrapCtxWrites(
                            List.of(StateLoc.CTX_DIM),
                            List.of(Expr.Const.ofString(dim.toString())), body, line));
                    i++;
                }
                case "summon" -> {
                    String typeRaw = t.get(++i);
                    if (containsMacroVar(typeRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    ResourceId typeId = ResourceId.parse(typeRaw);
                    int savedExec = localSeq.getAndIncrement();
                    int spawned = localSeq.getAndIncrement();
                    frames.add(body -> {
                        List<IrOp> inner = new ArrayList<>(body.ops().size() + 3);
                        inner.add(IrOp.readState(StateLoc.CTX_EXECUTOR, savedExec, ValueType.ENTITY, line));
                        inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                                new Expr.Load(new StateLoc.Local(spawned, ValueType.ENTITY), ValueType.ENTITY),
                                false, line));
                        inner.addAll(body.ops());
                        inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                                new Expr.Load(new StateLoc.Local(savedExec, ValueType.ENTITY), ValueType.ENTITY),
                                false, line));
                        IrOp summon = new IrOp.Intrinsic(OpRegistry.SUMMON_ENTITY,
                                List.of(Expr.Const.ofObj(typeId)), spawned, line);
                        Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                new Expr.Load(new StateLoc.Local(spawned, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                        return Region.of(summon, new IrOp.If(notNull, new Region(inner), Region.EMPTY, false, line));
                    });
                    i++;
                }
                case "if", "unless" -> {
                    boolean negated = kw.equals("unless");
                    String condKind = t.get(++i);
                    if (containsMacroVar(condKind)) return List.of(makeFallback(raw, line, isMacroLine));
                    if (condKind.equals("function")) {
                        String fnTok = t.get(++i);
                        if (containsMacroVar(fnTok)) return List.of(makeFallback(raw, line, isMacroLine));
                        Callee callee = fnTok.startsWith("#")
                                ? new Callee.Tag(ResourceId.parse(fnTok.substring(1)))
                                : new Callee.Direct(ResourceId.parse(fnTok));
                        int predLocal = localSeq.getAndIncrement();
                        frames.add(body -> {
                            IrOp callPred = new IrOp.Intrinsic(OpRegistry.CALL_FUNCTION_PRED,
                                    List.of(Expr.Const.ofObj(callee)), predLocal, line);
                            Expr resExpr = new Expr.Load(new StateLoc.Local(predLocal, ValueType.BOOL), ValueType.BOOL);
                            Expr condExpr = negated ? Expr.not(resExpr) : resExpr;
                            return Region.of(callPred, new IrOp.If(condExpr, body, Region.EMPTY, true, line));
                        });
                        i++;
                        continue;
                    }
                    Expr cond;
                    switch (condKind) {
                        case "score" -> {
                            String lh = t.get(++i);
                            String lo = t.get(++i);
                            String op = t.get(++i);
                            if (containsMacroVar(lh) || containsMacroVar(lo) || containsMacroVar(op)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            ScoreSlot lhs = makeSlot(ScoreHolder.parse(lh), lo, objKinds);
                            if (op.equals("matches")) {
                                String rangeRaw = t.get(++i);
                                if (containsMacroVar(rangeRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                                ScoreRange range = ScoreRange.parse(rangeRaw);
                                cond = Expr.scoreMatches(lhs, range);
                            } else {
                                String rh = t.get(++i);
                                String ro = t.get(++i);
                                if (containsMacroVar(rh) || containsMacroVar(ro)) {
                                    return List.of(makeFallback(raw, line, isMacroLine));
                                }
                                CompareOp cmp = CompareOp.parse(op);
                                ScoreSlot rhs = makeSlot(ScoreHolder.parse(rh), ro, objKinds);
                                StateLoc.Score lLoc = new StateLoc.Score(lhs);
                                StateLoc.Score rLoc = new StateLoc.Score(rhs);
                                cond = Expr.and(
                                        new Expr.HasState(lLoc),
                                        Expr.and(
                                                new Expr.HasState(rLoc),
                                                new Expr.Binary(Expr.BinaryOp.fromCompareOp(cmp),
                                                        new Expr.Load(lLoc, ValueType.INT),
                                                        new Expr.Load(rLoc, ValueType.INT),
                                                        ValueType.BOOL)));
                            }
                            i++;
                        }
                        case "entity" -> {
                            String selRaw = t.get(++i);
                            if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                            cond = new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(SelectorPlan.parse(selRaw))));
                            i++;
                        }
                        case "block" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            String blkRaw = t.get(i + 4);
                            Expr[] xyz = coordToExprs(pos);
                            if (blkRaw.startsWith("$(") && blkRaw.endsWith(")") && countMacroVars(blkRaw) == 1) {
                                String pname = blkRaw.substring(2, blkRaw.length() - 1);
                                paramTypes.putIfAbsent(pname, MacroParamSchema.MacroParamType.STRING);
                                cond = new Expr.Query(OpRegistry.BLOCK_MATCHES_DYNAMIC,
                                        List.of(xyz[0], xyz[1], xyz[2], new Expr.MacroArg(pname, ValueType.STRING)));
                            } else if (containsMacroVar(blkRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            } else {
                                BlockMatcher matcher = BlockMatcher.parse(blkRaw);
                                cond = new Expr.Query(OpRegistry.BLOCK_MATCHES,
                                        List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(matcher)));
                            }
                            i += 5;
                        }
                        case "data" -> {
                            String dataKind = t.get(++i);
                            if (dataKind.equals("storage")) {
                                String nsRaw = t.get(++i);
                                String pathRaw = t.get(++i);
                                if (containsMacroVar(nsRaw) || containsMacroVar(pathRaw)) {
                                    return List.of(makeFallback(raw, line, isMacroLine));
                                }
                                ResourceId ns = ResourceId.parse(nsRaw);
                                CompiledPath path = CompiledPath.parse(pathRaw);
                                cond = new Expr.HasState(new StateLoc.Storage(ns, path));
                            } else if (dataKind.equals("entity")) {
                                String selRaw = t.get(++i);
                                String pathRaw = t.get(++i);
                                if (containsMacroVar(selRaw) || containsMacroVar(pathRaw)) {
                                    return List.of(makeFallback(raw, line, isMacroLine));
                                }
                                SelectorPlan sel = SelectorPlan.parse(selRaw);
                                CompiledPath path = CompiledPath.parse(pathRaw);
                                cond = new Expr.HasState(new StateLoc.EntityPath(EntityRef.fromSelector(sel), path));
                            } else {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            i++;
                        }
                        case "predicate" -> {
                            // === PREDICATE IR V2 ===
                            String predRaw = t.get(++i);
                            if (containsMacroVar(predRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            if (predRaw.startsWith("{") || predRaw.startsWith("[")) {
                                cond = PredicateLowerer.lowerInline(predRaw, activePredicateResolver, objKinds,
                                        PredicateLowerer.ContextMode.COMMAND).expr();
                            } else {
                                ResourceId predId = ResourceId.parse(predRaw);
                                cond = (activePredicateResolver != null)
                                        ? PredicateLowerer.lowerNamed(predId, activePredicateResolver, objKinds,
                                                PredicateLowerer.ContextMode.COMMAND).expr()
                                        : new Expr.Query(OpRegistry.PREDICATE_EVAL, List.of(Expr.Const.ofObj(predId)));
                            }
                            i++;
                        }
                        case "items" -> {
                            String targetKind = t.get(++i);
                            if (targetKind.equals("entity")) {
                                String selRaw = t.get(++i);
                                if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                                String slotSpec = t.get(++i);
                                String itemPred = t.get(++i);
                                if (containsMacroVar(slotSpec) || containsMacroVar(itemPred)) {
                                    return List.of(makeFallback(raw, line, isMacroLine));
                                }
                                cond = new Expr.Query(OpRegistry.ITEMS_MATCH_ENTITY,
                                        List.of(Expr.Const.ofObj(EntityRef.fromSelector(SelectorPlan.parse(selRaw))),
                                                Expr.Const.ofString(slotSpec), Expr.Const.ofString(itemPred)));
                                i++;
                            } else if (targetKind.equals("block")) {
                                CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                                String slotSpec = t.get(i + 4);
                                String itemPred = t.get(i + 5);
                                if (containsMacroVar(slotSpec) || containsMacroVar(itemPred)) {
                                    return List.of(makeFallback(raw, line, isMacroLine));
                                }
                                Expr[] xyz = coordToExprs(pos);
                                cond = new Expr.Query(OpRegistry.ITEMS_MATCH_BLOCK,
                                        List.of(xyz[0], xyz[1], xyz[2],
                                                Expr.Const.ofString(slotSpec), Expr.Const.ofString(itemPred)));
                                i += 6;
                            } else {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                        }
                        case "loaded" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            Expr[] xyz = coordToExprs(pos);
                            cond = new Expr.Query(OpRegistry.CHUNK_LOADED, List.of(xyz[0], xyz[1], xyz[2]));
                            i += 4;
                        }
                        case "dimension" -> {
                            String dimRaw = t.get(++i);
                            if (containsMacroVar(dimRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                            ResourceId dim = ResourceId.parse(dimRaw);
                            cond = Expr.eq(new Expr.Load(StateLoc.CTX_DIM, ValueType.STRING), Expr.Const.ofString(dim.toString()));
                            i++;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                    }
                    final Expr finalCond = negated ? Expr.not(cond) : cond;
                    frames.add(body -> Region.of(new IrOp.If(finalCond, body, Region.EMPTY, true, line)));
                }
                case "store" -> {
                    String modeTok = t.get(++i);
                    String targetKind = t.get(++i);
                    if (containsMacroVar(modeTok) || containsMacroVar(targetKind)) {
                        return List.of(makeFallback(raw, line, isMacroLine));
                    }
                    StoreMode mode = modeTok.equals("success") ? StoreMode.SUCCESS : StoreMode.RESULT;
                    StateLoc sink;
                    NumericType numType = NumericType.INT;
                    double scale = 1.0;
                    switch (targetKind) {
                        case "score" -> {
                            String sh = t.get(++i);
                            String so = t.get(++i);
                            if (containsMacroVar(sh) || containsMacroVar(so)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            ScoreSlot slot = makeSlot(ScoreHolder.parse(sh), so, objKinds);
                            sink = new StateLoc.Score(slot);
                            i++;
                        }
                        case "storage" -> {
                            String nsRaw = t.get(++i);
                            String pathRaw = t.get(++i);
                            String typeRaw = t.get(++i);
                            String scaleRaw = t.get(++i);
                            if (containsMacroVar(nsRaw) || containsMacroVar(pathRaw)
                                    || containsMacroVar(typeRaw) || containsMacroVar(scaleRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            ResourceId ns = ResourceId.parse(nsRaw);
                            CompiledPath path = CompiledPath.parse(pathRaw);
                            numType = NumericType.parse(typeRaw);
                            scale = Double.parseDouble(scaleRaw);
                            sink = new StateLoc.Storage(ns, path);
                            i++;
                        }
                        case "entity" -> {
                            String selRaw = t.get(++i);
                            String pathRaw = t.get(++i);
                            String typeRaw = t.get(++i);
                            String scaleRaw = t.get(++i);
                            if (containsMacroVar(selRaw) || containsMacroVar(pathRaw)
                                    || containsMacroVar(typeRaw) || containsMacroVar(scaleRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            SelectorPlan sel = SelectorPlan.parse(selRaw);
                            numType = NumericType.parse(typeRaw);
                            scale = Double.parseDouble(scaleRaw);
                            EntityFieldId fieldId = EntityFieldId.fromNbtPath(pathRaw);
                            EntityRef ref = EntityRef.fromSelector(sel);
                            sink = fieldId != null
                                    ? new StateLoc.EntityField(ref, fieldId)
                                    : new StateLoc.EntityPath(ref, CompiledPath.parse(pathRaw));
                            i++;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                    }
                    final StateLoc fSink = sink;
                    final NumericType fNum = numType;
                    final double fScale = scale;
                    frames.add(body -> Region.of(new IrOp.CaptureResult(mode, fSink, fNum, fScale, body, line)));
                }
                default -> {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
            }
        }

        Region current = leafOps == null ? Region.EMPTY : new Region(leafOps);
        for (int f = frames.size() - 1; f >= 0; f--) {
            current = frames.get(f).wrap(current);
        }
        return current.ops();
    }

    /**
     * Wraps {@code body} with explicit {@link IrOp#readState} saves, {@link IrOp.WriteState} updates,
     * and trailing restores targeting 5D {@link StateLoc.Ctx} slots — ZERO {@code CtxScope} op needed!
     */
    private Region wrapCtxWrites(List<StateLoc> ctxSlots, List<Expr> newValues, Region body, int line) {
        int n = ctxSlots.size();
        int[] saveLocals = new int[n];
        List<IrOp> ops = new ArrayList<>(n * 3 + body.ops().size());
        for (int k = 0; k < n; k++) {
            StateLoc slot = ctxSlots.get(k);
            int lid = localSeq.getAndIncrement();
            saveLocals[k] = lid;
            ops.add(IrOp.readState(slot, lid, slot.valueType(), line));
        }
        for (int k = 0; k < n; k++) {
            ops.add(new IrOp.WriteState(ctxSlots.get(k), newValues.get(k), false, line));
        }
        ops.addAll(body.ops());
        for (int k = n - 1; k >= 0; k--) {
            StateLoc slot = ctxSlots.get(k);
            ops.add(new IrOp.WriteState(slot,
                    new Expr.Load(new StateLoc.Local(saveLocals[k], slot.valueType()), slot.valueType()),
                    false, line));
        }
        return new Region(ops);
    }

    @FunctionalInterface
    private interface ExecuteFrame {
        Region wrap(Region body);
    }

    private Expr[] coordToExprs(CoordExpr coord) {
        if (coord.isPureLocal()) {
            Expr lx = coordCompVal(coord.x());
            Expr ly = coordCompVal(coord.y());
            Expr lz = coordCompVal(coord.z());
            Expr yaw = new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT);
            Expr pitch = new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT);
            return new Expr[]{
                    Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), new Expr.LocalDir(0, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
                    Expr.add(new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), new Expr.LocalDir(1, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
                    Expr.add(new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), new Expr.LocalDir(2, yaw, pitch, lx, ly, lz), ValueType.DOUBLE)
            };
        }
        return new Expr[]{
                coordAxisExpr(coord.x(), StateLoc.CTX_X),
                coordAxisExpr(coord.y(), StateLoc.CTX_Y),
                coordAxisExpr(coord.z(), StateLoc.CTX_Z)
        };
    }

    private Expr coordAxisExpr(CoordExpr.CoordComponent c, StateLoc ctxSlot) {
        Expr val = coordCompVal(c);
        if (c.kind() == CoordExpr.CoordKind.RELATIVE) {
            return Expr.add(new Expr.Load(ctxSlot, ValueType.DOUBLE), val, ValueType.DOUBLE);
        }
        return val;
    }

    private Expr coordCompVal(CoordExpr.CoordComponent c) {
        return c.isMacro() ? new Expr.MacroArg(c.macroParam(), ValueType.DOUBLE) : Expr.Const.ofDouble(c.value());
    }

    private Expr[] rotToExprs(RotExpr rot) {
        return new Expr[]{
                rotAxisExpr(rot.yaw(), StateLoc.CTX_YAW),
                rotAxisExpr(rot.pitch(), StateLoc.CTX_PITCH)
        };
    }

    private Expr rotAxisExpr(RotExpr.RotComponent c, StateLoc ctxSlot) {
        Expr val = c.isMacro() ? new Expr.MacroArg(c.macroParam(), ValueType.FLOAT) : Expr.Const.ofFloat(c.value());
        if (c.relative()) {
            return Expr.add(new Expr.Load(ctxSlot, ValueType.FLOAT), val, ValueType.FLOAT);
        }
        return val;
    }

    private List<IrOp> parseData(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() < 4) return List.of(makeFallback(raw, line, isMacroLine));
        String action = t.get(1);
        String targetType = t.get(2);

        if (targetType.equals("storage")) {
            if (containsMacroVar(t.get(3))) return List.of(makeFallback(raw, line, isMacroLine));
            ResourceId ns = ResourceId.parse(t.get(3));
            return switch (action) {
                case "get" -> {
                    if (t.size() >= 5 && containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = t.size() >= 5 ? CompiledPath.parse(t.get(4)) : CompiledPath.ROOT;
                    double scale = t.size() >= 6 ? Double.parseDouble(t.get(5)) : 1.0;
                    yield List.of(storageOp(ns, path, StorageOpKind.GET, NbtValueExpr.NONE, scale, line));
                }
                case "remove" -> {
                    if (containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    yield List.of(storageOp(ns, path, StorageOpKind.REMOVE, NbtValueExpr.NONE, 1.0, line));
                }
                case "merge" -> {
                    NbtValueExpr val = parseNbtValueExpr(joinTokens(t, 4), paramTypes);
                    yield List.of(storageOp(ns, CompiledPath.ROOT, StorageOpKind.MERGE, val, 1.0, line));
                }
                case "modify" -> {
                    if (t.size() < 7 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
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
                                yield List.of(makeFallback(raw, line, isMacroLine));
                            }
                            ResourceId srcNs = ResourceId.parse(t.get(8));
                            CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                            val = new NbtValueExpr.FromStorage(srcNs, srcPath);
                        } else if (fromType.equals("entity")) {
                            if (containsMacroVar(t.get(8)) || (t.size() >= 10 && containsMacroVar(t.get(9)))) {
                                yield List.of(makeFallback(raw, line, isMacroLine));
                            }
                            SelectorPlan sel = SelectorPlan.parse(t.get(8));
                            CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                            val = new NbtValueExpr.FromEntity(EntityRef.fromSelector(sel), srcPath);
                        } else {
                            yield List.of(makeFallback(raw, line, isMacroLine));
                        }
                    } else {
                        yield List.of(makeFallback(raw, line, isMacroLine));
                    }
                    yield List.of(storageOp(ns, path, kind, val, 1.0, line));
                }
                default -> List.of(makeFallback(raw, line, isMacroLine));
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
                return List.of(makeFallback(raw, line, isMacroLine));
            } else {
                ref = EntityRef.fromSelector(SelectorPlan.parse(targetTok));
            }
            return switch (action) {
                case "get" -> {
                    if (t.size() < 5 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    if (field == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    double scale = t.size() >= 6 ? Double.parseDouble(t.get(5)) : 1.0;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_FIELD_READ,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(field), Expr.Const.ofDouble(scale)),
                            localSeq.getAndIncrement(), line));
                }
                case "modify" -> {
                    if (t.size() < 8 || !t.get(5).equals("set") || containsMacroVar(t.get(4))) {
                        yield List.of(makeFallback(raw, line, isMacroLine));
                    }
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    if (field == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    Expr valExpr;
                    if (t.get(6).equals("value")) {
                        valExpr = parseEntityFieldExpr(field, joinTokens(t, 7), paramTypes);
                    } else if (t.get(6).equals("from") && t.size() >= 9 && t.get(7).equals("storage")) {
                        ResourceId srcNs = ResourceId.parse(t.get(8));
                        CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                        valExpr = new Expr.Load(new StateLoc.Storage(srcNs, srcPath), ValueType.NBT);
                    } else {
                        yield List.of(makeFallback(raw, line, isMacroLine));
                    }
                    // Emit decoupled WriteState(EntityField) + explicit ENTITY_SYNC fence!
                    yield List.of(
                            new IrOp.WriteState(new StateLoc.EntityField(ref, field), valExpr, true, line),
                            new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(ref)), -1, line)
                    );
                }
                case "merge" -> {
                    String snbt = joinTokens(t, 4);
                    NbtValueExpr parsed = parseNbtValueExpr(snbt, paramTypes);
                    List<IrOp> writes = liftEntityMergeCompound(ref, parsed, line);
                    if (writes == null || writes.isEmpty()) yield List.of(makeFallback(raw, line, isMacroLine));
                    yield writes;
                }
                default -> List.of(makeFallback(raw, line, isMacroLine));
            };
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private static IrOp.Intrinsic storageOp(ResourceId ns, CompiledPath path, StorageOpKind kind, NbtValueExpr val, double scale, int line) {
        return new IrOp.Intrinsic(OpRegistry.STORAGE_ACCESS,
                List.of(Expr.Const.ofObj(ns), Expr.Const.ofObj(path), Expr.Const.ofInt(kind.ordinal()),
                        Expr.Const.ofObj(val), Expr.Const.ofDouble(scale)),
                -1, line);
    }

    private List<IrOp> liftEntityMergeCompound(EntityRef ref, NbtValueExpr expr, int line) {
        List<Map.Entry<EntityFieldId, Expr>> pairs = new ArrayList<>();
        if (expr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            NbtValue.NbtCompound residual = new NbtValue.NbtCompound();
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (field != null) {
                    pairs.add(Map.entry(field, nbtToExpr(field, e.getValue())));
                } else {
                    residual.put(e.getKey(), e.getValue());
                }
            }
            if (!residual.entries().isEmpty()) {
                pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE, Expr.Const.ofNbt(residual)));
            }
        } else if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            NbtValue.NbtCompound residualLit = new NbtValue.NbtCompound();
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (field != null) {
                    Expr v = nbtExprToExpr(field, e.getValue());
                    if (v == null) return null;
                    pairs.add(Map.entry(field, v));
                } else if (e.getValue() instanceof NbtValueExpr.Literal lit) {
                    residualLit.put(e.getKey(), lit.value());
                } else {
                    return null;
                }
            }
            if (!residualLit.entries().isEmpty()) {
                pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE, Expr.Const.ofNbt(residualLit)));
            }
        } else {
            return null;
        }
        if (pairs.isEmpty()) return null;

        // If target is non-self (e.g. @n[type=shulker] or $(bone0)), resolve entity ONCE into a local!
        if (!(ref instanceof EntityRef.Self)) {
            int eLocal = localSeq.getAndIncrement();
            EntityRef localRef = new EntityRef.EntityLocal(eLocal, false);
            List<IrOp> inner = new ArrayList<>(pairs.size() * 2);
            for (int idx = 0; idx < pairs.size(); idx++) {
                var p = pairs.get(idx);
                inner.add(new IrOp.WriteState(new StateLoc.EntityField(localRef, p.getKey()), p.getValue(), idx == 0, line));
                inner.add(new IrOp.Intrinsic(OpRegistry.ENTITY_LOCAL_SYNC,
                        List.of(new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY)), -1, line));
            }
            IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY, List.of(Expr.Const.ofObj(ref)), eLocal, line);
            Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                    new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
            return List.of(resolve, new IrOp.If(notNull, new Region(inner), Region.EMPTY, false, line));
        }

        // Self target: emit each WriteState + explicit ENTITY_SYNC (RedundantFenceElimPass coalesces to 1 sync!)
        List<IrOp> ops = new ArrayList<>(pairs.size() * 2);
        for (int idx = 0; idx < pairs.size(); idx++) {
            var p = pairs.get(idx);
            ops.add(new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, p.getKey()), p.getValue(), idx == 0, line));
            ops.add(new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, line));
        }
        return ops;
    }

    private Expr parseEntityFieldExpr(EntityFieldId field, String rawVal, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        String s = rawVal.trim();
        if (s.startsWith("$(") && s.endsWith(")")) {
            String p = s.substring(2, s.length() - 1);
            paramTypes.put(p, fieldParamType(field));
            return new Expr.MacroArg(p, fieldValueType(field));
        }
        NbtValueExpr nbtExpr = parseNbtValueExpr(s, paramTypes);
        Expr v = nbtExprToExpr(field, nbtExpr);
        if (v == null) {
            throw new IllegalArgumentException("Unsupported entity field value expression: " + rawVal);
        }
        return v;
    }

    private static MacroParamSchema.MacroParamType fieldParamType(EntityFieldId field) {
        return switch (field) {
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z -> MacroParamSchema.MacroParamType.DOUBLE;
            case ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, FALL_DISTANCE -> MacroParamSchema.MacroParamType.FLOAT;
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_BRIGHTNESS, ON_FIRE, AIR, SELECTED_ITEM_SLOT ->
                    MacroParamSchema.MacroParamType.INT;
            default -> MacroParamSchema.MacroParamType.NBT;
        };
    }

    private static ValueType fieldValueType(EntityFieldId field) {
        return new StateLoc.EntityField(EntityRef.SELF, field).valueType();
    }

    private static Expr nbtToExpr(EntityFieldId field, NbtValue v) {
        return switch (field) {
            case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, CUSTOM_NAME_VISIBLE, ON_GROUND, NO_AI -> Expr.Const.ofBool(v.asBoolean());
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_BRIGHTNESS, ON_FIRE, AIR, SELECTED_ITEM_SLOT ->
                    Expr.Const.ofInt(v.asInt());
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, ROT_YAW, ROT_PITCH, FALL_DISTANCE ->
                    Expr.Const.ofDouble(v.asDouble());
            case POS_XYZ, MOTION_XYZ -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 3) {
                    yield Expr.Const.ofVec3(l.get(0).asDouble(), l.get(1).asDouble(), l.get(2).asDouble());
                }
                yield Expr.Const.ofNbt(v);
            }
            case ROT_YP -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 2) {
                    yield Expr.Const.ofVec2((float) l.get(0).asDouble(), (float) l.get(1).asDouble());
                }
                yield Expr.Const.ofNbt(v);
            }
            default -> Expr.Const.ofNbt(v);
        };
    }

    private static Expr nbtExprToExpr(EntityFieldId field, NbtValueExpr expr) {
        return switch (expr) {
            case NbtValueExpr.Literal lit -> nbtToExpr(field, lit.value());
            case NbtValueExpr.MacroParam mp -> new Expr.MacroArg(mp.paramName(), fieldValueType(field));
            case NbtValueExpr.MacroTemplateList ml -> {
                if (ml.elements().size() == 3) {
                    Expr vx = nbtExprToExpr(EntityFieldId.POS_X, ml.elements().get(0));
                    Expr vy = nbtExprToExpr(EntityFieldId.POS_Y, ml.elements().get(1));
                    Expr vz = nbtExprToExpr(EntityFieldId.POS_Z, ml.elements().get(2));
                    if (vx != null && vy != null && vz != null) {
                        yield new Expr.Vec3(vx, vy, vz);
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
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        EntityRef ref;
        CoordExpr pos;
        RotExpr rot = null;
        if (t.size() == 4) {
            ref = EntityRef.SELF;
            pos = parseCoord(t.get(1), t.get(2), t.get(3), paramTypes);
        } else if (t.size() == 5) {
            if (containsMacroVar(t.get(1))) return List.of(makeFallback(raw, line, isMacroLine));
            ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(1)));
            pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
        } else if (t.size() == 7) {
            if (containsMacroVar(t.get(1))) return List.of(makeFallback(raw, line, isMacroLine));
            ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(1)));
            pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
            rot = parseRot(t.get(5), t.get(6), paramTypes);
        } else {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        Expr[] xyz = coordToExprs(pos);
        Expr[] yp = rot != null ? rotToExprs(rot) : new Expr[]{Expr.ZERO_FLT, Expr.ZERO_FLT};
        return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT,
                List.of(Expr.Const.ofObj(ref), xyz[0], xyz[1], xyz[2], yp[0], yp[1], Expr.Const.ofBool(rot != null)),
                -1, line));
    }

    private List<IrOp> parseRotate(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        // Lift MC 1.21.2+ `rotate <target> <yaw> <pitch>` (absolute or relative `~`).
        // `rotate <target> facing ...` falls back cleanly.
        if (t.size() != 4 || t.get(2).equals("facing")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String targetTok = t.get(1);
        EntityRef ref;
        if (targetTok.startsWith("$(") && targetTok.endsWith(")") && countMacroVars(targetTok) == 1) {
            String pname = targetTok.substring(2, targetTok.length() - 1);
            paramTypes.putIfAbsent(pname, MacroParamSchema.MacroParamType.STRING);
            ref = new EntityRef.MacroEntity(pname);
        } else if (containsMacroVar(targetTok)) {
            return List.of(makeFallback(raw, line, isMacroLine));
        } else {
            ref = EntityRef.fromSelector(SelectorPlan.parse(targetTok));
        }
        RotExpr rot = parseRot(t.get(2), t.get(3), paramTypes);
        Expr[] yp = rotToExprs(rot);
        return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE,
                List.of(Expr.Const.ofObj(ref), yp[0], yp[1],
                        Expr.Const.ofBool(rot.yaw().relative()), Expr.Const.ofBool(rot.pitch().relative())),
                -1, line));
    }

    private List<IrOp> parseKill(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        EntityRef ref;
        if (t.size() == 1) {
            ref = EntityRef.SELF;
        } else if (t.size() == 2) {
            String targetTok = t.get(1);
            if (targetTok.startsWith("$(") && targetTok.endsWith(")") && countMacroVars(targetTok) == 1) {
                String pname = targetTok.substring(2, targetTok.length() - 1);
                paramTypes.putIfAbsent(pname, MacroParamSchema.MacroParamType.STRING);
                ref = new EntityRef.MacroEntity(pname);
            } else if (containsMacroVar(targetTok)) {
                return List.of(makeFallback(raw, line, isMacroLine));
            } else {
                ref = EntityRef.fromSelector(SelectorPlan.parse(targetTok));
            }
        } else {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_KILL, List.of(Expr.Const.ofObj(ref)), -1, line));
    }

    private List<IrOp> parseTag(List<String> t, String raw, int line, boolean isMacroLine) {
        if (t.size() < 4) return List.of(makeFallback(raw, line, isMacroLine));
        String selRaw = t.get(1);
        String action = t.get(2);
        String tag = t.get(3);
        if (containsMacroVar(selRaw) || containsMacroVar(tag)) return List.of(makeFallback(raw, line, isMacroLine));
        if (!action.equals("add") && !action.equals("remove")) return List.of(makeFallback(raw, line, isMacroLine));
        EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(selRaw));
        return List.of(new IrOp.WriteState(new StateLoc.EntityTag(ref, tag), Expr.Const.ofBool(action.equals("add")), true, line));
    }

    private List<IrOp> parseFunctionCall(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (t.size() < 2) return List.of(makeFallback(raw, line, isMacroLine));
        String targetRaw = t.get(1);
        if (containsMacroVar(targetRaw)) return List.of(makeFallback(raw, line, isMacroLine));
        int csId = callSiteSeq.getAndIncrement();
        if (targetRaw.startsWith("#")) {
            if (t.size() > 2) return List.of(makeFallback(raw, line, isMacroLine));
            return List.of(new IrOp.Call(new Callee.Tag(ResourceId.parse(targetRaw)), List.of(), csId, line));
        }
        ResourceId target = ResourceId.parse(targetRaw);
        if (t.size() == 2) {
            return List.of(new IrOp.Call(new Callee.Direct(target), List.of(), csId, line));
        }
        if (t.get(2).equals("with") && t.size() >= 5) {
            String srcKind = t.get(3);
            if (srcKind.equals("storage")) {
                if (containsMacroVar(t.get(4)) || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
                ResourceId ns = ResourceId.parse(t.get(4));
                CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                return List.of(new IrOp.Call(new Callee.ParamMacro(target, List.of(), ns, path, null, null), List.of(), csId, line));
            }
            if (srcKind.equals("entity")) {
                if (containsMacroVar(t.get(4)) || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
                SelectorPlan sel = SelectorPlan.parse(t.get(4));
                CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                return List.of(new IrOp.Call(new Callee.ParamMacro(target, List.of(), null, null, EntityRef.fromSelector(sel), path), List.of(), csId, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        // Inline compound arguments: function ns:fn {x:1.0, y:2.0, val:42}
        String snbt = joinTokens(t, 2);
        NbtValueExpr argExpr = parseNbtValueExpr(snbt, paramTypes);
        List<String> argNames = new ArrayList<>();
        List<Expr> argValues = new ArrayList<>();
        if (argExpr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            for (var e : cmp.entries().entrySet()) {
                argNames.add(e.getKey());
                argValues.add(literalNbtToArgExpr(e.getValue()));
            }
            return List.of(new IrOp.Call(new Callee.ParamMacro(target, argNames, null, null, null, null), argValues, csId, line));
        }
        if (argExpr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            for (var e : cmp.entries().entrySet()) {
                argNames.add(e.getKey());
                if (e.getValue() instanceof NbtValueExpr.Literal l) {
                    argValues.add(literalNbtToArgExpr(l.value()));
                } else if (e.getValue() instanceof NbtValueExpr.MacroParam mp) {
                    argValues.add(new Expr.MacroArg(mp.paramName(), ValueType.OBJECT));
                } else {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
            }
            return List.of(new IrOp.Call(new Callee.ParamMacro(target, argNames, null, null, null, null), argValues, csId, line));
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private static Expr literalNbtToArgExpr(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtInt i -> Expr.Const.ofInt(i.value());
            case NbtValue.NbtByte b -> Expr.Const.ofInt(b.value());
            case NbtValue.NbtShort s -> Expr.Const.ofInt(s.value());
            case NbtValue.NbtLong l -> Expr.Const.ofInt((int) l.value());
            case NbtValue.NbtDouble d -> Expr.Const.ofDouble(d.value());
            case NbtValue.NbtFloat f -> Expr.Const.ofDouble(f.value());
            case NbtValue.NbtString s -> Expr.Const.ofString(s.value());
            default -> Expr.Const.ofNbt(v);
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
        if (t.size() < 2) return List.of(makeFallback(raw, line, isMacroLine));
        String arg = t.get(1);
        if (arg.equals("fail")) {
            return List.of(new IrOp.Return(null, true, false, Region.EMPTY, line));
        }
        if (arg.equals("run")) {
            String sub = joinTokens(t, 2);
            List<IrOp> inner = parseCommandMulti(sub, line, isMacroLine, objKinds, pool, paramTypes);
            return List.of(new IrOp.Return(null, false, true, new Region(inner), line));
        }
        if (arg.startsWith("$(") && arg.endsWith(")")) {
            String p = arg.substring(2, arg.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.INT);
            return List.of(new IrOp.Return(new Expr.MacroArg(p, ValueType.INT), false, false, Region.EMPTY, line));
        }
        int v = Integer.parseInt(arg);
        return List.of(new IrOp.Return(Expr.Const.ofInt(v), false, false, Region.EMPTY, line));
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

    private static IrOp makeFallback(String rawText, int line, boolean isMacroLine) {
        String trimmed = rawText.trim();
        int sp = trimmed.indexOf(' ');
        String verb = sp < 0 ? trimmed : trimmed.substring(0, sp);
        VisualAudioKind va = VisualAudioKind.fromVerb(verb);
        if (isMacroLine && containsMacroVar(trimmed)) {
            EffectSummary eff = va != null ? EffectSummary.AUDIO_VISUAL_ONLY : EffectSummary.OPAQUE_BARRIER;
            return new IrOp.Intrinsic(OpRegistry.MACRO_TEMPLATE_LINE,
                    List.of(Expr.Const.ofString(trimmed), Expr.Const.ofObj(extractMacroVars(trimmed)), Expr.Const.ofObj(eff)),
                    -1, line);
        }
        if (va != null) {
            return new IrOp.Intrinsic(OpRegistry.visualAudioFor(va),
                    List.of(Expr.Const.ofInt(va.ordinal()), Expr.Const.ofString(trimmed)),
                    -1, line);
        }
        return new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION,
                List.of(Expr.Const.ofString(trimmed), Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                -1, line);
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
