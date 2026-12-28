package org.perlonjava.runtime.runtimetypes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class MortalReturnArgumentLookupTest {
    @Test
    void aFreshScalarResultDoesNotEnumerateAnUnindexedCallerFrame() throws Exception {
        for (boolean interpreter : new boolean[]{true, false}) {
            try (PerlRuntime runtime = new PerlRuntime().initialize();
                 PerlRuntime.Binding ignored = runtime.bind()) {
                CompilerOptions options = new CompilerOptions();
                options.fileName = "<fresh-scalar-result>";
                options.code = "sub { my $number = 5; $number + $number; };";
                options.useInterpreter = interpreter;
                RuntimeScalar code = PerlLanguageProvider.executePerlCode(options, false).scalar();
                MortalList.setActive(true);

                for (int width : new int[]{1, 512, 8192}) {
                    RuntimeArray caller = new RuntimeArray();
                    for (int index = 0; index < width; index++) {
                        caller.elements.add(new RuntimeScalar(index));
                    }
                    RuntimeCode.pushArgs(caller);
                    try {
                        var state = runtime.executionState();
                        var originalFrame = state.pristineArgsStack.peek();
                        assertFalse(state.pristineArgsIdentityIndex.containsKey(originalFrame));
                        RuntimeList result = RuntimeCode.apply(
                                code, new RuntimeArray(), RuntimeContextType.SCALAR);
                        assertEquals(10, result.scalar().getInt());
                        assertSame(originalFrame, state.pristineArgsStack.peek());
                        assertFalse(state.pristineArgsIdentityIndex.containsKey(originalFrame),
                                "fresh return initialized a caller index for width=" + width
                                        + " with interpreter=" + interpreter);
                    } finally {
                        RuntimeCode.popArgs();
                    }
                }
            }
        }
    }

    @Test
    void aPriorMortalSnapshotCanStillBeAnOriginalArgumentAlias() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            RuntimeScalar cell = RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(10));
            RuntimeArray arguments = new RuntimeArray();
            for (int index = 0; index < 512; index++) {
                arguments.elements.add(new RuntimeScalar(index));
            }
            RuntimeScalar other = RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(11));
            arguments.elements.add(cell);
            arguments.elements.add(cell);
            arguments.elements.add(other);
            assertTrue(cell.isMortalReturnSnapshot());
            RuntimeCode.pushArgs(arguments);
            try {
                assertFalse(cell.isMortalReturnSnapshot());
                assertFalse(other.isMortalReturnSnapshot());
                assertTrue(RuntimeCode.isCurrentArgumentAlias(cell));
                assertTrue(RuntimeCode.isCurrentArgumentAlias(arguments.elements.getFirst()));
            } finally {
                RuntimeCode.popArgs();
            }
            assertTrue(cell.isMortalReturnSnapshot());
        }
    }

    @Test
    void explicitChangesToAPublishedFrameRetainTheLegacyIdentityCheck() {
        List<BiConsumer<List<RuntimeScalar>, RuntimeScalar>> edits = List.of(
                (frame, cell) -> frame.set(0, cell),
                (frame, cell) -> frame.addFirst(cell),
                (frame, cell) -> frame.subList(0, 1).replaceAll(previous -> cell),
                (frame, cell) -> {
                    var iterator = frame.listIterator();
                    iterator.next();
                    iterator.set(cell);
                });
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            for (int width : new int[]{1, 512}) {
                for (var edit : edits) {
                    RuntimeArray arguments = new RuntimeArray();
                    for (int index = 0; index < width; index++) {
                        arguments.elements.add(new RuntimeScalar(index));
                    }
                    RuntimeCode.pushArgs(arguments);
                    var original = runtime.executionState().pristineArgsStack.peek();
                    try {
                        RuntimeScalar cell = RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(10));
                        edit.accept(original, cell);
                        assertFalse(cell.isMortalReturnSnapshot());
                        assertTrue(RuntimeCode.isCurrentArgumentAlias(cell));
                    } finally {
                        RuntimeCode.popArgs();
                    }
                }
            }
        }
    }

    @Test
    void externalArgumentListsRemainObservable() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            List<RuntimeScalar> original = new ArrayList<>();
            original.add(new RuntimeScalar(2));
            var frames = runtime.executionState().pristineArgsStack;
            frames.push(original);
            try {
                RuntimeScalar cell = RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(10));
                original.set(0, cell);
                assertFalse(cell.isMortalReturnSnapshot());
                assertTrue(RuntimeCode.isCurrentArgumentAlias(cell));
            } finally {
                assertSame(original, frames.pop());
            }
        }
    }

}
