package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class GlobAliasTableTest {
    @Test
    void groupContainsCanonicalNameAndEveryChainEndingAtIt() {
        GlobAliasTable table = new GlobAliasTable();
        table.put("main::Mid", "main::Base");
        table.put("main::Leaf", "main::Mid");
        table.put("main::Other", "main::Elsewhere");

        List<String> group = table.groupOf("main::Base");
        assertEquals("main::Base", group.get(0));
        assertEquals(Set.of("main::Base", "main::Mid", "main::Leaf"), new HashSet<>(group));
        assertEquals(3, group.size());
        assertEquals(List.of("main::Solo"), table.groupOf("main::Solo"));
    }

    @Test
    void targetIndexFollowsReplacementRemovalAndClear() {
        GlobAliasTable table = new GlobAliasTable();
        table.put("main::A", "main::B");
        table.put("main::C", "main::B");
        assertTrue(table.containsValue("main::B"));

        assertEquals("main::B", table.put("main::A", "main::D"));
        assertTrue(table.containsValue("main::B"));
        assertTrue(table.containsValue("main::D"));
        assertEquals(Set.of("main::B", "main::C"), new HashSet<>(table.groupOf("main::B")));

        assertEquals("main::B", table.remove("main::C"));
        assertFalse(table.containsValue("main::B"));
        assertEquals(List.of("main::B"), table.groupOf("main::B"));

        table.clear();
        assertTrue(table.isEmpty());
        assertFalse(table.containsValue("main::D"));
        assertEquals(List.of("main::D"), table.groupOf("main::D"));
    }

    @Test
    void selfAliasDoesNotDuplicateTheCanonicalName() {
        GlobAliasTable table = new GlobAliasTable();
        table.put("main::Self", "main::Self");
        table.put("main::Alias", "main::Self");
        assertEquals(Set.of("main::Self", "main::Alias"), new HashSet<>(table.groupOf("main::Self")));
        assertEquals(2, table.groupOf("main::Self").size());
    }

    @Test
    void viewsRejectMutationThatWouldBypassTheIndex() {
        GlobAliasTable table = new GlobAliasTable();
        table.put("main::A", "main::B");
        assertThrows(UnsupportedOperationException.class, () -> table.keySet().remove("main::A"));
        assertThrows(UnsupportedOperationException.class,
                () -> table.entrySet().iterator().next().setValue("main::C"));
        assertTrue(table.containsValue("main::B"));
    }
}
