package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.perlmodule.Universal;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

/**
 * Provides implementations of Perl's reference-related operators.
 * This class handles operations like blessing references, checking reference types,
 * and performing inheritance checks.
 */
public class ReferenceOperators {
    /** Parser-only scalar prefix that identifies a one-argument bless. */
    public static final String IMPLICIT_PACKAGE_PREFIX = "\u0000implicit-bless-package:";
    private static boolean traceClassMatches(String traceClass, String className) {
        return traceClass != null && !traceClass.isEmpty() && className.contains(traceClass);
    }

    /**
     * "Blesses" a Perl reference into an object by associating it with a class name.
     * This method is used to convert a Perl reference into an object of a specified class.
     *
     * @param runtimeScalar The reference to bless
     * @param className     A RuntimeScalar representing the name of the class to bless the reference into
     * @return A RuntimeScalar representing the blessed object
     * @throws PerlCompilerException if attempting to bless a non-reference value
     */
    public static RuntimeScalar bless(RuntimeScalar runtimeScalar, RuntimeScalar className) {
        return bless(runtimeScalar, className, false);
    }

    /**
     * Bless the object allocated by a synthetic {@code class} constructor.
     * User-visible {@code bless} must reject a class name, but the constructor
     * is the language-defined mechanism that creates instances of that class.
     */
    public static RuntimeScalar blessClassInstance(RuntimeScalar runtimeScalar, RuntimeScalar className) {
        return bless(runtimeScalar, className, true);
    }

    private static RuntimeScalar bless(RuntimeScalar runtimeScalar, RuntimeScalar className,
                                       boolean classConstruction) {
        // A tied hash/array element is represented as a tied scalar proxy. Perl
        // blesses the reference returned by FETCH, so resolve tied magic before
        // validating the operand type. Keep this explicit and one-shot: FETCH
        // must run once for this operand evaluation, not once per check below.
        runtimeScalar = RuntimeScalar.fetchTiedOnce(runtimeScalar);
        // *FH{IO} may pass through scalar assignment as a GLOB-typed
        // RuntimeIO rather than the GLOBREFERENCE wrapper returned directly
        // by the glob-slot accessor. Perl treats that PVIO as a blessable
        // reference, so normalize this representation before checking.
        if (runtimeScalar.type == RuntimeScalarType.GLOB
                && runtimeScalar.value instanceof RuntimeIO) {
            runtimeScalar.type = RuntimeScalarType.GLOBREFERENCE;
        }
        if (RuntimeScalarType.isReference(runtimeScalar)) {
            if (runtimeScalar.value instanceof RuntimeScalarReadOnly) {
                throw new PerlCompilerException("Modification of a read-only value attempted");
            }
            // The class-name operand is an ordinary scalar read, so tied
            // scalar magic must run before deciding whether it is a reference.
            className = RuntimeScalar.fetchTiedOnce(className);
            // A reference cannot be used directly as a class name. Perl does
            // permit an object with an explicit stringification overload, so
            // resolve that before rejecting ordinary references.
            if (RuntimeScalarType.isReference(className)) {
                OverloadContext overloadContext = OverloadContext.prepare(
                        RuntimeScalarType.blessedId(className));
                RuntimeScalar stringified = overloadContext == null ? null
                        : overloadContext.tryOverload("(\"\"", new RuntimeArray(className));
                if (stringified == null) {
                    throw new PerlCompilerException("Attempt to bless into a reference");
                }
                className = stringified;
            }
            // Match Perl's diagnostics for `bless`:
            //   - undef class name produces "Use of uninitialized value $class in bless"
            //   - empty class name produces "Explicit blessing to '' (assuming package main)"
            // Both are emitted before defaulting to package "main".
            if (!className.getDefinedBoolean()) {
                WarnDie.warnWithCategory(
                        new RuntimeScalar("Use of uninitialized value $class in bless"),
                        RuntimeScalarCache.scalarEmptyString,
                        "uninitialized");
            }
            // Use toString() which invokes "" overloading for blessed objects.
            // Perl 5 throws "Attempt to bless into a reference" for non-overloaded
            // refs, but callers like IO::Handle already handle this via
            // ref($class) || $class in Perl code.
            String str = className.toString();
            boolean implicitPackage = str.startsWith(IMPLICIT_PACKAGE_PREFIX);
            if (implicitPackage) {
                str = str.substring(IMPLICIT_PACKAGE_PREFIX.length());
                if (GlobalVariable.isStashPackageFreed(str)) {
                    throw new PerlCompilerException("Attempt to bless into a freed package");
                }
            } else {
                GlobalVariable.reviveStashPackage(str);
            }
            // Default to "main" if className is empty
            if (str.isEmpty()) {
                WarnDie.warnWithCategory(
                        new RuntimeScalar("Explicit blessing to '' (assuming package main)"),
                        RuntimeScalarCache.scalarEmptyString,
                        "misc");
                str = "main";
            }
            // Canonicalise the class-name argument through
            // `GlobalVariable.resolveStashAlias`. Matches Perl's
            // semantics: `bless` binds the referent to the stash SV,
            // whose `HvNAME` is the canonical package name (commit
            // 7f3e0d12d). This is required for the JSON::PP::Boolean
            // + `*Dst:: = *Src::;` idiom and is verified by
            // `unit/stash_aliasing.t` "bless through aliased package
            // name".
            //
            // The earlier base commit `4329ccd24` removed this
            // canonicalisation because it broke DBIC ("detached result
            // source" errors). With the popAndFlush revert + harness
            // fix + RuntimeHash undef fast path on this branch, DBIC
            // is no longer affected — the underlying lifetime issues
            // that caused the detached-source errors are resolved.
            // bless {}, "main::Foo" blesses into Foo, as in Perl.
            String canonicalClass = NameNormalizer.canonicalPackageName(str);
            if (canonicalClass != str) {
                // Records the spelling a stash created here is named with.
                NameNormalizer.stashName(str);
            }
            str = GlobalVariable.resolveStashAlias(canonicalClass);
            RuntimeBase referent = (RuntimeBase) runtimeScalar.value;
            if (!classConstruction && ClassRegistry.isClass(str)) {
                throw new PerlCompilerException("Attempt to bless into a class");
            }
            if (classConstruction && referent instanceof RuntimeHash hash) {
                hash.classInstance = true;
            }
            if (referent.blessId != 0
                    && ClassRegistry.isClass(NameNormalizer.getBlessStr(referent.blessId))) {
                throw new PerlCompilerException("Can't bless an object reference");
            }
            int newBlessId = NameNormalizer.getBlessId(str);
            if (referent instanceof RuntimeRegex regex) {
                regex.setBlessId(newBlessId);
            }
            // Blessing into a package materializes its stash in Perl.  Method
            // lookup uses stash existence to decide whether to show the
            // "perhaps you forgot to load" hint.
            GlobalVariable.ensurePackageStash(str);

            // Optionally arm targeted refCount tracing for one selected class.
            if (RuntimeBase.refCountTraceEnabled()
                    && traceClassMatches(System.getenv("PJ_REFCOUNT_TRACE_CLASS"), str)) {
                referent.refCountTrace = true;
                System.err.println("[REFCOUNT] *** ARMED *** base="
                    + System.identityHashCode(referent)
                    + " (" + referent.getClass().getSimpleName() + ")"
                    + " bless='" + str + "'"
                    + " refCount=" + referent.refCount);
            }

            if (referent.isRefCountTracked()) {
                // Already-tracked referent (e.g., anonymous hash from `bless {}`).
                // Always keep tracking — even classes without DESTROY need
                // cascading cleanup of their hash/array elements when freed.
                if (referent.blessId == 0) {
                    // First bless of a tracked referent. The mortal reference
                    // remains an identified owner until its deferred boundary, so
                    // an unstored expression reaches zero and fires DESTROY while
                    // a subsequent scalar store leaves that scalar's count intact.
                    referent.setBlessId(newBlessId);
                    MortalList.deferBlessTemporary(referent,
                            !WeakRefRegistry.isweak(runtimeScalar));
                } else {
                    // Re-bless: update class, keep refCount.
                    referent.setBlessId(newBlessId);
                }
            } else {
                boolean canSkipTracking = referent instanceof RuntimeHash
                        || referent instanceof RuntimeArray;
                boolean registeredScalarOwner = MyVarCleanupStack.isRegistered(runtimeScalar)
                        || runtimeScalar instanceof GlobalRuntimeScalar
                        // Package slots maintain an identity owner index. Temporary
                        // map/grep aliases intentionally do not acquire that owner.
                        || runtimeScalar.ownerSlotCount(PerlOwnerSlot.Kind.PACKAGE_SCALAR_SLOT) != 0
                        || GlobalVariable.isTemporaryGlobalAliasValue(runtimeScalar);
                boolean observableLifetime = !canSkipTracking
                        || registeredScalarOwner
                        || referent.threadShared
                        || DestroyDispatch.classHasDestroy(newBlessId, str)
                        || WeakRefRegistry.hasWeakRefsTo(referent)
                        || hasTrackedChildren(referent);
                if (!observableLifetime) {
                    referent.setBlessId(newBlessId);
                } else {
                // First bless (or previously untracked)
                boolean wasAlreadyBlessed = referent.blessId != 0;
                referent.setBlessId(newBlessId);

                // Retroactively count references stored in existing elements.
                // When the hash/array was created (e.g., bless { key => $ref }),
                // elements were stored while the container was untracked
                // while the referent was untracked. Those stores did NOT increment referents'
                // refCounts. Now that we're transitioning to tracked, we must
                // count these as strong references so scopeExitCleanupHash
                // correctly decrements them when the container is destroyed.
                // Without this, references stored before bless are invisible to
                // selective refcounting, causing premature destruction of
                // objects held only by this container (e.g., DBIC ResultSource
                // held by a ResultSet's {result_source} hash element).
                if (referent instanceof RuntimeHash hash) {
                    for (RuntimeScalar elem : hash.elements.values()) {
                        RuntimeScalar.incrementRefCountForContainerStore(
                                elem, PerlOwnerSlot.Kind.HASH_ELEMENT);
                    }
                } else if (referent instanceof RuntimeArray arr) {
                    for (RuntimeScalar elem : arr.elements) {
                        RuntimeScalar.incrementRefCountForContainerStore(
                                elem, PerlOwnerSlot.Kind.ARRAY_ELEMENT);
                    }
                }

                // Scalar owners may already hold this referent inside an
                // untracked container or temporary list. Promote those exact
                // owner-slot identities now; blessing changes lifecycle
                // tracking, but it does not create or remove Perl edges.
                referent.startRefCountTracking();
                referent.promoteUntrackedScalarOwners();

                if (wasAlreadyBlessed) {
                    // Re-bless from untracked class: the scalar being blessed
                    // already holds a reference that was never counted (because
                    // tracking wasn't active at assignment time). Count it as 1.
                    if (!runtimeScalar.refCountOwned) {
                        RuntimeScalar.acquireCountedOwnerForCurrentValue(
                                runtimeScalar, referent, runtimeScalar.countedOwnerKind(),
                                "ReferenceOperators.bless rebless from untracked");
                    }
                } else {
                    // Establish only the owners that already exist. The
                    // identified bless temporary below supplies its own count;
                    // a later scalar store acquires a separate count as usual.
                    boolean existingScalarOwner =
                            RuntimeScalarType.isReference(runtimeScalar)
                            && !WeakRefRegistry.isweak(runtimeScalar)
                            && !runtimeScalar.refCountOwned
                            && (runtimeScalar instanceof GlobalRuntimeScalar
                            || GlobalVariable.scalarSlots().containsValue(runtimeScalar)
                            || MyVarCleanupStack.isRegistered(runtimeScalar));
                    if (existingScalarOwner
                            && (runtimeScalar instanceof GlobalRuntimeScalar
                            || GlobalVariable.scalarSlots().containsValue(runtimeScalar))
                            && referent instanceof RuntimeScalar scalarReferent
                            && scalarReferent.referencedByScalarReference) {
                        scalarReferent.localBindingExists = true;
                    }
                    if (existingScalarOwner) {
                        RuntimeScalar.acquireCountedOwnerForCurrentValue(
                                runtimeScalar, referent, runtimeScalar.countedOwnerKind(),
                                "ReferenceOperators.bless first bless of existing scalar ref");
                    }
                }
                MortalList.deferBlessTemporary(referent,
                        !WeakRefRegistry.isweak(runtimeScalar));
                // Activate the mortal mechanism
                MortalList.setActive(true);
                }
            }
            if (referent instanceof RuntimeGlob glob) {
                MyVarCleanupStack.retainBlessedGlobAliases(glob, referent);
            }
            if (referent instanceof RuntimeGlob glob) {
                MyVarCleanupStack.retainBlessedGlobLexicals(glob, runtimeScalar);
            }
            DestroyDispatch.registerIfDestroyable(referent, newBlessId);
            // A reference stored in a shared scalar publishes its class to
            // the common slot. An ordinary argument/reference remains an
            // ithread-local wrapper, even when its aggregate storage is shared.
            boolean canonicalSharedReferent = referent.threadShared
                    && !referent.threadSharedFetchedView
                    && !referent.threadSharedRuntimeView;
            if (runtimeScalar.threadShared || canonicalSharedReferent
                    || referent.sharedBlessingUnpublished()) {
                SharedPerlStorage.publishBlessing(runtimeScalar);
            }
        } else {
            throw new PerlCompilerException("Can't bless non-reference value");
        }
        return runtimeScalar;
    }

    private static boolean hasTrackedChildren(RuntimeBase referent) {
        Iterable<RuntimeScalar> children = referent instanceof RuntimeHash hash
                ? hash.elements.values()
                : referent instanceof RuntimeArray array ? array.elements : null;
        if (children == null) return false;
        for (RuntimeScalar childRef : children) {
            if (childRef == null || !RuntimeScalarType.isReference(childRef)
                    || !(childRef.value instanceof RuntimeBase child)) continue;
            if (child.isRefCountTracked() || child.isWeaklyRefCountTracked()
                    || WeakRefRegistry.hasWeakRefsTo(child)
                    || child instanceof RuntimeIO || child instanceof RuntimeGlob
                    || child instanceof RuntimeCode
                    || child instanceof org.perlonjava.runtime.regex.RuntimeRegex) return true;
            String childClass = child.blessId == 0 ? null : NameNormalizer.getBlessStr(child.blessId);
            if (childClass != null && DestroyDispatch.classHasDestroy(child.blessId, childClass)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the type of a reference or its blessed package name.
     * Implements Perl's ref() built-in function.
     *
     * @param runtimeScalar The scalar to check
     * @return A RuntimeScalar containing the reference type as a string:
     * - "SCALAR", "ARRAY", "HASH", "CODE", "REF", "GLOB", "REGEXP", etc.
     * - The blessed package name if the reference is blessed
     * - Empty string if not a reference
     */
    public static RuntimeScalar ref(RuntimeScalar runtimeScalar) {
        // Handle special variables that need to compute their value
        if (runtimeScalar instanceof ScalarSpecialVariable specialVar) {
            return ref(specialVar.getValueAsScalar());
        }
        if (RuntimeScalarType.isReference(runtimeScalar)
                && runtimeScalar.value instanceof RuntimeBase referent) {
            referent.synchronizePublishedSharedBlessing();
        }
        String str;
        int blessId;
        switch (runtimeScalar.type) {
            case TIED_SCALAR:
                str = ref(runtimeScalar.tiedFetch()).toString();
                break;
            case CODE:
                // ref() always returns "CODE" for CODE-typed scalars, regardless of whether
                // the subroutine is defined. In Perl, ref(\&stub) returns "CODE" even for
                // forward-declared subs without a body. The defined() check only matters
                // for defined(&name), not for ref().
                if (runtimeScalar.value == null) {
                    str = "CODE";
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "CODE" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case GLOB:
                if (runtimeScalar instanceof RuntimeStashEntry stashEntry) {
                    RuntimeScalar compactValue = stashEntry.compactValueForRef();
                    if (compactValue != null) {
                        return ref(compactValue);
                    }
                }
                // In Perl 5, ref(*glob) always returns "" (empty string) because a
                // bare glob is NOT a reference — it is a value type like a string or
                // number.  Only *references to* globs produce non-empty ref():
                //
                //   ref(*FH)   → ""       (bare glob — this case)
                //   ref(\*FH)  → "GLOB"   (handled by case REFERENCE → GLOB)
                //
                // Previously this case inspected which glob slots (scalar, array,
                // hash, code, IO, …) were populated and returned the slot type when
                // exactly one slot was filled.  That logic was wrong for bare globs
                // and caused Params::Validate::PP::_get_type() to misclassify globs
                // (e.g. *HANDLE with a CODE slot was reported as "CODE" instead of
                // falling through to the UNIVERSAL::isa(\$val,'GLOB') path).
                return refResult("");
            case REGEX:
                if (runtimeScalar.value == null) {
                    str = "Regexp";
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "Regexp" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case REFERENCE:
                // Handle nested references
                String ref = "REF";
                if (runtimeScalar.value instanceof RuntimeScalar scalar) {
                    if (scalar instanceof RuntimeSubstrLvalue) {
                        ref = "LVALUE";
                    } else if (scalar.isLvalueScalar()) {
                        ref = "LVALUE";
                    } else if (scalar.firstClassRegexScalar) {
                        ref = "REGEXP";
                    } else {
                        ref = switch (scalar.type) {
                            case VSTRING -> "VSTRING";
                            case REGEX -> "REF";
                            case ARRAYREFERENCE, HASHREFERENCE, CODE, GLOBREFERENCE, REFERENCE, FORMAT -> "REF";
                            case GLOB -> "GLOB";
                            case READONLY_SCALAR -> {
                                // A reference to a read-only scalar is REF when the scalar holds
                                // a reference of any kind, and SCALAR for a plain value.
                                String wrapped = ref((RuntimeScalar) scalar.value).toString();
                                yield wrapped.isEmpty() ? "SCALAR" : "REF";
                            }
                            default -> "SCALAR";
                        };
                    }
                }
                if (runtimeScalar.value == null) {
                    str = ref;
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? ref : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case ARRAYREFERENCE:
                if (runtimeScalar.value == null) {
                    str = "ARRAY";
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "ARRAY" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case HASHREFERENCE:
                if (runtimeScalar.value == null) {
                    str = "HASH";
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "HASH" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case GLOBREFERENCE:
                if (runtimeScalar.value == null) {
                    str = "GLOB";
                } else if (runtimeScalar.value instanceof RuntimeIO) {
                    // IO slot access (*{$fh}{IO}) returns IO::Handle class in Perl 5
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? ((RuntimeIO) runtimeScalar.value).perlReferenceClassName()
                            : NameNormalizer.getBlessDisplayStr(blessId);
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "GLOB" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case FORMAT:
                if (runtimeScalar.value == null) {
                    str = "FORMAT";
                } else {
                    blessId = ((RuntimeBase) runtimeScalar.value).blessId;
                    str = blessId == 0 ? "FORMAT" : NameNormalizer.getBlessDisplayStr(blessId);
                }
                break;
            case READONLY_SCALAR:
                return ref((RuntimeScalar) runtimeScalar.value);
            default:
                return refResult("");
        }
        return refResult(str);
    }

    /**
     * Perl's built-in reference names and ordinary ASCII package names are
     * SvUTF8-off.  Keeping them as byte strings prevents an ASCII class name
     * from upgrading adjacent raw UTF-8 octets during concatenation.
     */
    private static RuntimeScalar refResult(String value) {
        RuntimeScalar result = new RuntimeScalar(value);
        if (value.codePoints().allMatch(codePoint -> codePoint <= 0x7f)) {
            result.type = BYTE_STRING;
        }
        return result;
    }

    /**
     * Implements Perl's isa operator to check if an object belongs to a class or inherits from it.
     * Delegates the actual check to Universal.isa().
     *
     * @param runtimeScalar The object to check
     * @param className     The class name to check against
     * @return A RuntimeScalar containing the boolean result of the inheritance check
     */
    public static RuntimeScalar isa(RuntimeScalar runtimeScalar, RuntimeScalar className) {
        while (runtimeScalar.type == TIED_SCALAR) {
            runtimeScalar = runtimeScalar.tiedFetch();
        }
        RuntimeArray args = new RuntimeArray();

        if (blessedId(runtimeScalar) != 0) {
            RuntimeArray.push(args, className);
            return RuntimeCode.call(
                    runtimeScalar,
                    new RuntimeScalar("isa"),
                    null,
                    args,
                    RuntimeContextType.SCALAR).scalar();
        }

        // Perl's infix `isa` operator only matches blessed objects.
        return RuntimeScalarCache.scalarFalse;
    }
}
