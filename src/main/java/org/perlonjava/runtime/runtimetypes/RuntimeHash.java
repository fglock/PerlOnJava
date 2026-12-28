package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.bytecode.FutureAsyncAwaitRuntime;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Autovivification;

import java.util.*;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

/**
 * The RuntimeHash class simulates Perl hashes.
 *
 * <p>In Perl, a hash is an associative array, meaning it is a collection of key-value pairs. This
 * class tries to mimic this behavior using a map of string keys to RuntimeScalar objects, which can hold
 * any type of Perl scalar value.
 */
public class RuntimeHash extends RuntimeBase implements RuntimeScalarReference, DynamicState, Iterable<RuntimeScalar> {
    /** Compatibility exception for the special global hash `%:`. */
    public boolean suppressOddAssignmentWarning;
    /** Return an empty lexical cell when control flow skipped its declaration. */
    public static RuntimeHash materializeLexicalCell(RuntimeHash hash) {
        return hash != null ? hash : new RuntimeHash();
    }

    public static final int PLAIN_HASH = 0;
    public static final int AUTOVIVIFY_HASH = 1;
    public static final int TIED_HASH = 2;
    public static final int READONLY_HASH = 3;
    // Static stack to store saved "local" states of RuntimeHash instances
    private static Stack<RuntimeHash> dynamicStateStack() {
        return PerlRuntime.current().executionState().hashDynamicStates;
    }
    private static final RuntimeArray EMPTY_KEYS = new RuntimeArray();

    static {
        EMPTY_KEYS.scalarContextSize = 0;
    }

    // Internal type of hash - PLAIN_HASH, AUTOVIVIFY_HASH, TIED_HASH, or READONLY_HASH
    public int type;
    // Map to store the elements of the hash
    public Map<String, RuntimeScalar> elements;
    /** Null when ordinary hashes accept arbitrary keys; otherwise legal key set. */
    public Set<String> legalHashKeys;
    /** True when {@code Internals::SvREADONLY} created {@link #legalHashKeys}. */
    public boolean svReadonlyKeyRestriction;
    /** Values individually locked by Hash::Util. */
    public Set<String> lockedHashValues;
    /** Hash::Util lock_hash locks every current value as well as the key set. */
    public boolean allHashValuesLocked;
    /** True only for Perl's compile-time %^H hash. */
    public boolean isHintHash;
    /** True for Perl's runtime %{^HOOK} hash. */
    public boolean isRequireHookHash;
    private boolean suppressHintHashLifecycleCleanup;
    // Set when this hash is installed as %ENV through a typeglob alias.
    // Perl rejects process execution before inspecting PATH in that case.
    public String taintEnvironmentAliasDescription;
    // Iterator for traversing the hash elements
    Iterator<RuntimeScalar> hashIterator;
    private boolean hashIteratorInsertionWarningIssued;
    // Track which keys were stored with BYTE_STRING type (vs STRING/UTF-8).
    // In Perl, hash keys preserve their byte/UTF-8 flag, which affects regex matching semantics.
    // Lazily initialized to avoid overhead when key type tracking is not needed.
    Set<String> byteKeys;

    /**
     * D-W6.18: marks this hash as a package-global hash (registered in
     * GlobalVariable.globalHashes). When a value is stored in this hash,
     * the value's referent is marked as {@code storedInPackageGlobal} —
     * which lets final-release cleanup recognize module-global metadata
     * across transient selective-refCount zeros.
     * <p>
     * Set by {@code GlobalVariable.markAsGlobalPackageHash} when the hash
     * is registered into globalHashes.
     */
    public boolean isGlobalPackageHash = false;

    /** Values stored in Perl's magical %ENV are byte-oriented strings. */
    public boolean isEnvironmentHash = false;
    /** True when this hash stores fields for an object allocated by `class`. */
    public boolean classInstance = false;

    /**
     * Constructor for RuntimeHash.
     * Initializes an empty hash map to store elements.
     */
    public RuntimeHash() {
        type = PLAIN_HASH;
        elements = newElementMap();
    }

    /**
     * Clears %^H while an enclosing compilation context still owns its
     * values. Nested require/eval uses this to start from empty hints without
     * releasing the caller's lexical hint guards.
     */
    public void clearForHintHashContextTransfer() {
        suppressHintHashLifecycleCleanup = true;
        try {
            elements.clear();
        } finally {
            suppressHintHashLifecycleCleanup = false;
        }
    }

    private RuntimeHashElementMap newElementMap() {
        return new RuntimeHashElementMap(this);
    }

    void replaceWithEmptySharedStorage() {
        type = PLAIN_HASH;
        elements = Collections.synchronizedMap(newElementMap());
        resetIterator();
    }

    private RuntimeHashElementMap newElementMap(Map<String, RuntimeScalar> values) {
        RuntimeHashElementMap map = new RuntimeHashElementMap(this);
        map.putAll(values);
        return map;
    }

    private RuntimeHashElementMap newElementMap(Map<String, RuntimeScalar> values,
                                               Map<String, RuntimeScalar> aliasCells) {
        RuntimeHashElementMap map = new RuntimeHashElementMap(this);
        for (Map.Entry<String, RuntimeScalar> entry : values.entrySet()) {
            RuntimeScalar aliasCell = aliasCells.get(entry.getKey());
            if (aliasCell == entry.getValue()) {
                map.putAliasedCell(entry.getKey(), entry.getValue());
            } else {
                map.put(entry.getKey(), entry.getValue());
            }
        }
        return map;
    }

    private record HashAliasCellOwner(RuntimeScalar cell, PerlOwnerSlot owner) {}

    boolean ownsHashAliasCell(String key, RuntimeScalar cell) {
        return elements instanceof RuntimeHashElementMap map
                && map.ownsHashAliasCell(key, cell);
    }

    boolean ownsHashAliasCellOwner(PerlOwnerSlot owner, RuntimeScalar cell) {
        return elements instanceof RuntimeHashElementMap map
                && map.ownsHashAliasCellOwner(owner, cell);
    }

    boolean containsElementCellIdentity(RuntimeScalar cell) {
        if (cell == null || elements == null) return false;
        if (elements instanceof RuntimeHashElementMap map) {
            return map.containsValueIdentity(cell);
        }
        for (RuntimeScalar value : elements.values()) {
            if (value == cell) return true;
        }
        return false;
    }

    private boolean hasHashAliasCellOwner(RuntimeScalar cell) {
        return cell != null
                && cell.ownerSlotCount(PerlOwnerSlot.Kind.HASH_ALIAS_CELL) != 0;
    }

    private PerlOwnerSlot newHashAliasCellOwner(RuntimeScalar cell) {
        PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.HASH_ALIAS_CELL);
        owner.acquireHashAliasCellIdentity(cell, this);
        return owner;
    }

    /**
     * Install a Perl scalar-cell alias in one hash slot. The new cell identity
     * is acquired before map publication, then the displaced identity is
     * released after the slot exposes its replacement.
     */
    RuntimeScalar aliasScalarCell(String key, RuntimeScalar cell) {
        validateRequireHookAssignment(key, cell);
        RuntimeScalar previous = elements.get(key);
        boolean previousWasAlias = ownsHashAliasCell(key, previous);
        if (!(elements instanceof RuntimeHashElementMap)) {
            elements = newElementMap(elements);
        }
        RuntimeHashElementMap map = (RuntimeHashElementMap) elements;
        RuntimeScalar displaced = map.putAliasedCell(key, cell);
        markPackageRootedValue(cell);
        if (displaced != null && displaced != cell && !previousWasAlias) {
            if (!isHintHash || suppressHintHashLifecycleCleanup) {
                MortalList.deferDestroyForContainerClear(
                        Collections.singletonList(displaced));
            }
            MortalList.flush();
        }
        return displaced;
    }

    /** Revision for stable-method cell caching, or -1 after an untracked map view is exposed. */
    long stableMethodFieldCacheRevision() {
        return elements instanceof RuntimeHashElementMap map
                ? map.stableMethodFieldCacheRevision() : -1;
    }

    /** Enforce Hash::Util restricted-key access at every Perl hash operation. */
    public void validateHashKey(String key, String operation) {
        if (legalHashKeys != null && !legalHashKeys.contains(key)) {
            String message = switch (operation) {
                case "delete" -> "Attempt to delete disallowed key '" + key + "' from a restricted hash";
                default -> "Attempt to access disallowed key '" + key + "' in a restricted hash";
            };
            throw new PerlCompilerException(message);
        }
    }

    private void traceDestroyedCursorMutation(String key, RuntimeScalar value) {
        if (!RuntimeBase.refCountTraceEnabled() || !"cursor".equals(key)
                || perlLifecycleState() != RuntimeBase.PerlLifecycleState.DESTROYED) {
            return;
        }
        RuntimeBase referent = value != null && value.value instanceof RuntimeBase base
                ? base : null;
        System.err.println("[DESTROYED-HASH-CURSOR-WRITE] hash="
                + System.identityHashCode(this) + " generation="
                + RuntimeBase.traceReferentGeneration(this) + " blessId=" + blessId
                + " class=" + NameNormalizer.getBlessStr(blessId) + " refCount=" + refCount
                + " aliasOwners="
                + ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS)
                + " scalar=" + (value == null ? 0 : System.identityHashCode(value))
                + " owns=" + (value != null && value.refCountOwned)
                + " referent=" + (referent == null ? 0 : System.identityHashCode(referent))
                + " referentGeneration=" + (referent == null ? 0
                        : RuntimeBase.traceReferentGeneration(referent)));
        new Throwable().printStackTrace(System.err);
    }

    public boolean isHashRestricted() {
        return legalHashKeys != null;
    }

    public boolean isHashReadOnly() {
        return type == READONLY_HASH || isHashRestricted();
    }

    private void validateHashDelete(String key) {
        validateHashKey(key, "delete");
        if (allHashValuesLocked || (lockedHashValues != null && lockedHashValues.contains(key))) {
            throw new PerlCompilerException("Attempt to delete readonly key '" + key + "' from a restricted hash");
        }
        RuntimeScalar value = elements.get(key);
        if (svReadonlyKeyRestriction && value != null
                && (value instanceof RuntimeScalarReadOnly
                        || value.type == RuntimeScalarType.READONLY_SCALAR)) {
            throw new PerlCompilerException("Attempt to delete readonly key '" + key
                    + "' from a restricted hash");
        }
    }

    void resetElementMapAfterAutovivification() {
        Map<String, RuntimeScalar> previous = elements;
        elements = newElementMap();
        if (previous instanceof RuntimeHashElementMap map) {
            map.releaseAllHashAliasCellOwners();
        }
    }

    Object snapshotRegexMutationState() {
        if (threadShared || type == TIED_HASH || type == READONLY_HASH) return null;
        Map<String, RuntimeScalar> savedElements = new LinkedHashMap<>(elements);
        Map<String, RuntimeScalar> aliasCells = elements instanceof RuntimeHashElementMap map
                ? map.aliasedCellsSnapshot() : Map.of();
        List<PerlOwnerSlot> aliasSnapshotOwners = new ArrayList<>(aliasCells.size());
        for (RuntimeScalar cell : aliasCells.values()) {
            aliasSnapshotOwners.add(newHashAliasCellOwner(cell));
        }
        return new RegexMutationState(savedElements, aliasCells, aliasSnapshotOwners,
                byteKeys == null ? null : new HashSet<>(byteKeys), type, blessId,
                taintEnvironmentAliasDescription);
    }

    void restoreRegexMutationState(Object token) {
        if (!(token instanceof RegexMutationState state)) return;
        try {
            deferValuesAddedSince(state.elements.values());
            Map<String, RuntimeScalar> replacedMap = elements;
            List<RuntimeScalar> replaced = new ArrayList<>(elements.values());
            elements = newElementMap(state.elements, state.aliasCells);
            if (replacedMap instanceof RuntimeHashElementMap map) {
                map.releaseAllHashAliasCellOwners();
            }
            for (RuntimeScalar value : replaced) {
                if (value != null) value.reconcileContainerOwnerAfterMutation(this);
            }
            refreshUntrackedElementOwners();
            byteKeys = state.byteKeys == null ? null : new HashSet<>(state.byteKeys);
            type = state.type;
            blessId = state.blessId;
            taintEnvironmentAliasDescription = state.taintEnvironmentAliasDescription;
            if (isPackageRootedHash()) {
                for (RuntimeScalar value : elements.values()) {
                    markPackageRootedValue(value);
                    value.markPrepopulatedPackageAggregateOwner(this);
                    value.refreshUntrackedReferenceOwner();
                }
            }
        } finally {
            state.releaseAliasSnapshotOwners();
        }
    }

    void discardRegexMutationState(Object token) {
        if (token instanceof RegexMutationState state) {
            state.releaseAliasSnapshotOwners();
        }
    }

    private void deferValuesAddedSince(Collection<RuntimeScalar> saved) {
        IdentityHashMap<RuntimeScalar, Integer> retained = new IdentityHashMap<>();
        for (RuntimeScalar scalar : saved) {
            if (scalar != null) retained.merge(scalar, 1, Integer::sum);
        }
        List<RuntimeScalar> added = new ArrayList<>();
        for (RuntimeScalar scalar : elements.values()) {
            if (scalar == null) continue;
            Integer count = retained.get(scalar);
            if (count == null || count == 0) added.add(scalar);
            else if (count == 1) retained.remove(scalar);
            else retained.put(scalar, count - 1);
        }
        MortalList.deferDestroyForContainerClear(added);
    }

    void refreshUntrackedElementOwners() {
        refreshUntrackedElementOwners(false);
    }

    void refreshUntrackedElementOwnersAfterTransfer() {
        refreshUntrackedElementOwners(true);
    }

    private void refreshUntrackedElementOwners(boolean afterTransfer) {
        if (elements == null) return;
        for (RuntimeScalar value : new ArrayList<>(elements.values())) {
            if (value == null) continue;
            if (afterTransfer) value.reconcileContainerOwnerAfterAggregateTransfer(this);
            else value.reconcileContainerOwnerAfterMutation(this);
        }
    }

    private record RegexMutationState(Map<String, RuntimeScalar> elements,
                                      Map<String, RuntimeScalar> aliasCells,
                                      List<PerlOwnerSlot> aliasSnapshotOwners,
                                      Set<String> byteKeys, int type, int blessId,
                                      String taintEnvironmentAliasDescription) {
        synchronized void releaseAliasSnapshotOwners() {
            for (PerlOwnerSlot owner : aliasSnapshotOwners) owner.release();
            aliasSnapshotOwners.clear();
        }
    }

    private static final class RuntimeHashElementMap extends StableHashMap<String, RuntimeScalar> {
        private final RuntimeHash owner;
        private Map<String, HashAliasCellOwner> hashAliasCellOwners;
        private IdentityHashMap<PerlOwnerSlot, String> hashAliasCellOwnerKeys;
        private final IdentityTokenMap<RuntimeScalar, Integer> valueIdentityCounts =
                new IdentityTokenMap<>();
        private Set<RuntimeScalar> destroyableValueCells;
        private long stableMethodFieldCacheRevision;
        private boolean stableMethodFieldCacheable = true;
        private Set<Map.Entry<String, RuntimeScalar>> entrySetView;
        private Set<String> keySetView;
        private Collection<RuntimeScalar> valuesView;

        private RuntimeHashElementMap(RuntimeHash owner) {
            this.owner = owner;
        }

        private boolean containsValueIdentity(RuntimeScalar value) {
            return valueIdentityCounts.containsKey(value);
        }

        private void addValueIdentity(RuntimeScalar value) {
            if (value != null) {
                valueIdentityCounts.merge(value, 1, Integer::sum);
                refreshDestroyableValueIdentity(value);
            }
        }

        private void removeValueIdentity(RuntimeScalar value) {
            if (value == null) return;
            Integer count = valueIdentityCounts.get(value);
            if (count == null || count <= 1) valueIdentityCounts.remove(value);
            else valueIdentityCounts.put(value, count - 1);
            refreshDestroyableValueIdentity(value);
        }

        private void refreshDestroyableValueIdentity(RuntimeScalar value) {
            if (valueIdentityCounts.containsKey(value)
                    && RuntimeHash.isDestroyableValue(value)) {
                if (destroyableValueCells == null) {
                    destroyableValueCells = IdentityTokenMap.newSet();
                }
                destroyableValueCells.add(value);
            } else if (destroyableValueCells != null) {
                destroyableValueCells.remove(value);
            }
        }

        private boolean hasDestroyableValues() {
            return destroyableValueCells != null && !destroyableValueCells.isEmpty();
        }

        private boolean hasAliasedCells() {
            return hashAliasCellOwners != null && !hashAliasCellOwners.isEmpty();
        }

        private boolean ownsHashAliasCell(String key, RuntimeScalar cell) {
            HashAliasCellOwner aliasOwner = hashAliasCellOwners == null
                    ? null : hashAliasCellOwners.get(key);
            return aliasOwner != null && aliasOwner.cell == cell;
        }

        private boolean ownsHashAliasCellOwner(PerlOwnerSlot owner, RuntimeScalar cell) {
            if (hashAliasCellOwnerKeys == null || !hashAliasCellOwnerKeys.containsKey(owner)) return false;
            String key = hashAliasCellOwnerKeys.get(owner);
            HashAliasCellOwner aliasOwner = hashAliasCellOwners.get(key);
            return aliasOwner != null && aliasOwner.owner == owner
                    && aliasOwner.cell == cell && super.get(key) == cell;
        }

        private Map<String, RuntimeScalar> aliasedCellsSnapshot() {
            Map<String, RuntimeScalar> snapshot = new HashMap<>();
            if (hashAliasCellOwners == null) return snapshot;
            for (Map.Entry<String, HashAliasCellOwner> entry : hashAliasCellOwners.entrySet()) {
                if (super.get(entry.getKey()) == entry.getValue().cell) {
                    snapshot.put(entry.getKey(), entry.getValue().cell);
                }
            }
            return snapshot;
        }

        private void installHashAliasCellOwner(String key, RuntimeScalar cell,
                                               PerlOwnerSlot nextOwner) {
            if (hashAliasCellOwners == null) {
                hashAliasCellOwners = new HashMap<>();
                hashAliasCellOwnerKeys = new IdentityHashMap<>(2);
            }
            HashAliasCellOwner previous = hashAliasCellOwners.put(
                    key, new HashAliasCellOwner(cell, nextOwner));
            if (previous != null && previous.owner != nextOwner) {
                hashAliasCellOwnerKeys.remove(previous.owner);
                previous.owner.release();
            }
            hashAliasCellOwnerKeys.put(nextOwner, key);
        }

        private void reconcileHashAliasCellOwner(String key, RuntimeScalar current) {
            if (hashAliasCellOwners == null) return;
            HashAliasCellOwner aliasOwner = hashAliasCellOwners.get(key);
            if (aliasOwner != null && aliasOwner.cell != current) {
                hashAliasCellOwners.remove(key);
                hashAliasCellOwnerKeys.remove(aliasOwner.owner);
                aliasOwner.owner.release();
            }
        }

        private void releaseHashAliasCellOwner(String key) {
            if (hashAliasCellOwners == null) return;
            HashAliasCellOwner aliasOwner = hashAliasCellOwners.remove(key);
            if (aliasOwner != null) {
                hashAliasCellOwnerKeys.remove(aliasOwner.owner);
                aliasOwner.owner.release();
            }
        }

        private void releaseAllHashAliasCellOwners() {
            if (hashAliasCellOwners == null || hashAliasCellOwners.isEmpty()) return;
            List<PerlOwnerSlot> owners = new ArrayList<>(hashAliasCellOwners.size());
            for (HashAliasCellOwner aliasOwner : hashAliasCellOwners.values()) {
                owners.add(aliasOwner.owner);
            }
            hashAliasCellOwners.clear();
            hashAliasCellOwnerKeys.clear();
            for (PerlOwnerSlot aliasOwner : owners) aliasOwner.release();
        }

        @Override
        public RuntimeScalar put(String key, RuntimeScalar value) {
            return putInternal(key, value, false);
        }

        private RuntimeScalar putAliasedCell(String key, RuntimeScalar value) {
            if (ownsHashAliasCell(key, value)) {
                return putInternal(key, value, true);
            }
            PerlOwnerSlot nextOwner = owner.newHashAliasCellOwner(value);
            try {
                RuntimeScalar previous = putInternal(key, value, true);
                installHashAliasCellOwner(key, value, nextOwner);
                return previous;
            } catch (RuntimeException | Error failure) {
                if (super.get(key) == value) {
                    installHashAliasCellOwner(key, value, nextOwner);
                } else {
                    nextOwner.release();
                }
                throw failure;
            }
        }

        private RuntimeScalar putInternal(String key, RuntimeScalar value,
                                          boolean aliasCellMutation) {
            if (owner.threadShared) {
                SharedPerlStorage.validateStoredValue(value);
                SharedPerlStorage.publishBlessing(value);
            }
            if (!aliasCellMutation && owner.isEnvironmentHash
                    && value != null
                    && !(value instanceof RuntimeEnvironmentScalar)) {
                value = new RuntimeEnvironmentScalar(value);
            }
            RuntimeScalar previous = super.get(key);
            boolean previousWasAlias = ownsHashAliasCell(key, previous);
            boolean newValueIsAlias = aliasCellMutation
                    || (previousWasAlias && previous == value);
            if (owner.isHintHash && !owner.suppressHintHashLifecycleCleanup
                    && previous != null && previous != value && !previousWasAlias) {
                MortalList.deferDestroyForContainerClear(java.util.Collections.singletonList(previous));
            }
            if (value != null && !newValueIsAlias) {
                if (owner.hasDurableElementLifetime()) {
                    RuntimeScalar.retainUnstashedIoForDurableSlot(value);
                }
            }
            RuntimeScalar result = super.put(key, value);
            owner.traceDestroyedCursorMutation(key, value);
            if (previous != value) {
                removeValueIdentity(previous);
                addValueIdentity(value);
            }
            stableMethodFieldCacheRevision++;
            if (value != null) value.markContainerOwner(owner);
            owner.markPackageRootedValue(value);
            refreshStoredUntrackedOwner(value);
            if (previous != null && previous != value) {
                previous.reconcileContainerOwnerAfterMutation(owner);
            }
            updateReferentHashSlotOwnership(previous, value);
            if (!aliasCellMutation) reconcileHashAliasCellOwner(key, value);
            return result;
        }

        @Override
        public RuntimeScalar putIfAbsent(String key, RuntimeScalar value) {
            disableStableMethodFieldCaching();
            RuntimeScalar current = get(key);
            return current == null ? put(key, value) : current;
        }

        @Override
        public boolean remove(Object key, Object value) {
            disableStableMethodFieldCaching();
            if (!containsKey(key) || !Objects.equals(get(key), value)) return false;
            remove(key);
            return true;
        }

        @Override
        public boolean replace(String key, RuntimeScalar oldValue, RuntimeScalar newValue) {
            disableStableMethodFieldCaching();
            if (!containsKey(key) || !Objects.equals(get(key), oldValue)) return false;
            put(key, newValue);
            return true;
        }

        @Override
        public RuntimeScalar replace(String key, RuntimeScalar value) {
            disableStableMethodFieldCaching();
            if (!containsKey(key)) return null;
            return put(key, value);
        }

        @Override
        public void replaceAll(java.util.function.BiFunction<? super String,
                ? super RuntimeScalar, ? extends RuntimeScalar> function) {
            disableStableMethodFieldCaching();
            Objects.requireNonNull(function);
            for (String key : new ArrayList<>(super.keySet())) {
                put(key, function.apply(key, get(key)));
            }
        }

        @Override
        public RuntimeScalar computeIfAbsent(String key,
                java.util.function.Function<? super String, ? extends RuntimeScalar> function) {
            disableStableMethodFieldCaching();
            Objects.requireNonNull(function);
            RuntimeScalar current = get(key);
            if (current != null) return current;
            RuntimeScalar computed = function.apply(key);
            if (computed != null) put(key, computed);
            return computed;
        }

        @Override
        public RuntimeScalar computeIfPresent(String key,
                java.util.function.BiFunction<? super String, ? super RuntimeScalar,
                        ? extends RuntimeScalar> function) {
            disableStableMethodFieldCaching();
            Objects.requireNonNull(function);
            RuntimeScalar current = get(key);
            if (current == null) return null;
            RuntimeScalar computed = function.apply(key, current);
            if (computed == null) remove(key);
            else put(key, computed);
            return computed;
        }

        @Override
        public RuntimeScalar compute(String key,
                java.util.function.BiFunction<? super String, ? super RuntimeScalar,
                        ? extends RuntimeScalar> function) {
            disableStableMethodFieldCaching();
            Objects.requireNonNull(function);
            RuntimeScalar current = get(key);
            boolean present = current != null || containsKey(key);
            RuntimeScalar computed = function.apply(key, current);
            if (computed == null) {
                if (present) remove(key);
            } else {
                put(key, computed);
            }
            return computed;
        }

        @Override
        public RuntimeScalar merge(String key, RuntimeScalar value,
                java.util.function.BiFunction<? super RuntimeScalar, ? super RuntimeScalar,
                        ? extends RuntimeScalar> function) {
            disableStableMethodFieldCaching();
            Objects.requireNonNull(value);
            Objects.requireNonNull(function);
            RuntimeScalar current = get(key);
            RuntimeScalar merged = current == null ? value : function.apply(current, value);
            if (merged == null) remove(key);
            else put(key, merged);
            return merged;
        }

        @Override
        public Set<Map.Entry<String, RuntimeScalar>> entrySet() {
            disableStableMethodFieldCaching();
            if (entrySetView == null) {
                entrySetView = new AbstractSet<>() {
                    @Override
                    public int size() {
                        return RuntimeHashElementMap.this.size();
                    }

                    @Override
                    public void clear() {
                        RuntimeHashElementMap.this.clear();
                    }

                    @Override
                    public boolean contains(Object candidate) {
                        if (!(candidate instanceof Map.Entry<?, ?> entry)) return false;
                        Object key = entry.getKey();
                        return RuntimeHashElementMap.this.containsKey(key)
                                && Objects.equals(RuntimeHashElementMap.this.get(key), entry.getValue());
                    }

                    @Override
                    public boolean remove(Object candidate) {
                        return candidate instanceof Map.Entry<?, ?> entry
                                && RuntimeHashElementMap.this.remove(entry.getKey(), entry.getValue());
                    }

                    @Override
                    public Iterator<Map.Entry<String, RuntimeScalar>> iterator() {
                        return ownerAwareEntryIterator();
                    }
                };
            }
            return entrySetView;
        }

        @Override
        public Set<String> keySet() {
            disableStableMethodFieldCaching();
            if (keySetView == null) {
                keySetView = new AbstractSet<>() {
                    @Override
                    public int size() {
                        return RuntimeHashElementMap.this.size();
                    }

                    @Override
                    public boolean contains(Object key) {
                        return RuntimeHashElementMap.this.containsKey(key);
                    }

                    @Override
                    public boolean remove(Object key) {
                        if (!RuntimeHashElementMap.this.containsKey(key)) return false;
                        RuntimeHashElementMap.this.remove(key);
                        return true;
                    }

                    @Override
                    public void clear() {
                        RuntimeHashElementMap.this.clear();
                    }

                    @Override
                    public Iterator<String> iterator() {
                        Iterator<Map.Entry<String, RuntimeScalar>> delegate =
                                RuntimeHashElementMap.super.entrySet().iterator();
                        return new Iterator<>() {
                            private Map.Entry<String, RuntimeScalar> currentEntry;
                            private boolean canRemove;

                            @Override
                            public boolean hasNext() {
                                return delegate.hasNext();
                            }

                            @Override
                            public String next() {
                                currentEntry = delegate.next();
                                canRemove = true;
                                return currentEntry.getKey();
                            }

                            @Override
                            public void remove() {
                                if (!canRemove) throw new IllegalStateException();
                                String removedKey = currentEntry.getKey();
                                RuntimeScalar removedValue = currentEntry.getValue();
                                delegate.remove();
                                removeValueIdentity(removedValue);
                                retireRemovedValue(removedKey, removedValue);
                                currentEntry = null;
                                canRemove = false;
                            }
                        };
                    }
                };
            }
            return keySetView;
        }

        @Override
        public Collection<RuntimeScalar> values() {
            if (valuesView == null) {
                valuesView = new AbstractCollection<>() {
                    @Override
                    public int size() {
                        return RuntimeHashElementMap.this.size();
                    }

                    @Override
                    public void clear() {
                        RuntimeHashElementMap.this.clear();
                    }

                    @Override
                    public Iterator<RuntimeScalar> iterator() {
                        Iterator<Map.Entry<String, RuntimeScalar>> delegate =
                                RuntimeHashElementMap.super.entrySet().iterator();
                        return new Iterator<>() {
                            private Map.Entry<String, RuntimeScalar> currentEntry;
                            private RuntimeScalar currentValue;
                            private boolean canRemove;

                            @Override
                            public boolean hasNext() {
                                return delegate.hasNext();
                            }

                            @Override
                            public RuntimeScalar next() {
                                currentEntry = delegate.next();
                                currentValue = currentEntry.getValue();
                                canRemove = true;
                                return currentValue;
                            }

                            @Override
                            public void remove() {
                                if (!canRemove) throw new IllegalStateException();
                                String removedKey = currentEntry.getKey();
                                RuntimeScalar removedValue = currentEntry.getValue();
                                delegate.remove();
                                removeValueIdentity(removedValue);
                                retireRemovedValue(removedKey, removedValue);
                                currentEntry = null;
                                currentValue = null;
                                canRemove = false;
                            }
                        };
                    }
                };
            }
            return valuesView;
        }

        private Iterator<Map.Entry<String, RuntimeScalar>> ownerAwareEntryIterator() {
            Iterator<Map.Entry<String, RuntimeScalar>> delegate =
                    RuntimeHashElementMap.super.entrySet().iterator();
            return new Iterator<>() {
                private Map.Entry<String, RuntimeScalar> currentEntry;
                private String currentKey;
                private boolean canRemove;

                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public Map.Entry<String, RuntimeScalar> next() {
                    Map.Entry<String, RuntimeScalar> entry = delegate.next();
                    currentEntry = entry;
                    currentKey = entry.getKey();
                    canRemove = true;
                    String key = currentKey;
                    return new Map.Entry<>() {
                        @Override
                        public String getKey() {
                            return key;
                        }

                        @Override
                        public RuntimeScalar getValue() {
                            return RuntimeHashElementMap.this.get(key);
                        }

                        @Override
                        public RuntimeScalar setValue(RuntimeScalar value) {
                            return RuntimeHashElementMap.this.put(key, value);
                        }

                        @Override
                        public boolean equals(Object other) {
                            if (!(other instanceof Map.Entry<?, ?> entry)) return false;
                            return Objects.equals(key, entry.getKey())
                                    && Objects.equals(getValue(), entry.getValue());
                        }

                        @Override
                        public int hashCode() {
                            return Objects.hashCode(key) ^ Objects.hashCode(getValue());
                        }
                    };
                }

                @Override
                public void remove() {
                    if (!canRemove) throw new IllegalStateException();
                    RuntimeScalar removedValue = currentEntry.getValue();
                    delegate.remove();
                    removeValueIdentity(removedValue);
                    retireRemovedValue(currentKey, removedValue);
                    currentEntry = null;
                    currentKey = null;
                    canRemove = false;
                }
            };
        }

        private void retireRemovedValue(String key, RuntimeScalar previous) {
            if (previous == null) return;
            stableMethodFieldCacheRevision++;
            boolean aliasCell = ownsHashAliasCell(key, previous);
            if (owner.isHintHash && !owner.suppressHintHashLifecycleCleanup && !aliasCell) {
                MortalList.deferDestroyForContainerClear(java.util.Collections.singletonList(previous));
            }
            previous.reconcileContainerOwnerAfterMutation(owner);
            updateReferentHashSlotOwnership(previous, null);
            releaseHashAliasCellOwner(key);
        }

        @Override
        public void putAll(Map<? extends String, ? extends RuntimeScalar> m) {
            if (m == this) return;
            if (m instanceof RuntimeHashElementMap source) {
                List<Map.Entry<? extends String, ? extends RuntimeScalar>> entries =
                        new ArrayList<>(m.entrySet());
                boolean hasAliases = false;
                for (Map.Entry<? extends String, ? extends RuntimeScalar> entry : entries) {
                    if (source.ownsHashAliasCell(entry.getKey(), entry.getValue())) {
                        hasAliases = true;
                        break;
                    }
                }
                if (hasAliases) {
                    for (Map.Entry<? extends String, ? extends RuntimeScalar> entry : entries) {
                        String key = entry.getKey();
                        RuntimeScalar value = entry.getValue();
                        if (source.ownsHashAliasCell(key, value)) {
                            putAliasedCell(key, value);
                        } else {
                            put(key, value);
                        }
                    }
                    return;
                }
            }
            if (owner.threadShared) {
                for (Map.Entry<? extends String, ? extends RuntimeScalar> entry
                        : new StableHashMap<>(m).entrySet()) {
                    put(entry.getKey(), entry.getValue());
                }
                return;
            }
            Set<RuntimeScalar> replacedValues = Collections.newSetFromMap(
                    new IdentityHashMap<>());
            for (Map.Entry<? extends String, ? extends RuntimeScalar> e : m.entrySet()) {
                RuntimeScalar previous = super.get(e.getKey());
                if (previous != null && previous != e.getValue()) replacedValues.add(previous);
            }
            for (RuntimeScalar value : m.values()) {
                if (owner.threadShared) SharedPerlStorage.publishBlessing(value);
                if (value != null) {
                    if (owner.hasDurableElementLifetime()) {
                        RuntimeScalar.retainUnstashedIoForDurableSlot(value);
                    }
                }
            }
            for (Map.Entry<? extends String, ? extends RuntimeScalar> entry : m.entrySet()) {
                RuntimeScalar previous = super.get(entry.getKey());
                RuntimeScalar replacement = entry.getValue();
                if (previous != replacement) {
                    removeValueIdentity(previous);
                    addValueIdentity(replacement);
                }
                super.put(entry.getKey(), replacement);
                owner.traceDestroyedCursorMutation(entry.getKey(), replacement);
            }
            if (!m.isEmpty()) stableMethodFieldCacheRevision++;
            for (RuntimeScalar value : m.values()) {
                if (value != null) value.markContainerOwner(owner);
                owner.markPackageRootedValue(value);
                refreshStoredUntrackedOwner(value);
            }
            for (RuntimeScalar value : replacedValues) {
                value.reconcileContainerOwnerAfterMutation(owner);
            }
            for (Map.Entry<? extends String, ? extends RuntimeScalar> entry : m.entrySet()) {
                reconcileHashAliasCellOwner(entry.getKey(), super.get(entry.getKey()));
            }
        }

        private void refreshStoredUntrackedOwner(RuntimeScalar value) {
            // Bulk copy reconstructs a replacement map before assigning it to
            // owner.elements. Refresh only once this map is installed.
            if (value != null && owner.elements == this) {
                if (owner.isPackageRootedHash()) {
                    value.markPrepopulatedPackageAggregateOwner(owner);
                }
                value.reconcileContainerOwnerAfterMutation(owner);
            }
        }

        @Override
        public RuntimeScalar remove(Object key) {
            RuntimeScalar previous = super.remove(key);
            removeValueIdentity(previous);
            retireRemovedValue((String) key, previous);
            return previous;
        }

        @Override
        public void clear() {
            if (!isEmpty()) {
                stableMethodFieldCacheRevision++;
                List<Map.Entry<String, RuntimeScalar>> removedEntries =
                        new ArrayList<>(RuntimeHashElementMap.super.entrySet());
                List<RuntimeScalar> removed = new ArrayList<>(values());
                if (owner.isHintHash && !owner.suppressHintHashLifecycleCleanup) {
                    MortalList.deferDestroyForContainerClear(removed);
                }
                super.clear();
                valueIdentityCounts.clear();
                if (destroyableValueCells != null) destroyableValueCells.clear();
                releaseAllHashAliasCellOwners();
                for (Map.Entry<String, RuntimeScalar> entry : removedEntries) {
                    RuntimeScalar scalar = entry.getValue();
                    if (scalar != null) scalar.reconcileContainerOwnerAfterMutation(owner);
                    updateReferentHashSlotOwnership(scalar, null);
                }
                return;
            }
            super.clear();
            valueIdentityCounts.clear();
            if (destroyableValueCells != null) destroyableValueCells.clear();
            releaseAllHashAliasCellOwners();
        }

        private long stableMethodFieldCacheRevision() {
            return stableMethodFieldCacheable ? stableMethodFieldCacheRevision : -1;
        }

        private void disableStableMethodFieldCaching() {
            stableMethodFieldCacheable = false;
        }

    }

    private boolean hasDurableElementLifetime() {
        return isRefCountTracked() || (PerlRuntime.currentOrNull() != null
                && MyVarCleanupStack.isRegistered(this));
    }

    boolean isPackageRootedHash() {
        return isPackageGlobalRoot || isGlobalPackageHash;
    }

    void markPackageRootedValue(RuntimeScalar value) {
        if (!isPackageRootedHash() || value == null) return;
        value.isPackageGlobalRoot = true;
        value.markContainerOwner(this);
        if (value.value instanceof RuntimeBase rb) {
            rb.storedInPackageGlobal = true;
        }
    }

    /**
     * Creates a hash with the elements of a list.
     *
     * @param value The RuntimeBase containing the elements to populate the hash.
     * @return A new RuntimeHash populated with the elements from the list.
     */
    public static RuntimeHash createHash(RuntimeBase value) {
        return createHashInternal(value, "Odd number of elements in anonymous hash");
    }

    /**
     * Creates a hash with the elements of a list for hash assignment.
     *
     * @param value The RuntimeBase containing the elements to populate the hash.
     * @return A new RuntimeHash populated with the elements from the list.
     */
    public static RuntimeHash createHashForAssignment(RuntimeBase value) {
        // Count elements and check the first element's type
        int elementCount = 0;
        int firstType = 0;
        Iterator<RuntimeScalar> checkIterator = value.iterator();
        while (checkIterator.hasNext()) {
            RuntimeScalar elem = checkIterator.next();
            if (elementCount == 0) {
                firstType = elem.type;
            }
            elementCount++;
        }

        if (elementCount % 2 != 0) {
            // Single hash/array reference: "Reference found where even-sized list expected"
            // Other odd cases: "Odd number of elements in hash assignment"
            String warning = (elementCount == 1
                    && (firstType == RuntimeScalarType.HASHREFERENCE || firstType == RuntimeScalarType.ARRAYREFERENCE))
                    ? "Reference found where even-sized list expected"
                    : "Odd number of elements in hash assignment";
            return createHashInternal(value, warning, true);
        } else {
            return createHashNoWarn(value, true);
        }
    }

    /**
     * Internal method to create a hash with the elements of a list.
     *
     * @param value             The RuntimeBase containing the elements to populate the hash.
     * @param oddWarningMessage The warning message to emit if there's an odd number of elements.
     * @return A new RuntimeHash populated with the elements from the list.
     */
    private static RuntimeHash createHashInternal(RuntimeBase value, String oddWarningMessage) {
        return createHashInternal(value, oddWarningMessage, false);
    }

    private static RuntimeHash createHashInternal(RuntimeBase value, String oddWarningMessage,
                                                  boolean trackValues) {
        RuntimeHash result = new RuntimeHash();
        Map<String, RuntimeScalar> resultHash = result.elements;

        // Count elements to check for odd number
        int elementCount = 0;
        Iterator<RuntimeScalar> countIterator = value.iterator();
        while (countIterator.hasNext()) {
            countIterator.next();
            elementCount++;
        }

        // Warn if odd number of elements
        if (elementCount % 2 != 0) {
            WarnDie.warnWithCategory(
                    new RuntimeScalar(oddWarningMessage),
                    RuntimeScalarCache.scalarEmptyString, "misc");
        }

        Iterator<RuntimeScalar> iterator = value.iterator();
        while (iterator.hasNext()) {
            RuntimeScalar keyScalar = iterator.next();
            String key = keyScalar.toString();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            resultHash.put(key, val);
            result.markKeyByte(key, keyScalar.type == RuntimeScalarType.BYTE_STRING);
            if (trackValues && RuntimeScalarType.isReference(val)) {
                RuntimeScalar.incrementRefCountForContainerStore(
                        val, PerlOwnerSlot.Kind.HASH_ELEMENT);
                val.associateCountedAggregateOwner(result);
            }
        }
        return result;
    }

    /**
     * Creates a hash with the elements of a list without warnings (internal use).
     *
     * @param value The RuntimeBase containing the elements to populate the hash.
     * @return A new RuntimeHash populated with the elements from the list.
     */
    private static RuntimeHash createHashNoWarn(RuntimeBase value) {
        return createHashNoWarn(value, false);
    }

    private static RuntimeHash createHashNoWarn(RuntimeBase value, boolean trackValues) {
        RuntimeHash result = new RuntimeHash();
        Map<String, RuntimeScalar> resultHash = result.elements;
        Iterator<RuntimeScalar> iterator = value.iterator();
        while (iterator.hasNext()) {
            RuntimeScalar keyScalar = iterator.next();
            String key = keyScalar.toString();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            resultHash.put(key, val);
            result.markKeyByte(key, keyScalar.type == RuntimeScalarType.BYTE_STRING);
            if (trackValues && RuntimeScalarType.isReference(val)) {
                RuntimeScalar.incrementRefCountForContainerStore(
                        val, PerlOwnerSlot.Kind.HASH_ELEMENT);
                val.associateCountedAggregateOwner(result);
            }
        }
        return result;
    }

    /**
     * Creates a hash reference with the elements of a list.
     *
     * @param value The RuntimeBase containing the elements to populate the hash.
     * @return A RuntimeScalar representing the hash reference.
     */
    public static RuntimeScalar createHashRef(RuntimeBase value) {
        return createHash(value).createReferenceWithTrackedElements();
    }

    /**
     * Counts the number of elements the hash contributes when flattened in list context.
     * Each key-value pair contributes 2 elements.
     *
     * @return The number of elements (2 * number of keys).
     */
    public int countElements() {
        return size() * 2;
    }

    /**
     * Adds itself to a RuntimeArray.
     *
     * @param array The RuntimeArray to which this hash will be added.
     */
    public void addToArray(RuntimeArray array) {

        if (this.type == AUTOVIVIFY_HASH) {
            throw new PerlCompilerException("Can't use an undefined value as a HASH reference");
        }

        List<RuntimeScalar> elements = array.elements;
        Iterator<RuntimeScalar> iterator = iterator();
        while (iterator.hasNext()) {
            RuntimeScalar key = iterator.next();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            elements.add(key);
            elements.add(val);
        }
    }

    /**
     * Adds itself to a RuntimeScalar.
     *
     * @param scalar The RuntimeScalar to which this hash will be added.
     * @return The updated RuntimeScalar.
     */
    public RuntimeScalar addToScalar(RuntimeScalar scalar) {
        return scalar.set(this.scalar());
    }

    /**
     * Replaces the entire hash contents with key-value pairs from a list.
     * This method implements Perl's list assignment to a hash: %hash = (key1, val1, key2, val2, ...)
     *
     * @param value The RuntimeList containing alternating keys and values to populate the hash.
     * @return A RuntimeArray containing this hash (for method chaining or further operations).
     */
    public RuntimeArray setFromList(RuntimeList value) {
        return assignFromList(value, true);
    }

    /**
     * Assigns a list to this hash. When {@code wantResult} is false and the
     * hash is a plain hash, the assigned key/value list is not built and the
     * result is {@code null}: a void-context assignment never reads it.
     * Subclasses customize {@link #setFromList(RuntimeList)}, so they always
     * take that form.
     */
    final RuntimeArray setFromList(RuntimeList value, boolean wantResult) {
        if (getClass() != RuntimeHash.class) return setFromList(value);
        return assignFromList(value, wantResult);
    }

    private RuntimeArray assignFromList(RuntimeList value, boolean wantResult) {
        if (allHashValuesLocked || type == READONLY_HASH) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        if (legalHashKeys != null) {
            Set<String> assignedKeys = new HashSet<>();
            Iterator<RuntimeScalar> keys = value.iterator();
            while (keys.hasNext()) {
                String key = keys.next().toString();
                validateHashKey(key, "write");
                assignedKeys.add(key);
                if (keys.hasNext()) keys.next();
            }
            if (lockedHashValues != null) {
                for (String lockedKey : lockedHashValues) {
                    if (elements.containsKey(lockedKey) && !assignedKeys.contains(lockedKey)) {
                        throw new PerlCompilerException("Attempt to delete readonly key '" + lockedKey
                                + "' from a restricted hash");
                    }
                }
            }
        }
        return switch (type) {
            case PLAIN_HASH -> {
                // First, fully materialize the right-hand side list BEFORE clearing
                // This is critical for self-referential assignments like: %h = (new_stuff, %h)
                // We must capture the current hash contents before clearing.
                // Use direct element addition (not push()) to avoid spurious refCount
                // increments on the temporary materialized list — push() calls
                // incrementRefCountForContainerStore, which would create unmatched
                // refCounts that prevent DESTROY from firing.
                RuntimeArray materializedList = new RuntimeArray();
                try {
                    Iterator<RuntimeScalar> iterator = value.iterator();
                    while (iterator.hasNext()) {
                        RuntimeScalar item = iterator.next();
                        if ((materializedList.elements.size() & 1) == 0
                                && item.type == RuntimeScalarType.UNDEF) {
                            String lexicalName = RuntimeCode.findActiveLexicalName(item);
                            if (lexicalName == null) {
                                lexicalName = GlobalVariable.findGlobalScalarName(item);
                            }
                            WarnDie.warnWithCategory(
                                    new RuntimeScalar("Use of uninitialized value"
                                            + (lexicalName == null ? "" : " " + lexicalName)
                                            + " in list assignment"),
                                    RuntimeScalarCache.scalarEmptyString,
                                    "uninitialized");
                        }
                        materializedList.elements.add(new RuntimeScalar(item));
                    }

                    validateRequireHookAssignments(materializedList);

                    // Store the original list size for scalar context
                    int originalSize = materializedList.elements.size();

                    // Warn about odd elements
                    if (originalSize % 2 != 0 && !suppressOddAssignmentWarning) {
                        // Single hash/array reference: "Reference found where even-sized list expected"
                        // Other odd cases: "Odd number of elements in hash assignment"
                        String warning;
                        if (originalSize == 1) {
                            RuntimeScalar first = materializedList.elements.get(0);
                            if (first.type == RuntimeScalarType.HASHREFERENCE || first.type == RuntimeScalarType.ARRAYREFERENCE) {
                                warning = "Reference found where even-sized list expected";
                            } else {
                                warning = "Odd number of elements in hash assignment";
                            }
                        } else {
                            warning = "Odd number of elements in hash assignment";
                        }
                        WarnDie.warnWithCategory(
                                new RuntimeScalar(warning),
                                RuntimeScalarCache.scalarEmptyString, "misc");
                    }

                    // Clear existing elements but keep the same Map instance to preserve capacity
                    MortalList.deferDestroyForContainerClear(this.elements.values());
                    this.elements.clear();
                    if (this.byteKeys != null) this.byteKeys.clear();
                    // Reset each() iterator so it doesn't throw ConcurrentModificationException
                    // on the next each() call after this hash is re-populated.
                    resetIterator();

                    // Populate the hash from the materialized list
                    iterator = materializedList.iterator();
                    while (iterator.hasNext()) {
                        RuntimeScalar keyScalar = iterator.next();
                        String key = keyScalar.toString();
                        // Track the key's byte/UTF-8 type for correct semantics in keys()
                        markKeyByte(key, keyScalar.type == BYTE_STRING);
                        // Create a new RuntimeScalar to properly handle aliasing and avoid read-only issues
                        RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
                        if (val.type <= RuntimeScalarType.BOOLEAN
                                && !elements.containsKey(key)
                                && (blessId == 0 || !isRefCountUntracked())) {
                            // A freshly copied primitive has no referent edge
                            // to acquire and no displaced value to retire.
                            // The element map still records the containing
                            // slot for a later assignment through an alias.
                            elements.put(key, val);
                        } else {
                            storeOwnedElement(key, null, val);
                        }
                    }

                    // Create a RuntimeArray that wraps this hash
                    // In list context: returns the deduplicated key-value pairs
                    // In scalar context: should return the original list size
                    RuntimeArray result = null;
                    if (wantResult) {
                        result = new RuntimeArray(this);
                        // Store the original size as an annotation for scalar context
                        result.scalarContextSize = originalSize;
                    }
                    // Release displaced values created by this assignment, but
                    // preserve pending returns owned by the surrounding expression.
                    MortalList.flushAboveMark();
                    yield result;
                } finally {
                    // These scalar copies only stage the RHS while the hash is
                    // replaced. Keeping them in this unowned Java-side array
                    // would leave untracked-reference owner slots active after
                    // the destination has acquired its own value cells.
                    materializedList.elements.clear();
                }
            }
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                yield this.assignFromList(value, wantResult);
            }
            case TIED_HASH -> {
                // First, fully materialize the right-hand side list
                // This is important for cases like %t1 = (@t2{'a','b'})
                // where @t2 is also tied and we need to fetch values before clearing
                // Use direct element addition (not push()) — see PLAIN_HASH comment.
                RuntimeArray materializedList = new RuntimeArray();
                try {
                    Iterator<RuntimeScalar> iterator = value.iterator();
                    while (iterator.hasNext()) {
                        materializedList.elements.add(new RuntimeScalar(iterator.next()));
                    }

                    // %^H is lexically cloned by perl.  Assigning an empty list
                    // in an inner hint scope therefore detaches that clone from a
                    // tied outer hint hash; it must not dispatch CLEAR on the
                    // outer tie object (which may deliberately omit CLEAR).
                    if (isHintHash && materializedList.elements.isEmpty()) {
                        elements = newElementMap();
                        type = PLAIN_HASH;
                        yield new RuntimeArray();
                    }

                    // Now clear and repopulate from the materialized list
                    TieHash.tiedClear(this);
                    RuntimeArray result = new RuntimeArray();
                    iterator = materializedList.iterator();
                    while (iterator.hasNext()) {
                        RuntimeScalar key = iterator.next();
                        RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
                        TieHash.tiedStore(this, key, val);
                        RuntimeArray.push(result, key);
                        RuntimeArray.push(result, val);
                    }
                    yield result;
                } finally {
                    materializedList.elements.clear();
                }
            }
            case READONLY_HASH -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    /** Store B's raw SV pointer view without adding a Perl owner edge. */
    public void putBObjectReference(String key, RuntimeScalar source) {
        RuntimeScalar view = new RuntimeScalar(source);
        view.nonOwningBObjectReference = true;
        put(key, view);
    }

    /**
     * Adds a key-value pair to the hash.
     *
     * @param key   The key for the hash entry.
     * @param value The value for the hash entry.
     */
    public void put(String key, RuntimeScalar value) {
        validateHashKey(key, "write");
        if (allHashValuesLocked || (lockedHashValues != null && lockedHashValues.contains(key))) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        validateRequireHookAssignment(key, value);
        switch (type) {
            case PLAIN_HASH -> {
                // Each hash key owns an independent scalar slot. The referent
                // may be shared (e.g. two references to the same scalar), but
                // assigning one hash entry must not overwrite another entry's
                // slot container. This matters for pure-Perl deep-cloners
                // which preserve referent identity while populating hashes.
                RuntimeScalar existing = elements.get(key);
                warnHashIteratorInsertion(existing);
                if (isDestroyRescueAssignment(existing, value)) {
                    value.addToScalar(existing);
                } else if (existing != null
                        && existing.type != READONLY_SCALAR
                        && !(existing instanceof RuntimeScalarReadOnly)
                        && isAggregateClearAssignment(existing, value)) {
                    if (value == null) existing.undefine();
                    else value.addToScalar(existing);
                } else {
                    storeOwnedElement(key, existing, value);
                }
            }
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                RuntimeScalar existing = elements.get(key);
                warnHashIteratorInsertion(existing);
                if (isDestroyRescueAssignment(existing, value)) {
                    value.addToScalar(existing);
                } else if (existing != null
                        && existing.type != READONLY_SCALAR
                        && !(existing instanceof RuntimeScalarReadOnly)
                        && isAggregateClearAssignment(existing, value)) {
                    if (value == null) existing.undefine();
                    else value.addToScalar(existing);
                } else {
                    storeOwnedElement(key, existing, value);
                }
            }
            case TIED_HASH -> {
                markPackageRootedValue(value);
                TieHash.tiedStore(this, new RuntimeScalar(key), value);
            }
            case READONLY_HASH -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        }
    }

    private void storeOwnedElement(String key, RuntimeScalar previous, RuntimeScalar value) {
        RuntimeScalar stored = independentSlot(key, value);
        if (threadShared) {
            SharedPerlStorage.validateStoredValue(stored);
            SharedPerlStorage.publishBlessing(stored);
        }
        RuntimeScalar.transitionContainerSlots(
                previous == null ? Collections.emptyList() : Collections.singletonList(previous),
                Collections.singletonList(stored),
                PerlOwnerSlot.Kind.HASH_ELEMENT,
                this,
                () -> elements.put(key, stored),
                displaced -> {
                    if (PerlRuntime.currentOrNull() != null) {
                        MortalList.deferDestroyForContainerClear(displaced);
                    } else {
                        for (RuntimeScalar old : displaced) {
                            if (old.refCountOwned
                                    && old.value instanceof RuntimeBase referent) {
                                // Host-side graph construction has no Perl callbacks or
                                // mortal queue, but replacing a field still retires its
                                // counted edge.
                                RuntimeScalar.releaseCountedOwnerWithoutPerlRuntime(
                                        old, referent, "RuntimeHash.storeOwnedElement");
                            }
                        }
                    }
                });
    }

    private void warnHashIteratorInsertion(RuntimeScalar existing) {
        if (existing != null || hashIterator == null || hashIteratorInsertionWarningIssued) {
            return;
        }
        hashIteratorInsertionWarningIssued = true;
        WarnDie.warnWithCategoryByDefault(
                new RuntimeScalar("Use of each() on hash after insertion without resetting hash iterator results in undefined behavior"),
                new RuntimeScalar(""),
                "internal");
    }

    private static RuntimeBase directReferent(RuntimeScalar scalar) {
        return scalar != null && scalar.value instanceof RuntimeBase base ? base : null;
    }

    private static void updateReferentHashSlotOwnership(
            RuntimeScalar oldValue, RuntimeScalar newValue) {
        RuntimeBase oldReferent = directReferent(oldValue);
        RuntimeBase newReferent = directReferent(newValue);
        if (oldReferent == newReferent) return;
        if (oldReferent != null && oldReferent.hashSlotOwnerCount > 0) {
            oldReferent.hashSlotOwnerCount--;
        }
        if (newReferent != null) {
            newReferent.hashSlotOwnerCount++;
        }
    }

    /**
     * Perl reserves the two require hook slots for callbacks.  Validate at
     * assignment time so invalid values fail where Perl reports them, rather
     * than being silently ignored when a later require happens.
     */
    void validateRequireHookAssignment(String key, RuntimeScalar value) {
        if (!isRequireHookHash
                || !("require__before".equals(key) || "require__after".equals(key))
                || value == null || !value.defined().getBoolean()
                || value.type == RuntimeScalarType.CODE) {
            return;
        }
        throw new PerlCompilerException("${^HOOK}{" + key
                + "} may only be a CODE reference or undef");
    }

    private void validateRequireHookAssignments(RuntimeArray values) {
        if (!isRequireHookHash) return;
        for (int index = 0; index + 1 < values.elements.size(); index += 2) {
            validateRequireHookAssignment(values.elements.get(index).toString(),
                    values.elements.get(index + 1));
        }
    }

    /**
     * DBIx::Class rescues a Schema from DESTROY by replacing a ResultSource's
     * weak {@code schema} element with a strong reference to the same object.
     * Keep that existing Perl scalar slot so setLargeRefCounted can remove the
     * weak registration and record resurrection. Replacing the Java map value
     * bypasses both operations and clears every sibling weak back-reference.
     */
    private static boolean isDestroyRescueAssignment(
            RuntimeScalar existing, RuntimeScalar replacement) {
        if (PerlRuntime.currentOrNull() == null) return false;
        RuntimeBase target = DestroyDispatch.currentDestroyTarget();
        return target != null
                && existing != null
                && replacement != null
                && WeakRefRegistry.isweak(existing)
                && existing.value == target
                && replacement.value == target;
    }

    /**
     * Store a scalar produced by a deep-clone operation and acquire the
     * destination hash slot's reference-count ownership. Unlike normal put(),
     * this retains tied-scalar magic and does not apply Perl assignment/FETCH
     * semantics to the already-cloned value.
     */
    public void putClonedElement(String key, RuntimeScalar value) {
        validateHashKey(key, "write");
        if (allHashValuesLocked || (lockedHashValues != null && lockedHashValues.contains(key))) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        storeOwnedElement(key, elements.get(key), value);
    }

    /** Store a cloned alias slot while retaining the cloned scalar cell identity. */
    public void putClonedAliasElement(String key, RuntimeScalar cell) {
        validateHashKey(key, "write");
        if (allHashValuesLocked || (lockedHashValues != null && lockedHashValues.contains(key))) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        aliasScalarCell(key, cell);
    }

    /**
     * Callback owners commonly release their captures with
     * {@code $self->{callbacks} = []}. Preserve that element's scalar slot so
     * the displaced aggregate is released through RuntimeScalar.set(), without
     * changing the established copy-on-store behavior of ordinary hash writes.
     */
    public static boolean isAggregateClearAssignment(
            RuntimeScalar existing, RuntimeScalar replacement) {
        if (existing == null || replacement == null
                || !FutureAsyncAwaitRuntime.isExecutingAsyncSub()) return false;
        return (existing.value instanceof RuntimeArray oldArray
                    && !oldArray.elements.isEmpty()
                    && replacement.value instanceof RuntimeArray newArray
                    && newArray.elements.isEmpty())
                || (existing.value instanceof RuntimeHash oldHash
                    && !oldHash.elements.isEmpty()
                    && replacement.value instanceof RuntimeHash newHash
                    && newHash.elements.isEmpty());
    }

    private RuntimeScalar independentSlot(String key, RuntimeScalar value) {
        if (value == null) return new RuntimeScalar();
        // Hash elements are independent Perl scalar slots. A non-socket
        // anonymous IO value needs a slot owner of its own so cleanup of the
        // expression temporary cannot close the handle still stored here.
        if (value.type == RuntimeScalarType.GLOBREFERENCE
                && value.value instanceof RuntimeGlob) {
            RuntimeScalar slot = independentSlotCopy(value);
            RuntimeScalar.retainUnstashedFileIoForHashSlot(slot);
            return slot;
        }
        // A scalar slot may be shared by a pure-Perl map operation while its
        // referent is intentionally shared. Keep the referent, but allocate a
        // new slot whenever this wrapper already belongs to another hash (or
        // another key in this hash). This preserves independent hash-element
        // assignment without disturbing local-hash restoration.
        if (value.containerOwner != null
                && (value.containerOwner != this || elements.containsValue(value))) {
            return independentSlotCopy(value);
        }
        // @_ entries alias the caller's scalar. Hash assignment copies the SV
        // value into a distinct element slot; retaining the alias lets a later
        // weaken($hash{key}) weaken the caller itself. Test2's weak hub->{ast}
        // backlink exposed this when an ithread captured the caller object.
        if (RuntimeCode.isCurrentArgumentAlias(value)) {
            return independentSlotCopy(value);
        }
        return value;
    }

    private static RuntimeScalar independentSlotCopy(RuntimeScalar value) {
        RuntimeScalar copy = new RuntimeScalar(value);
        // The element map acquires anonymous-IO ownership after this copy is
        // installed as a durable hash slot.
        return copy;
    }

    /**
     * Tracks the byte/UTF-8 flag of a hash key.
     * In Perl, hash keys preserve their byte/UTF-8 flag, which affects regex matching semantics.
     *
     * @param key    The hash key string
     * @param isByte true if the key was stored as BYTE_STRING, false for STRING (UTF-8)
     */
    public void markKeyByte(String key, boolean isByte) {
        if (isByte) {
            if (byteKeys == null) byteKeys = new HashSet<>();
            byteKeys.add(key);
        } else if (byteKeys != null) {
            byteKeys.remove(key);
        }
    }

    /**
     * Creates a RuntimeScalar for a hash key with the correct type (STRING or BYTE_STRING).
     * <p>
     * In Perl, hash keys that are pure ASCII (all bytes 0-127) are always stored and
     * returned without the UTF-8 flag, regardless of whether the original string had it.
     * Only keys containing characters > 127 preserve the byte/UTF-8 distinction via byteKeys.
     */
    RuntimeScalar createKeyScalar(String key) {
        // Check if key is explicitly marked as byte string (for non-ASCII keys)
        if (byteKeys != null && byteKeys.contains(key)) {
            RuntimeScalar scalar = new RuntimeScalar(key);
            scalar.type = BYTE_STRING;
            return scalar;
        }
        // In Perl, ASCII-only hash keys are always returned without the UTF-8 flag.
        // Only non-ASCII keys that are NOT in byteKeys should be returned as STRING (UTF-8).
        boolean isAscii = true;
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) > 127) {
                isAscii = false;
                break;
            }
        }
        if (isAscii) {
            RuntimeScalar scalar = new RuntimeScalar(key);
            scalar.type = BYTE_STRING;
            return scalar;
        }
        return new RuntimeScalar(key); // non-ASCII, not in byteKeys → STRING (UTF-8)
    }

    private static boolean isAsciiKey(String key) {
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) > 127) return false;
        }
        return true;
    }

    /**
     * Retrieves a value by key.
     *
     * @param key The key for the hash entry.
     * @return The value associated with the key, or a proxy for lazy autovivification if the key does not exist.
     */
    public RuntimeScalar get(String key) {

        if (isEnvironmentHash) key = normalizeEnvironmentKey(key);
        validateHashKey(key, "read");

        if (type == TIED_HASH) {
            return get(new RuntimeScalar(key));
        }

        // Accessing an element through an undefined scalar autovivifies the
        // parent hash even when the element itself is only read (for example,
        // `defined $hash->{key}`).
        if (type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        var value = elements.get(key);
        if (value != null) {
            return SharedPerlStorage.fetchedElement(this, value);
        }
        // Lazy autovivification
        return new RuntimeHashProxyEntry(this, key);
    }

    /** Fetch a hash element for an lvalue, honoring lexical store suppression. */
    public RuntimeScalar getForStore(RuntimeScalar key) {
        if (type == AUTOVIVIFY_HASH
                && org.perlonjava.runtime.perlmodule.Autovivification.checkStore()) {
            return new RuntimeScalar();
        }
        if (type == TIED_HASH) return getForLocal(key);
        return get(key);
    }

    /** Fetch a missing intermediate element without materializing it when store is suppressed. */
    public RuntimeScalar getForStoreIntermediate(RuntimeScalar key) {
        String normalizedKey = isEnvironmentHash
                ? normalizeEnvironmentKey(key.toString()) : key.toString();
        if (!elements.containsKey(normalizedKey)
                && org.perlonjava.runtime.perlmodule.Autovivification.checkStore()) {
            return new RuntimeScalar();
        }
        return get(key);
    }

    public RuntimeScalar getForStoreIntermediate(String key) {
        return getForStoreIntermediate(new RuntimeScalar(key));
    }

    /** Fetch an intermediate hash element while evaluating an exists chain. */
    public RuntimeScalar getForExists(RuntimeScalar key) {
        String normalizedKey = isEnvironmentHash
                ? normalizeEnvironmentKey(key.toString()) : key.toString();
        if (legalHashKeys != null && !elements.containsKey(normalizedKey)) {
            return new RuntimeScalar();
        }
        if (type == AUTOVIVIFY_HASH) {
            if (org.perlonjava.runtime.perlmodule.Autovivification.suppresses(
                    org.perlonjava.runtime.perlmodule.Autovivification.EXISTS)) {
                return new RuntimeScalar();
            }
        } else if (!elements.containsKey(normalizedKey)
                && org.perlonjava.runtime.perlmodule.Autovivification.suppresses(
                        org.perlonjava.runtime.perlmodule.Autovivification.EXISTS)) {
            return new RuntimeScalar();
        }
        return get(key);
    }

    public RuntimeScalar getForExists(String key) {
        return getForExists(new RuntimeScalar(key));
    }

    public RuntimeScalar getForDelete(String key) {
        return getForDelete(new RuntimeScalar(key));
    }

    /** Fetch an intermediate hash element while evaluating a delete chain. */
    public RuntimeScalar getForDelete(RuntimeScalar key) {
        String normalizedKey = isEnvironmentHash
                ? normalizeEnvironmentKey(key.toString()) : key.toString();
        if (type == AUTOVIVIFY_HASH) {
            if (org.perlonjava.runtime.perlmodule.Autovivification.suppresses(
                    org.perlonjava.runtime.perlmodule.Autovivification.DELETE)) {
                return new RuntimeScalar();
            }
        } else if (!elements.containsKey(normalizedKey)
                && org.perlonjava.runtime.perlmodule.Autovivification.suppresses(
                        org.perlonjava.runtime.perlmodule.Autovivification.DELETE)) {
            return new RuntimeScalar();
        }
        return get(key);
    }

    /** Fetch a hash element used as a foreach source alias. Unlike an rvalue
     * fetch, foreach materializes a missing element before entering the loop. */
    public RuntimeScalar getForForeach(RuntimeScalar key) {
        if (type == AUTOVIVIFY_HASH) {
            if (org.perlonjava.runtime.perlmodule.Autovivification.checkStore()) {
                return new RuntimeScalar();
            }
            AutovivificationHash.vivify(this);
        }
        if (type == TIED_HASH) return getForLocal(key);

        String normalizedKey = isEnvironmentHash
                ? normalizeEnvironmentKey(key.toString()) : key.toString();
        if (type == PLAIN_HASH && !elements.containsKey(normalizedKey)) {
            put(normalizedKey, new RuntimeScalar());
        }
        return get(key);
    }

    /** String-key overload used by the JVM emitter's literal-key fast path. */
    public RuntimeScalar getForForeach(String key) {
        return getForForeach(new RuntimeScalar(key));
    }

    /**
     * Retrieves a value by key, always returning a RuntimeHashProxyEntry.
     * Used by {@code local $hash{key}} to ensure the save/restore mechanism
     * can survive hash reassignment ({@code %hash = (...)}), which clears
     * {@code elements} and creates new RuntimeScalar objects. The proxy
     * holds parent + key references so {@code dynamicRestoreState()} can
     * write back to the hash by key instead of through a stale lvalue pointer.
     *
     * @param key The string key for the hash entry.
     * @return A RuntimeHashProxyEntry with lvalue pre-initialized if the key exists.
     */
    public RuntimeScalar getForLocal(String key) {
        if (isEnvironmentHash) key = normalizeEnvironmentKey(key);
        validateHashKey(key, "read");
        if (type == TIED_HASH) {
            return new RuntimeTiedHashProxyEntry(this, new RuntimeScalar(key));
        }
        RuntimeHashProxyEntry proxy = new RuntimeHashProxyEntry(this, key);
        RuntimeScalar existing = elements.get(key);
        if (existing != null) {
            proxy.initLvalue(existing);
        }
        return proxy;
    }

    /**
     * Retrieves a value by key, always returning a RuntimeHashProxyEntry.
     * Used by {@code local $hash{key}} to ensure the save/restore mechanism
     * can survive hash reassignment ({@code %hash = (...)}), which clears
     * {@code elements} and creates new RuntimeScalar objects. The proxy
     * holds parent + key references so {@code dynamicRestoreState()} can
     * write back to the hash by key instead of through a stale lvalue pointer.
     *
     * @param keyScalar The RuntimeScalar representing the key for the hash entry.
     * @return A RuntimeHashProxyEntry with lvalue pre-initialized if the key exists.
     */
    public RuntimeScalar getForLocal(RuntimeScalar keyScalar) {
        if (type == TIED_HASH) {
            return new RuntimeTiedHashProxyEntry(this, keyScalar);
        }
        String key = isEnvironmentHash ? normalizeEnvironmentKey(keyScalar.toString()) : keyScalar.toString();
        validateHashKey(key, "read");
        boolean isByteKey = keyScalar.type == BYTE_STRING;
        RuntimeHashProxyEntry proxy = new RuntimeHashProxyEntry(this, key, isByteKey);
        RuntimeScalar existing = elements.get(key);
        if (existing != null) {
            proxy.initLvalue(existing);
        }
        return proxy;
    }

    /**
     * Retrieves a value by key.
     *
     * @param keyScalar The RuntimeScalar representing the key for the hash entry.
     * @return The value associated with the key, or a proxy for lazy autovivification if the key does not exist.
     */
    public RuntimeScalar get(RuntimeScalar keyScalar) {
        // Perl warns "Use of uninitialized value in hash element" whenever an
        // undef value is used as a hash key (both read and lvalue/autoviv use
        // this path). Matches perl's behavior under `use warnings`.
        warnForUninitializedKey(keyScalar, "hash element");
        // An element fetch materializes the parent hash. The element remains
        // lazy through RuntimeHashProxyEntry until it is itself written.
        if (type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }
        return switch (this.type) {
            case PLAIN_HASH, AUTOVIVIFY_HASH, READONLY_HASH -> {
                String key = isEnvironmentHash ? normalizeEnvironmentKey(keyScalar.toString()) : keyScalar.toString();
                validateHashKey(key, "read");
                var value = elements.get(key);
                if (value != null) {
                    // Update the key's byte/UTF-8 flag to match the accessing key's type.
                    // In Perl, the key's UTF-8 flag is updated on each access.
                    // ASCII keys are always materialized as byte strings, so their
                    // access-time key flag cannot affect observable key values.
                    if (!isAsciiKey(key)) {
                        markKeyByte(key, keyScalar.type == BYTE_STRING);
                    }
                    yield SharedPerlStorage.fetchedElement(this, value);
                }
                // Lazy element autovivification - pass key's byte flag for type tracking
                boolean isByteKey = keyScalar.type == BYTE_STRING;
                yield new RuntimeHashProxyEntry(this, key, isByteKey);
            }

            case TIED_HASH -> {
                RuntimeScalar v = new RuntimeScalar();
                v.type = TIED_SCALAR;
                v.value = new RuntimeTiedHashProxyEntry(this, keyScalar);
                yield v;
            }

            default -> throw new IllegalStateException("Unknown hash type: " + this.type);
        };
    }

    /**
     * Fetch a hash element used directly in quoted-string interpolation.
     * This context has a Perl-specific uninitialized warning which includes
     * the source hash name and the fully stringified runtime key.
     */
    public RuntimeScalar getForStringInterpolation(RuntimeScalar keyScalar, String hashName) {
        RuntimeScalar result = get(keyScalar);
        return warnForStringInterpolation(result, keyScalar.toString(), hashName);
    }

    public RuntimeScalar getForStringInterpolation(String key, String hashName) {
        RuntimeScalar result = get(key);
        return warnForStringInterpolation(result, key, hashName);
    }

    private RuntimeScalar warnForStringInterpolation(RuntimeScalar result, String key, String hashName) {
        if (result.type == RuntimeScalarType.TIED_SCALAR) {
            result = result.tiedFetch();
        }
        if (result.type == RuntimeScalarType.UNDEF) {
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value " + hashName
                            + "{\"" + key + "\"} in string"),
                    RuntimeScalarCache.scalarEmptyString,
                    "uninitialized");
        }
        return result;
    }

    /**
     * Checks if a key exists in the hash.
     *
     * @param key The RuntimeScalar representing the key to check.
     * @return A RuntimeScalar indicating whether the key exists.
     */
    public RuntimeScalar exists(RuntimeScalar key) {
        warnForUninitializedKey(key, "exists");
        if (isEnvironmentHash) key = new RuntimeScalar(normalizeEnvironmentKey(key.toString()));
        if (type == AUTOVIVIFY_HASH && org.perlonjava.runtime.perlmodule.Autovivification
                .suppresses(org.perlonjava.runtime.perlmodule.Autovivification.EXISTS)) {
            return scalarFalse;
        }
        return switch (type) {
            case PLAIN_HASH, READONLY_HASH -> new RuntimeScalar(elements.containsKey(key.toString()));
            // exists does not create its final key, but it does materialize a
            // hash reached through an intermediate dereference.  For example,
            // `exists $h->{outer}{inner}` must leave `$h->{outer}` as `{}`.
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                yield scalarFalse;
            }
            case TIED_HASH -> TieHash.tiedExists(this, key);
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    public RuntimeScalar exists(String key) {
        if (isEnvironmentHash) key = normalizeEnvironmentKey(key);
        if (type == AUTOVIVIFY_HASH && org.perlonjava.runtime.perlmodule.Autovivification
                .suppresses(org.perlonjava.runtime.perlmodule.Autovivification.EXISTS)) {
            return scalarFalse;
        }
        return switch (type) {
            case PLAIN_HASH, READONLY_HASH -> new RuntimeScalar(elements.containsKey(key));
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                yield scalarFalse;
            }
            case TIED_HASH -> TieHash.tiedExists(this, new RuntimeScalar(key));
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    public boolean containsKey(String key) {
        if (isEnvironmentHash) key = normalizeEnvironmentKey(key);
        validateHashKey(key, "read");
        return elements.containsKey(key);
    }

    private String normalizeEnvironmentKey(String key) {
        if (key == null) return null;
        boolean wide = key.codePoints().anyMatch(codePoint -> codePoint > 0xff);
        if (!wide) return key;
        WarnDie.warn(new RuntimeScalar("Wide character in setenv\n"),
                RuntimeScalarCache.scalarEmptyString);
        byte[] bytes = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /**
     * Deletes a key-value pair from the hash.
     *
     * @param key The RuntimeScalar representing the key to delete.
     * @return The value associated with the deleted key, or an empty RuntimeScalar if the key did not exist.
     */
    public RuntimeScalar delete(RuntimeScalar key) {
        return deleteInContext(key, RuntimeContextType.LIST);
    }

    public RuntimeScalar deleteInContext(RuntimeScalar key, int callContext) {
        if (type == AUTOVIVIFY_HASH && org.perlonjava.runtime.perlmodule.Autovivification
                .suppresses(org.perlonjava.runtime.perlmodule.Autovivification.DELETE)) {
            return new RuntimeScalar();
        }
        // An autovivification hash delegates back here after changing itself
        // into a plain hash, so defer its warning to that terminal call.
        if (type != AUTOVIVIFY_HASH) {
            warnForUninitializedKey(key, "delete");
        }
        if (isEnvironmentHash) key = new RuntimeScalar(normalizeEnvironmentKey(key.toString()));
        validateHashDelete(key.toString());
        // Only a hash restricted through Internals::SvREADONLY may lose keys;
        // magic hashes such as %+ and %- are read-only outright.
        if (type == READONLY_HASH && legalHashKeys == null) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }
        return switch (type) {
            case PLAIN_HASH, READONLY_HASH -> {
                String k = key.toString();
                RuntimeScalar value = elements.get(k);
                boolean aliasCell = ownsHashAliasCell(k, value);
                RuntimeScalar aliasReturnOwner = aliasCell
                        && callContext != RuntimeContextType.VOID
                        ? RuntimeScalar.retainEvalReturnValue(value) : null;
                value = elements.remove(k);
                if (byteKeys != null) byteKeys.remove(k);
                if (value != null) {
                    if (value.type == RuntimeScalarType.TIED_SCALAR) {
                        if (callContext == RuntimeContextType.VOID) {
                            RuntimeScalar.scopeExitCleanup(value);
                            yield new RuntimeScalar();
                        }
                        // Deleting a scalar-tied hash element returns its fetched
                        // value, not the tied SV itself. Fetch before releasing the
                        // slot's magic so delete has the same get-magic semantics as
                        // Perl (including when this value crosses a sub boundary).
                        RuntimeScalar fetchedValue = new RuntimeScalar(value.tiedFetch());
                        RuntimeScalar.scopeExitCleanup(value);
                        yield fetchedValue;
                    }
                    if (aliasCell) {
                        if (callContext == RuntimeContextType.VOID) yield new RuntimeScalar();
                        MortalList.deferDecrementIfTracked(aliasReturnOwner);
                        // Keep the deleted scalar cell itself as the loose
                        // lvalue result. The separate return owner protects a
                        // referenced value after the hash alias edge retires.
                        yield value;
                    }
                    // Schedule deferred refCount decrement — fires at next safe point
                    // (setLarge or RuntimeCode.apply). This prevents premature DESTROY
                    // when the caller captures the return value.
                    MortalList.deferDecrementIfTracked(value);
                    MortalList.deferIoOwnerRelease(value);
                    // The deleted SV is a loose lvalue. This is observable when
                    // the slot aliases another scalar and is passed as the
                    // first argument of four-argument substr.
                    yield value;
                }
                yield new RuntimeScalar();
            }
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                yield deleteInContext(key, callContext);
            }
            case TIED_HASH -> TieHash.tiedDelete(this, key);
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    public RuntimeScalar delete(String key) {
        return deleteInContext(key, RuntimeContextType.LIST);
    }

    private static void warnForUninitializedKey(RuntimeScalar key, String operation) {
        if (key != null && key.type == RuntimeScalarType.UNDEF) {
            org.perlonjava.runtime.operators.WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value in " + operation),
                    RuntimeScalarCache.scalarEmptyString,
                    "uninitialized");
        }
    }

    public RuntimeScalar deleteInContext(String key, int callContext) {
        if (type == AUTOVIVIFY_HASH && org.perlonjava.runtime.perlmodule.Autovivification
                .suppresses(org.perlonjava.runtime.perlmodule.Autovivification.DELETE)) {
            return new RuntimeScalar();
        }
        if (isEnvironmentHash) key = normalizeEnvironmentKey(key);
        validateHashDelete(key);
        return switch (type) {
            case PLAIN_HASH -> {
                RuntimeScalar value = elements.get(key);
                boolean aliasCell = ownsHashAliasCell(key, value);
                RuntimeScalar aliasReturnOwner = aliasCell
                        && callContext != RuntimeContextType.VOID
                        ? RuntimeScalar.retainEvalReturnValue(value) : null;
                value = elements.remove(key);
                if (byteKeys != null) byteKeys.remove(key);
                if (value != null) {
                    if (value.type == RuntimeScalarType.TIED_SCALAR) {
                        if (callContext == RuntimeContextType.VOID) {
                            RuntimeScalar.scopeExitCleanup(value);
                            yield new RuntimeScalar();
                        }
                        RuntimeScalar fetchedValue = new RuntimeScalar(value.tiedFetch());
                        RuntimeScalar.scopeExitCleanup(value);
                        yield fetchedValue;
                    }
                    if (aliasCell) {
                        if (callContext == RuntimeContextType.VOID) yield new RuntimeScalar();
                        MortalList.deferDecrementIfTracked(aliasReturnOwner);
                        // Preserve refaliasing for a loose delete-result lvalue;
                        // the independent return owner only supplies lifetime.
                        yield value;
                    }
                    // Schedule deferred refCount decrement (see delete(RuntimeScalar) above)
                    MortalList.deferDecrementIfTracked(value);
                    MortalList.deferIoOwnerRelease(value);
                    yield value;
                }
                yield new RuntimeScalar();
            }
            case AUTOVIVIFY_HASH -> {
                AutovivificationHash.vivify(this);
                yield deleteInContext(key, callContext);
            }
            case TIED_HASH -> TieHash.tiedDelete(this, new RuntimeScalar(key));
            case READONLY_HASH -> throw new PerlCompilerException("Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    /**
     * Implements `delete local $hash{key}`.
     * Saves the current state of the hash element, deletes it,
     * and arranges for restoration when the enclosing scope exits.
     */
    public RuntimeScalar deleteLocal(RuntimeScalar keyScalar) {
        String key = keyScalar.toString();
        return deleteLocal(key);
    }

    public RuntimeScalar deleteLocal(String key) {
        if (type == TIED_HASH) {
            RuntimeScalar tiedKey = new RuntimeScalar(key);
            boolean tiedExisted = TieHash.tiedExists(this, tiedKey).getBoolean();
            RuntimeScalar tiedSavedValue = tiedExisted
                    ? new RuntimeScalar(TieHash.tiedFetch(this, tiedKey)) : null;
            RuntimeScalar tiedReturnValue = tiedExisted
                    ? new RuntimeScalar(tiedSavedValue) : new RuntimeScalar();
            RuntimeHash self = this;
            DynamicVariableManager.pushLocalVariable(new DynamicState() {
                @Override
                public void dynamicSaveState() {
                    TieHash.tiedDelete(self, tiedKey);
                }

                @Override
                public void dynamicRestoreState() {
                    if (tiedExisted) {
                        TieHash.tiedStore(self, tiedKey, new RuntimeScalar(tiedSavedValue));
                    } else {
                        TieHash.tiedDelete(self, tiedKey);
                    }
                }
            });
            return tiedReturnValue;
        }
        boolean existed = elements.containsKey(key);
        // Preserve an aliased slot's identity across local scope unwind.
        // Copying the scalar wrapper restores the same value but not the
        // original referent, which is observable through refaliasing.
        RuntimeScalar savedValue = existed ? elements.get(key) : null;
        boolean savedAliasCell = existed && ownsHashAliasCell(key, savedValue);
        PerlOwnerSlot savedAliasOwner = savedAliasCell
                ? newHashAliasCellOwner(savedValue) : null;
        RuntimeScalar returnValue = existed ? new RuntimeScalar(elements.get(key)) : new RuntimeScalar();
        RuntimeHash self = this;

        DynamicVariableManager.pushLocalVariable(new DynamicState() {
            @Override
            public void dynamicSaveState() {
                // Deletion happens here (during push)
                self.elements.remove(key);
            }

            @Override
            public void dynamicRestoreState() {
                RuntimeScalar current = self.elements.get(key);
                boolean displacedWasAlias = self.ownsHashAliasCell(key, current);
                try {
                    RuntimeScalar displaced;
                    if (existed) {
                        displaced = savedAliasCell
                                ? self.aliasScalarCell(key, savedValue)
                                : self.elements.put(key, savedValue);
                    } else {
                        displaced = self.elements.remove(key);
                    }
                    if (!savedAliasCell && !displacedWasAlias
                            && displaced != null && displaced != savedValue) {
                        // Hint-hash map mutations already defer their displaced
                        // values. Ordinary hashes need the same cleanup here,
                        // where the localized slot is retired during unwind.
                        if (!self.isHintHash || self.suppressHintHashLifecycleCleanup) {
                            MortalList.deferDestroyForContainerClear(
                                    Collections.singletonList(displaced));
                        }
                        MortalList.flush();
                    }
                } finally {
                    if (savedAliasOwner != null) savedAliasOwner.release();
                }
            }
        });

        return returnValue;
    }

    /**
     * Deletes a slice of the hash with local semantics: delete local @hash{keys}
     * Each element is saved and restored when the current scope exits.
     *
     * @param value The RuntimeList containing the keys to delete.
     * @return A RuntimeList containing the deleted values.
     */
    public RuntimeList deleteLocalSlice(RuntimeList value) {
        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar runtimeScalar : value) {
            outElements.add(this.deleteLocal(runtimeScalar));
        }
        return result;
    }

    /**
     * Creates a reference to the hash.
     *
     * @return A RuntimeScalar representing the hash reference.
     */
    public RuntimeScalar createReference() {
        // Refgen over an undefined scalar's hash dereference must bind the
        // scalar immediately, even when no hash element is written yet.
        AutovivificationHash.vivify(this);

        // Opt into refCount tracking when a reference to a named hash is created.
        // Named hashes begin untracked. When \%hash creates a reference, we
        // enter tracked mode with zero counted external refs.
        // and set localBindingExists=true to indicate a JVM local variable slot
        // holds a strong reference not counted in refCount.
        // This allows setLargeRefCounted to properly count references, and
        // scopeExitCleanupHash to skip element cleanup when external refs exist.
        // Without this, scope exit of `my %hash` would destroy elements even when
        // \%hash is stored elsewhere (e.g., $obj->{data} = \%hash).
        if (this.isRefCountUntracked()) {
            this.startRefCountTracking();
            this.localBindingExists = true;
        }
        RuntimeScalar result = new RuntimeScalar();
        result.type = HASHREFERENCE;
        result.value = this;
        return result;
    }

    /**
     * Creates a reference to a fresh anonymous hash (no backing named variable).
     * Unlike {@link #createReference()}, this does NOT set localBindingExists=true,
     * so callDestroy will fire when refCount reaches 0.
     * <p>
     * Used by Storable::dclone, deserializers, and other places that produce a
     * brand-new anonymous hash whose only references come from the returned
     * scalar (and eventually from whatever variable/slot stores it). Using the
     * plain {@link #createReference()} on these would spuriously mark them as
     * named-bound, suppressing DESTROY / weak-ref clearing. See DBIC
     * t/52leaks.t test 18 (Storable::dclone of $base_collection).
     *
     * @return A RuntimeScalar representing the hash reference.
     */
    public RuntimeScalar createAnonymousReference() {
        // Birth-track the anonymous hash (same as {...} constructor path).
        // A tracked zero count means no counted containers; setLargeRefCounted
        // will bump to 1 when this reference is assigned to a variable.
        if (this.isRefCountUntracked()) {
            this.startRefCountTracking();
        }
        RuntimeScalar result = new RuntimeScalar();
        result.type = HASHREFERENCE;
        result.value = this;
        return result;
    }

    @Override
    public RuntimeScalar createReferenceWithTrackedElements() {
        // Count reference elements because owner counts may be observed by
        // destructors and runtime-managed resources. Plain values need no
        // per-element owner refresh or anonymous-hash tracking.
        boolean trackElements = false;
        for (RuntimeScalar elem : this.elements.values()) {
            if (elem != null && RuntimeScalarType.isReference(elem)) {
                trackElements = true;
                break;
            }
        }
        if (trackElements && this.isRefCountUntracked()) {
            this.startRefCountTracking();
        }
        boolean wasUntracked = this.isRefCountUntracked();
        RuntimeScalar result = createAnonymousReference();
        if (wasUntracked && !trackElements) {
            this.markRefCountUntracked();
        }
        for (RuntimeScalar elem : trackElements ? this.elements.values() : Collections.<RuntimeScalar>emptyList()) {
            if (elem == null || !RuntimeScalarType.isReference(elem)) continue;
            RuntimeScalar.retainUnstashedIoForDurableSlot(elem);
            RuntimeScalar.incrementRefCountForContainerStore(
                    elem, PerlOwnerSlot.Kind.HASH_ELEMENT);
            if (elem != null) elem.associateCountedAggregateOwner(this);
        }
        return result;
    }

    /**
     * Gets the size of the hash.
     *
     * @return The number of key-value pairs in the hash.
     */
    public int size() {
        return switch (type) {
            case PLAIN_HASH, READONLY_HASH -> {
                yield elements.size();
            }
            case AUTOVIVIFY_HASH -> {
                yield 0;
            }
            case TIED_HASH -> {
                yield TieHash.tiedScalar(this).getInt();
            }
            default -> throw new IllegalStateException("Unknown array type: " + type);
        };
    }

    /**
     * Retrieves the boolean value of the hash.
     *
     * @return True if the hash is not empty, false otherwise.
     */
    public boolean getBoolean() {
        return switch (type) {
            case TIED_HASH -> TieHash.tiedScalar(this).getBoolean();
            default -> !elements.isEmpty();
        };
    }

    /**
     * Retrieves the defined boolean value of the hash.
     *
     * @return Always true, as hashes are always considered defined.
     */
    public boolean getDefinedBoolean() {
        return true;
    }

    /**
     * Gets the list value of the hash.
     *
     * @return A RuntimeList containing the elements of the hash.
     */
    public RuntimeList getList() {
        RuntimeList result = new RuntimeList();
        Iterator<RuntimeScalar> iterator = iterator();
        while (iterator.hasNext()) {
            result.elements.add(new RuntimeScalar(iterator.next()));
        }
        return result;
    }

    /**
     * Gets the scalar value of the hash.
     *
     * @return A RuntimeScalar representing the size of the hash.
     */
    public RuntimeScalar scalar() {
        if (this.type == TIED_HASH) {
            return TieHash.tiedScalar(this);
        }
        return new RuntimeScalar(this.size());
    }

    /**
     * Slices the hash: @x{"a", "b"}
     *
     * @param value The RuntimeList containing the keys to slice.
     * @return A RuntimeList containing the values associated with the specified keys.
     */
    public RuntimeList getSlice(RuntimeList value) {

        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar runtimeScalar : value) {
            outElements.add(this.get(runtimeScalar));
        }
        return result;
    }

    /**
     * Slices the hash for {@code local @hash{...}}.
     *
     * <p>Unlike {@link #getSlice(RuntimeList)}, this returns key-aware proxy
     * entries so dynamic restore can reinsert deleted keys into the parent hash.
     *
     * @param value The RuntimeList containing the keys to slice.
     * @return A RuntimeList containing localized proxy entries for the keys.
     */
    public RuntimeList getForLocalSlice(RuntimeList value) {

        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        if (this.type == TIED_HASH) {
            return getSlice(value);
        }

        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar runtimeScalar : value) {
            outElements.add(this.getForLocal(runtimeScalar));
        }
        return result;
    }

    /**
     * Key-value slice of the hash: %x{"a", "b"}
     *
     * @param value The RuntimeList containing the keys to slice.
     * @return A RuntimeList containing alternating keys and values.
     */
    public RuntimeList getKeyValueSlice(RuntimeList value) {
        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        RuntimeList result = new RuntimeList();
        result.keyValueHashSlice = true;
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar keyScalar : value) {
            outElements.add(keyScalar);                    // Add the key
            outElements.add(this.get(keyScalar));         // Add the value
        }
        return result;
    }

    /**
     * Deletes a slice of the hash.
     *
     * @param value The RuntimeList containing the keys to delete.
     * @return A RuntimeList containing the values associated with the deleted keys.
     */
    public RuntimeList deleteSlice(RuntimeList value) {
        return deleteSliceInContext(value, RuntimeContextType.LIST);
    }

    public RuntimeList deleteSliceInContext(RuntimeList value, int callContext) {
        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar runtimeScalar : value) {
            outElements.add(this.deleteInContext(runtimeScalar, callContext));
        }
        return result;
    }

    /**
     * Deletes a key-value slice of the hash: delete %hash{keys}
     *
     * @param value The RuntimeList containing the keys to delete.
     * @return A RuntimeList containing alternating keys and values of deleted elements.
     */
    public RuntimeList deleteKeyValueSlice(RuntimeList value) {
        return deleteKeyValueSliceInContext(value, RuntimeContextType.LIST);
    }

    public RuntimeList deleteKeyValueSliceInContext(RuntimeList value, int callContext) {
        RuntimeList result = new RuntimeList();
        List<RuntimeBase> outElements = result.elements;
        for (RuntimeScalar keyScalar : value) {
            outElements.add(keyScalar);                    // Add the key
            outElements.add(this.deleteInContext(keyScalar, callContext)); // Add the deleted value
        }
        return result;
    }

    /**
     * Set multiple hash elements from key and value lists (slice assignment).
     *
     * @param keys   The RuntimeList containing the keys.
     * @param values The RuntimeList containing the values.
     */
    public void setSlice(RuntimeList keys, RuntimeList values) {
        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        // Iterate through keys and values in parallel
        Iterator<RuntimeScalar> keyIter = keys.iterator();
        Iterator<RuntimeScalar> valueIter = values.iterator();

        while (keyIter.hasNext()) {
            RuntimeScalar keyScalar = keyIter.next();
            String key = keyScalar.toString();  // Convert key to string
            RuntimeScalar value;
            if (valueIter.hasNext()) {
                value = valueIter.next();
            } else {
                // If we run out of values, use undef
                value = new RuntimeScalar();
            }
            RuntimeScalar copy = new RuntimeScalar();
            copy.set(value);
            this.put(key, copy);
        }
    }

    /**
     * The keys() operator for hashes.
     *
     * @return A RuntimeArray containing the keys of the hash.
     */
    public RuntimeArray keys() {
        if (this.type == TIED_HASH) {
            RuntimeArray list = new RuntimeArray();
            boolean isKey = true;
            for (RuntimeScalar item : this) {
                if (isKey) {
                    RuntimeArray.push(list, item);
                }
                isKey = !isKey;
            }
            resetIterator(); // keys resets the iterator
            // Set scalarContextSize so that keys() in scalar context returns the count
            list.scalarContextSize = list.elements.size();
            return list;
        }

        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        if (this.elements.isEmpty()) {
            resetIterator();
            return EMPTY_KEYS;
        }

        RuntimeArray list = new RuntimeArray();
        for (String key : elements.keySet()) {
            RuntimeArray.push(list, createKeyScalar(key));
        }
        resetIterator(); // keys resets the iterator
        // Set scalarContextSize so that keys() in scalar context returns the count
        list.scalarContextSize = list.elements.size();
        return list;
    }

    @Override
    public RuntimeBase keys(int ctx) {
        // keys() resets the iterator
        resetIterator();

        if (ctx == RuntimeContextType.SCALAR) {
            vivifyForKeys();
            // In scalar context, return the key count without materializing the key list.
            // For tied hashes, we must iterate to count keys - don't use size() which
            // would call the SCALAR method. keys() in scalar context should count keys
            // via FIRSTKEY/NEXTKEY, not invoke SCALAR.
            if (this.type == TIED_HASH) {
                RuntimeArray keyList = keys();
                return new RuntimeScalar(keyList.scalarContextSize);
            }
            if (this.elements.isEmpty()) {
                return RuntimeScalarCache.scalarZero;
            }
            return new RuntimeScalar(this.size());
        }
        return keys();
    }

    @Override
    public RuntimeScalar keysBoolean() {
        vivifyForKeys();
        return scalar();
    }

    private void vivifyForKeys() {
        if (type == AUTOVIVIFY_HASH && !Autovivification.suppresses(Autovivification.FETCH)) {
            AutovivificationHash.vivify(this);
        }
    }

    /**
     * Preallocates hash bucket capacity.
     * This is called when Perl code does: keys %hash = $number
     *
     * @param capacity The requested capacity (number of elements to preallocate for)
     */
    public void preallocateCapacity(int capacity) {
        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        // For PLAIN_HASH, set the minimum capacity in StableHashMap
        if (this.type == PLAIN_HASH && elements instanceof StableHashMap) {
            ((StableHashMap<String, RuntimeScalar>) elements).setMinimumCapacity(capacity);
        }
        // For TIED_HASH and other types, we can't really preallocate, so just ignore
    }

    /**
     * The values() operator for hashes.
     *
     * @return A RuntimeArray containing the values of the hash.
     */
    public RuntimeArray values() {
        if (this.type == TIED_HASH) {
            RuntimeArray list = new RuntimeArray();
            // A tied-hash iterator interleaves keys with FETCH results. Some
            // ties (including Tie::MultiKeyInsertOrderHash) cache an iteration
            // value for each key so that each() can return that value. values()
            // must instead enumerate all keys first, allowing the iterator to
            // finish and clear that cache, then FETCH each value normally.
            List<RuntimeScalar> keys = new ArrayList<>();
            RuntimeScalar key = TieHash.tiedFirstKey(this);
            while (key != null && key.getDefinedBoolean()) {
                keys.add(new RuntimeScalar(key));
                key = TieHash.tiedNextKey(this, key);
            }
            for (RuntimeScalar tiedKey : keys) {
                RuntimeArray.push(list, TieHash.tiedFetch(this, tiedKey));
            }
            resetIterator(); // values resets the iterator
            // Set scalarContextSize so that values() in scalar context returns the count.
            // Without this, when `values %h` is the last expression of a sub called in
            // scalar context, getList() copies the elements into a RuntimeList whose
            // scalar() yields the LAST element instead of the count.
            list.scalarContextSize = list.elements.size();
            return list;
        }

        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        RuntimeArray list = new RuntimeArray();
        for (RuntimeScalar value : elements.values()) {
            list.elements.add(value); // push an alias to the value (direct reference, not a copy)
        }
        resetIterator(); // values resets the iterator
        // Mirror keys(): mark this array so scalar context returns the count, not the last value.
        list.scalarContextSize = list.elements.size();
        return list;
    }

    /**
     * The each() operator for hashes.
     *
     * @return A RuntimeList containing the next key-value pair, or an empty list if the iterator is exhausted.
     */
    public RuntimeList each(int ctx) {

        if (this.type == AUTOVIVIFY_HASH) {
            AutovivificationHash.vivify(this);
        }

        if (hashIterator == null) {
            hashIterator = iterator();
            hashIteratorInsertionWarningIssued = false;
        }
        if (hashIterator.hasNext()) {
            if (ctx == RuntimeContextType.SCALAR) {
                RuntimeScalar key = hashIterator.next();
                hashIterator.next();
                return key.getList();
            }
            return new RuntimeList(hashIterator.next(), hashIterator.next());
        }
        resetIterator();
        return new RuntimeList();
    }

    public void resetIterator() {
        if (hashIterator instanceof RuntimeTiedHashIterator tiedIterator) {
            tiedIterator.releaseCurrentKey();
        }
        hashIterator = null;
    }

    /** True while a tied each() traversal has a current key in flight. */
    boolean hasActiveIterator() {
        return hashIterator != null;
    }

    /**
     * Performs the chop operation on the hash.
     *
     * @return A RuntimeScalar representing the result of the chop operation.
     */
    public RuntimeScalar chop() {
        return this.values().chop();
    }

    /**
     * Performs the chomp operation on the hash.
     *
     * @return A RuntimeScalar representing the result of the chomp operation.
     */
    public RuntimeScalar chomp() {
        return this.values().chomp();
    }

    /**
     * Converts the hash to a string (for debugging purposes).
     *
     * @return A string representation of the hash.
     */
    public String dump() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        Iterator<RuntimeScalar> iterator = iterator();
        while (iterator.hasNext()) {
            RuntimeScalar key = iterator.next();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(key).append(": ").append(val);
        }
        sb.append("}");
        return sb.toString();
    }

    /**
     * Returns a string representation of the hash reference.
     *
     * @return A string in the format "HASH(hashCode)".
     */
    public String toStringRef() {
        registerReferenceAddress();
        // Check if this is a Perl 5.38+ class instance
        String refType = "HASH";
        if (blessId != 0) {
            String className = NameNormalizer.getBlessStr(blessId);
            if (ClassRegistry.isClass(className)) {
                refType = "OBJECT";
            }
        }

        String ref = refType + "(0x" + referenceAddressHex() + ")";
        return (blessId == 0
                ? ref
                : NameNormalizer.getBlessDisplayStr(blessId) + "=" + ref);
    }

    /**
     * Returns an integer representation of the hash reference.
     *
     * @return The hash code of this instance.
     */
    public int getIntRef() {
        return this.hashCode();
    }

    /**
     * Returns a double representation of the hash reference.
     *
     * @return The hash code of this instance as a double.
     */
    public double getDoubleRef() {
        return this.hashCode();
    }

    /**
     * Returns a boolean representation of the hash reference.
     *
     * @return Always true, indicating the presence of the hash reference.
     */
    public boolean getBooleanRef() {
        return true;
    }

    /**
     * Undefines the elements of the hash.
     * This method clears all elements in the hash.
     *
     * @return The current RuntimeHash instance after undefining its elements.
     */
    public RuntimeHash undefine() {
        if (this.type == TIED_HASH) {
            TieHash.tiedClear(this);
            resetIterator();
            return this;
        }
        // Fast path: the maintained value index says no value could fire a
        // DESTROY, so use the old one-shot path (one flush total instead of
        // N flushes). The slow progressive path below is required when a
        // blessed value may inspect the remaining hash entries (op/undef.t
        // 19-35, bug 3096).
        //
        // Without this fast path, large schema-style hashes paid
        // O(N) flushes + automatic root checks per `undef %hash`, which under
        // parallel-load DBIC tests pushed t/cdbi/68 / t/96 / t/debug/core
        // past their 300s harness timeout.
        if (!hasDestroyableValues()) {
            List<RuntimeScalar> removed = new ArrayList<>(this.elements.values());
            MortalList.deferDestroyForContainerClear(this.elements.values());
            if (this.type == PLAIN_HASH) {
                Map<String, RuntimeScalar> previous = this.elements;
                this.elements = newElementMap();
                if (previous instanceof RuntimeHashElementMap map) {
                    map.releaseAllHashAliasCellOwners();
                }
            } else {
                this.elements.clear();
            }
            for (RuntimeScalar value : removed) {
                if (value != null) value.reconcileContainerOwnerAfterMutation(this);
            }
            this.byteKeys = null;
            resetIterator();
            MortalList.flush();
            return this;
        }

        // Slow path: fire DESTROYs one-at-a-time so each destructor sees
        // the remaining entries of the (progressively shrinking) hash.
        // Matches Perl's semantics for `undef %hash` on blessed values —
        // op/undef.t 19-35 (bug 3096): destructors expect keys/values/each
        // to be consistent with what has not yet been destroyed, and may
        // re-insert entries (which will then be destroyed in subsequent
        // iterations).
        while (!this.elements.isEmpty()) {
            Iterator<Map.Entry<String, RuntimeScalar>> it = this.elements.entrySet().iterator();
            Map.Entry<String, RuntimeScalar> entry = it.next();
            String key = entry.getKey();
            RuntimeScalar value = entry.getValue();
            boolean aliasCell = ownsHashAliasCell(key, value);
            it.remove();
            if (value != null) value.reconcileContainerOwnerAfterMutation(this);
            if (this.byteKeys != null) this.byteKeys.remove(key);
            // Defer DESTROY for this one value, then flush so it runs now.
            if (!aliasCell) {
                MortalList.deferDestroyForContainerClear(java.util.Collections.singletonList(value));
            }
            MortalList.flush();
        }
        // For PLAIN_HASH, reset to a fresh StableHashMap with default capacity
        if (this.type == PLAIN_HASH) {
            this.elements = newElementMap();
        }
        this.byteKeys = null;
        resetIterator();
        return this;
    }

    /** Whether the direct-value index contains a possible DESTROY target. */
    boolean hasDestroyableValues() {
        if (!(elements instanceof RuntimeHashElementMap map) || map.hasAliasedCells()) {
            // Wrapped shared storage and aliased scalar cells do not expose a
            // mutation-complete direct-value index. Use the semantics-safe
            // progressive path without scanning the hash to classify it.
            return true;
        }
        return map.hasDestroyableValues();
    }

    void refreshDestroyableValueMembership(RuntimeScalar value) {
        if (elements instanceof RuntimeHashElementMap map) {
            map.refreshDestroyableValueIdentity(value);
        }
    }

    private static boolean isDestroyableValue(RuntimeScalar value) {
        return value != null
                && (value.type & RuntimeScalarType.REFERENCE_BIT) != 0
                && value.value instanceof RuntimeBase referent
                && referent.blessId != 0;
    }

    /**
     * Converts the hash to a string (for debugging purposes).
     *
     * @return A string representation of the hash.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        Iterator<RuntimeScalar> iterator = iterator();
        while (iterator.hasNext()) {
            RuntimeScalar key = iterator.next();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            sb.append(key).append(val);
        }
        return sb.toString();
    }

    /**
     * Gets hash aliases into an array.
     *
     * @param arr The RuntimeArray to which the aliases will be added.
     * @return The updated RuntimeArray.
     */
    public RuntimeArray setArrayOfAlias(RuntimeArray arr) {
        List<RuntimeScalar> arrElements = arr.elements;
        Iterator<RuntimeScalar> iterator = iterator();
        while (iterator.hasNext()) {
            RuntimeScalar key = iterator.next();
            RuntimeScalar val = iterator.hasNext() ? new RuntimeScalar(iterator.next()) : new RuntimeScalar();
            arrElements.add(key);
            arrElements.add(val);
        }
        return arr;
    }

    /**
     * Saves the current state of the hash.
     * This method pushes a deep copy of the current elements onto the dynamic state stack.
     */
    @Override
    public void dynamicSaveState() {
        // Create a new RuntimeHash to save the current state
        RuntimeHash currentState = new RuntimeHash();
        currentState.isHintHash = this.isHintHash;
        currentState.isRequireHookHash = this.isRequireHookHash;
        currentState.elements = currentState.newElementMap(this.elements);
        currentState.blessId = this.blessId;
        currentState.byteKeys = this.byteKeys != null ? new HashSet<>(this.byteKeys) : null;
        currentState.type = this.type;
        dynamicStateStack().push(currentState);
        // Clear the hash
        this.elements.clear();
        this.byteKeys = null;
        this.blessId = 0;
        this.type = PLAIN_HASH;
    }

    @Override
    public RuntimeBase suspendedOwnerValue() {
        return this;
    }

    /**
     * Restores the hash to the last saved state.
     * This method pops the most recent state from the dynamic state stack and restores it.
     */
    @Override
    public void dynamicRestoreState() {
        restoreDynamicState(false);
    }

    private void restoreDynamicState(boolean preserveSuspendedValues) {
        Stack<RuntimeHash> dynamicStateStack = dynamicStateStack();
        if (!dynamicStateStack.isEmpty()) {
            // Restore the elements map and blessId from the most recent saved state
            RuntimeHash previousState = dynamicStateStack.pop();
            // Before discarding the current (local scope's) elements, defer
            // refCount decrements for any tracked blessed references they own.
            // Without this, `local %hash = (key => $obj)` where $obj is tracked
            // would leak refCounts because the local elements are replaced without
            // ever going through scopeExitCleanup.
            if (!preserveSuspendedValues) {
                MortalList.deferDestroyForContainerClear(this.elements.values());
            }
            // Real Perl semantics: a `local %h` that gets `bless`ed during the
            // local scope must fire DESTROY when restored — the local'd
            // temporary is conceptually freed. PerlOnJava reuses the same HV,
            // so we fire DESTROY explicitly. See RuntimeArray.dynamicRestoreState
            // for the equivalent fix for arrays.
            if (!preserveSuspendedValues
                    && this.blessId != 0 && this.blessId != previousState.blessId) {
                int savedBlessId = this.blessId;
                int savedRefCount = this.refCount;
                RefCountTrackingState savedRefCountTrackingState =
                        this.refCountTrackingState();
                boolean savedDestroyFired = this.destroyFired;
                RuntimeBase.PerlLifecycleState savedLifecycleState = this.perlLifecycleState();
                DestroyDispatch.callDestroy(this);
                this.destroyFired = savedDestroyFired;
                this.restoreRefCountState(savedRefCount, savedRefCountTrackingState);
                this.blessId = savedBlessId;
                this.restorePerlLifecycleState(savedLifecycleState);
            }
            Map<String, RuntimeScalar> replacedElements = this.elements;
            this.elements = newElementMap(previousState.elements);
            if (replacedElements instanceof RuntimeHashElementMap map) {
                map.releaseAllHashAliasCellOwners();
            }
            refreshUntrackedElementOwners();
            previousState.elements.clear();
            if (isPackageRootedHash()) {
                for (RuntimeScalar value : this.elements.values()) {
                    markPackageRootedValue(value);
                }
            }
            this.blessId = previousState.blessId;
            this.byteKeys = previousState.byteKeys;
            this.type = previousState.type;
            this.isHintHash = previousState.isHintHash;
            this.isRequireHookHash = previousState.isRequireHookHash;
        }
    }

    @Override
    public Object dynamicSuspendState() {
        RuntimeHash activeState = new RuntimeHash();
        activeState.type = this.type;
        activeState.blessId = this.blessId;
        activeState.byteKeys = this.byteKeys != null ? new HashSet<>(this.byteKeys) : null;
        activeState.elements.putAll(this.elements);
        restoreDynamicState(true);
        return activeState;
    }

    @Override
    public void dynamicResumeState(Object token) {
        dynamicSaveState();
        if (token instanceof RuntimeHash activeState) {
            this.type = activeState.type;
            this.blessId = activeState.blessId;
            this.byteKeys = activeState.byteKeys != null ? new HashSet<>(activeState.byteKeys) : null;
            this.elements.putAll(activeState.elements);
            activeState.elements.clear();
        }
    }

    /**
     * Returns an iterator over the elements of type RuntimeScalar.
     *
     * @return An Iterator<RuntimeScalar> for iterating over the elements.
     */
    public Iterator<RuntimeScalar> iterator() {
        return switch (type) {
            case PLAIN_HASH, AUTOVIVIFY_HASH, READONLY_HASH -> new RuntimeHashIterator();
            case TIED_HASH -> new RuntimeTiedHashIterator();
            default -> throw new IllegalStateException("Unknown hash type: " + type);
        };
    }

    /**
     * Inner class implementing the Iterator interface for iterating over hash elements.
     */
    private class RuntimeHashIterator implements Iterator<RuntimeScalar> {
        private final Iterator<Map.Entry<String, RuntimeScalar>> entryIterator;
        private Map.Entry<String, RuntimeScalar> currentEntry;
        private boolean returnKey;

        /**
         * Constructs a RuntimeHashIterator for iterating over hash elements.
         */
        public RuntimeHashIterator() {
            // Perl's each() iterator remains usable when the current entry is
            // deleted.  Java map iterators are fail-fast, so exposing the live
            // entrySet iterator leaks ConcurrentModificationException into
            // otherwise valid Perl such as:
            //
            //   while (my ($key, $value) = each %hash) { delete $hash{$key} }
            //
            // Snapshot the key/value pairs at iterator creation.  Hash
            // iteration order is intentionally unspecified by Perl, while the
            // returned scalar values must retain their original identity.
            List<Map.Entry<String, RuntimeScalar>> entries = new ArrayList<>(elements.size());
            for (Map.Entry<String, RuntimeScalar> entry : elements.entrySet()) {
                entries.add(new AbstractMap.SimpleImmutableEntry<>(
                        entry.getKey(), entry.getValue()));
            }
            this.entryIterator = entries.iterator();
            this.returnKey = true;
        }

        /**
         * Checks if there are more elements to iterate over.
         *
         * @return True if there are more elements, false otherwise.
         */
        @Override
        public boolean hasNext() {
            return (currentEntry != null && !returnKey) || entryIterator.hasNext();
        }

        /**
         * Retrieves the next element in the iteration.
         *
         * @return The next RuntimeScalar element.
         */
        @Override
        public RuntimeScalar next() {
            if (returnKey) {
                currentEntry = entryIterator.next();
                returnKey = false;
                return createKeyScalar(currentEntry.getKey());
            } else {
                returnKey = true;
                return currentEntry.getValue();
            }
        }

        /**
         * Remove operation is not supported for this iterator.
         *
         * @throws UnsupportedOperationException if called
         */
        @Override
        public void remove() {
            throw new UnsupportedOperationException("Remove not supported");
        }
    }

    /**
     * Inner class implementing the Iterator interface for iterating over tied hash elements.
     * Uses Perl tie methods FIRSTKEY and NEXTKEY for iteration.
     */
    private class RuntimeTiedHashIterator implements Iterator<RuntimeScalar> {
        private RuntimeScalar currentKey;   // last key returned by FIRSTKEY/NEXTKEY (passed to next NEXTKEY)
        private PerlOwnerSlot currentKeyOwnerSlot;
        private RuntimeScalar pendingKey;   // key fetched by hasNext() but not yet consumed by next()
        private boolean returnKey;          // true: next() returns a key; false: next() returns the value
        private boolean started;            // whether FIRSTKEY has been called

        /**
         * Constructs a RuntimeTiedHashIterator for iterating over tied hash elements.
         */
        public RuntimeTiedHashIterator() {
            this.returnKey = true;
            this.started = false;
            this.currentKey = null;
            this.currentKeyOwnerSlot = null;
            this.pendingKey = null;
        }

        /**
         * Checks if there are more elements to iterate over.
         * <p>
         * Lazily calls FIRSTKEY (first time) or NEXTKEY (subsequent times) to fetch
         * the upcoming key. The fetch happens here — not eagerly at the end of the
         * previous next() — so that mutations to the tied hash between each() calls
         * (e.g. {@code delete $h{$k}} during {@code while (each %h)}) are observed
         * by the next NEXTKEY call, matching real Perl's semantics.
         *
         * @return True if there are more elements, false otherwise.
         */
        @Override
        public boolean hasNext() {
            // Mid-pair: a key was returned, value is still pending
            if (!returnKey) {
                return true;
            }

            // Need a fresh key — fetch it lazily if we don't already have one cached
            if (pendingKey == null) {
                if (!started) {
                    pendingKey = TieHash.tiedFirstKey(RuntimeHash.this);
                    started = true;
                } else {
                    try {
                        pendingKey = TieHash.tiedNextKey(RuntimeHash.this, currentKey);
                    } finally {
                        // NEXTKEY consumes the previous key even when the tied
                        // method throws. Release before retaining the replacement.
                        releaseCurrentKey();
                    }
                }
            }

            return pendingKey != null && pendingKey.getDefinedBoolean();
        }

        /**
         * Retrieves the next element in the iteration.
         *
         * @return The next RuntimeScalar element (key or value).
         */
        @Override
        public RuntimeScalar next() {
            if (!hasNext()) {
                throw new NoSuchElementException("No more elements in tied hash iteration");
            }

            if (returnKey) {
                // Return the key and prepare to return its value next
                currentKey = pendingKey;
                currentKeyOwnerSlot = retainIteratorKey(currentKey);
                pendingKey = null;
                returnKey = false;
                return new RuntimeScalar(currentKey);
            } else {
                // Return the value (FETCH happens lazily through the proxy).
                // Do NOT pre-fetch the next key here — that would race with
                // user-visible mutations between each() calls.
                RuntimeScalar value = RuntimeHash.this.get(currentKey);
                returnKey = true;
                return value;
            }
        }

        /**
         * Remove operation is not supported for this iterator.
         *
         * @throws UnsupportedOperationException if called
         */
        @Override
        public void remove() {
            throw new UnsupportedOperationException("Remove not supported for tied hash iterator");
        }

        private PerlOwnerSlot retainIteratorKey(RuntimeScalar key) {
            if (key == null
                    || (key.type & RuntimeScalarType.REFERENCE_BIT) == 0
                    || !(key.value instanceof RuntimeBase base)
                    || base.isPerlDestroyed()) {
                return null;
            }
            PerlOwnerSlot slot = new PerlOwnerSlot(
                    PerlOwnerSlot.Kind.TIED_HASH_ITERATOR_KEY);
            slot.acquireCountedNativeOwner(base, "RuntimeTiedHashIterator retains key");
            return slot;
        }

        private void releaseCurrentKey() {
            PerlOwnerSlot slot = currentKeyOwnerSlot;
            currentKeyOwnerSlot = null;
            currentKey = null;
            releaseIteratorKey(slot);
        }

        private void releaseIteratorKey(PerlOwnerSlot slot) {
            if (slot == null) return;
            slot.releaseNativeOwner();
        }
    }
}
