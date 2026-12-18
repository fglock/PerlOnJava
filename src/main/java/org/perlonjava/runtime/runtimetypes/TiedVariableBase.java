package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;

/**
 * TiedVariableBase provides a common base class for all tied variable types in Perl.
 * This includes tied scalars ($v), array elements ($a[10]), and hash elements ($h{a}).
 *
 * <p>All tied variables share common behavior:</p>
 * <ul>
 * <li>Delegation of operations to tie handler methods (FETCH, STORE, etc.)</li>
 * <li>Dynamic state management for local() operations</li>
 * <li>Lazy evaluation through vivification</li>
 * <li>Proper cleanup through DESTROY and UNTIE</li>
 * </ul>
 */
public abstract class TiedVariableBase extends RuntimeBaseProxy implements TiedObjectRelease {
    /**
     * The tied object (handler) that implements the tie interface methods.
     */
    protected final RuntimeScalar self;
    /** Owner token separate from the Perl-visible tied object value cell. */
    private final RuntimeScalar selfOwner;

    /**
     * The package name that this variable is tied to.
     */
    protected final String tiedPackage;

    private boolean tiedObjectReleased = false;

    private RuntimeScalar autoIncrement(boolean postfix, boolean integer) {
        RuntimeScalar current = new RuntimeScalar(tiedFetch());
        RuntimeScalar result;
        if (integer) {
            result = postfix ? current.integerPostAutoIncrement()
                    : current.integerPreAutoIncrement();
        } else {
            result = postfix ? current.postAutoIncrement()
                    : current.preAutoIncrement();
        }
        tiedStore(current);
        this.type = current.type;
        this.value = current.value;
        this.blessId = current.blessId;
        return result;
    }

    @Override
    public RuntimeScalar preAutoIncrement() {
        return autoIncrement(false, false);
    }

    @Override
    public RuntimeScalar postAutoIncrement() {
        return autoIncrement(true, false);
    }

    @Override
    public RuntimeScalar integerPreAutoIncrement() {
        return autoIncrement(false, true);
    }

    @Override
    public RuntimeScalar integerPostAutoIncrement() {
        return autoIncrement(true, true);
    }

    /**
     * Creates a new TiedVariableBase instance.
     *
     * @param tiedObject  the blessed object that handles tie operations
     * @param tiedPackage the package name this variable is tied to
     */
    public TiedVariableBase(RuntimeScalar tiedObject, String tiedPackage) {
        super();
        this.self = tiedObject;
        this.selfOwner = RuntimeScalar.retainTiedHandlerValue(tiedObject);
        this.tiedPackage = tiedPackage;

    }

    /**
     * Calls a tie method on the tied object.
     *
     * @param method the method name to call
     * @param args   additional arguments to pass to the method
     * @return the result of the method call
     */
    protected RuntimeScalar tieCall(String method, RuntimeBase... args) {
        // Call the Perl method
        RuntimeList result = RuntimeCode.call(
                self,
                new RuntimeScalar(method),
                null,
                new RuntimeArray(args),
                RuntimeContextType.SCALAR
        );
        rejectEscapedControlFlow(result);
        return result.getFirst();
    }

    /** Magic methods cannot transfer control into their caller's lexical scope. */
    public static void rejectEscapedControlFlow(RuntimeList result) {
        if (result instanceof RuntimeControlFlowList flow) {
            // The marker already records the source location inside the magic
            // method. Preserve it verbatim instead of having the exception
            // constructor append the caller's location a second time.
            String message = flow.marker.buildErrorMessage();
            if (!message.endsWith(".")) message += ".";
            throw new PerlDieException(new RuntimeScalar(message + "\n"));
        }
    }

    /**
     * Calls a tie method if it exists in the tied object's class hierarchy.
     * Used for optional methods like DESTROY and UNTIE.
     *
     * @param methodName the method name to call
     * @return the result of the method call, or undef if method doesn't exist
     */
    protected RuntimeScalar tieCallIfExists(String methodName) {
        // Check if method exists in the class hierarchy
        RuntimeScalar method = InheritanceResolver.findMethodInHierarchy(methodName, tiedPackage, null, 0);
        if (method == null) {
            // Method doesn't exist, return undef
            return RuntimeScalarCache.scalarUndef;
        }
        // Ignore AUTOLOAD fallback — tie special methods (UNTIE, DESTROY) are
        // "if exists" only; they should not trigger AUTOLOAD dispatch.
        if (method.value instanceof RuntimeCode rc && rc.autoloadVariableName != null) {
            return RuntimeScalarCache.scalarUndef;
        }

        // Method exists, call it
        RuntimeList result = RuntimeCode.apply(method, new RuntimeArray(self), RuntimeContextType.SCALAR);
        rejectEscapedControlFlow(result);
        return result.getFirst();
    }

    /**
     * Vivifies the variable by fetching its current value from the tied object.
     * This ensures the proxy has the most up-to-date value.
     */
    @Override
    void vivify() {
        RuntimeScalar fetchedValue = tiedFetch();
        this.type = fetchedValue.type;
        this.value = fetchedValue.value;
        this.blessId = fetchedValue.blessId;
    }

    /**
     * Sets the value by calling STORE on the tied object.
     *
     * @param value The new value to set.
     * @return The result of the STORE operation.
     */
    @Override
    public RuntimeScalar set(RuntimeScalar value) {
        return this.tiedStore(value);
    }

    // Common delegated operations that require vivification

    @Override
    public RuntimeScalar defined() {
        vivify();
        return super.defined();
    }

    @Override
    public boolean getDefinedBoolean() {
        vivify();
        return super.getDefinedBoolean();
    }

    @Override
    public int getInt() {
        vivify();
        return super.getInt();
    }

    @Override
    public double getDouble() {
        vivify();
        return super.getDouble();
    }

    @Override
    public RuntimeScalar getNumber() {
        vivify();
        return super.getNumber();
    }

    @Override
    public String toString() {
        vivify();
        return super.toString();
    }

    @Override
    public boolean getBoolean() {
        vivify();
        return super.getBoolean();
    }

    @Override
    public RuntimeScalar scalar() {
        vivify();
        return this;
    }

    @Override
    public boolean isString() {
        vivify();
        return super.isString();
    }

    /**
     * Creates a copy of the current value after vivification.
     *
     * @return a new RuntimeScalar with the current value
     */
    public RuntimeScalar fetch() {
        vivify();
        return new RuntimeScalar(this);
    }

    // Array and scalar addition operations

    @Override
    public void addToArray(RuntimeArray array) {
        vivify();
        super.addToArray(array);
    }

    @Override
    public RuntimeScalar addToScalar(RuntimeScalar v) {
        vivify();
        return super.addToScalar(v);
    }

    /** Storage kept alive by an escaping magic lvalue; this is a borrowed reference. */
    RuntimeScalar storageOwnerReference() {
        return self;
    }

    public RuntimeScalar getSelf() {
        return self;
    }

    public String getTiedPackage() {
        return tiedPackage;
    }

    /**
     * Releases the tie wrapper's strong reference to the tied object.
     * Decrements refCount and triggers DESTROY if it reaches 0.
     * Called by untie() after UNTIE has been dispatched.
     */
    public void releaseTiedObject() {
        if (tiedObjectReleased) return;
        tiedObjectReleased = true;
        // Array/hash element proxy entries delegate to their parent tied
        // container and intentionally have no handler of their own.
        RuntimeScalar.releaseTiedHandlerValue(selfOwner);
    }
}
