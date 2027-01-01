package org.perlonjava.runtime.operators;

import org.perlonjava.frontend.astnode.FormatLine;
import org.perlonjava.frontend.astnode.PictureLine;
import org.perlonjava.frontend.parser.StringParser;
import org.perlonjava.runtime.ForkOpenState;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.io.*;
import org.perlonjava.runtime.nativ.NativeUtils;
import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.perlmodule.Socket;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.runtimetypes.*;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.nio.ByteOrder;
import java.net.StandardProtocolFamily;
import java.nio.channels.DatagramChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

public class IOOperator {
    private static final int O_NONBLOCK = NativeUtils.IS_MAC ? 4 : 04000;

    private static void retainLiveIoGlobOwners(RuntimeGlob glob, RuntimeScalar handle) {
        // A literal passed as a symbolic handle name is immutable and does not
        // own the glob. The named package glob is the durable IO owner.
        if (handle instanceof RuntimeScalarReadOnly
                || handle.type == RuntimeScalarType.READONLY_SCALAR) return;
        RuntimeScalar storage = handle instanceof RuntimeBaseProxy proxy
                ? proxy.resolveLvalue() : handle;
        MyVarCleanupStack.retainLiveIoGlobOwners(glob, storage);
        if (storage == handle && !MyVarCleanupStack.isRegistered(storage)
                && storage.lexicalDisplayName != null) {
            RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(0);
            RuntimeBase lexicalCell = RuntimeCode.findActiveLexical(
                    activeCode, storage.lexicalDisplayName);
            if (lexicalCell instanceof RuntimeScalar scalarCell && scalarCell != storage) {
                MyVarCleanupStack.retainLiveIoGlobOwners(glob, scalarCell);
            }
        }
        if (storage != handle) {
            // The proxy is the active open() argument, while storage is the
            // scalar cell that survives its call frame. Keep both lifetimes
            // covered until the proxy alias is retired.
            MyVarCleanupStack.retainLiveIoGlobOwners(glob, handle);
        }
    }

    // File descriptor to RuntimeIO mapping for duplication support
    private static Map<Integer, RuntimeIO> fileDescriptorMap() {
        return PerlRuntime.current().ioRegistryState.operatorFileDescriptors;
    }

    public static RuntimeScalar select(RuntimeList runtimeList, int ctx) {
        return selectInPackage(runtimeList, ctx, "main");
    }

    /**
     * Select a filehandle using the package at the Perl call site to resolve a
     * symbolic handle.  JVM-compiled subroutines do not update the dynamic
     * current-package state, so callers supply their lexical package here.
     */
    public static RuntimeScalar selectInPackage(RuntimeList runtimeList, int ctx, String packageName) {
        if (runtimeList.isEmpty()) {
            // select() with no args returns the currently selected filehandle.
            // In Perl 5 this returns a string name like "main::STDOUT".
            // Keep the Perl-visible handle scalar as well as its underlying IO.
            // Perl returns a name for standard handles and the selected glob
            // reference for lexical handles.
            return RuntimeIO.getSelectedHandleValue();
        }
        if (runtimeList.size() == 4) {
            // select RBITS,WBITS,EBITS,TIMEOUT (syscall)
            // Get the original scalars so we can modify bit vectors in-place
            // (Perl's select() modifies its first 3 args to reflect which fds are ready)
            RuntimeScalar rbits = RuntimeScalar.dereferenceAndFetchOnce(
                    runtimeList.elements.get(0).scalar());
            RuntimeScalar wbits = RuntimeScalar.dereferenceAndFetchOnce(
                    runtimeList.elements.get(1).scalar());
            RuntimeScalar ebits = RuntimeScalar.dereferenceAndFetchOnce(
                    runtimeList.elements.get(2).scalar());
            RuntimeScalar timeout = RuntimeScalar.dereferenceAndFetchOnce(
                    runtimeList.elements.get(3).scalar());

            // Special case: if all bit vectors are undef, just sleep
            if (!rbits.getDefinedBoolean() && !wbits.getDefinedBoolean() && !ebits.getDefinedBoolean()) {
                double sleepTime = timeout.getDouble();
                if (sleepTime > 0) {
                    Thread.interrupted();
                    try {
                        long millis = (long) (sleepTime * 1000);
                        int nanos = (int) ((sleepTime * 1000 - millis) * 1_000_000);
                        Thread.sleep(millis, nanos);
                    } catch (InterruptedException e) {
                        PerlSignalQueue.checkPendingSignals();
                        Thread.interrupted();
                        return new RuntimeScalar(0);
                    }
                }
                // Return 0 to indicate the sleep completed
                return new RuntimeScalar(0);
            }

            // Implement 4-arg select() using NIO Selector
            try {
                return selectWithNIO(rbits, wbits, ebits, timeout);
            } catch (PerlCompilerException e) {
                throw e;
            } catch (Exception e) {
                getGlobalVariable("main::!").set(e.getMessage());
                return new RuntimeScalar(-1);
            }
        }
        // select FILEHANDLE (returns/sets current filehandle)
        RuntimeScalar fh = RuntimeIO.getSelectedHandleValue();
        RuntimeScalar fileHandleArg = RuntimeScalar.dereferenceAndFetchOnce(
                runtimeList.getFirst());
        RuntimeIO newIO = fileHandleArg.getRuntimeIO();
        // Selecting a named but unopened typeglob materializes its IO slot.
        // Perl relies on this for `select select ++$name`, after which
        // *{$name}{IO} is a blessable IO reference rather than undef.
        if (newIO == null && fileHandleArg.value instanceof RuntimeGlob glob
                && glob.globName != null) {
            RuntimeGlob canonical = GlobalVariable.getGlobalIO(glob.globName);
            RuntimeScalar ioSlot = canonical.getIO();
            if (ioSlot == null || !(ioSlot.value instanceof RuntimeIO)) {
                newIO = new RuntimeIO();
                canonical.setIO(newIO);
            } else {
                newIO = (RuntimeIO) ioSlot.value;
            }
        }
        if (newIO == null && fileHandleArg.getDefinedBoolean()) {
            String name = fileHandleArg.toString();
            if (!name.isEmpty()) {
                String effectivePackage = packageName == null || packageName.isEmpty()
                        ? "main" : packageName;
                String fullName = name.contains("::") ? name : effectivePackage + "::" + name;
                RuntimeGlob canonical = GlobalVariable.getGlobalIO(fullName);
                RuntimeScalar ioSlot = canonical.getIO();
                if (ioSlot == null || !(ioSlot.value instanceof RuntimeIO)) {
                    newIO = new RuntimeIO();
                    canonical.setIO(newIO);
                } else {
                    newIO = (RuntimeIO) ioSlot.value;
                }
            }
        }
        // Auto-vivify: when called with an undefined scalar, Perl creates a new anonymous
        // GLOB reference and stores it back in the variable (like `open my $fh, ...` does).
        // This enables the idiom:  select select my $fh_null;  tie *$fh_null, 'SomeClass';
        if (newIO == null && !fileHandleArg.getDefinedBoolean()) {
            RuntimeGlob anonGlob = new RuntimeGlob(null);
            RuntimeIO anonIO = new RuntimeIO();
            anonGlob.setIO(anonIO);
            RuntimeScalar newGlobRef = anonGlob.createReference();
            fileHandleArg.set(newGlobRef);
            newIO = anonIO;
        }
        RuntimeIO.setSelectedHandle(newIO);
        RuntimeScalar selectedValue = selectedHandleValue(fileHandleArg);
        if (!(selectedValue.value instanceof RuntimeGlob)
                && newIO != null && newIO.globName != null
                && !newIO.globName.equals("main::STDIN")
                && !newIO.globName.equals("main::STDOUT")
                && !newIO.globName.equals("main::STDERR")) {
            RuntimeGlob owner = newIO.getOwnerGlob();
            if (owner == null) {
                owner = GlobalVariable.getExistingGlobalIO(newIO.globName);
            }
            if (owner != null) {
                selectedValue = owner.createReference();
            }
        }
        RuntimeIO.setSelectedHandleValue(selectedValue);
        RuntimeIO.setLastAccessedHandle(newIO);
        return fh;
    }

    /**
     * Implements 4-arg select() using Java NIO Selector.
     * Monitors file descriptors in the bit vectors for readiness.
     * Modifies the bit vectors in place to reflect which descriptors are ready.
     *
     * @param rbits   read bit vector (modified in place)
     * @param wbits   write bit vector (modified in place)
     * @param ebits   error bit vector (modified in place)
     * @param timeout timeout in seconds (undef = block forever, 0 = poll)
     * @return number of ready descriptors, or -1 on error
     */
    private static RuntimeScalar selectedHandleValue(RuntimeScalar argument) {
        if (argument.value instanceof RuntimeGlob glob) {
            String name = glob.globName;
            if (name != null) {
                if (name.equals("main::STDIN") || name.equals("main::STDOUT")
                        || name.equals("main::STDERR")) {
                    return new RuntimeScalar(name);
                }
                return argument.type == RuntimeScalarType.GLOBREFERENCE
                        ? new RuntimeScalar(argument) : glob.createReference();
            }
            return argument.type == RuntimeScalarType.GLOBREFERENCE
                    ? new RuntimeScalar(argument) : glob.createReference();
        }
        return new RuntimeScalar(argument);
    }

    /** Milliseconds left before the deadline, rounded up; Long.MAX_VALUE when unbounded. */
    private static long remainingMillis(long startNanos, long timeoutNanos) {
        if (timeoutNanos < 0) return Long.MAX_VALUE;
        long leftNanos = timeoutNanos - (System.nanoTime() - startNanos);
        return leftNanos <= 0 ? 0 : (leftNanos + 999_999L) / 1_000_000L;
    }

    private static RuntimeScalar selectWithNIO(RuntimeScalar rbits, RuntimeScalar wbits,
                                                RuntimeScalar ebits, RuntimeScalar timeout) throws IOException {
        byte[] rdata = rbits.getDefinedBoolean() ? getVecBytes(rbits) : new byte[0];
        byte[] wdata = wbits.getDefinedBoolean() ? getVecBytes(wbits) : new byte[0];
        byte[] edata = ebits.getDefinedBoolean() ? getVecBytes(ebits) : new byte[0];
        int maxFd = Math.max(rdata.length, Math.max(wdata.length, edata.length)) * 8;

        Selector selector = Selector.open();
        List<SelectableChannel> madeNonBlocking = new ArrayList<>();

        try {
            Map<SelectableChannel, Integer> channelToFd = new HashMap<>();
            List<Integer> pollableFds = new ArrayList<>();
            List<Integer> pollableSslFds = new ArrayList<>();
            Set<Integer> immediateReadReadyFds = new HashSet<>();
            Set<Integer> immediateWriteReadyFds = new HashSet<>();
            int nonSocketReady = 0;

            for (int fd = 0; fd < maxFd; fd++) {
                boolean wantRead = isBitSet(rdata, fd);
                boolean wantWrite = isBitSet(wdata, fd);
                if (!wantRead && !wantWrite) continue;

                RuntimeIO rio = RuntimeIO.getByFileno(fd);
                if (rio == null) continue;

                IOHandle pollHandle = selectableHandle(rio.ioHandle);
                if (pollHandle instanceof SocketIO socketIO) {
                    SelectableChannel ch = socketIO.getSelectableChannel();
                    if (ch == null) {
                        // SSL sockets created without an underlying SocketChannel
                        // cannot be registered with a Selector. Poll decrypted
                        // bytes via pending()/available(); never report read
                        // readiness solely because the handle is SSL-wrapped.
                        boolean readReady = false;
                        boolean writeReady = false;
                        if (wantRead) {
                            try {
                                readReady = socketIO.available() > 0;
                            } catch (Exception e) {
                                readReady = true; // Err on the side of surfacing the read error
                            }
                        }
                        if (wantWrite) {
                            writeReady = true; // Blocking SSL sockets are writable for select() purposes
                        }
                        if (readReady) {
                            immediateReadReadyFds.add(fd);
                        } else if (wantRead) {
                            pollableSslFds.add(fd);
                        }
                        if (writeReady) {
                            immediateWriteReadyFds.add(fd);
                        }
                        if (readReady || writeReady) {
                            nonSocketReady++;
                        }
                        continue;
                    }

                    if (ch.isBlocking()) {
                        ch.configureBlocking(false);
                        madeNonBlocking.add(ch);
                    }

                    boolean readReadyNow = wantRead
                            && (socketIO.hasPendingDatagramError() || socketIO.hasBufferedTlsRead());
                    if (readReadyNow) {
                        immediateReadReadyFds.add(fd);
                        nonSocketReady++;
                    }

                    int ops = 0;
                    if (wantRead && !readReadyNow) {
                        ops |= (ch instanceof ServerSocketChannel)
                                ? SelectionKey.OP_ACCEPT
                                : SelectionKey.OP_READ;
                    }
                    if (wantWrite) {
                        if (ch instanceof SocketChannel sc) {
                            // For non-blocking connects in progress, use OP_CONNECT.
                            // Perl's select() treats write-readiness as "connect complete",
                            // but Java NIO requires OP_CONNECT for pending connections.
                            if (sc.isConnectionPending()) {
                                ops |= SelectionKey.OP_CONNECT;
                            } else {
                                ops |= SelectionKey.OP_WRITE;
                            }
                        } else if (ch instanceof java.nio.channels.DatagramChannel) {
                            ops |= SelectionKey.OP_WRITE;
                        }
                    }

                    if (ops != 0) {
                        ch.register(selector, ops);
                        channelToFd.put(ch, fd);
                    }
                } else {
                    // Non-socket handles (files, pipes): check actual readiness
                    // using FileDescriptorTable.isReadReady/isWriteReady instead of
                    // assuming always-ready (which causes POE's event loop to busy-loop).
                    boolean ready = false;
                    if (wantRead && FileDescriptorTable.isReadReady(pollHandle)) {
                        ready = true;
                    }
                    if (wantWrite && FileDescriptorTable.isWriteReady(pollHandle)) {
                        ready = true;
                    }
                    if (ready) {
                        nonSocketReady++;
                    } else {
                        // Track pollable fds that aren't ready yet
                        pollableFds.add(fd);
                    }
                }
            }

            // Perform the select with polling for non-NIO handles
            double timeoutSec = timeout.getDefinedBoolean() ? timeout.getDouble() : -1;

            if (nonSocketReady > 0) {
                if (!channelToFd.isEmpty()) {
                    selector.selectNow();
                }
            } else if (!channelToFd.isEmpty() || !pollableFds.isEmpty() || !pollableSslFds.isEmpty()) {
                // Poll loop: check both NIO selector and pollable fds
                // The deadline is kept in nanoseconds and rounded up so a wait
                // never returns before the requested timeout.
                long startNanos = System.nanoTime();
                long timeoutNanos = timeoutSec < 0 ? -1
                        : (long) Math.min(Math.ceil(timeoutSec * 1_000_000_000.0), Long.MAX_VALUE / 4);
                long pollIntervalMs = 10; // 10ms poll interval for pipes

                while (true) {
                    // Check NIO selector
                    if (!channelToFd.isEmpty()) {
                        long remainMs = Math.min(pollIntervalMs,
                                remainingMillis(startNanos, timeoutNanos));
                        if (timeoutSec < 0 && pollableFds.isEmpty()) {
                            selector.select(pollIntervalMs); // block with poll interval
                        } else {
                            selector.select(Math.max(1, remainMs));
                        }
                        if (!selector.selectedKeys().isEmpty()) break;
                    }

                    // Check pollable (non-NIO) fds
                    for (int fd : pollableFds) {
                        RuntimeIO rio = RuntimeIO.getByFileno(fd);
                        if (rio == null) continue;
                        boolean wantRead = isBitSet(rdata, fd);
                        boolean wantWrite = isBitSet(wdata, fd);
                        IOHandle pollHandle = selectableHandle(rio.ioHandle);
                        if (wantRead && FileDescriptorTable.isReadReady(pollHandle)) {
                            nonSocketReady++;
                        }
                        if (wantWrite && FileDescriptorTable.isWriteReady(pollHandle)) {
                            nonSocketReady++;
                        }
                    }
                    for (int fd : pollableSslFds) {
                        RuntimeIO rio = RuntimeIO.getByFileno(fd);
                        if (rio == null || !(selectableHandle(rio.ioHandle) instanceof SocketIO socketIO)) continue;
                        try {
                            if (socketIO.available() > 0) {
                                immediateReadReadyFds.add(fd);
                                nonSocketReady++;
                            }
                        } catch (Exception e) {
                            immediateReadReadyFds.add(fd);
                            nonSocketReady++;
                        }
                    }
                    if (nonSocketReady > 0) break;

                    // Check timeout
                    if (timeoutSec >= 0 && System.nanoTime() - startNanos >= timeoutNanos) break;

                    // Sleep before next poll if no NIO channels to select on
                    if (channelToFd.isEmpty()) {
                        try {
                            long sleepMs = Math.min(pollIntervalMs,
                                    Math.max(1, remainingMillis(startNanos, timeoutNanos)));
                            Thread.sleep(sleepMs);
                        } catch (InterruptedException e) {
                            // Java uses the thread interrupt to wake blocking I/O
                            // when a Perl signal arrives.  A real select(2) reports
                            // that wakeup as EINTR; returning an empty ready set
                            // makes callers such as TAP::Parser::Multiplexer treat
                            // the result as successful readiness and shift from an
                            // empty queue.  Consume the Java interrupt, run the Perl
                            // signal handler, and expose the syscall contract.
                            Thread.interrupted();
                            PerlSignalQueue.checkPendingSignals();
                            getGlobalVariable("main::!").set(4);
                            return new RuntimeScalar(-1);
                        }
                    }
                }
            } else if (timeoutSec > 0) {
                // Nothing to monitor — just sleep for timeout
                try {
                    TimeUnit.NANOSECONDS.sleep((long) Math.ceil(timeoutSec * 1_000_000_000.0));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            // Build result bit vectors (same size as input)
            byte[] rresult = new byte[rdata.length];
            byte[] wresult = new byte[wdata.length];
            byte[] eresult = new byte[edata.length];
            int totalReady = 0;

            // Non-socket handles and SSL sockets (no NIO channel): set result bits
            for (int fd = 0; fd < maxFd; fd++) {
                RuntimeIO rio = RuntimeIO.getByFileno(fd);
                if (rio == null) continue;

                IOHandle pollHandle = selectableHandle(rio.ioHandle);
                if (pollHandle instanceof SocketIO socketIO) {
                    // Only handle SocketIO with null channel (SSL sockets)
                    if (socketIO.getSelectableChannel() != null) continue;

                    // SSL socket without a selectable channel: set only the
                    // readiness bits discovered above.
                    if (isBitSet(rdata, fd) && immediateReadReadyFds.contains(fd)) {
                        setBit(rresult, fd); totalReady++;
                    }
                    if (isBitSet(wdata, fd) && immediateWriteReadyFds.contains(fd)) {
                        setBit(wresult, fd); totalReady++;
                    }
                    continue;
                }

                // Non-socket handles
                if (isBitSet(rdata, fd) && FileDescriptorTable.isReadReady(pollHandle)) {
                    setBit(rresult, fd); totalReady++;
                }
                if (isBitSet(wdata, fd) && FileDescriptorTable.isWriteReady(pollHandle)) {
                    setBit(wresult, fd); totalReady++;
                }
            }

            // Synthetic socket readiness that Java NIO does not expose, such as
            // connected UDP socketpair peer-closed errors.
            for (int fd : immediateReadReadyFds) {
                if (isBitSet(rdata, fd)) {
                    setBit(rresult, fd);
                    totalReady++;
                }
            }

            // Process selected keys
            for (SelectionKey key : selector.selectedKeys()) {
                Integer fd = channelToFd.get(key.channel());
                if (fd == null) continue;
                int readyOps = key.readyOps();

                if ((readyOps & (SelectionKey.OP_READ | SelectionKey.OP_ACCEPT)) != 0
                        && isBitSet(rdata, fd)) {
                    setBit(rresult, fd);
                    totalReady++;
                }
                // OP_CONNECT means the non-blocking connect completed — treat as write-ready.
                // Do NOT call finishConnect() here — leave the connection pending so that
                // a subsequent connect() call (as IO::Socket does) can detect the result
                // via finishConnect() and set $! appropriately (EISCONN or ECONNREFUSED).
                // This matches POSIX behavior where select() just reports readiness.
                if ((readyOps & (SelectionKey.OP_WRITE | SelectionKey.OP_CONNECT)) != 0 && isBitSet(wdata, fd)) {
                    setBit(wresult, fd);
                    totalReady++;
                }
            }

            // Modify the original scalars in place.
            // Only set back if the input had actual content (length > 0).
            // Empty string '' means "don't monitor" — no modification needed,
            // and attempting to set a read-only string literal would throw.
            if (rdata.length > 0) {
                rbits.set(new String(rresult, StandardCharsets.ISO_8859_1));
            }
            if (wdata.length > 0) {
                wbits.set(new String(wresult, StandardCharsets.ISO_8859_1));
            }
            if (edata.length > 0) {
                ebits.set(new String(eresult, StandardCharsets.ISO_8859_1));
            }

            return new RuntimeScalar(totalReady);

        } finally {
            // Close the selector first — this deregisters all keys,
            // allowing us to restore blocking mode
            selector.close();

            // Restore blocking mode for channels we modified
            for (SelectableChannel ch : madeNonBlocking) {
                try {
                    ch.configureBlocking(true);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Extracts the raw bytes from a bit-vector scalar (as used by vec/select).
     */
    private static byte[] getVecBytes(RuntimeScalar scalar) {
        String s = scalar.toString();
        byte[] data = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch > 0xff) {
                throw new PerlCompilerException("Wide character in select bit vector");
            }
            data[i] = (byte) ch;
        }
        return data;
    }

    private static IOHandle selectableHandle(IOHandle handle) {
        while (true) {
            if (handle instanceof BorrowedIOHandle borrowedHandle) {
                handle = borrowedHandle.getDelegate();
                continue;
            }
            if (handle instanceof LayeredIOHandle layeredHandle) {
                handle = layeredHandle.getDelegate();
                continue;
            }
            if (handle instanceof SharedTransportIOHandle sharedHandle) {
                handle = sharedHandle.getDelegate();
                continue;
            }
            return handle;
        }
    }

    /**
     * Tests whether bit 'fd' is set in a byte array (vec-style, little-endian bits within each byte).
     */
    private static boolean isBitSet(byte[] data, int fd) {
        int byteIndex = fd / 8;
        int bitIndex = fd % 8;
        return byteIndex < data.length && (data[byteIndex] & (1 << bitIndex)) != 0;
    }

    /**
     * Sets bit 'fd' in a byte array (vec-style, little-endian bits within each byte).
     */
    private static void setBit(byte[] data, int fd) {
        int byteIndex = fd / 8;
        int bitIndex = fd % 8;
        if (byteIndex < data.length) {
            data[byteIndex] |= (byte) (1 << bitIndex);
        }
    }

    public static RuntimeScalar seek(RuntimeScalar fileHandle, RuntimeList runtimeList) {
        RuntimeIO runtimeIO = fileHandle.getRuntimeIO();
        if (runtimeIO != null) {
            if (runtimeIO.ioHandle != null) {
                if (runtimeIO instanceof TieHandle tieHandle) {
                    return TieHandle.tiedSeek(tieHandle, runtimeList);
                }

                long position = runtimeList.getFirst().getLong();
                int whence = IOHandle.SEEK_SET; // Default to SEEK_SET

                // Check if whence parameter is provided
                if (runtimeList.size() > 1) {
                    whence = runtimeList.elements.get(1).scalar().getInt();
                }

                return runtimeIO.seek(position, whence);
            } else {
                return RuntimeIO.handleIOError("No file handle available for seek");
            }
        } else {
            return RuntimeIO.handleIOError("Unsupported scalar type for seek");
        }
    }

    /**
     * sysseek returns the new file position, or undef on failure.
     * A position of zero is returned as the string "0 but true".
     */
    public static RuntimeScalar sysseek(RuntimeScalar fileHandle, RuntimeList runtimeList) {
        RuntimeScalar seekResult = seek(fileHandle, runtimeList);
        if (!seekResult.getBoolean()) {
            // sysseek returns undef on failure, unlike seek which returns a
            // boolean false value.
            return new RuntimeScalar();
        }
        RuntimeScalar pos = tell(fileHandle);
        long p = pos.getLong();
        if (p < 0) {
            return RuntimeIO.handleIOError("sysseek: could not determine position");
        }
        if (p == 0) {
            return new RuntimeScalar("0 but true");
        }
        return pos;
    }

    public static RuntimeScalar getc(int ctx, RuntimeBase... args) {
        RuntimeScalar fileHandle;
        if (args.length < 1) {
            fileHandle = new RuntimeScalar("main::STDIN");
        } else {
            fileHandle = args[0].scalar();
        }

        RuntimeIO fh = fileHandle.getRuntimeIO();

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedGetc(tieHandle);
        }

        if (fh.ioHandle != null) {
            RuntimeScalar character = fh.ioHandle.read(1);
            if (character.type != RuntimeScalarType.UNDEF && character.toString().isEmpty()) {
                return scalarUndef;
            }
            return character;
        }
        throw new PerlCompilerException("No input source available");
    }

    public static RuntimeScalar tell(RuntimeScalar fileHandle) {
        // The interpreter can represent an unresolved bareword filehandle
        // (for example `tell foo`) as an empty register.  Perl reports EBADF
        // and returns -1 for that explicit invalid handle; do not dereference
        // the absent scalar while deciding whether this is an argless call.
        if (fileHandle == null) {
            GlobalVariable.getGlobalVariable("main::!").set(9);
            return new RuntimeScalar(-1);
        }
        boolean argless = !fileHandle.getDefinedBoolean();
        RuntimeIO fh = fileHandle.getRuntimeIO();

        if (argless && DiamondIO.hasActiveTraversal()) {
            return DiamondIO.eof();
        }

        // If no explicit filehandle was provided (tell with no args),
        // fall back to the last accessed handle like Perl does.
        if (fh == null) {
            if (argless) {
                RuntimeIO last = RuntimeIO.getLastAccessedHandle();
                if (last != null) {
                    return last.tell();
                }
                GlobalVariable.getGlobalVariable("main::!").set(9);
                return new RuntimeScalar(-1);
            }
            GlobalVariable.getGlobalVariable("main::!").set(9);
            return new RuntimeScalar(-1);
        }

        // Update the last accessed filehandle
        RuntimeIO.setLastAccessedHandle(fh);
        // ${^LAST_FH} retains the lexical scalar that supplied a coercible
        // filehandle, not merely its underlying glob.  A lexical `my $fh =
        // *STDOUT` can also pass through a scalar wrapper. Direct named
        // handles use the named glob path. A lexical coercible handle has a
        // compiler-assigned lexical display name and must preserve its scalar
        // identity so LAST_FH can return \$fh.
        RuntimeGlob suppliedGlob = fileHandle.value instanceof RuntimeGlob glob ? glob : null;
        if (suppliedGlob != null && fileHandle.lexicalDisplayName != null) {
            RuntimeIO.setLastAccessedScalar(fileHandle);
        } else {
            RuntimeIO.setLastAccessedScalar(null);
        }

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedTell(tieHandle);
        }

        if (fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
            GlobalVariable.getGlobalVariable("main::!").set(9);
            if (unopenedWarningsEnabled()) {
                String name = fh.globName;
                WarnDie.warn(new RuntimeScalar("tell() on unopened filehandle"
                        + (name == null || name.isEmpty() ? "" : " " + name)),
                        new RuntimeScalar(""));
            }
            return new RuntimeScalar(-1);
        }
        return fh.tell();
    }

    public static RuntimeScalar binmode(RuntimeScalar fileHandle, RuntimeList runtimeList) {
        RuntimeIO fh = fileHandle.getRuntimeIO();
        // Handle undefined or invalid filehandle
        if (fh == null) {
            // Set $! to EBADF (Bad file descriptor) - errno 9
            GlobalVariable.getGlobalVariable("main::!")
                    .set(new RuntimeScalar(9));
            return scalarUndef;
        }

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedBinmode(tieHandle, runtimeList);
        }

        String ioLayer = runtimeList.getFirst().toString();
        if (ioLayer.isEmpty()) {
            ioLayer = ":raw";
        }
        RuntimeScalar status = fh.binmode(ioLayer);
        if (!status.getBoolean()) {
            return scalarUndef;
        }
        return scalarTrue;
    }

    public static RuntimeScalar fileno(int ctx, RuntimeBase... args) {
        RuntimeScalar fileHandle;
        if (args.length < 1) {
            throw new PerlCompilerException("Not enough arguments for fileno");
        } else {
            fileHandle = args[0].scalar();
        }

        RuntimeIO fh = getExistingRuntimeIO(fileHandle);

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedFileno(tieHandle);
        }

        if (fh != null && fh.directoryIO != null) {
            // Java directory streams do not expose a native descriptor. Perl
            // reports this as an undefined fileno and sets EBADF.
            FFMPosix.get().setErrno(9);
            GlobalVariable.getGlobalVariable("main::!").set(9);
            return RuntimeScalarCache.scalarUndef;
        }

        if (fh == null || fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
            return RuntimeScalarCache.scalarUndef;
        }

        return fh.fileno();
    }


    /**
     * Opens a file and initialize a file handle.
     *
     * @return A RuntimeScalar indicating the result of the open operation.
     * @args file handle, file mode, arg list.
     */
    public static RuntimeScalar open(int ctx, RuntimeBase... args) {
        //public static RuntimeScalar open(RuntimeList runtimeList, RuntimeScalar fileHandle) {
//        open FILEHANDLE,MODE,EXPR
//        open FILEHANDLE,MODE,EXPR,LIST
//        open FILEHANDLE,MODE,REFERENCE
//        open FILEHANDLE,EXPR
//        open FILEHANDLE

        boolean ioDebug = System.getenv("JPERL_IO_DEBUG") != null;

        // Get the filehandle - this should be an lvalue RuntimeScalar
        // For array/hash elements like $fh0[0], this is the actual lvalue that can be modified
        // We assert it's a RuntimeScalar rather than calling .scalar() which would create a copy
        RuntimeScalar fileHandle = (RuntimeScalar) args[0];
        String openTargetSource = RuntimeIO.getLastReadlineHandleName();
        // The compiler uses this one-shot channel to preserve the source
        // spelling of open's first argument.  Do not let it leak into a
        // later, unrelated open/readline operation.
        RuntimeIO.setLastReadlineHandleName(null);
        // Numbered capture variables are readonly aliases.  Unlike a numeric
        // literal used as a one-argument handle name, an attempt to install an
        // IO slot into one must report Perl's normal readonly-lvalue error.
        if (args.length >= 2 && (fileHandle.type == RuntimeScalarType.READONLY_SCALAR
                || fileHandle instanceof RuntimeScalarReadOnly)
                || fileHandle instanceof ScalarSpecialVariable specialVariable
                        && specialVariable.isNumberedCapture()
                || openTargetSource != null && openTargetSource.matches("\\$[0-9]+")
                || fileHandle == scalarUndef) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        RuntimeIO existingHandle = fileHandle.getRuntimeIO();
        if (existingHandle != null && existingHandle.directoryIO != null) {
            throw new PerlCompilerException("Cannot open " + filehandleName(fileHandle)
                    + " as a filehandle: it is already open as a dirhandle");
        }
        if (args.length < 2) {
            // 1-argument open: open FILEHANDLE
            // Per Perl semantics, the global scalar variable of the same name as the
            // filehandle holds the filename (which may include a leading mode prefix).
            // For example: `open MYFH` reads filename from $main::MYFH, `open 0` reads
            // from $main::0 (which is the script name $0).
            String filehandleName = null;
            RuntimeGlob existingGlob = null;
            if ((fileHandle.type == RuntimeScalarType.GLOB || fileHandle.type == RuntimeScalarType.GLOBREFERENCE) && fileHandle.value instanceof RuntimeGlob glob) {
                existingGlob = glob;
                filehandleName = glob.globName;
            } else {
                // Otherwise, derive the name from the scalar value. This covers both
                // bareword-as-string ("MYFH") and constants like `open 0` where the
                // filehandle is named "0".
                String name = fileHandle.toString();
                if (name != null && !name.isEmpty()) {
                    filehandleName = name.contains("::") ? name : ("main::" + name);
                }
            }

            // Resolve the filename from the global scalar of the same name.
            String fileName = filehandleName != null
                    ? getGlobalVariable(filehandleName).toString()
                    : "";
            RuntimeIO oneFh = RuntimeIO.open(fileName);
            if (oneFh == null) {
                return scalarUndef;
            }

            RuntimeGlob targetGlob = existingGlob;
            if (targetGlob == null && filehandleName != null) {
                targetGlob = GlobalVariable.getGlobalIO(filehandleName);
            }
            if (targetGlob != null) {
                targetGlob.openIO(oneFh);
                // If args[0] is a writable scalar (not readonly), update it to point
                // at the glob. We must NOT call set() on a readonly scalar (e.g. when
                // args[0] is a numeric literal like in `open 0`).
                if (!(fileHandle instanceof RuntimeScalarReadOnly)
                        && fileHandle.type != RuntimeScalarType.GLOB
                        && fileHandle.type != RuntimeScalarType.GLOBREFERENCE) {
                    try {
                        RuntimeScalar newGlob = new RuntimeScalar();
                        newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                        newGlob.value = targetGlob;
                        fileHandle.set(newGlob);
                    } catch (RuntimeException ignored) {
                        // Read-only / unsettable scalar - the IO has already been
                        // registered on the global glob, so callers can find it by name.
                    }
                }
                retainLiveIoGlobOwners(targetGlob, fileHandle);
            } else {
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(oneFh);
                newGlob.value = anonGlob;
                RuntimeIO.registerGlobForFdRecycling(anonGlob, oneFh);
                RuntimeScalar assignedHandle = fileHandle.set(newGlob);
                RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
            }
            long pid = oneFh.getPid();
            if (pid > 0) return new RuntimeScalar(pid);
            return scalarTrue;
        }
        // A two-argument open with an undefined path is a failed file open.
        // Do not stringify undef to the empty string: RuntimeIO.open("") is
        // reserved for opening the standard input handle.
        if (args.length == 2 && args[1].scalar().type == RuntimeScalarType.UNDEF) {
            GlobalVariable.getGlobalVariable("main::!").set(2); // ENOENT
            return scalarUndef;
        }

        // Perl allows whitespace around the mode sigil ('< ', ' >', '< :utf8')
        RuntimeBase[] modeAndArgs = Arrays.copyOfRange(args, 1, args.length);
        String rawMode = args[1].toString();
        String mode = RuntimeIO.normalizeOpenMode(rawMode);
        if (!mode.equals(rawMode)) {
            // Let openPipe() see the cleaned-up mode too. Taint checks below
            // still run against the original args, so nothing is lost here.
            modeAndArgs[0] = new RuntimeScalar(mode);
        }
        RuntimeList runtimeList = new RuntimeList(modeAndArgs);

        // Preserve a pending fork-open while the child redirects STDOUT/ERR
        // before exec.  The emulated child runs on this same JVM thread, so
        // those setup opens must not erase the state that the subsequent exec
        // consumes.  exec() and close() clear it when the operation completes.
        if (!ForkOpenState.hasPending()) {
            ForkOpenState.clear();
        }

        RuntimeIO fh;

        if (mode.contains("|")) {
            for (int i = 1; i < args.length; i++) {
                RuntimeScalar.checkTaint(args[i].scalar(), "piped open");
            }
            // Check for fork-open pattern: open FH, "-|" or open FH, "|-" with no command
            // This is the 2-arg piped open that normally forks in Perl
            if (args.length == 2 && (mode.equals("-|") || mode.equals("|-"))) {
                int occurrence = ForkOpenState.nextOccurrence();
                if (ForkOpenState.isReplayChildOccurrence(occurrence)) {
                    PerlRuntime.current().activateForkOpenChildStdout();
                    return new RuntimeScalar(0);
                }
                fh = RuntimeIO.openForkPipe(mode, occurrence);
            } else {
                // Pipe open with command (3+ arg form)
                fh = RuntimeIO.openPipe(runtimeList);
            }
        } else if (args.length > 2) {
            // 3-argument open
            RuntimeScalar secondArg = args[2].scalar();
            boolean canWrite = mode.contains(">") || mode.startsWith("+");

            if (canWrite) {
                RuntimeScalar.checkTaint(args[1].scalar(), "open");
                RuntimeScalar.checkTaint(secondArg, "open");
            }

            // Check for filehandle duplication modes (<&, >&, >>&, +<&, +>&, +>>& and &= variants)
            if (mode.equals("<&") || mode.equals(">&") || mode.equals(">>&") ||
                    mode.equals("+<&") || mode.equals("+>&") || mode.equals("+>>&") ||
                    mode.equals("<&=") || mode.equals(">&=") || mode.equals(">>&=") ||
                    mode.equals("+<&=") || mode.equals("+>&=") || mode.equals("+>>&=")) {
                secondArg = RuntimeScalar.dereferenceAndFetchOnce(secondArg);
                // Handle filehandle duplication
                String argStr = secondArg.toString();
                boolean isParsimonious = mode.endsWith("="); // &= modes reuse file descriptor

                if (ioDebug) {
                    System.err.println("[JPERL_IO_DEBUG] open dup-mode: mode=" + mode + " argStr=" + argStr +
                            " argType=" + secondArg.type);
                    System.err.flush();
                }

                // Check if it's a numeric file descriptor
                if (argStr.matches("^-?\\d+$")) {
                    int fd = Integer.parseInt(argStr);
                    // Handle numeric file descriptor duplication
                    RuntimeIO sourceHandle = fd >= 0 ? resolveDupSource(findFileHandleByDescriptor(fd)) : null;
                    if (sourceHandle != null && sourceHandle.ioHandle != null) {
                        if (isParsimonious) {
                            // &= mode: non-owning wrapper sharing the same fd
                            fh = createBorrowedHandle(sourceHandle);
                        } else {
                            // & mode: create a new handle that duplicates the original
                            fh = duplicateFileHandle(sourceHandle);
                        }
                    } else {
                        // Match real Perl: negative fd -> return undef with empty $!,
                        // unknown non-negative fd -> return undef with $! = EBADF
                        if (fd >= 0) {
                            GlobalVariable.getGlobalVariable("main::!").set(9);
                        } else {
                            GlobalVariable.getGlobalVariable("main::!").set("");
                        }
                        fh = null;
                    }
                }
                // Check if it's a GLOB or GLOBREFERENCE
                else if (secondArg.type == RuntimeScalarType.GLOB || secondArg.type == RuntimeScalarType.GLOBREFERENCE) {
                    try {
                        RuntimeIO sourceHandle = resolveDupSource(secondArg.getRuntimeIO());
                        if (sourceHandle != null && sourceHandle.ioHandle != null) {
                            if (ioDebug) {
                                String srcFileno;
                                try {
                                    srcFileno = sourceHandle.ioHandle.fileno().toString();
                                } catch (Throwable t) {
                                    srcFileno = "<err>";
                                }
                                System.err.println("[JPERL_IO_DEBUG] open dup-mode sourceHandle ioHandle=" +
                                        sourceHandle.ioHandle.getClass().getName() + " fileno=" + srcFileno +
                                        " ioHandleId=" + System.identityHashCode(sourceHandle.ioHandle));
                                System.err.flush();
                            }
                            if (isParsimonious) {
                                // &= mode: non-owning wrapper sharing the same fd
                                fh = createBorrowedHandle(sourceHandle);
                            } else {
                                // & mode: create a new handle that duplicates the original
                                fh = duplicateFileHandle(sourceHandle);
                            }
                        } else {
                            throw new PerlCompilerException("Bad filehandle: " + extractFilehandleName(argStr));
                        }
                    } catch (Exception ex) {
                        throw new PerlCompilerException("Bad filehandle: " + extractFilehandleName(argStr));
                    }
                } else {
                    // Try getRuntimeIO() which handles blessed objects with *{} overloading
                    // (e.g., File::Temp objects passed to open with dup mode)
                    RuntimeIO sourceHandle = null;
                    try {
                        sourceHandle = resolveDupSource(secondArg.getRuntimeIO());
                    } catch (Exception ignored) {
                    }

                    if (sourceHandle != null && sourceHandle.ioHandle != null) {
                        if (isParsimonious) {
                            fh = createBorrowedHandle(sourceHandle);
                        } else {
                            fh = duplicateFileHandle(sourceHandle);
                        }
                    } else {
                        // Handle string filehandle names (like "STDOUT", "STDERR", "STDIN")
                        String handleName = secondArg.toString();
                        if (handleName.equals("STDOUT") || handleName.equals("STDERR") || handleName.equals("STDIN")) {
                            // Convert string to proper filehandle reference
                            RuntimeScalar handleRef = GlobalVariable.getGlobalIO("main::" + handleName);
                            if (handleRef != null && handleRef.value instanceof RuntimeGlob) {
                                sourceHandle = resolveDupSource(((RuntimeGlob) handleRef.value).getIO().getRuntimeIO());
                                if (sourceHandle != null && sourceHandle.ioHandle != null) {
                                    if (isParsimonious) {
                                        fh = createBorrowedHandle(sourceHandle);
                                    } else {
                                        // & mode: create a new handle that duplicates the original
                                        fh = duplicateFileHandle(sourceHandle);
                                    }
                                } else {
                                    throw new PerlCompilerException("Bad filehandle: " + extractFilehandleName(argStr));
                                }
                            } else {
                                throw new PerlCompilerException("Bad filehandle: " + extractFilehandleName(argStr));
                            }
                        } else {
                            // For other non-GLOB types, provide proper "Bad filehandle" error messages
                            throw new PerlCompilerException("Bad filehandle: " + extractFilehandleName(argStr));
                        }
                    }
                }
            } else if (secondArg.type == RuntimeScalarType.UNDEF
                    && (mode.equals("+<") || mode.equals("+>") || mode.equals("+>>"))) {
                // The read/write forms of open with an undef path ask PerlIO
                // for an anonymous, seekable temporary file. Keep the file
                // alive for the process; its path is intentionally not exposed
                // to Perl.
                try {
                    Path temporaryFile = Files.createTempFile("PerlIO_", "");
                    temporaryFile.toFile().deleteOnExit();
                    fh = RuntimeIO.open(temporaryFile.toString(), mode);
                } catch (IOException e) {
                    RuntimeIO.handleIOException(e, "open failed");
                    fh = null;
                }
            } else if (secondArg.type == RuntimeScalarType.REFERENCE && !secondArg.isBlessed()) {
                // Only an unblessed scalar reference selects an in-memory
                // handle. Blessed references are ordinary filename values and
                // may stringify through overload (for example Mojo::File).
                fh = RuntimeIO.open(secondArg, mode);
            } else {
                // Regular file open
                String fileName = secondArg.toString();
                fh = RuntimeIO.open(fileName, mode);
            }
        } else {
            // 2-argument open
            if (mode.startsWith(">") || mode.startsWith("+") || mode.startsWith("|")) {
                RuntimeScalar.checkTaint(args[1].scalar(), "open");
            }
            fh = RuntimeIO.open(mode);
        }
        if (fh == null) {
            if (existingHandle != null) {
                existingHandle.failedOpen = true;
            }
            return scalarUndef;
        }

        // Check if the filehandle already contains a GLOB
        RuntimeGlob targetGlob = directFileHandleGlob(fileHandle);
        if (targetGlob == null && (fileHandle.type == RuntimeScalarType.STRING
                || fileHandle.type == RuntimeScalarType.BYTE_STRING) && fileHandle.value instanceof String name) {
            // Symbolic filehandle: open($fh, ...) where $fh contains "TST" should open main::TST
            // so later bareword usage like <TST> resolves to the correct global handle.
            if (!name.isEmpty() && name.matches("^[A-Za-z_][A-Za-z0-9_]*(::[A-Za-z_][A-Za-z0-9_]*)*$")) {
                String fullName = name.contains("::") ? name : ("main::" + name);
                targetGlob = GlobalVariable.getGlobalIO(fullName);

                // Store a reference to the named glob in the scalar lvalue
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                newGlob.value = targetGlob;
                // A literal passed through CORE::open is the filehandle name,
                // not an assignable scalar. The named glob already carries the
                // open IO slot, so only replace a writable scalar argument.
                if (!(fileHandle instanceof RuntimeScalarReadOnly)
                        && fileHandle.type != RuntimeScalarType.READONLY_SCALAR) {
                    fileHandle.set(newGlob);
                }
            }
        } else if (targetGlob == null) {
            // *FH{IO} exposes the IO slot itself rather than the typeglob.
            // Reopening that slot must replace the owning named glob's IO,
            // not turn the temporary scalar into an anonymous filehandle.
            RuntimeIO targetIO = fileHandle.getRuntimeIO();
            if (targetIO != null && targetIO.globName != null) {
                targetGlob = GlobalVariable.getGlobalIO(targetIO.globName);
            }
        }

        if (targetGlob != null) {
            if (targetGlob.globName == null && targetGlob.isPerlDestroyed()) {
                // A lexical handle slot may be reused after its previous
                // anonymous glob left scope. Reopening must install a fresh
                // glob rather than reviving the destroyed referent.
                targetGlob = null;
            }
        }

        if (targetGlob != null) {
            if (ioDebug && targetGlob.globName != null && (targetGlob.globName.equals("main::STDOUT") || targetGlob.globName.equals("main::STDERR") || targetGlob.globName.equals("main::STDIN"))) {
                String ioHandleClass = fh != null && fh.ioHandle != null ? fh.ioHandle.getClass().getName() : "null";
                String filenoStr;
                try {
                    filenoStr = fh != null && fh.ioHandle != null ? fh.ioHandle.fileno().toString() : "undef";
                } catch (Throwable t) {
                    filenoStr = "<err>";
                }
                System.err.println("[JPERL_IO_DEBUG] open assign " + targetGlob.globName + " mode=" + mode +
                        " ioHandle=" + ioHandleClass + " fileno=" + filenoStr +
                        " ioHandleId=" + (fh != null && fh.ioHandle != null ? System.identityHashCode(fh.ioHandle) : 0));
                System.err.flush();
            }
            targetGlob.openIO(fh);
            retainLiveIoGlobOwners(targetGlob, fileHandle);
        } else {
            // Create a new anonymous GLOB and assign it to the lvalue
            RuntimeScalar newGlob = new RuntimeScalar();
            newGlob.type = RuntimeScalarType.GLOBREFERENCE;
            RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(fh);
            String lexicalName = RuntimeCode.findActiveLexicalName(fileHandle);
            if (lexicalName == null) {
                lexicalName = fileHandle.lexicalDisplayName;
            }
            if (lexicalName != null && lexicalName.startsWith("$")) {
                // A lexical filehandle is an anonymous GV, but Perl retains
                // its pad name for stringification across recursive calls.
                anonGlob.setStringificationName("main::" + lexicalName);
            }
            newGlob.value = anonGlob;
            // Register for GC-based fd recycling (mimics Perl's DESTROY on scope exit)
            RuntimeIO.registerGlobForFdRecycling(anonGlob, fh);
            // Use set() to modify the lvalue in place
            RuntimeScalar assignedHandle = fileHandle.set(newGlob);
            RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
        }
        String aggregateName = aggregateHandleName(fileHandle);
        if (aggregateName != null) {
            fh.setDiagnosticReadlineHandleName(aggregateName);
        } else {
            String diagnosticName = normalizeAggregateHandleName(openTargetSource);
            if (diagnosticName != null) {
                fh.setDiagnosticReadlineHandleName(diagnosticName);
            }
        }
        long pid = fh.getPid();
        if (pid > 0) return new RuntimeScalar(pid);
        return scalarTrue;
    }

    private static RuntimeGlob directFileHandleGlob(RuntimeScalar handle) {
        if ((handle.type == RuntimeScalarType.GLOB || handle.type == RuntimeScalarType.GLOBREFERENCE)
                && handle.value instanceof RuntimeGlob glob) {
            return glob;
        }
        // A reference to a localized typeglob keeps its identity and blessing
        // when an open operation replaces the IO slot.
        if (handle.type == RuntimeScalarType.REFERENCE && handle.value instanceof RuntimeScalar referent
                && referent.type == RuntimeScalarType.GLOB && referent.value instanceof RuntimeGlob glob) {
            return glob;
        }
        return null;
    }

    private static String aggregateHandleName(RuntimeScalar fileHandle) {
        RuntimeBase aggregate = fileHandle instanceof RuntimeArrayProxyEntry arrayEntry
                ? arrayEntry.getParent()
                : fileHandle instanceof RuntimeHashProxyEntry hashEntry ? hashEntry.getParent() : null;
        if (aggregate == null) return null;
        String name = RuntimeCode.findActiveLexicalName(aggregate);
        if (name == null) name = GlobalVariable.findGlobalAggregateName(aggregate);
        if (name == null || name.length() < 2) return null;
        return "$" + name.substring(1) + (aggregate instanceof RuntimeArray ? "[...]" : "{...}");
    }

    private static String normalizeAggregateHandleName(String sourceName) {
        if (sourceName == null) return null;
        int array = sourceName.indexOf('[');
        int hash = sourceName.indexOf('{');
        int delimiter = array >= 0 ? array : hash;
        if (delimiter < 0) return null;
        String base = sourceName.substring(0, delimiter);
        if (base.startsWith("@") || base.startsWith("%")) base = "$" + base.substring(1);
        if (!base.startsWith("$")) return null;
        return base + (array >= 0 && (hash < 0 || array < hash) ? "[...]" : "{...}");
    }
    private static String filehandleName(RuntimeScalar handle) {
        RuntimeIO io = handle.getRuntimeIO();
        String name = io != null ? io.globName : null;
        if (name == null && handle.value instanceof RuntimeGlob glob) {
            name = glob.globName;
        }
        if (name == null) {
            name = handle.lexicalDisplayName;
        }
        if (name == null || name.isEmpty()) {
            return "$fh";
        }
        int separator = name.lastIndexOf("::");
        return separator >= 0 ? name.substring(separator + 2) : name;
    }

    /**
     * Close a file handle.
     *
     * @param args The file handle.
     * @return A RuntimeScalar with the result of the close operation.
     */
    public static RuntimeScalar close(int ctx, RuntimeBase... args) {
        // Clear any pending fork-open state
        ForkOpenState.clear();
        
        RuntimeScalar handle = args.length == 1 ? ((RuntimeScalar) args[0]) : select(new RuntimeList(), RuntimeContextType.SCALAR);
        RuntimeIO fh = getExistingRuntimeIO(handle);

        // Handle case where the filehandle is invalid/corrupted
        if (fh == null) {
            if (unopenedWarningsEnabled()) {
                String name = filehandleShortName(handle);
                String message = "close() on unopened filehandle"
                        + (name == null || name.isEmpty() ? "" : " " + name);
                WarnDie.warn(new RuntimeScalar(message), new RuntimeScalar(""));
            }
            // Return false (undef in boolean context) for invalid filehandle
            return new RuntimeScalar();
        }

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedClose(tieHandle);
        }

        if (fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
            if (!fh.failedOpen && unopenedWarningsEnabled()) {
                String name = filehandleShortName(handle);
                String message = "close() on unopened filehandle"
                        + (name == null || name.isEmpty() ? "" : " " + name);
                WarnDie.warn(new RuntimeScalar(message), new RuntimeScalar(""));
            }
            GlobalVariable.getGlobalVariable("main::!").set(9);
            return scalarFalse;
        }

        return fh.close();
    }

    static boolean unopenedWarningsEnabled() {
        return Warnings.isCategoryEnabledAtPerlXsCaller("unopened");
    }

    /** Resolve a handle for operations that must not create a symbolic glob. */
    private static RuntimeIO getExistingRuntimeIO(RuntimeScalar handle) {
        if (!handle.isString()) {
            return handle.getRuntimeIO();
        }
        String name = NameNormalizer.normalizeVariableName(handle.toString(), "main");
        RuntimeGlob glob = GlobalVariable.getExistingGlobalIO(name);
        RuntimeScalar ioSlot = glob == null ? null : glob.getIO();
        return ioSlot == null ? null : ioSlot.getRuntimeIO();
    }

    private static String filehandleShortName(RuntimeScalar handle) {
        if (!(handle.value instanceof RuntimeGlob glob) || glob.globName == null) {
            return null;
        }
        int separator = glob.globName.lastIndexOf("::");
        return separator >= 0 ? glob.globName.substring(separator + 2) : glob.globName;
    }

    /**
     * Prints the elements to the specified file handle according to the format string.
     *
     * @param runtimeList
     * @param fileHandle  The file handle to write to.
     * @return A RuntimeScalar indicating the result of the write operation.
     */
    public static RuntimeScalar printf(RuntimeList runtimeList, RuntimeScalar fileHandle) {
        RuntimeIO fh = fileHandle.getRuntimeIO();

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedPrintf(tieHandle, runtimeList);
        }

        // Flatten any arrays in the list (handles "printf @a" where @a contains format + args)
        RuntimeList flatList = new RuntimeList();
        for (RuntimeBase elem : runtimeList.elements) {
            if (elem instanceof RuntimeArray array) {
                for (int j = 0; j < array.size(); j++) {
                    flatList.add(array.get(j));
                }
            } else {
                flatList.add(elem);
            }
        }

        // Handle empty argument list (printf +())
        if (flatList.elements.isEmpty()) {
            return scalarTrue;
        }

        RuntimeScalar format = (RuntimeScalar) flatList.elements.removeFirst(); // Extract the format string from elements
        RuntimeScalar.checkTaint(format, "printf");

        String formattedString;

        // Use sprintf to get the formatted string
        try {
            formattedString = SprintfOperator.sprintf(format, flatList).toString();
        } catch (PerlCompilerException e) {
            // Change sprintf error messages to printf
            String message = e.getMessage();
            if (message != null && message.contains("Integer overflow in format string for sprintf ")) {
                throw new PerlCompilerException("Integer overflow in format string for printf ");
            }
            // Re-throw other exceptions unchanged
            throw e;
        }

        // Write the formatted content to the file handle
        return fh.write(formattedString);
    }

    /**
     * Prints the elements to the specified file handle with a separator and newline.
     *
     * @param runtimeList
     * @param fileHandle  The file handle to write to.
     * @return A RuntimeScalar indicating the result of the write operation.
     */
    public static RuntimeScalar print(RuntimeList runtimeList, RuntimeScalar fileHandle) {
        return print(runtimeList, fileHandle, null, 0);
    }

    /** Print with the source location of the Perl print operator for diagnostics. */
    public static RuntimeScalar print(RuntimeList runtimeList, RuntimeScalar fileHandle,
                                      String fileName, int lineNumber) {
        RuntimeIO fh = fileHandle.getRuntimeIO();

        for (RuntimeBase element : runtimeList.elements) {
            if (element instanceof RuntimeScalar scalar
                    && scalar.type == RuntimeScalarType.UNDEF) {
                WarnDie.warnWithCategory(
                        new RuntimeScalar("Use of uninitialized value in print"),
                        RuntimeScalarCache.scalarEmptyString,
                        "uninitialized", fileName, lineNumber);
            }
        }

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedPrint(tieHandle, runtimeList);
        }

        if (fh == null || ((fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) && fh.directoryIO == null)) {
            getGlobalVariable("main::!").set(9);
            return scalarFalse;
        }

        String newline = OutputRecordSeparator.getInternalORS();  // fetch $\ (internal copy, not affected by aliasing)
        boolean first = true;

        try {
            StringBuilder output = new StringBuilder();
            RuntimeScalar result = scalarTrue;
            for (RuntimeBase element : runtimeList.elements) {
                if (!first) {
                    // $, is fetched between arguments, not before the first one.
                    // When it is tied, FETCH may itself write to this handle;
                    // flush the preceding argument first. Keep ordinary print
                    // calls as one write so PerlIO layer callback lifecycles
                    // remain unchanged.
                    RuntimeScalar separator = getGlobalVariable("main::,");
                    if (separator.type == RuntimeScalarType.TIED_SCALAR) {
                        if (!output.isEmpty()) {
                            result = fh.write(output.toString());
                            // A tied $, may print from FETCH.  Make the preceding
                            // argument observable before that re-entrant write.
                            fh.flush();
                            output.setLength(0);
                        }
                        output.append(separator.toString());
                    } else {
                        output.append(OutputFieldSeparator.getInternalOFS());
                    }
                }
                output.append(element.toString());
                first = false;
            }

            // Append the newline character
            output.append(newline);
            result = fh.write(output.toString());
            return result;
        } catch (java.nio.channels.NonWritableChannelException e) {
            // Writing to a read-only filehandle (opened with "<")
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Filehandle opened only for input"),
                    new RuntimeScalar(""),
                    "io");
            return new RuntimeScalar(); // undef
        } catch (RuntimeException e) {
            // A format argument expression can die (for example an unavailable
            // lexical sub).  write() must let Perl's surrounding eval capture
            // that exception rather than converting it into a false result.
            throw e;
        } catch (Exception e) {
            getGlobalVariable("main::!").set("File operation failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * Prints the elements to the specified file handle with a separator and a newline at the end.
     *
     * @param runtimeList
     * @param fileHandle  The file handle to write to.
     * @return A RuntimeScalar indicating the result of the write operation.
     */
    public static RuntimeScalar say(RuntimeList runtimeList, RuntimeScalar fileHandle) {
        String callPackage = RuntimeCode.getActiveSymbolicCallPackage();
        String importedSayName = (callPackage == null || callPackage.isBlank()
                ? "main" : callPackage) + "::say";
        if (GlobalVariable.isSubs.getOrDefault(importedSayName, false)) {
            RuntimeScalar importedSay = GlobalVariable.getGlobalCodeRef(importedSayName);
            if (importedSay != null) {
                // The parser may see the core say feature before a runtime
                // import has installed an overriding subroutine. Honor the
                // imported call at execution time, as Perl does for use subs
                // and Exporter imports.
                return RuntimeCode.apply(importedSay, new RuntimeArray(runtimeList),
                        RuntimeContextType.SCALAR).getFirst();
            }
        }

        RuntimeIO fh = fileHandle.getRuntimeIO();
        if (fh instanceof TieHandle tieHandle) {
            // Perl implements say on a tied handle as a localized print with
            // $\ set to a newline.  The newline is not an extra PRINT
            // argument; the tie implementation observes the localized
            // separator instead.
            RuntimeScalar outputSeparator = getGlobalVariable("main::\\");
            int localLevel = DynamicVariableManager.getLocalLevel();
            DynamicVariableManager.pushLocalVariable(outputSeparator);
            outputSeparator.set("\n");
            try {
                return TieHandle.tiedPrint(tieHandle, runtimeList);
            } finally {
                DynamicVariableManager.popToLocalLevel(localLevel);
            }
        }

        StringBuilder sb = new StringBuilder();
        String separator = getGlobalVariable("main::,").toString(); // fetch $,
        boolean first = true;

        // Iterate through elements and append them with the separator
        for (RuntimeBase element : runtimeList.elements) {
            if (!first) {
                sb.append(separator);
            }
            sb.append(element.toString());
            first = false;
        }

        // Append the newline character
        sb.append("\n");

        try {
            // Write the content to the file handle
            if (fh == null || ((fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) && fh.directoryIO == null)) {
                getGlobalVariable("main::!").set(9);
                return scalarFalse;
            }
            return fh.write(sb.toString());
        } catch (java.nio.channels.NonWritableChannelException e) {
            // Writing to a read-only filehandle (opened with "<")
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Filehandle opened only for input"),
                    new RuntimeScalar(""),
                    "io");
            return new RuntimeScalar(); // undef
        } catch (Exception e) {
            getGlobalVariable("main::!").set("File operation failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * Reads EOF flag from a file handle.
     *
     * @param fileHandle The file handle.
     * @return A RuntimeScalar with the flag.
     */
    public static RuntimeScalar eof(RuntimeScalar fileHandle) {
        boolean argless = !fileHandle.getDefinedBoolean();
        RuntimeIO fh = fileHandle.getRuntimeIO();

        RuntimeIO argvRuntime = GlobalVariable.getGlobalIO("main::ARGV").getRuntimeIO();
        if (argless && !(argvRuntime instanceof TieHandle) && (DiamondIO.hasActiveTraversal()
                || !GlobalVariable.getGlobalArray("main::ARGV").isEmpty())) {
            return DiamondIO.eof();
        }

        // Handle undefined or invalid filehandle
        if (fh == null) {
            if (argless) {
                RuntimeIO last = RuntimeIO.getLastAccessedHandle();
                if (last != null) {
                    if (last instanceof TieHandle tieHandle) {
                        return TieHandle.tiedEof(tieHandle, new RuntimeList(new RuntimeScalar(0)));
                    }
                    return last.eof();
                }
                // Perl's eof() defaults to ARGV if ${^LAST_FH} is unset
                RuntimeIO argv = GlobalVariable.getGlobalIO("main::ARGV").getRuntimeIO();
                if (argv == null || argv.ioHandle == null || argv.ioHandle instanceof ClosedIOHandle) {
                    return scalarTrue;
                }
                return argv.eof();
            }
            if (fileHandle.value instanceof RuntimeGlob) {
                return scalarTrue;
            }
            GlobalVariable.getGlobalVariable("main::!")
                    .set(new RuntimeScalar(9));
            return scalarUndef;
        }

        if (fh instanceof TieHandle tieHandle) {
            // Bare `eof` is the zero-argument tied EOF form.  The parser
            // dispatches parenthesized/explicit forms through the list
            // overload, which supplies their corresponding flag.
            return TieHandle.tiedEof(tieHandle, new RuntimeList(new RuntimeScalar(0)));
        }

        return fh.eof();
    }

    public static RuntimeScalar eof(RuntimeList runtimeList, RuntimeScalar fileHandle) {
        boolean argless = !fileHandle.getDefinedBoolean();
        RuntimeIO fh = fileHandle.getRuntimeIO();

        boolean explicitEmptyCall = runtimeList.size() == 1 && runtimeList.getFirst().getInt() == 2;
        RuntimeIO argvRuntime = GlobalVariable.getGlobalIO("main::ARGV").getRuntimeIO();
        if (argless && !(argvRuntime instanceof TieHandle)
                && (runtimeList.isEmpty() || explicitEmptyCall)
                && (DiamondIO.hasActiveTraversal()
                || !GlobalVariable.getGlobalArray("main::ARGV").isEmpty())) {
            return DiamondIO.eof();
        }

        // Handle undefined or invalid filehandle
        if (fh == null) {
            if (argless) {
                RuntimeIO argv = GlobalVariable.getGlobalIO("main::ARGV").getRuntimeIO();
                if (argv instanceof TieHandle tieHandle) {
                    RuntimeList tiedArgs = runtimeList.isEmpty()
                            ? new RuntimeList(new RuntimeScalar(0))
                            : runtimeList;
                    return TieHandle.tiedEof(tieHandle, tiedArgs);
                }
                RuntimeIO last = RuntimeIO.getLastAccessedHandle();
                if (last != null) {
                    if (last instanceof TieHandle tieHandle) {
                        return TieHandle.tiedEof(tieHandle, new RuntimeList(new RuntimeScalar(0)));
                    }
                    return last.eof();
                }
                if (argv == null || argv.ioHandle == null || argv.ioHandle instanceof ClosedIOHandle) {
                    return scalarTrue;
                }
                return argv.eof();
            }
            if (fileHandle.value instanceof RuntimeGlob) {
                return scalarTrue;
            }
            GlobalVariable.getGlobalVariable("main::!")
                    .set(new RuntimeScalar(9));
            return scalarUndef;
        }

        if (fh instanceof TieHandle tieHandle) {
            RuntimeList tiedArgs = runtimeList.isEmpty()
                    ? new RuntimeList(new RuntimeScalar(1))
                    : runtimeList;
            return TieHandle.tiedEof(tieHandle, tiedArgs);
        }

        return fh.eof();
    }

    /**
     * System-level read operation that bypasses PerlIO layers.
     * sysread FILEHANDLE,SCALAR,LENGTH[,OFFSET]
     *
     * @param args Contains FILEHANDLE, TARGET, LENGTH and optional OFFSET
     * @return Number of bytes read, 0 at EOF, or undef on error
     */
    private static void setByteString(RuntimeScalar target, String value) {
        RuntimeScalar tmp = new RuntimeScalar(value);
        tmp.type = RuntimeScalarType.BYTE_STRING;
        tmp.taintFromExternalInput();
        target.set(tmp);
    }

    public static RuntimeScalar sysread(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            throw new PerlCompilerException("Not enough arguments for sysread");
        }

        RuntimeScalar fileHandle = args[0].scalar();

        RuntimeIO fh = fileHandle.getRuntimeIO();

        // Check if fh is null (invalid filehandle)
        if (fh == null) {
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warn(
                    new RuntimeScalar("sysread() on unopened filehandle"),
                    new RuntimeScalar("\n")
            );
            return new RuntimeScalar(); // undef
        }

        if (fh instanceof TieHandle tieHandle) {
            RuntimeScalar target = args[1].scalar().scalarDeref();
            RuntimeScalar length = args[2].scalar();
            RuntimeList tieArgs = args.length > 3
                    ? new RuntimeList(target, length, args[3].scalar())
                    : new RuntimeList(target, length);
            return TieHandle.tiedRead(tieHandle, tieArgs);
        }

        // Check for closed handle
        if (fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warn(
                    new RuntimeScalar("sysread() on closed filehandle"),
                    new RuntimeScalar("\n")
            );
            return new RuntimeScalar(); // undef
        }

        // Check for :utf8 layer
        if (hasUtf8Layer(fh)) {
            throw new PerlCompilerException("sysread() isn't allowed on :utf8 handles");
        }

        RuntimeScalar argumentTarget = args[1].scalar();
        RuntimeScalar target = argumentTarget.scalarDeref();
        RuntimeScalar restored = GlobalVariable.restoreForeachAliasForIo(argumentTarget);
        if (restored == null) {
            restored = GlobalVariable.restoreForeachAliasForIo(target);
        }
        if (restored != null) {
            target = restored;
        }
        int length = args[2].scalar().getInt();
        int offset = 0;

        if (args.length > 3) {
            offset = args[3].scalar().getInt();
        }

        // Validate arguments before touching the file position. Perl throws
        // for these programmer errors; reading first would consume bytes and
        // leave the target partially modified when the offset is invalid.
        if (length < 0) {
            throw new PerlCompilerException("Negative length");
        }

        if (offset < 0) {
            int targetLength = target.toString().length();
            offset = targetLength + offset;
            if (offset < 0) {
                throw new PerlCompilerException("Offset outside string");
            }
        }

        // Check for in-memory handles (ScalarBackedIO)
        // System Perl does not support sysread on in-memory file handles —
        // it returns undef and sets $! to "Bad file descriptor".
        IOHandle baseHandle = getBaseHandle(fh.ioHandle);

        if (baseHandle instanceof ScalarBackedIO scalarIO) {
            getGlobalVariable("main::!").set("Bad file descriptor");
            return new RuntimeScalar(); // undef
        }

        // Try to perform the system read
        RuntimeScalar result;
        try {
            result = baseHandle.sysread(length);
        } catch (Exception e) {
            // This might happen with write-only handles
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warn(
                    new RuntimeScalar("Filehandle opened only for output"),
                    new RuntimeScalar("\n")
            );
            return new RuntimeScalar(); // undef
        }

        // Check if the result indicates an error (like from ClosedIOHandle)
        if (!result.getDefinedBoolean()) {
            String errorMsg = getGlobalVariable("main::!").toString();

            if (errorMsg.toLowerCase().contains("closed")) {
                WarnDie.warn(
                        new RuntimeScalar("sysread() on closed filehandle"),
                        new RuntimeScalar("\n")
                );
            } else if (errorMsg.toLowerCase().contains("output") || errorMsg.toLowerCase().contains("write")) {
                WarnDie.warn(
                        new RuntimeScalar("Filehandle opened only for output"),
                        new RuntimeScalar("\n")
                );
            }
            return new RuntimeScalar(); // undef
        }

        String data = result.toString();
        int bytesRead = data.length();

        if (bytesRead == 0) {
            // EOF or zero-byte read
            if (offset == 0) {
                // Clear the buffer when no offset is specified
                setByteString(target, "");
            }
            // Otherwise preserve the buffer when using offset
            return new RuntimeScalar(0);
        }

        // Handle offset
        String currentValue = target.toString();
        int currentLength = currentValue.length();

        // Pad with nulls if needed
        if (offset > currentLength) {
            StringBuilder padded = new StringBuilder(currentValue);
            while (padded.length() < offset) {
                padded.append('\0');
            }
            currentValue = padded.toString();
        }

        // Place the data at the specified offset
        StringBuilder newValue = new StringBuilder();
        if (offset > 0) {
            newValue.append(currentValue, 0, Math.min(offset, currentValue.length()));
        }
        newValue.append(data);

        setByteString(target, newValue.toString());
        return new RuntimeScalar(bytesRead);
    }

    /**
     * System-level write operation that bypasses PerlIO layers.
     * syswrite FILEHANDLE,SCALAR[,LENGTH[,OFFSET]]
     *
     * @param args Contains FILEHANDLE, SCALAR, optional LENGTH and OFFSET
     * @return Number of bytes written, or undef on error
     */
    public static RuntimeScalar syswrite(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            throw new PerlCompilerException("Not enough arguments for syswrite");
        }

        RuntimeScalar fileHandle = args[0].scalar();
        RuntimeIO fh = fileHandle.getRuntimeIO();

        // Check TieHandle FIRST (before closed handle check), matching sysread/print pattern.
        // TieHandle extends RuntimeIO which initializes ioHandle as ClosedIOHandle,
        // so the closed-handle check would incorrectly catch tied handles.
        if (fh instanceof TieHandle tieHandle) {
            RuntimeScalar data = args[1].scalar();
            int dataLen = data.toString().length();
            RuntimeScalar lengthArg = args.length > 2 ? args[2].scalar() : new RuntimeScalar(dataLen);
            if (args.length > 3) {
                return TieHandle.tiedWrite(tieHandle, data, lengthArg, args[3].scalar());
            } else {
                return TieHandle.tiedWrite(tieHandle, data, lengthArg);
            }
        }

        // Check if fh is null or closed (after TieHandle check)
        if (fh == null || fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
            getGlobalVariable("main::!").set("Bad file descriptor");
            WarnDie.warn(
                    new RuntimeScalar("syswrite() on closed filehandle"),
                    new RuntimeScalar("\n")
            );
            return new RuntimeScalar(); // undef
        }

        // Check for :utf8 layer
        if (hasUtf8Layer(fh)) {
            throw new PerlCompilerException("syswrite() isn't allowed on :utf8 handles");
        }

        String data = args[1].scalar().toString();
        int length = data.length();
        int offset = 0;

        // Handle optional LENGTH parameter
        if (args.length > 2) {
            length = args[2].scalar().getInt();
        }

        // Handle optional OFFSET parameter
        if (args.length > 3) {
            offset = args[3].scalar().getInt();
        }

        if (length < 0) {
            throw new PerlCompilerException("Negative length");
        }

        // Handle negative offset
        if (offset < 0) {
            offset = data.length() + offset;
            if (offset < 0) {
                throw new PerlCompilerException("Offset outside string");
            }
        }

        // Check offset bounds
        if (offset > data.length()) {
            throw new PerlCompilerException("Offset outside string");
        }

        // Calculate actual length to write
        int availableLength = data.length() - offset;
        if (length > availableLength) {
            length = availableLength;
        }

        // Check for characters > 255
        String toWrite = data.substring(offset, offset + length);
        StringParser.assertNoWideCharacters(toWrite, "syswrite");

        // Check for in-memory handles (ScalarBackedIO)
        IOHandle baseHandle = getBaseHandle(fh.ioHandle);
        if (baseHandle instanceof ScalarBackedIO) {
            getGlobalVariable("main::!").set("Invalid argument");
            return new RuntimeScalar(); // undef
        }

        // Try to perform the system write
        RuntimeScalar result;
        try {
            result = baseHandle.syswrite(toWrite);
        } catch (Exception e) {
            // Handle various exceptions
            String exceptionType = e.getClass().getSimpleName();
            String msg = e.getMessage();

            if (e instanceof java.nio.channels.ClosedChannelException ||
                    (msg != null && msg.contains("closed"))) {
                // Closed channel
                getGlobalVariable("main::!").set("Bad file descriptor");
                WarnDie.warn(
                        new RuntimeScalar("syswrite() on closed filehandle"),
                        new RuntimeScalar("\n")
                );
                return new RuntimeScalar(); // undef
            } else if (e instanceof java.nio.channels.NonWritableChannelException ||
                    exceptionType.contains("NonWritableChannel")) {
                // Read-only handle
                getGlobalVariable("main::!").set("Bad file descriptor");
                WarnDie.warn(
                        new RuntimeScalar("Filehandle opened only for input"),
                        new RuntimeScalar("\n")
                );
                return new RuntimeScalar(); // undef
            } else {
                // Other errors
                getGlobalVariable("main::!").set(msg != null ? msg : "I/O error");
                return new RuntimeScalar(); // undef
            }
        }

        // Check if the result indicates an error
        if (!result.getDefinedBoolean()) {
            String errorMsg = getGlobalVariable("main::!").toString().toLowerCase();
            if (errorMsg.contains("closed")) {
                WarnDie.warn(
                        new RuntimeScalar("syswrite() on closed filehandle"),
                        new RuntimeScalar("\n")
                );
            } else if (errorMsg.contains("input") || errorMsg.contains("read")) {
                WarnDie.warn(
                        new RuntimeScalar("Filehandle opened only for input"),
                        new RuntimeScalar("\n")
                );
            }
        }

        return result;
    }

    /**
     * Checks if the handle has a :utf8 layer.
     */
    private static boolean hasUtf8Layer(RuntimeIO fh) {
        IOHandle handle = fh.ioHandle;
        while (handle instanceof LayeredIOHandle layered) {
            String layers = layered.getCurrentLayers();
            if (layers.contains(":utf8") || layers.contains(":encoding")) {
                return true;
            }
            handle = layered.getDelegate();
        }
        return false;
    }

    /**
     * Gets the base handle by unwrapping all layers.
     */
    private static IOHandle getBaseHandle(IOHandle handle) {
        while (handle instanceof LayeredIOHandle layered) {
            handle = layered.getDelegate();
        }
        return handle;
    }

    /**
     * Opens a file using system-level open flags.
     *
     * @param runtimeList The list containing filehandle, filename, mode, and optional perms
     * @return A RuntimeScalar indicating success (1) or failure (0)
     */
    public static RuntimeScalar sysopen(int ctx, RuntimeBase... args) {
        // sysopen FILEHANDLE,FILENAME,MODE
        // sysopen FILEHANDLE,FILENAME,MODE,PERMS

        if (args.length < 3) {
            throw new PerlCompilerException("Not enough arguments for sysopen");
        }

        RuntimeScalar fileHandle = args[0].scalar();
        RuntimeScalar fileNameArg = args[1].scalar();
        RuntimeScalar modeArg = args[2].scalar();
        String fileName = fileNameArg.toString();
        int mode = modeArg.getInt();
        int perms = 0666; // Default permissions (octal)

        if (args.length >= 4) {
            perms = args[3].scalar().getInt();
        }

        // Convert numeric flags to mode string for RuntimeIO
        String modeStr = "";

        // Common flag combinations
        int O_RDONLY = 0;
        int O_WRONLY = 1;
        int O_RDWR = 2;
        int O_CREAT = 0100; // 64 in decimal
        int O_EXCL = 0200;  // 128 in decimal
        int O_APPEND = 02000; // 1024 in decimal
        int O_TRUNC = 01000;  // 512 in decimal
        int O_NOFOLLOW = 0400000; // Reject a symlink in the final path component

        int baseMode = mode & 3; // Get the lowest 2 bits
        boolean canWrite = baseMode != O_RDONLY
                || (mode & (O_CREAT | O_APPEND | O_TRUNC)) != 0;
        if (canWrite) {
            RuntimeScalar.checkTaint(fileNameArg, "sysopen");
            RuntimeScalar.checkTaint(modeArg, "sysopen");
            if (args.length >= 4) {
                RuntimeScalar.checkTaint(args[3].scalar(), "sysopen");
            }
        }

        File file = RuntimeIO.resolveFile(fileName);
        if ((mode & O_NOFOLLOW) != 0 && Files.isSymbolicLink(file.toPath())) {
            getGlobalVariable("main::!").set("Too many levels of symbolic links");
            return scalarUndef;
        }

        // Determine the base mode
        if (baseMode == O_RDONLY) {
            modeStr = "<";
        } else if (baseMode == O_WRONLY) {
            if ((mode & O_APPEND) != 0) {
                modeStr = ">>";
            } else if ((mode & O_TRUNC) != 0) {
                modeStr = ">";
            } else {
                // The sysopen flags are applied separately below; RuntimeIO's
                // ordinary ">" mode would incorrectly truncate the file.
                modeStr = ">";
            }
        } else if (baseMode == O_RDWR) {
            if ((mode & O_APPEND) != 0) {
                modeStr = "+>>";
            } else {
                modeStr = "+<";
            }
        }

        RuntimeIO fh = null;

        // Create and open a new file in one operation. Applying restrictive
        // permissions before reopening breaks descriptors requested with
        // O_RDWR (for example mode 0400), while Perl keeps the creating
        // descriptor writable and only restricts later opens.
        if ((mode & O_CREAT) != 0) {
            boolean existed = file.exists();
            // O_EXCL: "error if O_CREAT and the file already exists"
            if ((mode & O_EXCL) != 0 && existed) {
                getGlobalVariable("main::!").set("File exists");
                return scalarUndef;
            }
            if (!existed) {
                try {
                    if (baseMode == O_RDONLY) {
                        // FileChannel cannot create a file opened only for
                        // reading. Perl's O_RDONLY|O_CREAT does exactly that,
                        // so create the directory entry atomically and then
                        // reopen it with the requested read-only access.
                        Files.createFile(file.toPath());
                        if (!applyFilePermissions(file.toPath(), 0600)) {
                            throw new IOException("Unable to make newly created file readable");
                        }
                        fh = RuntimeIO.openForSysopen(fileName, modeStr,
                                true, false, false, false, false);
                        if (fh == null) {
                            return scalarUndef;
                        }
                        applyFilePermissions(file.toPath(), UmaskOperator.applyUmask(perms));
                    } else {
                        Set<StandardOpenOption> createOptions = new HashSet<>();
                        createOptions.add(StandardOpenOption.CREATE_NEW);
                        if (baseMode == O_WRONLY) {
                            createOptions.add(StandardOpenOption.WRITE);
                        } else {
                            createOptions.add(StandardOpenOption.READ);
                            createOptions.add(StandardOpenOption.WRITE);
                        }

                        CustomFileChannel channel = new CustomFileChannel(file.toPath(), createOptions);
                        fh = new RuntimeIO(channel);
                        fh.openedPath = file.toPath();
                        RuntimeIO.addHandle(channel);
                        // sysopen() is a descriptor-level open. Unlike open(), it
                        // must not install the platform text layer (:crlf on
                        // Windows); PerlIO::get_layers reports only the base unix
                        // layer until the caller explicitly applies another one.
                        if (!fh.applySysopenLayers(modeStr)) {
                            channel.close();
                            return scalarUndef;
                        }
                        applyFilePermissions(file.toPath(), UmaskOperator.applyUmask(perms));
                    }
                } catch (FileAlreadyExistsException e) {
                    // Another creator won the race after the existence check.
                    // O_CREAT without O_EXCL opens that file normally.
                    if ((mode & O_EXCL) != 0) {
                        getGlobalVariable("main::!").set("File exists");
                        return scalarUndef;
                    }
                } catch (IOException e) {
                    // Failed to create file
                    if (fh != null) {
                        fh.close();
                    }
                    RuntimeIO.handleIOException(e, "sysopen failed");
                    return scalarUndef;
                }
            }
        }

        if (fh == null) {
            fh = RuntimeIO.openForSysopen(fileName, modeStr,
                    baseMode != O_WRONLY, baseMode != O_RDONLY,
                    (mode & O_CREAT) != 0, (mode & O_TRUNC) != 0,
                    (mode & O_APPEND) != 0);
        }
        if (fh == null) {
            return scalarUndef;
        }

        RuntimeGlob targetGlob = directFileHandleGlob(fileHandle);
        if (targetGlob == null && (fileHandle.type == RuntimeScalarType.STRING
                || fileHandle.type == RuntimeScalarType.BYTE_STRING) && fileHandle.value instanceof String name) {
            if (!name.isEmpty() && name.matches("^[A-Za-z_][A-Za-z0-9_]*(::[A-Za-z_][A-Za-z0-9_]*)*$")) {
                String fullName = name.contains("::") ? name : ("main::" + name);
                targetGlob = GlobalVariable.getGlobalIO(fullName);
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                newGlob.value = targetGlob;
                fileHandle.set(newGlob);
            }
        }

        if (targetGlob != null) {
            targetGlob.openIO(fh);
            retainLiveIoGlobOwners(targetGlob, fileHandle);
        } else {
            RuntimeScalar newGlob = new RuntimeScalar();
            newGlob.type = RuntimeScalarType.GLOBREFERENCE;
            RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(fh);
            newGlob.value = anonGlob;
            RuntimeIO.registerGlobForFdRecycling(anonGlob, fh);
            RuntimeScalar assignedHandle = fileHandle.set(newGlob);
            RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
        }
        return scalarTrue;
    }

    /**
     * Helper method to apply Unix-style permissions to a file.
     * Uses PosixFilePermissions on Unix-like systems, falls back to basic permissions on Windows.
     *
     * @param path The path to the file
     * @param mode The Unix permission mode (octal)
     * @return true if permissions were successfully applied, false otherwise
     */
    public static boolean applyFilePermissions(Path path, int mode) {
        try {
            // Check if POSIX permissions are supported
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                // Use POSIX permissions on Unix-like systems
                Set<PosixFilePermission> perms = new HashSet<>();

                // Owner permissions
                if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
                if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
                if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);

                // Group permissions
                if ((mode & 040) != 0) perms.add(PosixFilePermission.GROUP_READ);
                if ((mode & 020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
                if ((mode & 010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);

                // Others permissions
                if ((mode & 04) != 0) perms.add(PosixFilePermission.OTHERS_READ);
                if ((mode & 02) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
                if ((mode & 01) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);

                Files.setPosixFilePermissions(path, perms);
            } else {
                // Fall back to basic permissions on Windows
                File file = path.toFile();

                // Windows only supports read/write permissions, not execute
                boolean ownerRead = (mode & 0400) != 0;
                boolean ownerWrite = (mode & 0200) != 0;
                boolean ownerExecute = (mode & 0100) != 0;

                // On Windows, we can only set owner permissions
                file.setReadable(ownerRead, true);
                file.setWritable(ownerWrite, true);
                file.setExecutable(ownerExecute, true);

                // If any group/other has read permission, make readable by all
                if ((mode & 044) != 0) {
                    file.setReadable(true, false);
                }
                // If any group/other has write permission, make writable by all
                if ((mode & 022) != 0) {
                    file.setWritable(true, false);
                }
                // If any group/other has execute permission, make executable by all
                if ((mode & 011) != 0) {
                    file.setExecutable(true, false);
                }
                Stat.rememberWindowsMode(path, mode);
            }
            return true;
        } catch (IOException | SecurityException e) {
            // Permission denied or other error
            return false;
        }
    }

    /**
     * Executes a Perl format against a filehandle.
     * write FILEHANDLE
     * write
     * <p>
     * This function looks up the format associated with the filehandle name,
     * executes it with the current values of format variables, and writes
     * the formatted output to the filehandle.
     *
     * @param ctx  The runtime context
     * @param args Optional filehandle argument (defaults to currently selected handle)
     * @return A RuntimeScalar indicating success (1) or failure (0)
     */
    public static RuntimeScalar write(int ctx, RuntimeBase... args) {
        String formatName;
        RuntimeIO fh = RuntimeIO.getSelectedHandle();
        if (fh == null) fh = RuntimeIO.getStdout();
        RuntimeCode callSiteCode = RuntimeCode.getActiveCodeAt(0);
        String callSitePackage = callSiteCode == null || callSiteCode.packageName == null
                || callSiteCode.packageName.isBlank()
                ? RuntimeCode.getCurrentPackage() : callSiteCode.packageName;
        boolean unopenedFileHandle = false;

        if (args.length == 0) {
            // No argument writes to the selected handle using its active format.
            formatName = CurrentFormatVariable.currentFormatName(fh);
        } else {
            // One argument: write FILEHANDLE uses that handle's active format.
            RuntimeScalar arg = args[0].scalar();
            RuntimeIO argFh = getExistingRuntimeIO(arg);
            if (argFh == null) {
                getGlobalVariable("main::!").set(9);
                String name = filehandleShortName(arg);
                if (name == null || name.isEmpty()) name = arg.toString();
                WarnDie.warnWithCategory(
                        new RuntimeScalar("write() on unopened filehandle " + name),
                        new RuntimeScalar(""), "unopened");
                return scalarFalse;
            }
            fh = argFh;
            formatName = CurrentFormatVariable.currentFormatName(fh);
            unopenedFileHandle = !(fh instanceof TieHandle)
                    && (fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle);
        }

        // A localized $^ selects the top-of-page format for this handle.  It
        // must be resolved independently of $~, and an explicitly empty or
        // missing name is observable as an Undefined top format diagnostic.
        // Do not synthesize a default top format when $^ has never been
        // assigned: ordinary writes do not require one.
        RuntimeFormat topFormat = null;
        if (fh.currentTopFormatInitialized) {
            String requestedTopFormatName = CurrentFormatVariable.currentTopFormatName(fh);
            String topFormatName = requestedTopFormatName;
            if (topFormatName == null) topFormatName = "";
            if (!topFormatName.isEmpty()) {
                topFormatName = NameNormalizer.normalizeVariableName(topFormatName, callSitePackage);
            }
            topFormat = GlobalVariable.getGlobalFormatRef(topFormatName);
            if (topFormat == null || !topFormat.isFormatDefined()) {
                String errorMsg = "Undefined top format \"" + requestedTopFormatName + "\" called";
                getGlobalVariable("main::!").set(errorMsg);
                throw new RuntimeException(errorMsg);
            }
        }

        // Preserve the caller-facing name for diagnostics.  Lookup uses a
        // qualified key, but Perl reports the supplied name rather than the
        // internal package-qualified lookup key.
        String requestedFormatName = formatName;

        // An empty $~ denotes the default format slot and must remain empty
        // for Perl's "Undefined format \"\"" diagnostic.  Normalizing it
        // invents a package name (main::::) and changes the observable error.
        if (!formatName.isEmpty()) {
            formatName = NameNormalizer.normalizeVariableName(formatName, callSitePackage);
        }

        // Look up the format
        RuntimeFormat format = GlobalVariable.getGlobalFormatRef(formatName);

        if (format == null || !format.isFormatDefined()) {
            // Format not found or not defined
            String errorMsg = "Undefined format \"" + requestedFormatName + "\" called";
            getGlobalVariable("main::!").set(errorMsg);
            throw new RuntimeException(errorMsg);
        }

        try {
            // Execute the format with arguments from current scope
            // For now, we'll pass empty arguments and let the format execution handle variable lookup
            // In a full implementation, this would collect format variables from the current scope
            RuntimeList formatArgs = new RuntimeList();

            // TODO: Collect format variables from current scope
            // This would involve scanning for variables referenced in the format's argument lines
            // and collecting their current values from the symbol table
            // For now, the format execution will need to handle variable lookup internally

            // formline() accumulates pending records in $^A.  write() emits
            // those records before its named body format, with the same page
            // accounting as ordinary format output, then clears $^A.
            RuntimeScalar accumulator = getGlobalVariable(GlobalContext.encodeSpecialVar("A"));
            String pendingAccumulator = accumulator.toString();
            accumulator.set("");
            String formattedOutput = pendingAccumulator + format.execute(formatArgs);
            if (format.didLastExecutionReturn()) {
                return scalarFalse;
            }

            // Perl evaluates format arguments before reporting that the
            // destination handle is unopened. Preserve those side effects,
            // but do not send the rendered text to the selected handle.
            if (unopenedFileHandle) {
                getGlobalVariable("main::!").set(9);
                String name = filehandleShortName(args[0].scalar());
                if (name == null || name.isEmpty()) name = formatName;
                WarnDie.warnWithCategory(
                        new RuntimeScalar("write() on unopened filehandle " + name),
                        new RuntimeScalar(""), "unopened");
                return scalarFalse;
            }

            formattedOutput = paginateFormatOutput(fh, topFormat, formattedOutput);

            // Write the formatted output to the filehandle
            RuntimeScalar writeResult = fh.write(formattedOutput);

            return writeResult;

        } catch (RuntimeException e) {
            // A format argument can die while write() materializes the
            // format.  Preserve that exception for an enclosing Perl eval
            // instead of reducing it to a false write result.
            throw e;
        } catch (Exception e) {
            String errorMessage = "Format execution failed: " + e.getMessage();
            getGlobalVariable("main::!").set(errorMessage);
            // A successful eval clears $@ at its boundary. When write() is
            // evaluated, route a formatting failure through that boundary so
            // eval returns undef and publishes the error in $@. Outside eval,
            // retain write's false-result contract.
            if (RuntimeCode.getEvalDepth() > 0) {
                throw new RuntimeException(errorMessage, e);
            }
            return scalarUndef;
        }
    }

    /**
     * Executes a Perl format with explicit arguments.
     * This is a helper method for testing and advanced format usage.
     *
     * @param formatName The name of the format to execute
     * @param args       The arguments to pass to the format
     * @param fileHandle The filehandle to write to
     * @return A RuntimeScalar indicating success (1) or failure (0)
     */
    public static RuntimeScalar writeFormat(String formatName, RuntimeList args, RuntimeScalar fileHandle) {
        RuntimeIO fh = fileHandle.getRuntimeIO();

        if (fh == null) {
            getGlobalVariable("main::!").set("Bad file descriptor");
            return scalarFalse;
        }

        // Look up the format
        RuntimeFormat format = GlobalVariable.getGlobalFormatRef(formatName);

        if (format == null || !format.isFormatDefined()) {
            getGlobalVariable("main::!").set("Undefined format \"" + formatName + "\" called");
            return scalarFalse;
        }

        try {
            String formattedOutput = format.execute(args);
            if (format.didLastExecutionReturn()) {
                return scalarFalse;
            }
            RuntimeScalar writeResult = fh.write(formattedOutput);
            if (writeResult.getBoolean()) {
                accountFormatLines(fh, formattedOutput);
            }
            return writeResult;
        } catch (Exception e) {
            getGlobalVariable("main::!").set("Format execution failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /** Update the selected handle's $- state after a successful format write. */
    private static void accountFormatLines(RuntimeIO fh, String formattedOutput) {
        if (formattedOutput == null || formattedOutput.isEmpty()) return;
        int lines = formattedOutput.endsWith("\n") ? 0 : 1;
        for (int i = 0; i < formattedOutput.length(); i++) {
            if (formattedOutput.charAt(i) == '\n') lines++;
        }
        if (fh.formatLinesLeft <= 0) {
            fh.formatLinesLeft = fh.formatPageLength;
        }
        fh.formatLinesLeft -= lines;
    }

    /**
     * Insert top-of-page formats and page separators while streaming format
     * records.  Both ordinary format text and pre-existing $^A records count
     * against the selected handle's $- state.
     */
    private static String paginateFormatOutput(RuntimeIO fh, RuntimeFormat topFormat,
                                               String formattedOutput) {
        if (formattedOutput == null || formattedOutput.isEmpty()) {
            return "";
        }
        // write() starts a body format on a fresh page when the complete
        // record block cannot fit in the lines remaining on this page.  This
        // is observable with a repeated ENTRY picture following a short EOR
        // record: Perl emits the footer and form feed before the next ENTRY,
        // rather than splitting its first record across the old page.
        if (fh.formatLinesLeft > 0
                && countFormatLines(formattedOutput) > fh.formatLinesLeft) {
            fh.formatLinesLeft = 0;
        }
        StringBuilder paged = new StringBuilder();
        int offset = 0;
        boolean firstPage = true;
        while (offset < formattedOutput.length()) {
            if (fh.formatLinesLeft <= 0) {
                // firstPage is local to this write() call; a later write can
                // still begin after a partially used physical page.  $%
                // records that persistent page state and requires a form
                // feed when this write's preflight moved to the next page.
                boolean pageBreak = !firstPage || fh.formatPageNumber > 0;
                if (pageBreak) {
                    fh.formatPageNumber++;
                } else if (topFormat != null) {
                    // $% is page one while a top format is being evaluated,
                    // although it remains zero for an ordinary first page
                    // without a top format.
                    fh.formatPageNumber = 1;
                }
                firstPage = false;
                fh.formatLinesLeft = fh.formatPageLength;
                if (topFormat != null) {
                    TopFormatOutput topOutput = executeTopFormat(topFormat, fh);
                    paged.append(topOutput.printedText());
                    if (pageBreak) {
                        paged.append('\f');
                    }
                    String topText = topOutput.formatText();
                    paged.append(topText);
                    // Top-format argument evaluation can itself inspect the
                    // magic $- variable.  Its transient state must not alter
                    // the body format's page budget; establish that budget
                    // from the page length and the top text actually emitted.
                    fh.formatLinesLeft = fh.formatPageLength - countFormatLines(topText);
                } else if (pageBreak) {
                    paged.append('\f');
                }
            }

            int newline = formattedOutput.indexOf('\n', offset);
            int end = newline < 0 ? formattedOutput.length() : newline + 1;
            paged.append(formattedOutput, offset, end);
            fh.formatLinesLeft--;
            offset = end;
        }
        return paged.toString();
    }

    /**
     * A TOP argument line can call print (the traditional footer idiom).
     * write() buffers its body format before committing it, so let those
     * callback writes share that buffer instead of sending them ahead of the
     * already formatted page text.
     */
    private static TopFormatOutput executeTopFormat(RuntimeFormat topFormat, RuntimeIO fh) {
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        RuntimeIO capture = new RuntimeIO(new CustomOutputStreamHandle(printed));
        capture.formatPageLength = fh.formatPageLength;
        capture.formatLinesLeft = fh.formatLinesLeft;
        capture.formatPageNumber = fh.formatPageNumber;
        RuntimeIO savedSelectedHandle = RuntimeIO.getSelectedHandle();
        String formatText;
        try {
            RuntimeIO.setSelectedHandle(capture);
            formatText = topFormat.execute(new RuntimeList());
        } finally {
            fh.formatPageLength = capture.formatPageLength;
            fh.formatLinesLeft = capture.formatLinesLeft;
            fh.formatPageNumber = capture.formatPageNumber;
            RuntimeIO.setSelectedHandle(savedSelectedHandle);
        }
        return new TopFormatOutput(printed.toString(StandardCharsets.ISO_8859_1), formatText);
    }

    private record TopFormatOutput(String printedText, String formatText) { }

    private static int countFormatLines(String text) {
        if (text == null || text.isEmpty()) return 0;
        int lines = text.endsWith("\n") ? 0 : 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    /**
     * Implements the formline operator.
     * Formats text according to a format template and appends to $^A.
     *
     * @param ctx  The runtime context
     * @param args The arguments: format template followed by values
     * @return The current value of $^A after appending
     */
    public static RuntimeScalar formline(int ctx, RuntimeBase... args) {
        if (args.length < 1) {
            throw new PerlCompilerException("Not enough arguments for formline");
        }

        // Get the format template
        RuntimeScalar picture = args[0].scalar();
        // A tied format picture is fetched once for both its text and taint
        // provenance. Fetching again below would make a stateful FETCH or
        // overloaded stringification produce a different picture.
        if (picture.type == RuntimeScalarType.TIED_SCALAR) {
            picture = picture.tiedFetch();
        }
        String formatTemplate = picture.toString();

        // For simple cases (like constants in index.t), if there are no format fields,
        // just append the template string directly to $^A
        if (!formatTemplate.contains("@") && !formatTemplate.contains("^")) {
            // Simple case: no format fields, just append the string
            RuntimeScalar accumulator = getGlobalVariable(GlobalContext.encodeSpecialVar("A"));
            boolean resultTainted = accumulator.isTainted() || picture.isTainted()
                    || picture.formatPictureTainted;
            String currentValue = accumulator.toString();
            String result = currentValue + formatTemplate;
            if ((WarningBitsRegistry.getCallSiteHints() & Strict.HINT_BYTES) != 0) {
                accumulator.set(new RuntimeScalar(result.getBytes(StandardCharsets.UTF_8)));
            } else {
                accumulator.set(result);
            }
            accumulator.tainted = resultTainted;
            return scalarTrue;
        }

        // Create arguments list for format processing
        RuntimeList formatArgs = new RuntimeList();
        for (int i = 1; i < args.length; i++) {
            // The formline prototype is $@.  A supplied @_ (or any other
            // aggregate) is list-valued here, not the aggregate's scalar
            // element count.
            formatArgs.addFlattened(args[i]);
        }

        // For complex format templates with @ or ^ fields, use RuntimeFormat
        // Note: This is a simplified implementation - full format support would require
        // parsing the format template properly
        try {
            // Create a temporary RuntimeFormat to process the template
            RuntimeFormat tempFormat = new RuntimeFormat("FORMLINE_TEMP", formatTemplate);

            // Execute the format and get the result
            String formattedOutput = tempFormat.execute(formatArgs);

            // Append to $^A
            RuntimeScalar accumulator = getGlobalVariable(GlobalContext.encodeSpecialVar("A"));
            boolean resultTainted = accumulator.isTainted() || picture.isTainted()
                    || picture.formatPictureTainted;
            resultTainted |= tempFormat.isLastExecutionTainted();
            String currentValue = accumulator.toString();
            accumulator.set(currentValue + formattedOutput);
            accumulator.tainted = resultTainted;

            // Return success (1)
            return scalarTrue;
        } catch (RuntimeFormat.FormatFieldMutationException e) {
            // Perl updates $^A with the formatted prefix before the ^ field
            // fails while attempting to consume a bare typeglob operand.
            RuntimeScalar accumulator = getGlobalVariable(GlobalContext.encodeSpecialVar("A"));
            accumulator.set(accumulator.toString() + e.renderedText());
            throw new PerlCompilerException("Modification of a read-only value attempted");
        } catch (PerlCompilerException e) {
            // Preserve Perl runtime errors (notably readonly ^-field
            // operands) so eval sees the normal canonical diagnostic.
            throw e;
        } catch (Exception e) {
            throw new PerlCompilerException("formline failed: " + e.getMessage());
        }
    }

    /**
     * Extracts a clean filehandle name from a string representation.
     * Removes prefixes like "*main::" and GLOB references for cleaner error messages.
     */
    private static String extractFilehandleName(String argStr) {
        if (argStr == null) return "unknown";

        // Remove *main:: prefix if present
        if (argStr.startsWith("*main::")) {
            return argStr.substring(7);
        }

        // Handle GLOB(0x...) format - extract just the reference part
        if (argStr.startsWith("GLOB(") && argStr.endsWith(")")) {
            return argStr; // Keep the GLOB reference as is for now
        }

        return argStr;
    }

    // Socket I/O operators implementation

    /**
     * socket(SOCKET, DOMAIN, TYPE, PROTOCOL)
     * Creates a socket and associates it with SOCKET filehandle.
     * Like POSIX socket(), creates a generic socket that can be used for either
     * connect() (client) or bind()+listen() (server).
     */
    public static RuntimeScalar socket(int ctx, RuntimeBase... args) {
        if (args.length < 4) {
            getGlobalVariable("main::!").set("Not enough arguments for socket");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            int domain = args[1].scalar().getInt();
            int type = args[2].scalar().getInt();
            int protocol = args[3].scalar().getInt();

            // Map Perl socket constants to Java
            ProtocolFamily family;
            if (domain == Socket.AF_INET) {
                family = StandardProtocolFamily.INET;
            } else if (domain == Socket.AF_INET6) {
                family = StandardProtocolFamily.INET6;
            } else if (domain == Socket.AF_UNIX) {
                family = StandardProtocolFamily.UNIX;
            } else {
                getGlobalVariable("main::!").set("Unsupported socket domain: " + domain);
                return scalarFalse;
            }

            RuntimeIO socketIO;
            if (type == 1) { // SOCK_STREAM (TCP)
                // Create a SocketChannel with protocol family for proper IPv4/IPv6 handling.
                // This ensures getsockname() returns the right address family.
                SocketChannel channel = SocketChannel.open(family);
                SocketIO socketIOHandle = new SocketIO(channel, family);
                socketIO = new RuntimeIO(socketIOHandle);
            } else if (type == 2) { // SOCK_DGRAM (UDP)
                if (domain == Socket.AF_UNIX) {
                    socketIO = NativeSocketIOHandle.openUnixDatagram().registerInIOSystem();
                } else {
                    DatagramChannel channel = DatagramChannel.open(family);
                    SocketIO socketIOHandle = new SocketIO(channel, family);
                    socketIO = new RuntimeIO(socketIOHandle);
                }
            } else {
                getGlobalVariable("main::!").set("Unsupported socket type: " + type);
                return scalarFalse;
            }

            // Assign a small sequential fileno for select() support
            socketIO.assignFileno();

            // Set IO slot on the glob, following the same pattern as open()
            RuntimeGlob targetGlob = null;
            if ((socketHandle.type == RuntimeScalarType.GLOB || socketHandle.type == RuntimeScalarType.GLOBREFERENCE)
                    && socketHandle.value instanceof RuntimeGlob glob) {
                targetGlob = glob;
            }

            if (targetGlob != null) {
                targetGlob.setIO(socketIO);
                retainLiveIoGlobOwners(targetGlob, socketHandle);
            } else {
                // Create a new anonymous GLOB and assign it to the lvalue
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(socketIO);
                newGlob.value = anonGlob;
                RuntimeIO.registerGlobForFdRecycling(anonGlob, socketIO);
                RuntimeScalar assignedHandle = socketHandle.set(newGlob);
                RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
            }
            return scalarTrue;

        } catch (Exception e) {
            getGlobalVariable("main::!").set("Socket creation failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * Parses a Perl sockaddr_in packed binary address.
     * Format: 2-byte family + 2-byte port + 4-byte IP address + 8 bytes padding
     *
     * @param packedAddress The packed binary socket address
     * @return An array containing [host, port] or null if parsing fails
     */
    private static String[] parseSockaddrIn(String packedAddress) {
        try {
            byte[] bytes = packedAddress.getBytes(StandardCharsets.ISO_8859_1); // Get raw bytes

            if (bytes.length < 8) {
                return null;
            }

            int family = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
            int port = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);

            if (family == Socket.AF_INET) {
                String host = (bytes[4] & 0xFF) + "."
                        + (bytes[5] & 0xFF) + "."
                        + (bytes[6] & 0xFF) + "."
                        + (bytes[7] & 0xFF);
                return new String[]{host, String.valueOf(port)};
            }
            if (family == Socket.AF_INET6 && bytes.length >= 24) {
                byte[] address = Arrays.copyOfRange(bytes, 8, 24);
                String host = InetAddress.getByAddress(address).getHostAddress();
                return new String[]{host, String.valueOf(port)};
            }
            return null;

        } catch (Exception e) {
            return null;
        }
    }

    private static String parseSockaddrUn(String packedAddress) {
        byte[] bytes = packedAddress.getBytes(StandardCharsets.ISO_8859_1);
        if (bytes.length < 3) {
            return null;
        }
        int family = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
        if (family != Socket.AF_UNIX) {
            return null;
        }
        int end = 2;
        while (end < bytes.length && bytes[end] != 0) {
            end++;
        }
        return new String(bytes, 2, end - 2, StandardCharsets.ISO_8859_1);
    }

    /**
     * bind(SOCKET, NAME)
     * Binds a socket to an address.
     */
    public static RuntimeScalar bind(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for bind");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            RuntimeScalar address = args[1].scalar();

            if (socketHandle.type == RuntimeScalarType.UNDEF) {
                throw new PerlCompilerException("Bad symbol for filehandle");
            }

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for bind");
                return scalarUndef;
            }

            // Parse Perl-style packed socket address (sockaddr_in format)
            String addressStr = address.toString();
            String unixPath = parseSockaddrUn(addressStr);
            SocketIO unixSocket = socketIO.getSocketHandle();
            if (unixPath != null && socketIO.ioHandle instanceof NativeSocketIOHandle nativeSocket
                    && nativeSocket.socketType() == Socket.SOCK_DGRAM) {
                return nativeSocket.bindUnix(unixPath) ? scalarTrue : scalarFalse;
            }
            if (unixPath != null && unixSocket != null) {
                return unixSocket.bindUnix(unixPath);
            }
            String[] parts = parseSockaddrIn(addressStr);

            // Fallback to "host:port" string format if binary parsing fails
            if (parts == null) {
                parts = addressStr.split(":");
                if (parts.length != 2) {
                    getGlobalVariable("main::!").set("Invalid address format for bind (expected sockaddr_in or host:port)");
                    return scalarUndef;
                }
            }

            String host = parts[0];
            int port;
            try {
                port = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                getGlobalVariable("main::!").set("Invalid port number for bind");
                return scalarUndef;
            }

            // Delegate to RuntimeIO's bind method
            return socketIO.bind(host, port);

        } catch (PerlCompilerException e) {
            throw e;
        } catch (Exception e) {
            getGlobalVariable("main::!").set("Bind failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * connect(SOCKET, NAME)
     * Connects a socket to an address.
     */
    public static RuntimeScalar connect(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for connect");
            return scalarUndef;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            RuntimeScalar address = args[1].scalar();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for connect");
                return scalarUndef;
            }

            // Parse Perl-style packed socket address (sockaddr_in format)
            String addressStr = address.toString();
            String unixPath = parseSockaddrUn(addressStr);
            SocketIO unixSocket = socketIO.getSocketHandle();
            if (unixPath != null && socketIO.ioHandle instanceof NativeSocketIOHandle nativeSocket
                    && nativeSocket.socketType() == Socket.SOCK_DGRAM) {
                return nativeSocket.connectUnix(unixPath) ? scalarTrue : scalarFalse;
            }
            if (unixPath != null && unixSocket != null) {
                return unixSocket.connectUnix(unixPath);
            }
            String[] parts = parseSockaddrIn(addressStr);

            // Fallback to "host:port" string format if binary parsing fails
            if (parts == null) {
                parts = addressStr.split(":");
                if (parts.length != 2) {
                    getGlobalVariable("main::!").set("Invalid address format for connect (expected sockaddr_in or host:port)");
                    return scalarUndef;
                }
            }

            String host = parts[0];
            int port;
            try {
                port = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                getGlobalVariable("main::!").set("Invalid port number for connect");
                return scalarUndef;
            }

            // Delegate to RuntimeIO's connect method
            return socketIO.connect(host, port);

        } catch (Exception e) {
            getGlobalVariable("main::!").set("Connect failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * listen(SOCKET, QUEUESIZE)
     * Puts a socket into listening mode.
     */
    public static RuntimeScalar listen(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for listen");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            int queueSize = args[1].scalar().getInt();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for listen");
                return scalarFalse;
            }

            // Delegate to RuntimeIO's listen method
            return socketIO.listen(queueSize);

        } catch (Exception e) {
            getGlobalVariable("main::!").set("Listen failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * accept(NEWSOCKET, GENERICSOCKET)
     * Accepts a connection on a listening socket.
     * Returns the packed sockaddr of the remote peer on success, undef on failure.
     */
    public static RuntimeScalar accept(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for accept");
            return scalarFalse;
        }

        try {
            RuntimeScalar newSocketHandle = args[0].scalar();
            RuntimeScalar listenSocketHandle = args[1].scalar();

            // Perl vivifies NEWSOCKET before validating the listening
            // handle, even if accept() ultimately returns undef.
            ensureGlobDestination(newSocketHandle);
            if (listenSocketHandle.type == RuntimeScalarType.UNDEF) {
                int callerHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
                if ((callerHints & Strict.HINT_STRICT_REFS) != 0) {
                    throw new PerlCompilerException(
                            "Can't use an undefined value as a symbol reference");
                }
                getGlobalVariable("main::!").set(
                        "Invalid listening socket handle for accept");
                return scalarUndef;
            }

            RuntimeIO listenRuntimeIO = listenSocketHandle.getRuntimeIO();
            SocketIO listenSocketIO = listenRuntimeIO == null
                    ? null : listenRuntimeIO.getSocketHandle();
            if (listenSocketIO == null) {
                getGlobalVariable("main::!").set("Invalid listening socket handle for accept");
                return scalarUndef;
            }

            // Accept the connection - returns a new SocketIO for the client
            SocketIO clientSocketIO = listenSocketIO.acceptConnection();
            if (clientSocketIO == null) {
                getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                return scalarUndef;
            }

            // Wrap in RuntimeIO and associate with the NEWSOCKET glob
            RuntimeIO clientRuntimeIO = new RuntimeIO(clientSocketIO);
            // Assign a small sequential fileno for select() support
            clientRuntimeIO.assignFileno();

            RuntimeGlob targetGlob = null;
            if ((newSocketHandle.type == RuntimeScalarType.GLOB || newSocketHandle.type == RuntimeScalarType.GLOBREFERENCE)
                    && newSocketHandle.value instanceof RuntimeGlob glob) {
                targetGlob = glob;
            }

            if (targetGlob != null) {
                targetGlob.setIO(clientRuntimeIO);
                targetGlob.acceptedSocket = true;
                retainLiveIoGlobOwners(targetGlob, newSocketHandle);
            } else {
                // Create a new anonymous GLOB and assign it to the lvalue
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(clientRuntimeIO);
                anonGlob.acceptedSocket = true;
                newGlob.value = anonGlob;
                RuntimeIO.registerGlobForFdRecycling(anonGlob, clientRuntimeIO);
                RuntimeScalar assignedHandle = newSocketHandle.set(newGlob);
                RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
            }

            // Return the packed sockaddr of the remote peer
            return clientSocketIO.getpeername();

        } catch (PerlCompilerException e) {
            throw e;
        } catch (Exception e) {
            getGlobalVariable("main::!").set("Accept failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /** Ensure an lvalue socket destination has Perl's anonymous glob shape. */
    private static void ensureGlobDestination(RuntimeScalar target) {
        if (target instanceof RuntimeScalarReadOnly
                || target.type == RuntimeScalarType.READONLY_SCALAR) {
            return;
        }
        if ((target.type == RuntimeScalarType.GLOB || target.type == RuntimeScalarType.GLOBREFERENCE)
                && target.value instanceof RuntimeGlob) {
            return;
        }
        RuntimeScalar globRef = new RuntimeScalar();
        globRef.type = RuntimeScalarType.GLOBREFERENCE;
        globRef.value = new RuntimeGlob(null);
        target.set(globRef);
    }

    /**
     * pipe(READHANDLE, WRITEHANDLE)
     * Creates a pair of connected pipes.
     */
    public static RuntimeScalar pipe(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for pipe");
            return scalarFalse;
        }

        try {
            // The arguments should be lvalue RuntimeScalars that can be modified
            RuntimeScalar readHandle = (RuntimeScalar) args[0];
            RuntimeScalar writeHandle = (RuntimeScalar) args[1];

            // Reject references - pipe() doesn't accept \$scalar
            if (readHandle.type == RuntimeScalarType.REFERENCE) {
                throw new RuntimeException("Bad filehandle: " + readHandle);
            }
            if (writeHandle.type == RuntimeScalarType.REFERENCE) {
                throw new RuntimeException("Bad filehandle: " + writeHandle);
            }

            // Create connected pipes using Java's PipedInputStream/PipedOutputStream
            java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(InternalPipeHandle.PIPE_SIZE);
            java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream(pipeIn);

            // Create IOHandle implementations for the pipe ends.
            // Use createPair() so they share a writerClosed flag for EOF detection.
            InternalPipeHandle[] pair = InternalPipeHandle.createPair(pipeIn, pipeOut);
            InternalPipeHandle readerHandle = pair[0];
            InternalPipeHandle writerHandle = pair[1];

            // Create RuntimeIO objects for the handles
            RuntimeIO readerIO = new RuntimeIO();
            readerIO.replaceIOHandle(readerHandle);

            RuntimeIO writerIO = new RuntimeIO();
            writerIO.replaceIOHandle(writerHandle);

            // Handle autovivification for read handle (like open() does)
            RuntimeGlob readGlob = null;
            if ((readHandle.type == RuntimeScalarType.GLOB || readHandle.type == RuntimeScalarType.GLOBREFERENCE) 
                    && readHandle.value instanceof RuntimeGlob glob) {
                readGlob = glob;
            } else if (readHandle.isString()) {
                String name = NameNormalizer.normalizeVariableName(
                        readHandle.toString(), RuntimeCode.getCurrentPackage());
                readGlob = GlobalVariable.getGlobalIO(name);
            }
            if (readGlob != null) {
                readGlob.setIO(readerIO);
                retainLiveIoGlobOwners(readGlob, readHandle);
            } else {
                // Create a new anonymous GLOB and assign it to the lvalue
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(readerIO);
                newGlob.value = anonGlob;
                RuntimeIO.registerGlobForFdRecycling(anonGlob, readerIO);
                readHandle.set(newGlob);
            }

            // Handle autovivification for write handle (like open() does)
            RuntimeGlob writeGlob = null;
            if ((writeHandle.type == RuntimeScalarType.GLOB || writeHandle.type == RuntimeScalarType.GLOBREFERENCE) 
                    && writeHandle.value instanceof RuntimeGlob glob) {
                writeGlob = glob;
            } else if (writeHandle.isString()) {
                String name = NameNormalizer.normalizeVariableName(
                        writeHandle.toString(), RuntimeCode.getCurrentPackage());
                writeGlob = GlobalVariable.getGlobalIO(name);
            }
            if (writeGlob != null) {
                writeGlob.setIO(writerIO);
                retainLiveIoGlobOwners(writeGlob, writeHandle);
            } else {
                // Create a new anonymous GLOB and assign it to the lvalue
                RuntimeScalar newGlob = new RuntimeScalar();
                newGlob.type = RuntimeScalarType.GLOBREFERENCE;
                RuntimeGlob anonGlob2 = new RuntimeGlob(null).setIO(writerIO);
                newGlob.value = anonGlob2;
                RuntimeIO.registerGlobForFdRecycling(anonGlob2, writerIO);
                writeHandle.set(newGlob);
            }

            return scalarTrue;

        } catch (Exception e) {
            getGlobalVariable("main::!").set("Pipe creation failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * truncate(FILEHANDLE, LENGTH) or truncate(EXPR, LENGTH)
     * Updated to use the new API signature pattern.
     */
    public static RuntimeScalar truncate(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for truncate");
            return scalarFalse;
        }

        RuntimeScalar firstScalar = RuntimeScalar.dereferenceAndFetchOnce(args[0].scalar());
        RuntimeScalar lengthScalar = RuntimeScalar.fetchTiedOnce(args[1].scalar());
        RuntimeScalar.checkTaint(firstScalar, "truncate");
        RuntimeScalar.checkTaint(lengthScalar, "truncate");

        try {
            RuntimeBase firstArg = firstScalar;
            long length = lengthScalar.getLong();

            // Check if first argument is a filehandle or a filename
            if (firstArg.scalar().getRuntimeIO() != null) {
                // First argument is a filehandle
                RuntimeIO fh = firstArg.scalar().getRuntimeIO();
                if (getBaseHandle(fh.ioHandle) instanceof ScalarBackedIO) {
                    getGlobalVariable("main::!").set(9); // EBADF
                    return scalarUndef;
                }
                RuntimeScalar result = fh.truncate(length);
                return result.getBoolean() ? result : scalarUndef;
            } else {
                // First argument is a filename
                String filename = firstArg.scalar().toString();
                try {
                    Path path = Path.of(filename);
                    FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE);
                    channel.truncate(length);
                    channel.close();
                    return scalarTrue;
                } catch (IOException e) {
                    RuntimeIO.handleIOException(e, "truncate failed");
                    return scalarUndef;
                }
            }

        } catch (Exception e) {
            RuntimeIO.handleIOException(e, "truncate failed");
            return scalarUndef;
        }
    }

    /**
     * flock(FILEHANDLE, OPERATION)
     * Applies or removes an advisory lock on a file.
     *
     * OPERATION is a bitmask:
     *   LOCK_SH (1) - Shared lock (for reading)
     *   LOCK_EX (2) - Exclusive lock (for writing)
     *   LOCK_UN (8) - Unlock
     *   LOCK_NB (4) - Non-blocking (can be OR'd with SH or EX)
     *
     * Returns true on success, false on failure.
     */
    public static RuntimeScalar flock(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for flock");
            return scalarFalse;
        }

        try {
            RuntimeScalar fileHandle = args[0].scalar();
            int operation = args[1].scalar().getInt();

            RuntimeIO fh = fileHandle.getRuntimeIO();
            if (fh == null) {
                getGlobalVariable("main::!").set(9); // EBADF - Bad file descriptor
                return scalarFalse;
            }

            if (fh.ioHandle == null) {
                getGlobalVariable("main::!").set(9); // EBADF
                return scalarFalse;
            }

            return fh.ioHandle.flock(operation);

        } catch (Exception e) {
            getGlobalVariable("main::!").set("flock failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * fcntl(FILEHANDLE, FUNCTION, SCALAR)
     * Implements file control operations.
     * 
     * Common FUNCTION values (from Fcntl):
     *   F_GETFD (1) - Get file descriptor flags
     *   F_SETFD (2) - Set file descriptor flags  
     *   F_GETFL (3) - Get file status flags
     *   F_SETFL (4) - Set file status flags
     *   
     * Uses jnr-posix for native fcntl when a real file descriptor is available.
     */
    public static RuntimeScalar fcntl(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            getGlobalVariable("main::!").set("Not enough arguments for fcntl");
            return scalarFalse;
        }

        RuntimeScalar.checkTaint(args[1].scalar(), "fcntl");
        RuntimeScalar.checkTaint(args[2].scalar(), "fcntl");

        try {
            RuntimeScalar fileHandle = args[0].scalar();
            int function = args[1].scalar().getInt();
            int arg = args[2].scalar().getInt();

            RuntimeIO fh = fileHandle.getRuntimeIO();
            if (fh == null || fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) {
                getGlobalVariable("main::!").set(9); // EBADF - Bad file descriptor
                return scalarUndef;
            }

            IOHandle managedHandle = selectableHandle(fh.ioHandle);
            if (managedHandle instanceof SocketIO socketIO) {
                if (function == 3) { // F_GETFL
                    int flags = socketIO.isBlocking() ? 0 : O_NONBLOCK;
                    return flags == 0 ? new RuntimeScalar("0 but true") : new RuntimeScalar(flags);
                }
                if (function == 4) { // F_SETFL
                    socketIO.setBlocking((arg & O_NONBLOCK) == 0);
                    return new RuntimeScalar("0 but true");
                }
            }

            // Get the file descriptor number
            RuntimeScalar filenoResult = fh.ioHandle.fileno();
            int fd = filenoResult.getDefinedBoolean() ? filenoResult.getInt() : -1;

            // If we have a valid native fd, use FFM POSIX
            if (fd >= 0 && !NativeUtils.IS_WINDOWS) {
                try {
                    int result = FFMPosix.get().fcntl(fd, function, arg);
                    if (result == -1) {
                        getGlobalVariable("main::!").set(FFMPosix.get().errno());
                        return scalarUndef;
                    }
                    if (result == 0) {
                        return new RuntimeScalar("0 but true");
                    }
                    return new RuntimeScalar(result);
                } catch (Exception e) {
                    // Fall through to stub implementation
                }
            }

            // Stub implementation for when native fcntl isn't available
            // Values from Fcntl.pm: F_GETFD=1, F_SETFD=2, F_GETFL=3, F_SETFL=4
            switch (function) {
                case 1: // F_GETFD - Get file descriptor flags
                    // Return 1 (FD_CLOEXEC would be set) to satisfy code that checks `unless $flags`
                    return new RuntimeScalar(1);
                    
                case 2: // F_SETFD - Set file descriptor flags (e.g., FD_CLOEXEC)
                    // Accept but ignore - stub can't set FD_CLOEXEC
                    return new RuntimeScalar("0 but true");
                    
                case 3: // F_GETFL - Get file status flags
                    // Return 0 (O_RDONLY) as "0 but true"
                    return new RuntimeScalar("0 but true");
                    
                case 4: // F_SETFL - Set file status flags
                    // Accept but ignore
                    return new RuntimeScalar("0 but true");
                    
                default:
                    // Unsupported function
                    getGlobalVariable("main::!").set("Unsupported fcntl function: " + function);
                    return scalarUndef;
            }

        } catch (Exception e) {
            getGlobalVariable("main::!").set("fcntl failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * ioctl(FILEHANDLE, FUNCTION, SCALAR)
     * Implements device control operations via FFM native ioctl.
     *
     * Perl semantics: returns "0 but true" when ioctl returns 0,
     * the actual integer for non-zero success, undef on error (with $! set).
     */
    public static RuntimeScalar ioctl(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            getGlobalVariable("main::!").set("Not enough arguments for ioctl");
            return scalarFalse;
        }

        RuntimeScalar.checkTaint(args[1].scalar(), "ioctl");
        RuntimeScalar.checkTaint(args[2].scalar(), "ioctl");

        try {
            RuntimeScalar fileHandle = args[0].scalar();
            long request = args[1].scalar().getLong();
            RuntimeScalar scalarArg = args[2].scalar();

            RuntimeIO fh = fileHandle.getRuntimeIO();
            if (fh == null || fh.ioHandle == null) {
                getGlobalVariable("main::!").set(9); // EBADF
                return scalarUndef;
            }

            // Get the native file descriptor
            RuntimeScalar filenoResult = fh.ioHandle.fileno();
            int fd = filenoResult.getDefinedBoolean() ? filenoResult.getInt() : -1;

            if (fd < 0 || NativeUtils.IS_WINDOWS) {
                getGlobalVariable("main::!").set("ioctl not supported on this handle");
                return scalarUndef;
            }

            // Determine if this is a pointer-type or int-type ioctl.
            // Perl ioctl passes either a packed binary string (pointer-type)
            // or an integer scalar (int-type, e.g., TIOCSCTTY with arg 0).
            // We detect by checking if the scalar looks like a binary buffer
            // (length > 4 is a good heuristic — struct winsize is 8 bytes).
            String scalarStr = scalarArg.toString();
            byte[] buf = scalarStr.getBytes(StandardCharsets.ISO_8859_1);
            int result;

            if (buf.length >= 8) {
                // Pointer argument — pass the scalar's bytes as a buffer
                result = FFMPosix.get().ioctlWithPointer(fd, request, buf);
                if (result >= 0) {
                    // Write modified buffer back to the scalar (for read-type ioctls like TIOCGWINSZ)
                    scalarArg.set(new String(buf, StandardCharsets.ISO_8859_1));
                }
            } else {
                // Integer argument (e.g., TIOCSCTTY with arg 0, or TIOCNOTTY)
                int intArg = scalarArg.getInt();
                result = FFMPosix.get().ioctlWithInt(fd, request, intArg);
            }

            if (result < 0) {
                getGlobalVariable("main::!").set(FFMPosix.get().errno());
                return scalarUndef;
            }

            // Perl convention: ioctl returns "0 but true" for 0, or the integer value
            if (result == 0) {
                return new RuntimeScalar("0 but true");
            }
            return new RuntimeScalar(result);

        } catch (UnsupportedOperationException e) {
            getGlobalVariable("main::!").set("ioctl not implemented on this platform");
            return scalarUndef;
        } catch (Exception e) {
            getGlobalVariable("main::!").set("ioctl failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * getsockname(SOCKET)
     * Returns the packed sockaddr structure for the local end of the socket.
     */
    public static RuntimeScalar getsockname(int ctx, RuntimeBase... args) {
        if (args.length < 1) {
            getGlobalVariable("main::!").set("Not enough arguments for getsockname");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            RuntimeIO socketIO = socketHandle.getRuntimeIO();

            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for getsockname");
                return scalarFalse;
            }

            // Get the local socket address and pack it into sockaddr_in format
            return socketIO.getsockname();

        } catch (Exception e) {
            getGlobalVariable("main::!").set("getsockname failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * getpeername(SOCKET)
     * Returns the packed sockaddr structure for the remote end of the socket.
     */
    public static RuntimeScalar getpeername(int ctx, RuntimeBase... args) {
        if (args.length < 1) {
            getGlobalVariable("main::!").set("Not enough arguments for getpeername");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            RuntimeIO socketIO = socketHandle.getRuntimeIO();

            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for getpeername");
                return scalarFalse;
            }

            // Get the remote socket address and pack it into sockaddr_in format
            return socketIO.getpeername();

        } catch (Exception e) {
            getGlobalVariable("main::!").set("getpeername failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * send(SOCKET, MSG, FLAGS [, TO])
     * Sends a message on a socket
     */
    public static RuntimeScalar send(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            getGlobalVariable("main::!").set("Not enough arguments for send");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            String message = args[1].toString();
            int flags = args[2].scalar().getInt();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for send");
                return scalarFalse;
            }

            if (socketIO.ioHandle instanceof NativeSocketIOHandle nativeSocket
                    && nativeSocket.socketType() == Socket.SOCK_DGRAM) {
                String path = args.length >= 4 ? parseSockaddrUn(args[3].toString()) : null;
                int sent = nativeSocket.sendUnix(message.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
                        path, flags);
                return sent < 0 ? scalarUndef : new RuntimeScalar(sent);
            }

            // Check if this is a UDP socket with a TO address (4th arg)
            SocketIO sio = socketIO.getSocketHandle();
            if (sio != null && sio.isDatagramSocket()) {
                byte[] data = message.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
                if (args.length >= 4) {
                    String packedAddr = args[3].toString();
                    String[] targetParts = parseSockaddrIn(packedAddr);
                    if (targetParts != null) {
                        InetAddress targetAddress = InetAddress.getByName(targetParts[0]);
                        // Legacy socket code such as Net-ext reuses a
                        // wildcard getsockname() value as a local datagram
                        // destination. Route that local-only convention
                        // explicitly; Java channels otherwise drop it.
                        if (targetAddress.isAnyLocalAddress()) {
                            targetAddress = targetAddress instanceof java.net.Inet6Address
                                    ? InetAddress.getByName("::1")
                                    : InetAddress.getByName("127.0.0.1");
                        }
                        InetSocketAddress target = new InetSocketAddress(
                                targetAddress, Integer.parseInt(targetParts[1]));
                        int sent = sio.sendTo(data, target);
                        return new RuntimeScalar(sent);
                    }
                }
                int sent = sio.sendDatagram(data);
                return new RuntimeScalar(sent);
            }

            // TCP: ignore flags and TO address - send via stream
            RuntimeScalar result = socketIO.write(message);

            if (result != null && !result.equals(scalarFalse)) {
                return new RuntimeScalar(message.length()); // Return number of bytes sent
            } else {
                if (getGlobalVariable("main::!").toString().isEmpty()) {
                    getGlobalVariable("main::!").set("Send failed");
                }
                return scalarUndef;
            }

        } catch (Exception e) {
            getGlobalVariable("main::!").set("send failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * recv(SOCKET, SCALAR, LENGTH [, FLAGS])
     * Receives a message from a socket
     */
    public static RuntimeScalar recv(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            getGlobalVariable("main::!").set("Not enough arguments for recv");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            RuntimeScalar buffer = args[1].scalar().scalarDeref();
            int length = args[2].scalar().getInt();
            int flags = args.length > 3 ? args[3].scalar().getInt() : 0;

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for recv");
                return scalarFalse;
            }

            if (socketIO.ioHandle instanceof NativeSocketIOHandle nativeSocket
                    && nativeSocket.socketType() == Socket.SOCK_DGRAM) {
                org.perlonjava.runtime.nativ.ffm.FFMUnixDatagram.Datagram datagram =
                        nativeSocket.receiveUnix(length, flags & Socket.MSG_PEEK);
                if (datagram == null) {
                    buffer.set("");
                    return scalarUndef;
                }
                buffer.set(new String(datagram.payload(), java.nio.charset.StandardCharsets.ISO_8859_1));
                byte[] path = datagram.senderPath().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
                byte[] packed = new byte[path.length + 3];
                packed[1] = 1;
                System.arraycopy(path, 0, packed, 2, path.length);
                return new RuntimeScalar(new String(packed, java.nio.charset.StandardCharsets.ISO_8859_1));
            }

            // Check if this is a UDP socket
            SocketIO sio = socketIO.getSocketHandle();
            if (sio != null && sio.isDatagramSocket()) {
                byte[] data = sio.recvFrom(length, (flags & Socket.MSG_PEEK) != 0);
                if (data != null) {
                    buffer.set(new String(data, java.nio.charset.StandardCharsets.ISO_8859_1));
                    // Return the sender's packed sockaddr (Perl recv() returns this)
                    return sio.getLastReceivedFrom();
                } else {
                    buffer.set("");
                    return scalarUndef;
                }
            }

            // TCP: Read data from socket stream
            RuntimeScalar data = socketIO.ioHandle.read(length);
            if (data != null && !data.equals(scalarUndef)) {
                buffer.set(data.toString());
                // For TCP, return the empty string (Perl returns "" for connected sockets)
                return new RuntimeScalar("");
            } else {
                buffer.set("");
                return scalarUndef;
            }

        } catch (Exception e) {
            getGlobalVariable("main::!").set("recv failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * shutdown(SOCKET, HOW)
     * Shuts down a socket connection
     * HOW: 0 = further receives disallowed, 1 = further sends disallowed, 2 = both
     */
    public static RuntimeScalar shutdown(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            getGlobalVariable("main::!").set("Not enough arguments for shutdown");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            int how = args[1].scalar().getInt();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for shutdown");
                return scalarFalse;
            }

            return socketIO.ioHandle.shutdown(how);

        } catch (Exception e) {
            getGlobalVariable("main::!").set("shutdown failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * setsockopt(SOCKET, LEVEL, OPTNAME, OPTVAL)
     * Sets socket options
     */
    public static RuntimeScalar setsockopt(int ctx, RuntimeBase... args) {
        if (args.length < 4) {
            getGlobalVariable("main::!").set("Not enough arguments for setsockopt");
            return scalarFalse;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            int level = args[1].scalar().getInt();
            int optname = args[2].scalar().getInt();
            RuntimeScalar optvalScalar = args[3].scalar();
            String optval = optvalScalar.toString();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for setsockopt");
                return scalarFalse;
            }

            // Handle socket option setting
            SocketIO socketIOHandle = socketIO.getSocketHandle();
            if (socketIOHandle != null) {
                if (level == Socket.SOL_SOCKET && optname == Socket.SO_LINGER) {
                    byte[] bytes = optval.getBytes(StandardCharsets.ISO_8859_1);
                    if (bytes.length < 2 * Integer.BYTES) {
                        getGlobalVariable("main::!").set("Invalid SO_LINGER option length");
                        return scalarFalse;
                    }
                    ByteBuffer linger = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
                    int enabled = linger.getInt();
                    int seconds = linger.getInt();
                    int value = enabled == 0 ? -1 : Math.max(0, seconds);
                    return socketIOHandle.setSocketOption(level, optname, value) ? scalarTrue : scalarFalse;
                }

                // Extract the integer value from the optval - handle both integer and string representations
                int optionValue = 0;

                // Use Perl's looksLikeNumber logic to determine how to handle the value
                if (ScalarUtils.looksLikeNumber(optvalScalar)) {
                    // This is a number - get it directly as an integer
                    optionValue = optvalScalar.getInt();
                } else if (optval.length() == 4) {
                    // This might be a packed binary value - check if it contains non-printable characters
                    boolean isPacked = false;
                    for (int i = 0; i < optval.length(); i++) {
                        char c = optval.charAt(i);
                        if (c < 32 || c > 126) { // Non-printable ASCII characters suggest binary data
                            isPacked = true;
                            break;
                        }
                    }

                    if (isPacked) {
                        // Unpack as little-endian integer (packed format)
                        byte[] bytes = optval.getBytes(StandardCharsets.ISO_8859_1);
                        optionValue = (bytes[0] & 0xFF) |
                                ((bytes[1] & 0xFF) << 8) |
                                ((bytes[2] & 0xFF) << 16) |
                                ((bytes[3] & 0xFF) << 24);
                    } else {
                        // Try to parse as string number
                        try {
                            optionValue = Integer.parseInt(optval.trim());
                        } catch (NumberFormatException e) {
                            // If it's not a parseable number, treat non-empty string as 1, empty as 0
                            optionValue = optval.length() > 0 ? 1 : 0;
                        }
                    }
                } else {
                    // Try to parse as string number
                    try {
                        optionValue = Integer.parseInt(optval.trim());
                    } catch (NumberFormatException e) {
                        // If it's not a parseable number, treat non-empty string as 1, empty as 0
                        optionValue = optval.length() > 0 ? 1 : 0;
                    }
                }

                // Use Java's native socket option support via SocketIO
                boolean success = socketIOHandle.setSocketOption(level, optname, optionValue);

                return success ? scalarTrue : scalarFalse;
            } else {
                getGlobalVariable("main::!").set("Not a socket handle for setsockopt");
                return scalarFalse;
            }

        } catch (Exception e) {
            getGlobalVariable("main::!").set("setsockopt failed: " + e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * getsockopt(SOCKET, LEVEL, OPTNAME)
     * Gets socket options
     */
    public static RuntimeScalar getsockopt(int ctx, RuntimeBase... args) {
        if (args.length < 3) {
            getGlobalVariable("main::!").set("Not enough arguments for getsockopt");
            return scalarUndef;
        }

        try {
            RuntimeScalar socketHandle = args[0].scalar();
            int level = args[1].scalar().getInt();
            int optname = args[2].scalar().getInt();

            RuntimeIO socketIO = socketHandle.getRuntimeIO();
            if (socketIO == null) {
                getGlobalVariable("main::!").set("Invalid socket handle for getsockopt");
                return scalarUndef;
            }

            // Handle socket option retrieval
            SocketIO socketIOHandle = socketIO.getSocketHandle();
            if (socketIO.ioHandle instanceof NativeSocketIOHandle nativeSocket
                    && level == Socket.SOL_SOCKET && optname == Socket.SO_TYPE) {
                return new RuntimeScalar(packInt(nativeSocket.socketType()));
            }
            if (socketIOHandle != null) {

                // Use Java's native socket option support via SocketIO
                int optionValue = socketIOHandle.getSocketOption(level, optname);

                if (level == Socket.SOL_SOCKET && optname == Socket.SO_LINGER) {
                    int enabled = optionValue >= 0 ? 1 : 0;
                    int seconds = Math.max(0, optionValue);
                    ByteBuffer linger = ByteBuffer.allocate(2 * Integer.BYTES).order(ByteOrder.nativeOrder());
                    linger.putInt(enabled).putInt(seconds);
                    return new RuntimeScalar(linger.array());
                }

                // For SO_ERROR, check actual socket connection status
                if (level == Socket.SOL_SOCKET && optname == Socket.SO_ERROR) {
                    optionValue = socketIOHandle.getSocketError();
                }

                // Pack the option value as a 4-byte integer and return it
                return new RuntimeScalar(packInt(optionValue));
            } else {
                getGlobalVariable("main::!").set("Not a socket handle for getsockopt");
                return scalarUndef;
            }

        } catch (Exception e) {
            getGlobalVariable("main::!").set("getsockopt failed: " + e.getMessage());
            return scalarUndef;
        }
    }

    /**
     * Helper method to pack an integer as a binary string (simplified version)
     */
    private static byte[] packInt(int value) {
        return new byte[]{
                (byte) (value & 0xFF),
                (byte) ((value >> 8) & 0xFF),
                (byte) ((value >> 16) & 0xFF),
                (byte) ((value >> 24) & 0xFF)
        };
    }

    /**
     * Find a RuntimeIO handle by its file descriptor number.
     * Checks multiple registries: IOOperator's local fileDescriptorMap, the RuntimeIO
     * fileno registry (which includes dup'd handles and sockets), and standard fds.
     */
    private static RuntimeIO findFileHandleByDescriptor(int fd) {
        // Prefer live registry entries. Descriptor numbers are recycled, so a
        // later open may own a number that still has an older bookkeeping entry
        // in fileDescriptorMap.
        RuntimeIO fromRegistry = RuntimeIO.getByFileno(fd);
        if (fromRegistry != null && fromRegistry.ioHandle != null
                && !(fromRegistry.ioHandle instanceof ClosedIOHandle)) {
            return fromRegistry;
        }

        RuntimeIO handle = fileDescriptorMap().get(fd);
        if (handle != null && handle.ioHandle != null
                && !(handle.ioHandle instanceof ClosedIOHandle)) {
            return handle;
        }

        // Handle standard file descriptors if no current registry owner exists.
        switch (fd) {
            case 0: // STDIN
                return RuntimeIO.getStdin();
            case 1: // STDOUT
                return RuntimeIO.getStdout();
            case 2: // STDERR
                return RuntimeIO.getStderr();
            default:
                return null; // Unknown file descriptor
        }
    }

    /**
     * Create a duplicate of a RuntimeIO handle.
     * This creates a new RuntimeIO that shares the same underlying IOHandle.
     */
    /**
     * Opens a filehandle by duplicating an existing one (for 2-argument open with dup mode).
     * This handles cases like: open(my $fh, ">&1")
     *
     * @param fileName The file descriptor number or handle name
     * @param mode     The duplication mode (>&, <&, etc.)
     * @return RuntimeIO handle that duplicates the original, or null on error
     */
    public static RuntimeIO openFileHandleDup(String fileName, String mode) {
        boolean isParsimonious = mode.endsWith("="); // &= modes reuse file descriptor

        RuntimeIO sourceHandle = null;

        // Check if it's a numeric file descriptor
        if (fileName.matches("^\\d+$")) {
            int fd = Integer.parseInt(fileName);
            sourceHandle = resolveDupSource(findFileHandleByDescriptor(fd));
            if (sourceHandle == null || sourceHandle.ioHandle == null) {
                RuntimeIO.handleIOError(9); // EBADF
                return null;
            }
        } else {
            // Handle named filehandles — always use glob table to get the CURRENT handle,
            // not a cached standard-handle reference which may be stale
            // after redirections like open(STDOUT, ">file") + open(STDOUT, ">&SAVED").
            String normalizedName;
            if (fileName.equalsIgnoreCase("STDIN") || fileName.equalsIgnoreCase("STDOUT") || fileName.equalsIgnoreCase("STDERR")) {
                normalizedName = "main::" + fileName.toUpperCase();
            } else if (!fileName.contains("::")) {
                // Try current package first, then fall back to main::
                String currentPkg = RuntimeCode.getCurrentPackage();
                if (currentPkg.endsWith("::")) {
                    currentPkg = currentPkg.substring(0, currentPkg.length() - 2);
                }
                if (currentPkg != null && !currentPkg.isEmpty() && !currentPkg.equals("main")) {
                    String currentPkgName = currentPkg + "::" + fileName;
                    RuntimeGlob currentGlob = GlobalVariable.getGlobalIO(currentPkgName);
                    if (currentGlob != null) {
                        sourceHandle = resolveDupSource(currentGlob.getRuntimeIO());
                        if (sourceHandle != null && sourceHandle.ioHandle != null) {
                            normalizedName = null; // Already found
                        } else {
                            normalizedName = "main::" + fileName;
                        }
                    } else {
                        normalizedName = "main::" + fileName;
                    }
                } else {
                    normalizedName = "main::" + fileName;
                }
            } else {
                normalizedName = fileName;
            }

            if (sourceHandle == null) {
                RuntimeGlob glob = GlobalVariable.getGlobalIO(normalizedName);
                if (glob != null) {
                    sourceHandle = resolveDupSource(glob.getRuntimeIO());
                }
                if (sourceHandle == null || sourceHandle.ioHandle == null) {
                    // Last resort: try static fields for standard handles.
                    // The name may already be package-qualified, because the
                    // parser qualifies the handle in the two-argument form.
                    String bareName = fileName.toUpperCase();
                    if (bareName.startsWith("MAIN::")) {
                        bareName = bareName.substring(6);
                    }
                    switch (bareName) {
                        case "STDIN": sourceHandle = RuntimeIO.getStdin(); break;
                        case "STDOUT": sourceHandle = RuntimeIO.getStdout(); break;
                        case "STDERR": sourceHandle = RuntimeIO.getStderr(); break;
                        default:
                            RuntimeIO.handleIOError(9); // EBADF
                            return null;
                    }
                    if (sourceHandle == null || sourceHandle.ioHandle == null) {
                        RuntimeIO.handleIOError(9); // EBADF
                        return null;
                    }
                }
            }
        }

        if (isParsimonious) {
            return createBorrowedHandle(sourceHandle);
        } else {
            return duplicateFileHandle(sourceHandle);
        }
    }

    /**
     * Resolves the handle that a dup mode ({@code >&}, {@code <&=}, ...) must act on.
     *
     * <p>Perl duplicates the PerlIO stored in the glob's IO slot and ignores tie
     * magic: {@code tie *STDOUT, 'Catch'; open($fh, '>&STDOUT')} dups the real
     * fd 1, the new handle is not tied, and no tie method (not even FILENO) is
     * called. {@code TieHandle} keeps the pre-tie {@code RuntimeIO}, so follow
     * that chain — ties can nest — to reach the handle Perl would dup. When a
     * tied glob never had a real handle the TieHandle is returned unchanged so
     * the caller reports EBADF as before.
     */
    private static RuntimeIO resolveDupSource(RuntimeIO handle) {
        RuntimeIO resolved = handle;
        while (resolved instanceof TieHandle tied) {
            RuntimeIO previous = tied.getPreviousValue();
            if (previous == null || previous == resolved) {
                break;
            }
            resolved = previous;
        }
        return resolved;
    }

    /**
     * Creates a borrowed (parsimonious dup) handle that shares the source's IOHandle and fileno.
     * The borrowed handle delegates all I/O to the source but does NOT close the underlying
     * resource when closed — only flushes. Both handles report the same fileno.
     */
    private static RuntimeIO createBorrowedHandle(RuntimeIO source) {
        if (source == null || source.ioHandle == null || source.ioHandle instanceof ClosedIOHandle) {
            // Same as duplicateFileHandle — reject closed handles for &= mode too.
            RuntimeIO.handleIOError("Bad file descriptor");
            return null;
        }
        RuntimeIO borrowed = new RuntimeIO();
        if (source.ioHandle instanceof BorrowedIOHandle existingBorrow) {
            borrowed.replaceIOHandle(BorrowedIOHandle.addBorrow(existingBorrow));
        } else {
            // The lexical source handle may leave scope immediately after this
            // open(). Replace it with the source half of a shared lifecycle so
            // GC cleanup cannot close the delegate while this alias is live.
            BorrowedIOHandle[] pair = BorrowedIOHandle.createPair(source.ioHandle);
            source.replaceIOHandle(pair[0]);
            borrowed.replaceIOHandle(pair[1]);
        }
        borrowed.currentLineNumber = source.currentLineNumber;
        // Share the source's fileno (parsimonious dup = same fd)
        int sourceFd = source.getAssignedFileno();
        if (sourceFd < 0) {
            RuntimeScalar nativeFd = source.ioHandle.fileno();
            sourceFd = nativeFd.getDefinedBoolean() ? nativeFd.getInt() : source.assignFileno();
        }
        borrowed.registerExternalFd(sourceFd);
        return borrowed;
    }

    private static RuntimeIO duplicateFileHandle(RuntimeIO original) {
        if (original == null || original.ioHandle == null || original.ioHandle instanceof ClosedIOHandle) {
            // Reject closed handles — in Perl 5, dup of a closed fd fails with EBADF.
            // Without this check, ClosedIOHandle gets wrapped in DupIOHandle and
            // open($fh, '>&STDERR') succeeds when STDERR is closed (bug: returns true
            // instead of false, preventing the "or die(...)" pattern).
            RuntimeIO.handleIOError("Bad file descriptor");
            return null;
        }

        RuntimeIO duplicate = new RuntimeIO();
        duplicate.currentLineNumber = original.currentLineNumber;

        if (original.ioHandle instanceof DupIOHandle existingDup) {
            // Already reference-counted — add another dup sharing the same delegate
            duplicate.replaceIOHandle(DupIOHandle.addDup(existingDup));
        } else {
            // First duplication — wrap both original and duplicate in DupIOHandles
            // so they share a refcount and get distinct filenos.

            // If the original is a LayeredIOHandle (e.g. STDOUT after
            // `binmode :encoding(utf8)`), we must preserve the layers on both
            // sides of the dup. Otherwise PerlIO::get_layers loses the layers
            // on the original and Test2::Util::clone_io drops them on the
            // duplicate, leading to spurious "Wide character in print"
            // warnings. We do this by dup'ing the LayeredIOHandle's inner
            // delegate and re-wrapping each side in its own LayeredIOHandle
            // that shares the same active layers.
            LayeredIOHandle layeredWrapper = null;
            IOHandle dupTarget = original.ioHandle;
            if (original.ioHandle instanceof LayeredIOHandle lh) {
                layeredWrapper = lh;
                dupTarget = lh.getDelegate();
            }

            int origFd = original.getAssignedFileno();
            if (origFd < 0) {
                // Not in the registry — ask the IOHandle directly
                RuntimeScalar fdScalar = original.ioHandle.fileno();
                origFd = fdScalar.getDefinedBoolean() ? fdScalar.getInt() : -1;
            }
            if (origFd < 0) {
                // Still no fd — assign a new one
                origFd = original.assignFileno();
            }
            DupIOHandle[] pair = DupIOHandle.createPair(dupTarget, origFd);

            if (layeredWrapper != null) {
                original.replaceIOHandle(cloneLayeredHandle(layeredWrapper, pair[0]));
                duplicate.replaceIOHandle(cloneLayeredHandle(layeredWrapper, pair[1]));
            } else {
                original.replaceIOHandle(pair[0]);  // Replace with refcounted wrapper
                duplicate.replaceIOHandle(pair[1]); // New handle with unique fd
            }
        }

        // Register the duplicate's fd in RuntimeIO's fileno registry
        int dupFd = duplicate.ioHandle.fileno().getInt();
        if (dupFd >= 0) {
            duplicate.registerExternalFd(dupFd);
        }

        if (System.getenv("JPERL_IO_DEBUG") != null) {
            String origFileno;
            try {
                origFileno = original.ioHandle.fileno().toString();
            } catch (Throwable t) {
                origFileno = "<err>";
            }
            String dupFileno;
            try {
                dupFileno = duplicate.ioHandle.fileno().toString();
            } catch (Throwable t) {
                dupFileno = "<err>";
            }
            System.err.println("[JPERL_IO_DEBUG] duplicateFileHandle: origIoHandle=" + original.ioHandle.getClass().getName() +
                    " origFileno=" + origFileno +
                    " dupFileno=" + dupFileno +
                    " origIoHandleId=" + System.identityHashCode(original.ioHandle) +
                    " dupIoHandleId=" + System.identityHashCode(duplicate.ioHandle));
            System.err.flush();
        }

        return duplicate;
    }

    private static LayeredIOHandle cloneLayeredHandle(LayeredIOHandle source, IOHandle delegate) {
        LayeredIOHandle clone = new LayeredIOHandle(delegate);
        if (source.activeLayers.isEmpty()) {
            return clone;
        }

        StringBuilder mode = new StringBuilder();
        for (IOLayer layer : source.activeLayers) {
            mode.append(':').append(layer.getLayerName());
        }
        clone.binmode(mode.toString());
        return clone;
    }

    /**
     * Register a RuntimeIO handle with a file descriptor number for duplication support.
     */
    public static void registerFileDescriptor(int fd, RuntimeIO handle) {
        if (handle != null) {
            fileDescriptorMap().put(fd, handle);
        }
    }

    /**
     * Unregister a file descriptor when the handle is closed.
     */
    public static void unregisterFileDescriptor(int fd) {
        fileDescriptorMap().remove(fd);
    }

    /**
     * Duplicate a descriptor managed by PerlOnJava's virtual descriptor table.
     *
     * <p>This is the descriptor-level counterpart of Perl's
     * {@code open($fh, "<&$fd")}.  POSIX::dup() uses it for Java-backed files,
     * pipes, and sockets whose descriptor numbers are intentionally synthetic
     * rather than raw operating-system descriptors.</p>
     *
     * @param fd source descriptor
     * @return the new descriptor, or {@code -1} when the source is not managed
     */
    public static int duplicateFileDescriptor(int fd) {
        RuntimeIO source = findFileHandleByDescriptor(fd);
        if (source == null || source.ioHandle == null || source.ioHandle instanceof ClosedIOHandle) {
            return -1;
        }

        RuntimeIO duplicate = duplicateFileHandle(source);
        if (duplicate == null) {
            return -1;
        }

        int duplicateFd = duplicate.fileno().getInt();
        registerFileDescriptor(duplicateFd, duplicate);
        return duplicateFd;
    }

    /**
     * Create a pair of connected sockets (socketpair operator)
     * This creates two connected sockets that can communicate with each other
     */
    public static RuntimeScalar socketpair(int ctx, RuntimeBase... args) {
        if (args.length < 5) {
            throw new PerlCompilerException("Not enough arguments for socketpair");
        }

        try {
            // The first two arguments are the socket handle scalars
            RuntimeScalar sock1Handle = args[0].scalar();
            RuntimeScalar sock2Handle = args[1].scalar();
            int domain = args[2].scalar().getInt();
            int type = args[3].scalar().getInt();
            int protocol = args[4].scalar().getInt();

            // Windows has no POSIX socketpair(2).  Like blead Perl's
            // my_socketpair(), use the loopback transport below to emulate
            // AF_UNIX there; native descriptors remain required on POSIX for
            // true socketpair semantics.
            if (domain == Socket.AF_UNIX && !FFMPosix.isWindows()) {
                int[] fds = new int[2];
                if (FFMPosix.get().socketpair(domain, type, protocol, fds) != 0) {
                    getGlobalVariable("main::!").set(FFMPosix.get().errno());
                    return scalarFalse;
                }
                RuntimeIO io1 = new NativeSocketIOHandle(fds[0], type).registerInIOSystem();
                RuntimeIO io2 = new NativeSocketIOHandle(fds[1], type).registerInIOSystem();
                setSocketOnHandle(sock1Handle, io1);
                setSocketOnHandle(sock2Handle, io2);
                return scalarTrue;
            }

            if (type == Socket.SOCK_DGRAM) {
                ProtocolFamily family = domain == Socket.AF_INET6
                        ? StandardProtocolFamily.INET6
                        : StandardProtocolFamily.INET;
                InetAddress loopback = domain == Socket.AF_INET6
                        ? InetAddress.getByName("::1")
                        : InetAddress.getLoopbackAddress();

                DatagramChannel channel1 = DatagramChannel.open(family);
                DatagramChannel channel2 = DatagramChannel.open(family);
                channel1.bind(new InetSocketAddress(loopback, 0));
                channel2.bind(new InetSocketAddress(loopback, 0));
                channel1.connect(channel2.getLocalAddress());
                channel2.connect(channel1.getLocalAddress());

                SocketIO socket1 = new SocketIO(channel1, family);
                SocketIO socket2 = new SocketIO(channel2, family);
                socket1.setDatagramPeer(socket2);
                socket2.setDatagramPeer(socket1);

                RuntimeIO io1 = new RuntimeIO();
                io1.replaceIOHandle(socket1);
                io1.assignFileno();

                RuntimeIO io2 = new RuntimeIO();
                io2.replaceIOHandle(socket2);
                io2.assignFileno();

                setSocketOnHandle(sock1Handle, io1);
                setSocketOnHandle(sock2Handle, io2);

                return scalarTrue;
            }

            // Use a real Unix-domain transport for AF_UNIX.  Besides matching
            // socketpair's locality, this keeps the operation available where
            // loopback TCP is restricted (containers and sandboxed runners).
            ServerSocketChannel serverChannel;
            SocketChannel channel1;
            SocketChannel channel2;
            ProtocolFamily pairFamily;
            Path unixSocketPath = null;
            if (domain == Socket.AF_UNIX && !FFMPosix.isWindows()) {
                pairFamily = StandardProtocolFamily.UNIX;
                serverChannel = ServerSocketChannel.open(pairFamily);
                unixSocketPath = Files.createTempFile("perlonjava-socketpair-", ".sock");
                Files.deleteIfExists(unixSocketPath);
                UnixDomainSocketAddress address = UnixDomainSocketAddress.of(unixSocketPath);
                serverChannel.bind(address);
                channel1 = SocketChannel.open(pairFamily);
                channel1.connect(address);
                channel2 = serverChannel.accept();
            } else {
                pairFamily = StandardProtocolFamily.INET;
                serverChannel = ServerSocketChannel.open();
                serverChannel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                int port = ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();
                channel1 = SocketChannel.open();
                channel1.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
                channel2 = serverChannel.accept();
            }

            // The Internet-family fallback emulates socketpair with loopback
            // TCP. Disable Nagle so small writes behave like a local pair.
            if (pairFamily == StandardProtocolFamily.INET) {
                channel1.setOption(StandardSocketOptions.TCP_NODELAY, true);
                channel2.setOption(StandardSocketOptions.TCP_NODELAY, true);
            }

            // Close the server channel as we no longer need it
            serverChannel.close();
            if (unixSocketPath != null) {
                Files.deleteIfExists(unixSocketPath);
            }

            SocketIO socket1 = new SocketIO(channel1, pairFamily, type);
            SocketIO socket2 = new SocketIO(channel2, pairFamily, type);
            socket1.setStreamPeer(socket2);
            socket2.setStreamPeer(socket1);

            // Create RuntimeIO objects for both sockets using NIO channels
            RuntimeIO io1 = new RuntimeIO();
            io1.replaceIOHandle(socket1);
            io1.assignFileno();

            RuntimeIO io2 = new RuntimeIO();
            io2.replaceIOHandle(socket2);
            io2.assignFileno();

            // Set IO slot on each handle, following the same pattern as socket()
            setSocketOnHandle(sock1Handle, io1);
            setSocketOnHandle(sock2Handle, io2);

            return scalarTrue;

        } catch (IOException e) {
            // Set $! to the error message
            getGlobalVariable("main::!").set(e.getMessage());
            return scalarFalse;
        }
    }

    /**
     * Helper to set a RuntimeIO on a socket handle, auto-vivifying a glob if needed.
     */
    private static void setSocketOnHandle(RuntimeScalar handle, RuntimeIO io) {
        RuntimeGlob targetGlob = null;
        if ((handle.type == RuntimeScalarType.GLOB || handle.type == RuntimeScalarType.GLOBREFERENCE)
                && handle.value instanceof RuntimeGlob glob) {
            targetGlob = glob;
        }
        if (targetGlob != null) {
            // Symbol::gensym creates a named glob reference and immediately
            // removes its stash entry.  Keep that glob identity (ties can use
            // it), but do not let installing the socket restore the hidden
            // stash entry as a permanent IO owner.
            if (targetGlob.globName != null
                    && GlobalVariable.isIORefHiddenAfterStashDelete(targetGlob.globName)) {
                targetGlob.setIOKeepingStashHidden(io);
            } else {
                targetGlob.setIO(io);
            }
            retainLiveIoGlobOwners(targetGlob, handle);
        } else {
            // Create a new anonymous GLOB and assign it to the lvalue
            RuntimeScalar newGlob = new RuntimeScalar();
            newGlob.type = RuntimeScalarType.GLOBREFERENCE;
            RuntimeGlob anonGlob = new RuntimeGlob(null).setIO(io);
            newGlob.value = anonGlob;
            RuntimeIO.registerGlobForFdRecycling(anonGlob, io);
            RuntimeScalar assignedHandle = handle.set(newGlob);
            RuntimeScalar.retainUnstashedIoForDurableSlot(assignedHandle);
        }
    }

    // =================================================================
    // Adapter overloads for MiscOpcodeHandler (int ctx, RuntimeBase... args) signature
    // =================================================================

    public static RuntimeScalar seek(int ctx, RuntimeBase... args) {
        if (args.length < 3) throw new PerlCompilerException("Not enough arguments for seek");
        RuntimeList list = new RuntimeList();
        for (int i = 1; i < args.length; i++) list.add(args[i]);
        return seek(args[0].scalar(), list);
    }

    public static RuntimeScalar tell(int ctx, RuntimeBase... args) {
        RuntimeScalar fh = args.length > 0 ? args[0].scalar() : new RuntimeScalar();
        return tell(fh);
    }

    public static RuntimeScalar binmode(int ctx, RuntimeBase... args) {
        if (args.length < 1) throw new PerlCompilerException("Not enough arguments for binmode");
        RuntimeList list = new RuntimeList();
        for (int i = 1; i < args.length; i++) list.add(args[i]);
        return binmode(args[0].scalar(), list);
    }

    public static RuntimeScalar eof(int ctx, RuntimeBase... args) {
        RuntimeScalar fh = args.length > 0 ? args[0].scalar() : new RuntimeScalar();
        RuntimeList extra = new RuntimeList();
        for (int i = 1; i < args.length; i++) {
            extra.add(args[i]);
        }
        return eof(extra, fh);
    }

    public static RuntimeScalar printf(int ctx, RuntimeBase... args) {
        if (args.length < 1) throw new PerlCompilerException("Not enough arguments for printf");
        RuntimeScalar fh = args[0].scalar();
        RuntimeList list = new RuntimeList();
        for (int i = 1; i < args.length; i++) {
            if (args[i] instanceof RuntimeArray array) {
                for (int j = 0; j < array.size(); j++) {
                    list.add(array.get(j));
                }
            } else {
                list.add(args[i]);
            }
        }
        return printf(list, fh);
    }

    public static RuntimeBase readline(int ctx, RuntimeBase... args) {
        RuntimeScalar fh = args.length > 0 ? args[0].scalar() : new RuntimeScalar("main::STDIN");
        return Readline.readline(fh, ctx);
    }

    public static RuntimeScalar sysseek(int ctx, RuntimeBase... args) {
        if (args.length < 3) throw new PerlCompilerException("Not enough arguments for sysseek");
        RuntimeList list = new RuntimeList();
        for (int i = 1; i < args.length; i++) list.add(args[i]);
        return sysseek(args[0].scalar(), list);
    }

    public static RuntimeScalar read(int ctx, RuntimeBase... args) {
        return Readline.read(new RuntimeList(args));
    }

}
