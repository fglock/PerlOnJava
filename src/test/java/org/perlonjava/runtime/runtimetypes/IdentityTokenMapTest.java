package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
public class IdentityTokenMapTest {

    @Test
    void comparesKeysByIdentityEvenWhenEqualsIsOverridden() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            comparesKeysByIdentityEvenWhenEqualsIsOverriddenBody();
        }
    }

    private void comparesKeysByIdentityEvenWhenEqualsIsOverriddenBody() {
        // Named globs compare equal by name; identity indexes must not merge them.
        RuntimeGlob first = new RuntimeGlob("main::same_name");
        RuntimeGlob second = new RuntimeGlob("main::same_name");
        assertEquals(first, second);

        Set<RuntimeScalar> set = IdentityTokenMap.newSet();
        assertTrue(set.add(first));
        assertTrue(set.add(second));
        assertFalse(set.add(first));
        assertEquals(2, set.size());
        assertTrue(set.remove(first));
        assertFalse(set.contains(first));
        assertTrue(set.contains(second));
    }

    @Test
    void supportsMixedKeyTypesAndNullKey() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            supportsMixedKeyTypesAndNullKeyBody();
        }
    }

    private void supportsMixedKeyTypesAndNullKeyBody() {
        Map<Object, Integer> map = new IdentityTokenMap<>();
        RuntimeScalar scalar = new RuntimeScalar(1);
        PerlOwnerSlot slot = new PerlOwnerSlot(PerlOwnerSlot.Kind.UNTRACKED_REFERENCE);
        String plain = new String("plain");
        map.put(scalar, 1);
        map.put(slot, 2);
        map.put(plain, 3);
        map.put(null, 4);
        assertEquals(1, map.get(scalar));
        assertEquals(2, map.get(slot));
        assertEquals(3, map.get(plain));
        assertNull(map.get(new String("plain")));
        assertEquals(4, map.get(null));
        assertTrue(map.containsKey(null));
        assertEquals(4, map.size());
        assertEquals(6, map.merge(scalar, 5, Integer::sum));
        assertEquals(6, map.get(scalar));
        assertEquals(4, map.remove(null));
        assertFalse(map.containsKey(null));
    }

    @Test
    void growsAndIteratesWithRemoval() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            growsAndIteratesWithRemovalBody();
        }
    }

    private void growsAndIteratesWithRemovalBody() {
        Map<RuntimeScalar, Integer> map = new IdentityTokenMap<>();
        List<RuntimeScalar> keys = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            RuntimeScalar key = new RuntimeScalar(i);
            keys.add(key);
            assertNull(map.put(key, i));
        }
        assertEquals(5000, map.size());
        for (int i = 0; i < keys.size(); i++) {
            assertEquals(i, map.get(keys.get(i)));
        }

        int seen = 0;
        for (Iterator<Map.Entry<RuntimeScalar, Integer>> it = map.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<RuntimeScalar, Integer> entry = it.next();
            seen++;
            if (entry.getValue() % 2 == 0) it.remove();
        }
        assertEquals(5000, seen);
        assertEquals(2500, map.size());
        for (int i = 0; i < keys.size(); i++) {
            assertEquals(i % 2 != 0, map.containsKey(keys.get(i)));
        }

        map.clear();
        assertTrue(map.isEmpty());
        assertFalse(map.entrySet().iterator().hasNext());
        map.put(keys.get(0), 7);
        assertEquals(7, map.get(keys.get(0)));
    }
}
