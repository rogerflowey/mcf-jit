package com.mcfjit.turbo.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Bounded, lock-free-read identity cache for immutable reload-scoped metadata (such as
 * predicate determinism classifications and canonical value-check keys).
 * <p>
 * Lookups ({@link #get(Object)}) perform ZERO allocations, ZERO locks, and ZERO CAS operations —
 * just a single volatile array read, {@link System#identityHashCode(Object)}, and pointer equality
 * ({@code ==}) traversal over immutable {@link Node} chains with proper acquire/release fences.
 * Writes synchronize briefly and reset the table if {@code maxEntries} is exceeded so memory stays
 * strictly bounded.
 *
 * @param <K> key type compared strictly by object identity ({@code ==})
 * @param <V> non-null cached value type
 */
public final class IdentityLookupCache<K, V> {

    private static final VarHandle NODE_ARRAY_VH = MethodHandles.arrayElementVarHandle(Node[].class);

    private static final class Node {
        final Object key;
        final Object value;
        final Node next;

        Node(Object key, Object value, Node next) {
            this.key = key;
            this.value = value;
            this.next = next;
        }
    }

    private final int initialCapacity;
    private final int maxEntries;
    private volatile Node[] table;
    private volatile int size;

    public IdentityLookupCache(int initialCapacity, int maxEntries) {
        int cap = tableSizeFor(Math.max(16, initialCapacity));
        this.initialCapacity = cap;
        this.maxEntries = maxEntries <= 0 ? Integer.MAX_VALUE : Math.max(cap, maxEntries);
        this.table = new Node[cap];
    }

    /** Creates an unbounded lock-free-read identity map (never evicts live entries). */
    public static <K, V> IdentityLookupCache<K, V> unbounded(int initialCapacity) {
        return new IdentityLookupCache<>(initialCapacity, Integer.MAX_VALUE);
    }

    @SuppressWarnings("unchecked")
    public V get(K key) {
        if (key == null) return null;
        Node[] t = this.table;
        int idx = mix(System.identityHashCode(key)) & (t.length - 1);
        for (Node n = (Node) NODE_ARRAY_VH.getAcquire(t, idx); n != null; n = n.next) {
            if (n.key == key) {
                return (V) n.value;
            }
        }
        return null;
    }

    public synchronized void put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        Node[] t = this.table;
        int idx = mix(System.identityHashCode(key)) & (t.length - 1);
        Node head = t[idx];
        for (Node n = head; n != null; n = n.next) {
            if (n.key == key) {
                if (n.value == value || n.value.equals(value)) {
                    return;
                }
                // Replace chain without mutating published immutable nodes
                NODE_ARRAY_VH.setRelease(t, idx, rebuildReplacing(head, key, value));
                return;
            }
        }
        boolean replacedTable = false;
        if (this.size >= this.maxEntries) {
            t = new Node[this.initialCapacity];
            this.size = 0;
            idx = mix(System.identityHashCode(key)) & (t.length - 1);
            replacedTable = true;
        } else if ((this.size + 1) > ((t.length * 3) >>> 2)) {
            t = resize(t);
            idx = mix(System.identityHashCode(key)) & (t.length - 1);
            replacedTable = true;
        }
        Node newHead = new Node(key, value, t[idx]);
        if (replacedTable) {
            t[idx] = newHead;
            this.table = t;
            this.size++;
        } else {
            NODE_ARRAY_VH.setRelease(t, idx, newHead);
            this.size++;
        }
    }

    @SuppressWarnings("unchecked")
    public synchronized V computeIfAbsent(K key, Supplier<V> factory) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(factory, "factory");
        Node[] t = this.table;
        int idx = mix(System.identityHashCode(key)) & (t.length - 1);
        Node head = t[idx];
        for (Node n = head; n != null; n = n.next) {
            if (n.key == key) {
                return (V) n.value;
            }
        }
        V created = Objects.requireNonNull(factory.get(), "factory value");
        boolean replacedTable = false;
        if (this.maxEntries != Integer.MAX_VALUE && this.size >= this.maxEntries) {
            t = new Node[this.initialCapacity];
            this.size = 0;
            idx = mix(System.identityHashCode(key)) & (t.length - 1);
            replacedTable = true;
        } else if ((this.size + 1) > ((t.length * 3) >>> 2)) {
            t = resize(t);
            idx = mix(System.identityHashCode(key)) & (t.length - 1);
            replacedTable = true;
        }
        Node newHead = new Node(key, created, t[idx]);
        if (replacedTable) {
            t[idx] = newHead;
            this.table = t;
            this.size++;
        } else {
            NODE_ARRAY_VH.setRelease(t, idx, newHead);
            this.size++;
        }
        return created;
    }

    public synchronized void remove(K key) {
        if (key == null) return;
        Node[] t = this.table;
        int idx = mix(System.identityHashCode(key)) & (t.length - 1);
        Node head = t[idx];
        boolean found = false;
        for (Node n = head; n != null; n = n.next) {
            if (n.key == key) {
                found = true;
                break;
            }
        }
        if (!found) {
            return;
        }
        Node rebuilt = null;
        for (Node n = head; n != null; n = n.next) {
            if (n.key != key) {
                rebuilt = new Node(n.key, n.value, rebuilt);
            }
        }
        NODE_ARRAY_VH.setRelease(t, idx, rebuilt);
        this.size--;
    }

    public synchronized void clear() {
        if (this.size > 0) {
            this.table = new Node[this.initialCapacity];
            this.size = 0;
        }
    }

    public int size() {
        return this.size;
    }

    public boolean isEmpty() {
        return this.size == 0;
    }

    private static Node rebuildReplacing(Node head, Object key, Object newValue) {
        Node result = new Node(key, newValue, null);
        for (Node n = head; n != null; n = n.next) {
            if (n.key != key) {
                result = new Node(n.key, n.value, result);
            }
        }
        return result;
    }

    private static Node[] resize(Node[] oldTable) {
        int newCap = oldTable.length << 1;
        int mask = newCap - 1;
        Node[] next = new Node[newCap];
        for (int i = 0; i < oldTable.length; i++) {
            for (Node n = oldTable[i]; n != null; n = n.next) {
                int idx = mix(System.identityHashCode(n.key)) & mask;
                next[idx] = new Node(n.key, n.value, next[idx]);
            }
        }
        return next;
    }

    private static int mix(int h) {
        return h ^ (h >>> 16);
    }

    private static int tableSizeFor(int cap) {
        int n = Integer.highestOneBit(cap - 1) << 1;
        return n <= 0 ? 16 : n;
    }
}
