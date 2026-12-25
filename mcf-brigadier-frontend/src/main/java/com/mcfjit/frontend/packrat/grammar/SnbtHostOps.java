package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.ir.model.NbtValue;

import java.util.List;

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
 * {@code McSnbtHostOps} delegates directly to Mojang's running {@code TagParser}.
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
}
