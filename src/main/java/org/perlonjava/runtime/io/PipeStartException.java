package org.perlonjava.runtime.io;

import java.io.IOException;

/** Identifies an exec failure in a direct pipe open. */
public final class PipeStartException extends IOException {

    private final String executable;

    private PipeStartException(String executable, IOException cause) {
        super(cause.getMessage(), cause);
        this.executable = executable;
    }

    public String executable() {
        return executable;
    }

    static Process start(ProcessBuilder builder, String executable) throws IOException {
        try {
            return builder.start();
        } catch (IOException e) {
            if (executable == null) {
                throw e;
            }
            throw new PipeStartException(executable, e);
        }
    }
}
