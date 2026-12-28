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
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeIO.handleIOException;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.getScalarInt;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;

/**
 * A pipe output channel that writes data to an external program.
 *
 * <p>This class implements the Perl "|-" pipe mode, which allows writing
 * data to an external command. The command is executed in a separate
 * process, and data written to this channel is sent to the process stdin.
 *
 * <p>Key features:
 * <ul>
 *   <li>Supports both shell commands and direct program execution</li>
 *   <li>Handles character encoding properly</li>
 *   <li>Manages process lifecycle and cleanup</li>
 *   <li>Provides access to the process exit code</li>
 * </ul>
 *
 * <p>Example usage:
 * <pre>
 * // Create a pipe to write to 'cat' command
 * PipeOutputChannel pipe = new PipeOutputChannel("cat -n > numbered.txt");
 *
 * // Write data to the command
 * pipe.write("Hello World\n");
 * pipe.write("Second line\n");
 *
 * // Close and get exit code
 * pipe.close();
 * int exitCode = pipe.getExitCode();
 * </pre>
 */
public class PipeOutputChannel implements IOHandle {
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
     * Writer for the process stdin
     */
    private BufferedWriter writer;

    /**
     * Reader for the process stderr (for error handling)
     */
    private BufferedReader errorReader;

    /**
     * Reader for the process stdout (for debugging/monitoring)
     */
    private BufferedReader outputReader;

    /** Pumps must finish before close() returns or callers can restore STDOUT
     * and lose the final child output. */
    private Thread outputThread;
    private Thread errorThread;
    private RuntimeIO outputDestination;
    private RuntimeIO errorDestination;

    /**
     * Tracks whether the pipe has been closed
     */
    private boolean isClosed;

    /**
     * The exit code of the process (-1 if not yet terminated)
     */
    private int exitCode = 0;

    /**
     * Creates a new PipeOutputChannel for the specified command.
     *
     * @param command the command to execute (can be a shell command or program with args)
     * @throws IOException if an I/O error occurs starting the process
     */
    public PipeOutputChannel(String command) throws IOException {
        this.isClosed = false;
        startProcess(command);
    }

    /**
     * Creates a new PipeOutputChannel for the specified command with arguments.
     *
     * @param commandArgs list of command and arguments
     * @throws IOException if an I/O error occurs starting the process
     */
    public PipeOutputChannel(List<String> commandArgs) throws IOException {
        this.isClosed = false;
        startProcessDirect(commandArgs);
    }

    public PipeOutputChannel(List<String> commandArgs, Map<String, String> environmentOverrides)
            throws IOException {
        this.isClosed = false;
        ProcessBuilder processBuilder = new ProcessBuilder(commandArgs);
        setupProcess(processBuilder, environmentOverrides, null);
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
                // Unlike Unix `cat`, bare `type` does not consume standard
                // input; `more` is the cmd-provided stdin filter with the
                // behavior Perl's portable pipe idiom expects here.
                if (command.trim().equalsIgnoreCase("type")) {
                    command = "more";
                }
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

        // Retain the current destinations before IOOperator installs this pipe
        // into the target glob. Reopening STDOUT can close its previous stream,
        // so the pump needs an owned borrow until it has drained the child.
        outputDestination = borrowedDestination(
                GlobalVariable.getGlobalIO("main::STDOUT").getRuntimeIO());
        errorDestination = borrowedDestination(
                GlobalVariable.getGlobalIO("main::STDERR").getRuntimeIO());

        // Create writer for stdin
        writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));

        // Create readers for stdout and stderr
        outputReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
        errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()));

        // Start threads to consume stdout and stderr and route through Perl handles
        // This ensures Perl-level redirections are honored
        PerlRuntime runtime = PerlRuntime.current();
        outputThread = new Thread(() -> {
            try (PerlRuntime.Binding ignored = runtime.bind();
                 BufferedReader out = outputReader) {
                String line;
                while ((line = out.readLine()) != null) {
                    try {
                        RuntimeIO perlStdout = outputDestination;
                        if (perlStdout != null) {
                            perlStdout.write(line + "\n");
                        } else {
                            System.out.println(line);
                        }
                    } catch (Exception ex) {
                        System.out.println(line);
                    }
                }
            } catch (IOException e) {
                // Ignore - process might have terminated
            }
        });
        outputThread.setDaemon(true);
        outputThread.start();

        errorThread = new Thread(() -> {
            try (PerlRuntime.Binding ignored = runtime.bind();
                 BufferedReader err = errorReader) {
                String line;
                while ((line = err.readLine()) != null) {
                    try {
                        RuntimeIO perlStderr = errorDestination;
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

    private static RuntimeIO borrowedDestination(RuntimeIO destination) {
        if (destination == null) return null;
        BorrowedIOHandle[] pair = BorrowedIOHandle.createPair(destination.ioHandle);
        destination.replaceIOHandle(pair[0]);
        RuntimeIO borrowed = new RuntimeIO(pair[1]);
        borrowed.globName = destination.globName;
        return borrowed;
    }

    private void releaseBorrowedDestinations() {
        RuntimeIO stdout = outputDestination;
        RuntimeIO stderr = errorDestination;
        outputDestination = null;
        errorDestination = null;
        if (stdout != null) stdout.close();
        if (stderr != null) stderr.close();
    }

    /**
     * Writes a string to the process stdin.
     *
     * @param string the string to write
     * @return RuntimeScalar containing the number of bytes written
     */
    @Override
    public RuntimeScalar write(String string) {
        if (isClosed) {
            return handleIOException(new IOException("Pipe is closed"), "write to closed pipe failed");
        }

        try {
            // Check for wide characters (codepoint > 255)
            // Perl 5 auto-upgrades to UTF-8 for wide chars
            boolean hasWideChars = false;
            for (int i = 0; i < string.length(); i++) {
                if (string.charAt(i) > 255) {
                    hasWideChars = true;
                    break;
                }
            }
            byte[] bytes;
            if (hasWideChars) {
                bytes = string.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            } else {
                bytes = new byte[string.length()];
                for (int i = 0; i < string.length(); i++) {
                    bytes[i] = (byte) string.charAt(i);
                }
            }

            // Write raw bytes to process
            process.getOutputStream().write(bytes);
            process.getOutputStream().flush();

            return scalarTrue;
        } catch (IOException e) {
            return handleIOException(e, "Write to pipe failed");
        }
    }

    /**
     * Read operation is not supported for output pipes.
     *
     * @param maxBytes the maximum number of bytes to read (ignored)
     * @param charset  the character encoding (ignored)
     * @return RuntimeScalar with empty string to signal EOF/error
     */
    @Override
    public RuntimeScalar doRead(int maxBytes, Charset charset) {
        // Set error in $! but return empty string to signal EOF
        handleIOException(new IOException("Cannot read from output pipe"), "read from output pipe failed");
        return new RuntimeScalar(""); // Return empty string to break readline loop
    }

    /**
     * Closes the pipe and terminates the process if still running.
     *
     * @return RuntimeScalar with true on success
     */
    @Override
    public RuntimeScalar close() {
        if (isClosed) {
            return scalarTrue;
        }

        try {
            // Close the writer to signal EOF to the process
            if (writer != null) {
                writer.close();
            }

            // Wait for the process to complete. waitFor() returns immediately
            // for an already-exited child, which still needs to be reaped so
            // close() can report the correct pipe status.
            if (process != null) {
                try {
                    exitCode = process.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // Force termination if interrupted
                    process.destroyForcibly();
                    exitCode = -1;
                }
            }
            joinPump(outputThread);
            joinPump(errorThread);
            releaseBorrowedDestinations();
            getGlobalVariable("main::?").set(ProcessExitStatus.toPerlWaitStatus(exitCode));

            isClosed = true;
            return exitCode == 0 ? scalarTrue : scalarFalse;
        } catch (IOException e) {
            return handleIOException(e, "close pipe failed");
        }
    }

    private static void joinPump(Thread pump) {
        if (pump == null || pump == Thread.currentThread()) return;
        try {
            pump.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * EOF for output pipes - always true since you can't read from write-only pipes.
     *
     * @return RuntimeScalar with true (always EOF for read operations on write-only pipes)
     */
    @Override
    public RuntimeScalar eof() {
        // For write-only pipes, reading should always be considered EOF
        // This ensures readline operations terminate properly
        return new RuntimeScalar(true);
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
     * Flushes any buffered data to the process.
     *
     * @return RuntimeScalar with true on success
     */
    @Override
    public RuntimeScalar flush() {
        if (isClosed) {
            return scalarTrue;
        }

        try {
            if (writer != null) {
                writer.flush();
            }
            return scalarTrue;
        } catch (IOException e) {
            return handleIOException(e, "flush pipe failed");
        }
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

    /**
     * Checks if the pipe has been closed.
     *
     * @return true if the pipe is closed, false otherwise
     */
    public boolean isClosed() {
        return isClosed;
    }

    @Override
    public RuntimeScalar syswrite(String data) {
        try {
            // Convert string to bytes
            byte[] bytes = new byte[data.length()];
            for (int i = 0; i < data.length(); i++) {
                bytes[i] = (byte) (data.charAt(i) & 0xFF);
            }

            process.getOutputStream().write(bytes);
            process.getOutputStream().flush();

            return new RuntimeScalar(bytes.length);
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
                    pbEnv.put(environmentStringForProcess(new RuntimeScalar(entry.getKey())), value);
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
}
