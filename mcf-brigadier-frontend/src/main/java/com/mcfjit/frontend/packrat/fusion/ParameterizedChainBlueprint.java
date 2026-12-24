package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.BrigadierCompat;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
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
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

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

    /** Returns {@code true} iff every Brigadier node across every stage allows {@code parseSource}. */
    public boolean canUseAllNodes(S parseSource) {
        if (parseSource == null) {
            return true;
        }
        for (StageBlueprint<S> stage : stages) {
            List<ParsedCommandNode<S>> nodes = stage.nodes;
            for (int i = 0, n = nodes.size(); i < n; i++) {
                if (!nodes.get(i).getNode().canUse(parseSource)) {
                    return false;
                }
            }
        }
        return true;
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
        /**
         * Pre-computed mutability classification of {@link #staticParsedArgs}:
         * {@code 1} = all static args are confirmed immutable (zero-copy fast path);
         * {@code 2} = at least one static arg is mutable and MUST be defensively cloned per invocation;
         * {@code 0} = contains an unknown object type awaiting one-time classification with an unpacker.
         */
        private volatile int staticMutabilityState;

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
            this.staticMutabilityState = classifyInitialStaticMutability(this.staticParsedArgs);
            this.dynamicAssemblers = dynamicAssemblers.toArray(DynamicSlotAssembler[]::new);
            String[] names = new String[this.dynamicAssemblers.length];
            for (int i = 0; i < names.length; i++) {
                names[i] = this.dynamicAssemblers[i].argName();
            }
            this.dynArgNames = names;
        }

        private static <S> int classifyInitialStaticMutability(Map<String, ParsedArgument<S, ?>> staticArgs) {
            if (staticArgs.isEmpty()) {
                return 1;
            }
            boolean sawUnknown = false;
            for (ParsedArgument<S, ?> pa : staticArgs.values()) {
                Object v = pa.getResult();
                if (v == null || isKnownImmutableStaticArg(v)) {
                    continue;
                }
                if (isKnownMutableStaticArg(v)) {
                    return 2;
                }
                sawUnknown = true;
            }
            return sawUnknown ? 0 : 1;
        }

        private Map<String, ParsedArgument<S, ?>> resolveStaticArgs(McArgUnpacker unpacker) {
            int state = this.staticMutabilityState;
            if (state == 1) {
                return staticParsedArgs;
            }
            if (state == 0) {
                if (unpacker == null) {
                    return staticParsedArgs;
                }
                boolean anyMutable = false;
                for (ParsedArgument<S, ?> pa : staticParsedArgs.values()) {
                    Object v = pa.getResult();
                    if (v != null && !isKnownImmutableStaticArg(v) && unpacker.isMutableArgValue(v)) {
                        anyMutable = true;
                        break;
                    }
                }
                if (!anyMutable) {
                    this.staticMutabilityState = 1;
                    return staticParsedArgs;
                }
                this.staticMutabilityState = 2;
            }
            Map<String, ParsedArgument<S, ?>> cloned = new LinkedHashMap<>(staticParsedArgs.size() * 2);
            for (Map.Entry<String, ParsedArgument<S, ?>> entry : staticParsedArgs.entrySet()) {
                ParsedArgument<S, ?> pa = entry.getValue();
                Object v = pa.getResult();
                if (v == null || isKnownImmutableStaticArg(v)) {
                    cloned.put(entry.getKey(), pa);
                    continue;
                }
                Object safe = safeCacheForAssembler(v, unpacker);
                if (safe == null) {
                    return null;
                }
                if (safe == v) {
                    cloned.put(entry.getKey(), pa);
                } else {
                    cloned.put(entry.getKey(), new ParsedArgument<>(
                            pa.getRange().getStart(), pa.getRange().getEnd(), safe));
                }
            }
            return cloned;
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
            Map<String, ParsedArgument<S, ?>> effectiveStaticArgs = resolveStaticArgs(unpacker);
            if (effectiveStaticArgs == null) {
                return null;
            }
            Map<String, ParsedArgument<S, ?>> argsMap;
            int dynCount = dynamicAssemblers.length;
            if (dynCount == 0) {
                argsMap = effectiveStaticArgs;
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
                argsMap = new MergedArgsMap<>(effectiveStaticArgs, dynArgNames, dynArgs);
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
            NbtPathAssembler {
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

    private static boolean isKnownImmutableStaticArg(Object v) {
        return v instanceof String
                || v instanceof Number
                || v instanceof Boolean
                || v instanceof Character
                || v instanceof Enum<?>
                || v instanceof UUID
                || v instanceof ResourceId
                || v instanceof CompiledPath
                || v instanceof CoordExpr
                || v instanceof RotExpr
                || v instanceof ScoreRange
                || v instanceof DoubleRange
                || v instanceof EntityRef
                || v instanceof SelectorPlan
                || v instanceof ScoreHolder
                || v instanceof BlockMatcher
                || v instanceof NbtValue.NbtByte
                || v instanceof NbtValue.NbtShort
                || v instanceof NbtValue.NbtInt
                || v instanceof NbtValue.NbtLong
                || v instanceof NbtValue.NbtFloat
                || v instanceof NbtValue.NbtDouble
                || v instanceof NbtValue.NbtString;
    }

    private static boolean isKnownMutableStaticArg(Object v) {
        return v instanceof NbtValue.NbtCompound
                || v instanceof NbtValue.NbtList
                || v instanceof NbtValue.NbtIntArray
                || v instanceof NbtValue.NbtDoubleArray
                || v instanceof EnumSet<?>;
    }

    private static Object safeCacheForAssembler(Object stored, McArgUnpacker unpacker) {
        if (stored == null || stored == OpaqueArgumentRule.NULL_PARSED_VALUE || isKnownImmutableStaticArg(stored)) {
            return stored;
        }
        if (unpacker != null) {
            return unpacker.safeCachedArgValue(stored);
        }
        if (stored instanceof NbtValue nv) {
            return nv.deepCopy();
        }
        if (stored instanceof EnumSet<?> es) {
            return es.clone();
        }
        return stored;
    }

    private static final class TextReparseAssembler<S> implements DynamicSlotAssembler<S> {
        private record CacheEntry(String text, Object parsed, boolean immutable) {}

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
                if (c.immutable()) {
                    return c.parsed();
                }
                Object safe = safeCacheForAssembler(c.parsed(), unpacker);
                if (safe != null) {
                    return safe;
                }
            }
            try {
                StringReader reader = new StringReader(text);
                Object parsed = BrigadierCompat.parseArgument((ArgumentType<?>) argType, reader, source);
                if (reader.canRead()) {
                    return null;
                }
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                if (stored == OpaqueArgumentRule.NULL_PARSED_VALUE || isKnownImmutableStaticArg(stored)) {
                    cache = new CacheEntry(text, stored, true);
                } else {
                    Object safeToCache = safeCacheForAssembler(stored, unpacker);
                    if (safeToCache != null) {
                        boolean immutable = (safeToCache == stored)
                                && (unpacker != null ? !unpacker.isMutableArgValue(stored) : !isKnownMutableStaticArg(stored));
                        cache = new CacheEntry(text, safeToCache, immutable);
                    }
                }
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
            NbtLitNode, NbtParamNode, NbtCompoundNode, NbtListNode {
        NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker);
    }

    private record NbtLitNode(NbtValue value) implements CompiledNbt {
        @Override public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) { return value.deepCopy(); }
    }

    private record NbtParamNode(int holeIndex) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            if (holeValues == null || holeIndex < 0 || holeIndex >= holeValues.length) return null;
            Object raw = holeValues[holeIndex];
            if (raw == null) return null;
            if (raw instanceof NbtValue nv) return nv.deepCopy();
            return unpacker != null ? unpacker.unpackNbtTag(raw) : null;
        }
    }

    private record NbtCompoundNode(String[] keys, CompiledNbt[] vals) implements CompiledNbt {
        @Override
        public NbtValue evalToIr(Object[] holeValues, McArgUnpacker unpacker) {
            NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
            for (int i = 0; i < keys.length; i++) {
                NbtValue v = vals[i].evalToIr(holeValues, unpacker);
                if (v == null) return null;
                cmp.put(keys[i], v);
            }
            return cmp;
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
        return null;
    }

    private static final class ResourceIdAssembler<S> implements DynamicSlotAssembler<S> {
        private record CacheEntry(String text, Object parsed, boolean immutable) {}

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
                if (c.immutable()) {
                    return c.parsed();
                }
                Object safe = safeCacheForAssembler(c.parsed(), unpacker);
                if (safe != null) {
                    return safe;
                }
            }
            try {
                StringReader reader = new StringReader(formatted);
                Object parsed = BrigadierCompat.parseArgument((ArgumentType<?>) argType, reader, source);
                if (reader.canRead()) {
                    return null;
                }
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                if (stored == OpaqueArgumentRule.NULL_PARSED_VALUE || isKnownImmutableStaticArg(stored)) {
                    cache = new CacheEntry(formatted, stored, true);
                } else {
                    Object safeToCache = safeCacheForAssembler(stored, unpacker);
                    if (safeToCache != null) {
                        boolean immutable = (safeToCache == stored)
                                && (unpacker != null ? !unpacker.isMutableArgValue(stored) : !isKnownMutableStaticArg(stored));
                        cache = new CacheEntry(formatted, safeToCache, immutable);
                    }
                }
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
                Object parsed = BrigadierCompat.parseArgument((ArgumentType<?>) argType, reader, source);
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
                Object parsed = BrigadierCompat.parseArgument((ArgumentType<?>) argType, reader, source);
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
        private static final int KIND_STATIC = 0;
        private static final int KIND_FIELD_KEY = 1;
        private static final int KIND_INDEX = 2;
        private static final int KIND_MATCH_OBJECT = 3;
        private static final int KIND_MATCH_ELEMENT = 4;
        private static final int KIND_ROOT_FILTER = 5;

        private record CacheEntry(String text, Object parsed, boolean immutable) {}

        private record CompiledSeg(
                int kind,
                NbtPathPackratGrammar.PathSegment staticSeg,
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
        private volatile CacheEntry cache;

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
                            KIND_STATIC, ss.segment(), null, -1, -1, false, null);
                    case SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk -> {
                        String sk = (fk.keyExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int kh = (fk.keyExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if (sk == null && kh < 0) return null;
                        compiled[i] = new CompiledSeg(KIND_FIELD_KEY, null, sk, kh, -1, fk.quoted(), null);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg idx -> {
                        int ih = (idx.indexExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        if (ih < 0) return null;
                        compiled[i] = new CompiledSeg(KIND_INDEX, null, null, -1, ih, false, null);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicMatchObjectSeg mo -> {
                        String sk = (mo.keyExpr() instanceof Expr.Const c) ? String.valueOf(c.value()) : null;
                        int kh = (mo.keyExpr() instanceof Expr.MacroArg ma) ? parseHoleIndex(ma.paramName()) : -1;
                        CompiledNbt flt = compileNbtExpr(mo.filterExpr());
                        if ((sk == null && kh < 0) || flt == null) return null;
                        compiled[i] = new CompiledSeg(KIND_MATCH_OBJECT, null, sk, kh, -1, mo.quoted(), flt);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicMatchElementSeg me -> {
                        CompiledNbt flt = compileNbtExpr(me.filterExpr());
                        if (flt == null) return null;
                        compiled[i] = new CompiledSeg(KIND_MATCH_ELEMENT, null, null, -1, -1, false, flt);
                    }
                    case SpineStageView.DynamicNbtPathSlot.DynamicRootFilterSeg rf -> {
                        CompiledNbt flt = compileNbtExpr(rf.filterExpr());
                        if (flt == null) return null;
                        compiled[i] = new CompiledSeg(KIND_ROOT_FILTER, null, null, -1, -1, false, flt);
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
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < segs.length; i++) {
                CompiledSeg s = segs[i];
                switch (s.kind) {
                    case KIND_STATIC -> appendStaticSegment(sb, s.staticSeg, i > 0);
                    case KIND_FIELD_KEY -> {
                        String k = resolveKey(s, holeValues);
                        if (k == null) return null;
                        if (i > 0) sb.append('.');
                        NbtPathPackratGrammar.appendFormattedKey(sb, k, s.quoted);
                    }
                    case KIND_INDEX -> {
                        if (holeValues == null || s.indexHole < 0 || s.indexHole >= holeValues.length
                                || !(holeValues[s.indexHole] instanceof Number num)) {
                            return null;
                        }
                        sb.append('[').append(num.intValue()).append(']');
                    }
                    case KIND_MATCH_OBJECT -> {
                        String k = resolveKey(s, holeValues);
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (k == null || !(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        if (i > 0) sb.append('.');
                        NbtPathPackratGrammar.appendFormattedKey(sb, k, s.quoted);
                        cmp.appendSnbt(sb);
                    }
                    case KIND_MATCH_ELEMENT -> {
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (!(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        sb.append('[');
                        cmp.appendSnbt(sb);
                        sb.append(']');
                    }
                    case KIND_ROOT_FILTER -> {
                        NbtValue flt = s.filter.evalToIr(holeValues, unpacker);
                        if (!(flt instanceof NbtValue.NbtCompound cmp)) return null;
                        cmp.appendSnbt(sb);
                    }
                    default -> {
                        return null;
                    }
                }
            }
            String formatted = sb.toString();
            CacheEntry c = cache;
            if (c != null && formatted.equals(c.text())) {
                if (c.immutable()) {
                    return c.parsed();
                }
                Object safe = safeCacheForAssembler(c.parsed(), unpacker);
                if (safe != null) {
                    return safe;
                }
            }
            try {
                StringReader reader = new StringReader(formatted);
                Object parsed = BrigadierCompat.parseArgument((ArgumentType<?>) argType, reader, source);
                if (reader.canRead()) return null;
                Object stored = parsed != null ? parsed : OpaqueArgumentRule.NULL_PARSED_VALUE;
                if (stored == OpaqueArgumentRule.NULL_PARSED_VALUE || isKnownImmutableStaticArg(stored)) {
                    cache = new CacheEntry(formatted, stored, true);
                } else {
                    Object safeToCache = safeCacheForAssembler(stored, unpacker);
                    if (safeToCache != null) {
                        boolean immutable = (safeToCache == stored)
                                && (unpacker != null ? !unpacker.isMutableArgValue(stored) : !isKnownMutableStaticArg(stored));
                        cache = new CacheEntry(formatted, safeToCache, immutable);
                    }
                }
                return stored;
            } catch (CommandSyntaxException | RuntimeException e) {
                return null;
            }
        }

        private static void appendStaticSegment(StringBuilder sb, NbtPathPackratGrammar.PathSegment seg, boolean needDot) {
            switch (seg) {
                case NbtPathPackratGrammar.PathSegment.RootFilter rf -> rf.filter().appendSnbt(sb);
                case NbtPathPackratGrammar.PathSegment.FieldKey fk -> {
                    if (needDot) sb.append('.');
                    NbtPathPackratGrammar.appendFormattedKey(sb, fk.key(), fk.quoted());
                }
                case NbtPathPackratGrammar.PathSegment.MatchObject mo -> {
                    if (needDot) sb.append('.');
                    NbtPathPackratGrammar.appendFormattedKey(sb, mo.key(), mo.quoted());
                    mo.filter().appendSnbt(sb);
                }
                case NbtPathPackratGrammar.PathSegment.IndexedElement ie -> sb.append('[').append(ie.index()).append(']');
                case NbtPathPackratGrammar.PathSegment.AllElements ignored -> sb.append("[]");
                case NbtPathPackratGrammar.PathSegment.MatchElement me -> {
                    sb.append('[');
                    me.filter().appendSnbt(sb);
                    sb.append(']');
                }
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
            return new NbtCompoundNode(keys, vals);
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
