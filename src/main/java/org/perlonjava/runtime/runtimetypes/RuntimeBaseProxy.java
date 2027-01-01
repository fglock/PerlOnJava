package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.operators.ReferenceOperators;

/**
 * An abstract class that serves as a proxy for a RuntimeScalar object.
 * It provides methods to manipulate and access the underlying scalar value.
 * The class ensures that the underlying scalar is properly initialized
 * before any operations are performed on it.
 * <p>
 * Note: The value is created with the value `undef`.
 */
public abstract class RuntimeBaseProxy extends RuntimeScalar {

    @Override
    public boolean isLvalueScalar() {
        return true;
    }

    // The underlying scalar value that this proxy represents.
    RuntimeScalar lvalue;

    /** Whether this proxy already denotes an existing aggregate element. */
    public boolean hasLvalue() {
        return lvalue != null;
    }

    /** Whether this proxy still denotes a Perl-owned value slot. */
    boolean hasLivePerlValueOwner() {
        return true;
    }

    /** Whether the value slot is backed by a parent with the requested lifetime. */
    boolean hasLivePerlValueOwner(boolean requirePersistentParent) {
        return hasLivePerlValueOwner();
    }

    /**
     * Resolves the backing slot without applying its scalar dereference magic.
     * Callers such as tied()/untie() need the slot itself, not a FETCH result.
     */
    public RuntimeScalar resolveLvalue() {
        vivify();
        return lvalue;
    }

    /** Aggregate whose element this lvalue aliases, if it is an aggregate slot. */
    RuntimeBase argumentAliasContainer() {
        return lvalue == null ? null : lvalue.getContainerOwner();
    }

    /** Acquire any magic owner that an active argument alias must retain. */
    RuntimeScalar retainArgumentAliasHandlerOwner() {
        return null;
    }

    /**
     * "Blesses" a Perl reference into an object by associating it with a class name.
     * This method is used to convert a Perl reference into an object of a specified class.
     *
     * @param runtimeBaseProxy The RuntimeBaseProxy object to bless.
     * @param className        A RuntimeScalar representing the name of the class to bless the reference into.
     * @return A RuntimeScalar representing the blessed object.
     */
    public static RuntimeScalar bless(RuntimeBaseProxy runtimeBaseProxy, RuntimeScalar className) {
        runtimeBaseProxy.vivify();
        RuntimeScalar ret = ReferenceOperators.bless(runtimeBaseProxy.lvalue, className);
        runtimeBaseProxy.type = runtimeBaseProxy.lvalue.type;
        runtimeBaseProxy.value = runtimeBaseProxy.lvalue.value;
        return ret;
    }

    /**
     * Ensures that the underlying scalar value is initialized.
     * This method must be implemented by subclasses to provide
     * the specific initialization logic.
     */
    abstract void vivify();

    /**
     * Vivifies this proxy as an lvalue. Creates the actual entry in the parent
     * hash/array, matching Perl 5's behavior where hash element access in lvalue
     * context (e.g., $h{key} ||= expr) creates the entry before the condition check.
     */
    @Override
    public void vivifyLvalue() {
        vivify();
        // Sync proxy state with the underlying lvalue
        if (lvalue != null) {
            this.type = lvalue.type;
            this.value = lvalue.value;
            this.firstClassRegexScalar = lvalue.firstClassRegexScalar;
        }
    }

    /**
     * Sets the value of the underlying scalar.
     *
     * @param value The new value to set.
     * @return The updated underlying scalar.
     */
    @Override
    public RuntimeScalar set(RuntimeScalar value) {
        vivify(); // Ensure the scalar is initialized.
        boolean globalHashEntry = this instanceof RuntimeHashProxyEntry hpe
                && hpe.getParent() != null
                && hpe.getParent().isGlobalPackageHash;
        if (globalHashEntry) {
            lvalue.isPackageGlobalRoot = true;
        }
        this.lvalue.set(value);
        this.type = lvalue.type;
        this.value = lvalue.value;
        this.firstClassRegexScalar = lvalue.firstClassRegexScalar;
        this.firstClassRegexValue = lvalue.firstClassRegexValue;
        // D-W6.18: propagate package-global metadata flag.
        // If this proxy is for an element of a package-global hash,
        // mark the stored value's referent as storedInPackageGlobal
        // so final-release cleanup can recognize it across transient
        // selective-count zeros (replaces the class-name heuristic).
        if (globalHashEntry && lvalue.value instanceof RuntimeBase rb) {
            rb.storedInPackageGlobal = true;
        }
        return lvalue;
    }

    @Override
    public RuntimeScalar set(String value) {
        return set(new RuntimeScalar(value));
    }

    @Override
    public RuntimeScalar set(long value) {
        return set(new RuntimeScalar(value));
    }

    @Override
    public RuntimeScalar set(int value) {
        return set(new RuntimeScalar(value));
    }

    @Override
    public RuntimeScalar set(boolean value) {
        return set(new RuntimeScalar(value));
    }

    @Override
    public RuntimeHash hashDeref() {
        vivify();  // Ensure the scalar exists in parent hash
        RuntimeHash result = lvalue.hashDeref();  // Delegate to the actual scalar
        // Update proxy's type and value to match lvalue after vivification
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    @Override
    public RuntimeArray arrayDeref() {
        if (this instanceof RuntimeHashProxyEntry && !hasLvalue()) {
            // Reading a missing hash element as an array returns an empty
            // list in Perl. Leave the hash slot absent; lvalue operations
            // complete the placeholder through AutovivificationArray.vivify.
            RuntimeArray array = AutovivificationArray.createAutovivifiedArray(this);
            array.strictAutovivify = false;
            return array;
        }
        vivify();  // Ensure the scalar exists in parent hash
        RuntimeArray result = lvalue.arrayDeref();  // Delegate to the actual scalar
        // Update proxy's type and value to match lvalue after vivification
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    @Override
    public RuntimeScalar scalarDeref() {
        if (this instanceof RuntimeScalarReadOnly || this instanceof ScalarSpecialVariable) {
            return super.scalarDeref();
        }
        vivify();
        RuntimeScalar result = lvalue.scalarDeref();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    @Override
    public RuntimeScalar scalarDerefRvalue() {
        if (this instanceof RuntimeScalarReadOnly || this instanceof ScalarSpecialVariable) {
            return super.scalarDerefRvalue();
        }
        if (!hasLvalue()) {
            throw new PerlCompilerException("Can't use an undefined value as a SCALAR reference");
        }
        return lvalue.scalarDerefRvalue();
    }

    @Override
    public RuntimeScalar scalarDerefNonStrict(String packageName) {
        if (this instanceof RuntimeScalarReadOnly || this instanceof ScalarSpecialVariable) {
            return super.scalarDerefNonStrict(packageName);
        }
        if (!hasLvalue()) {
            return new AutovivificationScalar(this);
        }
        RuntimeScalar result = lvalue.scalarDerefNonStrict(packageName);
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    /**
     * Lazy scalar dereference proxy for {@code undef} or unvivified container slots
     * under {@code no strict 'refs'}. Reads observe {@code undef} without mutating
     * the parent slot; lvalue writes vivify the parent chain into SCALAR references.
     */
    static final class AutovivificationScalar extends RuntimeBaseProxy {
        private final RuntimeScalar parentScalar;

        AutovivificationScalar(RuntimeScalar parentScalar) {
            this.parentScalar = parentScalar;
            this.type = RuntimeScalarType.UNDEF;
            this.value = null;
        }

        @Override
        void vivify() {
            if (lvalue == null) {
                if (parentScalar instanceof RuntimeBaseProxy proxy) {
                    proxy.vivify();
                    lvalue = proxy.lvalue.vivifyScalarDeref();
                    proxy.type = proxy.lvalue.type;
                    proxy.value = proxy.lvalue.value;
                } else {
                    lvalue = parentScalar.vivifyScalarDeref();
                }
                this.type = lvalue.type;
                this.value = lvalue.value;
            }
        }

        @Override
        public RuntimeScalar createReference() {
            vivify();
            return lvalue.createReference();
        }
    }

    @Override
    public RuntimeArray arrayDerefNonStrict(String packageName) {
        if (this instanceof RuntimeHashProxyEntry && !hasLvalue()) {
            RuntimeArray array = AutovivificationArray.createAutovivifiedArray(this);
            array.strictAutovivify = false;
            return array;
        }
        vivify();  // Ensure the scalar exists in parent hash/array
        RuntimeArray result = lvalue.arrayDerefNonStrict(packageName);  // Delegate to the actual scalar
        // Update proxy's type and value to match lvalue after vivification
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    @Override
    public RuntimeHash hashDerefNonStrict(String packageName) {
        vivify();  // Ensure the scalar exists in parent hash/array
        RuntimeHash result = lvalue.hashDerefNonStrict(packageName);  // Delegate to the actual scalar
        // Update proxy's type and value to match lvalue after vivification
        this.type = lvalue.type;
        this.value = lvalue.value;
        return result;
    }

    /**
     * Undefines the underlying scalar value.
     *
     * @return The updated underlying scalar after undefining.
     */
    public RuntimeScalar undefine() {
        vivify();
        if (this instanceof RuntimeHashProxyEntry hpe
                && hpe.getParent() != null
                && hpe.getParent().isGlobalPackageHash) {
            lvalue.isPackageGlobalRoot = true;
        }
        RuntimeScalar ret = lvalue.undefine();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Removes the last character from the underlying scalar value.
     *
     * @return The updated underlying scalar after chopping.
     */
    public RuntimeScalar chop() {
        vivify();
        RuntimeScalar ret = lvalue.chop();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Removes the trailing newline from the underlying scalar value.
     *
     * @return The updated underlying scalar after chomp.
     */
    public RuntimeScalar chomp() {
        vivify();
        RuntimeScalar ret = lvalue.chomp();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Retrieves a value from a hash using the given index.
     * Implements `$v->{key}`
     *
     * @param index The index to use for retrieval.
     * @return The value retrieved from the hash.
     */
    @Override
    public RuntimeScalar hashDerefGet(RuntimeScalar index) {
        vivify();
        RuntimeScalar ret = lvalue.hashDerefGet(index);
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Retrieves a value from an array using the given index.
     * Implements `$v->[key]`
     *
     * @param index The index to use for retrieval.
     * @return The value retrieved from the array.
     */
    @Override
    public RuntimeScalar arrayDerefGet(RuntimeScalar index) {
        // Don't vivify read-only scalars (like constants from constant subroutines)
        // This matches Perl's behavior where FILE1->[0] returns undef without error
        // If lvalue is null and this is read-only, just return undef
        if (lvalue == null && this instanceof RuntimeScalarReadOnly) {
            return RuntimeScalarCache.scalarUndef;
        }
        vivify();
        RuntimeScalar ret = lvalue.arrayDerefGet(index);
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    // Method to implement `exists $v->{key}`
    @Override
    public RuntimeScalar hashDerefExists(RuntimeScalar index) {
        vivify();
        RuntimeScalar ret = lvalue.hashDerefExists(index);
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    // Non-strict versions (allow symbolic references)
    // Note: We don't call vivify() here because for symbolic references (STRING/BYTE_STRING),
    // we're not modifying the scalar - we're just using its string value to look up a global variable.
    // For RuntimeScalarReadOnly (immutable scalars like string literals), lvalue is null and we can't vivify.
    // Instead, we call the method directly on 'this' which will handle symbolic references correctly.
    public RuntimeScalar hashDerefGetNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            // For read-only scalars, call the method on 'this' directly
            // This will use the RuntimeScalar implementation which handles symbolic references
            return super.hashDerefGetNonStrict(index, currentPackage);
        }
        return lvalue.hashDerefGetNonStrict(index, currentPackage);
    }

    public RuntimeScalar hashDerefDeleteNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            return super.hashDerefDeleteNonStrict(index, currentPackage);
        }
        return lvalue.hashDerefDeleteNonStrict(index, currentPackage);
    }

    public RuntimeScalar hashDerefExistsNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            return super.hashDerefExistsNonStrict(index, currentPackage);
        }
        return lvalue.hashDerefExistsNonStrict(index, currentPackage);
    }

    public RuntimeScalar arrayDerefGetNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            return super.arrayDerefGetNonStrict(index, currentPackage);
        }
        return lvalue.arrayDerefGetNonStrict(index, currentPackage);
    }

    public RuntimeScalar arrayDerefDeleteNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            return super.arrayDerefDeleteNonStrict(index, currentPackage);
        }
        return lvalue.arrayDerefDeleteNonStrict(index, currentPackage);
    }

    public RuntimeScalar arrayDerefExistsNonStrict(RuntimeScalar index, String currentPackage) {
        if (lvalue == null) {
            return super.arrayDerefExistsNonStrict(index, currentPackage);
        }
        return lvalue.arrayDerefExistsNonStrict(index, currentPackage);
    }

    /**
     * Performs a pre-increment operation on the underlying scalar.
     *
     * @return The updated underlying scalar after pre-increment.
     */
    @Override
    public RuntimeScalar preAutoIncrement() {
        vivify();
        RuntimeScalar ret = lvalue.preAutoIncrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Performs a post-increment operation on the underlying scalar.
     *
     * @return The updated underlying scalar after post-increment.
     */
    public RuntimeScalar postAutoIncrement() {
        vivify();
        RuntimeScalar ret = lvalue.postAutoIncrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Performs a pre-increment while lexical {@code use integer} is active.
     * The proxy must update its backing aggregate slot, just like the normal
     * auto-increment path, rather than mutating only the transient proxy.
     */
    @Override
    public RuntimeScalar integerPreAutoIncrement() {
        vivify();
        RuntimeScalar ret = lvalue.integerPreAutoIncrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /** Performs a postfix increment while lexical {@code use integer} is active. */
    @Override
    public RuntimeScalar integerPostAutoIncrement() {
        vivify();
        RuntimeScalar ret = lvalue.integerPostAutoIncrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Performs a pre-decrement operation on the underlying scalar.
     *
     * @return The updated underlying scalar after pre-decrement.
     */
    @Override
    public RuntimeScalar preAutoDecrement() {
        vivify();
        RuntimeScalar ret = lvalue.preAutoDecrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /**
     * Performs a post-decrement operation on the underlying scalar.
     *
     * @return The updated underlying scalar after post-decrement.
     */
    public RuntimeScalar postAutoDecrement() {
        vivify();
        RuntimeScalar ret = lvalue.postAutoDecrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /** Performs a pre-decrement while lexical {@code use integer} is active. */
    @Override
    public RuntimeScalar integerPreAutoDecrement() {
        vivify();
        RuntimeScalar ret = lvalue.integerPreAutoDecrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    /** Performs a postfix decrement while lexical {@code use integer} is active. */
    @Override
    public RuntimeScalar integerPostAutoDecrement() {
        vivify();
        RuntimeScalar ret = lvalue.integerPostAutoDecrement();
        this.type = lvalue.type;
        this.value = lvalue.value;
        return ret;
    }

    public void setBlessId(int blessId) {
        // Don't vivify when blessing - we're not modifying the underlying value,
        // just setting the blessId on the lvalue itself
        super.setBlessId(blessId);
    }
}
