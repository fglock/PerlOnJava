package org.perlonjava.runtime.runtimetypes;

/*
    Additional Features

    Handling pipes (e.g., |- or -| modes).
    Handling in-memory file operations with ByteArrayInputStream or ByteArrayOutputStream.
    Implementing modes for read/write (+<, +>) operations.
 */

import org.perlonjava.runtime.io.*;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.nativ.NativeUtils;
import org.perlonjava.runtime.operators.IOOperator;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Warnings;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalIO;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * Represents a Perl-style I/O handle with support for files, directories, and streams.
 *
 * <p>This class provides a unified interface for all I/O operations in PerlOnJava,
 * mimicking Perl's filehandle behavior. It supports:
 * <ul>
 *   <li>File I/O with various modes (read, write, append, read-write)</li>
 *   <li>Standard I/O streams (STDIN, STDOUT, STDERR)</li>
 *   <li>Directory operations</li>
 *   <li>In-memory I/O with scalar references</li>
 *   <li>I/O layers for encoding and line-ending conversions</li>
 *   <li>Perl-compatible special variables (like $. for line numbers)</li>
 * </ul>
 *
 * <p>The class implements {@link RuntimeScalarReference} to allow filehandles
 * to be used as scalar values in Perl code, supporting operations like:
 * <pre>
 * my $fh = *STDOUT;
 * my $ref = \*STDERR;
 * </pre>
 *
 * <p>File modes supported:
 * <ul>
 *   <li>{@code <} - Read mode (default)</li>
 *   <li>{@code >} - Write mode (truncate)</li>
 *   <li>{@code >>} - Append mode</li>
 *   <li>{@code +<} - Read-write mode</li>
 *   <li>{@code +>} - Read-write mode (truncate)</li>
 * </ul>
 *
 * @see IOHandle
 * @see DirectoryIO
 * @see RuntimeScalarReference
 */
public class RuntimeIO extends RuntimeScalar {
    /** The glob from which this escaped IO-slot value originated, if still live. */
    private WeakReference<RuntimeGlob> ownerGlob;
    /** Ties visible through escaped PVIO values without retaining their glob cycle. */
    private static final Map<RuntimeIO, WeakReference<TieHandle>> tiedAliases =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static void registerTiedAlias(RuntimeIO io, TieHandle tieHandle) {
        if (io != null) {
            tiedAliases.put(io, new WeakReference<>(tieHandle));
        }
    }

    public void setOwnerGlob(RuntimeGlob ownerGlob) {
        this.ownerGlob = new WeakReference<>(ownerGlob);
    }

    public RuntimeGlob getOwnerGlob() {
        return ownerGlob == null ? null : ownerGlob.get();
    }

    /** Replace the IO handle held by this filehandle scalar. */
    public void replaceIOHandle(IOHandle next) {
        if (ioHandle == next) return;
        ioHandle = next;
    }

    /** Glob slot currently owning this IO object, when it has one. */
    private static final ThreadLocal<RuntimeIO> lastReadlineHandle = new ThreadLocal<>();
    private static final ThreadLocal<Long> lastReadlineHandleCloseEpoch =
            ThreadLocal.withInitial(() -> 0L);
    private static final ThreadLocal<RuntimeScalar> lastAccessedScalar = new ThreadLocal<>();

    // Platform-specific ENOTEMPTY (only errno that differs across platforms in handleIOException)
    private static final int ENOTEMPTY;
    static {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac") || os.contains("darwin")) {
            ENOTEMPTY = 66;
        } else if (os.contains("win")) {
            ENOTEMPTY = 41;
        } else {
            ENOTEMPTY = 39; // Linux
        }
    }

    /**
     * Mapping of Perl file modes to their corresponding Java NIO StandardOpenOption sets.
     * This allows easy conversion from Perl-style mode strings to Java NIO options.
     */
    private static final Map<String, Set<StandardOpenOption>> MODE_OPTIONS = new HashMap<>();

    /**
     * Maximum number of file handles to keep in the LRU cache.
     * Older handles are flushed (not closed) when this limit is exceeded.
     */
    static final int MAX_OPEN_HANDLES = 100;

    private static IORuntimeRegistryState registry() { return PerlRuntime.current().ioRegistryState; }

    private static final ThreadLocal<CommandLineUnicode> commandLineUnicode =
            ThreadLocal.withInitial(CommandLineUnicode::new);

    private static final class CommandLineUnicode {
        boolean input;
        boolean output;
        boolean stderr;
    }

    /** Snapshot of the command-line Unicode defaults for nested file loads. */
    public record CommandLineUnicodeState(boolean input, boolean output, boolean stderr) {}

    /** Apply the command-line -C defaults for this top-level Perl execution. */
    public static void configureCommandLineUnicode(boolean input, boolean output, boolean stderr) {
        CommandLineUnicode settings = commandLineUnicode.get();
        settings.input = input;
        settings.output = output;
        settings.stderr = stderr;
    }

    public static CommandLineUnicodeState commandLineUnicodeState() {
        CommandLineUnicode settings = commandLineUnicode.get();
        return new CommandLineUnicodeState(settings.input, settings.output, settings.stderr);
    }

    public static void restoreCommandLineUnicode(CommandLineUnicodeState state) {
        configureCommandLineUnicode(state.input(), state.output(), state.stderr());
    }

    private static String commandLineDefaultLayer(String mode) {
        CommandLineUnicode settings = commandLineUnicode.get();
        boolean outputMode = mode != null && mode.contains(">");
        boolean enabled = outputMode ? settings.output : settings.input;
        return enabled ? ":utf8" : ":";
    }

    public static RuntimeIO getStdout() { return PerlRuntime.current().ioStdout; }
    public static void setStdout(RuntimeIO io) { PerlRuntime.current().replaceStandardHandle("main::STDOUT", io); }
    public static RuntimeIO getStderr() { return PerlRuntime.current().ioStderr; }
    public static void setStderr(RuntimeIO io) { PerlRuntime.current().replaceStandardHandle("main::STDERR", io); }
    public static RuntimeIO getStdin() { return PerlRuntime.current().ioStdin; }
    public static void setStdin(RuntimeIO io) { PerlRuntime.current().replaceStandardHandle("main::STDIN", io); }
    public static RuntimeIO getLastAccessedHandle() { return PerlRuntime.current().ioLastAccessedHandle; }
    public static void setLastAccessedHandle(RuntimeIO io) {
        PerlRuntime.current().ioLastAccessedHandle = io;
        if (io == null) lastAccessedScalar.remove();
    }
    public static RuntimeScalar getLastAccessedScalar() { return lastAccessedScalar.get(); }
    public static void setLastAccessedScalar(RuntimeScalar scalar) { lastAccessedScalar.set(scalar); }
    public static String getLastReadlineHandleName() { return PerlRuntime.current().ioLastReadlineHandleName; }
    public static RuntimeIO getLastReadlineHandle() { return lastReadlineHandle.get(); }
    public static long getLastReadlineHandleCloseEpoch() {
        return lastReadlineHandleCloseEpoch.get();
    }
    public static void setLastReadlineHandle(RuntimeIO io) { lastReadlineHandle.set(io); }

    /** Snapshot of delayed readline diagnostic state for a Perl call frame. */
    public record ReadlineDiagnosticContext(RuntimeIO handle, long closeEpoch) {
        /** Restore the saved handle without considering handle closes. */
        public void restore() {
            setLastReadlineHandle(handle);
        }

        /** Restore the saved context unless a newer handle was closed. */
        public void restoreUnlessClosed() {
            if (getLastReadlineHandleCloseEpoch() == closeEpoch) restore();
        }
    }

    public static ReadlineDiagnosticContext captureReadlineDiagnosticContext() {
        return new ReadlineDiagnosticContext(
                getLastReadlineHandle(), getLastReadlineHandleCloseEpoch());
    }

    /** Clear the per-thread readline fallback before an embedded script starts. */
    public static void resetLastReadlineHandle() { lastReadlineHandle.remove(); }

    private boolean ioError;
    // An anonymous lexical handle has no glob name.  Preserve the source
    // expression used for its most recent readline so later warn/die context
    // can still name it after statement-temporary cleanup.
    private String diagnosticReadlineHandleName;

    public void markError() { ioError = true; }

    public RuntimeScalar error() { return new RuntimeScalar(ioError); }
    public static void setLastReadlineHandleName(String name) { PerlRuntime.current().ioLastReadlineHandleName = name; }
    public String getDiagnosticReadlineHandleName() { return diagnosticReadlineHandleName; }
    public void setDiagnosticReadlineHandleName(String name) { diagnosticReadlineHandleName = name; }
    public static RuntimeIO getLastWrittenHandle() { return PerlRuntime.current().ioLastWrittenHandle; }
    public static void setLastWrittenHandle(RuntimeIO io) { PerlRuntime.current().ioLastWrittenHandle = io; }
    public static RuntimeIO getSelectedHandle() { return PerlRuntime.current().ioSelectedHandle; }
    public static RuntimeScalar getSelectedHandleValue() {
        PerlRuntime runtime = PerlRuntime.current();
        RuntimeScalar selected = runtime.ioSelectedHandleValue == null
                ? new RuntimeScalar(runtime.ioSelectedHandle)
                : new RuntimeScalar(runtime.ioSelectedHandleValue);
        if (selected.value instanceof RuntimeGlob glob && glob.globName != null) {
            String name = glob.globName;
            if (name.equals("main::STDIN") || name.equals("main::STDOUT")
                    || name.equals("main::STDERR")) {
                return new RuntimeScalar(name);
            }
            String resolvedName = GlobalVariable.resolveAliasedFqn(name);
            RuntimeGlob currentGlob = GlobalVariable.getExistingGlobalIO(resolvedName);
            RuntimeScalar currentIO = currentGlob == null ? null : currentGlob.getIO();
            if (currentGlob == null || !resolvedName.equals(currentGlob.globName)
                    || currentIO == null || currentIO.value != runtime.ioSelectedHandle
                    || GlobalVariable.isIORefHiddenAfterStashDelete(resolvedName)) {
                return selected;
            }
            return new RuntimeScalar(name);
        }
        return selected;
    }
    public static void setSelectedHandle(RuntimeIO io) {
        PerlRuntime runtime = PerlRuntime.current();
        runtime.ioSelectedHandle = io;
        if (io == null) {
            runtime.ioSelectedHandleValue = new RuntimeScalar();
        } else if (io == runtime.ioStdout || io == runtime.ioStderr || io == runtime.ioStdin) {
            runtime.ioSelectedHandleValue = new RuntimeScalar(io == runtime.ioStdout
                    ? "main::STDOUT" : io == runtime.ioStderr ? "main::STDERR" : "main::STDIN");
        } else {
            RuntimeGlob owner = io.getOwnerGlob();
            if (owner == null && io.globName != null) owner = GlobalVariable.getExistingGlobalIO(io.globName);
            runtime.ioSelectedHandleValue = owner != null ? owner.createReference() : new RuntimeScalar(io);
        }
    }
    public static void setSelectedHandleValue(RuntimeScalar value) {
        PerlRuntime.current().ioSelectedHandleValue = new RuntimeScalar(value);
    }

    private static Map<IOHandle, Boolean> openHandles() { return PerlRuntime.current().ioOpenHandles; }

    /**
     * Fileno registry for select() support.
     * <p>
     * Maps small sequential integers ("virtual fds") to RuntimeIO objects,
     * allowing 4-arg select() to find handles from bit-vector fileno values
     * and dup-by-fd operations like {@code open(*STDOUT, ">&3")}.
     * <p>
     * Standard fds 0-2 are reserved for stdin/stdout/stderr and are handled
     * natively by StandardIO (not through this registry).
     * <p>
     * <b>Fd recycling:</b> Freed fds are collected in a queue and reused by
     * {@code assignFileno()} (lowest available first) to mimic OS fd allocation.
     * This is safe because fds are only freed on explicit {@code close()} —
     * the eager {@code closeIOOnDrop()} was removed from variable assignment
     * (see RuntimeScalar.setLarge), so fds are never prematurely freed while
     * other variables still reference the handle.
     */

    /**
     * GC-based fd recycling for anonymous lexical filehandles.
     * <p>
     * In Perl 5, lexical filehandles ({@code my $fh}) are closed via DESTROY
     * when the SV's refcount drops to zero at scope exit. PerlOnJava doesn't
     * implement DESTROY or reference counting; the JVM uses tracing GC instead.
     * <p>
     * To reclaim fds from abandoned lexical handles, we register a
     * {@link PhantomReference} on the anonymous {@link RuntimeGlob} created by
     * {@code open(my $fh, ...)}. When the glob becomes phantom-reachable (all
     * RuntimeScalars referencing it have been abandoned), the PhantomReference
     * is enqueued. {@link #processAbandonedGlobs()} polls this queue, closes
     * the associated RuntimeIO, and frees the fd for reuse.
     * <p>
     * {@code processAbandonedGlobs()} is called from {@link #assignFileno()}.
     * If no recycled fds are available, {@code System.gc()} is called as a hint
     * to encourage the JVM to enqueue phantom references sooner.
     */

    /**
     * Registers an anonymous RuntimeGlob for GC-based fd recycling.
     * When the glob becomes unreachable (all variables referencing it are
     * reassigned or go out of scope), the associated RuntimeIO will be
     * closed and its fd freed.
     *
     * @param glob the anonymous RuntimeGlob to track
     * @param io   the RuntimeIO whose fd should be freed when the glob is collected
     */
    public static void registerGlobForFdRecycling(RuntimeGlob glob, RuntimeIO io) {
        IORuntimeRegistryState registry = registry();
        PhantomReference<RuntimeGlob> phantom = new PhantomReference<>(glob, registry.globGCQueue);
        registry.phantomToIO.put(phantom, io);
    }

    /**
     * Processes the GC reference queue: closes RuntimeIO handles whose
     * parent RuntimeGlob has been collected, freeing their fds for reuse.
     */
    public static void processAbandonedGlobs() {
        Reference<? extends RuntimeGlob> ref;
        IORuntimeRegistryState registry = registry();
        while ((ref = registry.globGCQueue.poll()) != null) {
            RuntimeIO io = registry.phantomToIO.remove(ref);
            if (io != null && !(io.ioHandle instanceof ClosedIOHandle)) {
                io.close();
            }
        }
    }

    /**
     * Assigns a fileno to this RuntimeIO and registers it in the fd→IO maps.
     * Reuses released fd numbers when available (lowest first via the recycle pool),
     * otherwise allocates the next sequential fd. This matches POSIX semantics where
     * close() releases an fd and the next open() reuses the lowest available fd.
     * <p>
     * If this RuntimeIO already has an assigned fileno, returns it (idempotent).
     * Called eagerly from {@code duplicateFileHandle()} for dup'd handles
     * (so dup-by-fd like {@code open(*FH, ">&3")} can find them), and lazily
     * from {@code fileno()} for regular file/pipe handles.
     *
     * @return the assigned fileno (always >= 3)
     */
    public int assignFileno() {
        IORuntimeRegistryState registry = registry();
        Integer existing = registry.ioToFileno.get(this);
        if (existing != null) {
            return existing;
        }
        // POSIX open() assigns the lowest available descriptor.  If STDIN was
        // explicitly closed, the next regular handle receives descriptor 0.
        // Keep that slot in the RuntimeIO registry so fileno() and later dup/
        // require operations observe the same descriptor until it is closed.
        RuntimeIO stdin = getStdin();
        if (stdin != null && stdin.ioHandle instanceof ClosedIOHandle
                && !registry.filenoToIO.containsKey(StandardIO.STDIN_FILENO)) {
            registry.filenoToIO.put(StandardIO.STDIN_FILENO, this);
            registry.ioToFileno.put(this, StandardIO.STDIN_FILENO);
            return StandardIO.STDIN_FILENO;
        }
        // First, process any GC'd globs to free their fds
        processAbandonedGlobs();
        // Try to reuse the lowest freed fd
        int fd = tryRecycleLowestFd();
        if (fd >= 0) {
            registry.filenoToIO.put(fd, this);
            registry.ioToFileno.put(this, fd);
            FileDescriptorTable.advancePast(fd);
            return fd;
        }
        // No recycled fds — if there are tracked anonymous globs that might
        // be collectible, hint the GC and retry a few times with short sleeps
        // to give the ReferenceHandler thread time to process the queue.
        if (!registry.phantomToIO.isEmpty()) {
            for (int attempt = 0; attempt < 5; attempt++) {
                System.gc();
                try { Thread.sleep(1); } catch (InterruptedException e) { break; }
                processAbandonedGlobs();
                fd = tryRecycleLowestFd();
                if (fd >= 0) {
                    registry.filenoToIO.put(fd, this);
                    registry.ioToFileno.put(this, fd);
                    FileDescriptorTable.advancePast(fd);
                    return fd;
                }
            }
        }
        // Allocate a fresh fd
        fd = registry.nextFileno.getAndIncrement();
        registry.filenoToIO.put(fd, this);
        registry.ioToFileno.put(this, fd);
        FileDescriptorTable.advancePast(fd);
        return fd;
    }

    /**
     * Tries to recycle the lowest available freed fd.
     * Returns -1 if none available.
     */
    private static int tryRecycleLowestFd() {
        IORuntimeRegistryState registry = registry();
        SortedSet<Integer> candidates = new TreeSet<>();
        Integer recycled;
        while ((recycled = registry.recycledFds.poll()) != null) {
            // Aliased/borrowed handles can keep a descriptor live after another
            // wrapper releases it. Discard stale recycle entries rather than
            // letting a new socket overwrite the current fd owner.
            if (recycled >= 3 && !registry.filenoToIO.containsKey(recycled)) {
                candidates.add(recycled);
            }
        }
        if (candidates.isEmpty()) {
            return -1;
        }
        int fd = candidates.first();
        // Put back the rest
        for (int candidate : candidates.tailSet(fd + 1)) {
            registry.recycledFds.add(candidate);
        }
        return fd;
    }

    /**
     * Gets the assigned fileno for this RuntimeIO, or -1 if not assigned.
     */
    public int getAssignedFileno() {
        Integer fd = registry().ioToFileno.get(this);
        return fd != null ? fd : -1;
    }

    /**
     * Looks up a RuntimeIO by its assigned fileno.
     */
    public static RuntimeIO getByFileno(int fd) {
        RuntimeIO io = registry().filenoToIO.get(fd);
        if (io != null) {
            return io;
        }
        return switch (fd) {
            case StandardIO.STDIN_FILENO -> getStdin();
            case StandardIO.STDOUT_FILENO -> getStdout();
            case StandardIO.STDERR_FILENO -> getStderr();
            default -> null;
        };
    }

    /**
     * Registers this RuntimeIO at a specific fd number (e.g. one already assigned
     * by FileDescriptorTable for pipes). Advances nextFileno past this fd to
     * prevent future collisions with assignFileno().
     *
     * @param fd the file descriptor number to register at
     */
    public void registerExternalFd(int fd) {
        IORuntimeRegistryState registry = registry();
        Integer oldFd = registry.ioToFileno.remove(this);
        if (oldFd != null && oldFd != fd) {
            registry.filenoToIO.remove(oldFd);
        }
        registry.filenoToIO.put(fd, this);
        registry.ioToFileno.put(this, fd);
        registry.recycledFds.removeIf(candidate -> candidate == fd);
        // Advance nextFileno past this fd to avoid collisions
        registry.nextFileno.updateAndGet(current -> Math.max(current, fd + 1));
    }

    /** Assign the destination descriptor after duplicating into a standard handle. */
    void moveToStandardDescriptor(int fd) {
        IOHandle handle = ioHandle;
        while (handle instanceof LayeredIOHandle layered) {
            handle = layered.getDelegate();
        }
        if (handle instanceof DupIOHandle dup && dup.getFd() != fd) {
            // Dup initially opens a temporary synthetic descriptor. Move the
            // same open stream to the standard descriptor and release its
            // temporary number from both registries.
            unregisterFileno();
            dup.moveToDescriptor(fd);
        } else if (handle instanceof CustomFileChannel && getAssignedFileno() != fd) {
            // Regular files eagerly receive a synthetic number so they can be
            // used before a fileno() call. The destination's standard number
            // replaces that number, just as it does for a dup.
            unregisterFileno();
        }
        registerExternalFd(fd);
    }

    /**
     * Unregisters this RuntimeIO from the fileno registry and returns
     * the fd to the recycle pool for reuse by future {@link #assignFileno()} calls.
     */
    public void unregisterFileno() {
        IORuntimeRegistryState registry = registry();
        Integer fd = registry.ioToFileno.remove(this);
        if (fd != null) {
            // Only the RuntimeIO that still owns the fd mapping may release it.
            // Borrowed aliases intentionally share a descriptor; closing an
            // older alias must not unregister or recycle the newer live owner.
            boolean released = registry.filenoToIO.remove(fd, this);
            // Return fd to the recycle pool so it can be reused (POSIX: lowest available).
            // Descriptors 0, 1, and 2 are reserved for stdin/stdout/stderr and must
            // never be assigned to lazily-numbered regular filehandles.
            if (released && fd >= 3) {
                registry.recycledFds.add(fd);
            }
        }
    }

    /**
     * Advances the nextFileno counter past the given fd value.
     * Called by FileDescriptorTable.register() to keep the two fd allocation
     * systems in sync and prevent fd collisions.
     *
     * @param fd the fd value to advance past
     */
    public static void advanceFilenoCounterPast(int fd) {
        registry().nextFileno.updateAndGet(current -> Math.max(current, fd + 1));
    }

    static {
        // Initialize mode options mapping
        MODE_OPTIONS.put("<", EnumSet.of(StandardOpenOption.READ));
        MODE_OPTIONS.put(">", EnumSet.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING));
        MODE_OPTIONS.put(">>", EnumSet.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND));
        MODE_OPTIONS.put("+<", EnumSet.of(StandardOpenOption.READ, StandardOpenOption.WRITE));
        MODE_OPTIONS.put("+>", EnumSet.of(StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING));
        MODE_OPTIONS.put("+>>", EnumSet.of(StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE));
    }

    /**
     * Line number counter for the current filehandle, corresponds to Perl's $. variable.
     * Incremented for each line read from this handle.
     */
    public int currentLineNumber = 0;
    /** Fixed-length record counter used in PerlIO warning context. */
    public int currentChunkNumber = 0;
    /**
     * Tracks whether slurp-mode readline has already produced this handle's
     * one record.  This cannot be inferred from {@link #currentLineNumber}:
     * diamond input carries $. across files, including empty files.
     */
    public boolean slurpReadAttempted;
    /**
     * The underlying I/O handle that performs actual I/O operations.
     * Can be a file, socket, pipe, or custom I/O implementation.
     */
    public IOHandle ioHandle = new ClosedIOHandle(); // Initialize with ClosedIOHandle
    /** Distinguishes an explicitly closed handle from a never-opened IO placeholder. */
    public boolean explicitlyClosed;
    /** Suppresses the unopened warning when close follows a failed open on this slot. */
    public boolean failedOpen;
    /** Package DATA streams remain owned by their glob when a FileHandle wrapper dies. */
    private boolean packageDataHandle;
    /** Marks a closed directory so a destructor's repeated closedir is quiet. */
    public boolean explicitlyClosedDirectory;
    /**
     * Directory handle for directory operations (opendir, readdir, etc.).
     * Mutually exclusive with ioHandle - a RuntimeIO is either a file or directory handle.
     */
    public DirectoryIO directoryIO;
    /** Path captured when a regular file or directory is opened through Perl open. */
    public Path openedPath;
    /**
     * The name of the glob that owns this IO handle (e.g., "main::STDOUT").
     * Used for stringification when the filehandle is used in string context.
     * Null if this handle is not associated with a named glob.
     */
    public String globName;
    /**
     * The current body and top format names for this handle ($~ and $^).
     * A null name with the corresponding initialized flag clear means the
     * Perl default derived from the handle name still applies; a set flag
     * with a null name represents a dynamically-localized undef value.
     */
    public String currentFormatName;
    public String currentTopFormatName;
    public boolean currentFormatInitialized;
    public boolean currentTopFormatInitialized;
    /** Per-output-handle state for $=, $-, and $%, respectively. */
    public int formatPageLength = 60;
    public int formatLinesLeft;
    public int formatPageNumber;
    /**
     * Flag indicating if this handle has unflushed output.
     * Used to determine when automatic flushing is needed.
     */
    boolean needFlush;
    boolean autoFlush;

    /**
     * Creates a new uninitialized I/O handle.
     * The handle must be opened before use.
     */
    public RuntimeIO() {
    }

    /**
     * Creates a new I/O handle wrapping an existing IOHandle.
     * Used for sockets, pipes, and custom I/O implementations.
     *
     * @param ioHandle the IOHandle implementation to wrap
     */
    public RuntimeIO(IOHandle ioHandle) {
        replaceIOHandle(ioHandle);
    }

    /**
     * Creates a new directory handle.
     *
     * @param directoryIO the directory I/O implementation
     */
    public RuntimeIO(DirectoryIO directoryIO) {
        this.directoryIO = directoryIO;
    }

    boolean needsFlushForThreadClone() { return needFlush; }

    void setCloneFlags(boolean needFlush, boolean autoFlush) {
        this.needFlush = needFlush;
        this.autoFlush = autoFlush;
    }

    /**
     * Replace this handle's runtime state with another handle while preserving
     * object identity. Perl keeps the PVIO object stable across {@code open FH}
     * on an already-vivified bareword handle, so values captured by
     * {@code *FH{IO}} before the open see the newly opened stream.
     */
    public void replaceStateFrom(RuntimeIO other) {
        if (other == null || other == this) {
            return;
        }

        IORuntimeRegistryState registry = registry();
        Integer fd = registry.ioToFileno.remove(other);
        if (fd != null) {
            registry.ioToFileno.put(this, fd);
            registry.filenoToIO.put(fd, this);
        }

        this.currentLineNumber = other.currentLineNumber;
        this.currentChunkNumber = other.currentChunkNumber;
        this.slurpReadAttempted = other.slurpReadAttempted;
        replaceIOHandle(other.ioHandle);
        this.explicitlyClosed = other.explicitlyClosed;
        this.failedOpen = other.failedOpen;
        this.packageDataHandle = other.packageDataHandle;
        this.explicitlyClosedDirectory = other.explicitlyClosedDirectory;
        this.directoryIO = other.directoryIO;
        this.openedPath = other.openedPath;
        this.needFlush = other.needFlush;
        this.autoFlush = other.autoFlush;
        this.formatPageLength = other.formatPageLength;
        this.formatLinesLeft = other.formatLinesLeft;
        this.formatPageNumber = other.formatPageNumber;
    }

    /**
     * Checks if this handle is in byte mode (no encoding layers).
     *
     * <p>In Perl, reads from handles without encoding layers (e.g., :raw, :bytes,
     * or default mode) produce byte strings (UTF-8 flag off). Reads from handles
     * with encoding layers (e.g., :utf8, :encoding(UTF-8)) produce character
     * strings (UTF-8 flag on).</p>
     *
     * @return true if the handle produces byte data (no encoding layers active)
     */
    public boolean isByteMode() {
        if (ioHandle instanceof LayeredIOHandle layered) {
            return !layered.hasEncodingLayer();
        }
        // Non-layered handles (CustomFileChannel, etc.) are always byte mode
        return true;
    }

    public static void registerChildProcess(Process p) {
        if (p != null) {
            PerlRuntime runtime = PerlRuntime.current();
            PerlSignalQueue.State signalState = runtime.signalState;
            Thread executionThread = Thread.currentThread();
            registry().childProcesses.put(p.pid(), p);
            // ProcessBuilder children do not raise a JVM-visible Perl SIGCHLD
            // automatically. Queue it when the child exits so Perl handlers,
            // including event-loop child watchers, can run at a safe point.
            // Interrupt the registering execution thread as well: pure-Perl
            // event loops commonly block in select() until their next timer,
            // and otherwise would not reach a signal safe point promptly.
            if (!NativeUtils.IS_WINDOWS) {
                p.onExit().thenRun(() -> {
                    try (PerlRuntime.Binding ignored = runtime.bind()) {
                        RuntimeScalar handler = GlobalVariable.getGlobalHash("main::SIG").get("CHLD");
                        if (handler == null || !handler.getDefinedBoolean()) return;
                        String disposition = handler.toString();
                        if ("IGNORE".equals(disposition) || "DEFAULT".equals(disposition)) return;
                        PerlSignalQueue.enqueue(signalState, "CHLD");
                        executionThread.interrupt();
                    }
                });
            }
        }
    }

    public static Process getChildProcess(long pid) {
        return registry().childProcesses.get(pid);
    }

    public static Process removeChildProcess(long pid) {
        return registry().childProcesses.remove(pid);
    }

    /**
     * Returns a stable view of children launched through Java's Process API.
     * wait()/waitpid(-1, ...) need this because the JVM's process reaper may
     * consume the native wait status before a direct POSIX waitpid call sees it.
     */
    public static Map<Long, Process> childProcessesSnapshot() {
        return new LinkedHashMap<>(registry().childProcesses);
    }

    /**
     * Sets a custom output stream as the last accessed handle.
     * This is primarily used for testing and special output redirection.
     *
     * @param out the OutputStream to wrap
     */
    public static void setCustomOutputStream(OutputStream out) {
        setLastWrittenHandle(new RuntimeIO(new CustomOutputStreamHandle(out)));
    }

    /**
     * Handles I/O errors by setting the Perl $! variable with errno.
     *
     * @param errno the errno number to set in $!
     * @return RuntimeScalar false value for error indication
     */
    public static RuntimeScalar handleIOError(int errno) {
        getGlobalVariable("main::!").set(errno);
        return scalarFalse;
    }

    /**
     * Handles I/O errors by setting the Perl $! variable.
     * This is a legacy method that sets errno to 0 with a custom message.
     *
     * @param message the error message to set in $!
     * @return RuntimeScalar false value for error indication
     */
    public static RuntimeScalar handleIOError(String message) {
        // For backward compatibility, set to EIO with custom message via string
        getGlobalVariable("main::!").set(message);
        return scalarFalse;
    }

    /**
     * Handles IOException by detecting the error type and setting appropriate errno.
     *
     * @param e       the IOException that occurred
     * @param message additional context about the operation that failed (unused, kept for compatibility)
     * @return RuntimeScalar false value for error indication
     */
    public static RuntimeScalar handleIOException(Exception e, String message) {
        return handleIOException(e, message, 5); // Default to EIO
    }

    /**
     * Handles IOException by detecting the error type and setting appropriate errno.
     *
     * @param e           the IOException that occurred
     * @param message     additional context about the operation that failed (unused, kept for compatibility)
     * @param defaultErrno the errno to use if exception type is not recognized
     * @return RuntimeScalar false value for error indication
     */
    public static RuntimeScalar handleIOException(Exception e, String message, int defaultErrno) {
        int errno = defaultErrno;
        
        // Detect specific exception types
        if (e instanceof java.nio.file.AccessDeniedException) {
            errno = 13; // EACCES
        } else if (e instanceof java.nio.channels.NonWritableChannelException) {
            errno = 9; // EBADF
        } else if (e instanceof java.nio.file.NoSuchFileException) {
            errno = 2; // ENOENT
        } else if (e instanceof java.nio.file.FileAlreadyExistsException) {
            errno = 17; // EEXIST
        } else if (e instanceof java.nio.file.DirectoryNotEmptyException) {
            errno = ENOTEMPTY;
        } else if (e instanceof java.io.FileNotFoundException) {
            errno = 2; // ENOENT
        } else if (e != null && e.getMessage() != null) {
            String msg = e.getMessage().toLowerCase();
            if (msg.contains("is a directory")) {
                errno = 21; // EISDIR
            } else if (msg.contains("no such file")) {
                errno = 2; // ENOENT
            } else if (msg.contains("permission denied") || msg.contains("access denied")) {
                errno = 13; // EACCES
            } else if (msg.contains("file exists")) {
                errno = 17; // EEXIST
            } else if (msg.contains("directory not empty")) {
                errno = ENOTEMPTY;
            } else if (msg.contains("broken pipe")) {
                errno = ErrnoVariable.EPIPE();
            } else if (msg.contains("connection reset")) {
                errno = ErrnoVariable.ECONNRESET();
            } else if (msg.contains("connection abort")) {
                errno = ErrnoVariable.ECONNABORTED();
            } else if (msg.contains("invalid argument")) {
                errno = 22; // EINVAL
            }
        }
        
        return handleIOError(errno);
    }

    /**
     * Initializes the standard I/O handles (STDIN, STDOUT, STDERR).
     * This method should be called during runtime initialization.
     */
    public static void initStdHandles() {
        // Initialize STDOUT, STDERR, STDIN in the main package
        getGlobalIO("main::STDOUT").setIO(getStdout());
        getGlobalIO("main::STDERR").setIO(getStderr());
        getGlobalIO("main::STDIN").setIO(getStdin());
        // Perl exposes lowercase aliases for the three standard handles in
        // main's symbol table as well.
        getGlobalIO("main::stdout").setIO(getStdout());
        getGlobalIO("main::stderr").setIO(getStderr());
        getGlobalIO("main::stdin").setIO(getStdin());
        getStdout().globName = "main::STDOUT";
        getStderr().globName = "main::STDERR";
        getStdin().globName = "main::STDIN";
        setLastAccessedHandle(null);
        setLastWrittenHandle(getStdout());
        setSelectedHandle(getStdout());
    }

    /**
     * Opens a file for reading with default mode.
     *
     * <p>Special filenames:
     * <ul>
     *   <li>"-" or "<-" - Opens standard input</li>
     *   <li>">-" - Opens standard output</li>
     * </ul>
     *
     * @param fileName the name of the file to open
     * @return RuntimeIO handle for the opened file, or null on error
     */
    public static RuntimeIO open(String fileName) {
        RuntimeIO fh = new RuntimeIO();

        // Trim leading and trailing whitespace
        fileName = fileName.trim();

        // Parse mode from filename for 2-argument open
        String mode = "<";  // default read mode
        String actualFileName = fileName;
        int modeEndIndex = 0;

        // Check for mode at the beginning of the filename
        // Must check longer patterns first to avoid incorrect matches
        if (fileName.startsWith("+<&=")) {
            mode = "+<&=";
            modeEndIndex = 4;
        } else if (fileName.startsWith(">&=")) {
            mode = ">&=";
            modeEndIndex = 3;
        } else if (fileName.startsWith("<&=")) {
            mode = "<&=";
            modeEndIndex = 3;
        } else if (fileName.startsWith("+>>")) {
            mode = "+>>";
            modeEndIndex = 3;
        } else if (fileName.startsWith("+<&")) {
            mode = "+<&";
            modeEndIndex = 3;
        } else if (fileName.startsWith("+>")) {
            mode = "+>";
            modeEndIndex = 2;
        } else if (fileName.startsWith("+<")) {
            mode = "+<";
            modeEndIndex = 2;
        } else if (fileName.startsWith(">>")) {
            mode = ">>";
            modeEndIndex = 2;
        } else if (fileName.startsWith(">&")) {
            mode = ">&";
            modeEndIndex = 2;
        } else if (fileName.startsWith("<&")) {
            mode = "<&";
            modeEndIndex = 2;
        } else if (fileName.startsWith(">")) {
            mode = ">";
            modeEndIndex = 1;
        } else if (fileName.startsWith("<")) {
            mode = "<";
            modeEndIndex = 1;
        }

        // Extract filename, skipping any spaces after the mode
        if (modeEndIndex > 0) {
            actualFileName = fileName.substring(modeEndIndex).trim();
        }

        // Handle special filenames
        if ("-".equals(actualFileName) || actualFileName.isEmpty()) {
            if (mode.contains("&")) {
                // Empty fd in dup mode (e.g., ">&" with no fd number) is an error.
                // This happens when fileno() returns undef and the caller does
                // open(*STDOUT, ">&" . fileno($fh)) — the undef concatenates to ">&".
                handleIOError("Bad file descriptor");
                return null;
            }
            if (mode.equals(">") || mode.equals(">>")) {
                // ">-" or just ">" means stdout
                fh.replaceIOHandle(new CustomOutputStreamHandle(System.out));
            } else {
                // "<-" or just "<" follows the current Perl STDIN handle,
                // which may have been reopened or redirected by the program.
                RuntimeIO stdin = getGlobalIO("main::STDIN").getRuntimeIO();
                if (stdin != null && stdin.ioHandle != null
                        && !(stdin.ioHandle instanceof ClosedIOHandle)) {
                    BorrowedIOHandle[] pair = BorrowedIOHandle.createPair(stdin.ioHandle);
                    stdin.replaceIOHandle(pair[0]);
                    fh.replaceIOHandle(pair[1]);
                } else {
                    fh.replaceIOHandle(new StandardIO(System.in));
                }
            }
            return fh;
        } else {
            // Regular file open with parsed mode
            return open(actualFileName, mode);
        }
    }

    /**
     * Known open() mode prefixes, longest first so that the longest match wins.
     */
    private static final String[] OPEN_MODE_PREFIXES = {
            "+>>&=", "+<&=", "+>&=", ">>&=", "<&=", ">&=",
            "+>>&", "+<&", "+>&", ">>&", "<&", ">&",
            "+>>", "+<", "+>", ">>", "<", ">",
            "-|", "|-"
    };

    private static boolean isModeSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0b;
    }

    /**
     * Removes the whitespace Perl allows in an open() mode string.
     *
     * <p>Perl skips whitespace before the mode sigil and between the sigil and
     * the I/O layer list, so {@code '< '}, {@code ' <'} and
     * {@code '< :encoding(UTF-8)'} all mean the same as {@code '<'} and
     * {@code '<:encoding(UTF-8)'}. Whitespace inside the sigil itself is not
     * allowed ({@code '+ <'} and {@code '> >'} are errors in Perl too), and
     * anything other than a layer list after the sigil is not a mode, so in
     * both cases the original string is returned unchanged and the caller
     * reports it verbatim.
     *
     * @param mode the raw mode string
     * @return the mode with Perl-compatible whitespace removed
     */
    public static String normalizeOpenMode(String mode) {
        if (mode == null || mode.isEmpty()) {
            return mode;
        }
        boolean hasSpace = false;
        for (int i = 0; i < mode.length(); i++) {
            if (isModeSpace(mode.charAt(i))) {
                hasSpace = true;
                break;
            }
        }
        if (!hasSpace) {
            return mode;
        }

        int start = 0;
        while (start < mode.length() && isModeSpace(mode.charAt(start))) {
            start++;
        }
        for (String prefix : OPEN_MODE_PREFIXES) {
            if (!mode.startsWith(prefix, start)) {
                continue;
            }
            int rest = start + prefix.length();
            while (rest < mode.length() && isModeSpace(mode.charAt(rest))) {
                rest++;
            }
            int end = mode.length();
            while (end > rest && isModeSpace(mode.charAt(end - 1))) {
                end--;
            }
            if (rest == end) {
                // Nothing but whitespace around the sigil: '< ' -> '<'
                return prefix;
            }
            if (mode.charAt(rest) == ':') {
                // Layer list follows the sigil: '< :utf8' -> '<:utf8'
                return prefix + mode.substring(rest, end);
            }
            // Not a layer list (a filename in the 2-argument form, or a
            // malformed mode) - leave the string alone.
            return mode;
        }
        return mode;
    }

    /**
     * Opens a file with a specific mode and optional I/O layers.
     *
     * <p>The mode string can include I/O layers after a colon:
     * <pre>
     * open("file.txt", ">:utf8")     // Write mode with UTF-8 encoding
     * open("file.txt", "<:crlf")      // Read mode with CRLF conversion
     * open("file.txt", ">>:encoding(UTF-16)") // Append with UTF-16
     * </pre>
     *
     * @param fileName the name of the file to open
     * @param mode     the mode string, optionally including I/O layers
     * @return RuntimeIO handle for the opened file, or null on error
     */
    public static RuntimeIO open(String fileName, String mode) {
        return open(fileName, mode, false, false, false, false, false, false);
    }

    /** Open from sysopen while applying only the lexical sysopen layers. */
    public static RuntimeIO openForSysopen(String fileName, String mode,
                                           boolean readable, boolean writable,
                                           boolean create, boolean truncate,
                                           boolean append) {
        return open(fileName, mode, true, readable, writable, create, truncate, append);
    }

    private static RuntimeIO open(String fileName, String mode, boolean sysopen,
                                  boolean sysopenReadable, boolean sysopenWritable,
                                  boolean sysopenCreate, boolean sysopenTruncate,
                                  boolean sysopenAppend) {
        mode = normalizeOpenMode(mode);
        RuntimeIO fh = new RuntimeIO();
        try {
            if (mode.equals(">>>")) {
                WarnDie.warn(new RuntimeScalar("Invalid separator character '>' in PerlIO layer spec"),
                        new RuntimeScalar(""));
                throw new PerlCompilerException("Unknown open() mode '>>>'");
            }
            if (mode.equals(":c")) {
                throw new PerlCompilerException("Unknown open() mode ':c'");
            }
            String ioLayers = "";
            // Check if mode contains IO layers (indicated by ':')
            int colonIndex = mode.indexOf(':');
            if (colonIndex != -1) {
                // Extract I/O layers from mode string
                ioLayers = mode.substring(colonIndex);
                mode = mode.substring(0, colonIndex);

                // If empty fileMode, default to read mode
                if (mode.isEmpty()) {
                    mode = "<";
                }
            }

            // Perl resolves encoding layers (including their Encode.pm
            // dependency and any recursive @INC hooks) before opening the
            // underlying path. Keep that ordering even when the path does not
            // exist; otherwise an open failure can hide PerlIO recursion.
            LayeredIOHandle.prepareOpenLayers(ioLayers);

            // Handle filehandle duplication modes
            if (mode.equals("<&") || mode.equals(">&") || mode.equals("+<&") ||
                    mode.equals("<&=") || mode.equals(">&=") || mode.equals("+<&=")) {
                // For 2-argument open with dup mode, delegate to IOOperator
                // This handles: open(my $fh, ">&1") where ">&1" is parsed as mode=">&", fileName="1"
                return IOOperator.openFileHandleDup(fileName, mode);
            }

            // Handle JAR resource paths (e.g., "jar-resource:/PERL5LIB/DBI.pm")
            if (Jar.isJarPath(fileName)) {
                if (!mode.equals("<") && !mode.isEmpty()) {
                    // JAR resources are read-only
                    handleIOError("Cannot write to JAR resource: " + fileName);
                    return null;
                }
                try {
                    InputStream is = Jar.openInputStream(fileName);
                    if (is == null) {
                        getGlobalVariable("main::!").set(2);  // ENOENT
                        return null;
                    }
                    // Use SeekableJarHandle to support seek operations (needed by Module::Metadata)
                    fh.replaceIOHandle(new SeekableJarHandle(is));
                    addHandle(fh.ioHandle);
                    if (!fh.applyOpenLayers(ioLayers, mode)) {
                        return null;
                    }
                    return fh;
                } catch (IOException e) {
                    handleIOException(e, "open failed");
                    return null;
                }
            }

            Path filePath = resolvePath(fileName, "open");
            if (filePath == null) {
                getGlobalVariable("main::!").set(2);
                return null;
            }
            Set<StandardOpenOption> options;
            if (sysopen) {
                options = new HashSet<>();
                if (sysopenReadable) options.add(StandardOpenOption.READ);
                if (sysopenWritable) options.add(StandardOpenOption.WRITE);
                if (sysopenCreate) options.add(StandardOpenOption.CREATE);
                if (sysopenTruncate) options.add(StandardOpenOption.TRUNCATE_EXISTING);
                if (sysopenAppend) options.add(StandardOpenOption.APPEND);
            } else {
                options = fh.convertMode(mode);
            }
            fh.openedPath = filePath;

            // Windows rejects FileChannel.open(directory) with access denied,
            // while Unix permits the open and reports EISDIR only when read.
            // Model the Perl-visible behavior directly and keep this a file
            // handle rather than silently turning it into a dirhandle.
            if (Files.isDirectory(filePath)
                    && options.contains(StandardOpenOption.READ)
                    && !options.contains(StandardOpenOption.WRITE)) {
                fh.replaceIOHandle(new DirectoryReadErrorHandle());
            } else {
                fh.replaceIOHandle(new CustomFileChannel(filePath, options));
            }

            // Reserve the virtual descriptor immediately.  Handles can be
            // installed into a localized standard glob before fileno() is
            // queried; lazy allocation in that case can collide with a later
            // handle that does request its descriptor.
            fh.assignFileno();

            // Add the handle to the LRU cache
            addHandle(fh.ioHandle);

            // Truncate ordinary opens here. sysopen's exact flags are already
            // reflected in the channel options above.
            if ((sysopen && sysopenTruncate) || (!sysopen && ">".equals(mode))) {
                fh.ioHandle.truncate(0);
            }
            // Position at end of file for append mode
            if (">>".equals(mode) || "+>>".equals(mode)) {
                RuntimeScalar size = fh.ioHandle.tell();
                fh.ioHandle.seek(size.getLong()); // Move to end for appending
                if (fh.ioHandle instanceof CustomFileChannel cfc) {
                    cfc.setAppendMode(true);
                } else if (fh.ioHandle instanceof LayeredIOHandle layered && layered.getDelegate() instanceof CustomFileChannel cfc) {
                    cfc.setAppendMode(true);
                }
            }

            // Apply any I/O layers
            if (sysopen ? !fh.applySysopenLayers(mode) : !fh.applyOpenLayers(ioLayers, mode)) {
                return null;
            }

        } catch (IOException e) {
            handleIOException(e, "open failed");
            fh = null;
        } catch (java.nio.file.InvalidPathException e) {
            // Windows rejects characters such as `|` while constructing a
            // Path. Perl reports an ordinary open failure for these names.
            handleIOError(22); // EINVAL
            fh = null;
        }
        return fh;
    }

    public boolean applyOpenLayers(String ioLayers, String mode) {
        if (ioLayers == null || ioLayers.isEmpty()) {
            Map<String, String> hints = HintHashRegistry.getCurrentCallSiteHintHash();
            String key = mode != null && mode.contains(">") ? "open>" : "open<";
            String lexicalLayer = hints == null ? null : hints.get(key);
            // open.pm defaults are lexical compiler hints. An unrelated
            // package's use open must not leak through the process-global
            // ${^OPEN} compatibility scalar into this call site.
            // ":" asks binmode() for the platform default (:crlf on Windows,
            // :raw elsewhere) without consulting the legacy process-global
            // ${^OPEN} value.
            ioLayers = lexicalLayer == null || lexicalLayer.isEmpty()
                    ? commandLineDefaultLayer(mode) : lexicalLayer;
        }
        RuntimeScalar status = binmode(ioLayers);
        if (status.getBoolean()) {
            // PerlIO::via layers receive FILENO during open, before their first
            // READ or WRITE callback. Some layers initialize their lower stream
            // in this callback.
            if (containsViaLayer(ioLayers)) {
                // RuntimeIO.fileno() can return a registered virtual descriptor
                // before consulting the active PerlIO layers. Open-time layer
                // initialization must invoke the top layer's callback directly.
                ioHandle.fileno();
            }
            return true;
        }

        if (containsViaLayer(ioLayers)) {
            close();
            return false;
        }

        close();
        return false;
    }

    /** Mark a parser-created package DATA stream as owned by its package glob. */
    public void markPackageDataHandle() {
        packageDataHandle = true;
    }

    /** Preserve DATA ownership when cloning an inherited handle. */
    public void markPackageDataHandleIf(boolean value) {
        if (value) packageDataHandle = true;
    }

    /** True when DESTROY must leave this package-owned DATA stream open. */
    public boolean isPackageDataHandle() {
        return packageDataHandle;
    }

    /** Apply lexical {@code use open} hints to sysopen, otherwise stay raw. */
    public boolean applySysopenLayers(String mode) {
        Map<String, String> hints = HintHashRegistry.getCurrentCallSiteHintHash();
        String key = mode != null && mode.contains(">") ? "open>" : "open<";
        String lexicalLayer = hints == null ? null : hints.get(key);
        return applyOpenLayers(
                lexicalLayer == null || lexicalLayer.isEmpty() ? ":raw" : lexicalLayer,
                mode);
    }

    private static boolean containsViaLayer(String ioLayers) {
        return ioLayers != null && ioLayers.contains("via(");
    }

    /**
     * Opens an in-memory file backed by a scalar reference.
     *
     * <p>This allows treating a string variable as a file:
     * <pre>
     * my $data = "";
     * open(my $fh, ">", \$data);
     * print $fh "Hello";  # $data now contains "Hello"
     * </pre>
     *
     * @param scalarRef a reference to a scalar that will back the file
     * @param mode      the file mode (">", "<", ">>")
     * @return RuntimeIO handle for the scalar-backed file, or null on error
     */
    public static RuntimeIO open(RuntimeScalar scalarRef, String mode) {
        mode = normalizeOpenMode(mode);
        RuntimeIO fh = new RuntimeIO();

        // Check if the argument is a scalar reference
        if (scalarRef.type != RuntimeScalarType.REFERENCE) {
            handleIOError("Not a SCALAR reference");
            return null;
        }

        // Get the referenced scalar
        RuntimeScalar targetScalar = (RuntimeScalar) scalarRef.value;

        // Parse I/O layers from mode string
        String ioLayers = "";
        int colonIndex = mode.indexOf(':');
        if (colonIndex != -1) {
            // Extract I/O layers from mode string
            ioLayers = mode.substring(colonIndex);
            mode = mode.substring(0, colonIndex);

            // If empty fileMode, default to read mode
            if (mode.isEmpty()) {
                mode = "<";
            }
        }

        // Handle different modes
        if (mode.equals(">") || mode.equals(">>") || mode.equals("+<") || mode.equals("+>")) {
            // Check if the scalar is read-only before attempting write operations
            try {
                if (mode.equals(">") || mode.equals("+>")) {
                    // Truncate for write mode - this will throw if read-only
                    // Match Perl behavior: if scalar was undef, keep it undef;
                    // if it was defined, truncate to empty string
                    if (targetScalar.getDefinedBoolean()) {
                        targetScalar.set("");
                    } else {
                        // Still need to check read-only for undef scalars
                        targetScalar.set(new RuntimeScalar());
                    }
                } else if (mode.equals("+<")) {
                    // Opening a read/write scalar handle reads the referent but
                    // does not modify it. A read-only referent is valid here;
                    // later writes through the handle still use scalar.set().
                    // Tied scalars retain Perl's open-time FETCH/STORE magic.
                    String value = targetScalar.toString();
                    if (targetScalar instanceof TiedVariableBase
                            || targetScalar.value instanceof TiedVariableBase) {
                        targetScalar.set(value);
                    }
                }
            } catch (RuntimeException e) {
                if (e.getMessage() != null && e.getMessage().contains("Modification of a read-only value attempted")) {
                    // Handle read-only scalar gracefully
                    // Set $! to EACCES (13) - Permission denied
                    GlobalVariable.getGlobalVariable("main::!").set(13);
                    // A scalar handle write is in the lexical "layer"
                    // warning category.  Honour both dynamic $^W and the
                    // compile-time warning bit used by `use warnings 'layer'`.
                    // $^W is stored as main::W (W is ASCII 87, so 87 - 'A' + 1 = 23).
                    WarnDie.warnWithCategory(new RuntimeScalar("Modification of a read-only value attempted"),
                            new RuntimeScalar(""), "layer");
                    return null;
                }
                throw e; // Re-throw if it's a different error
            }
        } else if (mode.equals("<")) {
            // Opening PerlIO::scalar reads a magical referent once, even when
            // no subsequent read is issued.  This also establishes the normal
            // tied-scalar FETCH side effect without warning for an undef value.
            targetScalar.toString();
        }

        // Avoid a second FETCH for tied scalar referents.  Plain scalar
        // values are directly available here; tied values are validated by
        // ScalarBackedIO at their actual read/write operation.
        if (targetScalar.value instanceof String value
                && !ScalarBackedIO.isByteMappable(value)) {
            ScalarBackedIO.reportNonByteScalar();
            return null;
        }

        // Create ScalarBackedIO
        ScalarBackedIO scalarIO = new ScalarBackedIO(targetScalar);

        if (mode.equals(">>")) {
            // Enable append mode - writes always go to the end
            scalarIO.setAppendMode(true);
        }

        fh.replaceIOHandle(scalarIO);
        addHandle(fh.ioHandle);

        // PerlIO::scalar is not a real OS file descriptor, so a plain scalar
        // open should not inherit the platform text layer such as Windows :crlf.
        if (!ioLayers.isEmpty()) {
            if (!fh.applyOpenLayers(ioLayers, mode)) {
                return null;
            }
        }

        return fh;
    }

    /**
     * Opens a pipe with a specific mode and optional I/O layers.
     *
     * @param runtimeList the mode string, optionally including I/O layers, followed by an external command and optional parameters
     * @return RuntimeIO handle for the opened file, or null on error
     */
    public static RuntimeIO openPipe(RuntimeList runtimeList) {
        RuntimeIO fh = new RuntimeIO();
        try {
            List<String> strings = new ArrayList<>();
            for (RuntimeBase entity : runtimeList.elements) {
                strings.add(entity.toString());
            }
            String arg = strings.getFirst();
            String mode = null;
            String ioLayers = "";
            boolean noShell = false;  // Flag to bypass shell interpretation

            if (strings.size() > 1) {
                if (arg.startsWith("|-")) {
                    mode = ">";
                    arg = arg.substring(2);
                } else if (arg.startsWith("-|")) {
                    mode = "<";
                    arg = arg.substring(2);
                }

                // Check if mode contains IO layers (indicated by ':')
                int colonIndex = arg.indexOf(':');
                if (colonIndex == 0) {
                    // Extract I/O layers from mode string
                    ioLayers = arg;
                    arg = "";
                }
            } else if (strings.size() == 1) {
                if (arg.startsWith("|")) {
                    mode = ">";
                    arg = arg.substring(1);
                } else if (arg.endsWith("|")) {
                    mode = "<";
                    arg = arg.substring(0, arg.length() - 1);
                }
            }

            // Check for :noshell layer - bypasses shell for single-arg pipe open
            // Usage: open($fh, "-|:noshell", $cmd) to execute $cmd literally without shell
            if (ioLayers.contains(":noshell")) {
                noShell = true;
                ioLayers = ioLayers.replace(":noshell", "");
            }

            if (arg.isEmpty()) {
                strings.removeFirst();
            } else {
                strings.set(0, arg);
            }

            // System.out.println("open pipe: mode=" + mode + " cmd=" + strings + " layers=" + ioLayers + " noShell=" + noShell);

            if (">".equals(mode)) {
                // When noShell is true, always use list constructor to bypass shell
                if (strings.size() == 1 && !noShell) {
                    fh.replaceIOHandle(new PipeOutputChannel(strings.getFirst()));
                } else {
                    fh.replaceIOHandle(new PipeOutputChannel(strings));
                }
            } else if ("<".equals(mode)) {
                // When noShell is true, always use list constructor to bypass shell
                if (strings.size() == 1 && !noShell) {
                    fh.replaceIOHandle(new PipeInputChannel(strings.getFirst()));
                } else {
                    fh.replaceIOHandle(new PipeInputChannel(strings));
                }
            } else {
                handleIOError("open failed: invalid mode for pipe");
                return null;
            }

            // Fileno is assigned lazily when fileno() is called

            // Add the handle to the LRU cache
            addHandle(fh.ioHandle);

            // Apply any I/O layers (excluding the already-processed :noshell)
            if (!ioLayers.isEmpty()) {
                if (!fh.applyOpenLayers(ioLayers, mode)) {
                    return null;
                }
            }
        } catch (IOException e) {
            handleIOException(e, "open failed");
            if (e instanceof PipeStartException failure) {
                RuntimeScalar error = getGlobalVariable("main::!");
                int errno = error.getInt();
                try {
                    WarnDie.warnPipeExecFailure(failure.executable(), error.toString());
                } finally {
                    handleIOError(errno);
                }
            }
            fh = null;
        }
        return fh;
    }

    /**
     * Re-executes the current PerlOnJava invocation to emulate a no-command
     * {@code open FH, "-|"} or {@code open FH, "|-"}. The child suppresses
     * replayed output until it reaches the selected open occurrence.
     */
    public static RuntimeIO openForkPipe(String mode, int occurrence) {
        RuntimeIO fh = new RuntimeIO();
        try {
            Map<String, String> marker = Map.of(
                    org.perlonjava.runtime.ForkOpenState.REPLAY_ENV,
                    occurrence + ":" + ProcessHandle.current().pid());
            List<String> invocation = org.perlonjava.runtime.ForkOpenState.currentInvocation();
            if ("-|".equals(mode)) {
                fh.replaceIOHandle(new PipeInputChannel(invocation, marker));
            } else {
                fh.replaceIOHandle(new PipeOutputChannel(invocation, marker));
            }
            addHandle(fh.ioHandle);
            return fh;
        } catch (IOException | RuntimeException e) {
            handleIOError("fork-open failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Converts a filename to a Path object relative to the current directory.
     *
     * @param fileName the filename to convert
     * @return Path object for the file
     */
    public static Path resolvePath(String fileName) {
        return resolvePath(fileName, "path");
    }

    public static Path resolvePath(String fileName, String opName) {
        String sanitized = sanitizePathname(opName, fileName);
        if (sanitized == null) {
            return null;
        }

        Path path = Paths.get(sanitized);

        // If the path is already absolute, return it as-is
        if (path.isAbsolute()) {
            return path.toAbsolutePath();
        }

        // For relative paths, resolve against current directory
        return Paths.get(RuntimeEnvironment.currentDirectory()).resolve(sanitized).toAbsolutePath();
    }

    /**
     * Flushes stdout and stderr if they have pending output.
     * This is typically called before operations that might block,
     * ensuring prompts are displayed.
     */
    public static void flushFileHandles() {
        // Flush stdout and stderr before sleep, in case we are displaying a prompt
        if (getStdout().needFlush) {
            getStdout().flush();
        }
        if (getStderr().needFlush) {
            getStderr().flush();
        }
    }

    /**
     * Adds a handle to the LRU cache of open handles.
     *
     * @param handle the IOHandle to cache
     */
    public static void addHandle(IOHandle handle) {
        Map<IOHandle, Boolean> handles = openHandles();
        synchronized (handles) {
            handles.put(handle, Boolean.TRUE);
        }
    }

    /**
     * Removes a handle from the LRU cache.
     *
     * @param handle the IOHandle to remove
     */
    public static void removeHandle(IOHandle handle) {
        Map<IOHandle, Boolean> handles = openHandles();
        synchronized (handles) {
            handles.remove(handle);
        }
    }

    /**
     * Flushes all open file handles.
     * This ensures all buffered data is written without closing files.
     */
    public static void flushAllHandles() {
        Map<IOHandle, Boolean> handles = openHandles();
        synchronized (handles) {
            for (IOHandle handle : handles.keySet()) {
                handle.flush();
            }
        }
        flushFileHandles();
    }

    /**
     * Closes all open file handles.
     * This is typically called during program shutdown.
     */
    public static void closeAllHandles() {
        flushAllHandles();
        Map<IOHandle, Boolean> handles = openHandles();
        synchronized (handles) {
            for (IOHandle handle : handles.keySet()) {
                try {
                    handle.close();
                    handle = new ClosedIOHandle();
                } catch (Exception e) {
                    // Handle exception if needed
                }
            }
            handles.clear(); // Clear the cache after closing all handles
        }
    }

    /**
     * Extracts a RuntimeIO from various Perl scalar types.
     *
     * <p>This method handles several common filehandle representations:
     * <ul>
     *   <li>Direct I/O handles (RuntimeIO stored directly in the scalar)</li>
     *   <li>Glob references (\*STDOUT) - dereferences to get the glob's IO slot</li>
     *   <li>Globs (*STDOUT) - accesses the glob's IO slot directly</li>
     *   <li>Symbolic names ("STDOUT") - looks up the global handle by name</li>
     * </ul>
     *
     * <p><b>IMPORTANT for detached glob copies:</b> When a glob is captured via
     * {@code do { local *FH; *FH }}, the returned glob is a "detached copy" created
     * by {@link RuntimeGlob#createDetachedCopy()}. This copy has its own IO slot
     * that is independent of the global *FH after the local scope ends. This method
     * must extract the IO from the detached copy's own IO slot, NOT from the global
     * handle looked up by name. The fallback lookup by globName (lines 820-828) should
     * only be used when the glob's own IO slot is genuinely null/empty, not just
     * because it contains an empty RuntimeScalar.
     *
     * @param runtimeScalar the scalar containing or referencing an I/O handle
     * @return the extracted RuntimeIO, or null if no IO handle found
     */
    public static RuntimeIO getRuntimeIO(RuntimeScalar runtimeScalar) {
        RuntimeIO fh = null;
        boolean ioDebug = System.getenv("JPERL_IO_DEBUG") != null;
        
        if (ioDebug) {
            System.err.println("[JPERL_IO_DEBUG] getRuntimeIO ENTRY: type=" + runtimeScalar.type +
                " valueClass=" + (runtimeScalar.value != null ? runtimeScalar.value.getClass().getSimpleName() : "null") +
                " valueId=" + (runtimeScalar.value != null ? System.identityHashCode(runtimeScalar.value) : 0));
            System.err.flush();
        }
        
        // Handle: my $fh2 = \*STDOUT;
        // Handle: my $fh = *STDOUT;

        // If this is a tied scalar, fetch the underlying value first
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR) {
            // Check if this is a tied filehandle (TieHandle) or a regular tied scalar
            if (runtimeScalar.value instanceof TieHandle tieHandle) {
                // For tied filehandles, return the TieHandle directly
                return tieHandle;
            } else if (runtimeScalar.value instanceof TiedVariableBase) {
                // For regular tied scalars, call tiedFetch()
                runtimeScalar = runtimeScalar.tiedFetch();
            } else {
                // Unknown type, return null
                return null;
            }
        }

        if (runtimeScalar.type == RuntimeScalarType.REFERENCE
                && runtimeScalar.value instanceof RuntimeScalar inner) {
            while (inner.type == RuntimeScalarType.READONLY_SCALAR) {
                inner = (RuntimeScalar) inner.value;
            }
            if (inner.type == RuntimeScalarType.GLOB
                    || inner.type == RuntimeScalarType.GLOBREFERENCE) {
                runtimeScalar = inner;
            }
        }

        if (runtimeScalar.isString()) {
            String name = runtimeScalar.toString();
            String packageName = "main";  // XXX TODO: get the current package name
            if (name.equals("STDOUT") || name.equals("STDERR") || name.equals("STDIN")) {
                packageName = "main";
            }

            // Normalize the name to include the package qualifier
            // This converts "HANDLE" to "Package::HANDLE" format
            name = NameNormalizer.normalizeVariableName(name, packageName);
            runtimeScalar = GlobalVariable.getGlobalIO(name);
        }

        if (runtimeScalar.value instanceof RuntimeGlob runtimeGlob) {
            RuntimeScalar ioScalar = runtimeGlob.getIO();
            if (ioDebug) {
                System.err.println("[JPERL_IO_DEBUG] getRuntimeIO: glob=" + runtimeGlob.globName +
                    " globId=" + System.identityHashCode(runtimeGlob) +
                    " ioScalar=" + (ioScalar != null ? ioScalar.type + "/" + System.identityHashCode(ioScalar) : "null") +
                    " ioValue=" + (ioScalar != null ? (ioScalar.value != null ? ioScalar.value.getClass().getSimpleName() + "/" + System.identityHashCode(ioScalar.value) : "null") : "N/A"));
                System.err.flush();
            }
            if (ioScalar != null) {
                fh = ioScalar.getRuntimeIO();
            }
            // If the glob's IO part is null, try to look up the global handle by name.
            // IMPORTANT: This fallback should only be used when the detached copy's own
            // IO slot genuinely has no IO handle. For the `do { local *FH; *FH }` pattern,
            // the detached copy's IO slot IS the correct place to look.
            if (fh == null && runtimeGlob.globName != null) {
                if (ioDebug) {
                    System.err.println("[JPERL_IO_DEBUG] getRuntimeIO: fallback lookup for " + runtimeGlob.globName);
                    System.err.flush();
                }
                RuntimeGlob globalGlob = GlobalVariable.getExistingGlobalIO(runtimeGlob.globName);
                if (globalGlob != null) {
                    RuntimeScalar globalIoScalar = globalGlob.getIO();
                    if (globalIoScalar != null) {
                        fh = globalIoScalar.getRuntimeIO();
                    }
                }
            }
        } else if (runtimeScalar.value instanceof RuntimeIO runtimeIO) {
            WeakReference<TieHandle> aliasReference = tiedAliases.get(runtimeIO);
            TieHandle alias = aliasReference == null ? null : aliasReference.get();
            if (alias != null) {
                return alias;
            }
            // Symbol::geniosym may create an unnamed PVIO wrapper.  Preserve
            // its alias to the source glob without introducing a strong cycle.
            RuntimeGlob owner = runtimeIO.ownerGlob == null ? null : runtimeIO.ownerGlob.get();
            if (owner != null && owner.IO != null
                    && owner.IO.value instanceof TieHandle tieHandle) {
                return tieHandle;
            }
            // Symbol::geniosym can expose a second PVIO wrapper for the same
            // named glob.  That wrapper has its own Java identity, but Perl
            // still requires operations on it to observe a tie on the glob.
            if (runtimeIO.globName != null) {
                RuntimeGlob glob = GlobalVariable.getExistingGlobalIO(runtimeIO.globName);
                if (glob != null && glob.IO != null
                        && glob.IO.value instanceof TieHandle tieHandle) {
                    return tieHandle;
                }
            }
            // Direct I/O handle
            if (ioDebug) {
                System.err.println("[JPERL_IO_DEBUG] getRuntimeIO: found direct RuntimeIO id=" + System.identityHashCode(runtimeIO));
                System.err.flush();
            }
            fh = runtimeIO;
        }

        if (ioDebug) {
            System.err.println("[JPERL_IO_DEBUG] getRuntimeIO EXIT: fh=" + (fh != null ? System.identityHashCode(fh) : "null"));
            System.err.flush();
        }

        if (fh == null) {
            // Check if object is eligible for overloading `*{}`
            int blessId = RuntimeScalarType.blessedId(runtimeScalar);
            if (blessId != 0) {
                // Prepare overload context and check if object is eligible for overloading
                OverloadContext ctx = OverloadContext.prepare(blessId);
                if (ctx != null) {
                    // Try overload method
                    RuntimeScalar result = ctx.tryOverload("(*{}", new RuntimeArray(runtimeScalar));
                    // If the subroutine returns the object itself then it will not be called again
                    if (result != null && result.value.hashCode() != runtimeScalar.value.hashCode()) {
                        return getRuntimeIO(result);
                    }
                }
            }
        }

        return fh;
    }

    /**
     * Helper method to convert a Path to a File, resolving relative paths first.
     */
    public static File resolveFile(String pathString) {
        Path path = resolvePath(pathString, "path");
        return path != null ? path.toFile() : null;
    }

    public static File resolveFile(String pathString, String opName) {
        Path path = resolvePath(pathString, opName);
        return path != null ? path.toFile() : null;
    }

    public static String sanitizePathname(String opName, String fileName) {
        if (fileName == null) {
            return null;
        }

        String s = fileName;
        while (!s.isEmpty() && s.charAt(s.length() - 1) == '\0') {
            s = s.substring(0, s.length() - 1);
        }
        if (s.indexOf('\0') >= 0) {
            // Check both compile-time and runtime warning suppression
            if (Warnings.warningManager.isWarningEnabled("syscalls") 
                    && !WarningFlags.isWarningSuppressedAtRuntime("syscalls")) {
                String display = fileName.replace("\0", "\\0");
                String message = opName.startsWith("@INC entry ")
                        ? "Invalid \\0 character in " + opName + ": " + display
                        : "Invalid \\0 character in pathname for " + opName + ": " + display;
                WarnDie.warn(
                        new RuntimeScalar(message),
                        new RuntimeScalar("")
                );
            }
            // Perl rejects an embedded NUL before calling the OS.  Its file
            // operation contract still exposes ENOENT for the failed pathname
            // (including when several invalid names are supplied).
            getGlobalVariable("main::!").set(2);
            return null;
        }
        return s;
    }

    public static String sanitizeGlobPattern(String pattern) {
        if (pattern == null) {
            return null;
        }

        String s = pattern;
        while (!s.isEmpty() && s.charAt(s.length() - 1) == '\0') {
            s = s.substring(0, s.length() - 1);
        }
        if (s.indexOf('\0') >= 0) {
            // Check both compile-time and runtime warning suppression
            if (Warnings.warningManager.isWarningEnabled("syscalls")
                    && !WarningFlags.isWarningSuppressedAtRuntime("syscalls")) {
                String display = pattern.replace("\0", "\\0");
                WarnDie.warn(
                        new RuntimeScalar("Invalid \\0 character in pattern for glob: " + display),
                        new RuntimeScalar("")
                );
            }
            getGlobalVariable("main::!").set(2);
            return null;
        }
        return s;
    }

    /**
     * Duplicates a filehandle for <& and >& operations.
     *
     * @param sourceHandle the source filehandle to duplicate
     * @param mode         the duplication mode ("<&" for read, ">&" for write)
     * @return RuntimeIO handle that shares the same underlying resource, or null on error
     */
    public static RuntimeIO duplicateHandle(RuntimeIO sourceHandle, String mode) {
        if (sourceHandle == null || sourceHandle.ioHandle == null) {
            handleIOError("Cannot duplicate invalid filehandle");
            return null;
        }

        // For now, return the original handle directly to avoid sharing issues
        // This is a simplified implementation - in a full implementation,
        // we would create a proper duplicate that shares the underlying file descriptor
        // but has separate buffering and close semantics
        return sourceHandle;
    }

    public long getPid() {
        Process p = null;
        if (ioHandle instanceof PipeInputChannel pic) {
            p = pic.getProcess();
        } else if (ioHandle instanceof PipeOutputChannel poc) {
            p = poc.getProcess();
        }
        if (p != null) {
            registerChildProcess(p);
            return p.pid();
        }
        return -1;
    }

    /**
     * Sets or changes the I/O layers for this handle.
     *
     * <p>If no layers are specified, checks the ${^OPEN} variable for defaults.
     * On Windows, defaults to :crlf, otherwise :raw.
     * Layers can be stacked, e.g., ":utf8:crlf".
     *
     * @param ioLayer the layer specification (e.g., ":utf8", ":crlf", ":raw")
     */
    public RuntimeScalar binmode(String ioLayer) {
        if (ioHandle == null || ioHandle instanceof ClosedIOHandle) {
            getGlobalVariable("main::!").set(9);
            return scalarFalse;
        }
        if (ioLayer.isEmpty()) {
            // No layers specified, check ${^OPEN} for default layers
            ioLayer = getGlobalVariable(GlobalContext.OPEN).toString();
        }
        if (ioLayer.isEmpty() || ioLayer.equals(":")) {
            // If only ":" is specified, use OS default
            if (SystemUtils.osIsWindows()) {
                ioLayer = ":crlf";
            } else {
                ioLayer = ":raw";
            }
        }

        // PerlIO :pop modifies the current stack in place.  The ordinary
        // binmode path below intentionally unwraps and rebuilds the stack,
        // which would discard the stack before :pop can remove its top layer.
        if (ioLayer.trim().equals(":pop") || ioLayer.trim().equals("pop")) {
            if (ioHandle instanceof LayeredIOHandle layered) {
                return layered.binmode(ioLayer);
            }
            return scalarTrue;
        }

        // PerlIO::via callbacks receive a borrowed view of the layer stack
        // below them. If a callback changes that view's layers (File::BOM
        // does this after detecting a BOM), replace the borrowed delegate's
        // stack in place. Wrapping the BorrowedIOHandle in another
        // LayeredIOHandle would leave the old decoder underneath the new one.
        if (ioHandle instanceof BorrowedIOHandle borrowed
                && borrowed.getDelegate() instanceof LayeredIOHandle borrowedLayers) {
            return borrowedLayers.binmode(ioLayer);
        }

        // Unwrap all layers to get to the base handle
        IOHandle originalHandle = ioHandle;
        IOHandle baseHandle = ioHandle;
        while (baseHandle instanceof LayeredIOHandle) {
            baseHandle = ((LayeredIOHandle) baseHandle).getDelegate();
        }

        // Special handling for :raw mode - just use the base handle directly
        if (ioLayer.equals(":raw") || ioLayer.equals(":bytes") || ioLayer.equals(":unix")) {
            if (originalHandle instanceof LayeredIOHandle layered) {
                layered.popAllLayers();
            }
            replaceIOHandle(baseHandle);
            return scalarTrue;
        }

        // For other modes, wrap the IOHandle and set the ioLayer
        LayeredIOHandle wrappedHandle = new LayeredIOHandle(baseHandle);
        RuntimeScalar status = wrappedHandle.binmode(ioLayer);
        if (!status.getBoolean()) {
            return status;
        }
        if (originalHandle instanceof LayeredIOHandle layered) {
            layered.popAllLayers();
        }
        replaceIOHandle(wrappedHandle);
        return scalarTrue;
    }

    /**
     * Converts a Perl-style mode string to Java NIO options.
     *
     * @param mode the Perl mode string
     * @return set of StandardOpenOption for the mode
     * @throws PerlCompilerException if the mode is not supported
     */
    private Set<StandardOpenOption> convertMode(String mode) {
        // Handle duplication modes - these are handled separately in open()
        if (mode.equals("<&") || mode.equals(">&") || mode.equals("+<&") ||
                mode.equals("<&=") || mode.equals(">&=") || mode.equals("+<&=")) {
            // Return read-write mode for dup operations
            return new HashSet<>(MODE_OPTIONS.get("+<"));
        }

        Set<StandardOpenOption> options = MODE_OPTIONS.get(mode);
        if (options == null) {
            throw new PerlCompilerException("Unknown open() mode '" + mode + "'");
        }
        return new HashSet<>(options);
    }

    /**
     * Returns a string representation of this I/O handle.
     * Format: globName if known (e.g., "main::STDOUT"), otherwise GLOB(0xHASHCODE)
     *
     * @return string representation
     */
    public String toString() {
        if (globName != null) {
            return globName;
        }
        return "GLOB(0x" + this.hashCode() + ")";
    }

    /**
     * Returns a string representation of an I/O reference.
     * Format: IO(0xHASHCODE)
     *
     * @return string representation of the reference
     */
    public String toStringRef() {
        // XXX TODO IO reference can be blessed
        // return (blessId == 0
        //         ? ref
        //         : NameNormalizer.getBlessStr(blessId) + "=" + ref);

        String className = isStandardHandle() ? "IO::File=" : "";
        return className + "IO(0x" + this.hashCode() + ")";
    }

    /** Perl's standard filehandles are IO::File objects; other handles are IO::Handle. */
    public boolean isStandardHandle() {
        return globName != null && (globName.equals("main::STDIN")
                || globName.equals("main::STDOUT") || globName.equals("main::STDERR"));
    }

    public String perlReferenceClassName() {
        return isStandardHandle() ? "IO::File" : "IO::Handle";
    }

    /**
     * Gets the numeric value of this I/O reference.
     *
     * @return the hash code as an integer
     */
    public int getIntRef() {
        return this.hashCode();
    }

    /**
     * Gets the numeric value of this I/O reference as a double.
     *
     * @return the hash code as a double
     */
    public double getDoubleRef() {
        return this.hashCode();
    }

    /**
     * Gets the boolean value of this I/O reference.
     * I/O handles are always true in boolean context.
     *
     * @return true
     */
    public boolean getBooleanRef() {
        return true;
    }

    /**
     * Closes this I/O handle.
     * Removes from cache, flushes buffers, and releases resources.
     * <p>
     * For borrowed handles (parsimonious dup), only detaches from the ioHandle
     * without flushing or closing it — the owning handle will handle cleanup.
     *
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar close() {
        if (ioHandle == null || ioHandle instanceof ClosedIOHandle) {
            getGlobalVariable("main::!").set(9);
            return scalarFalse;
        }
        removeHandle(ioHandle);
        unregisterFileno();
        ioHandle.flush();
        ioHandle.clearUngetBuffer();
        RuntimeScalar ret = ioHandle.close();
        if (ioError) {
            return scalarFalse;
        }
        replaceIOHandle(new ClosedIOHandle());
        explicitlyClosed = true;
        // Reset line number to 0 on close, matching Perl 5 behavior.
        // This ensures $. becomes 0 and error messages don't include
        // stale filehandle context after close.
        currentLineNumber = 0;
        currentChunkNumber = 0;
        if (getLastReadlineHandle() == this) {
            setLastReadlineHandle(null);
            lastReadlineHandleCloseEpoch.set(getLastReadlineHandleCloseEpoch() + 1);
        }
        return ret;
    }

    /**
     * Checks if this handle has reached end-of-file.
     * Updates the last accessed handle.
     *
     * @return RuntimeScalar with true if at EOF
     */
    public RuntimeScalar eof() {
        setLastAccessedHandle(this);
        return ioHandle.eof();
    }

    /**
     * Gets the current position in the file.
     * Updates the last accessed handle.
     *
     * @return RuntimeScalar with the current position
     */
    public RuntimeScalar tell() {
        setLastAccessedHandle(this);
        RuntimeScalar position = ioHandle.tell();
        int pending = ioHandle.pendingPushbackBytes();
        if (pending == 0 || !position.getDefinedBoolean() || position.getLong() < 0) {
            return position;
        }
        return new RuntimeScalar(position.getLong() - pending);
    }

    /**
     * Seeks to a new position in the file.
     * Updates the last accessed handle.
     *
     * @param pos the position to seek to
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar seek(long pos) {
        return seek(pos, IOHandle.SEEK_SET);
    }

    public RuntimeScalar seek(long pos, int whence) {
        setLastAccessedHandle(this);
        slurpReadAttempted = false;
        long offset = whence == IOHandle.SEEK_CUR ? pos - ioHandle.pendingPushbackBytes() : pos;
        RuntimeScalar result = ioHandle.seek(offset, whence);
        if (result.getBoolean()) {
            ioHandle.clearUngetBuffer();
        }
        return result;
    }

    /**
     * Flushes any buffered output.
     * Clears the needFlush flag.
     *
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar flush() {
        needFlush = false;
        return ioHandle.flush();
    }

    public boolean isAutoFlush() {
        return autoFlush;
    }

    public void setAutoFlush(boolean autoFlush) {
        this.autoFlush = autoFlush;
        if (autoFlush) {
            flush();
        }
    }

    /**
     * Writes data to this handle.
     * Sets the needFlush flag.
     *
     * @param data the string data to write
     * @return RuntimeScalar indicating success/failure or bytes written
     */
    public RuntimeScalar write(String data) {
        return write(data, true);
    }

    /** CLI diagnostics are host output, not a Perl print operation. */
    public RuntimeScalar writeDiagnostic(String data) {
        return write(data, false);
    }

    private RuntimeScalar write(String data, boolean perlPrint) {
        needFlush = true;
        RuntimeIO previousHandle = getLastWrittenHandle();
        // STDERR writes must not drain redirected STDOUT when both descriptors share a pipe.
        boolean stdoutBeforeStderr = previousHandle == getStdout() && this == getStderr();
        if (!stdoutBeforeStderr && previousHandle != null &&
                previousHandle != this && previousHandle.needFlush &&
                previousHandle.ioHandle != this.ioHandle) {
            previousHandle.flush();
        }
        setLastWrittenHandle(this);

        // When no encoding layer is active, check for wide characters (> 0xFF).
        // Perl 5 warns and outputs UTF-8 encoding of the entire string in this case.
        if (isByteMode()) {
            boolean hasWide = false;
            for (int i = 0; i < data.length(); i++) {
                if (data.charAt(i) > 0xFF) {
                    hasWide = true;
                    break;
                }
            }
            if (hasWide) {
                if (perlPrint) WarnDie.warnWithCategoryByDefault(
                        new RuntimeScalar("Wide character in print"),
                        new RuntimeScalar(""),
                        "utf8");
                // Encode as UTF-8, where each byte becomes a char (matching Perl 5 behavior)
                byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                StringBuilder sb = new StringBuilder(bytes.length);
                for (byte b : bytes) {
                    sb.append((char) (b & 0xFF));
                }
                data = sb.toString();
            }
        }

        RuntimeScalar result = ioHandle.write(data);
        if (System.getenv("JPERL_IO_DEBUG") != null) {
            if (("main::STDOUT".equals(globName) || "main::STDERR".equals(globName)) &&
                    (ioHandle instanceof ClosedIOHandle || !result.getDefinedBoolean())) {
                System.err.println("[JPERL_IO_DEBUG] write failed: glob=" + globName +
                        " ioHandle=" + (ioHandle == null ? "null" : ioHandle.getClass().getName()) +
                        " defined=" + result.getDefinedBoolean() +
                        " errno=" + getGlobalVariable("main::!"));
                System.err.flush();
            }
        }
        if (autoFlush) {
            ioHandle.flush();
        }
        return result;
    }

    /**
     * Gets the file descriptor number for this handle.
     * <p>
     * Resolution order:
     * <ol>
     *   <li>Check the fileno registry (for handles that already have an assigned fd)</li>
     *   <li>Ask the ioHandle for its native fd (StandardIO returns 0/1/2)</li>
     *   <li>For file channels and pipes, lazily assign a registry fd on first call —
     *       this avoids consuming fd numbers for handles whose fileno is never queried</li>
     * </ol>
     * <p>
     * The lazy assignment strategy is important for modules like Capture::Tiny
     * that open many temporary file handles but only need fileno() on a few.
     *
     * @return RuntimeScalar with the file descriptor number, or undef if not available
     */
    public RuntimeScalar fileno() {
        // Check registry first — already-assigned handles
        int fd = getAssignedFileno();
        if (fd >= 0) {
            return new RuntimeScalar(fd);
        }
        if (ioHandle == null) {
            return RuntimeScalarCache.scalarUndef;
        }
        // Try the native fileno first (StandardIO returns 0/1/2)
        RuntimeScalar nativeFd = ioHandle.fileno();
        if (nativeFd.getDefinedBoolean()) {
            return nativeFd;
        }
        // For file channels, pipes, and process handles, lazily assign a registry fileno
        if (ioHandle instanceof CustomFileChannel
                || ioHandle instanceof PipeInputChannel
                || ioHandle instanceof PipeOutputChannel
                || ioHandle instanceof InternalPipeHandle
                || ioHandle instanceof LayeredIOHandle
                || ioHandle instanceof BorrowedIOHandle
                || ioHandle instanceof SharedTransportIOHandle
                || ioHandle instanceof SocketIO
                || ioHandle instanceof ProcessInputHandle
                || ioHandle instanceof ProcessOutputHandle) {
            fd = assignFileno();
            return new RuntimeScalar(fd);
        }
        return RuntimeScalarCache.scalarUndef;
    }

    /**
     * Binds this socket to a local address and port.
     * Only valid for socket handles.
     *
     * @param address the local address to bind to
     * @param port    the local port to bind to
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar bind(String address, int port) {
        return ioHandle.bind(address, port);
    }

    /**
     * Connects this socket to a remote address and port.
     * Only valid for socket handles.
     *
     * @param address the remote address to connect to
     * @param port    the remote port to connect to
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar connect(String address, int port) {
        return ioHandle.connect(address, port);
    }

    /**
     * Configures this socket to listen for incoming connections.
     * Only valid for socket handles.
     *
     * @param backlog the maximum number of pending connections
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar listen(int backlog) {
        return ioHandle.listen(backlog);
    }

    /**
     * Accepts an incoming connection on this socket.
     * Only valid for socket handles in listening mode.
     *
     * @return RuntimeScalar containing the new socket handle, or false on error
     */
    public RuntimeScalar accept() {
        return ioHandle.accept();
    }

    /**
     * Truncates the file to the specified length.
     * Only valid for file handles.
     *
     * @param length the new length of the file
     * @return RuntimeScalar indicating success/failure
     */
    public RuntimeScalar truncate(long length) {
        return ioHandle.truncate(length);
    }

    /**
     * Gets the local socket address (getsockname equivalent).
     * Only valid for socket handles.
     *
     * @return RuntimeScalar containing packed sockaddr_in structure, or undef if not a socket
     */
    public RuntimeScalar getsockname() {
        SocketIO socket = getSocketHandle();
        if (socket != null) {
            return socket.getsockname();
        }
        if (ioHandle instanceof org.perlonjava.runtime.io.NativeSocketIOHandle nativeSocket) {
            return nativeSocket.getsockname();
        }
        return scalarUndef;
    }

    /**
     * Gets the remote socket address (getpeername equivalent).
     * Only valid for socket handles.
     *
     * @return RuntimeScalar containing packed sockaddr_in structure, or undef if not a socket
     */
    public RuntimeScalar getpeername() {
        SocketIO socket = getSocketHandle();
        if (socket != null) {
            return socket.getpeername();
        }
        IOHandle handle = ioHandle;
        while (handle instanceof LayeredIOHandle layered) {
            handle = layered.getDelegate();
        }
        if (handle instanceof org.perlonjava.runtime.io.NativeSocketIOHandle nativeSocket) {
            return nativeSocket.getpeername();
        }
        return scalarUndef;
    }

    /**
     * Finds the socket beneath filehandle aliases and I/O layers.
     * Parsimonious fdopen handles ({@code +<&=}) and duplicated descriptors
     * must retain socket identity for operations such as getsockname().
     */
    public SocketIO getSocketHandle() {
        IOHandle handle = ioHandle;
        while (handle != null) {
            if (handle instanceof SocketIO socket) {
                return socket;
            }
            if (handle instanceof BorrowedIOHandle borrowed) {
                handle = borrowed.getDelegate();
                continue;
            }
            if (handle instanceof DupIOHandle duplicate) {
                handle = duplicate.getDelegate();
                continue;
            }
            if (handle instanceof LayeredIOHandle layered) {
                handle = layered.getDelegate();
                continue;
            }
            if (handle instanceof SharedTransportIOHandle shared) {
                handle = shared.getDelegate();
                continue;
            }
            return null;
        }
        return null;
    }
}
