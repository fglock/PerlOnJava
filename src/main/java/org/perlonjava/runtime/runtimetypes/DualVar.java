package org.perlonjava.runtime.runtimetypes;

/**
 * DualVar represents a Perl scalar that has both numeric and string values.
 * It returns the numeric value in numeric context and string value in string context.
 * {@code numericResult} marks the string-preserving form of an arithmetic result, which
 * Perl reports as a plain number rather than as a scalar with a string payload.
 */
public record DualVar(RuntimeScalar numericValue, RuntimeScalar stringValue, boolean numericResult) {

    public DualVar(RuntimeScalar numericValue, RuntimeScalar stringValue) {
        this(numericValue, stringValue, false);
    }

    @Override
    public String toString() {
        return stringValue.toString();
    }
}