package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.perlmodule.TieHashNamedCapture;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeArray.TIED_ARRAY;
import static org.perlonjava.runtime.runtimetypes.RuntimeHash.TIED_HASH;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

public class TieOperators {
    /**
     * Implements Perl's tie() builtin function.
     *
     * <p>Binds a variable to a package class that provides the implementation for that variable.
     * The variable's normal behavior is replaced by method calls to the tied object.</p>
     *
     * <p>In Perl: {@code tie $scalar, 'ClassName', @args}</p>
     *
     * @param scalars varargs where:
     *                - scalars[0] is the variable to tie (must be a reference to scalar, array, hash, or glob)
     *                - scalars[1] is the class name to tie to
     *                - scalars[2..n] are optional arguments passed to the TIE* constructor
     * @return the object returned by the TIE* constructor method
     * @throws PerlCompilerException if the variable type is not supported or not yet implemented
     */
    public static RuntimeScalar tie(int ctx, RuntimeBase... scalars) {
        RuntimeScalar variable = scalars[0].getFirst();
        RuntimeScalar classArg = scalars[1].getFirst();

        // tie() installs magic by mutating the referenced scalar slot.  A
        // runtime SvREADONLY marker must therefore reject it just like a
        // direct assignment; otherwise the marker is overwritten by the
        // TIED_SCALAR wrapper and the readonly contract is lost.
        if (variable.type == REFERENCE) {
            RuntimeScalar target = variable.scalarDeref();
            if (target instanceof RuntimeScalarReadOnly
                    || target.type == RuntimeScalarType.READONLY_SCALAR) {
                throw new PerlCompilerException("Modification of a read-only value attempted");
            }
        }

        // Determine the class name and arguments
        String className;
        boolean includeLoadHint;
        RuntimeArray args;

        // Check if classArg is a blessed reference (object)
        int blessId = blessedId(classArg);
        if (blessId != 0) {
            // classArg is a blessed object, get the package name
            className = NameNormalizer.getBlessStr(blessId);
            includeLoadHint = false;
            // Extra args only — classArg will be used as the invocant,
            // so RuntimeCode.call() will prepend it as $_[0]
            args = new RuntimeArray(Arrays.copyOfRange(scalars, 2, scalars.length));
        } else {
            // A glob in the class position denotes its package, not its
            // stringified `*main::NAME` form.  Perl also omits the usual
            // "perhaps you forgot to load" suffix for non-string class
            // arguments (including an empty/undef class and references).
            if (classArg.type == GLOB && classArg instanceof RuntimeGlob glob) {
                className = glob.globName == null ? "main" : glob.globName;
                if (className.startsWith("main::")) {
                    className = className.substring("main::".length());
                }
                includeLoadHint = false;
            } else {
                className = classArg.getBoolean() ? scalars[1].toString() : "main";
                includeLoadHint = classArg.getBoolean()
                        && (classArg.type == STRING || classArg.type == BYTE_STRING);
            }
            args = new RuntimeArray(Arrays.copyOfRange(scalars, 2, scalars.length));
        }

        boolean stashScalar = variable.type == GLOBREFERENCE
                && variable.value instanceof RuntimeStashEntry;
        String method = stashScalar ? "TIESCALAR" : switch (variable.type) {
            case REFERENCE -> "TIESCALAR";
            case ARRAYREFERENCE -> "TIEARRAY";
            case HASHREFERENCE -> "TIEHASH";
            case GLOBREFERENCE -> "TIEHANDLE";
            default -> throw new PerlCompilerException("Unsupported variable type for tie()");
        };

        // untie() if the variable is already tied
        untie(ctx, variable);

        // Call the Perl method
        // When classArg is a blessed ref, use it as invocant so $_[0] is the object
        // (not a string). This matches Perl's tie() behavior where `tie *$obj, $obj`
        // passes the blessed object as $_[0] to TIEHANDLE.
        RuntimeScalar invocant = blessId != 0 ? classArg : new RuntimeScalar(className);
        RuntimeScalar self = blessId != 0
                ? callTieMethod(invocant, method, args)
                : callTieConstructor(className, method, args, includeLoadHint);

        if (stashScalar) {
            RuntimeStashEntry scalar = (RuntimeStashEntry) variable.value;
            RuntimeScalar previousValue = new RuntimeScalar(scalar);
            scalar.type = TIED_SCALAR;
            scalar.value = new TieScalar(className, previousValue, self, scalar);
            return self;
        }

        switch (variable.type) {
            case REFERENCE -> {
                RuntimeScalar scalar = variable.scalarDeref();
                RuntimeScalar previousValue = new RuntimeScalar(scalar);
                scalar.type = TIED_SCALAR;
                scalar.value = new TieScalar(className, previousValue, self, scalar);
            }
            case ARRAYREFERENCE -> {
                RuntimeArray array = variable.arrayDeref();
                if (self != null && self.value == array) {
                    throw new PerlCompilerException("Self-ties of arrays and hashes are not supported");
                }
                // If this array is the autoviv proxy of a still-undef scalar
                // (e.g. `tie @$undef, ...`), bind the scalar to a real array
                // ref now so the caller's variable becomes a usable arrayref.
                if (array.elements instanceof org.perlonjava.runtime.runtimetypes.AutovivificationArray) {
                    org.perlonjava.runtime.runtimetypes.AutovivificationArray.vivify(array);
                }
                RuntimeArray previousValue = new RuntimeArray(array);
                // A user tie installed after threads::shared replaces the
                // native shared aggregate with ordinary runtime-local magic.
                array.threadShared = false;
                array.threadSharedIdentity = null;
                array.type = TIED_ARRAY;
                array.replaceElementStorageAfterTie(new TieArray(className, previousValue, self, array));
            }
            case HASHREFERENCE -> {
                RuntimeHash hash = variable.hashDeref();
                if (self != null && self.value == hash) {
                    throw new PerlCompilerException("Self-ties of arrays and hashes are not supported");
                }
                // If this hash is the autoviv proxy of a still-undef scalar
                // (e.g. `tie %$undef, ...`), bind the scalar to a real hash
                // ref now so the caller's variable becomes a usable hashref.
                // Without this, $undef stays UNDEF after the tie, the tie
                // attaches to an orphan hash, and code like
                //   my $new; tie %$new, ...; return $new
                // (the YAML::Node mapping/sequence pattern) returns undef.
                if (hash.elements instanceof org.perlonjava.runtime.runtimetypes.AutovivificationHash) {
                    org.perlonjava.runtime.runtimetypes.AutovivificationHash.vivify(hash);
                }
                RuntimeHash previousValue = RuntimeHash.createHash(hash);
                hash.threadShared = false;
                hash.threadSharedIdentity = null;
                hash.type = TIED_HASH;
                hash.elements = new TieHash(className, previousValue, self);
                hash.resetIterator();
            }
            case GLOBREFERENCE -> {
                RuntimeScalar directPvioWrapper = directPvioWrapper(variable);
                RuntimeGlob glob = variable.globDeref();
                RuntimeIO previousValue = (RuntimeIO) glob.IO.value;
                boolean selfIsTiedGlob = self != null && (self.value == glob
                        || isSameHandle(self, previousValue));
                TieHandle tieHandle = new TieHandle(className, previousValue, self, !selfIsTiedGlob);
                // Propagate the glob name so select() returns the correct name
                // (e.g., "main::STDOUT") even when the handle is tied.
                if (previousValue != null) {
                    tieHandle.globName = previousValue.globName;
                }
                glob.setTiedIOHandle(tieHandle);
                if (selfIsTiedGlob) {
                    RuntimeIO.registerTiedAlias(previousValue, tieHandle);
                }
                if (directPvioWrapper != null && directPvioWrapper != glob.IO) {
                    RuntimeGlob.installTiedIOHandle(directPvioWrapper, tieHandle);
                }
                // Update selectedHandle so that `print` without explicit filehandle
                // goes through the tied handle (e.g., Test2::Plugin::IOEvents)
                if (previousValue == RuntimeIO.getSelectedHandle()) {
                    RuntimeIO.setSelectedHandle(tieHandle);
                }
            }
            default -> {
                return scalarUndef;
            }
        }
        return self;
    }

    private static RuntimeScalar callTieConstructor(String className, String methodName, RuntimeArray args,
                                                    boolean includeLoadHint) {
        args.elements.addFirst(new RuntimeScalar(className));

        RuntimeScalar method = InheritanceResolver.findMethodInHierarchy(methodName, className, null, 0);
        if (method == null) {
            String message = "Can't locate object method \"" + methodName
                    + "\" via package \"" + className + "\"";
            if (includeLoadHint) {
                message += " (perhaps you forgot to load \"" + className + "\"?)";
            }
            throw new PerlCompilerException(message);
        }

        String autoloadVariableName = ((RuntimeCode) method.value).autoloadVariableName;
        if (autoloadVariableName != null && !methodName.equals("AUTOLOAD")) {
            getGlobalVariable(autoloadVariableName).set(
                    NameNormalizer.normalizeVariableName(methodName, className));
        }

        RuntimeList result = RuntimeCode.apply(method, args, RuntimeContextType.SCALAR);
        TiedVariableBase.rejectEscapedControlFlow(result);
        return result.getFirst();
    }

    private static RuntimeScalar callTieMethod(RuntimeScalar invocant, String methodName,
                                               RuntimeArray args) {
        RuntimeList result = RuntimeCode.call(invocant, new RuntimeScalar(methodName),
                null, args, RuntimeContextType.SCALAR);
        TiedVariableBase.rejectEscapedControlFlow(result);
        return result.getFirst();
    }

    /** True when TIEHANDLE returned a reference to the handle being tied. */
    private static boolean isSameHandle(RuntimeScalar value, RuntimeIO handle) {
        if (handle == null) {
            return false;
        }
        if (value.value instanceof RuntimeGlob glob
                && glob.IO != null && glob.IO.value instanceof RuntimeIO selfHandle) {
            return selfHandle == handle;
        }
        if (!(value.value instanceof RuntimeIO selfHandle)) return false;
        return selfHandle == handle
                || (selfHandle.globName != null && selfHandle.globName.equals(handle.globName));
    }

    /** Finds the scalar wrapper that owns a direct PVIO, including its proxy form. */
    private static RuntimeScalar directPvioWrapper(RuntimeScalar variable) {
        if (variable.value instanceof RuntimeGlob glob
                && glob.IO != null && glob.IO.value instanceof RuntimeIO) {
            return glob.IO;
        }
        RuntimeScalar wrapper = variable;
        Set<RuntimeScalar> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (seen.add(wrapper) && wrapper.value instanceof RuntimeScalar nested) {
            wrapper = nested;
        }
        if (wrapper.value instanceof RuntimeIO) {
            return wrapper;
        }
        return null;
    }

    /**
     * Implements Perl's untie() builtin function.
     *
     * <p>Breaks the binding between a variable and the package class it was tied to.
     * The variable returns to its normal behavior.</p>
     *
     * <p>In Perl: {@code untie $scalar}</p>
     *
     * <p>untie calls UNTIE (if defined), then releases the tie wrapper's reference
     * to the tied object. If no other strong references remain, DESTROY fires
     * immediately (matching Perl 5 refcounting semantics). If caller code holds
     * a reference (e.g. {@code my $obj = tie ...}), DESTROY is deferred until
     * that reference goes out of scope.</p>
     *
     * @param scalars varargs where scalars[0] is the tied variable (must be a reference)
     * @return true on success, undef if the variable wasn't tied
     */
    public static RuntimeScalar untie(int ctx, RuntimeBase... scalars) {
        RuntimeScalar variable = (RuntimeScalar) scalars[0];

        // The \[$@%*] prototype deliberately supplies an unvivified proxy for
        // a missing aggregate element.  untie is a no-op in that case.
        if (variable.type == REFERENCE
                && variable.value instanceof RuntimeBaseProxy proxy
                && !proxy.hasLvalue()) {
            return scalarTrue;
        }

        switch (variable.type) {
            case REFERENCE -> {
                RuntimeScalar scalar = scalarTieTarget(variable);
                if (scalar.type == TIED_SCALAR && scalar.value instanceof TieScalar tieScalar) {
                    TieScalar.tiedUntie(scalar);
                    RuntimeScalar previousValue = tieScalar.getPreviousValue();
                    scalar.type = previousValue.type;
                    scalar.value = previousValue.value;
                    tieScalar.releaseTiedObject();
                }
                return scalarTrue;
            }
            case ARRAYREFERENCE -> {
                RuntimeArray array = variable.arrayDeref();
                if (array.type == TIED_ARRAY) {
                    TieArray tieArray = (TieArray) array.elements;
                    warnUntieReferences(tieArray.getSelf());
                    TieArray.tiedUntie(array);
                    RuntimeArray previousValue = tieArray.getPreviousValue();
                    array.type = previousValue.type;
                    array.replaceElementStorageAfterTie(previousValue.elements);
                    tieArray.releaseTiedObject();
                }
                return scalarTrue;
            }
            case HASHREFERENCE -> {
                RuntimeHash hash = variable.hashDeref();
                if (hash.type == TIED_HASH) {
                    TieHash tieHash = (TieHash) hash.elements;
                    warnUntieReferences(tieHash.getSelf());
                    TieHash.tiedUntie(hash);
                    RuntimeHash previousValue = tieHash.getPreviousValue();
                    hash.type = previousValue.type;
                    hash.elements = previousValue.elements;
                    hash.resetIterator();
                    tieHash.releaseTiedObject();
                }
                return scalarTrue;
            }
            case GLOBREFERENCE -> {
                if (variable.value instanceof RuntimeStashEntry stashEntry
                        && stashEntry.type == TIED_SCALAR
                        && stashEntry.value instanceof TieScalar tieScalar) {
                    TieScalar.tiedUntie(stashEntry);
                    RuntimeScalar previousValue = tieScalar.getPreviousValue();
                    stashEntry.type = previousValue.type;
                    stashEntry.value = previousValue.value;
                    tieScalar.releaseTiedObject();
                    return scalarTrue;
                }
                RuntimeGlob glob = variable.globDeref();
                RuntimeScalar IO = glob.IO;
                if (IO.type == TIED_SCALAR) {
                    TieHandle currentTieHandle = (TieHandle) IO.value;
                    TieHandle.tiedUntie(currentTieHandle);
                    RuntimeIO previousValue = currentTieHandle.getPreviousValue();
                    IO.type = 0;    // XXX there is no type defined for IO handles
                    IO.value = previousValue;
                    // Restore selectedHandle if it pointed to the tied handle
                    if (currentTieHandle == RuntimeIO.getSelectedHandle()) {
                        RuntimeIO.setSelectedHandle(previousValue);
                    }
                    currentTieHandle.releaseTiedObject();
                }
                return scalarTrue;
            }
            default -> {
                return scalarUndef;
            }
        }
    }

    /** Perl's untie warning excludes the reference held by the tie wrapper. */
    private static void warnUntieReferences(RuntimeScalar self) {
        if (self == null || !(self.value instanceof RuntimeBase base)) {
            return;
        }
        int argumentAliasReferences = base.ownerSlotCount(
                PerlOwnerSlot.Kind.ARGUMENT_TIE_HANDLER);
        int externalReferences = Math.max(0,
                base.refCount - 1 - argumentAliasReferences);
        if (externalReferences != 0) {
            WarnDie.warnWithCategory(new RuntimeScalar("untie attempted while " + externalReferences
                    + " inner references still exist"), RuntimeScalarCache.scalarEmptyString, "untie");
        }
    }

    /**
     * Implements Perl's tied() builtin function.
     *
     * <p>Returns a reference to the object underlying a tied variable.
     * If the variable is not tied, returns undef.</p>
     *
     * <p>In Perl: {@code my $obj = tied $scalar}</p>
     *
     * @param scalars varargs where scalars[0] is the potentially tied variable (must be a reference)
     * @return the object that the variable is tied to, or undef if not tied
     */
    public static RuntimeScalar tied(int ctx, RuntimeBase... scalars) {
        RuntimeScalar variable = (RuntimeScalar) scalars[0];
        // See untie(): inspecting a missing element must not create it.
        if (variable.type == REFERENCE
                && variable.value instanceof RuntimeBaseProxy proxy
                && !proxy.hasLvalue()) {
            return scalarUndef;
        }
        switch (variable.type) {
            case REFERENCE -> {
                RuntimeScalar scalar = scalarTieTarget(variable);
                if (scalar.type == TIED_SCALAR) {
                    if (scalar.value instanceof TiedVariableBase tvb) {
                        RuntimeScalar selfObj = tvb.getSelf();
                        if (selfObj != null) {
                            return selfObj;
                        }
                    }
                }
                // A live glob stored in a scalar reference is a handle for
                // tied().  A detached glob copy (`my $copy = *FH`) is instead
                // a scalar value and must not expose the copied handle's tie.
                if (scalar.type == GLOB) {
                    RuntimeGlob glob = scalar instanceof RuntimeGlob g ? g
                            : scalar.value instanceof RuntimeGlob g ? g : null;
                    if (glob != null && !glob.isSlotSnapshot()
                            && glob.IO.type == TIED_SCALAR) {
                        return ((TieHandle) glob.IO.value).getSelf();
                    }
                }
            }
            case ARRAYREFERENCE -> {
                RuntimeArray array = variable.arrayDeref();
                if (array.type == TIED_ARRAY && array.elements instanceof TieArray) {
                    return ((TieArray) array.elements).getSelf();
                }
                if (array.threadShared) return sharedTieMarker();
            }
            case HASHREFERENCE -> {
                RuntimeHash hash = variable.hashDeref();
                if (hash.elements instanceof ErrnoHash) {
                    ErrnoHash.markLoaded();
                    return new RuntimeScalar(1);
                }
                if (hash.elements instanceof HashSpecialVariable special
                        && special.captureMode() != null) {
                    return TieHashNamedCapture.tiedObject(special.captureMode());
                }
                if (hash.type == TIED_HASH && hash.elements instanceof TieHash) {
                    return ((TieHash) hash.elements).getSelf();
                }
                if (hash.threadShared) return sharedTieMarker();
            }
            case GLOBREFERENCE -> {
                if (variable.value instanceof RuntimeStashEntry stashEntry
                        && stashEntry.type == TIED_SCALAR
                        && stashEntry.value instanceof TieScalar tieScalar) {
                    return tieScalar.getSelf();
                }
                RuntimeGlob glob = variable.globDeref();
                RuntimeScalar IO = glob.IO;
                if (IO.type == TIED_SCALAR) {
                    return ((TieHandle) IO.value).getSelf();
                }
            }
            case GLOB -> {
                // Handle tied($$glob_ref) where $$glob_ref evaluates to a GLOB.
                // In Perl 5, tied($$fh) when the glob is tied via tie(*$fh, ...) returns the tied object.
                RuntimeGlob globFromScalar = null;
                if (variable instanceof RuntimeGlob g) {
                    globFromScalar = g;
                } else if (variable.value instanceof RuntimeGlob g) {
                    globFromScalar = g;
                }
                if (globFromScalar != null) {
                    RuntimeScalar IO = globFromScalar.IO;
                    if (IO.type == TIED_SCALAR) {
                        return ((TieHandle) IO.value).getSelf();
                    }
                }
            }
            default -> {
                return scalarUndef;
            }
        }
        return scalarUndef;
    }

    /** A deferred aggregate alias must expose its slot, not dereference it. */
    private static RuntimeScalar scalarTieTarget(RuntimeScalar variable) {
        if (variable.value instanceof RuntimeBaseProxy proxy) {
            return proxy.resolveLvalue();
        }
        return variable.scalarDeref();
    }

    private static RuntimeScalar sharedTieMarker() {
        RuntimeScalar marker = new RuntimeScalar();
        marker.setBlessId(NameNormalizer.getBlessId("threads::shared::tie"));
        return marker.createReference();
    }

    /**
     * Implements Perl's lock() builtin function.
     * 
     * <p>In threaded Perl, lock() places an advisory lock on a shared variable.
     * The lock is recursive and is released by the dynamic-scope cleanup stack.</p>
     *
     * <p>The prototype for lock is \[$@%&*] so the argument is passed as a reference.</p>
     *
     * @param ctx the calling context
     * @param scalars varargs where scalars[0] is a reference to the variable to lock
     * @return for scalar refs, the dereferenced value; for arrays/hashes, the reference
     */
    public static RuntimeScalar lock(int ctx, RuntimeBase... scalars) {
        if (scalars.length == 0) {
            return scalarUndef;
        }
        RuntimeScalar variable = scalars[0].getFirst();
        // A threaded perl still accepts lock() as a compatibility no-op until
        // threads::shared is loaded.  Core's op/lock.t relies on this behavior
        // for ordinary scalar, aggregate, and code slots.
        RuntimeHash inc = GlobalVariable.getGlobalHash("main::INC");
        if (inc.elements.containsKey("threads.pm")
                && inc.elements.containsKey("threads/shared.pm")) {
            SharedPerlStorage.lock(variable);
        }
        // For scalar references, dereference to get the value
        // For other reference types (arrays, hashes), return the reference itself
        RuntimeScalar result = switch (variable.type) {
            case REFERENCE, GLOBREFERENCE -> variable.scalarDeref();
            default -> variable;
        };
        if (result.type == RuntimeScalarType.GLOB && result.value instanceof RuntimeGlob glob) {
            // Keep the glob object itself as the returned lvalue. scalarDeref()
            // makes a lightweight GLOB scalar wrapper for GLOBREFERENCE; that
            // wrapper has the same display value but taking a reference to it
            // would produce a different glob identity.
            return glob;
        }
        return result;
    }
}
