package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class RuntimeHashReadonlySemanticsTest {
    @Test
    void restrictedHashExistsChecksDoNotFetchMissingKeys() {
        RuntimeHash hash = restrictedHash();
        hash.elements.put("present", new RuntimeScalar("value"));

        assertTrue(hash.exists("present").getBoolean());
        assertFalse(hash.exists("missing").getBoolean());
        assertEquals(RuntimeScalarType.UNDEF, hash.getForExists("missing").type);
    }

    @Test
    void readonlyHashValuesBlockDeletionWithPerlDiagnostic() {
        RuntimeHash hash = restrictedHash();
        RuntimeScalar value = new RuntimeScalar("value");
        value.type = RuntimeScalarType.READONLY_SCALAR;
        value.value = new RuntimeScalar("value");
        hash.elements.put("present", value);

        PerlCompilerException exception = assertThrows(
                PerlCompilerException.class, () -> hash.delete("present"));
        assertEquals("Attempt to delete readonly key 'present' from a restricted hash",
                exception.getMessage().stripTrailing());
    }

    private static RuntimeHash restrictedHash() {
        RuntimeHash hash = new RuntimeHash();
        hash.legalHashKeys = new LinkedHashSet<>(Set.of("present"));
        hash.svReadonlyKeyRestriction = true;
        hash.type = RuntimeHash.READONLY_HASH;
        return hash;
    }
}
