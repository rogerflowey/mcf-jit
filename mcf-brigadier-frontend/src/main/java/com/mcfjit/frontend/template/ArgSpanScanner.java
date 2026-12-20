package com.mcfjit.frontend.template;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;

import java.util.Objects;

/**
 * Implements the ~15 argument span scanning rules that collapse 100+ Minecraft commands into
 * clean balanced-delimiter / coordinate / scalar / greedy scanners for {@link TemplateCommandParser} (ADR-1).
 */
final class ArgSpanScanner {

    /**
     * Scanned dynamic argument span paired with its runtime {@link ArgBinder}.
     */
    record DynamicScanResult<S>(int endPos, ArgBinder<S> binder) {}

    private ArgSpanScanner() {}

    /**
     * Classifies an {@link ArgumentType}, handling all standard Brigadier types directly before
     * consulting {@link McArgUnpacker#classifyArgumentType(ArgumentType)}.
     */
    static ArgSpanKind classify(ArgumentType<?> type, McArgUnpacker unpacker) {
        if (type instanceof IntegerArgumentType
                || type instanceof LongArgumentType
                || type instanceof DoubleArgumentType
                || type instanceof FloatArgumentType
                || type instanceof BoolArgumentType) {
            return ArgSpanKind.SCALAR_SINGLE_WORD;
        }
        if (type instanceof StringArgumentType sat) {
            return switch (sat.getType()) {
                case SINGLE_WORD, QUOTABLE_PHRASE -> ArgSpanKind.SCALAR_SINGLE_WORD;
                case GREEDY_PHRASE -> ArgSpanKind.GREEDY_TAIL;
            };
        }
        ArgSpanKind kind = unpacker != null ? unpacker.classifyArgumentType(type) : ArgSpanKind.UNKNOWN;
        return kind != null ? kind : ArgSpanKind.UNKNOWN;
    }

    /**
     * Attempts to scan a dynamic argument (one overlapping at least one {@code $(var)}) starting at {@code pos}.
     *
     * @return scanned span &amp; binder, or {@code null} if the argument cannot be matched (fail-closed)
     */
    static <S> DynamicScanResult<S> scanDynamic(
            String argName,
            ArgumentType<?> argType,
            ArgSpanKind kind,
            StringTemplateParser.ParsedTemplate template,
            int pos,
            McArgUnpacker unpacker
    ) {
        String raw = template.rawTemplate();
        int len = raw.length();
        if (pos >= len) {
            return null;
        }
        if (kind == ArgSpanKind.UNKNOWN) {
            // Strict fail-closed: unknown/modded ArgumentType containing $(...) is never guessed!
            return null;
        }

        // ---- 1. Built-in Brigadier Scalar & String ArgumentTypes (including unwrapped MC 26.4+ wrappers) ----
        ArgumentType<?> effectiveType = unpacker != null ? unpacker.unwrapBrigadierArgumentType(argType) : argType;
        if (effectiveType == null) {
            effectiveType = argType;
        }
        if (effectiveType instanceof IntegerArgumentType iat) {
            int end = scanSingleWord(raw, pos);
            if (end <= pos || !template.hasVarInRange(pos, end)) return null;
            String exactVar = template.exactSingleVar(pos, end);
            ArgBinder<S> binder = exactVar != null
                    ? new ArgBinder.IntBinder<>(argName, pos, end, exactVar, iat.getMinimum(), iat.getMaximum())
                    : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
            return new DynamicScanResult<>(end, binder);
        }
        if (effectiveType instanceof LongArgumentType lat) {
            int end = scanSingleWord(raw, pos);
            if (end <= pos || !template.hasVarInRange(pos, end)) return null;
            String exactVar = template.exactSingleVar(pos, end);
            ArgBinder<S> binder = exactVar != null
                    ? new ArgBinder.LongBinder<>(argName, pos, end, exactVar, lat.getMinimum(), lat.getMaximum())
                    : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
            return new DynamicScanResult<>(end, binder);
        }
        if (effectiveType instanceof DoubleArgumentType dat) {
            int end = scanSingleWord(raw, pos);
            if (end <= pos || !template.hasVarInRange(pos, end)) return null;
            String exactVar = template.exactSingleVar(pos, end);
            ArgBinder<S> binder = exactVar != null
                    ? new ArgBinder.DoubleBinder<>(argName, pos, end, exactVar, dat.getMinimum(), dat.getMaximum())
                    : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
            return new DynamicScanResult<>(end, binder);
        }
        if (effectiveType instanceof FloatArgumentType fat) {
            int end = scanSingleWord(raw, pos);
            if (end <= pos || !template.hasVarInRange(pos, end)) return null;
            String exactVar = template.exactSingleVar(pos, end);
            ArgBinder<S> binder = exactVar != null
                    ? new ArgBinder.FloatBinder<>(argName, pos, end, exactVar, fat.getMinimum(), fat.getMaximum())
                    : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
            return new DynamicScanResult<>(end, binder);
        }
        if (effectiveType instanceof BoolArgumentType) {
            int end = scanSingleWord(raw, pos);
            if (end <= pos || !template.hasVarInRange(pos, end)) return null;
            String exactVar = template.exactSingleVar(pos, end);
            ArgBinder<S> binder = exactVar != null
                    ? new ArgBinder.BoolBinder<>(argName, pos, end, exactVar)
                    : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
            return new DynamicScanResult<>(end, binder);
        }
        if (effectiveType instanceof StringArgumentType sat) {
            return switch (sat.getType()) {
                case SINGLE_WORD -> {
                    int end = scanSingleWord(raw, pos);
                    if (end <= pos || !template.hasVarInRange(pos, end)) yield null;
                    String exactVar = template.exactSingleVar(pos, end);
                    ArgBinder<S> binder = exactVar != null
                            ? new ArgBinder.WordBinder<>(argName, pos, end, exactVar)
                            : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), true);
                    yield new DynamicScanResult<>(end, binder);
                }
                case QUOTABLE_PHRASE -> {
                    char first = raw.charAt(pos);
                    int end = (first == '"' || first == '\'')
                            ? scanQuotedToken(raw, pos)
                            : scanSingleWord(raw, pos);
                    if (end <= pos || !template.hasVarInRange(pos, end)) yield null;
                    String exactVar = template.exactSingleVar(pos, end);
                    ArgBinder<S> binder = exactVar != null
                            ? new ArgBinder.QuotableStringBinder<>(argName, pos, end, exactVar)
                            : new ArgBinder.SubTemplateArgBinder<>(argName, pos, end, argType, template.slice(pos, end), false);
                    yield new DynamicScanResult<>(end, binder);
                }
                case GREEDY_PHRASE -> {
                    int end = len;
                    if (!template.hasVarInRange(pos, end)) yield null;
                    yield new DynamicScanResult<>(end, new ArgBinder.GreedyStringBinder<>(argName, pos, end, template.slice(pos, end)));
                }
            };
        }

        // ---- 2. Minecraft Domain Span Rules (by ArgSpanKind) ----
        return switch (kind) {
            case SCALAR_SINGLE_WORD -> {
                int end = scanBalancedToken(raw, pos);
                if (end <= pos || !template.hasVarInRange(pos, end)) yield null;
                yield new DynamicScanResult<>(end, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end, argType, template.slice(pos, end), true));
            }
            case VEC3_OR_BLOCKPOS -> scanVec3(argName, argType, template, pos, unpacker);
            case VEC2_OR_ROT -> scanVec2OrRot(argName, argType, template, pos, unpacker);
            case ENTITY_SELECTOR -> {
                int end = scanBalancedToken(raw, pos);
                if (end <= pos || !template.hasVarInRange(pos, end)) yield null;
                yield new DynamicScanResult<>(end, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end, argType, template.slice(pos, end), false));
            }
            case COMPOUND_OR_NBT -> scanCompoundOrNbt(argName, argType, template, pos, unpacker);
            case NBT_PATH, BLOCK_OR_ITEM -> {
                int end = scanBalancedToken(raw, pos);
                if (end <= pos || !template.hasVarInRange(pos, end)) yield null;
                yield new DynamicScanResult<>(end, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end, argType, template.slice(pos, end), false));
            }
            case GREEDY_TAIL -> {
                int end = len;
                if (!template.hasVarInRange(pos, end)) yield null;
                yield new DynamicScanResult<>(end, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end, argType, template.slice(pos, end), false));
            }
            case UNKNOWN -> null;
        };
    }

    private static <S> DynamicScanResult<S> scanVec3(
            String argName,
            ArgumentType<?> argType,
            StringTemplateParser.ParsedTemplate template,
            int pos,
            McArgUnpacker unpacker
    ) {
        String raw = template.rawTemplate();
        int len = raw.length();
        boolean centerCorrect = unpacker != null && unpacker.requiresCenterCorrect(argType);
        boolean intCoords = unpacker != null && unpacker.isIntCoordsArgumentType(argType);

        // Try 3 whitespace-separated coordinate tokens first (e.g. `$(x) $(y) $(z)`, `~$(dx) ~ ~$(dz)`, `^ ^ ^$(d)`).
        int end0 = scanSingleWord(raw, pos);
        if (end0 > pos && end0 < len && raw.charAt(end0) == ' ') {
            int start1 = end0 + 1;
            int end1 = scanSingleWord(raw, start1);
            if (end1 > start1 && end1 < len && raw.charAt(end1) == ' ') {
                int start2 = end1 + 1;
                int end2 = scanSingleWord(raw, start2);
                if (end2 > start2 && (end2 == len || raw.charAt(end2) == ' ')) {
                    if (template.hasVarInRange(pos, end2)) {
                        ParsedCoordToken c0 = parseCoordToken(template, pos, end0, true, centerCorrect && !intCoords, intCoords);
                        ParsedCoordToken c1 = parseCoordToken(template, start1, end1, true, false, intCoords);
                        ParsedCoordToken c2 = parseCoordToken(template, start2, end2, true, centerCorrect && !intCoords, intCoords);
                        if (c0 != null && c1 != null && c2 != null) {
                            boolean anyLocal = c0.local || c1.local || c2.local;
                            boolean allLocal = c0.local && c1.local && c2.local;
                            // Vanilla forbids mixing local ('^') and non-local coordinates.
                            if (!anyLocal || allLocal) {
                                StringTemplateParser.ParsedTemplate slice = template.slice(pos, end2);
                                if (c0.axis != null && c1.axis != null && c2.axis != null) {
                                    return new DynamicScanResult<>(end2, new ArgBinder.Vec3CoordsBinder<>(
                                            argName, pos, end2, slice.rawTemplate(),
                                            c0.axis, c1.axis, c2.axis, allLocal, centerCorrect, intCoords, argType, slice));
                                }
                                return new DynamicScanResult<>(end2, new ArgBinder.SubTemplateArgBinder<>(
                                        argName, pos, end2, argType, slice, true));
                            }
                        }
                    }
                }
            }
        }

        // Fallback: single pure macro variable `$(pos)` that expands to all 3 coordinates at runtime.
        if (end0 > pos && (end0 == len || raw.charAt(end0) == ' ')) {
            String singleVar = template.exactSingleVar(pos, end0);
            if (singleVar != null) {
                return new DynamicScanResult<>(end0, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end0, argType, template.slice(pos, end0), false));
            }
        }
        return null;
    }

    private static <S> DynamicScanResult<S> scanVec2OrRot(
            String argName,
            ArgumentType<?> argType,
            StringTemplateParser.ParsedTemplate template,
            int pos,
            McArgUnpacker unpacker
    ) {
        String raw = template.rawTemplate();
        int len = raw.length();
        boolean isRot = unpacker != null && unpacker.isRotationArgumentType(argType);
        boolean centerCorrect = !isRot && unpacker != null && unpacker.requiresCenterCorrect(argType);
        boolean intCoords = !isRot && unpacker != null && unpacker.isIntCoordsArgumentType(argType);

        // Try 2 whitespace-separated coordinate/rotation tokens first (e.g. `$(yaw) $(pitch)`, `~$(dy) ~`).
        int end0 = scanSingleWord(raw, pos);
        if (end0 > pos && end0 < len && raw.charAt(end0) == ' ') {
            int start1 = end0 + 1;
            int end1 = scanSingleWord(raw, start1);
            if (end1 > start1 && (end1 == len || raw.charAt(end1) == ' ')) {
                if (template.hasVarInRange(pos, end1)) {
                    ParsedCoordToken c0 = parseCoordToken(template, pos, end0, false, centerCorrect && !intCoords, intCoords);
                    ParsedCoordToken c1 = parseCoordToken(template, start1, end1, false, centerCorrect && !intCoords, intCoords);
                    if (c0 != null && c1 != null) {
                        StringTemplateParser.ParsedTemplate slice = template.slice(pos, end1);
                        if (c0.axis != null && c1.axis != null) {
                            return new DynamicScanResult<>(end1, new ArgBinder.Vec2OrRotBinder<>(
                                    argName, pos, end1, slice.rawTemplate(),
                                    c0.axis, c1.axis, isRot, centerCorrect, intCoords, argType, slice));
                        }
                        return new DynamicScanResult<>(end1, new ArgBinder.SubTemplateArgBinder<>(
                                argName, pos, end1, argType, slice, true));
                    }
                }
            }
        }

        // Fallback: single pure macro variable `$(rot)` / `$(vec2)`.
        if (end0 > pos && (end0 == len || raw.charAt(end0) == ' ')) {
            String singleVar = template.exactSingleVar(pos, end0);
            if (singleVar != null) {
                return new DynamicScanResult<>(end0, new ArgBinder.SubTemplateArgBinder<>(
                        argName, pos, end0, argType, template.slice(pos, end0), false));
            }
        }
        return null;
    }

    private static <S> DynamicScanResult<S> scanCompoundOrNbt(
            String argName,
            ArgumentType<?> argType,
            StringTemplateParser.ParsedTemplate template,
            int pos,
            McArgUnpacker unpacker
    ) {
        String raw = template.rawTemplate();
        int end = scanBalancedToken(raw, pos);
        if (end <= pos || !template.hasVarInRange(pos, end)) {
            return null;
        }
        String exactVar = template.exactSingleVar(pos, end);
        StringTemplateParser.ParsedTemplate slice = template.slice(pos, end);
        if (exactVar != null) {
            boolean compoundOnly = unpacker != null && unpacker.isCompoundTagOnlyType(argType);
            return new DynamicScanResult<>(end, new ArgBinder.CompoundTagBinder<>(
                    argName, pos, end, exactVar, compoundOnly, argType, slice));
        }
        return new DynamicScanResult<>(end, new ArgBinder.SubTemplateArgBinder<>(
                argName, pos, end, argType, slice, false));
    }

    private record ParsedCoordToken(ArgBinder.AxisSpec axis, boolean local) {}

    private static ParsedCoordToken parseCoordToken(
            StringTemplateParser.ParsedTemplate template,
            int start,
            int end,
            boolean allowLocal,
            boolean centerAxis,
            boolean intCoords
    ) {
        String raw = template.rawTemplate();
        if (start >= end) return null;
        boolean rel = false;
        boolean loc = false;
        int bodyStart = start;
        char c0 = raw.charAt(start);
        if (c0 == '~') {
            rel = true;
            bodyStart = start + 1;
        } else if (c0 == '^') {
            if (!allowLocal) return null;
            loc = true;
            bodyStart = start + 1;
        }
        if (bodyStart == end) {
            // Bare "~" or "^"
            return new ParsedCoordToken(ArgBinder.AxisSpec.staticAxis(0.0, rel, loc), loc);
        }
        if (!template.hasVarInRange(bodyStart, end)) {
            String numStr = raw.substring(bodyStart, end);
            if (intCoords && !loc) {
                if (!ArgBinder.isCleanSignedInteger(numStr)) return null;
                try {
                    long lv = Long.parseLong(numStr);
                    if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return null;
                    return new ParsedCoordToken(ArgBinder.AxisSpec.staticAxis((double) lv, rel, loc), loc);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            if (!ArgBinder.isCleanBrigadierNumber(numStr)) return null;
            try {
                double d = Double.parseDouble(numStr);
                if (!Double.isFinite(d)) return null;
                if (centerAxis && !rel && !loc && numStr.indexOf('.') < 0) {
                    d += 0.5;
                }
                return new ParsedCoordToken(ArgBinder.AxisSpec.staticAxis(d, rel, loc), loc);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        String exactVar = template.exactSingleVar(bodyStart, end);
        if (exactVar != null) {
            return new ParsedCoordToken(ArgBinder.AxisSpec.dynamicAxis(rel, loc, exactVar), loc);
        }
        // Partial dynamic coordinate token (e.g. `~1$(frac)`): valid coord token, handled by SubTemplateArgBinder.
        return new ParsedCoordToken(null, loc);
    }

    /** Scans up to the next space `' '` or EOL, validating no unbalanced whitespace. */
    static int scanSingleWord(String raw, int pos) {
        int len = raw.length();
        int i = pos;
        while (i < len && raw.charAt(i) != ' ') {
            i++;
        }
        return i;
    }

    /** Scans a balanced single- or double-quoted string starting at {@code pos}, respecting {@code \}. */
    static int scanQuotedToken(String raw, int pos) {
        int len = raw.length();
        if (pos >= len) return -1;
        char quote = raw.charAt(pos);
        if (quote != '"' && quote != '\'') return -1;
        int i = pos + 1;
        while (i < len) {
            char c = raw.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) {
                int end = i + 1;
                if (end < len && raw.charAt(end) != ' ') {
                    return -1;
                }
                return end;
            }
            i++;
        }
        return -1; // Unterminated quote
    }

    /**
     * Scans a balanced token respecting nested {@code [...]}, {@code {...}}, single/double quotes,
     * and {@code $(var)} placeholders until a top-level space `' '` or EOL.
     *
     * @return end index, or {@code -1} on unbalanced delimiters / unterminated quotes
     */
    static int scanBalancedToken(String raw, int pos) {
        int len = raw.length();
        int i = pos;
        int braceDepth = 0;
        int bracketDepth = 0;
        boolean inQuote = false;
        char quoteChar = 0;

        while (i < len) {
            char c = raw.charAt(i);
            if (inQuote) {
                if (c == '\\') {
                    if (i + 1 >= len) return -1;
                    i += 2;
                    continue;
                }
                if (c == quoteChar) {
                    inQuote = false;
                }
                i++;
                continue;
            }
            if (c == ' ' && braceDepth == 0 && bracketDepth == 0) {
                break;
            }
            if (c == '$' && i + 1 < len && raw.charAt(i + 1) == '(') {
                int close = raw.indexOf(')', i + 2);
                if (close < 0) return -1;
                i = close + 1;
                continue;
            }
            if (c == '"' || c == '\'') {
                inQuote = true;
                quoteChar = c;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                if (braceDepth == 0) return -1;
                braceDepth--;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']') {
                if (bracketDepth == 0) return -1;
                bracketDepth--;
            }
            i++;
        }
        if (inQuote || braceDepth != 0 || bracketDepth != 0) {
            return -1;
        }
        return i;
    }
}
