package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.RuntimeEnvironment;

import java.io.IOException;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** State for UUID versions 1, 6, and 7 and their optional clock file. */
final class UUIDClock {
    static final int MAX_PERSIST_PATH = 503;
    private static final long MICROS_PER_SECOND = 1000000;
    private static final long TICKS_PER_SECOND = 10000000;
    private static final int SEQUENCE_MASK = 0x3fff;
    private static final int MAX_ADJUSTMENT = 10;
    private static final int NODE_BYTES = 6;
    private static final Pattern CLOCK_RECORD =
            Pattern.compile("clock: ([0-9a-fA-F]{1,4}) tv: (\\d+) (\\d+) adj: (\\d+)[ \\r]*\\n");
    private static final Object FILE_MUTEX = new Object();
    private static final Set<OpenOption> EXISTING_FILE =
            Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    private static final Set<OpenOption> CREATE_FILE =
            Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);

    private final SecureRandom random = new SecureRandom();
    private final byte[] realNode = findNode();
    private byte[] node = realNode != null ? realNode : newNode();
    private boolean uniqueNode;
    private int sequence = random.nextInt(SEQUENCE_MASK + 1);
    private long lastMicros = -1;
    private int adjustment;
    private long previousTicks;
    private String persistPath;
    private long deferTicks;

    record Stamp(long ticks, int sequence, byte[] node) {}
    private record ClockRecord(int sequence, long micros, int adjustment) {}

    synchronized void useRandomNode(boolean unique) {
        uniqueNode = unique;
        if (!unique) {
            node = newNode();
        }
    }

    synchronized byte[] realNode() {
        return realNode == null ? null : realNode.clone();
    }

    synchronized long randomLong() {
        return random.nextLong();
    }

    synchronized String persistencePath() {
        return persistPath;
    }

    synchronized void setPersistencePath(String path) {
        persistPath = path;
    }

    synchronized double deferSeconds() {
        double ticks = deferTicks >= 0 ? deferTicks : (deferTicks & Long.MAX_VALUE) + 0x1.0p63;
        return ticks / TICKS_PER_SECOND;
    }

    synchronized void setDeferSeconds(double seconds) {
        deferTicks = (long) (seconds * TICKS_PER_SECOND);
    }

    synchronized Stamp nextStamp(boolean includeNode) {
        long now = currentMicros();
        long result = persistPath == null ? advance(now) : withPersistence(now);
        previousTicks = result;
        byte[] currentNode = includeNode ? (uniqueNode ? newNode() : node.clone()) : null;
        return new Stamp(result, sequence, currentNode);
    }

    private long withPersistence(long now) {
        try {
            Path path = RuntimeEnvironment.resolve(persistPath);
            synchronized (FILE_MUTEX) {
                FileChannel channel = openState(path, due(now * 10));
                if (channel == null) {
                    return advance(now);
                }
                long result = -1;
                try (channel; FileLock lock = channel.lock()) {
                    adoptState(readState(channel));
                    result = advance(now);
                    if (due(result)) {
                        writeState(channel);
                    }
                } catch (IOException ignored) {
                    // A failed save still returns the stamp already allocated.
                }
                return result < 0 ? advance(now) : result;
            }
        } catch (IOException | InvalidPathException | SecurityException ignored) {
            // UUID ignores persistence paths that cannot be used.
            return advance(now);
        }
    }

    private static FileChannel openState(Path path, boolean create) throws IOException {
        try {
            BasicFileAttributes attributes =
                    Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isRegularFile() ? FileChannel.open(path, EXISTING_FILE) : null;
        } catch (NoSuchFileException missing) {
            if (!create) {
                return null;
            }
            FileAttribute<?>[] attributes = Files.getFileStore(path.getParent())
                    .supportsFileAttributeView("posix")
                    ? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-rw----")) }
                    : new FileAttribute<?>[0];
            try {
                return FileChannel.open(path, CREATE_FILE, attributes);
            } catch (FileAlreadyExistsException raced) {
                return openState(path, false);
            }
        }
    }

    private boolean due(long ticks) {
        return Long.compareUnsigned(ticks - previousTicks, deferTicks) >= 0;
    }

    private long advance(long now) {
        if (now == lastMicros) {
            adjustment++;
            if (adjustment == MAX_ADJUSTMENT) {
                advanceSequence();
                adjustment = 0;
            }
        } else {
            if (now < lastMicros) {
                advanceSequence();
            }
            lastMicros = now;
            adjustment = 0;
        }
        return ticks();
    }

    private long ticks() {
        return lastMicros * 10 + adjustment;
    }

    private void advanceSequence() {
        sequence = (sequence + 1) & SEQUENCE_MASK;
    }

    private void adoptState(ClockRecord record) {
        if (record != null && (record.micros() > lastMicros
                || (record.micros() == lastMicros && record.adjustment() > adjustment))) {
            lastMicros = record.micros();
            adjustment = record.adjustment();
            sequence = record.sequence();
        }
    }

    private static ClockRecord readState(FileChannel channel) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(128);
        while (bytes.hasRemaining() && channel.read(bytes) > 0) {
            // The state record is one short line. Ignore anything after it.
        }
        bytes.flip();
        Matcher matcher = CLOCK_RECORD.matcher(StandardCharsets.US_ASCII.decode(bytes));
        if (!matcher.lookingAt()) {
            return null;
        }

        try {
            int sequence = Integer.parseInt(matcher.group(1), 16) & SEQUENCE_MASK;
            long seconds = Long.parseLong(matcher.group(2));
            long micros = Long.parseLong(matcher.group(3));
            int adjustment = Integer.parseInt(matcher.group(4));
            if (micros >= MICROS_PER_SECOND || adjustment >= MAX_ADJUSTMENT
                    || seconds > Long.MAX_VALUE / TICKS_PER_SECOND - 1) {
                return null;
            }
            return new ClockRecord(sequence, seconds * MICROS_PER_SECOND + micros, adjustment);
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    private void writeState(FileChannel channel) throws IOException {
        String record = String.format(Locale.ROOT, "clock: %04x tv: %016d %08d adj: %08d\n",
                sequence, lastMicros / MICROS_PER_SECOND, lastMicros % MICROS_PER_SECOND, adjustment);
        ByteBuffer bytes = StandardCharsets.US_ASCII.encode(record);
        channel.position(0);
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
        channel.truncate(channel.position());
    }

    private static long currentMicros() {
        Instant now = Instant.now();
        return now.getEpochSecond() * MICROS_PER_SECOND + now.getNano() / 1000;
    }

    private byte[] newNode() {
        byte[] randomNode = new byte[NODE_BYTES];
        random.nextBytes(randomNode);
        randomNode[0] |= 1;
        return randomNode;
    }

    private static byte[] findNode() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface candidate = interfaces.nextElement();
                byte[] address = candidate.getHardwareAddress();
                if (address != null && address.length == NODE_BYTES && !Arrays.equals(address, new byte[NODE_BYTES])) {
                    return address;
                }
            }
        } catch (SocketException | SecurityException ignored) {
            // Use a random multicast node if Java cannot access a hardware address.
        }
        return null;
    }
}
