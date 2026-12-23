package com.mcfjit.ir.predicate;

import com.mcfjit.ir.model.JsonSnbtCodec;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java, zero-dependency read-only JSON/SNBT tree view used by {@link PredicateTreeLowerer}
 * so both {@code :mcf-ir} ({@code Map}/{@code List} trees from {@link JsonSnbtCodec}) and
 * {@code :mcf-brigadier-frontend} (Gson {@code JsonElement} trees) share ONE single predicate
 * lowering engine with zero duplication and zero semantic drift.
 */
public interface PredJsonNode {

    boolean isNull();
    boolean isObject();
    boolean isArray();
    boolean isPrimitive();

    boolean isString();
    boolean isBoolean();
    boolean isNumber();

    String asString();
    boolean asBoolean();
    Number asNumber();

    boolean has(String key);
    PredJsonNode get(String key);
    Set<String> keySet();
    Set<Map.Entry<String, PredJsonNode>> entrySet();

    int size();
    default boolean isEmpty() { return size() == 0; }
    List<PredJsonNode> elements();

    /** Compact RFC-8259 JSON serialization for fallback leaves. */
    String toJsonString();

    /** Optional underlying native node (e.g. Gson {@code JsonElement}) for host decoders. */
    default Object unwrapRaw() {
        return null;
    }

    /** Creates a synthetic object node with a string property and an array property (used for budget wrappers). */
    default PredJsonNode wrapTermsObject(String condKey, String condValue, List<PredJsonNode> terms) {
        Map<String, Object> m = new LinkedHashMap<>(2);
        m.put(condKey, condValue);
        List<Object> arr = new ArrayList<>(terms.size());
        for (PredJsonNode t : terms) {
            arr.add(toJavaObject(t));
        }
        m.put("terms", arr);
        return ofJavaTree(m);
    }

    /** Creates a copy of this object node with {@code "condition"} renamed to {@code "type"} (MC 26.3+ retry). */
    default PredJsonNode withTypeKeyInsteadOfCondition() {
        if (!isObject()) return this;
        Map<String, Object> m = new LinkedHashMap<>();
        for (var e : entrySet()) {
            String k = "condition".equals(e.getKey()) ? "type" : e.getKey();
            m.put(k, toJavaObject(e.getValue()));
        }
        return ofJavaTree(m);
    }

    static Object toJavaObject(PredJsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node instanceof JavaNode jn) return jn.value;
        if (node.isObject()) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (var e : node.entrySet()) {
                m.put(e.getKey(), toJavaObject(e.getValue()));
            }
            return m;
        }
        if (node.isArray()) {
            List<PredJsonNode> els = node.elements();
            List<Object> list = new ArrayList<>(els.size());
            for (PredJsonNode item : els) {
                list.add(toJavaObject(item));
            }
            return list;
        }
        if (node.isBoolean()) return node.asBoolean();
        if (node.isNumber()) return node.asNumber();
        if (node.isString()) return node.asString();
        return null;
    }

    static PredJsonNode ofJavaTree(Object value) {
        return value == null ? JavaNode.NULL : new JavaNode(value);
    }

    final class JavaNode implements PredJsonNode {
        static final JavaNode NULL = new JavaNode(null);

        final Object value;

        JavaNode(Object value) {
            this.value = value;
        }

        @Override public boolean isNull() { return value == null; }
        @Override public boolean isObject() { return value instanceof Map<?, ?>; }
        @Override public boolean isArray() { return value instanceof List<?>; }
        @Override public boolean isPrimitive() {
            return value instanceof String || value instanceof Boolean || value instanceof Number;
        }

        @Override public boolean isString() { return value instanceof String; }

        @Override
        public boolean isBoolean() {
            if (value instanceof Boolean) return true;
            // Preserve SNBT byte booleans `1b` / `0b` for inline SNBT predicate parsing
            return value instanceof Byte b && (b == 0 || b == 1);
        }

        @Override public boolean isNumber() { return value instanceof Number; }

        @Override
        public String asString() {
            return value instanceof String s ? s : String.valueOf(value);
        }

        @Override
        public boolean asBoolean() {
            if (value instanceof Boolean b) return b;
            if (value instanceof Byte b && (b == 0 || b == 1)) return b == 1;
            throw new IllegalStateException("Not a boolean: " + value);
        }

        @Override public Number asNumber() { return (Number) value; }

        @Override
        @SuppressWarnings("unchecked")
        public boolean has(String key) {
            return value instanceof Map<?, ?> m && ((Map<String, Object>) m).containsKey(key);
        }

        @Override
        @SuppressWarnings("unchecked")
        public PredJsonNode get(String key) {
            if (!(value instanceof Map<?, ?> m)) return null;
            Map<String, Object> map = (Map<String, Object>) m;
            if (!map.containsKey(key)) return null;
            Object v = map.get(key);
            return v == null ? NULL : new JavaNode(v);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<String> keySet() {
            return value instanceof Map<?, ?> m ? ((Map<String, Object>) m).keySet() : Set.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<Map.Entry<String, PredJsonNode>> entrySet() {
            if (!(value instanceof Map<?, ?> m)) return Set.of();
            Map<String, PredJsonNode> out = new LinkedHashMap<>(m.size());
            for (var e : ((Map<String, Object>) m).entrySet()) {
                out.put(e.getKey(), ofJavaTree(e.getValue()));
            }
            return out.entrySet();
        }

        @Override
        public int size() {
            if (value instanceof Map<?, ?> m) return m.size();
            if (value instanceof List<?> l) return l.size();
            return 0;
        }

        @Override
        public List<PredJsonNode> elements() {
            if (!(value instanceof List<?> l)) return List.of();
            List<PredJsonNode> out = new ArrayList<>(l.size());
            for (Object item : l) {
                out.add(ofJavaTree(item));
            }
            return Collections.unmodifiableList(out);
        }

        @Override
        public String toJsonString() {
            return JsonSnbtCodec.toJsonString(value);
        }

        @Override
        public Object unwrapRaw() {
            return value;
        }
    }
}
