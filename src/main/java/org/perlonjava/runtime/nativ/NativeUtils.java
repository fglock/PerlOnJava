package org.perlonjava.runtime.nativ;

import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.nativ.ffm.FFMPosixInterface;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarCache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;

public class NativeUtils {
    public static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    public static final boolean IS_MAC = System.getProperty("os.name", "").toLowerCase().contains("mac");

    // FFM POSIX implementation (handles platform-specific logic internally)
    private static final FFMPosixInterface posix = FFMPosix.get();

    public static RuntimeScalar symlink(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            return new RuntimeScalar(0);
        }

        RuntimeScalar.checkTaint(args[0].scalar(), "symlink");
        RuntimeScalar.checkTaint(args[1].scalar(), "symlink");
        String oldFile = RuntimeIO.sanitizePathname("symlink", args[0].toString());
        Path link = RuntimeIO.resolvePath(args[1].toString(), "symlink");

        if (oldFile == null || link == null || oldFile.isEmpty()) {
            return new RuntimeScalar(0);
        }

        try {
            Path target = Paths.get(oldFile);

            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                GlobalVariable.getGlobalVariable("main::!").set("File exists");
                return new RuntimeScalar(0);
            }

            Files.createSymbolicLink(link, target);

            return new RuntimeScalar(1);

        } catch (UnsupportedOperationException e) {
            throw new RuntimeException("Symbolic links are not implemented on this platform");
        } catch (IOException e) {
            String errorMessage = e.getMessage();
            if (errorMessage != null && errorMessage.contains("privilege")) {
                GlobalVariable.getGlobalVariable("main::!").set("Permission denied");
            } else if (errorMessage != null && errorMessage.contains("Access is denied")) {
                GlobalVariable.getGlobalVariable("main::!").set("Permission denied");
            } else if (errorMessage != null && errorMessage.contains("No such file")) {
                GlobalVariable.getGlobalVariable("main::!").set("No such file or directory");
            } else {
                GlobalVariable.getGlobalVariable("main::!").set(errorMessage != null ? errorMessage : "I/O error");
            }
            return new RuntimeScalar(0);
        } catch (SecurityException e) {
            GlobalVariable.getGlobalVariable("main::!").set("Permission denied");
            return new RuntimeScalar(0);
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage() != null ? e.getMessage() : "Unknown error");
            return new RuntimeScalar(0);
        }
    }

    public static RuntimeScalar link(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            return new RuntimeScalar(0);
        }

        RuntimeScalar.checkTaint(args[0].scalar(), "link");
        RuntimeScalar.checkTaint(args[1].scalar(), "link");
        String oldFile = RuntimeIO.resolvePath(args[0].toString()).toString();
        String newFile = RuntimeIO.resolvePath(args[1].toString()).toString();

        if (oldFile == null || newFile == null || oldFile.isEmpty() || newFile.isEmpty()) {
            return new RuntimeScalar(0);
        }

        try {
            int result = posix.link(oldFile, newFile);
            return new RuntimeScalar(result == 0 ? 1 : 0);
        } catch (Exception e) {
            return new RuntimeScalar(0);
        }
    }

    public static RuntimeScalar getppid(int ctx, RuntimeBase... args) {
        return new RuntimeScalar(posix.getppid());
    }

    public static RuntimeScalar getuid(int ctx, RuntimeBase... args) {
        return new RuntimeScalar(posix.getuid());
    }

    public static RuntimeScalar geteuid(int ctx, RuntimeBase... args) {
        return new RuntimeScalar(posix.geteuid());
    }

    public static int seteuid(int uid) {
        int result = posix.seteuid(uid);
        if (result == -1) {
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
        }
        return result;
    }

    public static int setuid(int uid) {
        int result = posix.setuid(uid);
        if (result == -1) {
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
        }
        return result;
    }

    public static RuntimeScalar getgid(int ctx, RuntimeBase... args) {
        return new RuntimeScalar(posix.getgid());
    }

    public static RuntimeScalar getegid(int ctx, RuntimeBase... args) {
        return new RuntimeScalar(posix.getegid());
    }

    public static int setgid(int gid) {
        int result = posix.setgid(gid);
        if (result == -1) {
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
        }
        return result;
    }

    public static RuntimeScalar pathconf(String path, int name) {
        Path resolved;
        try {
            resolved = RuntimeIO.resolvePath(path);
        } catch (RuntimeException e) {
            posix.setErrno(22); // EINVAL
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
            return RuntimeScalarCache.scalarUndef;
        }
        if (resolved == null) {
            posix.setErrno(22); // EINVAL
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
            return RuntimeScalarCache.scalarUndef;
        }

        long result = posix.pathconf(resolved.toString(), name);
        if (result == -1 && posix.errno() != 0) {
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
            return RuntimeScalarCache.scalarUndef;
        }
        return new RuntimeScalar(result);
    }

    public static RuntimeList getgroups(int ctx, RuntimeBase... args) {
        RuntimeList result = new RuntimeList();
        for (int groupId : posix.getgroups()) result.elements.add(new RuntimeScalar(groupId));
        return result;
    }
}
