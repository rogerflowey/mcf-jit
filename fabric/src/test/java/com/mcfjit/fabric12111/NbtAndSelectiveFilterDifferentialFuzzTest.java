package com.mcfjit.fabric12111;

import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.StorageOpKind;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.nbt.*;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential fuzzer verifying {@link NbtRuntimeOps} and {@link McSnbtHostOps} against
 * real Vanilla Minecraft {@link NbtPathArgument.NbtPath}, {@link CompoundTag#merge}, and
 * {@link CollectionTag#addTag} across 1.21.1–1.21.11 (including both pre-1.21.5 homogeneous
 * {@link ListTag} and post-1.21.5 heterogeneous wrapper {@code {"": ...}} edge cases!).
 */
class NbtAndSelectiveFilterDifferentialFuzzTest {

    @BeforeAll
    static void bootMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void irNbtRoundTripPreservesExactMcTagsAcross1000RandomTrees() {
        Random rng = new Random(0x5EED_121A_0001L);
        for (int iter = 0; iter < 1000; iter++) {
            CompoundTag orig = randomCompound(rng, 0);
            // Explicitly inject M23 adversarial empty-key compound inside a list every 10th iter
            if (iter % 10 == 0) {
                ListTag m23List = new ListTag();
                CompoundTag emptyKey = new CompoundTag();
                emptyKey.putInt("", iter);
                m23List.add(emptyKey);
                CompoundTag emptyKey2 = new CompoundTag();
                emptyKey2.putString("", "v" + iter);
                m23List.add(emptyKey2);
                orig.put("m23_empty_key_list", m23List);
            }
            NbtValue ir = McSnbtHostOps.tagToIrNbt(orig);
            assertNotNull(ir, "tagToIrNbt returned null on iter " + iter + ": " + orig);
            Tag roundTripped = NbtRuntimeOps.irNbtToMcTag(ir);
            assertEquals(orig, roundTripped,
                    "irNbtToMcTag(tagToIrNbt(orig)) mismatch on iter " + iter + "\norig=" + orig + "\nrt  =" + roundTripped);
        }
    }

    @Test
    void readCountAndRemoveMcTagPathMatchVanillaNbtPathAcross1500RandomCases() {
        Random rng = new Random(0x5EED_121A_0002L);
        NbtPathArgument pathArg = NbtPathArgument.nbtPath();

        for (int iter = 0; iter < 1500; iter++) {
            CompoundTag root = randomCompound(rng, 0);
            String pathStr = randomPath(rng);
            NbtPathArgument.NbtPath vanillaPath;
            try {
                vanillaPath = pathArg.parse(new StringReader(pathStr));
            } catch (CommandSyntaxException e) {
                continue;
            }
            CompiledPath compiled = compilePath(pathStr);
            assertNotNull(compiled, "NbtPathPackratGrammar failed to compile Vanilla-valid path: [" + pathStr + "]");

            // 1. Read parity
            List<Tag> expectedRead;
            try {
                expectedRead = vanillaPath.get(root);
            } catch (CommandSyntaxException e) {
                expectedRead = List.of();
            }
            List<Tag> actualRead = NbtRuntimeOps.readAllMcTagPath(null, root, compiled);
            assertEquals(expectedRead, actualRead,
                    "readAllMcTagPath mismatch on iter=" + iter + " path=[" + pathStr + "] root=" + root);

            // 2. Count parity
            int expectedCount = vanillaPath.countMatching(root);
            int actualCount = NbtRuntimeOps.countMcTagPath(null, root, compiled);
            assertEquals(expectedCount, actualCount,
                    "countMcTagPath mismatch on iter=" + iter + " path=[" + pathStr + "] root=" + root);

            // 3. Remove parity (exact boolean + resulting tree)
            CompoundTag vanCopy = root.copy();
            CompoundTag jitCopy = root.copy();
            boolean expectedRemoved = vanillaPath.remove(vanCopy) > 0;
            boolean actualRemoved = NbtRuntimeOps.removeMcTagPath(null, jitCopy, compiled);
            assertEquals(expectedRemoved, actualRemoved,
                    "removeMcTagPath changed-flag mismatch on iter=" + iter + " path=[" + pathStr + "] root=" + root);
            assertEquals(vanCopy, jitCopy,
                    "removeMcTagPath resulting NBT mismatch on iter=" + iter + " path=[" + pathStr + "]\norig=" + root);
        }
    }

    @Test
    void modifyMcTagPathMatchesVanillaDataCommandsAcross1500RandomCases() {
        Random rng = new Random(0x5EED_121A_0003L);
        NbtPathArgument pathArg = NbtPathArgument.nbtPath();
        StorageOpKind[] ops = {
                StorageOpKind.SET,
                StorageOpKind.MERGE,
                StorageOpKind.APPEND,
                StorageOpKind.PREPEND,
                StorageOpKind.INSERT
        };

        for (int iter = 0; iter < 1500; iter++) {
            CompoundTag root = randomCompound(rng, 0);
            String pathStr = randomModifyPath(rng);
            NbtPathArgument.NbtPath vanillaPath;
            try {
                vanillaPath = pathArg.parse(new StringReader(pathStr));
            } catch (CommandSyntaxException e) {
                continue;
            }
            CompiledPath compiled = compilePath(pathStr);
            assertNotNull(compiled, "NbtPathPackratGrammar failed to compile Vanilla-valid path: [" + pathStr + "]");

            StorageOpKind op = ops[rng.nextInt(ops.length)];
            Tag value = (op == StorageOpKind.MERGE) ? randomCompound(rng, 1) : randomTag(rng, 1);
            int insertIdx = switch (rng.nextInt(6)) {
                case 0 -> 0;
                case 1 -> 1;
                case 2 -> -1;
                case 3 -> -2;
                case 4 -> 5;
                default -> -5;
            };

            CompoundTag vanWork = root.copy();
            CompoundTag jitWork = root.copy();

            boolean expectedChanged = applyVanillaModify(vanWork, vanillaPath, op, value.copy(), insertIdx);
            boolean actualChanged = NbtRuntimeOps.modifyMcTagPath(jitWork, compiled, op, value.copy(), insertIdx);

            assertEquals(expectedChanged, actualChanged,
                    "modifyMcTagPath changed-flag mismatch on iter=" + iter + " op=" + op + " idx=" + insertIdx
                            + " path=[" + pathStr + "] val=" + value + "\norig=" + root
                            + "\nvan =" + vanWork + "\njit =" + jitWork);
            if (expectedChanged) {
                assertEquals(vanWork, jitWork,
                        "modifyMcTagPath post-state mismatch on iter=" + iter + " op=" + op + " idx=" + insertIdx
                                + " path=[" + pathStr + "] val=" + value + "\norig=" + root
                                + "\nvan =" + vanWork + "\njit =" + jitWork);
            } else if (!pathStr.contains("[]") && !pathStr.contains("{")) {
                // Simple paths mutate storage root in-place without pre-copying, so a failed modify MUST leave root untouched!
                assertEquals(root, jitWork,
                        "modifyMcTagPath leaked partial mutation on failed simple path iter=" + iter
                                + " op=" + op + " idx=" + insertIdx + " path=[" + pathStr + "] val=" + value);
            }
        }
    }

    @Test
    void mergeAndDetectChangeMatchesVanillaMergeAcross1000CasesIncludingSelfAlias() {
        Random rng = new Random(0x5EED_121A_0004L);
        for (int iter = 0; iter < 1000; iter++) {
            CompoundTag dst = randomCompound(rng, 0);
            CompoundTag src = (iter % 15 == 0) ? dst : randomCompound(rng, 0);

            CompoundTag vanDst = dst.copy();
            CompoundTag before = vanDst.copy();
            vanDst.merge(src == dst ? vanDst.copy() : src.copy());
            boolean expectedChanged = !vanDst.equals(before);

            CompoundTag jitDst = dst.copy();
            boolean actualChanged = NbtRuntimeOps.mergeAndDetectChange(jitDst, src == dst ? jitDst : src.copy());

            assertEquals(expectedChanged, actualChanged,
                    "mergeAndDetectChange changed mismatch on iter=" + iter + " selfAlias=" + (src == dst));
            assertEquals(vanDst, jitDst,
                    "mergeAndDetectChange result mismatch on iter=" + iter + " selfAlias=" + (src == dst));
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean applyVanillaModify(
            CompoundTag root,
            NbtPathArgument.NbtPath path,
            StorageOpKind op,
            Tag value,
            int insertIdx
    ) {
        try {
            return switch (op) {
                case SET -> {
                    CompoundTag before = root.copy();
                    // Vanilla DataCommands.set: path.set(root, value) returns changed count
                    int res = path.set(root, value.copy());
                    // Vanilla NbtPath.set returns count of modified slots (0 if identical in 1.21.5+ or non-zero if written)
                    // Compare using NbtPath.set > 0 OR tree changed to verify exact Vanilla DataCommands contract:
                    yield res > 0 && !root.equals(before) ? true : (res > 0);
                }
                case MERGE -> {
                    if (!(value instanceof CompoundTag srcCmp)) yield false;
                    List<Tag> targets = path.getOrCreate(root, CompoundTag::new);
                    int changed = 0;
                    for (Tag t : targets) {
                        if (!(t instanceof CompoundTag dstCmp)) {
                            yield false;
                        }
                        CompoundTag before = dstCmp.copy();
                        dstCmp.merge(srcCmp);
                        if (!dstCmp.equals(before)) changed++;
                    }
                    yield changed > 0;
                }
                case APPEND -> applyVanillaInsert(root, path, value, -1);
                case PREPEND -> applyVanillaInsert(root, path, value, 0);
                case INSERT -> applyVanillaInsert(root, path, value, insertIdx);
                default -> false;
            };
        } catch (CommandSyntaxException | UnsupportedOperationException e) {
            return false;
        }
    }

    @SuppressWarnings("rawtypes")
    private static boolean applyVanillaInsert(
            CompoundTag root, NbtPathArgument.NbtPath path, Tag value, int rawIndex
    ) throws CommandSyntaxException {
        List<Tag> targets = path.getOrCreate(root, ListTag::new);
        int changed = 0;
        for (Tag target : targets) {
            if (!(target instanceof CollectionTag col)) {
                return false;
            }
            int size = col.size();
            int idx = rawIndex < 0 ? size + rawIndex + 1 : rawIndex;
            if (idx < 0 || idx > size) {
                return false;
            }
            if (col.addTag(idx, value.copy())) {
                changed++;
            }
        }
        return changed > 0;
    }

    private static final Grammar<TrackingStringReader, NbtPathPackratGrammar.ParsedNbtPath> PATH_GRAMMAR =
            NbtPathPackratGrammar.createGrammar(McSnbtHostOps.INSTANCE);

    private static CompiledPath compilePath(String pathStr) {
        NbtPathPackratGrammar.ParsedNbtPath res =
                PATH_GRAMMAR.parse(new IncrementalParseState<>(new TrackingStringReader(pathStr)));
        return res != null ? res.toCompiledPath() : null;
    }

    private static final String[] KEYS = {"a", "b", "c", "arr", "sub", "id", "x", "ba", "ia", "la"};

    private static String randomPath(Random rng) {
        return switch (rng.nextInt(14)) {
            case 0 -> KEYS[rng.nextInt(KEYS.length)];
            case 1 -> KEYS[rng.nextInt(KEYS.length)] + "." + KEYS[rng.nextInt(KEYS.length)];
            case 2 -> "sub.a.b";
            case 3 -> "arr[" + (rng.nextInt(7) - 3) + "]";
            case 4 -> "arr[]";
            case 5 -> "arr[].id";
            case 6 -> "arr[{id:" + rng.nextInt(3) + "}]";
            case 7 -> "arr[{id:" + rng.nextInt(3) + "}].x";
            case 8 -> "ba[" + (rng.nextInt(5) - 2) + "]";
            case 9 -> "ia[" + (rng.nextInt(5) - 2) + "]";
            case 10 -> "la[" + (rng.nextInt(5) - 2) + "]";
            case 11 -> "{id:" + rng.nextInt(3) + "}.a";
            case 12 -> "sub.arr[" + (rng.nextInt(5) - 2) + "]";
            default -> "missing_k.nested[0]";
        };
    }

    private static String randomModifyPath(Random rng) {
        return switch (rng.nextInt(11)) {
            case 0 -> KEYS[rng.nextInt(5)];
            case 1 -> "sub." + KEYS[rng.nextInt(5)];
            case 2 -> "sub.deep.leaf";
            case 3 -> "arr[" + (rng.nextInt(5) - 2) + "]";
            case 4 -> "arr";
            case 5 -> "arr[]";
            case 6 -> "arr[{id:" + rng.nextInt(3) + "}].x";
            case 7 -> "ba";
            case 8 -> "ia";
            case 9 -> "la";
            default -> "sub.arr";
        };
    }

    private static CompoundTag randomCompound(Random rng, int depth) {
        CompoundTag c = new CompoundTag();
        if (depth == 0) {
            c.putInt("id", rng.nextInt(3));
            if (rng.nextBoolean()) c.put("sub", randomCompound(rng, 1));
            if (rng.nextBoolean()) c.put("arr", randomList(rng, 1));
            if (rng.nextInt(3) == 0) c.putByteArray("ba", new byte[]{1, -2, 3});
            if (rng.nextInt(3) == 0) c.putIntArray("ia", new int[]{10, -20, 30});
            if (rng.nextInt(3) == 0) c.putLongArray("la", new long[]{100L, -200L});
        }
        int n = rng.nextInt(depth >= 2 ? 2 : 4);
        for (int i = 0; i < n; i++) {
            String k = KEYS[rng.nextInt(7)];
            if (!c.contains(k)) {
                c.put(k, randomTag(rng, depth + 1));
            }
        }
        return c;
    }

    private static ListTag randomList(Random rng, int depth) {
        ListTag list = new ListTag();
        int mode = rng.nextInt(4);
        int len = rng.nextInt(4);
        for (int i = 0; i < len; i++) {
            switch (mode) {
                case 0 -> list.add(IntTag.valueOf(rng.nextInt(10) - 3));
                case 1 -> {
                    CompoundTag elem = new CompoundTag();
                    elem.putInt("id", rng.nextInt(3));
                    elem.putInt("x", rng.nextInt(100));
                    list.add(elem);
                }
                case 2 -> list.add(StringTag.valueOf("s" + rng.nextInt(4)));
                default -> {
                    //? if >=1.21.5 {
                    // Heterogeneous lists are valid in MC 1.21.5+!
                    list.add(i % 2 == 0 ? IntTag.valueOf(i) : StringTag.valueOf("h" + i));
                    //? } else {
                    //list.add(DoubleTag.valueOf(i * 0.5));
                    //? }
                }
            }
        }
        return list;
    }

    private static Tag randomTag(Random rng, int depth) {
        if (depth >= 2) {
            return switch (rng.nextInt(7)) {
                case 0 -> ByteTag.valueOf((byte) (rng.nextInt(5) - 2));
                case 1 -> ShortTag.valueOf((short) (rng.nextInt(100) - 50));
                case 2 -> IntTag.valueOf(rng.nextInt(200) - 100);
                case 3 -> LongTag.valueOf(rng.nextInt(1000) - 500);
                case 4 -> FloatTag.valueOf(rng.nextBoolean() ? -0.0f : (rng.nextInt(20) - 10) * 0.25f);
                case 5 -> DoubleTag.valueOf(rng.nextBoolean() ? -0.0d : (rng.nextInt(20) - 10) * 0.125d);
                default -> StringTag.valueOf(rng.nextBoolean() ? "val_" + rng.nextInt(5) : "");
            };
        }
        return switch (rng.nextInt(5)) {
            case 0 -> randomCompound(rng, depth + 1);
            case 1 -> randomList(rng, depth + 1);
            case 2 -> IntTag.valueOf(rng.nextInt(50) - 25);
            case 3 -> StringTag.valueOf("str_" + rng.nextInt(6));
            default -> DoubleTag.valueOf((rng.nextInt(20) - 10) * 0.5);
        };
    }
}
