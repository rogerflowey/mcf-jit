package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.ir.model.NbtValue;

import java.util.List;
import java.util.UUID;

/**
 * Host SPI for compile-time SNBT leaf freezing and container construction in {@link SnbtPackratGrammar}.
 * <p>
 * {@link SnbtPackratGrammar} acts as a pure structural splitter over compounds ({@code {...}}),
 * lists ({@code [...]}), typed arrays ({@code [B;...]}, {@code [I;...]}, {@code [L;...]}), quoted
 * strings ({@code "..."} / {@code '...'}), and raw atomic leaf slices. Every static leaf and static
 * quoted string is delegated ONCE at parse/compile time to this SPI and frozen inside Packrat's
 * {@link com.mcfjit.frontend.packrat.core.MemoEntry} / Tier-4 {@code FrozenConst} — zero host calls
 * ever execute on the compiled Tier-4 steady-state hot path.
 * <p>
 * In live Minecraft ({@code :fabric} 1.21.1–1.21.11 and {@code mc26/:fabric} 26.1.2–26.4.1),
 * {@code McSnbtHostOps} delegates directly to Mojang's running {@code TagParser}. In standalone
 * unit tests without Minecraft on the classpath, {@link #STANDALONE_LEGACY},
 * {@link #STANDALONE_SNBT2}, and {@link #STANDALONE_COMPAT} provide zero-dependency implementations
 * with zero {@code net.minecraft.*} imports.
 */
public interface SnbtHostOps {

    /**
     * Parses one raw non-container, non-quoted SNBT leaf slice (e.g. {@code 123}, {@code 1.5f},
     * {@code 0xFF}, {@code 0b1010}, {@code 1_000}, {@code 200ub}, {@code true}, {@code unquoted},
     * {@code uuid("...")}, {@code bool(1)}) into an immutable {@link NbtValue}, or {@code null}
     * if the slice is invalid in the host's SNBT dialect.
     */
    NbtValue parseLeaf(String rawSlice);

    /**
     * Parses one static quoted string slice including its outer quotes (e.g. {@code "hi\n"},
     * {@code 'it\'s'}, unicode / hex / named escapes) into an
     * {@link NbtValue.NbtString}, or {@code null} on invalid escape or syntax.
     */
    NbtValue parseQuotedString(String rawQuotedSlice);

    /**
     * Builds an {@link NbtValue.NbtList} enforcing the host's list homogeneity rules:
     * MC &lt;1.21.5 rejects heterogeneous non-empty lists and returns {@code null};
     * MC &gt;=1.21.5 preserves heterogeneous elements matching Mojang's {@code ListTag}.
     */
    NbtValue buildList(List<NbtValue> elements);

    /**
     * Builds a typed array ({@code 'B'}, {@code 'I'}, or {@code 'L'}) enforcing the host's element
     * type and range rules, or returns {@code null} if invalid.
     */
    NbtValue buildTypedArray(char arrayType, List<NbtValue> elements);

    /**
     * Parses one raw element slice inside a typed array ({@code [B; ...]}, {@code [I; ...]},
     * {@code [L; ...]}).
     * <p>
     * Defaults to {@link #parseLeaf(String)}. Hosts with context-sensitive typed-array element
     * semantics (e.g. MC &gt;=1.21.5 where unsuffixed {@code 1} or {@code 200u} inside {@code [B; ...]}
     * adopts {@code BYTE} default type, {@code [I; 1b, 2s]} widens, and {@code [B; true]} is rejected)
     * override this to delegate directly to the host parser with the array prefix context.
     */
    default NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
        return parseLeaf(rawSlice);
    }

    /**
     * Whether {@code ident(...)} builtin operations (e.g. {@code uuid("...")}, {@code bool(1)})
     * are recognized as atomic leaf syntax (MC &gt;=1.21.5).
     */
    default boolean supportsBuiltinOps() {
        return false;
    }

    /**
     * Whether trailing commas are allowed in compounds, lists, and typed arrays
     * (e.g. {@code {a:1,}}, {@code [1,]}, {@code [I; 1,]}). True on all MC 1.21.1–26.4.1.
     */
    default boolean allowsTrailingCommas() {
        return true;
    }

    /**
     * Whether empty compound keys ({@code {"": 1}}) are permitted. Both MC &lt;1.21.5 and
     * MC &gt;=1.21.5 Vanilla {@code TagParser} reject empty compound keys.
     */
    default boolean allowsEmptyCompoundKey() {
        return false;
    }

    /**
     * Whether whitespace is allowed between {@code [}, the array kind ({@code B}/{@code I}/{@code L}),
     * and {@code ;} in typed arrays. False on MC &lt;1.21.5 ({@code TagParser}), true on MC &gt;=1.21.5
     * ({@code SnbtGrammar}).
     */
    default boolean allowsTypedArrayHeaderWhitespace() {
        return false;
    }

    // ---- Shared NBT Tag Type Homogeneity Helpers ----

    /**
     * Returns the Vanilla NBT numeric tag type ID ({@code 1..12}) for {@code value}, matching
     * Mojang's {@code Tag.getId()} for MC &lt;1.21.5 list homogeneity checks.
     */
    static int nbtTagTypeId(NbtValue value) {
        if (value == null) return 0;
        return switch (value) {
            case NbtValue.NbtByte ignored -> 1;
            case NbtValue.NbtShort ignored -> 2;
            case NbtValue.NbtInt ignored -> 3;
            case NbtValue.NbtLong ignored -> 4;
            case NbtValue.NbtFloat ignored -> 5;
            case NbtValue.NbtDouble ignored -> 6;
            case NbtValue.NbtString ignored -> 8;
            case NbtValue.NbtCompound ignored -> 10;
            case NbtValue.NbtIntArray ignored -> 11;
            case NbtValue.NbtDoubleArray ignored -> 9;
            case NbtValue.NbtList l -> {
                if (l.isByteArray()) yield 7;
                if (l.isLongArray()) yield 12;
                yield 9;
            }
        };
    }

    /** Returns {@code true} iff {@code elements} is empty or every element shares the same NBT tag type ID. */
    static boolean isHomogeneousList(List<NbtValue> elements) {
        if (elements == null) return false;
        int elemType = 0;
        for (int i = 0; i < elements.size(); i++) {
            NbtValue el = elements.get(i);
            if (el == null) return false;
            int tid = nbtTagTypeId(el);
            if (elemType == 0) {
                elemType = tid;
            } else if (elemType != tid) {
                return false;
            }
        }
        return true;
    }

    // ---- Standalone Zero-Dependency Implementations (0 net.minecraft.* imports) ----

    /**
     * Standalone MC &lt;1.21.5 ({@code TagParser}) host implementation:
     * Brigadier-strict {@code \\} / opening-quote escapes only, strict homogeneous lists,
     * strict typed arrays ({@code [B;]} requires {@code NbtByte}, {@code [I;]} requires {@code NbtInt},
     * {@code [L;]} requires {@code NbtLong}), and unquoted string fallback for non-numeric tokens.
     */
    SnbtHostOps STANDALONE_LEGACY = new StandaloneLegacyHostOps();

    /**
     * Standalone MC &gt;=1.21.5 / 26.x ({@code SnbtGrammar}) host implementation:
     * supports hex ({@code 0xFF}), binary ({@code 0b1010}), numeric underscores ({@code 1_000}),
     * signed/unsigned suffixes ({@code 200ub}, {@code 10si}), builtin operations
     * ({@code uuid("...")}, {@code bool(...)}), heterogeneous lists, full SNBT 2.0 string escapes
     * ({@code \xXX}, hex/unicode/named escapes), typed array widening
     * and default element types, and rejects numeric-prefixed invalid unquoted strings.
     */
    SnbtHostOps STANDALONE_SNBT2 = new StandaloneSnbt2HostOps();

    /**
     * Standalone compatibility host (used by {@link SnbtPackratGrammar.Dialect#COMPAT}):
     * full SNBT 2.0 escapes, permissive unquoted fallback, permissive lists, and permissive typed arrays.
     */
    SnbtHostOps STANDALONE_COMPAT = new StandaloneCompatHostOps();

    // ---- Internal Standalone Implementations ----

    final class StandaloneLegacyHostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            NbtValue num = StandaloneParsers.parseLegacyNumberOrBool(rawSlice, true);
            return num != null ? num : new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, true);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            NbtValue el = parseLeaf(rawSlice);
            if (el == null) return null;
            return switch (arrayType) {
                case 'B' -> (el instanceof NbtValue.NbtByte) ? el : null;
                case 'I' -> (el instanceof NbtValue.NbtInt) ? el : null;
                case 'L' -> (el instanceof NbtValue.NbtLong) ? el : null;
                default -> null;
            };
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            if (!isHomogeneousList(elements)) {
                return null;
            }
            return new NbtValue.NbtList(elements);
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            return StandaloneParsers.buildStrictTypedArray(arrayType, elements, false);
        }

        @Override
        public boolean supportsBuiltinOps() {
            return false;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }
    }

    final class StandaloneCompatHostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            NbtValue num = StandaloneParsers.parseLegacyNumberOrBool(rawSlice, false);
            return num != null ? num : new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, false);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            NbtValue el = parseLeaf(rawSlice);
            if (el == null) return null;
            return switch (arrayType) {
                case 'B' -> {
                    if (el instanceof NbtValue.NbtByte) yield el;
                    if (el instanceof NbtValue.NbtInt ni
                            && ni.value() >= Byte.MIN_VALUE && ni.value() <= Byte.MAX_VALUE) {
                        yield new NbtValue.NbtByte((byte) ni.value());
                    }
                    yield null;
                }
                case 'I' -> (el instanceof NbtValue.NbtInt) ? el : null;
                case 'L' -> {
                    if (el instanceof NbtValue.NbtLong) yield el;
                    if (el instanceof NbtValue.NbtInt ni) yield new NbtValue.NbtLong(ni.value());
                    yield null;
                }
                default -> null;
            };
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            return elements != null ? new NbtValue.NbtList(elements) : null;
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            return StandaloneParsers.buildStrictTypedArray(arrayType, elements, true);
        }

        @Override
        public boolean supportsBuiltinOps() {
            return false;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }
    }

    final class StandaloneSnbt2HostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (rawSlice == null || rawSlice.isEmpty()) {
                return null;
            }
            if (rawSlice.equals("true")) {
                return NbtValue.NbtByte.of(true);
            }
            if (rawSlice.equals("false")) {
                return NbtValue.NbtByte.of(false);
            }
            int openParen = rawSlice.indexOf('(');
            if (openParen >= 0) {
                return StandaloneParsers.parseBuiltinOp(rawSlice, openParen, this);
            }
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            char first = rawSlice.charAt(0);
            if (StandaloneParsers.canStartNumber(first)) {
                return StandaloneParsers.parseSnbt2Number(rawSlice);
            }
            return new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, false);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            if (!StandaloneParsers.canStartNumber(rawSlice.charAt(0))) {
                return null;
            }
            return StandaloneParsers.parseSnbt2TypedArrayElement(arrayType, rawSlice);
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            return elements != null ? new NbtValue.NbtList(elements) : null;
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            if (elements == null) return null;
            if (arrayType == 'B') {
                byte[] out = new byte[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    if (elements.get(i) instanceof NbtValue.NbtByte b) {
                        out[i] = b.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.byteArray(out);
            }
            if (arrayType == 'I') {
                int[] out = new int[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtInt ni) out[i] = ni.value();
                    else if (el instanceof NbtValue.NbtByte nb) out[i] = nb.value();
                    else if (el instanceof NbtValue.NbtShort ns) out[i] = ns.value();
                    else return null;
                }
                return new NbtValue.NbtIntArray(out);
            }
            if (arrayType == 'L') {
                long[] out = new long[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtLong nl) out[i] = nl.value();
                    else if (el instanceof NbtValue.NbtInt ni) out[i] = ni.value();
                    else if (el instanceof NbtValue.NbtShort ns) out[i] = ns.value();
                    else if (el instanceof NbtValue.NbtByte nb) out[i] = nb.value();
                    else return null;
                }
                return NbtValue.NbtList.longArray(out);
            }
            return null;
        }

        @Override
        public boolean supportsBuiltinOps() {
            return true;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }

        @Override
        public boolean allowsTypedArrayHeaderWhitespace() {
            return true;
        }
    }

    private static boolean isPlainUnquotedSlice(String rawSlice) {
        if (rawSlice == null || rawSlice.isEmpty()) {
            return false;
        }
        for (int i = 0; i < rawSlice.length(); i++) {
            if (!GrammarSupport.isUnquotedChar(rawSlice.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Standalone zero-MC-dependency SNBT leaf/string/array helpers. */
    final class StandaloneParsers {
        private StandaloneParsers() {}

        static boolean canStartNumber(char c) {
            return (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
        }

        static NbtValue buildStrictTypedArray(char kind, List<NbtValue> elements, boolean permissiveIntCoercion) {
            if (elements == null) return null;
            if (kind == 'I') {
                int[] ints = new int[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    if (elements.get(i) instanceof NbtValue.NbtInt ni) {
                        ints[i] = ni.value();
                    } else {
                        return null;
                    }
                }
                return new NbtValue.NbtIntArray(ints);
            }
            if (kind == 'B') {
                byte[] bytes = new byte[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtByte b) {
                        bytes[i] = b.value();
                    } else if (permissiveIntCoercion && el instanceof NbtValue.NbtInt ni
                            && ni.value() >= Byte.MIN_VALUE && ni.value() <= Byte.MAX_VALUE) {
                        bytes[i] = (byte) ni.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.byteArray(bytes);
            }
            if (kind == 'L') {
                long[] longs = new long[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtLong l) {
                        longs[i] = l.value();
                    } else if (permissiveIntCoercion && el instanceof NbtValue.NbtInt ni) {
                        longs[i] = ni.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.longArray(longs);
            }
            return null;
        }

        static String parseQuotedString(String raw, boolean legacyEscapes) {
            if (raw == null || raw.length() < 2) {
                return null;
            }
            char quote = raw.charAt(0);
            if ((quote != '"' && quote != '\'') || raw.charAt(raw.length() - 1) != quote) {
                return null;
            }
            int end = raw.length() - 1;
            StringBuilder sb = new StringBuilder(end - 1);
            int i = 1;
            while (i < end) {
                char c = raw.charAt(i++);
                if (c == quote) {
                    return null; // unescaped closing quote before end
                }
                if (c == '\\') {
                    if (i >= end) {
                        return null;
                    }
                    char esc = raw.charAt(i++);
                    if (legacyEscapes) {
                        if (esc == '\\' || esc == quote) {
                            sb.append(esc);
                        } else {
                            return null;
                        }
                        continue;
                    }
                    switch (esc) {
                        case '\\', '"', '\'' -> sb.append(esc);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 's' -> sb.append(' ');
                        case 'x' -> {
                            int cp = readHex(raw, i, end, 2);
                            if (cp < 0) return null;
                            i += 2;
                            sb.append((char) cp);
                        }
                        case 'u' -> {
                            int cp = readHex(raw, i, end, 4);
                            if (cp < 0) return null;
                            i += 4;
                            sb.append((char) cp);
                        }
                        case 'U' -> {
                            int cp = readHex(raw, i, end, 8);
                            if (cp < 0 || !Character.isValidCodePoint(cp)) return null;
                            i += 8;
                            sb.appendCodePoint(cp);
                        }
                        case 'N' -> {
                            if (i >= end || raw.charAt(i) != '{') return null;
                            int close = raw.indexOf('}', i + 1);
                            if (close < 0 || close >= end) return null;
                            String name = raw.substring(i + 1, close);
                            if (name.isEmpty()) return null;
                            try {
                                sb.appendCodePoint(Character.codePointOf(name));
                            } catch (IllegalArgumentException ignored) {
                                return null;
                            }
                            i = close + 1;
                        }
                        default -> {
                            return null;
                        }
                    }
                } else {
                    if (!legacyEscapes && (c == '\n' || c == '\r')) {
                        return null;
                    }
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private static int readHex(String s, int start, int limit, int count) {
            if (start + count > limit) {
                return -1;
            }
            int val = 0;
            for (int i = 0; i < count; i++) {
                int d = GrammarSupport.hexDigit(s.charAt(start + i));
                if (d < 0) return -1;
                val = (val << 4) | d;
            }
            return val;
        }

        static NbtValue parseLegacyNumberOrBool(String token, boolean strict1211) {
            int len = token.length();
            if (len == 0) return null;
            if (token.equals("true")) return NbtValue.NbtByte.of(true);
            if (token.equals("false")) return NbtValue.NbtByte.of(false);
            char last = token.charAt(len - 1);
            try {
                if (last == 'b' || last == 'B') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtByte(Byte.parseByte(body));
                }
                if (last == 's' || last == 'S') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtShort(Short.parseShort(body));
                }
                if (last == 'l' || last == 'L') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtLong(Long.parseLong(body));
                }
                if (last == 'f' || last == 'F') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalFloat(body, false, false)) return null;
                    float v = Float.parseFloat(body);
                    return Float.isFinite(v) ? new NbtValue.NbtFloat(v) : null;
                }
                if (last == 'd' || last == 'D') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalFloat(body, false, false)) return null;
                    double v = Double.parseDouble(body);
                    return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
                }
                if (isDecimalInt(token, strict1211)) {
                    return new NbtValue.NbtInt(Integer.parseInt(token));
                }
                if (isDecimalFloat(token, true, strict1211)) {
                    double v = Double.parseDouble(token);
                    return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
            return null;
        }

        private static boolean isDecimalInt(String s, boolean forbidLeadingZero) {
            int len = s.length();
            if (len == 0) return false;
            int i = 0;
            char c0 = s.charAt(0);
            if (c0 == '+' || c0 == '-') {
                i = 1;
                if (i == len) return false;
            }
            if (forbidLeadingZero && len - i > 1 && s.charAt(i) == '0') {
                return false;
            }
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') return false;
            }
            return true;
        }

        private static boolean isDecimalFloat(String s, boolean requireDotOrExp, boolean requireDotWhenNoSuffix) {
            int len = s.length();
            if (len == 0) return false;
            int i = 0;
            char c0 = s.charAt(0);
            if (c0 == '+' || c0 == '-') {
                i = 1;
                if (i == len) return false;
            }
            int intDigits = 0;
            while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                intDigits++;
                i++;
            }
            boolean hasDot = false;
            int fracDigits = 0;
            if (i < len && s.charAt(i) == '.') {
                hasDot = true;
                i++;
                while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                    fracDigits++;
                    i++;
                }
            }
            if (intDigits == 0 && fracDigits == 0) return false;
            boolean hasExp = false;
            if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                hasExp = true;
                i++;
                if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                    i++;
                }
                int expDigits = 0;
                while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                    expDigits++;
                    i++;
                }
                if (expDigits == 0) return false;
            }
            if (i != len) return false;
            if (requireDotWhenNoSuffix && !hasDot) return false;
            return !requireDotOrExp || hasDot || hasExp;
        }

        // ---- SNBT 2.0 Standalone Parser (MC >=1.21.5) ----

        static NbtValue parseBuiltinOp(String raw, int openParen, SnbtHostOps self) {
            if (openParen == 0 || raw.charAt(raw.length() - 1) != ')') {
                return null;
            }
            String opName = raw.substring(0, openParen);
            String inner = raw.substring(openParen + 1, raw.length() - 1).trim();
            if ("uuid".equals(opName)) {
                NbtValue strVal = self.parseQuotedString(inner);
                if (!(strVal instanceof NbtValue.NbtString ns)) {
                    return null;
                }
                try {
                    UUID u = UUID.fromString(ns.value());
                    long msb = u.getMostSignificantBits();
                    long lsb = u.getLeastSignificantBits();
                    return new NbtValue.NbtIntArray(new int[]{
                            (int) (msb >>> 32), (int) msb,
                            (int) (lsb >>> 32), (int) lsb
                    });
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
            if ("bool".equals(opName)) {
                if (inner.isEmpty()) return null;
                NbtValue arg = self.parseLeaf(inner);
                if (arg == null || !arg.isNumeric()) {
                    return null;
                }
                boolean truthy = switch (arg) {
                    case NbtValue.NbtByte b -> b.value() != 0;
                    case NbtValue.NbtShort s -> s.value() != 0;
                    case NbtValue.NbtInt i -> i.value() != 0;
                    case NbtValue.NbtLong l -> l.value() != 0L;
                    case NbtValue.NbtFloat f -> f.value() != 0.0f;
                    case NbtValue.NbtDouble d -> d.value() != 0.0;
                    default -> false;
                };
                return NbtValue.NbtByte.of(truthy);
            }
            return null;
        }

        static NbtValue parseSnbt2Number(String raw) {
            NbtValue intVal = parseSnbt2Integer(raw, 'I', false);
            if (intVal != null) {
                return intVal;
            }
            return parseSnbt2Float(raw);
        }

        static NbtValue parseSnbt2TypedArrayElement(char arrayType, String raw) {
            NbtValue v = parseSnbt2Integer(raw, arrayType, true);
            if (v == null) return null;
            return switch (arrayType) {
                case 'B' -> (v instanceof NbtValue.NbtByte) ? v : null;
                case 'I' -> switch (v) {
                    case NbtValue.NbtInt ni -> ni;
                    case NbtValue.NbtByte nb -> new NbtValue.NbtInt(nb.value());
                    case NbtValue.NbtShort ns -> new NbtValue.NbtInt(ns.value());
                    default -> null;
                };
                case 'L' -> switch (v) {
                    case NbtValue.NbtLong nl -> nl;
                    case NbtValue.NbtInt ni -> new NbtValue.NbtLong(ni.value());
                    case NbtValue.NbtShort ns -> new NbtValue.NbtLong(ns.value());
                    case NbtValue.NbtByte nb -> new NbtValue.NbtLong(nb.value());
                    default -> null;
                };
                default -> null;
            };
        }

        private static NbtValue parseSnbt2Integer(String raw, char defaultType, boolean enforceArrayAllowed) {
            int len = raw.length();
            if (len == 0) return null;
            int idx = 0;
            boolean negative = false;
            char c0 = raw.charAt(0);
            if (c0 == '+' || c0 == '-') {
                negative = (c0 == '-');
                idx = 1;
                if (idx >= len) return null;
            }
            int base = 10;
            if (idx + 1 < len && raw.charAt(idx) == '0') {
                char next = raw.charAt(idx + 1);
                if (next == 'x' || next == 'X') {
                    base = 16;
                    idx += 2;
                } else if (next == 'b' || next == 'B') {
                    base = 2;
                    idx += 2;
                }
            }
            // Suffix parsing from end: optional [uUsS]? followed by optional [bBsSiIlL]?
            int end = len;
            char explicitType = 0;
            char explicitSign = 0;
            // For base 16, 'b'/'B' at end could be a hex digit; Mojang requires hex digits to consume first
            // unless followed by 's'/'u' or unambiguous suffix ('s','i','l'). However in Mojang SnbtGrammar,
            // hex literals consume [0-9a-fA-F_]+ greedily so `0xFF` is hex int (255), NOT `0xF` float!
            if (base == 16) {
                // Only check suffix characters outside hex digits ('s','S','i','I','l','L','u','U')
                int suffixStart = end;
                while (suffixStart > idx && !isHexOrUnderscore(raw.charAt(suffixStart - 1))) {
                    suffixStart--;
                }
                int suffixLen = end - suffixStart;
                if (suffixLen == 1) {
                    char ch = Character.toLowerCase(raw.charAt(suffixStart));
                    if (ch == 's' || ch == 'i' || ch == 'l') {
                        explicitType = Character.toUpperCase(ch);
                        end = suffixStart;
                    } else if (ch == 'u') {
                        explicitSign = 'u';
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen == 2) {
                    char s0 = Character.toLowerCase(raw.charAt(suffixStart));
                    char s1 = Character.toLowerCase(raw.charAt(suffixStart + 1));
                    if ((s0 == 'u' || s0 == 's') && (s1 == 'b' || s1 == 's' || s1 == 'i' || s1 == 'l')) {
                        explicitSign = s0;
                        explicitType = Character.toUpperCase(s1);
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen > 2) {
                    return null;
                }
                // Also handle `0xFFub` where 'b' is hex-char after 'u': suffixStart stopped right before 'b'
                if (suffixLen == 0 && end - idx >= 2) {
                    char last = Character.toLowerCase(raw.charAt(end - 1));
                    char prev = Character.toLowerCase(raw.charAt(end - 2));
                    if ((prev == 'u' || prev == 's') && last == 'b') {
                        explicitSign = prev;
                        explicitType = 'B';
                        end -= 2;
                    }
                }
            } else {
                // Decimal or binary: suffix is up to 2 letters from [uUsS]?[bBsSiIlL]?
                int suffixStart = end;
                while (suffixStart > idx && isAsciiLetter(raw.charAt(suffixStart - 1))) {
                    suffixStart--;
                }
                int suffixLen = end - suffixStart;
                if (suffixLen == 1) {
                    char ch = Character.toLowerCase(raw.charAt(suffixStart));
                    if (ch == 'b' || ch == 's' || ch == 'i' || ch == 'l') {
                        explicitType = Character.toUpperCase(ch);
                        end = suffixStart;
                    } else if (ch == 'u') {
                        explicitSign = 'u';
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen == 2) {
                    char s0 = Character.toLowerCase(raw.charAt(suffixStart));
                    char s1 = Character.toLowerCase(raw.charAt(suffixStart + 1));
                    if ((s0 == 'u' || s0 == 's') && (s1 == 'b' || s1 == 's' || s1 == 'i' || s1 == 'l')) {
                        explicitSign = s0;
                        explicitType = Character.toUpperCase(s1);
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen > 2) {
                    return null;
                }
            }

            if (end <= idx) return null;
            String digitsRaw = raw.substring(idx, end);
            String cleaned = cleanUnderscoredDigits(digitsRaw, base);
            if (cleaned == null) return null;
            // Decimal forbids leading zero when multi-digit (e.g. `01` is invalid in SNBT 2.0)
            if (base == 10 && cleaned.length() > 1 && cleaned.charAt(0) == '0') {
                return null;
            }

            char type = explicitType != 0 ? explicitType : defaultType;
            if (enforceArrayAllowed) {
                boolean allowed = switch (defaultType) {
                    case 'B' -> type == 'B';
                    case 'I' -> type == 'I' || type == 'B' || type == 'S';
                    case 'L' -> type == 'L' || type == 'I' || type == 'B' || type == 'S';
                    default -> false;
                };
                if (!allowed) return null;
            }

            boolean signed = explicitSign != 0 ? (explicitSign == 's') : (base == 10);
            if (!signed && negative) {
                return null; // SNBT 2.0: ERROR_EXPECTED_NON_NEGATIVE_NUMBER
            }
            String parseStr = negative ? ("-" + cleaned) : cleaned;
            try {
                if (signed) {
                    return switch (type) {
                        case 'B' -> new NbtValue.NbtByte(Byte.parseByte(parseStr, base));
                        case 'S' -> new NbtValue.NbtShort(Short.parseShort(parseStr, base));
                        case 'I' -> new NbtValue.NbtInt(Integer.parseInt(parseStr, base));
                        case 'L' -> new NbtValue.NbtLong(Long.parseLong(parseStr, base));
                        default -> null;
                    };
                } else {
                    return switch (type) {
                        case 'B' -> {
                            int v = Integer.parseUnsignedInt(cleaned, base);
                            if (v > 0xFF) yield null;
                            yield new NbtValue.NbtByte((byte) v);
                        }
                        case 'S' -> {
                            int v = Integer.parseUnsignedInt(cleaned, base);
                            if (v > 0xFFFF) yield null;
                            yield new NbtValue.NbtShort((short) v);
                        }
                        case 'I' -> new NbtValue.NbtInt(Integer.parseUnsignedInt(cleaned, base));
                        case 'L' -> new NbtValue.NbtLong(Long.parseUnsignedLong(cleaned, base));
                        default -> null;
                    };
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static NbtValue parseSnbt2Float(String raw) {
            int len = raw.length();
            if (len == 0) return null;
            char last = raw.charAt(len - 1);
            boolean isFloat = (last == 'f' || last == 'F');
            boolean isDoubleSuffix = (last == 'd' || last == 'D');
            String body = (isFloat || isDoubleSuffix) ? raw.substring(0, len - 1) : raw;
            if (body.isEmpty()) return null;

            int i = 0;
            int n = body.length();
            char c0 = body.charAt(0);
            if (c0 == '+' || c0 == '-') {
                i = 1;
                if (i >= n) return null;
            }
            int intStart = i;
            while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
            String intPart = body.substring(intStart, i);
            if (!intPart.isEmpty() && cleanUnderscoredDigits(intPart, 10) == null) return null;

            boolean hasDot = false;
            String fracPart = "";
            if (i < n && body.charAt(i) == '.') {
                hasDot = true;
                i++;
                int fracStart = i;
                while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
                fracPart = body.substring(fracStart, i);
                if (!fracPart.isEmpty() && cleanUnderscoredDigits(fracPart, 10) == null) return null;
            }
            if (intPart.isEmpty() && fracPart.isEmpty()) return null;

            boolean hasExp = false;
            String expPart = "";
            char expSign = 0;
            if (i < n && (body.charAt(i) == 'e' || body.charAt(i) == 'E')) {
                hasExp = true;
                i++;
                if (i < n && (body.charAt(i) == '+' || body.charAt(i) == '-')) {
                    expSign = body.charAt(i++);
                }
                int expStart = i;
                while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
                expPart = body.substring(expStart, i);
                if (expPart.isEmpty() || cleanUnderscoredDigits(expPart, 10) == null) return null;
            }
            if (i != n) return null;
            if (!isFloat && !isDoubleSuffix && !hasDot && !hasExp) return null;

            StringBuilder clean = new StringBuilder(n);
            if (c0 == '+' || c0 == '-') clean.append(c0);
            if (!intPart.isEmpty()) clean.append(intPart.replace("_", ""));
            if (hasDot) clean.append('.');
            if (!fracPart.isEmpty()) clean.append(fracPart.replace("_", ""));
            if (hasExp) {
                clean.append('e');
                if (expSign != 0) clean.append(expSign);
                clean.append(expPart.replace("_", ""));
            }
            try {
                if (isFloat) {
                    float f = Float.parseFloat(clean.toString());
                    return Float.isFinite(f) ? new NbtValue.NbtFloat(f) : null;
                }
                double d = Double.parseDouble(clean.toString());
                return Double.isFinite(d) ? new NbtValue.NbtDouble(d) : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static String cleanUnderscoredDigits(String s, int base) {
            int n = s.length();
            if (n == 0 || s.charAt(0) == '_' || s.charAt(n - 1) == '_') {
                return null;
            }
            StringBuilder sb = null;
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (c == '_') {
                    if (sb == null) {
                        sb = new StringBuilder(n);
                        sb.append(s, 0, i);
                    }
                    continue;
                }
                if (!isDigitInBase(c, base)) {
                    return null;
                }
                if (sb != null) {
                    sb.append(c);
                }
            }
            return sb != null ? sb.toString() : s;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isAsciiLetter(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static boolean isHexOrUnderscore(char c) {
            return c == '_' || GrammarSupport.hexDigit(c) >= 0;
        }

        private static boolean isDigitInBase(char c, int base) {
            if (base == 2) return c == '0' || c == '1';
            if (base == 10) return c >= '0' && c <= '9';
            return GrammarSupport.hexDigit(c) >= 0;
        }
    }
}
