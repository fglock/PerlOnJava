package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.PriorityQueue;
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
            // A stash view builds its typeglobs from the tables walked above;
            // enumerating it rescans every global symbol. The non-glob
            // values it can expose are walked once below instead.
            if (hash.elements instanceof HashSpecialVariable special && special.isStashView()) {
                continue;
            }
            for (RuntimeScalar elem : new ArrayList<>(hash.elements.values())) {
                destroyIfTracked(elem, visited, deferredCodeCleanup);
            }
        }
        for (RuntimeScalar value : GlobalVariable.stashViewValueSnapshot()) {
            destroyIfTracked(value, visited, deferredCodeCleanup);
        }

        // Perl's refcount cycles remain alive until process shutdown. Visit
        // live entries from the weak registry after ordinary global roots so
        // their methods and captured code are still available. A thread runtime
        // has cloned roots that may still be owned by its parent; shared objects
        // use their separate cross-thread lifetime accounting.
        ArrayList<RuntimeBase> destroyables = DestroyDispatch.snapshotGlobalDestroyables();
        PerlRuntime runtime = PerlRuntime.current();
        boolean singleThreaded = runtime.perlThreadId() == 0
                && runtime.threadRegistry().size() == 0
                && !runtime.threadRegistry().hasThreadHistory();
        if (singleThreaded) {
            // Order enclosing aggregates before their children. Shared values
            // use their separate cross-thread lifetime accounting. Cyclic
            // lexical owners also need this order to preserve Perl's reverse
            // blessing order at shutdown.
            for (RuntimeBase base : orderByContainerOwnership(destroyables)) {
                if (!base.threadShared && (hasOnlyContainerReferenceOwners(base)
                        || participatesInOwnerCycle(base))) {
                    destroyBaseIfTracked(base, visited, deferredCodeCleanup);
                }
            }
        }
        // A lexical cycle may not have a package-stash root. Preserve reverse
        // blessing order for those cycles and leave shared values with live Perl
        // owners in another thread for that runtime's teardown.
        if (!singleThreaded) {
            for (int i = destroyables.size() - 1; i >= 0; i--) {
                RuntimeBase referent = destroyables.get(i);
                if (!participatesInOwnerCycle(referent)) continue;
                if (referent.threadShared && referent.hasPerlStrongOwner()) continue;
                destroyBaseIfTracked(referent, visited, deferredCodeCleanup);
            }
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

    /** Order container owners before values whose DESTROY methods they manage. */
    private static ArrayList<RuntimeBase> orderByContainerOwnership(
            ArrayList<RuntimeBase> candidates) {
        int size = candidates.size();
        if (size < 2) return candidates;

        IdentityHashMap<RuntimeBase, Integer> indexByCandidate = new IdentityHashMap<>();
        for (int i = 0; i < size; i++) indexByCandidate.put(candidates.get(i), i);

        ArrayList<List<Integer>> children = new ArrayList<>(size);
        ArrayList<List<Integer>> owners = new ArrayList<>(size);
        ArrayList<Set<Integer>> uniqueChildren = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            children.add(new ArrayList<>());
            owners.add(new ArrayList<>());
            uniqueChildren.add(new HashSet<>());
        }

        for (int childIndex = 0; childIndex < size; childIndex++) {
            RuntimeBase child = candidates.get(childIndex);
            Set<RuntimeBase> containerOwners =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            Set<RuntimeScalar> visitedScalars =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            for (PerlOwnerSlot slot : child.ownerSlotArraySnapshot()) {
                if (!slot.isActive()) continue;
                if (slot.kind() == PerlOwnerSlot.Kind.SCALAR_REFERENCE_CONTENTS) {
                    collectAggregateOwners(slot.scalarContentsOwner(), visitedScalars,
                            containerOwners);
                } else if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                    collectAggregateOwners(slot.untrackedScalarOwner(), visitedScalars,
                            containerOwners);
                } else {
                    RuntimeBase owner = aggregateOwner(slot);
                    if (owner != null) containerOwners.add(owner);
                }
                collectAggregateOwners(slot.countedScalarOwner(), visitedScalars,
                        containerOwners);
            }
            for (RuntimeBase owner : containerOwners) {
                Integer ownerIndex = indexByCandidate.get(owner);
                addOwnershipEdge(ownerIndex, childIndex, uniqueChildren, children, owners);
            }
        }

        // Some blessed hash and array referents carry element owner slots whose
        // weak aggregate association has already been cleared. The live object
        // storage still gives the owner relation needed to sequence destructors.
        for (int ownerIndex = 0; ownerIndex < size; ownerIndex++) {
            RuntimeBase owner = candidates.get(ownerIndex);
            if (owner instanceof RuntimeArray array) {
                for (RuntimeScalar value : new ArrayList<>(array.elements)) {
                    addStoredReferenceEdge(value, ownerIndex, indexByCandidate,
                            uniqueChildren, children, owners);
                }
            } else if (owner instanceof RuntimeHash hash) {
                for (RuntimeScalar value : new ArrayList<>(hash.elements.values())) {
                    addStoredReferenceEdge(value, ownerIndex, indexByCandidate,
                            uniqueChildren, children, owners);
                }
            }
        }

        // Collapse cycles into components so owned acyclic values remain after
        // the cycle that retains them, regardless of registry iteration order.
        boolean[] seen = new boolean[size];
        ArrayList<Integer> finishOrder = new ArrayList<>(size);
        for (int start = 0; start < size; start++) {
            if (!seen[start]) appendFinishOrder(start, children, seen, finishOrder);
        }

        int[] componentFor = new int[size];
        java.util.Arrays.fill(componentFor, -1);
        ArrayList<List<Integer>> componentMembers = new ArrayList<>();
        for (int i = finishOrder.size() - 1; i >= 0; i--) {
            int start = finishOrder.get(i);
            if (componentFor[start] >= 0) continue;
            int component = componentMembers.size();
            ArrayList<Integer> members = new ArrayList<>();
            ArrayDeque<Integer> pending = new ArrayDeque<>();
            pending.push(start);
            componentFor[start] = component;
            while (!pending.isEmpty()) {
                int current = pending.pop();
                members.add(current);
                for (int owner : owners.get(current)) {
                    if (componentFor[owner] >= 0) continue;
                    componentFor[owner] = component;
                    pending.push(owner);
                }
            }
            // A strongly connected group has no acyclic owner order. Break
            // its cycle by the most recently registered object first, which
            // matches Perl's reverse blessing order at global shutdown.
            members.sort(Collections.reverseOrder());
            componentMembers.add(members);
        }

        int componentCount = componentMembers.size();
        ArrayList<Set<Integer>> componentChildren = new ArrayList<>(componentCount);
        int[] componentOwnerCount = new int[componentCount];
        int[] firstCandidateIndex = new int[componentCount];
        for (int component = 0; component < componentCount; component++) {
            componentChildren.add(new HashSet<>());
            firstCandidateIndex[component] = componentMembers.get(component).getFirst();
        }
        for (int owner = 0; owner < size; owner++) {
            int ownerComponent = componentFor[owner];
            for (int child : children.get(owner)) {
                int childComponent = componentFor[child];
                if (ownerComponent != childComponent
                        && componentChildren.get(ownerComponent).add(childComponent)) {
                    componentOwnerCount[childComponent]++;
                }
            }
        }

        PriorityQueue<Integer> ready = new PriorityQueue<>(
                (left, right) -> Integer.compare(
                        firstCandidateIndex[left], firstCandidateIndex[right]));
        for (int component = 0; component < componentCount; component++) {
            if (componentOwnerCount[component] == 0) ready.add(component);
        }

        ArrayList<RuntimeBase> ordered = new ArrayList<>(size);
        while (!ready.isEmpty()) {
            int component = ready.remove();
            List<Integer> members = componentMembers.get(component);
            Set<Integer> memberSet = new HashSet<>(members);
            int[] internalOwnerCount = new int[size];
            for (int owner : members) {
                for (int child : children.get(owner)) {
                    if (memberSet.contains(child)) internalOwnerCount[child]++;
                }
            }
            PriorityQueue<Integer> internalReady = new PriorityQueue<>();
            Set<Integer> emitted = new HashSet<>();
            for (int member : members) {
                if (internalOwnerCount[member] == 0) internalReady.add(member);
            }
            while (emitted.size() < members.size()) {
                // A strongly connected group has no complete topological order.
                // Break only the remaining cycle, while preserving every owner
                // dependency that can still be honored.
                if (internalReady.isEmpty()) {
                    for (int member : members) {
                        if (!emitted.contains(member)) {
                            internalReady.add(member);
                            break;
                        }
                    }
                }
                int member = internalReady.remove();
                if (!emitted.add(member)) continue;
                ordered.add(candidates.get(member));
                for (int child : children.get(member)) {
                    if (memberSet.contains(child) && !emitted.contains(child)
                            && --internalOwnerCount[child] == 0) {
                        internalReady.add(child);
                    }
                }
            }
            for (int child : componentChildren.get(component)) {
                if (--componentOwnerCount[child] == 0) ready.add(child);
            }
        }
        return ordered.size() == size ? ordered : candidates;
    }

    private static void appendFinishOrder(
            int start, List<List<Integer>> children, boolean[] seen,
            ArrayList<Integer> finishOrder) {
        ArrayDeque<int[]> pending = new ArrayDeque<>();
        pending.push(new int[] {start, 0});
        seen[start] = true;
        while (!pending.isEmpty()) {
            int[] frame = pending.peek();
            List<Integer> next = children.get(frame[0]);
            if (frame[1] < next.size()) {
                int child = next.get(frame[1]++);
                if (!seen[child]) {
                    seen[child] = true;
                    pending.push(new int[] {child, 0});
                }
            } else {
                finishOrder.add(frame[0]);
                pending.pop();
            }
        }
    }

    private static RuntimeBase aggregateOwner(PerlOwnerSlot slot) {
        return switch (slot.kind()) {
            case ARRAY_ELEMENT, HASH_ELEMENT -> slot.countedAggregateOwner();
            case ARRAY_ALIAS_CELL -> slot.arrayAliasOwner();
            case HASH_ALIAS_CELL -> slot.hashAliasOwner();
            default -> null;
        };
    }

    private static void collectAggregateOwners(
            RuntimeScalar scalar, Set<RuntimeScalar> visited,
            Set<RuntimeBase> owners) {
        if (scalar == null || !visited.add(scalar)) return;
        for (PerlOwnerSlot slot : scalar.ownerSlotArraySnapshot()) {
            if (!slot.isActive()) continue;
            if (slot.kind() == PerlOwnerSlot.Kind.SCALAR_REFERENCE_CONTENTS) {
                collectAggregateOwners(slot.scalarContentsOwner(), visited, owners);
            } else if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                collectAggregateOwners(slot.untrackedScalarOwner(), visited, owners);
            } else {
                RuntimeBase owner = aggregateOwner(slot);
                if (owner != null) owners.add(owner);
            }
            collectAggregateOwners(slot.countedScalarOwner(), visited, owners);
        }
    }

    private static void addStoredReferenceEdge(
            RuntimeScalar value, int ownerIndex,
            IdentityHashMap<RuntimeBase, Integer> indexByCandidate,
            ArrayList<Set<Integer>> uniqueChildren,
            ArrayList<List<Integer>> children,
            ArrayList<List<Integer>> owners) {
        if (value == null || (value.type & RuntimeScalarType.REFERENCE_BIT) == 0
                || !(value.value instanceof RuntimeBase child)) {
            return;
        }
        Integer childIndex = indexByCandidate.get(child);
        addOwnershipEdge(ownerIndex, childIndex == null ? -1 : childIndex,
                uniqueChildren, children, owners);
    }

    private static void addOwnershipEdge(
            Integer ownerIndex, int childIndex,
            ArrayList<Set<Integer>> uniqueChildren,
            ArrayList<List<Integer>> children,
            ArrayList<List<Integer>> owners) {
        if (ownerIndex == null || childIndex < 0
                || !uniqueChildren.get(ownerIndex).add(childIndex)) {
            return;
        }
        children.get(ownerIndex).add(childIndex);
        owners.get(childIndex).add(ownerIndex);
    }

    private static boolean hasOnlyContainerReferenceOwners(RuntimeBase base) {
        boolean hasContainerOwner = false;
        for (PerlOwnerSlot.Kind kind : PerlOwnerSlot.Kind.values()) {
            int count = base.ownerSlotCount(kind);
            if (count == 0) continue;
            switch (kind) {
                case ARRAY_ELEMENT, HASH_ELEMENT, ARRAY_ALIAS_CELL, HASH_ALIAS_CELL,
                        SCALAR_REFERENCE_CONTENTS, UNTRACKED_REFERENCE -> hasContainerOwner = true;
                default -> { return false; }
            }
        }
        return hasContainerOwner;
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
                    || code.cvStartFile.startsWith("jar:")
                    || code.cvStartFile.startsWith("jar-resource:")) return;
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
