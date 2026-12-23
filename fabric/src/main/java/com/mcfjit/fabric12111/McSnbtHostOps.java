package com.mcfjit.fabric12111;

import com.mcfjit.frontend.packrat.grammar.SnbtHostOps;
import com.mcfjit.ir.model.NbtValue;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Live Minecraft 1.21.1–1.21.11 {@link SnbtHostOps} combining a zero-allocation fast path for
 * unambiguous plain quoted strings, booleans, decimal/suffixed numbers, and simple identifiers
 * with fail-closed delegation to the running Minecraft version's {@link net.minecraft.nbt.TagParser}
 * via {@link NbtRuntimeOps#parseAnyTag(String)} for escapes, non-decimal literals, builtins, and
 * version-sensitive edge cases.
 */
final class McSnbtHostOps implements SnbtHostOps {

    static final McSnbtHostOps INSTANCE = new McSnbtHostOps();

    private McSnbtHostOps() {
    }

    @Override
    public NbtValue parseLeaf(String rawSlice) {
        if (rawSlice == null || rawSlice.isEmpty()) {
            return null;
        }
        char first = rawSlice.charAt(0);
        if (first == '{' || first == '[' || first == '"' || first == '\'' || Character.isWhitespace(first)) {
            return null;
        }
        if (Character.isWhitespace(rawSlice.charAt(rawSlice.length() - 1))) {
            return null;
        }
        NbtValue fast = tryParseSimpleLeaf(rawSlice);
        if (fast != null) {
            return fast;
        }
        try {
            Tag tag = NbtRuntimeOps.parseAnyTag(rawSlice);
            return tagToIrNbt(tag);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public NbtValue parseQuotedString(String rawQuotedSlice) {
        if (rawQuotedSlice == null || rawQuotedSlice.length() < 2) {
            return null;
        }
        int len = rawQuotedSlice.length();
        char quote = rawQuotedSlice.charAt(0);
        if ((quote != '"' && quote != '\'') || rawQuotedSlice.charAt(len - 1) != quote) {
            return null;
        }
        boolean plain = true;
        for (int i = 1; i < len - 1; i++) {
            char c = rawQuotedSlice.charAt(i);
            if (c == quote || c == '\\' || c < 0x20) {
                plain = false;
                break;
            }
        }
        if (plain) {
            return new NbtValue.NbtString(rawQuotedSlice.substring(1, len - 1));
        }
        try {
            Tag tag = NbtRuntimeOps.parseAnyTag(rawQuotedSlice);
            if (tag instanceof StringTag st) {
                return new NbtValue.NbtString(NbtRuntimeOps.tagString(st));
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static NbtValue tryParseSimpleLeaf(String s) {
        if ("true".equals(s)) {
            return new NbtValue.NbtByte((byte) 1);
        }
        if ("false".equals(s)) {
            return new NbtValue.NbtByte((byte) 0);
        }
        int len = s.length();
        char c0 = s.charAt(0);
        if ((c0 >= '0' && c0 <= '9') || c0 == '-') {
            return tryParseSimpleNumber(s, len);
        }
        if ((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z') || c0 == '_') {
            if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")
                    || s.equalsIgnoreCase("nan") || s.equalsIgnoreCase("inf")
                    || s.equalsIgnoreCase("infinity")) {
                return null;
            }
            for (int i = 1; i < len; i++) {
                char c = s.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z')
                        || (c >= 'a' && c <= 'z') || c == '_')) {
                    return null;
                }
            }
            return new NbtValue.NbtString(s);
        }
        return null;
    }

    private static NbtValue tryParseSimpleNumber(String s, int len) {
        if (len > 32) {
            return null;
        }
        char last = s.charAt(len - 1);
        char suffix = 0;
        int numEnd = len;
        if (last == 'b' || last == 'B' || last == 's' || last == 'S'
                || last == 'l' || last == 'L' || last == 'f' || last == 'F'
                || last == 'd' || last == 'D') {
            suffix = Character.toLowerCase(last);
            numEnd = len - 1;
            if (numEnd == 0) {
                return null;
            }
        }
        int i = 0;
        boolean neg = s.charAt(0) == '-';
        if (neg) {
            i = 1;
            if (i >= numEnd) {
                return null;
            }
        }
        char firstDigit = s.charAt(i);
        if (firstDigit < '0' || firstDigit > '9') {
            return null;
        }
        if (firstDigit == '0') {
            i++;
            if (i == numEnd) {
                if (neg) {
                    return null;
                }
            } else if (s.charAt(i) != '.') {
                return null;
            }
        } else {
            i++;
            while (i < numEnd) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') {
                    i++;
                } else {
                    break;
                }
            }
        }
        boolean hasDot = false;
        if (i < numEnd) {
            if (s.charAt(i) != '.') {
                return null;
            }
            hasDot = true;
            i++;
            if (i >= numEnd) {
                return null;
            }
            while (i < numEnd) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') {
                    return null;
                }
                i++;
            }
        }
        if (suffix == 'b' || suffix == 's' || suffix == 'l') {
            if (hasDot) {
                return null;
            }
            try {
                long lv = Long.parseLong(s, 0, numEnd, 10);
                return switch (suffix) {
                    case 'b' -> (lv >= Byte.MIN_VALUE && lv <= Byte.MAX_VALUE) ? new NbtValue.NbtByte((byte) lv) : null;
                    case 's' -> (lv >= Short.MIN_VALUE && lv <= Short.MAX_VALUE) ? new NbtValue.NbtShort((short) lv) : null;
                    case 'l' -> new NbtValue.NbtLong(lv);
                    default -> null;
                };
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (suffix == 'f') {
            try {
                float f = Float.parseFloat(s.substring(0, numEnd));
                if (!Float.isFinite(f)) return null;
                return new NbtValue.NbtFloat(f == 0.0f ? 0.0f : f);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (suffix == 'd' || hasDot) {
            try {
                double d = Double.parseDouble(suffix == 0 ? s : s.substring(0, numEnd));
                if (!Double.isFinite(d)) return null;
                return new NbtValue.NbtDouble(d == 0.0 ? 0.0 : d);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        try {
            long lv = Long.parseLong(s, 0, numEnd, 10);
            return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE)
                    ? new NbtValue.NbtInt((int) lv) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Override
    public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
        if (rawSlice == null || rawSlice.isEmpty()) {
            return null;
        }
        if (arrayType != 'B' && arrayType != 'I' && arrayType != 'L') {
            return null;
        }
        char first = rawSlice.charAt(0);
        if (first == '{' || first == '[' || first == '"' || first == '\'' || Character.isWhitespace(first)) {
            return null;
        }
        if (Character.isWhitespace(rawSlice.charAt(rawSlice.length() - 1))) {
            return null;
        }
        if (rawSlice.indexOf(',') >= 0 || rawSlice.indexOf(']') >= 0) {
            return null;
        }
        try {
            Tag tag = NbtRuntimeOps.parseAnyTag("[" + arrayType + ";" + rawSlice + "]");
            if (arrayType == 'B' && tag instanceof ByteArrayTag ba) {
                byte[] arr = ba.getAsByteArray();
                return arr.length == 1 ? new NbtValue.NbtByte(arr[0]) : null;
            }
            if (arrayType == 'I' && tag instanceof IntArrayTag ia) {
                int[] arr = ia.getAsIntArray();
                return arr.length == 1 ? new NbtValue.NbtInt(arr[0]) : null;
            }
            if (arrayType == 'L' && tag instanceof LongArrayTag la) {
                long[] arr = la.getAsLongArray();
                return arr.length == 1 ? new NbtValue.NbtLong(arr[0]) : null;
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public NbtValue buildList(List<NbtValue> elements) {
        if (elements == null) {
            return null;
        }
        //? if <1.21.5 {
        //if (!SnbtHostOps.isHomogeneousList(elements)) {
        //    return null;
        //}
        //? }
        return new NbtValue.NbtList(elements);
    }

    @Override
    public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
        if (elements == null) {
            return null;
        }
        if (arrayType == 'B') {
            byte[] out = new byte[elements.size()];
            for (int i = 0; i < elements.size(); i++) {
                if (elements.get(i) instanceof NbtValue.NbtByte nb) {
                    out[i] = nb.value();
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
                if (el instanceof NbtValue.NbtInt ni) {
                    out[i] = ni.value();
                //? if >=1.21.5 {
                } else if (el instanceof NbtValue.NbtByte nb) {
                    out[i] = nb.value();
                } else if (el instanceof NbtValue.NbtShort ns) {
                    out[i] = ns.value();
                //? }
                } else {
                    return null;
                }
            }
            return new NbtValue.NbtIntArray(out);
        }
        if (arrayType == 'L') {
            long[] out = new long[elements.size()];
            for (int i = 0; i < elements.size(); i++) {
                NbtValue el = elements.get(i);
                if (el instanceof NbtValue.NbtLong nl) {
                    out[i] = nl.value();
                //? if >=1.21.5 {
                } else if (el instanceof NbtValue.NbtInt ni) {
                    out[i] = ni.value();
                } else if (el instanceof NbtValue.NbtShort ns) {
                    out[i] = ns.value();
                } else if (el instanceof NbtValue.NbtByte nb) {
                    out[i] = nb.value();
                //? }
                } else {
                    return null;
                }
            }
            return NbtValue.NbtList.longArray(out);
        }
        return null;
    }

    @Override
    public boolean supportsBuiltinOps() {
        //? if >=1.21.5 {
        return true;
        //? } else {
        //return false;
        //? }
    }

    @Override
    public boolean allowsTrailingCommas() {
        return true;
    }

    @Override
    public boolean allowsEmptyCompoundKey() {
        return false;
    }

    @Override
    public boolean allowsTypedArrayHeaderWhitespace() {
        //? if >=1.21.5 {
        return true;
        //? } else {
        //return false;
        //? }
    }

    /**
     * Converts any live Minecraft {@link Tag} produced by Mojang's {@code TagParser} into an
     * immutable/detached IR {@link NbtValue} (including {@link ByteArrayTag} and {@link LongArrayTag}).
     */
    static NbtValue tagToIrNbt(Tag tag) {
        if (tag == null) return null;
        if (tag instanceof ByteTag bt) return new NbtValue.NbtByte(NbtRuntimeOps.tagByte(bt));
        if (tag instanceof ShortTag st) return new NbtValue.NbtShort(NbtRuntimeOps.tagShort(st));
        if (tag instanceof IntTag it) return new NbtValue.NbtInt(NbtRuntimeOps.tagInt(it));
        if (tag instanceof LongTag lt) return new NbtValue.NbtLong(NbtRuntimeOps.tagLong(lt));
        if (tag instanceof FloatTag ft) return new NbtValue.NbtFloat(NbtRuntimeOps.tagFloat(ft));
        if (tag instanceof DoubleTag dt) return new NbtValue.NbtDouble(NbtRuntimeOps.tagDouble(dt));
        if (tag instanceof StringTag st) return new NbtValue.NbtString(NbtRuntimeOps.tagString(st));
        if (tag instanceof ByteArrayTag ba) return NbtValue.NbtList.byteArray(ba.getAsByteArray());
        if (tag instanceof IntArrayTag ia) return new NbtValue.NbtIntArray(ia.getAsIntArray());
        if (tag instanceof LongArrayTag la) return NbtValue.NbtList.longArray(la.getAsLongArray());
        if (tag instanceof CompoundTag cmp) {
            Map<String, NbtValue> entries = new LinkedHashMap<>(cmp.size());
            for (String k : NbtRuntimeOps.compoundKeys(cmp)) {
                NbtValue child = tagToIrNbt(cmp.get(k));
                if (child == null) return null;
                entries.put(k, child);
            }
            return new NbtValue.NbtCompound(entries);
        }
        if (tag instanceof ListTag lt) {
            List<NbtValue> elems = new ArrayList<>(lt.size());
            for (int i = 0; i < lt.size(); i++) {
                NbtValue child = tagToIrNbt(lt.get(i));
                if (child == null) return null;
                elems.add(child);
            }
            return new NbtValue.NbtList(elems);
        }
        return null;
    }
}
