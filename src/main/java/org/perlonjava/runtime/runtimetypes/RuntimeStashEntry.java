package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.WarnDie;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

/**
 * Represents a stash entry in Perl.
 */
public class RuntimeStashEntry extends RuntimeGlob {

    /**
     * Constructor for RuntimeStashEntry.
     * Initializes a new instance of the RuntimeStashEntry class with the specified glob name.
     *
     * @param globName The name of the typeglob.
     */
    public RuntimeStashEntry(String globName, boolean isDefined) {
        super(globName);
        RuntimeScalar codeSlot = GlobalVariable.globalCodeRefs.get(globName);
        // Only a constant CV keeps the compact scalar-reference stash view.
        // Ordinary scalar-reference assignments also use the pseudo-constant
        // registry for bareword lookup, but named-package entries remain full
        // typeglobs. Perl keeps main:: entries compact as a special case.
        if (!isDefined) {
            type = RuntimeScalarType.UNDEF;
        } else if (hasCompactPseudoConstantView(globName, codeSlot)) {
            // The stash hash exposes a scalar-reference proxy constant as the
            // assigned reference even though globDeref() still provides the
            // symbol's complete typeglob.
            type = REFERENCE;
            value = GlobalVariable.getGlobalPseudoConstant(globName);
        } else {
            // A stash entry can retain its compact hash-view value alongside
            // a callable CODE slot.  Array-reference constants and fake globs
            // rely on that value surviving calls and whole-glob localization;
            // the CODE slot alone must not make the hash view stringify as the
            // destination typeglob.
            RuntimeScalar compactValue = GlobalVariable.getGlobalCompactStashValue(globName);
            if (compactValue != null) {
                type = compactValue.type;
                value = compactValue.value;
            }
        }
        // System.out.println("Stash Entry create: " + globName + " " + isDefined);
    }

    private static boolean hasCompactPseudoConstantView(
            String globName, RuntimeScalar codeSlot) {
        if (globName == null || !GlobalVariable.hasGlobalPseudoConstant(globName)) {
            return false;
        }
        if (globName.startsWith("main::")) return true;
        if (codeSlot == null) return true;
        return codeSlot.type == CODE
                && codeSlot.value instanceof RuntimeCode code
                && (code.isConstantCv
                        || ("constant".equals(code.packageName)
                        && "__ANON__".equals(code.subName)));
    }

    /**
     * Stash entries should not be detached - they need to preserve their type
     * for ref() to return empty string correctly.
     * 
     * @return this same instance
     */
    @Override
    public RuntimeGlob createDetachedCopy() {
        return this;
    }

    /** Snapshot this named stash glob for a value returned by each(). */
    public RuntimeGlob createStashIteratorCopy() {
        RuntimeGlob copy = super.createDetachedCopy();
        copy.setStringificationName(this.globName);
        // Preserve the canonical CODE scalar identity: a glob copied through
        // each() aliases the same CV slot, even though its other slots are a
        // snapshot of the source glob.
        copy.codeSlot = GlobalVariable.globalCodeRefs.get(this.globName);
        return copy;
    }

    /**
     * A constant.pm proxy is a scalar-reference value stored directly in the
     * stash hash, not a typeglob value. Taking a reference to that hash value
     * must therefore preserve the scalar shape instead of forcing the
     * GLOBREFERENCE representation used by ordinary stash entries.
     */
    @Override
    public RuntimeScalar createReference() {
        if (GlobalVariable.isSymbolGensymName(this.globName)) {
            // A generated Symbol glob is represented by the canonical glob
            // object that the caller keeps after deleting its stash entry.
            // Materialize it here so deletion can mark that same object as an
            // anonymous glob and keep later component accesses off package
            // slot maps.
            RuntimeGlob gensymGlob = GlobalVariable.getGlobalIO(this.globName);
            gensymGlob.symbolGensym = true;
            return gensymGlob.createReference();
        }
        RuntimeScalar pseudoConstant =
                GlobalVariable.getGlobalPseudoConstant(this.globName);
        RuntimeScalar codeSlot = GlobalVariable.globalCodeRefs.get(this.globName);
        if (pseudoConstant != null
                && codeSlot != null
                && codeSlot.type == CODE
                && codeSlot.value instanceof RuntimeCode code
                && (code.isConstantCv
                        || ("constant".equals(code.packageName)
                        && "__ANON__".equals(code.subName)))) {
            RuntimeScalar reference = new RuntimeScalar();
            reference.type = REFERENCE;
            reference.value = this;
            return reference;
        }
        return super.createReference();
    }

    /**
     * Override globDeref for stash entries to return a plain RuntimeGlob.
     * This ensures that *{$stash{name}} = \$value goes through RuntimeGlob.set()
     * (which only aliases slots) rather than RuntimeStashEntry.set() (which creates
     * constant subs). Direct stash assignment $stash{name} = \$value still calls
     * RuntimeStashEntry.set() and creates constant subs as expected.
     */
    @Override
    public RuntimeGlob globDeref() {
        return GlobalVariable.getGlobalIO(this.globName);
    }

    @Override
    public RuntimeGlob globDerefNonStrict(String packageName) {
        return GlobalVariable.getGlobalIO(this.globName);
    }

    /**
     * `$stash->{name} = *source` reaches this overload directly because the
     * compiler knows the RHS is a glob.  Preserve the assignment's compact
     * stash value after the normal all-slot aliasing, so a later hash lookup
     * still stringifies as the source fake GV.
     */
    @Override
    public RuntimeScalar set(RuntimeGlob value) {
        RuntimeScalar result = super.set(value);
        if (value != null && value.globName != null) {
            GlobalVariable.setGlobalCompactStashValue(
                    this.globName, new RuntimeScalar(value));
        }
        return result;
    }

// Note on Stash Operations:
//
// In Perl, a typeglob is a structure that holds a symbol table entry and a key (or slot).
// An example of using a typeglob is:
//   $constant::{_CAN_PCS} = \$const;
// This line effectively binds a constant at compile time, allowing it to be accessed without a sigil.
//
// When Perl encounters a bareword (such as _CAN_PCS), it resolves it by:
// 1. Checking if it matches a subroutine name.
// 2. Looking up the symbol table for a corresponding typeglob entry.
// 3. If a reference is found in the symbol table, Perl uses that value.
//
// Additionally, if you place an array reference in a symbol table slot where Perl expects a subroutine reference
// (e.g., using \@list where a \&sub would normally be), Perl automatically creates a subroutine that returns
// the array value when called. This behavior also applies to scalar values.

    /**
     * Sets the value of the typeglob based on the type of the provided RuntimeScalar.
     * Supports setting CODE and GLOB types, with special handling for IO objects.
     *
     * @param value The RuntimeScalar value to set.
     * @return The set RuntimeScalar value.
     * @throws IllegalStateException if the typeglob assignment is not implemented for the given type.
     */
    public RuntimeScalar set(RuntimeScalar value) {
        // A nested package entry can be an undefined glob while still naming a
        // real stash. Perl aliases that stash when assigning entries such as
        // `$Dst::{"Nested::"} = $Src::{"Nested::"}`; waiting for a GLOB type
        // loses the alias when the source package has no visible slots yet.
        if (value.value instanceof RuntimeStashEntry sourceEntry
                && this.globName.endsWith("::")
                && sourceEntry.globName.endsWith("::")) {
            return super.set((RuntimeGlob) sourceEntry);
        }
        // A symbolic \&name can be compiled before an earlier runtime stash
        // assignment has installed name's pseudo-constant. Resolve that
        // placeholder at the typeglob assignment point, after the preceding
        // statement has run but before clearing the destination metadata.
        if (value.type == CODE
                && value.value instanceof RuntimeCode code
                && !code.defined()
                && code.referenceOriginFqn != null
                && GlobalVariable.hasGlobalPseudoConstant(code.referenceOriginFqn)) {
            RuntimeScalar pseudoCode = GlobalVariable.createPseudoConstantCodeRef(
                    code.referenceOriginFqn);
            if (pseudoCode != null) {
                value = pseudoCode;
            }
        }
        type = RuntimeScalarType.GLOB;
        GlobalVariable.clearGlobalPseudoConstant(this.globName);
        if (value.type == READONLY_SCALAR) {
            return set((RuntimeScalar) value.value);
        }
        if (value.type == REFERENCE) {
            if (value.value instanceof RuntimeScalar) {
                RuntimeScalar targetScalar = (RuntimeScalar) value.value;
                if (targetScalar instanceof RuntimeScalarReadOnly readOnly) {
                    // Cached literal SVs are shared for expression efficiency,
                    // but each stash assignment creates a distinct scalar
                    // constant. Keep old aliases from making a later
                    // redefinition look like a second export of the same SV.
                    targetScalar = readOnly.copyForPseudoConstantReference();
                    value.value = targetScalar;
                }
                // Internals::SvREADONLY marks a mutable container as Perl's
                // pseudo-constant form (used by constant.pm). A compile-time
                // literal is represented by RuntimeScalarReadOnly too, but a
                // reference to that literal still aliases the scalar slot.
                boolean explicitReadonlyScalarRef =
                        targetScalar.type == READONLY_SCALAR
                                && !(targetScalar instanceof RuntimeScalarReadOnly);
                if (explicitReadonlyScalarRef) {
                    RuntimeCode code = createConstantCode();
                    code.constantValue = value.scalarDeref().getList();
                    GlobalVariable.defineGlobalCodeRef(this.globName).set(
                            new RuntimeScalar(code));
                    // Perl 5 exposes a constant.pm entry through the stash hash
                    // as the assigned scalar-reference proxy, even though the
                    // same symbol also has a callable CODE slot. Keep the proxy
                    // metadata alongside our concrete constant CV so stash
                    // introspection can distinguish constants from ordinary
                    // subroutines.
                    GlobalVariable.setGlobalPseudoConstant(this.globName, targetScalar);
                    this.type = REFERENCE;
                    this.value = targetScalar;
                    notifyCodeSlotChanged();
                } else {
                    // Ordinary scalar references alias the stash scalar slot,
                    // even when the scalar contains an object or another ref.
                    // The proxy registry preserves Perl's compile-time bareword
                    // lookup without installing an actual CODE slot.
                    super.set(value);
                    GlobalVariable.setGlobalPseudoConstant(this.globName, targetScalar);
                    // The hash-view value remains the assigned scalar reference;
                    // globDeref() still exposes this symbol's live typeglob slots.
                    this.type = REFERENCE;
                    this.value = targetScalar;
                    notifyCodeSlotChanged();
                }
            }
            return value;
        }
        if (value.type == ARRAYREFERENCE) {
            if (value.value instanceof RuntimeArray) {
                GlobalVariable.setGlobalCompactStashValue(this.globName, value);
                RuntimeArray targetArray = value.arrayDeref();
                // Make the target array slot point to the same RuntimeArray object (aliasing)
                GlobalVariable.globalArrays.put(this.globName, targetArray);

                // Also create a constant subroutine for bareword access
                RuntimeCode code = createConstantCode();
                code.constantValue = targetArray.getList();
                GlobalVariable.defineGlobalCodeRef(this.globName).set(
                        new RuntimeScalar(code));
                notifyCodeSlotChanged();
            }
            return value;
        }


        switch (value.type) {
            case TIED_SCALAR:
                return set(value.tiedFetch());
            case CODE:
                // `*dest = \&source` preserves constant.pm's scalar-reference
                // stash representation when source is a proxy constant.  The
                // destination still receives a normal callable CODE slot; the
                // side registry controls only the hash-view shape.
                if (value.value instanceof RuntimeCode sourceCode
                        && sourceCode.referenceOriginFqn != null) {
                    RuntimeScalar sourcePseudo = GlobalVariable.getGlobalPseudoConstant(
                            sourceCode.referenceOriginFqn);
                    if (sourcePseudo != null) {
                        GlobalVariable.setGlobalPseudoConstant(this.globName, sourcePseudo);
                    }
                }
                RuntimeScalar codeContainer = GlobalVariable.defineGlobalCodeRef(this.globName);
                if (value.value instanceof RuntimeCode code) {
                    code.cacheConstantCvValue();
                }
                if (!RuntimeGlob.fillForwardCodeRefInPlace(this.globName, codeContainer, value)) {
                    codeContainer.set(value);
                    if (value.value instanceof RuntimeCode code) {
                        RuntimeGlob.attachCoderefToNamedGlob(code, this.globName);
                    }
                }

                // Invalidate the method resolution cache
                InheritanceResolver.invalidateCache();

                return value;
            case FORMAT:
                // Handle format assignments to typeglobs
                GlobalVariable.setGlobalCompactStashValue(this.globName, value);
                GlobalVariable.getGlobalFormatRef(this.globName).set(value);
                return value;
            case GLOB:
                if (value.value instanceof RuntimeIO) {
                    // *STDOUT = $new_handle
                    GlobalVariable.getGlobalIO(this.globName).set(value);
                } else if (value.value instanceof RuntimeGlob sourceGlob) {
                    // *dest = *source - copy all slots from source glob to dest glob
                    String sourceGlobName = sourceGlob.globName;

                    // Mark the destination glob as assigned so that parser checks
                    // like RuntimeGlob.isGlobAssigned() see it as installed.
                    // This matters for CORE::GLOBAL::require round-trips via
                    // delete+reassign of stash entries, where the destination
                    // must appear assigned for the parser to route require
                    // through the override.
                    GlobalVariable.globalGlobs.put(this.globName, true);
                    GlobalVariable.markExplicitGlobAssignment(this.globName);

                    if (sourceGlob.isSlotSnapshot()) {
                        // A typeglob snapshot preserves the source GV identity
                        // and slots. Use normal whole-glob aliasing for its other
                        // slots, then retain the exact captured CODE scalar.
                        super.set(sourceGlob);
                        RuntimeScalar sourceCode = sourceGlob.getSavedCodeSlot();
                        if (sourceCode != null && sourceCode.type == CODE
                                && sourceCode.value instanceof RuntimeCode) {
                            RuntimeGlob.aliasCodeSlot(this.globName, sourceCode);
                        }
                    } else if (sourceGlobName == null) {
                        // Detached glob values keep their captured slots locally.
                        if (sourceGlob.codeSlot != null) {
                            GlobalVariable.globalCodeRefs.put(this.globName, sourceGlob.codeSlot);
                            InheritanceResolver.invalidateCache();
                        }
                        if (sourceGlob.IO != null && sourceGlob.IO.getDefinedBoolean()) {
                            this.set(sourceGlob.IO);
                        }
                        if (sourceGlob.arraySlot != null) {
                            GlobalVariable.globalArrays.put(this.globName, sourceGlob.arraySlot);
                        }
                        if (sourceGlob.hashSlot != null) {
                            GlobalVariable.globalHashes.put(this.globName, sourceGlob.hashSlot);
                        }
                        if (sourceGlob.scalarSlot != null) {
                            GlobalVariable.scalarSlots().put(this.globName, sourceGlob.scalarSlot);
                        }
                    } else {
                        // Live named glob values keep resolving through the source name.
                        this.set(GlobalVariable.getGlobalCodeRef(sourceGlobName));
                        this.set(GlobalVariable.getGlobalIO(sourceGlobName));
                        this.set(GlobalVariable.getGlobalArray(sourceGlobName).createReference());
                        this.set(GlobalVariable.getGlobalHash(sourceGlobName).createReference());
                        this.set(GlobalVariable.getGlobalVariable(sourceGlobName).createReference());
                        this.set(GlobalVariable.getGlobalFormatRef(sourceGlobName));
                    }
                }
                // Slot aliasing above promotes the destination through
                // RuntimeGlob.set(), which clears compact stash metadata.
                // Record the original stash value only after that work so a
                // later `$stash->{name}` still reports the assigned fake GV.
                GlobalVariable.setGlobalCompactStashValue(this.globName, value);
                return value;
            // Handle the case where a typeglob is assigned a reference to an array
            case HASHREFERENCE:
                if (value.value instanceof RuntimeHash) {
                    GlobalVariable.setGlobalCompactStashValue(this.globName, value);
                    GlobalVariable.getGlobalHash(this.globName).setFromList(((RuntimeHash) value.value).getList());
                }
                return value;
            case UNDEF:
                // Direct `$stash{name} = undef` does not carry the warning
                // emitted by the distinct `*name = undef` typeglob operation.
                return value;
            case INTEGER:
            case DOUBLE:
            case BOOLEAN:
            case VSTRING:
            case DUALVAR:
                // Stash-hash assignment with a numeric or other non-string scalar (e.g.
                // `${"HTTP/Response::"}{VERSION} ||= -1` from Test::MockObject::fake_module)
                // updates the GV's scalar slot, not subroutine prototype metadata — delegate
                // to RuntimeGlob.
                return super.set(value);
            case STRING:
            case BYTE_STRING:
                // Assigning a string to a stash entry sets the prototype for that symbol
                // e.g., $::{foo} = '$$' sets the prototype of &foo to '$$'
                RuntimeScalar codeRef = GlobalVariable.defineGlobalCodeRef(this.globName);
                if (codeRef.type == CODE) {
                    ((RuntimeCode) codeRef.value).prototype = value.toString();
                } else {
                    // Create a new RuntimeCode with the prototype
                    RuntimeCode code = new RuntimeCode(value.toString(), null);
                    codeRef.set(new RuntimeScalar(code));
                }
                notifyCodeSlotChanged();
                return value;
            case GLOBREFERENCE:
                GlobalVariable.setGlobalCompactStashValue(this.globName, value);
                // `$stash->{foo} = \*bar` creates a constant subroutine returning the glob
                if (value.value instanceof RuntimeGlob glob) {
                    RuntimeCode code = createConstantCode();
                    code.constantValue = new RuntimeList(new RuntimeScalar(glob));
                    GlobalVariable.defineGlobalCodeRef(this.globName).set(
                            new RuntimeScalar(code));
                    notifyCodeSlotChanged();
                } else if (value.value instanceof RuntimeIO runtimeIO) {
                    // *foo = *{$old}{IO} — restore the IO slot
                    RuntimeScalar ioSlot = GlobalVariable.getGlobalIO(this.globName);
                    ioSlot.type = RuntimeScalarType.GLOB;
                    ioSlot.value = runtimeIO;
                }
                return value;
        }
        throw new IllegalStateException("typeglob assignment not implemented for " + value.type);
    }

    /** Build the anonymous constant CV shape reported by Perl's constant.pm. */
    private static RuntimeCode createConstantCode() {
        RuntimeCode code = new RuntimeCode("", null);
        code.packageName = "constant";
        code.subName = "__ANON__";
        return code;
    }

    /** Notify method introspection caches after pseudo-constant CODE installation. */
    private void notifyCodeSlotChanged() {
        InheritanceResolver.invalidateCache();
        int lastColonIdx = this.globName.lastIndexOf("::");
        if (lastColonIdx > 0) {
            org.perlonjava.runtime.perlmodule.Mro.incrementPackageGeneration(
                    this.globName.substring(0, lastColonIdx));
        }
    }

    /**
     * Sets the current RuntimeScalar object to the values associated with the given RuntimeGlob.
     * This method effectively implements the behavior of assigning one typeglob to another,
     * similar to Perl's typeglob assignment.
     *
     * @param value The RuntimeGlob object whose associated values are to be assigned.
     * @return The scalar value associated with the provided RuntimeGlob.
     */
    public RuntimeScalar set(RuntimeStashEntry value) {
        if (this.globName.endsWith("::") && value.globName.endsWith("::")) {
            return super.set((RuntimeGlob) value);
        }

        type = RuntimeScalarType.GLOB;

        // Retrieve the name of the glob from the provided RuntimeGlob object.
        String globName = value.globName;

        // Set the current scalar to the global code reference associated with the glob name.
        this.set(GlobalVariable.getGlobalCodeRef(globName));

        // Set the current scalar to the global IO (input/output) reference associated with the glob name.
        this.set(GlobalVariable.getGlobalIO(globName));

        // Set the current scalar to a reference of the global array associated with the glob name.
        this.set(GlobalVariable.getGlobalArray(globName).createReference());

        // Set the current scalar to a reference of the global hash associated with the glob name.
        this.set(GlobalVariable.getGlobalHash(globName).createReference());

        // Set the current scalar to a reference of the global variable associated with the glob name.
        this.set(GlobalVariable.getGlobalVariable(globName).createReference());

        // Set the current scalar to the global format reference associated with the glob name.
        this.set(GlobalVariable.getGlobalFormatRef(globName));

        // Return the scalar value associated with the provided RuntimeGlob.
        return value.scalar();
    }

    /**
     * Returns a boolean indicating whether the typeglob is defined.
     *
     * @return Always true, as typeglobs are always considered defined.
     */
    public boolean getDefinedBoolean() {
        // System.out.println("Stash Entry getDefinedBoolean: " + (type == RuntimeScalarType.UNDEF ? "undef" : "defined"));
        return type != RuntimeScalarType.UNDEF;
    }

    /**
     * Retrieves the boolean value of the typeglob.
     *
     * @return Always true, indicating the presence of the typeglob.
     */
    public boolean getBoolean() {
        // System.out.println("Stash Entry getBoolean: " + (type == RuntimeScalarType.UNDEF ? "undef" : "defined"));
        return getDefinedBoolean();
    }

    public RuntimeScalar defined() {
        // System.out.println("Stash Entry defined: " + (type == RuntimeScalarType.UNDEF ? "undef" : "defined"));
        return getDefinedBoolean() ? scalarTrue : scalarFalse;
    }

    /**
     * Returns the compact stash value that Perl exposes through ref($stash{name}),
     * or null when this entry has been upgraded to a full GV.
     */
    public RuntimeScalar compactValueForRef() {
        if (this.globName == null || this.type == RuntimeScalarType.UNDEF) {
            return null;
        }

        // Blead keeps a subroutine in the stash as a bare CV only for main::.
        // Elsewhere a sub-only entry is a GV, so ref() is "".
        boolean mainStashEntry = this.globName.startsWith("main::");
        RuntimeScalar codeRef = GlobalVariable.globalCodeRefs.get(this.globName);
        if (codeRef != null
                && codeRef.type == CODE
                && codeRef.value instanceof RuntimeCode code
                && code.isConstantCv
                && code.prototype != null
                && (mainStashEntry || GlobalVariable.hasGlobalPseudoConstant(this.globName))) {
            // An explicit-prototype constant CV is a compact scalar stash
            // entry in main::, and a constant.pm proxy is one everywhere.
            return new RuntimeScalar().createReference();
        }

        // Typeglob assignment (e.g. *foo = sub {}) upgrades the stash entry to a
        // full GV. A bare full GV is not a reference, so ref($stash{name}) is "".
        if (GlobalVariable.explicitGlobAssignments.getOrDefault(this.globName, false)) {
            return null;
        }

        boolean hasNonCodeSlot =
                GlobalVariable.scalarSlots().containsKey(this.globName)
                        || GlobalVariable.globalArrays.containsKey(this.globName)
                        || GlobalVariable.globalHashes.containsKey(this.globName)
                        || GlobalVariable.globalIORefs.containsKey(this.globName)
                        || GlobalVariable.globalFormatRefs.containsKey(this.globName);
        if (hasNonCodeSlot) {
            return null;
        }

        if (mainStashEntry
                && codeRef != null
                && codeRef.type == CODE
                && codeRef.value instanceof RuntimeCode code
                && code.defined()) {
            return codeRef;
        }
        return null;
    }

    /**
     * Sets itself from a RuntimeList.
     *
     * @param value The RuntimeList from which this typeglob will be set.
     * @return The updated RuntimeArray.
     */
    public RuntimeArray setFromList(RuntimeList value) {
        return new RuntimeArray(this.set(value.scalar()));
    }

    /**
     * Undefines the elements of the typeglob.
     * This method clears all slots (CODE, FORMAT, SCALAR, ARRAY, HASH) and invalidates the method resolution cache.
     *
     * @return The current RuntimeGlob instance after undefining its elements.
     */
    public RuntimeStashEntry undefine() {
        GlobalVariable.clearGlobalPseudoConstant(this.globName);

        // `undef $Pkg::{name}` is the same operation as `undef *Pkg::name`:
        // every slot is detached from the symbol, so `*Pkg::name{ARRAY}` and
        // friends report undef afterwards while containers that still have a
        // Perl-level reference survive for later re-installation.
        super.undefine();

        type = RuntimeScalarType.UNDEF;

        return this;
    }

    /**
     * Returns a string representation of the stash entry.
     * For defined stash entries, returns the glob representation.
     * For undefined stash entries, returns undef.
     *
     * @return A string representation of the stash entry.
     */
    @Override
    public String toString() {
        if (GlobalVariable.isEvalPromotedCompactStashEntry(this.globName)) {
            return "*" + this.globName;
        }
        if (hasCompactPseudoConstantView(
                this.globName, GlobalVariable.globalCodeRefs.get(this.globName))) {
            // A pseudo constant remains compact in the stash until a coderef
            // promotes it to a full GV. Perl exposes that compact form as a
            // scalar reference when stringified.
            return "SCALAR";
        }
        RuntimeScalar codeSlot = GlobalVariable.globalCodeRefs.get(this.globName);
        if (codeSlot != null && codeSlot.type == CODE
                && codeSlot.value instanceof RuntimeCode code
                && code.prototype != null) {
            // A declared sub with a prototype occupies the compact scalar
            // form in the stash hash, whose value is the prototype itself.
            return code.prototype;
        }
        if (codeSlot != null && codeSlot.type == CODE
                && codeSlot.value instanceof RuntimeCode code
                && code.isDeclared && !code.defined() && code.prototype == null) {
            // Perl stores a prototype-less forward declaration in the stash's
            // compact scalar form, displayed as the historical -1 sentinel.
            return "-1";
        }
        if (type == GLOB && value instanceof RuntimeGlob sourceGlob
                && sourceGlob != this && sourceGlob.globName != null) {
            return sourceGlob.toString();
        }
        // For stash entries, always return the glob representation
        // This matches Perl's behavior where stash entries stringify to "*PackageName::symbol"
        return "*" + this.globName;
    }

}
