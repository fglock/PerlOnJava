package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.Stack;

import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.mro.InheritanceResolver;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.TIED_SCALAR;

/**
 * The RuntimeArray class simulates Perl arrays.
 *
 * <p>In Perl, an array is a dynamic list of scalar values. This class tries to mimic this behavior
 * using a list of RuntimeScalar objects, which can hold any type of Perl scalar value.
 */
public class RuntimeArray extends RuntimeBase implements RuntimeScalarReference, DynamicState {
    private static final ThreadLocal<RuntimeArray> RECYCLED_METHOD_CALL_ARGUMENTS =
            new ThreadLocal<>();

    /** Return an empty lexical cell when control flow skipped its declaration. */
    public static RuntimeArray materializeLexicalCell(RuntimeArray array) {
        return array != null ? array : new RuntimeArray();
    }

    /** A reference to one of this anonymous array's {@code $#} proxies keeps it alive. */
    boolean retainedByArraySizeReference;
    /**
     * Identity shared by live {@code $#array} proxies for the current AV state.
     * Created on first proxy request; most arrays never have one.
     */
    private Object arraySizeLvalueGeneration;
    /**
     * Active local-array generations, including ancestors whose proxies survive
     * localization. Null until a generation is first handed out.
     */
    private Set<Object> activeArraySizeLvalueGenerations;
    private Integer tiedLocalSizeOverride;
    /** Previous size-proxy generation at each local-array entry. */
    private Stack<Object> localArraySizeLvalueGenerations;


    Object arraySizeLvalueGeneration() {
        Object generation = arraySizeLvalueGeneration;
        if (generation == null) {
            generation = new Object();
            arraySizeLvalueGeneration = generation;
            if (activeArraySizeLvalueGenerations == null) {
                activeArraySizeLvalueGenerations = Collections.newSetFromMap(new IdentityHashMap<>());
            }
            activeArraySizeLvalueGenerations.add(generation);
        }
        return generation;
    }

    boolean isArraySizeLvalueGenerationActive(Object generation) {
        return generation != null && activeArraySizeLvalueGenerations != null
                && activeArraySizeLvalueGenerations.contains(generation);
    }

    void clearTiedLocalSizeOverride() {
        tiedLocalSizeOverride = null;
    }

    void orphanArraySizeLvalues() {
        arrayLengthLvalueOrphaned = true;
        if (activeArraySizeLvalueGenerations != null) activeArraySizeLvalueGenerations.clear();
        // The next proxy request starts a fresh generation.
        arraySizeLvalueGeneration = null;
    }

    private void restoreLocalArraySizeLvalueGeneration() {
        if (localArraySizeLvalueGenerations == null
                || localArraySizeLvalueGenerations.isEmpty()) return;
        if (activeArraySizeLvalueGenerations != null && arraySizeLvalueGeneration != null) {
            activeArraySizeLvalueGenerations.remove(arraySizeLvalueGeneration);
        }
        arraySizeLvalueGeneration = localArraySizeLvalueGenerations.pop();
    }

    public static final int PLAIN_ARRAY = 0;
    public static final int AUTOVIVIFY_ARRAY = 1;
    public static final int TIED_ARRAY = 2;
    public static final int READONLY_ARRAY = 3;
    // Static stack to store saved "local" states of RuntimeArray instances
    private static Stack<RuntimeArray> dynamicStateStack() {
        return PerlRuntime.current().executionState().arrayDynamicStates;
    }
    // Internal type of array - PLAIN_ARRAY, AUTOVIVIFY_ARRAY, TIED_ARRAY, or READONLY_ARRAY
    public int type;
    public boolean strictAutovivify;
    // List to hold the elements of the array.
    public List<RuntimeScalar> elements;
    // For hash assignment in scalar context: %h = (1,2,3,4) should return 4, not 2
    public Integer scalarContextSize;
    // True if elements have been stored with refCount tracking (via push/setFromList
    // calling incrementRefCountForContainerStore). False for @_ which uses aliasing
    // (setArrayOfAlias) without refCount increments. Checked by pop/shift to decide
    // whether to mortal-ize removed elements.
    public boolean elementsOwned;
    // True for arrays populated as aliases (not counted stores), such as @_.
    // Direct lvalue stores into ordinary arrays can flip elementsOwned on, but
    // alias arrays must stay non-owning so shift/pop do not consume caller refs.
    public boolean elementsAliased;
    /** Scalar cells retained by explicit refalias list assignment. */
    private IdentityHashMap<RuntimeScalar, PerlOwnerSlot> referenceListAliasCellOwners;
    private AliasStorageIndex aliasStorageIndex;
    private RuntimeArrayElementList sharedElementBacking;

    /** Exact slot occurrences for a backing list after its first refalias. */
    private static final class AliasStorageIndex {
        final List<RuntimeScalar> backing;
        final IdentityHashMap<RuntimeScalar, Integer> counts = new IdentityHashMap<>();
        Set<RuntimeScalar> pendingReleases;

        AliasStorageIndex(List<RuntimeScalar> backing) {
            this.backing = backing;
        }
    }
    private boolean referenceListAliasOwnerTracking;
    private int referenceListAliasOwnerMutationDepth;
    // True only for a syntactic @array expansion at a subroutine call site.
    // `undef @array` must invalidate those cells as well as removing slots.
    private boolean elementSlotsAliasedIntoCallFrame;
    // Individual array cells passed as scalar arguments also alias a callee's
    // @_ even though the complete array was not expanded at the call site.
    private int activeScalarLocalElements;
    private boolean scalarLocalContainerCleared;
    // Most RuntimeArrays are temporary argument/value arrays, not @ISA.
    // Keep hierarchy-validation metadata lazy so ordinary arrays do not each
    // allocate a LinkedHashSet.
    private Set<String> isaArrayNames;

    void beginScalarLocalElement() { activeScalarLocalElements++; }
    void markScalarLocalContainerCleared() {
        if (activeScalarLocalElements > 0) scalarLocalContainerCleared = true;
    }
    boolean scalarLocalContainerCleared() { return scalarLocalContainerCleared; }
    void endScalarLocalElement() {
        if (activeScalarLocalElements > 0) activeScalarLocalElements--;
        if (activeScalarLocalElements == 0) scalarLocalContainerCleared = false;
    }
    // For mixed @_ arrays: elementsAliased remains true for caller aliases,
    // while mutating ops such as unshift can insert new counted elements that
    // this array must release during tail-call/scope cleanup.
    public Set<RuntimeScalar> ownedAliasElements;
    // Internal one-shot array used to materialize the RHS of list assignment.
    // Its elements are expression temporaries, not durable array-owned slots.
    boolean transientListAssignmentRhs;
    // Interpreter hash slices use an array only as a transport container for
    // the original hash entry cells.  It is not a Perl array-valued return.
    public boolean lvalueSliceContainer;
    // Iterator for traversing the hash elements
    private Integer eachIteratorIndex;
    // Per-call proof data for the guarded simple hash-mutation method path.
    // These fields are populated by RuntimeCode immediately before entering a
    // compiled method whose body only updates the two proven hash cells.
    private RuntimeScalar verifiedMethodHashArgument;
    private boolean verifiedMethodHashFieldsActive;
    private boolean stableMethodArgumentRecycle;
    private RuntimeScalar verifiedMethodIntegerArgument;
    private RuntimeScalar verifiedMethodFirstHashCell;
    private RuntimeScalar verifiedMethodSecondHashCell;
    private int verifiedMethodHashArgumentIndex = -1;
    private int verifiedMethodIntegerArgumentIndex = -1;
    private String verifiedMethodFirstHashKey;
    private String verifiedMethodSecondHashKey;
    // Package arrays named @ISA participate in method resolution.  All writes
    // to their element list must invalidate MRO caches.
    private boolean isaArray;


    // Constructor
    public RuntimeArray() {
        this(false);
    }

    private RuntimeArray(boolean inlineMethodArguments) {
        type = PLAIN_ARRAY;
        elements = inlineMethodArguments
                ? new InlineMethodArgumentList(this) : newElementList();
    }

    // Constructor with initial capacity
    public RuntimeArray(int initialCapacity) {
        type = PLAIN_ARRAY;
        elements = newElementList(initialCapacity);
    }

    /**
     * Creates a method-call argument array with inline storage for up to two
     * scalar slots. These short-lived arrays are observable as {@code @_}, so the
     * list view remains fully mutable and promotes to ordinary storage on
     * growth.
     */
    public static RuntimeArray methodCallArguments(int initialCapacity) {
        if (initialCapacity < 0) throw new IllegalArgumentException("negative capacity");
        if (initialCapacity <= 2) {
            RuntimeArray recycled = RECYCLED_METHOD_CALL_ARGUMENTS.get();
            if (recycled != null) {
                // Keep the ThreadLocalMap entry so recycling can update it without a new entry.
                RECYCLED_METHOD_CALL_ARGUMENTS.set(null);
                return recycled;
            }
            return new RuntimeArray(true);
        }
        return new RuntimeArray(initialCapacity);
    }

    /** Creates method-call arguments using the current generated frame's pool. */
    public static RuntimeArray methodCallArguments(
            int initialCapacity, ExecutionRuntimeState executionState) {
        if (initialCapacity < 0) throw new IllegalArgumentException("negative capacity");
        if (initialCapacity <= 2 && executionState != null) {
            RuntimeArray recycled = executionState.recycledMethodCallArguments;
            if (recycled != null) {
                executionState.recycledMethodCallArguments = null;
                return recycled;
            }
            return new RuntimeArray(true);
        }
        return new RuntimeArray(initialCapacity);
    }

    /** Prepend the method invocant, using the compact path for short call arguments. */
    void prependMethodCallInvocant(RuntimeScalar invocant) {
        if (elements instanceof InlineMethodArgumentList inlineArguments) {
            inlineArguments.prepend(invocant);
        } else {
            elements.add(0, invocant);
        }
        elementsAliased = true;
    }

    /** Return a compiler-proven non-escaping method argument array to its thread-local pool. */
    void recycleMethodCallArguments() {
        if (type != PLAIN_ARRAY || !(elements instanceof InlineMethodArgumentList)
                || elements.size() > 2 || threadShared) {
            return;
        }
        resetRecycledMethodCallArguments();
        if (RECYCLED_METHOD_CALL_ARGUMENTS.get() == null) {
            RECYCLED_METHOD_CALL_ARGUMENTS.set(this);
        }
    }

    /** Return a compiler-proven non-escaping argument array to its runtime-state pool. */
    void recycleMethodCallArguments(ExecutionRuntimeState executionState) {
        if (executionState == null
                || type != PLAIN_ARRAY || !(elements instanceof InlineMethodArgumentList)
                || elements.size() > 2 || threadShared) {
            return;
        }
        resetRecycledMethodCallArguments();
        if (executionState.recycledMethodCallArguments == null) {
            executionState.recycledMethodCallArguments = this;
        }
    }

    private void resetRecycledMethodCallArguments() {
        clearVerifiedMethodHashFields();
        if (stableMethodArgumentRecycle
                && elements instanceof InlineMethodArgumentList inlineArguments) {
            inlineArguments.clearForStableMethodRecycle();
        } else {
            elements.clear();
        }
        stableMethodArgumentRecycle = false;
        type = PLAIN_ARRAY;
        strictAutovivify = false;
        scalarContextSize = null;
        elementsOwned = false;
        elementsAliased = false;
        referenceListAliasOwnerTracking = false;
        referenceListAliasOwnerMutationDepth = 0;
        elementSlotsAliasedIntoCallFrame = false;
        activeScalarLocalElements = 0;
        scalarLocalContainerCleared = false;
        ownedAliasElements = null;
        transientListAssignmentRhs = false;
        lvalueSliceContainer = false;
        eachIteratorIndex = null;
        blessId = 0;
        isaArray = false;
        isaArrayNames = null;
    }

    boolean enableStableMethodArgumentRecycle() {
        if (type != PLAIN_ARRAY || !(elements instanceof InlineMethodArgumentList)
                || elements.size() > 2 || threadShared || isPackageGlobalRoot) {
            return false;
        }
        stableMethodArgumentRecycle = true;
        return true;
    }

    void disableStableMethodArgumentRecycle() {
        stableMethodArgumentRecycle = false;
    }

    void cacheVerifiedMethodHashFields(int hashArgumentIndex, int integerArgumentIndex,
            String firstKey, String secondKey, RuntimeScalar hashArgument,
            RuntimeScalar integerArgument, RuntimeScalar firstCell, RuntimeScalar secondCell) {
        verifiedMethodHashArgumentIndex = hashArgumentIndex;
        verifiedMethodIntegerArgumentIndex = integerArgumentIndex;
        verifiedMethodFirstHashKey = firstKey;
        verifiedMethodSecondHashKey = secondKey;
        verifiedMethodHashArgument = hashArgument;
        verifiedMethodIntegerArgument = integerArgument;
        verifiedMethodFirstHashCell = firstCell;
        verifiedMethodSecondHashCell = secondCell;
        verifiedMethodHashFieldsActive = true;
    }

    void clearVerifiedMethodHashFields() {
        verifiedMethodHashFieldsActive = false;
        verifiedMethodHashArgumentIndex = -1;
        verifiedMethodIntegerArgumentIndex = -1;
        verifiedMethodFirstHashKey = null;
        verifiedMethodSecondHashKey = null;
        verifiedMethodHashArgument = null;
        verifiedMethodIntegerArgument = null;
        verifiedMethodFirstHashCell = null;
        verifiedMethodSecondHashCell = null;
    }

    boolean hasVerifiedMethodHashFields(int hashArgumentIndex, int integerArgumentIndex,
            String firstKey, String secondKey, RuntimeScalar hashArgument) {
        if (hashArgumentIndex < 0 || integerArgumentIndex < 0
                || verifiedMethodHashArgumentIndex != hashArgumentIndex
                || verifiedMethodIntegerArgumentIndex != integerArgumentIndex
                || !Objects.equals(verifiedMethodFirstHashKey, firstKey)
                || !Objects.equals(verifiedMethodSecondHashKey, secondKey)
                || verifiedMethodHashArgument != hashArgument
                || size() <= Math.max(hashArgumentIndex, integerArgumentIndex)) {
            return false;
        }
        return get(hashArgumentIndex) == verifiedMethodHashArgument
                && get(integerArgumentIndex) == verifiedMethodIntegerArgument;
    }

    boolean hasActiveVerifiedMethodHashFields(int hashArgumentIndex, int integerArgumentIndex,
            String firstKey, String secondKey) {
        if (!verifiedMethodHashFieldsActive || hashArgumentIndex < 0 || integerArgumentIndex < 0
                || verifiedMethodHashArgumentIndex != hashArgumentIndex
                || verifiedMethodIntegerArgumentIndex != integerArgumentIndex
                || !(verifiedMethodFirstHashKey == firstKey
                    || Objects.equals(verifiedMethodFirstHashKey, firstKey))
                || !(verifiedMethodSecondHashKey == secondKey
                    || Objects.equals(verifiedMethodSecondHashKey, secondKey))
                || size() <= Math.max(hashArgumentIndex, integerArgumentIndex)) {
            return false;
        }
        return get(hashArgumentIndex) == verifiedMethodHashArgument
                && get(integerArgumentIndex) == verifiedMethodIntegerArgument;
    }

    RuntimeScalar verifiedMethodHashField(String key) {
        if (Objects.equals(verifiedMethodFirstHashKey, key)) {
            return verifiedMethodFirstHashCell;
        }
        if (Objects.equals(verifiedMethodSecondHashKey, key)) {
            return verifiedMethodSecondHashCell;
        }
        return null;
    }

    RuntimeScalar activeVerifiedMethodHashField(RuntimeScalar hashArgument, String key) {
        if (!verifiedMethodHashFieldsActive || verifiedMethodHashArgument != hashArgument) {
            return null;
        }
        if (verifiedMethodFirstHashKey == key || verifiedMethodFirstHashKey.equals(key)) {
            return verifiedMethodFirstHashCell;
        }
        if (verifiedMethodSecondHashKey == key || (verifiedMethodSecondHashKey != null
                && verifiedMethodSecondHashKey.equals(key))) {
            return verifiedMethodSecondHashCell;
        }
        return null;
    }

    String verifiedMethodFirstHashKey() {
        return verifiedMethodFirstHashKey;
    }

    String verifiedMethodSecondHashKey() {
        return verifiedMethodSecondHashKey;
    }

    private RuntimeArrayElementList newElementList() {
        return new RuntimeArrayElementList(this);
    }

    private RuntimeArrayElementList newElementList(int initialCapacity) {
        return new RuntimeArrayElementList(this, initialCapacity);
    }

    private RuntimeArrayElementList newElementList(List<RuntimeScalar> values) {
        RuntimeArrayElementList list = new RuntimeArrayElementList(this, values.size());
        list.addAll(values);
        return list;
    }

    /** Append a scalar cell borrowed by a temporary list-expression result. */
    void addBorrowedListResultValue(RuntimeScalar value) {
        if (elements instanceof RuntimeArrayElementList tracked) {
            tracked.addBorrowedListResultValue(value);
        } else {
            elements.add(value);
        }
    }

    /** Append scalar cells borrowed by a temporary list-expression result. */
    void addBorrowedListResultValues(Collection<RuntimeScalar> values) {
        for (RuntimeScalar value : values) addBorrowedListResultValue(value);
    }

    void replaceWithEmptySharedStorage() {
        type = PLAIN_ARRAY;
        releaseReferenceListAliasCellOwners();
        clearAliasStorageCounts();
        sharedElementBacking = newElementList();
        elements = Collections.synchronizedList(sharedElementBacking);
    }

    void synchronizeElementStorage() {
        if (sharedElementBacking != null) return;
        if (elements instanceof RuntimeArrayElementList backing) {
            sharedElementBacking = backing;
        } else {
            sharedElementBacking = newElementList(elements);
        }
        elements = Collections.synchronizedList(sharedElementBacking);
        if (aliasStorageIndex != null) indexAliasStorage();
    }

    void shareElementStorageFrom(RuntimeArray source) {
        elements = source.elements;
        sharedElementBacking = source.sharedElementBacking;
    }

    void resetElementListAfterAutovivification() {
        clearAliasStorageCounts();
        elements = newElementList();
    }

    /** Keep alias observations attached to the array's current backing after a tie transition. */
    public void replaceElementStorageAfterTie(List<RuntimeScalar> replacement) {
        clearAliasStorageCounts();
        sharedElementBacking = null;
        elements = replacement;
        if (type == PLAIN_ARRAY && referenceListAliasCellOwners != null) {
            elements = newElementList(replacement);
            indexAliasStorage();
            reconcileReferenceListAliasCellOwners();
        }
    }

    Object snapshotRegexMutationState() {
        if (threadShared || type == TIED_ARRAY || type == READONLY_ARRAY) return null;
        Set<RuntimeScalar> ownedAliases = ownedAliasElements == null ? null
                : Collections.newSetFromMap(new IdentityHashMap<>());
        if (ownedAliases != null) ownedAliases.addAll(ownedAliasElements);
        return new RegexMutationState(new ArrayList<>(elements), type, strictAutovivify,
                scalarContextSize, elementsOwned, elementsAliased, ownedAliases, blessId);
    }

    void restoreRegexMutationState(Object token) {
        if (!(token instanceof RegexMutationState state)) return;
        deferElementsAddedSince(state.elements);
        List<RuntimeScalar> replaced = new ArrayList<>(elements);
        elements = newElementList(state.elements);
        if (aliasStorageIndex != null) indexAliasStorage();
        reconcileReferenceListAliasCellOwners();
        for (RuntimeScalar value : replaced) {
            if (value != null) value.reconcileContainerOwnerAfterMutation(this);
        }
        refreshUntrackedElementOwners();
        type = state.type;
        strictAutovivify = state.strictAutovivify;
        scalarContextSize = state.scalarContextSize;
        elementsOwned = state.elementsOwned;
        elementsAliased = state.elementsAliased;
        ownedAliasElements = state.ownedAliasElements == null ? null
                : Collections.newSetFromMap(new IdentityHashMap<>());
        if (ownedAliasElements != null) ownedAliasElements.addAll(state.ownedAliasElements);
        blessId = state.blessId;
        markPackageRootedValues(0);
    }

    private void deferElementsAddedSince(List<RuntimeScalar> saved) {
        IdentityHashMap<RuntimeScalar, Integer> retained = new IdentityHashMap<>();
        for (RuntimeScalar scalar : saved) {
            if (scalar != null) retained.merge(scalar, 1, Integer::sum);
        }
        List<RuntimeScalar> added = new ArrayList<>();
        for (RuntimeScalar scalar : elements) {
            if (scalar == null) continue;
            Integer count = retained.get(scalar);
            if (count == null || count == 0) added.add(scalar);
            else if (count == 1) retained.remove(scalar);
            else retained.put(scalar, count - 1);
        }
        MortalList.deferDestroyForContainerClear(added);
    }

    private record RegexMutationState(List<RuntimeScalar> elements, int type,
                                      boolean strictAutovivify, Integer scalarContextSize,
                                      boolean elementsOwned, boolean elementsAliased,
                                      Set<RuntimeScalar> ownedAliasElements, int blessId) {}

    private static final class RuntimeArrayElementList extends ArrayList<RuntimeScalar>
            implements IdentityTokenMap.TokenKey {
        private final RuntimeArray owner;

        @Override
        public int identityToken() {
            return owner.identityToken();
        }

        private RuntimeArrayElementList(RuntimeArray owner) {
            super();
            this.owner = owner;
        }

        private RuntimeArrayElementList(RuntimeArray owner, int initialCapacity) {
            super(initialCapacity);
            this.owner = owner;
        }

        /** A list result aliases cells already owned by their assignment targets. */
        private void addBorrowedListResultValue(RuntimeScalar value) {
            owner.noteIsaMutation();
            super.add(value);
            owner.adjustAliasStorageCount(this, value, 1);
            owner.validateIsaMutation();
        }

        @Override
        public boolean add(RuntimeScalar value) {
            if (owner.threadShared) {
                SharedPerlStorage.validateStoredValue(value);
                SharedPerlStorage.publishBlessing(value);
            }
            owner.noteIsaMutation();
            boolean changed = super.add(value);
            if (changed) {
                owner.adjustAliasStorageCount(this, value, 1);
                if (owner.elements == this) owner.retainReferenceListAliasCell(value);
                if (value != null) value.markContainerOwner(owner);
                owner.markPackageRootedValue(value);
                refreshStoredUntrackedOwner(value);
            }
            owner.validateIsaMutation();
            return changed;
        }

        @Override
        public void add(int index, RuntimeScalar element) {
            if (owner.threadShared) {
                SharedPerlStorage.validateStoredValue(element);
                SharedPerlStorage.publishBlessing(element);
            }
            owner.noteIsaMutation();
            super.add(index, element);
            owner.adjustAliasStorageCount(this, element, 1);
            if (owner.elements == this) owner.retainReferenceListAliasCell(element);
            if (element != null) element.markContainerOwner(owner);
            owner.markPackageRootedValue(element);
            refreshStoredUntrackedOwner(element);
            owner.validateIsaMutation();
        }

        @Override
        public boolean addAll(java.util.Collection<? extends RuntimeScalar> c) {
            if (!owner.threadShared) {
                if (!c.isEmpty()) owner.noteIsaMutation();
                int firstInserted = size();
                boolean changed = super.addAll(c);
                if (changed) {
                    if (owner.hasAliasStorageIndex(this)) {
                        for (int index = firstInserted; index < size(); index++) {
                            owner.adjustAliasStorageCount(this, get(index), 1);
                        }
                    }
                    for (int index = firstInserted; index < size(); index++) {
                        RuntimeScalar value = get(index);
                        if (owner.elements == this) owner.retainReferenceListAliasCell(value);
                        if (value != null) value.markContainerOwner(owner);
                        owner.markPackageRootedValue(value);
                        refreshStoredUntrackedOwner(value);
                    }
                }
                if (changed) owner.validateIsaMutation();
                return changed;
            }
            boolean changed = false;
            for (RuntimeScalar value : new ArrayList<>(c)) {
                add(value);
                changed = true;
            }
            return changed;
        }

        @Override
        public boolean addAll(int index, java.util.Collection<? extends RuntimeScalar> c) {
            if (!owner.threadShared) {
                if (!c.isEmpty()) owner.noteIsaMutation();
                int oldSize = size();
                boolean changed = super.addAll(index, c);
                if (changed) {
                    int afterInserted = index + size() - oldSize;
                    if (owner.hasAliasStorageIndex(this)) {
                        for (int inserted = index; inserted < afterInserted; inserted++) {
                            owner.adjustAliasStorageCount(this, get(inserted), 1);
                        }
                    }
                    for (int inserted = index; inserted < afterInserted; inserted++) {
                        RuntimeScalar value = get(inserted);
                        if (owner.elements == this) owner.retainReferenceListAliasCell(value);
                        if (value != null) value.markContainerOwner(owner);
                        owner.markPackageRootedValue(value);
                        refreshStoredUntrackedOwner(value);
                    }
                }
                if (changed) owner.validateIsaMutation();
                return changed;
            }
            int insertionIndex = index;
            boolean changed = false;
            for (RuntimeScalar value : new ArrayList<>(c)) {
                add(insertionIndex++, value);
                changed = true;
            }
            return changed;
        }

        @Override
        public RuntimeScalar set(int index, RuntimeScalar element) {
            RuntimeScalar previous = super.get(index);
            if (owner.threadShared) {
                SharedPerlStorage.validateStoredValue(element);
                SharedPerlStorage.publishBlessing(element);
            }
            if (owner.elements == this) owner.retainReferenceListAliasCell(element);
            owner.noteIsaMutation();
            RuntimeScalar result = super.set(index, element);
            if (previous != element) {
                owner.adjustAliasStorageCount(this, previous, -1);
                owner.adjustAliasStorageCount(this, element, 1);
            }
            if (element != null) element.markContainerOwner(owner);
            owner.markPackageRootedValue(element);
            refreshStoredUntrackedOwner(element);
            if (previous != element) {
                if (previous != null) {
                    previous.reconcileContainerOwnerAfterMutation(owner);
                }
                RuntimeCode.argumentArraySlotRemoved(owner, previous);
            }
            owner.reconcileReferenceListAliasCellOwners();
            owner.validateIsaMutation();
            return result;
        }

        private void refreshStoredUntrackedOwner(RuntimeScalar value) {
            // Copy construction populates a replacement list before assigning
            // it to owner.elements. Defer refresh until this list is installed.
            if (value != null && owner.elements == this) {
                if (owner.isPackageGlobalRoot) {
                    value.markPrepopulatedPackageAggregateOwner(owner);
                }
                value.refreshUntrackedReferenceOwner();
            }
        }

        @Override
        public RuntimeScalar remove(int index) {
            RuntimeScalar previous = super.remove(index);
            owner.adjustAliasStorageCount(this, previous, -1);
            owner.reconcileReferenceListAliasCellOwners();
            if (previous != null) previous.reconcileContainerOwnerAfterMutation(owner);
            owner.noteIsaMutation();
            owner.validateIsaMutation();
            RuntimeCode.argumentArraySlotRemoved(owner, previous);
            return previous;
        }

        @Override
        public RuntimeScalar removeFirst() {
            RuntimeScalar previous = super.removeFirst();
            owner.adjustAliasStorageCount(this, previous, -1);
            owner.reconcileReferenceListAliasCellOwners();
            if (previous != null) previous.reconcileContainerOwnerAfterMutation(owner);
            RuntimeCode.argumentArraySlotRemoved(owner, previous);
            return previous;
        }

        @Override
        public RuntimeScalar removeLast() {
            RuntimeScalar previous = super.removeLast();
            owner.adjustAliasStorageCount(this, previous, -1);
            owner.reconcileReferenceListAliasCellOwners();
            if (previous != null) previous.reconcileContainerOwnerAfterMutation(owner);
            RuntimeCode.argumentArraySlotRemoved(owner, previous);
            return previous;
        }

        @Override
        public boolean remove(Object o) {
            int index = indexOf(o);
            if (index < 0) return false;
            remove(index);
            return true;
        }

        @Override
        public void clear() {
            if (!isEmpty()) {
                RuntimeScalar[] removed = toArray(new RuntimeScalar[0]);
                owner.noteIsaMutation();
                for (RuntimeScalar scalar : removed) {
                    RuntimeCode.argumentArraySlotRemoved(owner, scalar);
                }
                super.clear();
                if (owner.hasAliasStorageIndex(this)) {
                    for (RuntimeScalar scalar : removed) owner.adjustAliasStorageCount(this, scalar, -1);
                }
                for (RuntimeScalar scalar : removed) {
                    if (scalar != null) scalar.reconcileContainerOwnerAfterMutation(owner);
                }
                owner.reconcileReferenceListAliasCellOwners();
                owner.validateIsaMutation();
                return;
            }
            super.clear();
            owner.reconcileReferenceListAliasCellOwners();
            owner.validateIsaMutation();
        }

        @Override
        protected void removeRange(int fromIndex, int toIndex) {
            List<RuntimeScalar> removed = new ArrayList<>(subList(fromIndex, toIndex));
            for (int i = fromIndex; i < toIndex; i++) {
                RuntimeCode.argumentArraySlotRemoved(owner, get(i));
            }
            super.removeRange(fromIndex, toIndex);
            if (owner.hasAliasStorageIndex(this)) {
                for (RuntimeScalar scalar : removed) owner.adjustAliasStorageCount(this, scalar, -1);
            }
            for (RuntimeScalar scalar : removed) {
                if (scalar != null) scalar.reconcileContainerOwnerAfterMutation(owner);
            }
            owner.reconcileReferenceListAliasCellOwners();
        }

        @Override
        public boolean removeIf(java.util.function.Predicate<? super RuntimeScalar> filter) {
            Objects.requireNonNull(filter);
            boolean changed = false;
            Iterator<RuntimeScalar> iterator = iterator();
            while (iterator.hasNext()) {
                RuntimeScalar removed = iterator.next();
                if (filter.test(removed)) {
                    iterator.remove();
                    if (removed != null) removed.reconcileContainerOwnerAfterMutation(owner);
                    changed = true;
                }
            }
            owner.reconcileReferenceListAliasCellOwners();
            return changed;
        }

        @Override
        public boolean removeAll(java.util.Collection<?> values) {
            Objects.requireNonNull(values);
            return removeMatching(values, false);
        }

        @Override
        public boolean retainAll(java.util.Collection<?> values) {
            Objects.requireNonNull(values);
            return removeMatching(values, true);
        }

        private boolean removeMatching(java.util.Collection<?> values, boolean retainMatches) {
            java.util.List<?> membership = new ArrayList<>(values);
            boolean changed = false;
            for (int index = size() - 1; index >= 0; index--) {
                RuntimeScalar value = get(index);
                if (membership.contains(value) != retainMatches) {
                    remove(index);
                    changed = true;
                }
            }
            return changed;
        }

        @Override
        public void replaceAll(java.util.function.UnaryOperator<RuntimeScalar> operator) {
            Objects.requireNonNull(operator);
            for (int i = 0; i < size(); i++) {
                set(i, operator.apply(get(i)));
            }
        }
    }

    /** Compact backing for the common one-argument method call plus invocant. */
    private static final class InlineMethodArgumentList extends AbstractList<RuntimeScalar>
            implements RandomAccess, IdentityTokenMap.TokenKey {
        private final RuntimeArray owner;

        @Override
        public int identityToken() {
            return owner.identityToken();
        }
        private RuntimeScalar first;
        private RuntimeScalar second;
        private int inlineSize;
        private ArrayList<RuntimeScalar> expanded;

        private InlineMethodArgumentList(RuntimeArray owner) {
            this.owner = owner;
        }

        @Override
        public RuntimeScalar get(int index) {
            if (expanded != null) return expanded.get(index);
            Objects.checkIndex(index, inlineSize);
            return index == 0 ? first : second;
        }

        @Override
        public int size() {
            return expanded == null ? inlineSize : expanded.size();
        }

        @Override
        public RuntimeScalar set(int index, RuntimeScalar element) {
            RuntimeScalar previous = get(index);
            prepareStoredValue(previous, element);
            RuntimeScalar result;
            if (expanded != null) {
                result = expanded.set(index, element);
            } else if (index == 0) {
                first = element;
                result = previous;
            } else {
                second = element;
                result = previous;
            }
            if (element != null) element.markContainerOwner(owner);
            owner.markPackageRootedValue(element);
            if (previous != element && previous != null) {
                previous.reconcileContainerOwnerAfterMutation(owner);
            }
            if (owner.isaArray) owner.validateIsaMutation();
            return result;
        }

        @Override
        public void add(int index, RuntimeScalar element) {
            if (index < 0 || index > size()) throw new IndexOutOfBoundsException(index);
            prepareStoredValue(null, element);
            if (expanded != null) {
                expanded.add(index, element);
            } else if (inlineSize == 0) {
                first = element;
                inlineSize = 1;
            } else if (inlineSize == 1) {
                if (index == 0) {
                    second = first;
                    first = element;
                } else {
                    second = element;
                }
                inlineSize = 2;
            } else {
                expanded = new ArrayList<>(4);
                expanded.add(first);
                expanded.add(second);
                expanded.add(index, element);
                first = null;
                second = null;
            }
            if (element != null) element.markContainerOwner(owner);
            owner.markPackageRootedValue(element);
            modCount++;
            if (owner.isaArray) owner.validateIsaMutation();
        }

        private void prepend(RuntimeScalar element) {
            if (expanded != null || inlineSize >= 2) {
                add(0, element);
                return;
            }
            prepareStoredValue(null, element);
            if (inlineSize == 0) {
                first = element;
                inlineSize = 1;
            } else {
                second = first;
                first = element;
                inlineSize = 2;
            }
            if (element != null) element.markContainerOwner(owner);
            owner.markPackageRootedValue(element);
            modCount++;
            if (owner.isaArray) owner.validateIsaMutation();
        }

        @Override
        public boolean addAll(Collection<? extends RuntimeScalar> values) {
            return addAll(size(), values);
        }

        @Override
        public boolean addAll(int index, Collection<? extends RuntimeScalar> values) {
            if (index < 0 || index > size()) throw new IndexOutOfBoundsException(index);
            Collection<? extends RuntimeScalar> source = new ArrayList<>(values);
            if (source.isEmpty()) return false;
            if (owner.threadShared) {
                int insertionIndex = index;
                for (RuntimeScalar value : source) {
                    add(insertionIndex++, value);
                }
                return true;
            }
            if (owner.isaArray) owner.noteIsaMutation();
            int insertionIndex = index;
            for (RuntimeScalar value : source) addRaw(insertionIndex++, value);
            for (RuntimeScalar value : source) {
                if (value != null) value.markContainerOwner(owner);
                owner.markPackageRootedValue(value);
            }
            modCount++;
            if (owner.isaArray) owner.validateIsaMutation();
            return true;
        }

        private void addRaw(int index, RuntimeScalar value) {
            if (expanded != null) {
                expanded.add(index, value);
            } else if (inlineSize == 0) {
                first = value;
                inlineSize = 1;
            } else if (inlineSize == 1) {
                if (index == 0) {
                    second = first;
                    first = value;
                } else {
                    second = value;
                }
                inlineSize = 2;
            } else {
                expanded = new ArrayList<>(4);
                expanded.add(first);
                expanded.add(second);
                expanded.add(index, value);
                first = null;
                second = null;
            }
        }

        @Override
        public RuntimeScalar remove(int index) {
            RuntimeScalar previous = get(index);
            if (expanded != null) {
                expanded.remove(index);
            } else if (index == 0) {
                first = second;
                second = null;
                inlineSize--;
            } else {
                second = null;
                inlineSize--;
            }
            modCount++;
            if (owner.isaArray) owner.noteIsaMutation();
            if (previous != null) previous.reconcileContainerOwnerAfterMutation(owner);
            if (owner.isaArray) owner.validateIsaMutation();
            RuntimeCode.argumentArraySlotRemoved(owner, previous);
            return previous;
        }

        @Override
        public void clear() {
            if (isEmpty()) return;
            List<RuntimeScalar> removed = new ArrayList<>();
            for (int i = 0; i < size(); i++) removed.add(get(i));
            if (owner.isaArray) owner.noteIsaMutation();
            if (expanded != null) expanded.clear();
            first = null;
            second = null;
            inlineSize = 0;
            modCount++;
            for (RuntimeScalar scalar : removed) {
                if (scalar != null) scalar.reconcileContainerOwnerAfterMutation(owner);
            }
            if (owner.isaArray) owner.validateIsaMutation();
        }

        private void clearForStableMethodRecycle() {
            expanded = null;
            first = null;
            second = null;
            inlineSize = 0;
            modCount++;
        }

        private void prepareStoredValue(RuntimeScalar previous, RuntimeScalar element) {
            if (owner.threadShared) {
                SharedPerlStorage.validateStoredValue(element);
                SharedPerlStorage.publishBlessing(element);
            }
            owner.noteIsaMutation();
        }
    }

    public void markIsaArray() {
        isaArray = true;
    }

    public void markIsaArray(String arrayName) {
        isaArray = true;
        if (arrayName != null && arrayName.endsWith("::ISA")) {
            if (isaArrayNames == null) {
                isaArrayNames = new LinkedHashSet<>();
            }
            isaArrayNames.add(arrayName.substring(0, arrayName.length() - 5));
        }
    }

    private void noteIsaMutation() {
        if (isaArray) {
            InheritanceResolver.noteIsaMutation();
        }
    }

    private void validateIsaMutation() {
        if (isaArray && isaArrayNames != null && !isaArrayNames.isEmpty()) {
            InheritanceResolver.validateIsaArrays(isaArrayNames);
        }
    }

    void markPackageRootedValue(RuntimeScalar value) {
        if (isPackageGlobalRoot && !elementsAliased && value != null) {
            value.isPackageGlobalRoot = true;
            value.markContainerOwner(this);
            if (value.value instanceof RuntimeBase referent) {
                referent.storedInPackageGlobal = true;
            }
        }
    }

    private void markPackageRootedValues(int fromIndex) {
        if (!isPackageGlobalRoot) return;
        for (int i = Math.max(0, fromIndex); i < elements.size(); i++) {
            markPackageRootedValueAndRefresh(elements.get(i));
        }
    }

    private void markPackageRootedValueAndRefresh(RuntimeScalar value) {
        markPackageRootedValue(value);
        if (value != null) {
            value.markPrepopulatedPackageAggregateOwner(this);
            value.refreshUntrackedReferenceOwner();
        }
    }

    void refreshUntrackedElementOwners() {
        refreshUntrackedElementOwners(false);
    }

    /** Drop this dead array's owner edge from each cell without touching cell values. */
    void dropElementOwnerEdges() {
        if (elements == null) return;
        for (RuntimeScalar value : new ArrayList<>(elements)) {
            if (value != null) value.dropContainerOwnerEdge(this);
        }
    }

    void refreshUntrackedElementOwnersAfterTransfer() {
        refreshUntrackedElementOwners(true);
    }

    private void refreshUntrackedElementOwners(boolean afterTransfer) {
        if (elements == null) return;
        for (RuntimeScalar value : new ArrayList<>(elements)) {
            if (value == null) continue;
            if (afterTransfer) value.reconcileContainerOwnerAfterAggregateTransfer(this);
            else value.reconcileContainerOwnerAfterMutation(this);
        }
    }

    public void markOwnedAliasElement(RuntimeScalar scalar) {
        if (scalar == null) return;
        if (ownedAliasElements == null) {
            ownedAliasElements = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        ownedAliasElements.add(scalar);
        elementsOwned = true;
    }

    private void retainReferenceListAliasCell(RuntimeScalar scalar) {
        if (!referenceListAliasOwnerTracking || scalar == null) return;
        retainArrayAliasCell(scalar);
    }

    private List<RuntimeScalar> physicalElementList() {
        return sharedElementBacking != null && threadShared ? sharedElementBacking : elements;
    }

    private boolean hasAliasStorageIndex(List<RuntimeScalar> backing) {
        return aliasStorageIndex != null && aliasStorageIndex.backing == backing;
    }

    /** Adopt the existing slots once. Subsequent structural changes supply exact deltas. */
    private void indexAliasStorage() {
        List<RuntimeScalar> backing = physicalElementList();
        if (hasAliasStorageIndex(backing)) return;
        clearAliasStorageCounts();
        aliasStorageIndex = new AliasStorageIndex(backing);
        for (RuntimeScalar scalar : backing) {
            if (scalar != null) aliasStorageIndex.counts.merge(scalar, 1, Integer::sum);
        }
        if (referenceListAliasCellOwners != null) {
            for (RuntimeScalar scalar : referenceListAliasCellOwners.keySet()) {
                scalar.adjustAdditionalArrayAliasSlots(extraAliasSlots(scalar));
                if (!aliasStorageIndex.counts.containsKey(scalar)) queueAliasCellRelease(scalar);
            }
        }
    }

    private void clearAliasStorageCounts() {
        if (aliasStorageIndex == null) return;
        if (referenceListAliasCellOwners != null) {
            for (RuntimeScalar scalar : referenceListAliasCellOwners.keySet()) {
                scalar.adjustAdditionalArrayAliasSlots(-extraAliasSlots(scalar));
            }
        }
        aliasStorageIndex = null;
    }

    private int extraAliasSlots(RuntimeScalar scalar) {
        return aliasStorageIndex == null ? 0
                : Math.max(0, aliasStorageIndex.counts.getOrDefault(scalar, 0) - 1);
    }

    private void adjustAliasStorageCount(List<RuntimeScalar> backing, RuntimeScalar scalar, int delta) {
        if (scalar == null || !hasAliasStorageIndex(backing)) return;
        var counts = aliasStorageIndex.counts;
        int before = counts.getOrDefault(scalar, 0);
        int after = before + delta;
        if (after > 0) counts.put(scalar, after);
        else counts.remove(scalar);
        if (referenceListAliasCellOwners != null && referenceListAliasCellOwners.containsKey(scalar)) {
            scalar.adjustAdditionalArrayAliasSlots(Math.max(0, after - 1) - Math.max(0, before - 1));
            if (after == 0) queueAliasCellRelease(scalar);
        }
    }

    private void queueAliasCellRelease(RuntimeScalar scalar) {
        if (aliasStorageIndex.pendingReleases == null) {
            aliasStorageIndex.pendingReleases = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        aliasStorageIndex.pendingReleases.add(scalar);
    }

    /** Retain one scalar cell stored by refaliasing into an array slot. */
    void retainArrayAliasCell(RuntimeScalar scalar) {
        if (scalar == null) return;
        if (threadShared) {
            synchronized (elements) {
                retainStoredArrayAliasCell(scalar);
            }
        } else {
            retainStoredArrayAliasCell(scalar);
        }
    }

    private void retainStoredArrayAliasCell(RuntimeScalar scalar) {
        indexAliasStorage();
        if (referenceListAliasCellOwners == null) {
            referenceListAliasCellOwners = new IdentityHashMap<>();
        }
        if (referenceListAliasCellOwners.containsKey(scalar)) return;
        PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARRAY_ALIAS_CELL);
        owner.acquireArrayAliasCellIdentity(scalar, this);
        referenceListAliasCellOwners.put(scalar, owner);
        scalar.adjustAdditionalArrayAliasSlots(extraAliasSlots(scalar));
        if (!aliasStorageIndex.counts.containsKey(scalar)) queueAliasCellRelease(scalar);
    }

    /** Acquire the cell owner before publishing a scalar refalias in this slot. */
    void setAliasedScalarCell(int index, RuntimeScalar scalar) {
        if (threadShared && sharedElementBacking != null && sharedElementBacking.owner != this) {
            sharedElementBacking.owner.setAliasedScalarCell(index, scalar);
            return;
        }
        if (type == PLAIN_ARRAY && !threadShared && !(elements instanceof RuntimeArrayElementList)) {
            elements = newElementList(elements);
        }
        retainArrayAliasCell(scalar);
        try {
            elements.set(index, scalar);
        } catch (RuntimeException | Error failure) {
            reconcileReferenceListAliasCellOwners();
            throw failure;
        }
    }

    /** Index of the most recent {@link #containsElementCell} hit; a locality hint only. */
    private int lastCellLookupIndex;
    /** Number of active argument-stack entries, maintained only after a positive membership query. */
    int activeArgumentFrames;
    /** Whether {@link #activeArgumentFrames} is being maintained for this array. */
    boolean argumentFramesTracked;
    /** The call-staging frame that materialized this array as {@code @_}, while it is active. */
    RuntimeCode.CallArguments stagingCallFrame;
    boolean argumentFrameReferenceTaken;
    private boolean escapedArgumentStorage;

    void retainEscapedArgumentCell(RuntimeScalar scalar) {
        escapedArgumentStorage = true;
        markOwnedAliasElement(scalar);
        scalar.markContainerOwner(this);
        RuntimeScalar.incrementRefCountForContainerStore(scalar, PerlOwnerSlot.Kind.ARRAY_ELEMENT);
        if (scalar.hasMortalReturnSnapshot()) {
            scalar.finishMortalReturnHandoff();
            scalar.releaseMortalReturnValueOwner();
        }
    }

    boolean ownsStorageCell(RuntimeScalar scalar) {
        return !elementsAliased || escapedArgumentStorage && ownsElement(scalar);
    }

    /**
     * Identity membership test for an element cell. Lookups usually concern a
     * cell stored at or near the previous hit (sequential iteration) or at the
     * tail (push), so the scan expands outward from the previous hit instead of
     * walking the whole list for every query.
     */
    boolean containsElementCell(Object cell) {
        List<RuntimeScalar> list = elements;
        if (list == null || !(cell instanceof RuntimeScalar scalar)) return false;
        if (hasAliasStorageIndex(physicalElementList())) {
            if (threadShared) {
                synchronized (list) {
                    return aliasStorageIndex.counts.containsKey(scalar);
                }
            }
            return aliasStorageIndex.counts.containsKey(scalar);
        }
        try {
            return containsElementCellNear(list, scalar);
        } catch (IndexOutOfBoundsException concurrentResize) {
            // Another thread resized the list between size() and get().
            return list.contains(scalar);
        }
    }

    private boolean containsElementCellNear(List<RuntimeScalar> list, RuntimeScalar scalar) {
        int size = list.size();
        if (size == 0) return false;
        if (list.get(size - 1) == scalar) {
            lastCellLookupIndex = size - 1;
            return true;
        }
        int center = Math.min(lastCellLookupIndex, size - 1);
        int maxDistance = Math.max(center, size - 1 - center);
        for (int d = 0; d <= maxDistance; d++) {
            int up = center + d;
            if (up < size && list.get(up) == scalar) {
                lastCellLookupIndex = up;
                return true;
            }
            int down = center - d;
            if (d != 0 && down >= 0 && list.get(down) == scalar) {
                lastCellLookupIndex = down;
                return true;
            }
        }
        return false;
    }

    private void reconcileReferenceListAliasCellOwners() {
        if (referenceListAliasOwnerMutationDepth != 0 || aliasStorageIndex == null
                || aliasStorageIndex.pendingReleases == null) return;
        Set<RuntimeScalar> removals = aliasStorageIndex.pendingReleases;
        aliasStorageIndex.pendingReleases = null;
        for (RuntimeScalar cell : removals) {
            if (referenceListAliasCellOwners == null || containsElementCell(cell)) continue;
            PerlOwnerSlot owner = referenceListAliasCellOwners.remove(cell);
            if (owner != null) {
                cell.adjustAdditionalArrayAliasSlots(-extraAliasSlots(cell));
                owner.release();
            }
        }
        if (referenceListAliasCellOwners != null && referenceListAliasCellOwners.isEmpty()) {
            referenceListAliasCellOwners = null;
        }
    }

    void releaseReferenceListAliasCellOwners() {
        if (referenceListAliasCellOwners != null) {
            ArrayList<PerlOwnerSlot> owners = new ArrayList<>(referenceListAliasCellOwners.values());
            for (RuntimeScalar scalar : referenceListAliasCellOwners.keySet()) {
                scalar.adjustAdditionalArrayAliasSlots(-extraAliasSlots(scalar));
            }
            referenceListAliasCellOwners.clear();
            referenceListAliasCellOwners = null;
            for (PerlOwnerSlot owner : owners) owner.release();
        }
        if (aliasStorageIndex != null) aliasStorageIndex.pendingReleases = null;
        referenceListAliasOwnerTracking = false;
        referenceListAliasOwnerMutationDepth = 0;
    }

    boolean ownsReferenceListAliasCellOwner(PerlOwnerSlot owner, RuntimeBase cell) {
        if (owner == null || !(cell instanceof RuntimeScalar scalar)
                || referenceListAliasCellOwners == null
                || !containsElementCell(scalar)
                || owner.arrayAliasOwner() != this) {
            return false;
        }
        return referenceListAliasCellOwners.get(scalar) == owner;
    }

    public boolean ownsElement(RuntimeScalar scalar) {
        if (!elementsOwned || scalar == null) return false;
        if (!elementsAliased) return true;
        return ownedAliasElements != null && ownedAliasElements.contains(scalar);
    }

    /** Check the exact counted slot before a structural mutation removes it. */
    static boolean hasCurrentCountedArrayElementOwner(
            RuntimeArray array, RuntimeScalar scalar) {
        if (array == null || scalar == null
                || !(scalar.value instanceof RuntimeBase referent)) return false;
        PerlOwnerSlot slot = scalar.countedOwnerSlot();
        return !RuntimeCode.isCurrentArgumentAlias(scalar)
                && scalar.containerOwner == array
                && slot != null
                && slot.kind() == PerlOwnerSlot.Kind.ARRAY_ELEMENT
                && scalar.isCurrentAggregateElementOwner(referent, slot);
    }

    /** Transfer a removed slot using its pre-mutation owner proof if needed. */
    static void deferRemovedElementRelease(
            RuntimeArray array, RuntimeScalar scalar, String releaseSite,
            boolean currentCountedArrayElementOwner) {
        if ((array.ownsElement(scalar) || currentCountedArrayElementOwner)
                && scalar.refCountOwned
                && ((scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                    || scalar.type == RuntimeScalarType.GLOB)
                && scalar.value instanceof RuntimeBase base
                && base.refCount > 0) {
            array.forgetOwnedAliasElement(scalar);
            MortalList.deferDecrementFromArraySlot(base, scalar, releaseSite);
        }
    }

    /** Whole-array replacement releases owned SVs, preserving borrowed caller cells. */
    private void deferOwnedElementReleases() {
        if (!elementsAliased) {
            MortalList.deferDestroyForContainerClear(elements);
        } else if (ownedAliasElements != null) {
            MortalList.deferDestroyForContainerClear(new ArrayList<>(ownedAliasElements));
            ownedAliasElements = null;
            elementsOwned = false;
        }
    }

    private List<RuntimeScalar> ownedElementReleaseSnapshot() {
        if (!elementsAliased) return new ArrayList<>(elements);
        if (ownedAliasElements == null || ownedAliasElements.isEmpty()) return List.of();
        return new ArrayList<>(ownedAliasElements);
    }

    public void forgetOwnedAliasElement(RuntimeScalar scalar) {
        if (ownedAliasElements == null || scalar == null) return;
        ownedAliasElements.remove(scalar);
        if (ownedAliasElements.isEmpty()) {
            ownedAliasElements = null;
            if (elementsAliased) {
                elementsOwned = false;
            }
        }
    }

    /**
     * Constructs a RuntimeArray from a list of RuntimeScalar elements.
     *
     * <p>This constructor initializes the array with the elements provided in the list.
     * It creates a new ArrayList to ensure the internal list is mutable.
     *
     * @param list The list of RuntimeScalar elements to initialize the array with.
     */
    public RuntimeArray(List<RuntimeScalar> list) {
        this.elements = newElementList(list);
        refreshUntrackedElementOwners();
    }

    public RuntimeArray(RuntimeBase... values) {
        this.elements = newElementList();
        for (RuntimeBase value : values) {
            for (RuntimeScalar runtimeScalar : value) {
                this.elements.add(runtimeScalar);
            }
        }
    }

    /**
     * Constructs a RuntimeArray from a RuntimeList.
     *
     * @param a The RuntimeList to initialize the array with.
     */
    public RuntimeArray(RuntimeList a) {
        this.elements = newElementList();
        for (RuntimeScalar runtimeScalar : a) {
            this.elements.add(new RuntimeScalar(runtimeScalar));
        }
    }

    /**
     * Constructs a RuntimeArray with a single scalar value.
     *
     * @param value The initial scalar value for the array.
     */
    public RuntimeArray(RuntimeScalar value) {
        this.elements = newElementList();
        this.elements.add(value);
    }

    /**
     * Removes and returns the last value of the array.
     *
     * @param runtimeArray The array to pop the last value from
     * @return The last value of the array, or undefined if empty.
     */
    public static RuntimeScalar pop(RuntimeArray runtimeArray) {
        return switch (runtimeArray.type) {
            case PLAIN_ARRAY -> {
                if (runtimeArray.isEmpty()) {
                    yield new RuntimeScalar(); // Return undefined if empty
                }
                RuntimeScalar candidate = runtimeArray.elements.getLast();
                boolean countedArraySlot =
                        hasCurrentCountedArrayElementOwner(runtimeArray, candidate);
                if (candidate != null) {
                    deferRemovedElementRelease(runtimeArray, candidate, "RuntimeArray.pop",
                            countedArraySlot);
                }
                RuntimeScalar result = runtimeArray.elements.removeLast();
                // Sparse arrays can have null elements - return undef in that case
                if (result != null) {
                    // If this element owned a refCount (stored via push or array assignment),
                    // defer the decrement so the caller can capture the value first.
                    // This matches Perl 5's sv_2mortal on popped values.
                    // Release only an owned element. The pre-mutation slot proof
                    // handles counted owners even when the legacy summary flag is
                    // stale; borrowed @_ cells have no ARRAY_ELEMENT owner and
                    // must not consume the caller's reference.
                    yield result;
                }
                yield scalarUndef;
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(runtimeArray);
                yield pop(runtimeArray); // Recursive call after vivification
            }
            case TIED_ARRAY -> TieArray.tiedPop(runtimeArray);
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + runtimeArray.type);
        };
    }

    /**
     * Removes and returns the first value of the array.
     *
     * @param runtimeArray The array to shift the first value from
     * @return The first value of the array, or undefined if empty.
     */
    public static RuntimeScalar shift(RuntimeArray runtimeArray) {
        return switch (runtimeArray.type) {
            case PLAIN_ARRAY -> {
                if (runtimeArray.isEmpty()) {
                    yield new RuntimeScalar(); // Return undefined if empty
                }
                RuntimeScalar candidate = runtimeArray.elements.getFirst();
                boolean countedArraySlot =
                        hasCurrentCountedArrayElementOwner(runtimeArray, candidate);
                if (candidate != null) {
                    deferRemovedElementRelease(runtimeArray, candidate, "RuntimeArray.shift",
                            countedArraySlot);
                }
                RuntimeScalar result = runtimeArray.elements.removeFirst();
                // Sparse arrays can have null elements - return undef in that case
                if (result != null) {
                    // If this element owned a refCount, defer the decrement.
                    // See pop() for the owner identity rationale.
                    yield result;
                }
                yield scalarUndef;
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(runtimeArray);
                yield shift(runtimeArray); // Recursive call after vivification
            }
            case TIED_ARRAY -> TieArray.tiedShift(runtimeArray);
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + runtimeArray.type);
        };
    }

    /**
     * Gets the index of the last element in the array.
     *
     * @param runtimeArray The array to get the last index from
     * @return A RuntimeScalar lvalue containing the integer index of the last element, or -1 if the array is empty
     */
    public static RuntimeScalar indexLastElem(RuntimeArray runtimeArray) {
        if (runtimeArray.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(runtimeArray);
        }
        return new RuntimeArraySizeLvalue(runtimeArray);
    }

    /**
     * Adds values to the end of the array.
     *
     * @param runtimeArray The array to add values to.
     * @param value        The values to add.
     * @return A scalar representing the new size of the array.
     */
    public static RuntimeScalar push(RuntimeArray runtimeArray, RuntimeBase value) {
        return switch (runtimeArray.type) {
            case PLAIN_ARRAY -> {
                int sizeBefore = runtimeArray.elements.size();
                boolean wasAliased = runtimeArray.elementsAliased;
                List<RuntimeScalar> plainCopies = runtimeArray.threadShared
                        ? null : plainValueCopies(value);
                RuntimeArray staged = null;
                if (plainCopies == null) {
                    staged = new RuntimeArray();
                    value.addToArray(staged);
                }
                List<RuntimeScalar> stagedElements =
                        plainCopies != null ? plainCopies : staged.elements;
                if (plainCopies != null) {
                    runtimeArray.activateBlessedAggregateTrackingFor(plainCopies);
                    runtimeArray.elements.addAll(plainCopies);
                    runtimeArray.markPackageRootedValues(sizeBefore);
                    for (int index = sizeBefore;
                            index < runtimeArray.elements.size(); index++) {
                        if (wasAliased) {
                            runtimeArray.markOwnedAliasElement(
                                    runtimeArray.elements.get(index));
                        }
                    }
                    plainCopies.clear();
                    if (wasAliased) {
                        runtimeArray.elementsAliased = true;
                    } else {
                        runtimeArray.elementsOwned = true;
                        runtimeArray.elementsAliased = false;
                        runtimeArray.ownedAliasElements = null;
                    }
                    yield getScalarInt(runtimeArray.elements.size());
                }
                PerlOwnerSlot.Kind ownerKind = wasAliased
                        ? PerlOwnerSlot.Kind.SCALAR_CELL
                        : PerlOwnerSlot.Kind.ARRAY_ELEMENT;
                if (runtimeArray.threadShared) {
                    // Shared storage validates each STORE in order. Keep the
                    // accepted prefix if a later value is rejected, as Perl
                    // does for push(@shared, ...).
                    for (RuntimeScalar elem : staged.elements) {
                        SharedPerlStorage.validateStoredValue(elem);
                        SharedPerlStorage.publishBlessing(elem);
                        if (!wasAliased && runtimeArray.hasDurableElementLifetime()) {
                            RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
                        }
                        int index = runtimeArray.elements.size();
                        RuntimeScalar.transitionContainerSlots(
                                List.of(),
                                elem == null ? List.of() : Collections.singletonList(elem),
                                ownerKind,
                                runtimeArray,
                                () -> {
                                    runtimeArray.elements.add(elem);
                                    runtimeArray.markPackageRootedValues(index);
                                    if (wasAliased) {
                                        runtimeArray.markOwnedAliasElement(elem);
                                        runtimeArray.elementsAliased = true;
                                    } else {
                                        runtimeArray.elementsOwned = true;
                                        runtimeArray.elementsAliased = false;
                                        runtimeArray.ownedAliasElements = null;
                                    }
                                },
                                null);
                    }
                    staged.elements.clear();
                } else {
                    for (RuntimeScalar elem : stagedElements) {
                        if (!wasAliased && runtimeArray.hasDurableElementLifetime()) {
                            RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
                        }
                    }
                    RuntimeScalar.transitionContainerSlots(
                            List.of(), stagedElements, ownerKind, runtimeArray,
                            () -> {
                                runtimeArray.elements.addAll(stagedElements);
                                runtimeArray.markPackageRootedValues(sizeBefore);
                                for (int index = sizeBefore;
                                        index < runtimeArray.elements.size(); index++) {
                                    if (wasAliased) {
                                        runtimeArray.markOwnedAliasElement(
                                                runtimeArray.elements.get(index));
                                    }
                                }
                                stagedElements.clear();
                                if (wasAliased) {
                                    runtimeArray.elementsAliased = true;
                                } else {
                                    runtimeArray.elementsOwned = true;
                                    runtimeArray.elementsAliased = false;
                                    runtimeArray.ownedAliasElements = null;
                                }
                            },
                            null);
                }
                yield getScalarInt(runtimeArray.elements.size());
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(runtimeArray);
                yield push(runtimeArray, value);
            }
            case TIED_ARRAY -> TieArray.tiedPush(runtimeArray, value);
            case READONLY_ARRAY -> {
                // Perl allows push of empty list onto readonly array
                if (value instanceof RuntimeList list && list.size() == 0) {
                    yield getScalarInt(runtimeArray.elements.size());
                }
                throw new PerlCompilerException("Modification of a read-only value attempted");
            }
            default -> throw new IllegalStateException("Unknown array type: " + runtimeArray.type);
        };
    }

    /**
     * Adds values to the beginning of the array.
     *
     * @param runtimeArray The array to add values to.
     * @param value        The values to add.
     * @return A scalar representing the new size of the array.
     */
    public static RuntimeScalar unshift(RuntimeArray runtimeArray, RuntimeBase value) {

        return switch (runtimeArray.type) {
            case PLAIN_ARRAY -> {
                boolean wasAliased = runtimeArray.elementsAliased;
                List<RuntimeScalar> plainCopies = runtimeArray.threadShared
                        ? null : plainValueCopies(value);
                if (plainCopies != null) {
                    runtimeArray.activateBlessedAggregateTrackingFor(plainCopies);
                    runtimeArray.elements.addAll(0, plainCopies);
                    runtimeArray.finishPrependedSlots(0, plainCopies.size(), wasAliased);
                    yield getScalarInt(runtimeArray.elements.size());
                }
                RuntimeArray staged = new RuntimeArray();
                value.addToArray(staged);
                PerlOwnerSlot.Kind ownerKind = wasAliased
                        ? PerlOwnerSlot.Kind.SCALAR_CELL : PerlOwnerSlot.Kind.ARRAY_ELEMENT;
                if (runtimeArray.threadShared) {
                    // Like push, publish each validated shared slot before
                    // validating the next so an accepted prefix is retained.
                    for (int i = 0; i < staged.elements.size(); i++) {
                        RuntimeScalar element = staged.elements.get(i);
                        SharedPerlStorage.validateStoredValue(element);
                        SharedPerlStorage.publishBlessing(element);
                        if (!wasAliased && runtimeArray.hasDurableElementLifetime()) {
                            RuntimeScalar.retainUnstashedIoForDurableSlot(element);
                        }
                        int index = i;
                        RuntimeScalar.transitionContainerSlots(
                                List.of(), element == null ? List.of() : Collections.singletonList(element),
                                ownerKind, runtimeArray, () -> {
                                    runtimeArray.lastCellLookupIndex = index;
                                    runtimeArray.elements.add(index, element);
                                    runtimeArray.finishPrependedSlots(index, index + 1, wasAliased);
                                }, null);
                    }
                } else {
                    if (!wasAliased && runtimeArray.hasDurableElementLifetime()) {
                        for (RuntimeScalar element : staged.elements) {
                            RuntimeScalar.retainUnstashedIoForDurableSlot(element);
                        }
                    }
                    RuntimeScalar.transitionContainerSlots(
                            List.of(), staged.elements, ownerKind, runtimeArray, () -> {
                                // The inserted prefix is already known. Avoid
                                // a membership search from the old tail.
                                runtimeArray.lastCellLookupIndex = 0;
                                runtimeArray.elements.addAll(0, staged.elements);
                                runtimeArray.finishPrependedSlots(0, staged.elements.size(), wasAliased);
                            }, null);
                }
                staged.elements.clear();
                yield getScalarInt(runtimeArray.elements.size());
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(runtimeArray);
                yield unshift(runtimeArray, value);
            }
            case TIED_ARRAY -> TieArray.tiedUnshift(runtimeArray, value);
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + runtimeArray.type);
        };
    }

    private void finishPrependedSlots(int start, int end, boolean wasAliased) {
        if (isPackageGlobalRoot || wasAliased) {
            for (int index = start; index < end; index++) {
                RuntimeScalar value = elements.get(index);
                if (isPackageGlobalRoot) markPackageRootedValueAndRefresh(value);
                if (wasAliased) markOwnedAliasElement(value);
            }
        }
        if (wasAliased) {
            elementsAliased = true;
        } else {
            elementsOwned = true;
            elementsAliased = false;
            ownedAliasElements = null;
        }
    }

    public RuntimeScalar shift() {
        return shift(this);
    }

    public RuntimeScalar push(RuntimeBase value) {
        return push(this, value);
    }

    /**
     * Adds the elements of this array to another RuntimeArray.
     *
     * @param array The RuntimeArray to which elements will be added.
     */
    public void addToArray(RuntimeArray array) {
        if (this.type == AUTOVIVIFY_ARRAY) {
            if (this.strictAutovivify) {
                throw new PerlCompilerException("Can't use an undefined value as an ARRAY reference");
            }
            return;
        }

        // For tied arrays, iterate via size()/get() to dispatch through FETCHSIZE/FETCH
        // (ArrayList.iterator() bypasses TieArray's overridden methods)
        if (this.type == TIED_ARRAY) {
            List<RuntimeScalar> targetElements = array.elements;
            int size = this.size();
            for (int i = 0; i < size; i++) {
                RuntimeScalar element = this.get(i);
                RuntimeScalar v = new RuntimeScalar();
                element.addToScalar(v);
                targetElements.add(v);
            }
            return;
        }

        List<RuntimeScalar> targetElements = array.elements;

        // If pushing array onto itself, make a copy to avoid ConcurrentModificationException
        List<RuntimeScalar> sourceElements = (this == array) ?
                new ArrayList<>(this.elements) : this.elements;

        for (RuntimeScalar arrElem : sourceElements) {
            if (arrElem == null) {
                targetElements.add(null);
            } else if (arrElem instanceof RuntimeArrayReverseHoleProxy reverseHole
                    && reverseHole.isUnmaterializedSourceHole()) {
                targetElements.add(null);
            } else {
                RuntimeScalar v = new RuntimeScalar();
                arrElem.addToScalar(v);
                targetElements.add(v);
            }
        }
    }

    // Methods used by array literal constructor
    public void add(RuntimeBase value) {
        value.addToArray(this);
    }

    public void add(RuntimeScalar value) {
        // Incref immediately on anon-array-literal add so intermediate
        // MortalList.flush() calls from subsequent expressions (e.g., another
        // `bless {...}` assignment) do not drop a pending-mortal referent to
        // refCount=0 before createReferenceWithTrackedElements finalizes the
        // array. incrementRefCountForContainerStore is idempotent, so the
        // final pass in createReferenceWithTrackedElements is a no-op for
        // these. See tt_arr2.pl / TT directive.t repro.
        //
        // NOTE: This method is ONLY called from the anon-array-literal
        // emit path (EmitLiteral -> addElementToArray -> INVOKEVIRTUAL
        // "add(LRuntimeScalar;)V"), which is *always* followed by
        // `createReferenceWithTrackedElements` at the end of the literal.
        // That final call walks the array's elements and pairs each
        // incref here with a corresponding refCount-owning reference,
        // so the accounting balances.
        //
        // Do NOT port this incref into {@link RuntimeScalar#addToArray}:
        // that sister method is also used for arg-list construction
        // (`f($g)` -> args.addToArray), where no matching decref exists,
        // and the leaked +1 would break DBIC
        // t/storage/txn_scope_guard.t#18 (zombie-ref double-DESTROY
        // detection). See the long comment on
        // {@link RuntimeScalar#addToArray} for the full analysis and
        // minimal repro.
        RuntimeScalar copy = new RuntimeScalar(value);
        if (threadShared) {
            SharedPerlStorage.validateStoredValue(copy);
            SharedPerlStorage.publishBlessing(copy);
        }
        RuntimeScalar.transitionContainerSlots(
                List.of(), Collections.singletonList(copy), PerlOwnerSlot.Kind.ARRAY_ELEMENT,
                this,
                () -> elements.add(copy), null);
    }

    /**
     * Add a scalar produced by a deep-clone operation without invoking Perl
     * assignment semantics.  Assignment normally FETCHes a tied scalar, but
     * Storable must retain the cloned scalar's tie magic in the destination
     * array slot.
     */
    public void addClonedElement(RuntimeScalar value) {
        if (value != null) {
            if (threadShared) {
                SharedPerlStorage.validateStoredValue(value);
                SharedPerlStorage.publishBlessing(value);
            }
            if (hasDurableElementLifetime()) {
                RuntimeScalar.retainUnstashedIoForDurableSlot(value);
            }
        }
        RuntimeScalar.transitionContainerSlots(
                List.of(), value == null ? List.of() : Collections.singletonList(value),
                PerlOwnerSlot.Kind.ARRAY_ELEMENT,
                this,
                () -> elements.add(value), null);
    }

    public void add(RuntimeArray value) {
        value.addToArray(this);
    }

    public void add(RuntimeHash value) {
        value.addToArray(this);
    }

    public void add(RuntimeList value) {
        value.addToArray(this);
    }

    /**
     * Adds this array to a RuntimeList.
     *
     * @param list The RuntimeList to which elements will be added.
     */
    public void addToList(RuntimeList list) {
        list.add(this);
    }

    /**
     * Returns the number of elements in the array.
     *
     * @return The size of the array.
     */
    public int countElements() {
        return elements.size();
    }

    public boolean isEmpty() {
        return elements.isEmpty();
    }

    /**
     * Adds the size of the array to a RuntimeScalar.
     *
     * @param scalar The RuntimeScalar object.
     * @return The scalar with the size of the array set.
     */
    public RuntimeScalar addToScalar(RuntimeScalar scalar) {
        return scalar.set(this.size());
    }

    /**
     * Checks if a specific index exists.
     *
     * @param index The index of the value to retrieve.
     * @return Perl value True or False.
     */
    public RuntimeScalar exists(int index) {
        return switch (type) {
            case PLAIN_ARRAY -> {
                if (index < 0) {
                    index = elements.size() + index; // Handle negative indices
                }
                if (index < 0 || index >= elements.size()) {
                    yield scalarFalse;
                }
                // Check if the element at index is null
                RuntimeScalar element = elements.get(index);
                yield (element == null || (element instanceof RuntimeArrayProxyEntry proxy
                        && !proxy.hasLvalue())) ? scalarFalse : scalarTrue;
            }
            case AUTOVIVIFY_ARRAY -> scalarFalse;
            case TIED_ARRAY -> {
                int idx = index;
                if (idx < 0 && !TieArray.negativeIndicesAllowed(this)) {
                    idx = TieArray.tiedFetchSize(this).getInt() + idx;
                    if (idx < 0) {
                        yield scalarFalse;   // still negative: doesn't exist
                    }
                }
                yield TieArray.tiedExists(this, getScalarInt(idx));
            }
            case READONLY_ARRAY -> {
                if (index < 0) {
                    index = elements.size() + index; // Handle negative indices
                }
                if (index < 0 || index >= elements.size()) {
                    yield scalarFalse;
                }
                RuntimeScalar element = elements.get(index);
                yield (element == null || (element instanceof RuntimeArrayProxyEntry proxy
                        && !proxy.hasLvalue())) ? scalarFalse : scalarTrue;
            }
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    public RuntimeScalar exists(RuntimeScalar index) {
        return this.exists(index.getInt());
    }

    /**
     * Delete an array element.
     *
     * @param index The index of the value to delete.
     * @return The value deleted.
     */
    public RuntimeScalar delete(int index) {
        return switch (type) {
            case PLAIN_ARRAY -> {
                if (index < 0) {
                    index = elements.size() + index; // Handle negative indices
                }
                if (index < 0 || index >= elements.size()) {
                    yield scalarUndef;
                }
                if (index == elements.size() - 1) {
                    RuntimeScalar previous = pop(this);
                    // Perl arrays do not retain trailing nonexistent slots after
                    // deleting the last existing element. This matters for sparse
                    // arrays and for restoring a localized high tied index.
                    while (!elements.isEmpty() && isEmptySlot(elements.getLast())) {
                        elements.removeLast();
                    }
                    yield previous;
                }
                RuntimeScalar ownerScalar = elements.get(index);
                boolean countedArraySlot =
                        hasCurrentCountedArrayElementOwner(this, ownerScalar);
                RuntimeScalar previous = this.get(index);
                if (ownerScalar != null) {
                    deferRemovedElementRelease(this, ownerScalar, "RuntimeArray.delete",
                            countedArraySlot);
                }
                this.elements.set(index, null);
                yield previous;
            }
            case AUTOVIVIFY_ARRAY -> scalarUndef;
            case TIED_ARRAY -> {
                int idx = index;
                if (idx < 0 && !TieArray.negativeIndicesAllowed(this)) {
                    idx = TieArray.tiedFetchSize(this).getInt() + idx;
                    if (idx < 0) {
                        yield scalarUndef;   // still negative: nothing to delete
                    }
                }
                yield TieArray.tiedDelete(this, getScalarInt(idx));
            }
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    /**
     * Deletes multiple array elements at the specified indices.
     *
     * @param indices The list of indices to delete.
     * @return A RuntimeList containing the deleted values.
     */
    public RuntimeList deleteSlice(RuntimeList indices) {
        // Collect all indices and their values first (to preserve order)
        List<Integer> indexList = new ArrayList<>();
        for (RuntimeScalar indexScalar : indices) {
            indexList.add(indexScalar.getInt());
        }

        // Create result list to store deleted values in original order
        RuntimeList result = new RuntimeList();

        // First pass: collect values in original order
        for (Integer index : indexList) {
            RuntimeScalar value = this.get(index);
            result.elements.add(value.getDefinedBoolean() ? new RuntimeScalar(value) : scalarUndef);
        }

        // Sort indices in descending order for deletion
        List<Integer> sortedIndices = new ArrayList<>(indexList);
        sortedIndices.sort((a, b) -> b.compareTo(a)); // Sort descending

        // Second pass: delete elements starting from highest index
        for (Integer index : sortedIndices) {
            this.delete(index);
        }

        return result;
    }

    /**
     * Deletes multiple array elements and returns key-value pairs: delete %array[indices]
     *
     * @param indices The list of indices to delete.
     * @return A RuntimeList containing alternating indices and values.
     */
    public RuntimeList deleteKeyValueSlice(RuntimeList indices) {
        // Collect all indices and their values first (to preserve order)
        List<Integer> indexList = new ArrayList<>();
        for (RuntimeScalar indexScalar : indices) {
            indexList.add(indexScalar.getInt());
        }

        // Create result list to store index/value pairs in original order
        RuntimeList result = new RuntimeList();

        // First pass: collect index/value pairs in original order
        for (Integer index : indexList) {
            RuntimeScalar value = this.get(index);
            result.elements.add(new RuntimeScalar(index));  // Add the index
            result.elements.add(value.getDefinedBoolean() ? new RuntimeScalar(value) : scalarUndef);  // Add the value
        }

        // Sort indices in descending order for deletion
        List<Integer> sortedIndices = new ArrayList<>(indexList);
        sortedIndices.sort((a, b) -> b.compareTo(a)); // Sort descending

        // Second pass: delete elements starting from highest index
        for (Integer index : sortedIndices) {
            this.delete(index);
        }

        return result;
    }

    public RuntimeScalar delete(RuntimeScalar index) {
        return this.delete(index.getInt());
    }

    /**
     * Implements `delete local $array[index]`.
     * Saves the current state of the array element, deletes it,
     * and arranges for restoration when the enclosing scope exits.
     */
    public RuntimeScalar deleteLocal(int index) {
        return deleteLocal(new RuntimeScalar(index));
    }

    public RuntimeScalar deleteLocal(RuntimeScalar indexScalar) {
        int index = indexScalar.getInt();
        if (type == TIED_ARRAY) {
            if (index < 0 && !TieArray.negativeIndicesAllowed(this)) {
                index = TieArray.tiedFetchSize(this).getInt() + index;
            }
            final RuntimeScalar tiedIndex = new RuntimeScalar(index);
            final boolean tiedHasStoreSize = TieArray.tiedHasMethod(this, "STORESIZE");
            final boolean tiedExisted = TieArray.tiedExists(this, tiedIndex).getBoolean();
            final RuntimeScalar tiedSavedValue = tiedExisted
                    ? new RuntimeScalar(TieArray.tiedFetch(this, tiedIndex)) : null;
            final RuntimeScalar tiedReturnValue = tiedExisted
                    ? new RuntimeScalar(tiedSavedValue) : new RuntimeScalar();
            RuntimeArray self = this;

            DynamicVariableManager.pushLocalVariable(new DynamicState() {
                @Override
                public void dynamicSaveState() {
                    if (tiedExisted) {
                        TieArray.tiedDelete(self, tiedIndex);
                    }
                }

                @Override
                public void dynamicRestoreState() {
                    if (tiedExisted) {
                        TieArray.tiedStore(self, tiedIndex, tiedSavedValue);
                    } else if (TieArray.tiedExists(self, tiedIndex).getBoolean()) {
                        // A missing localized slot needs removing only if its
                        // dynamic scope subsequently stored a value.  Avoid a
                        // spurious DELETE for an untouched missing slot.
                        TieArray.tiedDelete(self, tiedIndex);
                    }
                    if (!tiedHasStoreSize) {
                        int currentSize = TieArray.tiedFetchSize(self).getInt();
                        int targetSize = currentSize;
                        while (targetSize > 0
                                && !TieArray.tiedExists(self, new RuntimeScalar(targetSize - 1)).getBoolean()) {
                            targetSize--;
                        }
                        self.tiedLocalSizeOverride = targetSize;
                    }
                }
            });
            return tiedReturnValue;
        }
        if (index < 0) {
            index = elements.size() + index;
        }
        RuntimeScalar existingElement = index >= 0 && index < elements.size()
                ? elements.get(index) : null;
        boolean existed = existingElement != null
                && !(existingElement instanceof RuntimeArrayProxyEntry proxy && !proxy.hasLvalue());
        // local must restore the original slot, not a scalar copy of it.  An
        // array entry can be ref-aliased (for example, `$a[0]` aliased to
        // `$_`), and copying the wrapper here loses that alias identity when
        // the dynamic scope exits.
        RuntimeScalar savedValue = existed ? existingElement : null;
        RuntimeScalar returnValue = existed ? new RuntimeScalar(elements.get(index)) : new RuntimeScalar();
        int savedSize = elements.size();
        RuntimeArray self = this;
        final int idx = index;

        DynamicVariableManager.pushLocalVariable(new DynamicState() {
            @Override
            public void dynamicSaveState() {
                // Delete the element during save phase
                if (idx >= 0 && idx < self.elements.size()) {
                    if (idx == self.elements.size() - 1) {
                        // Last element - actually remove it
                        self.elements.removeLast();
                        while (!self.elements.isEmpty() && isEmptySlot(self.elements.getLast())) {
                            self.elements.removeLast();
                        }
                    } else {
                        self.elements.set(idx, null);
                        while (!self.elements.isEmpty() && isEmptySlot(self.elements.getLast())) {
                            self.elements.removeLast();
                        }
                    }
                }
            }

            @Override
            public void dynamicRestoreState() {
                boolean releasedLocalizedOwner = false;
                // undef @array can remove the container slots while one or
                // more element locals are active. Restore the pre-local
                // container shape first; nested local states then restore
                // their individual slots, leaving untouched elements undef.
                if (savedSize > 0 && self.elements.isEmpty()) {
                    self.elements.addAll(Collections.nCopies(savedSize, null));
                }
                // A localized assignment beyond the old end temporarily grows
                // the array. If that localized slot is still the tail, remove
                // the growth as Perl does when the scope exits. Preserve later
                // elements explicitly appended beyond it during the scope.
                if (!existed && idx >= savedSize) {
                    // Remove the localized slot itself, but retain values
                    // assigned to intervening slots during the scope.
                    while (self.elements.size() > idx) {
                        RuntimeScalar candidate = self.elements.getLast();
                        boolean countedArraySlot =
                                hasCurrentCountedArrayElementOwner(self, candidate);
                        if (candidate != null) {
                            MortalList.deferIoOwnerRelease(candidate);
                            deferRemovedElementRelease(self, candidate,
                                    "RuntimeArray.deleteLocal", countedArraySlot);
                        }
                        RuntimeScalar removed = self.elements.removeLast();
                        if (removed != null) {
                            releasedLocalizedOwner = true;
                        }
                    }
                    while (self.elements.size() > savedSize
                            && isEmptyLocalPlaceholder(self.elements.getLast())) {
                        self.elements.removeLast();
                    }
                }
                // Restore original size if needed
                while (self.elements.size() < savedSize) {
                    self.elements.add(null);
                }
                if (existed) {
                    if (idx < self.elements.size()) {
                        RuntimeScalar displaced = self.elements.get(idx);
                        boolean countedArraySlot =
                                hasCurrentCountedArrayElementOwner(self, displaced);
                        if (displaced != null && displaced != savedValue) {
                            MortalList.deferIoOwnerRelease(displaced);
                            deferRemovedElementRelease(self, displaced,
                                    "RuntimeArray.deleteLocal", countedArraySlot);
                            releasedLocalizedOwner = true;
                        }
                        self.elements.set(idx, savedValue);
                    }
                } else if (idx >= 0 && idx < self.elements.size()) {
                    RuntimeScalar displaced = self.elements.get(idx);
                    boolean countedArraySlot =
                            hasCurrentCountedArrayElementOwner(self, displaced);
                    if (displaced != null) {
                        MortalList.deferIoOwnerRelease(displaced);
                        deferRemovedElementRelease(self, displaced,
                                "RuntimeArray.deleteLocal", countedArraySlot);
                        releasedLocalizedOwner = true;
                    }
                    self.elements.set(idx, null);
                }
                if (releasedLocalizedOwner) MortalList.flush();
            }
        });

        return returnValue;
    }

    /** A read of a sparse hole leaves an unbound proxy that is still empty. */
    private static boolean isEmptyLocalPlaceholder(RuntimeScalar value) {
        return value == null
                || (value instanceof RuntimeArrayProxyEntry proxy && !proxy.hasLvalue())
                || (value.type & RuntimeScalarType.UNDEF) != 0;
    }

    /**
     * Replace an array element with a fresh localized slot and return its
     * lvalue. Unlike localizing the fetched scalar in place, this also works
     * when the old element aliases a read-only literal through {@code @_}.
     */
    /** A sparse hole may be represented by an unvivified proxy after an lvalue read. */
    static boolean isEmptySlot(RuntimeScalar value) {
        return value == null || (value instanceof RuntimeArrayProxyEntry proxy && !proxy.hasLvalue());
    }

    public RuntimeScalar localize(int index) {
        deleteLocal(index);
        return get(index);
    }

    public RuntimeScalar localize(RuntimeScalar index) {
        deleteLocal(index);
        return get(index);
    }

    /**
     * Deletes a slice of the array with local semantics: delete local @array[indices]
     * Each element is saved and restored when the current scope exits.
     *
     * @param indices The RuntimeList containing the indices to delete.
     * @return A RuntimeList containing the deleted values.
     */
    public RuntimeList deleteLocalSlice(RuntimeList indices) {
        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar indexScalar : indices) {
            outElements.add(this.deleteLocal(indexScalar));
        }
        return result;
    }

    /** Return proxies for array slots in a slice, preserving lvalue identity. */
    public RuntimeList getLvalueSlice(RuntimeList indices) {
        RuntimeList result = new RuntimeList();
        for (RuntimeScalar index : indices) {
            result.elements.add(type == TIED_ARRAY ? getLocalLvalue(index) : getLvalue(index));
        }
        return result;
    }

    /** Return aliases for slice values passed as subroutine arguments. */
    public RuntimeList getCallArgumentSlice(RuntimeList indices) {
        extendForCallArgumentSlice(indices);
        RuntimeList result = new RuntimeList();
        for (RuntimeScalar index : indices) {
            // A call aliases the current cell even if a later expression
            // shifts the source array before the callee starts.
            result.elements.add(get(index));
        }
        return result;
    }

    /** Return an alias for a one-element array slice passed as an argument. */
    public RuntimeScalar getCallArgument(int index) {
        extendForCallArgumentIndex(index);
        return get(index);
    }

    /** Scalar-index overload used by dynamic one-element slice arguments. */
    public RuntimeScalar getCallArgument(RuntimeScalar index) {
        return getCallArgument(index.getInt());
    }

    private void extendForCallArgumentSlice(RuntimeList indices) {
        if (type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }
        if (type != PLAIN_ARRAY) return;
        int highestIndex = -1;
        for (RuntimeScalar index : indices) {
            int value = index.getInt();
            if (value > highestIndex) highestIndex = value;
        }
        if (highestIndex >= elements.size()) {
            setLastElementIndex(new RuntimeScalar(highestIndex));
        }
    }

    private void extendForCallArgumentIndex(int index) {
        if (type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }
        if (type == PLAIN_ARRAY && index >= elements.size()) {
            setLastElementIndex(new RuntimeScalar(index));
        }
    }

    /**
     * Gets a value at a specific index.
     *
     * @param index The index of the value to retrieve.
     * @return The value at the specified index, or a proxy if out of bounds.
     */
    public RuntimeScalar get(int index) {

        if (this.type == TIED_ARRAY) {
            return get(new RuntimeScalar(index));
        }
        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        int originalIndex = index;
        if (index < 0) {
            index = elements.size() + index; // Handle negative indices
            // On a source array, Perl's aliased sparse-slot path retains the
            // hole immediately before the negative-index position (perl #118691).
            // An alias array still indexes its final positional argument.
            if (!elementsAliased && elements.size() > 1 && index > 0 && index < elements.size()
                    && isEmptySlot(elements.get(index))) {
                index--;
            }
        }
        if (index < 0 || index >= elements.size()) {
            // Lazy autovivification
            return new RuntimeArrayProxyEntry(this, index, originalIndex);
        }

        // Check if the element is null and return proxy if it is
        RuntimeScalar element = elements.get(index);
        if (element == null) {
            // Retain a physical proxy for a sparse slot so an alias obtained
            // through a call argument follows that slot after structural
            // changes.  Out-of-range reads remain detached proxies above.
            RuntimeArrayProxyEntry proxy = new RuntimeArrayProxyEntry(this, index, originalIndex);
            elements.set(index, proxy);
            return proxy;
        }

        // Only record ownership for arrays that own their elements. Aliased
        // arrays like @_ borrow scalars from the caller; recording @_ as the
        // owner here would let clearStaleLocalArrayAliases() later zero out the
        // caller's variable when @_ is shifted (GH-1682).
        if (elementsOwned) {
            element.recordLocalArrayOwner(this, index);
        }
        return SharedPerlStorage.fetchedElement(this, element);
    }

    /** Return a proxy for an array slot even when that slot already exists. */
    public RuntimeScalar getLvalue(int index) {
        if (this.type == TIED_ARRAY) {
            return get(index);
        }
        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }
        int originalIndex = index;
        if (index < 0) {
            index = elements.size() + index;
            if (!elementsAliased && elements.size() > 1 && index > 0 && index < elements.size()
                    && isEmptySlot(elements.get(index))) {
                index--;
            }
        }
        if (index < 0 || index >= elements.size()) {
            return new RuntimeArrayProxyEntry(this, index, originalIndex);
        }
        RuntimeScalar element = elements.get(index);
        if (element == null) {
            RuntimeArrayProxyEntry proxy = new RuntimeArrayProxyEntry(this, index, originalIndex);
            elements.set(index, proxy);
            return proxy;
        }
        // Keep an lvalue proxy even for an existing slot: refaliasing may
        // replace a read-only element with a new referent.
        return new RuntimeArrayProxyEntry(this, index, originalIndex);
    }

    /** Fetch an array element for an lvalue, honoring lexical store suppression. */
    public RuntimeScalar getForStore(RuntimeScalar index) {
        if (type == AUTOVIVIFY_ARRAY
                && org.perlonjava.runtime.perlmodule.Autovivification.checkStore()) {
            return new RuntimeScalar();
        }
        return get(index);
    }

    /**
     * Return an array element used as an intermediate {@code local} lvalue.
     * A missing/undef intermediate cannot be localized through a subsequent
     * array dereference: unlike ordinary lvalue access, Perl raises instead
     * of autovivifying it.
     */
    public RuntimeScalar getForLocalLvalue(RuntimeScalar index) {
        if (type == TIED_ARRAY) return getLocalLvalue(index);

        int slot = index.getInt();
        if (slot < 0) slot = elements.size() + slot;
        RuntimeScalar existing = slot >= 0 && slot < elements.size()
                ? elements.get(slot) : null;
        if (existing == null || existing.type == RuntimeScalarType.UNDEF
                || existing instanceof RuntimeArrayProxyEntry proxy && !proxy.hasLvalue()) {
            throw new PerlCompilerException(
                    "Can't use an undefined value as an ARRAY reference");
        }
        return get(index);
    }

    public RuntimeScalar getForLocalLvalue(int index) {
        return getForLocalLvalue(new RuntimeScalar(index));
    }

    /**
     * Fetch an array element for a non-vivifying probe such as
     * {@code defined $array[0][0]}.  Perl leaves an absent intermediate slot
     * absent in that context; returning a detached undef lets the following
     * dereference produce undef without installing an autovivified array.
     */
    public RuntimeScalar getForDefinedProbe(RuntimeScalar index) {
        if (type == TIED_ARRAY) return get(index);

        int slot = index.getInt();
        if (slot < 0) slot = elements.size() + slot;
        RuntimeScalar existing = slot >= 0 && slot < elements.size()
                ? elements.get(slot) : null;
        return existing == null || existing.type == RuntimeScalarType.UNDEF
                ? new RuntimeScalar() : get(index);
    }

    public RuntimeScalar getForDefinedProbe(int index) {
        return getForDefinedProbe(new RuntimeScalar(index));
    }

    /** Scalar-index variant of {@link #getLvalue(int)}. */
    public RuntimeScalar getLvalue(RuntimeScalar index) {
        return getLvalue(index.getInt());
    }

    /** Lvalue for local element assignment; tied arrays must delete/localize first. */
    public RuntimeScalar getLocalLvalue(RuntimeScalar index) {
        if (type != TIED_ARRAY) return get(index);
        deleteLocal(index);
        RuntimeScalar fetched = get(index);
        return fetched.value instanceof RuntimeTiedArrayProxyEntry proxy ? proxy : fetched;
    }

    /**
     * Gets a value at a specific index using a scalar.
     *
     * @param value The scalar representing the index.
     * @return The value at the specified index, or a proxy if out of bounds.
     */
    public RuntimeScalar get(RuntimeScalar value) {

        // Perl warns "Use of uninitialized value in array element" whenever an
        // undef value is used as an array subscript (both read and lvalue/
        // autoviv use this path). Matches perl's behavior under `use warnings`.
        if (value != null && value.type == RuntimeScalarType.UNDEF) {
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value in array element"),
                    RuntimeScalarCache.scalarEmptyString,
                    "uninitialized");
        }

        if (this.type == TIED_ARRAY) {
            int idx = value.getInt();
            Integer outOfRangeOriginal = null;
            if (idx < 0 && !TieArray.negativeIndicesAllowed(this)) {
                // Perl normalizes negative indices (idx + FETCHSIZE) before dispatching
                // to FETCH, unless the tied package opts out via $Pkg::NEGATIVE_INDICES.
                // If the normalized result is STILL negative, Perl does not call FETCH
                // at all: reads yield undef, writes throw "Modification of non-
                // creatable array value attempted".
                int normalized = TieArray.tiedFetchSize(this).getInt() + idx;
                if (normalized < 0) {
                    outOfRangeOriginal = idx;
                } else {
                    value = new RuntimeScalar(normalized);
                }
            }
            RuntimeScalar v = new RuntimeScalar();
            v.type = TIED_SCALAR;
            v.value = new RuntimeTiedArrayProxyEntry(this, value, outOfRangeOriginal);
            return v;
        }
        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        int index = value.getInt();
        int originalIndex = index;
        if (index < 0) {
            index = elements.size() + index; // Handle negative indices
            if (!elementsAliased && elements.size() > 1 && index > 0 && index < elements.size()
                    && isEmptySlot(elements.get(index))) {
                index--;
            }
        }
        if (index < 0 || index >= elements.size()) {
            // Lazy autovivification
            return new RuntimeArrayProxyEntry(this, index, originalIndex);
        }

        // Check if the element is null and return proxy if it is
        RuntimeScalar element = elements.get(index);
        if (element == null) {
            RuntimeArrayProxyEntry proxy = new RuntimeArrayProxyEntry(this, index, originalIndex);
            elements.set(index, proxy);
            return proxy;
        }

        // Only record ownership for arrays that own their elements (GH-1682).
        if (elementsOwned) {
            element.recordLocalArrayOwner(this, index);
        }
        return SharedPerlStorage.fetchedElement(this, element);
    }

    /**
     * Sets the whole array to a single scalar value.
     *
     * @param value The scalar value to set.
     * @return The updated RuntimeArray.
     */
    public RuntimeArray set(RuntimeScalar value) {
        if (this.type == READONLY_ARRAY) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        this.eachIteratorIndex = null;
        if (value != null) {
            if (hasDurableElementLifetime()) {
                RuntimeScalar.retainUnstashedIoForDurableSlot(value);
            }
        }
        List<RuntimeScalar> displaced = ownedElementReleaseSnapshot();
        Collection<RuntimeScalar> replacements = value == null
                ? List.of() : Collections.singletonList(value);
        RuntimeScalar.transitionContainerSlots(
                displaced, replacements, PerlOwnerSlot.Kind.ARRAY_ELEMENT,
                this,
                () -> {
                    this.elements.clear();
                    releaseReferenceListAliasCellOwners();
                    this.ownedAliasElements = null;
                    this.elementsAliased = false;
                    this.elements.add(value);
                    elementsOwned = true;
                    markPackageRootedValue(value);
                },
                MortalList::deferDestroyForContainerClear);
        MortalList.flush();
        return this;
    }

    /**
     * Copies of the list's values when every value is a plain non-reference
     * scalar, or null. Such copies own no referent and no IO, so they can be
     * staged in an ordinary list instead of a tracked array whose owner edges
     * would be added and removed again before publication.
     */
    private static List<RuntimeScalar> plainValueCopies(RuntimeBase source) {
        if (source instanceof RuntimeScalar single) {
            if (!isPlainValueScalar(single)) return null;
            List<RuntimeScalar> copies = new ArrayList<>(1);
            copies.add(new RuntimeScalar(single));
            return copies;
        }
        if (source == null || source.getClass() != RuntimeList.class) return null;
        List<RuntimeBase> values = ((RuntimeList) source).elements;
        int size = values.size();
        for (int i = 0; i < size; i++) {
            if (!(values.get(i) instanceof RuntimeScalar scalar) || !isPlainValueScalar(scalar)) {
                return null;
            }
        }
        List<RuntimeScalar> copies = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            copies.add(new RuntimeScalar((RuntimeScalar) values.get(i)));
        }
        return copies;
    }

    private static boolean isPlainValueScalar(RuntimeScalar scalar) {
        return (scalar.getClass() == RuntimeScalar.class
                    || scalar.getClass() == RuntimeScalarReadOnly.class)
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) == 0
                && scalar.type != RuntimeScalarType.TIED_SCALAR
                && scalar.type != RuntimeScalarType.READONLY_SCALAR
                && !(scalar.value instanceof RuntimeBase);
    }

    /** Publish fresh plain-value copies as this unshared array's elements. */
    private RuntimeArray setFromPlainValueCopies(List<RuntimeScalar> copies) {
        if (elements.isEmpty() && !elementsAliased) {
            activateBlessedAggregateTrackingFor(copies);
            elements.addAll(copies);
            markPackageRootedValues(0);
            elementsOwned = true;
            return plainValueAssignmentResult();
        }
        if (hasDurableElementLifetime()) {
            for (RuntimeScalar copy : copies) {
                RuntimeScalar.retainUnstashedIoForDurableSlot(copy);
            }
        }
        List<RuntimeScalar> displaced = ownedElementReleaseSnapshot();
        RuntimeScalar.transitionContainerSlots(
                displaced, copies, PerlOwnerSlot.Kind.ARRAY_ELEMENT, this,
                () -> {
                    this.elements.clear();
                    releaseReferenceListAliasCellOwners();
                    this.elements.addAll(copies);
                    this.markPackageRootedValues(0);
                    this.elementsOwned = true;
                    this.elementsAliased = false;
                    this.ownedAliasElements = null;
                },
                MortalList::deferDestroyForContainerClear);
        return plainValueAssignmentResult();
    }

    private RuntimeArray plainValueAssignmentResult() {
        RuntimeArray result = new RuntimeArray();
        result.addBorrowedListResultValues(this.elements);
        result.scalarContextSize = this.elements.size();
        MortalList.flushAboveMark();
        return result;
    }

    /**
     * Replaces the whole array with the elements of a list.
     *
     * @param list The list to set.
     * @return The updated RuntimeArray.
     */
    @Override
    public RuntimeArray setFromList(RuntimeList list) {
        return switch (type) {
            case PLAIN_ARRAY -> {
                this.eachIteratorIndex = null;
                // Check if the list contains references to this array's elements
                // If so, we need to save the values before clearing
                boolean needsCopy = false;
                for (RuntimeBase elem : list.elements) {
                    if (elem instanceof RuntimeArray && elem == this) {
                        needsCopy = true;
                        break;
                    }
                }

                RuntimeList source = list;
                if (needsCopy) {
                    // Make a defensive source copy before materializing the
                    // replacement, since the RHS may include this array.
                    RuntimeList listCopy = new RuntimeList();
                    for (RuntimeBase elem : list.elements) {
                        if (elem instanceof RuntimeArray && elem == this) {
                            // Copy this array's current contents
                            for (RuntimeScalar s : this.elements) {
                                listCopy.elements.add(s);
                            }
                        } else {
                            listCopy.elements.add(elem);
                        }
                    }
                    source = listCopy;
                }

                // Materialize the RHS and acquire each destination edge before
                // replacing the current elements. This keeps the replacement
                // alive throughout publication and gives each copied scalar an
                // owner identity for this array slot.
                if (!threadShared) {
                    List<RuntimeScalar> plainCopies = plainValueCopies(source);
                    if (plainCopies != null) {
                        yield setFromPlainValueCopies(plainCopies);
                    }
                }
                RuntimeArray staged = new RuntimeArray();
                source.addToArray(staged);
                if (threadShared) {
                    // An array assignment to shared storage is a sequence of
                    // validated slot stores. Publish each accepted edge before
                    // validating the next one so a rejected value leaves the
                    // same partial result as system Perl.
                    List<RuntimeScalar> displaced = ownedElementReleaseSnapshot();
                    RuntimeScalar.transitionContainerSlots(
                            displaced, List.of(), PerlOwnerSlot.Kind.ARRAY_ELEMENT, this,
                            () -> {
                                this.elements.clear();
                                releaseReferenceListAliasCellOwners();
                                this.elementsOwned = true;
                                this.elementsAliased = false;
                                this.ownedAliasElements = null;
                            },
                            MortalList::deferDestroyForContainerClear);
                    for (RuntimeScalar elem : staged.elements) {
                        SharedPerlStorage.validateStoredValue(elem);
                        SharedPerlStorage.publishBlessing(elem);
                        if (hasDurableElementLifetime()) {
                            RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
                        }
                        int index = this.elements.size();
                        RuntimeScalar.transitionContainerSlots(
                                List.of(),
                                elem == null ? List.of() : Collections.singletonList(elem),
                                PerlOwnerSlot.Kind.ARRAY_ELEMENT,
                                this,
                                () -> {
                                    this.elements.add(elem);
                                    this.markPackageRootedValues(index);
                                    this.elementsOwned = true;
                                    this.elementsAliased = false;
                                    this.ownedAliasElements = null;
                                },
                                null);
                    }
                    staged.elements.clear();

                    RuntimeArray result = new RuntimeArray();
                    result.addBorrowedListResultValues(this.elements);
                    result.scalarContextSize = this.elements.size();
                    MortalList.flushAboveMark();
                    yield result;
                }
                for (RuntimeScalar elem : staged.elements) {
                    if (hasDurableElementLifetime()) {
                        RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
                    }
                }

                List<RuntimeScalar> displaced = ownedElementReleaseSnapshot();
                RuntimeScalar.transitionContainerSlots(
                        displaced, staged.elements, PerlOwnerSlot.Kind.ARRAY_ELEMENT, this,
                        () -> {
                            this.elements.clear();
                            releaseReferenceListAliasCellOwners();
                            this.elements.addAll(staged.elements);
                            this.markPackageRootedValues(0);
                            staged.elements.clear();
                            this.elementsOwned = true;
                            this.elementsAliased = false;
                            this.ownedAliasElements = null;
                        },
                        MortalList::deferDestroyForContainerClear);

                // Create a new array with scalarContextSize set for assignment return value
                // This is needed for eval context where assignment should return element count
                RuntimeArray result = new RuntimeArray();
                result.addBorrowedListResultValues(this.elements);
                result.scalarContextSize = this.elements.size();
                // Flush refs removed from this container without draining mortals
                // owned by a caller frame.  A lexical array initialized inside a
                // nested constructor (Template::Context's @itemlut is a real-world
                // example) must not destroy sibling constructor results that the
                // caller has not yet stored in its aggregate.
                MortalList.flushAboveMark();
                yield result;
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(this);
                yield this.setFromList(list); // Recursive call after vivification
            }
            case TIED_ARRAY -> {
                // First, fully materialize the right-hand side list
                // This is important when the right-hand side contains tied variables
                // Use direct element addition (not push()) to avoid spurious refCount
                // increments on the temporary materialized list.
                RuntimeArray materializedList = new RuntimeArray();
                for (RuntimeScalar element : list) {
                    materializedList.elements.add(element instanceof RuntimeTiedArrayHole
                            ? null : new RuntimeScalar(element));
                }

                // Now clear and repopulate from the materialized list
                TieArray.tiedClear(this);
                // Perl calls EXTEND on the tied array before the STORE loop so
                // implementations can preallocate. Tie::File relies on this to
                // extend the backing file in autodefer mode.
                int extendTo = materializedList.elements.size();
                if (extendTo > 0) {
                    TieArray.tiedExtend(this, getScalarInt(extendTo));
                }
                for (int index = 0; index < materializedList.elements.size(); index++) {
                    RuntimeScalar element = materializedList.elements.get(index);
                    if (element == null) {
                        TieArray.tiedDelete(this, getScalarInt(index));
                    } else {
                        TieArray.tiedStore(this, getScalarInt(index), element);
                    }
                }
                // Return the materialized list instead of `this` to avoid calling
                // FETCHSIZE/FETCH on the tied array after assignment.
                // CLEAR may have replaced the glob (e.g., *a = []), making the
                // tied object invalid. The result should reflect the RHS values.
                yield materializedList;
            }
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    /**
     * Set this array's contents from a list without incrementing the
     * referents' refCounts — i.e., the stored elements are <em>aliases</em>,
     * not counted strong references. This matches Perl's semantics for
     * {@code @_} and {@code @DB::args}, whose entries are aliases to the
     * caller's args and do not affect the referent's refcount.
     * <p>
     * Part of Phase 2 of {@code dev/design/refcount_alignment_plan.md}.
     * Used by {@link RuntimeCode} when populating {@code @DB::args} from
     * {@code caller()} so that a user's {@code push @kept, @DB::args}
     * creates real counted refs in {@code @kept} while the alias slots
     * in {@code @DB::args} stay non-counting.
     * <p>
     * Behavior:
     * <ol>
     *   <li>Defer-decrement any existing counted elements (like normal {@code setFromList}).</li>
     *   <li>Store the source scalar cells directly, without creating new ref owners.</li>
     *   <li>Mark {@code elementsOwned=false} so {@link #shift(RuntimeArray)}
     *       and other removal paths don't defer a spurious decrement.</li>
     * </ol>
     */
    public RuntimeArray setFromListAliased(RuntimeList list) {
        if (type != PLAIN_ARRAY) {
            // Fallback to normal setFromList for non-plain arrays; the
            // refcount-inflation risk is lower there.
            return setFromList(list);
        }
        this.eachIteratorIndex = null;
        this.deferOwnedElementReleases();
        this.elements.clear();
        releaseReferenceListAliasCellOwners();
        // This array is a view of existing SV cells. Preserve their identity
        // so updates and source-cell cleanup are visible through the alias;
        // copying each scalar here creates an extra untracked reference owner
        // whose lifetime can outlast the source argument slot.
        this.elementsAliased = true;
        this.elementsOwned = false;
        this.ownedAliasElements = null;
        for (RuntimeBase value : list.elements) {
            if (value instanceof RuntimeScalar scalar) {
                this.elements.add(scalar);
            } else if (value != null) {
                value.addToArray(this);
            }
        }
        list.elements.clear();
        return this;
    }

    /** Replace this array's slots with the scalar referents supplied by a ref-alias list. */
    public RuntimeArray setFromReferenceList(RuntimeList list) {
        if (threadShared && sharedElementBacking != null && sharedElementBacking.owner != this) {
            sharedElementBacking.owner.setFromReferenceList(list);
            return this;
        }
        if (type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
            return setFromReferenceList(list);
        }
        if (type != PLAIN_ARRAY) {
            throw new PerlCompilerException("Assignment to unsupported ref aliasing target");
        }
        this.eachIteratorIndex = null;
        RuntimeArray references = new RuntimeArray();
        references.setFromList(list);
        ArrayList<RuntimeScalar> referents = new ArrayList<>(references.elements.size());
        for (RuntimeScalar reference : references.elements) {
            referents.add(reference.refAliasScalarReference());
        }
        referenceListAliasOwnerTracking = true;
        referenceListAliasOwnerMutationDepth++;
        try {
            // Acquire each scalar-cell owner before retiring the old array
            // contents. Refaliasing keeps the cell itself alive; it does not
            // create a second owner for the reference stored inside that cell.
            for (RuntimeScalar referent : referents) {
                retainReferenceListAliasCell(referent);
            }
            this.deferOwnedElementReleases();
            this.elements.clear();
            this.elementsAliased = true;
            this.elementsOwned = false;
            this.ownedAliasElements = null;
            for (RuntimeScalar referent : referents) {
                this.elements.add(referent);
                markPackageRootedValue(referent);
            }
        } finally {
            referenceListAliasOwnerMutationDepth--;
            reconcileReferenceListAliasCellOwners();
        }
        // The RHS reference wrappers were needed only to identify the cells.
        // Their counted edges transfer to the explicit array-to-cell slots.
        if (MortalList.isActive()) {
            MortalList.deferDestroyForContainerClear(references.elements);
        } else {
            for (RuntimeScalar reference : references.elements) {
                if (reference != null && reference.refCountOwned
                        && reference.value instanceof RuntimeBase referent
                        && referent.refCount > 0) {
                    MortalList.releaseCountedOwnerImmediately(
                            reference, "RuntimeArray.setArrayOfAlias reference wrapper");
                }
            }
        }
        references.elements.clear();
        return this;
    }

    /** Return the references from {@code start} onward for refalias list assignment. */
    public RuntimeList referenceListFrom(int start) {
        RuntimeList result = new RuntimeList();
        for (int i = Math.max(0, start); i < elements.size(); i++) {
            result.elements.add(elements.get(i));
        }
        return result;
    }

    /**
     * Creates a reference to the array.
     *
     * @return A scalar representing the array reference.
     */
    public RuntimeScalar createReference() {
        if (stagingCallFrame != null) {
            argumentFrameReferenceTaken = true;
            stagingCallFrame.protectTemporaryCells();
        }
        // Opt into refCount tracking when a reference to a named array is created.
        // Named arrays begin untracked. When \@array creates a reference, we
        // enter the tracked mode with zero counted external refs.
        // and set localBindingExists=true to indicate a JVM local variable slot
        // holds a strong reference not counted in refCount.
        // This allows setLargeRefCounted to properly count references, and
        // scopeExitCleanupArray to skip element cleanup when external refs exist.
        // Without this, scope exit of `my @array` would destroy elements even when
        // \@array is stored elsewhere.
        if (this.isRefCountUntracked()) {
            this.startRefCountTracking();
            this.localBindingExists = true;
        }
        RuntimeScalar result = new RuntimeScalar();
        result.type = RuntimeScalarType.ARRAYREFERENCE;
        result.value = this;
        return result;
    }

    /**
     * Creates a reference to a fresh anonymous array (no backing named variable).
     * Unlike {@link #createReference()}, this does NOT set localBindingExists=true,
     * so callDestroy will fire when refCount reaches 0.
     * <p>
     * Used by Storable::dclone, deserializers, and other places that produce a
     * brand-new anonymous array. See {@link RuntimeHash#createAnonymousReference()}
     * for details.
     *
     * @return A scalar representing the array reference.
     */
    public RuntimeScalar createAnonymousReference() {
        if (this.isRefCountUntracked()) {
            this.startRefCountTracking();
        }
        RuntimeScalar result = new RuntimeScalar();
        result.type = RuntimeScalarType.ARRAYREFERENCE;
        result.value = this;
        return result;
    }

    /**
     * Creates a reference to the array and tracks refCounts for all elements.
     * Use this for anonymous array construction ([...]) where elements are copies
     * that need refCount tracking to prevent premature destruction of referents.
     *
     * @return A scalar representing the array reference.
     */
    public RuntimeScalar createReferenceWithTrackedElements() {
        // Count reference elements because owner counts may be observed by
        // destructors and runtime-managed resources. Plain values need no
        // per-element owner refresh or anonymous-array tracking.
        boolean trackElements = false;
        for (RuntimeScalar elem : this.elements) {
            if (elem != null && RuntimeScalarType.isReference(elem)) {
                trackElements = true;
                break;
            }
        }
        if (trackElements && this.isRefCountUntracked()) {
            this.startRefCountTracking();
        }
        for (RuntimeScalar elem : trackElements ? this.elements : Collections.<RuntimeScalar>emptyList()) {
            if (elem == null || !RuntimeScalarType.isReference(elem)) continue;
            RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
            RuntimeScalar.incrementRefCountForContainerStore(
                    elem, PerlOwnerSlot.Kind.ARRAY_ELEMENT);
            if (elem != null) elem.associateCountedAggregateOwner(this);
        }
        // The literal owns the element copies above. Removal paths use this
        // aggregate flag in addition to each scalar's refCountOwned bit when
        // deciding whether shift/pop must mortalize the removed value.
        this.elementsOwned = true;
        this.elementsAliased = false;
        this.ownedAliasElements = null;
        RuntimeScalar result = new RuntimeScalar();
        result.type = RuntimeScalarType.ARRAYREFERENCE;
        result.value = this;
        return result;
    }

    private boolean hasDurableElementLifetime() {
        return isRefCountTracked() || (PerlRuntime.currentOrNull() != null
                && MyVarCleanupStack.isRegistered(this));
    }

    /**
     * Gets the size of the array.
     *
     * @return The size of the array.
     */
    public int size() {
        return elements.size();
    }

    /**
     * Evaluates the boolean representation of the array.
     *
     * @return True if the array is not empty.
     */
    public boolean getBoolean() {
        return !elements.isEmpty();
    }

    /**
     * Checks if the array is defined.
     *
     * @return Always true for arrays.
     */
    public boolean getDefinedBoolean() {
        return true;
    }

    /**
     * Gets the list value of the array.
     *
     * @return A RuntimeList representing the array.
     */
    public RuntimeList getList() {
        if (type == AUTOVIVIFY_ARRAY && strictAutovivify) {
            throw new PerlCompilerException("Can't use an undefined value as an ARRAY reference");
        }

        // If this array has scalarContextSize set (e.g., from keys()), don't copy elements
        // Just wrap the array itself so the scalar context behavior is preserved
        if (this.scalarContextSize != null) {
            return new RuntimeList(this);
        }

        // For tied arrays, iterate via size()/get() to dispatch through FETCHSIZE/FETCH
        // (ArrayList.iterator() bypasses TieArray's overridden methods)
        if (this.type == TIED_ARRAY) {
            RuntimeList result = new RuntimeList();
            int size = this.size();
            for (int i = 0; i < size; i++) {
                RuntimeScalar element = this.get(i);
                result.elements.add(new RuntimeScalar(element));
            }
            return result;
        }

        // Otherwise, copy all elements to ensure independence from the original array
        // This is important for returning local arrays from functions
        RuntimeList result = new RuntimeList();
        result.setReverseSourceArray(this);
        for (RuntimeScalar element : this.elements) {
            result.elements.add(element == null ? new RuntimeScalar() : new RuntimeScalar(element));
        }
        return result;
    }

    /** Returns the array's actual element cells for a list-lvalue consumer. */
    public RuntimeList getLvalueList() {
        RuntimeList result = new RuntimeList();
        // Preserve sparse slots as physical proxy entries.  List-lvalue
        // consumers such as map alias each member and may structurally mutate
        // the source array before writing through that alias.
        for (int i = 0; i < elements.size(); i++) {
            result.elements.add(get(i));
        }
        return result;
    }

    /**
     * Gets the scalar value of the array.
     *
     * @return A scalar representing the size of the array.
     */
    public RuntimeScalar scalar() {
        return switch (type) {
            case PLAIN_ARRAY -> {
                // If this array was created from hash assignment, use the original list size
                if (scalarContextSize != null) {
                    yield new RuntimeScalarTemporary(scalarContextSize);
                }
                yield new RuntimeScalarTemporary(elements.size());
            }
            case AUTOVIVIFY_ARRAY -> {
                if (this.strictAutovivify) {
                    throw new PerlCompilerException("Can't use an undefined value as an ARRAY reference");
                }
                yield new RuntimeScalarTemporary(0);
            }
            case TIED_ARRAY -> tiedLocalSizeOverride != null
                    ? new RuntimeScalarTemporary(tiedLocalSizeOverride)
                    : TieArray.tiedFetchSize(this);
            case READONLY_ARRAY -> {
                if (scalarContextSize != null) {
                    yield new RuntimeScalarTemporary(scalarContextSize);
                }
                yield new RuntimeScalarTemporary(elements.size());
            }
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    // implement `$#array`
    public int lastElementIndex() {
        return switch (type) {
            case PLAIN_ARRAY -> elements.size() - 1;
            case AUTOVIVIFY_ARRAY -> {
                if (this.strictAutovivify) {
                    throw new PerlCompilerException("Can't use an undefined value as an ARRAY reference");
                }
                yield -1;
            }
            case TIED_ARRAY -> (tiedLocalSizeOverride != null
                    ? tiedLocalSizeOverride : TieArray.tiedFetchSize(this).getInt()) - 1;
            case READONLY_ARRAY -> elements.size() - 1;
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    public void setLastElementIndex(RuntimeScalar value) {
        switch (type) {
            case PLAIN_ARRAY -> {
                int newSize = value.getInt();
                if (newSize < -1) newSize = -1;
                int currentSize = elements.size() - 1;

                // Update the parent with the new size
                if (newSize > currentSize) {
                    for (int i = currentSize; i < newSize; i++) {
                        elements.add(null); // Fill with undefined values if necessary
                    }
                } else {
                    while (newSize < currentSize) {
                        currentSize--;
                        RuntimeScalar removed = elements.removeLast();
                        if (removed != null) {
                            MortalList.deferDestroyForContainerClear(
                                    java.util.Collections.singletonList(removed));
                        }
                    }
                    MortalList.flush();
                }
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(this);
                setLastElementIndex(value);
            }
            case TIED_ARRAY -> TieArray.tiedStoreSize(this, new RuntimeScalar(value.getInt() + 1));
            case READONLY_ARRAY -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        }
    }

    /**
     * Slices the array using a list of indices.
     *
     * @param value The list of indices to slice.
     * @return A RuntimeList representing the sliced elements.
     */
    public RuntimeList getSlice(RuntimeList value) {

        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar runtimeScalar : value) {
            outElements.add(this.get(runtimeScalar));
        }
        return result;
    }

    /**
     * Gets a key-value slice of the array: %array[indices]
     *
     * @param value The list of indices to slice.
     * @return A RuntimeList containing alternating indices and values.
     */
    public RuntimeList getKeyValueSlice(RuntimeList value) {

        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        RuntimeList result = new RuntimeList();
        // A :lvalue sub returning an index/value slice exposes only its
        // writable values to foreach, never the index expressions.
        result.keyValueHashSlice = true;
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar indexScalar : value) {
            outElements.add(indexScalar);                    // Add the index
            outElements.add(this.get(indexScalar));          // Add the value
        }
        return result;
    }

    /**
     * Sets a slice of the array.
     *
     * @param indices A RuntimeList containing the indices to set.
     * @param values  A RuntimeList containing the values to set at those indices.
     */
    public void setSlice(RuntimeList indices, RuntimeList values) {
        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        // Iterate through indices and values in parallel
        Iterator<RuntimeBase> valueIter = values.elements.iterator();
        for (RuntimeScalar index : indices) {
            RuntimeBase value = valueIter.hasNext() ? valueIter.next() : new RuntimeScalar();
            // Get the element at index and set its value
            this.get(index).set((RuntimeScalar) value);
        }
    }

    /**
     * Gets the keys of the array.
     *
     * @return A RuntimeArray representing the keys.
     */
    public RuntimeArray keys() {
        // Reset the each iterator when keys() is called
        this.eachIteratorIndex = null;

        int count = this.countElements();
        if (count == 0) {
            RuntimeArray empty = new RuntimeArray();
            empty.scalarContextSize = 0;
            return empty;
        }
        RuntimeArray result = new PerlRange(getScalarInt(0), getScalarInt(count - 1)).getArrayOfAlias();
        // Set scalarContextSize so that keys() in scalar context returns the count
        result.scalarContextSize = count;
        return result;
    }

    /**
     * Gets the values of the array.
     *
     * @return This RuntimeArray.
     */
    public RuntimeArray values() {
        // Reset the each iterator when values() is called
        this.eachIteratorIndex = null;
        // Return a new RuntimeArray that aliases the elements but carries
        // scalarContextSize so values() in scalar context yields the count
        // (matching real Perl). We do not set scalarContextSize on `this`
        // because that would persist and corrupt later scalar(@arr) results.
        RuntimeArray result = new RuntimeArray();
        result.elements.addAll(this.elements);
        result.scalarContextSize = this.elements.size();
        return result;
    }

    /**
     * The each() operator for arrays.
     *
     * @return A RuntimeList containing the next index-value pair, or an empty list if the iterator is exhausted.
     */
    public RuntimeList each(int ctx) {
        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        // Initialize iterator if needed
        if (eachIteratorIndex == null) {
            eachIteratorIndex = 0;
        }

        // Check if we have more elements
        if (eachIteratorIndex < elements.size()) {
            int currentIndex = eachIteratorIndex;
            RuntimeScalar indexScalar = getScalarInt(currentIndex);

            // Move to next position
            eachIteratorIndex++;

            // In scalar context, return only the index
            if (ctx == RuntimeContextType.SCALAR) {
                return new RuntimeList(indexScalar);
            }

            // In list context, return index and value
            RuntimeScalar element = elements.get(currentIndex);
            RuntimeScalar value = (element == null)
                    ? new RuntimeArrayProxyEntry(this, currentIndex)
                    : element;

            return new RuntimeList(indexScalar, value);
        }

        // Reset iterator when exhausted
        eachIteratorIndex = null;
        return new RuntimeList();
    }

    /**
     * Sets array aliases into another array.
     *
     * @param arr The array to set aliases into.
     * @return The updated array with aliases.
     */
    public RuntimeArray setArrayOfAlias(RuntimeArray arr) {
        if (this.type == TIED_ARRAY) {
            // For tied arrays, we need to fetch each element through the tied interface
            int size = this.size();  // This will call FETCHSIZE
            for (int i = 0; i < size; i++) {
                RuntimeScalar element = this.get(i);  // This will call FETCH
                arr.elements.add(element);
            }
            arr.elementsAliased = true;
            return arr;
        }

        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        for (int i = 0; i < this.elements.size(); i++) {
            RuntimeScalar element = this.elements.get(i);
            if (element == null) {
                arr.elements.add(new RuntimeArrayProxyEntry(this, i));
            } else if (element instanceof RuntimeArrayReverseHoleProxy reverseHole
                    && reverseHole.isUnmaterializedSourceHole()) {
                // List-context reverse carries an explicit writable marker
                // for a sparse slot. Copy the slot absence, not the marker.
                arr.elements.add(null);
            } else {
                arr.elements.add(element);
                if (this.elementsAliased && !escapedArgumentStorage && this.ownsElement(element)) {
                    arr.markOwnedAliasElement(element);
                }
            }
        }
        arr.elementsAliased = true;
        arr.elementsOwned = arr.ownedAliasElements != null && !arr.ownedAliasElements.isEmpty();
        return arr;
    }

    @Override
    public RuntimeArray getArrayOfAlias() {
        RuntimeArray alias = new RuntimeArray();
        setArrayOfAlias(alias);
        alias.elementsAliased = true;
        alias.elementsOwned = alias.ownedAliasElements != null
                && !alias.ownedAliasElements.isEmpty();
        if (referenceListAliasOwnerTracking) {
            alias.referenceListAliasOwnerTracking = true;
            for (RuntimeScalar cell : elements) {
                if (referenceListAliasCellOwners != null
                        && referenceListAliasCellOwners.containsKey(cell)) {
                    alias.retainReferenceListAliasCell(cell);
                }
            }
        }
        return alias;
    }

    /** Marks a direct source array whose cells are aliased into a callee's @_. */
    public void markDirectCallArgument() {
        elementSlotsAliasedIntoCallFrame = true;
    }

    @Override
    public RuntimeArray getTailCallArrayOfAlias() {
        RuntimeArray arr = getArrayOfAlias();
        if (!this.elementsOwned) return arr;

        if (this.elementsAliased) {
            if (this.ownedAliasElements != null) {
                for (RuntimeScalar element : this.ownedAliasElements.toArray(new RuntimeScalar[0])) {
                    arr.markOwnedAliasElement(element);
                }
                this.ownedAliasElements = null;
            }
        } else {
            for (RuntimeScalar element : this.elements) {
                if (element != null) {
                    arr.markOwnedAliasElement(element);
                }
            }
        }
        this.elementsOwned = false;
        return arr;
    }

    /**
     * Transfers only this array's tail-call cleanup ownership to a separate
     * carrier, retaining this exact array as the callee's {@code @_}.
     */
    public RuntimeArray takeTailCallOwnership() {
        RuntimeArray carrier = new RuntimeArray();
        if (!this.elementsOwned) return carrier;

        if (this.elementsAliased && this.ownedAliasElements != null) {
            for (RuntimeScalar element : this.ownedAliasElements.toArray(new RuntimeScalar[0])) {
                carrier.elements.add(element);
                carrier.markOwnedAliasElement(element);
            }
            this.ownedAliasElements = null;
        } else {
            for (RuntimeScalar element : this.elements) {
                if (element != null) {
                    carrier.elements.add(element);
                    carrier.markOwnedAliasElement(element);
                }
            }
        }
        if (referenceListAliasOwnerTracking) {
            carrier.referenceListAliasOwnerTracking = true;
            for (RuntimeScalar element : carrier.elements) {
                if (referenceListAliasCellOwners != null
                        && referenceListAliasCellOwners.containsKey(element)) {
                    carrier.retainReferenceListAliasCell(element);
                }
            }
        }
        this.elementsOwned = false;
        carrier.elementsAliased = true;
        carrier.elementsOwned = carrier.ownedAliasElements != null && !carrier.ownedAliasElements.isEmpty();
        return carrier;
    }

    /**
     * Returns an iterator for the array.
     *
     * @return An iterator over the elements of the array.
     */
    public Iterator<RuntimeScalar> iterator() {

        if (this.type == AUTOVIVIFY_ARRAY) {
            AutovivificationArray.vivify(this);
        }

        return new RuntimeArrayIterator();
    }

    @Override
    public Iterator<RuntimeScalar> foreachAliasIterator() {
        // Plain Perl arrays are live during foreach: structural changes alter
        // the remaining membership. Tied arrays retain FETCH-based snapshot
        // behavior because their backing TieArray is not directly iterable.
        return type == TIED_ARRAY ? getArrayOfAlias().iterator() : iterator();
    }

    /**
     * Returns a string representation of the array reference.
     *
     * @return A string representing the array reference.
     */
    public String toStringRef() {
        registerReferenceAddress();
        String ref = "ARRAY(0x" + referenceAddressHex() + ")";
        return (blessId == 0
                ? ref
                : NameNormalizer.getBlessDisplayStr(blessId) + "=" + ref);
    }

    /**
     * Returns the integer representation of the array reference.
     *
     * @return The hash code of the array.
     */
    public int getIntRef() {
        return this.hashCode();
    }

    /**
     * Returns the double representation of the array reference.
     *
     * @return The hash code of the array.
     */
    public double getDoubleRef() {
        return this.hashCode();
    }

    /**
     * Evaluates the boolean representation of the array reference.
     *
     * @return Always true for array references.
     */
    public boolean getBooleanRef() {
        return true;
    }

    /**
     * Undefines the array by clearing all elements.
     *
     * @return The updated RuntimeArray after undefining.
     */
    public RuntimeArray undefine() {
        if (this.type == TIED_ARRAY) {
            TieArray.tiedClear(this);
            return this;
        }
        markScalarLocalContainerCleared();
        this.deferOwnedElementReleases();
        for (RuntimeScalar element : this.elements) {
            if (element == null
                    || (element.type & RuntimeScalarType.REFERENCE_BIT) != 0) {
                continue;
            }
            if (element.type == RuntimeScalarType.GLOB
                    || elementSlotsAliasedIntoCallFrame
                    || element.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS) != 0) {
                // Undefining the AV clears any non-reference scalar cells
                // borrowed by active @_ aliases before the array drops them.
                // Their old values are released while the argument still sees
                // the old cell, matching Perl's GV/component destruction order.
                element.clearForArraySlotRemoval();
            }
        }
        this.elements.clear();
        releaseReferenceListAliasCellOwners();
        MortalList.flush();
        return this;
    }

    /** Clears argument aliases whose source array slot was removed meanwhile. */
    public void clearStaleLocalArrayAliases() {
        for (RuntimeScalar element : elements) {
            // The synthetic @_ scalar passed to DESTROY is the canonical
            // original invocation argument used by caller() and @DB::args.
            // DESTROY commonly shifts it into a lexical, but that must not
            // erase the pristine argument snapshot while a warning handler is
            // inspecting the stack (DBIx::Class's reinvoked-DESTROY guard).
            if (element == null || element.destroySelfArgument
                    || element.localArrayOwner == null) continue;
            RuntimeArray owner = element.localArrayOwner;
            int index = element.localArrayIndex;
            if (index < 0 || index >= owner.elements.size()
                    || owner.elements.get(index) != element) {
                element.clearForArraySlotRemoval();
            }
        }
    }

    /**
     * Removes the last character from each element in the list.
     *
     * @return A scalar representing the result of the chop operation.
     */
    public RuntimeScalar chop() {
        RuntimeScalar result = new RuntimeScalar("");
        Iterator<RuntimeScalar> iterator = this.iterator();
        while (iterator.hasNext()) {
            result = iterator.next().chop();
        }
        return result;
    }

    /**
     * Removes the trailing newline from each element in the list.
     *
     * @return A scalar representing the result of the chomp operation.
     */
    public RuntimeScalar chomp() {
        RuntimeScalar result = new RuntimeScalar("");
        Iterator<RuntimeScalar> iterator = this.iterator();
        while (iterator.hasNext()) {
            result = iterator.next().chomp();
        }
        return result;
    }

    /**
     * Converts the array to a string, concatenating all elements without separators.
     *
     * @return A string representation of the array.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        if (this.type == TIED_ARRAY) {
            int size = this.size();
            for (int i = 0; i < size; i++) {
                sb.append(this.get(i));
            }
        } else {
            for (RuntimeBase element : elements) {
                if (element != null) {
                    sb.append(element);
                }
            }
        }
        return sb.toString();
    }

    /**
     * Saves the current state of the RuntimeArray instance.
     *
     * <p>This method creates a snapshot of the current elements and blessId of the array,
     * and pushes it onto a static stack for later restoration. After saving, it clears
     * the current elements and resets the blessId.
     */
    @Override
    public void dynamicSaveState() {
        if (localArraySizeLvalueGenerations == null) {
            localArraySizeLvalueGenerations = new Stack<>();
        }
        localArraySizeLvalueGenerations.push(arraySizeLvalueGeneration);
        // The localized state gets its own generation on first proxy request.
        arraySizeLvalueGeneration = null;
        // Create a new RuntimeArray to save the current state
        RuntimeArray currentState = new RuntimeArray();
        // Copy the current elements to the new state
        // For tied arrays, preserve the TieArray object
        if (this.type == TIED_ARRAY) {
            currentState.elements = this.elements; // Keep the TieArray reference
            currentState.type = TIED_ARRAY;
        } else {
            currentState.elements = currentState.newElementList(this.elements);
        }
        // Copy the current blessId to the new state
        currentState.blessId = this.blessId;
        // Push the current state onto the stack
        dynamicStateStack().push(currentState);
        // Clear the array elements (for tied arrays, this calls CLEAR)
        if (this.type == TIED_ARRAY) {
            TieArray.tiedClear(this);
        } else {
            this.elements.clear();
        }
        // Reset the blessId
        this.blessId = 0;
    }

    @Override
    public RuntimeBase suspendedOwnerValue() {
        return this;
    }

    /**
     * Restores the most recently saved state of the RuntimeArray instance.
     *
     * <p>This method pops the most recent state from the static stack and restores
     * the elements and blessId to the current array. If no state is saved, it does nothing.
     */
    @Override
    public void dynamicRestoreState() {
        restoreDynamicState(false);
    }

    private void restoreDynamicState(boolean preserveSuspendedValues) {
        Stack<RuntimeArray> dynamicStateStack = dynamicStateStack();
        if (!dynamicStateStack.isEmpty()) {
            // Pop the most recent saved state from the stack
            RuntimeArray previousState = dynamicStateStack.pop();
            // $# proxies made while a local array state was active refer to
            // that temporary AV and become orphaned at restoration.  Keep
            // proxies that predate the local scope attached to the restored
            // outer array.
            if (!preserveSuspendedValues) restoreLocalArraySizeLvalueGeneration();
            // Before discarding the current (local scope's) elements, defer
            // refCount decrements for any tracked blessed references they own.
            // Without this, `local @_ = ($obj)` where $obj is tracked would
            // leak refCounts because the local elements are replaced without
            // ever going through scopeExitCleanup.
            if (!preserveSuspendedValues) this.deferOwnedElementReleases();
            // Real Perl semantics: `local @arr` creates a fresh temporary AV
            // for the scope; `bless \@arr, 'X'` blesses that temporary; at
            // local-restore, the temporary is freed and DESTROY fires for
            // class X. PerlOnJava reuses the same AV across local/restore,
            // so we need to fire DESTROY explicitly when the current state
            // was blessed but the previous state was not (or vice-versa
            // changed bless class). Test: postfixderef.t #38 "no stooges
            // outlast their scope".
            if (!preserveSuspendedValues
                    && this.blessId != 0 && this.blessId != previousState.blessId) {
                int savedBlessId = this.blessId;
                int savedRefCount = this.refCount;
                RefCountTrackingState savedRefCountTrackingState =
                        this.refCountTrackingState();
                int savedType = this.type;
                boolean savedDestroyFired = this.destroyFired;
                RuntimeBase.PerlLifecycleState savedLifecycleState = this.perlLifecycleState();
                DestroyDispatch.callDestroy(this);
                // Restore for safe state replacement below. Reset
                // destroyFired so subsequent local/restore cycles can
                // also fire DESTROY.
                this.destroyFired = savedDestroyFired;
                this.restoreRefCountState(savedRefCount, savedRefCountTrackingState);
                this.type = savedType;
                this.blessId = savedBlessId;
                this.restorePerlLifecycleState(savedLifecycleState);
            }
            // Restore the elements from the saved state
            if (previousState.type == TIED_ARRAY) {
                this.elements = previousState.elements;
            } else {
                this.elements = newElementList(previousState.elements);
                refreshUntrackedElementOwners();
                previousState.elements.clear();
            }
            if (aliasStorageIndex != null) {
                if (previousState.type == PLAIN_ARRAY) {
                    indexAliasStorage();
                    reconcileReferenceListAliasCellOwners();
                } else {
                    clearAliasStorageCounts();
                }
            }
            markPackageRootedValues(0);
            // Restore the type from the saved state (important for tied arrays)
            this.type = previousState.type;
            // Restore the blessId from the saved state
            this.blessId = previousState.blessId;
        }
    }

    @Override
    public Object dynamicSuspendState() {
        RuntimeArray activeState = new RuntimeArray();
        activeState.type = this.type;
        activeState.blessId = this.blessId;
        activeState.scalarContextSize = this.scalarContextSize;
        activeState.elements.addAll(this.elements);
        restoreDynamicState(true);
        return activeState;
    }

    @Override
    public void dynamicResumeState(Object token) {
        dynamicSaveState();
        if (token instanceof RuntimeArray activeState) {
            this.type = activeState.type;
            this.blessId = activeState.blessId;
            this.scalarContextSize = activeState.scalarContextSize;
            this.elements.addAll(activeState.elements);
            activeState.elements.clear();
        }
    }

    /**
     * Inner class implementing the Iterator interface for RuntimeArray.
     */
    private class RuntimeArrayIterator implements Iterator<RuntimeScalar> {
        private int currentIndex = 0;

        @Override
        public boolean hasNext() {
            // Perl permits the iterated array to be structurally mutated.  Its
            // foreach cursor follows the current array length instead of an
            // original-size snapshot (which could otherwise index past the end).
            return currentIndex < elements.size();
        }

        @Override
        public RuntimeScalar next() {
            if (!hasNext()) {
                throw new IllegalStateException("No such element in iterator.next()");
            }
            RuntimeScalar element = elements.get(currentIndex);
            currentIndex++;

            // Keep a sparse-slot proxy in the parent array so an lvalue alias
            // obtained by map/foreach follows this physical slot if the array
            // is structurally modified before the alias is assigned.
            if (element == null) {
                RuntimeArrayProxyEntry proxy = new RuntimeArrayProxyEntry(
                        RuntimeArray.this, currentIndex - 1);
                elements.set(currentIndex - 1, proxy);
                return proxy;
            }

            return element;
        }

        @Override
        public void remove() {
            if (currentIndex <= 0) {
                throw new IllegalStateException("next() has not been called yet");
            }
            elements.remove(--currentIndex);
        }
    }
}
