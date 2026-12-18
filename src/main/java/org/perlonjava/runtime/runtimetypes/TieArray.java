package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;

import java.util.ArrayList;

/**
 * TieArray provides support for Perl's tie mechanism for array variables.
 *
 * <p>When an array is tied, all operations are delegated to methods in the tie handler object.
 * This class extends ArrayList so it can be stored in RuntimeArray's elements field.
 * Example usage:
 * <pre>{@code
 * tie @array, 'MyClass';          # Creates handler via TIEARRAY
 * $array[0] = 42;                 # Calls STORE
 * my $val = $array[0];            # Calls FETCH
 * push @array, 1, 2, 3;           # Calls PUSH
 * my $elem = pop @array;          # Calls POP
 * shift @array;                   # Calls SHIFT
 * unshift @array, 1, 2;           # Calls UNSHIFT
 * splice @array, 0, 1, 'x';       # Calls SPLICE
 * delete $array[0];               # Calls DELETE
 * exists $array[0];               # Calls EXISTS
 * my $size = @array;              # Calls FETCHSIZE
 * $#array = 10;                   # Calls STORESIZE
 * @array = ();                    # Calls CLEAR
 * untie @array;                   # Calls UNTIE (if exists)
 * # DESTROY called when handler goes out of scope
 * }</pre>
 * </p>
 *
 * @see RuntimeArray
 */
public class TieArray extends ArrayList<RuntimeScalar> implements TiedObjectRelease {

    /**
     * The tied object (handler) that implements the tie interface methods.
     */
    private final RuntimeScalar self;
    /** Ledger edge retaining the handler while {@link #self} remains its Perl value cell. */
    private final RuntimeScalar selfOwner;

    /**
     * The package name that this array is tied to.
     */
    private final String tiedPackage;

    /**
     * The original value of the array before it was tied.
     */
    private final RuntimeArray previousValue;

    private final RuntimeArray parent;

    private boolean tiedObjectReleased = false;

    /**
     * Creates a new TieArray instance.
     *
     * @param tiedPackage   the package name this array is tied to
     * @param previousValue the value of the array before it was tied
     * @param self          the blessed object returned by TIEARRAY
     */
    public TieArray(String tiedPackage, RuntimeArray previousValue, RuntimeScalar self, RuntimeArray parent) {
        this.tiedPackage = tiedPackage;
        this.previousValue = previousValue;
        this.self = self;
        this.selfOwner = RuntimeScalar.retainTiedHandlerValue(self);
        this.parent = parent;

    }

    /**
     * Helper method to call methods on the tied object.
     */
    private static RuntimeList tieCall(RuntimeArray array, String method, RuntimeBase... args) {
        return tieCall((TieArray) array.elements, method, RuntimeContextType.SCALAR, args);
    }

    private static RuntimeList tieCall(RuntimeArray array, String method, int ctx, RuntimeBase... args) {
        return tieCall((TieArray) array.elements, method, ctx, args);
    }

    private static RuntimeList tieCall(
            TieArray tieArray, String method, RuntimeBase... args) {
        return tieCall(tieArray, method, RuntimeContextType.SCALAR, args);
    }

    private static RuntimeList tieCall(
            TieArray tieArray, String method, int ctx, RuntimeBase... args) {
        RuntimeScalar self = tieArray.getSelf();

        // Call the Perl method
        return RuntimeCode.call(
                self,
                new RuntimeScalar(method),
                null,
                new RuntimeArray(args),
                ctx
        );
    }

    /**
     * Calls a tie method if it exists in the tied object's class hierarchy.
     * Used by tiedDestroy() and tiedUntie() for optional methods.
     */
    private static RuntimeScalar tieCallIfExists(RuntimeArray array, String methodName) {
        TieArray tieArray = (TieArray) array.elements;
        RuntimeScalar self = tieArray.getSelf();
        String className = tieArray.getTiedPackage();

        // Check if method exists in the class hierarchy
        RuntimeScalar method = InheritanceResolver.findMethodInHierarchy(methodName, className, null, 0);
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
        return RuntimeCode.apply(method, new RuntimeArray(self), RuntimeContextType.SCALAR).getFirst();
    }

    /**
     * Fetches an element from a tied array by index (delegates to FETCH).
     */
    public static RuntimeScalar tiedFetch(RuntimeArray array, RuntimeScalar index) {
        return tieCall(array, "FETCH", index).getFirst();
    }

    /** Fetch through the tie magic captured by an element alias before untie. */
    public static RuntimeScalar tiedFetch(TieArray tieArray, RuntimeScalar index) {
        return tieCall(tieArray, "FETCH", index).getFirst();
    }

    /**
     * Stores an element into a tied array (delegates to STORE).
     */
    public static RuntimeScalar tiedStore(RuntimeArray array, RuntimeScalar index, RuntimeScalar value) {
        array.clearTiedLocalSizeOverride();
        return tieCall(array, "STORE", index, value).getFirst();
    }

    /** Store through the tie magic captured by an element alias before untie. */
    public static RuntimeScalar tiedStore(
            TieArray tieArray, RuntimeScalar index, RuntimeScalar value) {
        return tieCall(tieArray, "STORE", index, value).getFirst();
    }

    /**
     * Gets the size of a tied array (delegates to FETCHSIZE).
     */
    public static RuntimeScalar tiedFetchSize(RuntimeArray array) {
        RuntimeScalar size = tieCall(array, "FETCHSIZE").getFirst();
        if (size.getInt() < 0) {
            throw new PerlCompilerException("FETCHSIZE returned a negative value");
        }
        return size;
    }

    /**
     * Sets the size of a tied array (delegates to STORESIZE).
     */
    public static RuntimeScalar tiedStoreSize(RuntimeArray array, RuntimeScalar size) {
        array.clearTiedLocalSizeOverride();
        return tieCall(array, "STORESIZE", size).getFirst();
    }

    public static boolean tiedHasMethod(RuntimeArray array, String methodName) {
        TieArray tieArray = (TieArray) array.elements;
        return InheritanceResolver.findMethodInHierarchy(methodName, tieArray.getTiedPackage(), null, 0) != null;
    }

    /**
     * Extends a tied array to a specified size (delegates to EXTEND).
     */
    public static RuntimeScalar tiedExtend(RuntimeArray array, RuntimeScalar size) {
        return tieCall(array, "EXTEND", size).getFirst();
    }

    /**
     * Checks if an index exists in a tied array (delegates to EXISTS).
     */
    public static RuntimeScalar tiedExists(RuntimeArray array, RuntimeScalar index) {
        // EXISTS is optional for tied arrays. Perl treats every index as
        // present when the tie class does not provide the method.
        if (!tiedHasMethod(array, "EXISTS")) return RuntimeScalarCache.scalarTrue;
        return tieCall(array, "EXISTS", index).getFirst();
    }

    /**
     * Deletes an element from a tied array (delegates to DELETE).
     */
    public static RuntimeScalar tiedDelete(RuntimeArray array, RuntimeScalar index) {
        array.clearTiedLocalSizeOverride();
        return tieCall(array, "DELETE", index).getFirst();
    }

    /**
     * Clears all elements from a tied array (delegates to CLEAR).
     */
    public static RuntimeScalar tiedClear(RuntimeArray array) {
        return tieCall(array, "CLEAR").getFirst();
    }

    /**
     * Pushes elements onto the end of a tied array (delegates to PUSH).
     *
     * <p>In Perl, the return value of PUSH is ignored by av.c; the new array
     * size is computed via FETCHSIZE. We follow the same convention so that
     * tie classes (like Tie::File) whose PUSH returns nothing still produce
     * the expected new length.
     */
    public static RuntimeScalar tiedPush(RuntimeArray array, RuntimeBase elements) {
        tieCall(array, "PUSH", elements);
        return tiedFetchSize(array);
    }

    /**
     * Pops an element from the end of a tied array (delegates to POP).
     */
    public static RuntimeScalar tiedPop(RuntimeArray array) {
        return tieCall(array, "POP").getFirst();
    }

    /**
     * Shifts an element from the beginning of a tied array (delegates to SHIFT).
     */
    public static RuntimeScalar tiedShift(RuntimeArray array) {
        return tieCall(array, "SHIFT").getFirst();
    }

    /**
     * Unshifts elements onto the beginning of a tied array (delegates to UNSHIFT).
     *
     * <p>As with PUSH, Perl's av.c ignores the method's return value and
     * reports the new array size via FETCHSIZE.
     */
    public static RuntimeScalar tiedUnshift(RuntimeArray array, RuntimeBase elements) {
        tieCall(array, "UNSHIFT", elements);
        return tiedFetchSize(array);
    }

    /**
     * Performs a splice operation on a tied array (delegates to SPLICE).
     *
     * @param ctx caller context - SPLICE is one of the few tie methods whose
     *            behaviour differs between list and scalar context.
     */
    public static RuntimeList tiedSplice(RuntimeArray array, RuntimeList list, int ctx) {
        return tieCall(array, "SPLICE", ctx, list).getList();
    }

    /**
     * Backwards-compat overload assuming list context.
     */
    public static RuntimeList tiedSplice(RuntimeArray array, RuntimeList list) {
        return tiedSplice(array, list, RuntimeContextType.LIST);
    }

    /**
     * Called when a tied array goes out of scope (delegates to DESTROY if exists).
     */
    public static RuntimeScalar tiedDestroy(RuntimeArray array) {
        return tieCallIfExists(array, "DESTROY").getFirst();
    }

    /**
     * Unties an array variable (delegates to UNTIE if exists).
     */
    public static RuntimeScalar tiedUntie(RuntimeArray array) {
        return tieCallIfExists(array, "UNTIE").getFirst();
    }

    public RuntimeArray getPreviousValue() {
        return previousValue;
    }

    public RuntimeScalar getSelf() {
        return self;
    }

    public String getTiedPackage() {
        return tiedPackage;
    }

    /**
     * Returns true when the tied package opts out of negative-index
     * normalization by setting <code>$Package::NEGATIVE_INDICES</code> to a
     * true value. In that case the Perl core passes negative subscripts to
     * FETCH/STORE/EXISTS/DELETE unchanged; the handler is responsible for
     * translating them itself (see perltie).
     */
    public static boolean negativeIndicesAllowed(RuntimeArray array) {
        if (array.type != RuntimeArray.TIED_ARRAY) return false;
        TieArray tieArray = (TieArray) array.elements;
        String pkg = tieArray.getTiedPackage();
        if (pkg == null) return false;
        String key = pkg + "::NEGATIVE_INDICES";
        if (!GlobalVariable.existsGlobalVariable(key)) return false;
        return GlobalVariable.getGlobalVariable(key).getBoolean();
    }

    public int size() {
        return tiedFetchSize(parent).getInt();
    }

    /** Returns the locally stored slots without invoking tied FETCHSIZE. */
    int rawStorageSize() {
        return super.size();
    }

    /** Returns a locally stored slot without invoking tied FETCH. */
    RuntimeScalar rawStorageGet(int index) {
        return super.get(index);
    }

    public RuntimeScalar get(int i) {
        return parent.get(i);
    }

    /**
     * Releases the tie wrapper's strong reference to the tied object.
     * Decrements refCount and triggers DESTROY if it reaches 0.
     */
    public void releaseTiedObject() {
        if (tiedObjectReleased) return;
        tiedObjectReleased = true;
        RuntimeScalar.releaseTiedHandlerValue(selfOwner);
    }
}
