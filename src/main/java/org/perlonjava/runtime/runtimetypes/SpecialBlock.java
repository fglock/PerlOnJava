package org.perlonjava.runtime.runtimetypes;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;

/**
 * The SpecialBlock class manages different types of code blocks (end, init, check, and unitcheck)
 * that can be saved and executed in a specific order. This class provides methods to save and run
 * these blocks, ensuring they are executed based on their defined order and conditions.
 * <p>
 * The order of execution is influenced by how each queue is consumed:
 * - END blocks are stored newest-first and consumed from the front.
 * - INIT blocks are stored newest-first and consumed from the back.
 * - CHECK blocks are stored oldest-first and consumed from the back.
 */
public class SpecialBlock {
    /** Exit status observed from the target Perl 5.45.4 END-call failure path. */
    public static final int END_FAILURE_EXIT_STATUS = 22;


    /** Identifies a failure raised while dispatching a deferred phaser. */
    public static final class DeferredPhaseException extends RuntimeException {
        private final String phase;

        public DeferredPhaseException(String phase, Throwable cause) {
            super(cause);
            this.phase = phase;
        }

        public String phase() {
            return phase;
        }
    }

    // Arrays to store different types of blocks
    public static RuntimeArray getEndBlocks() {
        return PerlRuntime.current().executionState().endBlocks;
    }

    public static RuntimeArray getInitBlocks() {
        return PerlRuntime.current().executionState().initBlocks;
    }

    public static RuntimeArray getCheckBlocks() {
        return PerlRuntime.current().executionState().checkBlocks;
    }

    /**
     * Saves a code reference to the endBlocks array.
     * Blocks are added using `unshift`, meaning they will be executed in LIFO order
     * when runEndBlocks() removes from the front. This layout also matches Perl's
     * B::end_av behavior: code that appends to the exposed END queue while END
     * blocks are running fires after the remaining queued END blocks.
     *
     * @param codeRef the code reference to be saved
     */
    public static void saveEndBlock(RuntimeScalar codeRef) {
        RuntimeArray.unshift(getEndBlocks(), codeRef);
    }

    /** Return whether {@code code} still has a current strong slot in the END queue. */
    static boolean hasPendingEndBlock(RuntimeCode code) {
        if (code == null) return false;
        RuntimeArray endBlocks = getEndBlocks();
        for (RuntimeScalar block : endBlocks.elements) {
            if (block == null || block.value != code || block.containerOwner != endBlocks
                    || !endBlocks.elements.contains(block)) {
                continue;
            }
            if (RuntimeArray.hasCurrentCountedArrayElementOwner(endBlocks, block)) {
                return true;
            }
            PerlOwnerSlot untracked = block.untrackedReferenceOwnerSlot();
            if (untracked != null
                    && untracked.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE
                    && untracked.isActive()
                    && untracked.referent() == code
                    && untracked.untrackedScalarOwner() == block) {
                return true;
            }
        }
        return false;
    }

    /**
     * Saves a code reference to the initBlocks array.
     * Blocks are added using `unshift`, meaning they will be executed in FIFO order.
     *
     * @param codeRef the code reference to be saved
     */
    public static void saveInitBlock(RuntimeScalar codeRef) {
        RuntimeArray.unshift(getInitBlocks(), codeRef);
    }

    /**
     * Saves a code reference to the checkBlocks array.
     * Blocks are added using `push`, meaning they will be executed in LIFO order.
     *
     * @param codeRef the code reference to be saved
     */
    public static void saveCheckBlock(RuntimeScalar codeRef) {
        RuntimeArray.push(getCheckBlocks(), codeRef);
    }

    /**
     * Executes all code blocks stored in the endBlocks array in LIFO order.
     * 
     * @param resetChildStatus if true, reset $? to 0 before running END blocks (normal exit).
     *                         if false, preserve $? (die/exception path).
     */
    public static Throwable runEndBlocks(boolean resetChildStatus) {
        if (resetChildStatus) {
            // Reset $? to 0 before END blocks run (Perl semantics for normal exit)
            // This ensures END blocks see $? = 0 unless they explicitly set it
            getGlobalVariable("main::?").set(0);
        }
        
        Throwable firstFailure = null;
        RuntimeArray endBlocks = getEndBlocks();
        while (!endBlocks.isEmpty()) {
            RuntimeScalar queuedBlock = endBlocks.elements.getFirst();
            RuntimeCode queuedCode = queuedBlock != null
                    && queuedBlock.value instanceof RuntimeCode runtimeCode
                    ? runtimeCode : null;
            // Transfer lifetime across shift: releasing the array-element
            // owner can run deferred CODE cleanup before RuntimeCode.apply()
            // installs its ordinary active-frame identity.
            PerlOwnerSlot executionOwner = null;
            if (queuedCode != null) {
                executionOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ACTIVE_CODE);
                executionOwner.acquireActiveCodeIdentity(queuedCode);
            }
            try {
                RuntimeScalar block = RuntimeArray.shift(endBlocks);
                if (block.getDefinedBoolean()) {
                    RuntimeCode.apply(block, new RuntimeArray(), RuntimeContextType.VOID);
                }
            } catch (PerlExitException exit) {
                // exit() recursively drains the remaining queue. It is a
                // control signal, not a failing END callback.
                throw exit;
            } catch (Throwable failure) {
                if (firstFailure == null) firstFailure = failure;
                String message = ErrorMessageUtil.stringifyException(failure);
                System.err.print(message);
                if (!message.endsWith("\n")) System.err.println();
                System.err.println("END failed--call queue aborted.");
            } finally {
                if (executionOwner != null) executionOwner.release();
            }
        }
        return firstFailure;
    }

    /**
     * Executes all code blocks stored in the endBlocks array in LIFO order.
     * Resets $? to 0 before running (normal exit behavior).
     */
    public static Throwable runEndBlocks() {
        return runEndBlocks(true);
    }

    /**
     * Executes all code blocks stored in the initBlocks array in FIFO order.
     */
    public static void runInitBlocks() {
        RuntimeArray initBlocks = getInitBlocks();
        while (!initBlocks.isEmpty()) {
            RuntimeScalar block = RuntimeArray.pop(initBlocks);
            if (block.getDefinedBoolean()) {
                try {
                    RuntimeCode.apply(block, new RuntimeArray(), RuntimeContextType.VOID);
                } catch (PerlExitException exit) {
                    throw exit;
                } catch (Throwable failure) {
                    throw new DeferredPhaseException("INIT", failure);
                }
            }
        }
    }

    /**
     * Executes all code blocks stored in the checkBlocks array in LIFO order.
     */
    public static void runCheckBlocks() {
        RuntimeArray checkBlocks = getCheckBlocks();
        while (!checkBlocks.isEmpty()) {
            RuntimeScalar block = RuntimeArray.pop(checkBlocks);
            if (block.getDefinedBoolean()) {
                ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
                String callerPackage = executionState.currentCallerPackage.toString();
                String blockPackage = block.value instanceof RuntimeCode code
                        ? code.packageName : null;
                try {
                    if (blockPackage != null && !blockPackage.isBlank()) {
                        executionState.currentCallerPackage.setInternalPackageName(blockPackage);
                    }
                    RuntimeCode.apply(block, new RuntimeArray(), RuntimeContextType.VOID);
                } catch (PerlExitException exit) {
                    throw exit;
                } catch (Throwable failure) {
                    throw new DeferredPhaseException("CHECK", failure);
                } finally {
                    executionState.currentCallerPackage.setInternalPackageName(callerPackage);
                }
            }
        }
    }

    /**
     * Executes all code blocks stored in the provided unitcheckBlocks array in LIFO order.
     *
     * @param unitcheckBlocks the array of code blocks to be executed
     */
    public static void runUnitcheckBlocks(RuntimeArray unitcheckBlocks) {
        while (!unitcheckBlocks.isEmpty()) {
            RuntimeScalar block = RuntimeArray.pop(unitcheckBlocks);
            if (block.getDefinedBoolean()) {
                try {
                    RuntimeCode.apply(block, new RuntimeArray(), RuntimeContextType.VOID);
                } catch (PerlExitException exit) {
                    throw exit;
                } catch (Throwable failure) {
                    throw new DeferredPhaseException("UNITCHECK", failure);
                }
            }
        }
    }
}
