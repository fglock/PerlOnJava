package org.perlonjava.runtime.io;

import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;

/**
 * Maps simulated file descriptor numbers to {@link IOHandle} objects.
 *
 * <h3>Why this exists</h3>
 * <p>Java doesn't expose real POSIX file descriptors. Perl code, however, relies on
 * numeric fd values for operations like {@code fileno()}, {@code select()}, and
 * {@code open(FH, ">&=", $fd)}. This table assigns sequential integers starting
 * from 3 (0, 1, 2 are reserved for stdin, stdout, stderr) and provides fd→IOHandle
 * lookup.</p>
 *
 * <h3>Relationship to other fd registries</h3>
 * <p>There are <b>three</b> fd-related registries in the system, each serving a
 * different purpose:</p>
 * <table border="1">
 *   <tr><th>Registry</th><th>Maps</th><th>Used by</th></tr>
 *   <tr>
 *     <td>{@code FileDescriptorTable} (this class)</td>
 *     <td>fd → {@link IOHandle}</td>
 *     <td>{@code select()}, {@link DupIOHandle} registration</td>
 *   </tr>
 *   <tr>
 *     <td>{@code RuntimeIO.filenoToIO}</td>
 *     <td>fd → {@link RuntimeIO}</td>
 *     <td>{@link IOOperator#findFileHandleByDescriptor(int)} fallback</td>
 *   </tr>
 *   <tr>
 *     <td>{@code IOOperator.fileDescriptorMap}</td>
 *     <td>fd → {@link RuntimeIO}</td>
 *     <td>{@link IOOperator#findFileHandleByDescriptor(int)} first check</td>
 *   </tr>
 * </table>
 *
 * <p>These registries are kept in sync via {@link #advancePast(int)} and
 * {@link RuntimeIO#advanceFilenoCounterPast(int)} to prevent fd collisions between
 * handles allocated by different subsystems (e.g., DupIOHandle vs. socket/pipe).</p>
 *
 * <h3>Thread safety</h3>
 * <p>Uses {@link ConcurrentHashMap} and {@link AtomicInteger} for thread-safe access.</p>
 *
 * @see DupIOHandle        uses this table for fd allocation and registration
 * @see IOOperator         uses this table indirectly via DupIOHandle
 * @see RuntimeIO          parallel fd→RuntimeIO registry for higher-level lookups
 */
public class FileDescriptorTable {

    /** Next fd to allocate. Starts at 3 (0=stdin, 1=stdout, 2=stderr are reserved). */
    private static IORuntimeRegistryState state() {
        return PerlRuntime.current().ioRegistryState;
    }

    /**
     * Register an IOHandle and return its FD number.
     * If the handle was already registered, returns the existing FD.
     *
     * @param handle the IOHandle to register
     * @return the file descriptor number
     */
    public static int register(IOHandle handle) {
        IORuntimeRegistryState state = state();
        int identity = System.identityHashCode(handle);
        Integer existing = state.handleToFd.get(identity);
        if (existing != null) {
            return existing;
        }
        int fd = state.nextFd.getAndIncrement();
        state.fdToHandle.put(fd, handle);
        state.handleToFd.put(identity, fd);
        // Keep RuntimeIO in sync to prevent fd collisions with socket()/socketpair()
        RuntimeIO.advanceFilenoCounterPast(fd);
        return fd;
    }

    /**
     * Register an IOHandle at a specific FD number.
     * Used when wrapping an existing handle (e.g., for dup) to preserve its fd number.
     * Replaces any existing handle at that fd.
     *
     * @param fd     the file descriptor number to register at
     * @param handle the IOHandle to register
     */
    public static void registerAt(int fd, IOHandle handle) {
        IORuntimeRegistryState state = state();
        // Remove any previous handle at this fd
        IOHandle oldHandle = state.fdToHandle.put(fd, handle);
        if (oldHandle != null) {
            state.handleToFd.remove(System.identityHashCode(oldHandle));
        }
        state.handleToFd.put(System.identityHashCode(handle), fd);
        // Ensure nextFd is past this fd
        state.nextFd.updateAndGet(current -> Math.max(current, fd + 1));
        RuntimeIO.advanceFilenoCounterPast(fd);
    }

    /**
     * Advances the nextFd counter past the given fd value.
     * Called by RuntimeIO.assignFileno() to keep the two fd allocation
     * systems in sync and prevent fd collisions.
     *
     * @param fd the fd value to advance past
     */
    public static void advancePast(int fd) {
        state().nextFd.updateAndGet(current -> Math.max(current, fd + 1));
    }

    /**
     * Returns the next fd number that would be allocated, without actually allocating it.
     * Useful as a fallback when the original fd is unknown.
     */
    public static int nextFdValue() {
        return state().nextFd.get();
    }

    /**
     * Look up an IOHandle by its FD number.
     *
     * @param fd the file descriptor number
     * @return the IOHandle, or null if not found
     */
    public static IOHandle getHandle(int fd) {
        return state().fdToHandle.get(fd);
    }

    /**
     * Remove a handle from the table (e.g., on close).
     *
     * @param fd the file descriptor number to remove
     */
    public static void unregister(int fd) {
        IORuntimeRegistryState state = state();
        IOHandle handle = state.fdToHandle.remove(fd);
        if (handle != null) {
            state.handleToFd.remove(System.identityHashCode(handle));
        }
    }

    /** Remove the descriptor only if it still refers to the supplied handle. */
    public static void unregister(int fd, IOHandle owner) {
        IORuntimeRegistryState state = state();
        if (state.fdToHandle.remove(fd, owner)) {
            state.handleToFd.remove(System.identityHashCode(owner), fd);
        }
    }

    /**
     * Check if a read-end handle has data available without blocking.
     * Returns true if the handle is "ready for reading".
     *
     * @param handle the IOHandle to check
     * @return true if data is available or handle is at EOF/closed
     */
    public static boolean isReadReady(IOHandle handle) {
        // Unwrap DupIOHandle to check the underlying delegate
        if (handle instanceof DupIOHandle dupHandle) {
            return isReadReady(dupHandle.getDelegate());
        }
        if (handle instanceof BorrowedIOHandle borrowedHandle) {
            return isReadReady(borrowedHandle.getDelegate());
        }
        if (handle instanceof SharedTransportIOHandle sharedHandle) {
            return isReadReady(sharedHandle.getDelegate());
        }
        if (handle instanceof LayeredIOHandle layeredHandle) {
            return isReadReady(layeredHandle.getDelegate());
        }
        if (handle instanceof InternalPipeHandle pipeHandle) {
            return pipeHandle.hasDataAvailable();
        }
        if (handle instanceof ProcessInputHandle pih) {
            return pih.isReadReady();
        }
        if (handle instanceof StandardIO standardIO) {
            return standardIO.isReadReady();
        }
        if (handle instanceof NativeFdIOHandle nativeFd) {
            return FFMPosix.get().pollReadReady(nativeFd.getNativeFd());
        }
        // For unknown handle types, report as ready to avoid blocking
        return true;
    }

    /**
     * Check if a write-end handle can accept writes without blocking.
     *
     * @param handle the IOHandle to check
     * @return true if the handle can accept writes
     */
    public static boolean isWriteReady(IOHandle handle) {
        if (handle instanceof DupIOHandle dupHandle) {
            return isWriteReady(dupHandle.getDelegate());
        }
        if (handle instanceof BorrowedIOHandle borrowedHandle) {
            return isWriteReady(borrowedHandle.getDelegate());
        }
        if (handle instanceof SharedTransportIOHandle sharedHandle) {
            return isWriteReady(sharedHandle.getDelegate());
        }
        if (handle instanceof LayeredIOHandle layeredHandle) {
            return isWriteReady(layeredHandle.getDelegate());
        }
        if (handle instanceof InternalPipeHandle pipeHandle) {
            return pipeHandle.hasWriteCapacity();
        }
        // Most handles can accept writes (they buffer internally)
        return true;
    }
}
