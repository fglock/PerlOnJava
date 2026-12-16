package org.perlonjava.runtime.operators;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.RuntimeList;

import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class StatCachedPosixFallbackTest {
    @Test
    void specialFileTestsUseCachedModeBitsWithoutPosixAttributes() {
        PerlRuntime runtime = new PerlRuntime().initialize();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            FileTestOperator.State state = FileTestOperator.state();
            state.lastStatOk = true;
            state.lastBasicAttr = regularFileAttributes(23);
            state.lastPosixAttr = null;
            state.lastNativeStatFields = new Stat.NativeStatFields(
                    0, 0, 0100000 | 04000 | 02000 | 01000, 1,
                    0, 0, 0, 23, 0, 0, 0, 0, 0);

            assertTrue(FileTestOperator.fileTestLastHandle("-u").getBoolean());
            assertTrue(FileTestOperator.fileTestLastHandle("-g").getBoolean());
            assertTrue(FileTestOperator.fileTestLastHandle("-k").getBoolean());

            state.lastNativeStatFields = null;
            assertFalse(FileTestOperator.fileTestLastHandle("-u").getBoolean());
            assertFalse(FileTestOperator.fileTestLastHandle("-g").getBoolean());
            assertFalse(FileTestOperator.fileTestLastHandle("-k").getBoolean());
        }
    }

    @Test
    void statUnderscoreUsesBasicAttributesWhenPosixViewIsUnavailable() {
        PerlRuntime runtime = new PerlRuntime().initialize();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            FileTestOperator.State state = FileTestOperator.state();
            state.lastStatOk = true;
            state.lastStatWasLstat = false;
            state.lastStatArg.set(Path.of("cached-stat-fallback").toAbsolutePath().toString());
            state.lastBasicAttr = regularFileAttributes(23);
            state.lastPosixAttr = null;
            state.lastNativeStatFields = null;

            RuntimeList result = Stat.statLastHandle();

            assertEquals(13, result.elements.size());
            assertEquals(0100644, result.elements.get(2).scalar().getInt());
            assertEquals(23, result.elements.get(7).scalar().getLong());
        }
    }

    private static BasicFileAttributes regularFileAttributes(long size) {
        FileTime timestamp = FileTime.fromMillis(1_000);
        return new BasicFileAttributes() {
            @Override
            public FileTime lastModifiedTime() {
                return timestamp;
            }

            @Override
            public FileTime lastAccessTime() {
                return timestamp;
            }

            @Override
            public FileTime creationTime() {
                return timestamp;
            }

            @Override
            public boolean isRegularFile() {
                return true;
            }

            @Override
            public boolean isDirectory() {
                return false;
            }

            @Override
            public boolean isSymbolicLink() {
                return false;
            }

            @Override
            public boolean isOther() {
                return false;
            }

            @Override
            public long size() {
                return size;
            }

            @Override
            public Object fileKey() {
                return null;
            }
        };
    }
}
