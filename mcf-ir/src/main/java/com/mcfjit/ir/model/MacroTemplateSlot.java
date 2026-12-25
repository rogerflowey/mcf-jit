package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Immutable compile-time pre-split macro command template carrier.
 * Eliminates per-call {@code String.replace}, {@code List.indexOf}, {@code String.trim},
 * and redundant parsing on fallback macro lines.
 */
public final class MacroTemplateSlot {

    private final String rawTemplate;
    private final String trimmedTemplate;
    private final String[] literalParts;
    private final int[] paramSlotIndices;
    private final String[] unresolvedTokens;
    private final int baseLength;

    public MacroTemplateSlot(String rawTemplate, List<String> fnParamNames) {
        this.rawTemplate = Objects.requireNonNull(rawTemplate, "rawTemplate");
        String t = rawTemplate.trim();
        this.trimmedTemplate = t.startsWith("/") ? t.substring(1).trim() : t;

        List<String> lits = new ArrayList<>(4);
        List<Integer> slots = new ArrayList<>(4);
        List<String> tokens = new ArrayList<>(4);

        int len = trimmedTemplate.length();
        int segStart = 0;
        for (int i = 0; i < len - 2; i++) {
            if (trimmedTemplate.charAt(i) == '$' && trimmedTemplate.charAt(i + 1) == '(') {
                int close = trimmedTemplate.indexOf(')', i + 2);
                if (close > i + 2 && isValidMacroVarName(trimmedTemplate, i + 2, close)) {
                    lits.add(trimmedTemplate.substring(segStart, i));
                    String varName = trimmedTemplate.substring(i + 2, close);
                    int idx = fnParamNames != null ? fnParamNames.indexOf(varName) : -1;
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

    public String rawTemplate() {
        return rawTemplate;
    }

    public String trimmedTemplate() {
        return trimmedTemplate;
    }

    public int paramCount() {
        return paramSlotIndices.length;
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
