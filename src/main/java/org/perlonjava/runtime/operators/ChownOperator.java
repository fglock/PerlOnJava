package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;

/**
 * Implementation of Perl's chown operator for PerlOnJava
 */
public class ChownOperator {

    /**
     * Implements Perl's chown operator
     * Changes the owner and group of a list of files
     *
     * @param args RuntimeList containing uid, gid, and file paths
     * @return RuntimeScalar with count of successfully changed files
     */
    public static RuntimeScalar chown(int ctx, RuntimeBase... args) {
        // chown takes one flat LIST, so chown(@list) supplies uid, gid and
        // the paths as separate items.
        boolean needsFlattening = false;
        for (RuntimeBase arg : args) {
            if (!(arg instanceof RuntimeScalar)) {
                needsFlattening = true;
                break;
            }
        }
        if (needsFlattening) {
            java.util.List<RuntimeBase> flat = new java.util.ArrayList<>();
            for (RuntimeBase arg : args) {
                for (RuntimeScalar item : arg) {
                    flat.add(item);
                }
            }
            args = flat.toArray(new RuntimeBase[0]);
        }
        if (args.length < 2) {
            // Need at least uid and gid
            return new RuntimeScalar(0);
        }

        // Get uid and gid from first two arguments
        RuntimeScalar uidArg = RuntimeScalar.fetchTiedOnce(args[0].scalar());
        RuntimeScalar gidArg = RuntimeScalar.fetchTiedOnce(args[1].scalar());
        RuntimeScalar.checkTaint(uidArg, "chown");
        RuntimeScalar.checkTaint(gidArg, "chown");

        // Convert to numeric values (-1 means don't change)
        int uid = uidArg.getDefinedBoolean() ? uidArg.getInt() : -1;
        int gid = gidArg.getDefinedBoolean() ? gidArg.getInt() : -1;

        // If both are -1, nothing to do
        if (uid == -1 && gid == -1 && !SystemUtils.osIsWindows()) {
            int successCount = 0;
            // Perl still performs its taint-security check on path arguments
            // before taking this no-op fast path.
            for (int i = 2; i < args.length; i++) {
                for (RuntimeScalar fileArg : args[i]) {
                    RuntimeScalar pathArg = RuntimeScalar.dereferenceAndFetchOnce(fileArg);
                    RuntimeScalar.checkTaint(pathArg, "chown");
                    if (pathArg.type == RuntimeScalarType.GLOB
                            || pathArg.type == RuntimeScalarType.GLOBREFERENCE) {
                        RuntimeIO fileHandle = RuntimeIO.getRuntimeIO(pathArg);
                        if (fileHandle == null
                                || fileHandle.ioHandle instanceof org.perlonjava.runtime.io.ClosedIOHandle) {
                            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                            continue;
                        }
                        successCount++;
                    } else {
                        Path path = RuntimeIO.resolvePath(pathArg.toString(), "chown");
                        if (path == null || !Files.exists(path)) {
                            GlobalVariable.getGlobalVariable("main::!").set(2); // ENOENT
                        } else {
                            successCount++;
                        }
                    }
                }
            }
            return new RuntimeScalar(successCount);
        }

        int successCount = 0;

        // Process each file starting from index 2
        for (int i = 2; i < args.length; i++) {
            RuntimeBase arg = args[i];

            // Handle both scalar filenames and lists of filenames
            for (RuntimeScalar fileArg : arg) {
                fileArg = RuntimeScalar.dereferenceAndFetchOnce(fileArg);
                RuntimeScalar.checkTaint(fileArg, "chown");
                boolean result = false;
                try {
                    // Check if this is a filehandle (glob reference)
                    if (fileArg.type == RuntimeScalarType.GLOB ||
                            fileArg.type == RuntimeScalarType.GLOBREFERENCE) {
                        RuntimeIO fileHandle = RuntimeIO.getRuntimeIO(fileArg);
                        if (fileHandle != null && fileHandle.ioHandle instanceof org.perlonjava.runtime.io.ClosedIOHandle) {
                            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                            continue;
                        }
                        if (fileHandle != null) {
                            if (!supportsFilehandleOwnership(fileHandle)) {
                                throw new PerlCompilerException("The fchown function is unimplemented");
                            }
                            result = changeFilehandleOwnership(fileHandle, uid, gid);
                        }
                    } else {// Regular filename case
                        if (SystemUtils.osIsWindows()) {
                            result = changeOwnershipWindows(fileArg.toString(), uid, gid);
                        } else {
                            String filename = RuntimeIO.resolvePath(fileArg.toString()).toString();
                            if (!filename.isEmpty()) {
                                result = changeOwnershipUnix(filename, uid, gid);
                            }
                        }
                    }

                } catch (PerlCompilerException e) {
                    throw e;
                } catch (Exception e) {
                }
                if (result) {
                    successCount++;
                }
            }
        }

        return new RuntimeScalar(successCount);
    }

    /**
     * Changes ownership on Unix-like systems
     *
     * @param filename Path to the file
     * @param uid      User ID (-1 to leave unchanged)
     * @param gid      Group ID (-1 to leave unchanged)
     * @return true if successful, false otherwise
     */
    private static boolean changeOwnershipUnix(String filename, int uid, int gid) {
        try {
            // Check if file exists
            Path path = Paths.get(filename);
            if (!Files.exists(path)) {
                return false;
            }

            // Try Java NIO first (may not work without proper permissions)
            if (tryJavaNioChown(path, uid, gid)) {
                return true;
            }

            // Fall back to system command
            return trySystemChown(filename, uid, gid);

        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Attempts to use Java NIO to change ownership
     *
     * @param path Path object
     * @param uid  User ID (-1 to leave unchanged)
     * @param gid  Group ID (-1 to leave unchanged)
     * @return true if successful, false otherwise
     */
    private static boolean tryJavaNioChown(Path path, int uid, int gid) {
        try {
            PosixFileAttributeView view = Files.getFileAttributeView(path,
                    PosixFileAttributeView.class);

            if (view == null) {
                return false;
            }

            UserPrincipalLookupService lookupService =
                    path.getFileSystem().getUserPrincipalLookupService();

            // Change owner if requested
            if (uid != -1) {
                try {
                    // This typically requires looking up username from uid
                    // For now, we'll skip this as it's complex
                    return false;
                } catch (Exception e) {
                    return false;
                }
            }

            // Change group if requested
            if (gid != -1) {
                try {
                    // This typically requires looking up group name from gid
                    // For now, we'll skip this as it's complex
                    return false;
                } catch (Exception e) {
                    return false;
                }
            }

            return true;

        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Uses system chown command to change ownership
     *
     * @param filename Path to the file
     * @param uid      User ID (-1 to leave unchanged)
     * @param gid      Group ID (-1 to leave unchanged)
     * @return true if successful, false otherwise
     */
    private static boolean trySystemChown(String filename, int uid, int gid) {
        try {
            RuntimeList cmdArgs = new RuntimeList();
            cmdArgs.elements.add(new RuntimeScalar("chown"));

            // Build ownership string
            StringBuilder ownership = new StringBuilder();
            if (uid != -1) {
                ownership.append(uid);
            }
            if (gid != -1) {
                ownership.append(":").append(gid);
            }

            // If we have something to change
            if (ownership.length() > 0) {
                cmdArgs.elements.add(new RuntimeScalar(ownership.toString()));
                cmdArgs.elements.add(new RuntimeScalar(filename));

                RuntimeScalar exitCode = SystemOperator.system(cmdArgs, false,
                        RuntimeContextType.SCALAR);
                return exitCode.getInt() == 0;
            }

            return false;

        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Changes ownership on Windows systems
     * Note: Windows file ownership works differently than Unix
     *
     * @param filename Path to the file
     * @param uid      User ID (not directly applicable on Windows)
     * @param gid      Group ID (not directly applicable on Windows)
     * @return true if successful, false otherwise
     */
    private static boolean changeOwnershipWindows(String filename, int uid, int gid) {
        // Perl's Win32 chown implementation is an unconditional no-op that
        // reports success; it does not inspect the path or numeric IDs.
        return true;
    }

    /**
     * Changes ownership for a filehandle (if supported)
     *
     * @param filehandle RuntimeIO containing the open filehandle
     * @param uid        User ID (-1 to leave unchanged)
     * @param gid        Group ID (-1 to leave unchanged)
     * @return true if successful, false otherwise
     */
    private static boolean changeFilehandleOwnership(RuntimeIO filehandle,
                                                     int uid, int gid) {
        if (filehandle.ioHandle instanceof org.perlonjava.runtime.io.CustomFileChannel channel) {
            org.perlonjava.runtime.nativ.ffm.FFMPosixInterface.StatResult openedStat =
                    channel.getOpenedStat();
            if (openedStat != null
                    && (uid == -1 || uid == openedStat.uid())
                    && (gid == -1 || gid == openedStat.gid())) {
                return true;
            }
            Path filePath = channel.getFilePath();
            if (filePath != null) {
                if (SystemUtils.osIsWindows()) {
                    // Windows chown is a no-op for names, but this runtime's
                    // open-handle contract only reports success when the
                    // requested ownership already matches the opened file.
                    return false;
                }
                // FileChannel exposes no native descriptor here, so ownership
                // changes are limited to the path still naming the open file.
                return changeOwnershipUnix(filePath.toString(), uid, gid);
            }
        }
        return false;
    }

    /** True when the open handle has a path-backed ownership operation. */
    private static boolean supportsFilehandleOwnership(RuntimeIO filehandle) {
        return filehandle.ioHandle instanceof org.perlonjava.runtime.io.CustomFileChannel channel
                && channel.getFilePath() != null;
    }

    /**
     * Checks if the current system supports chown operations
     *
     * @return true if chown is supported, false otherwise
     */
    public static boolean isSupported() {
        if (SystemUtils.osIsWindows()) {
            // Windows doesn't support Unix-style chown
            return false;
        }

        try {
            // Check if we can access PosixFileAttributeView
            Path tempPath = Paths.get(System.getProperty("java.io.tmpdir"));
            PosixFileAttributeView view = Files.getFileAttributeView(tempPath,
                    PosixFileAttributeView.class);
            return view != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Checks if chown operations are restricted on this system
     * Equivalent to checking _PC_CHOWN_RESTRICTED
     *
     * @return true if chown is restricted (typical), false if unrestricted
     */
    public static boolean isChownRestricted() {
        // Most modern systems restrict chown to root/superuser
        // This is a safe default assumption
        return true;
    }
}
