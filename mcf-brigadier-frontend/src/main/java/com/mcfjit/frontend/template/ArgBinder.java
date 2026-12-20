package com.mcfjit.frontend.template;

import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Typed runtime binders that populate a single Brigadier argument slot directly from macro
 * argument values with zero-reparse fast paths and strict textual-macro injection guards (ADR-1 &amp; ADR-2).
 * <p>
 * Contract: {@link #bind(Object, Map, McArgUnpacker)} returns the typed Brigadier argument value,
 * or {@code null} whenever an argument is missing, out of range, fails the injection guard,
 * or cannot be parsed cleanly — signaling {@link TemplateContextChain#instantiate} to fail closed
 * and trigger single-call Vanilla {@code StringTemplate} fallback.
 */
public sealed interface ArgBinder<S> permits
        ArgBinder.IntBinder,
        ArgBinder.LongBinder,
        ArgBinder.DoubleBinder,
        ArgBinder.FloatBinder,
        ArgBinder.BoolBinder,
        ArgBinder.WordBinder,
        ArgBinder.QuotableStringBinder,
        ArgBinder.GreedyStringBinder,
        ArgBinder.Vec3CoordsBinder,
        ArgBinder.Vec2OrRotBinder,
        ArgBinder.CompoundTagBinder,
        ArgBinder.SubTemplateArgBinder {

    String argName();
    int rangeStart();
    int rangeEnd();
    String rawTemplateSlice();
    List<String> referencedVars();

    /** Returns a copy of this binder with {@code rangeStart} and {@code rangeEnd} shifted by {@code delta}. */
    ArgBinder<S> shiftRange(int delta);

    /**
     * Binds this dynamic argument slot at runtime from a named argument map.
     *
     * @return typed parsed argument object, or {@code null} to trigger Vanilla fallback
     */
    Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker);

    /**
     * Pre-resolves the macro parameter slot index(es) required by this binder against {@code fnParamNames}
     * once at link/first-use time so hot execution performs O(1) indexed {@code macroArgs[slot]} reads
     * with ZERO {@link Map} lookups and ZERO {@code MacroArgMapView} allocations.
     */
    int[] resolveParamSlots(List<String> fnParamNames);

    /**
     * Zero-{@code Map}, zero-{@code HashMap} indexed runtime binder using slots pre-resolved by
     * {@link #resolveParamSlots(List)}.
     */
    Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker);

    static Object readIndexed(Object[] macroArgs, int[] paramSlots, int idx) {
        if (macroArgs == null || paramSlots == null || idx < 0 || idx >= paramSlots.length) return null;
        int slot = paramSlots[idx];
        return (slot >= 0 && slot < macroArgs.length) ? macroArgs[slot] : null;
    }

    private static int[] singleSlot(String varName, List<String> fnParamNames) {
        return new int[]{fnParamNames != null ? fnParamNames.indexOf(varName) : -1};
    }

    private static int[] templateSlots(StringTemplateParser.ParsedTemplate tpl, List<String> fnParamNames) {
        List<String> vars = tpl.variables();
        int[] slots = new int[vars.size()];
        for (int i = 0; i < vars.size(); i++) {
            slots[i] = fnParamNames != null ? fnParamNames.indexOf(vars.get(i)) : -1;
        }
        return slots;
    }

    // ---- Built-in Scalar Binders (Zero-Parse Fast Path + O(len) String Injection Guard) ----

    record IntBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName,
            int min,
            int max
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new IntBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName, min, max);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            Number n = unpacker.unwrapNumericTag(raw);
            if (n != null) {
                if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long) {
                    long v = n.longValue();
                    return (v >= min && v <= max) ? Integer.valueOf((int) v) : null;
                }
                double d = n.doubleValue();
                if (Double.isFinite(d) && isPositiveZeroOrNonZero(d) && d == (long) d) {
                    long v = (long) d;
                    return (v >= min && v <= max) ? Integer.valueOf((int) v) : null;
                }
                return null;
            }
            String s = unpacker.unwrapStringTag(raw);
            if (s != null && isCleanSignedInteger(s)) {
                try {
                    long v = Long.parseLong(s);
                    return (v >= min && v <= max) ? Integer.valueOf((int) v) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    record LongBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName,
            long min,
            long max
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new LongBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName, min, max);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            Number n = unpacker.unwrapNumericTag(raw);
            if (n != null) {
                if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long) {
                    long v = n.longValue();
                    return (v >= min && v <= max) ? Long.valueOf(v) : null;
                }
                return null;
            }
            String s = unpacker.unwrapStringTag(raw);
            if (s != null && isCleanSignedInteger(s)) {
                try {
                    long v = Long.parseLong(s);
                    return (v >= min && v <= max) ? Long.valueOf(v) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    record DoubleBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName,
            double min,
            double max
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new DoubleBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName, min, max);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            Number n = unpacker.unwrapNumericTag(raw);
            if (n != null) {
                double d = n.doubleValue();
                return (Double.isFinite(d) && d >= min && d <= max) ? Double.valueOf(d) : null;
            }
            String s = unpacker.unwrapStringTag(raw);
            if (s != null && isCleanBrigadierNumber(s)) {
                try {
                    double d = Double.parseDouble(s);
                    return (Double.isFinite(d) && d >= min && d <= max) ? Double.valueOf(d) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    record FloatBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName,
            float min,
            float max
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new FloatBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName, min, max);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            Number n = unpacker.unwrapNumericTag(raw);
            if (n != null) {
                float f = n.floatValue();
                return (Float.isFinite(f) && f >= min && f <= max) ? Float.valueOf(f) : null;
            }
            String s = unpacker.unwrapStringTag(raw);
            if (s != null && isCleanBrigadierNumber(s)) {
                try {
                    float f = Float.parseFloat(s);
                    return (Float.isFinite(f) && f >= min && f <= max) ? Float.valueOf(f) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    record BoolBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new BoolBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            if (raw instanceof Boolean b) return b;
            String s = unpacker.unwrapStringTag(raw);
            if ("true".equals(s)) return Boolean.TRUE;
            if ("false".equals(s)) return Boolean.FALSE;
            return null;
        }
    }

    record WordBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new WordBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            String s = unpacker.unwrapStringTag(raw);
            if (s == null) {
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    s = unpacker.stringifyVanillaTag(raw);
                }
            }
            if (s == null || s.isEmpty() || !isCleanBrigadierUnquotedWord(s)) {
                return null;
            }
            return s;
        }
    }

    record QuotableStringBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new QuotableStringBinder<>(argName, rangeStart + delta, rangeEnd + delta, varName);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return singleSlot(varName, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return bindRaw(readIndexed(macroArgs, paramSlots, 0), unpacker);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return bindRaw(macroArgs.get(varName), unpacker);
        }

        private Object bindRaw(Object raw, McArgUnpacker unpacker) {
            if (raw == null) return null;
            String s = unpacker.unwrapStringTag(raw);
            if (s == null) {
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    s = unpacker.stringifyVanillaTag(raw);
                }
            }
            if (s == null || s.isEmpty()) return null;
            // Unquoted clean word -> zero-parse direct pass-through; quoted or whitespace triggers fallback!
            if (isCleanBrigadierUnquotedWord(s)) {
                return s;
            }
            return null;
        }
    }

    record GreedyStringBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            StringTemplateParser.ParsedTemplate subTemplate
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return subTemplate.rawTemplate(); }
        @Override public List<String> referencedVars() { return subTemplate.uniqueVariables(); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new GreedyStringBinder<>(argName, rangeStart + delta, rangeEnd + delta, subTemplate);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return templateSlots(subTemplate, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            return expandSubTemplateIndexed(subTemplate, macroArgs, paramSlots, unpacker, false);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            return expandSubTemplate(subTemplate, macroArgs, unpacker, false);
        }
    }

    // ---- Direct Coordinate & Rotation Binders (Zero Stringification/Re-Parse for Numeric Tags!) ----

    /** Single axis component of a 2D/3D coordinate or rotation binder. */
    record AxisSpec(double staticValue, boolean relative, boolean local, String varName) {
        public boolean isDynamic() { return varName != null; }

        public static AxisSpec staticAxis(double value, boolean relative, boolean local) {
            return new AxisSpec(value, relative, local, null);
        }

        public static AxisSpec dynamicAxis(boolean relative, boolean local, String varName) {
            return new AxisSpec(0.0, relative, local, Objects.requireNonNull(varName, "varName"));
        }
    }

    record Vec3CoordsBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String rawTemplateSlice,
            AxisSpec x,
            AxisSpec y,
            AxisSpec z,
            boolean local,
            boolean centerCorrect,
            boolean intCoords,
            ArgumentType<?> fallbackType,
            StringTemplateParser.ParsedTemplate fallbackTemplate
    ) implements ArgBinder<S> {
        public Vec3CoordsBinder(
                String argName,
                int rangeStart,
                int rangeEnd,
                String rawTemplateSlice,
                AxisSpec x,
                AxisSpec y,
                AxisSpec z,
                boolean local,
                ArgumentType<?> fallbackType,
                StringTemplateParser.ParsedTemplate fallbackTemplate
        ) {
            this(argName, rangeStart, rangeEnd, rawTemplateSlice, x, y, z, local, false, false, fallbackType, fallbackTemplate);
        }

        @Override
        public List<String> referencedVars() {
            return fallbackTemplate.uniqueVariables();
        }

        @Override
        public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new Vec3CoordsBinder<>(
                    argName, rangeStart + delta, rangeEnd + delta, rawTemplateSlice,
                    x, y, z, local, centerCorrect, intCoords, fallbackType, fallbackTemplate);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            int fbLen = fallbackTemplate.variables().size();
            int[] slots = new int[3 + fbLen];
            slots[0] = (x.isDynamic() && fnParamNames != null) ? fnParamNames.indexOf(x.varName()) : -1;
            slots[1] = (y.isDynamic() && fnParamNames != null) ? fnParamNames.indexOf(y.varName()) : -1;
            slots[2] = (z.isDynamic() && fnParamNames != null) ? fnParamNames.indexOf(z.varName()) : -1;
            List<String> fbVars = fallbackTemplate.variables();
            for (int i = 0; i < fbLen; i++) {
                slots[3 + i] = fnParamNames != null ? fnParamNames.indexOf(fbVars.get(i)) : -1;
            }
            return slots;
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            double[] vals = new double[3];
            boolean[] rels = new boolean[3];
            AxisSpec[] axes = {x, y, z};
            for (int i = 0; i < 3; i++) {
                AxisSpec a = axes[i];
                if (!a.isDynamic()) {
                    vals[i] = a.staticValue();
                    rels[i] = a.relative();
                    continue;
                }
                Object raw = readIndexed(macroArgs, paramSlots, i);
                if (raw == null) return null;
                boolean centerThisAxis = centerCorrect && !local && !intCoords && (i == 0 || i == 2);
                boolean requireInt = intCoords && !local;
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) return null;
                    boolean isIntNum = isIntegerNumber(n);
                    if (requireInt && !isValidIntCoordNumber(n, d, isIntNum)) {
                        return null;
                    }
                    vals[i] = (centerThisAxis && !a.relative() && isIntNum) ? (d + 0.5) : d;
                    rels[i] = a.relative();
                    continue;
                }
                String s = unpacker.unwrapStringTag(raw);
                if (s == null) return null;
                if (!parseDynamicAxisString(s, a.relative(), local, centerThisAxis, requireInt, vals, rels, i)) {
                    return null;
                }
            }
            Object coords = unpacker.makeVec3Coordinates(vals[0], rels[0], vals[1], rels[1], vals[2], rels[2], local);
            if (coords != null) {
                return coords;
            }
            return parseViaFallbackIndexed(source, macroArgs, paramSlots, 3, unpacker, fallbackType, fallbackTemplate);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            double[] vals = new double[3];
            boolean[] rels = new boolean[3];
            AxisSpec[] axes = {x, y, z};
            for (int i = 0; i < 3; i++) {
                AxisSpec a = axes[i];
                if (!a.isDynamic()) {
                    vals[i] = a.staticValue();
                    rels[i] = a.relative();
                    continue;
                }
                Object raw = macroArgs.get(a.varName());
                if (raw == null) return null;
                boolean centerThisAxis = centerCorrect && !local && !intCoords && (i == 0 || i == 2);
                boolean requireInt = intCoords && !local;
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) return null;
                    boolean isIntNum = isIntegerNumber(n);
                    if (requireInt && !isValidIntCoordNumber(n, d, isIntNum)) {
                        return null;
                    }
                    vals[i] = (centerThisAxis && !a.relative() && isIntNum) ? (d + 0.5) : d;
                    rels[i] = a.relative();
                    continue;
                }
                String s = unpacker.unwrapStringTag(raw);
                if (s == null) return null;
                if (!parseDynamicAxisString(s, a.relative(), local, centerThisAxis, requireInt, vals, rels, i)) {
                    return null;
                }
            }
            Object coords = unpacker.makeVec3Coordinates(vals[0], rels[0], vals[1], rels[1], vals[2], rels[2], local);
            if (coords != null) {
                return coords;
            }
            return parseViaFallback(source, macroArgs, unpacker, fallbackType, fallbackTemplate);
        }
    }

    record Vec2OrRotBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String rawTemplateSlice,
            AxisSpec first,
            AxisSpec second,
            boolean isRotation,
            boolean centerCorrect,
            boolean intCoords,
            ArgumentType<?> fallbackType,
            StringTemplateParser.ParsedTemplate fallbackTemplate
    ) implements ArgBinder<S> {
        public Vec2OrRotBinder(
                String argName,
                int rangeStart,
                int rangeEnd,
                String rawTemplateSlice,
                AxisSpec first,
                AxisSpec second,
                boolean isRotation,
                ArgumentType<?> fallbackType,
                StringTemplateParser.ParsedTemplate fallbackTemplate
        ) {
            this(argName, rangeStart, rangeEnd, rawTemplateSlice, first, second, isRotation, false, false, fallbackType, fallbackTemplate);
        }

        @Override
        public List<String> referencedVars() {
            return fallbackTemplate.uniqueVariables();
        }

        @Override
        public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new Vec2OrRotBinder<>(
                    argName, rangeStart + delta, rangeEnd + delta, rawTemplateSlice,
                    first, second, isRotation, centerCorrect, intCoords, fallbackType, fallbackTemplate);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            int fbLen = fallbackTemplate.variables().size();
            int[] slots = new int[2 + fbLen];
            slots[0] = (first.isDynamic() && fnParamNames != null) ? fnParamNames.indexOf(first.varName()) : -1;
            slots[1] = (second.isDynamic() && fnParamNames != null) ? fnParamNames.indexOf(second.varName()) : -1;
            List<String> fbVars = fallbackTemplate.variables();
            for (int i = 0; i < fbLen; i++) {
                slots[2 + i] = fnParamNames != null ? fnParamNames.indexOf(fbVars.get(i)) : -1;
            }
            return slots;
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            double[] vals = new double[2];
            boolean[] rels = new boolean[2];
            AxisSpec[] axes = {first, second};
            boolean centerThisAxis = !isRotation && centerCorrect && !intCoords;
            boolean requireInt = !isRotation && intCoords;
            for (int i = 0; i < 2; i++) {
                AxisSpec a = axes[i];
                if (!a.isDynamic()) {
                    vals[i] = a.staticValue();
                    rels[i] = a.relative();
                    continue;
                }
                Object raw = readIndexed(macroArgs, paramSlots, i);
                if (raw == null) return null;
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) return null;
                    boolean isIntNum = isIntegerNumber(n);
                    if (requireInt && !isValidIntCoordNumber(n, d, isIntNum)) {
                        return null;
                    }
                    vals[i] = (centerThisAxis && !a.relative() && isIntNum) ? (d + 0.5) : d;
                    rels[i] = a.relative();
                    continue;
                }
                String s = unpacker.unwrapStringTag(raw);
                if (s == null) return null;
                if (!parseDynamicAxisString(s, a.relative(), false, centerThisAxis, requireInt, vals, rels, i)) {
                    return null;
                }
            }
            Object built = isRotation
                    ? unpacker.makeRotation((float) vals[0], rels[0], (float) vals[1], rels[1])
                    : unpacker.makeVec2Coordinates(vals[0], rels[0], vals[1], rels[1]);
            if (built != null) {
                return built;
            }
            return parseViaFallbackIndexed(source, macroArgs, paramSlots, 2, unpacker, fallbackType, fallbackTemplate);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            double[] vals = new double[2];
            boolean[] rels = new boolean[2];
            AxisSpec[] axes = {first, second};
            boolean centerThisAxis = !isRotation && centerCorrect && !intCoords;
            boolean requireInt = !isRotation && intCoords;
            for (int i = 0; i < 2; i++) {
                AxisSpec a = axes[i];
                if (!a.isDynamic()) {
                    vals[i] = a.staticValue();
                    rels[i] = a.relative();
                    continue;
                }
                Object raw = macroArgs.get(a.varName());
                if (raw == null) return null;
                Number n = unpacker.unwrapNumericTag(raw);
                if (n != null) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) return null;
                    boolean isIntNum = isIntegerNumber(n);
                    if (requireInt && !isValidIntCoordNumber(n, d, isIntNum)) {
                        return null;
                    }
                    vals[i] = (centerThisAxis && !a.relative() && isIntNum) ? (d + 0.5) : d;
                    rels[i] = a.relative();
                    continue;
                }
                String s = unpacker.unwrapStringTag(raw);
                if (s == null) return null;
                if (!parseDynamicAxisString(s, a.relative(), false, centerThisAxis, requireInt, vals, rels, i)) {
                    return null;
                }
            }
            Object built = isRotation
                    ? unpacker.makeRotation((float) vals[0], rels[0], (float) vals[1], rels[1])
                    : unpacker.makeVec2Coordinates(vals[0], rels[0], vals[1], rels[1]);
            if (built != null) {
                return built;
            }
            return parseViaFallback(source, macroArgs, unpacker, fallbackType, fallbackTemplate);
        }
    }

    // ---- Direct CompoundTag / NBT Binder (Zero SNBT Stringification/Re-Parse!) ----

    record CompoundTagBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            String varName,
            boolean compoundOnly,
            ArgumentType<?> fallbackType,
            StringTemplateParser.ParsedTemplate fallbackTemplate
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return "$(" + varName + ")"; }
        @Override public List<String> referencedVars() { return List.of(varName); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new CompoundTagBinder<>(
                    argName, rangeStart + delta, rangeEnd + delta, varName, compoundOnly, fallbackType, fallbackTemplate);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            int fbLen = fallbackTemplate.variables().size();
            int[] slots = new int[1 + fbLen];
            slots[0] = fnParamNames != null ? fnParamNames.indexOf(varName) : -1;
            List<String> fbVars = fallbackTemplate.variables();
            for (int i = 0; i < fbLen; i++) {
                slots[1 + i] = fnParamNames != null ? fnParamNames.indexOf(fbVars.get(i)) : -1;
            }
            return slots;
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            Object raw = readIndexed(macroArgs, paramSlots, 0);
            if (raw == null) return null;
            Object directCopy = unpacker.copyCompoundTag(raw);
            if (directCopy != null) {
                return directCopy;
            }
            return parseViaFallbackIndexed(source, macroArgs, paramSlots, 1, unpacker, fallbackType, fallbackTemplate);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            Object raw = macroArgs.get(varName);
            if (raw == null) return null;
            // Zero-parse direct copy is 100% semantically exact for CompoundTag (avoids StringTag
            // coercion mismatches such as StringTag("123") parsing as IntTag(123) in Vanilla macros).
            Object directCopy = unpacker.copyCompoundTag(raw);
            if (directCopy != null) {
                return directCopy;
            }
            // Non-compound args (e.g. StringTag containing SNBT "{a:1}" or numeric tags) run localized
            // single-argument parsing with strict trailing-char injection guard!
            return parseViaFallback(source, macroArgs, unpacker, fallbackType, fallbackTemplate);
        }
    }

    // ---- Localized Single-Argument Sub-Template Binder (Fallback for Partial Tokens / Selectors / Paths) ----

    record SubTemplateArgBinder<S>(
            String argName,
            int rangeStart,
            int rangeEnd,
            ArgumentType<?> argumentType,
            StringTemplateParser.ParsedTemplate subTemplate,
            boolean disallowSpacesInValues
    ) implements ArgBinder<S> {
        @Override public String rawTemplateSlice() { return subTemplate.rawTemplate(); }
        @Override public List<String> referencedVars() { return subTemplate.uniqueVariables(); }
        @Override public ArgBinder<S> shiftRange(int delta) {
            return delta == 0 ? this : new SubTemplateArgBinder<>(
                    argName, rangeStart + delta, rangeEnd + delta, argumentType, subTemplate, disallowSpacesInValues);
        }

        @Override
        public int[] resolveParamSlots(List<String> fnParamNames) {
            return templateSlots(subTemplate, fnParamNames);
        }

        @Override
        public Object bindIndexed(S source, Object[] macroArgs, int[] paramSlots, McArgUnpacker unpacker) {
            String expanded = expandSubTemplateIndexed(subTemplate, macroArgs, paramSlots, unpacker, disallowSpacesInValues);
            if (expanded == null) {
                return null;
            }
            return parseSingleArgumentStrict(argumentType, expanded, source);
        }

        @Override
        public Object bind(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
            String expanded = expandSubTemplate(subTemplate, macroArgs, unpacker, disallowSpacesInValues);
            if (expanded == null) {
                return null;
            }
            return parseSingleArgumentStrict(argumentType, expanded, source);
        }
    }

    // ---- Shared Injection Guard & Localized Single-Argument Parse Utilities ----

    private static boolean isIntegerNumber(Number n) {
        return n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long;
    }

    private static boolean isValidIntCoordNumber(Number n, double d, boolean isIntNum) {
        if (isIntNum) {
            long lv = n.longValue();
            return lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE;
        }
        return Double.isFinite(d) && isPositiveZeroOrNonZero(d)
                && d == (long) d && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE;
    }

    private static boolean parseDynamicAxisString(
            String s,
            boolean alreadyRelative,
            boolean isLocal,
            boolean centerAxis,
            boolean requireInt,
            double[] vals,
            boolean[] rels,
            int idx
    ) {
        if (s.isEmpty()) {
            if (alreadyRelative || isLocal) {
                vals[idx] = 0.0;
                rels[idx] = alreadyRelative;
                return true;
            }
            return false;
        }
        // Reject any whitespace or control characters immediately (textual injection guard!).
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= ' ') return false;
        }
        if (alreadyRelative || isLocal) {
            // Static '~' or '^' prefix was already present: value MUST be a clean number (no extra '~' or '^').
            if (requireInt) {
                if (!isCleanSignedInteger(s)) return false;
                try {
                    long lv = Long.parseLong(s);
                    if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return false;
                    vals[idx] = lv;
                    rels[idx] = alreadyRelative;
                    return true;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
            if (!isCleanBrigadierNumber(s)) return false;
            try {
                double d = Double.parseDouble(s);
                if (!Double.isFinite(d)) return false;
                vals[idx] = d;
                rels[idx] = alreadyRelative;
                return true;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        // No static prefix: allow clean number OR '~' / '~<num>' (if '^' appears, fail closed to Vanilla!).
        if (s.charAt(0) == '^') {
            return false;
        }
        if (s.charAt(0) == '~') {
            String rest = s.substring(1);
            if (rest.isEmpty()) {
                vals[idx] = 0.0;
                rels[idx] = true;
                return true;
            }
            if (requireInt) {
                if (!isCleanSignedInteger(rest)) return false;
                try {
                    long lv = Long.parseLong(rest);
                    if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return false;
                    vals[idx] = lv;
                    rels[idx] = true;
                    return true;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
            if (!isCleanBrigadierNumber(rest)) return false;
            try {
                double d = Double.parseDouble(rest);
                if (!Double.isFinite(d)) return false;
                vals[idx] = d;
                rels[idx] = true;
                return true;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (requireInt) {
            if (!isCleanSignedInteger(s)) return false;
            try {
                long lv = Long.parseLong(s);
                if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return false;
                vals[idx] = lv;
                rels[idx] = false;
                return true;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (!isCleanBrigadierNumber(s)) return false;
        try {
            double d = Double.parseDouble(s);
            if (!Double.isFinite(d)) return false;
            vals[idx] = (centerAxis && s.indexOf('.') < 0) ? (d + 0.5) : d;
            rels[idx] = false;
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static Object parseViaFallbackIndexed(
            Object source,
            Object[] macroArgs,
            int[] paramSlots,
            int offset,
            McArgUnpacker unpacker,
            ArgumentType<?> argType,
            StringTemplateParser.ParsedTemplate template
    ) {
        String expanded = expandSubTemplateIndexedOffset(template, macroArgs, paramSlots, offset, unpacker, false);
        if (expanded == null) return null;
        return parseSingleArgumentStrict(argType, expanded, source);
    }

    static String expandSubTemplateIndexed(
            StringTemplateParser.ParsedTemplate subTemplate,
            Object[] macroArgs,
            int[] paramSlots,
            McArgUnpacker unpacker,
            boolean disallowSpacesInValues
    ) {
        return expandSubTemplateIndexedOffset(subTemplate, macroArgs, paramSlots, 0, unpacker, disallowSpacesInValues);
    }

    private static String expandSubTemplateIndexedOffset(
            StringTemplateParser.ParsedTemplate subTemplate,
            Object[] macroArgs,
            int[] paramSlots,
            int offset,
            McArgUnpacker unpacker,
            boolean disallowSpacesInValues
    ) {
        List<String> vars = subTemplate.variables();
        List<String> segs = subTemplate.segments();
        int n = vars.size();
        if (n == 1 && segs.get(0).isEmpty() && segs.get(1).isEmpty()) {
            Object raw = readIndexed(macroArgs, paramSlots, offset);
            if (raw == null) return null;
            String valStr = unpacker.stringifyVanillaTag(raw);
            if (valStr == null || !isSafeForSubTemplate(valStr, disallowSpacesInValues)) return null;
            return valStr;
        }
        StringBuilder sb = new StringBuilder(subTemplate.rawTemplate().length() + 16);
        for (int i = 0; i < n; i++) {
            sb.append(segs.get(i));
            Object raw = readIndexed(macroArgs, paramSlots, offset + i);
            if (raw == null) return null;
            String valStr = unpacker.stringifyVanillaTag(raw);
            if (valStr == null) return null;
            if (!isSafeForSubTemplate(valStr, disallowSpacesInValues)) {
                return null;
            }
            sb.append(valStr);
        }
        sb.append(segs.get(n));
        return sb.toString();
    }

    private static Object parseViaFallback(
            Object source,
            Map<String, Object> macroArgs,
            McArgUnpacker unpacker,
            ArgumentType<?> argType,
            StringTemplateParser.ParsedTemplate template
    ) {
        String expanded = expandSubTemplate(template, macroArgs, unpacker, false);
        if (expanded == null) return null;
        return parseSingleArgumentStrict(argType, expanded, source);
    }

    @SuppressWarnings("unchecked")
    private static <S> Object parseSingleArgumentStrict(ArgumentType<?> argType, String expanded, S source) {
        StringReader reader = new StringReader(expanded);
        try {
            Object parsed = argType.parse(reader, source);
            // Critical textual-macro injection guard:
            // If the argument parser did NOT consume the ENTIRE localized string, the substituted value
            // injected extra tokens/command text -> return null to trigger Vanilla StringTemplate fallback!
            if (reader.canRead()) {
                return null;
            }
            return parsed;
        } catch (CommandSyntaxException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Expands a localized argument sub-template while guarding against line breaks and
     * (when {@code disallowSpacesInValues} is set) cross-token whitespace injection.
     */
    static String expandSubTemplate(
            StringTemplateParser.ParsedTemplate subTemplate,
            Map<String, Object> macroArgs,
            McArgUnpacker unpacker,
            boolean disallowSpacesInValues
    ) {
        List<String> vars = subTemplate.variables();
        List<String> segs = subTemplate.segments();
        StringBuilder sb = new StringBuilder(subTemplate.rawTemplate().length() + 16);
        for (int i = 0; i < vars.size(); i++) {
            sb.append(segs.get(i));
            Object raw = macroArgs.get(vars.get(i));
            if (raw == null) return null;
            String valStr = unpacker.stringifyVanillaTag(raw);
            if (valStr == null) return null;
            if (!isSafeForSubTemplate(valStr, disallowSpacesInValues)) {
                return null;
            }
            sb.append(valStr);
        }
        sb.append(segs.get(vars.size()));
        return sb.toString();
    }

    private static boolean isSafeForSubTemplate(String s, boolean disallowSpaces) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') {
                return false;
            }
            if (disallowSpaces && Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    /** Exact Brigadier unquoted word check ({@link StringReader#isAllowedInUnquotedString(char)}). */
    public static boolean isCleanBrigadierUnquotedWord(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!StringReader.isAllowedInUnquotedString(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Strict signed ASCII integer without whitespace or trailing characters. */
    public static boolean isCleanSignedInteger(String s) {
        int len = s.length();
        if (len == 0) return false;
        int i = 0;
        if (s.charAt(0) == '-') {
            if (len == 1) return false;
            i = 1;
        }
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Strict Brigadier number check ({@link StringReader#isAllowedNumber(char)}: {@code 0-9}, {@code '.'}, {@code '-'})
     * with at most one leading {@code '-'}, at most one {@code '.'}, and at least one digit.
     */
    public static boolean isCleanBrigadierNumber(String s) {
        int len = s.length();
        if (len == 0) return false;
        int i = 0;
        if (s.charAt(0) == '-') {
            if (len == 1) return false;
            i = 1;
        }
        boolean seenDot = false;
        boolean seenDigit = false;
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                seenDigit = true;
            } else if (c == '.') {
                if (seenDot) return false;
                seenDot = true;
            } else {
                return false;
            }
        }
        return seenDigit;
    }

    private static boolean isPositiveZeroOrNonZero(double d) {
        return d != 0.0 || Double.doubleToRawLongBits(d) == 0L;
    }
}
