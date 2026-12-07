package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class PristineArgumentAliasIndexTest {
    @Test
    void mapBlockBorrowingTheSameArgumentArrayReusesItsOwnerFrame() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash referent = new RuntimeHash();
            RuntimeScalar cell = new RuntimeScalar();
            cell.isPackageGlobalRoot = true;
            cell.set(referent.createAnonymousReference());
            RuntimeArray arguments = new RuntimeArray();
            arguments.elements.add(cell);
            boolean outerActive = false;
            boolean innerActive = false;
            try {
                RuntimeCode.pushArgs(arguments);
                outerActive = true;
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
                java.util.List<RuntimeScalar> callerSnapshot =
                        runtime.executionState().pristineArgsStack.peek();

                RuntimeCode.pushMapGrepBlockArgs(arguments);
                innerActive = true;
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS),
                        "the map block borrows its caller's active argument owners");
                assertSame(callerSnapshot, runtime.executionState().pristineArgsStack.peek(),
                        "the map block reuses the caller's immutable argument snapshot");

                RuntimeCode.popArgs();
                innerActive = false;
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
                assertSame(callerSnapshot, runtime.executionState().pristineArgsStack.peek());
            } finally {
                if (innerActive) RuntimeCode.popArgs();
                if (outerActive) RuntimeCode.popArgs();
            }
            assertEquals(0, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
        }
    }

    @Test
    void runtimeOwnedCodeCopyDoesNotQueryPerlArgumentProvenance() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeCode code = new RuntimeCode((args, context) -> new RuntimeList(), null);
            RuntimeScalar codeScalar = new RuntimeScalar(code);
            RuntimeArray arguments = new RuntimeArray();
            arguments.elements.add(codeScalar);
            boolean frameActive = false;
            try {
                RuntimeCode.pushArgs(arguments);
                frameActive = true;
                Object argumentFrame = RuntimeCode.currentArgumentAliasFrame(codeScalar);

                RuntimeScalar perlCopy = new RuntimeScalar(codeScalar);
                RuntimeScalar runtimeCopy = RuntimeScalar.copyForRuntimeOwner(codeScalar);

                assertSame(argumentFrame, perlCopy.copiedFromArgumentFrameToken());
                assertNull(runtimeCopy.copiedFromArgumentFrameToken());
            } finally {
                if (frameActive) RuntimeCode.popArgs();
            }
        }
    }

    @Test
    void nestedArgumentRetentionUsesTheImmutableCallerFrameIdentityIndex() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeArray outerArguments = new RuntimeArray();
            for (int i = 0; i < 8192; i++) {
                outerArguments.elements.add(new RuntimeScalar(i));
            }
            RuntimeScalar first = outerArguments.elements.get(0);
            RuntimeScalar last = outerArguments.elements.get(outerArguments.elements.size() - 1);
            RuntimeScalar absent = new RuntimeScalar(-1);
            boolean outerActive = false;
            boolean innerActive = false;
            try {
                RuntimeCode.pushArgs(outerArguments);
                outerActive = true;

                assertTrue(RuntimeCode.isCurrentArgumentAlias(first));
                assertTrue(RuntimeCode.isCurrentArgumentAlias(last));
                assertFalse(RuntimeCode.isCurrentArgumentAlias(absent));
                Object outerFrame = RuntimeCode.currentArgumentAliasFrame(last);
                assertSame(RuntimeCode.currentArgumentAliasFrame(first), outerFrame);

                RuntimeArray innerArguments = new RuntimeArray();
                innerArguments.elements.addAll(outerArguments.elements);
                RuntimeCode.pushArgs(innerArguments);
                innerActive = true;
                assertTrue(RuntimeCode.isCurrentArgumentAlias(last));

                RuntimeCode.popArgs();
                innerActive = false;
                assertSame(outerFrame, RuntimeCode.currentArgumentAliasFrame(first));
                assertTrue(RuntimeCode.isCurrentArgumentAlias(last));
            } finally {
                if (innerActive) RuntimeCode.popArgs();
                if (outerActive) RuntimeCode.popArgs();
            }

            assertNull(RuntimeCode.currentArgumentAliasFrame(last));
            assertFalse(RuntimeCode.isCurrentArgumentAlias(last));
        }
    }
}
