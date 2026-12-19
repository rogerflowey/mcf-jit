package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Compile-time pre-split macro command template carrier with an inline epoch-validated
 * runtime cache slot. Eliminates per-call {@code String.replace}, {@code List.indexOf},
 * {@code String.trim}, and redundant {@code ConcurrentHashMap} lookups on hot macro lines.
 */
public final class MacroTemplateSlot {

    public enum TemplateKind {
        FUNCTION_CALL,
        DATA_STORAGE,
        DATA_GET_ENTITY,
        SCOREBOARD_PLAYERS,
        GENERAL_COMMAND,
        DYNAMIC_HEAD
    }

    private final String rawTemplate;
    private final String trimmedTemplate;
    private final String[] literalParts;
    private final int[] paramSlotIndices;
    private final String[] unresolvedTokens;
    private final int baseLength;
    private final TemplateKind kind;
    private final boolean allParamsResolved;

    /**
     * Epoch-validated per-callsite runtime inline cache (excluded from equals/hashCode).
     *
     * @deprecated ADR-7: IR AST value objects must be pure/immutable; scheduled for removal in Wave 2
     *             in favor of server/generation-scoped template caches.
     */
    @Deprecated(forRemoval = true)
    public transient volatile Object runtimeCache;

    /**
     * @deprecated ADR-7: scheduled for removal in Wave 2 alongside {@link #runtimeCache}.
     */
    @Deprecated(forRemoval = true)
    public transient volatile long runtimeCacheEpoch;

    public MacroTemplateSlot(String rawTemplate, List<String> fnParamNames) {
        this.rawTemplate = Objects.requireNonNull(rawTemplate, "rawTemplate");
        String t = rawTemplate.trim();
        this.trimmedTemplate = t.startsWith("/") ? t.substring(1).trim() : t;

        List<String> lits = new ArrayList<>(4);
        List<Integer> slots = new ArrayList<>(4);
        List<String> tokens = new ArrayList<>(4);

        int len = trimmedTemplate.length();
        int segStart = 0;
        boolean allResolved = true;
        for (int i = 0; i < len - 2; i++) {
            if (trimmedTemplate.charAt(i) == '$' && trimmedTemplate.charAt(i + 1) == '(') {
                int close = trimmedTemplate.indexOf(')', i + 2);
                if (close > i + 2 && isValidMacroVarName(trimmedTemplate, i + 2, close)) {
                    lits.add(trimmedTemplate.substring(segStart, i));
                    String varName = trimmedTemplate.substring(i + 2, close);
                    int idx = fnParamNames != null ? fnParamNames.indexOf(varName) : -1;
                    if (idx < 0) allResolved = false;
                    slots.add(idx);
                    tokens.add(trimmedTemplate.substring(i, close + 1));
                    segStart = close + 1;
                    i = close;
                }
            }
        }
        lits.add(trimmedTemplate.substring(segStart));

        this.literalParts = lits.toArray(new String[0]);
        this.paramSlotIndices = new int[slots.size()];
        for (int i = 0; i < slots.size(); i++) {
            this.paramSlotIndices[i] = slots.get(i);
        }
        this.unresolvedTokens = tokens.toArray(new String[0]);
        int base = 0;
        for (String lp : this.literalParts) {
            base += lp.length();
        }
        this.baseLength = base;
        this.allParamsResolved = allResolved;
        this.kind = classifyKind(this.literalParts[0], this.trimmedTemplate);
    }

    private static boolean isValidMacroVarName(String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static TemplateKind classifyKind(String headLiteral, String fullTemplate) {
        if (headLiteral.startsWith("function ")) {
            return TemplateKind.FUNCTION_CALL;
        }
        if (headLiteral.startsWith("execute store ") && fullTemplate.contains(" run function ")) {
            return TemplateKind.FUNCTION_CALL;
        }
        if (headLiteral.startsWith("data modify storage ")
                || headLiteral.startsWith("data get storage ")
                || headLiteral.startsWith("data remove storage ")
                || headLiteral.startsWith("data merge storage ")) {
            return TemplateKind.DATA_STORAGE;
        }
        if (headLiteral.startsWith("data get entity ")) {
            return TemplateKind.DATA_GET_ENTITY;
        }
        if (headLiteral.startsWith("scoreboard players ")) {
            return TemplateKind.SCOREBOARD_PLAYERS;
        }
        // If head literal hasn't fixed the command prefix yet (e.g. "$(cmd)" or "data $(op) ..."), keep dynamic dispatch
        int sp = headLiteral.indexOf(' ');
        if (sp < 0) {
            return TemplateKind.DYNAMIC_HEAD;
        }
        String root = headLiteral.substring(0, sp);
        if (root.equals("data") || root.equals("execute") || root.equals("scoreboard")) {
            // Subcommand itself may be parameterized (e.g. "data $(action) ...", "execute store ... run $(fn)")
            if (root.equals("data") && !headLiteral.startsWith("data modify ")
                    && !headLiteral.startsWith("data get ")
                    && !headLiteral.startsWith("data remove ")
                    && !headLiteral.startsWith("data merge ")) {
                return TemplateKind.DYNAMIC_HEAD;
            }
            if (root.equals("data") && (headLiteral.equals("data modify ") || headLiteral.equals("data get ")
                    || headLiteral.equals("data remove ") || headLiteral.equals("data merge "))) {
                return TemplateKind.DYNAMIC_HEAD;
            }
            if (root.equals("execute") && headLiteral.startsWith("execute store ")) {
                return TemplateKind.DYNAMIC_HEAD;
            }
            if (root.equals("scoreboard") && headLiteral.equals("scoreboard ")) {
                return TemplateKind.DYNAMIC_HEAD;
            }
        }
        return TemplateKind.GENERAL_COMMAND;
    }

    public String rawTemplate() {
        return rawTemplate;
    }

    public String trimmedTemplate() {
        return trimmedTemplate;
    }

    public TemplateKind kind() {
        return kind;
    }

    public int paramCount() {
        return paramSlotIndices.length;
    }

    public int paramSlot(int i) {
        return paramSlotIndices[i];
    }

    public boolean allParamsResolved() {
        return allParamsResolved;
    }

    /**
     * Expands this template in a single pass with a pre-sized {@link StringBuilder},
     * matching Vanilla {@code MacroFunction.StringTemplate} single-pass substitution semantics.
     */
    public String expand(Object[] macroArgs, Function<Object, String> stringifier) {
        int n = paramSlotIndices.length;
        if (n == 0) {
            return trimmedTemplate;
        }
        StringBuilder sb = new StringBuilder(baseLength + n * 16);
        sb.append(literalParts[0]);
        for (int i = 0; i < n; i++) {
            int idx = paramSlotIndices[i];
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                sb.append(stringifier.apply(macroArgs[idx]));
            } else {
                sb.append(unresolvedTokens[i]);
            }
            sb.append(literalParts[i + 1]);
        }
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof MacroTemplateSlot that)) return false;
        return rawTemplate.equals(that.rawTemplate)
                && java.util.Arrays.equals(paramSlotIndices, that.paramSlotIndices);
    }

    @Override
    public int hashCode() {
        return 31 * rawTemplate.hashCode() + java.util.Arrays.hashCode(paramSlotIndices);
    }

    @Override
    public String toString() {
        return rawTemplate;
    }
}
