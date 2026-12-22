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
 * Live Minecraft 1.21.1–1.21.11 {@link SnbtHostOps} delegating compile-time SNBT leaf, quoted
 * string, and typed-array element freezing directly to the running Minecraft version's
 * {@link net.minecraft.nbt.TagParser} via {@link NbtRuntimeOps#parseAnyTag(String)}.
 * <p>
 * Runs ONLY during Packrat parse / Tier-4 compile time; resulting {@link NbtValue} instances are
 * frozen in Packrat's {@code MemoEntry} / Tier-4 {@code FrozenConst} with zero hot-path overhead.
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
        char quote = rawQuotedSlice.charAt(0);
        if ((quote != '"' && quote != '\'') || rawQuotedSlice.charAt(rawQuotedSlice.length() - 1) != quote) {
            return null;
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
