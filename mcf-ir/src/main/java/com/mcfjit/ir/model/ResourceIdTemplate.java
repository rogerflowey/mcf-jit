package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Pre-parsed macro template for a Minecraft {@code ResourceLocation} (or {@code #tag} reference),
 * such as {@code stellarity:frames/$(frame)}, {@code $(ns):data}, or {@code #mypack:$(tag)}.
 * <p>
 * Supports O(1) runtime assembly directly from {@code Object[] macroArgs} with a strict
 * {@code ResourceLocation} character guard so any whitespace, newline, control character, or
 * argument-injection payload fails closed immediately.
 */
public record ResourceIdTemplate(
        List<String> literals,
        List<String> varNames,
        boolean isTag,
        String rawTemplate
) {
    /** Validated resolved target for function/tag dispatch. */
    public record ResolvedTarget(String resourceId, boolean isTag) {}

    public ResourceIdTemplate {
        literals = List.copyOf(Objects.requireNonNull(literals, "literals"));
        varNames = List.copyOf(Objects.requireNonNull(varNames, "varNames"));
        Objects.requireNonNull(rawTemplate, "rawTemplate");
        if (varNames.isEmpty()) {
            throw new IllegalArgumentException("ResourceIdTemplate must contain at least one macro variable");
        }
        if (literals.size() != varNames.size() + 1) {
            throw new IllegalArgumentException("literals.size() must equal varNames.size() + 1");
        }
    }

    /** Ordered distinct variable names referenced in this template. */
    public List<String> uniqueVarNames() {
        Set<String> seen = new LinkedHashSet<>(varNames);
        return List.copyOf(seen);
    }

    /**
     * Parses a raw resource/tag template containing at least one {@code $(var)} placeholder.
     * Returns {@code null} if {@code raw} has no variables, invalid variable syntax, or whitespace/control chars.
     */
    public static ResourceIdTemplate tryParse(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        boolean tag = raw.charAt(0) == '#';
        String body = tag ? raw.substring(1) : raw;
        if (body.isEmpty()) return null;

        List<String> lits = new ArrayList<>(4);
        List<String> vars = new ArrayList<>(2);
        int len = body.length();
        int segStart = 0;
        int i = 0;
        while (i < len) {
            char c = body.charAt(i);
            if (c <= ' ') return null;
            if (c == '$' && i + 1 < len && body.charAt(i + 1) == '(') {
                int close = body.indexOf(')', i + 2);
                if (close < 0) return null;
                String vname = body.substring(i + 2, close);
                if (!isValidMacroVarName(vname)) return null;
                String lit = body.substring(segStart, i);
                if (!isValidStaticLiteralFragment(lit)) return null;
                lits.add(lit);
                vars.add(vname);
                segStart = close + 1;
                i = segStart;
            } else {
                i++;
            }
        }
        if (vars.isEmpty()) return null;
        String tail = body.substring(segStart);
        if (!isValidStaticLiteralFragment(tail)) return null;
        lits.add(tail);
        return new ResourceIdTemplate(lits, vars, tag, raw);
    }

    /** Pre-resolves each variable occurrence to its slot index in {@code callerParamNames} (or {@code -1}). */
    public int[] resolveParamSlots(List<String> callerParamNames) {
        int n = varNames.size();
        int[] slots = new int[n];
        for (int i = 0; i < n; i++) {
            slots[i] = callerParamNames != null ? callerParamNames.indexOf(varNames.get(i)) : -1;
        }
        return slots;
    }

    /**
     * Assembles and strictly validates a non-tag {@code ResourceLocation} string (e.g. storage ID).
     * Returns {@code null} if any variable is missing or if the result violates Minecraft's
     * {@code ResourceLocation} character grammar (fail-closed injection guard).
     */
    public String resolveStrictResourceId(
            Object[] macroArgs,
            List<String> paramNames,
            Function<Object, String> stringifier
    ) {
        if (isTag || macroArgs == null || paramNames == null) return null;
        String assembled = assembleRaw(macroArgs, null, paramNames, stringifier);
        if (assembled == null || !isValidResourceLocation(assembled)) {
            return null;
        }
        return assembled;
    }

    /**
     * Assembles and strictly validates a function or {@code #tag} target using pre-resolved
     * {@code paramSlots} (zero linear scan, zero {@code HashMap}).
     * Returns {@code null} if any variable is missing or ANY character violates Minecraft's
     * {@code ResourceLocation} grammar (spaces, newlines, extra arguments, control chars, etc.).
     */
    public ResolvedTarget resolveStrictTarget(
            Object[] macroArgs,
            int[] paramSlots,
            List<String> fallbackParamNames,
            Function<Object, String> stringifier
    ) {
        if (macroArgs == null) return null;
        String assembled = assembleRaw(macroArgs, paramSlots, fallbackParamNames, stringifier);
        if (assembled == null || assembled.isEmpty()) {
            return null;
        }
        boolean resolvedTag = isTag;
        String idPart = assembled;
        if (!isTag && literals.get(0).isEmpty() && assembled.charAt(0) == '#') {
            resolvedTag = true;
            idPart = assembled.substring(1);
        }
        if (!isValidResourceLocation(idPart)) {
            return null;
        }
        return new ResolvedTarget(idPart, resolvedTag);
    }

    private String assembleRaw(
            Object[] macroArgs,
            int[] paramSlots,
            List<String> fallbackParamNames,
            Function<Object, String> stringifier
    ) {
        int n = varNames.size();
        // Ultra-fast 1-variable whole-value case (zero StringBuilder when literals are empty!)
        if (n == 1 && literals.get(0).isEmpty() && literals.get(1).isEmpty()) {
            Object raw = lookupArg(0, macroArgs, paramSlots, fallbackParamNames);
            if (raw == null) return null;
            return stringifier.apply(raw);
        }
        StringBuilder sb = new StringBuilder(rawTemplate.length() + 16);
        for (int i = 0; i < n; i++) {
            sb.append(literals.get(i));
            Object raw = lookupArg(i, macroArgs, paramSlots, fallbackParamNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            if (s == null) return null;
            sb.append(s);
        }
        sb.append(literals.get(n));
        return sb.toString();
    }

    private Object lookupArg(int varIdx, Object[] macroArgs, int[] paramSlots, List<String> fallbackParamNames) {
        int slot;
        if (paramSlots != null && varIdx < paramSlots.length && paramSlots[varIdx] >= 0) {
            slot = paramSlots[varIdx];
        } else if (fallbackParamNames != null) {
            slot = fallbackParamNames.indexOf(varNames.get(varIdx));
        } else {
            return null;
        }
        return (slot >= 0 && slot < macroArgs.length) ? macroArgs[slot] : null;
    }

    /**
     * Exact Minecraft {@code ResourceLocation} validation:
     * optional {@code namespace:} where namespace chars are {@code [a-z0-9_.-]},
     * followed by non-empty path where path chars are {@code [a-z0-9_./-]}.
     */
    public static boolean isValidResourceLocation(String s) {
        if (s == null || s.isEmpty()) return false;
        int colon = s.indexOf(':');
        int pathStart;
        if (colon >= 0) {
            if (colon == 0 || colon == s.length() - 1) return false;
            for (int i = 0; i < colon; i++) {
                if (!isValidNamespaceChar(s.charAt(i))) return false;
            }
            pathStart = colon + 1;
        } else {
            pathStart = 0;
        }
        for (int i = pathStart; i < s.length(); i++) {
            if (!isValidPathChar(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isValidStaticLiteralFragment(String lit) {
        for (int i = 0; i < lit.length(); i++) {
            char c = lit.charAt(i);
            if (!(isValidPathChar(c) || c == ':')) return false;
        }
        return true;
    }

    private static boolean isValidNamespaceChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    }

    private static boolean isValidPathChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == '/';
    }

    static boolean isValidMacroVarName(String name) {
        if (name == null || name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) return false;
        }
        return true;
    }
}
