package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractSet;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Identity set for per-referent owner ledgers.
 *
 * <p>Most referents have a handful of owner slots, and a call adds and removes
 * one or two short-lived slots on its invocant and CV. Up to
 * {@link #INLINE_CAPACITY} elements are kept in an array and found by a
 * reference scan, without hashing or allocating an entry per element. A larger
 * set moves to an {@link IdentityTokenMap}-backed set and stays there.
 *
 * <p>Elements are compared with {@code ==}. Like {@link IdentityTokenMap},
 * this class is not synchronized and its iteration order is unspecified.
 */
final class SmallIdentitySet<E> extends AbstractSet<E> {
    static final int INLINE_CAPACITY = 8;

    private Object[] inline = new Object[4];
    private int size;
    private int modCount;
    /** Set once the inline array overflows; all operations then delegate. */
    private Set<E> large;

    private int indexOf(Object element) {
        Object[] elements = inline;
        for (int i = 0, n = size; i < n; i++) {
            if (elements[i] == element) return i;
        }
        return -1;
    }

    @Override
    public int size() {
        return large != null ? large.size() : size;
    }

    @Override
    public boolean isEmpty() {
        return large != null ? large.isEmpty() : size == 0;
    }

    @Override
    public boolean contains(Object element) {
        return large != null ? large.contains(element) : indexOf(element) >= 0;
    }

    @Override
    public boolean add(E element) {
        if (large != null) return large.add(element);
        if (indexOf(element) >= 0) return false;
        if (size == inline.length) {
            if (size == INLINE_CAPACITY) {
                Set<E> promoted = IdentityTokenMap.newSet();
                for (int i = 0; i < size; i++) {
                    @SuppressWarnings("unchecked")
                    E existing = (E) inline[i];
                    promoted.add(existing);
                }
                promoted.add(element);
                large = promoted;
                inline = null;
                size = 0;
                modCount++;
                return true;
            }
            inline = java.util.Arrays.copyOf(inline, INLINE_CAPACITY);
        }
        inline[size++] = element;
        modCount++;
        return true;
    }

    @Override
    public boolean remove(Object element) {
        if (large != null) return large.remove(element);
        int index = indexOf(element);
        if (index < 0) return false;
        removeAt(index);
        return true;
    }

    private void removeAt(int index) {
        int last = --size;
        inline[index] = inline[last];
        inline[last] = null;
        modCount++;
    }

    @Override
    public void clear() {
        if (large != null) {
            large.clear();
            return;
        }
        java.util.Arrays.fill(inline, 0, size, null);
        size = 0;
        modCount++;
    }

    @Override
    public Object[] toArray() {
        return large != null ? large.toArray() : java.util.Arrays.copyOf(inline, size);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] toArray(T[] target) {
        if (large != null) return large.toArray(target);
        T[] result = target.length >= size ? target
                : (T[]) java.lang.reflect.Array.newInstance(
                        target.getClass().getComponentType(), size);
        System.arraycopy(inline, 0, result, 0, size);
        if (result.length > size) result[size] = null;
        return result;
    }

    @Override
    public Iterator<E> iterator() {
        if (large != null) return large.iterator();
        return new Iterator<>() {
            private int next;
            private int last = -1;
            private int expectedModCount = modCount;

            @Override
            public boolean hasNext() {
                return next < size;
            }

            @Override
            @SuppressWarnings("unchecked")
            public E next() {
                if (modCount != expectedModCount) throw new ConcurrentModificationException();
                if (next >= size) throw new NoSuchElementException();
                last = next++;
                return (E) inline[last];
            }

            @Override
            public void remove() {
                if (last < 0) throw new IllegalStateException();
                if (modCount != expectedModCount) throw new ConcurrentModificationException();
                // removeAt moves the final element into this position; visit it next.
                removeAt(last);
                next = last;
                last = -1;
                expectedModCount = modCount;
            }
        };
    }
}
