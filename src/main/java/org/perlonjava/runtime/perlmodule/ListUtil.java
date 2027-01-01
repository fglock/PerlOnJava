package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.ListOperators;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;

import java.math.BigDecimal;
import java.util.*;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeCode.getCallerArgs;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

// Note: List::Util functions like reduce, pairmap, etc. use $a and $b in the
// caller's package, not main::. This matches Perl 5's XS implementation.

/**
 * List::Util module implementation for PerlOnJava.
 * <p>
 * Copyright (c) 1997-2009 Graham Barr <gbarr@pobox.com>. All rights reserved.
 * This program is free software; you can redistribute it and/or
 * modify it under the same terms as Perl itself.
 * <p>
 * Maintained since 2013 by Paul Evans <leonerd@leonerd.org.uk>
 */
public class ListUtil extends PerlModuleBase {

    private enum UniqnumSpecialValue {
        NAN,
        POSITIVE_INFINITY,
        NEGATIVE_INFINITY
    }

    /**
     * Constructor for ListUtil module.
     */
    public ListUtil() {
        super("List::Util", true); // true for auto-export
    }

    /**
     * Initializes the List::Util module by registering methods and exports.
     */
    public static void initialize() {
        ListUtil listUtil = new ListUtil();
        // Set $VERSION so CPAN.pm can detect our bundled version
        GlobalVariable.getGlobalVariable("List::Util::VERSION").set(new RuntimeScalar("1.70"));
        // Scalar-List-Utils ships List::Util and Sub::Util from the same XS
        // library. The native bootstrap publishes both sets of entry points,
        // but loading List::Util alone does not mark Sub/Util.pm in %INC.
        // Preserve that distinction so a later require still consults @INC.
        SubUtil.initialize(false);
        try {
            // List reduction functions
            listUtil.registerMethod("reduce", "reduce", "&@");
            listUtil.registerMethod("reductions", "reductions", "&@");
            listUtil.registerMethod("any", "any", "&@");
            listUtil.registerMethod("all", "all", "&@");
            listUtil.registerMethod("none", "none", "&@");
            listUtil.registerMethod("notall", "notall", "&@");
            listUtil.registerMethod("first", "first", "&@");

            // Min/max functions
            listUtil.registerMethod("min", "min", "@");
            listUtil.registerMethod("max", "max", "@");
            listUtil.registerMethod("minstr", "minstr", "@");
            listUtil.registerMethod("maxstr", "maxstr", "@");

            // Arithmetic functions
            listUtil.registerMethod("sum", "sum", "@");
            listUtil.registerMethod("sum0", "sum0", "@");
            listUtil.registerMethod("product", "product", "@");

            // List manipulation
            listUtil.registerMethod("shuffle", "shuffle", "@");
            listUtil.registerMethod("sample", "sample", "$@");
            listUtil.registerMethod("uniq", "uniq", "@");
            listUtil.registerMethod("uniqint", "uniqint", "@");
            listUtil.registerMethod("uniqnum", "uniqnum", "@");
            listUtil.registerMethod("uniqstr", "uniqstr", "@");
            listUtil.registerMethod("head", "head", "$@");
            listUtil.registerMethod("tail", "tail", "$@");

            // Pair functions
            listUtil.registerMethod("pairs", "pairs", "@");
            listUtil.registerMethod("unpairs", "unpairs", "@");
            listUtil.registerMethod("pairkeys", "pairkeys", "@");
            listUtil.registerMethod("pairvalues", "pairvalues", "@");
            listUtil.registerMethod("pairmap", "pairmap", "&@");
            listUtil.registerMethod("pairgrep", "pairgrep", "&@");
            listUtil.registerMethod("pairfirst", "pairfirst", "&@");

            // Zip/mesh functions (take arrayrefs, no prototype)
            listUtil.registerMethod("zip", "zip", null);
            listUtil.registerMethod("zip_shortest", "zip_shortest", null);
            listUtil.registerMethod("zip_longest", "zip", null);       // alias for zip
            listUtil.registerMethod("mesh", "mesh", null);
            listUtil.registerMethod("mesh_shortest", "mesh_shortest", null);
            listUtil.registerMethod("mesh_longest", "mesh", null);     // alias for mesh
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing List::Util method: " + e.getMessage());
        }
    }

    /**
     * Helper method to create a RuntimeList from a subset of RuntimeArray elements.
     */
    private static RuntimeList createSubList(RuntimeArray args, int startIndex) {
        RuntimeList result = new RuntimeList();
        for (int i = startIndex; i < args.size(); i++) {
            result.add(args.get(i));
        }
        return result;
    }

    /**
     * Validates that a scalar is a CODE reference pointing to a defined
     * subroutine. Used by reduce/first/any/all/none/notall and pair* functions
     * to produce error messages matching Perl 5's List::Util XS behaviour:
     *   "Not a subroutine reference"
     *   "Undefined subroutine in &lt;funcName&gt;"
     */
    /**
     * Check whether a thrown exception represents an "Undefined subroutine ..."
     * error, possibly wrapped by ListOperators in a plain RuntimeException.
     */
    private static boolean isUndefinedSubError(Throwable e) {
        while (e != null) {
            String msg = e.getMessage();
            if (msg != null && msg.startsWith("Undefined subroutine ")) {
                return true;
            }
            if (e.getCause() == e) break;
            e = e.getCause();
        }
        return false;
    }

    private static void validateCodeRef(RuntimeScalar codeRef, String funcName) {
        RuntimeScalar deref = codeRef;
        if (deref != null && deref.type == RuntimeScalarType.READONLY_SCALAR) {
            deref = (RuntimeScalar) deref.value;
        }
        if (deref == null || deref.type != RuntimeScalarType.CODE
                || !(deref.value instanceof RuntimeCode)) {
            throw new PerlCompilerException("Not a subroutine reference");
        }
        RuntimeCode code = (RuntimeCode) deref.value;
        if (!code.getDefinedBoolean()) {
            throw new PerlCompilerException("Undefined subroutine in " + funcName);
        }
    }

    /**
     * Invokes the code block, translating "Undefined subroutine ... called"
     * errors thrown from stub subs into the List::Util-specific
     * "Undefined subroutine in &lt;funcName&gt;" message.
     */
    private static RuntimeList applyBlock(RuntimeScalar codeRef, RuntimeArray filterArgs,
                                          int callContext, String funcName) {
        try {
            return RuntimeCode.apply(codeRef, filterArgs, callContext);
        } catch (PerlCompilerException e) {
            String msg = e.getMessage();
            if (msg != null && msg.startsWith("Undefined subroutine ")) {
                throw new PerlCompilerException("Undefined subroutine in " + funcName);
            }
            throw e;
        }
    }

    private static void releaseEphemeralCaptures(RuntimeScalar codeRef) {
        ListOperators.releaseEphemeralCaptures(codeRef);
    }

    /**
     * Gets the package name from a code ref for $a/$b variable resolution.
     * In Perl 5, reduce/pairmap/etc. use $a and $b in the caller's package,
     * not main::. The code ref carries the package it was compiled in.
     */
    private static String getCodeRefPackage(RuntimeScalar codeRef) {
        if (codeRef.value instanceof RuntimeCode code && code.packageName != null && !code.packageName.isEmpty()) {
            return code.packageName;
        }
        // Fallback: use caller() to determine the calling package
        RuntimeList callerInfo = RuntimeCode.caller(
            new RuntimeList(RuntimeScalarCache.getScalarInt(0)),
            RuntimeContextType.LIST
        );
        if (callerInfo.size() > 0) {
            String pkg = callerInfo.elements.get(0).toString();
            if (pkg != null && !pkg.isEmpty()) {
                return pkg;
            }
        }
        return "main";
    }

    /**
     * Reduces a list by calling a block multiple times.
     */
    public static RuntimeList reduce(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarUndef.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "reduce");
        RuntimeList values = createSubList(args, 1);

        if (values.size() == 0) {
            releaseEphemeralCaptures(codeRef);
            return scalarUndef.getList();
        }
        if (values.size() == 1) {
            releaseEphemeralCaptures(codeRef);
            return values.elements.get(0).scalar().getList();
        }

        String callerPkg = getCodeRefPackage(codeRef);
        RuntimeScalar varA = getGlobalVariable(callerPkg + "::a");
        RuntimeScalar varB = getGlobalVariable(callerPkg + "::b");
        RuntimeScalar saveA = varA.clone();
        RuntimeScalar saveB = varB.clone();

        try {
            // Get caller's @_ so $_[0], $_[1] etc. are accessible in the block
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();
            
            RuntimeScalar accumulator = values.elements.get(0).scalar().clone();

            for (int i = 1; i < values.size(); i++) {
                varA.set(accumulator);
                varB.set(values.elements.get(i).scalar());

                RuntimeList result = applyBlock(codeRef, filterArgs, RuntimeContextType.SCALAR, "reduce");
                accumulator = result.getFirst();
            }

            // Clone to prevent the finally block from corrupting the result.
            // If the code block returns $a or $b directly, accumulator may alias
            // the same RuntimeScalar object as varA/varB. The finally block then
            // restores varA/varB to their saved values, which would overwrite
            // accumulator's value.
            return accumulator.clone().getList();
        } finally {
            varA.set(saveA);
            varB.set(saveB);
            releaseEphemeralCaptures(codeRef);
        }
    }

    /**
     * Similar to reduce but returns intermediate values.
     */
    public static RuntimeList reductions(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return new RuntimeList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "reductions");
        RuntimeList values = createSubList(args, 1);
        RuntimeArray results = new RuntimeArray();

        if (values.size() == 0) {
            releaseEphemeralCaptures(codeRef);
            return results.getList();
        }

        String callerPkg = getCodeRefPackage(codeRef);
        RuntimeScalar varA = getGlobalVariable(callerPkg + "::a");
        RuntimeScalar varB = getGlobalVariable(callerPkg + "::b");
        RuntimeScalar saveA = varA.clone();
        RuntimeScalar saveB = varB.clone();

        try {
            // Get caller's @_ so $_[0], $_[1] etc. are accessible in the block
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();
            
            RuntimeScalar accumulator = values.elements.get(0).scalar().clone();
            results.push(accumulator.clone());

            for (int i = 1; i < values.size(); i++) {
                varA.set(accumulator);
                varB.set(values.elements.get(i).scalar());

                RuntimeList result = applyBlock(codeRef, filterArgs, RuntimeContextType.SCALAR, "reductions");
                accumulator = result.getFirst();
                results.push(accumulator.clone());
            }

            return results.getList();
        } finally {
            varA.set(saveA);
            varB.set(saveB);
            releaseEphemeralCaptures(codeRef);
        }
    }

    /**
     * Returns true if any element makes the block return true.
     */
    public static RuntimeList any(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarFalse.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "any");
        RuntimeList values = createSubList(args, 1);
        try {
            return ListOperators.any(values, codeRef, getCallerArgs(), ctx);
        } catch (RuntimeException e) {
            if (isUndefinedSubError(e)) {
                throw new PerlCompilerException("Undefined subroutine in any");
            }
            throw e;
        }
    }

    /**
     * Returns true if all elements make the block return true.
     */
    public static RuntimeList all(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarTrue.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "all");
        RuntimeList values = createSubList(args, 1);
        try {
            return ListOperators.all(values, codeRef, getCallerArgs(), ctx);
        } catch (RuntimeException e) {
            if (isUndefinedSubError(e)) {
                throw new PerlCompilerException("Undefined subroutine in all");
            }
            throw e;
        }
    }

    /**
     * Returns true if no elements make the block return true.
     */
    public static RuntimeList none(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarTrue.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "none");
        RuntimeList values = createSubList(args, 1);
        RuntimeList result;
        try {
            result = ListOperators.any(values, codeRef, getCallerArgs(), ctx);
        } catch (RuntimeException e) {
            if (isUndefinedSubError(e)) {
                throw new PerlCompilerException("Undefined subroutine in none");
            }
            throw e;
        }
        return result.getFirst().getBoolean() ? scalarFalse.getList() : scalarTrue.getList();
    }

    /**
     * Returns true if not all elements make the block return true.
     */
    public static RuntimeList notall(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarFalse.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "notall");
        RuntimeList values = createSubList(args, 1);
        RuntimeList result;
        try {
            result = ListOperators.all(values, codeRef, getCallerArgs(), ctx);
        } catch (RuntimeException e) {
            if (isUndefinedSubError(e)) {
                throw new PerlCompilerException("Undefined subroutine in notall");
            }
            throw e;
        }
        return result.getFirst().getBoolean() ? scalarFalse.getList() : scalarTrue.getList();
    }

    /**
     * Returns the first element where the block returns true.
     */
    public static RuntimeList first(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return scalarUndef.getList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "first");
        RuntimeList values = createSubList(args, 1);
        RuntimeScalar saveValue = getGlobalVariable("main::_");

        try {
            // Get caller's @_ so $_[0], $_[1] etc. are accessible in the block
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();
            
            for (RuntimeBase element : values.elements) {
                RuntimeScalar scalar = element.scalar();
                GlobalVariable.aliasGlobalVariable("main::_", scalar);

                RuntimeList result = applyBlock(codeRef, filterArgs, RuntimeContextType.SCALAR, "first");
                if (result.getFirst().getBoolean()) {
                    return scalar.getList();
                }
            }
            return scalarUndef.getList();
        } finally {
            GlobalVariable.aliasGlobalVariable("main::_", saveValue);
            releaseEphemeralCaptures(codeRef);
        }
    }

    /**
     * Returns the minimum numerical value.
     */
    public static RuntimeList min(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarUndef.getList();
        }

        RuntimeScalar min = args.get(0);
        for (int i = 1; i < args.size(); i++) {
            RuntimeScalar current = args.get(i);
            if (current.getDouble() < min.getDouble()) {
                min = current;
            }
        }
        return min.getList();
    }

    /**
     * Returns the maximum numerical value.
     */
    public static RuntimeList max(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarUndef.getList();
        }

        RuntimeScalar max = args.get(0);
        for (int i = 1; i < args.size(); i++) {
            RuntimeScalar current = args.get(i);
            if (current.getDouble() > max.getDouble()) {
                max = current;
            }
        }
        return max.getList();
    }

    /**
     * Returns the minimum string value.
     */
    public static RuntimeList minstr(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarUndef.getList();
        }

        RuntimeScalar min = args.get(0);
        for (int i = 1; i < args.size(); i++) {
            RuntimeScalar current = args.get(i);
            if (current.toString().compareTo(min.toString()) < 0) {
                min = current;
            }
        }
        return min.getList();
    }

    /**
     * Returns the maximum string value.
     */
    public static RuntimeList maxstr(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarUndef.getList();
        }

        RuntimeScalar max = args.get(0);
        for (int i = 1; i < args.size(); i++) {
            RuntimeScalar current = args.get(i);
            if (current.toString().compareTo(max.toString()) > 0) {
                max = current;
            }
        }
        return max.getList();
    }

    /**
     * Returns the sum of all elements.
     */
    public static RuntimeList sum(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarUndef.getList();
        }

        double sum = 0;
        for (RuntimeScalar arg : args.elements) {
            sum += arg.getDouble();
        }
        return new RuntimeScalar(sum).getList();
    }

    /**
     * Returns the sum of all elements, or 0 if empty.
     */
    public static RuntimeList sum0(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarZero.getList();
        }
        return sum(args, ctx);
    }

    /**
     * Returns the product of all elements.
     */
    public static RuntimeList product(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarOne.getList();
        }

        double product = 1;
        for (RuntimeScalar arg : args.elements) {
            product *= arg.getDouble();
        }
        return new RuntimeScalar(product).getList();
    }

    /**
     * Returns values in random order.
     */
    public static RuntimeList shuffle(RuntimeArray args, int ctx) {
        RuntimeArray shuffled = new RuntimeArray(args.elements);
        shuffleScalars(shuffled.elements);
        return shuffled.getList();
    }

    private static void shuffleScalars(List<RuntimeScalar> elements) {
        RuntimeScalar randSub = getGlobalVariable("List::Util::RAND");
        boolean useCustomRand = randSub != null && randSub.type == RuntimeScalarType.CODE;
        for (int i = elements.size(); i > 1; i--) {
            int j;
            if (useCustomRand) {
                RuntimeScalar r = RuntimeCode.apply(randSub, new RuntimeArray(), RuntimeContextType.SCALAR).scalar();
                j = (int) (r.getDouble() * i);
                if (j < 0) j = 0;
                if (j >= i) j = i - 1;
            } else {
                j = org.perlonjava.runtime.operators.Random.rand(new RuntimeScalar(i)).getInt();
            }
            Collections.swap(elements, i - 1, j);
        }
    }

    /**
     * Randomly select the given number of elements.
     */
    public static RuntimeList sample(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            return new RuntimeList();
        }

        int count = args.get(0).getInt();
        RuntimeList values = createSubList(args, 1);

        if (count >= values.size()) {
            RuntimeArray shuffleArgs = new RuntimeArray();
            for (RuntimeBase element : values.elements) {
                shuffleArgs.push(element.scalar());
            }
            return shuffle(shuffleArgs, ctx);
        }

        RuntimeArray result = new RuntimeArray();
        List<RuntimeScalar> shuffled = new ArrayList<>();
        for (RuntimeBase element : values.elements) {
            shuffled.add(element.scalar());
        }
        shuffleScalars(shuffled);

        for (int i = 0; i < count; i++) {
            result.push(shuffled.get(i));
        }

        return result.getList();
    }

    /**
     * Remove duplicate values. The undef value is distinct from the empty
     * string; multiple undefs are treated as duplicates of each other.
     */
    public static RuntimeList uniq(RuntimeArray args, int ctx) {
        Set<String> seen = new LinkedHashSet<>();
        boolean seenUndef = false;
        RuntimeArray result = new RuntimeArray();
        for (RuntimeScalar arg : args.elements) {
            if (arg == null || arg.type == RuntimeScalarType.UNDEF) {
                if (!seenUndef) {
                    seenUndef = true;
                    result.push(new RuntimeScalar());
                }
            } else {
                String value = arg.toString();
                if (seen.add(value)) {
                    result.push(arg);
                }
            }
        }
        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(result.size()).getList() : result.getList();
    }

    /**
     * Remove duplicate values using integer comparison. Coerces undef to 0
     * (with uninitialized-value warning) and returns integers.
     */
    public static RuntimeList uniqint(RuntimeArray args, int ctx) {
        Set<Long> seen = new LinkedHashSet<>();
        RuntimeArray result = new RuntimeArray();

        for (RuntimeScalar arg : args.elements) {
            long value;
            if (arg == null || arg.type == RuntimeScalarType.UNDEF) {
                org.perlonjava.runtime.operators.WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value in subroutine entry"),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
                value = 0L;
            } else {
                value = arg.getLong();
            }
            if (seen.add(value)) {
                result.push(new RuntimeScalar(value));
            }
        }

        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(result.size()).getList() : result.getList();
    }

    /**
     * Remove duplicate values using numerical comparison. Warns on undef.
     */
    public static RuntimeList uniqnum(RuntimeArray args, int ctx) {
        Set<Object> seen = new LinkedHashSet<>();
        RuntimeArray result = new RuntimeArray();

        for (RuntimeScalar arg : args.elements) {
            Object key;
            RuntimeScalar output = arg;
            if (arg == null || arg.type == RuntimeScalarType.UNDEF) {
                org.perlonjava.runtime.operators.WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value in subroutine entry"),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
                key = BigDecimal.ZERO;
                output = new RuntimeScalar(0);
            } else {
                RuntimeScalar number = arg.getNumber("uniqnum");
                if (number.type == RuntimeScalarType.INTEGER) {
                    key = new BigDecimal(number.getBigint());
                } else {
                    double value = number.getDouble();
                    if (Double.isNaN(value)) {
                        key = UniqnumSpecialValue.NAN;
                    } else if (value == Double.POSITIVE_INFINITY) {
                        key = UniqnumSpecialValue.POSITIVE_INFINITY;
                    } else if (value == Double.NEGATIVE_INFINITY) {
                        key = UniqnumSpecialValue.NEGATIVE_INFINITY;
                    } else {
                        // BigDecimal normalizes finite NVs against exact IV/UV
                        // values without collapsing adjacent large integers.
                        key = new BigDecimal(value).stripTrailingZeros();
                    }
                }
            }
            if (seen.add(key)) {
                result.push(output);
            }
        }

        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(result.size()).getList() : result.getList();
    }

    /**
     * Remove duplicate values using string comparison. Warns on undef
     * (coerces undef to empty string for comparison).
     */
    public static RuntimeList uniqstr(RuntimeArray args, int ctx) {
        Set<String> seen = new LinkedHashSet<>();
        RuntimeArray result = new RuntimeArray();

        for (RuntimeScalar arg : args.elements) {
            String value;
            if (arg == null || arg.type == RuntimeScalarType.UNDEF) {
                org.perlonjava.runtime.operators.WarnDie.warnWithCategory(
                    new RuntimeScalar("Use of uninitialized value in subroutine entry"),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
                value = "";
            } else {
                value = arg.toString();
            }
            if (seen.add(value)) {
                result.push(new RuntimeScalar(value));
            }
        }

        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(result.size()).getList() : result.getList();
    }

    /**
     * Returns the first elements from a list.
     */
    public static RuntimeList head(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new PerlCompilerException("Not enough arguments for List::Util::head");
        }

        int size = args.get(0).getInt();
        RuntimeList values = createSubList(args, 1);

        if (size < 0) {
            size = Math.max(0, values.size() + size);
        }

        RuntimeArray result = new RuntimeArray();
        for (int i = 0; i < Math.min(size, values.size()); i++) {
            result.push(values.elements.get(i).scalar());
        }

        return result.getList();
    }

    /**
     * Returns the last elements from a list.
     */
    public static RuntimeList tail(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new PerlCompilerException("Not enough arguments for List::Util::tail");
        }

        int size = args.get(0).getInt();
        RuntimeList values = createSubList(args, 1);

        RuntimeArray result = new RuntimeArray();
        int start;

        if (size < 0) {
            start = Math.abs(size);
        } else {
            start = Math.max(0, values.size() - size);
        }

        for (int i = start; i < values.size(); i++) {
            result.push(values.elements.get(i).scalar());
        }

        return result.getList();
    }

    /**
     * Returns a list of array references from pairs.
     * Since List::Util 1.39, pairs are blessed into List::Util::_Pair so
     * they provide ->key / ->value / ->TO_JSON methods.
     */
    public static RuntimeList pairs(RuntimeArray args, int ctx) {
        RuntimeList result = new RuntimeList();
        RuntimeScalar pairClass = new RuntimeScalar("List::Util::_Pair");

        for (int i = 0; i < args.size(); i += 2) {
            RuntimeArray pair = new RuntimeArray();
            pair.push(args.get(i));
            if (i + 1 < args.size()) {
                pair.push(args.get(i + 1));
            } else {
                pair.push(scalarUndef);
            }
            RuntimeScalar pairRef = pair.createAnonymousReference();
            org.perlonjava.runtime.operators.ReferenceOperators.bless(pairRef, pairClass);
            result.add(pairRef);
        }

        return result;
    }

    /**
     * Flattens pairs back to a list.
     */
    public static RuntimeList unpairs(RuntimeArray args, int ctx) {
        RuntimeList result = new RuntimeList();

        for (RuntimeScalar pairRef : args.elements) {
            if (pairRef.type == RuntimeScalarType.ARRAYREFERENCE) {
                RuntimeArray pair = (RuntimeArray) pairRef.value;
                // Always emit exactly two values (key, value), padding with undef
                // when the input arrayref has fewer than two elements.
                result.add(pair.size() >= 1 ? pair.get(0) : scalarUndef);
                result.add(pair.size() >= 2 ? pair.get(1) : scalarUndef);
            }
        }

        return result;
    }

    /**
     * Returns the first values of each pair (keys).
     */
    public static RuntimeList pairkeys(RuntimeArray args, int ctx) {
        RuntimeList result = new RuntimeList();

        for (int i = 0; i < args.size(); i += 2) {
            result.add(args.get(i));
        }

        return result;
    }

    /**
     * Returns the second values of each pair (values).
     */
    public static RuntimeList pairvalues(RuntimeArray args, int ctx) {
        RuntimeList result = new RuntimeList();

        for (int i = 1; i < args.size(); i += 2) {
            result.add(args.get(i));
        }

        return result;
    }

    /**
     * Maps over pairs with a block. Aliases $a and $b in the caller's
     * package to the source elements (matching Perl 5 XS semantics).
     */
    public static RuntimeList pairmap(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return new RuntimeList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "pairmap");
        RuntimeList kvlist = createSubList(args, 1);

        String callerPkg = getCodeRefPackage(codeRef);
        String aName = callerPkg + "::a";
        String bName = callerPkg + "::b";
        RuntimeScalar saveA = getGlobalVariable(aName);
        RuntimeScalar saveB = getGlobalVariable(bName);

        // Warn on odd-sized list (matches Perl 5 behaviour)
        if ((kvlist.size() & 1) == 1) {
            org.perlonjava.runtime.operators.WarnDie.warn(
                new RuntimeScalar("Odd number of elements in pairmap at "),
                scalarUndef);
        }

        RuntimeArray result = new RuntimeArray();

        try {
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            for (int i = 0; i < kvlist.size(); i += 2) {
                GlobalVariable.aliasGlobalVariable(aName, kvlist.elements.get(i).scalar());
                RuntimeScalar bVal = i + 1 < kvlist.size()
                        ? kvlist.elements.get(i + 1).scalar()
                        : new RuntimeScalar();
                GlobalVariable.aliasGlobalVariable(bName, bVal);

                RuntimeList blockResult = applyBlock(codeRef, filterArgs, RuntimeContextType.LIST, "pairmap");
                blockResult.addToArray(result);
            }
        } finally {
            GlobalVariable.aliasGlobalVariable(aName, saveA);
            GlobalVariable.aliasGlobalVariable(bName, saveB);
            releaseEphemeralCaptures(codeRef);
        }

        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(result.size()).getList() : result.getList();
    }

    /**
     * Filters pairs with a block. Aliases $a and $b to the source elements.
     */
    public static RuntimeList pairgrep(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return new RuntimeList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "pairgrep");
        RuntimeList kvlist = createSubList(args, 1);

        String callerPkg = getCodeRefPackage(codeRef);
        String aName = callerPkg + "::a";
        String bName = callerPkg + "::b";
        RuntimeScalar saveA = getGlobalVariable(aName);
        RuntimeScalar saveB = getGlobalVariable(bName);

        if ((kvlist.size() & 1) == 1) {
            org.perlonjava.runtime.operators.WarnDie.warn(
                new RuntimeScalar("Odd number of elements in pairgrep at "),
                scalarUndef);
        }

        RuntimeArray result = new RuntimeArray();
        int pairs = 0;

        try {
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            for (int i = 0; i < kvlist.size(); i += 2) {
                RuntimeScalar aVal = kvlist.elements.get(i).scalar();
                RuntimeScalar bVal = i + 1 < kvlist.size()
                        ? kvlist.elements.get(i + 1).scalar()
                        : new RuntimeScalar();
                GlobalVariable.aliasGlobalVariable(aName, aVal);
                GlobalVariable.aliasGlobalVariable(bName, bVal);

                RuntimeList blockResult = applyBlock(codeRef, filterArgs, RuntimeContextType.SCALAR, "pairgrep");
                if (blockResult.getFirst().getBoolean()) {
                    result.push(aVal);
                    result.push(bVal);
                    pairs++;
                }
            }
        } finally {
            GlobalVariable.aliasGlobalVariable(aName, saveA);
            GlobalVariable.aliasGlobalVariable(bName, saveB);
            releaseEphemeralCaptures(codeRef);
        }

        return ctx == RuntimeContextType.SCALAR ?
                new RuntimeScalar(pairs).getList() : result.getList();
    }

    /**
     * Returns the first pair where the block returns true. Aliases $a/$b.
     */
    public static RuntimeList pairfirst(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            return ctx == RuntimeContextType.SCALAR ? scalarFalse.getList() : new RuntimeList();
        }
        RuntimeScalar codeRef = args.get(0);
        validateCodeRef(codeRef, "pairfirst");
        RuntimeList kvlist = createSubList(args, 1);

        String callerPkg = getCodeRefPackage(codeRef);
        String aName = callerPkg + "::a";
        String bName = callerPkg + "::b";
        RuntimeScalar saveA = getGlobalVariable(aName);
        RuntimeScalar saveB = getGlobalVariable(bName);

        try {
            RuntimeArray outerArgs = getCallerArgs();
            RuntimeArray filterArgs = outerArgs != null ? outerArgs : new RuntimeArray();

            for (int i = 0; i < kvlist.size(); i += 2) {
                RuntimeScalar aVal = kvlist.elements.get(i).scalar();
                RuntimeScalar bVal = i + 1 < kvlist.size()
                        ? kvlist.elements.get(i + 1).scalar()
                        : new RuntimeScalar();
                GlobalVariable.aliasGlobalVariable(aName, aVal);
                GlobalVariable.aliasGlobalVariable(bName, bVal);

                RuntimeList blockResult = applyBlock(codeRef, filterArgs, RuntimeContextType.SCALAR, "pairfirst");
                if (blockResult.getFirst().getBoolean()) {
                    if (ctx == RuntimeContextType.SCALAR) {
                        return scalarTrue.getList();
                    } else {
                        RuntimeArray result = new RuntimeArray();
                        result.push(aVal);
                        result.push(bVal);
                        return result.getList();
                    }
                }
            }
        } finally {
            GlobalVariable.aliasGlobalVariable(aName, saveA);
            GlobalVariable.aliasGlobalVariable(bName, saveB);
            releaseEphemeralCaptures(codeRef);
        }

        return ctx == RuntimeContextType.SCALAR ? scalarFalse.getList() : new RuntimeList();
    }

    /**
     * Zip arrayrefs into a list of arrayrefs (tuples).
     * Pads shorter inputs with undef to the length of the longest input.
     * zip(\@a, \@b, ...) returns ([a0,b0,...], [a1,b1,...], ...)
     */
    public static RuntimeList zip(RuntimeArray args, int ctx) {
        return zipImpl(args, ctx, false);
    }

    /**
     * Zip arrayrefs, stopping at the shortest input.
     */
    public static RuntimeList zip_shortest(RuntimeArray args, int ctx) {
        return zipImpl(args, ctx, true);
    }

    /**
     * Shared implementation for zip and zip_shortest.
     */
    private static RuntimeList zipImpl(RuntimeArray args, int ctx, boolean shortest) {
        if (args.isEmpty()) {
            return new RuntimeList();
        }

        // Collect input arrays and find min/max lengths
        RuntimeArray[] arrays = new RuntimeArray[args.size()];
        int maxLen = 0;
        int minLen = Integer.MAX_VALUE;
        for (int i = 0; i < args.size(); i++) {
            RuntimeScalar ref = args.get(i);
            if (ref.type != RuntimeScalarType.ARRAYREFERENCE) {
                throw new RuntimeException("Not an ARRAY reference");
            }
            arrays[i] = (RuntimeArray) ref.value;
            maxLen = Math.max(maxLen, arrays[i].size());
            minLen = Math.min(minLen, arrays[i].size());
        }

        int len = shortest ? minLen : maxLen;
        RuntimeArray result = new RuntimeArray();

        for (int row = 0; row < len; row++) {
            RuntimeArray tuple = new RuntimeArray();
            for (RuntimeArray array : arrays) {
                if (row < array.size()) {
                    tuple.push(array.get(row));
                } else {
                    tuple.push(RuntimeScalarCache.scalarUndef);
                }
            }
            result.push(tuple.createAnonymousReference());
        }

        return result.getList();
    }

    /**
     * Mesh (interleave) arrayrefs into a flat list.
     * Pads shorter inputs with undef to the length of the longest input.
     * mesh(\@a, \@b, ...) returns (a0, b0, ..., a1, b1, ...)
     */
    public static RuntimeList mesh(RuntimeArray args, int ctx) {
        return meshImpl(args, ctx, false);
    }

    /**
     * Mesh arrayrefs, stopping at the shortest input.
     */
    public static RuntimeList mesh_shortest(RuntimeArray args, int ctx) {
        return meshImpl(args, ctx, true);
    }

    /**
     * Shared implementation for mesh and mesh_shortest.
     */
    private static RuntimeList meshImpl(RuntimeArray args, int ctx, boolean shortest) {
        if (args.isEmpty()) {
            return new RuntimeList();
        }

        // Collect input arrays and find min/max lengths
        RuntimeArray[] arrays = new RuntimeArray[args.size()];
        int maxLen = 0;
        int minLen = Integer.MAX_VALUE;
        for (int i = 0; i < args.size(); i++) {
            RuntimeScalar ref = args.get(i);
            if (ref.type != RuntimeScalarType.ARRAYREFERENCE) {
                throw new RuntimeException("Not an ARRAY reference");
            }
            arrays[i] = (RuntimeArray) ref.value;
            maxLen = Math.max(maxLen, arrays[i].size());
            minLen = Math.min(minLen, arrays[i].size());
        }

        int len = shortest ? minLen : maxLen;
        RuntimeArray result = new RuntimeArray();

        for (int row = 0; row < len; row++) {
            for (RuntimeArray array : arrays) {
                if (row < array.size()) {
                    result.push(array.get(row));
                } else {
                    result.push(RuntimeScalarCache.scalarUndef);
                }
            }
        }

        return result.getList();
    }
}
