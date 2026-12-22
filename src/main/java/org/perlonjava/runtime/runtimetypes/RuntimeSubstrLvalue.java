package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.operators.WarnDie;

/**
 * Represents a substring of a RuntimeScalar that can be used as an lvalue (left-hand value).
 * This class allows for modification of a specific portion of a string within a RuntimeScalar.
 */
public class RuntimeSubstrLvalue extends RuntimeBaseProxy {
    /**
     * The starting position of the substring within the parent string.
     */
    private int offset;

    /**
     * The length of the substring.
     */
    private int length;

    /** True when the original two-argument substr extended to string end. */
    private final boolean toEnd;

    /**
     * Flag indicating the substr offset was out of bounds.
     * When true, assignment to this lvalue should die.
     */
    private boolean outOfBounds;

    /**
     * Constructs a new RuntimeSubstrLvalue.
     *
     * @param parent The parent RuntimeScalar containing the original string.
     * @param str    The substring value.
     * @param offset The starting position of the substring within the parent string.
     * @param length The length of the substring.
     */
    public RuntimeSubstrLvalue(RuntimeScalar parent, String str, int offset, int length) {
        this(parent, str, offset, length, false);
    }

    public RuntimeSubstrLvalue(
            RuntimeScalar parent, String str, int offset, int length, boolean toEnd) {
        this(parent, str, offset, length, toEnd, true);
    }

    /**
     * @param observeParent whether the proxy must track later assignments to
     *                      its parent.  A proxy consumed within the expression
     *                      that created it (scalar rvalue context, or the
     *                      internal proxy of four-argument substr) cannot be
     *                      read after the parent changes, unless a reference
     *                      to it is taken; {@link #createReference()} then
     *                      starts observing.
     */
    public RuntimeSubstrLvalue(
            RuntimeScalar parent, String str, int offset, int length, boolean toEnd,
            boolean observeParent) {
        this.lvalue = parent;
        this.offset = offset;
        this.length = length;
        this.toEnd = toEnd;
        this.outOfBounds = false;

        // Preserve BYTE_STRING type from parent so substr() on byte strings stays byte
        this.type = (parent.type == RuntimeScalarType.BYTE_STRING)
                ? RuntimeScalarType.BYTE_STRING : RuntimeScalarType.STRING;
        this.value = str;
        // The substr operation has already fetched a tied parent to build
        // this snapshot.  Reading taint through the parent here would invoke
        // FETCH a second time for the same operation.
        this.tainted = parent.tainted;
        if (observeParent) {
            observingParent = true;
            parent.registerSubstrLvalue(this);
        }
    }

    /** True once this proxy is registered with its parent for refreshes. */
    private boolean observingParent;

    /**
     * {@code \substr(...)} is compiled in scalar context, so its proxy may
     * have been created without observing the parent.  The reference can be
     * read after later parent assignments, so start observing here.
     */
    @Override
    public RuntimeScalar createReference() {
        if (!observingParent && lvalue != null) {
            observingParent = true;
            lvalue.registerSubstrLvalue(this);
        }
        return super.createReference();
    }

    /**
     * The proxy's visible value is the extracted substring, kept current by
     * the parent observer.  RuntimeBaseProxy's default would copy the whole
     * parent string into the proxy before a compound assignment is applied.
     */
    @Override
    public void vivifyLvalue() {
    }

    /**
     * Auto-increment and decrement apply to the substring, then store the
     * result back through {@link #set}.  RuntimeBaseProxy's defaults would
     * modify the whole parent string instead.
     */
    private RuntimeScalar autoModify(int delta, boolean postfix, boolean integer) {
        RuntimeScalar previous = new RuntimeScalar(this);
        RuntimeScalar updated = new RuntimeScalar(this);
        if (integer) {
            updated = delta > 0 ? updated.integerPreAutoIncrement() : updated.integerPreAutoDecrement();
        } else {
            updated = delta > 0 ? updated.preAutoIncrement() : updated.preAutoDecrement();
        }
        set(updated);
        return postfix ? previous : this;
    }

    @Override
    public RuntimeScalar preAutoIncrement() { return autoModify(1, false, false); }

    @Override
    public RuntimeScalar postAutoIncrement() { return autoModify(1, true, false); }

    @Override
    public RuntimeScalar preAutoDecrement() { return autoModify(-1, false, false); }

    @Override
    public RuntimeScalar postAutoDecrement() { return autoModify(-1, true, false); }

    @Override
    public RuntimeScalar integerPreAutoIncrement() { return autoModify(1, false, true); }

    @Override
    public RuntimeScalar integerPostAutoIncrement() { return autoModify(1, true, true); }

    @Override
    public RuntimeScalar integerPreAutoDecrement() { return autoModify(-1, false, true); }

    @Override
    public RuntimeScalar integerPostAutoDecrement() { return autoModify(-1, true, true); }

    /** chop and chomp remove characters from the substring, not the parent. */
    @Override
    public RuntimeScalar chop() {
        RuntimeScalar copy = new RuntimeScalar(this);
        RuntimeScalar removed = copy.chop();
        set(copy);
        return removed;
    }

    @Override
    public RuntimeScalar chomp() {
        RuntimeScalar copy = new RuntimeScalar(this);
        RuntimeScalar removed = copy.chomp();
        set(copy);
        return removed;
    }

    /**
     * Marks this lvalue as out-of-bounds. Assignment will die.
     */
    public RuntimeSubstrLvalue setOutOfBounds() {
        this.outOfBounds = true;
        return this;
    }

    /**
     * Vivification method (currently empty as substrings don't require vivification).
     */
    @Override
    void vivify() {
    }

    /**
     * Sets the value of this substring and updates the parent string accordingly.
     *
     * @param value The new value to set for this substring.
     * @return This RuntimeSubstrLvalue instance.
     * @throws RuntimeException if the substring is outside the bounds of the parent string.
     */
    @Override
    public RuntimeScalar set(RuntimeScalar value) {
        return setInternal(value, null);
    }

    /** Four-argument substr has already stringified its target once. */
    public RuntimeScalar setUsingParentSnapshot(RuntimeScalar value, String parentSnapshot) {
        return setInternal(value, parentSnapshot);
    }

    private RuntimeScalar setInternal(RuntimeScalar value, String parentSnapshot) {
        // Die on assignment if the original substr was out of bounds
        if (outOfBounds) {
            WarnDie.die(new RuntimeScalar("substr outside of string"),
                    RuntimeScalarCache.scalarEmptyString);
            return this;
        }

        // Update the local type and value
        String parentValue = parentSnapshot != null ? parentSnapshot : lvalue.toString();
        String newValue = value.toString();
        this.type = value.type;
        this.value = value.value;
        int strLength = PerlUtfString.codePointCountPerl(parentValue);

        // Calculate the actual offset, handling negative offsets
        int actualOffset = offset < 0 ? strLength + offset : offset;

        // Ensure the offset is within bounds
        if (actualOffset < 0) {
            actualOffset = 0;
        }
        if (actualOffset > strLength) {
            // Perl 5 dies (not just warns) for lvalue substr beyond string length
            WarnDie.die(new RuntimeScalar("substr outside of string"),
                    RuntimeScalarCache.scalarEmptyString);
            return this;
        }

        // Calculate the actual length, handling negative lengths
        int actualLength = toEnd ? strLength - actualOffset : length;
        if (!toEnd && length < 0) {
            actualLength = strLength + length - actualOffset;
        }

        // Ensure the length is within bounds
        if (actualLength < 0) {
            actualLength = 0;
        }
        if (actualOffset + actualLength > strLength) {
            actualLength = strLength - actualOffset;
        }

        StringBuilder updatedValue = new StringBuilder(parentValue);

        // Convert Perl logical offsets to UTF-16 indices for StringBuilder operations
        int startIndex = PerlUtfString.offsetByPerlCodePoints(parentValue, 0, actualOffset);
        int endIndex = PerlUtfString.offsetByPerlCodePoints(parentValue, startIndex, actualLength);

        // Handle the case where the offset is beyond the current string length
        if (actualOffset >= strLength) {
            // append the new value
            updatedValue.append(newValue);
        } else {
            // Replace the substring with the new value
            updatedValue.replace(startIndex, endIndex, newValue);
        }

        // Update the parent RuntimeScalar with the modified string
        RuntimeScalar updated = new RuntimeScalar(updatedValue.toString());
        // Assignment through substr is an in-place mutation.  Perl preserves
        // existing taint on the target and also propagates taint from the
        // replacement value.
        if (GlobalContext.isTaintModeActive()) {
            // The proxy cached its parent's provenance when it was created;
            // consulting the tied parent again here would perform another
            // FETCH for the same lvalue operation.
            updated.tainted = this.tainted || value.isTainted();
        }
        // Preserve BYTE_STRING type: if the parent was a byte string and the replacement
        // doesn't introduce UTF-8 characters, keep the result as BYTE_STRING.
        // In Perl, substr assignment on a byte string with a byte replacement stays bytes.
        if (lvalue.type == RuntimeScalarType.BYTE_STRING &&
                (value.type == RuntimeScalarType.BYTE_STRING ||
                 value.type != RuntimeScalarType.STRING)) {
            updated.type = RuntimeScalarType.BYTE_STRING;
        }
        // This proxy already updates its own cached extent below. Refreshes
        // triggered by RuntimeScalar.set() would read a tied parent again,
        // adding spurious FETCH calls for a single substr assignment.
        if (lvalue instanceof RuntimeSubstrLvalue substrParent) {
            // Nested lvalue substrings must continue propagating writes through
            // the outer proxy to the original scalar.
            substrParent.set(updated);
        } else if (lvalue.type == RuntimeScalarType.TIED_SCALAR) {
            // Avoid refreshing this observer through FETCH after STORE. Perl
            // performs only the single FETCH used to construct the lvalue.
            lvalue.setFromSubstrLvalue(updated);
        } else {
            // Preserve virtual write-back for magical parents such as $#array
            // and lvalue subroutine results.
            lvalue.set(updated);
        }

        // The lvalue's extent follows the replacement.  A later assignment
        // through the same alias replaces the text inserted by this one, not
        // the original number of characters.
        int replacementLength = PerlUtfString.codePointCountPerl(newValue);
        if (this.offset < 0) {
            // Negative-offset aliases stay anchored to the same suffix of the
            // parent.  If the replacement changes width, shift the negative
            // start by the opposite delta so that suffix length remains fixed.
            this.offset += actualLength - replacementLength;
        }
        if (!toEnd && this.length >= 0) {
            this.length = replacementLength;
        }
        this.type = value.type;
        this.value = newValue;
        this.tainted = updated.tainted;

        return this;
    }

    /**
     * Reads through the live alias instead of returning the substring cached
     * when substr() was first called.
     */
    @Override
    public String toString() {
        if (outOfBounds || lvalue == null) {
            return super.toString();
        }
        // Parent mutations refresh this lvalue through its registered
        // observer.  Returning the cached snapshot avoids a second FETCH
        // when the parent is tied and the lvalue is immediately consumed.
        return super.toString();
    }

    void refreshFromParent() {
        if (outOfBounds || lvalue == null) return;
        this.type = lvalue.type == RuntimeScalarType.BYTE_STRING
                ? RuntimeScalarType.BYTE_STRING : RuntimeScalarType.STRING;
        this.value = currentSubstring();
    }

    private String currentSubstring() {

        String parentValue = lvalue.toString();
        int strLength = PerlUtfString.codePointCountPerl(parentValue);
        int actualOffset = offset < 0 ? strLength + offset : offset;
        actualOffset = Math.max(0, Math.min(actualOffset, strLength));

        int actualLength = toEnd
                ? strLength - actualOffset
                : length < 0 ? strLength + length - actualOffset : length;
        actualLength = Math.max(0, Math.min(actualLength, strLength - actualOffset));

        int startIndex = PerlUtfString.offsetByPerlCodePoints(parentValue, 0, actualOffset);
        int endIndex = PerlUtfString.offsetByPerlCodePoints(parentValue, startIndex, actualLength);
        return parentValue.substring(startIndex, endIndex);
    }
}
