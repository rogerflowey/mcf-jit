package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.NbtPathChain;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.RotExpr;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * Type-erased parameterized Brigadier {@link ContextChain} blueprint built from a stabilized
 * {@link SpineStageView} suffix (1 leaf stage OR a multi-stage modifier+leaf suffix).
 * <p>
 * Enables Tier-4 Parse-ASM ↔ IR-ASM fusion to bridge <b>100% of Vanilla and third-party modded
 * commands</b> seamlessly:
 * <ul>
 *   <li>All static arguments are pre-materialized once into immutable {@link ParsedArgument}s and
 *       shared by reference at runtime (zero re-parsing).</li>
 *   <li>All dynamic arguments are populated directly from Phase-1's {@code holeValuesOut[]} array
 *       (pre-parsed Brigadier objects, unboxed coordinate/rotation axes, partial SNBT templates, or
 *       1-entry-cached text selectors) — zero command-line string assembly and zero Brigadier tree walk!</li>
 *   <li>All enclosing {@code execute as/at/if/unless/store/positioned/rotated/...} stages still
 *       execute as 100% native compiled Orthogonal IR v2 bytecode.</li>
 * </ul>
 *
 * @param <S> Brigadier command source type
 */
public final class ParameterizedChainBlueprint<S> {

    private final StageBlueprint<S>[] stages;
    private final String sampleInput;
    private final String trimmedSampleInput;

    @SuppressWarnings("unchecked")
    private ParameterizedChainBlueprint(
            List<StageBlueprint<S>> stages,
            String sampleInput,
            String trimmedSampleInput
    ) {
        this.stages = stages.toArray(StageBlueprint[]::new);
        this.sampleInput = sampleInput;
        this.trimmedSampleInput = trimmedSampleInput;
    }

    /**
     * Attempts to build a sound {@link ParameterizedChainBlueprint} from a contiguous non-empty
     * suffix of {@link SpineStageView}s. Returns {@code null} if any required Brigadier metadata or
     * argument binding is missing (fail closed).
     */
    public static <S> ParameterizedChainBlueprint<S> tryCreate(List<SpineStageView<S>> suffixStages) {
        return tryCreate(suffixStages, null);
    }

    /**
     * Same as {@link #tryCreate(List)}, additionally recording any {@code TextReparseHoleSlot} hole
     * indices into {@code promotedDirectHoleIndicesOut} so Phase 1 can promote them to
     * {@code PARSED_VALUE} and eliminate double parsing completely.
     */
    public static <S> ParameterizedChainBlueprint<S> tryCreate(
            List<SpineStageView<S>> suffixStages,
            Set<Integer> promotedDirectHoleIndicesOut
    ) {
        if (suffixStages == null || suffixStages.isEmpty()) {
            return null;
        }
        SpineStageView<S> last = suffixStages.getLast();
        if (last.command() == null) {
            return null;
        }
        String sampleInput = suffixStages.getFirst().sampleExpandedInput();
        if (sampleInput == null) {
            return null;
        }
        int suffixStart = suffixStages.getFirst().stageRange().getStart();
        int suffixEnd = last.stageRange().getEnd();
        String trimmedSuffix = (suffixStart >= 0 && suffixEnd <= sampleInput.length() && suffixStart <= suffixEnd)
                ? sampleInput.substring(suffixStart, suffixEnd).trim()
                : sampleInput.trim();
        if (trimmedSuffix.startsWith("/")) {
            trimmedSuffix = trimmedSuffix.substring(1).trim();
        }

        List<StageBlueprint<S>> built = new ArrayList<>(suffixStages.size());
        for (int i = 0, n = suffixStages.size(); i < n; i++) {
            SpineStageView<S> sv = suffixStages.get(i);
            if (sv.rootNode() == null || sv.nodes().isEmpty()) {
                return null;
            }
            StageBlueprint<S> sb = StageBlueprint.tryCreate(sv, promotedDirectHoleIndicesOut);
            if (sb == null) {
                return null;
            }
            built.add(sb);
        }
        return new ParameterizedChainBlueprint<>(built, sampleInput, trimmedSuffix);
    }

    public String sampleInput() {
        return sampleInput;
    }

    public String trimmedSampleInput() {
        return trimmedSampleInput;
    }

    public int stageCount() {
        return stages.length;
    }

    /**
     * Returns {@code true} iff this blueprint consists of a single executable leaf stage with a
     * non-null {@link Command} and no redirect modifier (eligible for Phase-C direct-leaf dispatch
     * without allocating a {@link ContextChain} or queueing on {@code ExecutionContext}).
     */
    public boolean isSingleExecuteStage() {
        return stages.length == 1 && stages[0].command != null && stages[0].redirectModifier == null;
    }

    /**
     * Returns the single executable stage's {@link Command} when {@link #isSingleExecuteStage()}
     * is {@code true}, else {@code null}.
     */
    public Command<S> singleStageCommand() {
        return isSingleExecuteStage() ? stages[0].command : null;
    }

    /**
     * Instantiates ONLY the single executable leaf {@link CommandContext} (skipping
     * {@code new ContextChain<>(List.of(), execCtx)} allocation) when
     * {@link #isSingleExecuteStage()} is {@code true}. Returns {@code null} if this blueprint is
     * multi-stage or if any dynamic slot fails materialization.
     */
    public CommandContext<S> instantiateLeafContext(S source, Object[] holeValues, McArgUnpacker unpacker) {
        if (!isSingleExecuteStage()) {
            return null;
        }
        return stages[0].buildContext(source, sampleInput, holeValues, unpacker, null);
    }

    /**
     * Instantiates a live Brigadier {@link ContextChain} directly from Phase-1's extracted
     * {@code holeValues} array with zero command-line re-parsing. Returns {@code null} if any
     * dynamic slot fails materialization.
     */
    @SuppressWarnings("unchecked")
    public ContextChain<S> instantiate(S source, Object[] holeValues, McArgUnpacker unpacker) {
        int count = stages.length;
        CommandContext<S> execCtx = stages[count - 1].buildContext(source, sampleInput, holeValues, unpacker, null);
        if (execCtx == null) {
            return null;
        }
        if (count == 1) {
            return new ContextChain<>(List.of(), execCtx);
        }
        CommandContext<S>[] modifiers = new CommandContext[count - 1];
        CommandContext<S> child = execCtx;
        for (int i = count - 2; i >= 0; i--) {
            CommandContext<S> modCtx = stages[i].buildContext(source, sampleInput, holeValues, unpacker, child);
            if (modCtx == null) {
                return null;
            }
            modifiers[i] = modCtx;
            child = modCtx;
        }
        return new ContextChain<>(Arrays.asList(modifiers), execCtx);
    }

    // =========================================================================
    // Per-Stage Blueprint & Pre-Compiled Dynamic Slot Assemblers
    // =========================================================================

    private static final class StageBlueprint<S> {
        final CommandNode<S> rootNode;
        final List<ParsedCommandNode<S>> nodes;
        final StringRange stageRange;
        final Command<S> command;
        final RedirectModifier<S> redirectModifier;
        final boolean forks;
        final Map<String, ParsedArgument<S, ?>> staticParsedArgs;
        final DynamicSlotAssembler<S>[] dynamicAssemblers;
        final String[] dynArgNames;

        @SuppressWarnings("unchecked")
        private StageBlueprint(
                CommandNode<S> rootNode,
                List<ParsedCommandNode<S>> nodes,
                StringRange stageRange,
                Command<S> command,
                RedirectModifier<S> redirectModifier,
                boolean forks,
                Map<String, ParsedArgument<S, ?>> staticParsedArgs,
                List<DynamicSlotAssembler<S>> dynamicAssemblers
        ) {
            this.rootNode = rootNode;
            this.nodes = nodes;
            this.stageRange = stageRange;
            this.command = command;
            this.redirectModifier = redirectModifier;
            this.forks = forks;
            this.staticParsedArgs = staticParsedArgs.isEmpty() ? Map.of() : Map.copyOf(staticParsedArgs);
            this.dynamicAssemblers = dynamicAssemblers.toArray(DynamicSlotAssembler[]::new);
            String[] names = new String[this.dynamicAssemblers.length];
            for (int i = 0; i < names.length; i++) {
                names[i] = this.dynamicAssemblers[i].argName();
            }
            this.dynArgNames = names;
        }

        static <S> StageBlueprint<S> tryCreate(
                SpineStageView<S> sv,
                Set<Integer> promotedDirectHoleIndicesOut
        ) {
            Map<String, ParsedArgument<S, ?>> staticArgs = new LinkedHashMap<>();
            List<DynamicSlotAssembler<S>> dynAssemblers = new ArrayList<>();

            for (ParsedCommandNode<S> pn : sv.nodes()) {
                if (!(pn.getNode() instanceof ArgumentCommandNode<S, ?> argNode)) {
                    continue;
                }
                String argName = argNode.getName();
                if (sv.isStaticArg(argName)) {
                    Object val = sv.staticArgValue(argName); // already unwraps NULL_PARSED_VALUE -> null
                    staticArgs.put(argName, new ParsedArgument<>(
                            pn.getRange().getStart(), pn.getRange().getEnd(), val));
                    continue;
                }
                SpineStageView.DynamicArgSlot slot = sv.dynamicArgSlot(argName);
                if (slot == null) {
                    return null;
                }
                if (promotedDirectHoleIndicesOut != null && slot instanceof SpineStageView.TextReparseHoleSlot ts) {
                    promotedDirectHoleIndicesOut.add(ts.holeIndex());
                }
                DynamicSlotAssembler<S> asm = compileSlot(slot);
                if (asm == null) {
                    return null;
                }
                dynAssemblers.add(asm);
            }

            return new StageBlueprint<>(
                    sv.rootNode(),
                    sv.nodes(),
                    sv.stageRange(),
                    sv.command(),
                    sv.redirectModifier(),
                    sv.forks(),
                    staticArgs,
                    dynAssemblers
            );
        }

        @SuppressWarnings("unchecked")
        CommandContext<S> buildContext(
                S source,
                String input,
                Object[] holeValues,
                McArgUnpacker unpacker,
                CommandContext<S> child
        ) {
            Map<String, ParsedArgument<S, ?>> argsMap;
            int dynCount = dynamicAssemblers.length;
            if (dynCount == 0) {
                argsMap = staticParsedArgs;
            } else {
                ParsedArgument<S, ?>[] dynArgs = new ParsedArgument[dynCount];
                for (int i = 0; i < dynCount; i++) {
                    DynamicSlotAssembler<S> asm = dynamicAssemblers[i];
                    Object val = asm.assemble(source, holeValues, unpacker);
                    if (val == null) {
                        return null;
                    }
                    Object unwrapped = OpaqueArgumentRule.unwrapNullSentinel(val);
                    dynArgs[i] = new ParsedArgument<>(
                            asm.sampleRange().getStart(), asm.sampleRange().getEnd(), unwrapped);
                }
                argsMap = new MergedArgsMap<>(staticParsedArgs, dynArgNames, dynArgs);
            }

            return new CommandContext<>(
                    source,
                    input,
                    argsMap,
                    command,
                    rootNode,
                    nodes,
                    stageRange,
                    child,
                    redirectModifier,
                    forks
            );
        }
    }

    /**
     * Zero-HashMap-allocation {@link Map} overlaying a tiny dynamic array ({@code dynNames}/{@code dynArgs})
     * over an immutable pre-built {@code staticArgs} map shared across invocations.
     */
    private static final class MergedArgsMap<S> extends AbstractMap<String, ParsedArgument<S, ?>> {
        private final Map<String, ParsedArgument<S, ?>> staticArgs;
        private final String[] dynNames;
        private final ParsedArgument<S, ?>[] dynArgs;

        MergedArgsMap(
                Map<String, ParsedArgument<S, ?>> staticArgs,
                String[] dynNames,
                ParsedArgument<S, ?>[] dynArgs
        ) {
            this.staticArgs = staticArgs;
            this.dynNames = dynNames;
            this.dynArgs = dynArgs;
        }

        @Override
        public ParsedArgument<S, ?> get(Object key) {
            if (key instanceof String s) {
                String[] names = this.dynNames;
                for (int i = 0, n = names.length; i < n; i++) {
                    String dn = names[i];
                    if (dn == s || dn.equals(s)) {
                        return dynArgs[i];
                    }
                }
            }
            return staticArgs.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            if (key instanceof String s) {
                String[] names = this.dynNames;
                for (int i = 0, n = names.length; i < n; i++) {
                    String dn = names[i];
                    if (dn == s || dn.equals(s)) {
                        return true;
                    }
                }
            }
            return staticArgs.containsKey(key);
        }

        @Override
        public int size() {
            return staticArgs.size() + dynNames.length;
        }

        @Override
        public Set<Entry<String, ParsedArgument<S, ?>>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<String, ParsedArgument<S, ?>>> iterator() {
                    Iterator<Entry<String, ParsedArgument<S, ?>>> staticIt = staticArgs.entrySet().iterator();
                    return new Iterator<>() {
                        int dynIdx = 0;

                        @Override
                        public boolean hasNext() {
                            return dynIdx < dynNames.length || staticIt.hasNext();
                        }

                        @Override
                        public Entry<String, ParsedArgument<S, ?>> next() {
                            if (dynIdx < dynNames.length) {
                                int i = dynIdx++;
                                return new SimpleImmutableEntry<>(dynNames[i], dynArgs[i]);
                            }
                            if (staticIt.hasNext()) {
                                return staticIt.next();
                            }
                            throw new NoSuchElementException();
                        }
                    };
                }

                @Override
                public int size() {
                    return MergedArgsMap.this.size();
                }
            };
        }
    }

    private sealed interface DynamicSlotAssembler<S> permits
            DirectAssembler,
            TextReparseAssembler,
            CoordAssembler,
            RotAssembler,
            NbtAssembler,
            ResourceIdAssembler,
            ScoreRangeAssembler,
            DoubleRangeAssembler,
            NbtPathAssembler,
            DynamicSelectorAssembler {
        String argName();
        StringRange sampleRange();
        /** Returns assembled Brigadier argument object (or {@link OpaqueArgumentRule#NULL_PARSED_VALUE}); {@code null} signals failure. */
        Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker);
    }

    private static final class DirectAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final int holeIndex;

        DirectAssembler(String argName, StringRange sampleRange, int holeIndex) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.holeIndex = holeIndex;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            if (holeValues == null || holeIndex < 0 || holeIndex >= holeValues.length) {
                return null;
            }
            return holeValues[holeIndex];
        }
    }

    private static final class TextReparseAssembler<S> implements DynamicSlotAssembler<S> {
        private record CacheEntry(String text, Object parsed) {}

        private final String argName;
        private final StringRange sampleRange;
        private final int holeIndex;
        private final ArgumentType<?> argType;
        private volatile CacheEntry cache;

        TextReparseAssembler(String argName, StringRange sampleRange, int holeIndex, ArgumentType<?> argType) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.holeIndex = holeIndex;
            this.argType = argType;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            if (holeValues == null || holeIndex < 0 || holeIndex >= holeValues.length) {
                return null;
            }
            Object raw = holeValues[holeIndex];
            if (raw == null) {
                return null;
            }
            // Fast zero-double-parse path: Phase 1 already promoted this hole to PARSED_VALUE and
            // supplied the exact Brigadier object (e.g. EntitySelector / ScoreHolderArgument.Result)!
            if (!(raw instanceof String text)) {
                return raw;
            }
            CacheEntry c = cache;
            if (c != null && text.equals(c.text())) {
                return c.parsed();
            }
            try {
                StringReader reader = new StringReader(text);
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) {
                    return null;
                }
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                cache = new CacheEntry(text, stored);
                return stored;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }
    }

    private static final class CoordAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final boolean local;
        private final boolean relX, relY, relZ;
        private final double staticX, staticY, staticZ;
        private final int holeX, holeY, holeZ;

        CoordAssembler(
                String argName,
                StringRange sampleRange,
                boolean local,
                boolean relX, double staticX, int holeX,
                boolean relY, double staticY, int holeY,
                boolean relZ, double staticZ, int holeZ
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.local = local;
            this.relX = relX; this.staticX = staticX; this.holeX = holeX;
            this.relY = relY; this.staticY = staticY; this.holeY = holeY;
            this.relZ = relZ; this.staticZ = staticZ; this.holeZ = holeZ;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            if (unpacker == null) return null;
            Double vx = resolveDoubleAxis(holeX, staticX, holeValues);
            if (vx == null) return null;
            Double vy = resolveDoubleAxis(holeY, staticY, holeValues);
            if (vy == null) return null;
            Double vz = resolveDoubleAxis(holeZ, staticZ, holeValues);
            if (vz == null) return null;
            return unpacker.makeVec3Coordinates(vx, relX, vy, relY, vz, relZ, local);
        }

        private static Double resolveDoubleAxis(int holeIdx, double staticVal, Object[] holeValues) {
            if (holeIdx < 0) return staticVal;
            if (holeValues == null || holeIdx >= holeValues.length) return null;
            return (holeValues[holeIdx] instanceof Number n) ? n.doubleValue() : null;
        }
    }

    private static final class RotAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final boolean relYaw, relPitch;
        private final float staticYaw, staticPitch;
        private final int holeYaw, holePitch;

        RotAssembler(
                String argName,
                StringRange sampleRange,
                boolean relYaw, float staticYaw, int holeYaw,
                boolean relPitch, float staticPitch, int holePitch
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.relYaw = relYaw; this.staticYaw = staticYaw; this.holeYaw = holeYaw;
            this.relPitch = relPitch; this.staticPitch = staticPitch; this.holePitch = holePitch;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            if (unpacker == null) return null;
            Float vy = resolveFloatAxis(holeYaw, staticYaw, holeValues);
            if (vy == null) return null;
            Float vp = resolveFloatAxis(holePitch, staticPitch, holeValues);
            if (vp == null) return null;
            return unpacker.makeRotation(vy, relYaw, vp, relPitch);
        }

        private static Float resolveFloatAxis(int holeIdx, float staticVal, Object[] holeValues) {
            if (holeIdx < 0) return staticVal;
            if (holeValues == null || holeIdx >= holeValues.length) return null;
            return (holeValues[holeIdx] instanceof Number n) ? n.floatValue() : null;
        }
    }

    private sealed interface CompiledNbt permits
            NbtLitNode, NbtParamNode, NbtCompoundNode, NbtListNode, NbtTypedArrayNode {
        NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker);
    }

    private record NbtLitNode(NbtValue value) implements CompiledNbt {
        @Override public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) { return value; }
    }

    private record NbtParamNode(int holeIndex) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            if (holeValues == null || holeIndex < 0 || holeIndex >= holeValues.length) return null;
            Object raw = holeValues[holeIndex];
            if (raw == null) return null;
            if (raw instanceof NbtValue nv) return nv;
            return unpacker != null ? unpacker.unpackNbtTag(raw) : null;
        }
    }

    private record NbtCompoundNode(
            String[] keys,
            CompiledNbt[] vals,
            int[] dynKeyHoles,
            CompiledNbt[] dynVals
    ) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            Map<String, NbtValue> map = new LinkedHashMap<>(Math.max(4, (keys.length + dynKeyHoles.length) * 2));
            for (int i = 0; i < keys.length; i++) {
                NbtValue v = vals[i].evalToIr(holeValues, unpacker);
                if (v == null) return null;
                map.put(keys[i], v);
            }
            for (int i = 0; i < dynKeyHoles.length; i++) {
                int kh = dynKeyHoles[i];
                if (holeValues == null || kh < 0 || kh >= holeValues.length || holeValues[kh] == null) return null;
                Object rawK = holeValues[kh];
                String k = (rawK instanceof String s) ? s : (unpacker != null ? unpacker.stringifyVanillaTag(rawK) : String.valueOf(rawK));
                if (k == null) return null;
                NbtValue v = dynVals[i].evalToIr(holeValues, unpacker);
                if (v == null) return null;
                map.put(k, v);
            }
            return new NbtValue.NbtCompound(map);
        }
    }

    private record NbtListNode(CompiledNbt[] elems) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            List<NbtValue> list = new ArrayList<>(elems.length);
            for (int i = 0; i < elems.length; i++) {
                NbtValue v = elems[i].evalToIr(holeValues, unpacker);
                if (v == null) return null;
                list.add(v);
            }
            return new NbtValue.NbtList(list);
        }
    }

    private record NbtTypedArrayNode(char kind, CompiledNbt[] elems) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            List<NbtValue> vals = new ArrayList<>(elems.length);
            for (int i = 0; i < elems.length; i++) {
                NbtValue v = elems[i].evalToIr(holeValues, unpacker);
                if (v == null || !v.isNumeric()) return null;
                vals.add(v);
            }
            return switch (kind) {
                case 'B' -> {
                    byte[] arr = new byte[vals.size()];
                    for (int i = 0; i < vals.size(); i++) {
                        int iv = vals.get(i).asInt();
                        if (iv < Byte.MIN_VALUE || iv > Byte.MAX_VALUE) yield null;
                        arr[i] = (byte) iv;
                    }
                    yield NbtValue.NbtList.byteArray(arr);
                }
                case 'I' -> {
                    int[] arr = new int[vals.size()];
                    for (int i = 0; i < vals.size(); i++) arr[i] = vals.get(i).asInt();
                    yield new NbtValue.NbtIntArray(arr);
                }
                case 'L' -> {
                    long[] arr = new long[vals.size()];
                    for (int i = 0; i < vals.size(); i++) arr[i] = vals.get(i).asLong();
                    yield NbtValue.NbtList.longArray(arr);
                }
                default -> null;
            };
        }
    }

    private static final class NbtAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final CompiledNbt expr;
        private final boolean compoundOnly;

        NbtAssembler(String argName, StringRange sampleRange, CompiledNbt expr, boolean compoundOnly) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.expr = expr;
            this.compoundOnly = compoundOnly;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            // Fast pass-through when root is a single MacroParam already holding a live Vanilla Tag
            if (expr instanceof NbtParamNode pn) {
                if (holeValues == null || pn.holeIndex() < 0 || pn.holeIndex() >= holeValues.length) {
                    return null;
                }
                Object raw = holeValues[pn.holeIndex()];
                if (raw == null) return null;
                if (raw instanceof NbtValue nv) {
                    if (compoundOnly && !(nv instanceof NbtValue.NbtCompound)) return null;
                    return unpacker != null ? unpacker.packNbtValue(nv) : nv;
                }
                // Already a Vanilla Tag (defensively copied by Phase-1 extractNbtValueHole)
                return raw;
            }
            NbtValue nv = expr.evalToIr(holeValues, unpacker);
            if (nv == null) return null;
            if (compoundOnly && !(nv instanceof NbtValue.NbtCompound)) return null;
            return unpacker != null ? unpacker.packNbtValue(nv) : nv;
        }
    }

    private static <S> DynamicSlotAssembler<S> compileSlot(SpineStageView.DynamicArgSlot slot) {
        if (slot instanceof SpineStageView.DirectHoleSlot ds) {
            return new DirectAssembler<>(ds.argName(), ds.sampleRange(), ds.holeIndex());
        }
        if (slot instanceof SpineStageView.TextReparseHoleSlot ts) {
            return new TextReparseAssembler<>(ts.argName(), ts.sampleRange(), ts.holeIndex(), ts.argType());
        }
        if (slot instanceof SpineStageView.CoordHoleSlot cs) {
            CoordExpr ce = cs.coordExpr();
            int hx = ce.x().isMacro() ? parseHoleIndex(ce.x().macroParam()) : -1;
            int hy = ce.y().isMacro() ? parseHoleIndex(ce.y().macroParam()) : -1;
            int hz = ce.z().isMacro() ? parseHoleIndex(ce.z().macroParam()) : -1;
            if ((ce.x().isMacro() && hx < 0) || (ce.y().isMacro() && hy < 0) || (ce.z().isMacro() && hz < 0)) {
                return null;
            }
            return new CoordAssembler<>(
                    cs.argName(), cs.sampleRange(), ce.isPureLocal(),
                    ce.x().kind() == CoordExpr.CoordKind.RELATIVE, ce.x().value(), hx,
                    ce.y().kind() == CoordExpr.CoordKind.RELATIVE, ce.y().value(), hy,
                    ce.z().kind() == CoordExpr.CoordKind.RELATIVE, ce.z().value(), hz
            );
        }
        if (slot instanceof SpineStageView.RotHoleSlot rs) {
            RotExpr re = rs.rotExpr();
            int hy = re.yaw().isMacro() ? parseHoleIndex(re.yaw().macroParam()) : -1;
            int hp = re.pitch().isMacro() ? parseHoleIndex(re.pitch().macroParam()) : -1;
            if ((re.yaw().isMacro() && hy < 0) || (re.pitch().isMacro() && hp < 0)) {
                return null;
            }
            return new RotAssembler<>(
                    rs.argName(), rs.sampleRange(),
                    re.yaw().relative(), re.yaw().value(), hy,
                    re.pitch().relative(), re.pitch().value(), hp
            );
        }
        if (slot instanceof SpineStageView.NbtHoleSlot ns) {
            CompiledNbt compiled = compileNbtExpr(ns.nbtExpr());
            if (compiled == null) {
                return null;
            }
            return new NbtAssembler<>(ns.argName(), ns.sampleRange(), compiled, ns.compoundOnly());
        }
        if (slot instanceof SpineStageView.DynamicResourceIdSlot rs) {
            String staticNs = (rs.nsExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
            int nsHole = (rs.nsExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            String staticPath = (rs.pathExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
            int pathHole = (rs.pathExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            if ((staticNs == null && nsHole < 0) || (staticPath == null && pathHole < 0)) {
                return null;
            }
            return new ResourceIdAssembler<>(
                    rs.argName(), rs.sampleRange(), staticNs, nsHole, staticPath, pathHole, rs.isTag(), rs.argType());
        }
        if (slot instanceof SpineStageView.DynamicScoreRangeSlot srs) {
            Integer staticMin = (srs.hasMin() && srs.minExpr() instanceof Expr.Const c) ? c.asInt() : null;
            int minHole = (srs.hasMin() && srs.minExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            Integer staticMax = (srs.hasMax() && srs.maxExpr() instanceof Expr.Const c) ? c.asInt() : null;
            int maxHole = (srs.hasMax() && srs.maxExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            if ((srs.hasMin() && staticMin == null && minHole < 0)
                    || (srs.hasMax() && staticMax == null && maxHole < 0)) {
                return null;
            }
            return new ScoreRangeAssembler<>(
                    srs.argName(), srs.sampleRange(),
                    srs.hasMin(), staticMin, minHole,
                    srs.hasMax(), staticMax, maxHole,
                    srs.argType());
        }
        if (slot instanceof SpineStageView.DynamicDoubleRangeSlot drs) {
            Double staticMin = (drs.hasMin() && drs.minExpr() instanceof Expr.Const c) ? c.asDouble() : null;
            int minHole = (drs.hasMin() && drs.minExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            Double staticMax = (drs.hasMax() && drs.maxExpr() instanceof Expr.Const c) ? c.asDouble() : null;
            int maxHole = (drs.hasMax() && drs.maxExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
            if ((drs.hasMin() && staticMin == null && minHole < 0)
                    || (drs.hasMax() && staticMax == null && maxHole < 0)) {
                return null;
            }
            return new DoubleRangeAssembler<>(
                    drs.argName(), drs.sampleRange(),
                    drs.hasMin(), staticMin, minHole,
                    drs.hasMax(), staticMax, maxHole,
                    drs.argType());
        }
        if (slot instanceof SpineStageView.DynamicNbtPathSlot nps) {
            return NbtPathAssembler.tryCompile(nps);
        }
        if (slot instanceof SpineStageView.DynamicSelectorSlot dss) {
            return DynamicSelectorAssembler.tryCompile(dss);
        }
        return null;
    }

    private static final class ResourceIdAssembler<S> implements DynamicSlotAssembler<S> {
        private record CacheEntry(String text, Object parsed) {}

        private final String argName;
        private final StringRange sampleRange;
        private final String staticNs;
        private final int nsHole;
        private final String staticPath;
        private final int pathHole;
        private final boolean isTag;
        private final ArgumentType<?> argType;
        private volatile CacheEntry cache;

        ResourceIdAssembler(
                String argName, StringRange sampleRange,
                String staticNs, int nsHole, String staticPath, int pathHole,
                boolean isTag, ArgumentType<?> argType
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.staticNs = staticNs;
            this.nsHole = nsHole;
            this.staticPath = staticPath;
            this.pathHole = pathHole;
            this.isTag = isTag;
            this.argType = argType;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            String ns = staticNs;
            if (ns == null) {
                if (holeValues == null || nsHole < 0 || nsHole >= holeValues.length || !(holeValues[nsHole] instanceof String s)) {
                    return null;
                }
                ns = s;
            }
            String path = staticPath;
            if (path == null) {
                if (holeValues == null || pathHole < 0 || pathHole >= holeValues.length || !(holeValues[pathHole] instanceof String s)) {
                    return null;
                }
                path = s;
            }
            String formatted = (isTag ? "#" : "") + ns + ":" + path;
            CacheEntry c = cache;
            if (c != null && formatted.equals(c.text())) {
                return c.parsed();
            }
            try {
                StringReader reader = new StringReader(formatted);
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) {
                    return null;
                }
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                cache = new CacheEntry(formatted, stored);
                return stored;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }
    }

    private static final class ScoreRangeAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final boolean hasMin;
        private final Integer staticMin;
        private final int minHole;
        private final boolean hasMax;
        private final Integer staticMax;
        private final int maxHole;
        private final ArgumentType<?> argType;

        ScoreRangeAssembler(
                String argName, StringRange sampleRange,
                boolean hasMin, Integer staticMin, int minHole,
                boolean hasMax, Integer staticMax, int maxHole,
                ArgumentType<?> argType
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.hasMin = hasMin;
            this.staticMin = staticMin;
            this.minHole = minHole;
            this.hasMax = hasMax;
            this.staticMax = staticMax;
            this.maxHole = maxHole;
            this.argType = argType;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            Integer lo = null;
            if (hasMin) {
                if (staticMin != null) {
                    lo = staticMin;
                } else {
                    if (holeValues == null || minHole < 0 || minHole >= holeValues.length || !(holeValues[minHole] instanceof Number n)) {
                        return null;
                    }
                    lo = n.intValue();
                }
            }
            Integer hi = null;
            if (hasMax) {
                if (staticMax != null) {
                    hi = staticMax;
                } else {
                    if (holeValues == null || maxHole < 0 || maxHole >= holeValues.length || !(holeValues[maxHole] instanceof Number n)) {
                        return null;
                    }
                    hi = n.intValue();
                }
            }
            if (lo != null && hi != null && lo > hi) {
                return null;
            }
            String formatted = (lo != null && hi != null && lo.equals(hi) && minHole == maxHole && minHole >= 0)
                    ? lo.toString()
                    : (lo == null ? "" : lo.toString()) + ".." + (hi == null ? "" : hi.toString());
            try {
                StringReader reader = new StringReader(formatted);
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) {
                    return null;
                }
                return parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }
    }

    private static final class DoubleRangeAssembler<S> implements DynamicSlotAssembler<S> {
        private final String argName;
        private final StringRange sampleRange;
        private final boolean hasMin;
        private final Double staticMin;
        private final int minHole;
        private final boolean hasMax;
        private final Double staticMax;
        private final int maxHole;
        private final ArgumentType<?> argType;

        DoubleRangeAssembler(
                String argName, StringRange sampleRange,
                boolean hasMin, Double staticMin, int minHole,
                boolean hasMax, Double staticMax, int maxHole,
                ArgumentType<?> argType
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.hasMin = hasMin;
            this.staticMin = staticMin;
            this.minHole = minHole;
            this.hasMax = hasMax;
            this.staticMax = staticMax;
            this.maxHole = maxHole;
            this.argType = argType;
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            Double lo = null;
            if (hasMin) {
                if (staticMin != null) {
                    lo = staticMin;
                } else {
                    if (holeValues == null || minHole < 0 || minHole >= holeValues.length || !(holeValues[minHole] instanceof Number n)) {
                        return null;
                    }
                    lo = n.doubleValue();
                }
            }
            Double hi = null;
            if (hasMax) {
                if (staticMax != null) {
                    hi = staticMax;
                } else {
                    if (holeValues == null || maxHole < 0 || maxHole >= holeValues.length || !(holeValues[maxHole] instanceof Number n)) {
                        return null;
                    }
                    hi = n.doubleValue();
                }
            }
            if ((lo != null && !Double.isFinite(lo)) || (hi != null && !Double.isFinite(hi))) {
                return null;
            }
            if (lo != null && hi != null && lo > hi) {
                return null;
            }
            String formatted = (lo != null && hi != null && lo.equals(hi) && minHole == maxHole && minHole >= 0)
                    ? lo.toString()
                    : (lo == null ? "" : lo.toString()) + ".." + (hi == null ? "" : hi.toString());
            try {
                StringReader reader = new StringReader(formatted);
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) {
                    return null;
                }
                return parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }
    }

    private static final class NbtPathAssembler<S> implements DynamicSlotAssembler<S> {
        private record CompiledSeg(
                int kind,
                NbtPathChain.StaticSegment staticSeg,
                String staticKey,
                int keyHole,
                int indexHole,
                boolean quoted,
                CompiledNbt filter
        ) {}

        private final String argName;
        private final StringRange sampleRange;
        private final CompiledSeg[] segs;
        private final ArgumentType<?> argType;

        private NbtPathAssembler(String argName, StringRange sampleRange, CompiledSeg[] segs, ArgumentType<?> argType) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.segs = segs;
            this.argType = argType;
        }

        static <S> NbtPathAssembler<S> tryCompile(SpineStageView.DynamicNbtPathSlot slot) {
            List<SpineStageView.DynamicNbtPathSlot.SegmentExpr> rawSegs = slot.segments();
            CompiledSeg[] compiled = new CompiledSeg[rawSegs.size()];
            for (int i = 0; i < rawSegs.size(); i++) {
                SpineStageView.DynamicNbtPathSlot.SegmentExpr seg = rawSegs.get(i);
                switch (seg) {
                    case SpineStageView.DynamicNbtPathSlot.StaticSeg ss -> compiled[i] = new CompiledSeg(
                            NbtPathChain.SEG_STATIC, ss.segment().toStaticChainSegment(), null, -1, -1, false, null);
                    case SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk -> {
                        String sk = (fk.keyExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int kh = (fk.keyExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if (sk == null && kh < 0) return null;
                        compiled[i] = new CompiledSeg(NbtPathChain.SEG_FIELD_KEY, null, sk, kh, -1, fk.quoted(), null);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg idx -> {
                        int ih = (idx.indexExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if (ih < 0) return null;
                        compiled[i] = new CompiledSeg(NbtPathChain.SEG_INDEX, null, null, -1, ih, false, null);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicMatchObjectSeg mo -> {
                        String sk = (mo.keyExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int kh = (mo.keyExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        CompiledNbt flt = compileNbtExpr(mo.filterExpr());
                        if ((sk == null && kh < 0) || flt == null) return null;
                        compiled[i] = new CompiledSeg(NbtPathChain.SEG_MATCH_OBJECT, null, sk, kh, -1, mo.quoted(), flt);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicMatchElementSeg me -> {
                        CompiledNbt flt = compileNbtExpr(me.filterExpr());
                        if (flt == null) return null;
                        compiled[i] = new CompiledSeg(NbtPathChain.SEG_MATCH_ELEMENT, null, null, -1, -1, false, flt);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicRootFilterSeg rf -> {
                        CompiledNbt flt = compileNbtExpr(rf.filterExpr());
                        if (flt == null) return null;
                        compiled[i] = new CompiledSeg(NbtPathChain.SEG_ROOT_FILTER, null, null, -1, -1, false, flt);
                    }
                }
            }
            return new NbtPathAssembler<>(slot.argName(), slot.sampleRange(), compiled, slot.argType());
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            NbtPathChain.Node chain = null;
            for (CompiledSeg s : segs) {
                switch (s.kind) {
                    case NbtPathChain.SEG_STATIC -> chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_STATIC, s.staticSeg, null);
                    case NbtPathChain.SEG_FIELD_KEY -> {
                        String k = resolveKey(s, holeValues);
                        if (k == null) return null;
                        chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_FIELD_KEY, k, null);
                    }
                    case NbtPathChain.SEG_INDEX -> {
                        if (holeValues == null || s.indexHole < 0 || s.indexHole >= holeValues.length
                                || !(holeValues[s.indexHole] instanceof Number num)) {
                            return null;
                        }
                        chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_INDEX, num.intValue(), null);
                    }
                    case NbtPathChain.SEG_MATCH_OBJECT -> {
                        String k = resolveKey(s, holeValues);
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (k == null || !(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_MATCH_OBJECT, k, cmp);
                    }
                    case NbtPathChain.SEG_MATCH_ELEMENT -> {
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (!(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_MATCH_ELEMENT, cmp, null);
                    }
                    case NbtPathChain.SEG_ROOT_FILTER -> {
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (!(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        chain = new NbtPathChain.Node(chain, NbtPathChain.SEG_ROOT_FILTER, cmp, null);
                    }
                    default -> {
                        return null;
                    }
                }
            }
            if (unpacker != null) {
                Object spliced = unpacker.buildNbtPath(chain);
                if (spliced != null) {
                    return spliced;
                }
            }
            com.mcfjit.ir.model.CompiledPath cp = NbtPathChain.toCompiledPath(chain);
            if (cp == null) return null;
            try {
                StringReader reader = new StringReader(cp.rawPath());
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) return null;
                return parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }

        private static String resolveKey(CompiledSeg s, Object[] holeValues) {
            if (s.staticKey != null) return s.staticKey;
            if (holeValues == null || s.keyHole < 0 || s.keyHole >= holeValues.length
                    || !(holeValues[s.keyHole] instanceof String str)) {
                return null;
            }
            return str;
        }
    }

    private static final class DynamicSelectorAssembler<S> implements DynamicSlotAssembler<S> {
        private record CacheEntry(String text, Object parsed) {}

        private sealed interface CompiledClause permits
                CTag, CDistance, CType, CName, CLimit, CNbt, CScore, CCoord, CRaw {
            boolean appendTo(StringBuilder sb, Object[] holeValues, McArgUnpacker unpacker);
        }

        private record CTag(String staticVal, int holeIdx, boolean negated) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                String v = staticVal != null ? staticVal : stringHole(hv, holeIdx);
                if (v == null) return false;
                sb.append("tag=").append(negated ? "!" : "").append(v);
                return true;
            }
        }

        private record CDistance(boolean hasMin, Double staticMin, int minHole,
                                 boolean hasMax, Double staticMax, int maxHole) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                Double lo = hasMin ? (staticMin != null ? staticMin : doubleHole(hv, minHole)) : null;
                Double hi = hasMax ? (staticMax != null ? staticMax : doubleHole(hv, maxHole)) : null;
                if ((hasMin && lo == null) || (hasMax && hi == null)) return false;
                if ((lo != null && (lo < 0.0 || !Double.isFinite(lo)))
                        || (hi != null && (hi < 0.0 || !Double.isFinite(hi)))) return false;
                if (lo != null && hi != null && lo > hi) return false;
                sb.append("distance=");
                if (lo != null && hi != null && lo.equals(hi) && minHole == maxHole && minHole >= 0) {
                    sb.append(lo);
                } else {
                    if (lo != null) sb.append(lo);
                    sb.append("..");
                    if (hi != null) sb.append(hi);
                }
                return true;
            }
        }

        private record CType(String staticNs, int nsHole, String staticPath, int pathHole,
                             boolean isTag, boolean negated) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                String ns = staticNs != null ? staticNs : stringHole(hv, nsHole);
                String path = staticPath != null ? staticPath : stringHole(hv, pathHole);
                if (ns == null || path == null) return false;
                sb.append("type=").append(negated ? "!" : "").append(isTag ? "#" : "").append(ns).append(':').append(path);
                return true;
            }
        }

        private record CName(String staticVal, int holeIdx, boolean negated) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                String v = staticVal != null ? staticVal : stringHole(hv, holeIdx);
                if (v == null) return false;
                sb.append("name=").append(negated ? "!" : "");
                appendQuotedName(sb, v);
                return true;
            }
        }

        private record CLimit(int holeIdx) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                Integer v = intHole(hv, holeIdx);
                if (v == null || v < 1) return false;
                sb.append("limit=").append(v);
                return true;
            }
        }

        private record CNbt(CompiledNbt nbt, boolean negated) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                NbtValue nv = nbt.evalToIr(hv, u);
                if (!(nv instanceof NbtValue.NbtCompound cmp)) return false;
                sb.append("nbt=").append(negated ? "!" : "").append(cmp.toSnbt());
                return true;
            }
        }

        private record CScore(String staticObj, int objHole,
                              boolean hasMin, Integer staticMin, int minHole,
                              boolean hasMax, Integer staticMax, int maxHole) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                String obj = staticObj != null ? staticObj : stringHole(hv, objHole);
                if (obj == null || obj.isEmpty()) return false;
                Integer lo = hasMin ? (staticMin != null ? staticMin : intHole(hv, minHole)) : null;
                Integer hi = hasMax ? (staticMax != null ? staticMax : intHole(hv, maxHole)) : null;
                if ((hasMin && lo == null) || (hasMax && hi == null)) return false;
                if (lo != null && hi != null && lo > hi) return false;
                sb.append("scores={").append(obj).append('=');
                if (lo != null && hi != null && lo.equals(hi) && minHole == maxHole && minHole >= 0) {
                    sb.append(lo);
                } else {
                    if (lo != null) sb.append(lo);
                    sb.append("..");
                    if (hi != null) sb.append(hi);
                }
                sb.append('}');
                return true;
            }
        }

        private record CCoord(String axis, int holeIdx) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                Double v = doubleHole(hv, holeIdx);
                if (v == null || !Double.isFinite(v)) return false;
                sb.append(axis).append('=').append(v);
                return true;
            }
        }

        private record CRaw(String optionName, int holeIdx) implements CompiledClause {
            @Override public boolean appendTo(StringBuilder sb, Object[] hv, McArgUnpacker u) {
                if (hv == null || holeIdx < 0 || holeIdx >= hv.length || hv[holeIdx] == null) return false;
                Object raw = hv[holeIdx];
                if (raw instanceof com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar.SelectorOption.OpaqueOpt oo) {
                    sb.append(oo.format());
                    return true;
                }
                sb.append(optionName).append('=').append(raw);
                return true;
            }
        }

        private final String argName;
        private final StringRange sampleRange;
        private final String baseRaw;
        private final CompiledClause[] clauses;
        private final ArgumentType<?> argType;
        private volatile CacheEntry cache;

        private DynamicSelectorAssembler(
                String argName, StringRange sampleRange, String baseRaw,
                CompiledClause[] clauses, ArgumentType<?> argType
        ) {
            this.argName = argName;
            this.sampleRange = sampleRange;
            this.baseRaw = baseRaw;
            this.clauses = clauses;
            this.argType = argType;
        }

        static <S> DynamicSelectorAssembler<S> tryCompile(SpineStageView.DynamicSelectorSlot slot) {
            List<SpineStageView.DynamicSelectorSlot.DynamicClause> rawClauses = slot.dynamicClauses();
            CompiledClause[] out = new CompiledClause[rawClauses.size()];
            for (int i = 0; i < rawClauses.size(); i++) {
                SpineStageView.DynamicSelectorSlot.DynamicClause dc = rawClauses.get(i);
                CompiledClause cc = switch (dc) {
                    case SpineStageView.DynamicSelectorSlot.TagClause tc -> {
                        String sv = (tc.tagExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int h = (tc.tagExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        yield (sv != null || h >= 0) ? new CTag(sv, h, tc.negated()) : null;
                    }
                    case SpineStageView.DynamicSelectorSlot.DistanceClause dist -> {
                        Double sMin = (dist.hasMin() && dist.minExpr() instanceof Expr.Const c) ? c.asDouble() : null;
                        int hMin = (dist.hasMin() && dist.minExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        Double sMax = (dist.hasMax() && dist.maxExpr() instanceof Expr.Const c) ? c.asDouble() : null;
                        int hMax = (dist.hasMax() && dist.maxExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if ((dist.hasMin() && sMin == null && hMin < 0) || (dist.hasMax() && sMax == null && hMax < 0)) yield null;
                        yield new CDistance(dist.hasMin(), sMin, hMin, dist.hasMax(), sMax, hMax);
                    }
                    case SpineStageView.DynamicSelectorSlot.TypeClause ty -> {
                        String sNs = (ty.nsExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int hNs = (ty.nsExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        String sP = (ty.pathExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int hP = (ty.pathExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if ((sNs == null && hNs < 0) || (sP == null && hP < 0)) yield null;
                        yield new CType(sNs, hNs, sP, hP, ty.isTag(), ty.negated());
                    }
                    case SpineStageView.DynamicSelectorSlot.NameClause nc -> {
                        String sv = (nc.nameExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int h = (nc.nameExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        yield (sv != null || h >= 0) ? new CName(sv, h, nc.negated()) : null;
                    }
                    case SpineStageView.DynamicSelectorSlot.LimitClause lc -> {
                        int h = (lc.limitExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        yield h >= 0 ? new CLimit(h) : null;
                    }
                    case SpineStageView.DynamicSelectorSlot.NbtClause nbt -> {
                        CompiledNbt cn = compileNbtExpr(nbt.nbtExpr());
                        yield cn != null ? new CNbt(cn, nbt.negated()) : null;
                    }
                    case SpineStageView.DynamicSelectorSlot.ScoreClause sc -> {
                        String sObj = (sc.objectiveExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int hObj = (sc.objectiveExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        Integer sMin = (sc.hasMin() && sc.minExpr() instanceof Expr.Const c) ? c.asInt() : null;
                        int hMin = (sc.hasMin() && sc.minExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        Integer sMax = (sc.hasMax() && sc.maxExpr() instanceof Expr.Const c) ? c.asInt() : null;
                        int hMax = (sc.hasMax() && sc.maxExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if ((sObj == null && hObj < 0)
                                || (sc.hasMin() && sMin == null && hMin < 0)
                                || (sc.hasMax() && sMax == null && hMax < 0)) yield null;
                        yield new CScore(sObj, hObj, sc.hasMin(), sMin, hMin, sc.hasMax(), sMax, hMax);
                    }
                    case SpineStageView.DynamicSelectorSlot.CoordClause cc2 -> {
                        int h = (cc2.valueExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        yield h >= 0 ? new CCoord(cc2.axis(), h) : null;
                    }
                    case SpineStageView.DynamicSelectorSlot.RawClause rc -> {
                        int h = (rc.rawValueExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        yield h >= 0 ? new CRaw(rc.optionName(), h) : null;
                    }
                };
                if (cc == null) return null;
                out[i] = cc;
            }
            return new DynamicSelectorAssembler<>(
                    slot.argName(), slot.sampleRange(), slot.staticBasePlan().rawSelector(), out, slot.argType());
        }

        @Override public String argName() { return argName; }
        @Override public StringRange sampleRange() { return sampleRange; }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object assemble(S source, Object[] holeValues, McArgUnpacker unpacker) {
            StringBuilder suffix = new StringBuilder(32);
            for (int i = 0; i < clauses.length; i++) {
                if (i > 0) suffix.append(',');
                if (!clauses[i].appendTo(suffix, holeValues, unpacker)) {
                    return null;
                }
            }
            String full;
            if (baseRaw.endsWith("]")) {
                int open = baseRaw.indexOf('[');
                String inner = baseRaw.substring(open + 1, baseRaw.length() - 1).trim();
                full = inner.isEmpty()
                        ? baseRaw.substring(0, open + 1) + suffix + "]"
                        : baseRaw.substring(0, baseRaw.length() - 1) + "," + suffix + "]";
            } else {
                full = baseRaw + "[" + suffix + "]";
            }
            CacheEntry c = cache;
            if (c != null && full.equals(c.text())) {
                return c.parsed();
            }
            try {
                StringReader reader = new StringReader(full);
                Object parsed = ((ArgumentType) argType).parse(reader, source);
                if (reader.canRead()) return null;
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                cache = new CacheEntry(full, stored);
                return stored;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }

        private static String stringHole(Object[] hv, int idx) {
            return (hv != null && idx >= 0 && idx < hv.length && hv[idx] instanceof String s) ? s : null;
        }

        private static Integer intHole(Object[] hv, int idx) {
            return (hv != null && idx >= 0 && idx < hv.length && hv[idx] instanceof Number n) ? n.intValue() : null;
        }

        private static Double doubleHole(Object[] hv, int idx) {
            return (hv != null && idx >= 0 && idx < hv.length && hv[idx] instanceof Number n) ? n.doubleValue() : null;
        }

        private static void appendQuotedName(StringBuilder sb, String s) {
            if (s.isEmpty()) {
                sb.append("\"\"");
                return;
            }
            boolean clean = true;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                        || c == '_' || c == '-' || c == '.' || c == '+')) {
                    clean = false;
                    break;
                }
            }
            if (clean) {
                sb.append(s);
                return;
            }
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\\' || c == '"') sb.append('\\');
                sb.append(c);
            }
            sb.append('"');
        }
    }

    private static CompiledNbt compileNbtExpr(NbtValueExpr expr) {
        if (expr instanceof NbtValueExpr.Literal lit) {
            return new NbtLitNode(lit.value());
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            int idx = parseHoleIndex(mp.paramName());
            return idx >= 0 ? new NbtParamNode(idx) : null;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            int n = cmp.entries().size();
            String[] keys = new String[n];
            CompiledNbt[] vals = new CompiledNbt[n];
            int i = 0;
            for (var e : cmp.entries().entrySet()) {
                keys[i] = e.getKey();
                vals[i] = compileNbtExpr(e.getValue());
                if (vals[i] == null) return null;
                i++;
            }
            int dn = cmp.dynamicEntries().size();
            int[] dynKeyHoles = new int[dn];
            CompiledNbt[] dynVals = new CompiledNbt[dn];
            for (int j = 0; j < dn; j++) {
                NbtValueExpr.DynamicEntry de = cmp.dynamicEntries().get(j);
                int kh = parseHoleIndex(de.keyParamName());
                CompiledNbt dv = compileNbtExpr(de.value());
                if (kh < 0 || dv == null) return null;
                dynKeyHoles[j] = kh;
                dynVals[j] = dv;
            }
            return new NbtCompoundNode(keys, vals, dynKeyHoles, dynVals);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList list) {
            int n = list.elements().size();
            CompiledNbt[] elems = new CompiledNbt[n];
            for (int i = 0; i < n; i++) {
                elems[i] = compileNbtExpr(list.elements().get(i));
                if (elems[i] == null) return null;
            }
            return new NbtListNode(elems);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateTypedArray ta) {
            int n = ta.elements().size();
            CompiledNbt[] elems = new CompiledNbt[n];
            for (int i = 0; i < n; i++) {
                elems[i] = compileNbtExpr(ta.elements().get(i));
                if (elems[i] == null) return null;
            }
            return new NbtTypedArrayNode(ta.kind(), elems);
        }
        return null;
    }

    private static int parseHoleIndex(String paramName) {
        if (paramName == null || !paramName.startsWith("__hole_")) {
            return -1;
        }
        try {
            int idx = Integer.parseInt(paramName.substring("__hole_".length()));
            return idx >= 0 ? idx : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
