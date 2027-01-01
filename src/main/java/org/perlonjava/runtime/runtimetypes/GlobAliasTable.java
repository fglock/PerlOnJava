package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Glob alias storage ({@code *a = *b}) with a reverse index from each target
 * to the names that alias it. {@code local $Pkg::name} asks for the alias
 * group of the localized name on every save and restore, and modules such as
 * English alias common globals like {@code *_}. The reverse index keeps that
 * lookup proportional to the size of the group instead of a scan over every
 * recorded alias. The views are read-only so all mutations keep the index
 * current.
 */
final class GlobAliasTable extends AbstractMap<String, String> {
    private final HashMap<String, String> aliases = new HashMap<>();
    private final HashMap<String, LinkedHashSet<String>> namesByTarget = new HashMap<>();

    @Override
    public String get(Object key) {
        return aliases.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return aliases.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return namesByTarget.containsKey(value);
    }

    @Override
    public int size() {
        return aliases.size();
    }

    @Override
    public boolean isEmpty() {
        return aliases.isEmpty();
    }

    @Override
    public String put(String key, String value) {
        String previous = aliases.put(key, value);
        if (previous != null) {
            unindex(key, previous);
        }
        namesByTarget.computeIfAbsent(value, k -> new LinkedHashSet<>()).add(key);
        return previous;
    }

    @Override
    public String remove(Object key) {
        String previous = aliases.remove(key);
        if (previous != null) {
            unindex((String) key, previous);
        }
        return previous;
    }

    @Override
    public void clear() {
        aliases.clear();
        namesByTarget.clear();
    }

    @Override
    public Set<Map.Entry<String, String>> entrySet() {
        return Collections.unmodifiableMap(aliases).entrySet();
    }

    @Override
    public Set<String> keySet() {
        return Collections.unmodifiableSet(aliases.keySet());
    }

    /**
     * Returns {@code canonical} followed by every name whose alias chain ends
     * at it, which is the set of names reached by walking the reverse index.
     */
    List<String> groupOf(String canonical) {
        LinkedHashSet<String> group = new LinkedHashSet<>();
        group.add(canonical);
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(canonical);
        while (!pending.isEmpty()) {
            Set<String> names = namesByTarget.get(pending.poll());
            if (names == null) continue;
            for (String name : names) {
                if (group.add(name)) {
                    pending.add(name);
                }
            }
        }
        return new ArrayList<>(group);
    }

    private void unindex(String key, String target) {
        Set<String> names = namesByTarget.get(target);
        if (names != null && names.remove(key) && names.isEmpty()) {
            namesByTarget.remove(target);
        }
    }
}
