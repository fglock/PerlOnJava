package org.perlonjava.runtime.io;

import org.perlonjava.runtime.runtimetypes.*;

import java.io.File;
import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * The {@code DirectoryIO} class provides methods for directory operations such as opening,
 * reading, seeking, and closing directories. It wraps a {@link DirectoryStream} to iterate
 * over directory entries and maintains the current position within the directory.
 */
public class DirectoryIO {
    private final String directoryPath;
    private final Path absoluteDirectoryPath;

    public Path getAbsoluteDirectoryPath() {
        return absoluteDirectoryPath;
    }
    public DirectoryStream<Path> directoryStream;
    private List<String> allEntries; // Cache all directory entries
    private int currentPosition = 0;
    private boolean entriesLoaded = false;

    /**
     * Constructs a {@code DirectoryIO} object with the specified directory stream and path.
     *
     * @param directoryStream the directory stream to be used for reading directory entries
     * @param directoryPath   the path of the directory
     */
    public DirectoryIO(DirectoryStream<Path> directoryStream, String directoryPath) {
        this(directoryStream, directoryPath, resolveAbsolutePath(directoryPath));
    }

    /**
     * Constructs a {@code DirectoryIO} with an explicit resolved {@link Path} (e.g. for virtual
     * {@code jar-resource:} paths backed by an exploded directory {@code file:} URL).
     */
    public DirectoryIO(DirectoryStream<Path> directoryStream, String directoryPath, Path absoluteDirectoryPath) {
        this.directoryStream = directoryStream;
        this.directoryPath = directoryPath;
        this.absoluteDirectoryPath = absoluteDirectoryPath != null
                ? absoluteDirectoryPath.toAbsolutePath().normalize()
                : null;
    }

    private static Path resolveAbsolutePath(String directoryPath) {
        Path path = Paths.get(directoryPath);
        if (!path.isAbsolute()) {
            path = Paths.get(org.perlonjava.runtime.runtimetypes.RuntimeEnvironment.currentDirectory(), directoryPath);
        }
        return path.toAbsolutePath().normalize();
    }

    private DirectoryIO(String directoryPath, Path absoluteDirectoryPath,
                        List<String> allEntries, int currentPosition) {
        this.directoryPath = directoryPath;
        this.absoluteDirectoryPath = absoluteDirectoryPath;
        this.allEntries = new ArrayList<>(allEntries);
        this.currentPosition = currentPosition;
        this.entriesLoaded = true;
    }

    /** Constructs a {@code DirectoryIO} from pre-loaded virtual directory entries (e.g. JAR resources). */
    public DirectoryIO(List<String> entries, String directoryPath) {
        this.directoryStream = null;
        this.directoryPath = directoryPath;
        this.absoluteDirectoryPath = null;
        this.allEntries = new ArrayList<>();
        this.allEntries.add(".");
        this.allEntries.add("..");
        this.allEntries.addAll(entries);
        this.entriesLoaded = true;
    }

    /**
     * Opens a JAR virtual directory (such as {@code jar-resource:/PERL5LIB} or its subdirectories)
     * as a {@link DirectoryIO}, setting {@code $!} and returning {@code null} on failure.
     */
    public static DirectoryIO openJarDirectory(String dirPath) throws IOException {
        String normalized = dirPath.endsWith("/") ? dirPath.substring(0, dirPath.length() - 1) : dirPath;

        String resourcePath;
        if (Jar.isPerlLibDirectory(normalized)) {
            resourcePath = "/lib";
        } else if (GlobalContext.JAR_PERLBIN.equals(normalized)) {
            resourcePath = "/bin";
        } else {
            resourcePath = Jar.toResourcePath(normalized);
        }
        if (resourcePath == null) {
            GlobalVariable.getGlobalVariable("main::!").set(2); // ENOENT
            return null;
        }

        URL url = RuntimeScalar.class.getResource(resourcePath);
        if (url == null) {
            GlobalVariable.getGlobalVariable("main::!").set(2); // ENOENT
            return null;
        }

        try {
            if ("file".equals(url.getProtocol())) {
                Path path = Paths.get(url.toURI());
                if (!Files.isDirectory(path)) {
                    GlobalVariable.getGlobalVariable("main::!").set(20); // ENOTDIR
                    return null;
                }
                DirectoryStream<Path> stream = Files.newDirectoryStream(path);
                return new DirectoryIO(stream, dirPath, path);
            }
            if ("jar".equals(url.getProtocol())) {
                if (!Jar.isResourceDirectory(normalized)) {
                    GlobalVariable.getGlobalVariable("main::!").set(20); // ENOTDIR
                    return null;
                }
                JarURLConnection jarConn = (JarURLConnection) url.openConnection();
                String prefix = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
                if (!prefix.isEmpty() && !prefix.endsWith("/")) {
                    prefix = prefix + "/";
                }
                Set<String> children = new LinkedHashSet<>();
                try (JarFile jarFile = new JarFile(new File(jarConn.getJarFileURL().toURI()))) {
                    Enumeration<JarEntry> entries = jarFile.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement().getName();
                        if (name.startsWith(prefix) && name.length() > prefix.length()) {
                            String rest = name.substring(prefix.length());
                            int slash = rest.indexOf('/');
                            String child = slash >= 0 ? rest.substring(0, slash) : rest;
                            if (!child.isEmpty()) {
                                children.add(child);
                            }
                        }
                    }
                }
                return new DirectoryIO(new ArrayList<>(children), dirPath);
            }
        } catch (URISyntaxException e) {
            throw new IOException("Invalid JAR resource URI: " + url, e);
        }

        GlobalVariable.getGlobalVariable("main::!").set(2); // ENOENT
        return null;
    }

    /** Snapshot directory iteration state without sharing a closable stream. */
    public synchronized DirectoryIO inheritedCopy() {
        loadAllEntries();
        return new DirectoryIO(directoryPath, absoluteDirectoryPath, allEntries, currentPosition);
    }

    /**
     * Load all directory entries into memory for consistent seeking
     */
    private void loadAllEntries() {
        if (entriesLoaded) {
            return;
        }

        allEntries = new ArrayList<>();
        allEntries.add("."); // Always add special entries first
        allEntries.add("..");

        // Add all actual directory entries
        for (Path entry : directoryStream) {
            allEntries.add(entry.getFileName().toString());
        }

        entriesLoaded = true;
    }

    /**
     * Returns the current position within the directory stream.
     *
     * @return the current directory position as an integer
     */
    public RuntimeScalar telldir() {
        return new RuntimeScalar(currentPosition);
    }

    /**
     * Seeks to the specified position within the directory stream.
     *
     * @param position the position to seek to
     * @throws PerlCompilerException if seeking is not supported or an I/O error occurs
     */
    public RuntimeScalar seekdir(int position) {
        if (directoryStream == null && !entriesLoaded) {
            throw new PerlCompilerException("seekdir is not supported for non-directory streams");
        }

        // Make sure all entries are loaded
        loadAllEntries();

        // Set the current position
        if (position < 0 || position > allEntries.size()) {
            currentPosition = -1; // Out of range
        } else {
            currentPosition = position;
        }

        return scalarTrue;
    }

    /**
     * Resets the directory stream to the beginning.
     */
    public void rewinddir() {
        seekdir(0);
    }

    /**
     * Reads the next entry from the directory stream and returns it as a {@code RuntimeScalar}.
     * If the context is scalar, it returns a single entry. If the context is list, it returns
     * all remaining entries.
     *
     * @param ctx the context type, either scalar or list
     * @return a {@code RuntimeScalar} representing the directory entry or entries
     */
    public RuntimeBase readdir(int ctx) {
        loadAllEntries();

        if (ctx == RuntimeContextType.SCALAR) {
            if (currentPosition < 0 || currentPosition >= allEntries.size()) {
                return scalarUndef;
            }
            String entry = allEntries.get(currentPosition);
            currentPosition++;
            return new RuntimeScalar(entry.getBytes(Charset.defaultCharset())).taintFromExternalInput();
        } else {
            RuntimeList result = new RuntimeList();
            while (currentPosition >= 0 && currentPosition < allEntries.size()) {
                result.elements.add(new RuntimeScalar(
                        allEntries.get(currentPosition).getBytes(Charset.defaultCharset()))
                        .taintFromExternalInput());
                currentPosition++;
            }
            return result;
        }
    }
}
