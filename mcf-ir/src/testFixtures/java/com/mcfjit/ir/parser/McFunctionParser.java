package com.mcfjit.ir.parser;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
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
            Object parsed = JsonSnbtCodec.parseJsonOrSnbt(packMcmetaJson);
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
        private final Map<ResourceId, List<RawTagEntry>> rawTags = new LinkedHashMap<>();
        private final Map<ResourceId, PredExpr> predicates = new LinkedHashMap<>();
        // === PREDICATE IR V2 ===
        private final Map<ResourceId, String> predicateJsons = new LinkedHashMap<>();
        private final Map<String, ObjectiveKind> objectiveKinds = new LinkedHashMap<>();

        private record FunctionSource(String content, String sourceFile) {}
        private record RawTagEntry(ResourceId id, boolean isTagRef) {}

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
            List<RawTagEntry> list = new ArrayList<>();
            for (String t : targets) {
                String trimmed = t.trim();
                list.add(new RawTagEntry(ResourceId.parse(trimmed), trimmed.startsWith("#")));
            }
            rawTags.put(ResourceId.parse(tagId), list);
            return this;
        }

        @SuppressWarnings("unchecked")
        public PackSourceBuilder functionTagJson(ResourceId tagId, String json) {
            Object parsed = JsonSnbtCodec.parseJsonOrSnbt(json);
            if (parsed instanceof Map<?, ?> map) {
                Object values = map.get("values");
                if (values instanceof List<?> list) {
                    List<RawTagEntry> targets = new ArrayList<>();
                    for (Object item : list) {
                        String rawEntry = null;
                        if (item instanceof String s) {
                            rawEntry = s;
                        } else if (item instanceof Map<?, ?> obj && obj.get("id") instanceof String s) {
                            rawEntry = s;
                        }
                        if (rawEntry != null && !rawEntry.isBlank()) {
                            String trimmed = rawEntry.trim();
                            targets.add(new RawTagEntry(ResourceId.parse(trimmed), trimmed.startsWith("#")));
                        }
                    }
                    rawTags.put(tagId, targets);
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
                Object parsed = JsonSnbtCodec.parseJsonOrSnbt(json);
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
            // Pass 4: transitively resolve nested function tags (`#t:inner`) with cycle detection!
            for (ResourceId tagId : rawTags.keySet()) {
                Set<ResourceId> resolved = new LinkedHashSet<>();
                Set<ResourceId> visiting = new LinkedHashSet<>();
                boolean[] hasUnresolvedRef = new boolean[1];
                resolveTagTransitive(tagId, rawTags, visiting, resolved, hasUnresolvedRef);
                packBuilder.addFunctionTag(tagId, new ArrayList<>(resolved));
                if (hasUnresolvedRef[0]) {
                    packBuilder.markTagUnresolved(tagId);
                }
            }
            for (var e : predicates.entrySet()) {
                packBuilder.addPredicate(e.getKey(), e.getValue());
            }
            return packBuilder.build();
        }

        private static void resolveTagTransitive(
                ResourceId tagId,
                Map<ResourceId, List<RawTagEntry>> rawTags,
                Set<ResourceId> visiting,
                Set<ResourceId> out,
                boolean[] hasUnresolvedRef
        ) {
            if (!visiting.add(tagId)) return; // cycle guard
            List<RawTagEntry> entries = rawTags.get(tagId);
            if (entries == null) {
                hasUnresolvedRef[0] = true;
                visiting.remove(tagId);
                return;
            }
            for (RawTagEntry entry : entries) {
                if (entry.isTagRef()) {
                    if (rawTags.containsKey(entry.id())) {
                        resolveTagTransitive(entry.id(), rawTags, visiting, out, hasUnresolvedRef);
                    } else {
                        hasUnresolvedRef[0] = true;
                    }
                } else {
                    out.add(entry.id());
                }
            }
            visiting.remove(tagId);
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
        return parseCommandMulti(cmd, lineNum, isMacroLine, objKinds, pool, paramTypes, false, false);
    }

    private List<IrOp> parseCommandMulti(
            String cmd,
            int lineNum,
            boolean isMacroLine,
            Map<String, ObjectiveKind> objKinds,
            ConstPool.Builder pool,
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean selfGuaranteedNonPlayer,
            boolean insideCaptureResult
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
                case "execute" -> parseExecute(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes, selfGuaranteedNonPlayer, insideCaptureResult);
                case "data" -> parseData(tokens, trimmed, lineNum, isMacroLine, paramTypes, insideCaptureResult);
                case "tp", "teleport" -> parseTeleport(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "rotate" -> parseRotate(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "kill" -> parseKill(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "tag" -> parseTag(tokens, trimmed, lineNum, isMacroLine);
                case "function" -> parseFunctionCall(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "return" -> parseReturn(tokens, trimmed, lineNum, isMacroLine, objKinds, pool, paramTypes);
                // === VANILLA COMMAND COVERAGE ===
                case "trigger" -> parseTrigger(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "item" -> parseItem(tokens, trimmed, lineNum, isMacroLine, selfGuaranteedNonPlayer);
                case "effect" -> parseEffect(tokens, trimmed, lineNum, isMacroLine, paramTypes, selfGuaranteedNonPlayer);
                case "attribute" -> parseAttribute(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "schedule" -> parseSchedule(tokens, trimmed, lineNum, isMacroLine);
                case "setblock" -> parseSetBlock(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "fill" -> parseFill(tokens, trimmed, lineNum, isMacroLine);
                case "clone" -> parseClone(tokens, trimmed, lineNum, isMacroLine);
                case "random" -> parseRandom(tokens, trimmed, lineNum, isMacroLine);
                case "summon" -> parseSummon(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "advancement" -> parseAdvancement(tokens, trimmed, lineNum, isMacroLine);
                case "clear" -> parseClear(tokens, trimmed, lineNum, isMacroLine);
                case "give" -> parseGive(tokens, trimmed, lineNum, isMacroLine);
                case "damage" -> parseDamage(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "xp", "experience" -> parseExperience(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "gamemode" -> parseGameMode(tokens, trimmed, lineNum, isMacroLine);
                case "ride" -> parseRide(tokens, trimmed, lineNum, isMacroLine, paramTypes, selfGuaranteedNonPlayer);
                case "bossbar" -> parseBossbar(tokens, trimmed, lineNum, isMacroLine, paramTypes);
                case "team" -> parseTeam(tokens, trimmed, lineNum, isMacroLine);
                case "enchant" -> parseEnchant(tokens, trimmed, lineNum, isMacroLine);
                case "time" -> parseTime(tokens, trimmed, lineNum, isMacroLine);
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
        // === VANILLA COMMAND COVERAGE ===
        if (action.equals("display")) {
            if (isMacroLine && containsMacroVar(raw)) return List.of(makeFallback(raw, line, isMacroLine));
            if (t.size() >= 6 && (t.get(3).equals("name") || t.get(3).equals("numberformat"))) {
                return annotatedCmd(raw, OpRegistry.computeVisualAudioEffect(VisualAudioKind.TELLRAW, raw, false), false, line);
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String holderRaw = t.get(3);
        if (containsMacroVar(holderRaw) && !(holderRaw.startsWith("$(") && holderRaw.endsWith(")"))) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        ScoreHolder holder = ScoreHolder.parse(holderRaw);
        if (holder instanceof ScoreHolder.MacroHolder mh) {
            paramTypes.put(mh.paramName(), MacroParamSchema.MacroParamType.STRING);
        }

        if (action.equals("reset")) {
            boolean isWildcard = holderRaw.equals("*");
            if (t.size() >= 5) {
                String obj = t.get(4);
                if (containsMacroVar(obj)) return List.of(makeFallback(raw, line, isMacroLine));
                if (isWildcard) {
                    return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET_ALL,
                            List.of(Expr.Const.ofObj(holder), Expr.Const.ofString(obj)), -1, line));
                }
                ScoreSlot slot = makeSlot(holder, obj, objKinds);
                if (isComplexHolder(holder)) {
                    return List.of(complexScoreOp(slot, ScoreArithKind.RESET, Expr.ZERO_INT, line));
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET, List.of(Expr.Const.ofObj(slot)), -1, line));
            }
            // `scoreboard players reset <holder|*>` (all objectives)
            return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET_ALL,
                    List.of(Expr.Const.ofObj(holder), Expr.Const.ofString("")), -1, line));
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
                ScoreSlot ensureSrc = src.equals(dst) ? null : src;
                yield switch (kind) {
                    case ASSIGN -> List.of(new IrOp.WriteState(dstLoc, srcLoad, true, line, ensureSrc));
                    case ADD -> List.of(new IrOp.WriteState(dstLoc, Expr.add(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line, ensureSrc));
                    case SUB -> List.of(new IrOp.WriteState(dstLoc, Expr.sub(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line, ensureSrc));
                    case MUL -> List.of(new IrOp.WriteState(dstLoc, Expr.mul(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line, ensureSrc));
                    case MIN -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MIN, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line, ensureSrc));
                    case MAX -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MAX, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line, ensureSrc));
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
        return h instanceof ScoreHolder.Selected
                || h instanceof ScoreHolder.MacroHolder
                || (h instanceof ScoreHolder.Named n && n.isWildcard());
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
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean selfGuaranteedNonPlayer,
            boolean insideCaptureResult
    ) {
        List<ExecuteFrame> frames = new ArrayList<>();
        int i = 1;
        List<IrOp> leafOps = null;
        boolean curSelfNonPlayer = selfGuaranteedNonPlayer;
        boolean curInsideCapture = insideCaptureResult;

        while (i < t.size()) {
            String kw = t.get(i);
            if (containsMacroVar(kw)) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            switch (kw) {
                case "run" -> {
                    String subCmd = joinTokens(t, i + 1);
                    leafOps = parseCommandMulti(subCmd, line, isMacroLine, objKinds, pool, paramTypes, curSelfNonPlayer, curInsideCapture);
                    i = t.size();
                }
                case "as" -> {
                    String selRaw = t.get(++i);
                    if (containsMacroVar(selRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    SelectorPlan sel = SelectorPlan.parse(selRaw);
                    curSelfNonPlayer = isSelectorGuaranteedNonPlayer(sel);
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
                        Expr selfLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL,
                                List.of(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY)));
                        frames.add(body -> wrapCtxWrites(
                                List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                                List.of(
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                        new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                        selfLvl
                                ), body, line));
                    } else if (sel.isSingleEntity()) {
                        int eLocal = localSeq.getAndIncrement();
                        EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
                        Expr entLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL,
                                List.of(new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY)));
                        frames.add(body -> {
                            Region guardedBody = wrapCtxWrites(
                                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                            entLvl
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
                        Expr entLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL,
                                List.of(new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY)));
                        frames.add(body -> {
                            Region iterBody = wrapCtxWrites(
                                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                                    List.of(
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                            entLvl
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
                    curSelfNonPlayer = false;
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
                        } else if (sel.isSingleEntity()) {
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
                        } else {
                            int elemLocal = localSeq.getAndIncrement();
                            EntityRef eRef = new EntityRef.EntityLocal(elemLocal, false);
                            frames.add(body -> {
                                Region iterBody = wrapCtxWrites(
                                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE)
                                        ), body, line);
                                return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, iterBody, line));
                            });
                        }
                        i += 3;
                    } else if (i + 1 < t.size() && t.get(i + 1).equals("over")) {
                        // === VANILLA COMMAND COVERAGE: execute positioned over <heightmap> ===
                        String hmRaw = t.get(i + 2);
                        if (containsMacroVar(hmRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                        int hmOrd = parseHeightmapOrdinal(hmRaw);
                        if (hmOrd < 0) return List.of(makeFallback(raw, line, isMacroLine));
                        frames.add(body -> {
                            Expr cx = new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE);
                            Expr cz = new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE);
                            Expr loaded = new Expr.Query(OpRegistry.HAS_CHUNK, List.of(cx, cz));
                            Expr newY = new Expr.Query(OpRegistry.HEIGHTMAP_Y, List.of(Expr.Const.ofInt(hmOrd), cx, cz));
                            Region moved = wrapCtxWrites(List.of(StateLoc.CTX_Y), List.of(newY), body, line);
                            return Region.of(new IrOp.If(loaded, moved, Region.EMPTY, false, line));
                        });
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
                        } else if (sel.isSingleEntity()) {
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
                        } else {
                            int elemLocal = localSeq.getAndIncrement();
                            EntityRef eRef = new EntityRef.EntityLocal(elemLocal, false);
                            frames.add(body -> {
                                Region iterBody = wrapCtxWrites(
                                        List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                                        ), body, line);
                                return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, iterBody, line));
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
                // === VANILLA COMMAND COVERAGE: execute facing (<x> <y> <z> | entity <targets> <eyes|feet>) ===
                case "facing" -> {
                    if (i + 1 < t.size() && t.get(i + 1).equals("entity")) {
                        String selRaw = t.get(i + 2);
                        String anchRaw = t.get(i + 3);
                        if (containsMacroVar(selRaw) || containsMacroVar(anchRaw)) {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                        if (!anchRaw.equals("eyes") && !anchRaw.equals("feet")) {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                        int targetAnchor = anchRaw.equals("eyes") ? AnchorKind.EYES.flagBit() : AnchorKind.FEET.flagBit();
                        SelectorPlan sel = SelectorPlan.parse(selRaw);
                        Expr selfAnchorExpr = new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT);
                        if (sel.isSelfOnly()) {
                            Expr selfEnt = new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
                            Expr yawExpr = new Expr.Query(OpRegistry.FACING_ENTITY_YAW,
                                    List.of(selfAnchorExpr, selfEnt, Expr.Const.ofInt(targetAnchor)));
                            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_ENTITY_PITCH,
                                    List.of(selfAnchorExpr, selfEnt, Expr.Const.ofInt(targetAnchor)));
                            frames.add(body -> {
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, selfEnt, ValueType.BOOL);
                                Region rotBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(yawExpr, pitchExpr), body, line);
                                return Region.of(new IrOp.If(notNull, rotBody, Region.EMPTY, false, line));
                            });
                        } else if (sel.isSingleEntity()) {
                            int eLocal = localSeq.getAndIncrement();
                            Expr targetEnt = new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY);
                            Expr yawExpr = new Expr.Query(OpRegistry.FACING_ENTITY_YAW,
                                    List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
                            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_ENTITY_PITCH,
                                    List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
                            frames.add(body -> {
                                Region guarded = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(yawExpr, pitchExpr), body, line);
                                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, targetEnt, ValueType.BOOL);
                                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
                            });
                        } else {
                            int elemLocal = localSeq.getAndIncrement();
                            Expr targetEnt = new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY);
                            Expr yawExpr = new Expr.Query(OpRegistry.FACING_ENTITY_YAW,
                                    List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
                            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_ENTITY_PITCH,
                                    List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
                            frames.add(body -> {
                                Region iterBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(yawExpr, pitchExpr), body, line);
                                return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, iterBody, line));
                            });
                        }
                        i += 4;
                    } else {
                        CoordExpr coord = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                        Expr[] xyz = coordToExprs(coord);
                        Expr selfAnchorExpr = new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT);
                        if (coord.isPureLocal()) {
                            // Local coords read CTX_YAW/PITCH; materialize target point BEFORE mutating CTX_YAW/PITCH!
                            int lx = localSeq.getAndIncrement();
                            int ly = localSeq.getAndIncrement();
                            int lz = localSeq.getAndIncrement();
                            Expr tx = new Expr.Load(new StateLoc.Local(lx, ValueType.DOUBLE), ValueType.DOUBLE);
                            Expr ty = new Expr.Load(new StateLoc.Local(ly, ValueType.DOUBLE), ValueType.DOUBLE);
                            Expr tz = new Expr.Load(new StateLoc.Local(lz, ValueType.DOUBLE), ValueType.DOUBLE);
                            Expr yawExpr = new Expr.Query(OpRegistry.FACING_POS_YAW, List.of(selfAnchorExpr, tx, ty, tz));
                            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_POS_PITCH, List.of(selfAnchorExpr, tx, ty, tz));
                            frames.add(body -> {
                                Region rotBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                        List.of(yawExpr, pitchExpr), body, line);
                                List<IrOp> all = new ArrayList<>(rotBody.ops().size() + 3);
                                all.add(new IrOp.WriteState(new StateLoc.Local(lx, ValueType.DOUBLE), xyz[0], false, line));
                                all.add(new IrOp.WriteState(new StateLoc.Local(ly, ValueType.DOUBLE), xyz[1], false, line));
                                all.add(new IrOp.WriteState(new StateLoc.Local(lz, ValueType.DOUBLE), xyz[2], false, line));
                                all.addAll(rotBody.ops());
                                return new Region(all);
                            });
                        } else {
                            Expr yawExpr = new Expr.Query(OpRegistry.FACING_POS_YAW, List.of(selfAnchorExpr, xyz[0], xyz[1], xyz[2]));
                            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_POS_PITCH, List.of(selfAnchorExpr, xyz[0], xyz[1], xyz[2]));
                            frames.add(body -> wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                                    List.of(yawExpr, pitchExpr), body, line));
                        }
                        i += 4;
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
                    String targetDimStr = dim.toString();
                    int levelLocal = localSeq.getAndIncrement();
                    int scaleLocal = localSeq.getAndIncrement();
                    frames.add(body -> {
                        StateLoc.Local lvlLoc = new StateLoc.Local(levelLocal, ValueType.LEVEL);
                        StateLoc.Local scaleLoc = new StateLoc.Local(scaleLocal, ValueType.DOUBLE);
                        Expr lvlLoad = new Expr.Load(lvlLoc, ValueType.LEVEL);
                        Expr scaleLoad = new Expr.Load(scaleLoc, ValueType.DOUBLE);
                        IrOp resolveLvl = new IrOp.WriteState(
                                lvlLoc,
                                new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString(targetDimStr))),
                                false, line);
                        Expr scaleExpr = new Expr.Query(OpRegistry.DIM_COORD_SCALE,
                                List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), lvlLoad));
                        IrOp computeScale = new IrOp.WriteState(scaleLoc, scaleExpr, false, line);
                        Region wrapped = wrapCtxWrites(
                                List.of(StateLoc.CTX_DIM, StateLoc.CTX_X, StateLoc.CTX_Z),
                                List.of(
                                        lvlLoad,
                                        Expr.mul(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), scaleLoad, ValueType.DOUBLE),
                                        Expr.mul(new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), scaleLoad, ValueType.DOUBLE)
                                ), body, line);
                        List<IrOp> guarded = new ArrayList<>(1 + wrapped.ops().size());
                        guarded.add(computeScale);
                        guarded.addAll(wrapped.ops());
                        Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, lvlLoad, ValueType.BOOL);
                        return Region.of(resolveLvl, new IrOp.If(notNull, new Region(guarded), Region.EMPTY, false, line));
                    });
                    i++;
                }
                case "summon" -> {
                    String typeRaw = t.get(++i);
                    if (containsMacroVar(typeRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                    ResourceId typeId = ResourceId.parse(typeRaw);
                    curSelfNonPlayer = !"minecraft:player".equals(typeId.toString());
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
                    boolean triStateInt = false;
                    boolean blocksTriState = false;
                    Expr loadedGuard = null;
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
                            if (negated) {
                                loadedGuard = new Expr.Query(OpRegistry.POS_LOADED_IN_BOUNDS, List.of(xyz[0], xyz[1], xyz[2]));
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
                            } else if (dataKind.equals("block")) {
                                // === VANILLA COMMAND COVERAGE: execute if/unless data block <pos> <path> ===
                                CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                                String pathRaw = t.get(i + 4);
                                if (containsMacroVar(pathRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                                Expr[] xyz = coordToExprs(pos);
                                cond = new Expr.Query(OpRegistry.BLOCK_DATA_EXISTS,
                                        List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(CompiledPath.parse(pathRaw))));
                                triStateInt = true;
                                i += 4;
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
                                        PredicateSpecs.ContextMode.COMMAND).expr();
                            } else {
                                ResourceId predId = ResourceId.parse(predRaw);
                                cond = (activePredicateResolver != null)
                                        ? PredicateLowerer.lowerNamed(predId, activePredicateResolver, objKinds,
                                                PredicateSpecs.ContextMode.COMMAND).expr()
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
                                triStateInt = true;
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
                            cond = new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM,
                                    List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), Expr.Const.ofString(dim.toString())));
                            i++;
                        }
                        // === VANILLA COMMAND COVERAGE: execute if/unless biome & blocks ===
                        case "biome" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            String biomeRaw = t.get(i + 4);
                            if (containsMacroVar(biomeRaw)) return List.of(makeFallback(raw, line, isMacroLine));
                            Expr[] xyz = coordToExprs(pos);
                            cond = new Expr.Query(OpRegistry.BIOME_MATCHES,
                                    List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(biomeRaw)));
                            if (negated) {
                                loadedGuard = new Expr.Query(OpRegistry.POS_LOADED_IN_BOUNDS, List.of(xyz[0], xyz[1], xyz[2]));
                            }
                            i += 5;
                        }
                        case "blocks" -> {
                            CoordExpr start = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            CoordExpr end = parseCoord(t.get(i + 4), t.get(i + 5), t.get(i + 6), paramTypes);
                            CoordExpr dest = parseCoord(t.get(i + 7), t.get(i + 8), t.get(i + 9), paramTypes);
                            String scanMode = t.get(i + 10);
                            if (!scanMode.equals("all") && !scanMode.equals("masked")) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            Expr[] s = coordToExprs(start);
                            Expr[] e = coordToExprs(end);
                            Expr[] d = coordToExprs(dest);
                            cond = new Expr.Query(OpRegistry.BLOCKS_MATCH, List.of(
                                    s[0], s[1], s[2], e[0], e[1], e[2], d[0], d[1], d[2],
                                    Expr.Const.ofBool(scanMode.equals("masked"))));
                            blocksTriState = true;
                            i += 11;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                    }
                    if (blocksTriState) {
                        if (negated) {
                            Expr eqMismatch = Expr.eq(cond, Expr.Const.ofInt(-1));
                            frames.add(body -> Region.of(new IrOp.If(eqMismatch, body, Region.EMPTY, true, line)));
                        } else {
                            Expr geZero = new Expr.Binary(Expr.BinaryOp.GE, cond, Expr.Const.ofInt(0), ValueType.BOOL);
                            frames.add(body -> Region.of(new IrOp.If(body.isEmpty() ? cond : geZero, body, Region.EMPTY, true, line)));
                        }
                    } else {
                        final Expr finalCond;
                        if (triStateInt) {
                            // Tri-state int query: < 0 signals unloaded/out-of-bounds/invalid error and aborts BOTH if and unless!
                            finalCond = negated ? Expr.eq(cond, Expr.Const.ofInt(0)) : cond;
                        } else if (negated && loadedGuard != null) {
                            finalCond = Expr.and(loadedGuard, Expr.not(cond));
                        } else {
                            finalCond = negated ? Expr.not(cond) : cond;
                        }
                        frames.add(body -> Region.of(new IrOp.If(finalCond, body, Region.EMPTY, true, line)));
                    }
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
                        // === VANILLA COMMAND COVERAGE: execute store block & bossbar ===
                        case "block" -> {
                            CoordExpr pos = parseCoord(t.get(i + 1), t.get(i + 2), t.get(i + 3), paramTypes);
                            if (pos.isPureLocal() || pos.usesMacro()) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            String pathRaw = t.get(i + 4);
                            String typeRaw = t.get(i + 5);
                            String scaleRaw = t.get(i + 6);
                            if (containsMacroVar(pathRaw) || containsMacroVar(typeRaw) || containsMacroVar(scaleRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            numType = NumericType.parse(typeRaw);
                            scale = Double.parseDouble(scaleRaw);
                            sink = new StateLoc.BlockPath(pos, CompiledPath.parse(pathRaw));
                            i += 7;
                        }
                        case "bossbar" -> {
                            String idRaw = t.get(++i);
                            String attrRaw = t.get(++i);
                            if (containsMacroVar(idRaw) || containsMacroVar(attrRaw)) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            if (!attrRaw.equals("value") && !attrRaw.equals("max")) {
                                return List.of(makeFallback(raw, line, isMacroLine));
                            }
                            sink = new StateLoc.Bossbar(ResourceId.parse(idRaw), attrRaw.equals("max"));
                            i++;
                        }
                        default -> {
                            return List.of(makeFallback(raw, line, isMacroLine));
                        }
                    }
                    final StateLoc fSink = sink;
                    final NumericType fNum = numType;
                    final double fScale = scale;
                    curInsideCapture = true;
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
            // Local coordinates (^ ^ ^) originate at the active anchor (feet or eyes), matching Vanilla LocalCoordinates.
            Expr anchorOffset = new Expr.Query(OpRegistry.ANCHOR_EYE_OFFSET,
                    List.of(new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT)));
            Expr baseY = Expr.add(new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), anchorOffset, ValueType.DOUBLE);
            return new Expr[]{
                    Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), new Expr.LocalDir(0, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
                    Expr.add(baseY, new Expr.LocalDir(1, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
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
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean insideCaptureResult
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
                    if (t.size() >= 6 && containsMacroVar(t.get(5))) yield List.of(makeFallback(raw, line, isMacroLine));
                    double scale = t.size() >= 6 ? Double.parseDouble(t.get(5)) : Double.NaN;
                    yield List.of(storageOp(ns, path, StorageOpKind.GET, NbtValueExpr.NONE, scale, line));
                }
                case "remove" -> {
                    if (t.size() < 5 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    yield List.of(storageOp(ns, path, StorageOpKind.REMOVE, NbtValueExpr.NONE, 1.0, line));
                }
                case "merge" -> {
                    NbtValueExpr val = parseNbtValueExpr(joinTokens(t, 4), isMacroLine, paramTypes);
                    yield List.of(storageOp(ns, CompiledPath.ROOT, StorageOpKind.MERGE, val, 1.0, line));
                }
                case "modify" -> {
                    if (t.size() < 7 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    int[] idxOut = new int[1];
                    int[] srcModeIdxOut = new int[1];
                    StorageOpKind kind = parseModifyOp(t, 5, idxOut, srcModeIdxOut);
                    if (kind == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    NbtValueExpr val = parseDataModifySource(t, srcModeIdxOut[0], isMacroLine, paramTypes);
                    if (val == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    double scaleOrIdx = kind == StorageOpKind.INSERT ? (double) idxOut[0] : 1.0;
                    yield List.of(storageOp(ns, path, kind, val, scaleOrIdx, line));
                }
                default -> List.of(makeFallback(raw, line, isMacroLine));
            };
        }

        if (targetType.equals("entity")) {
            EntityRef ref = parseEntityRefToken(t.get(3), paramTypes);
            if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
            return switch (action) {
                case "get" -> {
                    if (t.size() == 4) {
                        yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_GET,
                                List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(CompiledPath.ROOT),
                                        Expr.FALSE, Expr.Const.ofDouble(1.0)), -1, line));
                    }
                    if (containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    boolean hasScale = t.size() >= 6;
                    if (field != null && (!hasScale || !containsMacroVar(t.get(5)))) {
                        double scale = hasScale ? Double.parseDouble(t.get(5)) : 1.0;
                        yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_FIELD_READ,
                                List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(field), Expr.Const.ofDouble(scale)),
                                localSeq.getAndIncrement(), line));
                    }
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    Expr scaleExpr = hasScale ? parseDoubleExpr(t.get(5), paramTypes) : Expr.Const.ofDouble(1.0);
                    if (scaleExpr == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_GET,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(path),
                                    Expr.Const.ofBool(hasScale), scaleExpr), -1, line));
                }
                case "remove" -> {
                    if (t.size() < 5 || containsMacroVar(t.get(4))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_REMOVE,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(path)), -1, line));
                }
                case "modify" -> {
                    if (t.size() < 7 || containsMacroVar(t.get(4))) {
                        yield List.of(makeFallback(raw, line, isMacroLine));
                    }
                    // Group 1 fix: `data modify entity <target> {} merge value <compound>` === `data merge entity`!
                    if (t.get(4).equals("{}") && t.get(5).equals("merge") && t.get(6).equals("value") && t.size() >= 8) {
                        NbtValueExpr parsed = parseNbtValueExpr(joinTokens(t, 7), isMacroLine, paramTypes);
                        List<IrOp> writes = liftEntityMergeCompound(ref, parsed, line, insideCaptureResult);
                        if (writes != null && !writes.isEmpty()) yield writes;
                        yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_MODIFY,
                                List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(CompiledPath.ROOT),
                                        Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT,
                                        Expr.Const.ofObj(parsed)), -1, line));
                    }
                    // Fast EntityFieldId path for `set` (supports value, from storage, from entity, and macro lists!)
                    EntityFieldId field = EntityFieldId.fromNbtPath(t.get(4));
                    if (field != null && t.get(5).equals("set") && t.size() >= 8) {
                        Expr valExpr = null;
                        if (t.get(6).equals("value")) {
                            try {
                                valExpr = parseEntityFieldExpr(field, joinTokens(t, 7), isMacroLine, paramTypes);
                            } catch (IllegalArgumentException ignored) {
                                valExpr = null;
                            }
                        } else if (t.get(6).equals("from") && t.size() >= 9 && t.get(7).equals("storage")) {
                            if (!containsMacroVar(t.get(8)) && (t.size() < 10 || !containsMacroVar(t.get(9)))) {
                                ResourceId srcNs = ResourceId.parse(t.get(8));
                                CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                                valExpr = new Expr.Load(new StateLoc.Storage(srcNs, srcPath), ValueType.NBT);
                            }
                        } else if (t.get(6).equals("from") && t.size() >= 9 && t.get(7).equals("entity")) {
                            // Group 1 fix: `data modify entity <target> <field> set from entity <src> [<srcField>]`!
                            EntityRef srcRef = parseEntityRefToken(t.get(8), paramTypes);
                            if (srcRef != null && (t.size() < 10 || !containsMacroVar(t.get(9)))) {
                                CompiledPath srcPath = t.size() >= 10 ? CompiledPath.parse(t.get(9)) : CompiledPath.ROOT;
                                valExpr = new Expr.NbtTemplate(new NbtValueExpr.FromEntity(srcRef, srcPath));
                            }
                        }
                        if (valExpr != null) {
                            yield List.of(
                                    new IrOp.WriteState(new StateLoc.EntityField(ref, field), valExpr, true, line),
                                    new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(ref)), -1, line)
                            );
                        }
                    }
                    // General non-barrier `data modify entity <target> <path> (set|merge|append|prepend|insert) ...`
                    CompiledPath path = CompiledPath.parse(t.get(4));
                    int[] idxOut = new int[1];
                    int[] srcModeIdxOut = new int[1];
                    StorageOpKind kind = parseModifyOp(t, 5, idxOut, srcModeIdxOut);
                    if (kind == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    NbtValueExpr val = parseDataModifySource(t, srcModeIdxOut[0], isMacroLine, paramTypes);
                    if (val == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_MODIFY,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(path),
                                    Expr.Const.ofInt(kind.ordinal()), Expr.Const.ofInt(idxOut[0]),
                                    Expr.Const.ofObj(val)), -1, line));
                }
                case "merge" -> {
                    String snbt = joinTokens(t, 4);
                    NbtValueExpr parsed = parseNbtValueExpr(snbt, isMacroLine, paramTypes);
                    List<IrOp> writes = liftEntityMergeCompound(ref, parsed, line, insideCaptureResult);
                    if (writes != null && !writes.isEmpty()) yield writes;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_MODIFY,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(CompiledPath.ROOT),
                                    Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT,
                                    Expr.Const.ofObj(parsed)), -1, line));
                }
                default -> List.of(makeFallback(raw, line, isMacroLine));
            };
        }

        if (targetType.equals("block")) {
            if (t.size() < 6) return List.of(makeFallback(raw, line, isMacroLine));
            CoordExpr pos = parseCoord(t.get(3), t.get(4), t.get(5), paramTypes);
            Expr[] xyz = coordToExprs(pos);
            return switch (action) {
                case "get" -> {
                    if (t.size() == 6) {
                        yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_GET,
                                List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(CompiledPath.ROOT),
                                        Expr.FALSE, Expr.Const.ofDouble(1.0)), -1, line));
                    }
                    if (containsMacroVar(t.get(6))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(6));
                    boolean hasScale = t.size() >= 8;
                    Expr scaleExpr = hasScale ? parseDoubleExpr(t.get(7), paramTypes) : Expr.Const.ofDouble(1.0);
                    if (scaleExpr == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_GET,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(path),
                                    Expr.Const.ofBool(hasScale), scaleExpr), -1, line));
                }
                case "remove" -> {
                    if (t.size() < 7 || containsMacroVar(t.get(6))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(6));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_REMOVE,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(path)), -1, line));
                }
                case "merge" -> {
                    if (t.size() < 7) yield List.of(makeFallback(raw, line, isMacroLine));
                    NbtValueExpr val = parseNbtValueExpr(joinTokens(t, 6), isMacroLine, paramTypes);
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_MODIFY,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(CompiledPath.ROOT),
                                    Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT,
                                    Expr.Const.ofObj(val)), -1, line));
                }
                case "modify" -> {
                    if (t.size() < 9 || containsMacroVar(t.get(6))) yield List.of(makeFallback(raw, line, isMacroLine));
                    CompiledPath path = CompiledPath.parse(t.get(6));
                    int[] idxOut = new int[1];
                    int[] srcModeIdxOut = new int[1];
                    StorageOpKind kind = parseModifyOp(t, 7, idxOut, srcModeIdxOut);
                    if (kind == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    NbtValueExpr val = parseDataModifySource(t, srcModeIdxOut[0], isMacroLine, paramTypes);
                    if (val == null) yield List.of(makeFallback(raw, line, isMacroLine));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_MODIFY,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(path),
                                    Expr.Const.ofInt(kind.ordinal()), Expr.Const.ofInt(idxOut[0]),
                                    Expr.Const.ofObj(val)), -1, line));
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

    private List<IrOp> liftEntityMergeCompound(EntityRef ref, NbtValueExpr expr, int line, boolean insideCaptureResult) {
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
            Map<String, NbtValueExpr> residualMacro = new LinkedHashMap<>();
            boolean hasMacroResidual = false;
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (field != null) {
                    Expr v = nbtExprToExpr(field, e.getValue());
                    if (v == null) return null;
                    pairs.add(Map.entry(field, v));
                } else if (e.getValue() instanceof NbtValueExpr.Literal lit) {
                    residualLit.put(e.getKey(), lit.value());
                    residualMacro.put(e.getKey(), e.getValue());
                } else {
                    hasMacroResidual = true;
                    residualMacro.put(e.getKey(), e.getValue());
                }
            }
            if (!residualMacro.isEmpty()) {
                if (hasMacroResidual) {
                    pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE,
                            new Expr.NbtTemplate(new NbtValueExpr.MacroTemplateCompound(residualMacro))));
                } else {
                    pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE, Expr.Const.ofNbt(residualLit)));
                }
            }
        } else {
            return null;
        }
        if (pairs.isEmpty()) return null;
        if (insideCaptureResult) {
            // Inside `execute store` / `return run`, multi-field merge must stay a single ENTITY_DATA_MODIFY(MERGE)
            // so exactly ONE StoreCommit fires with exact Vanilla "any field changed?" semantics!
            if (pairs.size() > 1) return null;
            var sole = pairs.get(0);
            return List.of(
                    new IrOp.WriteState(new StateLoc.EntityField(ref, sole.getKey()), sole.getValue(), true, line),
                    new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(ref)), -1, line)
            );
        }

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

    private Expr parseEntityFieldExpr(EntityFieldId field, String rawVal, boolean isMacroLine,
                                      Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        String s = rawVal.trim();
        if (isMacroLine && s.startsWith("$(") && s.endsWith(")")) {
            String p = s.substring(2, s.length() - 1);
            paramTypes.put(p, fieldParamType(field));
            return new Expr.MacroArg(p, fieldValueType(field));
        }
        NbtValueExpr nbtExpr = parseNbtValueExpr(s, isMacroLine, paramTypes);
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
        if (expr instanceof NbtValueExpr.Literal lit) return nbtToExpr(field, lit.value());
        if (expr instanceof NbtValueExpr.MacroParam mp) return new Expr.MacroArg(mp.paramName(), fieldValueType(field));
        if (expr instanceof NbtValueExpr.MacroTemplateList ml) {
            if (ml.elements().size() == 3 && (field == EntityFieldId.POS_XYZ || field == EntityFieldId.MOTION_XYZ
                    || field == EntityFieldId.DISPLAY_TRANSFORMATION)) {
                Expr vx = nbtExprToExpr(EntityFieldId.POS_X, ml.elements().get(0));
                Expr vy = nbtExprToExpr(EntityFieldId.POS_Y, ml.elements().get(1));
                Expr vz = nbtExprToExpr(EntityFieldId.POS_Z, ml.elements().get(2));
                if (vx != null && vy != null && vz != null) {
                    return new Expr.Vec3(vx, vy, vz);
                }
            }
            // Group 1 fix: 2-element Rotation & 16-element transformation macro lists!
            return new Expr.NbtTemplate(ml);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound mc) return new Expr.NbtTemplate(mc);
        return null;
    }

    private List<IrOp> parseTeleport(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        // === VANILLA COMMAND COVERAGE: entity-to-entity & facing teleport ===
        if (t.size() == 2) {
            EntityRef dst = parseEntityRefToken(t.get(1), paramTypes);
            if (dst == null) return List.of(makeFallback(raw, line, isMacroLine));
            return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_TO_ENTITY,
                    List.of(Expr.Const.ofObj(EntityRef.SELF), Expr.Const.ofObj(dst)), -1, line));
        }
        if (t.size() == 3) {
            EntityRef src = parseEntityRefToken(t.get(1), paramTypes);
            EntityRef dst = parseEntityRefToken(t.get(2), paramTypes);
            if (src == null || dst == null) return List.of(makeFallback(raw, line, isMacroLine));
            return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_TO_ENTITY,
                    List.of(Expr.Const.ofObj(src), Expr.Const.ofObj(dst)), -1, line));
        }
        if (t.size() >= 8 && t.get(5).equals("facing")) {
            EntityRef src = parseEntityRefToken(t.get(1), paramTypes);
            if (src == null) return List.of(makeFallback(raw, line, isMacroLine));
            CoordExpr pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
            Expr[] xyz = coordToExprs(pos);
            if (t.get(6).equals("entity") && (t.size() == 8 || t.size() == 9)) {
                EntityRef faceRef = parseEntityRefToken(t.get(7), paramTypes);
                if (faceRef == null) return List.of(makeFallback(raw, line, isMacroLine));
                int anchorBit = AnchorKind.FEET.flagBit();
                if (t.size() == 9) {
                    if (t.get(8).equals("eyes")) anchorBit = AnchorKind.EYES.flagBit();
                    else if (!t.get(8).equals("feet")) return List.of(makeFallback(raw, line, isMacroLine));
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_FACING,
                        List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2],
                                Expr.TRUE, Expr.Const.ofObj(faceRef), Expr.Const.ofInt(anchorBit),
                                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL), -1, line));
            }
            if (t.size() == 9 && !t.get(6).equals("entity")) {
                CoordExpr facePos = parseCoord(t.get(6), t.get(7), t.get(8), paramTypes);
                Expr[] fxyz = coordToExprs(facePos);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_FACING,
                        List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2],
                                Expr.FALSE, Expr.Const.ofObj(EntityRef.SELF), Expr.ZERO_INT,
                                fxyz[0], fxyz[1], fxyz[2]), -1, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }

        EntityRef ref;
        CoordExpr pos;
        RotExpr rot = null;
        if (t.size() == 4) {
            ref = EntityRef.SELF;
            pos = parseCoord(t.get(1), t.get(2), t.get(3), paramTypes);
        } else if (t.size() == 5) {
            ref = parseEntityRefToken(t.get(1), paramTypes);
            if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
            pos = parseCoord(t.get(2), t.get(3), t.get(4), paramTypes);
        } else if (t.size() == 7) {
            ref = parseEntityRefToken(t.get(1), paramTypes);
            if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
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
        if (t.size() < 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = parseEntityRefToken(t.get(1), paramTypes);
        if (ref == null) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        // === VANILLA COMMAND COVERAGE: rotate <target> facing (<x> <y> <z> | entity <target> [eyes|feet]) ===
        if (t.get(2).equals("facing")) {
            if (t.size() >= 5 && t.get(3).equals("entity") && (t.size() == 5 || t.size() == 6)) {
                EntityRef faceRef = parseEntityRefToken(t.get(4), paramTypes);
                if (faceRef == null) return List.of(makeFallback(raw, line, isMacroLine));
                int anchorBit = AnchorKind.FEET.flagBit();
                if (t.size() == 6) {
                    if (t.get(5).equals("eyes")) anchorBit = AnchorKind.EYES.flagBit();
                    else if (!t.get(5).equals("feet")) return List.of(makeFallback(raw, line, isMacroLine));
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_FACING,
                        List.of(Expr.Const.ofObj(ref), Expr.TRUE, Expr.Const.ofObj(faceRef),
                                Expr.Const.ofInt(anchorBit), Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL),
                        -1, line));
            }
            if (t.size() == 6 && !t.get(3).equals("entity")) {
                CoordExpr facePos = parseCoord(t.get(3), t.get(4), t.get(5), paramTypes);
                Expr[] fxyz = coordToExprs(facePos);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_FACING,
                        List.of(Expr.Const.ofObj(ref), Expr.FALSE, Expr.Const.ofObj(EntityRef.SELF),
                                Expr.ZERO_INT, fxyz[0], fxyz[1], fxyz[2]),
                        -1, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        if (t.size() != 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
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
            ResourceId tagId = ResourceId.parse(targetRaw);
            if (t.size() == 2) {
                return List.of(new IrOp.Call(new Callee.Tag(tagId), List.of(), csId, line));
            }
            // === VANILLA COMMAND COVERAGE: macro arguments on #function_tag calls ===
            if (t.get(2).equals("with") && t.size() >= 5) {
                String srcKind = t.get(3);
                if (srcKind.equals("storage")) {
                    if (containsMacroVar(t.get(4)) || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                        return List.of(makeFallback(raw, line, isMacroLine));
                    }
                    ResourceId ns = ResourceId.parse(t.get(4));
                    CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                    return List.of(new IrOp.Call(new Callee.TagMacro(tagId, List.of(), ns, path, null, null, null, null),
                            List.of(), csId, line));
                }
                if (srcKind.equals("entity")) {
                    EntityRef entRef = parseEntityRefToken(t.get(4), paramTypes);
                    if (entRef == null || (t.size() >= 6 && containsMacroVar(t.get(5)))) {
                        return List.of(makeFallback(raw, line, isMacroLine));
                    }
                    CompiledPath path = t.size() >= 6 ? CompiledPath.parse(t.get(5)) : CompiledPath.ROOT;
                    return List.of(new IrOp.Call(new Callee.TagMacro(tagId, List.of(), null, null, entRef, path, null, null),
                            List.of(), csId, line));
                }
                if (srcKind.equals("block") && t.size() >= 7) {
                    CoordExpr bpos = parseCoord(t.get(4), t.get(5), t.get(6), paramTypes);
                    if (bpos.isPureLocal() || bpos.usesMacro() || (t.size() >= 8 && containsMacroVar(t.get(7)))) {
                        return List.of(makeFallback(raw, line, isMacroLine));
                    }
                    CompiledPath path = t.size() >= 8 ? CompiledPath.parse(t.get(7)) : CompiledPath.ROOT;
                    return List.of(new IrOp.Call(new Callee.TagMacro(tagId, List.of(), null, null, null, null, bpos, path),
                            List.of(), csId, line));
                }
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            String snbt = joinTokens(t, 2);
            NbtValueExpr argExpr = parseNbtValueExpr(snbt, isMacroLine, paramTypes);
            List<String> argNames = new ArrayList<>();
            List<Expr> argValues = new ArrayList<>();
            if (argExpr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) {
                    argNames.add(e.getKey());
                    argValues.add(literalNbtToArgExpr(e.getValue()));
                }
                return List.of(new IrOp.Call(new Callee.TagMacro(tagId, argNames, null, null, null, null, null, null),
                        argValues, csId, line));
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
                return List.of(new IrOp.Call(new Callee.TagMacro(tagId, argNames, null, null, null, null, null, null),
                        argValues, csId, line));
            }
            return List.of(makeFallback(raw, line, isMacroLine));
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
        NbtValueExpr argExpr = parseNbtValueExpr(snbt, isMacroLine, paramTypes);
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
        if (v instanceof NbtValue.NbtInt i) return Expr.Const.ofInt(i.value());
        if (v instanceof NbtValue.NbtByte b) return Expr.Const.ofInt(b.value());
        if (v instanceof NbtValue.NbtShort s) return Expr.Const.ofInt(s.value());
        if (v instanceof NbtValue.NbtLong l) return Expr.Const.ofInt((int) l.value());
        if (v instanceof NbtValue.NbtDouble d) return Expr.Const.ofDouble(d.value());
        if (v instanceof NbtValue.NbtFloat f) return Expr.Const.ofDouble(f.value());
        if (v instanceof NbtValue.NbtString s) return Expr.Const.ofString(s.value());
        return Expr.Const.ofNbt(v);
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
            List<IrOp> inner = parseCommandMulti(sub, line, isMacroLine, objKinds, pool, paramTypes, false, true);
            if (inner.size() == 1 && inner.get(0) instanceof IrOp.Intrinsic intr
                    && (intr.desc().equals(OpRegistry.MACRO_TEMPLATE_LINE) || intr.desc().equals(OpRegistry.OPAQUE_ACTION))) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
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

    private NbtValueExpr parseNbtValueExpr(String raw, boolean isMacroLine,
                                           Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        String s = raw.trim();
        if (!isMacroLine || !containsMacroVar(s)) {
            return new NbtValueExpr.Literal(NbtValue.parseSnbt(s));
        }
        if (s.startsWith("$(") && countMacroVars(s) == 1) {
            if (s.endsWith(")")) {
                String p = s.substring(2, s.length() - 1);
                paramTypes.putIfAbsent(p, MacroParamSchema.MacroParamType.ANY);
                return new NbtValueExpr.MacroParam(p);
            }
            // Group 1 fix: typed macro NBT tokens like `$(var1)f`, `$(x)d`, `$(b)b`, `$(s)s`, `$(l)L`
            if (s.length() >= 5 && s.charAt(s.length() - 2) == ')') {
                NumericType hint = parseNbtNumericSuffix(s.charAt(s.length() - 1));
                if (hint != null) {
                    String p = s.substring(2, s.length() - 2);
                    paramTypes.putIfAbsent(p, (hint == NumericType.FLOAT || hint == NumericType.DOUBLE)
                            ? MacroParamSchema.MacroParamType.DOUBLE : MacroParamSchema.MacroParamType.INT);
                    return new NbtValueExpr.MacroParam(p, hint);
                }
            }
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
                    entries.put(k, parseNbtValueExpr(v, isMacroLine, paramTypes));
                }
            }
            return new NbtValueExpr.MacroTemplateCompound(entries);
        }
        if (s.startsWith("[") && s.endsWith("]")) {
            String inner = s.substring(1, s.length() - 1).trim();
            List<NbtValueExpr> elems = new ArrayList<>();
            if (!inner.isEmpty()) {
                for (String item : splitTopLevel(inner, ',')) {
                    elems.add(parseNbtValueExpr(item.trim(), isMacroLine, paramTypes));
                }
            }
            return new NbtValueExpr.MacroTemplateList(elems);
        }
        throw new IllegalArgumentException("Cannot lift embedded macro SNBT token: " + raw);
    }

    private static ScoreSlot makeSlot(ScoreHolder holder, String obj, Map<String, ObjectiveKind> objKinds) {
        ObjectiveKind kind = objKinds.get(obj);
        boolean isDummy = (kind != null)
                ? (kind == ObjectiveKind.DUMMY)
                : !objKinds.containsKey(IrPack.AUTHORITATIVE_SNAPSHOT_KEY);
        return new ScoreSlot(holder, obj, isDummy);
    }

    private static IrOp makeFallback(String rawText, int line, boolean isMacroLine) {
        String trimmed = rawText.trim();
        int sp = trimmed.indexOf(' ');
        String verb = sp < 0 ? trimmed : trimmed.substring(0, sp);
        VisualAudioKind va = VisualAudioKind.fromVerb(verb);
        if (isMacroLine && containsMacroVar(trimmed)) {
            EffectSummary eff = va != null
                    ? OpRegistry.computeVisualAudioEffect(va, trimmed, true)
                    : EffectSummary.OPAQUE_BARRIER;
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
                for (Object k : map.keySet()) {
                    if (!"condition".equals(k) && !"chance".equals(k)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                }
                Object chance = map.get("chance");
                if (!(chance instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                    // Dynamic NumberProvider (e.g. score/uniform/binomial) -> fail closed to conservative OpaquePredicate!
                    yield new PredExpr.OpaquePredicate(id, -1);
                }
                yield new PredExpr.RandomChance(n.doubleValue());
            }
            case "minecraft:inverted" -> {
                for (Object k : map.keySet()) {
                    if (!"condition".equals(k) && !"term".equals(k)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                }
                yield new PredExpr.Inverted(liftPredicateJson(id, map.get("term")));
            }
            case "minecraft:all_of" -> {
                for (Object k : map.keySet()) {
                    if (!"condition".equals(k) && !"terms".equals(k)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                }
                if (!(map.get("terms") instanceof List<?> list)) {
                    yield new PredExpr.OpaquePredicate(id, -1);
                }
                List<PredExpr> terms = new ArrayList<>(list.size());
                for (Object item : list) terms.add(liftPredicateJson(id, item));
                yield new PredExpr.AllOf(terms);
            }
            case "minecraft:any_of" -> {
                for (Object k : map.keySet()) {
                    if (!"condition".equals(k) && !"terms".equals(k)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                }
                if (!(map.get("terms") instanceof List<?> list)) {
                    yield new PredExpr.OpaquePredicate(id, -1);
                }
                List<PredExpr> terms = new ArrayList<>(list.size());
                for (Object item : list) terms.add(liftPredicateJson(id, item));
                yield new PredExpr.AnyOf(terms);
            }
            case "minecraft:entity_properties" -> {
                for (Object k : map.keySet()) {
                    if (!"condition".equals(k) && !"entity".equals(k) && !"predicate".equals(k)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                }
                Object entityTarget = map.get("entity");
                if (!"this".equals(entityTarget)) {
                    yield new PredExpr.OpaquePredicate(id, -1);
                }
                String entityType = null;
                Boolean onGround = null;
                Boolean sneaking = null;
                Object predObj = map.get("predicate");
                if (predObj != null) {
                    if (!(predObj instanceof Map<?, ?> pred)) {
                        yield new PredExpr.OpaquePredicate(id, -1);
                    }
                    // Fail closed if ANY unsupported field is present (location, distance, nbt, effects,
                    // equipment, slots, team, type_specific, etc.) so PREDICATE_EVAL keeps full conservative effects!
                    for (var entry : pred.entrySet()) {
                        Object pk = entry.getKey();
                        Object pv = entry.getValue();
                        if ("type".equals(pk)) {
                            if (!(pv instanceof String t) || t.isEmpty() || t.startsWith("#")) {
                                yield new PredExpr.OpaquePredicate(id, -1);
                            }
                            entityType = SelectorPlan.normalizeEntityType(t);
                        } else if ("flags".equals(pk)) {
                            if (!(pv instanceof Map<?, ?> flags)) {
                                yield new PredExpr.OpaquePredicate(id, -1);
                            }
                            for (var fe : flags.entrySet()) {
                                Object fk = fe.getKey();
                                Object fv = fe.getValue();
                                if ("is_sneaking".equals(fk) && fv instanceof Boolean b) {
                                    sneaking = b;
                                } else if ("is_on_ground".equals(fk) && fv instanceof Boolean b) {
                                    onGround = b;
                                } else {
                                    yield new PredExpr.OpaquePredicate(id, -1);
                                }
                            }
                        } else {
                            yield new PredExpr.OpaquePredicate(id, -1);
                        }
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

    // === VANILLA COMMAND COVERAGE ===

    private static boolean isSelectorGuaranteedNonPlayer(SelectorPlan sel) {
        if (sel == null) return false;
        if (sel.entityType() != null && !sel.entityType().contains("#")) {
            boolean isPlayerType = "minecraft:player".equals(sel.entityType());
            if (!sel.entityTypeNegated() && !isPlayerType) return true;
            if (sel.entityTypeNegated() && isPlayerType) return true;
        }
        return false;
    }

    private static boolean canEntityRefBePlayer(EntityRef ref, boolean selfGuaranteedNonPlayer) {
        if (ref instanceof EntityRef.Self) {
            return !selfGuaranteedNonPlayer;
        }
        return EffectAnalyzer.canBePlayer(ref);
    }

    private static int parseHeightmapOrdinal(String s) {
        return switch (s) {
            case "world_surface" -> 0;
            case "motion_blocking" -> 1;
            case "motion_blocking_no_leaves" -> 2;
            case "ocean_floor" -> 3;
            default -> -1;
        };
    }

    private static EntityRef parseEntityRefToken(String tok, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (tok.startsWith("$(") && tok.endsWith(")") && countMacroVars(tok) == 1) {
            String p = tok.substring(2, tok.length() - 1);
            paramTypes.putIfAbsent(p, MacroParamSchema.MacroParamType.STRING);
            return new EntityRef.MacroEntity(p);
        }
        if (containsMacroVar(tok)) return null;
        return EntityRef.fromSelector(SelectorPlan.parse(tok));
    }

    private static Expr parseDoubleExpr(String tok, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (tok.startsWith("$(") && tok.endsWith(")") && countMacroVars(tok) == 1) {
            String p = tok.substring(2, tok.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.DOUBLE);
            return new Expr.MacroArg(p, ValueType.DOUBLE);
        }
        if (containsMacroVar(tok)) return null;
        return Expr.Const.ofDouble(Double.parseDouble(tok));
    }

    private static Expr parseFloatExpr(String tok, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (tok.startsWith("$(") && tok.endsWith(")") && countMacroVars(tok) == 1) {
            String p = tok.substring(2, tok.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.FLOAT);
            return new Expr.MacroArg(p, ValueType.FLOAT);
        }
        if (containsMacroVar(tok)) return null;
        return Expr.Const.ofFloat(Float.parseFloat(tok));
    }

    private static Expr parseIntExpr(String tok, Map<String, MacroParamSchema.MacroParamType> paramTypes) {
        if (tok.startsWith("$(") && tok.endsWith(")") && countMacroVars(tok) == 1) {
            String p = tok.substring(2, tok.length() - 1);
            paramTypes.put(p, MacroParamSchema.MacroParamType.INT);
            return new Expr.MacroArg(p, ValueType.INT);
        }
        if (containsMacroVar(tok)) return null;
        return Expr.Const.ofInt(Integer.parseInt(tok));
    }

    private static NumericType parseNbtNumericSuffix(char c) {
        return switch (c) {
            case 'b', 'B' -> NumericType.BYTE;
            case 's', 'S' -> NumericType.SHORT;
            case 'l', 'L' -> NumericType.LONG;
            case 'f', 'F' -> NumericType.FLOAT;
            case 'd', 'D' -> NumericType.DOUBLE;
            default -> null;
        };
    }

    private static StorageOpKind parseModifyOp(List<String> t, int opIdx, int[] idxOut, int[] srcModeIdxOut) {
        if (opIdx >= t.size()) return null;
        idxOut[0] = 0;
        String op = t.get(opIdx);
        return switch (op) {
            case "set" -> { srcModeIdxOut[0] = opIdx + 1; yield StorageOpKind.SET; }
            case "append" -> { srcModeIdxOut[0] = opIdx + 1; yield StorageOpKind.APPEND; }
            case "prepend" -> { srcModeIdxOut[0] = opIdx + 1; yield StorageOpKind.PREPEND; }
            case "merge" -> { srcModeIdxOut[0] = opIdx + 1; yield StorageOpKind.MERGE; }
            case "insert" -> {
                if (opIdx + 2 >= t.size() || containsMacroVar(t.get(opIdx + 1))) yield null;
                idxOut[0] = Integer.parseInt(t.get(opIdx + 1));
                srcModeIdxOut[0] = opIdx + 2;
                yield StorageOpKind.INSERT;
            }
            default -> null;
        };
    }

    private NbtValueExpr parseDataModifySource(
            List<String> t,
            int srcModeIdx,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (srcModeIdx >= t.size()) return null;
        String srcMode = t.get(srcModeIdx);
        if (srcMode.equals("value")) {
            if (srcModeIdx + 1 >= t.size()) return null;
            return parseNbtValueExpr(joinTokens(t, srcModeIdx + 1), isMacroLine, paramTypes);
        }
        if (srcMode.equals("from")) {
            int[] next = new int[1];
            NbtValueExpr src = parseDataSourceRef(t, srcModeIdx + 1, next, paramTypes);
            if (src == null || next[0] != t.size()) return null;
            return src;
        }
        if (srcMode.equals("string")) {
            int[] next = new int[1];
            NbtValueExpr src = parseDataSourceRef(t, srcModeIdx + 1, next, paramTypes);
            if (src == null) return null;
            int rem = t.size() - next[0];
            if (rem == 0) {
                return new NbtValueExpr.StringSlice(src, null, null);
            }
            if (rem == 1) {
                Expr start = parseIntExpr(t.get(next[0]), paramTypes);
                if (start == null) return null;
                return new NbtValueExpr.StringSlice(src, start, null);
            }
            if (rem == 2) {
                Expr start = parseIntExpr(t.get(next[0]), paramTypes);
                Expr end = parseIntExpr(t.get(next[0] + 1), paramTypes);
                if (start == null || end == null) return null;
                return new NbtValueExpr.StringSlice(src, start, end);
            }
            return null;
        }
        return null;
    }

    private NbtValueExpr parseDataSourceRef(
            List<String> t,
            int idx,
            int[] nextIdxOut,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if (idx + 1 >= t.size()) return null;
        String srcKind = t.get(idx);
        if (srcKind.equals("storage")) {
            if (containsMacroVar(t.get(idx + 1))) return null;
            ResourceId srcNs = ResourceId.parse(t.get(idx + 1));
            if (idx + 2 < t.size()) {
                if (containsMacroVar(t.get(idx + 2))) return null;
                nextIdxOut[0] = idx + 3;
                return new NbtValueExpr.FromStorage(srcNs, CompiledPath.parse(t.get(idx + 2)));
            }
            nextIdxOut[0] = idx + 2;
            return new NbtValueExpr.FromStorage(srcNs, CompiledPath.ROOT);
        }
        if (srcKind.equals("entity")) {
            EntityRef srcRef = parseEntityRefToken(t.get(idx + 1), paramTypes);
            if (srcRef == null) return null;
            if (idx + 2 < t.size()) {
                if (containsMacroVar(t.get(idx + 2))) return null;
                nextIdxOut[0] = idx + 3;
                return new NbtValueExpr.FromEntity(srcRef, CompiledPath.parse(t.get(idx + 2)));
            }
            nextIdxOut[0] = idx + 2;
            return new NbtValueExpr.FromEntity(srcRef, CompiledPath.ROOT);
        }
        if (srcKind.equals("block")) {
            if (idx + 3 >= t.size()) return null;
            CoordExpr pos = parseCoord(t.get(idx + 1), t.get(idx + 2), t.get(idx + 3), paramTypes);
            if (pos.isPureLocal() || pos.usesMacro()) return null;
            if (idx + 4 < t.size()) {
                if (containsMacroVar(t.get(idx + 4))) return null;
                nextIdxOut[0] = idx + 5;
                return new NbtValueExpr.FromBlock(pos, CompiledPath.parse(t.get(idx + 4)));
            }
            nextIdxOut[0] = idx + 4;
            return new NbtValueExpr.FromBlock(pos, CompiledPath.ROOT);
        }
        return null;
    }

    private static int parseTimeTicks(String tok) {
        if (tok == null || tok.isEmpty() || containsMacroVar(tok)) return -1;
        char last = tok.charAt(tok.length() - 1);
        int mult = 1;
        String numPart = tok;
        if (last == 'd') { mult = 24000; numPart = tok.substring(0, tok.length() - 1); }
        else if (last == 's') { mult = 20; numPart = tok.substring(0, tok.length() - 1); }
        else if (last == 't') { mult = 1; numPart = tok.substring(0, tok.length() - 1); }
        float val = Float.parseFloat(numPart);
        if (val < 0.0f || !Float.isFinite(val)) return -1;
        return Math.round(val * mult);
    }

    private static final long ANNOTATED_PLAYER_MASK = SelectorPlan.typeBit("minecraft:player");
    private static final long ANNOTATED_ITEM_MASK = SelectorPlan.typeBit("minecraft:item");

    private static List<IrOp> annotatedCmd(String raw, EffectSummary effect, boolean invalidatesBlockCache, int line) {
        return List.of(new IrOp.Intrinsic(
                OpRegistry.ANNOTATED_OPAQUE_CMD,
                List.of(Expr.Const.ofString(raw), Expr.Const.ofBool(invalidatesBlockCache), Expr.Const.ofObj(effect)),
                -1, line));
    }

    private List<IrOp> parseTrigger(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2 || containsMacroVar(t.get(1))) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String obj = t.get(1);
        boolean valid = (t.size() == 2)
                || (t.size() == 4 && (t.get(2).equals("add") || t.get(2).equals("set"))
                        && parseIntExpr(t.get(3), paramTypes) != null);
        if (!valid) return List.of(makeFallback(raw, line, isMacroLine));
        ScoreEffect se = new ScoreEffect(Set.of(), Set.of(), false, false, Set.of(obj), Set.of(obj), false, false);
        EffectSummary eff = new EffectSummary(StateLoc.CTX_EXECUTOR_MASK, 0, se, StorageEffect.NONE, EntityEffect.NONE,
                false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseItem(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            boolean selfGuaranteedNonPlayer
    ) {
        if (isMacroLine && containsMacroVar(raw)) return List.of(makeFallback(raw, line, isMacroLine));
        if (t.size() < 6) return List.of(makeFallback(raw, line, isMacroLine));
        String action = t.get(1);
        String targetKind = t.get(2);
        if (!action.equals("replace") && !action.equals("modify")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        if (targetKind.equals("entity")) {
            EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(3)));
            boolean nonPlayer = !canEntityRefBePlayer(ref, selfGuaranteedNonPlayer);
            String slot = t.get(4);
            // Hot primitive fast-path kept direct: single-slot `item replace entity <sel> <slot> with <item> [count]`
            if (action.equals("replace") && t.get(5).equals("with") && (t.size() == 7 || t.size() == 8)) {
                String itemSpec = t.get(6);
                int count = t.size() == 8 ? Integer.parseInt(t.get(7)) : 1;
                if (count < 1) return List.of(makeFallback(raw, line, isMacroLine));
                return List.of(new IrOp.Intrinsic(OpRegistry.ITEM_ENTITY_OP,
                        List.of(Expr.Const.ofObj(ref), Expr.Const.ofBool(nonPlayer), Expr.Const.ofInt(0),
                                Expr.Const.ofString(slot), Expr.Const.ofString(itemSpec),
                                Expr.Const.ofInt(count), Expr.Const.ofString(raw)),
                        -1, line));
            }
            if (action.equals("modify") && t.size() >= 6) {
                // Item modifiers may evaluate arbitrary loot conditions/functions (scores, storage, RNG, entities).
                return annotatedCmd(raw, EffectSummary.OPAQUE_BARRIER, false, line);
            }
            if (action.equals("replace") && t.get(5).equals("from") && t.size() >= 8) {
                String srcKind = t.get(6);
                boolean hasModifier = (srcKind.equals("entity") && t.size() > 9)
                        || (srcKind.equals("block") && t.size() > 11);
                if (hasModifier) {
                    return annotatedCmd(raw, EffectSummary.OPAQUE_BARRIER, false, line);
                }
                if (srcKind.equals("entity") && t.get(7).contains("scores=")) {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
                EffectSummary dstRes = EffectAnalyzer.entityRefResolutionEffect(ref);
                int ctx = dstRes.ctxReadMask() | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                EffectSummary eff;
                if (!nonPlayer && EffectAnalyzer.canBePlayer(ref)) {
                    eff = dstRes.merge(EffectSummary.callbackCapable(ctx));
                } else {
                    EntityEffect ee = EntityEffect.writeFields(
                            EffectAnalyzer.entityRefTypeMask(ref),
                            EntityFieldId.EQUIPMENT.bitMask(),
                            EffectAnalyzer.isNonSelf(ref));
                    eff = dstRes.merge(new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                            true, false, false, false));
                }
                if (srcKind.equals("entity")) {
                    EntityRef srcRef = EntityRef.fromSelector(SelectorPlan.parse(t.get(7)));
                    long srcTypeMask = EffectAnalyzer.entityRefTypeMask(srcRef);
                    eff = eff.merge(EffectAnalyzer.entityRefResolutionEffect(srcRef))
                            .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE,
                                    EntityEffect.readFields(srcTypeMask, EntityFieldId.EQUIPMENT.bitMask(), true),
                                    false, false, false, false));
                }
                return annotatedCmd(raw, eff, false, line);
            }
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        if (targetKind.equals("block") && t.size() >= 8) {
            if (action.equals("modify")) {
                // Item modifiers may evaluate arbitrary loot conditions/functions (scores, storage, RNG, entities).
                return annotatedCmd(raw, EffectSummary.OPAQUE_BARRIER, false, line);
            }
            boolean fromEntity = t.size() >= 10 && t.get(7).equals("from") && t.get(8).equals("entity");
            boolean fromBlock = t.size() >= 12 && t.get(7).equals("from") && t.get(8).equals("block");
            if ((fromEntity && t.size() > 11) || (fromBlock && t.size() > 13)) {
                return annotatedCmd(raw, EffectSummary.OPAQUE_BARRIER, false, line);
            }
            if (fromEntity && t.get(9).contains("scores=")) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            EffectSummary eff = new EffectSummary(
                    StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, true, true, false, false);
            if (fromEntity) {
                EntityRef srcRef = EntityRef.fromSelector(SelectorPlan.parse(t.get(9)));
                long srcTypeMask = EffectAnalyzer.entityRefTypeMask(srcRef);
                eff = eff.merge(EffectAnalyzer.entityRefResolutionEffect(srcRef))
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE,
                                EntityEffect.readFields(srcTypeMask, EntityFieldId.EQUIPMENT.bitMask(), true),
                                false, false, false, false));
            }
            return annotatedCmd(raw, eff, false, line);
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private List<IrOp> parseEffect(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean selfGuaranteedNonPlayer
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String action = t.get(1);
        if (action.equals("give")) {
            if (t.size() < 4 || t.size() > 7 || containsMacroVar(t.get(3))) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            EntityRef ref = parseEntityRefToken(t.get(2), paramTypes);
            if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
            boolean nonPlayer = !canEntityRefBePlayer(ref, selfGuaranteedNonPlayer);
            String effectId = t.get(3);
            if (t.size() >= 5 && !t.get(4).equals("infinite")) {
                Expr sec = parseIntExpr(t.get(4), paramTypes);
                if (sec == null || (sec instanceof Expr.Const c && c.asInt() < 1)) {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
            }
            if (t.size() >= 6) {
                Expr amp = parseIntExpr(t.get(5), paramTypes);
                if (amp == null || (amp instanceof Expr.Const c && (c.asInt() < 0 || c.asInt() > 255))) {
                    return List.of(makeFallback(raw, line, isMacroLine));
                }
            }
            if (t.size() >= 7 && !t.get(6).equals("true") && !t.get(6).equals("false")) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            int ctx = EffectAnalyzer.entityRefCtxRead(ref) | StateLoc.CTX_EXECUTOR_MASK;
            boolean canKill = effectId.contains("instant_damage") || effectId.contains("instant_health");
            EffectSummary eff;
            boolean invalidatesBlocks;
            if (canKill || (!nonPlayer && EffectAnalyzer.canBePlayer(ref))) {
                eff = EffectSummary.callbackCapable(ctx);
                invalidatesBlocks = true;
            } else {
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                long effectWriteFields = EntityFieldId.ACTIVE_EFFECTS.bitMask()
                        | EntityFieldId.ATTRIBUTES.bitMask()
                        | EntityFieldId.HEALTH.bitMask()
                        | EntityFieldId.ABSORPTION.bitMask()
                        | EntityFieldId.GLOWING.bitMask();
                EntityEffect ee = EntityEffect.writeFields(
                        EffectAnalyzer.entityRefTypeMask(ref),
                        effectWriteFields,
                        EffectAnalyzer.isNonSelf(ref));
                eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
                invalidatesBlocks = false;
            }
            return annotatedCmd(raw, eff, invalidatesBlocks, line);
        }
        if (action.equals("clear")) {
            if (t.size() > 4) return List.of(makeFallback(raw, line, isMacroLine));
            EntityRef ref = t.size() >= 3 ? parseEntityRefToken(t.get(2), paramTypes) : EntityRef.SELF;
            if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
            boolean nonPlayer = !canEntityRefBePlayer(ref, selfGuaranteedNonPlayer);
            int ctx = EffectAnalyzer.entityRefCtxRead(ref);
            EffectSummary eff;
            boolean invalidatesBlocks;
            if (!nonPlayer && EffectAnalyzer.canBePlayer(ref)) {
                eff = EffectSummary.callbackCapable(ctx);
                invalidatesBlocks = true;
            } else {
                ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
                long effectWriteFields = EntityFieldId.ACTIVE_EFFECTS.bitMask()
                        | EntityFieldId.ATTRIBUTES.bitMask()
                        | EntityFieldId.HEALTH.bitMask()
                        | EntityFieldId.ABSORPTION.bitMask()
                        | EntityFieldId.GLOWING.bitMask();
                EntityEffect ee = EntityEffect.writeFields(
                        EffectAnalyzer.entityRefTypeMask(ref),
                        effectWriteFields,
                        EffectAnalyzer.isNonSelf(ref));
                eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
                invalidatesBlocks = false;
            }
            return annotatedCmd(raw, eff, invalidatesBlocks, line);
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private List<IrOp> parseAttribute(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 4 || containsMacroVar(t.get(2))) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = parseEntityRefToken(t.get(1), paramTypes);
        if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
        String sub = t.get(3);
        Boolean readOnly = null;
        if (sub.equals("get") && (t.size() == 4 || (t.size() == 5 && parseDoubleExpr(t.get(4), paramTypes) != null))) {
            readOnly = Boolean.TRUE;
        } else if (sub.equals("base") && t.size() >= 5) {
            String bsub = t.get(4);
            if (bsub.equals("get") && (t.size() == 5 || (t.size() == 6 && parseDoubleExpr(t.get(5), paramTypes) != null))) {
                readOnly = Boolean.TRUE;
            } else if ((bsub.equals("set") && t.size() == 6 && parseDoubleExpr(t.get(5), paramTypes) != null)
                    || (bsub.equals("reset") && t.size() == 5)) {
                readOnly = Boolean.FALSE;
            }
        } else if (sub.equals("modifier") && t.size() >= 6) {
            String msub = t.get(4);
            if (msub.equals("add") && t.size() >= 8) {
                readOnly = Boolean.FALSE;
            } else if (msub.equals("remove") && t.size() == 6) {
                readOnly = Boolean.FALSE;
            } else if (msub.equals("value") && t.size() >= 7 && t.size() <= 8 && t.get(5).equals("get")) {
                readOnly = Boolean.TRUE;
            }
        }
        if (readOnly == null) return List.of(makeFallback(raw, line, isMacroLine));
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
        long tMask = EffectAnalyzer.entityRefTypeMask(ref);
        boolean nonSelf = EffectAnalyzer.isNonSelf(ref);
        long attrWriteFields = EntityFieldId.ATTRIBUTES.bitMask()
                | EntityFieldId.HEALTH.bitMask()
                | EntityFieldId.ABSORPTION.bitMask();
        EntityEffect ee = readOnly
                ? EntityEffect.readFields(tMask, EntityFieldId.ATTRIBUTES.bitMask(), nonSelf)
                : EntityEffect.writeFields(tMask, attrWriteFields, nonSelf);
        EffectSummary eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseSchedule(List<String> t, String raw, int line, boolean isMacroLine) {
        if (isMacroLine && containsMacroVar(raw)) return List.of(makeFallback(raw, line, isMacroLine));
        if (t.size() < 3) return List.of(makeFallback(raw, line, isMacroLine));
        String action = t.get(1);
        EffectSummary noCurrentTickEffect = new EffectSummary(
                StateLoc.CTX_DIM_MASK, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                false, false, false, false);
        if (action.equals("function") && (t.size() == 4 || t.size() == 5)) {
            if (parseTimeTicks(t.get(3)) < 0) return List.of(makeFallback(raw, line, isMacroLine));
            if (t.size() == 5 && !t.get(4).equals("append") && !t.get(4).equals("replace")) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            return annotatedCmd(raw, noCurrentTickEffect, false, line);
        }
        if (action.equals("clear") && t.size() == 3) {
            return annotatedCmd(raw, noCurrentTickEffect, false, line);
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private List<IrOp> parseSetBlock(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 5 || t.size() > 7) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int mode = 0; // 0=replace, 1=destroy, 2=keep
        int idx = 5;
        if (idx < t.size()) {
            String tok = t.get(idx);
            if (tok.equals("replace")) { mode = 0; idx++; }
            else if (tok.equals("destroy")) { mode = 1; idx++; }
            else if (tok.equals("keep")) { mode = 2; idx++; }
        }
        if (idx < t.size() && t.get(idx).equals("strict")) {
            idx++;
        }
        if (idx != t.size()) return List.of(makeFallback(raw, line, isMacroLine));
        boolean isDestroy = mode == 1;
        boolean isKeep = mode == 2;
        EntityEffect ee = isDestroy ? EntityEffect.spawnType(ANNOTATED_ITEM_MASK) : EntityEffect.NONE;
        int posCtx = StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK
                | (raw.contains("^") ? (StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK) : 0);
        EffectSummary eff = new EffectSummary(posCtx, 0,
                ScoreEffect.NONE, StorageEffect.NONE, ee, isKeep || isDestroy, true, false, false);
        return annotatedCmd(raw, eff, true, line);
    }

    private List<IrOp> parseFill(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 8) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String mode = t.size() >= 9 ? t.get(8) : "replace";
        boolean isDestroy = mode.equals("destroy");
        boolean simpleReplace = mode.equals("replace") && (t.size() == 8 || t.size() == 9 || (t.size() == 10 && t.get(9).equals("strict")));
        boolean readsBlocks = !simpleReplace;
        EntityEffect ee = isDestroy ? EntityEffect.spawnType(ANNOTATED_ITEM_MASK) : EntityEffect.NONE;
        int posCtx = StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK
                | (raw.contains("^") ? (StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK) : 0);
        EffectSummary eff = new EffectSummary(posCtx, 0,
                ScoreEffect.NONE, StorageEffect.NONE, ee, readsBlocks, true, false, false);
        return annotatedCmd(raw, eff, true, line);
    }

    private List<IrOp> parseClone(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 10) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int posCtx = StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK
                | (raw.contains("^") ? (StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK) : 0);
        EffectSummary eff = new EffectSummary(posCtx, 0,
                ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE, true, true, false, false);
        return annotatedCmd(raw, eff, true, line);
    }

    private List<IrOp> parseRandom(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 3 || t.size() > 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String sub = t.get(1);
        if (!sub.equals("value") && !sub.equals("roll")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        ScoreRange range = ScoreRange.parse(t.get(2));
        boolean hasMin = range.min() != null;
        boolean hasMax = range.max() != null;
        int min = hasMin ? range.min() : Integer.MIN_VALUE;
        int max = hasMax ? range.max() : Integer.MAX_VALUE;
        String seqId = t.size() == 4 ? t.get(3) : "";
        return List.of(new IrOp.Intrinsic(OpRegistry.WORLD_RANDOM,
                List.of(Expr.Const.ofInt(min), Expr.Const.ofInt(max),
                        Expr.Const.ofBool(hasMin), Expr.Const.ofBool(hasMax),
                        Expr.Const.ofString(seqId), Expr.Const.ofBool(sub.equals("roll"))),
                -1, line));
    }

    private List<IrOp> parseSummon(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2 || containsMacroVar(t.get(1))) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        if (t.size() != 2 && t.size() < 5) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        ResourceId typeId = ResourceId.parse(t.get(1));
        String typeStr = typeId.toString();
        String nbtStr = t.size() >= 6 ? joinTokens(t, 5) : "";
        // Without explicit NBT, Vanilla runs Mob.finalizeSpawn() on Mobs (RNG + block/world reads + possible riders!)
        boolean hasExplicitNbt = !nbtStr.isEmpty();
        boolean knownNonRider = typeStr.equals("minecraft:marker")
                || typeStr.equals("minecraft:item_display")
                || typeStr.equals("minecraft:block_display")
                || typeStr.equals("minecraft:text_display")
                || typeStr.equals("minecraft:interaction")
                || typeStr.equals("minecraft:armor_stand")
                || typeStr.equals("minecraft:area_effect_cloud");
        boolean hasPassengers = hasExplicitNbt && nbtStr.contains("Passengers");
        EntityEffect ee = ((hasExplicitNbt || knownNonRider) && !hasPassengers)
                ? EntityEffect.spawnType(SelectorPlan.typeBit(typeStr))
                : EntityEffect.SPAWN;
        int posCtx = StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK
                | (raw.contains("^") ? (StateLoc.CTX_ROT_MASK | StateLoc.CTX_ANCHOR_MASK | StateLoc.CTX_EXECUTOR_MASK) : 0);
        boolean mayFinalizeSpawn = !hasExplicitNbt && !knownNonRider;
        EffectSummary eff = new EffectSummary(posCtx, 0,
                ScoreEffect.NONE, StorageEffect.NONE, ee,
                mayFinalizeSpawn, false, false, false,
                mayFinalizeSpawn, false, true);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseAdvancement(List<String> t, String raw, int line, boolean isMacroLine) {
        // Soundness: ONLY `advancement revoke` is non-barrier (`grant` can trigger reward functions -> keep OPAQUE!).
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 4 || !t.get(1).equals("revoke")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(2)));
        String modeStr = t.get(3);
        int mode = switch (modeStr) {
            case "only" -> 0;
            case "from" -> 1;
            case "through" -> 2;
            case "until" -> 3;
            case "everything" -> 4;
            default -> -1;
        };
        if (mode < 0) return List.of(makeFallback(raw, line, isMacroLine));
        if (mode == 4 && t.size() != 4) return List.of(makeFallback(raw, line, isMacroLine));
        if (mode != 4 && t.size() < 5) return List.of(makeFallback(raw, line, isMacroLine));
        if (mode != 0 && mode != 4 && t.size() != 5) return List.of(makeFallback(raw, line, isMacroLine));
        if (mode == 0 && t.size() > 6) return List.of(makeFallback(raw, line, isMacroLine));
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
        EntityEffect ee = EntityEffect.writeFields(ANNOTATED_PLAYER_MASK, 0L, EffectAnalyzer.isNonSelf(ref));
        EffectSummary eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseClear(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() > 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = t.size() >= 2 ? EntityRef.fromSelector(SelectorPlan.parse(t.get(1))) : EntityRef.SELF;
        int maxCount = -1;
        if (t.size() == 4) {
            maxCount = Integer.parseInt(t.get(3));
            if (maxCount < 0) return List.of(makeFallback(raw, line, isMacroLine));
        }
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        EffectSummary eff;
        boolean invalidatesBlocks;
        if (maxCount == 0) {
            ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
            EntityEffect ee = EntityEffect.readFields(
                    ANNOTATED_PLAYER_MASK, EntityFieldId.EQUIPMENT.bitMask(), EffectAnalyzer.isNonSelf(ref));
            eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            invalidatesBlocks = false;
        } else {
            eff = EffectSummary.callbackCapable(ctx);
            invalidatesBlocks = true;
        }
        return annotatedCmd(raw, eff, invalidatesBlocks, line);
    }

    private List<IrOp> parseGive(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 3 || t.size() > 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(1)));
        int count = t.size() == 4 ? Integer.parseInt(t.get(3)) : 1;
        if (count < 1) return List.of(makeFallback(raw, line, isMacroLine));
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        return annotatedCmd(raw, EffectSummary.callbackCapable(ctx), true, line);
    }

    private List<IrOp> parseDamage(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 3) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(1)));
        float amt = Float.parseFloat(t.get(2));
        if (amt < 0.0f) return List.of(makeFallback(raw, line, isMacroLine));
        int ctx = EffectAnalyzer.entityRefCtxRead(ref) | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
        return annotatedCmd(raw, EffectSummary.callbackCapable(ctx), true, line);
    }

    private List<IrOp> parseExperience(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 4 || t.size() > 5) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String action = t.get(1);
        EntityRef ref = parseEntityRefToken(t.get(2), paramTypes);
        if (ref == null) return List.of(makeFallback(raw, line, isMacroLine));
        boolean isQuery;
        if (action.equals("query") && t.size() == 4 && (t.get(3).equals("points") || t.get(3).equals("levels"))) {
            isQuery = true;
        } else if (action.equals("add") || action.equals("set")) {
            Expr amt = parseIntExpr(t.get(3), paramTypes);
            if (amt == null) return List.of(makeFallback(raw, line, isMacroLine));
            if (t.size() == 5 && !t.get(4).equals("levels") && !t.get(4).equals("points")) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            if (action.equals("set") && amt instanceof Expr.Const c && c.asInt() < 0) {
                return List.of(makeFallback(raw, line, isMacroLine));
            }
            isQuery = false;
        } else {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
        boolean nonSelf = EffectAnalyzer.isNonSelf(ref);
        EntityEffect ee = isQuery
                ? EntityEffect.readFields(ANNOTATED_PLAYER_MASK, EntityFieldId.XP.bitMask(), nonSelf)
                : EntityEffect.writeFields(ANNOTATED_PLAYER_MASK, EntityFieldId.XP.bitMask(), nonSelf);
        EffectSummary eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseGameMode(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2 || t.size() > 3) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String m = t.get(1);
        if (!m.equals("survival") && !m.equals("creative") && !m.equals("adventure") && !m.equals("spectator")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = t.size() == 3 ? EntityRef.fromSelector(SelectorPlan.parse(t.get(2))) : EntityRef.SELF;
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
        EntityEffect ee = EntityEffect.writeFields(
                ANNOTATED_PLAYER_MASK, EntityFieldId.GAMEMODE.bitMask(), EffectAnalyzer.isNonSelf(ref));
        EffectSummary eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseRide(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean selfGuaranteedNonPlayer
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 3) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef target = parseEntityRefToken(t.get(1), paramTypes);
        if (target == null) return List.of(makeFallback(raw, line, isMacroLine));
        boolean nonPlayer = !canEntityRefBePlayer(target, selfGuaranteedNonPlayer);
        String action = t.get(2);
        boolean isMount;
        EntityRef veh = null;
        if (action.equals("dismount") && t.size() == 3) {
            isMount = false;
        } else if (action.equals("mount") && t.size() == 4) {
            isMount = true;
            veh = parseEntityRefToken(t.get(3), paramTypes);
            if (veh == null) return List.of(makeFallback(raw, line, isMacroLine));
        } else {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int ctx = EffectAnalyzer.entityRefCtxRead(target) | (veh != null ? EffectAnalyzer.entityRefCtxRead(veh) : 0);
        EffectSummary eff;
        boolean invalidatesBlocks;
        if (isMount && !nonPlayer && EffectAnalyzer.canBePlayer(target)) {
            eff = EffectSummary.callbackCapable(ctx);
            invalidatesBlocks = true;
        } else {
            ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(target)
                    .merge(veh != null ? EffectAnalyzer.entityRefScoreEffect(veh) : ScoreEffect.NONE);
            long rideWriteFields = EntityFieldId.PASSENGERS.bitMask()
                    | EntityFieldId.ALL_POS_MASK
                    | EntityFieldId.ALL_ROT_MASK
                    | EntityFieldId.ALL_MOTION_MASK
                    | EntityFieldId.ON_GROUND.bitMask();
            EntityEffect ee = EntityEffect.writeFields(-1L, rideWriteFields, true);
            eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
            invalidatesBlocks = false;
        }
        return annotatedCmd(raw, eff, invalidatesBlocks, line);
    }

    private List<IrOp> parseBossbar(
            List<String> t,
            String raw,
            int line,
            boolean isMacroLine,
            Map<String, MacroParamSchema.MacroParamType> paramTypes
    ) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2 || raw.contains("scores=")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String action = t.get(1);
        if (action.equals("get") || action.equals("set") || action.equals("add")
                || action.equals("remove") || action.equals("list")) {
            boolean reads = action.equals("get") || action.equals("list") || action.equals("set");
            boolean writes = action.equals("set") || action.equals("add") || action.equals("remove");
            boolean mayReadTextComponents = action.equals("add")
                    || (action.equals("set") && t.size() >= 4 && t.get(3).equals("name"));
            ScoreEffect se = mayReadTextComponents ? ScoreEffect.READ_ALL : ScoreEffect.NONE;
            StorageEffect ste = mayReadTextComponents ? StorageEffect.READ_ALL : StorageEffect.NONE;
            EntityEffect ee = mayReadTextComponents ? EntityEffect.READ_ALL : EntityEffect.NONE;
            EffectSummary eff = new EffectSummary(
                    StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK, 0,
                    se, ste, ee,
                    mayReadTextComponents, false, false, false, false, false, false,
                    reads, writes, false);
            if (action.equals("set") && t.size() >= 5 && t.get(3).equals("players")) {
                eff = eff.merge(EffectAnalyzer.selectorReadEffect(SelectorPlan.parse(t.get(4))));
            }
            return annotatedCmd(raw, eff, false, line);
        }
        return List.of(makeFallback(raw, line, isMacroLine));
    }

    private List<IrOp> parseTeam(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 2) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        String action = t.get(1);
        ScoreHolder holder = null;
        if (action.equals("join") && (t.size() == 3 || t.size() == 4)) {
            holder = t.size() == 4 ? ScoreHolder.parse(t.get(3)) : ScoreHolder.SELF;
        } else if (action.equals("leave") && t.size() == 3) {
            holder = ScoreHolder.parse(t.get(2));
        } else if (!action.equals("empty") && !action.equals("add") && !action.equals("remove")
                && !action.equals("list") && !action.equals("modify")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int ctx = (holder != null ? EffectAnalyzer.scoreHolderCtxRead(holder) : 0)
                | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
        EntityEffect ee = EntityEffect.writeFields(-1L, EntityFieldId.TEAM.bitMask(), true);
        if (holder != null) ee = ee.merge(EffectAnalyzer.scoreHolderEntityEffect(holder));
        EffectSummary eff = new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, ee, false, false, false, false);
        if (holder instanceof ScoreHolder.Selected sel) {
            eff = eff.merge(EffectAnalyzer.selectorReadEffect(sel.selector()));
        }
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseEnchant(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() < 3 || t.size() > 4) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        EntityRef ref = EntityRef.fromSelector(SelectorPlan.parse(t.get(1)));
        int level = t.size() == 4 ? Integer.parseInt(t.get(3)) : 1;
        if (level < 0) return List.of(makeFallback(raw, line, isMacroLine));
        int ctx = EffectAnalyzer.entityRefCtxRead(ref);
        ScoreEffect se = EffectAnalyzer.entityRefScoreEffect(ref);
        EntityEffect ee = EntityEffect.writeFields(
                EffectAnalyzer.entityRefTypeMask(ref), EntityFieldId.EQUIPMENT.bitMask(), EffectAnalyzer.isNonSelf(ref));
        EffectSummary eff = new EffectSummary(ctx, 0, se, StorageEffect.NONE, ee, false, false, false, false);
        return annotatedCmd(raw, eff, false, line);
    }

    private List<IrOp> parseTime(List<String> t, String raw, int line, boolean isMacroLine) {
        if ((isMacroLine && containsMacroVar(raw)) || t.size() != 3 || !t.get(1).equals("query")) {
            return List.of(makeFallback(raw, line, isMacroLine));
        }
        int kind = switch (t.get(2)) {
            case "daytime" -> 0;
            case "gametime" -> 1;
            case "day" -> 2;
            default -> -1;
        };
        if (kind < 0) return List.of(makeFallback(raw, line, isMacroLine));
        return List.of(new IrOp.Intrinsic(OpRegistry.WORLD_TIME_QUERY, List.of(Expr.Const.ofInt(kind)), -1, line));
    }
}
