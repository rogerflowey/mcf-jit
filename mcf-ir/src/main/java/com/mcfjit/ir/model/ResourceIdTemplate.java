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
 * Pre-validates all static literal segments ONCE at construction time so runtime resolution
 * validates ONLY the dynamic argument characters (never re-scanning long static prefixes) while
 * enforcing 100% exact Minecraft {@code ResourceLocation} character grammar (fail-closed guard
 * against whitespace, newlines, control characters, or argument injection).
 */
public final class ResourceIdTemplate {

    /** Validated resolved target for function/tag dispatch. */
    public record ResolvedTarget(String resourceId, boolean isTag) {}

    private final List<String> literals;
    private final List<String> varNames;
    private final String[] litArr;
    private final String[] varArr;
    private final boolean isTag;
    private final String rawTemplate;

    // Pre-validated static segment metadata (computed once in constructor)
    private final boolean staticValid;
    private final int staticColonCount;
    private final int colonLitIdx;
    private final boolean hasStaticNsChars;
    private final boolean hasStaticPathChars;
    private final boolean[] litValidAsNs;
    private final int staticTotalLen;
    private final boolean singlePathSuffixFastPath;
    private final boolean singleWholeVarFastPath;

    public ResourceIdTemplate(
            List<String> literals,
            List<String> varNames,
            boolean isTag,
            String rawTemplate
    ) {
        this.literals = List.copyOf(Objects.requireNonNull(literals, "literals"));
        this.varNames = List.copyOf(Objects.requireNonNull(varNames, "varNames"));
        this.isTag = isTag;
        this.rawTemplate = Objects.requireNonNull(rawTemplate, "rawTemplate");
        if (this.varNames.isEmpty()) {
            throw new IllegalArgumentException("ResourceIdTemplate must contain at least one macro variable");
        }
        if (this.literals.size() != this.varNames.size() + 1) {
            throw new IllegalArgumentException("literals.size() must equal varNames.size() + 1");
        }

        int n = this.varNames.size();
        this.litArr = this.literals.toArray(new String[0]);
        this.varArr = this.varNames.toArray(new String[0]);

        int totalLen = 0;
        int colons = 0;
        int firstColonLit = -1;
        int firstColonPos = -1;
        for (int j = 0; j <= n; j++) {
            String lit = this.litArr[j];
            totalLen += lit.length();
            for (int cIdx = 0; cIdx < lit.length(); cIdx++) {
                if (lit.charAt(cIdx) == ':') {
                    colons++;
                    if (firstColonLit < 0) {
                        firstColonLit = j;
                        firstColonPos = cIdx;
                    }
                }
            }
        }
        this.staticTotalLen = totalLen;
        this.staticColonCount = colons;
        this.colonLitIdx = firstColonLit;

        boolean valid = true;
        boolean nsChars = false;
        boolean pathChars = false;
        boolean[] validAsNs = null;

        if (colons > 1) {
            valid = false;
        } else if (colons == 1) {
            int staticNsLen = 0;
            int staticPathLen = 0;
            for (int j = 0; j < firstColonLit; j++) {
                String lit = this.litArr[j];
                staticNsLen += lit.length();
                if (!isAllValidNamespaceChars(lit)) {
                    valid = false;
                    break;
                }
            }
            if (valid) {
                String colonLit = this.litArr[firstColonLit];
                staticNsLen += firstColonPos;
                staticPathLen += (colonLit.length() - 1 - firstColonPos);
                for (int k = 0; k < firstColonPos; k++) {
                    if (!isValidNamespaceChar(colonLit.charAt(k))) {
                        valid = false;
                        break;
                    }
                }
                if (valid) {
                    for (int k = firstColonPos + 1; k < colonLit.length(); k++) {
                        if (!isValidPathChar(colonLit.charAt(k))) {
                            valid = false;
                            break;
                        }
                    }
                }
            }
            if (valid) {
                for (int j = firstColonLit + 1; j <= n; j++) {
                    String lit = this.litArr[j];
                    staticPathLen += lit.length();
                    if (!isAllValidPathChars(lit)) {
                        valid = false;
                        break;
                    }
                }
            }
            if (valid) {
                if (staticNsLen == 0 && firstColonLit == 0) {
                    valid = false;
                }
                if (staticPathLen == 0 && firstColonLit == n) {
                    valid = false;
                }
            }
            nsChars = staticNsLen > 0;
            pathChars = staticPathLen > 0;
        } else {
            validAsNs = new boolean[n + 1];
            for (int j = 0; j <= n; j++) {
                String lit = this.litArr[j];
                boolean litNsOk = true;
                for (int k = 0; k < lit.length(); k++) {
                    char c = lit.charAt(k);
                    if (!isValidPathChar(c)) {
                        valid = false;
                        litNsOk = false;
                        break;
                    }
                    if (c == '/') {
                        litNsOk = false;
                    }
                }
                validAsNs[j] = litNsOk;
                if (!valid) {
                    break;
                }
            }
        }

        this.staticValid = valid;
        this.hasStaticNsChars = nsChars;
        this.hasStaticPathChars = pathChars;
        this.litValidAsNs = validAsNs;
        this.singlePathSuffixFastPath = valid && colons == 1 && firstColonLit == 0 && n == 1 && this.litArr[1].isEmpty();
        this.singleWholeVarFastPath = valid && n == 1 && this.litArr[0].isEmpty() && this.litArr[1].isEmpty();
    }

    public List<String> literals() { return literals; }
    public List<String> varNames() { return varNames; }
    public boolean isTag() { return isTag; }
    public String rawTemplate() { return rawTemplate; }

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
        int n = varArr.length;
        int[] slots = new int[n];
        for (int i = 0; i < n; i++) {
            slots[i] = callerParamNames != null ? callerParamNames.indexOf(varArr[i]) : -1;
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
        if (isTag || !staticValid || macroArgs == null || paramNames == null) return null;
        if (singlePathSuffixFastPath) {
            Object raw = lookupArg(0, macroArgs, null, paramNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            if (s == null || (!hasStaticPathChars && s.isEmpty()) || !isAllValidPathChars(s)) {
                return null;
            }
            return s.isEmpty() ? litArr[0] : litArr[0].concat(s);
        }
        if (singleWholeVarFastPath) {
            Object raw = lookupArg(0, macroArgs, null, paramNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            return (s != null && isValidResourceLocation(s)) ? s : null;
        }
        ResolvedTarget rt = resolveStrictGeneral(macroArgs, null, paramNames, stringifier, false);
        return rt != null ? rt.resourceId() : null;
    }

    /**
     * Assembles and strictly validates a function or {@code #tag} target using pre-resolved
     * {@code paramSlots} (zero linear scan of static prefixes, zero {@code HashMap}).
     * Returns {@code null} if any variable is missing or ANY character violates Minecraft's
     * {@code ResourceLocation} grammar (spaces, newlines, extra arguments, control chars, etc.).
     */
    public ResolvedTarget resolveStrictTarget(
            Object[] macroArgs,
            int[] paramSlots,
            List<String> fallbackParamNames,
            Function<Object, String> stringifier
    ) {
        if (!staticValid || macroArgs == null) return null;
        if (singlePathSuffixFastPath) {
            Object raw = lookupArg(0, macroArgs, paramSlots, fallbackParamNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            if (s == null || (!hasStaticPathChars && s.isEmpty()) || !isAllValidPathChars(s)) {
                return null;
            }
            String assembled = s.isEmpty() ? litArr[0] : litArr[0].concat(s);
            return new ResolvedTarget(assembled, isTag);
        }
        if (singleWholeVarFastPath) {
            Object raw = lookupArg(0, macroArgs, paramSlots, fallbackParamNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            if (s == null || s.isEmpty()) return null;
            boolean resolvedTag = isTag;
            String idPart = s;
            if (!isTag && s.charAt(0) == '#') {
                resolvedTag = true;
                idPart = s.substring(1);
            }
            if (!isValidResourceLocation(idPart)) return null;
            return new ResolvedTarget(idPart, resolvedTag);
        }
        return resolveStrictGeneral(macroArgs, paramSlots, fallbackParamNames, stringifier, true);
    }

    private ResolvedTarget resolveStrictGeneral(
            Object[] macroArgs,
            int[] paramSlots,
            List<String> fallbackParamNames,
            Function<Object, String> stringifier,
            boolean allowLeadingTagHash
    ) {
        int n = varArr.length;
        String[] dynArgs = new String[n];
        int dynTotalLen = 0;
        for (int i = 0; i < n; i++) {
            Object raw = lookupArg(i, macroArgs, paramSlots, fallbackParamNames);
            if (raw == null) return null;
            String s = stringifier.apply(raw);
            if (s == null) return null;
            dynArgs[i] = s;
            dynTotalLen += s.length();
        }

        boolean resolvedTag = isTag;
        int strippedArgIdx = -1;
        boolean canStripDynamicHash = allowLeadingTagHash && !isTag && litArr[0].isEmpty();

        if (staticColonCount == 1) {
            boolean hasNs = hasStaticNsChars;
            boolean hasPath = hasStaticPathChars;
            boolean prefixEmpty = litArr[0].isEmpty();
            for (int i = 0; i < n; i++) {
                String s = dynArgs[i];
                int startIdx = 0;
                if (canStripDynamicHash && !resolvedTag && prefixEmpty && !s.isEmpty()) {
                    if (s.charAt(0) == '#') {
                        resolvedTag = true;
                        strippedArgIdx = i;
                        startIdx = 1;
                    }
                    prefixEmpty = false;
                } else if (!s.isEmpty()) {
                    prefixEmpty = false;
                }

                if (i < colonLitIdx) {
                    int effectiveLen = s.length() - startIdx;
                    if (effectiveLen > 0) {
                        hasNs = true;
                        for (int k = startIdx; k < s.length(); k++) {
                            if (!isValidNamespaceChar(s.charAt(k))) return null;
                        }
                    }
                } else {
                    int effectiveLen = s.length() - startIdx;
                    if (effectiveLen > 0) {
                        hasPath = true;
                        for (int k = startIdx; k < s.length(); k++) {
                            if (!isValidPathChar(s.charAt(k))) return null;
                        }
                    }
                }
                if (!litArr[i + 1].isEmpty()) {
                    prefixEmpty = false;
                }
            }
            if (!hasNs || !hasPath) return null;
        } else {
            // staticColonCount == 0: validate ONLY dynamic chars using precomputed litValidAsNs metadata.
            boolean seenColon = false;
            boolean prefixValidAsNs = litValidAsNs[0];
            int prefixLen = litArr[0].length();
            int pathLen = 0;

            for (int i = 0; i < n; i++) {
                String s = dynArgs[i];
                int startIdx = 0;
                if (canStripDynamicHash && !resolvedTag && prefixLen == 0 && !s.isEmpty()) {
                    if (s.charAt(0) == '#') {
                        resolvedTag = true;
                        strippedArgIdx = i;
                        startIdx = 1;
                    }
                }
                for (int k = startIdx; k < s.length(); k++) {
                    char c = s.charAt(k);
                    if (!seenColon) {
                        if (c == ':') {
                            if (!prefixValidAsNs || prefixLen == 0) return null;
                            seenColon = true;
                            pathLen = 0;
                        } else if (isValidNamespaceChar(c)) {
                            prefixLen++;
                        } else if (c == '/') {
                            prefixValidAsNs = false;
                            prefixLen++;
                        } else {
                            return null;
                        }
                    } else {
                        if (!isValidPathChar(c)) return null;
                        pathLen++;
                    }
                }
                String nextLit = litArr[i + 1];
                if (!seenColon) {
                    prefixLen += nextLit.length();
                    if (!litValidAsNs[i + 1]) {
                        prefixValidAsNs = false;
                    }
                } else {
                    pathLen += nextLit.length();
                }
            }
            if (seenColon ? (pathLen == 0) : (prefixLen == 0)) {
                return null;
            }
        }

        int exactLen = staticTotalLen + dynTotalLen - (strippedArgIdx >= 0 ? 1 : 0);
        StringBuilder sb = new StringBuilder(exactLen);
        for (int i = 0; i < n; i++) {
            sb.append(litArr[i]);
            String s = dynArgs[i];
            if (i == strippedArgIdx) {
                sb.append(s, 1, s.length());
            } else {
                sb.append(s);
            }
        }
        sb.append(litArr[n]);
        return new ResolvedTarget(sb.toString(), resolvedTag);
    }

    private Object lookupArg(int varIdx, Object[] macroArgs, int[] paramSlots, List<String> fallbackParamNames) {
        int slot;
        if (paramSlots != null && varIdx < paramSlots.length && paramSlots[varIdx] >= 0) {
            slot = paramSlots[varIdx];
        } else if (fallbackParamNames != null) {
            slot = fallbackParamNames.indexOf(varArr[varIdx]);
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

    private static boolean isAllValidNamespaceChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!isValidNamespaceChar(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isAllValidPathChars(String s) {
        for (int i = 0; i < s.length(); i++) {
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ResourceIdTemplate other)) return false;
        return isTag == other.isTag
                && literals.equals(other.literals)
                && varNames.equals(other.varNames)
                && rawTemplate.equals(other.rawTemplate);
    }

    @Override
    public int hashCode() {
        return Objects.hash(literals, varNames, isTag, rawTemplate);
    }

    @Override
    public String toString() {
        return "ResourceIdTemplate[literals=" + literals
                + ", varNames=" + varNames
                + ", isTag=" + isTag
                + ", rawTemplate=" + rawTemplate + "]";
    }
}
