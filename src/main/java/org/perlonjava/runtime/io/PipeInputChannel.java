package org.perlonjava.runtime.io;

import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarCache;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;
import org.perlonjava.runtime.operators.SystemOperator;

import java.io.*;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeIO.handleIOException;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.getScalarInt;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;

/**
 * A pipe input channel that reads raw octets from an external program.
 *
 * <p>This class implements the Perl "-|" pipe mode, which allows reading
 * output from an external command. The command is executed in a separate
 * process, and its stdout is available for reading through this channel.
 *
 * <p>This implementation reads raw octets (bytes) rather than lines,
 * which is more faithful to how Perl's I/O system actually works.
 */
public class PipeInputChannel implements IOHandle {
    private record EnvironmentByteMapping(byte[] processBytes, byte[] perlBytes) {}
    private final List<EnvironmentByteMapping> environmentByteMappings = new ArrayList<>();
    @Override
    public ThreadInheritancePolicy threadInheritancePolicy() {
        return ThreadInheritancePolicy.SHARED_TRANSPORT;
    }

    /**
     * Pattern to detect shell metacharacters
     */
    private static final Pattern SHELL_METACHARACTERS = Pattern.compile("[*?\\[\\]{}()<>|&;`'\"\\\\$]");

    /**
     * The external process
     */
    private Process process;

    /**
     * Input stream from the process stdout
     */
    private InputStream inputStream;

    /**
     * Reader for the process stderr (for error handling)
     */
    private BufferedReader errorReader;

    /**
     * Tracks whether end-of-file has been reached
     */
    private boolean isEOF;

    /**
     * The exit code of the process (-1 if not yet terminated)
     */
    private int exitCode = 0;

    // ... (constructor and setup methods remain the same, but remove BufferedReader setup)

    /**
     * Creates a new PipeInputChannel for the specified command.
     *
     * @param command the command to execute (can be a shell command or program with args)
     * @throws IOException if an I/O error occurs starting the process
     */
    public PipeInputChannel(String command) throws IOException {
        this.isEOF = false;
        startProcess(command);
    }

    /**
     * Creates a new PipeInputChannel for the specified command with arguments.
     *
     * @param commandArgs list of command and arguments
     * @throws IOException if an I/O error occurs starting the process
     */
    public PipeInputChannel(List<String> commandArgs) throws IOException {
        this.isEOF = false;
        startProcessDirect(commandArgs);
    }

    public PipeInputChannel(List<String> commandArgs, Map<String, String> environmentOverrides)
            throws IOException {
        this.isEOF = false;
        ProcessBuilder processBuilder = new ProcessBuilder(commandArgs);
        setupProcess(processBuilder, environmentOverrides, null);
    }

    /**
     * Common setup for the process builder.
     *
     * @param processBuilder the process builder to configure
     * @param executable the original executable for a direct pipe open, or null for shell and replay
     * @throws IOException if an I/O error occurs starting the process
     */
    private void setupProcess(ProcessBuilder processBuilder, Map<String, String> environmentOverrides,
            String executable) throws IOException {
        // Set working directory to current directory
        String userDir = org.perlonjava.runtime.runtimetypes.RuntimeEnvironment.currentDirectory();
        processBuilder.directory(new File(userDir));

        // Copy %ENV to the subprocess environment
        copyPerlEnvToProcessBuilder(processBuilder);
        processBuilder.environment().putAll(environmentOverrides);

        // Start the process
        process = PipeStartException.start(processBuilder, executable);

        // Keep raw input stream for octet reading
        inputStream = process.getInputStream();

        // Create reader for stderr only
        errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()));

        // Start a thread to consume stderr and route through Perl STDERR handle
        // This ensures Perl-level redirections are honored (e.g., open STDERR, ">", $file)
        PerlRuntime runtime = PerlRuntime.current();
        Thread errorThread = new Thread(() -> {
            try (PerlRuntime.Binding ignored = runtime.bind();
                 BufferedReader err = errorReader) {
                String line;
                while ((line = err.readLine()) != null) {
                    try {
                        RuntimeIO perlStderr = GlobalVariable.getGlobalIO("main::STDERR").getRuntimeIO();
                        if (perlStderr != null) {
                            perlStderr.write(line + "\n");
                        } else {
                            System.err.println(line);
                        }
                    } catch (Exception ex) {
                        System.err.println(line);
                    }
                }
            } catch (IOException e) {
                // Ignore - process might have terminated
            }
        });
        errorThread.setDaemon(true);
        errorThread.start();
    }

    /**
     * Reads raw octets from the process stdout.
     * This reads exactly the requested number of bytes (or less if EOF/error).
     *
     * @param maxBytes the maximum number of bytes to read
     * @param charset  the character encoding to use for converting bytes to string
     * @return RuntimeScalar containing the read data
     */
    @Override
    public RuntimeScalar doRead(int maxBytes, Charset charset) {
        if (isEOF) {
            return new RuntimeScalar("");
        }

        try {
            byte[] buffer = new byte[maxBytes];
            int bytesRead = inputStream.read(buffer, 0, maxBytes);

            if (bytesRead == -1) {
                isEOF = true;
                checkProcessExit();
                return new RuntimeScalar("");
            }

            byte[] data = java.util.Arrays.copyOf(buffer, bytesRead);
            for (EnvironmentByteMapping mapping : environmentByteMappings) {
                data = replaceBytes(data, mapping.processBytes(), mapping.perlBytes());
            }
            return new RuntimeScalar(data);
        } catch (IOException e) {
            isEOF = true;
            checkProcessExit();
            return handleIOException(e, "Read from pipe failed");
        }
    }

    /**
     * Closes the pipe and terminates the process if still running.
     *
     * @return RuntimeScalar with true on success
     */
    @Override
    public RuntimeScalar close() {
        try {
            if (inputStream != null) {
                inputStream.close();
            }

            if (process != null) {
                // Reap the child even if it has already exited so close()
                // can return false for non-zero pipe status like Perl.
                try {
                    exitCode = process.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // Force termination if interrupted
                    process.destroyForcibly();
                    exitCode = -1;
                }
            }

            getGlobalVariable("main::?").set(ProcessExitStatus.toPerlWaitStatus(exitCode));

            isEOF = true;
            return exitCode == 0 ? scalarTrue : scalarFalse;
        } catch (IOException e) {
            return handleIOException(e, "close pipe failed");
        }
    }

    /**
     * Starts the external process using shell interpretation.
     *
     * @param command the command to execute
     * @throws IOException if an I/O error occurs starting the process
     */
    private void startProcess(String command) throws IOException {
        // Determine if we need shell interpretation
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("windows");
        if (isWindows || SHELL_METACHARACTERS.matcher(command).find()) {
            // Use shell
            String[] shellCommand;
            if (isWindows) {
                // String-form pipe commands have shell semantics. This is also
                // required for cmd built-ins such as `type`, which have no
                // executable that ProcessBuilder can launch directly.
                shellCommand = new String[]{"cmd.exe", "/d", "/s", "/c", command};
            } else {
                shellCommand = new String[]{"/bin/sh", "-c", command};
            }

            ProcessBuilder processBuilder = new ProcessBuilder(shellCommand);
            setupProcess(processBuilder, Map.of(), null);
        } else {
            // No shell metacharacters, execute directly
            String[] words = command.trim().split("\\s+");
            startProcessDirect(Arrays.asList(words));
        }
    }

    /**
     * Starts the external process directly without shell interpretation.
     *
     * @param commandArgs list of command and arguments
     * @throws IOException if an I/O error occurs starting the process
     */
    private void startProcessDirect(List<String> commandArgs) throws IOException {
        ProcessBuilder processBuilder = new ProcessBuilder(
                SystemOperator.resolveCommandForProcessBuilder(commandArgs));
        setupProcess(processBuilder, Map.of(), commandArgs.getFirst());
    }

    /**
     * Checks if the process has exited and captures the exit code.
     */
    private void checkProcessExit() {
        if (process != null && !process.isAlive()) {
            try {
                exitCode = process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exitCode = -1;
            }
            getGlobalVariable("main::?").set(ProcessExitStatus.toPerlWaitStatus(exitCode));
        }
    }

    /**
     * Write operation is not supported for input pipes.
     *
     * @param string the string to write (ignored)
     * @return RuntimeScalar with error
     */
    @Override
    public RuntimeScalar write(String string) {
        return handleIOException(new IOException("Cannot write to input pipe"), "write to input pipe failed");
    }

    /**
     * Checks if end-of-file has been reached.
     *
     * @return RuntimeScalar with true if EOF, false otherwise
     */
    @Override
    public RuntimeScalar eof() {
        return new RuntimeScalar(isEOF);
    }

    /**
     * Tell operation is not supported for pipes.
     *
     * @return RuntimeScalar with -1
     */
    @Override
    public RuntimeScalar tell() {
        return getScalarInt(-1);
    }

    /**
     * Seek operation is not supported for pipes.
     *
     * @param pos    the position (ignored)
     * @param whence the whence parameter (ignored)
     * @return RuntimeScalar with false
     */
    @Override
    public RuntimeScalar seek(long pos, int whence) {
        return handleIOException(new IOException("Cannot seek on pipe"), "seek on pipe failed");
    }

    /**
     * Flush operation is not applicable for input pipes.
     *
     * @return RuntimeScalar with true
     */
    @Override
    public RuntimeScalar flush() {
        return scalarTrue;
    }

    /**
     * File descriptor is not available for pipes.
     *
     * @return RuntimeScalar with undef
     */
    @Override
    public RuntimeScalar fileno() {
        return RuntimeScalarCache.scalarUndef;
    }

    /**
     * Truncate operation is not supported for pipes.
     *
     * @param length the length (ignored)
     * @return RuntimeScalar with error
     */
    @Override
    public RuntimeScalar truncate(long length) {
        return handleIOException(new IOException("Cannot truncate pipe"), "truncate pipe failed");
    }

    /**
     * Checks if the process is still running.
     *
     * @return true if the process is alive, false otherwise
     */
    public boolean isProcessAlive() {
        return process != null && process.isAlive();
    }

    public Process getProcess() {
        return process;
    }

    @Override
    public RuntimeScalar sysread(int length) {
        try {
            byte[] buffer = new byte[length];
            int bytesRead = inputStream.read(buffer);

            if (bytesRead == -1) {
                // EOF
                return new RuntimeScalar("");
            }

            return new RuntimeScalar(java.util.Arrays.copyOf(buffer, bytesRead));
        } catch (IOException e) {
            getGlobalVariable("main::!").set(e.getMessage());
            return new RuntimeScalar(); // undef
        }
    }

    /**
     * Copies the Perl %ENV hash to the ProcessBuilder environment.
     * This ensures that changes to %ENV in Perl are reflected in child processes.
     *
     * @param processBuilder The ProcessBuilder to update
     */
    private void copyPerlEnvToProcessBuilder(ProcessBuilder processBuilder) {
        try {
            RuntimeHash envHash = GlobalVariable.getGlobalHash("main::ENV");
            java.util.Map<String, String> pbEnv = processBuilder.environment();

            // Clear the inherited environment and replace with Perl's %ENV
            pbEnv.clear();

            for (java.util.Map.Entry<String, RuntimeScalar> entry : envHash.elements.entrySet()) {
                String value = environmentStringForProcess(entry.getValue());
                if (value != null) {
                    RuntimeScalar perlKey = new RuntimeScalar(
                            entry.getKey().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    String processKey = environmentStringForProcess(perlKey);
                    pbEnv.put(processKey, value);
                    addEnvironmentMapping(processKey.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            entry.getKey().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    addEnvironmentMapping(value.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            entry.getValue().toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                }
            }
        } catch (Exception e) {
            // If we can't access %ENV, just use inherited environment (default behavior)
        }
    }

    private static String environmentStringForProcess(RuntimeScalar scalar) {
        if (scalar == null || !scalar.getDefinedBoolean()) return null;
        if (scalar.type == RuntimeScalarType.BYTE_STRING) {
            return new String(scalar.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
        return scalar.toString();
    }

    private void addEnvironmentMapping(byte[] processBytes, byte[] perlBytes) {
        if (!java.util.Arrays.equals(processBytes, perlBytes)) {
            environmentByteMappings.add(new EnvironmentByteMapping(processBytes, perlBytes));
        }
    }

    private static byte[] replaceBytes(byte[] source, byte[] needle, byte[] replacement) {
        if (needle.length == 0 || needle.length > source.length) return source;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(source.length);
        for (int i = 0; i < source.length;) {
            boolean match = i + needle.length <= source.length;
            for (int j = 0; match && j < needle.length; j++) {
                match = source[i + j] == needle[j];
            }
            if (match) {
                out.writeBytes(replacement);
                i += needle.length;
            } else {
                out.write(source[i++]);
            }
        }
        return out.toByteArray();
    }
}
