package com.mcfjit.frontend.template;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Exact Vanilla Minecraft {@code StringTemplate} parser and substitution engine (ADR-1).
 * <p>
 * Follows Minecraft's exact {@code net.minecraft.commands.functions.StringTemplate} grammar:
 * <ul>
 *   <li>A macro line in a {@code .mcfunction} begins with a single {@code $} prefix
 *       (stripped by {@link #parseMacroLine(String)}, so {@code $$(cmd)} becomes {@code $(cmd)}).</li>
 *   <li>Placeholders have the form {@code $(name)} where every character of {@code name}
 *       is in {@code [a-zA-Z0-9_]} and {@code name} is non-empty.</li>
 *   <li>Any {@code $} not immediately followed by {@code (} (including {@code $} at EOL,
 *       {@code $foo}, or the leading {@code $} in {@code $$(name)}) is preserved as literal {@code $};
 *       thus {@code $$(name)} inside a line produces literal {@code $} followed by variable {@code name}.</li>
 *   <li>Unterminated {@code $(} or invalid variable names fail fast with {@link IllegalArgumentException}.</li>
 * </ul>
 */
public final class StringTemplateParser {

    /**
     * Source span of a single {@code $(name)} placeholder in the parsed template body.
     *
     * @param start inclusive index of {@code '$'}
     * @param end   exclusive index immediately after {@code ')'}
     * @param name  validated variable name
     */
    public record VarSpan(int start, int end, String name) {
        public VarSpan {
            Objects.requireNonNull(name, "name");
        }
    }

    /**
     * Immutable parsed macro template.
     * <p>
     * Invariant: {@code segments.size() == variables.size() + 1} and
     * {@code varSpans.size() == variables.size()}.
     */
    public record ParsedTemplate(
            List<String> segments,
            List<String> variables,
            List<VarSpan> varSpans,
            String rawTemplate
    ) {
        public ParsedTemplate {
            segments = List.copyOf(Objects.requireNonNull(segments, "segments"));
            variables = List.copyOf(Objects.requireNonNull(variables, "variables"));
            varSpans = List.copyOf(Objects.requireNonNull(varSpans, "varSpans"));
            Objects.requireNonNull(rawTemplate, "rawTemplate");
            if (segments.size() != variables.size() + 1) {
                throw new IllegalArgumentException("segments.size() must equal variables.size() + 1");
            }
            if (varSpans.size() != variables.size()) {
                throw new IllegalArgumentException("varSpans.size() must equal variables.size()");
            }
        }

        public boolean hasVariables() {
            return !variables.isEmpty();
        }

        /** Ordered distinct variable names referenced in this template. */
        public List<String> uniqueVariables() {
            if (variables.isEmpty()) return List.of();
            Set<String> seen = new LinkedHashSet<>(variables);
            return List.copyOf(seen);
        }

        /** Returns {@code true} if any {@code $(var)} placeholder overlaps {@code [start, end)}. */
        public boolean hasVarInRange(int start, int end) {
            for (VarSpan sp : varSpans) {
                if (sp.end() > start && sp.start() < end) {
                    return true;
                }
                if (sp.start() >= end) {
                    break;
                }
            }
            return false;
        }

        /** Returns {@code true} if any {@code $(var)} placeholder starts at or after {@code pos}. */
        public boolean hasVarAtOrAfter(int pos) {
            for (int i = varSpans.size() - 1; i >= 0; i--) {
                if (varSpans.get(i).end() > pos) {
                    return true;
                }
            }
            return false;
        }

        /**
         * If the exact span {@code [start, end)} consists solely of a single {@code $(name)}
         * placeholder, returns {@code name}; otherwise returns {@code null}.
         */
        public String exactSingleVar(int start, int end) {
            for (VarSpan sp : varSpans) {
                if (sp.start() == start && sp.end() == end) {
                    return sp.name();
                }
                if (sp.start() > start) {
                    break;
                }
            }
            return null;
        }

        /** Returns all {@link VarSpan}s fully contained within {@code [start, end)}. */
        public List<VarSpan> varsInRange(int start, int end) {
            List<VarSpan> out = new ArrayList<>(2);
            for (VarSpan sp : varSpans) {
                if (sp.start() >= start && sp.end() <= end) {
                    out.add(sp);
                } else if (sp.start() >= end) {
                    break;
                }
            }
            return out;
        }

        /**
         * Extracts a sub-template covering {@code [start, end)} of {@link #rawTemplate()}
         * with zero re-scanning of the surrounding string.
         */
        public ParsedTemplate slice(int start, int end) {
            String sub = rawTemplate.substring(start, end);
            List<String> subSegs = new ArrayList<>(2);
            List<String> subVars = new ArrayList<>(2);
            List<VarSpan> subSpans = new ArrayList<>(2);
            int cur = start;
            for (VarSpan sp : varSpans) {
                if (sp.end() <= start) continue;
                if (sp.start() >= end) break;
                if (sp.start() < start || sp.end() > end) {
                    throw new IllegalArgumentException("Slice [" + start + "," + end + ") splits variable " + sp);
                }
                subSegs.add(rawTemplate.substring(cur, sp.start()));
                subVars.add(sp.name());
                subSpans.add(new VarSpan(sp.start() - start, sp.end() - start, sp.name()));
                cur = sp.end();
            }
            subSegs.add(rawTemplate.substring(cur, end));
            return new ParsedTemplate(subSegs, subVars, subSpans, sub);
        }

        /** Positional single-pass substitution matching Vanilla {@code StringTemplate.substitute(List)}. */
        public String substitute(List<String> values) {
            Objects.requireNonNull(values, "values");
            if (values.size() != variables.size()) {
                throw new IllegalArgumentException(
                        "Expected " + variables.size() + " variable values, got " + values.size());
            }
            if (variables.isEmpty()) {
                return rawTemplate;
            }
            StringBuilder sb = new StringBuilder(rawTemplate.length() + 16);
            for (int i = 0; i < variables.size(); i++) {
                sb.append(segments.get(i));
                String v = values.get(i);
                if (v == null) {
                    throw new IllegalArgumentException("Null macro value for variable: " + variables.get(i));
                }
                sb.append(v);
            }
            sb.append(segments.get(variables.size()));
            return sb.toString();
        }

        /** Named single-pass substitution; throws if any required variable is missing. */
        public String substitute(Map<String, String> values) {
            Objects.requireNonNull(values, "values");
            if (variables.isEmpty()) {
                return rawTemplate;
            }
            StringBuilder sb = new StringBuilder(rawTemplate.length() + 16);
            for (int i = 0; i < variables.size(); i++) {
                sb.append(segments.get(i));
                String name = variables.get(i);
                String v = values.get(name);
                if (v == null) {
                    throw new IllegalArgumentException("Missing macro argument: " + name);
                }
                sb.append(v);
            }
            sb.append(segments.get(variables.size()));
            return sb.toString();
        }

        /**
         * Partial substitution for {@link PolymorphicMacroCache}: substitutes ONLY variables present
         * in {@code partialValues}, preserving {@code $(other)} placeholders for all remaining variables.
         */
        public String substitutePartial(Map<String, String> partialValues) {
            Objects.requireNonNull(partialValues, "partialValues");
            if (variables.isEmpty()) {
                return rawTemplate;
            }
            StringBuilder sb = new StringBuilder(rawTemplate.length() + 16);
            for (int i = 0; i < variables.size(); i++) {
                sb.append(segments.get(i));
                String name = variables.get(i);
                String v = partialValues.get(name);
                if (v != null) {
                    sb.append(v);
                } else {
                    sb.append("$(").append(name).append(')');
                }
            }
            sb.append(segments.get(variables.size()));
            return sb.toString();
        }
    }

    private StringTemplateParser() {}

    /**
     * Validates a Vanilla macro variable name: non-empty and consisting strictly of {@code [a-zA-Z0-9_]}.
     */
    public static boolean isValidVariableName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isValidVarChar(c)) {
                return false;
            }
        }
        return true;
    }

    public static boolean isValidVarChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_';
    }

    /**
     * Parses a macro command body (with the leading {@code $} line marker already removed).
     * Allows 0 variables (returning a single-segment template with {@code hasVariables() == false}).
     *
     * @throws IllegalArgumentException on unterminated {@code $(} or invalid variable name
     */
    public static ParsedTemplate parse(String body) {
        Objects.requireNonNull(body, "body");
        List<String> segments = new ArrayList<>(4);
        List<String> variables = new ArrayList<>(4);
        List<VarSpan> spans = new ArrayList<>(4);

        int len = body.length();
        int segStart = 0;
        int j = body.indexOf('$');
        while (j != -1) {
            if (j == len - 1 || body.charAt(j + 1) != '(') {
                // Any '$' not immediately followed by '(' (including '$$(' -> literal '$' + '$(')
                // stays literal and scanning continues from j + 1, matching Vanilla StringTemplate.
                j = body.indexOf('$', j + 1);
                continue;
            }
            int close = body.indexOf(')', j + 2);
            if (close == -1) {
                throw new IllegalArgumentException("Unterminated macro variable at index " + j + " in: " + body);
            }
            String varName = body.substring(j + 2, close);
            if (!isValidVariableName(varName)) {
                throw new IllegalArgumentException("Invalid macro variable name '" + varName + "' in: " + body);
            }
            segments.add(body.substring(segStart, j));
            variables.add(varName);
            spans.add(new VarSpan(j, close + 1, varName));
            segStart = close + 1;
            j = body.indexOf('$', segStart);
        }
        segments.add(body.substring(segStart));
        return new ParsedTemplate(segments, variables, spans, body);
    }

    /**
     * Strict Vanilla {@code StringTemplate.fromString} semantics: rejects templates containing 0 variables.
     */
    public static ParsedTemplate parseStrictMacro(String body) {
        ParsedTemplate parsed = parse(body);
        if (!parsed.hasVariables()) {
            throw new IllegalArgumentException("No variables in macro: " + body);
        }
        return parsed;
    }

    /**
     * Parses a raw {@code .mcfunction} macro line starting with {@code $} (e.g. {@code $say $(x)}
     * or {@code $$(cmd)}). Strips exactly one leading {@code $} prefix before delegating to {@link #parseStrictMacro}.
     */
    public static ParsedTemplate parseMacroLine(String rawLine) {
        Objects.requireNonNull(rawLine, "rawLine");
        String trimmed = rawLine.trim();
        if (!trimmed.startsWith("$")) {
            throw new IllegalArgumentException("Macro line must start with '$': " + rawLine);
        }
        return parseStrictMacro(trimmed.substring(1));
    }

    /**
     * Joins Vanilla {@code .mcfunction} line continuations ending in {@code \}, preserving
     * starting 1-based line numbers.
     */
    public static List<LogicalLine> preprocessLines(List<String> rawLines) {
        Objects.requireNonNull(rawLines, "rawLines");
        List<LogicalLine> out = new ArrayList<>(rawLines.size());
        int i = 0;
        while (i < rawLines.size()) {
            int lineNum = i + 1;
            String trimmed = rawLines.get(i).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++;
                continue;
            }
            if (trimmed.endsWith("\\")) {
                StringBuilder sb = new StringBuilder(trimmed);
                while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\\') {
                    sb.deleteCharAt(sb.length() - 1);
                    i++;
                    if (i >= rawLines.size()) {
                        throw new IllegalArgumentException("Line continuation at end of file (line " + lineNum + ")");
                    }
                    sb.append(rawLines.get(i).trim());
                }
                out.add(new LogicalLine(lineNum, sb.toString()));
            } else {
                out.add(new LogicalLine(lineNum, trimmed));
            }
            i++;
        }
        return out;
    }

    public record LogicalLine(int lineNumber, String text) {}
}
