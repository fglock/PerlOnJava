package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Handles global destruction at program exit.
 * <p>
 * Walks all package stashes and global variables to find blessed objects
 * whose count tracking is active and still need DESTROY. This covers globals, stash
 * entries, and values inside global arrays and hashes.
 * <p>
 * Matches Perl 5 behavior where global destruction runs after END blocks.
 */
public class GlobalDestruction {

    /**
     * Run global destruction: walk all global variables and call DESTROY
     * on any tracked blessed references that haven't been destroyed yet.
     */
    public static void runGlobalDestruction() {
        // Set ${^GLOBAL_PHASE} to "DESTRUCT"
        PerlRuntime.current().executionState.globalDestruction = true;
        GlobalVariable.getGlobalVariable(GlobalContext.GLOBAL_PHASE).set("DESTRUCT");
        Set<RuntimeBase> visited =
                Collections.newSetFromMap(new IdentityHashMap<>());
        Set<RuntimeCode> deferredCodeCleanup =
                Collections.newSetFromMap(new IdentityHashMap<>());

        // Snapshot the collections before iterating: a DESTROY callback may
        // mutate GlobalVariable.{globalVariables,globalArrays,globalHashes}
        // (e.g. by creating a new tied variable, opening/closing handles,
        // or installing END-like cleanup), which would otherwise raise
        // ConcurrentModificationException. Real-world trigger: exit(N)
        // while holding a System::Command object whose Reaper's DESTROY
        // spawns further cleanup. See dev/modules/git_modules_support.md.

        // Walk all global scalars
        for (RuntimeScalar val : new ArrayList<>(GlobalVariable.scalarSlots().values())) {
            destroyIfTracked(val, visited, deferredCodeCleanup);
        }

        // CODE slots are kept in a separate namespace map from ordinary
        // package variables. They are also the roots for closures whose pads
        // may contain the last blessed object reference.
        for (RuntimeScalar code : new ArrayList<>(GlobalVariable.globalCodeRefValuesView())) {
            if (code != null && code.value instanceof RuntimeCode runtimeCode) {
                runtimeCode.releaseCaptures();
            }
            destroyIfTracked(code, visited, deferredCodeCleanup);
        }

        // A typeglob can install a blessed array reference as the package's
        // array storage itself. Its package owner keeps that object alive
        // until this boundary, so dispatch the direct root before examining
        // its elements.
        for (RuntimeArray arr : new ArrayList<>(GlobalVariable.globalArrays.values())) {
            if (arr == null) continue;  // defensive: rare null entries seen during END
            if (arr.blessId != 0 && !arr.destroyFired) {
                destroyBaseIfTracked(arr, visited, deferredCodeCleanup);
            }
            // Skip tied arrays — iterating them calls FETCHSIZE/FETCH on the
            // tie object, which may already be destroyed or invalid at global
            // destruction time (e.g., broken ties from eval+last).  The tie
            // wrapper itself remains the array's owner of the handler, so
            // release it just as we do for tied hashes below.
            if (arr.type == RuntimeArray.TIED_ARRAY) {
                if (arr.elements instanceof TieArray tieArray) {
                    tieArray.releaseTiedObject();
                }
                continue;
            }
            for (RuntimeScalar elem : new ArrayList<>(arr.elements)) {
                destroyIfTracked(elem, visited, deferredCodeCleanup);
            }
        }

        // A typeglob can install a blessed hash reference as the package's
        // hash storage itself. Handle that direct package root before its
        // stored values.
        for (RuntimeHash hash : new ArrayList<>(GlobalVariable.globalHashes.values())) {
            if (hash == null) continue;  // defensive
            if (hash.blessId != 0 && !hash.destroyFired) {
                destroyBaseIfTracked(hash, visited, deferredCodeCleanup);
            }
            // Skip tied hashes — iterating them dispatches through FIRSTKEY/
            // NEXTKEY/FETCH which may fail if the tie object is already gone.
            // The tie handler itself is still owned by the global hash, though,
            // and must be released so its DESTROY method runs at process exit.
            if (hash.type == RuntimeHash.TIED_HASH) {
                if (hash.elements instanceof TieHash tieHash) {
                    tieHash.releaseTiedObject();
                }
                continue;
            }
            for (RuntimeScalar elem : new ArrayList<>(hash.elements.values())) {
                destroyIfTracked(elem, visited, deferredCodeCleanup);
            }
        }

        // The weak registry retains no objects and also lists lexical cycles
        // that are no longer reachable from a package stash. Package-rooted
        // objects have already been visited above; dispatch only objects still
        // participating in an owner cycle, in reverse blessing order.
        ArrayList<RuntimeBase> destroyables = DestroyDispatch.snapshotGlobalDestroyables();
        for (int i = destroyables.size() - 1; i >= 0; i--) {
            RuntimeBase referent = destroyables.get(i);
            if (!participatesInOwnerCycle(referent)) continue;
            // A child interpreter can finish while a shared object is still
            // owned by a parent thread. Global teardown must not consume that
            // other thread's live Perl reference; the final owner will run its
            // destructor when its own runtime exits.
            if (referent.threadShared && referent.hasPerlStrongOwner()) continue;
            destroyBaseIfTracked(referent, visited, deferredCodeCleanup);
        }

        // Perl treats its standard output handle as an IO::Handle object at
        // global destruction.  Closing the Java stream alone skips a Perl
        // IO::Handle::DESTROY method, which is observable (and in particular
        // may still use regex state and print to STDOUT).  Dispatch it before
        // RuntimeIO.closeAllHandles() closes the stream.
        destroyStandardOutputHandle(visited);

        // Let blessed objects in package aggregates finish DESTROY before
        // releasing the CODE slots their methods use. Global stashes and
        // method caches are walked in an order where eager CV cleanup here
        // would clear imported direct-call owners before objects in global
        // arrays and hashes receive their destructor call.
        MortalList.flush();
        for (RuntimeCode code : deferredCodeCleanup) {
            DestroyDispatch.callDestroy(code);
        }
        // Releasing a global closure can enqueue the final decrement for a
        // captured lexical. Drain that decrement before global teardown ends.
        MortalList.flush();
    }

    private static void destroyStandardOutputHandle(Set<RuntimeBase> visited) {
        RuntimeGlob stdout = GlobalVariable.getGlobalIO("main::STDOUT");
        if (stdout.destroyFired) return;

        int blessId = stdout.blessId;
        if (blessId == 0) {
            blessId = NameNormalizer.getBlessId("IO::Handle");
            RuntimeScalar destroy = InheritanceResolver.findMethodInHierarchy(
                    "DESTROY", "IO::Handle", null, 0);
            if (destroy == null || !(destroy.value instanceof RuntimeCode code)
                    || !code.defined()
                    // The bundled fallback has no Perl-visible standard-handle
                    // destructor semantics.  Dispatch only an application/module
                    // definition, such as the override exercised by op/ref.t.
                    || code.cvStartFile.startsWith("jar:")) return;
            stdout.setBlessId(blessId);
        }
        if (!visited.add(stdout)) return;
        DestroyDispatch.callDestroy(stdout);
    }

    /**
     * Call DESTROY on a blessed scalar cell or a tracked blessed reference
     * held by a scalar.
     */
    private static void destroyIfTracked(
            RuntimeScalar val,
            Set<RuntimeBase> visited,
            Set<RuntimeCode> deferredCodeCleanup) {
        // `*name = bless \\$cell, $class` installs the blessed scalar cell as
        // the package's SCALAR slot. It is the object root itself, rather than
        // a reference value stored inside an unblessed scalar wrapper.
        if (val != null && val.blessId != 0 && !val.destroyFired) {
            destroyBaseIfTracked(val, visited, deferredCodeCleanup);
            return;
        }
        if (val != null
                && (val.type & RuntimeScalarType.REFERENCE_BIT) != 0
                && val.value instanceof RuntimeBase base
                // A global object can be blessed before its class installs
                // DESTROY.  Its initial transient cleanup then leaves the
                // object untracked, but a later method
                // definition must still be observed at global destruction.
                && (base.isRefCountTracked() || (base.blessId != 0 && !base.destroyFired))) {
            destroyBaseIfTracked(base, visited, deferredCodeCleanup);
        }
    }

    private static void destroyBaseIfTracked(
            RuntimeBase base,
            Set<RuntimeBase> visited,
            Set<RuntimeCode> deferredCodeCleanup) {
        if (base == null
                || (!base.isRefCountTracked() && (base.blessId == 0 || base.destroyFired))
                || !visited.add(base)) {
            return;
        }
        if (base instanceof RuntimeCode code) {
            code.releaseCaptures();
            if (base.blessId == 0) {
                // Methods remain callable while global aggregates dispatch
                // destructors. Retire their state only after those roots have
                // had their final DESTROY opportunity.
                deferredCodeCleanup.add(code);
                return;
            }
        }
        if (base.blessId != 0 || WeakRefRegistry.hasWeakRefsTo(base) || base instanceof RuntimeCode) {
            DestroyDispatch.callDestroy(base);
            return;
        }
        if (base instanceof RuntimeArray arr) {
            for (RuntimeScalar elem : new ArrayList<>(arr.elements)) {
                destroyIfTracked(elem, visited, deferredCodeCleanup);
            }
        } else if (base instanceof RuntimeHash hash) {
            for (RuntimeScalar elem : new ArrayList<>(hash.elements.values())) {
                destroyIfTracked(elem, visited, deferredCodeCleanup);
            }
        }
    }

    private static boolean participatesInOwnerCycle(RuntimeBase start) {
        if (start == null) return false;
        Set<RuntimeBase> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<RuntimeBase> pending = new ArrayDeque<>();
        visited.add(start);
        pending.addLast(start);
        while (!pending.isEmpty()) {
            RuntimeBase current = pending.removeLast();
            for (PerlOwnerSlot slot : current.ownerSlotSnapshot()) {
                if (!slot.isActive() || slot.referent() != current) continue;
                RuntimeScalar owner = slot.countedScalarOwner();
                if (owner == null) owner = slot.untrackedScalarOwner();
                if (owner == null || owner.value != current) continue;
                RuntimeBase container = owner.containerOwner;
                if (container == start) return true;
                if (container != null && visited.add(container)) pending.addLast(container);
            }
        }
        return false;
    }

}
