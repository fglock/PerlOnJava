package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * Identity-keyed hash map for runtime lifecycle indexes.
 *
 * <p>Keys are compared with {@code ==}, as in {@link java.util.IdentityHashMap}.
 * The difference is the hash: {@link RuntimeBase} and {@link PerlOwnerSlot}
 * keys use a counter-assigned token instead of
 * {@link System#identityHashCode(Object)}. Ownership bookkeeping hashes many
 * freshly allocated objects exactly once or twice, and the first identity hash
 * of an object leaves compiled code for the VM (on macOS/AArch64 this also
 * toggles W^X protection). Keys implementing {@link TokenKey} supply their own
 * token; other key types fall back to the identity hash.
 *
 * <p>Like {@code IdentityHashMap}, this class is not synchronized and its
 * iteration order is unspecified.
 */
final class IdentityTokenMap<K, V> extends AbstractMap<K, V> {

    private static final class Node<K, V> implements Map.Entry<K, V> {
        final int hash;
        final K key;
        V value;
        Node<K, V> next;

        Node(int hash, K key, V value, Node<K, V> next) {
            this.hash = hash;
            this.key = key;
            this.value = value;
            this.next = next;
        }

        @Override
        public K getKey() {
            return key;
        }

        @Override
        public V getValue() {
            return value;
        }

        @Override
        public V setValue(V newValue) {
            V old = value;
            value = newValue;
            return old;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Map.Entry<?, ?> e
                    && key == e.getKey() && Objects.equals(value, e.getValue());
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(key) ^ Objects.hashCode(value);
        }

        @Override
        public String toString() {
            return key + "=" + value;
        }
    }

    private static final int INITIAL_CAPACITY = 8;

    private Node<K, V>[] table;
    private int size;
    private int modCount;
    private Set<Map.Entry<K, V>> entrySet;

    /** Identity set backed by this map type. */
    static <E> Set<E> newSet() {
        return Collections.newSetFromMap(new IdentityTokenMap<>());
    }

    /** A key that supplies its own identity hash without asking the VM for one. */
    interface TokenKey {
        int identityToken();
    }

    private static final java.util.concurrent.atomic.AtomicInteger NEXT_KEY_TOKEN =
            new java.util.concurrent.atomic.AtomicInteger();

    /** A nonzero token for a {@link TokenKey} that has no owner to borrow one from. */
    static int newKeyToken() {
        int token;
        do {
            token = NEXT_KEY_TOKEN.incrementAndGet() * 0x9E3779B1;
        } while (token == 0);
        return token;
    }

    static int hash(Object key) {
        int h;
        if (key instanceof RuntimeBase base) {
            h = base.identityToken();
        } else if (key instanceof PerlOwnerSlot slot) {
            h = slot.identityToken();
        } else if (key instanceof TokenKey tokenKey) {
            h = tokenKey.identityToken();
        } else {
            h = System.identityHashCode(key);
        }
        return h ^ (h >>> 16);
    }

    /**
     * Whether {@code key} can be present in any token map. Insertion hashes
     * the key, which assigns its token, so a runtime value that has no token
     * yet was never inserted. Lookups use this to avoid assigning a token to
     * a freshly allocated value only to report that it is absent.
     */
    private static boolean neverHashed(Object key) {
        return key instanceof RuntimeBase base && !base.hasIdentityToken();
    }

    private Node<K, V> findNode(Object key) {
        Node<K, V>[] tab = table;
        if (tab == null || size == 0 || neverHashed(key)) return null;
        int h = hash(key);
        for (Node<K, V> n = tab[h & (tab.length - 1)]; n != null; n = n.next) {
            if (n.key == key) return n;
        }
        return null;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isEmpty() {
        return size == 0;
    }

    @Override
    public boolean containsKey(Object key) {
        return findNode(key) != null;
    }

    @Override
    public V get(Object key) {
        Node<K, V> n = findNode(key);
        return n == null ? null : n.value;
    }

    @Override
    public V getOrDefault(Object key, V defaultValue) {
        Node<K, V> n = findNode(key);
        return n == null ? defaultValue : n.value;
    }

    @SuppressWarnings("unchecked")
    private void resize() {
        Node<K, V>[] old = table;
        int newCap = old == null ? INITIAL_CAPACITY : old.length << 1;
        Node<K, V>[] tab = (Node<K, V>[]) new Node[newCap];
        if (old != null) {
            for (Node<K, V> head : old) {
                for (Node<K, V> n = head; n != null; ) {
                    Node<K, V> next = n.next;
                    int idx = n.hash & (newCap - 1);
                    n.next = tab[idx];
                    tab[idx] = n;
                    n = next;
                }
            }
        }
        table = tab;
    }

    @Override
    public V put(K key, V value) {
        int h = hash(key);
        Node<K, V>[] tab = table;
        if (tab != null) {
            for (Node<K, V> n = tab[h & (tab.length - 1)]; n != null; n = n.next) {
                if (n.key == key) {
                    V old = n.value;
                    n.value = value;
                    return old;
                }
            }
        }
        if (tab == null || size >= (tab.length >> 1) + (tab.length >> 2)) {
            resize();
            tab = table;
        }
        int idx = h & (tab.length - 1);
        tab[idx] = new Node<>(h, key, value, tab[idx]);
        size++;
        modCount++;
        return null;
    }

    private Node<K, V> removeNode(Object key) {
        Node<K, V>[] tab = table;
        if (tab == null || size == 0 || neverHashed(key)) return null;
        int h = hash(key);
        int idx = h & (tab.length - 1);
        Node<K, V> prev = null;
        for (Node<K, V> n = tab[idx]; n != null; prev = n, n = n.next) {
            if (n.key == key) {
                if (prev == null) tab[idx] = n.next;
                else prev.next = n.next;
                size--;
                modCount++;
                return n;
            }
        }
        return null;
    }

    @Override
    public V remove(Object key) {
        Node<K, V> n = removeNode(key);
        return n == null ? null : n.value;
    }

    @Override
    public void clear() {
        if (size == 0) return;
        Node<K, V>[] tab = table;
        if (tab != null) java.util.Arrays.fill(tab, null);
        size = 0;
        modCount++;
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        Set<Map.Entry<K, V>> es = entrySet;
        if (es == null) {
            es = new AbstractSet<>() {
                @Override
                public Iterator<Map.Entry<K, V>> iterator() {
                    return new EntryIterator();
                }

                @Override
                public int size() {
                    return size;
                }

                @Override
                public void clear() {
                    IdentityTokenMap.this.clear();
                }

                @Override
                public boolean contains(Object o) {
                    if (!(o instanceof Map.Entry<?, ?> e)) return false;
                    Node<K, V> n = findNode(e.getKey());
                    return n != null && Objects.equals(n.value, e.getValue());
                }

                @Override
                public boolean remove(Object o) {
                    if (!contains(o)) return false;
                    removeNode(((Map.Entry<?, ?>) o).getKey());
                    return true;
                }
            };
            entrySet = es;
        }
        return es;
    }

    private final class EntryIterator implements Iterator<Map.Entry<K, V>> {
        private Node<K, V> next;
        private Node<K, V> current;
        private int index;
        private int expectedModCount = modCount;

        EntryIterator() {
            advanceFrom(null);
        }

        private void advanceFrom(Node<K, V> node) {
            Node<K, V> n = node == null ? null : node.next;
            Node<K, V>[] tab = table;
            while (n == null && tab != null && index < tab.length) {
                n = tab[index++];
            }
            next = n;
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public Map.Entry<K, V> next() {
            if (modCount != expectedModCount) throw new ConcurrentModificationException();
            Node<K, V> n = next;
            if (n == null) throw new NoSuchElementException();
            current = n;
            advanceFrom(n);
            return n;
        }

        @Override
        public void remove() {
            if (current == null) throw new IllegalStateException();
            if (modCount != expectedModCount) throw new ConcurrentModificationException();
            removeNode(current.key);
            current = null;
            expectedModCount = modCount;
        }
    }
}
