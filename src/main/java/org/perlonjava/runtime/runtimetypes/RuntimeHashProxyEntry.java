package org.perlonjava.runtime.runtimetypes;

import java.util.Stack;

/**
 * RuntimeHashProxyEntry acts as a proxy for accessing elements within a RuntimeHash.
 * It provides a mechanism to lazily initialize (vivify) elements in the hash
 * when they are accessed.
 */
public class RuntimeHashProxyEntry extends RuntimeBaseProxy {
    record SavedHashElement(RuntimeScalar value, PerlOwnerSlot aliasOwner) {}

    private static Stack<SavedHashElement> dynamicStateStack() {
        return PerlRuntime.current().executionState().hashProxyStates;
    }

    // Reference to the parent RuntimeHash
    private final RuntimeHash parent;
    // Key associated with this proxy in the parent hash
    private final String key;
    // Whether the key was originally a BYTE_STRING (for preserving key type in keys())
    private final boolean byteKey;

    /**
     * Constructs a RuntimeHashProxyEntry for a given key in the specified parent hash.
     *
     * @param parent the parent RuntimeHash containing the elements
     * @param key    the key in the hash for which this proxy is created
     */
    public RuntimeHashProxyEntry(RuntimeHash parent, String key) {
        this(parent, key, false);
    }

    /** D-W6.18: package-global flag propagation. */
    public RuntimeHash getParent() {
        return parent;
    }

    /** Element key, used for diagnostics that name the element. */
    String getKey() {
        return key;
    }

    @Override
    RuntimeBase argumentAliasContainer() {
        return parent;
    }

    @Override
    boolean hasLivePerlValueOwner() {
        return lvalue != null && parent.containsElementCellIdentity(lvalue);
    }

    @Override
    boolean hasLivePerlValueOwner(boolean requirePersistentParent) {
        return hasLivePerlValueOwner()
                && (requirePersistentParent
                    ? parent.hasPersistentPerlStrongOwnerIdentity()
                    : parent.hasCurrentPerlStorageOwner());
    }

    /**
     * Constructs a RuntimeHashProxyEntry with key type tracking.
     *
     * @param parent  the parent RuntimeHash containing the elements
     * @param key     the key in the hash for which this proxy is created
     * @param byteKey true if the key was from a BYTE_STRING scalar
     */
    public RuntimeHashProxyEntry(RuntimeHash parent, String key, boolean byteKey) {
        super();
        this.parent = parent;
        this.key = key;
        this.byteKey = byteKey;
        // Note: this.type is RuntimeScalarType.UNDEF
    }

    /**
     * Pre-initializes the lvalue pointer. Used by {@code RuntimeHash.getForLocal()}
     * when the key already exists in the hash, so that {@code dynamicSaveState()}
     * correctly sees the existing value rather than treating it as a new key.
     */
    void initLvalue(RuntimeScalar existing) {
        this.lvalue = existing;
        this.type = existing.type;
        this.value = existing.value;
    }

    /**
     * Creates a reference to the underlying lvalue, vivifying it first.
     * In Perl, \$hash{key} auto-vivifies the hash entry so that the reference
     * points to the actual hash element, not a temporary.
     */
    @Override
    public RuntimeScalar createReference() {
        vivify();
        return lvalue.createReference();
    }

    @Override
    public RuntimeScalar createReferenceNoVivify() {
        RuntimeScalar reference = new RuntimeScalar();
        reference.type = RuntimeScalarType.REFERENCE;
        reference.value = this;
        return reference;
    }

    @Override
    public boolean hasLvalue() {
        return lvalue != null || parent.elements.containsKey(key);
    }


    /**
     * Vivifies (initializes) the element in the parent hash if it does not exist.
     * If the element associated with the key is not present, it creates a new
     * RuntimeScalar and assigns it to the key in the parent hash.
     */
    void vivify() {
        if (lvalue == null) {
            // Check if the key is not present in the hash
            if (!parent.elements.containsKey(key)) {
                // Add a new RuntimeScalar for the key
                // If parent is a RuntimeStash, create a RuntimeStashEntry
                if (parent instanceof RuntimeStash stash) {
                    parent.put(key, new RuntimeStashEntry(stash.namespace + key, false));
                } else {
                    parent.put(key, new RuntimeScalar());
                }
                // Track the key's byte/UTF-8 type
                parent.markKeyByte(key, byteKey);
            }
            // Retrieve the element associated with the key
            lvalue = parent.elements.get(key);
            parent.markPackageRootedValue(lvalue);
        }
    }

    @Override
    RuntimeScalar posStorage() {
        if (lvalue == null) {
            lvalue = parent.elements.get(key);
        }
        return lvalue == null ? this : lvalue.posStorage();
    }

    @Override
    public RuntimeArray setArrayOfAlias(RuntimeArray array) {
        if (lvalue == null) {
            lvalue = parent.elements.get(key);
        }
        return lvalue == null ? super.setArrayOfAlias(array) : lvalue.setArrayOfAlias(array);
    }

    @Override
    public String toString() {
        if (lvalue == null) {
            lvalue = parent.elements.get(key);
        }
        return lvalue == null ? super.toString() : lvalue.toString();
    }

    @Override
    public RuntimeScalar set(RuntimeScalar value) {
        parent.validateRequireHookAssignment(key, value);
        if (parent.threadShared) {
            SharedPerlStorage.validateStoredValue(value);
            SharedPerlStorage.publishBlessing(value);
        }
        RuntimeScalar result = super.set(value);
        parent.markKeyByte(key, byteKey);
        return result;
    }

    /** Replace this hash slot with the scalar referenced by a refaliasing RHS. */
    public RuntimeScalar aliasToReference(RuntimeScalar reference) {
        if (parent.threadShared) SharedPerlStorage.validateStoredValue(reference);
        RuntimeScalar referent = reference.refAliasScalarReference();
        parent.aliasScalarCell(key, referent);
        parent.markKeyByte(key, byteKey);
        parent.markPackageRootedValue(referent);
        this.lvalue = referent;
        this.type = referent.type;
        this.value = referent.value;
        return referent;
    }

    /** Replace this hash slot with an array or hash reference from an aggregate refalias. */
    public RuntimeScalar aliasToAggregateReference(RuntimeScalar reference) {
        if (parent.threadShared) SharedPerlStorage.validateStoredValue(reference);
        parent.elements.put(key, reference);
        parent.markKeyByte(key, byteKey);
        parent.markPackageRootedValue(reference);
        this.lvalue = reference;
        this.type = reference.type;
        this.value = reference.value;
        return reference;
    }

    /**
     * Saves the current state of the RuntimeScalar instance.
     *
     * <p>This method creates a snapshot of the current type and value of the scalar,
     * and pushes it onto a static stack for later restoration.
     */
    @Override
    public void dynamicSaveState() {
        if (this.lvalue == null) {
            dynamicStateStack().push(null);
            vivify();
        } else {
            // Preserve the actual hash slot, not merely its value. Refaliasing
            // can make the slot's scalar identity observable after local() unwinds.
            PerlOwnerSlot savedAliasOwner = null;
            if (parent.ownsHashAliasCell(key, this.lvalue)) {
                savedAliasOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.HASH_ALIAS_CELL);
                savedAliasOwner.acquireHashAliasCellIdentity(this.lvalue, parent);
            }
            dynamicStateStack().push(new SavedHashElement(this.lvalue, savedAliasOwner));
            // The localized value needs a distinct mutable slot. Clearing the
            // saved slot would also clear the object that must be reinstalled
            // at scope exit, losing ordinary `local $hash{key}` values.
            RuntimeScalar localized = new RuntimeScalar();
            parent.elements.put(key, localized);
            // %ENV wraps slots on insertion.  Re-fetch the installed element
            // so subsequent assignment updates that wrapper rather than the
            // detached temporary scalar passed to put().
            this.lvalue = parent.elements.get(key);
            parent.markPackageRootedValue(this.lvalue);
            this.type = RuntimeScalarType.UNDEF;
            this.value = null;
            this.blessId = 0;
        }
    }

    /**
     * Restores the most recently saved state of the RuntimeScalar instance.
     *
     * <p>This method pops the most recent state from the static stack and restores
     * the type and value to the current scalar. If no state is saved, it does nothing.
     */
    @Override
    public void dynamicRestoreState() {
        Stack<SavedHashElement> dynamicStateStack = dynamicStateStack();
        if (!dynamicStateStack.isEmpty()) {
            // Pop the most recent saved state from the stack
            SavedHashElement savedState = dynamicStateStack.pop();
            RuntimeScalar previousState = savedState == null ? null : savedState.value();
            if (previousState == null) {
                // Key didn't exist before — remove it from the parent hash.
                // Re-fetch from parent in case hash was reassigned (setFromList clears elements).
                RuntimeScalar currentSlot = parent.elements.get(key);
                boolean currentWasAlias = parent.ownsHashAliasCell(key, currentSlot);
                RuntimeScalar current = parent.elements.remove(key);
                if (current != null) {
                    // The key was created only inside the localized scope.
                    // Removing its temporary scalar must also retire any
                    // anonymous IO holder acquired by assignments to it.
                    // Hint hashes already queue full slot cleanup in their
                    // map's remove hook.
                    if (!currentWasAlias && !parent.isHintHash) {
                        // Release the exact counted slot owner. Directly
                        // decrementing the referent here left refCountOwned and
                        // the HASH_ELEMENT identity active when another scalar
                        // still owned the referent, so the removed slot could
                        // appear live during a later final release.
                        releaseLocalizedValue(current);
                    }
                }
                this.lvalue = null;
                this.type = RuntimeScalarType.UNDEF;
                this.value = null;
            } else {
                // A temporary local alias may have replaced the map entry.
                // Reinstall the saved slot so its original scalar identity
                // remains observable after the dynamic scope unwinds.
                RuntimeScalar currentSlot = parent.elements.get(key);
                boolean displacedWasAlias = parent.ownsHashAliasCell(key, currentSlot);
                boolean savedAliasCell = savedState.aliasOwner() != null;
                RuntimeScalar displaced = savedAliasCell
                        ? parent.aliasScalarCell(key, previousState)
                        : parent.elements.put(key, previousState);
                parent.markPackageRootedValue(previousState);
                this.lvalue = previousState;
                this.type = this.lvalue.type;
                this.value = this.lvalue.value;
                this.blessId = this.lvalue.blessId;

                // The localized slot can hold a closure that is no longer
                // reachable after the saved hash entry is restored. Release
                // it only after restoration, so a DESTROY method observes the
                // restored dynamic value (notably a restored %SIG handler).
                if (!savedAliasCell && !displacedWasAlias
                        && displaced != null && displaced != previousState) {
                    // Replacing a localized element has the same ownership
                    // effect as deleting a hash element.  In particular, a
                    // CODE slot can be the last counted owner of a closure;
                    // deferDecrementIfTracked then releases its captures when
                    // the closure's reference count reaches zero.
                    releaseLocalizedValue(displaced);
                }
            }
            if (savedState != null && savedState.aliasOwner() != null) {
                savedState.aliasOwner().release();
            }
        }
    }

    /** Release only this localized entry's value and cleanup it creates. */
    private static void releaseLocalizedValue(RuntimeScalar value) {
        // A full flush can drain a pending RETURN_VALUE created just before
        // this dynamic scope restores, destroying a value still being returned.
        MortalList.pushScopeMark();
        try {
            MortalList.deferDecrementIfTracked(value);
            MortalList.deferIoOwnerRelease(value);
        } finally {
            MortalList.popScopeMarkAndFlush();
        }
    }

    /**
     * Detach a localized hash element while a regex callback frame is held by
     * the matcher. The ordinary save/restore stack remembers the outer value;
     * this token separately carries the active localized value to the next
     * callback on the same successful path.
     */
    @Override
    public Object dynamicSuspendState() {
        RuntimeScalar active = parent.elements.get(key);
        RuntimeScalar token = active == null ? null : new RuntimeScalar(active);
        dynamicRestoreState();
        return token;
    }

    /** Reinstall a localized hash element detached by dynamicSuspendState(). */
    @Override
    public void dynamicResumeState(Object token) {
        dynamicSaveState();
        if (token instanceof RuntimeScalar active) {
            active.addToScalar(this);
        }
    }
}
