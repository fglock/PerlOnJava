package org.perlonjava.runtime.perlmodule;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** DB_RECNO's flat source file, with zero-based Perl record indexes. */
final class DBFileRecords implements AutoCloseable {
    private static final byte[] EMPTY = new byte[0];

    private final Path file;
    private final int fixedLength;
    private final byte boundary;
    private final List<byte[]> records = new ArrayList<>();
    private boolean dirty;

    DBFileRecords(Path path, DBFileStorage.OpenMode mode, int fixedLength, byte boundary) throws IOException {
        this.fixedLength = fixedLength;
        this.boundary = boundary;
        DBFileStorage.prepareFile(path, mode);
        this.file = path == null ? null : path.toRealPath();
        if (file != null) {
            if (mode.truncate() && !mode.readOnly()) {
                dirty = true;
                sync();
            } else {
                read(Files.readAllBytes(file));
            }
        }
    }

    private void read(byte[] contents) {
        if (fixedLength > 0) {
            for (int start = 0; start < contents.length; start += fixedLength) {
                int end = start + Math.min(contents.length - start, fixedLength);
                records.add(pad(Arrays.copyOfRange(contents, start, end)));
            }
        } else {
            int start = 0;
            for (int i = 0; i < contents.length; i++) {
                if (contents[i] == boundary) {
                    records.add(Arrays.copyOfRange(contents, start, i));
                    start = i + 1;
                }
            }
            if (start < contents.length) {
                records.add(Arrays.copyOfRange(contents, start, contents.length));
            }
        }
    }

    private byte[] pad(byte[] value) {
        if (fixedLength == 0 || value.length == fixedLength) {
            return value;
        }
        byte[] record = Arrays.copyOf(value, fixedLength);
        if (value.length < fixedLength) {
            Arrays.fill(record, value.length, record.length, boundary);
        }
        return record;
    }

    boolean fits(byte[] value) {
        return fixedLength == 0 || value.length <= fixedLength;
    }

    int size() {
        return records.size();
    }

    byte[] get(int index) {
        return index >= 0 && index < size() ? records.get(index) : null;
    }

    void set(int index, byte[] value) {
        while (records.size() < index) {
            records.add(pad(EMPTY));
        }
        if (index == records.size()) {
            insert(index, value);
        } else {
            records.set(index, pad(value));
            dirty = true;
        }
    }

    void insert(int index, byte[] value) {
        records.add(index, pad(value));
        dirty = true;
    }

    byte[] delete(int index) {
        dirty = true;
        return records.remove(index);
    }

    void sync() throws IOException {
        if (!dirty || file == null) {
            return;
        }
        Path temporary = file.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.createTempFile(file.getParent(), ".db-file-", ".tmp",
                        PosixFilePermissions.asFileAttribute(Files.getPosixFilePermissions(file)))
                : Files.createTempFile(file.getParent(), ".db-file-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                for (byte[] record : records) {
                    output.write(record);
                    if (fixedLength == 0) {
                        output.write(boundary);
                    }
                }
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException error) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void close() throws IOException {
        sync();
    }
}
