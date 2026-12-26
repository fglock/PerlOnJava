package org.perlonjava.runtime.runtimetypes;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;

/**
 * Helper class for handling JAR-embedded Perl resources.
 * 
 * PerlOnJava bundles Perl modules and scripts inside the JAR:
 * - /lib/ contains modules (accessed via jar-resource:/PERL5LIB)
 * - /bin/ contains scripts (accessed via jar:PERL5BIN)
 * 
 * This class provides utilities for:
 * - Checking if a path refers to a JAR resource
 * - Converting between path formats
 * - Opening JAR resources for reading
 * - File test operations on JAR resources
 * 
 * Path formats:
 * - "jar-resource:/PERL5LIB/DBI.pm" maps to JAR resource "/lib/DBI.pm"
 * - "jar:PERL5BIN/cpan" maps to JAR resource "/bin/cpan"
 */
public class Jar {

    // Cached path prefixes to avoid string concatenation on every call
    private static final String JAR_PERLLIB_PREFIX = GlobalContext.JAR_PERLLIB + "/";
    private static final String LEGACY_JAR_PERLLIB = "jar:PERL5LIB";
    private static final String LEGACY_JAR_PERLLIB_PREFIX = LEGACY_JAR_PERLLIB + "/";
    private static final String JAR_PERLBIN_PREFIX = GlobalContext.JAR_PERLBIN + "/";

    /**
     * Checks if a filename is a JAR virtual directory marker.
     * These appear in @INC as "jar-resource:/PERL5LIB" or in $Config{scriptdirexp} as "jar:PERL5BIN".
     */
    public static boolean isJarDirectory(String filename) {
        return GlobalContext.JAR_PERLLIB.equals(filename) 
            || LEGACY_JAR_PERLLIB.equals(filename)
            || GlobalContext.JAR_PERLBIN.equals(filename);
    }

    /** Checks whether an @INC entry names either spelling of the Perl library resource root. */
    public static boolean isPerlLibDirectory(String filename) {
        return GlobalContext.JAR_PERLLIB.equals(filename)
            || LEGACY_JAR_PERLLIB.equals(filename);
    }

    /**
     * Checks if a filename is a path under a JAR virtual directory.
     * E.g., "jar-resource:/PERL5LIB/DBI.pm", legacy "jar:PERL5LIB/DBI.pm", or "jar:PERL5BIN/cpan"
     */
    public static boolean isJarPath(String filename) {
        return filename.startsWith(JAR_PERLLIB_PREFIX)
            || filename.startsWith(LEGACY_JAR_PERLLIB_PREFIX)
            || filename.startsWith(JAR_PERLBIN_PREFIX);
    }

    /**
     * Checks if a filename refers to any JAR resource (directory or path).
     */
    public static boolean isJarAny(String filename) {
        return isJarDirectory(filename) || isJarPath(filename);
    }

    /**
     * Converts a JAR path to a resource path that can be used with getResource().
     * 
     * @param filename The JAR path (e.g., "jar-resource:/PERL5LIB/DBI.pm" or "jar:PERL5BIN/cpan")
     * @return The resource path (e.g., "/lib/DBI.pm" or "/bin/cpan"), or null if not a JAR path
     */
    public static String toResourcePath(String filename) {
        if (filename.startsWith(JAR_PERLLIB_PREFIX)) {
            // "jar-resource:/PERL5LIB/DBI.pm" -> "/lib/DBI.pm"
            String relativePath = filename.substring(GlobalContext.JAR_PERLLIB.length());
            return "/lib" + relativePath;
        }
        if (filename.startsWith(LEGACY_JAR_PERLLIB_PREFIX)) {
            String relativePath = filename.substring(LEGACY_JAR_PERLLIB.length());
            return "/lib" + relativePath;
        }
        if (filename.startsWith(JAR_PERLBIN_PREFIX)) {
            // "jar:PERL5BIN/cpan" -> "/bin/cpan"
            String relativePath = filename.substring(GlobalContext.JAR_PERLBIN.length());
            return "/bin" + relativePath;
        }
        return null;
    }

    /**
     * Gets a URL for a JAR resource.
     * 
     * @param filename The JAR path
     * @return The URL, or null if not found or not a JAR path
     */
    public static URL getResource(String filename) {
        String resourcePath = toResourcePath(filename);
        if (resourcePath == null) {
            return null;
        }
        return RuntimeScalar.class.getResource(resourcePath);
    }

    /**
     * Checks if a JAR resource exists.
     * 
     * @param filename The JAR path
     * @return true if the resource exists
     */
    public static boolean exists(String filename) {
        if (isJarDirectory(filename)) {
            return true;  // Virtual directories always "exist"
        }
        return getResource(filename) != null;
    }

    /**
     * Checks if a JAR resource exists as a regular file (not a directory).
     * JAR directory entries have contentLength of 0 and return -1 on read.
     * 
     * @param filename The JAR path
     * @return true if the resource exists and is a regular file
     */
    public static boolean isFile(String filename) {
        if (isJarDirectory(filename)) {
            return false;  // Virtual directories are not files
        }
        URL resource = getResource(filename);
        if (resource == null) {
            return false;
        }
        // Check if it's a real file by checking content length
        // JAR directory entries have contentLength of 0
        try {
            var conn = resource.openConnection();
            return conn.getContentLength() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Checks if a JAR resource is a directory.
     * 
     * @param filename The JAR path
     * @return true if the resource is a directory
     */
    public static boolean isResourceDirectory(String filename) {
        if (isJarDirectory(filename)) {
            return true;  // Virtual directories
        }
        URL resource = getResource(filename);
        if (resource == null) {
            return false;
        }
        // Check if it's a directory by checking content length
        // JAR directory entries have contentLength of 0
        try {
            var conn = resource.openConnection();
            return conn.getContentLength() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Opens a JAR resource for reading.
     * 
     * @param filename The JAR path
     * @return An InputStream, or null if not found
     * @throws IOException if the resource cannot be opened
     */
    public static InputStream openInputStream(String filename) throws IOException {
        URL resource = getResource(filename);
        if (resource == null) {
            return null;
        }
        return resource.openStream();
    }

    /**
     * Gets the approximate size of a JAR resource.
     * Note: This uses available() which may not return the exact size.
     * 
     * @param filename The JAR path
     * @return The size in bytes, or 0 if not found or on error
     */
    public static long getSize(String filename) {
        try (InputStream is = openInputStream(filename)) {
            if (is == null) {
                return 0;
            }
            return is.available();
        } catch (IOException e) {
            return 0;
        }
    }
}
