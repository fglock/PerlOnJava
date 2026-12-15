package org.perlonjava.backend.jvm;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class IntegerOnlyLexicalCleanupTest {
    @Test
    void excludesOnlyProvenIntegerScalarsFromValueCleanup() {
        EmitterContext context = new EmitterContext(new JavaClassInfo(),
                new ScopedSymbolTable(), null, null, RuntimeContextType.VOID, true,
                new ErrorMessageUtil("integer_only_cleanup.t", List.of()),
                new CompilerOptions(), new RuntimeArray());
        context.javaClassInfo.integerOnlyLexicalNames = Set.of("count");

        assertEquals(List.of(5, 6), EmitStatement.withoutIntegerOnlyScalars(
                context, List.of(4, 5, 6), Map.of(4, "$count", 5, "$object", 6, "@items")));
    }
}
