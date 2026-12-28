package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;

public class ListOperators {
    /**
     * Perl evaluates map's input list before entering the block. Keep its
     * scalar cells and detach iteration order from a source array the block
     * may replace.
     */
    private static ElementSnapshot snapshotElements(RuntimeList runtimeList) {
        return new ElementSnapshot(runtimeList);
    }

    private static List<RuntimeScalar> snapshotValues(RuntimeList runtimeList) {
        List<RuntimeScalar> snapshot = new ArrayList<>();
        for (RuntimeScalar element : runtimeList) snapshot.add(element);
        return snapshot;
    }

    private record TemporaryGlobAliasSnapshot(
            String name, RuntimeScalar value, boolean wasTemporary) {}

    private static List<TemporaryGlobAliasSnapshot> snapshotGlobAliasGroup(String name) {
        List<TemporaryGlobAliasSnapshot> snapshots = new ArrayList<>();
        for (String alias : GlobalVariable.getGlobAliasGroup(name)) {
            snapshots.add(new TemporaryGlobAliasSnapshot(
                    alias,
                    GlobalVariable.getGlobalVariable(alias),
                    GlobalVariable.isTemporaryGlobalAlias(alias)));
        }
        return snapshots;
    }

    private static void aliasGlobAliasGroup(
            List<TemporaryGlobAliasSnapshot> snapshots, RuntimeScalar value) {
        for (TemporaryGlobAliasSnapshot snapshot : snapshots) {
            GlobalVariable.aliasTemporaryGlobalVariable(snapshot.name(), value);
        }
    }

    private static void restoreGlobAliasGroup(List<TemporaryGlobAliasSnapshot> snapshots) {
        for (TemporaryGlobAliasSnapshot snapshot : snapshots) {
            GlobalVariable.restoreTemporaryGlobalVariable(
                    snapshot.name(), snapshot.value(), snapshot.wasTemporary());
        }
    }

    /**
     * Perl's sort uses a stable natural mergesort. Keep a stable merge path
     * here so custom comparators with non-transitive results follow the same
     * comparison grouping as the Perl runtime.
     */
    private static void sortWithStableMergesort(
            List<RuntimeScalar> elements, Comparator<RuntimeScalar> comparator) {
        int size = elements.size();
        if (size < 2) return;

        Object[] source = elements.toArray();
        Object[] target = new Object[size];
        for (int width = 1; width < size; width = width > size / 2 ? size : width * 2) {
            for (int start = 0; start < size; start += width * 2) {
                int middle = Math.min(start + width, size);
                int end = Math.min(middle + width, size);
                int left = start;
                int right = middle;
                int output = start;
                while (left < middle && right < end) {
                    RuntimeScalar leftValue = (RuntimeScalar) source[left];
                    RuntimeScalar rightValue = (RuntimeScalar) source[right];
                    if (comparator.compare(leftValue, rightValue) <= 0) {
                        target[output++] = source[left++];
                    } else {
                        target[output++] = source[right++];
                    }
                }
                while (left < middle) target[output++] = source[left++];
                while (right < end) target[output++] = source[right++];
            }
            Object[] swap = source;
            source = target;
            target = swap;
        }

        for (int i = 0; i < size; i++) {
            elements.set(i, (RuntimeScalar) source[i]);
        }
    }

    /**
     * The evaluated list keeps each source scalar cell alive for the complete
     * map, even if the block replaces the aggregate that supplied the list.
     * Each entry aliases the original scalar cell; it is not a copied value.
     */
    private static final class ElementSnapshot {
        private final List<RuntimeScalar> elements = new ArrayList<>();
        private final List<RuntimeScalar.ArgumentAliasOwner> owners = new ArrayList<>();

        private ElementSnapshot(RuntimeList runtimeList) {
            try {
                for (RuntimeScalar element : runtimeList) {
                    elements.add(element);
                    owners.add(element.retainArgumentAliasOwner());
                }
            } catch (Throwable acquisitionFailure) {
                try {
                    releaseOwners(acquisitionFailure);
                } catch (RuntimeException | Error combinedFailure) {
                    throw combinedFailure;
                }
                throw new IllegalStateException(acquisitionFailure);
            }
        }

        private void releaseOwners(Throwable pendingFailure) {
            RuntimeScalar.ArgumentAliasOwner[] pending =
                    owners.toArray(new RuntimeScalar.ArgumentAliasOwner[0]);
            owners.clear();
            for (RuntimeScalar.ArgumentAliasOwner owner : pending) {
                try {
                    owner.release();
                } catch (Throwable cleanupFailure) {
                    if (pendingFailure == null) pendingFailure = cleanupFailure;
                    else if (pendingFailure != cleanupFailure) pendingFailure.addSuppressed(cleanupFailure);
                }
            }
            if (pendingFailure != null && pendingFailure instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (pendingFailure instanceof Error error) throw error;
            if (pendingFailure != null) throw new IllegalStateException(pendingFailure);
        }

        private void close() {
            releaseOwners(null);
        }
    }

    /**
     * Eagerly release captured variable references from an ephemeral grep/map/all/any
     * block closure. Like eval BLOCK closures, these blocks execute and are immediately
     * discarded. Without this, captureCount stays elevated on captured variables,
     * preventing scopeExitCleanup from decrementing blessed ref refCounts — causing
     * objects to never reach refCount 0 and DESTROY to never fire.
     * <p>
     * Only releases captures for closures flagged as isMapGrepBlock (set by the
     * compiler for BLOCK syntax). Named subs and user closures are not affected.
     */
    public static void releaseEphemeralCaptures(RuntimeScalar closure) {
        if (closure.type == RuntimeScalarType.CODE
                && closure.value instanceof RuntimeCode code
                && code.isMapGrepBlock) {
            code.releaseCaptures();
        }
    }

    /**
     * Transforms the elements of this RuntimeArray using a Perl subroutine.
     * This version passes the outer @_ to the map block for Perl compatibility.
     *
     * @param runtimeList
     * @param perlMapClosure A RuntimeScalar representing the Perl map subroutine.
     * @param outerArgs The @_ from the surrounding subroutine (can be null for top-level code)
     * @param ctx The calling context
     * @return A new RuntimeList with the transformed elements.
     * @throws RuntimeException If the Perl map subroutine throws an exception.
     */
    public static RuntimeList map(RuntimeList runtimeList, RuntimeScalar perlMapClosure, RuntimeArray outerArgs, int ctx) {

        // Create a new list to hold the transformed elements
        List<RuntimeBase> transformedElements = new ArrayList<>();

        RuntimeScalar saveValue = getGlobalVariable("main::_");
        boolean savedTemporaryAlias = GlobalVariable.isTemporaryGlobalAlias("main::_");
        // Map results are captured by the caller after the operator returns;
        // flushing between iterations can destroy blessed return values early.
        ElementSnapshot elements = snapshotElements(runtimeList);
        boolean wasFlushing = MortalList.suppressFlush(true);

        try {
            // Use the outer @_ instead of an empty array
            // This allows $_[0], $_[1], etc. to work inside map blocks
            RuntimeArray mapArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            // Iterate over the list value captured before the block starts.
            for (RuntimeScalar element : elements.elements) {
                // Create $_ argument for the map subroutine
                GlobalVariable.aliasTemporaryGlobalVariable("main::_", element);

                // Apply the Perl map subroutine with the outer @_ as arguments
                int mapContext = ctx == RuntimeContextType.RUNTIME
                        ? RuntimeCode.currentRawCallContext() : ctx;
                RuntimeCode.pushMapGrepBlockWantArrayContext(mapContext);
                RuntimeList result;
                try {
                    result = RuntimeCode.apply(perlMapClosure, mapArgs, RuntimeContextType.LIST);
                } finally {
                    RuntimeCode.popMapGrepBlockWantArrayContext();
                }

                // Check for non-local return from map block
                if (result instanceof RuntimeControlFlowList cfList
                        && cfList.getControlFlowType() == ControlFlowType.RETURN) {
                    throw new PerlNonLocalReturnException(cfList.getReturnValue());
                }
                // A goto leaving a map block must leave the map itself.  Do
                // not continue iterating a snapshot after the target scope
                // has changed; in particular that would run additional
                // sparse-slot aliases after a structural array mutation.
                if (result instanceof RuntimeControlFlowList cfList) {
                    return cfList;
                }

                if (ctx == RuntimeContextType.VOID) {
                    // A void-context map discards each block result as soon
                    // as that iteration completes. Keep the normal deferred
                    // cleanup boundary for list/scalar results, but release
                    // this iteration's result before invoking the next block.
                    if (!wasFlushing) {
                        MortalList.suppressFlush(false);
                        MortalList.flushAboveMark();
                        MortalList.suppressFlush(true);
                    }
                    continue;
                }

                // `result` list contains aliases to the original array;
                // We need to make copies of the result elements
                RuntimeArray arr = new RuntimeArray();
                result.addToArray(arr);

                // Add all elements of the result list to the transformed list
                transformedElements.addAll(arr.elements);
            }

            // Create a new RuntimeList to hold the transformed elements
            RuntimeList transformedList = new RuntimeList();
            transformedList.elements = transformedElements;

            // Return based on context
            if (ctx == RuntimeContextType.SCALAR) {
                // Scalar context - return count of matching elements
                return new RuntimeList(new RuntimeScalar(transformedList.countElements()));
            } else {
                // List context - return the filtered RuntimeList
                return transformedList;
            }
        } finally {
            try {
                MortalList.suppressFlush(wasFlushing);
                GlobalVariable.restoreTemporaryGlobalVariable("main::_", saveValue, savedTemporaryAlias);
            } finally {
                try {
                    elements.close();
                } finally {
                    releaseEphemeralCaptures(perlMapClosure);
                }
            }
        }
    }

    /**
     * Legacy map method for backward compatibility.
     * Calls the new map with null outer args.
     */
    public static RuntimeList map(RuntimeList runtimeList, RuntimeScalar perlMapClosure, int ctx) {
        return map(runtimeList, perlMapClosure, null, ctx);
    }

    /**
     * Sorts the elements of this RuntimeArray using a Perl comparator subroutine.
     *
     * @param runtimeList
     * @param perlComparatorClosure A RuntimeScalar representing the Perl comparator subroutine.
     * @return A new RuntimeList with the elements sorted according to the Perl comparator.
     * @throws RuntimeException If the Perl comparator subroutine throws an exception.
     */
    public static RuntimeList sort(RuntimeList runtimeList, RuntimeScalar perlComparatorClosure, String packageName) {
        return sort(runtimeList, perlComparatorClosure, null, packageName, RuntimeContextType.LIST);
    }

    /**
     * Sorts the elements of this RuntimeArray using a Perl comparator subroutine,
     * passing the outer {@code @_} so the comparator block can access {@code $_[0]} etc.
     * (Real Perl's sort BLOCK shares the surrounding subroutine's @_.)
     */
    public static RuntimeList sort(RuntimeList runtimeList, RuntimeScalar perlComparatorClosure, RuntimeArray outerArgs, String packageName) {
        return sort(runtimeList, perlComparatorClosure, outerArgs, packageName, RuntimeContextType.LIST);
    }

    /**
     * Sorts in the requested Perl context. A dynamically scalar sort evaluates
     * its input and tied values, but returns undef without invoking its comparator.
     */
    public static RuntimeList sort(RuntimeList runtimeList, RuntimeScalar perlComparatorClosure,
            RuntimeArray outerArgs, String packageName, int context) {

        runtimeList.fetchTiedScalarsReferencedBySort();
        RuntimeScalar.fetchReferencedTiedScalarOnce(perlComparatorClosure);

        if (RuntimeCode.effectiveCallContext(context) == RuntimeContextType.SCALAR) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }

        // Check each element to ensure it's not an undefined array reference
        runtimeList.validateNoAutovivification();

        // Create a new list from the elements of this RuntimeArray
        RuntimeArray array = runtimeList.getArrayOfAlias();

        // If comparator is a string (subroutine name), resolve it to a code reference
        RuntimeScalar comparator = perlComparatorClosure;
        String symbolicComparatorName = null;
        if (comparator.type == RuntimeScalarType.STRING ||
                comparator.type == RuntimeScalarType.BYTE_STRING) {
            String subName = comparator.toString();
            if (subName.startsWith("::")) {
                subName = "main" + subName;
            } else if (!subName.contains("::")) {
                subName = packageName + "::" + subName;
            }
            symbolicComparatorName = subName;
            // Snapshot the active CV at sort entry. Typeglob assignment can
            // replace the CODE slot's RuntimeScalar in place; retaining that
            // mutable slot would switch comparators halfway through a sort.
            comparator = new RuntimeScalar(GlobalVariable.getGlobalCodeRefForDirectCall(subName));
        }
        // A typeglob (and a reference to one) is also a valid sort
        // comparator.  Resolve its CODE slot before inspecting the
        // prototype: otherwise a $$ comparator is invoked with the enclosing
        // @_ rather than the two sort elements and silently returns zero.
        if ((comparator.type == RuntimeScalarType.GLOB
                || comparator.type == RuntimeScalarType.GLOBREFERENCE
                || comparator.type == RuntimeScalarType.REFERENCE)
                && comparator.value instanceof RuntimeGlob glob) {
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            comparator = savedCode != null ? savedCode
                    : glob.globName != null ? GlobalVariable.getGlobalCodeRefForDirectCall(glob.globName)
                    : glob.codeSlot != null ? glob.codeSlot : comparator;
        }
        final RuntimeScalar finalComparator = comparator;
        final String finalSymbolicComparatorName = symbolicComparatorName;

        // Check if comparator has $$ prototype (stacked comparator)
        // In Perl 5, $$-prototyped sort subs receive elements via @_ instead of $a/$b
        boolean isStacked = false;
        if (finalComparator.value instanceof RuntimeCode runtimeCode) {
            isStacked = "$$".equals(runtimeCode.prototype);
        }
        final boolean stackedComparator = isStacked;

        // Create the sort variables
        String varAName = packageName + "::a";
        String varBName = packageName + "::b";
        int sortLocalLevel = DynamicVariableManager.getLocalLevel();
        DynamicVariableManager.pushLocalVariable(new GlobalRuntimeScalar(varAName));
        DynamicVariableManager.pushLocalVariable(new GlobalRuntimeScalar(varBName));
        // A surrounding foreach may temporarily alias $a or $b to a readonly
        // list literal.  sort localizes those globals, so use the newly
        // installed writable cells rather than the pre-localization aliases.
        final List<TemporaryGlobAliasSnapshot> localizedVarA = snapshotGlobAliasGroup(varAName);
        final List<TemporaryGlobAliasSnapshot> localizedVarB = snapshotGlobAliasGroup(varBName);

        try {
            // Sort the new array using the Perl comparator subroutine. Perl
            // dynamically localizes the package globals $a and $b for the
            // duration of sort; restoring them is essential when callers use
            // package variables with those conventional names.
            Comparator<RuntimeScalar> sortComparator = (a, b) -> {
                try {
                    // Perl aliases the localized package variables to the
                    // compared list cells.  Copying their values loses
                    // lvalue behavior (`sort { $a = 10 } $#array, ...`) and
                    // keeps the final compared references rooted in the
                    // temporary cells after the sort has returned.
                    RuntimeScalar comparatorA = a.type == RuntimeScalarType.TIED_SCALAR
                            ? a.tiedFetch() : a;
                    RuntimeScalar comparatorB = b.type == RuntimeScalarType.TIED_SCALAR
                            ? b.tiedFetch() : b;
                    aliasGlobAliasGroup(localizedVarA, comparatorA);
                    aliasGlobAliasGroup(localizedVarB, comparatorB);

                    // For $$-prototyped comparators, pass elements via @_;
                    // otherwise inherit the outer @_ so the block can use $_[N].
                    RuntimeArray comparatorArgs;
                    if (stackedComparator) {
                        comparatorArgs = new RuntimeArray();
                        // @_ is an alias frame, not an owning container.
                        // push() would take counted references to the two
                        // compared values, but this short-lived RuntimeArray
                        // has no normal container teardown path.  In
                        // particular that leaked objects retained by a
                        // comparator's \@_ reference until JVM GC.  Populate
                        // the temporary call frame with the same non-owning
                        // alias semantics used for ordinary Perl arguments.
                        comparatorArgs.setFromListAliased(new RuntimeList(a, b));
                    } else {
                        comparatorArgs = outerArgs != null ? outerArgs : new RuntimeArray();
                    }

                    // Apply the Perl comparator subroutine with the arguments.
                    // The thread-local depth tracks ordinary comparator
                    // execution, while the runtime-state marker also covers
                    // tail calls made by subroutines invoked from sort.
                    try {
                        RuntimeCode.enterSortComparator(finalComparator);
                        RuntimeCode.enterSortComparatorInvocation();
                        RuntimeList result;
                        try {
                            result = RuntimeCode.apply(finalComparator, comparatorArgs, RuntimeContextType.SCALAR);
                        } finally {
                            RuntimeCode.exitSortComparatorInvocation();
                            RuntimeCode.leaveSortComparator();
                        }

                        // Check for control flow markers that tried to escape the
                        // sort block. Preserve upstream's source location detail.
                        if (result.isNonLocalGoto()) {
                            RuntimeControlFlowList controlFlow = (RuntimeControlFlowList) result;
                            ControlFlowMarker marker = controlFlow.marker;
                            if (controlFlow.getControlFlowType() == ControlFlowType.GOTO
                                    || controlFlow.getControlFlowType() == ControlFlowType.TAILCALL) {
                                throw new PerlCompilerException("Can't \"goto\" out of a pseudo block at "
                                        + marker.fileName + " line " + marker.lineNumber + ".\n");
                            }
                            throw new PerlCompilerException(marker.buildErrorMessage() + ".\n");
                        }

                        // Retrieve the comparison result and return it as an integer
                        return result.getFirst().getInt();
                    } finally {
                        restoreGlobAliasGroup(localizedVarA);
                        restoreGlobAliasGroup(localizedVarB);
                    }
                } catch (PerlExitException e) {
                    // exit() should propagate immediately - don't wrap it
                    throw e;
                } catch (PerlCompilerException e) {
                    if (finalSymbolicComparatorName != null
                            && e.getMessage() != null
                            && e.getMessage().startsWith("Undefined subroutine &")) {
                        throw new PerlCompilerException("Undefined sort subroutine \""
                                + finalSymbolicComparatorName + "\" called at ");
                    }
                    // Propagate Perl errors directly so eval {} can catch them
                    throw e;
                } catch (Exception e) {
                    // Wrap any exceptions thrown by the comparator in a RuntimeException
                    throw new RuntimeException(e);
                }
            };
            sortWithStableMergesort(array.elements, sortComparator);

            // Create a new RuntimeList to hold the sorted elements
            return new RuntimeList(array);
        } finally {
            DynamicVariableManager.popToLocalLevel(sortLocalLevel);
            releaseEphemeralCaptures(perlComparatorClosure);
        }
    }

    /**
     * Filters the elements of this RuntimeArray using a Perl subroutine.
     * This version passes the outer @_ to the grep block for Perl compatibility.
     *
     * @param runtimeList
     * @param perlFilterClosure A RuntimeScalar representing the Perl filter subroutine.
     * @param outerArgs The @_ from the surrounding subroutine (can be null for top-level code)
     * @param ctx The calling context
     * @return A new RuntimeList with the elements that match the filter criteria.
     * @throws RuntimeException If the Perl filter subroutine throws an exception.
     */
    public static RuntimeList grep(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, RuntimeArray outerArgs, int ctx) {
        // Create a new list to hold the filtered elements
        List<RuntimeBase> filteredElements = new ArrayList<>();

        RuntimeScalar saveValue = getGlobalVariable("main::_");
        boolean savedTemporaryAlias = GlobalVariable.isTemporaryGlobalAlias("main::_");

        try {
            // Use the outer @_ instead of an empty array
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            // Iterate over the list value captured before the block starts.
            for (RuntimeScalar element : snapshotValues(runtimeList)) {
                RuntimeScalar.ArgumentAliasOwner elementOwner =
                        element.retainArgumentAliasOwner();
                try {
                    // Create $_ argument for the filter subroutine
                    GlobalVariable.aliasTemporaryGlobalVariable("main::_", element);

                    // Apply the Perl filter subroutine with the outer @_ as arguments
                    RuntimeList result = RuntimeCode.apply(perlFilterClosure, filterArgs, RuntimeContextType.SCALAR);

                    // Check for non-local return from grep block
                    if (result instanceof RuntimeControlFlowList cfList
                            && cfList.getControlFlowType() == ControlFlowType.RETURN) {
                        throw new PerlNonLocalReturnException(cfList.getReturnValue());
                    }

                    // Preserve non-local loop control returned by a sub called
                    // from the grep block.  The caller dispatches this marker
                    // at the list-operator call site, just as it does for a
                    // marker returned by a directly called subroutine.
                    if (result instanceof RuntimeControlFlowList) {
                        return result;
                    }

                    // Check the result of the filter subroutine
                    if (result.getFirst().getBoolean()) {
                        // Perl semantics: grep returns aliases to the original
                        // elements (not copies). This is required for patterns
                        // like `for (grep { !ref } $a, $b) { $_ = ... }` which
                        // modifies $a and $b. Cloning here would silently
                        // break that aliasing — see Class::MOP::MiniTrait.
                        filteredElements.add(element);
                    }
                } catch (PerlNonLocalReturnException e) {
                    throw e;  // Don't wrap non-local returns
                } catch (Exception e) {
                    // Wrap any exceptions thrown by the filter subroutine in a RuntimeException
                    throw new RuntimeException(e);
                } finally {
                    elementOwner.release();
                }
            }

            // Create a new RuntimeList to hold the filtered elements
            RuntimeList filteredList = new RuntimeList();
            filteredList.elements = filteredElements;

            // Return based on context
            if (ctx == RuntimeContextType.SCALAR) {
                // Scalar context - return count of matching elements
                return new RuntimeList(new RuntimeScalar(filteredList.countElements()));
            } else {
                // List context - return the filtered RuntimeList
                return filteredList;
            }
        } finally {
            GlobalVariable.restoreTemporaryGlobalVariable("main::_", saveValue, savedTemporaryAlias);
            releaseEphemeralCaptures(perlFilterClosure);
        }
    }

    /**
     * Legacy grep method for backward compatibility.
     */
    public static RuntimeList grep(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, int ctx) {
        return grep(runtimeList, perlFilterClosure, null, ctx);
    }

    /**
     * Check the elements of this RuntimeArray using a Perl subroutine.
     * This version passes the outer @_ to the all block for Perl compatibility.
     *
     * @param runtimeList
     * @param perlFilterClosure A RuntimeScalar representing the Perl filter subroutine.
     * @param outerArgs The @_ from the surrounding subroutine (can be null for top-level code)
     * @param ctx The calling context
     * @return A new RuntimeScalar boolean true if all elements match the filter criteria.
     * @throws RuntimeException If the Perl filter subroutine throws an exception.
     */
    public static RuntimeList all(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, RuntimeArray outerArgs, int ctx) {

        RuntimeScalar saveValue = getGlobalVariable("main::_");
        boolean savedTemporaryAlias = GlobalVariable.isTemporaryGlobalAlias("main::_");

        try {
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            // Iterate over the list value captured before the block starts.
            for (RuntimeScalar element : snapshotValues(runtimeList)) {
                try {
                    // Create $_ argument for the filter subroutine
                    GlobalVariable.aliasTemporaryGlobalVariable("main::_", element);

                    // Apply the Perl filter subroutine with the argument
                    RuntimeList result = RuntimeCode.apply(perlFilterClosure, filterArgs, RuntimeContextType.SCALAR);

                    // Check for non-local return from all block
                    if (result instanceof RuntimeControlFlowList cfList
                            && cfList.getControlFlowType() == ControlFlowType.RETURN) {
                        throw new PerlNonLocalReturnException(cfList.getReturnValue());
                    }

                    // Check the result of the filter subroutine
                    if (!result.getFirst().getBoolean()) {
                        return scalarFalse.getList();
                    }
                } catch (PerlNonLocalReturnException e) {
                    throw e;  // Don't wrap non-local returns
                } catch (Exception e) {
                    // Wrap any exceptions thrown by the filter subroutine in a RuntimeException
                    throw new RuntimeException(e);
                }
            }

            return scalarTrue.getList();
        } finally {
            GlobalVariable.restoreTemporaryGlobalVariable("main::_", saveValue, savedTemporaryAlias);
            releaseEphemeralCaptures(perlFilterClosure);
        }
    }

    /**
     * Legacy all method for backward compatibility.
     */
    public static RuntimeList all(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, int ctx) {
        return all(runtimeList, perlFilterClosure, null, ctx);
    }

    /**
     * Check the elements of this RuntimeArray using a Perl subroutine.
     * This version passes the outer @_ to the any block for Perl compatibility.
     *
     * @param runtimeList
     * @param perlFilterClosure A RuntimeScalar representing the Perl filter subroutine.
     * @param outerArgs The @_ from the surrounding subroutine (can be null for top-level code)
     * @param ctx The calling context
     * @return A new RuntimeScalar boolean true if any elements match the filter criteria.
     * @throws RuntimeException If the Perl filter subroutine throws an exception.
     */
    public static RuntimeList any(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, RuntimeArray outerArgs, int ctx) {

        RuntimeScalar saveValue = getGlobalVariable("main::_");
        boolean savedTemporaryAlias = GlobalVariable.isTemporaryGlobalAlias("main::_");

        try {
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            // Iterate over the list value captured before the block starts.
            for (RuntimeScalar element : snapshotValues(runtimeList)) {
                try {
                    // Create $_ argument for the filter subroutine
                    GlobalVariable.aliasTemporaryGlobalVariable("main::_", element);

                    // Apply the Perl filter subroutine with the argument
                    RuntimeList result = RuntimeCode.apply(perlFilterClosure, filterArgs, RuntimeContextType.SCALAR);

                    // Check for non-local return from any block
                    if (result instanceof RuntimeControlFlowList cfList
                            && cfList.getControlFlowType() == ControlFlowType.RETURN) {
                        throw new PerlNonLocalReturnException(cfList.getReturnValue());
                    }

                    // Check the result of the filter subroutine
                    if (result.getFirst().getBoolean()) {
                        return scalarTrue.getList();
                    }
                } catch (PerlNonLocalReturnException e) {
                    throw e;  // Don't wrap non-local returns
                } catch (Exception e) {
                    // Wrap any exceptions thrown by the filter subroutine in a RuntimeException
                    throw new RuntimeException(e);
                }
            }

            return scalarFalse.getList();
        } finally {
            GlobalVariable.restoreTemporaryGlobalVariable("main::_", saveValue, savedTemporaryAlias);
            releaseEphemeralCaptures(perlFilterClosure);
        }
    }

    /**
     * Legacy any method for backward compatibility.
     */
    public static RuntimeList any(RuntimeList runtimeList, RuntimeScalar perlFilterClosure, int ctx) {
        return any(runtimeList, perlFilterClosure, null, ctx);
    }
}
