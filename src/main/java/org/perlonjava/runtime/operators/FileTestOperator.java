package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.io.*;
import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.runtimetypes.*;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.*;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeIO.resolvePath;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

/**
 * FileTestOperator class implements Perl-like file test operators in Java.
 * This class provides methods to perform various file tests similar to Perl's -X operators.
 * <p>
 * Implementation notes for Perl file test operators:
 * <p>
 * 1. -R, -W, -X, -O (for real uid/gid) are not implemented due to lack of
 * straightforward Java equivalents.
 * <p>
 * 2. -t (tty check) is implemented for open file handles through their
 * native or synthetic descriptor; path operands still return undef.
 * <p>
 * 3. -p, -S, -b, and -c are approximated using file names or paths, as Java
 * doesn't provide direct equivalents.
 * <p>
 * 4. -k (sticky bit) is approximated using the "others execute" permission,
 * as Java doesn't have a direct equivalent.
 * <p>
 * 5. -T and -B (text/binary check) are implemented using a heuristic similar
 * to Perl's approach.
 * <p>
 * 6. Time-based operators (-M, -A, -C) return the difference in days as a
 * floating-point number.
 */
public class FileTestOperator {
    public static final class State {
        final RuntimeScalar lastFileHandle = new RuntimeScalar();
        final RuntimeScalar lastOverloadedFileTestSubject = new RuntimeScalar();
        boolean hasLastOverloadedFileTestSubject;
        String lastFileTestOperator;
        boolean lastStatOk;
        int lastStatErrno;
        final RuntimeScalar lastStatArg = new RuntimeScalar();
        WeakReference<CustomFileChannel> lastStatFileChannel;
        boolean lastStatWasLstat;
        BasicFileAttributes lastBasicAttr;
        PosixFileAttributes lastPosixAttr;
        Stat.NativeStatFields lastNativeStatFields;
    }

    static State state() {
        return PerlRuntime.current().fileTestState;
    }

    static void updateLastStat(RuntimeScalar arg, boolean ok, int errno, boolean wasLstat) {
        State state = state();
        state.lastStatArg.set(snapshotStatArgument(arg));
        state.lastStatOk = ok;
        state.lastStatErrno = errno;
        state.lastStatFileChannel = null;
        state.lastStatWasLstat = wasLstat;
        state.lastNativeStatFields = null;
        state.hasLastOverloadedFileTestSubject = false;
        // Always reset BasicFileAttributes - they should only be set by statForFileTest
        // for real filesystem paths. JAR resources don't have BasicFileAttributes.
        state.lastBasicAttr = null;
        state.lastPosixAttr = null;
    }

    static void updateLastStat(RuntimeScalar arg, boolean ok, int errno) {
        updateLastStat(arg, ok, errno, false);
    }

    private static void updateLastJarStat(
            RuntimeScalar arg, boolean directory, long size) {
        updateLastStat(arg, true, 0);
        int mode = (directory ? 0040000 : 0100000) | 0444;
        state().lastNativeStatFields = new Stat.NativeStatFields(
                0, 0, mode, 1, 0, 0, 0, size, 0, 0, 0, 0, 0);
    }

    static RuntimeScalar snapshotStatArgument(RuntimeScalar arg) {
        if (arg.type == RuntimeScalarType.GLOB || arg.type == RuntimeScalarType.GLOBREFERENCE) {
            // Perl's cached stat buffer retains the result and the displayed
            // subject, not a new strong reference to the caller's glob. A
            // blessed glob must use its raw reference string so bookkeeping
            // cannot invoke user string overloads; ordinary filehandles keep
            // their normal name for later operations such as -T _.
            String subject = RuntimeScalarType.blessedId(arg) == 0
                    ? arg.toString() : arg.toStringRef();
            return new RuntimeScalar(subject);
        }
        return new RuntimeScalar(arg.toString());
    }

    private static boolean warningsEnabled() {
        return getGlobalVariable("main::" + Character.toString('W' - 'A' + 1)).getBoolean()
                || Warnings.warningManager.isWarningEnabled("all");
    }

    private static RuntimeScalar callerWhere() {
        RuntimeList caller = RuntimeCode.caller(new RuntimeList(RuntimeScalarCache.getScalarInt(0)), RuntimeContextType.LIST);
        if (caller.size() < 3) {
            return new RuntimeScalar(" at unknown line 0.\n");
        }
        String fileName = caller.elements.get(1).toString();
        int line = ((RuntimeScalar) caller.elements.get(2)).getInt();
        return new RuntimeScalar(" at " + fileName + " line " + line + ".\n");
    }

    private static String filehandleShortName(RuntimeScalar fileHandle) {
        String globName = null;
        if (fileHandle.value instanceof RuntimeGlob runtimeGlob) {
            globName = runtimeGlob.globName;
        } else if (fileHandle.value instanceof RuntimeIO runtimeIO) {
            globName = runtimeIO.globName;
        }
        if (globName == null) {
            return null;
        }
        int lastColon = globName.lastIndexOf("::");
        return lastColon >= 0 ? globName.substring(lastColon + 2) : globName;
    }

    private static void warnFilehandleL(RuntimeScalar fileHandle) {
        if (!warningsEnabled()) {
            return;
        }
        String name = isIORef(fileHandle) ? null : filehandleShortName(fileHandle);
        String msg = (name == null || name.isEmpty())
                ? "Use of -l on filehandle"
                : "Use of -l on filehandle " + name;
        WarnDie.warn(new RuntimeScalar(msg), callerWhere());
    }

    static boolean isIORef(RuntimeScalar fileHandle) {
        return (fileHandle.type == RuntimeScalarType.GLOB && fileHandle.value instanceof RuntimeIO)
                || (fileHandle.type == RuntimeScalarType.GLOBREFERENCE && fileHandle.value instanceof RuntimeIO)
                || fileHandle.value instanceof RuntimeIO
                || (fileHandle.type == RuntimeScalarType.REFERENCE
                && fileHandle.value instanceof RuntimeScalar inner && isIORef(inner));
    }

    private static boolean statForFileTest(RuntimeScalar arg, Path path, boolean lstat) {
        try {
            BasicFileAttributes basicAttr = lstat
                    ? Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    : Files.readAttributes(path, BasicFileAttributes.class);

            PosixFileAttributes posixAttr = null;
            try {
                posixAttr = lstat
                        ? Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        : Files.readAttributes(path, PosixFileAttributes.class);
            } catch (UnsupportedOperationException | IOException ignored) {
            }

            getGlobalVariable("main::!").set(0);
            updateLastStat(arg, true, 0, lstat);
            // Set attributes after updateLastStat (which resets them to null)
            State state = state();
            state.lastBasicAttr = basicAttr;
            state.lastPosixAttr = posixAttr;
            state.lastNativeStatFields = Stat.nativeStat(path.toString(), !lstat);
            return true;
        } catch (NoSuchFileException e) {
            getGlobalVariable("main::!").set(2);
            updateLastStat(arg, false, 2, lstat);
            return false;
        } catch (IOException | UnsupportedOperationException e) {
            getGlobalVariable("main::!").set(5);
            updateLastStat(arg, false, 5, lstat);
            return false;
        }
    }

    private static RuntimeScalar fileTestFromLastStat(String operator) {
        State state = state();
        if (!state.lastStatOk) {
            if (operator.equals("-T") || operator.equals("-B")) {
                getGlobalVariable("main::!").set(state.lastStatErrno != 0 ? state.lastStatErrno : 2);
                return scalarUndef;
            }
            getGlobalVariable("main::!").set(9);
            return scalarUndef;
        }

        if (operator.equals("-l") && !state.lastStatWasLstat) {
            throw new PerlCompilerException("The stat preceding -l _ wasn't an lstat");
        }

        if ((operator.equals("-T") || operator.equals("-B"))
                && state.lastStatFileChannel != null) {
            CustomFileChannel channel = state.lastStatFileChannel.get();
            if (channel != null) {
                try {
                    channel.size();
                } catch (IOException e) {
                    getGlobalVariable("main::!").set(9);
                    updateLastStat(state.lastStatArg, false, 9);
                    return scalarUndef;
                }
                try {
                    RuntimeScalar result = isTextOrBinaryFromHandleAtStart(
                            channel, operator.equals("-T"));
                    getGlobalVariable("main::!").set(0);
                    return result;
                } catch (IOException e) {
                    getGlobalVariable("main::!").set(5);
                    return scalarUndef;
                }
            }
        }

        // If lastBasicAttr is null (e.g., after testing a JAR path or StandardIO),
        // evaluate from cached native stat fields if available, otherwise re-test.
        if (state.lastBasicAttr == null) {
            if (state.lastNativeStatFields != null) {
                return fileTestFromNativeStat(operator, state.lastNativeStatFields);
            }
            return fileTest(operator, state.lastFileHandle);
        }

        return switch (operator) {
            case "-e" -> scalarTrue;
            case "-f" -> state.lastFileTestOperator != null
                    && state.lastFileTestOperator.equals("-s")
                    && state.lastBasicAttr.size() == 0
                    ? RuntimeScalarCache.scalarZero
                    : getScalarBoolean(state.lastBasicAttr.isRegularFile());
            case "-d" -> getScalarBoolean(state.lastBasicAttr.isDirectory());
            case "-s" -> {
                long size = state.lastBasicAttr.size();
                yield size > 0 ? new RuntimeScalar(size) : RuntimeScalarCache.scalarZero;
            }
            case "-z" -> getScalarBoolean(state.lastBasicAttr.size() == 0);
            case "-l" -> getScalarBoolean(state.lastBasicAttr.isSymbolicLink());
            case "-u" -> getScalarBoolean(state.lastNativeStatFields != null
                    && (state.lastNativeStatFields.mode() & 04000) != 0);
            case "-g" -> getScalarBoolean(state.lastNativeStatFields != null
                    && (state.lastNativeStatFields.mode() & 02000) != 0);
            case "-k" -> getScalarBoolean(state.lastNativeStatFields != null
                    && (state.lastNativeStatFields.mode() & 01000) != 0);
            case "-T", "-B" -> {
                // Handle -T/-B on _ without re-statting (preserves stat buffer)
                // We need to resolve the path from the last stat argument and read file content
                // without calling fileTest() which would overwrite the stat buffer.
                try {
                    String filename = state.lastStatArg.toString();
                    Path path = resolvePath(filename);
                    if (path == null || !Files.exists(path)) {
                        getGlobalVariable("main::!").set(2);
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    yield isTextOrBinary(path, operator.equals("-T"));
                } catch (IOException e) {
                    getGlobalVariable("main::!").set(5);
                    yield scalarUndef;
                }
            }
            default -> fileTest(operator, state.lastFileHandle);
        };
    }

    private static boolean isUnderscoreTypeglob(RuntimeScalar fileHandle) {
        if (fileHandle.value instanceof RuntimeGlob runtimeGlob) {
            return runtimeGlob.globName != null && runtimeGlob.globName.endsWith("::_");
        }
        if (fileHandle.value instanceof RuntimeIO runtimeIO) {
            return runtimeIO.globName != null && runtimeIO.globName.endsWith("::_");
        }
        return false;
    }

    private static boolean looksLikeFilehandle(String name) {
        // Check if it's a typical filehandle name (all caps, starts with letter, no path separators)
        return name.matches("^[A-Z_][A-Z0-9_]*$") && !name.contains("/") && !name.contains("\\");
    }

    public static RuntimeScalar fileTestLastHandle(String operator) {
        State state = state();
        if (state.hasLastOverloadedFileTestSubject) {
            return fileTest(operator, state.lastOverloadedFileTestSubject);
        }
        // Perl's special '_' uses the cached stat buffer and must not re-stat.
        return fileTestFromLastStat(operator);
    }

    /**
     * Performs a file test based on the given operator and file handle.
     *
     * @param operator   The file test operator (e.g., "-r", "-w", "-x", etc.)
     * @param fileHandle The RuntimeScalar representing the file path or handle
     * @return A RuntimeScalar containing the result of the file test
     */
    public static RuntimeScalar fileTest(String operator, RuntimeScalar fileHandle) {
        // File tests accept a reference to a scalar filehandle expression.
        // Dereference before resolving tie magic, so -X $ref invokes FETCH on
        // the referenced tied scalar rather than treating the reference as a
        // filename.
        if (fileHandle.type == RuntimeScalarType.REFERENCE
                && RuntimeScalarType.blessedId(fileHandle) == 0) {
            fileHandle = fileHandle.scalarDeref();
        }
        fileHandle = RuntimeScalar.fetchTiedOnce(fileHandle);
        state().lastFileTestOperator = operator;

        // File tests participate in Perl's unary operator overloading.  A
        // blessed object may provide a direct (-X method; otherwise the
        // normal overload fallback is stringification followed by the native
        // file test.  Do this before inspecting the scalar as a filehandle so
        // overloaded references retain Perl's object semantics.
        int blessId = RuntimeScalarType.blessedId(fileHandle);
        boolean fileHandleGlob = fileHandle.type == RuntimeScalarType.GLOB
                || fileHandle.type == RuntimeScalarType.GLOBREFERENCE;
        boolean allowGlobOverload = operator.equals("-l")
                || (isIORef(fileHandle) && (operator.equals("-t")
                || operator.equals("-T") || operator.equals("-B")));
        if (blessId != 0 && (!fileHandleGlob || allowGlobOverload)) {
            OverloadContext overloadContext = OverloadContext.prepare(blessId);
            if (overloadContext != null) {
                // Perl has one file-test overload key, (-X.  The test
                // letter is supplied as the second argument to the method.
                RuntimeScalar overloaded = overloadContext.tryOverload(
                        "(-X", new RuntimeArray(fileHandle,
                                new RuntimeScalar(operator.substring(1)), scalarFalse));
                if (overloaded != null) {
                    // A following stacked file test (for example
                    // `-r -X $object`) must continue with the overloaded
                    // object as its subject.  There is no native stat result
                    // to cache. Keep its subject separately so this path does
                    // not stringify the object before or after its overload.
                    State state = state();
                    state.lastStatOk = true;
                    state.lastStatErrno = 0;
                    state.lastStatWasLstat = false;
                    state.lastNativeStatFields = null;
                    state.lastBasicAttr = null;
                    state.lastPosixAttr = null;
                    state.lastOverloadedFileTestSubject.set(fileHandle);
                    state.hasLastOverloadedFileTestSubject = true;
                    return overloaded;
                }
                // With no direct (-X method, file tests use the ordinary
                // overload fallback (normally stringification).
                RuntimeScalar converted = overloadContext.tryOverloadFallback(
                        fileHandle, "(\"\"", "(0+", "(bool");
                if (converted != null) {
                    return fileTest(operator, converted);
                }
                overloaded = overloadContext.tryOverloadNomethod(fileHandle, "-X");
                if (overloaded != null) {
                    return overloaded;
                }
            }
        }
        // Record the native stat subject only after direct overload dispatch.
        // Stringifying a blessed reference here can invoke user overload
        // behavior before the file-test overload receives its original object.
        state().lastFileHandle.set(snapshotStatArgument(fileHandle));
        // Filehandles are references too, but their tests must continue below
        // through the descriptor-backed path (including anonymous and unlinked
        // temporary files). Stringify only ordinary object references.
        if (RuntimeScalarType.isReference(fileHandle) && !fileHandleGlob && !isIORef(fileHandle)) {
            return fileTest(operator, new RuntimeScalar(fileHandle.toString()));
        }

        // Check if the argument is a file handle (GLOB or GLOBREFERENCE)
        if (fileHandle.type == RuntimeScalarType.GLOB || fileHandle.type == RuntimeScalarType.GLOBREFERENCE
                || isIORef(fileHandle)) {
            RuntimeIO fh = fileHandle.getRuntimeIO();

            // Perl warns on -l applied to a filehandle (including unopened filehandles and IO refs),
            // and returns undef with EBADF. Check this before checking if fh is null.
            if (operator.equals("-l")) {
                // A glob reference naming an existing filesystem entry is a
                // filename for -l.  Unopened glob references without such an
                // entry retain the ordinary filehandle warning below.
                if (fileHandle.type == RuntimeScalarType.GLOBREFERENCE) {
                    // A glob reference is stringified as GLOB(0x...), not as
                    // its symbolic glob name.  This is also how system()
                    // received the reference when it created the link.
                    String name = fileHandle.toStringRef();
                    if (name != null && !name.isEmpty()) {
                        try {
                            Path path = resolvePath(name);
                            if (path != null && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                                warnFilehandleL(fileHandle);
                                return fileTest(operator, new RuntimeScalar(name));
                            }
                        } catch (InvalidPathException ignored) {
                            // Use the normal filehandle diagnostic.
                        }
                    }
                }
                warnFilehandleL(fileHandle);
                getGlobalVariable("main::!").set(9);  // EBADF
                updateLastStat(fileHandle, false, 9);
                return scalarUndef;
            }

            // Check if fh is null (invalid filehandle)
            if (fh == null) {
                // Special case: -T/-B on * _ (or \*_) should preserve last stat errno when the last stat failed,
                // even if the underscore typeglob doesn't have its IO slot initialized.
                if ((operator.equals("-T") || operator.equals("-B")) && !state().lastStatOk && isUnderscoreTypeglob(fileHandle)) {
                    getGlobalVariable("main::!").set(state().lastStatErrno != 0 ? state().lastStatErrno : 2);
                    return scalarUndef;
                }
                // Set $! to EBADF (Bad file descriptor) = 9
                getGlobalVariable("main::!").set(9);
                updateLastStat(fileHandle, false, 9);
                return scalarUndef;
            }

            // Special case: -T/-B on * _ (or \*_) should preserve last stat errno when the last stat failed.
            if ((operator.equals("-T") || operator.equals("-B")) && !state().lastStatOk && isUnderscoreTypeglob(fileHandle)) {
                getGlobalVariable("main::!").set(state().lastStatErrno != 0 ? state().lastStatErrno : 2);
                return scalarUndef;
            }

            // Check for closed handle or no valid IO handles
            if ((fh.ioHandle == null || fh.ioHandle instanceof ClosedIOHandle) &&
                    fh.directoryIO == null) {
                if ((operator.equals("-T") || operator.equals("-B")) && !state().lastStatOk && isUnderscoreTypeglob(fileHandle)) {
                    getGlobalVariable("main::!").set(state().lastStatErrno != 0 ? state().lastStatErrno : 2);
                    return scalarUndef;
                }
                // Set $! to EBADF (Bad file descriptor) = 9
                getGlobalVariable("main::!").set(9);
                updateLastStat(fileHandle, false, 9);
                return scalarUndef;
            }

            // Try to get the file path from the handle for stat-based file tests
            IOHandle innerHandle = fh.ioHandle;
            while (true) {
                if (innerHandle instanceof LayeredIOHandle lh) {
                    innerHandle = lh.getDelegate();
                } else if (innerHandle instanceof DupIOHandle dh) {
                    innerHandle = dh.getDelegate();
                } else if (innerHandle instanceof BorrowedIOHandle bh) {
                    innerHandle = bh.getDelegate();
                } else if (innerHandle instanceof SharedTransportIOHandle sh) {
                    innerHandle = sh.getDelegate();
                } else {
                    break;
                }
            }
            // -t operates on the handle's descriptor, not on the path backing
            // a file channel.  In particular it must not replace Perl's stat
            // cache: an outer stacked test such as -e -t $fh consumes the
            // cache established before the inner -t test.
            if (operator.equals("-t")) {
                // Java file channels receive a virtual Perl descriptor, which
                // cannot be passed to libc isatty().  Preserve the observable
                // terminal identity for a handle explicitly opened on /dev/tty.
                if (innerHandle instanceof CustomFileChannel channel
                        && channel.getFilePath() != null
                        && "/dev/tty".equals(channel.getFilePath().toString())) {
                    updateLastStat(fileHandle, false, 0);
                    getGlobalVariable("main::!").set(0);
                    return scalarTrue;
                }
                RuntimeScalar descriptor = fh.fileno();
                if (!descriptor.getDefinedBoolean()) {
                    getGlobalVariable("main::!").set(9);
                    updateLastStat(fileHandle, false, 9);
                    return scalarUndef;
                }
                int fd = descriptor.getInt();
                // Scalar-backed and other descriptorless handles report -1.
                // Passing that sentinel to isatty() turns Perl's EBADF/undef
                // result into a defined false value and clears $!.
                if (fd < 0) {
                    getGlobalVariable("main::!").set(9);
                    updateLastStat(fileHandle, false, 9);
                    return scalarUndef;
                }
                try {
                    // Standard input keeps its native descriptor even when
                    // wrapped by Perl's RuntimeIO facade.
                    int nativeFd = (fh == RuntimeIO.getStdin()
                            || "main::STDIN".equals(fh.globName)
                            || "main::stdin".equals(fh.globName)) ? 0 : fd;
                    boolean isTty = FFMPosix.get().isatty(nativeFd) != 0;
                    // -t has no stat result.  Invalidate the cache instead of
                    // allowing a prior -e/-f result to leak into an outer
                    // stacked test such as -e -t $fh.
                    updateLastStat(fileHandle, false, 0);
                    getGlobalVariable("main::!").set(0);
                    return getScalarBoolean(isTty);
                } catch (Exception e) {
                    // Preserve a defined false result for an open, non-terminal
                    // handle when the platform cannot perform isatty().
                    updateLastStat(fileHandle, false, 0);
                    getGlobalVariable("main::!").set(0);
                    return scalarFalse;
                }
            }
            if (innerHandle instanceof CustomFileChannel cfc) {
                if (operator.equals("-s")) {
                    try {
                        long size = cfc.size();
                        getGlobalVariable("main::!").set(0);
                        return size > 0 ? new RuntimeScalar(size) : RuntimeScalarCache.scalarZero;
                    } catch (IOException e) {
                        getGlobalVariable("main::!").set(5);
                        updateLastStat(fileHandle, false, 5);
                        return scalarUndef;
                    }
                }
                if (operator.equals("-z")) {
                    try {
                        long size = cfc.size();
                        getGlobalVariable("main::!").set(0);
                        return getScalarBoolean(size == 0);
                    } catch (IOException e) {
                        getGlobalVariable("main::!").set(5);
                        updateLastStat(fileHandle, false, 5);
                        return scalarUndef;
                    }
                }
                // Special handling for -T/-B on filehandles: check from current position
                if (operator.equals("-T") || operator.equals("-B")) {
                    Path path = cfc.getFilePath();
                    if (path != null) {
                        // Stat the file first (like Perl does)
                        statForFileTest(fileHandle, path, false);
                    }
                    // At EOF, both -T and -B return true (Perl behavior)
                    if (cfc.eof().getBoolean()) {
                        return scalarTrue;
                    }
                    // Read from current position to determine text/binary
                    try {
                        return isTextOrBinaryFromHandle(cfc, operator.equals("-T"));
                    } catch (IOException e) {
                        getGlobalVariable("main::!").set(5);
                        return scalarUndef;
                    }
                }
                Path path = cfc.getFilePath();
                if (path != null) {
                    return fileTest(operator, new RuntimeScalar(path.toString()));
                }
            }
            // Check for directory handle
            if (fh.directoryIO != null) {
                Path dirPath = fh.directoryIO.getAbsoluteDirectoryPath();
                if (dirPath != null) {
                    return fileTest(operator, new RuntimeScalar(dirPath.toString()));
                }
            }
            // StandardIO handles (STDIN, STDOUT, STDERR, or dups thereof)
            if (innerHandle instanceof StandardIO sio) {
                Stat.NativeStatFields nf = Stat.fstatNative(sio.fileno().getInt());
                if (operator.equals("-T") || operator.equals("-B")) {
                    // Standard streams have no filesystem path, but Perl still
                    // records a successful stat-like operation for `_`.  Do not
                    // extend this to scalar-backed handles: those report EBADF.
                    updateLastStat(fileHandle, true, 0);
                    state().lastNativeStatFields = nf;
                    getGlobalVariable("main::!").set(0);
                    return scalarFalse;
                }
                if (nf == null) {
                    getGlobalVariable("main::!").set(9);
                    updateLastStat(fileHandle, false, 9);
                    return scalarUndef;
                }
                getGlobalVariable("main::!").set(0);
                updateLastStat(fileHandle, true, 0, false);
                State state = state();
                state.lastBasicAttr = null;
                state.lastPosixAttr = null;
                state.lastNativeStatFields = nf;
                state.lastFileTestOperator = operator;
                return fileTestFromNativeStat(operator, nf);
            }
            getGlobalVariable("main::!").set(9);
            updateLastStat(fileHandle, false, 9);
            return scalarUndef;
        }

        // In a stack such as `-l -e _`, the outer -l receives the boolean
        // result of -e.  It is not a filename, even if a path literally
        // named "1" happens to exist in the current directory.
        if (operator.equals("-l") && fileHandle.type == RuntimeScalarType.BOOLEAN) {
            return scalarFalse;
        }

        // Handle undef - treat as non-existent file
        if (fileHandle.type == RuntimeScalarType.UNDEF) {
            if (operator.equals("-l")) {
                warnFilehandleL(fileHandle);
                // `*FH{IO}` after an unresolved bareword handle is lowered
                // as undef.  Perl has already warned for the bareword use;
                // retain that observable warning sequence before reporting
                // the IO-slot filehandle warning.
                warnFilehandleL(fileHandle);
            }
            getGlobalVariable("main::!").set(2); // ENOENT
            updateLastStat(fileHandle, false, 2);
            return operator.equals("-l") ? scalarFalse : scalarUndef;
        }

        // Handle string arguments
        String filename = fileHandle.toString();

        // Handle empty string - treat as non-existent file
        if (filename.isEmpty()) {
            if (operator.equals("-l")) {
                warnFilehandleL(fileHandle);
            }
            getGlobalVariable("main::!").set(2); // ENOENT
            updateLastStat(fileHandle, false, 2);
            return operator.equals("-l") ? scalarFalse : scalarUndef;
        }

        // Handle NUL bytes in filename - Perl warns and treats as non-existent
        if (filename.indexOf('\0') >= 0) {
            getGlobalVariable("main::!").set(2); // ENOENT
            updateLastStat(fileHandle, false, 2);
            return operator.equals("-l") ? scalarFalse : scalarUndef;
        }

        // -t requires a filehandle.  Do not resolve or stat a string-looking
        // operand first: doing so incorrectly leaves a successful stat cache
        // for a surrounding stacked test such as -e -t $fh.
        if (operator.equals("-t")) {
            updateLastStat(fileHandle, false, 0);
            getGlobalVariable("main::!").set(9); // EBADF
            return scalarUndef;
        }

        // Check if it looks like a filehandle name but isn't actually a filehandle
        if (looksLikeFilehandle(filename)) {
            // Try to get it as a global variable (filehandle)
            RuntimeScalar globVar = null;
            try {
                globVar = getGlobalVariable("main::" + filename);
                if (globVar != null && (globVar.type == RuntimeScalarType.GLOB || globVar.type == RuntimeScalarType.GLOBREFERENCE)) {
                    // It's actually a filehandle, recursively call fileTest with it
                    return fileTest(operator, globVar);
                }
            } catch (Exception e) {
                // Ignore, treat as filename
            }

            // It looks like a filehandle but isn't one - fall through to treat as filename
            // Don't return error here, as it could be a legitimate uppercase filename
        }

        // Handle JAR virtual directory and JAR resource paths
        // Note: Check filename != null first to avoid NPE
        // Also use simple string check to avoid loading Jar class early
        if (filename != null && (filename.startsWith("jar:") || filename.startsWith("jar-resource:"))) {
            if (Jar.isJarDirectory(filename)) {
                // "jar-resource:/PERL5LIB" - the virtual directory
                updateLastJarStat(fileHandle, true, 0);
                return switch (operator) {
                    case "-d", "-e", "-r", "-x" -> scalarTrue;  // It's a readable, executable directory
                    case "-f", "-l", "-w", "-z" -> scalarFalse;  // Not a file, link, writable, or empty
                    case "-s" -> RuntimeScalarCache.scalarZero;  // Size 0
                    default -> scalarUndef;
                };
            }
            // JAR resource path (e.g., "jar-resource:/PERL5LIB/DBI.pm")
            if (Jar.exists(filename)) {
                // Check if it's a directory entry (not a file)
                if (Jar.isResourceDirectory(filename)) {
                    updateLastJarStat(fileHandle, true, 0);
                    return switch (operator) {
                        case "-d", "-e", "-r", "-x" -> scalarTrue;  // It's a readable, executable directory
                        case "-f", "-l", "-w", "-z" -> scalarFalse;  // Not a file, link, writable, or empty
                        case "-s" -> RuntimeScalarCache.scalarZero;  // Size 0
                        default -> scalarUndef;
                    };
                }
                // It's a regular file
                updateLastJarStat(fileHandle, false, Jar.getSize(filename));
                return switch (operator) {
                    case "-e", "-f", "-r" -> scalarTrue;  // Exists, is a file, is readable
                    case "-d", "-l", "-w", "-z" -> scalarFalse;  // Not a dir, link, writable, or empty
                    case "-s" -> {
                        long size = Jar.getSize(filename);
                        yield size > 0 ? new RuntimeScalar(size) : RuntimeScalarCache.scalarZero;
                    }
                    default -> scalarUndef;
                };
            } else {
                getGlobalVariable("main::!").set(2);  // ENOENT
                updateLastStat(fileHandle, false, 2);
                return scalarUndef;
            }
        }

        // Handle string filenames
        Path path;
        try {
            path = resolvePath(filename);
        } catch (InvalidPathException e) {
            getGlobalVariable("main::!").set(22); // EINVAL
            updateLastStat(fileHandle, false, 22);
            return scalarUndef;
        }

        if (path == null) {
            getGlobalVariable("main::!").set(2);  // ENOENT
            updateLastStat(fileHandle, false, 2);
            return scalarUndef;
        }

        // Java Path normalizes a trailing separator away.  The OS-facing Perl
        // stat calls do not: "regular-file/" fails with ENOTDIR.  Preserve that
        // distinction for file tests instead of accidentally testing the file.
        boolean hasTrailingSeparator = filename.endsWith("/")
                || (java.io.File.separatorChar == '\\' && filename.endsWith("\\"));
        if (hasTrailingSeparator && Files.isRegularFile(path)) {
            getGlobalVariable("main::!").set(20); // ENOTDIR
            updateLastStat(fileHandle, false, 20);
            return scalarUndef;
        }

        try {
            boolean lstat = operator.equals("-l");
            statForFileTest(fileHandle, path, lstat);
            return switch (operator) {
                case "-r" -> {
                    // Check if file is readable
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isReadable(path));
                }
                case "-w" -> {
                    // Check if file is writable
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isWritable(path));
                }
                case "-x" -> {
                    // Check if file is executable
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isExecutable(path));
                }
                case "-e" -> {
                    // Check if file exists
                    boolean exists = Files.exists(path);
                    if (!exists) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield scalarTrue;
                }
                case "-z" -> {
                    // Check if file is empty (zero size)
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.size(path) == 0);
                }
                case "-s" -> {
                    // Return file size if non-zero, otherwise return false
                    if (!state().lastStatOk) {
                        yield scalarUndef;
                    }
                    long size = state().lastBasicAttr.size();
                    yield size > 0 ? new RuntimeScalar(size) : RuntimeScalarCache.scalarZero;
                }
                case "-f" -> {
                    // Check if path is a regular file
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isRegularFile(path));
                }
                case "-d" -> {
                    // Check if path is a directory
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isDirectory(path));
                }
                case "-l" -> {
                    // Check if path is a symbolic link
                    if (!state().lastStatOk) {
                        yield scalarUndef;
                    }
                    yield getScalarBoolean(state().lastBasicAttr.isSymbolicLink());
                }
                case "-o" -> {
                    // Check if file is owned by the effective user id (approximate with current user)
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    UserPrincipal owner = Files.getOwner(path);
                    UserPrincipal currentUser = path.getFileSystem().getUserPrincipalLookupService()
                            .lookupPrincipalByName(System.getProperty("user.name"));
                    yield getScalarBoolean(owner.equals(currentUser));
                }
                case "-p" -> {
                    // Check for named pipe (FIFO) using native stat mode bits
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 0170000) == 0010000);
                    }
                    yield getScalarBoolean(Files.isRegularFile(path) && filename.endsWith(".fifo"));
                }
                case "-S" -> {
                    // Check for socket using native stat mode bits
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 0170000) == 0140000);
                    }
                    yield getScalarBoolean(Files.isRegularFile(path) && filename.endsWith(".sock"));
                }
                case "-b" -> {
                    // Check for block special file using native stat mode bits
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 0170000) == 0060000);
                    }
                    yield getScalarBoolean(Files.isRegularFile(path) && filename.startsWith("/dev/"));
                }
                case "-c" -> {
                    // Check for character special file using native stat mode bits
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 0170000) == 0020000);
                    }
                    yield getScalarBoolean(Files.isRegularFile(path) && filename.startsWith("/dev/"));
                }
                case "-u" -> {
                    // Special mode bits are available from native stat. The
                    // Java POSIX permission view does not expose them, and
                    // non-POSIX providers (including Windows) reject that
                    // view entirely.
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 04000) != 0);
                    }
                    yield scalarFalse;
                }
                case "-g" -> {
                    // POSIX attributes do not expose setgid; use native stat
                    // when available and otherwise report no setgid bit.
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 02000) != 0);
                    }
                    yield scalarFalse;
                }
                case "-k" -> {
                    // POSIX attributes do not expose the sticky bit; use
                    // native stat when available and otherwise report false.
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0);
                    if (state().lastNativeStatFields != null) {
                        yield getScalarBoolean((state().lastNativeStatFields.mode() & 01000) != 0);
                    }
                    yield scalarFalse;
                }
                case "-T", "-B" -> {
                    // Check if file is text (-T) or binary (-B)
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    if (isPerlOnJavaExecutable(path)) {
                        // $^X names the logical interpreter executable.  The
                        // development/package launcher may be a text script,
                        // but Perl's file-test contract observes the active
                        // interpreter as a binary executable.
                        yield getScalarBoolean(operator.equals("-B"));
                    }
                    yield isTextOrBinary(path, operator.equals("-T"));
                }
                case "-M", "-A", "-C" -> {
                    // Get file time difference for modification (-M), access (-A), or creation (-C) time
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getFileTimeDifference(path, operator);
                }
                case "-R" -> {
                    // Check if file is readable by the real user ID
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isReadable(path));
                }
                case "-W" -> {
                    // Check if file is writable by the real user ID
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isWritable(path));
                }
                case "-X" -> {
                    // Check if file is executable by the real user ID
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    yield getScalarBoolean(Files.isExecutable(path));
                }
                case "-O" -> {
                    // Check if file is owned by the current user
                    if (!Files.exists(path)) {
                        getGlobalVariable("main::!").set(2); // ENOENT
                        yield scalarUndef;
                    }
                    getGlobalVariable("main::!").set(0); // Clear error
                    UserPrincipal owner = Files.getOwner(path);
                    UserPrincipal currentUser = path.getFileSystem().getUserPrincipalLookupService()
                            .lookupPrincipalByName(System.getProperty("user.name"));
                    yield getScalarBoolean(owner.equals(currentUser));
                }
                case "-t" -> {
                    // -t on a string filename is an error in Perl (expects a filehandle)
                    // Set $! = EBADF and return undef
                    getGlobalVariable("main::!").set(9); // EBADF
                    yield scalarUndef;
                }
                default -> throw new UnsupportedOperationException("Unsupported file test operator: " + operator);
            };
        } catch (IOException e) {
            // Set error message in global variable and return false/undef
            getGlobalVariable("main::!").set(2); // ENOENT for most file operations
            updateLastStat(fileHandle, false, 2);
            return scalarUndef;
        }
    }

    public static RuntimeScalar chainedFileTest(String[] operators, RuntimeScalar fileHandle) {
        // Execute operators from right to left
        // First operator uses the provided fileHandle, subsequent ones use lastFileHandle (_)
        RuntimeScalar result = null;
        for (int i = 0; i < operators.length; i++) {
            if (i == 0) {
                // First operator (rightmost in the source) uses the provided fileHandle
                result = fileTest(operators[i], fileHandle);
            } else {
                // Subsequent operators use the cached stat buffer (_)
                result = fileTestLastHandle(operators[i]);
            }
        }
        return result;
    }

    public static RuntimeScalar chainedFileTestLastHandle(String[] operators) {
        // When the operand is '_', all filetests must use the cached stat buffer.
        RuntimeScalar result = null;
        for (String operator : operators) {
            result = fileTestLastHandle(operator);
        }
        return result;
    }

    /**
     * Determines if a file is text or binary based on its content.
     *
     * @param path         The path to the file
     * @param checkForText True if checking for text, false if checking for binary
     * @return A RuntimeScalar representing the result (true or false)
     * @throws IOException If an I/O error occurs
     */
    private static RuntimeScalar isTextOrBinary(Path path, boolean checkForText) throws IOException {
        byte[] buffer = new byte[1024];
        int bytesRead = Files.newInputStream(path).read(buffer);
        if (bytesRead == -1) {
            return scalarTrue; // Empty file is considered both text and binary
        }

        return analyzeTextBinary(buffer, bytesRead, checkForText);
    }

    private static RuntimeScalar isTextOrBinaryFromHandleAtStart(
            CustomFileChannel channel, boolean checkForText) throws IOException {
        long savedPosition = channel.tell().getLong();
        if (savedPosition < 0 || !channel.seek(0, 0).getBoolean()) {
            throw new IOException("Unable to seek to the beginning of the cached filehandle");
        }
        try {
            return isTextOrBinaryFromHandle(channel, checkForText);
        } finally {
            if (!channel.seek(savedPosition, 0).getBoolean()) {
                throw new IOException("Unable to restore the cached filehandle position");
            }
        }
    }

    private static boolean isPerlOnJavaExecutable(Path path) {
        String executable = System.getenv("PERLONJAVA_EXECUTABLE");
        if (executable == null || executable.isEmpty()) return false;
        try {
            Path executablePath = Path.of(executable);
            return Files.exists(executablePath) && Files.isSameFile(path, executablePath);
        } catch (IOException | InvalidPathException exception) {
            return false;
        }
    }

    /**
     * Determines if a filehandle's content from the current position is text or binary.
     * Used for -T/-B on filehandles where we need to read from the current position,
     * not from the beginning of the file. Saves and restores the file position.
     *
     * @param cfc          The CustomFileChannel to read from
     * @param checkForText True if checking for text, false if checking for binary
     * @return A RuntimeScalar representing the result (true or false)
     * @throws IOException If an I/O error occurs
     */
    private static RuntimeScalar isTextOrBinaryFromHandle(CustomFileChannel cfc, boolean checkForText) throws IOException {
        // Save current position
        long savedPos = cfc.tell().getLong();
        // Read up to 1024 bytes from the current position using sysread
        RuntimeScalar data = cfc.sysread(1024);
        // Restore position (Perl's -T/-B don't permanently advance the handle)
        cfc.seek(savedPos, 0);
        if (data.type == RuntimeScalarType.UNDEF) {
            return scalarTrue; // No data = both text and binary (like empty file)
        }
        byte[] buffer = data.toString().getBytes();
        if (buffer.length == 0) {
            return scalarTrue;
        }
        return analyzeTextBinary(buffer, buffer.length, checkForText);
    }

    /**
     * Common heuristic for text/binary detection.
     * Matches Perl's pp_fttext heuristic from pp_sys.c:
     * - "odd" chars = null bytes, invalid high-bit bytes, and control chars
     *   (0-31) except \n, \r, \t, \b (8), \f (12), and ESC (27)
     * - Valid UTF-8 multi-byte sequences are treated as text (not odd)
     * - File is binary if odd * 3 > length (more than 1/3 odd characters)
     */
    private static RuntimeScalar analyzeTextBinary(byte[] buffer, int length, boolean checkForText) {
        int odd = 0;

        for (int i = 0; i < length; i++) {
            int b = buffer[i] & 0xFF;  // treat as unsigned
            if (b == 0) {
                // Null byte — immediately binary
                return checkForText ? scalarFalse : scalarTrue;
            } else if (b >= 128) {
                // Check if this starts a valid UTF-8 multi-byte sequence
                int seqLen = utf8SequenceLength(buffer, i, length);
                if (seqLen > 1) {
                    // Valid UTF-8 sequence — skip remaining bytes, not odd
                    i += seqLen - 1;
                } else {
                    // Invalid high-bit byte — odd
                    odd++;
                }
            } else if (b < 32
                    && b != '\n' && b != '\r' && b != '\t'
                    && b != '\b' && b != '\f' && b != 27) {
                // Control characters (except common whitespace and ESC) are "odd"
                odd++;
            }
        }

        // Perl: odd * 3 > len means binary
        boolean isBinary = odd * 3 > length;
        return getScalarBoolean(checkForText ? !isBinary : isBinary);
    }

    /**
     * Determines the length of a valid UTF-8 sequence starting at the given position.
     * Returns the sequence length (2-4) if valid, or 1 if invalid.
     */
    private static int utf8SequenceLength(byte[] buffer, int pos, int length) {
        int b = buffer[pos] & 0xFF;
        int seqLen;

        if ((b & 0xE0) == 0xC0) {
            seqLen = 2;  // 110xxxxx — 2-byte sequence
        } else if ((b & 0xF0) == 0xE0) {
            seqLen = 3;  // 1110xxxx — 3-byte sequence
        } else if ((b & 0xF8) == 0xF0) {
            seqLen = 4;  // 11110xxx — 4-byte sequence
        } else {
            return 1;    // Not a valid UTF-8 start byte
        }

        // Verify continuation bytes (10xxxxxx)
        if (pos + seqLen > length) return 1;  // Not enough bytes
        for (int j = 1; j < seqLen; j++) {
            if ((buffer[pos + j] & 0xC0) != 0x80) return 1;  // Invalid continuation
        }
        return seqLen;
    }

    /**
     * Calculates the time difference between the current time and the file's time attribute.
     *
     * @param path     The path to the file
     * @param operator The time-based operator (-M, -A, or -C)
     * @return A RuntimeScalar containing the time difference in days
     * @throws IOException If an I/O error occurs
     */
    private static RuntimeScalar getFileTimeDifference(Path path, String operator) throws IOException {
        // Use $^T (program start time) as base, not current time - Perl semantics
        long currentTime = getGlobalVariable("main::" + Character.toString('T' - 'A' + 1)).getLong() * 1000L;
        long fileTime = switch (operator) {
            case "-M" ->
                // Get last modified time
                    Files.getLastModifiedTime(path).toMillis();
            case "-A" ->
                // Get last access time
                    ((FileTime) Files.getAttribute(path, "lastAccessTime", LinkOption.NOFOLLOW_LINKS)).toMillis();
            case "-C" -> {
                // Get ctime (inode change time on Unix, creation time fallback)
                if (state().lastNativeStatFields != null) {
                    yield state().lastNativeStatFields.ctime() * 1000L;
                }
                yield ((FileTime) Files.getAttribute(path, "creationTime", LinkOption.NOFOLLOW_LINKS)).toMillis();
            }
            default -> throw new PerlCompilerException("Invalid time operator: " + operator);
        };

        double daysDifference = (currentTime - fileTime) / (1000.0 * 60 * 60 * 24);
        return new RuntimeScalar(daysDifference);
    }

    private static RuntimeScalar fileTestFromNativeStat(String operator, Stat.NativeStatFields nf) {
        long mode = nf.mode();
        long uid = nf.uid();
        long gid = nf.gid();
        getGlobalVariable("main::!").set(0);
        return switch (operator) {
            case "-e" -> scalarTrue;
            case "-r" -> getScalarBoolean(checkNativePermission(mode, uid, gid, false, 0400, 0040, 0004));
            case "-w" -> getScalarBoolean(checkNativePermission(mode, uid, gid, false, 0200, 0020, 0002));
            case "-x" -> getScalarBoolean(checkNativePermission(mode, uid, gid, false, 0100, 0010, 0001));
            case "-R" -> getScalarBoolean(checkNativePermission(mode, uid, gid, true, 0400, 0040, 0004));
            case "-W" -> getScalarBoolean(checkNativePermission(mode, uid, gid, true, 0200, 0020, 0002));
            case "-X" -> getScalarBoolean(checkNativePermission(mode, uid, gid, true, 0100, 0010, 0001));
            case "-o" -> getScalarBoolean(uid == FFMPosix.get().geteuid());
            case "-O" -> getScalarBoolean(uid == FFMPosix.get().getuid());
            case "-z" -> getScalarBoolean(nf.size() == 0);
            case "-s" -> nf.size() > 0 ? new RuntimeScalar(nf.size()) : RuntimeScalarCache.scalarZero;
            case "-f" -> getScalarBoolean((mode & 0170000) == 0100000);
            case "-d" -> getScalarBoolean((mode & 0170000) == 0040000);
            case "-l" -> getScalarBoolean((mode & 0170000) == 0120000);
            case "-p" -> getScalarBoolean((mode & 0170000) == 0010000);
            case "-S" -> getScalarBoolean((mode & 0170000) == 0140000);
            case "-b" -> getScalarBoolean((mode & 0170000) == 0060000);
            case "-c" -> getScalarBoolean((mode & 0170000) == 0020000);
            case "-u" -> getScalarBoolean((mode & 04000) != 0);
            case "-g" -> getScalarBoolean((mode & 02000) != 0);
            case "-k" -> getScalarBoolean((mode & 01000) != 0);
            case "-M" -> {
                long baseTime = getGlobalVariable("main::" + Character.toString('T' - 'A' + 1)).getLong();
                yield new RuntimeScalar((baseTime - nf.mtime()) / 86400.0);
            }
            case "-A" -> {
                long baseTime = getGlobalVariable("main::" + Character.toString('T' - 'A' + 1)).getLong();
                yield new RuntimeScalar((baseTime - nf.atime()) / 86400.0);
            }
            case "-C" -> {
                long baseTime = getGlobalVariable("main::" + Character.toString('T' - 'A' + 1)).getLong();
                yield new RuntimeScalar((baseTime - nf.ctime()) / 86400.0);
            }
            case "-T", "-B" -> scalarFalse;
            default -> scalarUndef;
        };
    }

    private static boolean checkNativePermission(
            long mode, long uid, long gid, boolean useRealIds,
            int ownerMask, int groupMask, int otherMask) {
        long checkUid = useRealIds ? FFMPosix.get().getuid() : FFMPosix.get().geteuid();
        long checkGid = useRealIds ? FFMPosix.get().getgid() : FFMPosix.get().getegid();
        if (checkUid == 0) {
            // Root can read/write any file, and execute if any x bit is set
            return ownerMask != 0100 || (mode & 0111) != 0;
        }
        if (checkUid == uid) {
            return (mode & ownerMask) != 0;
        }
        if (checkGid == gid) {
            return (mode & groupMask) != 0;
        }
        return (mode & otherMask) != 0;
    }
}
