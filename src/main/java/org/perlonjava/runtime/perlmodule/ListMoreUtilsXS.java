package org.perlonjava.runtime.perlmodule;

import java.util.ArrayList;
import java.util.List;

import org.perlonjava.runtime.operators.ListOperators;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.ReadOnlyAlias;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeControlFlowList;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import static org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarEmptyString;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/** Java implementation of the part entry point from List-MoreUtils-XS 0.430. */
public final class ListMoreUtilsXS extends PerlModuleBase {
    public static final String XS_VERSION = "0.430";
    private static final String TOPIC = "main::_";

    private ListMoreUtilsXS() {
        super("List::MoreUtils::XS", false);
    }

    public static void initialize() throws NoSuchMethodException {
        ListMoreUtilsXS module = new ListMoreUtilsXS();
        module.registerMethod("part", "&@");
        module.registerMethod("_XScompiled", "xsCompiled", "");
    }

    public static RuntimeList xsCompiled(RuntimeArray args, int ctx) {
        return scalarTrue.getList();
    }

    public static RuntimeList part(RuntimeArray args, int ctx) {
        RuntimeScalar callback = args.isEmpty() ? scalarUndef : args.get(0);
        RuntimeScalar previous = GlobalVariable.getGlobalVariable(TOPIC);
        boolean previousAlias = GlobalVariable.isTemporaryGlobalAlias(TOPIC);
        try {
            RuntimeScalar code = resolveCallback(callback);
            RuntimeArray callbackArgs = RuntimeCode.getCallerArgs();
            if (callbackArgs == null) callbackArgs = new RuntimeArray();

            List<RuntimeArray> partitions = new ArrayList<>();
            for (int i = 1; i < args.size(); i++) {
                RuntimeScalar item = args.get(i);
                RuntimeScalar.ArgumentAliasOwner owner = item.retainArgumentAliasOwner();
                try {
                    GlobalVariable.aliasTemporaryGlobalVariable(TOPIC, ReadOnlyAlias.forForeach(item));
                    RuntimeList result = RuntimeCode.apply(code, callbackArgs, SCALAR);
                    if (result instanceof RuntimeControlFlowList) return result;
                    RuntimeScalar partition = result.scalar();
                    if (WarnDie.isUndefinedOperand(partition)) {
                        WarnDie.warnWithCategoryFromCode(new RuntimeScalar("Use of uninitialized value"),
                                scalarEmptyString, "uninitialized", Warnings.getJavaNativeXsCallSiteWarningBits());
                    }
                    long index = partition.getLong();
                    if (index < 0) index += partitions.size();
                    if (index < 0) {
                        throw new PerlCompilerException(
                                "Modification of non-creatable array value attempted, subscript " + index);
                    }
                    if (index >= Integer.MAX_VALUE) {
                        throw new PerlCompilerException("Partition index too large: " + index);
                    }
                    while (partitions.size() <= index) partitions.add(null);
                    RuntimeArray bucket = partitions.get((int) index);
                    if (bucket == null) {
                        bucket = new RuntimeArray();
                        partitions.set((int) index, bucket);
                    }
                    bucket.push(item);
                } finally {
                    owner.release();
                }
            }

            RuntimeList result = new RuntimeList();
            for (RuntimeArray bucket : partitions) {
                result.add(bucket == null ? scalarUndef : bucket.createReference());
            }
            return result;
        } finally {
            GlobalVariable.restoreTemporaryGlobalVariable(TOPIC, previous, previousAlias);
            ListOperators.releaseEphemeralCaptures(callback);
        }
    }

    private static RuntimeScalar resolveCallback(RuntimeScalar callback) {
        try {
            return callback.codeDerefStrict();
        } catch (PerlCompilerException failure) {
            throw new PerlCompilerException("Usage: List::MoreUtils::XS::part(code, ...)");
        }
    }
}
